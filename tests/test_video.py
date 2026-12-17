"""The decoder, against signals built independently of it."""

import numpy as np

from fpvv.sim import SimSource
from fpvv.video import (AnalogVideoDecoder, NTSC_LINE_HZ, PAL_LINE_HZ, standard_from_line_rate,
                        to_rgb)

SR = 20e6
FSC = 4433618.75


def synth_pal(rng, n_lines, invert=False, carrier_offset_hz=0.0, noise=0.0, deviation_hz=4e6):
    """Monochrome PAL lines: sync, black porch, then a left-to-right ramp."""
    period = SR / PAL_LINE_HZ
    n = int(round(period * n_lines))
    t = np.arange(n) / SR
    ph = (np.arange(n) % period) / period
    base = np.where(ph < 0.075, -0.6, np.where(ph < 0.16, 0.0, (ph - 0.5) * 0.3 + 0.02 * rng.standard_normal(n)))
    if invert:
        base = -base
    phase = 2 * np.pi * (deviation_hz * np.cumsum(base) / SR + carrier_offset_hz * t)
    sig = 15.0 * np.exp(1j * phase)
    if noise:
        sig = sig + noise * (rng.standard_normal(n) + 1j * rng.standard_normal(n))
    return sig


def ramp_corr(dec):
    col = dec.frame[:dec.lines_decoded].mean(axis=0)
    return float(np.corrcoef(col, np.arange(len(col)))[0, 1])


def decode(sig, **kw):
    kw.setdefault("frame_width", 64)
    kw.setdefault("frame_height", 450)
    d = AnalogVideoDecoder(SR, "PAL", colour=False, **kw)
    d.push(sig)
    _ = d.frame
    return d


def test_ramp_reconstructed():
    d = decode(synth_pal(np.random.default_rng(0), 400))
    assert d.locked and ramp_corr(d) > 0.9


def test_inverted_polarity():
    d = decode(synth_pal(np.random.default_rng(1), 400, invert=True))
    assert d.locked and ramp_corr(d) > 0.9


def test_off_centre_carrier_is_recentred():
    d = decode(synth_pal(np.random.default_rng(2), 400, carrier_offset_hz=3e6))
    assert abs(d.measured_offset_hz - 3e6) < 0.6e6
    assert ramp_corr(d) > 0.9


def test_locks_through_noise():
    d = decode(synth_pal(np.random.default_rng(3), 400, noise=5.0))
    assert d.locked and ramp_corr(d) > 0.6


def test_pure_noise_does_not_lock_or_find_fields():
    # Several seeds: a single one hid a real bug (some noise looks like a vertical
    # sync, and noise "finds" a sync edge on every line without following anything).
    for seed in range(8):
        rng = np.random.default_rng(seed)
        sig = (rng.standard_normal(2_000_000) + 1j * rng.standard_normal(2_000_000)).astype(np.complex64)
        d = AnalogVideoDecoder(SR, "PAL")
        d.push(sig)
        assert d.frame_png()[:8] == b"\x89PNG\r\n\x1a\n"
        assert not d.locked and not d.vsync_found, f"noise seed {seed}: locked={d.locked} jitter={d.sync_jitter:.4f}"


def test_refuses_too_low_sample_rate():
    try:
        AnalogVideoDecoder(1e6, "PAL")
    except ValueError:
        return
    raise AssertionError("expected ValueError")


def test_line_rate_identifies_standard():
    assert standard_from_line_rate(15625.7) == "PAL"
    assert standard_from_line_rate(15603.9) == "PAL"
    assert standard_from_line_rate(NTSC_LINE_HZ) == "NTSC"
    assert standard_from_line_rate(15720.0) == "NTSC"


def test_simulated_scene_decodes_with_correct_colours():
    """Colour bars in transmit order: white yellow cyan green magenta red blue black."""
    sim = SimSource(SR, realtime=False)
    iq = sim.capture(5806e6, 2_000_000, 24, 24)
    d = AnalogVideoDecoder(SR, "PAL", temporal_fields=2)
    d.push(iq)
    rgb = d.frame_rgb_uint8().astype(int)
    assert d.locked and d.vsync_found and d.colour_ok
    h, w = rgb.shape[:2]
    row = rgb[int(h * 0.30)]                       # inside the bars
    centres = [row[int(w * (i + 0.5) / 8)] for i in range(8)]
    expect = [(1, 1, 1), (1, 1, 0), (0, 1, 1), (0, 1, 0), (1, 0, 1), (1, 0, 0), (0, 0, 1), (0, 0, 0)]
    for i, (c, e) in enumerate(zip(centres, expect)):
        hi = [v > 120 for v in c]
        assert tuple(int(x) for x in hi) == e, f"bar {i}: decoded {c}, expected on/off {e}"


def test_field_frames_cover_the_capture_in_time_order():
    sim = SimSource(SR, realtime=False)
    d = AnalogVideoDecoder(SR, "PAL", temporal_fields=2)
    d.push(sim.capture(5806e6, 5_000_000, 24, 24))         # 250 ms -> ~12 fields
    frames = d.field_frames()
    assert 9 <= len(frames) <= 13, len(frames)
    times = [t for t, _y, _uv in frames]
    assert times == sorted(times)
    gaps = np.diff(times)
    assert np.all((gaps > 0.017) & (gaps < 0.023)), gaps   # a PAL field is 20 ms


def test_pinned_brightness_range_is_stable():
    y = np.linspace(0, 2.0, 64 * 64, dtype=np.float32).reshape(64, 64)
    a = to_rgb(y, None, 0.0, 2.0)
    b = to_rgb(y * 0.5 + 0.0, None, 0.0, 2.0)
    assert a.max() == 255 and b.max() < 140
