"""
hackrf.py

Talks to one HackRF through the standard HackRF host tools (hackrf_info,
hackrf_transfer, hackrf_sweep). Nothing here needs a Python HackRF binding, so
installing the host tools is the only radio-side requirement.
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile
import time
import uuid

import numpy as np

TOOLS = ("hackrf_info", "hackrf_transfer", "hackrf_sweep")

INSTALL_HINT = {
    "win32": ("Install the HackRF host tools and put them on PATH: download the latest Windows "
              "release from https://github.com/greatscottgadgets/hackrf/releases (or install "
              "PothosSDR), then check that `hackrf_info` works in a new terminal. Windows also "
              "needs the WinUSB driver bound to the HackRF (use Zadig)."),
    "darwin": "Install with:  brew install hackrf",
    "linux": "Install with:  sudo apt install hackrf   (and make sure your user can access USB devices)",
}


class HackRFError(RuntimeError):
    pass


def install_hint() -> str:
    for key, text in INSTALL_HINT.items():
        if sys.platform.startswith(key):
            return text
    return "Install the HackRF host tools from https://github.com/greatscottgadgets/hackrf"


def missing_tools() -> list:
    return [t for t in TOOLS if shutil.which(t) is None]


def list_serials(timeout: float = 8.0) -> list:
    """Serial numbers of every connected HackRF (all-zero placeholders removed)."""
    if shutil.which("hackrf_info") is None:
        raise HackRFError("hackrf_info was not found. " + install_hint())
    try:
        res = subprocess.run(["hackrf_info"], capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        raise HackRFError("hackrf_info timed out - the USB connection may be wedged. Unplug and replug the HackRF.")
    found = re.findall(r"Serial number:\s*([0-9a-fA-F]+)", res.stdout or "")
    return [s for s in found if s.strip("0")]


_ERROR_LINE = re.compile(r"failed|not found|not_found|no hackrf|busy|error|denied|access", re.I)


def _explain(stderr: str) -> str:
    """Turn a HackRF tool's stderr into one sentence a person can act on.

    The tools print a usage screen when they cannot open the device, so the LAST
    line of stderr is often useless (it was once the CSV column header). Pick the
    line that actually reports the failure instead.
    """
    lines = [ln.strip() for ln in (stderr or "").splitlines() if ln.strip()]
    key = next((ln for ln in reversed(lines) if _ERROR_LINE.search(ln)), "")
    low = key.lower()
    if "busy" in low or "resource" in low or "denied" in low or "access" in low:
        return f"The HackRF is in use by another program - close other SDR software. ({key})"
    if "not found" in low or "not_found" in low or "no hackrf" in low:
        return f"No HackRF found - is it plugged in? ({key})"
    if key:
        return key
    return "The HackRF tool failed without saying why - check the USB connection and try again."


def capture(freq_hz: int, sample_rate: int, num_samples: int, lna_gain: int, vga_gain: int,
            serial: str = None, timeout: float = None) -> np.ndarray:
    """One burst of complex baseband samples, in 8-bit ADC counts (I + jQ).

    Uses a temp file rather than a pipe: on Windows hackrf_transfer writes
    stdout in text mode and corrupts the samples.
    """
    if timeout is None:
        timeout = max(8.0, num_samples / max(sample_rate, 1) * 4.0 + 6.0)
    temp_dir = "/dev/shm" if sys.platform.startswith("linux") and os.path.isdir("/dev/shm") \
        else tempfile.gettempdir()
    path = os.path.join(temp_dir, f"fpvv_{uuid.uuid4().hex}.bin")
    cmd = ["hackrf_transfer", "-r", path, "-f", str(int(freq_hz)), "-s", str(int(sample_rate)),
           "-n", str(int(num_samples)), "-l", str(int(lna_gain)), "-g", str(int(vga_gain))]
    if serial:
        cmd += ["-d", serial]
    try:
        res = subprocess.run(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE,
                             text=True, timeout=timeout)
    except FileNotFoundError:
        raise HackRFError("hackrf_transfer was not found. " + install_hint())
    except subprocess.TimeoutExpired:
        raise HackRFError("hackrf_transfer timed out - check the USB connection.")
    try:
        if res.returncode != 0:
            raise HackRFError(_explain(res.stderr))
        if not os.path.exists(path):
            raise HackRFError("hackrf_transfer produced no data.")
        raw = np.fromfile(path, dtype=np.int8)
    finally:
        try:
            os.remove(path)
        except OSError:
            pass
    if len(raw) < 2:
        raise HackRFError("The capture was empty - is the HackRF still connected?")
    iq = raw[0::2].astype(np.float32) + 1j * raw[1::2].astype(np.float32)
    iq -= iq.mean()          # remove the zero-IF DC spike
    return iq.astype(np.complex64)


def _parse_sweep_line(line: str):
    parts = line.strip().split(",")
    if len(parts) < 7:
        return None
    try:
        hz_low = float(parts[2])
        bin_hz = float(parts[4])
        n = int(parts[5])
        db = [float(x) for x in parts[6:6 + n]]
    except (ValueError, IndexError):
        return None
    return (hz_low, bin_hz, db) if db else None


def sweep(start_mhz: int, end_mhz: int, lna_gain: int = 16, vga_gain: int = 20, serial: str = None,
          bin_hz: int = 1_000_000, timeout: float = 20.0) -> dict:
    """One full pass of hackrf_sweep. Returns {freq_mhz: dB}, strongest reading per bin."""
    cmd = ["hackrf_sweep", "-f", f"{int(start_mhz)}:{int(end_mhz)}", "-w", str(int(bin_hz)),
           "-l", str(int(lna_gain)), "-g", str(int(vga_gain)), "-1"]
    if serial:
        cmd += ["-d", serial]
    try:
        res = subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except FileNotFoundError:
        raise HackRFError("hackrf_sweep was not found. " + install_hint())
    except subprocess.TimeoutExpired:
        raise HackRFError("hackrf_sweep timed out.")
    snapshot = {}
    for line in (res.stdout or "").splitlines():
        parsed = _parse_sweep_line(line)
        if parsed is None:
            continue
        hz_low, bin_actual, dbs = parsed
        for i, db in enumerate(dbs):
            key = round((hz_low + i * bin_actual) / 1e6, 1)
            if key not in snapshot or db > snapshot[key]:
                snapshot[key] = db
    if not snapshot:
        raise HackRFError(_explain(res.stderr))
    return snapshot
