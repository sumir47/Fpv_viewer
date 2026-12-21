# FPV HackRF Android App (`kepyur` C++20 native decoder)

Android receiver APK for analog 5.8 GHz FPV video via **HackRF One** (USB OTG), combining:
- Direct Android `UsbManager` HackRF driver ([HackRfUsb.java](src/com/fpvviewer/hackrf/HackRfUsb.java)) — no root, no `libhackrf` needed.
- Native C++20 **`kepyur`** analog video decoder ([native/kepyur_jni.cpp](native/kepyur_jni.cpp)), pinned to the exact commit used by [abdukir/mi9-wifi-fpv](https://github.com/abdukir/mi9-wifi-fpv) (`gilankpam/kepyur` @ `3c9f51de9e75b96e75b0ef01772fdecc4b49eb98`):
  - Two-thread demod + decode SPSC ring pipeline (modeled after `mi9-wifi-fpv/rx/fpvrx.cpp`)
  - Auto carrier-offset estimation (`mean_freq_hz`)
  - Full 720×576 PAL / 720×484 NTSC output with low-latency strip delivery
  - Weak-signal sync-level following, fold line hold, dropout coasting, adaptive channel filter
  - Optional Comb Filter and Smooth Lines (edge-directed deinterlacing)
- Automatic fallback to pure-Java [AnalogVideoDecoder.java](src/com/fpvviewer/hackrf/AnalogVideoDecoder.java) when built without the NDK.

## Build in GitHub Actions (Automatic — Easiest)
1. Open **https://github.com/sumir47/Fpv_viewer/actions**
2. Select **Build HackRF FPV APK (kepyur)** → **Run workflow** (or push changes under `android_app/`).
3. Download the **`fpv-hackrf-kepyur-apk`** artifact (`fpv-hackrf-kepyur.apk`) and install on your Android phone.

## Build in GitHub Codespaces
1. Open **https://github.com/sumir47/Fpv_viewer** → **Code → Codespaces → Create codespace on main**.
   The included `.devcontainer/devcontainer.json` automatically installs JDK 17, Android SDK 34, Build-Tools 34.0.0, NDK `26.1.10909125`, CMake 3.22.1, and fetches `kepyur`.
2. Run:
   ```bash
   bash android_app/build_ndk.sh
   ```
3. Download `fpv-hackrf-kepyur.apk` from the Codespace Explorer.

## Build Locally on Windows (Pure-Java Fallback, No NDK)
```powershell
powershell -ExecutionPolicy Bypass -File android_app\build_apk.ps1
```
Outputs `fpv-viewer-test.apk`.

## Credits & Licence
- **[gilankpam/kepyur](https://github.com/gilankpam/kepyur)** (GPL-2.0): analog video decoder DSP (`native/dsp/*`).
- **[abdukir/mi9-wifi-fpv](https://github.com/abdukir/mi9-wifi-fpv)** (GPL-2.0): reference `fpvrx.cpp` streaming pipeline, auto-shift estimator, and Gradle-free Android APK build script.
- **[OffGridPete/Fieldwatch](https://github.com/OffGridPete/Fieldwatch)** (MIT License): reference ASTM F3411 / OpenDroneID BLE & Wi-Fi parser, CTA-2063 manufacturer table, and proximity/emergency/swarm alert logic.
- The `kepyur` native integration is distributed under **GPL-2.0**; `kepyur` source is fetched at build time by `native/fetch-kepyur.sh` and not vendored in git.
