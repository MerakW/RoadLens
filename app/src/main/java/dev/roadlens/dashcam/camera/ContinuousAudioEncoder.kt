package dev.roadlens.dashcam.camera

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Captures one continuous mono AAC stream for the lifetime of a recording session. */
internal class ContinuousAudioEncoder(
    private val listener: Listener,
) : AutoCloseable {

    interface Listener {
        fun onAudioFormat(format: MediaFormat)
        fun onAudioSample(data: ByteArray, info: MediaCodec.BufferInfo)
        fun onAudioStopped()
        fun onAudioError(error: Throwable)
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "RoadLensAudioEncoder")
    }
    private val closed = AtomicBoolean(false)

    @Volatile
    private var running = false

    @Volatile
    private var stopRequested = false

    private var codec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (closed.get() || running) return false
        return try {
            val minimumBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            require(minimumBuffer > 0) { "No supported microphone buffer size" }
            val captureBuffer = maxOf(minimumBuffer * 2, PCM_BUFFER_BYTES)
            val recorder = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.CAMCORDER)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                        .build(),
                )
                .setBufferSizeInBytes(captureBuffer)
                .build()
            require(recorder.state == AudioRecord.STATE_INITIALIZED) {
                "Microphone could not be initialized"
            }
            audioRecord = recorder

            val encoder = MediaCodec.createEncoderByType(MIME_TYPE)
            codec = encoder
            encoder.configure(
                MediaFormat.createAudioFormat(MIME_TYPE, SAMPLE_RATE_HZ, CHANNEL_COUNT).apply {
                    setInteger(
                        MediaFormat.KEY_AAC_PROFILE,
                        MediaCodecInfo.CodecProfileLevel.AACObjectLC,
                    )
                    setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, captureBuffer)
                },
                null,
                null,
                MediaCodec.CONFIGURE_FLAG_ENCODE,
            )

            stopRequested = false
            running = true
            encoder.start()
            recorder.startRecording()
            require(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Microphone did not enter the recording state"
            }
            executor.execute { encodeLoop(encoder, recorder) }
            true
        } catch (error: Throwable) {
            running = false
            releaseResources()
            Log.w(TAG, "Unable to start audio capture", error)
            false
        }
    }

    fun requestStop() {
        if (!running || stopRequested) return
        stopRequested = true
        runCatching { audioRecord?.stop() }
    }

    private fun encodeLoop(activeCodec: MediaCodec, recorder: AudioRecord) {
        val outputInfo = MediaCodec.BufferInfo()
        var submittedFrames = 0L
        var inputEnded = false
        var outputEnded = false

        try {
            while (running && !outputEnded && !closed.get()) {
                if (!inputEnded) {
                    val inputIndex = activeCodec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val inputBuffer = requireNotNull(activeCodec.getInputBuffer(inputIndex))
                        inputBuffer.clear()
                        if (stopRequested) {
                            val ptsUs = submittedFrames * MICROS_PER_SECOND /
                                SAMPLE_RATE_HZ
                            activeCodec.queueInputBuffer(
                                inputIndex,
                                0,
                                0,
                                ptsUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                            )
                            inputEnded = true
                        } else {
                            val bytesRead = recorder.read(
                                inputBuffer,
                                minOf(inputBuffer.capacity(), PCM_BUFFER_BYTES),
                                AudioRecord.READ_BLOCKING,
                            )
                            if (bytesRead > 0) {
                                // Audio PTS is deliberately session-relative. The video
                                // encoder's vendor timestamp origin is not guaranteed to
                                // match System.nanoTime(), so GaplessVideoOutput aligns the
                                // first audio sample to the first encoded video keyframe.
                                val ptsUs = submittedFrames * MICROS_PER_SECOND /
                                    SAMPLE_RATE_HZ
                                activeCodec.queueInputBuffer(inputIndex, 0, bytesRead, ptsUs, 0)
                                submittedFrames += bytesRead / BYTES_PER_FRAME
                            } else if (stopRequested) {
                                activeCodec.queueInputBuffer(
                                    inputIndex,
                                    0,
                                    0,
                                    submittedFrames * MICROS_PER_SECOND /
                                        SAMPLE_RATE_HZ,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                                )
                                inputEnded = true
                            } else if (bytesRead < 0) {
                                throw IllegalStateException("Microphone read failed: $bytesRead")
                            }
                        }
                    }
                }

                var draining = true
                while (draining && !outputEnded) {
                    when (val outputIndex = activeCodec.dequeueOutputBuffer(
                        outputInfo,
                        DEQUEUE_TIMEOUT_US,
                    )) {
                        MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                        MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                            listener.onAudioFormat(activeCodec.outputFormat)
                        else -> if (outputIndex >= 0) {
                            val outputBuffer = activeCodec.getOutputBuffer(outputIndex)
                            if (outputBuffer != null && outputInfo.size > 0 &&
                                outputInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                            ) {
                                outputBuffer.position(outputInfo.offset)
                                outputBuffer.limit(outputInfo.offset + outputInfo.size)
                                val data = ByteArray(outputInfo.size)
                                outputBuffer.get(data)
                                val copiedInfo = MediaCodec.BufferInfo().apply {
                                    set(0, data.size, outputInfo.presentationTimeUs, outputInfo.flags)
                                }
                                listener.onAudioSample(data, copiedInfo)
                            }
                            outputEnded = outputInfo.flags and
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            activeCodec.releaseOutputBuffer(outputIndex, false)
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (!closed.get()) listener.onAudioError(error)
        } finally {
            running = false
            releaseResources()
            listener.onAudioStopped()
        }
    }

    private fun releaseResources() {
        val recorder = audioRecord
        audioRecord = null
        if (recorder != null) {
            runCatching {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) recorder.stop()
            }
            recorder.release()
        }
        val encoder = codec
        codec = null
        if (encoder != null) {
            runCatching { encoder.stop() }
            encoder.release()
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        requestStop()
        running = false
        executor.shutdown()
        runCatching { executor.awaitTermination(500, TimeUnit.MILLISECONDS) }
        releaseResources()
    }

    companion object {
        private const val TAG = "ContinuousAudio"
        private const val MIME_TYPE = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val SAMPLE_RATE_HZ = 48_000
        private const val CHANNEL_COUNT = 1
        private const val BIT_RATE = 96_000
        private const val PCM_BUFFER_BYTES = 4_096
        private const val BYTES_PER_FRAME = 2 * CHANNEL_COUNT
        private const val MICROS_PER_SECOND = 1_000_000L
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }
}
