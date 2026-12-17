"""
sim.py

A simulated HackRF, so the whole viewer can be run and tested with no hardware
(`python fpv_viewer.py --simulate`).

It does not fake the decoder's output; it generates the RADIO SIGNAL a real
analog FPV transmitter would put out - FM-modulated PAL composite video with
sync pulses, vertical blanking with broad sync pulses, a colour burst and
V-switching chroma - and the real decoder has to recover the picture from it.
The picture is colour bars, a grey ramp and a box that moves, so motion and
colour are both visible.
"""

import time

import numpy as np

PAL_LINE_HZ = 15625.0
FSC = 4433618.75
LINES_PER_FIELD = 312
FIRST_PICTURE_LINE = 23        # matches the decoder's vertical-blanking skip
PICTURE_LINES = 288

# 75% colour bars: white yellow cyan green magenta red blue black
_BARS = np.array([
    (0.75, 0.75, 0.75), (0.75, 0.75, 0.0), (0.0, 0.75, 0.75), (0.0, 0.75, 0.0),
    (0.75, 0.0, 0.75), (0.75, 0.0, 0.0), (0.0, 0.0, 0.75), (0.0, 0.0, 0.0),
], dtype=np.float64)


class SimSource:
    def __init__(self, sample_rate: float = 20e6, video_mhz=(5806.0,), other_mhz=(5745.0,),
                 carrier_offset_hz: float = 1.5e6, deviation_hz: float = 4e6, seed: int = 1,
                 realtime: bool = True):
        self.fs = float(sample_rate)
        self.video_mhz = tuple(video_mhz)
        self.other_mhz = tuple(other_mhz)
        self.carrier_offset_hz = carrier_offset_hz
        self.deviation_hz = deviation_hz
        self.realtime = realtime
        self._rng = np.random.default_rng(seed)
        self._t0 = time.time()
        self._W = int(round(self.fs / PAL_LINE_HZ))         # samples per line (1280 at 20 Msps)
        self._build_line_templates()

    # ------------------------------------------------------------- the picture
    def _build_line_templates(self) -> None:
        """Everything about a line that does not change from line to line.

        The scene is generated a LINE at a time (a 2-D array of lines x samples)
        rather than sample by sample: building it per sample took ~570 ms for a
        100 ms window - slower than real time, which made the simulated view
        crawl - and this is ~5x faster.
        """
        W = self._W
        ph = np.arange(W) / W
        self._sync_m = ph < 0.075
        self._burst_m = (ph >= 0.0875) & (ph < 0.1227)
        self._act_m = (ph >= 0.17) & (ph < 0.965)
        vs_low = (ph < 0.427) | ((ph >= 0.5) & (ph < 0.927))       # broad pulses
        self._t_norm = np.where(self._sync_m, -0.3, 0.0).astype(np.float32)
        self._t_vs = np.where(vs_low, -0.3, 0.0).astype(np.float32)
        self._x = np.clip((ph[self._act_m] - 0.17) / 0.795, 0.0, 1.0)

        def yuv(rgb):
            y = rgb @ np.array([0.299, 0.587, 0.114])
            return np.stack([y, 0.492 * (rgb[:, 2] - y), 0.877 * (rgb[:, 0] - y)]).astype(np.float32)
        bars = _BARS[np.clip((self._x * 8).astype(int), 0, 7)]
        ramp = np.repeat(self._x[:, None], 3, axis=1)
        self._yuv_bars, self._yuv_ramp = yuv(bars), yuv(ramp)

    def _carrier(self, lines, cols):
        """sin/cos of the colour subcarrier at the given (lines x columns) samples."""
        step = 2 * np.pi * FSC / self.fs
        ang = (step * (lines[:, None] * self._W + cols[None, :]).astype(np.float64)) % (2 * np.pi)
        return np.sin(ang).astype(np.float32), np.cos(ang).astype(np.float32)

    def _composite(self, i0: int, n: int) -> np.ndarray:
        W = self._W
        line0, off = divmod(int(i0), W)
        nl = (off + n + W - 1) // W
        lines = line0 + np.arange(nl)
        fl = lines % LINES_PER_FIELD
        fno = lines // LINES_PER_FIELD
        s = np.where(lines % 2 == 0, 1.0, -1.0).astype(np.float32)[:, None]     # PAL V switch

        comp = np.tile(self._t_norm, (nl, 1))
        vs_rows = fl < 3
        comp[vs_rows] = self._t_vs

        bcols = np.flatnonzero(self._burst_m)
        bs, bc = self._carrier(lines, bcols)
        burst = 0.15 * (-bs + s * bc) / np.sqrt(2)
        burst[vs_rows] = 0.0
        comp[:, bcols] = burst

        pic = (fl >= FIRST_PICTURE_LINE) & (fl < FIRST_PICTURE_LINE + PICTURE_LINES)
        if pic.any():
            rows = np.flatnonzero(pic)
            r = fl[rows] - FIRST_PICTURE_LINE
            acols = np.flatnonzero(self._act_m)
            asin, acos = self._carrier(lines[rows], acols)
            top = (r < 190)[:, None]
            yuv = np.where(top[None], self._yuv_bars[:, None, :], self._yuv_ramp[:, None, :])
            Y, U, V = yuv[0].copy(), yuv[1].copy(), yuv[2].copy()
            box_x = (fno[rows] % 50) / 50.0                        # one sweep per second
            box = (np.abs(self._x[None, :] - box_x[:, None]) < 0.06) & ((r >= 205) & (r < 265))[:, None]
            Y[box], U[box], V[box] = 1.0, 0.0, 0.0
            comp[np.ix_(rows, acols)] = 0.7 * (Y + U * asin + s[rows] * V * acos)
        return comp.ravel()[off:off + n]

    # ---------------------------------------------------------------- the radio
    def _noise(self, n: int) -> np.ndarray:
        z = np.empty(n, dtype=np.complex64)
        z.real = self._rng.standard_normal(n, dtype=np.float32)
        z.imag = self._rng.standard_normal(n, dtype=np.float32)
        return z

    def capture(self, freq_hz: float, num_samples: int, lna_gain: int, vga_gain: int) -> np.ndarray:
        """Like hackrf.capture(): int8-scaled complex samples, and it takes real time."""
        t_start = time.time()
        fs = self.fs
        gain = 10 ** ((lna_gain + vga_gain - 48) / 20.0)
        mhz = freq_hz / 1e6
        on_video = any(abs(mhz - f) < 8.0 for f in self.video_mhz)
        n = int(num_samples)
        if on_video:
            i0 = int((t_start - self._t0) * fs)
            comp = self._composite(i0, n)
            t = np.arange(n) / fs
            phase = 2 * np.pi * (self.deviation_hz * np.cumsum(comp, dtype=np.float64) / fs
                                 + self.carrier_offset_hz * t)
            sig = 20.0 * gain * np.exp(1j * phase)
            sig = sig + 1.2 * gain * self._noise(n)
        else:
            level = 9.0 if any(abs(mhz - f) < 8.0 for f in self.other_mhz) else 1.2
            sig = level * gain * self._noise(n)
        iq = np.clip(np.round(sig.real), -127, 127) + 1j * np.clip(np.round(sig.imag), -127, 127)
        iq = iq - iq.mean()
        if self.realtime:      # a real capture takes as long as the signal lasts, plus start-up
            time.sleep(max(0.0, n / fs + 0.07 - (time.time() - t_start)))
        return iq.astype(np.complex64)

    def sweep(self, start_mhz: int, end_mhz: int) -> dict:
        freqs = np.arange(start_mhz, end_mhz + 1, 1.0)
        db = -78 + 1.5 * self._rng.standard_normal(len(freqs))
        for f0, boost, width in [(f, 32.0, 9.0) for f in self.video_mhz] + \
                                [(f, 16.0, 10.0) for f in self.other_mhz]:
            db += boost * np.clip(1 - np.abs(freqs - f0) / width, 0, 1)
        if self.realtime:
            time.sleep(0.8)
        return {round(float(f), 1): float(d) for f, d in zip(freqs, db)}
