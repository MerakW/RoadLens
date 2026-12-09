package dev.roadlens.dashcam.settings

import android.content.Context
import dev.roadlens.dashcam.camera.HdrRecordingResult

/** Persistent user-facing settings for the recording and display services. */
class AppSettings(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(
        PREFERENCES_NAME,
        Context.MODE_PRIVATE,
    )

    var saverBrightnessPercent: Int
        get() = preferences.getInt(KEY_SAVER_BRIGHTNESS_PERCENT, DEFAULT_BRIGHTNESS_PERCENT)
            .coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT)
        set(value) {
            preferences.edit()
                .putInt(
                    KEY_SAVER_BRIGHTNESS_PERCENT,
                    value.coerceIn(MIN_BRIGHTNESS_PERCENT, MAX_BRIGHTNESS_PERCENT),
                )
                .apply()
        }

    val saverBrightness: Float
        get() = saverBrightnessPercent / 100f

    var saverDelaySeconds: Int
        get() = preferences.getInt(KEY_SAVER_DELAY_SECONDS, DEFAULT_SAVER_DELAY_SECONDS)
            .takeIf { it in SAVER_DELAY_OPTIONS_SECONDS }
            ?: DEFAULT_SAVER_DELAY_SECONDS
        set(value) {
            val safeValue = value.takeIf { it in SAVER_DELAY_OPTIONS_SECONDS }
                ?: DEFAULT_SAVER_DELAY_SECONDS
            preferences.edit().putInt(KEY_SAVER_DELAY_SECONDS, safeValue).apply()
        }

    val saverDelayMs: Long
        get() = saverDelaySeconds * 1_000L

    var storageLimitGiB: Int
        get() = preferences.getInt(KEY_STORAGE_LIMIT_GIB, DEFAULT_STORAGE_LIMIT_GIB)
            .coerceIn(MIN_STORAGE_LIMIT_GIB, MAX_STORAGE_LIMIT_GIB)
        set(value) {
            val clamped = value.coerceIn(MIN_STORAGE_LIMIT_GIB, MAX_STORAGE_LIMIT_GIB)
            val safeValue = MIN_STORAGE_LIMIT_GIB +
                ((clamped - MIN_STORAGE_LIMIT_GIB) / STORAGE_LIMIT_STEP_GIB) *
                STORAGE_LIMIT_STEP_GIB
            preferences.edit().putInt(KEY_STORAGE_LIMIT_GIB, safeValue).apply()
        }

    val storageLimitBytes: Long
        get() = storageLimitGiB * GIB

    var manualSaveMinutes: Int
        get() = preferences.getInt(KEY_MANUAL_SAVE_MINUTES, DEFAULT_MANUAL_SAVE_MINUTES)
            .takeIf { it in MANUAL_SAVE_OPTIONS_MINUTES }
            ?: DEFAULT_MANUAL_SAVE_MINUTES
        set(value) {
            val safeValue = value.takeIf { it in MANUAL_SAVE_OPTIONS_MINUTES }
                ?: DEFAULT_MANUAL_SAVE_MINUTES
            preferences.edit().putInt(KEY_MANUAL_SAVE_MINUTES, safeValue).apply()
        }

    var automaticIncidentProtectionEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUTOMATIC_INCIDENT_PROTECTION, false)
        set(value) {
            preferences.edit().putBoolean(KEY_AUTOMATIC_INCIDENT_PROTECTION, value).apply()
        }

    var audioRecordingEnabled: Boolean
        get() = preferences.getBoolean(KEY_AUDIO_RECORDING_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_AUDIO_RECORDING_ENABLED, value).apply()
        }

    var videoStabilizationEnabled: Boolean
        get() = preferences.getBoolean(KEY_VIDEO_STABILIZATION_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_VIDEO_STABILIZATION_ENABLED, value).apply()
        }

    var videoResolution: VideoResolution
        get() = VideoResolution.fromId(preferences.getString(KEY_VIDEO_RESOLUTION, null))
        set(value) {
            preferences.edit().putString(KEY_VIDEO_RESOLUTION, value.id).apply()
        }

    var videoHdrEnabled: Boolean
        get() = preferences.getBoolean(KEY_VIDEO_HDR_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_VIDEO_HDR_ENABLED, value).apply()
        }

    internal var lastHdrResult: HdrRecordingResult?
        get() = preferences.getString(KEY_LAST_HDR_RESULT, null)?.let { name ->
            HdrRecordingResult.entries.firstOrNull { it.name == name }
        }
        set(value) {
            preferences.edit().putString(KEY_LAST_HDR_RESULT, value?.name).apply()
        }

    /** 0 selects the per-resolution default; otherwise a VIDEO_BITRATE_OPTIONS_MBPS preset. */
    var videoBitrateMbps: Int
        get() = preferences.getInt(KEY_VIDEO_BITRATE_MBPS, AUTO_BITRATE_MBPS)
            .takeIf { it == AUTO_BITRATE_MBPS || it in VIDEO_BITRATE_OPTIONS_MBPS }
            ?: AUTO_BITRATE_MBPS
        set(value) {
            val safeValue = value
                .takeIf { it == AUTO_BITRATE_MBPS || it in VIDEO_BITRATE_OPTIONS_MBPS }
                ?: AUTO_BITRATE_MBPS
            preferences.edit().putInt(KEY_VIDEO_BITRATE_MBPS, safeValue).apply()
        }

    val videoBitrateBps: Int
        get() = videoBitrateMbps * 1_000_000

    var sensorDebugModeEnabled: Boolean
        get() = preferences.getBoolean(KEY_SENSOR_DEBUG_MODE_ENABLED, false)
        set(value) {
            preferences.edit().putBoolean(KEY_SENSOR_DEBUG_MODE_ENABLED, value).apply()
        }

    var longitudinalMotionOverlayEnabled: Boolean
        get() = preferences.getBoolean(KEY_LONGITUDINAL_MOTION_OVERLAY, false)
        set(value) {
            preferences.edit().putBoolean(KEY_LONGITUDINAL_MOTION_OVERLAY, value).apply()
        }

    var incidentSensitivity: IncidentSensitivity
        get() = IncidentSensitivity.fromId(
            preferences.getString(
                KEY_INCIDENT_SENSITIVITY,
                IncidentSensitivity.BALANCED.id,
            ),
        )
        set(value) {
            preferences.edit().putString(KEY_INCIDENT_SENSITIVITY, value.id).apply()
        }

    var cameraMode: CameraMode
        get() = CameraMode.fromId(
            preferences.getString(KEY_CAMERA_LENS, CameraMode.REAR_MAIN.id),
        )
        set(value) {
            preferences.edit().putString(KEY_CAMERA_LENS, value.id).apply()
        }

    var exposureMode: ExposureMode
        get() = ExposureMode.fromId(
            preferences.getString(KEY_EXPOSURE_MODE, ExposureMode.GLARE_REDUCTION.id),
        )
        set(value) {
            preferences.edit().putString(KEY_EXPOSURE_MODE, value.id).apply()
        }

    var defaultMediaLibraryTab: MediaLibraryTab
        get() = MediaLibraryTab.fromId(
            preferences.getString(KEY_DEFAULT_MEDIA_LIBRARY_TAB, MediaLibraryTab.ALL.id),
        )
        set(value) {
            preferences.edit().putString(KEY_DEFAULT_MEDIA_LIBRARY_TAB, value.id).apply()
        }

    var recordingGalleryMode: Boolean
        get() = preferences.getBoolean(KEY_RECORDING_GALLERY_MODE, true)
        set(value) {
            preferences.edit().putBoolean(KEY_RECORDING_GALLERY_MODE, value).apply()
        }

    var carTrigger: CarTrigger
        get() {
            val id = preferences.getString(KEY_CAR_TRIGGER, null)
            // Two earlier builds shared "bluetooth" for different trigger types.
            if (id == "bluetooth") {
                return if (preferences.getString(KEY_LEGACY_BLE_NAME, null).isNullOrBlank()) {
                    CarTrigger.BLUETOOTH_CONNECTION
                } else {
                    CarTrigger.WIFI_BROADCAST
                }
            }
            if (id == "ble_signal") return CarTrigger.WIFI_BROADCAST
            return CarTrigger.entries.firstOrNull { it.id == id } ?: CarTrigger.POWER
        }
        set(value) {
            preferences.edit().putString(KEY_CAR_TRIGGER, value.id).apply()
        }

    var carBluetoothDevice: BluetoothTarget?
        get() {
            val address = preferences.getString(KEY_CAR_BLUETOOTH_ADDRESS, null) ?: return null
            val name = preferences.getString(KEY_CAR_BLUETOOTH_NAME, null) ?: address
            return BluetoothTarget(address, name)
        }
        set(value) {
            preferences.edit()
                .putString(KEY_CAR_BLUETOOTH_ADDRESS, value?.address)
                .putString(KEY_CAR_BLUETOOTH_NAME, value?.name)
                .apply()
        }

    var carWifiBroadcastSsid: String?
        get() = preferences.getString(KEY_CAR_WIFI_BROADCAST_SSID, null)
        set(value) {
            preferences.edit().putString(KEY_CAR_WIFI_BROADCAST_SSID, value).apply()
        }

    var carWifiSsid: String?
        get() = preferences.getString(KEY_CAR_WIFI_SSID, null)
        set(value) {
            preferences.edit().putString(KEY_CAR_WIFI_SSID, value).apply()
        }

    var carRearmPending: Boolean
        get() = preferences.getBoolean(KEY_CAR_REARM_PENDING, false)
        set(value) {
            preferences.edit().putBoolean(KEY_CAR_REARM_PENDING, value).apply()
        }

    enum class CarTrigger(val id: String) {
        POWER("power"),
        BLUETOOTH_CONNECTION("bluetooth_connection"),
        WIFI_BROADCAST("wifi_broadcast"),
        WIFI("wifi"),
    }

    data class BluetoothTarget(val address: String, val name: String)

    enum class CameraMode(val id: String) {
        REAR_MAIN("rear"),
        REAR_ULTRA_WIDE("rear_ultra_wide"),
        FRONT("front");

        companion object {
            fun fromId(id: String?): CameraMode =
                entries.firstOrNull { it.id == id } ?: REAR_MAIN
        }
    }

    enum class ExposureMode(val id: String, val compensationEv: Float) {
        STANDARD("standard", 0f),
        GLARE_REDUCTION("glare_reduction", -0.7f),
        STRONG_GLARE_REDUCTION("strong_glare_reduction", -1.3f);

        companion object {
            fun fromId(id: String?): ExposureMode =
                entries.firstOrNull { it.id == id } ?: GLARE_REDUCTION
        }
    }

    enum class VideoResolution(val id: String, val width: Int, val height: Int) {
        FHD("fhd", 1920, 1080),
        UHD("uhd", 3840, 2160);

        companion object {
            fun fromId(id: String?): VideoResolution =
                entries.firstOrNull { it.id == id } ?: FHD
        }
    }

    enum class IncidentSensitivity(val id: String) {
        HIGH("high"),
        BALANCED("balanced"),
        LOW("low");

        companion object {
            fun fromId(id: String?): IncidentSensitivity =
                entries.firstOrNull { it.id == id } ?: BALANCED
        }
    }

    enum class MediaLibraryTab(val id: String) {
        ALL("all"),
        INCIDENT("incident"),
        SAVED("saved"),
        LOOP("loop");

        companion object {
            fun fromId(id: String?): MediaLibraryTab =
                entries.firstOrNull { it.id == id } ?: ALL
        }
    }

    companion object {
        val SAVER_DELAY_OPTIONS_SECONDS = intArrayOf(15, 30, 60)
        val MANUAL_SAVE_OPTIONS_MINUTES = intArrayOf(1, 3, 5)
        val VIDEO_BITRATE_OPTIONS_MBPS = intArrayOf(0, 12, 16, 24, 40)

        const val AUTO_BITRATE_MBPS = 0
        const val DEFAULT_VIDEO_RESOLUTION_BITRATE_MBPS = 8
        const val UHD_VIDEO_RESOLUTION_BITRATE_MBPS = 40

        const val MIN_BRIGHTNESS_PERCENT = 4
        const val MAX_BRIGHTNESS_PERCENT = 15
        const val DEFAULT_BRIGHTNESS_PERCENT = 8
        const val DEFAULT_SAVER_DELAY_SECONDS = 30
        const val MIN_STORAGE_LIMIT_GIB = 2
        const val MAX_STORAGE_LIMIT_GIB = 32
        const val STORAGE_LIMIT_STEP_GIB = 2
        const val DEFAULT_STORAGE_LIMIT_GIB = 6
        const val DEFAULT_MANUAL_SAVE_MINUTES = 3

        private const val PREFERENCES_NAME = "roadlens_settings"
        private const val KEY_SAVER_BRIGHTNESS_PERCENT = "saver_brightness_percent"
        private const val KEY_SAVER_DELAY_SECONDS = "saver_delay_seconds"
        private const val KEY_STORAGE_LIMIT_GIB = "storage_limit_gib"
        private const val KEY_MANUAL_SAVE_MINUTES = "manual_save_minutes"
        private const val KEY_AUTOMATIC_INCIDENT_PROTECTION =
            "automatic_incident_protection"
        private const val KEY_AUDIO_RECORDING_ENABLED = "audio_recording_enabled"
        private const val KEY_VIDEO_STABILIZATION_ENABLED = "video_stabilization_enabled"
        private const val KEY_VIDEO_RESOLUTION = "video_resolution"
        private const val KEY_VIDEO_HDR_ENABLED = "video_hdr_enabled"
        private const val KEY_LAST_HDR_RESULT = "last_hdr_result"
        private const val KEY_VIDEO_BITRATE_MBPS = "video_bitrate_mbps"
        private const val KEY_SENSOR_DEBUG_MODE_ENABLED = "sensor_debug_mode_enabled"
        private const val KEY_LONGITUDINAL_MOTION_OVERLAY = "longitudinal_motion_overlay"
        private const val KEY_INCIDENT_SENSITIVITY = "incident_sensitivity"
        private const val KEY_CAMERA_LENS = "camera_lens"
        private const val KEY_EXPOSURE_MODE = "exposure_mode"
        private const val KEY_DEFAULT_MEDIA_LIBRARY_TAB = "default_media_library_tab"
        private const val KEY_RECORDING_GALLERY_MODE = "recording_gallery_mode"
        private const val KEY_CAR_TRIGGER = "car_trigger"
        private const val KEY_CAR_BLUETOOTH_ADDRESS = "car_bluetooth_address"
        private const val KEY_CAR_BLUETOOTH_NAME = "car_bluetooth_name"
        private const val KEY_LEGACY_BLE_NAME = "car_bluetooth_broadcast_name"
        private const val KEY_CAR_WIFI_BROADCAST_SSID = "car_wifi_broadcast_ssid"
        private const val KEY_CAR_WIFI_SSID = "car_wifi_ssid"
        private const val KEY_CAR_REARM_PENDING = "car_rearm_pending"
        private const val GIB = 1024L * 1024L * 1024L
    }
}
