"""Command line: start the viewer, or check that the machine is set up for it."""

import argparse
import importlib
import os
import sys
import threading
import webbrowser

from . import __version__

DEFAULT_CAPTURES = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "captures")


def _check() -> int:
    """Print what is and is not set up. Returns 0 if a live run should work."""
    from . import hackrf
    ok = True
    print(f"FPV Viewer {__version__} - environment check\n")
    print(f"  Python            {sys.version.split()[0]}")
    for mod, why in (("numpy", "required"), ("scipy", "required"), ("PIL", "required (pillow)"),
                     ("flask", "required"), ("imageio", "needed for recording"),
                     ("imageio_ffmpeg", "needed for recording (bundles ffmpeg)")):
        try:
            m = importlib.import_module(mod)
            print(f"  {mod:<17} ok  {getattr(m, '__version__', '')}")
        except ImportError:
            hard = why.startswith("required")
            print(f"  {mod:<17} MISSING ({why})")
            ok = ok and not hard
    try:
        import imageio_ffmpeg
        print(f"  ffmpeg            {imageio_ffmpeg.get_ffmpeg_exe()}")
    except Exception:
        print("  ffmpeg            not available - recording will not work (pip install imageio-ffmpeg)")
    print()
    missing = hackrf.missing_tools()
    if missing:
        print(f"  HackRF tools      MISSING: {', '.join(missing)}")
        print(f"                    {hackrf.install_hint()}")
        return 1
    print("  HackRF tools      ok")
    try:
        serials = hackrf.list_serials()
    except hackrf.HackRFError as exc:
        print(f"  HackRF device     {exc}")
        return 1
    if not serials:
        print("  HackRF device     none detected - plug it in (or run with --simulate to try the app)")
        return 1
    for s in serials:
        print(f"  HackRF device     {s}")
    print("\nLooks good. Start it with:  python fpv_viewer.py")
    return 0 if ok else 1


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(prog="fpv_viewer", description="Analog FPV video receiver for a single HackRF, "
                                 "with scan, live colour view, snapshot and recording.")
    ap.add_argument("--port", type=int, default=8080, help="web port (default 8080)")
    ap.add_argument("--host", default="127.0.0.1",
                    help="address to listen on. Default 127.0.0.1 = this computer only. Use 0.0.0.0 to view from "
                         "another device on your network (there is no password - only do this on a network you trust)")
    ap.add_argument("--serial", help="use the HackRF whose serial ends with this (only needed if several are connected)")
    ap.add_argument("--captures", default=DEFAULT_CAPTURES, help="folder for snapshots and recordings")
    ap.add_argument("--simulate", action="store_true", help="no radio needed: use a simulated FPV transmitter")
    ap.add_argument("--no-browser", action="store_true", help="do not open the web page automatically")
    ap.add_argument("--check", action="store_true", help="check the installation and the radio, then exit")
    ap.add_argument("--version", action="version", version=f"fpv_viewer {__version__}")
    args = ap.parse_args(argv)

    if args.check:
        return _check()

    from .server import create_app
    from .session import Viewer

    viewer = Viewer(args.captures, serial=args.serial, simulate=args.simulate)
    viewer.start()
    dev = viewer.device
    url = f"http://{'localhost' if args.host in ('127.0.0.1', '0.0.0.0') else args.host}:{args.port}"

    print(f"\nFPV Viewer {__version__}")
    if dev["ok"]:
        print("  Radio:    " + ("SIMULATED (no hardware)" if dev["simulate"] else f"HackRF {dev['serial']}"))
        if len(dev.get("serials", [])) > 1 and not args.serial:
            print(f"  Note:     {len(dev['serials'])} HackRFs connected; using the first. Pick one with --serial.")
    else:
        print(f"  Radio:    NOT READY - {dev['error']}")
        if dev.get("hint"):
            print(f"            {dev['hint']}")
        print("            (the page will explain this too; try --simulate to explore without a radio)")
    print(f"  Captures: {viewer.captures_dir}")
    print(f"  Open:     {url}\n  Press Ctrl+C to quit.\n")
    if args.host == "0.0.0.0":
        print("  WARNING: listening on all interfaces with no password.\n")

    if not args.no_browser:
        threading.Timer(1.2, lambda: webbrowser.open(url)).start()

    app = create_app(viewer)
    try:
        app.run(host=args.host, port=args.port, threaded=True, debug=False, use_reloader=False)
    except OSError as exc:
        print(f"\nCould not start the web server on port {args.port}: {exc}\n"
              f"Another program may be using it - try:  python fpv_viewer.py --port {args.port + 1}")
        return 1
    finally:
        viewer.shutdown()
    return 0
