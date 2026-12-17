"""
session.py

The one object that owns the radio.

Everything that touches the HackRF happens on a single worker thread, so a scan,
a live view and a recording can never fight over the device. The web server
only sends it commands and reads its status.

LIVE VIEW PIPELINE
------------------
The radio is captured in short windows (100 ms) - a window costs ~70 ms to start
- and each is decoded independently: the decoder re-acquires line lock in every
window, which is honest about the gap between captures. Three things keep it
smooth:

  * one capture is always in flight while the previous one is being decoded,
    so the radio records during the decode instead of sitting idle;
  * up to three windows are decoded at once on worker threads (numpy/scipy
    release the GIL in the heavy steps), because a window takes ~0.3 s to
    decode but only 0.1 s to capture;
  * results are published strictly in capture order.

While recording, windows are longer (250 ms) so less of the video falls in the
gaps between captures, and every field of every window is written (see
recorder.py), not just the last one.
"""

import collections
import concurrent.futures
import io
import os
import queue
import threading
import time

import numpy as np
from PIL import Image

from . import channels, hackrf, recorder, scanner
from .sim import SimSource
from .video import AnalogVideoDecoder, standard_from_line_rate, to_rgb

SAMPLE_RATE = 20_000_000          # the HackRF maximum; analog FPV is ~18 MHz wide
LIVE_WINDOW = 2_000_000           # 100 ms
REC_WINDOW = 5_000_000            # 250 ms
START_LNA, START_VGA = 24, 24     # measured: ~21 ADC counts RMS on a strong signal, no clipping
TARGET_RMS = (12.0, 60.0)         # 8-bit counts; below = too quiet, above = near clipping
CLIP_LIMIT = 0.005
TEMPORAL_FIELDS = 2
OFFSET_REFRESH = 40               # re-measure where the signal sits every N windows
MAX_INFLIGHT = 3
NORM_ALPHA = 0.25                 # smoothing of the brightness range between windows
MAX_CAPTURE_FAILURES = 4
FPS_WINDOW_S = 3.0

SCAN_PRESETS = {
    "fpv58": (5645, 5945, "5.8 GHz FPV band"),
    "wide": (5300, 5950, "5.3 - 5.95 GHz (includes low-race)"),
}


def _jpeg(rgb: np.ndarray, quality: int = 90) -> bytes:
    buf = io.BytesIO()
    Image.fromarray(rgb).save(buf, format="JPEG", quality=quality)
    return buf.getvalue()


class Viewer:
    def __init__(self, captures_dir: str, serial: str = None, simulate: bool = False,
                 record_fps: int = 25, snapshot_scale: int = 2):
        self.captures_dir = os.path.abspath(captures_dir)
        self.simulate = simulate
        self.record_fps = record_fps
        self.snapshot_scale = snapshot_scale
        self._requested_serial = serial
        self._sim = SimSource(SAMPLE_RATE) if simulate else None

        self._lock = threading.RLock()
        self._cmds = queue.Queue()
        self._thread = None
        self._quit = False

        self.device = {"ok": False, "simulate": simulate, "serial": None, "serials": [],
                       "error": None, "hint": None}
        self._mode = "idle"

        # live view
        self._session = 0
        self._freq_mhz = None
        self._channel = None
        self._std_setting = "auto"
        self._std_resolved = None
        self._auto_gain = True
        self._lna, self._vga = START_LNA, START_VGA
        self._offset_hz = None
        self._cycles = 0
        self._norm = None
        self._fps = 0.0
        self._last_publish = None
        self._pub_times = collections.deque()
        self._watch = self._blank_watch()
        self._jpeg = None
        self._seq = 0
        self._last_rgb = None
        self._pending = None
        self._inflight = collections.deque()
        self._failures = 0
        self._capture_pool = concurrent.futures.ThreadPoolExecutor(max_workers=1)
        self._decode_pool = concurrent.futures.ThreadPoolExecutor(max_workers=MAX_INFLIGHT)

        # recording
        self._rec = None
        self._rec_info = {"active": False}
        self._last_recording = None

        # scan
        self._scan = {"running": False, "message": "", "progress": 0, "total": 0,
                      "results": [], "preset": "fpv58", "error": None, "done": False}
        self._scan_cancel = False

    # ------------------------------------------------------------------ setup
    @staticmethod
    def _blank_watch():
        return {"active": False, "freq_mhz": None, "channel": None, "standard": None,
                "locked": False, "vsync": False, "colour": False, "fps": 0.0, "decode_ms": 0,
                "offset_mhz": 0.0, "adc_rms": 0.0, "lna": START_LNA, "vga": START_VGA,
                "auto_gain": True, "line_hz": 0.0, "error": None}

    def check_device(self) -> dict:
        """(Re)detect the radio. Safe to call any time the radio is not in use."""
        if self.simulate:
            dev = {"ok": True, "simulate": True, "serial": "SIMULATED", "serials": ["SIMULATED"],
                   "error": None, "hint": None}
        else:
            dev = {"ok": False, "simulate": False, "serial": None, "serials": [], "error": None, "hint": None}
            missing = hackrf.missing_tools()
            if missing:
                dev["error"] = "HackRF tools not found: " + ", ".join(missing)
                dev["hint"] = hackrf.install_hint()
            else:
                try:
                    serials = hackrf.list_serials()
                except hackrf.HackRFError as exc:
                    dev["error"] = str(exc)
                    serials = []
                dev["serials"] = serials
                if not serials and not dev["error"]:
                    dev["error"] = "No HackRF detected. Plug it in (use a USB 2.0+ port or a powered hub)."
                    dev["hint"] = "If it is plugged in and still not found, another program may be using it."
                elif serials:
                    want = self._requested_serial
                    if want and not any(s.endswith(want) or s == want for s in serials):
                        dev["error"] = f"The requested serial {want} is not connected. Connected: {', '.join(serials)}"
                    else:
                        dev["serial"] = next((s for s in serials if want and (s.endswith(want) or s == want)), serials[0])
                        dev["ok"] = True
        with self._lock:
            self.device = dev
        return dev

    def start(self) -> None:
        os.makedirs(self.captures_dir, exist_ok=True)
        self.check_device()
        self._thread = threading.Thread(target=self._run, name="fpv-viewer", daemon=True)
        self._thread.start()

    def shutdown(self) -> None:
        try:
            self.stop_recording()
        except Exception:
            pass
        self._quit = True
        self._cmds.put(("quit",))
        if self._thread:
            self._thread.join(timeout=15)

    # ------------------------------------------------------------- public API
    def scan(self, preset: str = "fpv58") -> None:
        if preset not in SCAN_PRESETS:
            raise ValueError(f"unknown scan preset {preset!r}")
        self._require_device()
        with self._lock:
            if self._scan["running"]:
                raise RuntimeError("a scan is already running")
            self._scan = {"running": True, "message": "Starting...", "progress": 0, "total": 0,
                          "results": [], "preset": preset, "error": None, "done": False}
            self._scan_cancel = False
        self._cmds.put(("scan", preset))

    def watch(self, freq_mhz: float, standard: str = "auto", auto_gain: bool = True,
              lna: int = None, vga: int = None) -> None:
        self._require_device()
        freq_mhz = float(freq_mhz)
        if not (1.0 <= freq_mhz <= 6000.0):
            raise ValueError("frequency must be between 1 and 6000 MHz (the HackRF's range)")
        standard = str(standard or "auto").lower()
        if standard not in ("auto", "pal", "ntsc"):
            raise ValueError("standard must be auto, pal or ntsc")
        self._cmds.put(("watch", freq_mhz, standard, bool(auto_gain), lna, vga))

    def stop(self) -> None:
        with self._lock:
            self._scan_cancel = True
        self._cmds.put(("stop",))

    def set_gain(self, auto: bool, lna: int = None, vga: int = None) -> None:
        with self._lock:
            self._auto_gain = bool(auto)
            if lna is not None:
                self._lna = int(max(0, min(40, round(int(lna) / 8) * 8)))
            if vga is not None:
                self._vga = int(max(0, min(62, round(int(vga) / 2) * 2)))

    def get_frame(self):
        with self._lock:
            return self._jpeg, self._seq

    def snapshot(self) -> dict:
        with self._lock:
            rgb, freq, ch = self._last_rgb, self._freq_mhz, self._channel
        if rgb is None:
            raise RuntimeError("There is no picture to save yet - start watching a channel first.")
        path = recorder.save_snapshot(rgb, self.captures_dir, freq, ch, self.snapshot_scale)
        return {"name": os.path.basename(path), "path": path}

    def start_recording(self) -> dict:
        with self._lock:
            if self._mode != "watching" or not self._watch["active"]:
                raise RuntimeError("Start watching a channel before recording.")
            if self._rec is not None:
                raise RuntimeError("Already recording.")
            freq, ch = self._freq_mhz, self._channel
            name = recorder.make_name("rec", freq, ch, ".mp4")
            rec = recorder.Recorder(os.path.join(self.captures_dir, name), fps=self.record_fps,
                                    scale=self.snapshot_scale)
            rec.start()                      # raises RecorderError if imageio is missing
            self._rec = rec
            self._rec_info = {"active": True, "name": name, "started": time.time()}
        return {"name": name}

    def stop_recording(self) -> dict:
        """Finish the recording and return its stats. Safe to call from any thread."""
        if threading.current_thread() is self._thread:
            return self._finish_recording()
        with self._lock:
            if self._rec is None:
                return {}
        done, box = threading.Event(), {}
        self._cmds.put(("stop_rec", done, box))
        done.wait(timeout=45)
        return box.get("stats", {})

    def _finish_recording(self) -> dict:
        """Worker thread only. Decode-and-publish every window still in the
        pipeline BEFORE closing the file: about a second of video is always in
        flight, and closing straight away silently threw that tail away."""
        while self._inflight:
            self._publish(self._inflight.popleft())
        with self._lock:
            rec, self._rec = self._rec, None
            self._rec_info = {"active": False}
        if rec is None:
            return {}
        stats = rec.stop()
        stats["name"] = os.path.basename(rec.path)
        with self._lock:
            self._last_recording = stats
        return stats

    def status(self) -> dict:
        with self._lock:
            rec = self._rec
            rec_status = {"active": False}
            if rec is not None:
                s = rec.stats()
                rec_status = {"active": True, "name": self._rec_info.get("name"),
                              "elapsed_s": round(time.time() - self._rec_info.get("started", time.time()), 1),
                              "frames": s["frames_written"], "size_bytes": s["size_bytes"],
                              "error": s["error"]}
            watch = dict(self._watch)
            watch["fps"] = round(self._fps, 1)
            return {
                "device": dict(self.device),
                "mode": self._mode,
                "watch": watch,
                "scan": dict(self._scan, results=list(self._scan["results"])),
                "record": rec_status,
                "last_recording": self._last_recording,
                "captures_dir": self.captures_dir,
                "simulate": self.simulate,
            }

    @property
    def mode(self) -> str:
        return self._mode

    def _require_device(self):
        if not self.device.get("ok"):
            raise RuntimeError(self.device.get("error") or "No HackRF available.")

    # ----------------------------------------------------------- worker thread
    def _run(self) -> None:
        while not self._quit:
            try:
                cmd = self._cmds.get(timeout=0.1 if self._mode != "watching" else 0.0)
            except queue.Empty:
                cmd = None
            try:
                if cmd is not None:
                    if cmd[0] == "quit":
                        break
                    self._handle(cmd)
                if self._mode == "watching":
                    self._watch_cycle()
            except Exception as exc:           # never let the worker die silently
                self._fail_watch(f"{type(exc).__name__}: {exc}")
        self._end_watch()

    def _handle(self, cmd) -> None:
        kind = cmd[0]
        if kind == "stop":
            self._end_watch()
        elif kind == "watch":
            self._begin_watch(*cmd[1:])
        elif kind == "scan":
            self._end_watch()
            self._do_scan(cmd[1])
        elif kind == "stop_rec":
            cmd[2]["stats"] = self._finish_recording()
            cmd[1].set()

    # ------------------------------------------------------------ radio access
    def _capture(self, freq_hz: float, n: int, lna: int, vga: int):
        """(iq, wall-clock time the capture finished)."""
        if self.simulate:
            iq = self._sim.capture(freq_hz, n, lna, vga)
        else:
            iq = hackrf.capture(freq_hz, SAMPLE_RATE, n, lna, vga, self.device.get("serial"))
        return iq, time.time()

    # ------------------------------------------------------------- live viewing
    def _begin_watch(self, freq_mhz, standard, auto_gain, lna, vga) -> None:
        self._end_watch(keep_frame=True)
        ch = channels.nearest(freq_mhz, 1.0)
        with self._lock:
            self._session += 1
            self._mode = "watching"
            self._freq_mhz = freq_mhz
            self._channel = ch["name"] if ch else None
            self._std_setting = standard
            self._std_resolved = None if standard == "auto" else standard.upper()
            self._auto_gain = auto_gain
            self._lna = int(lna) if lna is not None else START_LNA
            self._vga = int(vga) if vga is not None else START_VGA
            self._offset_hz = None
            self._cycles = 0
            self._norm = None
            self._fps = 0.0
            self._last_publish = None
            self._pub_times.clear()
            self._failures = 0
            self._jpeg, self._last_rgb = None, None
            self._seq += 1
            self._watch = dict(self._blank_watch(), active=True, freq_mhz=freq_mhz,
                               channel=self._channel, standard=self._std_resolved,
                               lna=self._lna, vga=self._vga, auto_gain=auto_gain)

    def _end_watch(self, keep_frame: bool = False, error: str = None) -> None:
        if self._rec is not None:
            self._finish_recording()
        pending, self._pending = self._pending, None
        self._inflight.clear()
        if pending is not None:
            try:
                pending[0].result(timeout=15)
            except Exception:
                pass
        with self._lock:
            was_watching = self._mode == "watching"
            if self._mode == "watching":
                self._mode = "idle"
            self._watch = dict(self._blank_watch(), error=error)
            self._fps = 0.0
            if was_watching and not keep_frame:
                self._session += 1
                self._seq += 1

    def _fail_watch(self, message: str) -> None:
        if self._mode == "watching":
            self._end_watch(error=message)
        else:
            with self._lock:
                self._watch = dict(self._watch, error=message)

    def _window(self) -> int:
        return REC_WINDOW if self._rec is not None else LIVE_WINDOW

    def _watch_cycle(self) -> None:
        freq_hz = self._freq_mhz * 1e6
        try:
            pending = self._pending
            if pending is None:
                pending = (self._capture_pool.submit(self._capture, freq_hz, self._window(),
                                                      self._lna, self._vga), self._window())
            iq, t_end = pending[0].result()
            n_cap = pending[1]
            self._failures = 0
        except hackrf.HackRFError as exc:
            self._pending = None
            self._failures += 1
            with self._lock:
                self._watch = dict(self._watch, error=str(exc))
            if self._failures >= MAX_CAPTURE_FAILURES:
                self._end_watch(error=str(exc))
            else:
                time.sleep(0.5)
            return
        # Start the next capture immediately so the radio records during decode.
        self._pending = (self._capture_pool.submit(self._capture, freq_hz, self._window(),
                                                    self._lna, self._vga), self._window())

        rms = float(np.sqrt(np.mean(iq.real ** 2 + iq.imag ** 2) / 2.0))
        clip = float(np.mean((np.abs(iq.real) >= 126) | (np.abs(iq.imag) >= 126)))
        lna_used, vga_used = self._lna, self._vga
        if self._auto_gain:
            self._step_gain(rms, clip)

        remeasure = self._offset_hz is None or self._cycles % OFFSET_REFRESH == 0
        self._cycles += 1
        fut = self._decode_pool.submit(
            self._decode_job, iq, t_end, n_cap, None if remeasure else self._offset_hz,
            self._std_resolved or "PAL", self._rec is not None, self._norm)
        self._inflight.append((fut, remeasure, rms, lna_used, vga_used, self._session))
        while self._inflight and (self._inflight[0][0].done() or len(self._inflight) >= MAX_INFLIGHT):
            self._publish(self._inflight.popleft())

    def _step_gain(self, rms: float, clip: float) -> None:
        with self._lock:
            if clip > CLIP_LIMIT or rms > TARGET_RMS[1]:
                if self._vga > 6:
                    self._vga -= 6
                elif self._lna > 0:
                    self._lna -= 8
                    self._vga = 24
            elif rms < TARGET_RMS[0]:
                if self._vga < 46:
                    self._vga += 6
                elif self._lna < 40:
                    self._lna += 8
                    self._vga = 30

    def _decode_job(self, iq, t_end, n_cap, offset_hz, std, want_frames, norm) -> dict:
        """Decode one window. Runs on a worker thread; touches no shared state."""
        t0 = time.time()
        d = AnalogVideoDecoder(SAMPLE_RATE, std, temporal_fields=TEMPORAL_FIELDS, offset_hz=offset_hz)
        d.push(iq)
        _ = d.frame
        resolved = None
        if self._std_setting == "auto" and self._std_resolved is None and d.locked:
            resolved = standard_from_line_rate(d.measured_line_hz)
            if resolved != std:
                d = AnalogVideoDecoder(SAMPLE_RATE, resolved, temporal_fields=TEMPORAL_FIELDS,
                                       offset_hz=offset_hz)
                d.push(iq)
                _ = d.frame
        own = d.norm_range() if d.vsync_found else None
        use = norm if norm is not None else own
        lo, hi = use if use else (None, None)
        rgb = d.frame_rgb_uint8(lo, hi)
        frames = []
        if want_frames and d.vsync_found:
            t_start = t_end - n_cap / SAMPLE_RATE
            frames = [(t_start + t_off, to_rgb(y, uv, lo, hi)) for t_off, y, uv in d.field_frames()]
        return {"rgb": rgb, "frames": frames, "decode_s": time.time() - t0, "locked": d.locked,
                "vsync": d.vsync_found, "colour": d.colour_ok, "line_hz": d.measured_line_hz,
                "offset_hz": d.measured_offset_hz, "norm": own, "resolved": resolved}

    def _publish(self, item) -> None:
        fut, remeasured, rms, lna, vga, session = item
        if session != self._session:
            return
        try:
            r = fut.result()
        except Exception as exc:
            with self._lock:
                self._watch = dict(self._watch, error=f"{type(exc).__name__}: {exc}")
            return
        if remeasured and r["locked"]:
            self._offset_hz = r["offset_hz"]
        if r["resolved"] and self._std_resolved is None:
            self._std_resolved = r["resolved"]
        now = time.time()
        with self._lock:
            if r["vsync"] or self._jpeg is None:
                self._jpeg = _jpeg(r["rgb"])
                self._last_rgb = r["rgb"]
                self._seq += 1
                # Frames per second over the last few seconds. (Not 1 / the gap
                # since the previous frame: when several windows finish together
                # that gap is milliseconds and the reading goes absurd.)
                self._pub_times.append(now)
                while self._pub_times and now - self._pub_times[0] > FPS_WINDOW_S:
                    self._pub_times.popleft()
                if len(self._pub_times) >= 2:
                    span = self._pub_times[-1] - self._pub_times[0]
                    self._fps = (len(self._pub_times) - 1) / span if span > 0 else 0.0
                self._last_publish = now
            if r["norm"] is not None:
                lo, hi = r["norm"]
                if self._norm is None:
                    self._norm = (lo, hi)
                else:
                    a = NORM_ALPHA
                    self._norm = ((1 - a) * self._norm[0] + a * lo, (1 - a) * self._norm[1] + a * hi)
            rec = self._rec
            self._watch = dict(
                self._watch, active=True, error=None, locked=r["locked"], vsync=r["vsync"],
                colour=r["colour"], decode_ms=round(r["decode_s"] * 1000), line_hz=round(r["line_hz"], 1),
                offset_mhz=round(r["offset_hz"] / 1e6, 2), adc_rms=round(rms, 1), lna=lna, vga=vga,
                auto_gain=self._auto_gain, standard=self._std_resolved)
        if rec is not None:
            for t, frame in r["frames"]:
                rec.push(t, frame)

    # ----------------------------------------------------------------- scanning
    def _probe_gain(self, freq_hz: float):
        lna, vga = START_LNA, START_VGA
        for _ in range(3):
            iq, _t = self._capture(freq_hz, 1_000_000, lna, vga)
            rms = float(np.sqrt(np.mean(iq.real ** 2 + iq.imag ** 2) / 2.0))
            clip = float(np.mean((np.abs(iq.real) >= 126) | (np.abs(iq.imag) >= 126)))
            if clip > CLIP_LIMIT or rms > TARGET_RMS[1]:
                vga = max(0, vga - 6)
            elif rms < TARGET_RMS[0] and vga < 50:
                vga = min(50, vga + 8)
            else:
                break
        return lna, vga

    def _set_scan(self, **kw) -> None:
        with self._lock:
            self._scan.update(kw)

    def _do_scan(self, preset: str) -> None:
        start, end, label = SCAN_PRESETS[preset]
        with self._lock:
            self._mode = "scanning"
        try:
            self._set_scan(message=f"Sweeping {label}...")
            if self.simulate:
                snapshot = self._sim.sweep(start, end)
            else:
                snapshot = hackrf.sweep(start, end, serial=self.device.get("serial"))
            peaks = [scanner.label_peak(p) for p in scanner.find_peaks(snapshot)]
            self._set_scan(total=len(peaks), progress=0,
                           message=f"Found {len(peaks)} signal(s). Checking each for analog video..."
                           if peaks else "No signals stand out of the noise in this range.")
            for i, peak in enumerate(peaks, start=1):
                if self._scan_cancel:
                    self._set_scan(message="Scan stopped.")
                    break
                freq_hz = peak["tune_mhz"] * 1e6
                self._set_scan(progress=i - 1, message=f"Checking {peak['tune_mhz']:.0f} MHz ({i}/{len(peaks)})...")
                lna, vga = self._probe_gain(freq_hz)
                iq, _t = self._capture(freq_hz, 3_000_000, lna, vga)
                verdict = scanner.identify(iq, SAMPLE_RATE)
                item = dict(peak, **verdict)
                with self._lock:
                    self._scan["results"].append(item)
                    self._scan["results"].sort(key=lambda r: (not r["analog"], -r["dbm"]))
                    self._scan["progress"] = i
            else:
                n_analog = sum(1 for r in self._scan["results"] if r["analog"])
                if peaks:
                    self._set_scan(message=f"Done: {n_analog} analog video signal(s) found among {len(peaks)}.")
        except Exception as exc:
            self._set_scan(error=f"{type(exc).__name__}: {exc}", message="Scan failed.")
        finally:
            self._set_scan(running=False, done=True)
            with self._lock:
                self._mode = "idle"
