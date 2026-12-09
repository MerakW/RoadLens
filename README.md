<div align="center">
  <img src="design/roadlens-icon/roadlens-icon-v1.png" alt="RoadLens Icon" width="104" />
  <h1>RoadLens</h1>
  <p>Native Android dashcam app that turns a spare Android phone into a dedicated dashcam.</p>

  <p>
    <img src="https://img.shields.io/badge/Android-9%2B%20(API%2028%2B)-3DDC84?logo=android&logoColor=white" alt="Android 9+ (API 28+)" />
    <img src="https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Version-v1.0.0-0A84FF" alt="v1.0.0" />
    <img src="https://img.shields.io/badge/CameraX-1.6.2-4285F4" alt="CameraX 1.6.2" />
    <img src="https://img.shields.io/badge/Media3-1.11.0-FF6F00" alt="Media3 1.11.0" />
  </p>

  <p><strong>English</strong> | <a href="README.zh-CN.md">简体中文</a></p>
</div>

## Features

- **Continuous Recording**: `GaplessVideoOutput` keeps a single H.264 `MediaCodec` encoder running for the whole trip and swaps `MediaMuxer` at keyframes every 3 minutes without restarting CameraX. Targets 1080p/30fps or opt-in 4K UHD/30fps with HD/SD fallback. Supports idle-only Rear Main, Rear Ultra-wide, and Front camera switching plus live exposure presets (`0`, `-0.7`, `-1.3 EV`).
- **Video Quality**: Opt-in 4K UHD (`3840×2160`) or `1080p`, plus an H.264 bitrate of `Auto` / `12` / `16` / `24` / `40 Mbps`. Auto uses `8 Mbps` at 1080p and `40 Mbps` at 4K. If the camera or encoder cannot deliver 4K, RoadLens reports the fallback and records the resolution the camera provides; Thermal `Severe` still scales the active bitrate.
- **HDR and Stabilization**: Compatible cameras can record 10-bit HLG in HEVC Main 10 with the overlays intact. HDR and video stabilization are opt-in. When HDR setup fails, RoadLens records SDR and shows the reason in Video Quality settings.
- **Video Overlay**: Burns date/time, GPS coordinates, speed (`km/h`), bearing, cached place name, and a `© RoadLens` mark directly into video frames via CameraX `OverlayEffect`. Includes optional longitudinal acceleration (`ACCEL` / `COAST` / `DECEL` + filtered `g`) and a 50 Hz sensor debug HUD with time-trimmed CSV sidecars.
- **Background & Storage**: Foreground Service (`RecordingService`) keeps recording in the background or with the screen off. Enforces a configurable loop quota (`2–32 GiB`, default `6 GiB`), keeps `1 GiB` free space, prunes oldest loop clips first while skipping protected events, and monitors battery and thermal status (`Severe` lowers bitrate; `Critical` stops capture).
- **AMOLED Saver**: Immersive landscape mode switches to a near-black screen after `15 / 30 / 60 s` (default `30 s`) at `4%–15%` brightness (default `8%`). Keeps a minimal shifting HUD (`REC`, clock, battery, quick Save); tap empty space to reveal the preview for 15 s.
- **Events & Audio**:
  - Manual save (`1 / 3 / 5 min`, default `3 min`) from Home, Saver HUD, or notification; remuxes asynchronously into one standalone MP4 with trigger-time GPS.
  - Optional IMU motion trigger (`High` / `Balanced` / `Low`) saves ~30 s before and ~30 s after an event into one MP4.
  - Optional continuous 48 kHz mono AAC-LC cabin audio synced across segment rotations and event remuxes.
  - Optional Car Mode: select power, a paired Bluetooth connection, Wi-Fi hotspot detection, or a Wi-Fi connection, then arm on the home screen. Wi-Fi hotspot detection stops after two successful scans miss the hotspot. Power and connection triggers give 30 seconds to reconnect.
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
| **5B** | Opt-in Car Mode with power, Bluetooth connection, Wi-Fi detection or connection, and an interruption reminder | 🧪 Triggers and reminder implemented · Road acceptance pending |
| **5C** | Gallery grid + batch ops, `ACCEL`/`COAST`/`DECEL` overlay, `zh-Hans` & adaptive icon (`v0.1.1`), opt-in 4K + selectable bitrate (`v0.1.3`); on-road IMU calibration, Auto EV, AF crop study, 1–2 h endurance | 🚧 In Progress |
| **6** | Experimental monocular ADAS (offline vehicle detection and tracking in Recordings) | 🚧 Device acceptance pending |
| **7** | Experimental dual-camera depth (calibration, rectification, disparity/depth on supported hardware) | 🔬 Planned |

### Stage 5 verification

- [x] Stage 5A.1–5A.5 implementation (battery HUD, thermal/storage guards, orphan recovery, AAC-LC audio, `STARTING` watchdog, A/V boundary sync, axis-aware IMU scoring, 1/3/5-min save, 50 Hz debug HUD/CSV)
- [x] Stage 5B.1 power-triggered Car Mode (host-verified)
- [x] Stage 5C UI items (gallery grid/list + batch operations, `ACCEL`/`COAST`/`DECEL` overlay, `zh-Hans` localization, adaptive icon in `v0.1.1`)
- [x] Stage 5C capture options: opt-in 4K UHD and `Auto`/`12`/`16`/`24`/`40 Mbps` bitrate (`v0.1.3`, host-verified)
- [x] Stage 5B.2 Bluetooth connection and Wi-Fi detection or connection, plus the Stage 5B.3 re-arm reminder
- [x] Short 4K/30 fps 10-bit HLG recording verified on the primary test device with overlays and audio
- [ ] Long screen-off HDR recording and HDR preservation in manually saved and incident clips
- [ ] Stage 5A.4 and Stage 5B on-device acceptance, including the 30-second disconnect grace period
- [ ] Stage 5C 4K/bitrate device acceptance: 4K fallback, encoding/playback, storage, and thermal behavior
- [ ] Stage 5B.3 configurable stop delay after the 30-second baseline passes field acceptance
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

This branch adds offline vehicle review. With recording stopped, open a clip in Recordings and tap **Analyze** to show vehicle boxes and tracking IDs during playback. See the bundled [model and runtime attribution](app/src/main/assets/adas/NOTICE.txt).

Download the signed [v1.0.0 APK](https://github.com/MerakW/RoadLens/releases/tag/v1.0.0) from GitHub Releases. If you installed an earlier debug APK, export the clips you want to keep before uninstalling it. Android requires matching signing certificates for in-place updates, and uninstalling clears the private library.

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
