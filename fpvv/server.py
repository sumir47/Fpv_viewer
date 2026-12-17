"""
server.py - the local web interface for the viewer.

A small Flask app: JSON endpoints for control and status, and one MJPEG
endpoint (/stream) for the live picture. It only ever talks to the Viewer
object, which is what owns the radio.
"""

import os
import time
from functools import wraps

from flask import Flask, Response, jsonify, render_template, request, send_from_directory

from . import channels, recorder
from .session import SCAN_PRESETS


def create_app(viewer) -> Flask:
    here = os.path.dirname(os.path.abspath(__file__))
    app = Flask(__name__, template_folder=os.path.join(here, "templates"),
                static_folder=os.path.join(here, "static"))

    def api(fn):
        """Turn exceptions into a clean {ok: false, error} the UI can show."""
        @wraps(fn)
        def wrapper(*a, **kw):
            try:
                out = fn(*a, **kw)
                return out if isinstance(out, Response) else jsonify(dict(ok=True, **(out or {})))
            except (ValueError, RuntimeError, recorder.RecorderError) as exc:
                return jsonify(ok=False, error=str(exc)), 400
        return wrapper

    def body():
        return request.get_json(force=True, silent=True) or {}

    @app.route("/")
    def index():
        return render_template("index.html")

    @app.route("/api/status")
    def status():
        return jsonify(viewer.status())

    @app.route("/api/channels")
    def channel_list():
        bands = [{"code": code, "name": name} for code, (name, _f) in channels.BANDS.items()]
        return jsonify(bands=bands, channels=channels.all_channels(),
                       presets=[{"id": k, "label": v[2]} for k, v in SCAN_PRESETS.items()])

    @app.route("/api/device/recheck", methods=["POST"])
    @api
    def recheck():
        if viewer.mode != "idle":
            raise RuntimeError("Stop the current activity before re-checking the device.")
        return {"device": viewer.check_device()}

    @app.route("/api/scan", methods=["POST"])
    @api
    def scan():
        viewer.scan(body().get("preset", "fpv58"))

    @app.route("/api/watch", methods=["POST"])
    @api
    def watch():
        b = body()
        if b.get("freq_mhz") in (None, ""):
            raise ValueError("choose a channel or enter a frequency")
        viewer.watch(b["freq_mhz"], b.get("standard", "auto"), b.get("auto_gain", True),
                     b.get("lna"), b.get("vga"))

    @app.route("/api/stop", methods=["POST"])
    @api
    def stop():
        viewer.stop()

    @app.route("/api/gain", methods=["POST"])
    @api
    def gain():
        b = body()
        viewer.set_gain(b.get("auto", True), b.get("lna"), b.get("vga"))

    @app.route("/api/snapshot", methods=["POST"])
    @api
    def snapshot():
        return viewer.snapshot()

    @app.route("/api/record/start", methods=["POST"])
    @api
    def record_start():
        return viewer.start_recording()

    @app.route("/api/record/stop", methods=["POST"])
    @api
    def record_stop():
        return {"recording": viewer.stop_recording()}

    @app.route("/api/captures")
    def captures():
        return jsonify(captures=recorder.list_captures(viewer.captures_dir), dir=viewer.captures_dir)

    @app.route("/captures/<path:name>")
    def capture_file(name):
        return send_from_directory(viewer.captures_dir, name,
                                   as_attachment=request.args.get("download") == "1")

    @app.route("/api/captures/<path:name>", methods=["DELETE"])
    @api
    def capture_delete(name):
        path = os.path.abspath(os.path.join(viewer.captures_dir, name))
        # Only files directly inside the captures folder, only of the kinds we make.
        if os.path.dirname(path) != viewer.captures_dir or \
                not name.lower().endswith(recorder.VIDEO_EXTS + recorder.IMAGE_EXTS):
            raise ValueError("not a capture file")
        if not os.path.isfile(path):
            raise ValueError("no such capture")
        os.remove(path)

    @app.route("/stream")
    def stream():
        """MJPEG: each new picture is sent once, as soon as it exists."""
        def gen():
            last = -1
            waited = 0.0
            sent_any = False
            while True:
                jpg, seq = viewer.get_frame()
                if jpg and seq != last:
                    last, waited, sent_any = seq, 0.0, True
                    yield (b"--frame\r\nContent-Type: image/jpeg\r\nContent-Length: "
                           + str(len(jpg)).encode() + b"\r\n\r\n" + jpg + b"\r\n")
                else:
                    waited += 0.03
                if viewer.mode != "watching" and (sent_any or waited > 5.0):
                    return
                time.sleep(0.03)
        return Response(gen(), mimetype="multipart/x-mixed-replace; boundary=frame",
                        headers={"Cache-Control": "no-store"})

    return app
