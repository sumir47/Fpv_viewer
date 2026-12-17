"""
recorder.py

Snapshots and video recording of the decoded feed.

WHY RECORDING IS TIMESTAMPED
----------------------------
The radio is captured in short bursts (a burst costs ~70 ms to start), so the
decoder produces a group of pictures - one per video field, 50 a second on PAL -
for each burst, with a small gap before the next. Writing those straight into a
video file would play back too fast and skip. Instead every picture carries the
wall-clock time it was captured, and the writer lays them on a constant-rate
timeline (default 25 fps): each output frame is the latest picture at or before
that instant, so a gap simply holds the last picture and playback runs at true
speed. The writer runs a little behind real time so pictures that arrive late
from the decoder still land in the right place.
"""

import datetime
import os
import queue
import re
import threading
import time
from collections import deque

import numpy as np
from PIL import Image

VIDEO_EXTS = (".mp4",)
IMAGE_EXTS = (".png", ".jpg")


class RecorderError(RuntimeError):
    pass


def make_name(kind: str, freq_mhz: float = None, channel: str = None, ext: str = ".png") -> str:
    """fpv_20260921_101530_R8_5917MHz.mp4 - sortable, and says what it is."""
    stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
    parts = [kind, stamp]
    if channel:
        parts.append(channel)
    if freq_mhz:
        parts.append(f"{freq_mhz:.0f}MHz")
    return re.sub(r"[^A-Za-z0-9_.-]", "", "_".join(parts)) + ext


def _upscale(rgb: np.ndarray, scale: int) -> np.ndarray:
    if scale <= 1:
        return rgb
    h, w = rgb.shape[:2]
    return np.asarray(Image.fromarray(rgb).resize((w * scale, h * scale), Image.BICUBIC))


def save_snapshot(rgb: np.ndarray, directory: str, freq_mhz: float = None, channel: str = None,
                  scale: int = 2) -> str:
    """Save one picture as PNG. Returns the path."""
    os.makedirs(directory, exist_ok=True)
    path = os.path.join(directory, make_name("snap", freq_mhz, channel, ".png"))
    n = 1
    while os.path.exists(path):              # two clicks inside one second
        n += 1
        path = os.path.join(directory, make_name("snap", freq_mhz, channel, f"_{n}.png"))
    Image.fromarray(_upscale(rgb, scale)).save(path)
    return path


class Recorder:
    def __init__(self, path: str, fps: int = 25, scale: int = 2, delay_s: float = 1.5, crf: int = 20):
        self.path = path
        self.fps = int(fps)
        self.scale = int(scale)
        self.delay_s = float(delay_s)
        self.crf = int(crf)
        self._q = queue.Queue()
        self._stop = threading.Event()
        self._thread = None
        self._error = None
        self._started_at = None
        # stats
        self.frames_written = 0
        self.source_frames = 0
        self.first_t = None
        self.last_t = None

    # ------------------------------------------------------------------ control
    def start(self) -> None:
        try:
            import imageio.v2 as imageio
            self._imageio = imageio
        except ImportError:
            raise RecorderError("Recording needs the imageio and imageio-ffmpeg packages: "
                                "pip install imageio imageio-ffmpeg")
        os.makedirs(os.path.dirname(os.path.abspath(self.path)), exist_ok=True)
        self._started_at = time.time()
        self._thread = threading.Thread(target=self._run, name="fpv-recorder", daemon=True)
        self._thread.start()

    def push(self, t: float, rgb: np.ndarray) -> None:
        """Add one picture captured at wall-clock time t (time.time())."""
        if self._error is None and not self._stop.is_set():
            self._q.put((float(t), rgb))

    def stop(self, timeout: float = 30.0) -> dict:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout)
        return self.stats()

    def stats(self) -> dict:
        try:
            size = os.path.getsize(self.path)
        except OSError:
            size = 0
        return {
            "path": self.path, "size_bytes": size, "frames_written": self.frames_written,
            "duration_s": round(self.frames_written / self.fps, 2), "fps": self.fps,
            "source_frames": self.source_frames, "error": self._error,
            "elapsed_s": round(time.time() - self._started_at, 1) if self._started_at else 0.0,
        }

    # ------------------------------------------------------------------- writer
    def _run(self) -> None:
        writer = None
        try:
            writer = self._imageio.get_writer(
                self.path, format="FFMPEG", mode="I", fps=self.fps, codec="libx264",
                pixelformat="yuv420p", macro_block_size=1, quality=None,
                ffmpeg_params=["-crf", str(self.crf), "-preset", "veryfast", "-movflags", "+faststart"])
            self._write_timeline(writer)
        except Exception as exc:                      # surfaced through stats()/the UI
            self._error = f"{type(exc).__name__}: {exc}"
        finally:
            if writer is not None:
                try:
                    writer.close()
                except Exception as exc:
                    self._error = self._error or f"{type(exc).__name__}: {exc}"

    def _write_timeline(self, writer) -> None:
        period = 1.0 / self.fps
        pending = deque()
        current = None
        current_scaled = None
        next_t = None
        while True:
            while True:
                try:
                    pending.append(self._q.get_nowait())
                except queue.Empty:
                    break
            if pending:
                self.last_t = max(self.last_t or 0.0, pending[-1][0])
            stopping = self._stop.is_set()
            limit = float("inf") if stopping else time.time() - self.delay_s
            while True:
                if next_t is None:
                    if not pending:
                        break
                    next_t = pending[0][0]
                    self.first_t = next_t
                if next_t > limit:
                    break
                while pending and pending[0][0] <= next_t:
                    current = pending.popleft()
                    current_scaled = None
                    self.source_frames += 1
                if current is None:
                    break
                if stopping and not pending and self.last_t is not None and next_t > self.last_t + period:
                    break
                if current_scaled is None:
                    current_scaled = _upscale(current[1], self.scale)
                writer.append_data(current_scaled)
                self.frames_written += 1
                next_t += period
            if stopping and not pending and self._q.empty():
                return
            time.sleep(0.02)


def list_captures(directory: str) -> list:
    """Newest first: [{name, kind, size_bytes, mtime}]."""
    if not os.path.isdir(directory):
        return []
    out = []
    for name in os.listdir(directory):
        low = name.lower()
        if not low.endswith(VIDEO_EXTS + IMAGE_EXTS):
            continue
        full = os.path.join(directory, name)
        try:
            st = os.stat(full)
        except OSError:
            continue
        out.append({"name": name, "kind": "video" if low.endswith(VIDEO_EXTS) else "image",
                    "size_bytes": st.st_size, "mtime": st.st_mtime})
    return sorted(out, key=lambda c: c["mtime"], reverse=True)
