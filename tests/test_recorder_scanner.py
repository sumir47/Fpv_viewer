import os
import time

import numpy as np

from fpvv import channels, recorder, scanner
from fpvv.sim import SimSource


def test_recording_runs_at_real_time_speed_despite_gaps(tmp_path):
    """Bursts of 5 fields with gaps between them must play back at true speed."""
    import imageio.v2 as iio
    path = str(tmp_path / "t.mp4")
    rec = recorder.Recorder(path, fps=25, scale=2, delay_s=0.4)
    rec.start()
    t0 = time.time()
    n = 0
    for burst in range(12):
        tb = t0 + burst * 0.2
        for k in range(5):
            img = np.zeros((288, 384, 3), np.uint8)
            img[:, :, 1] = (n * 9) % 256
            rec.push(tb + k * 0.02, img)
            n += 1
        time.sleep(0.2)
    st = rec.stop()
    assert st["error"] is None, st
    wall = time.time() - t0
    assert abs(st["duration_s"] - wall) < 0.6, (st["duration_s"], wall)
    assert st["source_frames"] == 60
    r = iio.get_reader(path)
    assert r.get_meta_data()["size"] == (768, 576)
    assert sum(1 for _ in r) == st["frames_written"]


def test_recording_with_no_frames_does_not_crash(tmp_path):
    rec = recorder.Recorder(str(tmp_path / "empty.mp4"), delay_s=0.1)
    rec.start()
    st = rec.stop()
    assert st["frames_written"] == 0


def test_snapshot_is_a_png_and_names_do_not_collide(tmp_path):
    from PIL import Image
    rgb = np.full((288, 384, 3), 128, np.uint8)
    a = recorder.save_snapshot(rgb, str(tmp_path), 5917.0, "R8", scale=2)
    b = recorder.save_snapshot(rgb, str(tmp_path), 5917.0, "R8", scale=2)
    assert a != b and os.path.exists(a) and os.path.exists(b)
    assert Image.open(a).size == (768, 576)
    assert "R8" in os.path.basename(a) and "5917MHz" in os.path.basename(a)


def test_list_captures_newest_first_and_ignores_other_files(tmp_path):
    for name in ("a.png", "b.mp4", "notes.txt"):
        (tmp_path / name).write_bytes(b"x")
        time.sleep(0.02)
    listing = recorder.list_captures(str(tmp_path))
    assert [c["name"] for c in listing] == ["b.mp4", "a.png"]
    assert listing[0]["kind"] == "video" and listing[1]["kind"] == "image"


def test_channels_lookup():
    assert channels.nearest(5916.2)["name"] == "R8"
    assert channels.nearest(5000.0) is None
    names = {c["name"] for c in channels.all_channels()}
    assert {"R1", "R8", "A1", "B4", "E5", "F8", "L1"} <= names


def test_find_peaks_finds_humps_and_merges_ragged_tops():
    freqs = np.arange(5645, 5946, 1.0)
    db = -80 + np.zeros(len(freqs))
    for centre, boost in ((5806, 30), (5917, 20)):
        db += boost * np.clip(1 - np.abs(freqs - centre) / 9, 0, 1)
    db[np.abs(freqs - 5806) < 1] -= 3           # a notch in the top of the hump
    peaks = scanner.find_peaks({float(f): float(d) for f, d in zip(freqs, db)})
    found = sorted(round(p["freq_mhz"]) for p in peaks)
    assert len(peaks) == 2 and abs(found[0] - 5806) <= 2 and abs(found[1] - 5917) <= 2


def test_find_peaks_quiet_band_is_empty():
    rng = np.random.default_rng(0)
    snap = {float(f): float(-80 + rng.normal(0, 1)) for f in range(5645, 5946)}
    assert scanner.find_peaks(snap) == []


def test_identify_tells_analog_video_from_other_signals():
    sim = SimSource(20e6, realtime=False)
    video = scanner.identify(sim.capture(5806e6, 3_000_000, 24, 24))
    other = scanner.identify(sim.capture(5745e6, 3_000_000, 24, 40))     # a strong non-video signal
    quiet = scanner.identify(sim.capture(5700e6, 3_000_000, 24, 40))
    assert video["analog"] and video["standard"] == "PAL" and video["colour"] and video["thumb"]
    assert not other["analog"] and not quiet["analog"]


def test_label_peak_snaps_to_channel():
    p = scanner.label_peak({"freq_mhz": 5915.4, "dbm": -50, "over_db": 20})
    assert p["channel"] == "R8" and p["tune_mhz"] == 5917.0
    q = scanner.label_peak({"freq_mhz": 5100.0, "dbm": -50, "over_db": 20})
    assert q["channel"] is None and q["tune_mhz"] == 5100.0
