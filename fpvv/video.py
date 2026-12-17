"""
video.py

Analog FPV video reconstruction (PAL or NTSC, colour) from raw HackRF IQ.

The chain follows the analog-TV receiver structure used by the open-source
SDR decoders (fpvdec, orecchiette), cut down to what Python can do per capture:

    IQ -> AFC (centre the signal) -> IF low-pass -> FM discriminator
       -> DC/carrier-offset removal -> video low-pass + decimate
       -> sync path (1 MHz low-pass) -> polarity + line phase from a folded
          line profile -> flywheel line PLL with sub-sample sync edges
       -> per-line pedestal clamp -> vertical-sync (broad pulse) field split
       -> colour: subcarrier mixed to baseband, burst-locked every line
          (PAL V-switch handled), saturation set from the burst
       -> optional average of the last few aligned fields

Why each stage exists - these were the causes of an unreadable picture when
this was a bare discriminator with no filtering:

  * IF low-pass BEFORE the discriminator. FM click noise is created there;
    demodulating the whole 20 MHz capture puts most of the noise power into
    the picture.
  * Sync detected on its own heavily filtered path. Sync is a large, slow
    feature; picking it from the same noisy signal as the picture let noise
    spikes and bright pixels win, which tore the lines horizontally.
  * Line PLL instead of "strongest extreme in a window". The flywheel keeps
    lock through noise and through the vertical blanking interval.
  * Pedestal clamp per line, so slow level wander does not show as streaks.
  * Vertical sync from the broad pulses, so the picture stops rolling.

If vertical sync cannot be found the decoder falls back to a rolling buffer of
the most recent lines rather than showing nothing.
"""

import io

import numpy as np
from PIL import Image
from scipy import signal

PAL_LINE_HZ = 15625.0
NTSC_LINE_HZ = 15734.264

MIN_SAMPLE_RATE_FOR_VIDEO = 4e6  # below this, a video line can't be resolved

IF_CUTOFF_HZ = 8.0e6        # channel filter before the discriminator
VIDEO_CUTOFF_HZ = 2.4e6     # luma bandwidth kept; also keeps the 3.6-4.4 MHz colour subcarrier out of luma
SYNC_CUTOFF_HZ = 0.8e6      # sync-separator bandwidth

# Colour. The subcarrier rides on top of the composite signal; it is recovered
# by mixing it down to baseband against a reference and low-passing, with the
# phase of that reference taken from the colour burst on every line.
PAL_FSC_HZ = 4433618.75
NTSC_FSC_HZ = 3579545.0
CHROMA_CUTOFF_HZ = 0.8e6
# Burst position as a fraction of a line after the sync leading edge, kept to
# the middle of the burst so the chroma filter's settling time stays out of it.
BURST_WINDOW = {"PAL": (0.095, 0.118), "NTSC": (0.090, 0.118)}
# A burst is 300 mV peak-to-peak against 700 mV white: this is its PEAK
# amplitude in units of white, used as the reference for saturation control.
BURST_PEAK_WHITE = 0.3 / 0.7 / 2.0
BURST_AVG_LINES = 8        # PAL burst phase alternates line to line; an even
                           # window cancels that and leaves the reference axis
COLOUR_KILL_RATIO = 3.0    # burst must stand this far above the noise beside it
TARGET_BASE_RATE = 5e6      # rate after decimation; ~320 samples per line

# Line geometry as a fraction of one line, measured from the sync leading edge.
TIP_A, TIP_B = 0.02, 0.06        # inside the sync pulse
PORCH_A, PORCH_B = 0.10, 0.14    # back porch - the blanking (black) reference
ACTIVE_A, ACTIVE_B = 0.17, 0.965  # picture

# Lines of vertical blanking to skip after the vertical-sync group.
VBI_SKIP = {"PAL": 20, "NTSC": 16}
FIELD_LINES = {"PAL": 288, "NTSC": 240}

PLL_ALPHA = 0.30
PLL_BETA = 0.02
PLL_MAX_PERIOD_ERR = 0.01
FOLD_LINES = 120
BROAD_PULSE_COVERAGE = 0.35
# Edge scatter, as a fraction of a line, above which the clock is not really
# locked. Measured: real camera 0.0004-0.0006, simulated 0.0001, pure noise
# 0.0136-0.0145 (12 seeds) - noise crosses the sync threshold at random spots in
# the search window, so it "finds" an edge every line without following anything.
MAX_SYNC_JITTER = 0.008


def to_rgb(y: np.ndarray, uv, lo: float = None, hi: float = None) -> np.ndarray:
    """Luma (+ optional chroma) -> (H, W, 3) uint8.

    Luma is in sync-pulse units (white is nominally 2.5). lo/hi choose the
    brightness range that maps to 0..255; by default they are this picture's
    own 1st/99th percentile. Video wants them held steady across pictures
    (pass a smoothed lo/hi) or the brightness flickers as the scene changes.
    Chroma is stretched by the same factor so saturation stays proportionate.
    """
    if lo is None or hi is None:
        lo, hi = np.percentile(y, 1), np.percentile(y, 99)
    if hi <= lo:
        return np.zeros(y.shape + (3,), dtype=np.uint8)
    span = hi - lo
    yy = (y - lo) / span
    if uv is None:
        rgb = np.repeat(yy[..., None], 3, axis=2)
    else:
        u, v = uv[0] / span, uv[1] / span
        rgb = np.stack([yy + 1.140 * v,
                        yy - 0.395 * u - 0.581 * v,
                        yy + 2.032 * u], axis=2)
    return (np.clip(rgb, 0.0, 1.0) * 255).astype(np.uint8)


def standard_from_line_rate(line_hz: float) -> str:
    """'PAL' or 'NTSC', whichever line rate the measurement is closer to."""
    return "NTSC" if abs(line_hz - NTSC_LINE_HZ) < abs(line_hz - PAL_LINE_HZ) else "PAL"


def _lowpass_complex(x: np.ndarray, fs: float, cutoff: float, taps: int = 97) -> np.ndarray:
    h = signal.firwin(taps, cutoff, fs=fs).astype(np.float32)
    return signal.oaconvolve(x, h, mode="same")


def _lowpass_real(x: np.ndarray, fs: float, cutoff: float, taps: int = 101) -> np.ndarray:
    h = signal.firwin(taps, cutoff, fs=fs).astype(np.float32)
    return signal.oaconvolve(x, h, mode="same")


def _decimating_lowpass(x: np.ndarray, fs: float, cutoff: float, dec: int, taps: int = 97) -> np.ndarray:
    """Centred FFT low-pass, then keep every dec-th sample.

    (scipy's upfirdn would skip the discarded outputs, but it convolves
    directly rather than with an FFT and measured ~4x slower at these sizes.)
    """
    h = signal.firwin(taps, cutoff, fs=fs).astype(np.float32)
    return signal.oaconvolve(x, h, mode="same")[::dec]


_OSC_CACHE = {}


def _subcarrier_reference(n: int, fs: float, fsc: float) -> np.ndarray:
    """exp(-j 2 pi fsc t) for n samples, cached.

    Only its phase RELATIVE to the burst matters (the burst re-locks it on
    every line), so the same table is reused for every window of the same
    length instead of being rebuilt - it was a measurable slice of decode time.
    """
    key = (n, fs, fsc)
    ref = _OSC_CACHE.get(key)
    if ref is None:
        if len(_OSC_CACHE) > 4:
            _OSC_CACHE.clear()
        phase = (2 * np.pi * fsc / fs * np.arange(n, dtype=np.float64)) % (2 * np.pi)
        ref = np.empty(n, dtype=np.complex64)
        ref.real = np.cos(phase)
        ref.imag = -np.sin(phase)
        _OSC_CACHE[key] = ref
    return ref


def estimate_offset_hz(iq: np.ndarray, fs: float, max_offset: float = 5e6) -> float:
    """Where the signal's energy sits relative to the tuned centre.

    A retune of a few MHz is common - the frequency that detection reports is a
    sweep-bin centre, not the carrier. Centring here means the IF filter keeps
    the whole signal instead of clipping one side of it.
    """
    seg = iq[: min(len(iq), 1 << 20)]
    f, p = signal.welch(seg, fs=fs, nperseg=4096, return_onesided=False)
    order = np.argsort(f)
    f, p = f[order], p[order]
    floor = np.median(p)
    excess = np.clip(p - 3.0 * floor, 0.0, None)
    excess[np.abs(f) > max_offset] = 0.0
    if excess.sum() <= 0:
        return 0.0
    return float((f * excess).sum() / excess.sum())


def fm_demodulate(iq: np.ndarray, fs: float, offset_hz: float = 0.0) -> np.ndarray:
    """IQ -> composite baseband (Hz of deviation), centred and IF-filtered."""
    x = iq.astype(np.complex64, copy=False)
    if offset_hz:
        x = x * np.exp(-2j * np.pi * offset_hz / fs * np.arange(len(x), dtype=np.float64)).astype(np.complex64)
    x = _lowpass_complex(x, fs, min(IF_CUTOFF_HZ, 0.42 * fs))
    d = np.angle(x[1:] * np.conj(x[:-1])).astype(np.float32) * (fs / (2 * np.pi))
    d -= np.median(d)
    return d


def _fold_profile(vs: np.ndarray, period: float, n_lines: int) -> np.ndarray:
    n_lines = int(min(n_lines, max(1, (len(vs) - 2 * period) // period)))
    pn = int(round(period))
    base = (np.arange(n_lines)[:, None] * period
            + np.arange(pn)[None, :] * (period / pn))
    vals = np.interp(base.ravel(), np.arange(len(vs)), vs).reshape(base.shape)
    return vals.mean(axis=0)


def _find_sync(profile: np.ndarray, period: float):
    """Polarity and leading-edge phase of the sync pulse from a folded profile.

    Folding many lines averages the picture away and leaves the one thing that
    repeats every line at the same place - the sync pulse. Returns
    (sign, edge_phase, tip, blank, contrast); sign is +1 if sync is already the
    low level, -1 if the signal must be inverted first.
    """
    pn = len(profile)
    best = None
    for sign in (1.0, -1.0):
        p = profile * sign
        med = np.median(p)
        tip_idx = int(np.argmin(p))
        amp = med - p[tip_idx]
        # Sync is narrow (~7% of the line). Reject wide extremes: they are
        # picture content, not sync.
        half = med - 0.5 * amp
        width = int(np.sum(p < half))
        if not (0.02 * pn <= width <= 0.16 * pn):
            continue
        # Prefer the deeper, narrower excursion.
        score = amp
        if best is None or score > best[0]:
            best = (score, sign, p, tip_idx)
    if best is None:
        return None
    _, sign, p, tip_idx = best
    # Blanking level: back porch, a little after the sync pulse.
    porch = np.array([(tip_idx + int(round(f * pn)) ) % pn for f in np.linspace(0.06, 0.10, 9)])
    blank = float(np.mean(p[porch]))
    tip = float(np.mean(p[np.array([(tip_idx + k) % pn for k in (-2, -1, 0, 1, 2)])]))
    mid = 0.5 * (blank + tip)
    # Leading (falling) edge: walk back from the tip until above mid.
    i = tip_idx
    for _ in range(pn):
        if p[(i - 1) % pn] > mid:
            break
        i = (i - 1) % pn
    a, b = p[(i - 1) % pn], p[i]
    frac = (a - mid) / (a - b) if a != b else 0.0
    edge = (i - 1 + frac) % pn
    contrast = (blank - tip) / (np.std(p) + 1e-9)
    return sign, float(edge), tip, blank, float(contrast)


def _track_lines(vs: np.ndarray, period: float, edge0: float, mid: float):
    """Flywheel line clock. Returns (edges, found_flags) for every line."""
    below = vs < mid
    falling = np.flatnonzero(below[1:] & ~below[:-1]) + 1
    n = len(vs)
    edges = []
    found = []
    errs = []
    e = float(edge0)
    p_est = period
    win = max(3.0, 0.07 * period)
    while e + 1.1 * period < n - 2:
        lo = np.searchsorted(falling, e - win)
        hi = np.searchsorted(falling, e + win)
        pos = None
        if hi > lo:
            cand = falling[lo:hi]
            j = int(cand[np.argmin(np.abs(cand - e))])
            a, b = vs[j - 1], vs[j]
            frac = (a - mid) / (a - b) if a != b else 0.0
            pos = (j - 1) + frac
        if pos is not None:
            err = pos - e
            errs.append(err)
            e = e + PLL_ALPHA * err
            p_est = float(np.clip(p_est + PLL_BETA * err,
                                  period * (1 - PLL_MAX_PERIOD_ERR),
                                  period * (1 + PLL_MAX_PERIOD_ERR)))
            edges.append(e)
            found.append(True)
        else:
            edges.append(e)
            found.append(False)
        e += p_est
    # How far the found edges scatter around where the clock expected them, as a
    # fraction of a line. Real sync edges fall in nearly the same place every
    # line; threshold crossings in noise are spread across the whole search
    # window. Skip the first quarter, while the clock is still settling.
    tail = np.array(errs[len(errs) // 4:]) if len(errs) >= 8 else np.array([period])
    jitter = float(np.std(tail) / period)
    return np.array(edges), np.array(found, dtype=bool), p_est, jitter


class AnalogVideoDecoder:
    """Decode one contiguous capture (or a few pushed back-to-back) into a picture.

    push() only accumulates; the (fairly heavy) DSP runs once, lazily, the
    first time a result is read. band_monitor decodes one capture per decoder,
    so this costs nothing extra there.
    """

    def __init__(self, sample_rate: float, standard: str = "PAL",
                 frame_width: int = None, frame_height: int = None,
                 resync_every_lines: int = 40, temporal_fields: int = 1,
                 offset_hz: float = None, colour: bool = True):
        if sample_rate < MIN_SAMPLE_RATE_FOR_VIDEO:
            raise ValueError(
                f"sample_rate {sample_rate/1e6:.1f} Msps is too low to resolve "
                f"an analog video line - need at least {MIN_SAMPLE_RATE_FOR_VIDEO/1e6:.0f} Msps")
        self.fs = float(sample_rate)
        self.standard = "NTSC" if str(standard).upper().startswith("NTSC") else "PAL"
        self.line_hz = PAL_LINE_HZ if self.standard == "PAL" else NTSC_LINE_HZ
        self.frame_height = int(frame_height or FIELD_LINES[self.standard])
        self.frame_width = int(frame_width or round(self.frame_height * 4 / 3))
        self.temporal_fields = max(1, int(temporal_fields))
        self.resync_every_lines = resync_every_lines  # kept for API compatibility
        self.offset_hz = offset_hz                    # None = estimate
        self.colour = bool(colour)

        self._chunks = []
        self._dirty = False
        self._frame = np.zeros((self.frame_height, self.frame_width), dtype=np.float32)
        self._uv = None            # (2, H, W) chroma for the current frame, or None
        self._lines_decoded = 0
        # Diagnostics, readable by the caller after a decode.
        self.colour_ok = False
        self.burst_ratio = 0.0
        self.measured_line_hz = 0.0
        self.sync_jitter = 1.0
        self.locked = False
        self.vsync_found = False
        self.fields_decoded = 0
        self.line_lock_fraction = 0.0
        self.sync_contrast = 0.0
        self.measured_offset_hz = 0.0

    # ------------------------------------------------------------------ API
    def push(self, iq: np.ndarray) -> None:
        if iq is None or len(iq) < 8:
            return
        self._chunks.append(np.asarray(iq).astype(np.complex64, copy=False))
        self._dirty = True

    @property
    def frame(self) -> np.ndarray:
        self._flush()
        return self._frame

    @property
    def lines_decoded(self) -> int:
        self._flush()
        return self._lines_decoded

    def frame_uint8(self) -> np.ndarray:
        f = self.frame
        lo, hi = np.percentile(f, 1), np.percentile(f, 99)
        if hi <= lo:
            return np.zeros_like(f, dtype=np.uint8)
        norm = np.clip((f - lo) / (hi - lo), 0.0, 1.0)
        return (norm * 255).astype(np.uint8)

    def frame_rgb_uint8(self, lo: float = None, hi: float = None) -> np.ndarray:
        """Current frame as (H, W, 3) uint8. Grey (R=G=B) when there is no
        usable colour burst. lo/hi pin the brightness range (see to_rgb)."""
        return to_rgb(self.frame, self._uv, lo, hi)

    def frame_png(self) -> bytes:
        self._flush()
        if self._uv is not None:
            img = Image.fromarray(self.frame_rgb_uint8(), mode="RGB")
        else:
            img = Image.fromarray(self.frame_uint8(), mode="L")
        buf = io.BytesIO()
        img.save(buf, format="PNG")
        return buf.getvalue()

    # ------------------------------------------------------------------ DSP
    def _flush(self) -> None:
        if not self._dirty:
            return
        self._dirty = False
        iq = self._chunks[0] if len(self._chunks) == 1 else np.concatenate(self._chunks)
        self._chunks = [iq]
        try:
            self._decode(iq)
        except Exception:
            self.locked = False
            raise

    def _decode(self, iq: np.ndarray) -> None:
        fs = self.fs
        off = self.offset_hz if self.offset_hz is not None else estimate_offset_hz(iq, fs)
        self.measured_offset_hz = off
        base = fm_demodulate(iq, fs, off)

        dec = max(1, int(round(fs / TARGET_BASE_RATE)))
        fb = fs / dec
        vd = _decimating_lowpass(base, fs, min(VIDEO_CUTOFF_HZ, 0.45 * fb), dec, taps=97)
        vs = _decimating_lowpass(base, fs, SYNC_CUTOFF_HZ, dec, taps=201)
        cb = None
        if self.colour:
            fsc = PAL_FSC_HZ if self.standard == "PAL" else NTSC_FSC_HZ
            if fsc < 0.48 * fs:
                # Mix the subcarrier down to 0 Hz, then low-pass: what is left is
                # the chroma phasor (U and V), everything else is rejected.
                ref = _subcarrier_reference(len(base), fs, fsc)
                cb = _decimating_lowpass(base * ref, fs, CHROMA_CUTOFF_HZ, dec, taps=201)
        del base

        period = fb / self.line_hz
        sync = _find_sync(_fold_profile(vs, period, FOLD_LINES), period)
        if sync is None:
            self.locked = False
            self.line_lock_fraction = 0.0
            self._fallback(vd, period)
            return
        sign, edge0, tip, blank, contrast = sync
        self.sync_contrast = contrast
        vs = vs * sign
        vd = vd * sign
        if cb is not None:
            cb = cb * sign        # inverting the composite inverts chroma phase too
        mid = 0.5 * (tip + blank)

        edges, found, p_est, jitter = _track_lines(vs, period, edge0, mid)
        if len(edges) < 8:
            self.locked = False
            self._fallback(vd, period)
            return
        self.line_lock_fraction = float(found.mean())
        self.sync_jitter = jitter
        self.locked = self.line_lock_fraction > 0.6 and jitter < MAX_SYNC_JITTER
        # The line clock converges on the transmitter's real line rate. PAL and
        # NTSC differ by only 0.7%, close enough that a PAL signal still LOCKS
        # when decoded as NTSC, so lock alone cannot tell them apart - this can.
        self.measured_line_hz = float(fb / p_est)

        # --- resample every line: sync tip, back porch, active picture --------
        idx = np.arange(len(vd), dtype=np.float64)

        def take(a, b, count, src=None):
            src = vd if src is None else src
            pos = edges[:, None] + (a + (b - a) * np.arange(count) / max(1, count - 1))[None, :] * period
            flat = pos.ravel()
            if np.iscomplexobj(src):
                out = np.interp(flat, idx, src.real) + 1j * np.interp(flat, idx, src.imag)
            else:
                out = np.interp(flat, idx, src)
            return out.reshape(len(edges), count)

        tips = take(TIP_A, TIP_B, 6).mean(axis=1)
        porch = take(PORCH_A, PORCH_B, 8).mean(axis=1)
        active = take(ACTIVE_A, ACTIVE_B, self.frame_width)
        sync_amp = float(np.median(porch - tips))
        if sync_amp <= 0:
            self.locked = False
            self._fallback(vd, period)
            return
        luma = (active - porch[:, None]) / sync_amp
        self._lines_decoded = len(edges)
        uv_lines = self._decode_chroma(cb, take, sync_amp, len(edges)) if cb is not None else None

        # --- vertical sync: lines dominated by sync-level (broad pulses) ------
        cs = np.concatenate([[0], np.cumsum(vs < mid)])
        a = np.clip(edges.astype(np.int64), 0, len(vs) - 1)
        b = np.clip((edges + period).astype(np.int64), 0, len(vs))
        coverage = (cs[b] - cs[a]) / np.maximum(b - a, 1)
        broad = np.flatnonzero(coverage > BROAD_PULSE_COVERAGE)
        group_ends = []
        if len(broad):
            splits = np.flatnonzero(np.diff(broad) > 1)
            starts = np.concatenate([[0], splits + 1])
            ends = np.concatenate([splits, [len(broad) - 1]])
            for s, e in zip(starts, ends):
                if broad[e] - broad[s] >= 1:          # >= 2 lines: a real vsync
                    group_ends.append(int(broad[e]))

        skip = VBI_SKIP[self.standard]
        starts_ = []
        H = self.frame_height
        for g, gnext in zip(group_ends, group_ends[1:]):
            first = g + 1 + skip
            if gnext - first >= H * 0.9 and first + H <= len(luma):
                starts_.append(first)
            elif first + H <= len(luma) and gnext - g > H:
                starts_.append(first)
        # Last field may run off the end of the capture with no closing vsync.
        if group_ends:
            first = group_ends[-1] + 1 + skip
            if first + H <= len(luma):
                starts_.append(first)

        if not self.locked:
            # Noise can produce a broad-pulse look-alike; without a real line
            # lock there is no picture to split into fields.
            starts_ = []
        self.fields_decoded = len(starts_)
        self.vsync_found = len(starts_) > 0
        self._uv = None
        # Kept so per-field frames (for recording) can be built on demand.
        self._luma_lines = luma
        self._uv_lines = uv_lines
        self._field_starts = starts_
        self._edge_times = edges / fb          # seconds from the start of this capture
        if starts_:
            self._frame, self._uv = self._build_frame(starts_[-self.temporal_fields:])
        else:
            self._roll(luma, uv_lines)

    def _build_frame(self, starts):
        """Average the given fields into one picture: (luma, uv or None)."""
        H = self.frame_height
        y = np.mean([self._luma_lines[s:s + H] for s in starts], axis=0).astype(np.float32)
        if self._uv_lines is None:
            return y, None
        uv = np.mean([self._uv_lines[:, s:s + H] for s in starts], axis=0)
        # Same job as a PAL delay line: chroma is far noisier than luma and
        # varies slowly down the picture, so blur it vertically.
        k = np.array([0.25, 0.5, 0.25], dtype=np.float32)
        pad = np.pad(uv, ((0, 0), (1, 1), (0, 0)), mode="edge")
        uv = k[0] * pad[:, :-2] + k[1] * pad[:, 1:-1] + k[2] * pad[:, 2:]
        return y, uv.astype(np.float32)

    def field_frames(self):
        """Every field in this capture as its own picture, with its time.

        Returns [(seconds_from_capture_start, luma, uv_or_None), ...]. This is
        what recording uses: a capture holds ~4-5 fields (a PAL field is 20 ms),
        so recording them all gives real motion instead of one still per
        capture. Each picture is the average of the last `temporal_fields`
        fields, exactly as the live view is.
        """
        self._flush()
        out = []
        starts = getattr(self, "_field_starts", None) if self.vsync_found else None
        if not starts:
            return out
        for i, s in enumerate(starts):
            use = starts[max(0, i - self.temporal_fields + 1): i + 1]
            y, uv = self._build_frame(use)
            out.append((float(self._edge_times[min(s, len(self._edge_times) - 1)]), y, uv))
        return out

    def norm_range(self):
        """(lo, hi) brightness range of the current picture, for stable scaling."""
        f = self.frame
        return float(np.percentile(f, 1)), float(np.percentile(f, 99))

    def _decode_chroma(self, cb: np.ndarray, take, sync_amp: float, n_lines: int):
        """Recover U and V for every line, or None if there is no usable burst.

        Returns an array shaped (2, n_lines, frame_width).

        Per line: the colour burst (a few cycles of the bare subcarrier that
        follow sync) tells us the subcarrier's phase, so the reference is
        re-locked on every line. On PAL the burst phase swings +/-45 degrees
        from line to line (that is how PAL flips the V sign); summing an even
        number of lines cancels the swing and leaves the -U axis, and the
        sign of each line's own swing says which way V points on that line.
        """
        ba, bb = BURST_WINDOW[self.standard]
        burst = take(ba, bb, 8, src=cb).mean(axis=1)
        # Noise reference: the sync tip carries no subcarrier at all, so
        # whatever chroma energy is there is noise.
        noise = take(TIP_A, TIP_B, 8, src=cb).mean(axis=1)
        b_mag = float(np.median(np.abs(burst)))
        n_mag = float(np.median(np.abs(noise))) + 1e-9
        self.burst_ratio = b_mag / n_mag
        self.colour_ok = self.burst_ratio >= COLOUR_KILL_RATIO
        if not self.colour_ok:
            return None

        w = BURST_AVG_LINES
        summed = signal.oaconvolve(burst, np.ones(w), mode="same")
        ref = np.angle(summed)                      # direction of -U on every line
        rot = np.exp(-1j * ref)
        if self.standard == "PAL":
            sgn = np.where((burst * rot).imag >= 0, 1.0, -1.0)
        else:
            sgn = -np.ones(n_lines)                 # NTSC never switches V

        c = take(ACTIVE_A, ACTIVE_B, self.frame_width, src=cb) * rot[:, None]
        u = -c.real
        v = sgn[:, None] * c.imag

        # Saturation control from the burst, exactly as a TV's ACC does it: the
        # burst has a known amplitude, so scale chroma until it matches. The
        # result is in the same units as `luma` (sync pulse = 1, white = 2.5).
        # The two factors of 2 (mixing to baseband halves a sinusoid's amplitude;
        # amplitude is twice the phasor) cancel, leaving one ratio.
        k = BURST_PEAK_WHITE * 2.5 / b_mag
        return (np.stack([u, v]) * k).astype(np.float32)

    def _roll(self, luma: np.ndarray, uv_lines: np.ndarray = None) -> None:
        """No vertical sync: keep the most recent lines in a cyclic buffer."""
        H = self.frame_height
        n = len(luma)
        frame = np.zeros((H, self.frame_width), dtype=np.float32)
        start = max(0, n - H)
        rows = np.arange(start, n) % H
        frame[rows] = luma[start:n]
        self._frame = frame
        self._uv = None
        if uv_lines is not None:
            uv = np.zeros((2, H, self.frame_width), dtype=np.float32)
            uv[:, rows] = uv_lines[:, start:n]
            self._uv = uv

    def _fallback(self, vd: np.ndarray, period: float) -> None:
        """Could not find sync at all: lay lines down at the nominal period so
        the caller still gets an image (it will not be a stable picture)."""
        n = int(len(vd) // period) - 1
        if n < 4:
            return
        idx = np.arange(len(vd), dtype=np.float64)
        pos = (np.arange(n)[:, None] * period
               + (ACTIVE_A + (ACTIVE_B - ACTIVE_A) * np.arange(self.frame_width) / (self.frame_width - 1))[None, :] * period)
        lines = np.interp(pos.ravel(), idx, vd).reshape(n, self.frame_width)
        self._lines_decoded = n
        self._roll(lines)
