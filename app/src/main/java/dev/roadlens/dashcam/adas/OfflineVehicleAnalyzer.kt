package dev.roadlens.dashcam.adas

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import java.io.Closeable
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

internal class OfflineVehicleAnalyzer(context: Context) {
    private val assets = context.applicationContext.assets

    suspend fun analyze(file: File, onProgress: (Int) -> Unit): VehicleAnalysis {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "RoadLens-offline-analysis")
        }.asCoroutineDispatcher().use { worker ->
            return withContext(worker) {
                require(file.isFile && file.length() > 0L) { "Recording is unavailable or empty." }
                currentCoroutineContext().ensureActive()
                onProgress(0)
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(file.absolutePath)
                    val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()?.takeIf { it > 0L }
                        ?: error("Recording duration is unavailable.")
                    val model = assets.openFd(MODEL_ASSET).use { asset ->
                        asset.createInputStream().channel.use { channel ->
                            channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.length)
                        }
                    }
                    currentCoroutineContext().ensureActive()
                    Interpreter(model, Interpreter.Options().apply { setNumThreads(2) }).use { interpreter ->
                        interpreter.allocateTensors()
                        VehicleDetector(interpreter).use { detector ->
                            val tracker = VehicleTracker()
                            val frames = mutableListOf<VehicleFrame>()
                            var positionMs = 0L
                            var decodedFrames = 0
                            var lastProgress = 0
                            while (positionMs < durationMs) {
                                currentCoroutineContext().ensureActive()
                                // The retriever applies container rotation before returning the bitmap.
                                val bitmap = retriever.getScaledFrameAtTime(
                                    positionMs * 1_000L,
                                    MediaMetadataRetriever.OPTION_CLOSEST,
                                    INPUT_SIZE,
                                    INPUT_SIZE,
                                )
                                val detections = if (bitmap == null) {
                                    emptyList()
                                } else {
                                    try {
                                        currentCoroutineContext().ensureActive()
                                        val result = detector.detect(bitmap)
                                        currentCoroutineContext().ensureActive()
                                        decodedFrames++
                                        result
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }
                                frames.add(VehicleFrame(positionMs, tracker.update(detections)))
                                positionMs += SAMPLE_INTERVAL_MS
                                val progress = ((positionMs.toDouble() / durationMs) * 100)
                                    .toInt().coerceIn(0, 99)
                                if (progress != lastProgress) {
                                    onProgress(progress)
                                    lastProgress = progress
                                }
                            }
                            check(decodedFrames > 0) { "No video frames could be decoded." }
                            currentCoroutineContext().ensureActive()
                            onProgress(100)
                            VehicleAnalysis(frames, SAMPLE_INTERVAL_MS)
                        }
                    }
                } finally {
                    retriever.release()
                }
            }
        }
    }

    private companion object {
        const val MODEL_ASSET = "adas/efficientdet_lite0.tflite"
        const val SAMPLE_INTERVAL_MS = 250L
    }
}

private const val INPUT_SIZE = 320

private class VehicleDetector(private val interpreter: Interpreter) : Closeable {
    private val capacity: Int
    private val boxes: Array<Array<FloatArray>>
    private val classes: Array<FloatArray>
    private val scores: Array<FloatArray>
    private val count = FloatArray(1)
    private val output: Map<Int, Any>
    private val input = ByteBuffer.allocateDirect(INPUT_SIZE * INPUT_SIZE * 3).order(ByteOrder.nativeOrder())
    private val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val destination = RectF(0f, 0f, INPUT_SIZE.toFloat(), INPUT_SIZE.toFloat())
    private val tensorBitmap: Bitmap
    private val canvas: Canvas

    init {
        require(interpreter.inputTensorCount == 1 && interpreter.outputTensorCount == 4) {
            "Unsupported vehicle model tensor count."
        }
        val inputTensor = interpreter.getInputTensor(0)
        require(inputTensor.dataType() == DataType.UINT8 &&
            inputTensor.shape().contentEquals(intArrayOf(1, INPUT_SIZE, INPUT_SIZE, 3))) {
            "Unsupported vehicle model input."
        }
        val boxShape = interpreter.getOutputTensor(0).shape()
        require(boxShape.size == 3 && boxShape[0] == 1 && boxShape[1] > 0 && boxShape[2] == 4) {
            "Unsupported vehicle model boxes."
        }
        capacity = boxShape[1]
        val expectedShapes = arrayOf(boxShape, intArrayOf(1, capacity), intArrayOf(1, capacity), intArrayOf(1))
        expectedShapes.forEachIndexed { index, shape ->
            val tensor = interpreter.getOutputTensor(index)
            require(tensor.dataType() == DataType.FLOAT32 && tensor.shape().contentEquals(shape)) {
                "Unsupported vehicle model output $index."
            }
        }
        boxes = Array(1) { Array(capacity) { FloatArray(4) } }
        classes = Array(1) { FloatArray(capacity) }
        scores = Array(1) { FloatArray(capacity) }
        output = mapOf(0 to boxes, 1 to classes, 2 to scores, 3 to count)
        tensorBitmap = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
        canvas = Canvas(tensorBitmap)
    }

    fun detect(bitmap: Bitmap): List<VehicleDetection> {
        // Deliberately stretch both axes. Normalized output coordinates then map
        // directly to the display-oriented source, without padding or cropping.
        canvas.drawBitmap(bitmap, null, destination, paint)
        tensorBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        input.rewind()
        for (pixel in pixels) {
            input.put((pixel shr 16 and 0xff).toByte())
            input.put((pixel shr 8 and 0xff).toByte())
            input.put((pixel and 0xff).toByte())
        }
        input.rewind()
        interpreter.runForMultipleInputsOutputs(arrayOf(input), output)
        check(count[0].isFinite()) { "Vehicle model returned an invalid detection count." }
        return buildList {
            for (index in 0 until count[0].toInt().coerceIn(0, capacity)) {
                val score = scores[0][index]
                if (!score.isFinite() || score < MIN_SCORE) continue
                val rawClass = classes[0][index]
                if (!rawClass.isFinite()) continue
                // Zero-based entries from this model's embedded labelmap.txt.
                val label = when (rawClass.toInt()) {
                    2 -> VehicleLabel.CAR
                    3 -> VehicleLabel.MOTORCYCLE
                    5 -> VehicleLabel.BUS
                    7 -> VehicleLabel.TRUCK
                    else -> continue
                }
                val box = boxes[0][index]
                if (box.any { !it.isFinite() }) continue
                val top = box[0].coerceIn(0f, 1f)
                val left = box[1].coerceIn(0f, 1f)
                val bottom = box[2].coerceIn(0f, 1f)
                val right = box[3].coerceIn(0f, 1f)
                if (right <= left || bottom <= top) continue
                add(VehicleDetection(label, score.coerceAtMost(1f), left, top, right, bottom))
            }
        }
    }

    override fun close() {
        tensorBitmap.recycle()
    }

    private companion object {
        const val MIN_SCORE = 0.4f
    }
}
