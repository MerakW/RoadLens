package dev.roadlens.dashcam.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.StringRes
import androidx.camera.view.PreviewView
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import dev.roadlens.dashcam.MainActivity
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.camera.DashCamRecorder
import dev.roadlens.dashcam.camera.HdrRecordingResult
import dev.roadlens.dashcam.device.DeviceHealthMonitor
import dev.roadlens.dashcam.location.LocationTelemetry
import dev.roadlens.dashcam.motion.IncidentMotionDetector
import dev.roadlens.dashcam.motion.LongitudinalMotion
import dev.roadlens.dashcam.motion.SensorTelemetryRecorder
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.storage.RecordingMetadataStore
import dev.roadlens.dashcam.storage.SegmentStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Owns CameraX independently of MainActivity so an active recording can
 * continue when the app is backgrounded or the display turns off.
 *
 * The service must be created from a visible Activity because camera is a
 * while-in-use permission on modern Android versions.
 */
class RecordingService : Service(), LifecycleOwner, DeviceHealthMonitor.Listener {

    enum class State {
        INITIALIZING,
        READY,
        STARTING,
        RECORDING,
        STOPPING,
        ERROR,
    }

    data class Snapshot(
        val state: State,
        val recordedDurationNanos: Long,
        val errorMessage: String? = null,
        val selectedCamera: AppSettings.CameraMode = AppSettings.CameraMode.REAR_MAIN,
        val availableCameraModes: Set<AppSettings.CameraMode> = emptySet(),
        val exposureMode: AppSettings.ExposureMode = AppSettings.ExposureMode.GLARE_REDUCTION,
        val batteryLevelPercent: Int? = null,
        val batteryCharging: Boolean = false,
        val thermalStatus: Int = DeviceHealthMonitor.THERMAL_STATUS_NONE,
        val audioActive: Boolean = false,
        val carModeArmed: Boolean = false,
        val noticeId: Long = 0L,
        val noticeMessage: String? = null,
    )

    interface Client {
        fun onRecordingServiceSnapshot(snapshot: Snapshot)
        fun onRecordingServiceSegmentFinalized(
            segment: SegmentStore.Segment,
            error: Throwable?,
        )
        fun onManualEventSaved(success: Boolean)
        fun onAutomaticIncidentDetected(
            accelerationMetersPerSecondSquared: Float,
            rotationRadiansPerSecond: Float,
        )
        fun onAutomaticIncidentProtectionFinished(changedCount: Int, success: Boolean)
    }

    private enum class EventReason {
        MANUAL,
        INCIDENT,
    }

    private data class PendingEvent(
        val id: String,
        val reason: EventReason,
        val triggerAtMs: Long,
        val windowStartMs: Long,
        val windowEndMs: Long,
        val triggerLocation: RecordingMetadataStore.GeoPoint?,
        val debugTelemetryEnabled: Boolean,
    )

    inner class LocalBinder : Binder() {
        fun service(): RecordingService = this@RecordingService
    }

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val storageExecutor = Executors.newSingleThreadExecutor()
    private lateinit var segmentStore: SegmentStore
    private lateinit var locationTelemetry: LocationTelemetry
    private lateinit var appSettings: AppSettings
    private lateinit var incidentMotionDetector: IncidentMotionDetector
    private lateinit var sensorTelemetryRecorder: SensorTelemetryRecorder
    private lateinit var deviceHealthMonitor: DeviceHealthMonitor
    private var prepared = false
    private var recorder: DashCamRecorder? = null
    private var client: Client? = null
    private var attachedPreview: PreviewView? = null
    private val pendingEvents = mutableListOf<PendingEvent>()
    private var incidentNoticeText: String? = null
    private var manualEventsPreparing = 0
    private val segmentStartLocations = mutableMapOf<String, RecordingMetadataStore.GeoPoint?>()
    private val segmentCameraModes = mutableMapOf<String, AppSettings.CameraMode>()
    private var noticeSequence = 0L
    private var thermalBitrateReduced = false
    private var storageCheckInFlight = false
    private var lastStorageCheckAtMs = 0L
    private var safetyStopReason: String? = null
    private var recorderGeneration = 0L
    private var recorderStabilizationPreference = false
    private var recorderHdrPreference = false
    private var recorderVideoWidth = 1920
    private var recorderVideoHeight = 1080
    private var recorderBitrateBps = 0
    private var uhdUnavailable = false
    private var lastVideoFallbackNoticeGeneration = -1L
    private var startAttemptToken = 0L
    private var startRecoveryAttempts = 0
    private var restartAfterCameraReady = false
    private var carTrigger: AppSettings.CarTrigger? = null
    private val carModeArmed: Boolean get() = carTrigger != null
    private var carSignals: CarModeSignals? = null
    private var externalPowerConnected = false
    private var carSignalConnected = false
    private var carModeOwnsRecording = false
    private var sensorDebugSessionEnabled = false
    private var motionOverlaySessionEnabled = false
    private val longitudinalMotion = LongitudinalMotion()

    @Volatile
    private var latestMotionReading: IncidentMotionDetector.Reading? = null

    private val clearIncidentNoticeRunnable = Runnable {
        incidentNoticeText = null
        updateNotification()
    }

    private val carSignalStopRunnable = Runnable {
        if (!carModeArmed || carSignalConnected || !carModeOwnsRecording) {
            return@Runnable
        }
        carModeOwnsRecording = false
        restartAfterCameraReady = false
        stopRecordingInternal()
    }

    private var snapshot = Snapshot(State.INITIALIZING, 0L)

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)

        segmentStore = SegmentStore(this)
        locationTelemetry = LocationTelemetry(this)
        appSettings = AppSettings(this)
        snapshot = snapshot.copy(
            selectedCamera = appSettings.cameraMode,
            exposureMode = appSettings.exposureMode,
        )
        sensorTelemetryRecorder = SensorTelemetryRecorder()
        incidentMotionDetector = IncidentMotionDetector(
            context = this,
            onIncident = ::onIncidentMotion,
            onSample = ::onMotionSample,
        )
        deviceHealthMonitor = DeviceHealthMonitor(this, this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_PREPARE) prepare()
        if (!prepared) {
            if (intent?.action == ACTION_DISARM_CAR_MODE || intent?.action == ACTION_STOP) {
                appSettings.carRearmPending = false
                CarModeRecovery.cancel(this)
            } else {
                CarModeRecovery.notifyIfPending(this)
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> stopRecording()
            ACTION_SAVE_RECENT -> saveRecent(appSettings.manualSaveMinutes)
            ACTION_REFRESH_SETTINGS -> refreshRuntimeSettings()
            ACTION_DISARM_CAR_MODE -> disarmCarMode()
        }

        return if (recorder?.isSessionRequested() == true || carModeArmed) START_STICKY
        else START_NOT_STICKY
    }

    private fun prepare() {
        if (prepared) return
        createNotificationChannel()
        promoteToForeground()
        prepared = true
        deviceHealthMonitor.start()
        recoverInterruptedRecordings()
        if (appSettings.carRearmPending) {
            appSettings.carRearmPending = false
            CarModeRecovery.cancel(this)
            publishNotice(getString(R.string.car_rearm_notice))
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        createNotificationChannel()
        updateNotification()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        detachClient()
        if (!carModeArmed &&
            snapshot.state != State.STARTING &&
            snapshot.state != State.RECORDING &&
            snapshot.state != State.STOPPING
        ) {
            stopSelf()
        }
        return false
    }

    fun attachClient(previewView: PreviewView, client: Client) {
        prepare()
        this.client = client
        attachedPreview = previewView

        val activeRecorder = recorder
        if (activeRecorder == null) {
            createRecorder(previewView)
        } else {
            activeRecorder.attachPreview(previewView)
        }
        refreshRuntimeSettings()
        client.onRecordingServiceSnapshot(snapshot)
    }

    private fun createRecorder(
        previewView: PreviewView? = null,
        allowVideoStabilization: Boolean = true,
        allowUhd: Boolean = true,
        allowHdr: Boolean = true,
    ) {
        val generation = ++recorderGeneration
        recorderStabilizationPreference = appSettings.videoStabilizationEnabled
        val requestStabilization = allowVideoStabilization && recorderStabilizationPreference
        recorderHdrPreference = appSettings.videoHdrEnabled
        val requestHdr = allowHdr && recorderHdrPreference
        val requestedResolution = if (allowUhd && !uhdUnavailable) {
            appSettings.videoResolution
        } else {
            AppSettings.VideoResolution.FHD
        }
        recorderVideoWidth = requestedResolution.width
        recorderVideoHeight = requestedResolution.height
        recorderBitrateBps = appSettings.videoBitrateBps
        val requestUhd = requestedResolution == AppSettings.VideoResolution.UHD
        val generationListener = object : DashCamRecorder.Listener {
            private fun active(): Boolean = generation == recorderGeneration

            override fun onCameraReady(
                selectedCameraRole: DashCamRecorder.CameraRole,
                availableCameraRoles: Set<DashCamRecorder.CameraRole>,
            ) {
                if (active()) this@RecordingService.onCameraReady(
                    selectedCameraRole,
                    availableCameraRoles,
                )
            }

            override fun onSegmentStarted(
                segment: SegmentStore.PendingSegment,
                selectedCameraRole: DashCamRecorder.CameraRole,
            ) {
                if (active()) this@RecordingService.onSegmentStarted(segment, selectedCameraRole)
            }

            override fun onRecordingStarted(audioActive: Boolean) {
                if (active()) this@RecordingService.onRecordingStarted(audioActive)
            }

            override fun onRecordingStatus(recordedDurationNanos: Long) {
                if (active()) this@RecordingService.onRecordingStatus(recordedDurationNanos)
            }

            override fun onSegmentFinalized(segment: SegmentStore.Segment, error: Throwable?) {
                if (active()) this@RecordingService.onSegmentFinalized(segment, error)
            }

            override fun onRecordingStopped() {
                if (active()) this@RecordingService.onRecordingStopped()
            }

            override fun onAudioUnavailable() {
                if (active()) this@RecordingService.onAudioUnavailable()
            }

            override fun onError(message: String, throwable: Throwable?) {
                if (!active()) return
                val stabilizationConfigured = recorder?.videoStabilizationConfigured == true
                val hdrConfigured = recorder?.videoHdrConfigured == true
                val uhdRequested = recorder?.isUhdRequested == true
                if (hdrConfigured && snapshot.state != State.STOPPING) {
                    recorder?.hdrFailure?.let { appSettings.lastHdrResult = it }
                }
                when {
                    hdrConfigured && snapshot.state == State.STOPPING &&
                        message == getString(R.string.timestamp_overlay_failed) -> Unit
                    (stabilizationConfigured || hdrConfigured || uhdRequested) &&
                        snapshot.state == State.STARTING -> recoverTimedOutStart()
                    hdrConfigured &&
                        (snapshot.state == State.INITIALIZING || snapshot.state == State.READY) ->
                        retryCameraWithoutHdr()
                    hdrConfigured && snapshot.state == State.RECORDING &&
                        recorder?.isSessionRequested() == true -> {
                        stopRecording()
                        publishNotice(message)
                    }
                    stabilizationConfigured &&
                        (snapshot.state == State.INITIALIZING || snapshot.state == State.READY) ->
                        retryCameraWithoutStabilization()
                    uhdRequested &&
                        (snapshot.state == State.INITIALIZING || snapshot.state == State.READY) ->
                        retryCameraWithoutUhd()
                    else -> this@RecordingService.onError(message, throwable)
                }
            }
        }
        DashCamRecorder(
            context = this,
            lifecycleOwner = this,
            segmentStore = segmentStore,
            listener = generationListener,
            telemetryText = ::overlayTelemetryText,
            motionReading = { longitudinalMotion.readingAt(SystemClock.elapsedRealtimeNanos()) },
            initialCameraRole = appSettings.cameraMode.toCameraRole(),
            initialExposureCompensationEv = appSettings.exposureMode.compensationEv,
            initialAudioEnabled = appSettings.audioRecordingEnabled && hasAudioPermission(),
            videoStabilizationRequested = requestStabilization,
            videoHdrRequested = requestHdr,
            targetVideoWidth = requestedResolution.width,
            targetVideoHeight = requestedResolution.height,
            requestedBitrateBps = recorderBitrateBps,
        ).also {
            recorder = it
            previewView?.let(it::attachPreview)
            it.initialize()
        }
        if (requestStabilization || requestUhd || requestHdr) {
            mainHandler.postDelayed({
                if (generation != recorderGeneration || snapshot.state != State.INITIALIZING) {
                    return@postDelayed
                }
                when {
                    recorder?.videoHdrConfigured == true -> {
                        appSettings.lastHdrResult = HdrRecordingResult.START_TIMEOUT
                        retryCameraWithoutHdr()
                    }
                    recorder?.isUhdRequested == true -> retryCameraWithoutUhd()
                    recorder?.videoStabilizationConfigured == true ->
                        retryCameraWithoutStabilization()
                }
            }, STARTING_TIMEOUT_MS)
        }
    }

    private fun retryCameraWithoutHdr() {
        discardRecorder()
        updateSnapshot(State.INITIALIZING)
        createRecorder(attachedPreview, allowHdr = false)
    }

    private fun retryCameraWithoutStabilization() {
        discardRecorder()
        updateSnapshot(State.INITIALIZING)
        createRecorder(attachedPreview, allowVideoStabilization = false, allowHdr = false)
    }

    private fun retryCameraWithoutUhd() {
        uhdUnavailable = true
        discardRecorder()
        updateSnapshot(State.INITIALIZING)
        publishNotice(getString(R.string.video_resolution_unavailable))
        createRecorder(
            attachedPreview,
            allowVideoStabilization = false,
            allowUhd = false,
            allowHdr = false,
        )
    }

    fun detachClient(client: Client? = this.client) {
        if (client != null && this.client !== client) return

        attachedPreview?.let { recorder?.detachPreview(it) }
        attachedPreview = null
        this.client = null
    }

    fun startRecording() {
        carModeOwnsRecording = false
        mainHandler.removeCallbacks(carSignalStopRunnable)
        startRecoveryAttempts = 0
        restartAfterCameraReady = false
        beginRecordingStart()
    }

    private fun beginRecordingStart(): Boolean {
        val activeRecorder = recorder ?: run {
            updateSnapshot(State.ERROR, errorMessage = getString(R.string.camera_not_ready))
            return false
        }

        if (activeRecorder.isSessionRequested()) return false
        if (snapshot.thermalStatus >= DeviceHealthMonitor.THERMAL_STATUS_CRITICAL) {
            publishNotice(getString(R.string.recording_blocked_thermal))
            return false
        }
        if (segmentStore.usableBytes() < SegmentStore.DEFAULT_MIN_FREE_BYTES) {
            segmentStore.pruneOldest()
            if (segmentStore.usableBytes() < SegmentStore.DEFAULT_MIN_FREE_BYTES) {
                publishNotice(getString(R.string.recording_blocked_storage))
                return false
            }
        }
        thermalBitrateReduced =
            snapshot.thermalStatus >= DeviceHealthMonitor.THERMAL_STATUS_SEVERE
        activeRecorder.setVideoBitrateScale(
            if (thermalBitrateReduced) THERMAL_BITRATE_SCALE else 1f,
        )
        if (thermalBitrateReduced) {
            publishNotice(getString(R.string.recording_thermal_reduced))
        }
        if (recorderStabilizationPreference && !activeRecorder.videoStabilizationConfigured) {
            publishNotice(getString(R.string.video_stabilization_unavailable))
        }
        if (recorderHdrPreference && !activeRecorder.videoHdrConfigured) {
            val reason = appSettings.lastHdrResult?.takeUnless { it == HdrRecordingResult.ACTIVE }
            publishNotice(
                if (reason == null) getString(R.string.video_hdr_fallback)
                else getString(R.string.hdr_result_fallback, getString(reason.message)),
            )
        }
        safetyStopReason = null
        sensorDebugSessionEnabled = appSettings.sensorDebugModeEnabled
        motionOverlaySessionEnabled = appSettings.longitudinalMotionOverlayEnabled
        longitudinalMotion.reset()
        latestMotionReading = null
        updateSnapshot(State.STARTING, durationNanos = 0L)
        activeRecorder.startSession()
        scheduleStartWatchdog(recorderGeneration)
        return true
    }

    fun stopRecording() {
        disarmCarMode(stopManagedRecording = false)
        stopRecordingInternal()
    }

    private fun stopRecordingInternal() {
        val activeRecorder = recorder ?: return
        if (!activeRecorder.isSessionRequested()) return

        cancelStartWatchdog()
        restartAfterCameraReady = false
        updateSnapshot(State.STOPPING)
        activeRecorder.stopSession()
    }

    @StringRes
    fun armCarMode(): Int? {
        if (snapshot.state == State.INITIALIZING || snapshot.state == State.STOPPING ||
            snapshot.state == State.ERROR
        ) return R.string.car_mode_unavailable
        if (carModeArmed) return null

        val trigger = appSettings.carTrigger
        if (trigger != AppSettings.CarTrigger.POWER) {
            val signals = CarModeSignals(this, mainHandler, ::onCarSignalChanged) { message ->
                disarmCarMode(stopManagedRecording = false)
                publishNotice(getString(message))
            }
            val error = signals.start(appSettings, trigger)
            if (error != null) {
                signals.close()
                return error
            }
            carSignals = signals
        }
        carTrigger = trigger
        carSignalConnected = trigger == AppSettings.CarTrigger.POWER && externalPowerConnected
        appSettings.carRearmPending = true
        CarModeRecovery.cancel(this)
        // The original prepare command ran before arming and returned START_NOT_STICKY.
        startService(Intent(this, RecordingService::class.java).setAction(ACTION_KEEP_CAR_MODE))
        publishNotice(getString(carStatusMessage()))
        if (carSignalConnected) startCarModeRecording()
        return null
    }

    fun disarmCarMode() {
        disarmCarMode(stopManagedRecording = true)
    }

    private fun disarmCarMode(stopManagedRecording: Boolean) {
        if (!carModeArmed) return
        val shouldStop = stopManagedRecording && carModeOwnsRecording &&
            recorder?.isSessionRequested() == true
        if (stopManagedRecording && carModeOwnsRecording) restartAfterCameraReady = false
        clearCarMode()
        updateSnapshot(snapshot.state, noticeMessage = null)
        if (shouldStop) {
            stopRecordingInternal()
        } else if (client == null && recorder?.isSessionRequested() != true) {
            stopSelf()
        }
    }

    private fun clearCarMode() {
        appSettings.carRearmPending = false
        releaseCarTrigger()
    }

    private fun releaseCarTrigger() {
        mainHandler.removeCallbacks(carSignalStopRunnable)
        carSignals?.close()
        carSignals = null
        carTrigger = null
        carSignalConnected = false
        carModeOwnsRecording = false
    }

    private fun startCarModeRecording() {
        if (!carModeArmed || !carSignalConnected || snapshot.state != State.READY) return
        startRecoveryAttempts = 0
        restartAfterCameraReady = false
        carModeOwnsRecording = beginRecordingStart()
    }

    private fun onCarSignalChanged(connected: Boolean) {
        if (!carModeArmed || carSignalConnected == connected) return
        carSignalConnected = connected
        publishNotice(getString(carStatusMessage()))
        mainHandler.removeCallbacks(carSignalStopRunnable)
        if (connected) {
            startCarModeRecording()
        } else if (carModeOwnsRecording) {
            if (carTrigger == AppSettings.CarTrigger.WIFI_BROADCAST) {
                carSignalStopRunnable.run()
            } else {
                mainHandler.postDelayed(carSignalStopRunnable, CAR_SIGNAL_STOP_DELAY_MS)
            }
        }
    }

    @StringRes
    private fun carStatusMessage(): Int = when (carTrigger) {
        AppSettings.CarTrigger.BLUETOOTH_CONNECTION -> if (carSignalConnected) {
            R.string.car_mode_bluetooth_connected
        } else R.string.car_mode_waiting_bluetooth_connection
        AppSettings.CarTrigger.WIFI_BROADCAST -> if (carSignalConnected) {
            R.string.car_mode_wifi_broadcast_detected
        } else R.string.car_mode_waiting_wifi_broadcast
        AppSettings.CarTrigger.WIFI -> if (carSignalConnected) {
            R.string.car_mode_wifi_connected
        } else R.string.car_mode_waiting_wifi
        AppSettings.CarTrigger.POWER, null -> if (carSignalConnected) {
            R.string.car_mode_power_detected
        } else R.string.car_mode_waiting_power
    }

    fun currentSnapshot(): Snapshot = snapshot

    fun selectCamera(cameraMode: AppSettings.CameraMode): Boolean {
        if (snapshot.state != State.READY) return false
        return recorder?.selectCameraRole(cameraMode.toCameraRole()) == true
    }

    fun selectExposureMode(exposureMode: AppSettings.ExposureMode): Boolean {
        if (snapshot.state == State.INITIALIZING ||
            snapshot.state == State.STOPPING ||
            snapshot.state == State.ERROR
        ) return false
        val activeRecorder = recorder ?: return false
        appSettings.exposureMode = exposureMode
        activeRecorder.setExposureCompensation(exposureMode.compensationEv)
        updateSnapshot(snapshot.state, exposureMode = exposureMode)
        return true
    }

    fun saveRecent(minutes: Int = DEFAULT_PROTECTION_MINUTES): Boolean {
        val activeRecorder = recorder ?: return false
        if (snapshot.state != State.RECORDING || !activeRecorder.isSessionRequested()) return false

        val triggeredAtMs = System.currentTimeMillis()
        if (sensorDebugSessionEnabled) {
            sensorTelemetryRecorder.markEvent(
                event = "MANUAL_SAVE",
                wallTimeMs = triggeredAtMs,
                reading = latestMotionReading,
                location = locationTelemetry.currentSnapshot(),
                sensitivityId = appSettings.incidentSensitivity.id,
            )
        }
        val event = PendingEvent(
            id = UUID.randomUUID().toString(),
            reason = EventReason.MANUAL,
            triggerAtMs = triggeredAtMs,
            windowStartMs = triggeredAtMs - minutes.coerceAtLeast(1) * 60_000L,
            windowEndMs = triggeredAtMs,
            triggerLocation = locationTelemetry.currentSnapshot()?.toGeoPoint(),
            debugTelemetryEnabled = sensorDebugSessionEnabled,
        )
        pendingEvents += event
        manualEventsPreparing += 1
        val accepted = activeRecorder.requestCheckpoint()
        if (!accepted) {
            pendingEvents.remove(event)
            manualEventsPreparing = (manualEventsPreparing - 1).coerceAtLeast(0)
            return false
        }
        updateNotification()
        return true
    }

    private fun onCameraReady(
        selectedCameraRole: DashCamRecorder.CameraRole,
        availableCameraRoles: Set<DashCamRecorder.CameraRole>,
    ) {
        val selectedCamera = selectedCameraRole.toCameraMode()
        val availableCameraModes = availableCameraRoles.mapTo(linkedSetOf()) {
            it.toCameraMode()
        }
        appSettings.cameraMode = selectedCamera
        recorder?.hdrFailure?.let { appSettings.lastHdrResult = it }
        updateSnapshot(
            State.READY,
            durationNanos = 0L,
            selectedCamera = selectedCamera,
            availableCameraModes = availableCameraModes,
        )
        reportVideoResolutionFallback()
        if (applyIdleCapturePreferences()) return
        if (restartAfterCameraReady) {
            restartAfterCameraReady = false
            beginRecordingStart()
        } else if (recorder?.isSessionRequested() != true) {
            startCarModeRecording()
        }
    }

    private fun onSegmentStarted(
        segment: SegmentStore.PendingSegment,
        selectedCameraRole: DashCamRecorder.CameraRole,
    ) {
        val key = segment.file.absolutePath
        segmentStartLocations[key] = locationTelemetry.currentSnapshot()?.toGeoPoint()
        segmentCameraModes[key] = selectedCameraRole.toCameraMode()
        if (sensorDebugSessionEnabled) sensorTelemetryRecorder.startSegment(segment.file)
    }

    private fun onRecordingStarted(audioActive: Boolean) {
        cancelStartWatchdog()
        startRecoveryAttempts = 0
        if (recorder?.videoHdrConfigured == true) appSettings.lastHdrResult = HdrRecordingResult.ACTIVE
        locationTelemetry.start()
        configureIncidentDetector()
        updateSnapshot(State.RECORDING, durationNanos = 0L, audioActive = audioActive)
    }

    private fun onRecordingStatus(recordedDurationNanos: Long) {
        updateSnapshot(State.RECORDING, durationNanos = recordedDurationNanos)
        scheduleStorageSafetyCheck()
    }

    private fun onSegmentFinalized(segment: SegmentStore.Segment, error: Throwable?) {
        if (sensorDebugSessionEnabled) sensorTelemetryRecorder.finishSegment(segment.file)
        val key = segment.file.absolutePath
        segmentStore.recordMetadata(
            segment = segment,
            cameraModeId = segmentCameraModes.remove(key)?.id ?: snapshot.selectedCamera.id,
            startLocation = segmentStartLocations.remove(key),
            endLocation = locationTelemetry.currentSnapshot()?.toGeoPoint(),
        )
        client?.onRecordingServiceSegmentFinalized(segment, error)

        val recordingContinues = recorder?.isSessionRequested() == true
        val segmentEndMs = segment.startedAtMs + segment.durationMs
        val readyEvents = pendingEvents.filter { event ->
            !recordingContinues || event.windowEndMs <= segmentEndMs + EVENT_BOUNDARY_TOLERANCE_MS
        }
        pendingEvents.removeAll(readyEvents.toSet())

        if (error == null) {
            readyEvents.forEach { event ->
                val availableEndMs = if (recordingContinues) {
                    event.windowEndMs
                } else {
                    event.windowEndMs.coerceAtMost(segmentEndMs)
                }
                storageExecutor.execute {
                    val result = runCatching {
                        segmentStore.createEventClip(
                            eventId = event.id,
                            source = event.reason.toProtectionSource(),
                            triggerAtMs = event.triggerAtMs,
                            windowStartMs = event.windowStartMs,
                            windowEndMs = availableEndMs,
                            eventLocation = event.triggerLocation,
                        )
                    }.getOrNull()
                    if (result != null && event.debugTelemetryEnabled) {
                        sensorTelemetryRecorder.writeEventLog(
                            videoFile = result.recording.file,
                            startMs = result.recording.startedAtMs,
                            endMs = result.recording.startedAtMs +
                                result.recording.durationMs,
                        )
                    }
                    val saved = result != null
                    mainHandler.post { dispatchEventResult(event, saved) }
                }
            }
        } else {
            readyEvents.forEach { dispatchEventResult(it, success = false) }
        }

        // Event jobs are queued first, so loop pruning cannot remove their
        // source chunks before a lossless event copy completes.
        storageExecutor.execute { segmentStore.pruneOldest() }
    }

    private fun onRecordingStopped() {
        cancelStartWatchdog()
        locationTelemetry.stop()
        failPendingEvents()
        stopIncidentCapture()
        sensorTelemetryRecorder.finishActiveSegment()
        sensorDebugSessionEnabled = false
        latestMotionReading = null
        thermalBitrateReduced = false
        val previewForNextSession = attachedPreview
        val shouldPrepareNextSession = carModeArmed ||
            (client != null && previewForNextSession != null)

        // A SurfaceRequest supplied to the custom VideoCapture output is a one-shot
        // resource. Several CameraX/vendor combinations do not request another surface
        // when the same output object is toggled Off -> On after encoder EOS, which left
        // a second trip in STARTING forever. Recreate and rebind the idle capture pipeline
        // after every completed user session so the next Start receives a fresh surface.
        discardRecorder()

        updateSnapshot(
            if (shouldPrepareNextSession) State.INITIALIZING else State.READY,
            durationNanos = 0L,
            audioActive = false,
        )
        safetyStopReason?.let(::publishNotice)
        safetyStopReason = null
        if (shouldPrepareNextSession) {
            Log.i(TAG, "Preparing a fresh capture pipeline for the next recording session")
            createRecorder(previewForNextSession)
        } else {
            stopSelf()
        }
    }

    private fun onError(message: String, throwable: Throwable?) {
        cancelStartWatchdog()
        if (carModeArmed) clearCarMode()
        restartAfterCameraReady = false
        locationTelemetry.stop()
        failPendingEvents()
        stopIncidentCapture()
        sensorTelemetryRecorder.finishActiveSegment()
        sensorDebugSessionEnabled = false
        latestMotionReading = null
        thermalBitrateReduced = false
        val detail = throwable?.message?.takeIf { it.isNotBlank() }
        updateSnapshot(
            State.ERROR,
            errorMessage = if (detail == null) message else "$message: $detail",
            audioActive = false,
        )
    }

    private fun onAudioUnavailable() {
        updateSnapshot(snapshot.state, audioActive = false)
        publishNotice(getString(R.string.audio_unavailable_video_only))
    }

    private fun scheduleStartWatchdog(generation: Long) {
        val token = ++startAttemptToken
        mainHandler.postDelayed({
            if (token != startAttemptToken || generation != recorderGeneration ||
                snapshot.state != State.STARTING
            ) return@postDelayed
            recoverTimedOutStart()
        }, STARTING_TIMEOUT_MS)
    }

    private fun cancelStartWatchdog() {
        startAttemptToken += 1L
    }

    private fun recoverTimedOutStart() {
        cancelStartWatchdog()
        val preview = attachedPreview
        val allowVideoStabilization = recorder?.videoStabilizationConfigured != true
        val hdrConfigured = recorder?.videoHdrConfigured == true
        if (hdrConfigured) {
            appSettings.lastHdrResult = recorder?.hdrFailure ?: HdrRecordingResult.START_TIMEOUT
        }
        val uhdRequested = recorder?.isUhdRequested == true && !hdrConfigured
        if (uhdRequested) uhdUnavailable = true
        val shouldRetry = startRecoveryAttempts < MAX_START_RECOVERY_ATTEMPTS &&
            (preview != null || carModeArmed)
        startRecoveryAttempts += 1
        restartAfterCameraReady = shouldRetry
        discardRecorder()

        if (!shouldRetry && carModeArmed) clearCarMode()

        if (preview == null && !carModeArmed) {
            updateSnapshot(
                State.ERROR,
                durationNanos = 0L,
                errorMessage = getString(R.string.recording_start_timeout),
                audioActive = false,
            )
            stopSelf()
            return
        }

        updateSnapshot(State.INITIALIZING, durationNanos = 0L, audioActive = false)
        publishNotice(
            getString(
                if (shouldRetry) R.string.recording_start_retrying
                else R.string.recording_start_timeout,
            ),
        )
        createRecorder(
            preview,
            allowVideoStabilization = allowVideoStabilization,
            allowUhd = !uhdRequested,
            allowHdr = false,
        )
    }

    private fun discardRecorder() {
        recorderGeneration += 1L
        val previous = recorder
        recorder = null
        previous?.close()
    }

    override fun onDestroy() {
        cancelStartWatchdog()
        releaseCarTrigger()
        restartAfterCameraReady = false
        detachClient()
        discardRecorder()
        stopIncidentCapture()
        locationTelemetry.close()
        deviceHealthMonitor.close()
        sensorTelemetryRecorder.close()
        storageExecutor.shutdown()
        if (prepared) ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        mutableLibraryWriteBlocked.value = false
        super.onDestroy()
    }

    private fun updateSnapshot(
        state: State,
        durationNanos: Long = snapshot.recordedDurationNanos,
        errorMessage: String? = snapshot.errorMessage,
        selectedCamera: AppSettings.CameraMode = snapshot.selectedCamera,
        availableCameraModes: Set<AppSettings.CameraMode> = snapshot.availableCameraModes,
        exposureMode: AppSettings.ExposureMode = snapshot.exposureMode,
        batteryLevelPercent: Int? = snapshot.batteryLevelPercent,
        batteryCharging: Boolean = snapshot.batteryCharging,
        thermalStatus: Int = snapshot.thermalStatus,
        audioActive: Boolean = snapshot.audioActive,
        noticeId: Long = snapshot.noticeId,
        noticeMessage: String? = snapshot.noticeMessage,
    ) {
        snapshot = Snapshot(
            state = state,
            recordedDurationNanos = durationNanos,
            errorMessage = if (state == State.ERROR) errorMessage else null,
            selectedCamera = selectedCamera,
            availableCameraModes = availableCameraModes,
            exposureMode = exposureMode,
            batteryLevelPercent = batteryLevelPercent,
            batteryCharging = batteryCharging,
            thermalStatus = thermalStatus,
            audioActive = audioActive,
            carModeArmed = carModeArmed,
            noticeId = noticeId,
            noticeMessage = noticeMessage,
        )
        mutableLibraryWriteBlocked.value =
            state == State.STARTING || state == State.RECORDING || state == State.STOPPING
        client?.onRecordingServiceSnapshot(snapshot)
        updateNotification()
    }

    private fun promoteToForeground() {
        var serviceType = 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (appSettings.audioRecordingEnabled && hasAudioPermission()) {
                serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            locationTelemetry.canUseForegroundLocation()
        ) {
            serviceType = serviceType or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        }

        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            buildNotification(),
            serviceType,
        )
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java)
            .notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val statusText = when (snapshot.state) {
            State.RECORDING -> incidentNoticeText
                ?: if (manualEventsPreparing > 0) {
                    getString(R.string.notification_save_queued)
                } else {
                    getString(
                        if (snapshot.audioActive) {
                            R.string.notification_recording_with_audio
                        } else {
                            R.string.notification_recording
                        },
                    )
                }
            State.STARTING -> getString(R.string.notification_starting)
            State.STOPPING -> safetyStopReason ?: getString(R.string.notification_stopping)
            State.ERROR -> snapshot.errorMessage ?: getString(R.string.notification_error)
            else -> when {
                snapshot.carModeArmed -> snapshot.noticeMessage ?: getString(carStatusMessage())
                else -> snapshot.noticeMessage ?: getString(R.string.notification_ready)
            }
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(statusText)
            .setContentIntent(openIntent)
            .setOngoing(
                snapshot.state == State.RECORDING || snapshot.state == State.STARTING ||
                    snapshot.carModeArmed,
            )
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)

        if (snapshot.state == State.RECORDING) {
            val saveIntent = PendingIntent.getService(
                this,
                2,
                Intent(this, RecordingService::class.java).setAction(ACTION_SAVE_RECENT),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.R.drawable.ic_menu_save,
                getString(R.string.notification_save_recent, appSettings.manualSaveMinutes),
                saveIntent,
            )
        }

        if (snapshot.state == State.RECORDING || snapshot.state == State.STARTING) {
            val stopIntent = PendingIntent.getService(
                this,
                1,
                Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.R.drawable.ic_media_pause,
                getString(R.string.notification_stop),
                stopIntent,
            )
        }

        if (snapshot.carModeArmed) {
            val disarmIntent = PendingIntent.getService(
                this,
                3,
                Intent(this, RecordingService::class.java).setAction(ACTION_DISARM_CAR_MODE),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.car_mode_disarm),
                disarmIntent,
            )
        }

        return builder.build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setSound(null, null)
            enableVibration(false)
        }

        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun configureIncidentDetector() {
        val evaluateIncidents = appSettings.automaticIncidentProtectionEnabled || sensorDebugSessionEnabled
        val shouldRun = recorder?.isSessionRequested() == true &&
            (evaluateIncidents || motionOverlaySessionEnabled)
        if (shouldRun) {
            longitudinalMotion.reset()
            incidentMotionDetector.start(appSettings.incidentSensitivity, evaluateIncidents)
        } else {
            incidentMotionDetector.stop()
        }
    }

    private fun refreshRuntimeSettings() {
        configureIncidentDetector()
        recorder?.setExposureCompensation(appSettings.exposureMode.compensationEv)
        recorder?.setAudioEnabled(appSettings.audioRecordingEnabled && hasAudioPermission())
        promoteToForeground()
        if (snapshot.exposureMode != appSettings.exposureMode) {
            updateSnapshot(snapshot.state, exposureMode = appSettings.exposureMode)
        }
        applyIdleCapturePreferences()
    }

    private fun applyIdleCapturePreferences(): Boolean {
        if (snapshot.state != State.READY || recorder == null) return false
        if (appSettings.videoResolution != AppSettings.VideoResolution.UHD) {
            uhdUnavailable = false
        }
        val desiredWidth = if (
            appSettings.videoResolution == AppSettings.VideoResolution.UHD && !uhdUnavailable
        ) {
            AppSettings.VideoResolution.UHD.width
        } else {
            AppSettings.VideoResolution.FHD.width
        }
        if (recorderStabilizationPreference == appSettings.videoStabilizationEnabled &&
            recorderHdrPreference == appSettings.videoHdrEnabled &&
            recorderVideoWidth == desiredWidth &&
            recorderBitrateBps == appSettings.videoBitrateBps
        ) {
            return false
        }
        discardRecorder()
        updateSnapshot(State.INITIALIZING)
        createRecorder(attachedPreview)
        return true
    }

    private fun reportVideoResolutionFallback() {
        val activeRecorder = recorder ?: return
        if (!activeRecorder.isUhdRequested) return
        val width = activeRecorder.negotiatedVideoWidth
        val height = activeRecorder.negotiatedVideoHeight
        if (width <= 0 || height <= 0) return
        if (width >= AppSettings.VideoResolution.UHD.width &&
            height >= AppSettings.VideoResolution.UHD.height
        ) {
            return
        }
        if (lastVideoFallbackNoticeGeneration == recorderGeneration) return
        lastVideoFallbackNoticeGeneration = recorderGeneration
        uhdUnavailable = true
        recorderVideoWidth = width
        recorderVideoHeight = height
        publishNotice(getString(R.string.video_resolution_fallback, width, height))
    }

    private fun onMotionSample(reading: IncidentMotionDetector.Reading) {
        latestMotionReading = reading
        if (motionOverlaySessionEnabled) {
            longitudinalMotion.update(
                timestampNanos = reading.elapsedRealtimeNanos,
                longitudinal = reading.longitudinalMetersPerSecondSquared,
                vertical = reading.verticalMetersPerSecondSquared,
                bump = reading.verticalDominantBump,
            )
        }
        if (!sensorDebugSessionEnabled) return
        sensorTelemetryRecorder.record(
            reading = reading,
            location = locationTelemetry.currentSnapshot(),
            sensitivityId = appSettings.incidentSensitivity.id,
        )
    }

    private fun overlayTelemetryText(): String {
        val locationText = locationTelemetry.overlayText()
        if (!sensorDebugSessionEnabled) return locationText
        val reading = latestMotionReading
            ?: return "$locationText\n${getString(R.string.sensor_warming_up)}"
        fun Float?.value(decimals: Int = 1): String = this?.let {
            String.format(Locale.US, "%+.${decimals}f", it)
        } ?: "--"
        fun Boolean.flag(): Int = if (this) 1 else 0

        val axes = "DBG A${reading.accelerationMetersPerSecondSquared.value()} " +
            "L${reading.longitudinalMetersPerSecondSquared.value()} " +
            "LAT${reading.lateralMetersPerSecondSquared.value()} " +
            "V${reading.verticalMetersPerSecondSquared.value()}"
        val flags = "GYR ${reading.rotationRadiansPerSecond.value(2)} " +
            "B${reading.verticalDominantBump.flag()} " +
            "I${reading.impactCandidate.flag()} " +
            "S${reading.sustainedCandidate.flag()} " +
            "C${reading.combinedCandidate.flag()} " +
            "T${reading.thresholdTriggered.flag()}"
        return "$locationText\n$axes\n$flags"
    }

    private fun onIncidentMotion(reading: IncidentMotionDetector.Reading) {
        if (recorder?.isSessionRequested() != true ||
            !appSettings.automaticIncidentProtectionEnabled
        ) return

        client?.onAutomaticIncidentDetected(
            reading.accelerationMetersPerSecondSquared,
            reading.rotationRadiansPerSecond,
        )
        incidentNoticeText = getString(R.string.notification_incident_capturing)
        val eventId = UUID.randomUUID().toString()
        val triggeredAtMs = reading.wallTimeMs
        if (sensorDebugSessionEnabled) {
            sensorTelemetryRecorder.markEvent(
                event = "INCIDENT",
                wallTimeMs = triggeredAtMs,
                reading = reading,
                location = locationTelemetry.currentSnapshot(),
                sensitivityId = appSettings.incidentSensitivity.id,
            )
        }
        val event = PendingEvent(
            id = eventId,
            reason = EventReason.INCIDENT,
            triggerAtMs = triggeredAtMs,
            windowStartMs = triggeredAtMs - INCIDENT_PRE_CAPTURE_MS,
            windowEndMs = triggeredAtMs + INCIDENT_POST_CAPTURE_MS,
            triggerLocation = locationTelemetry.currentSnapshot()?.toGeoPoint(),
            debugTelemetryEnabled = sensorDebugSessionEnabled,
        )
        pendingEvents += event
        mainHandler.removeCallbacks(clearIncidentNoticeRunnable)
        updateNotification()

        mainHandler.postDelayed({
            if (pendingEvents.any { it.id == eventId }) {
                val accepted = recorder?.requestCheckpoint() == true
                if (!accepted) {
                    pendingEvents.removeAll { it.id == eventId }
                    dispatchEventResult(event, success = false)
                }
            }
        }, INCIDENT_POST_CAPTURE_MS)
    }

    private fun dispatchEventResult(event: PendingEvent, success: Boolean) {
        when (event.reason) {
            EventReason.MANUAL -> {
                manualEventsPreparing = (manualEventsPreparing - 1).coerceAtLeast(0)
                client?.onManualEventSaved(success)
            }

            EventReason.INCIDENT -> {
                val anotherIncidentPending = pendingEvents.any {
                    it.reason == EventReason.INCIDENT
                }
                incidentNoticeText = when {
                    anotherIncidentPending -> getString(R.string.notification_incident_capturing)
                    success -> getString(R.string.notification_incident_protected)
                    else -> getString(R.string.notification_incident_failed)
                }
                client?.onAutomaticIncidentProtectionFinished(
                    if (success) 1 else 0,
                    success,
                )
                if (!anotherIncidentPending) {
                    mainHandler.removeCallbacks(clearIncidentNoticeRunnable)
                    mainHandler.postDelayed(
                        clearIncidentNoticeRunnable,
                        INCIDENT_NOTICE_DURATION_MS,
                    )
                }
            }
        }
        updateNotification()
    }

    private fun stopIncidentCapture() {
        incidentMotionDetector.stop()
        longitudinalMotion.reset()
        incidentNoticeText = null
        manualEventsPreparing = 0
        segmentStartLocations.clear()
        segmentCameraModes.clear()
        pendingEvents.clear()
        mainHandler.removeCallbacks(clearIncidentNoticeRunnable)
    }

    override fun onBatteryStateChanged(state: DeviceHealthMonitor.BatteryState) {
        externalPowerConnected = state.externalPowerConnected
        if (snapshot.batteryLevelPercent != state.levelPercent ||
            snapshot.batteryCharging != state.charging
        ) {
            updateSnapshot(
                snapshot.state,
                batteryLevelPercent = state.levelPercent,
                batteryCharging = state.charging,
            )
        }
        if (carTrigger == AppSettings.CarTrigger.POWER) onCarSignalChanged(externalPowerConnected)
    }

    override fun onThermalStatusChanged(status: Int) {
        updateSnapshot(snapshot.state, thermalStatus = status)
        if (snapshot.state != State.RECORDING && snapshot.state != State.STARTING) return

        when {
            status >= DeviceHealthMonitor.THERMAL_STATUS_CRITICAL -> {
                stopForSafety(getString(R.string.recording_stopped_thermal))
            }
            status >= DeviceHealthMonitor.THERMAL_STATUS_SEVERE && !thermalBitrateReduced -> {
                thermalBitrateReduced = true
                val adjusted = recorder?.setVideoBitrateScale(THERMAL_BITRATE_SCALE) == true
                publishNotice(
                    getString(
                        if (adjusted) R.string.recording_thermal_reduced
                        else R.string.recording_thermal_warning,
                    ),
                )
            }
            status <= DeviceHealthMonitor.THERMAL_STATUS_MODERATE && thermalBitrateReduced -> {
                thermalBitrateReduced = false
                recorder?.setVideoBitrateScale(1f)
                publishNotice(getString(R.string.recording_thermal_recovered))
            }
        }
    }

    private fun recoverInterruptedRecordings() {
        storageExecutor.execute {
            val result = segmentStore.recoverInterruptedRecordings()
            if (result.recoveredCount == 0 && result.removedEmptyCount == 0 &&
                result.unreadableCount == 0
            ) return@execute
            mainHandler.post {
                publishNotice(
                    getString(
                        R.string.recording_recovery_result,
                        result.recoveredCount,
                        result.removedEmptyCount,
                        result.unreadableCount,
                    ),
                )
            }
        }
    }

    private fun scheduleStorageSafetyCheck() {
        val now = SystemClock.elapsedRealtime()
        if (storageCheckInFlight || now - lastStorageCheckAtMs < STORAGE_CHECK_INTERVAL_MS) return
        storageCheckInFlight = true
        lastStorageCheckAtMs = now
        storageExecutor.execute {
            segmentStore.pruneOldest()
            val freeBytes = segmentStore.usableBytes()
            mainHandler.post {
                storageCheckInFlight = false
                if ((snapshot.state == State.RECORDING || snapshot.state == State.STARTING) &&
                    freeBytes < SegmentStore.DEFAULT_MIN_FREE_BYTES
                ) {
                    stopForSafety(getString(R.string.recording_stopped_storage))
                }
            }
        }
    }

    private fun stopForSafety(message: String) {
        if (snapshot.state != State.RECORDING && snapshot.state != State.STARTING) return
        safetyStopReason = message
        stopRecording()
    }

    private fun publishNotice(message: String) {
        noticeSequence += 1L
        updateSnapshot(
            snapshot.state,
            noticeId = noticeSequence,
            noticeMessage = message,
        )
    }

    private fun hasAudioPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun failPendingEvents() {
        val unfinished = pendingEvents.toList()
        pendingEvents.clear()
        unfinished.forEach { dispatchEventResult(it, success = false) }
    }

    private fun AppSettings.CameraMode.toCameraRole(): DashCamRecorder.CameraRole = when (this) {
        AppSettings.CameraMode.REAR_MAIN -> DashCamRecorder.CameraRole.REAR_MAIN
        AppSettings.CameraMode.REAR_ULTRA_WIDE -> DashCamRecorder.CameraRole.REAR_ULTRA_WIDE
        AppSettings.CameraMode.FRONT -> DashCamRecorder.CameraRole.FRONT
    }

    private fun DashCamRecorder.CameraRole.toCameraMode(): AppSettings.CameraMode = when (this) {
        DashCamRecorder.CameraRole.REAR_MAIN -> AppSettings.CameraMode.REAR_MAIN
        DashCamRecorder.CameraRole.REAR_ULTRA_WIDE -> AppSettings.CameraMode.REAR_ULTRA_WIDE
        DashCamRecorder.CameraRole.FRONT -> AppSettings.CameraMode.FRONT
    }

    private fun EventReason.toProtectionSource(): RecordingMetadataStore.ProtectionSource =
        when (this) {
            EventReason.MANUAL -> RecordingMetadataStore.ProtectionSource.MANUAL
            EventReason.INCIDENT -> RecordingMetadataStore.ProtectionSource.INCIDENT
        }

    private fun LocationTelemetry.Snapshot.toGeoPoint(): RecordingMetadataStore.GeoPoint =
        RecordingMetadataStore.GeoPoint(latitude = latitude, longitude = longitude)

    companion object {
        private val mutableLibraryWriteBlocked = MutableStateFlow(false)
        val libraryWriteStatus = mutableLibraryWriteBlocked.asStateFlow()
        val libraryWriteBlocked: Boolean get() = libraryWriteStatus.value

        const val ACTION_PREPARE = "dev.roadlens.dashcam.action.PREPARE"
        const val ACTION_STOP = "dev.roadlens.dashcam.action.STOP"
        const val ACTION_SAVE_RECENT = "dev.roadlens.dashcam.action.SAVE_RECENT"
        const val ACTION_REFRESH_SETTINGS =
            "dev.roadlens.dashcam.action.REFRESH_SETTINGS"
        const val ACTION_DISARM_CAR_MODE =
            "dev.roadlens.dashcam.action.DISARM_CAR_MODE"
        private const val ACTION_KEEP_CAR_MODE = "dev.roadlens.dashcam.action.KEEP_CAR_MODE"

        const val DEFAULT_PROTECTION_MINUTES = 3

        private const val CHANNEL_ID = "roadlens_recording"
        private const val NOTIFICATION_ID = 101
        private const val INCIDENT_PRE_CAPTURE_MS = 30_000L
        private const val INCIDENT_POST_CAPTURE_MS = 30_000L
        private const val INCIDENT_NOTICE_DURATION_MS = 10_000L
        private const val EVENT_BOUNDARY_TOLERANCE_MS = 2_000L
        private const val STORAGE_CHECK_INTERVAL_MS = 15_000L
        private const val STARTING_TIMEOUT_MS = 8_000L
        private const val MAX_START_RECOVERY_ATTEMPTS = 1
        private const val CAR_SIGNAL_STOP_DELAY_MS = 30_000L
        private const val THERMAL_BITRATE_SCALE = 0.65f
        private const val TAG = "RecordingService"
    }
}
