package dev.roadlens.dashcam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.roadlens.dashcam.databinding.ActivitySettingsBinding
import dev.roadlens.dashcam.motion.IncidentMotionDetector
import dev.roadlens.dashcam.service.RecordingService
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.storage.SegmentStore
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private lateinit var settings: AppSettings
    private var recordingActive = false
    private val audioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        settings.audioRecordingEnabled = granted
        binding.audioRecordingSwitch.isChecked = granted
        Toast.makeText(
            this,
            if (granted) R.string.audio_permission_granted else R.string.audio_permission_denied,
            Toast.LENGTH_LONG,
        ).show()
        notifyRecordingServiceOfSettingsChange()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()
        applySafeAreaInsets()

        settings = AppSettings(this)
        recordingActive = intent.getBooleanExtra(EXTRA_RECORDING_ACTIVE, false)
        binding.backButton.setOnClickListener { finish() }
        binding.importPublicButton.setOnClickListener { confirmPublicImport() }
        binding.importPublicButton.isEnabled = !recordingActive
        bindBrightness()
        bindSaverDelay()
        bindStorageLimit()
        bindManualSaveDuration()
        bindDefaultMediaLibraryTab()
        bindExposure()
        bindAudioRecording()
        bindIncidentProtection()
        bindSensorDebugMode()
        binding.motionOverlaySwitch.isChecked = settings.longitudinalMotionOverlayEnabled
        binding.motionOverlaySwitch.setOnCheckedChangeListener { _, checked ->
            settings.longitudinalMotionOverlayEnabled = checked
        }
    }

    private fun bindBrightness() {
        val min = AppSettings.MIN_BRIGHTNESS_PERCENT
        binding.brightnessSlider.valueFrom = min.toFloat()
        binding.brightnessSlider.valueTo = AppSettings.MAX_BRIGHTNESS_PERCENT.toFloat()
        binding.brightnessSlider.stepSize = 1f
        binding.brightnessSlider.value = settings.saverBrightnessPercent.toFloat()
        updateBrightnessLabel(settings.saverBrightnessPercent)
        binding.brightnessSlider.addOnChangeListener { _, value, fromUser ->
            val percent = value.toInt()
            updateBrightnessLabel(percent)
            if (fromUser) settings.saverBrightnessPercent = percent
        }
    }

    private fun updateBrightnessLabel(percent: Int) {
        binding.brightnessValueText.text = getString(R.string.percent_value, percent)
    }

    private fun bindSaverDelay() {
        binding.saverDelayTabs.check(
            when (settings.saverDelaySeconds) {
                15 -> R.id.saverDelay15
                60 -> R.id.saverDelay60
                else -> R.id.saverDelay30
            },
        )
        binding.saverDelayTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.saverDelaySeconds = when (checkedId) {
                R.id.saverDelay15 -> 15
                R.id.saverDelay60 -> 60
                else -> 30
            }
        }
    }

    private fun bindStorageLimit() {
        binding.storageLimitSlider.valueFrom = AppSettings.MIN_STORAGE_LIMIT_GIB.toFloat()
        binding.storageLimitSlider.valueTo = AppSettings.MAX_STORAGE_LIMIT_GIB.toFloat()
        binding.storageLimitSlider.stepSize = AppSettings.STORAGE_LIMIT_STEP_GIB.toFloat()
        binding.storageLimitSlider.value = settings.storageLimitGiB.toFloat()
        updateStorageLimitLabel(settings.storageLimitGiB)
        binding.storageLimitSlider.addOnChangeListener { _, value, fromUser ->
            val gib = value.toInt()
            updateStorageLimitLabel(gib)
            if (fromUser) settings.storageLimitGiB = gib
        }
    }

    private fun updateStorageLimitLabel(gib: Int) {
        binding.storageLimitValueText.text = getString(R.string.gib_value, gib)
    }

    private fun bindManualSaveDuration() {
        binding.manualSaveTabs.check(
            when (settings.manualSaveMinutes) {
                1 -> R.id.manualSave1
                5 -> R.id.manualSave5
                else -> R.id.manualSave3
            },
        )
        binding.manualSaveTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.manualSaveMinutes = when (checkedId) {
                R.id.manualSave1 -> 1
                R.id.manualSave5 -> 5
                else -> 3
            }
            notifyRecordingServiceOfSettingsChange()
        }
    }

    private fun bindDefaultMediaLibraryTab() {
        binding.defaultMediaTabs.check(
            when (settings.defaultMediaLibraryTab) {
                AppSettings.MediaLibraryTab.ALL -> R.id.defaultMediaAll
                AppSettings.MediaLibraryTab.INCIDENT -> R.id.defaultMediaIncident
                AppSettings.MediaLibraryTab.SAVED -> R.id.defaultMediaSaved
                AppSettings.MediaLibraryTab.LOOP -> R.id.defaultMediaLoop
            },
        )
        binding.defaultMediaTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.defaultMediaLibraryTab = when (checkedId) {
                R.id.defaultMediaIncident -> AppSettings.MediaLibraryTab.INCIDENT
                R.id.defaultMediaSaved -> AppSettings.MediaLibraryTab.SAVED
                R.id.defaultMediaLoop -> AppSettings.MediaLibraryTab.LOOP
                else -> AppSettings.MediaLibraryTab.ALL
            }
        }
    }

    private fun bindExposure() {
        binding.exposureTabs.check(
            when (settings.exposureMode) {
                AppSettings.ExposureMode.STANDARD -> R.id.exposureStandard
                AppSettings.ExposureMode.GLARE_REDUCTION -> R.id.exposureGlareReduction
                AppSettings.ExposureMode.STRONG_GLARE_REDUCTION ->
                    R.id.exposureStrongGlareReduction
            },
        )
        binding.exposureTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.exposureMode = when (checkedId) {
                R.id.exposureStandard -> AppSettings.ExposureMode.STANDARD
                R.id.exposureStrongGlareReduction ->
                    AppSettings.ExposureMode.STRONG_GLARE_REDUCTION
                else -> AppSettings.ExposureMode.GLARE_REDUCTION
            }
            notifyRecordingServiceOfSettingsChange()
        }
    }

    private fun bindAudioRecording() {
        val permissionGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (settings.audioRecordingEnabled && !permissionGranted) {
            settings.audioRecordingEnabled = false
        }
        binding.audioRecordingSwitch.isChecked =
            settings.audioRecordingEnabled && permissionGranted
        binding.audioRecordingSwitch.isEnabled = !recordingActive
        binding.audioRecordingHelp.setText(
            if (recordingActive) {
                R.string.audio_recording_change_after_stop
            } else {
                R.string.audio_recording_explanation
            },
        )
        binding.audioRecordingSwitch.setOnCheckedChangeListener { _, checked ->
            if (checked && ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.RECORD_AUDIO,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                settings.audioRecordingEnabled = checked
                notifyRecordingServiceOfSettingsChange()
            }
        }
    }

    private fun bindIncidentProtection() {
        val detectorAvailable = IncidentMotionDetector(
            context = this,
            onIncident = {},
        ).isAvailable
        if (!detectorAvailable) settings.automaticIncidentProtectionEnabled = false
        binding.incidentProtectionSwitch.isChecked =
            settings.automaticIncidentProtectionEnabled && detectorAvailable
        binding.incidentProtectionSwitch.isEnabled = detectorAvailable

        binding.incidentSensitivityTabs.check(
            when (settings.incidentSensitivity) {
                AppSettings.IncidentSensitivity.HIGH -> R.id.incidentSensitivityHigh
                AppSettings.IncidentSensitivity.BALANCED -> R.id.incidentSensitivityBalanced
                AppSettings.IncidentSensitivity.LOW -> R.id.incidentSensitivityLow
            },
        )
        binding.incidentSensitivityTabs.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            settings.incidentSensitivity = when (checkedId) {
                R.id.incidentSensitivityHigh -> AppSettings.IncidentSensitivity.HIGH
                R.id.incidentSensitivityLow -> AppSettings.IncidentSensitivity.LOW
                else -> AppSettings.IncidentSensitivity.BALANCED
            }
            notifyRecordingServiceOfSettingsChange()
        }

        fun updateEnabledState(enabled: Boolean) {
            binding.incidentSensitivityTabs.isEnabled = enabled
            listOf(
                binding.incidentSensitivityHigh,
                binding.incidentSensitivityBalanced,
                binding.incidentSensitivityLow,
            ).forEach { it.isEnabled = enabled }
            binding.incidentSensitivityHelp.isEnabled = enabled
        }

        updateEnabledState(binding.incidentProtectionSwitch.isChecked)
        binding.incidentProtectionSwitch.setOnCheckedChangeListener { _, checked ->
            settings.automaticIncidentProtectionEnabled = checked
            updateEnabledState(checked)
            notifyRecordingServiceOfSettingsChange()
        }

        binding.incidentProtectionHelp.setText(
            if (detectorAvailable) R.string.incident_protection_explanation
            else R.string.incident_sensor_unavailable,
        )
    }

    private fun bindSensorDebugMode() {
        binding.sensorDebugSwitch.isChecked = settings.sensorDebugModeEnabled
        binding.sensorDebugSwitch.isEnabled = !recordingActive
        binding.sensorDebugHelp.setText(
            if (recordingActive) {
                R.string.sensor_debug_change_after_stop
            } else {
                R.string.sensor_debug_explanation
            },
        )
        binding.sensorDebugSwitch.setOnCheckedChangeListener { _, checked ->
            settings.sensorDebugModeEnabled = checked
        }
    }

    private fun notifyRecordingServiceOfSettingsChange() {
        if (!recordingActive) return
        startService(
            Intent(this, RecordingService::class.java)
                .setAction(RecordingService.ACTION_REFRESH_SETTINGS),
        )
    }

    private fun confirmPublicImport() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.import_public_title)
            .setMessage(R.string.import_public_message)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.move_recordings) { _, _ -> importPublicRecordings() }
            .show()
    }

    private fun importPublicRecordings() {
        binding.importPublicButton.isEnabled = false
        binding.importPublicButton.setText(R.string.moving_recordings)
        Thread {
            val result = SegmentStore(this).importPublicRecordings()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                binding.importPublicButton.isEnabled = true
                binding.importPublicButton.setText(R.string.import_public_recordings)
                Toast.makeText(
                    this,
                    getString(
                        R.string.import_public_result,
                        result.importedCount,
                        result.failedCount,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }.start()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, binding.root).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun applySafeAreaInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    companion object {
        const val EXTRA_RECORDING_ACTIVE = "recording_active"
    }
}
