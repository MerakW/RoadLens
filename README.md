<div align="center">
  <img src="design/roadlens-icon/roadlens-icon-v1.png" alt="RoadLens Icon" width="104" />
  <h1>RoadLens</h1>
  <p>Native Android dashcam app that turns a spare Android phone into a dedicated dashcam.</p>

  <p>
    <img src="https://img.shields.io/badge/Android-9%2B%20(API%2028%2B)-3DDC84?logo=android&logoColor=white" alt="Android 9+ (API 28+)" />
    <img src="https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Version-v0.1.1-0A84FF" alt="v0.1.1" />
    <img src="https://img.shields.io/badge/CameraX-1.6.2-4285F4" alt="CameraX 1.6.2" />
    <img src="https://img.shields.io/badge/Media3-1.11.0-FF6F00" alt="Media3 1.11.0" />
  </p>

  <p><strong>English</strong> | <a href="README.zh-CN.md">简体中文</a></p>
</div>

## Features

- **Continuous Recording**: `GaplessVideoOutput` keeps a single H.264 `MediaCodec` encoder running for the whole trip and swaps `MediaMuxer` at keyframes every 3 minutes without restarting CameraX. Targets 1080p/30fps with HD/SD fallback. Supports idle-only Rear Main, Rear Ultra-wide, and Front camera switching plus live exposure presets (`0`, `-0.7`, `-1.3 EV`).
- **Video Overlay**: Burns date/time, GPS coordinates, speed (`km/h`), bearing, cached place name, and a `© RoadLens` mark directly into video frames via CameraX `OverlayEffect`. Includes optional longitudinal acceleration (`ACCEL` / `COAST` / `DECEL` + filtered `g`) and a 50 Hz sensor debug HUD with time-trimmed CSV sidecars.
- **Background & Storage**: Foreground Service (`RecordingService`) keeps recording in the background or with the screen off. Enforces a configurable loop quota (`2–32 GiB`, default `6 GiB`), keeps `1 GiB` free space, prunes oldest loop clips first while skipping protected events, and monitors battery and thermal status (`Severe` lowers bitrate; `Critical` stops capture).
- **AMOLED Saver**: Immersive landscape mode switches to a near-black screen after `15 / 30 / 60 s` (default `30 s`) at `4%–15%` brightness (default `8%`). Keeps a minimal shifting HUD (`REC`, clock, battery, quick Save); tap empty space to reveal the preview for 15 s.
- **Events & Audio**:
  - Manual save (`1 / 3 / 5 min`, default `3 min`) from Home, Saver HUD, or notification; remuxes asynchronously into one standalone MP4 with trigger-time GPS.
  - Optional IMU motion trigger (`High` / `Balanced` / `Low`) saves ~30 s before and ~30 s after an event into one MP4.
  - Optional continuous 48 kHz mono AAC-LC cabin audio synced across segment rotations and event remuxes.
  - Optional Car Mode (power trigger): arm while the app is open to auto-start on external power and stop after a 30 s disconnect grace period.
- **Private Library & Playback**: Stores clips in app-private `.nomedia` storage (`Android/data/dev.roadlens.dashcam/files/Movies/RoadLens/`) to keep them out of the system gallery (uninstalling the app deletes private clips; use Export to copy clips to `Movies/RoadLens Exports`, or `Downloads/RoadLens Diagnostics` for debug CSVs). Material 3 library with Gallery grid / List views, `All` / `Incident` / `Saved` / `Loop` filters, Media3 `ExoPlayer` with timeline event markers, and multi-select batch delete, export, and share.
- **Localization**: English (`en`) and Simplified Chinese (`zh-Hans`), plus adaptive and Android 13+ monochrome launcher icons ([SVG](design/roadlens-icon/roadlens-icon-v1.svg)).

## Milestones

Stages 1–5 cover the v1.0 dashcam; Stages 6–7 are later experimental extensions.

| Stage | Scope | Status |
|---|---|---|
| **1** | Baseline MVP: 1080p CameraX capture, `OverlayEffect` timestamp, 3-min segments, loop pruning, AMOLED Saver | ✅ Device Validated |
| **2** | Foreground Service, background & screen-off recording, Preview detach/reattach, notification Stop | ✅ Device Validated |
| **3** | Foreground GPS burn-in (coordinates, speed, bearing), GPS states, protected clip window, landscape control rail | ✅ Device Validated |
| **4A–4D** | Private `.nomedia` library, Material 3 UI, IMU protection, Media3 player, gapless `MediaCodec`/`MediaMuxer`, single-file events & markers, Geocoder burn-in | ✅ Device Validated |
| **5A** | Reliability hardening (battery/thermal/storage guards, orphan recovery, `STARTING` watchdog), synced AAC-LC audio, axis-aware IMU scoring, 1/3/5-min save, 50 Hz debug HUD/CSV | 🧪 Implemented · Device Acceptance Pending |
| **5B** | Opt-in Car Mode (5B.1 power trigger; 5B.2–5B.3 BT/Wi-Fi triggers, re-arm notice, custom delay) | 🚧 5B.1 Implemented · 5B.2–5B.4 Planned |
| **5C** | Gallery grid + batch ops, `ACCEL`/`COAST`/`DECEL` overlay, `zh-Hans` & adaptive icon (`v0.1.1`); on-road IMU calibration, Auto EV, AF crop study, 1–2 h endurance | 🚧 In Progress |
| **6** | Experimental monocular ADAS (vehicle detection/tracking, rough following distance / TTC warning) | 🔬 Planned |
| **7** | Experimental dual-camera depth (calibration, rectification, disparity/depth on supported hardware) | 🔬 Planned |

### Current Focus (Stage 5 → v1.0)

- [x] Stage 5A.1–5A.5 implementation (battery HUD, thermal/storage guards, orphan recovery, AAC-LC audio, `STARTING` watchdog, A/V boundary sync, axis-aware IMU scoring, 1/3/5-min save, 50 Hz debug HUD/CSV)
- [x] Stage 5B.1 power-triggered Car Mode (host-verified)
- [x] Stage 5C UI items (gallery grid/list + batch operations, `ACCEL`/`COAST`/`DECEL` overlay, `zh-Hans` localization, adaptive icon in `v0.1.1`)
- [ ] Stage 5A.4 & 5B.1 on-device acceptance pass
- [ ] Stage 5B.2–5B.3 Bluetooth / Wi-Fi triggers, post-reboot re-arm notification, configurable stop delay
- [ ] Stage 5C on-road IMU threshold calibration, optional Auto EV, forward-road AF evaluation, 1–2 h thermal/endurance test

## Project Structure

```text
app/src/main/java/dev/roadlens/dashcam/
├── MainActivity.kt                  # Landscape viewfinder HUD, controls & Preview host
├── RecordingsActivity.kt            # Recordings library (grid/list, filters, batch ops, Media3 player)
├── SettingsActivity.kt              # Recording, Saver, audio, IMU & diagnostics settings
├── RecordingListAdapter.kt          # RecyclerView adapter for recordings & selection state
├── RecordingSelectionView.kt        # Drag-range multi-select support
├── camera/
│   ├── DashCamRecorder.kt           # CameraX setup, lens switching (main/ultra/front) & live EV
│   ├── GaplessVideoOutput.kt        # Continuous H.264 MediaCodec + keyframe MediaMuxer rotation
│   └── ContinuousAudioEncoder.kt    # 48 kHz mono AAC-LC encoder synced to video PTS
├── service/
│   └── RecordingService.kt          # Foreground Service (camera|location|microphone) & Car Mode
├── overlay/
│   └── TimestampOverlay.kt          # CameraX OverlayEffect for time, GPS, place, motion & brand plate
├── storage/
│   ├── SegmentStore.kt              # Private storage, quota/free-space pruning, lossless remux & export
│   └── RecordingMetadataStore.kt    # Atomic JSON sidecars (category, lens, GPS, trigger markers)
├── location/
│   ├── LocationTelemetry.kt         # Foreground GPS updates (coordinates, speed, bearing)
│   └── PlaceNameResolver.kt         # Async ~100 m cached Android Geocoder lookup
├── motion/
│   ├── IncidentMotionDetector.kt    # Vehicle-frame axis-aware IMU motion detector
│   ├── LongitudinalMotion.kt        # Filtered ACCEL/COAST/DECEL estimator
│   └── SensorTelemetryRecorder.kt   # 50 Hz CSV ring buffer & event-trimmed sidecar writer
├── display/
│   └── AmoledSaverController.kt     # 8% brightness cover, shifting HUD & 15 s tap-to-reveal
├── device/
│   └── DeviceHealthMonitor.kt       # Battery/charging state & Android thermal callbacks
└── settings/
    └── AppSettings.kt               # SharedPreferences config store
```

## Build & Install

Prebuilt APKs are on [GitHub Releases](https://github.com/MerakW/RoadLens/releases). Current APKs (`v0.1.1`) are debug-signed, so in-place updates require the same signing key.

### Requirements
- Android SDK 37 (`minSdk 28`, `targetSdk 37`)
- JDK 25 for the Gradle daemon (Java 17 source/target compatibility)
- Android Gradle Plugin 9.3.2 / Gradle 9.5.0 (via `./gradlew`)

### Build
```bash
git clone https://github.com/MerakW/RoadLens.git
cd RoadLens
./gradlew assembleDebug lintDebug
```

Output APK: `app/build/outputs/apk/debug/app-debug.apk`

Stages 1–4 were tested on a Xiaomi `2602BRT18C` running Android 16 (API 36).
