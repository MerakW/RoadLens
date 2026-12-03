package dev.roadlens.dashcam.settings

import android.content.Context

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
        private const val KEY_SENSOR_DEBUG_MODE_ENABLED = "sensor_debug_mode_enabled"
        private const val KEY_LONGITUDINAL_MOTION_OVERLAY = "longitudinal_motion_overlay"
        private const val KEY_INCIDENT_SENSITIVITY = "incident_sensitivity"
        private const val KEY_CAMERA_LENS = "camera_lens"
        private const val KEY_EXPOSURE_MODE = "exposure_mode"
        private const val KEY_DEFAULT_MEDIA_LIBRARY_TAB = "default_media_library_tab"
        private const val KEY_RECORDING_GALLERY_MODE = "recording_gallery_mode"
        private const val GIB = 1024L * 1024L * 1024L
    }
}
