# Trackmania Turbo – Android port (Clean-Room Lazy JIT & Static Recompilation)

The PC version of **Trackmania Turbo** as a native Android app (`arm64-v8a`), playable offline, available in **two modes** sharing the same native Android runtime (custom Win32 kernel32/user32/Winsock/XInput, Direct3D 11 → Vulkan via **DXVK Native**, **OpenAL Soft** audio, native **libvpx** VP8 video):

1. **Clean-Room On-Device Lazy JIT (`v0.15.1`, Prebuilt APK available — Bring Your Own PC Files):** Embeds a clean-room Rust/Cranelift x86-32 → ARM64 JIT compiler (`jit/` → `libtmjit.a`) that compiles `TrackmaniaTurbo.exe`, `audiomotors_shared_mt.dll`, and `libwebp.dll` on demand directly on your Android device and caches the compiled ARM64 code on disk (`user/jit-cache/`). The **4.6 MB** Lazy JIT APK contains **zero game code, zero lifted functions, and zero game assets** — just install it from [GitHub Releases](https://github.com/zwaetschge/trackmania-turbo-android/releases) and import your own PC copy of Trackmania Turbo.
2. **Static AOT Recompilation (Build It Yourself):** Translates the x86 code of `TrackmaniaTurbo.exe` ahead-of-time to C and compiles it natively for ARM64 for maximum peak frame rate (locked 60 fps). Because a statically recompiled APK contains code lifted from your local PC binaries, no static AOT APK is distributed — build it locally for personal use only via `./build.sh "/path/to/Trackmania Turbo"`.

**No game files are distributed here.** You must supply your own legally purchased PC copy of Trackmania Turbo (`TrackmaniaTurbo.exe`, `GameData/`, `Packs/`, DLLs).

*Deutsche Version: [README.de.md](README.de.md)*

## Screenshots

<table>
  <tr>
    <td width="50%"><img src="docs/images/race-start.jpg" alt="Campaign track #01 on the AYN Odin3, 60 fps"><br><sub>Campaign track #01 on the AYN Odin3, 60 fps</sub></td>
    <td width="50%"><img src="docs/images/race-canyon.jpg" alt="Canyon track"><br><sub>Canyon track</sub></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/campaign.jpg" alt="Campaign track selection"><br><sub>Campaign track selection</sub></td>
    <td width="50%"><img src="docs/images/menu-touch.jpg" alt="Main menu with the touch gamepad (iPlay60 mini Turbo)"><br><sub>Main menu with the touch gamepad (iPlay60 mini Turbo)</sub></td>
  </tr>
  <tr>
    <td width="50%"><img src="docs/images/launcher-en.jpg" alt="Start screen of the app"><br><sub>Start screen of the app (English, German, French, Spanish, Italian)</sub></td>
    <td width="50%"><img src="docs/images/settings-en.jpg" alt="Settings of the app"><br><sub>Settings: language, frame rate, touch controls …</sub></td>
  </tr>
</table>

## What you need

- Your PC copy of Trackmania Turbo, exactly this build:
  `TrackmaniaTurbo.exe` from 2016-11-07 (16:15),
  SHA-256 `454b0d4d9eb778a298e523c20f9bb0b9e5459217afd45566dfcffe9bb8312879`.
  The build checks this, and also checks the two DLLs shipped with the game,
  `audiomotors_shared_mt.dll` and `libwebp.dll`.
- To build: a machine with **Docker** (Linux, macOS, or Windows with WSL2; on Apple-silicon
  Macs Docker emulates x86-64, which is a lot slower), **≥ 16 GB RAM**, **~30 GB free disk** and
  internet access (the build downloads the Android SDK/NDK and the third-party libraries).
- To play: an Android device with 64-bit ARM, Vulkan, Android 10+, ~4.5 GB free.
  Tested: **AYN Odin3** (Snapdragon 8 Elite) and **iPlay60 mini Turbo** (Snapdragon 6 Gen 1).
  Devices with Mali GPUs are untested.

## Build

### Option A: Clean-Room Lazy JIT APK (No Game Files Needed to Build)

Download `TrackmaniaTurbo-Android-Lazy-0.15.1.apk` (~4.6 MB) from [GitHub Releases](https://github.com/zwaetschge/trackmania-turbo-android/releases), or build it yourself with zero game files required:

```sh
git clone https://github.com/zwaetschge/trackmania-turbo-android.git
cd trackmania-turbo-android
./build.sh --lazy
```

Result: `out/TrackmaniaTurbo-Android-Lazy-0.15.1.apk` (~4.6 MB, 100% clean-room; builds in ~1–2 minutes).

### Option B: Static AOT Recompilation APK (Build From Your Own PC Copy)

```sh
git clone https://github.com/zwaetschge/trackmania-turbo-android.git
cd trackmania-turbo-android
./build.sh "/path/to/Trackmania Turbo"        # the game folder (with TrackmaniaTurbo.exe)
#  or: ./build.sh "/path/to/TrackmaniaTurbo.zip"
```

Result: `out/TrackmaniaTurbo-Android-<version>.apk` (~130 MB, personal use only).

What `build.sh` does (in Docker; details in `tools/build_all.sh`):

1. copies the EXE and the two DLLs from your game folder/ZIP to `ref/` and checks their SHA-256
2. fetches the third-party sources at pinned versions (`tools/fetch_deps.sh`): DXVK,
   OpenAL Soft, libvpx, and the lifter pcrecomp with this port's changes
   (`tools/patches/pcrecomp`)
3. unpacks the function list (`port/catalog/*.json.xz`, addresses only)
4. **lifts** x86 → C: 2.5 GB of source in `gen/` (stays on your machine)
5. prepares DXVK for Android
6. compiles `libtmturbo.so` with the Android NDK (the long part)
7. builds and signs the APK with Gradle (the key stays in `work/` and is reused by later builds,
   so updates install over the previous version)

Less memory? `JOBS=4 ./build.sh …` limits the parallel compilers. Docker Desktop (macOS/Windows)
gives its VM little RAM by default; raise it to ≥ 16 GB in the settings.
Measured: 25 minutes on 16 cores (lifting 3 min, compiling 21 min), APK ~130 MB.
Linux without Docker: install the tools listed in `build/Dockerfile`, then run
`tools/build_all.sh`.

## Install and play

1. Copy the APK to the device and install it (allow installs from unknown sources).
2. Start the app → **Import game data** → pick the game folder **or** a ZIP of it. The app copies what the game needs (~3.8 GB), checks the EXE and sets
   everything up (ZIP: ~2½ minutes on the iPlay60 mini Turbo).
3. **Play**. On the first start the app asks for your **player name** (shown in races and LAN
   games; change it later under **Settings**).

A new build installs over the old one; game data and profile stay. This works for builds signed
with the same key (the same `work/` folder). If a differently signed version is installed,
uninstall it first. That deletes the game data and your progress, so import the game data again
afterwards.

## What works

- Campaign, all menus, music and sound, replays/ghosts; progress is saved.
- The app's start screen speaks **English, German, French, Spanish and Italian**: it follows the
  device language, or pick one under Settings → Language. The game itself runs in English.
- **Controls:** built-in or Bluetooth controller, up to 4 at once, rumble.
  A **touch gamepad** (stick, gas, brake, A/B/Y/☰) appears automatically when no controller is
  connected; setting "Touch controls": automatic / always / off.
- **Graphics & Aspect Ratios (4:3 / 16:10 / 31:27 / 16:9 / Ultrawide):** configure resolution
  (`Native | 1080p | 900p | 720p | 540p`, width computed dynamically from the target aspect),
  aspect ratio (`Auto (Device) | 4:3 | 16:10 | 16:9 | Stretch`, centered pillarbox/letterbox with
  1:1 touch mapping when differing from the screen), FPS cap, and graphics presets/details directly
  from the launcher.
- **Mouse/touch in the menus:** tap = click; tapping the top edge opens the ManiaPlanet bar with
  the game's graphics, sound and control settings.
- **LAN play** over Wi-Fi, all from the start screen: one device **LAN game → Host game**
  (mode, tracks, time per track → Start), the others **LAN game → Join game**; open games show
  up there by themselves. Every device needs its own game data.
  Tested with Odin3 + iPlay60 mini Turbo in the same match across a track change.
- **Community tracks:** `.Map.Gbx` files in the app's `user/ImportTracks` folder show up under
  "My Tracks".
- **60 fps**, stable (default). 120 fps can be selected, but Android drops the display to 60 Hz
  once the device gets warm.
- No Ubisoft Connect or Steam desktop client needed: both the Ubisoft Connect and Steam PC editions
  run offline (`runtime/src/uplay.c` and `runtime/src/steam.c`).

## What doesn't work

- Online play, leaderboards and achievements (Ubisoft servers).
- Split screen with several controllers is implemented but not tried yet.

## For developers

- `runtime/` Windows runtime (memory, threads, files, network, LAN, input, …),
  `gfx/` Direct3D 11 bridge and DXVK changes (`gfx/dxvk/prepare.py`), `audio/` OpenAL,
  `android/` the app (start screen, import, input, LAN), `host/` the same runtime as a
  Linux x86-64 program for debugging, `config/` lifter settings, `tools/` tools.
- If the function list changes: `tools/catalog_pack.py pack work/catalog.json port/catalog/…`.
- The developer scripts (`tools/device*.sh`, `hostgo.sh`, `dock.sh` …) read their settings
  (device, game folder, Docker path) from `tools/env.sh` / `work/local.env`. `./build.sh` does
  not need any of that.
- How the port got here, with all findings: [`port/RECOMP_STATUS.md`](port/RECOMP_STATUS.md).

## Legal

This repository contains no files and no code from Trackmania Turbo, only original code,
address lists and tools. You build with your own, lawfully acquired copy; the APK you get is
for you only. Trackmania Turbo is a trademark of Ubisoft/Nadeo; this project is not affiliated
with them.

## License

The code of this project is under the **MIT License** ([LICENSE](LICENSE)). Third-party software
the build fetches at pinned versions: DXVK (zlib), OpenAL Soft (LGPL-2.1), libvpx (BSD-3),
Vulkan headers from nfsu2-recompiled (MIT), the lifter pcrecomp (MIT; the changes in
`tools/patches/pcrecomp` are MIT as well). Gradle wrapper: Apache-2.0.
