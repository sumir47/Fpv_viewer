"""The whole app, end to end, on the simulated radio (real-time, so these take a few seconds)."""

import os
import time

import pytest

from fpvv.server import create_app
from fpvv.session import Viewer


@pytest.fixture()
def viewer(tmp_path):
    v = Viewer(str(tmp_path / "caps"), simulate=True)
    v.start()
    yield v
    v.shutdown()


def wait_for(cond, timeout=20.0, step=0.1):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(step)
    return False


def test_scan_finds_the_video_signal_and_rejects_the_other(viewer):
    viewer.scan("fpv58")
    assert wait_for(lambda: viewer.status()["scan"]["done"], timeout=60)
    sc = viewer.status()["scan"]
    assert sc["error"] is None, sc
    by_freq = {round(r["tune_mhz"]): r for r in sc["results"]}
    assert any(r["analog"] for r in sc["results"]), sc["message"]
    analog = [r for r in sc["results"] if r["analog"]]
    assert len(analog) == 1 and abs(analog[0]["tune_mhz"] - 5806) <= 2 and analog[0]["channel"] == "R5"
    assert analog[0]["standard"] == "PAL" and analog[0]["thumb"].startswith("data:image/jpeg")
    assert not any(r["analog"] for r in sc["results"] if abs(r["tune_mhz"] - 5745) < 6)
    assert viewer.status()["mode"] == "idle"


def test_watch_snapshot_record_stop(viewer):
    viewer.watch(5806, "auto")
    assert wait_for(lambda: viewer.get_frame()[0] is not None, timeout=20), "no picture arrived"
    assert wait_for(lambda: viewer.status()["watch"]["vsync"], timeout=10)
    w = viewer.status()["watch"]
    assert w["locked"] and w["colour"] and w["standard"] == "PAL", w

    snap = viewer.snapshot()
    assert os.path.exists(snap["path"]) and snap["name"].startswith("snap_")

    viewer.start_recording()
    time.sleep(3.5)
    st = viewer.status()["record"]
    assert st["active"] and st["elapsed_s"] > 3
    stats = viewer.stop_recording()
    assert stats["error"] is None, stats
    assert stats["frames_written"] > 3.0 * 25 * 0.8, stats          # ~real time
    assert os.path.getsize(stats["path"]) > 10_000
    assert not viewer.status()["record"]["active"]

    viewer.stop()
    assert wait_for(lambda: viewer.status()["mode"] == "idle")


def test_frame_rate_is_smooth(viewer):
    # The simulator itself costs ~0.3 s of CPU per 100 ms window (a real radio
    # costs none), so this bounds the simulated rate, not the app's: on a real
    # HackRF the same pipeline measured 5-6 fps. The point here is that frames
    # are published continuously, in order, and that nothing stalls.
    # Deliberately loose: it must catch a stalled or reordering pipeline, and must
    # not fail because the machine happens to be busy (it was flaky at 8 in 4 s).
    viewer.watch(5806, "auto")
    assert wait_for(lambda: viewer.status()["watch"]["fps"] > 0, timeout=30)
    seqs = []
    for _ in range(60):
        seqs.append(viewer.get_frame()[1])
        time.sleep(0.1)
    assert seqs == sorted(seqs), "pictures were published out of order"
    assert len(set(seqs)) >= 8, f"only {len(set(seqs))} distinct pictures in 6 s - the pipeline is stalling"
    assert seqs[-1] > seqs[len(seqs) // 2], "no new pictures in the second half - the pipeline stopped"
    assert viewer.status()["watch"]["fps"] >= 1.0


def test_manual_gain_is_respected(viewer):
    viewer.watch(5806, "auto", auto_gain=False, lna=16, vga=30)
    assert wait_for(lambda: viewer.status()["watch"]["adc_rms"] > 0, timeout=20)
    w = viewer.status()["watch"]
    assert (w["lna"], w["vga"]) == (16, 30) and w["auto_gain"] is False


def test_no_signal_reports_no_lock(viewer):
    viewer.watch(5700, "pal")
    assert wait_for(lambda: viewer.status()["watch"]["adc_rms"] > 0, timeout=20)
    time.sleep(1.5)
    w = viewer.status()["watch"]
    assert not w["locked"] and not w["vsync"]


# ------------------------------------------------------------------- web API
def test_api_validation_and_safety(viewer, tmp_path):
    app = create_app(viewer)
    c = app.test_client()
    assert c.get("/").status_code == 200
    assert c.get("/api/status").json["device"]["ok"]
    assert len(c.get("/api/channels").json["channels"]) >= 48

    r = c.post("/api/watch", json={})
    assert r.status_code == 400 and not r.json["ok"]
    assert c.post("/api/watch", json={"freq_mhz": 99999}).status_code == 400
    assert c.post("/api/watch", json={"freq_mhz": 5806, "standard": "secam"}).status_code == 400
    r = c.post("/api/snapshot")
    assert r.status_code == 400 and "no picture" in r.json["error"].lower()
    assert c.post("/api/record/start").status_code == 400

    # deleting: only capture files directly inside the captures folder
    assert c.delete("/api/captures/..%2Fsecret.png").status_code == 400
    assert c.delete("/api/captures/..\\secret.png").status_code == 400
    assert c.delete("/api/captures/readme.txt").status_code == 400
    victim = os.path.join(viewer.captures_dir, "snap_test.png")
    open(victim, "wb").write(b"x")
    assert c.delete("/api/captures/snap_test.png").json["ok"] and not os.path.exists(victim)

    # serving: no path traversal
    assert c.get("/captures/..%2F..%2Fsession.py").status_code in (400, 404)


def test_stream_and_snapshot_through_the_api(viewer):
    app = create_app(viewer)
    c = app.test_client()
    assert c.post("/api/watch", json={"freq_mhz": 5806}).json["ok"]
    assert wait_for(lambda: viewer.get_frame()[0] is not None, timeout=20)
    snap = c.post("/api/snapshot").json
    assert snap["ok"]
    got = c.get("/captures/" + snap["name"])
    assert got.status_code == 200 and got.data[:8] == b"\x89PNG\r\n\x1a\n"
    listing = c.get("/api/captures").json["captures"]
    assert any(x["name"] == snap["name"] for x in listing)
    c.post("/api/stop")
