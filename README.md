# FPV Viewer

A small program that turns a **HackRF One** into a receiver for **analog FPV video**
(the kind sent by most racing / freestyle drones on 5.8 GHz). Plug in the HackRF,
open the page it starts, and you get:

- **Scan** - finds every analog video transmitter in range and shows a thumbnail of what each one is sending
- **Live colour picture** - PAL or NTSC, detected automatically
- **Snapshot** - saves the current picture as a PNG
- **Record** - saves the feed as an MP4 that plays in any video player

It uses one HackRF only, it only receives (it never transmits), and it runs on your own computer -
nothing is uploaded anywhere.

> **Only watch video you are allowed to receive.** Use it on your own aircraft, or with the
> owner's permission. Rules on receiving other people's video links differ by country.

---

## Android App (Decode Analog FPV Video on Your Phone)

I have also built a standalone **Android APK** (`android_app/`) that decodes **live analog FPV video** directly on an Android phone using a **HackRF One connected over USB OTG** (no root and no external `libhackrf` binary required):

- **Direct USB OTG HackRF driver** — async multi-URB streaming at up to 20 MSPS
- **Live PAL / NTSC analog video decoding** — supports both a built-in pure-Java decoder and a native C++20 `kepyur` decoder (built automatically via GitHub Actions / Codespaces)
- **Channel & frequency tuning** — named FPV bands (`R`, `A`, `B`, `E`, `F`, `L`, plus multi-band presets on `field-hardened`) and manual MHz tuning
- **Built-in FM simulator** — test live PAL colour-bar decoding on your phone without hardware
- **Snapshots, H.264 DVR, Band Scanner & Fieldwatch Drone Radar** (available on the `field-hardened` v2.0 branch)

See [`android_app/README.md`](android_app/README.md) for build instructions, or download the APK built automatically in [GitHub Actions](https://github.com/sumir47/Fpv_viewer/actions).

---

## What you need

| | |
|---|---|
| A **HackRF One** | with a **5.8 GHz antenna** (see *Getting a good picture*) |
| The **HackRF host tools** | gives the `hackrf_info` / `hackrf_transfer` / `hackrf_sweep` commands - see below |
| **Python 3.9 or newer** | https://www.python.org/downloads/ |
| A reasonably modern computer | decoding is CPU work; any recent laptop is fine |

### Installing the HackRF tools

- **Windows** - download the latest Windows release from
  <https://github.com/greatscottgadgets/hackrf/releases>, unzip it, and add its folder to your `PATH`.
  Windows also needs the *WinUSB* driver attached to the HackRF (use [Zadig](https://zadig.akeo.ie/)).
  Open a **new** terminal and check that `hackrf_info` prints your device.
- **macOS** - `brew install hackrf`
- **Linux** - `sudo apt install hackrf` (and make sure your user is allowed to use USB devices)

## Install and run

**Windows:** double-click **`install_and_run.bat`**.
**macOS / Linux:** `./run.sh`

The first run creates a private Python environment inside this folder and installs the packages
into it (nothing is installed system-wide); later runs just start. Your browser opens at
<http://localhost:8080>.

Prefer to do it yourself?

```
pip install -r requirements.txt
python fpv_viewer.py
```

**Check your setup any time** (packages, HackRF tools, whether the radio is found):

```
python fpv_viewer.py --check
```

**No radio handy?** Try it with a simulated transmitter:

```
python fpv_viewer.py --simulate
```

## Using it

1. **Scan** (right-hand panel) sweeps the band and checks each signal it finds by trying to decode it.
   Real analog video shows up with a thumbnail, its channel (e.g. *R8*), and *Analog video (PAL, colour)*.
   Wi-Fi and digital video links are listed as *Not analog video*. Press **Watch** on the one you want.
2. Or **choose a channel** yourself (Raceband R1-R8, Bands A / B / E / F, Low-race L) or type a frequency, then **Watch**.
3. **Snapshot** (or press `S`) saves a PNG. **Record** (or press `R`) starts / stops an MP4. `Esc` stops watching.
4. Everything you save appears under **Captures** at the bottom of the page, with *open*, *save* and *delete*.
   The files themselves are in the `captures/` folder next to this program.

The badges on the picture tell you what is going on: `LOCK` means the receiver is locked to the video
timing, `COLOUR` means the colour signal was found (otherwise you get black-and-white), and the
**signal bar** shows the level at the radio - green is good; amber means too quiet, red means too strong.

### Getting a good picture

- **Antenna matters more than anything in the software.** A 5.8 GHz circular-polarised antenna (patch or helical)
  is a big improvement over the small whip that comes with the HackRF.
- Leave **Gain on Automatic**. It adjusts every fraction of a second. Switch to manual only for experiments.
- Being close to the transmitter (metres, not hundreds of metres) gives a clean picture. The HackRF is a
  general-purpose radio, so range is far shorter than a proper FPV receiver.
- A grey picture (`GREY` badge) usually means the signal is a little too weak for the colour part to come through.
- Wrong picture standard? Leave **Standard** on *Auto*. It measures the video timing and tells PAL from NTSC.

### Recording

Recordings are H.264 MP4 at 25 frames per second, twice the native resolution. The radio is read in short
bursts, so the recorder timestamps every picture and lays them on a steady timeline: playback runs at true
speed, and the few-hundredths-of-a-second gaps between bursts hold the last picture. While recording, the
live view runs a little behind (about a second) - that is normal, and it is how the recording stays complete.
Stopping a recording takes a moment while the last bursts finish decoding.

## Command line options

```
python fpv_viewer.py [--port 8080] [--host 127.0.0.1] [--serial SUFFIX]
                     [--captures FOLDER] [--simulate] [--no-browser] [--check]
```

| Option | |
|---|---|
| `--port` | web port (default 8080). Use another if it is taken |
| `--host` | default `127.0.0.1` = only this computer. `0.0.0.0` lets other devices on your network open the page - **there is no password**, so only do that on a network you trust |
| `--serial` | if several HackRFs are connected: use the one whose serial ends with this |
| `--captures` | where snapshots and recordings are saved |
| `--simulate` | use a simulated transmitter instead of a radio |
| `--no-browser` | do not open the page automatically |
| `--check` | check the installation and radio, then exit |

## Troubleshooting

| You see | What to do |
|---|---|
| *Radio not ready - No HackRF detected* | Plug it in (a powered USB hub helps). Run `hackrf_info` in a terminal - if that does not find it either, it is a driver / cable problem, not this program. Press **Check again** |
| *HackRF tools not found* | Install the HackRF host tools and open a **new** terminal so `PATH` is refreshed |
| *The HackRF is in use by another program* | Close other SDR software (SDR#, GQRX, another copy of this) |
| Scan finds nothing | Make sure the transmitter is on and the antenna is attached. Try the wider scan range |
| A signal is listed but **Watch** shows *Looking for a signal…* | Move closer, try another gain, and check the standard. If it is a digital link (DJI, Walksnail, HDZero) this program cannot decode it |
| Choppy, low frame rate | Live view is limited by your CPU. Close other heavy programs. Expect roughly 3-6 frames per second on a recent laptop; recordings are smoother than the live view (they keep every video field) |
| Recording fails to start | `python fpv_viewer.py --check` - the *imageio_ffmpeg* line must say `ok` |

## What it can and cannot do

- **Analog video only.** Analog FPV is PAL or NTSC video frequency-modulated onto the carrier. Digital
  systems (DJI O3 / OcuSync, Walksnail, HDZero) are different signals and are **not** decoded.
- **Colour, PAL and NTSC.** Colour depends on signal strength; a weak signal falls back to grey.
- **No audio.** Analog FPV video links normally carry none.
- **Not a piloting display.** Latency is around half a second or more. Use it to look, find channels and record - not to fly by.
- A HackRF has an 8-bit converter and no front-end filtering. A dedicated analog receiver will give a cleaner picture and longer range.

## How it works (for the curious)

The HackRF captures ~18 MHz of spectrum around the channel in 100 ms bursts. Each burst goes through:
frequency centring, a channel filter, an FM discriminator (that turns the radio signal back into the
composite video waveform), sync detection with a line-locked clock, vertical-sync field splitting, and a
colour decoder (burst-locked, PAL line-alternation aware). Up to three bursts are decoded at once so the
picture keeps pace with the radio. See the comments at the top of `fpvv/video.py`, `fpvv/session.py` and
`fpvv/recorder.py`.

```
fpv_viewer.py        start here
fpvv/hackrf.py       talks to the HackRF through the standard host tools
fpvv/video.py        the analog video decoder
fpvv/scanner.py      finds and verifies transmitters
fpvv/session.py      owns the radio: live view pipeline, scan, gain, recording
fpvv/recorder.py     snapshots and MP4 recording
fpvv/sim.py          simulated transmitter for --simulate and the tests
fpvv/server.py       web interface (Flask) + templates/ and static/
tests/               pytest suite (runs without a radio)
```

Run the tests with `python -m pytest tests`.
