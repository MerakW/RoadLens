package dev.roadlens.dashcam.camera

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import androidx.camera.core.Camera
import androidx.camera.core.CameraInfo
import androidx.camera.core.DynamicRange
import androidx.camera.core.Preview
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.Quality
import androidx.camera.video.Recorder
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
    private val initialAudioEnabled: Boolean = false,
    private val videoStabilizationRequested: Boolean = false,
    private val videoHdrRequested: Boolean = false,
    private val targetVideoWidth: Int = 1920,
    private val targetVideoHeight: Int = 1080,
    private val requestedBitrateBps: Int = 0,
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
            mainExecutor.execute {
                if (!closed) listener.onError(context.getString(R.string.timestamp_overlay_failed), throwable)
            }
        },
        onHdrError = { throwable ->
            mainExecutor.execute {
                if (!closed && videoHdrConfigured) {
                    hdrFailure = (throwable as? HdrPipelineFailure)?.result ?: HdrRecordingResult.OVERLAY_FAILED
                    listener.onError(context.getString(R.string.timestamp_overlay_failed), throwable)
                }
            }
        },
    )

    private var cameraProvider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var videoOutput: GaplessVideoOutput? = null
    private var cameraOptions: Map<CameraRole, List<CameraLensDiscovery.Option>> = emptyMap()
    private var selectedCameraRole = CameraRole.REAR_MAIN
    private var boundCamera: Camera? = null
    private var requestedExposureCompensationEv = initialExposureCompensationEv
    private var audioEnabled = initialAudioEnabled

    private var cameraReady = false
    private var cameraBound = false
    private var recordingSurfaceReady = false
    private var sessionRequested = false
    private var closed = false

    var videoStabilizationConfigured = false
        private set
    var videoHdrConfigured = false
        private set
    internal var hdrFailure: HdrRecordingResult? = null
        private set

    private data class CaptureMode(val hdr: Boolean, val stabilize: Boolean)

    val requestedVideoWidth: Int
        get() = targetVideoWidth

    val requestedVideoHeight: Int
        get() = targetVideoHeight

    val negotiatedVideoWidth: Int
        get() = videoOutput?.negotiatedWidth ?: 0

    val negotiatedVideoHeight: Int
        get() = videoOutput?.negotiatedHeight ?: 0

    val activeVideoBitrateBps: Int
        get() = videoOutput?.activeBitrateBps ?: 0

    val isUhdRequested: Boolean
        get() = targetVideoWidth >= 3840

    @SuppressLint("RestrictedApi")
    fun initialize() {
        val future = ProcessCameraProvider.getInstance(context)

        future.addListener({
            if (closed) return@addListener
            try {
                val provider = future.get()
                cameraProvider = provider

                Preview.Builder().build().also {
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
                    targetVideoWidth = targetVideoWidth,
                    targetVideoHeight = targetVideoHeight,
                    requestedBitrateBps = requestedBitrateBps,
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
                            if (videoHdrConfigured) {
                                hdrFailure = (throwable as? HdrPipelineFailure)?.result
                                    ?: HdrRecordingResult.ENCODER_FAILED
                            }
                            Log.e(TAG, message, throwable)
                            listener.onError(context.getString(R.string.video_pipeline_failed), throwable)
                        }
                    },
                )
                videoOutput = output
                cameraOptions = CameraLensDiscovery.options(provider)
                val initialSelection = when {
                    initialCameraRole in cameraOptions -> initialCameraRole
                    CameraRole.REAR_MAIN in cameraOptions -> CameraRole.REAR_MAIN
                    CameraRole.REAR_ULTRA_WIDE in cameraOptions -> CameraRole.REAR_ULTRA_WIDE
                    CameraRole.FRONT in cameraOptions -> CameraRole.FRONT
                    else -> throw IllegalStateException("No usable camera is available")
                }

                try {
                    bindCamera(provider, initialSelection)
                } catch (preferredError: Exception) {
                    if (initialSelection == CameraRole.REAR_MAIN ||
                        CameraRole.REAR_MAIN !in cameraOptions
                    ) throw preferredError
                    Log.w(TAG, "Saved lens unavailable; restoring rear main", preferredError)
                    cameraOptions = cameraOptions - initialSelection
                    bindCamera(provider, CameraRole.REAR_MAIN)
                }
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
        val previousCameraRole = selectedCameraRole
        cameraReady = false

        return try {
            bindCamera(provider, cameraRole)
            true
        } catch (switchError: Throwable) {
            Log.w(TAG, "Unable to switch camera", switchError)
            if (cameraRole != previousCameraRole) cameraOptions = cameraOptions - cameraRole
            runCatching {
                bindCamera(provider, previousCameraRole)
            }.onFailure { recoveryError ->
                listener.onError(context.getString(R.string.camera_restore_failed), recoveryError)
            }
            false
        }
    }

    private fun bindCamera(
        provider: ProcessCameraProvider,
        cameraRole: CameraRole,
    ) {
        val options = cameraOptions[cameraRole]
            ?: throw IllegalArgumentException("Camera role is unavailable: $cameraRole")
        cameraReady = false
        cameraBound = false
        videoStabilizationConfigured = false
        videoHdrConfigured = false
        hdrFailure = null
        var lastFailure: Exception? = null
        for (option in options) {
            val cameraInfo = if (videoStabilizationRequested || videoHdrRequested) {
                runCatching { provider.getCameraInfo(option.selector) }.getOrNull()
            } else null
            val supportsStabilization = videoStabilizationRequested && cameraInfo != null &&
                runCatching {
                    Recorder.getVideoCapabilities(cameraInfo).isStabilizationSupported
                }.getOrDefault(false)
            var optionHdrFailure = if (videoHdrRequested) checkHdrAvailability(cameraInfo) else null
            val supportsHdr = videoHdrRequested && optionHdrFailure == null
            val modes = buildList {
                if (supportsHdr) {
                    if (supportsStabilization) add(CaptureMode(hdr = true, stabilize = true))
                    add(CaptureMode(hdr = true, stabilize = false))
                }
                if (supportsStabilization) add(CaptureMode(hdr = false, stabilize = true))
                add(CaptureMode(hdr = false, stabilize = false))
            }
            for (mode in modes) {
                val camera = try {
                    bindCameraOption(provider, option, mode)
                } catch (failure: Exception) {
                    lastFailure = failure
                    if (mode.hdr) optionHdrFailure = HdrRecordingResult.SESSION_REJECTED
                    Log.w(TAG, "Camera path rejected for $cameraRole with HDR=${mode.hdr}, stabilization=${mode.stabilize}", failure)
                    continue
                }
                boundCamera = camera
                selectedCameraRole = cameraRole
                videoHdrConfigured = mode.hdr
                hdrFailure = if (mode.hdr) null else optionHdrFailure
                videoStabilizationConfigured = mode.stabilize
                cameraBound = true
                applyZoomRatio(camera, option.initialZoomRatio)
                applyExposureCompensation(camera)
                maybeReportCameraReady()
                return
            }
        }
        throw IllegalStateException("No compatible camera path for $cameraRole", lastFailure)
    }

    private fun checkHdrAvailability(cameraInfo: CameraInfo?): HdrRecordingResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return HdrRecordingResult.ANDROID_UNSUPPORTED
        }
        if (cameraInfo == null) return HdrRecordingResult.CAMERA_QUERY_FAILED
        return runCatching {
            val hlg = DynamicRange.HLG_10_BIT
            if (hlg !in cameraInfo.querySupportedDynamicRanges(setOf(hlg))) {
                return@runCatching HdrRecordingResult.CAMERA_PROFILE_MISSING
            }
            val capabilities = Recorder.getVideoCapabilities(cameraInfo)
            val quality = if (isUhdRequested) Quality.UHD else Quality.FHD
            if (hlg !in capabilities.supportedDynamicRanges ||
                quality !in capabilities.getSupportedQualities(hlg)
            ) HdrRecordingResult.QUALITY_MISSING else null
        }.getOrElse { HdrRecordingResult.CAMERA_QUERY_FAILED }
    }

    @SuppressLint("RestrictedApi")
    private fun bindCameraOption(
        provider: ProcessCameraProvider,
        option: CameraLensDiscovery.Option,
        mode: CaptureMode,
    ): Camera {
        val output = checkNotNull(videoOutput)
        val preview = checkNotNull(preview)
        recordingSurfaceReady = false
        output.resetSurfaceRequest()
        provider.unbindAll()
        boundCamera = null

        val dynamicRange = if (mode.hdr) DynamicRange.HLG_10_BIT else DynamicRange.SDR
        output.setDynamicRange(dynamicRange)
        val resolutionFallback = when {
            mode.hdr -> ResolutionStrategy.FALLBACK_RULE_NONE
            mode.stabilize -> ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER
            else -> ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
        }
        val capture = VideoCapture.Builder(output)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(targetVideoWidth, targetVideoHeight),
                            resolutionFallback,
                        ),
                    )
                    .build(),
            )
            .setDynamicRange(dynamicRange)
            .setVideoStabilizationEnabled(mode.stabilize)
            .apply { if (mode.hdr || mode.stabilize) setTargetFrameRate(Range(30, 30)) }
            .build()
        val group = UseCaseGroup.Builder()
            .addUseCase(preview)
            .addUseCase(capture)
            .addEffect(if (mode.hdr) timestampOverlay.hdrEffect else timestampOverlay.effect)
            .build()
        return provider.bindToLifecycle(lifecycleOwner, option.selector, group)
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
        closed = true
        sessionRequested = false
        cameraReady = false
        cameraBound = false
        recordingSurfaceReady = false
        videoOutput?.close()
        videoOutput = null
        preview?.setSurfaceProvider(null)
        preview = null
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
    }
}
