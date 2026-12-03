<div align="center">
  <img src="design/roadlens-icon/roadlens-icon-v1.png" alt="RoadLens 图标" width="104" />
  <h1>RoadLens</h1>
  <p>原生 Android 行车记录仪应用，把闲置 Android 手机变成专用的行车记录仪。</p>

  <p>
    <img src="https://img.shields.io/badge/Android-9%2B%20(API%2028%2B)-3DDC84?logo=android&logoColor=white" alt="Android 9+ (API 28+)" />
    <img src="https://img.shields.io/badge/Kotlin-7F52FF?logo=kotlin&logoColor=white" alt="Kotlin" />
    <img src="https://img.shields.io/badge/Version-v0.1.1-0A84FF" alt="v0.1.1" />
    <img src="https://img.shields.io/badge/CameraX-1.6.2-4285F4" alt="CameraX 1.6.2" />
    <img src="https://img.shields.io/badge/Media3-1.11.0-FF6F00" alt="Media3 1.11.0" />
  </p>

  <p><a href="README.md">English</a> | <strong>简体中文</strong></p>
</div>

## 功能

- **连续录制**：`GaplessVideoOutput` 在整段行程中保持单个 H.264 `MediaCodec` 编码器持续运行，每 3 分钟在关键帧处切换 `MediaMuxer` 分段，不重启 CameraX。默认以 1080p/30fps 录制，不支持时自动降级到 HD/SD。支持空闲时切换后置主摄、后置超广角与前置镜头，录制中支持实时调整曝光（`0`、`-0.7`、`-1.3 EV`）。
- **画面叠加烧录**：通过 CameraX `OverlayEffect` 直接将时间、GPS 坐标、车速（`km/h`）、航向、缓存地名和 `© RoadLens` 标记烧录进视频帧。可选纵向加减速提示（`ACCEL` / `COAST` / `DECEL` + 滤波后 `g` 值）以及 50 Hz 传感器调试 HUD 和裁剪后的 CSV 文件。
- **后台与存储**：前台服务（`RecordingService`）支持退至后台或息屏继续录制。循环配额可调（`2–32 GiB`，默认 `6 GiB`），始终预留 `1 GiB` 可用空间，按时间从旧到新清理普通循环文件并跳过受保护事件；同时监听电量与温度状态（`Severe` 降码率，`Critical` 停止录制）。
- **AMOLED 省电模式**：横屏沉浸模式下，录制 `15 / 30 / 60 秒`（默认 `30 秒`）后切换为近似全黑遮罩，屏幕亮度降至 `4%–15%`（默认 `8%`），仅保留小范围位移的 `REC`、时钟、电量和快捷保存按钮；点击空白处可显示预览 15 秒。
- **事件保存与音频**：
  - 支持从主页、省电界面或通知栏一键保存最近 `1 / 3 / 5 分钟`（默认 `3 分钟`），后台异步无损重封装为单个 MP4 并记录触发时的 GPS。
  - 可选 IMU 异常动作触发（`高` / `均衡` / `低`），保存事件前后各约 30 秒到一个独立 MP4。
  - 可选 48 kHz 单声道 AAC-LC 车内录音，跨分段轮转和事件重封装保持音画同步。
  - 可选车载模式（供电触发）：在应用打开时布防，接通外接电源自动起录，断电超过 30 秒后停止。
- **私有媒体库与播放**：录像存放在应用私有 `.nomedia` 目录（`Android/data/dev.roadlens.dashcam/files/Movies/RoadLens/`），不会混入系统相册（卸载应用会清除私有录像，需要保留请使用导出功能保存到 `Movies/RoadLens Exports`，调试 CSV 会导出到 `Downloads/RoadLens Diagnostics`）。Material 3 媒体库支持画廊网格/列表切换、`全部` / `事件` / `已保存` / `循环` 筛选、Media3 `ExoPlayer` 时间轴事件标记，以及多选批量删除、导出和分享。
- **多语言与图标**：支持英文（`en`）和简体中文（`zh-Hans`），配备自适应图标及 Android 13+ 单色主题图层（[SVG](design/roadlens-icon/roadlens-icon-v1.svg)）。

## 里程碑（Milestones）

Stage 1–5 为 v1.0 核心行车记录仪功能，Stage 6–7 为后续实验性扩展。

| 阶段 | 内容 | 状态 |
|---|---|---|
| **1** | 基础 MVP：1080p CameraX 录制、`OverlayEffect` 时间戳烧录、3 分钟分段、循环清理、AMOLED 省电 | ✅ 真机已验证 |
| **2** | 前台服务、后台及息屏录制、预览分离与重连、通知栏停止 | ✅ 真机已验证 |
| **3** | 前台 GPS 烧录（坐标、车速、航向）、GPS 状态提示、片段保护窗口、横屏控制栏 | ✅ 真机已验证 |
| **4A–4D** | 私有 `.nomedia` 媒体库、Material 3 界面、IMU 事件保护、Media3 播放器、无缝 `MediaCodec`/`MediaMuxer`、单文件事件封装与标记、地名烧录 | ✅ 真机已验证 |
| **5A** | 稳定性加固（电量/温控/空间保护、孤儿文件恢复、`STARTING` 看门狗）、同步 AAC-LC 音频、轴向 IMU 评分、1/3/5 分钟保存、50 Hz 调试 HUD/CSV | 🧪 已实现 · 待真机验收 |
| **5B** | 可选车载模式（5B.1 供电触发；5B.2–5B.3 蓝牙/Wi-Fi 触发、重启重布防提醒、自定义停止延时） | 🚧 5B.1 已实现 · 5B.2–5B.4 规划中 |
| **5C** | 画廊视图与批量操作、`ACCEL`/`COAST`/`DECEL` 叠加、简体中文与新图标（`v0.1.1`）；实路 IMU 标定、自动 EV、路面 AF 评估、1–2 小时耐力测试 | 🚧 进行中 |
| **6** | 实验性单目 ADAS（车辆检测跟踪、粗略车距 / TTC 预警） | 🔬 规划中 |
| **7** | 实验性双摄测距（标定、校正、视差与深度） | 🔬 规划中 |

### 当前进度（Stage 5 → v1.0）

- [x] Stage 5A.1–5A.5 实现完成（电量 HUD、温控与空间保护、孤儿恢复、AAC-LC 音频、`STARTING` 看门狗、音视频边界同步、轴向 IMU 评分、1/3/5 分钟保存、50 Hz 调试 HUD/CSV）
- [x] Stage 5B.1 供电触发车载模式（主机编译验证通过）
- [x] Stage 5C 界面与交互项（画廊网格/列表及批量操作、`ACCEL`/`COAST`/`DECEL` 叠加、简体中文、自适应图标 `v0.1.1`）
- [ ] Stage 5A.4 与 5B.1 真机验收测试
- [ ] Stage 5B.2–5B.3 蓝牙 / Wi-Fi 触发源、重启后重布防提醒、可配置停止延时
- [ ] Stage 5C 实路 IMU 阈值标定、可选自动 EV、路面 AF 评估、1–2 小时高温耐力测试

## 项目结构

```text
app/src/main/java/dev/roadlens/dashcam/
├── MainActivity.kt                  # 横屏取景 HUD、控制栏与预览宿主
├── RecordingsActivity.kt            # 录像库（网格/列表、筛选、批量操作、Media3 播放器）
├── SettingsActivity.kt              # 录制、省电、音频、IMU 与诊断设置
├── RecordingListAdapter.kt          # 录像列表与选中状态适配器
├── RecordingSelectionView.kt        # 拖拽范围连选支持
├── camera/
│   ├── DashCamRecorder.kt           # CameraX 配置、镜头切换（主摄/超广/前置）与实时 EV
│   ├── GaplessVideoOutput.kt        # 持续 H.264 MediaCodec + 关键帧 MediaMuxer 轮转
│   └── ContinuousAudioEncoder.kt    # 与视频 PTS 对齐的 48 kHz 单声道 AAC-LC 编码器
├── service/
│   └── RecordingService.kt          # 前台服务（camera|location|microphone）与车载模式
├── overlay/
│   └── TimestampOverlay.kt          # CameraX OverlayEffect 烧录时间、GPS、地名、加减速与品牌标识
├── storage/
│   ├── SegmentStore.kt              # 私有存储、配额/空间清理、无损重封装与导出
│   └── RecordingMetadataStore.kt    # 原子化 JSON 元数据（分类、镜头、GPS、触发时间点）
├── location/
│   ├── LocationTelemetry.kt         # 前台 GPS 采集（坐标、车速、航向）
│   └── PlaceNameResolver.kt         # 约 100 米粒度的异步 Geocoder 地名缓存
├── motion/
│   ├── IncidentMotionDetector.kt    # 车身坐标系轴向 IMU 异常检测
│   ├── LongitudinalMotion.kt        # 滤波后 ACCEL/COAST/DECEL 估算
│   └── SensorTelemetryRecorder.kt   # 50 Hz CSV 环形缓冲与事件裁剪写入器
├── display/
│   └── AmoledSaverController.kt     # 8% 亮度黑屏遮罩、周期位移 HUD 与 15 秒点击唤醒
├── device/
│   └── DeviceHealthMonitor.kt       # 电池/充电状态与 Android 热状态回调
└── settings/
    └── AppSettings.kt               # SharedPreferences 配置读写
```

## 构建与安装

预编译 APK 可在 [GitHub Releases](https://github.com/MerakW/RoadLens/releases) 下载。当前发布的版本（`v0.1.1`）使用本地调试证书签名，覆盖安装更新需要保持签名一致。

### 环境要求
- Android SDK 37（`minSdk 28`、`targetSdk 37`）
- JDK 25（用于 Gradle Daemon；Java 编译兼容版本为 17）
- Android Gradle Plugin 9.3.2 / Gradle 9.5.0（通过 `./gradlew` 使用）

### 构建命令
```bash
git clone https://github.com/MerakW/RoadLens.git
cd RoadLens
./gradlew assembleDebug lintDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

Stage 1–4 已在 Xiaomi `2602BRT18C`（Android 16 / API 36）上完成测试。
