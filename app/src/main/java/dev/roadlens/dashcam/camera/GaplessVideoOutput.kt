package dev.roadlens.dashcam.camera

import android.annotation.SuppressLint
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.camera.core.DynamicRange
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.impl.ConstantObservable
import androidx.camera.core.impl.MutableStateObservable
import androidx.camera.core.impl.Observable
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaSpec
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.VideoOutput
import dev.roadlens.dashcam.storage.SegmentStore
import java.nio.ByteBuffer
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CameraX video consumer that keeps one encoder alive for the whole drive.
 *
 * Files still rotate for crash recovery and loop pruning, but rotation happens
 * between encoded keyframes by swapping MediaMuxers. CameraX and MediaCodec are
 * never stopped at an internal boundary, so no camera frames are intentionally
 * dropped between storage chunks.
 */
@SuppressLint("RestrictedApi")
class GaplessVideoOutput(
    private val segmentStore: SegmentStore,
    private val callbackExecutor: Executor,
    private val listener: Listener,
    private val chunkDurationMs: Long = TimeUnit.MINUTES.toMillis(3),
    audioEnabled: Boolean = false,
    private val targetVideoWidth: Int = 1920,
    private val targetVideoHeight: Int = 1080,
    private val requestedBitrateBps: Int = 0,
) : VideoOutput, AutoCloseable {

    interface Listener {
        fun onSurfaceReady()
        fun onStreamStarted(audioActive: Boolean)
        fun onSegmentStarted(segment: SegmentStore.PendingSegment)
        fun onStatus(recordedDurationNanos: Long)
        fun onSegmentFinalized(segment: SegmentStore.Segment, error: Throwable?)
        fun onStreamStopped()
        fun onAudioUnavailable()
        fun onError(message: String, throwable: Throwable)
    }

    private data class EncodedSample(
        val data: ByteArray,
        val presentationTimeUs: Long,
        val flags: Int,
    )

    private val preferredQuality: Quality =
        if (targetVideoWidth >= UHD_MIN_WIDTH && targetVideoHeight >= UHD_MIN_HEIGHT) {
            Quality.UHD
        } else {
            Quality.FHD
        }
    private val sourceRequired = MutableStateObservable.withInitialState(false)
    @Volatile
    private var dynamicRange = DynamicRange.SDR
    private val sdrMediaSpec = createMediaSpec(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val hdrMediaSpec by lazy { createMediaSpec(MediaFormat.MIMETYPE_VIDEO_HEVC) }

    private fun createMediaSpec(mimeType: String): Observable<MediaSpec> = ConstantObservable.withValue(
        MediaSpec.builder()
            .configureVideo { builder ->
                builder.setQualitySelector(
                    QualitySelector.fromOrderedList(
                        qualityPreference(preferredQuality),
                        FallbackStrategy.lowerQualityOrHigherThan(Quality.SD),
                    ),
                )
                builder.setEncodeFrameRate(TARGET_FRAME_RATE)
                builder.setMimeType(mimeType)
            }
            .build(),
    )
    private val drainExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RoadLensGaplessEncoder")
    }
    private val outputLock = Any()
    private val closed = AtomicBoolean(false)

    /** Resolution CameraX actually offered. May be lower than the requested target. */
    @Volatile
    var negotiatedWidth: Int = 0
        private set

    @Volatile
    var negotiatedHeight: Int = 0
        private set

    @Volatile
    var activeBitrateBps: Int = 0
        private set

    @Volatile
    private var sessionRequested = false

    @Volatile
    private var stopRequested = false

    @Volatile
    private var checkpointRequested = false

    @Volatile
    private var encoderRunning = false

    @Volatile
    private var normalStopPending = false

    @Volatile
    private var rotationDegrees = 0

    @Volatile
    private var audioEnabled = audioEnabled

    @Volatile
    private var sessionAudioActive = false

    @Volatile
    private var audioStopped = true

    @Volatile
    private var videoEosReached = false

    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var deferredSurfaceRequest: SurfaceRequest? = null
    private var videoOutputFormat: MediaFormat? = null
    private var audioOutputFormat: MediaFormat? = null
    private var audioEncoder: ContinuousAudioEncoder? = null
    private var muxer: MediaMuxer? = null
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var currentSegment: SegmentStore.PendingSegment? = null
    private val pendingVideoSamples = ArrayDeque<EncodedSample>()
    private val pendingAudioSamples = ArrayDeque<EncodedSample>()
    private val pendingRotationVideoSamples = ArrayDeque<EncodedSample>()
    private var segmentFirstPtsUs = -1L
    private var segmentLastPtsUs = -1L
    private var latestVideoPtsUs = -1L
    private var latestAudioPtsUs = -1L
    private var rotationBoundaryPtsUs = -1L
    private var rotationOldLastVideoPtsUs = -1L
    private var rotationWaitStartedMs = 0L
    private var audioPtsOffsetUs: Long? = null
    private var sessionFirstPtsUs = -1L
    private var lastStatusDispatchedMs = 0L
    private var configuredBitrate = 0
    private var requestedBitrateScale = 1f

    override fun getMediaSpec(): Observable<MediaSpec> =
        if (dynamicRange == DynamicRange.HLG_10_BIT) hdrMediaSpec else sdrMediaSpec

    fun setDynamicRange(range: DynamicRange) {
        check(!sessionRequested)
        dynamicRange = range
    }

    override fun isSourceStreamRequired(): Observable<Boolean> = sourceRequired

    override fun onSurfaceRequested(request: SurfaceRequest) {
        if (closed.get()) {
            request.willNotProvideSurface()
            return
        }

        negotiatedWidth = request.resolution.width
        negotiatedHeight = request.resolution.height

        request.setTransformationInfoListener(callbackExecutor) { info ->
            rotationDegrees = info.rotationDegrees
        }

        if (!sessionRequested) {
            deferredSurfaceRequest?.willNotProvideSurface()
            deferredSurfaceRequest = request
            Log.i(
                TAG,
                "Video surface request deferred until recording starts: " +
                    "${negotiatedWidth}x$negotiatedHeight",
            )
            dispatch { listener.onSurfaceReady() }
            return
        }

        provideEncoderSurface(request)
    }

    private fun provideEncoderSurface(request: SurfaceRequest) {
        if (closed.get() || !sessionRequested || codec != null || encoderRunning) {
            request.willNotProvideSurface()
            return
        }
        deferredSurfaceRequest = null
        try {
            val hdr = dynamicRange == DynamicRange.HLG_10_BIT
            if (hdr && request.dynamicRange != dynamicRange) {
                throw HdrPipelineFailure(HdrRecordingResult.STREAM_NOT_HLG, "Camera stream is not HLG")
            }
            check(request.dynamicRange == dynamicRange) { "Unexpected video dynamic range: ${request.dynamicRange}" }
            val width = request.resolution.width
            val height = request.resolution.height
            val frameRate = request.expectedFrameRate.upper
                .takeIf { it in 1..TARGET_FRAME_RATE }
                ?: TARGET_FRAME_RATE
            configuredBitrate = bitrateFor(width, height)
            activeBitrateBps = (configuredBitrate * requestedBitrateScale).toInt()
            val mimeType = if (hdr) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val format = MediaFormat.createVideoFormat(mimeType, width, height).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface,
                )
                setInteger(
                    MediaFormat.KEY_BIT_RATE,
                    activeBitrateBps,
                )
                setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_SECONDS)
                setInteger(
                    MediaFormat.KEY_BITRATE_MODE,
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR,
                )
                if (hdr) {
                    check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                    setFeatureEnabled(MediaCodecInfo.CodecCapabilities.FEATURE_HdrEditing, true)
                }
            }
            val newCodec = if (hdr) {
                val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)
                    ?: error("No HEVC Main10 encoder accepts HLG surface input")
                MediaCodec.createByCodecName(name)
            } else MediaCodec.createEncoderByType(mimeType)
            codec = newCodec
            newCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = newCodec.createInputSurface()
            inputSurface = surface
            videoOutputFormat = null
            encoderRunning = true
            newCodec.start()

            startAudioForSession()

            request.provideSurface(surface, callbackExecutor) {
                encoderRunning = false
            }
            Log.i(TAG, "Continuous encoder surface provided: ${width}x$height @ ${frameRate}fps")
            requestSyncFrame()
            drainExecutor.execute { drainEncoder(newCodec) }
        } catch (error: Throwable) {
            encoderRunning = false
            request.willNotProvideSurface()
            runCatching { codec?.release() }
            codec = null
            inputSurface?.release()
            inputSurface = null
            audioEncoder?.close()
            audioEncoder = null
            dispatchError("Unable to start the continuous video encoder", error)
            finishStoppedState()
        }
    }

    fun startSession(): Boolean {
        if (closed.get() || sessionRequested || deferredSurfaceRequest == null) return false
        synchronized(outputLock) {
            sessionFirstPtsUs = -1L
            lastStatusDispatchedMs = 0L
            latestVideoPtsUs = -1L
            latestAudioPtsUs = -1L
            audioPtsOffsetUs = null
            videoEosReached = false
            audioOutputFormat = null
            pendingVideoSamples.clear()
            pendingAudioSamples.clear()
            clearPendingRotation()
        }
        stopRequested = false
        checkpointRequested = false
        normalStopPending = false
        sessionRequested = true
        val deferredRequest = deferredSurfaceRequest
        if (deferredRequest != null) {
            provideEncoderSurface(deferredRequest)
        }
        sourceRequired.setState(true)
        return true
    }

    /** Invalidates the one-shot CameraX request before the use case is rebound. */
    fun resetSurfaceRequest() {
        if (sessionRequested) return
        deferredSurfaceRequest?.willNotProvideSurface()
        deferredSurfaceRequest = null
    }

    fun stopSession(): Boolean {
        if (!sessionRequested || stopRequested) return false
        stopRequested = true
        audioEncoder?.requestStop()

        val activeCodec = codec
        if (activeCodec == null) {
            synchronized(outputLock) {
                finalizeCurrentSegment(segmentLastPtsUs, null)
                pendingAudioSamples.clear()
                finishStoppedState()
            }
            val finishedAudio = audioEncoder
            audioEncoder = null
            finishedAudio?.close()
            dispatch { listener.onStreamStopped() }
            return true
        }

        runCatching { activeCodec.signalEndOfInputStream() }
            .onFailure { error ->
                // Surface-input encoders should accept EOS. If a vendor codec
                // rejects it, still leave STOPPING deterministically instead of
                // waiting forever for CameraX to release the surface.
                Log.w(TAG, "Unable to signal encoder EOS; forcing a clean stop", error)
                synchronized(outputLock) {
                    videoEosReached = true
                    completeStopIfReady()
                }
            }
        return true
    }

    /** Finalizes the current storage chunk at the next keyframe without stopping capture. */
    fun requestCheckpoint(): Boolean {
        if (!sessionRequested || stopRequested) return false
        checkpointRequested = true
        requestSyncFrame()
        return true
    }

    fun isSessionRequested(): Boolean = sessionRequested && !stopRequested

    fun setAudioEnabled(enabled: Boolean) {
        if (sessionRequested) return
        audioEnabled = enabled
    }

    fun setVideoBitrateScale(scale: Float): Boolean {
        requestedBitrateScale = scale.coerceIn(MIN_BITRATE_SCALE, 1f)
        val targetBitrate = (configuredBitrate * requestedBitrateScale).toInt()
        val activeCodec = codec ?: return true
        if (targetBitrate <= 0) return true
        return runCatching {
            activeCodec.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, targetBitrate)
            })
            true
        }.getOrElse {
            Log.w(TAG, "Unable to update encoder bitrate", it)
            false
        }
    }

    private fun requestSyncFrame() {
        runCatching {
            codec?.setParameters(Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
        }.onFailure { Log.w(TAG, "Unable to request encoder keyframe", it) }
    }

    private fun drainEncoder(activeCodec: MediaCodec) {
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            while (encoderRunning && !closed.get()) {
                when (val outputIndex = activeCodec.dequeueOutputBuffer(bufferInfo, DEQUEUE_TIMEOUT_US)) {
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> synchronized(outputLock) {
                        val format = activeCodec.outputFormat
                        if (dynamicRange == DynamicRange.HLG_10_BIT) {
                            val reportsHlg =
                                format.containsKey(MediaFormat.KEY_COLOR_TRANSFER) &&
                                    format.getInteger(MediaFormat.KEY_COLOR_TRANSFER) ==
                                    MediaFormat.COLOR_TRANSFER_HLG &&
                                    format.containsKey(MediaFormat.KEY_COLOR_STANDARD) &&
                                    format.getInteger(MediaFormat.KEY_COLOR_STANDARD) ==
                                    MediaFormat.COLOR_STANDARD_BT2020
                            if (!reportsHlg) {
                                throw HdrPipelineFailure(
                                    HdrRecordingResult.ENCODER_COLOR_MISSING,
                                    "Encoder did not report HLG and BT.2020",
                                )
                            }
                        }
                        videoOutputFormat = format
                        maybeStartMuxer()
                    }
                    else -> if (outputIndex >= 0) {
                        val buffer = activeCodec.getOutputBuffer(outputIndex)
                        val endOfStream =
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (buffer != null && bufferInfo.size > 0 &&
                            bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                        ) {
                            handleEncodedSample(buffer, bufferInfo)
                        }
                        activeCodec.releaseOutputBuffer(outputIndex, false)
                        if (endOfStream) {
                            synchronized(outputLock) {
                                videoEosReached = true
                                completeStopIfReady()
                            }
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            dispatchError("Continuous video encoding failed", error)
            audioEncoder?.requestStop()
            finishStoppedState()
        } finally {
            synchronized(outputLock) {
                completePendingRotation(force = true)
                finalizeCurrentSegment(segmentLastPtsUs, null)
            }
            runCatching { activeCodec.stop() }
            runCatching { activeCodec.release() }
            inputSurface?.release()
            inputSurface = null
            codec = null
            encoderRunning = false
            val finishedAudio = audioEncoder
            audioEncoder = null
            finishedAudio?.close()
            if (normalStopPending) {
                normalStopPending = false
                dispatch { listener.onStreamStopped() }
            }
        }
    }

    private fun startAudioForSession() {
        sessionAudioActive = false
        audioStopped = true
        audioOutputFormat = null
        if (!audioEnabled) return

        val newAudioEncoder = ContinuousAudioEncoder(
            object : ContinuousAudioEncoder.Listener {
                override fun onAudioFormat(format: MediaFormat) {
                    synchronized(outputLock) {
                        if (!sessionRequested) return
                        audioOutputFormat = format
                        maybeStartMuxer()
                    }
                }

                override fun onAudioSample(data: ByteArray, info: MediaCodec.BufferInfo) {
                    synchronized(outputLock) {
                        if (!sessionRequested) return
                        if (audioPtsOffsetUs == null && currentSegment != null &&
                            latestVideoPtsUs >= 0L
                        ) {
                            alignAudioTimeline(
                                videoAnchorPtsUs = latestVideoPtsUs,
                                firstAudioPtsUs = info.presentationTimeUs,
                            )
                        }
                        val alignedPtsUs = info.presentationTimeUs +
                            (audioPtsOffsetUs ?: 0L)
                        latestAudioPtsUs = maxOf(latestAudioPtsUs, alignedPtsUs)
                        pendingAudioSamples.addLast(
                            EncodedSample(data, alignedPtsUs, info.flags),
                        )
                        while (pendingAudioSamples.size > MAX_PENDING_AUDIO_SAMPLES) {
                            pendingAudioSamples.removeFirst()
                        }
                        if (currentSegment != null) {
                            discardAudioBeforeSegment()
                            flushAudioSamples(
                                if (rotationBoundaryPtsUs >= 0L) {
                                    rotationOldLastVideoPtsUs
                                } else {
                                    latestVideoPtsUs
                                },
                            )
                            completePendingRotationIfReady()
                        }
                    }
                }

                override fun onAudioStopped() {
                    synchronized(outputLock) {
                        audioStopped = true
                        if (audioOutputFormat == null) {
                            sessionAudioActive = false
                            maybeStartMuxer()
                        }
                        completePendingRotation(force = true)
                        completeStopIfReady()
                    }
                }

                override fun onAudioError(error: Throwable) {
                    Log.w(TAG, "Audio capture stopped; video continues", error)
                    synchronized(outputLock) {
                        sessionAudioActive = false
                        maybeStartMuxer()
                        completePendingRotation(force = true)
                    }
                    dispatch { listener.onAudioUnavailable() }
                }
            },
        )
        audioEncoder = newAudioEncoder
        sessionAudioActive = true
        audioStopped = false
        val audioStarted = newAudioEncoder.start()
        if (!audioStarted) {
            sessionAudioActive = false
            audioStopped = true
            audioEncoder = null
            newAudioEncoder.close()
            dispatch { listener.onAudioUnavailable() }
        }
    }

    private fun handleEncodedSample(sourceBuffer: ByteBuffer, sourceInfo: MediaCodec.BufferInfo) {
        synchronized(outputLock) {
            if (!sessionRequested) return

            latestVideoPtsUs = sourceInfo.presentationTimeUs
            val isKeyFrame = sourceInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (rotationBoundaryPtsUs >= 0L) {
                pendingRotationVideoSamples.addLast(copySample(sourceBuffer, sourceInfo))
                completePendingRotationIfReady()
                dispatchStatus(sourceInfo.presentationTimeUs)
                return
            }
            if (stopRequested) {
                if (currentSegment != null) writeVideoSample(sourceBuffer, sourceInfo)
                flushAudioSamples(sourceInfo.presentationTimeUs)
                dispatchStatus(sourceInfo.presentationTimeUs)
                return
            }

            if (currentSegment == null) {
                if (!isKeyFrame) return
                startNewSegment(sourceInfo.presentationTimeUs)
                if (sessionFirstPtsUs < 0L) {
                    sessionFirstPtsUs = sourceInfo.presentationTimeUs
                    dispatch { listener.onStreamStarted(sessionAudioActive) }
                }
            } else {
                val chunkDurationUs = sourceInfo.presentationTimeUs - segmentFirstPtsUs
                val rotate = muxer != null && isKeyFrame &&
                    (checkpointRequested ||
                        chunkDurationUs >= TimeUnit.MILLISECONDS.toMicros(chunkDurationMs))
                if (rotate) {
                    beginPendingRotation(sourceBuffer, sourceInfo)
                    dispatchStatus(sourceInfo.presentationTimeUs)
                    return
                }
            }

            writeVideoSample(sourceBuffer, sourceInfo)
            flushAudioSamples(sourceInfo.presentationTimeUs)
            dispatchStatus(sourceInfo.presentationTimeUs)
        }
    }

    private fun beginPendingRotation(
        sourceBuffer: ByteBuffer,
        sourceInfo: MediaCodec.BufferInfo,
    ) {
        rotationBoundaryPtsUs = sourceInfo.presentationTimeUs
        rotationOldLastVideoPtsUs = segmentLastPtsUs
        rotationWaitStartedMs = SystemClock.elapsedRealtime()
        pendingRotationVideoSamples.addLast(copySample(sourceBuffer, sourceInfo))
        flushAudioSamples(rotationOldLastVideoPtsUs)
        completePendingRotationIfReady()
    }

    private fun completePendingRotationIfReady() {
        if (rotationBoundaryPtsUs < 0L) return
        val audioReachedBoundary = !sessionAudioActive || audioStopped ||
            latestAudioPtsUs >= rotationOldLastVideoPtsUs
        val timedOut = SystemClock.elapsedRealtime() - rotationWaitStartedMs >=
            MAX_ROTATION_AUDIO_WAIT_MS
        if (audioReachedBoundary || timedOut) {
            if (timedOut && !audioReachedBoundary) {
                Log.w(
                    TAG,
                    "AAC did not reach the video checkpoint within " +
                        "$MAX_ROTATION_AUDIO_WAIT_MS ms; rotating with available audio",
                )
            }
            completePendingRotation(force = true)
        }
    }

    private fun completePendingRotation(force: Boolean = false) {
        val boundaryPtsUs = rotationBoundaryPtsUs
        if (boundaryPtsUs < 0L) return
        if (!force && sessionAudioActive && !audioStopped &&
            latestAudioPtsUs < rotationOldLastVideoPtsUs
        ) return

        flushAudioSamples(rotationOldLastVideoPtsUs)
        finalizeCurrentSegment(rotationOldLastVideoPtsUs, null)
        startNewSegment(boundaryPtsUs)
        checkpointRequested = false
        clearPendingRotationStateOnly()

        while (pendingRotationVideoSamples.isNotEmpty()) {
            val sample = pendingRotationVideoSamples.removeFirst()
            writeCopiedSample(videoTrackIndex, sample)
            flushAudioSamples(sample.presentationTimeUs)
        }
    }

    private fun copySample(
        sourceBuffer: ByteBuffer,
        sourceInfo: MediaCodec.BufferInfo,
    ): EncodedSample {
        sourceBuffer.position(sourceInfo.offset)
        sourceBuffer.limit(sourceInfo.offset + sourceInfo.size)
        val data = ByteArray(sourceInfo.size)
        sourceBuffer.get(data)
        return EncodedSample(data, sourceInfo.presentationTimeUs, sourceInfo.flags)
    }

    private fun dispatchStatus(videoPtsUs: Long) {
        if (sessionFirstPtsUs < 0L) return
        val recordedMs = TimeUnit.MICROSECONDS.toMillis(videoPtsUs - sessionFirstPtsUs)
        if (recordedMs - lastStatusDispatchedMs < STATUS_INTERVAL_MS) return
        lastStatusDispatchedMs = recordedMs
        dispatch {
            listener.onStatus(TimeUnit.MILLISECONDS.toNanos(recordedMs.coerceAtLeast(0L)))
        }
    }

    private fun startNewSegment(firstPtsUs: Long) {
        if (audioPtsOffsetUs == null && pendingAudioSamples.isNotEmpty()) {
            alignAudioTimeline(
                videoAnchorPtsUs = firstPtsUs,
                firstAudioPtsUs = pendingAudioSamples.first().presentationTimeUs,
            )
        }
        val pending = segmentStore.createSegmentOutput()
        currentSegment = pending
        segmentFirstPtsUs = firstPtsUs
        segmentLastPtsUs = firstPtsUs
        discardAudioBeforeSegment()
        dispatch { listener.onSegmentStarted(pending) }
        maybeStartMuxer()
    }

    /** Moves the session-relative AAC clock onto the encoder's actual video clock. */
    private fun alignAudioTimeline(videoAnchorPtsUs: Long, firstAudioPtsUs: Long) {
        if (audioPtsOffsetUs != null) return
        val offsetUs = videoAnchorPtsUs - firstAudioPtsUs
        audioPtsOffsetUs = offsetUs
        if (pendingAudioSamples.isEmpty()) return

        val alignedSamples = pendingAudioSamples.map { sample ->
            sample.copy(presentationTimeUs = sample.presentationTimeUs + offsetUs)
        }
        pendingAudioSamples.clear()
        pendingAudioSamples.addAll(alignedSamples)
    }

    private fun maybeStartMuxer() {
        val pending = currentSegment ?: return
        if (muxer != null) return
        val videoFormat = videoOutputFormat ?: return
        val audioFormat = if (sessionAudioActive) audioOutputFormat ?: return else null
        val newMuxer = MediaMuxer(
            pending.file.absolutePath,
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
        )
        if (rotationDegrees != 0) newMuxer.setOrientationHint(rotationDegrees)
        videoTrackIndex = newMuxer.addTrack(videoFormat)
        audioTrackIndex = audioFormat?.let(newMuxer::addTrack) ?: -1
        newMuxer.start()
        muxer = newMuxer

        while (pendingVideoSamples.isNotEmpty()) {
            writeCopiedSample(videoTrackIndex, pendingVideoSamples.removeFirst())
        }
        flushAudioSamples(latestVideoPtsUs)
    }

    private fun writeVideoSample(
        sourceBuffer: ByteBuffer,
        sourceInfo: MediaCodec.BufferInfo,
    ) {
        val activeMuxer = muxer
        if (activeMuxer == null || videoTrackIndex < 0) {
            sourceBuffer.position(sourceInfo.offset)
            sourceBuffer.limit(sourceInfo.offset + sourceInfo.size)
            val data = ByteArray(sourceInfo.size)
            sourceBuffer.get(data)
            pendingVideoSamples.addLast(
                EncodedSample(data, sourceInfo.presentationTimeUs, sourceInfo.flags),
            )
            maybeStartMuxer()
            return
        }
        sourceBuffer.position(sourceInfo.offset)
        sourceBuffer.limit(sourceInfo.offset + sourceInfo.size)
        val normalizedInfo = MediaCodec.BufferInfo().apply {
            set(
                sourceInfo.offset,
                sourceInfo.size,
                (sourceInfo.presentationTimeUs - segmentFirstPtsUs).coerceAtLeast(0L),
                sourceInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv(),
            )
        }
        activeMuxer.writeSampleData(videoTrackIndex, sourceBuffer, normalizedInfo)
        segmentLastPtsUs = sourceInfo.presentationTimeUs
    }

    private fun flushAudioSamples(upToPtsUs: Long) {
        if (upToPtsUs < 0L || muxer == null || audioTrackIndex < 0) return
        while (pendingAudioSamples.firstOrNull()?.presentationTimeUs?.let { it <= upToPtsUs } == true) {
            val sample = pendingAudioSamples.removeFirst()
            if (sample.presentationTimeUs >= segmentFirstPtsUs) {
                writeCopiedSample(audioTrackIndex, sample)
            }
        }
    }

    private fun discardAudioBeforeSegment() {
        while (pendingAudioSamples.firstOrNull()?.presentationTimeUs
                ?.let { it < segmentFirstPtsUs } == true
        ) {
            pendingAudioSamples.removeFirst()
        }
    }

    private fun writeCopiedSample(trackIndex: Int, sample: EncodedSample) {
        val activeMuxer = muxer ?: return
        val buffer = ByteBuffer.wrap(sample.data)
        val normalizedInfo = MediaCodec.BufferInfo().apply {
            set(
                0,
                sample.data.size,
                (sample.presentationTimeUs - segmentFirstPtsUs).coerceAtLeast(0L),
                sample.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM.inv(),
            )
        }
        activeMuxer.writeSampleData(trackIndex, buffer, normalizedInfo)
        if (trackIndex == videoTrackIndex) {
            segmentLastPtsUs = sample.presentationTimeUs
        }
    }

    private fun completeStopIfReady() {
        if (!videoEosReached || sessionAudioActive && !audioStopped) return
        completePendingRotation(force = true)
        flushAudioSamples(segmentLastPtsUs)
        finalizeCurrentSegment(segmentLastPtsUs, null)
        pendingAudioSamples.clear()
        normalStopPending = true
        finishStoppedState()
        encoderRunning = false
    }

    private fun finalizeCurrentSegment(lastPtsUs: Long, error: Throwable?) {
        val pending = currentSegment
        val activeMuxer = muxer
        currentSegment = null
        muxer = null
        videoTrackIndex = -1
        audioTrackIndex = -1

        var finalError = error
        if (activeMuxer != null) {
            runCatching { activeMuxer.stop() }.onFailure { finalError = finalError ?: it }
            runCatching { activeMuxer.release() }.onFailure { finalError = finalError ?: it }
        }
        if (pending != null) {
            val durationMs = TimeUnit.MICROSECONDS.toMillis(
                (lastPtsUs - segmentFirstPtsUs).coerceAtLeast(0L),
            )
            val finalized = segmentStore.finalizeSegment(pending, durationMs)
            dispatch { listener.onSegmentFinalized(finalized, finalError) }
        }
        segmentFirstPtsUs = -1L
        segmentLastPtsUs = -1L
        pendingVideoSamples.clear()
    }

    private fun clearPendingRotation() {
        pendingRotationVideoSamples.clear()
        clearPendingRotationStateOnly()
    }

    private fun clearPendingRotationStateOnly() {
        rotationBoundaryPtsUs = -1L
        rotationOldLastVideoPtsUs = -1L
        rotationWaitStartedMs = 0L
    }

    private fun finishStoppedState() {
        if (!sessionRequested) return
        sessionRequested = false
        stopRequested = false
        checkpointRequested = false
        sessionAudioActive = false
        sourceRequired.setState(false)
    }

    private fun dispatch(block: () -> Unit) {
        callbackExecutor.execute(block)
    }

    private fun dispatchError(message: String, error: Throwable) {
        Log.e(TAG, message, error)
        dispatch { listener.onError(message, error) }
    }

    private fun bitrateFor(width: Int, height: Int): Int {
        if (requestedBitrateBps > 0) return requestedBitrateBps
        val pixels = width.toLong() * height
        return when {
            pixels >= UHD_MIN_WIDTH.toLong() * UHD_MIN_HEIGHT -> UHD_BITRATE
            pixels >= 2560L * 1440L -> QHD_BITRATE
            pixels >= 1920L * 1080L -> FHD_BITRATE
            pixels >= 1280L * 720L -> HD_BITRATE
            else -> SD_BITRATE
        }
    }

    private fun qualityPreference(preferred: Quality): List<Quality> = if (preferred == Quality.UHD) {
        listOf(Quality.UHD, Quality.FHD, Quality.HD, Quality.SD)
    } else {
        listOf(Quality.FHD, Quality.HD, Quality.SD)
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        sessionRequested = false
        stopRequested = false
        sourceRequired.setState(false)
        encoderRunning = false
        audioEncoder?.close()
        audioEncoder = null
        deferredSurfaceRequest?.willNotProvideSurface()
        deferredSurfaceRequest = null
        synchronized(outputLock) {
            completePendingRotation(force = true)
            finalizeCurrentSegment(segmentLastPtsUs, null)
            clearPendingRotation()
        }
        drainExecutor.shutdown()
    }

    companion object {
        private const val TAG = "GaplessVideoOutput"
        private const val TARGET_FRAME_RATE = 30
        private const val I_FRAME_INTERVAL_SECONDS = 1
        private const val STATUS_INTERVAL_MS = 500L
        private const val DEQUEUE_TIMEOUT_US = 10_000L
        private const val MIN_BITRATE_SCALE = 0.5f
        private const val MAX_PENDING_AUDIO_SAMPLES = 500
        private const val MAX_ROTATION_AUDIO_WAIT_MS = 750L

        private const val UHD_MIN_WIDTH = 3840
        private const val UHD_MIN_HEIGHT = 2160
        private const val UHD_BITRATE = 40_000_000
        private const val QHD_BITRATE = 20_000_000
        private const val FHD_BITRATE = 8_000_000
        private const val HD_BITRATE = 5_000_000
        private const val SD_BITRATE = 3_000_000
    }
}
