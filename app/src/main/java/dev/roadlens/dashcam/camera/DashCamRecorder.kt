package dev.roadlens.dashcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.util.Log
import android.util.Size
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.VideoCapture
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.overlay.TimestampOverlay
import dev.roadlens.dashcam.motion.LongitudinalMotion
import dev.roadlens.dashcam.storage.SegmentStore
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Core recording engine shared by the Stage-1 UI and Stage-2 service lifecycle.
 *
 * Current behavior:
 * - user-selected rear main/ultra-wide/front camera, with rear main as default
 * - FHD preferred, HD/SD fallback
 * - gapless encoded stream with fixed-duration internal MP4 chunks
 * - timestamp burned into Preview + VideoCapture
 * - keyframe-aligned muxer rotation without restarting CameraX or the encoder
 * - oldest-file pruning after every finalized segment
 *
 * Internal chunks are a recovery/storage detail. User-visible events are built
 * separately and do not inherit the chunk boundaries.
 */
class DashCamRecorder(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val segmentStore: SegmentStore,
    private val listener: Listener,
    private val telemetryText: () -> String = { context.getString(R.string.gps_standby) },
    motionReading: () -> LongitudinalMotion.Reading? = { null },
    private val segmentDurationMs: Long = TimeUnit.MINUTES.toMillis(3),
    private val initialCameraRole: CameraRole = CameraRole.REAR_MAIN,
    initialExposureCompensationEv: Float = DEFAULT_EXPOSURE_COMPENSATION_EV,
    initialAudioEnabled: Boolean = false,
) : AutoCloseable {

    enum class CameraRole {
        REAR_MAIN,
        REAR_ULTRA_WIDE,
        FRONT,
    }

    interface Listener {
        fun onCameraReady(
            selectedCameraRole: CameraRole,
            availableCameraRoles: Set<CameraRole>,
        )
        fun onSegmentStarted(
            segment: SegmentStore.PendingSegment,
            selectedCameraRole: CameraRole,
        )
        fun onRecordingStarted(audioActive: Boolean)
        fun onRecordingStatus(recordedDurationNanos: Long)
        fun onSegmentFinalized(segment: SegmentStore.Segment, error: Throwable?)
        fun onRecordingStopped()
        fun onAudioUnavailable()
        fun onError(message: String, throwable: Throwable? = null)
    }

    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private var attachedPreviewView: PreviewView? = null
    private val timestampOverlay = TimestampOverlay(
        context = context,
        previewAspectRatio = {
            val previewView = attachedPreviewView
            if (previewView != null && previewView.width > 0 && previewView.height > 0) {
                previewView.width.toFloat() / previewView.height.toFloat()
            } else {
                VIDEO_ASPECT_RATIO
            }
        },
        telemetryText = telemetryText,
        motionReading = motionReading,
        onError = { throwable ->
            listener.onError(context.getString(R.string.timestamp_overlay_failed), throwable)
        }
    )

    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var videoCapture: VideoCapture<GaplessVideoOutput>? = null
    private var videoOutput: GaplessVideoOutput? = null
    private var useCaseGroup: UseCaseGroup? = null
    private data class CameraOption(
        val role: CameraRole,
        val selector: CameraSelector,
        val initialZoomRatio: Float,
    )

    private var cameraOptions: Map<CameraRole, CameraOption> = emptyMap()
    private var selectedCameraRole = CameraRole.REAR_MAIN
    private var boundCamera: Camera? = null
    private var requestedExposureCompensationEv = initialExposureCompensationEv
    private var audioEnabled = initialAudioEnabled

    private var cameraReady = false
    private var cameraBound = false
    private var recordingSurfaceReady = false
    private var sessionRequested = false

    @SuppressLint("RestrictedApi")
    fun initialize() {
        val future = ProcessCameraProvider.getInstance(context)

        future.addListener({
            try {
                val provider = future.get()
                cameraProvider = provider

                val preview = Preview.Builder().build().also {
                    this.preview = it
                    attachedPreviewView?.let { previewView ->
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                }

                val output = GaplessVideoOutput(
                    segmentStore = segmentStore,
                    callbackExecutor = mainExecutor,
                    chunkDurationMs = segmentDurationMs,
                    audioEnabled = audioEnabled,
                    listener = object : GaplessVideoOutput.Listener {
                        override fun onSurfaceReady() {
                            recordingSurfaceReady = true
                            maybeReportCameraReady()
                        }

                        override fun onStreamStarted(audioActive: Boolean) {
                            listener.onRecordingStarted(audioActive)
                        }

                        override fun onSegmentStarted(segment: SegmentStore.PendingSegment) {
                            listener.onSegmentStarted(segment, selectedCameraRole)
                        }

                        override fun onStatus(recordedDurationNanos: Long) {
                            listener.onRecordingStatus(recordedDurationNanos)
                        }

                        override fun onSegmentFinalized(
                            segment: SegmentStore.Segment,
                            error: Throwable?,
                        ) {
                            listener.onSegmentFinalized(segment, error)
                        }

                        override fun onStreamStopped() {
                            sessionRequested = false
                            listener.onRecordingStopped()
                        }

                        override fun onAudioUnavailable() {
                            listener.onAudioUnavailable()
                        }

                        override fun onError(message: String, throwable: Throwable) {
                            sessionRequested = false
                            Log.e(TAG, message, throwable)
                            listener.onError(context.getString(R.string.video_pipeline_failed), throwable)
                        }
                    },
                )
                videoOutput = output
                val capture = VideoCapture.Builder(output)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(
                                AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY,
                            )
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1920, 1080),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER,
                                ),
                            )
                            .build(),
                    )
                    .build()
                videoCapture = capture

                val group = UseCaseGroup.Builder()
                    .addUseCase(preview)
                    .addUseCase(capture)
                    .addEffect(timestampOverlay.effect)
                    .build()
                useCaseGroup = group

                cameraOptions = discoverCameraOptions(provider)
                val initialSelection = when {
                    initialCameraRole in cameraOptions -> initialCameraRole
                    CameraRole.REAR_MAIN in cameraOptions -> CameraRole.REAR_MAIN
                    CameraRole.REAR_ULTRA_WIDE in cameraOptions -> CameraRole.REAR_ULTRA_WIDE
                    CameraRole.FRONT in cameraOptions -> CameraRole.FRONT
                    else -> throw IllegalStateException("No usable camera is available")
                }

                bindCamera(provider, group, initialSelection)
            } catch (t: Throwable) {
                listener.onError(context.getString(R.string.camera_initialize_failed), t)
            }
        }, mainExecutor)
    }

    /**
     * Preview is an optional UI consumer. VideoCapture remains bound to the
     * service lifecycle when the Activity leaves the foreground.
     */
    fun attachPreview(previewView: PreviewView) {
        attachedPreviewView = previewView
        preview?.setSurfaceProvider(previewView.surfaceProvider)
    }

    fun detachPreview(previewView: PreviewView) {
        if (attachedPreviewView !== previewView) return

        preview?.setSurfaceProvider(null)
        attachedPreviewView = null
    }

    fun startSession() {
        if (!cameraReady) {
            listener.onError(context.getString(R.string.camera_not_ready))
            return
        }
        if (sessionRequested) return

        sessionRequested = videoOutput?.startSession() == true
        if (!sessionRequested) {
            listener.onError(context.getString(R.string.continuous_recording_start_failed))
        }
    }

    fun stopSession() {
        if (!sessionRequested) return
        if (videoOutput?.stopSession() != true) listener.onRecordingStopped()
    }

    fun isSessionRequested(): Boolean = videoOutput?.isSessionRequested() == true

    fun requestCheckpoint(): Boolean = videoOutput?.requestCheckpoint() == true

    fun setExposureCompensation(exposureCompensationEv: Float) {
        requestedExposureCompensationEv = exposureCompensationEv.coerceIn(-2f, 1f)
        boundCamera?.let(::applyExposureCompensation)
    }

    fun setAudioEnabled(enabled: Boolean) {
        audioEnabled = enabled
        videoOutput?.setAudioEnabled(enabled)
    }

    fun setVideoBitrateScale(scale: Float): Boolean =
        videoOutput?.setVideoBitrateScale(scale) ?: false

    /** Switches between detected camera roles only while recording is idle. */
    fun selectCameraRole(cameraRole: CameraRole): Boolean {
        if (sessionRequested || videoOutput?.isSessionRequested() == true) return false
        if (cameraRole !in cameraOptions) return false
        if (cameraRole == selectedCameraRole && cameraReady) return true

        val provider = cameraProvider ?: return false
        val group = useCaseGroup ?: return false
        val previousCameraRole = selectedCameraRole
        cameraReady = false

        return try {
            bindCamera(provider, group, cameraRole)
            true
        } catch (switchError: Throwable) {
            Log.w(TAG, "Unable to switch camera", switchError)
            runCatching {
                bindCamera(provider, group, previousCameraRole)
            }.onFailure { recoveryError ->
                listener.onError(context.getString(R.string.camera_restore_failed), recoveryError)
            }
            false
        }
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun discoverCameraOptions(
        provider: ProcessCameraProvider,
    ): Map<CameraRole, CameraOption> {
        val options = linkedMapOf<CameraRole, CameraOption>()
        val cameraInfos = provider.availableCameraInfos
        val backInfo = CameraSelector.DEFAULT_BACK_CAMERA
            .filter(cameraInfos)
            .firstOrNull()

        if (backInfo != null) {
            val backSelector = backInfo.cameraSelector
            options[CameraRole.REAR_MAIN] = CameraOption(
                role = CameraRole.REAR_MAIN,
                selector = backSelector,
                initialZoomRatio = 1f,
            )

            val minimumZoom = backInfo.zoomState.value?.minZoomRatio ?: 1f
            val ultraWideOption = if (minimumZoom < ULTRA_WIDE_ZOOM_THRESHOLD) {
                // Preferred path: logical multi-camera devices expose the
                // ultra-wide lens as a sub-1x zoom ratio. The camera HAL then
                // performs the physical-lens transition itself.
                CameraOption(
                    role = CameraRole.REAR_ULTRA_WIDE,
                    selector = backSelector,
                    initialZoomRatio = minimumZoom,
                )
            } else {
                discoverPhysicalUltraWide(provider, backInfo)
            }
            if (ultraWideOption != null) {
                options[CameraRole.REAR_ULTRA_WIDE] = ultraWideOption
            }
        }

        CameraSelector.DEFAULT_FRONT_CAMERA
            .filter(cameraInfos)
            .firstOrNull()
            ?.let { frontInfo ->
                options[CameraRole.FRONT] = CameraOption(
                    role = CameraRole.FRONT,
                    selector = frontInfo.cameraSelector,
                    initialZoomRatio = 1f,
                )
            }

        Log.i(TAG, "Detected camera roles: ${options.keys.joinToString()}")
        return options
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun discoverPhysicalUltraWide(
        provider: ProcessCameraProvider,
        logicalBackInfo: CameraInfo,
    ): CameraOption? {
        if (!logicalBackInfo.isLogicalMultiCameraSupported) return null

        val mainFieldOfViewScore = fieldOfViewScore(logicalBackInfo)
        val candidate = logicalBackInfo.physicalCameraInfos
            .mapNotNull { cameraInfo ->
                val intrinsicZoom = cameraInfo.intrinsicZoomRatio
                val fieldOfViewScore = fieldOfViewScore(cameraInfo)
                val isWiderByIntrinsicZoom = intrinsicZoom > 0f &&
                    intrinsicZoom < ULTRA_WIDE_ZOOM_THRESHOLD
                val isWiderByCharacteristics = fieldOfViewScore != null &&
                    mainFieldOfViewScore != null &&
                    fieldOfViewScore > mainFieldOfViewScore * MINIMUM_FOV_GAIN
                if (isWiderByIntrinsicZoom || isWiderByCharacteristics) {
                    Triple(cameraInfo, intrinsicZoom, fieldOfViewScore ?: 0f)
                } else {
                    null
                }
            }
            .maxWithOrNull(
                compareBy<Triple<CameraInfo, Float, Float>> { it.third }
                    .thenByDescending { -it.second },
            )
            ?.first
            ?: return null

        val physicalCameraId = runCatching {
            Camera2CameraInfo.from(candidate).cameraId
        }.getOrNull() ?: return null
        val physicalSelector = CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .setPhysicalCameraId(physicalCameraId)
            .build()
        if (runCatching { provider.hasCamera(physicalSelector) }.getOrDefault(false).not()) {
            return null
        }

        return CameraOption(
            role = CameraRole.REAR_ULTRA_WIDE,
            selector = physicalSelector,
            initialZoomRatio = 1f,
        )
    }

    @androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
    private fun fieldOfViewScore(cameraInfo: CameraInfo): Float? = runCatching {
        val camera2Info = Camera2CameraInfo.from(cameraInfo)
        val sensorSize = camera2Info.getCameraCharacteristic(
            CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE,
        ) ?: return null
        val focalLength = camera2Info.getCameraCharacteristic(
            CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS,
        )?.minOrNull() ?: return null
        if (focalLength <= 0f) return null
        sensorSize.width / focalLength
    }.getOrNull()

    private fun bindCamera(
        provider: ProcessCameraProvider,
        group: UseCaseGroup,
        cameraRole: CameraRole,
    ) {
        val option = cameraOptions[cameraRole]
            ?: throw IllegalArgumentException("Camera role is unavailable: $cameraRole")
        cameraReady = false
        cameraBound = false
        recordingSurfaceReady = false
        videoOutput?.resetSurfaceRequest()
        provider.unbindAll()
        boundCamera = provider.bindToLifecycle(lifecycleOwner, option.selector, group)
        selectedCameraRole = cameraRole
        cameraBound = true
        boundCamera?.let { camera ->
            applyZoomRatio(camera, option.initialZoomRatio)
            applyExposureCompensation(camera)
        }
        maybeReportCameraReady()
    }

    private fun maybeReportCameraReady() {
        if (cameraReady || !cameraBound || !recordingSurfaceReady) return
        cameraReady = true
        listener.onCameraReady(
            selectedCameraRole = selectedCameraRole,
            availableCameraRoles = cameraOptions.keys,
        )
    }

    override fun close() {
        sessionRequested = false
        cameraReady = false
        cameraBound = false
        recordingSurfaceReady = false
        videoOutput?.close()
        videoOutput = null
        preview?.setSurfaceProvider(null)
        preview = null
        useCaseGroup = null
        attachedPreviewView = null
        cameraProvider?.unbindAll()
        boundCamera = null
        cameraOptions = emptyMap()
        timestampOverlay.close()
    }

    private fun applyZoomRatio(camera: Camera, requestedZoomRatio: Float) {
        val zoomState = camera.cameraInfo.zoomState.value ?: return
        val safeZoomRatio = requestedZoomRatio.coerceIn(
            zoomState.minZoomRatio,
            zoomState.maxZoomRatio,
        )
        camera.cameraControl.setZoomRatio(safeZoomRatio)
            .addListener(
                { Log.d(TAG, "Initial zoom ratio requested: ${safeZoomRatio}x") },
                mainExecutor,
            )
    }

    private fun applyExposureCompensation(camera: Camera) {
        val exposureState = camera.cameraInfo.exposureState
        val range = exposureState.exposureCompensationRange
        val step = exposureState.exposureCompensationStep.toFloat()
        if (step == 0f || range.lower == 0 && range.upper == 0) return

        val requestedIndex = (requestedExposureCompensationEv / step).roundToInt()
        val safeIndex = requestedIndex.coerceIn(range.lower, range.upper)
        camera.cameraControl.setExposureCompensationIndex(safeIndex)
            .addListener(
                {
                    Log.d(
                        TAG,
                        "Exposure compensation requested: " +
                            "${requestedExposureCompensationEv} EV (index $safeIndex)",
                    )
                },
                mainExecutor,
            )
    }

    companion object {
        private const val TAG = "DashCamRecorder"
        private const val VIDEO_ASPECT_RATIO = 16f / 9f
        private const val DEFAULT_EXPOSURE_COMPENSATION_EV = -0.7f
        private const val ULTRA_WIDE_ZOOM_THRESHOLD = 0.95f
        private const val MINIMUM_FOV_GAIN = 1.15f
    }
}
