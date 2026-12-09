package dev.roadlens.dashcam

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import com.google.android.material.snackbar.Snackbar
import dev.roadlens.dashcam.databinding.ActivityMainBinding
import dev.roadlens.dashcam.display.AmoledSaverController
import dev.roadlens.dashcam.service.RecordingService
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.storage.SegmentStore
import java.util.Locale
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity(), RecordingService.Client {

    private lateinit var binding: ActivityMainBinding
    private lateinit var segmentStore: SegmentStore
    private lateinit var amoledSaver: AmoledSaverController
    private lateinit var settings: AppSettings

    private var recordingService: RecordingService? = null
    private var serviceBound = false
    private var recordingUiActive = false
    private var recordingSessionActive = false
    private var recordingPulseActive = false
    private var recordingPulseBright = true
    private var recordingPulseShifted = false
    private var permissionRequestInFlight = false
    private var saveRequestFeedbackVisible = false
    private var lastNoticeId = 0L

    private val uiHandler = Handler(Looper.getMainLooper())
    private val restoreSaveButtonLabel = Runnable {
        saveRequestFeedbackVisible = false
        updateManualSaveControls(
            canSave = recordingService?.currentSnapshot()?.state ==
                RecordingService.State.RECORDING,
        )
    }
    private val recordingPulseRunnable = object : Runnable {
        override fun run() {
            if (!recordingPulseActive) return
            recordingPulseBright = !recordingPulseBright
            if (recordingPulseBright) {
                recordingPulseShifted = !recordingPulseShifted
                binding.recordingPulseGroup.alpha = 1f
                binding.recordingPulseGroup.translationX =
                    if (recordingPulseShifted) RECORDING_PULSE_SHIFT_X_PX else 0f
                binding.recordingPulseGroup.translationY =
                    if (recordingPulseShifted) RECORDING_PULSE_SHIFT_Y_PX else 0f
            } else {
                binding.recordingPulseGroup.alpha = 0f
            }
            uiHandler.postDelayed(this, RECORDING_PULSE_INTERVAL_MS)
        }
    }
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val service = (binder as? RecordingService.LocalBinder)?.service() ?: return
            recordingService = service
            serviceBound = true
            service.attachClient(binding.previewView, this@MainActivity)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceBound = false
            recordingService = null
            saveRequestFeedbackVisible = false
            stopRecordingUi()
            updateManualSaveControls(canSave = false)
            binding.statusText.text = getString(R.string.service_disconnected)
            applyRecordButtonState(RecordingService.State.INITIALIZING)
            binding.cameraButton.isEnabled = false
            binding.evButton.isEnabled = false
            binding.carModeButton.isEnabled = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()
        applySafeAreaInsets()

        settings = AppSettings(this)
        segmentStore = SegmentStore(this)
        amoledSaver = AmoledSaverController(
            activity = this,
            blackOverlay = binding.amoledSaverOverlay,
            movingStatusView = binding.saverRecordingStatus,
            movingActionView = binding.saverSaveRecentButton,
            recordingPulseView = binding.saverRecordingPulse,
            clockText = binding.saverTimeText,
            batteryIcon = binding.saverBatteryIcon,
            batteryText = binding.saverBatteryPercentText,
            eventText = binding.saverEventText,
            settings = settings,
        )

        binding.recordButton.setOnClickListener {
            val service = recordingService ?: return@setOnClickListener
            when (service.currentSnapshot().state) {
                RecordingService.State.RECORDING,
                RecordingService.State.STARTING,
                -> service.stopRecording()

                RecordingService.State.READY,
                RecordingService.State.ERROR,
                -> service.startRecording()

                else -> Unit
            }
        }

        binding.cameraButton.setOnClickListener {
            val service = recordingService ?: return@setOnClickListener
            val snapshot = service.currentSnapshot()
            val target = nextCameraMode(snapshot) ?: return@setOnClickListener
            if (!service.selectCamera(target)) {
                Toast.makeText(this, R.string.camera_switch_failed, Toast.LENGTH_LONG).show()
            }
        }

        binding.evButton.setOnClickListener {
            val service = recordingService ?: return@setOnClickListener
            val currentMode = service.currentSnapshot().exposureMode
            val modes = AppSettings.ExposureMode.entries
            val target = modes[(modes.indexOf(currentMode) + 1) % modes.size]
            if (!service.selectExposureMode(target)) {
                Toast.makeText(this, R.string.exposure_change_failed, Toast.LENGTH_LONG).show()
            }
        }

        binding.saveRecentButton.setOnClickListener {
            requestManualProtection()
        }

        binding.saverSaveRecentButton.setOnClickListener {
            requestManualProtection()
        }

        binding.carModeButton.setOnClickListener {
            val service = recordingService ?: return@setOnClickListener
            if (service.currentSnapshot().carModeArmed) {
                service.disarmCarMode()
            } else {
                val error = service.armCarMode() ?: return@setOnClickListener
                val snackbar = Snackbar.make(binding.root, error, Snackbar.LENGTH_LONG)
                if (error != R.string.car_mode_unavailable) {
                    snackbar.setAction(R.string.settings) {
                        when (error) {
                            R.string.car_wifi_location_off ->
                                startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                            else -> openSettings()
                        }
                    }
                }
                snackbar.show()
            }
        }

        binding.viewLatestButton.setOnClickListener {
            startActivity(Intent(this, RecordingsActivity::class.java))
        }

        binding.settingsButton.setOnClickListener { openSettings() }

        updateManualSaveControls(canSave = false)
        updateStorageText()
        ensureRequiredPermissions()
    }

    private fun openSettings() {
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .putExtra(SettingsActivity.EXTRA_RECORDING_ACTIVE, recordingSessionActive)
                .putExtra(
                    SettingsActivity.EXTRA_CAR_MODE_ARMED,
                    recordingService?.currentSnapshot()?.carModeArmed == true,
                ),
        )
    }

    override fun onStart() {
        super.onStart()
        if (!permissionRequestInFlight && hasRequiredRecordingPermissions()) {
            startAndBindRecordingService()
        }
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
        val edgeSpacing = resources.getDimensionPixelSize(R.dimen.screen_edge_spacing)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
            val safeInsets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout(),
            )

            binding.statusPanel.updateLayoutParams<FrameLayout.LayoutParams> {
                leftMargin = safeInsets.left + edgeSpacing
                topMargin = safeInsets.top + edgeSpacing
            }
            binding.statusPanel.post {
                binding.controlPanel.updateLayoutParams<FrameLayout.LayoutParams> {
                    leftMargin = safeInsets.left + edgeSpacing
                    topMargin = binding.statusPanel.bottom + edgeSpacing / 2
                }
            }
            windowInsets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    private fun requestManualProtection() {
        val service = recordingService
        val minutes = settings.manualSaveMinutes
        val accepted = service?.saveRecent(minutes) == true
        if (accepted) {
            saveRequestFeedbackVisible = true
            updateManualSaveControls(canSave = true)
            uiHandler.removeCallbacks(restoreSaveButtonLabel)
            uiHandler.postDelayed(restoreSaveButtonLabel, SAVE_FEEDBACK_DURATION_MS)
            Snackbar.make(
                binding.root,
                getString(R.string.save_recent_queued_feedback, minutes),
                Snackbar.LENGTH_SHORT,
            ).show()
        } else {
            Snackbar.make(
                binding.root,
                R.string.save_recent_unavailable_feedback,
                Snackbar.LENGTH_SHORT,
            ).show()
        }
    }

    private fun updateManualSaveControls(canSave: Boolean) {
        val label = if (saveRequestFeedbackVisible) {
            getString(R.string.save_recent_queued)
        } else {
            getString(R.string.save_recent, settings.manualSaveMinutes)
        }
        binding.saveRecentButton.isEnabled = canSave
        binding.saverSaveRecentButton.isEnabled = canSave
        binding.saveRecentButton.text = label
        binding.saverSaveRecentButton.text = label
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
    }

    private fun ensureRequiredPermissions() {
        val missing = buildList {
            if (!hasCameraPermission()) add(Manifest.permission.CAMERA)
            if (!hasLocationPermission()) {
                add(Manifest.permission.ACCESS_COARSE_LOCATION)
                add(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            if (settings.audioRecordingEnabled && !hasAudioPermission()) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT == Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this@MainActivity,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        if (missing.isNotEmpty()) {
            permissionRequestInFlight = true
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode != REQUEST_PERMISSIONS) return
        permissionRequestInFlight = false

        if (settings.audioRecordingEnabled && !hasAudioPermission()) {
            settings.audioRecordingEnabled = false
            Toast.makeText(this, R.string.audio_permission_denied_video_only, Toast.LENGTH_LONG)
                .show()
        }

        if (hasRequiredRecordingPermissions()) {
            startAndBindRecordingService()
        } else {
            binding.statusText.text = getString(R.string.camera_permission_required_status)
            Toast.makeText(
                this,
                getString(R.string.camera_permission_required),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasRequiredRecordingPermissions(): Boolean {
        val storageGranted = Build.VERSION.SDK_INT != Build.VERSION_CODES.P ||
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) == PackageManager.PERMISSION_GRANTED
        return hasCameraPermission() && storageGranted
    }

    private fun startAndBindRecordingService() {
        if (serviceBound) return

        val intent = Intent(this, RecordingService::class.java)
            .setAction(RecordingService.ACTION_PREPARE)

        try {
            ContextCompat.startForegroundService(this, intent)
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            binding.statusText.text = getString(R.string.service_start_failed)
            Toast.makeText(
                this,
                getString(R.string.service_start_failed_detail, t.message ?: getString(R.string.unknown)),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onRecordingServiceSnapshot(snapshot: RecordingService.Snapshot) {
        updateCameraButton(snapshot)
        updateExposureButton(snapshot)
        updateBattery(snapshot)
        updateCarModeButton(snapshot)
        if (snapshot.noticeId > lastNoticeId && !snapshot.noticeMessage.isNullOrBlank()) {
            lastNoticeId = snapshot.noticeId
            Snackbar.make(binding.root, snapshot.noticeMessage, Snackbar.LENGTH_LONG).show()
        }
        recordingSessionActive = snapshot.state == RecordingService.State.STARTING ||
            snapshot.state == RecordingService.State.RECORDING ||
            snapshot.state == RecordingService.State.STOPPING
        when (snapshot.state) {
            RecordingService.State.INITIALIZING -> {
                showRecordingStatus(false)
                binding.statusText.text = getString(R.string.initializing)
                applyRecordButtonState(snapshot.state)
                updateManualSaveControls(canSave = false)
                setNavigationEnabled(false)
            }

            RecordingService.State.READY -> {
                stopRecordingUi()
                binding.statusText.text = getString(R.string.ready)
                applyRecordButtonState(snapshot.state)
                saveRequestFeedbackVisible = false
                updateManualSaveControls(canSave = false)
                setNavigationEnabled(true)
                updateStorageText()
            }

            RecordingService.State.STARTING -> {
                showRecordingStatus(false)
                binding.statusText.text = getString(R.string.starting)
                applyRecordButtonState(snapshot.state)
                updateManualSaveControls(canSave = false)
                setNavigationEnabled(true)
            }

            RecordingService.State.RECORDING -> {
                startRecordingUi()
                showRecordingDuration(snapshot.recordedDurationNanos)
                applyRecordButtonState(snapshot.state)
                updateManualSaveControls(canSave = true)
                setNavigationEnabled(true)
            }

            RecordingService.State.STOPPING -> {
                stopRecordingUi()
                binding.statusText.text = getString(R.string.stopping)
                applyRecordButtonState(snapshot.state)
                updateManualSaveControls(canSave = false)
                setNavigationEnabled(false)
            }

            RecordingService.State.ERROR -> {
                stopRecordingUi()
                binding.statusText.text = getString(R.string.error)
                applyRecordButtonState(snapshot.state)
                saveRequestFeedbackVisible = false
                updateManualSaveControls(canSave = false)
                setNavigationEnabled(true)
                snapshot.errorMessage?.let {
                    Toast.makeText(this, it, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun applyRecordButtonState(state: RecordingService.State) {
        val appearance = when (state) {
            RecordingService.State.READY,
            RecordingService.State.ERROR,
            -> RecordButtonAppearance(
                text = R.string.start_recording,
                icon = R.drawable.ic_record_start,
                background = R.color.record_button_ready,
                iconColor = R.color.record_button_content,
                enabled = true,
            )

            RecordingService.State.STARTING -> RecordButtonAppearance(
                text = R.string.cancel_starting,
                icon = R.drawable.ic_record_pending,
                background = R.color.record_button_starting,
                iconColor = R.color.record_button_content,
                enabled = true,
            )

            RecordingService.State.RECORDING -> RecordButtonAppearance(
                text = R.string.stop_recording,
                icon = R.drawable.ic_record_stop,
                background = R.color.record_button_recording,
                iconColor = R.color.record_button_accent,
                enabled = true,
                outlined = true,
            )

            RecordingService.State.STOPPING -> RecordButtonAppearance(
                text = R.string.stopping_recording,
                icon = R.drawable.ic_record_stop,
                background = R.color.record_button_stopping,
                iconColor = R.color.record_button_muted,
                enabled = false,
            )

            RecordingService.State.INITIALIZING -> RecordButtonAppearance(
                text = R.string.start_recording,
                icon = R.drawable.ic_record_start,
                background = R.color.record_button_stopping,
                iconColor = R.color.record_button_muted,
                enabled = false,
            )
        }
        binding.recordButton.apply {
            text = getString(appearance.text)
            icon = AppCompatResources.getDrawable(this@MainActivity, appearance.icon)
            backgroundTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this@MainActivity, appearance.background),
            )
            iconTint = ColorStateList.valueOf(
                ContextCompat.getColor(this@MainActivity, appearance.iconColor),
            )
            strokeColor = ColorStateList.valueOf(
                ContextCompat.getColor(this@MainActivity, R.color.record_button_accent),
            )
            strokeWidth = if (appearance.outlined) {
                resources.getDimensionPixelSize(R.dimen.record_button_stroke_width)
            } else {
                0
            }
            isEnabled = appearance.enabled
        }
    }

    private data class RecordButtonAppearance(
        val text: Int,
        val icon: Int,
        val background: Int,
        val iconColor: Int,
        val enabled: Boolean,
        val outlined: Boolean = false,
    )

    override fun onRecordingServiceSegmentFinalized(
        segment: SegmentStore.Segment,
        error: Throwable?,
    ) {
        updateStorageText()

        if (error != null) {
            stopRecordingUi()
            binding.statusText.text = getString(R.string.segment_error)
            Toast.makeText(
                this,
                getString(
                    R.string.segment_finalize_error,
                    error.message ?: getString(R.string.unknown),
                ),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    override fun onManualEventSaved(success: Boolean) {
        updateStorageText()
        Snackbar.make(
            binding.root,
            getString(
                if (success) R.string.manual_event_saved else R.string.manual_event_save_failed,
                settings.manualSaveMinutes,
            ),
            Snackbar.LENGTH_LONG,
        ).show()
    }

    override fun onAutomaticIncidentDetected(
        accelerationMetersPerSecondSquared: Float,
        rotationRadiansPerSecond: Float,
    ) {
        amoledSaver.showIncidentDetected()
        Toast.makeText(
            this,
            getString(R.string.incident_detected),
            Toast.LENGTH_LONG,
        ).show()
    }

    override fun onAutomaticIncidentProtectionFinished(changedCount: Int, success: Boolean) {
        amoledSaver.showIncidentResult(success)
        updateStorageText()
        Toast.makeText(
            this,
            if (success) {
                getString(R.string.incident_protection_finished)
            } else {
                getString(R.string.incident_protection_failed)
            },
            Toast.LENGTH_LONG,
        ).show()
    }

    private fun startRecordingUi() {
        showRecordingStatus(true)
        if (recordingUiActive) return
        recordingUiActive = true
        amoledSaver.onRecordingStarted()
    }

    private fun showRecordingStatus(visible: Boolean) {
        binding.statusText.visibility = if (visible) View.GONE else View.VISIBLE
        binding.recordingStatusRow.visibility = if (visible) View.VISIBLE else View.GONE
        if (visible) startRecordingPulse() else stopRecordingPulse()
    }

    private fun startRecordingPulse() {
        if (recordingPulseActive) return
        recordingPulseActive = true
        recordingPulseBright = true
        recordingPulseShifted = false
        binding.recordingPulseGroup.alpha = 1f
        uiHandler.postDelayed(recordingPulseRunnable, RECORDING_PULSE_INTERVAL_MS)
    }

    private fun stopRecordingPulse() {
        recordingPulseActive = false
        recordingPulseBright = true
        recordingPulseShifted = false
        uiHandler.removeCallbacks(recordingPulseRunnable)
        binding.recordingPulseGroup.alpha = 1f
        binding.recordingPulseGroup.translationX = 0f
        binding.recordingPulseGroup.translationY = 0f
    }

    private fun stopRecordingUi() {
        showRecordingStatus(false)
        if (!recordingUiActive) return
        recordingUiActive = false
        amoledSaver.onRecordingStopped()
    }

    private fun showRecordingDuration(recordedDurationNanos: Long) {
        val seconds = TimeUnit.NANOSECONDS.toSeconds(recordedDurationNanos)
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60

        binding.recordingDurationText.text = String.format(
            Locale.US,
            "%02d:%02d:%02d",
            hours,
            minutes,
            secs,
        )
    }

    private fun setNavigationEnabled(enabled: Boolean) {
        binding.viewLatestButton.isEnabled = enabled
        binding.settingsButton.isEnabled = enabled
    }

    private fun updateCameraButton(snapshot: RecordingService.Snapshot) {
        val label = when (snapshot.selectedCamera) {
            AppSettings.CameraMode.REAR_MAIN -> R.string.camera_rear_main
            AppSettings.CameraMode.REAR_ULTRA_WIDE -> R.string.camera_rear_ultra_wide
            AppSettings.CameraMode.FRONT -> R.string.camera_front
        }
        binding.cameraButton.setText(label)
        binding.cameraButton.contentDescription = getString(label)
        binding.cameraButton.isEnabled = snapshot.state == RecordingService.State.READY &&
            snapshot.availableCameraModes.size > 1
    }

    private fun nextCameraMode(
        snapshot: RecordingService.Snapshot,
    ): AppSettings.CameraMode? {
        if (snapshot.availableCameraModes.size < 2) return null
        val orderedModes = listOf(
            AppSettings.CameraMode.REAR_MAIN,
            AppSettings.CameraMode.REAR_ULTRA_WIDE,
            AppSettings.CameraMode.FRONT,
        )
        val currentIndex = orderedModes.indexOf(snapshot.selectedCamera)
        return (1..orderedModes.size)
            .asSequence()
            .map { orderedModes[(currentIndex + it).mod(orderedModes.size)] }
            .firstOrNull { it in snapshot.availableCameraModes }
    }

    private fun updateExposureButton(snapshot: RecordingService.Snapshot) {
        val label = when (snapshot.exposureMode) {
            AppSettings.ExposureMode.STANDARD -> R.string.exposure_quick_standard
            AppSettings.ExposureMode.GLARE_REDUCTION -> R.string.exposure_quick_glare_reduction
            AppSettings.ExposureMode.STRONG_GLARE_REDUCTION ->
                R.string.exposure_quick_strong_glare_reduction
        }
        binding.evButton.setText(label)
        binding.evButton.contentDescription = getString(label)
        binding.evButton.isEnabled = snapshot.state == RecordingService.State.READY ||
            snapshot.state == RecordingService.State.STARTING ||
            snapshot.state == RecordingService.State.RECORDING
    }

    private fun updateCarModeButton(snapshot: RecordingService.Snapshot) {
        val armed = snapshot.carModeArmed
        binding.carModeButton.setText(
            if (armed) R.string.car_mode_disarm else R.string.car_mode_arm,
        )
        binding.carModeButton.backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                this,
                if (armed) R.color.roadlens_primary_container
                else R.color.roadlens_secondary_container,
            ),
        )
        binding.carModeButton.setTextColor(
            ContextCompat.getColor(
                this,
                if (armed) R.color.roadlens_on_primary_container
                else R.color.roadlens_on_secondary_container,
            ),
        )
        binding.carModeButton.isEnabled = armed ||
            snapshot.state == RecordingService.State.READY ||
            snapshot.state == RecordingService.State.STARTING ||
            snapshot.state == RecordingService.State.RECORDING
    }

    private fun updateBattery(snapshot: RecordingService.Snapshot) {
        binding.batteryIcon.setImageResource(
            if (snapshot.batteryCharging) {
                R.drawable.ic_battery_charging
            } else {
                R.drawable.ic_battery
            },
        )
        binding.batteryPercentText.text = snapshot.batteryLevelPercent?.let {
            getString(R.string.battery_percent, it)
        } ?: getString(R.string.battery_unknown)
        binding.batteryIcon.contentDescription = when {
            snapshot.batteryLevelPercent == null -> getString(R.string.battery_status)
            snapshot.batteryCharging -> getString(
                R.string.battery_percent_charging,
                snapshot.batteryLevelPercent,
            )
            else -> getString(R.string.battery_percent, snapshot.batteryLevelPercent)
        }
        amoledSaver.updateBattery(snapshot.batteryLevelPercent, snapshot.batteryCharging)
    }

    private fun updateStorageText() {
        val stats = segmentStore.stats()
        val totalGiB = stats.totalBytes.toDouble() / GIB
        val freeGiB = segmentStore.usableBytes().toDouble() / GIB
        binding.storageText.text = getString(
            R.string.storage_summary,
            totalGiB,
            freeGiB,
            stats.segmentCount,
            stats.protectedCount,
        )
    }

    override fun onStop() {
        stopRecordingUi()
        if (serviceBound) {
            recordingService?.detachClient(this)
            unbindService(serviceConnection)
            serviceBound = false
            recordingService = null
        }
        super.onStop()
    }

    override fun onDestroy() {
        stopRecordingPulse()
        uiHandler.removeCallbacks(restoreSaveButtonLabel)
        amoledSaver.onRecordingStopped()
        super.onDestroy()
    }

    companion object {
        private const val REQUEST_PERMISSIONS = 1001
        private const val GIB = 1024.0 * 1024.0 * 1024.0
        private const val RECORDING_PULSE_INTERVAL_MS = 750L
        private const val RECORDING_PULSE_SHIFT_X_PX = 2f
        private const val RECORDING_PULSE_SHIFT_Y_PX = 1f
        private const val SAVE_FEEDBACK_DURATION_MS = 1_500L
    }
}
