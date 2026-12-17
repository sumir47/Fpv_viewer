"""
scanner.py

Find analog FPV video transmitters: sweep the band, pick out the peaks, then
prove each one by actually trying to decode it.

A peak in a sweep only says "something transmits here" - Wi-Fi, digital FPV
links and microwave ovens all look like that. Decoding is the real test: analog
FPV is the only thing at these frequencies that has 15.6 kHz line sync and
vertical sync, so if the decoder locks and finds fields, it is analog video.
"""

import io

import numpy as np
from PIL import Image

from . import channels
from .video import AnalogVideoDecoder, standard_from_line_rate


def find_peaks(snapshot: dict, min_over_db: float = 8.0, min_spacing_mhz: float = 6.0,
               max_peaks: int = 8) -> list:
    """Peaks standing out of a sweep. snapshot is {freq_mhz: dB}.

    Returns [{freq_mhz, dbm, over_db}] strongest first. An analog video signal
    is ~18 MHz wide, so its hump is one peak; min_spacing keeps the ragged top
    of one hump from being reported as several transmitters.
    """
    if not snapshot:
        return []
    freqs = np.array(sorted(snapshot))
    db = np.array([snapshot[f] for f in freqs], dtype=float)
    if len(db) < 5:
        return []
    smooth = np.convolve(np.pad(db, 1, mode="edge"), np.ones(3) / 3, mode="valid")
    floor = float(np.median(smooth))
    peaks = []
    for i in range(1, len(smooth) - 1):
        if smooth[i] >= smooth[i - 1] and smooth[i] > smooth[i + 1] and smooth[i] - floor >= min_over_db:
            peaks.append(i)
    peaks.sort(key=lambda i: smooth[i], reverse=True)
    chosen = []
    for i in peaks:
        if all(abs(freqs[i] - freqs[j]) >= min_spacing_mhz for j in chosen):
            chosen.append(i)
        if len(chosen) >= max_peaks:
            break
    out = []
    for i in chosen:
        # Power-weighted centre of the hump, so the reported frequency is the
        # middle of the signal rather than its single tallest bin.
        near = (np.abs(freqs - freqs[i]) <= 6.0) & (db >= db[i] - 10.0)
        w = 10 ** (db[near] / 10.0)
        centre = float((freqs[near] * w).sum() / w.sum())
        out.append({"freq_mhz": round(centre, 1), "dbm": round(float(db[i]), 1),
                    "over_db": round(float(smooth[i] - floor), 1)})
    return out


def _jpeg_data_uri(rgb: np.ndarray, quality: int = 80) -> str:
    import base64
    buf = io.BytesIO()
    Image.fromarray(rgb).save(buf, format="JPEG", quality=quality)
    return "data:image/jpeg;base64," + base64.b64encode(buf.getvalue()).decode("ascii")


def identify(iq: np.ndarray, sample_rate: float = 20e6) -> dict:
    """Is this capture an analog video signal? Decodes it to find out.

    Returns {analog, standard, colour, line_hz, lock_fraction, thumb}. thumb is
    a small picture (data URI) when it decoded, so a scan can show what each
    transmitter is actually sending.
    """
    result = {"analog": False, "standard": None, "colour": False, "line_hz": 0.0,
              "lock_fraction": 0.0, "thumb": None}
    probe = AnalogVideoDecoder(sample_rate, "PAL", colour=False)
    probe.push(iq)
    probe.frame_png()
    if not probe.locked:
        return result
    std = standard_from_line_rate(probe.measured_line_hz)
    # The probe ran with colour off (faster) and assumed PAL. Decode again with
    # the standard that was measured, colour on, for the real answer and thumbnail.
    final = AnalogVideoDecoder(sample_rate, std, colour=True, temporal_fields=2)
    final.push(iq)
    final.frame_png()
    result.update(line_hz=round(final.measured_line_hz, 1), lock_fraction=round(final.line_lock_fraction, 2))
    if final.locked and final.vsync_found:
        result.update(analog=True, standard=std, colour=bool(final.colour_ok))
        rgb = final.frame_rgb_uint8()
        small = np.asarray(Image.fromarray(rgb).resize((rgb.shape[1] // 2, rgb.shape[0] // 2), Image.BILINEAR))
        result["thumb"] = _jpeg_data_uri(small)
    return result


def label_peak(peak: dict, snap_mhz: float = 3.0) -> dict:
    """Add the named channel and the frequency to tune to.

    Cameras transmit on exact channel centres, so if a channel is within
    snap_mhz the tuning frequency snaps to it.
    """
    ch = channels.nearest(peak["freq_mhz"], snap_mhz)
    out = dict(peak)
    out["channel"] = ch["name"] if ch else None
    out["tune_mhz"] = float(ch["mhz"]) if ch else float(peak["freq_mhz"])
    return out
