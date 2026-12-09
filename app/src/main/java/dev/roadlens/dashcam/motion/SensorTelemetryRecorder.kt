package dev.roadlens.dashcam.motion

import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import dev.roadlens.dashcam.location.LocationTelemetry
import java.io.BufferedWriter
import java.io.File
import java.util.ArrayDeque
import java.util.Locale

/**
 * Writes opt-in motion diagnostics beside each MP4 without blocking camera callbacks.
 *
 * The CSV wall-clock column uses the same clock as the video timestamp overlay, so a
 * visible frame can be matched directly to accelerometer, gyroscope, GPS, and event data.
 */
class SensorTelemetryRecorder : AutoCloseable {
    private data class Row(
        val wallTimeMs: Long,
        val csv: String,
    )

    private val thread = HandlerThread("RoadLensSensorTelemetry").apply { start() }
    private val handler = Handler(thread.looper)
    private val historyLock = Any()
    private val recentRows = ArrayDeque<Row>()

    @Volatile
    private var closed = false
    private var activeVideoPath: String? = null
    private var writer: BufferedWriter? = null
    private var lastRecordedElapsedNanos = Long.MIN_VALUE

    fun startSegment(videoFile: File) {
        if (closed) return
        val path = videoFile.absolutePath
        handler.post {
            closeWriter()
            val destination = sidecarFor(videoFile)
            runCatching {
                destination.parentFile?.mkdirs()
                writer = destination.bufferedWriter().also {
                    it.appendLine(CSV_HEADER)
                    it.flush()
                }
                activeVideoPath = path
            }.onFailure {
                Log.w(TAG, "Unable to start sensor telemetry for ${videoFile.name}", it)
                closeWriter()
            }
        }
    }

    fun record(
        reading: IncidentMotionDetector.Reading,
        location: LocationTelemetry.Snapshot?,
        sensitivityId: String,
    ) {
        if (closed) return
        if (lastRecordedElapsedNanos != Long.MIN_VALUE &&
            reading.elapsedRealtimeNanos - lastRecordedElapsedNanos < MIN_SAMPLE_INTERVAL_NANOS
        ) return
        lastRecordedElapsedNanos = reading.elapsedRealtimeNanos
        append(
            Row(
                reading.wallTimeMs,
                formatRow(
                    reading = reading,
                    location = location,
                    sensitivityId = sensitivityId,
                    event = "",
                ),
            ),
        )
    }

    fun markEvent(
        event: String,
        wallTimeMs: Long,
        reading: IncidentMotionDetector.Reading?,
        location: LocationTelemetry.Snapshot?,
        sensitivityId: String,
    ) {
        if (closed) return
        append(
            Row(
                wallTimeMs,
                formatRow(
                    reading = reading,
                    location = location,
                    sensitivityId = sensitivityId,
                    event = event,
                    wallTimeOverrideMs = wallTimeMs,
                ),
            ),
            flush = true,
        )
    }

    fun finishSegment(videoFile: File) {
        if (closed) return
        val path = videoFile.absolutePath
        handler.post {
            if (activeVideoPath == path) closeWriter()
        }
    }

    fun finishActiveSegment() {
        if (closed) return
        handler.post(::closeWriter)
    }

    /** Creates a time-trimmed companion CSV for a Saved or Incident event video. */
    fun writeEventLog(videoFile: File, startMs: Long, endMs: Long): Boolean {
        val rows = synchronized(historyLock) {
            recentRows.filter { it.wallTimeMs in startMs..endMs }
        }.sortedBy { it.wallTimeMs }
        if (rows.isEmpty()) return false
        return runCatching {
            sidecarFor(videoFile).bufferedWriter().use { output ->
                output.appendLine(CSV_HEADER)
                rows.forEach { output.appendLine(it.csv) }
            }
            true
        }.onFailure {
            Log.w(TAG, "Unable to write event sensor telemetry for ${videoFile.name}", it)
        }.getOrDefault(false)
    }

    private fun append(row: Row, flush: Boolean = false) {
        synchronized(historyLock) {
            recentRows.addLast(row)
            val cutoff = row.wallTimeMs - HISTORY_DURATION_MS
            while (recentRows.firstOrNull()?.wallTimeMs?.let { it < cutoff } == true) {
                recentRows.removeFirst()
            }
        }
        handler.post {
            val output = writer ?: return@post
            runCatching {
                output.appendLine(row.csv)
                if (flush) output.flush()
            }.onFailure {
                Log.w(TAG, "Unable to append sensor telemetry", it)
                closeWriter()
            }
        }
    }

    private fun closeWriter() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        activeVideoPath = null
    }

    override fun close() {
        if (closed) return
        closed = true
        handler.post(::closeWriter)
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "SensorTelemetry"
        private const val MIN_SAMPLE_INTERVAL_NANOS = 20_000_000L
        private const val HISTORY_DURATION_MS = 6L * 60L * 1_000L
        private const val CSV_HEADER =
            "wall_time_ms,elapsed_realtime_ns,event,sensitivity,total_accel_mps2," +
                "device_x_mps2,device_y_mps2,device_z_mps2,longitudinal_mps2," +
                "lateral_mps2,vertical_mps2,gyro_total_radps,gyro_x_radps," +
                "gyro_y_radps,gyro_z_radps,gps_speed_kph,gps_bearing_deg," +
                "latitude,longitude,vertical_bump,impact_candidate," +
                "sustained_candidate,combined_candidate,threshold_triggered"

        fun sidecarFor(videoFile: File): File =
            File(videoFile.parentFile, ".${videoFile.name}.sensors.csv")

        fun hasSidecar(videoFile: File): Boolean = sidecarFor(videoFile).isFile

        fun deleteSidecar(videoFile: File) {
            sidecarFor(videoFile).delete()
        }

        fun moveSidecar(sourceVideo: File, destinationVideo: File) {
            val source = sidecarFor(sourceVideo)
            if (!source.exists()) return
            val destination = sidecarFor(destinationVideo)
            if (!source.renameTo(destination)) {
                runCatching {
                    source.copyTo(destination, overwrite = true)
                    source.delete()
                }
            }
        }

        private fun formatRow(
            reading: IncidentMotionDetector.Reading?,
            location: LocationTelemetry.Snapshot?,
            sensitivityId: String,
            event: String,
            wallTimeOverrideMs: Long? = null,
        ): String = listOf(
            (wallTimeOverrideMs ?: reading?.wallTimeMs ?: System.currentTimeMillis()).toString(),
            reading?.elapsedRealtimeNanos?.toString().orEmpty(),
            event,
            sensitivityId,
            reading?.accelerationMetersPerSecondSquared.csvFloat(),
            reading?.deviceX.csvFloat(),
            reading?.deviceY.csvFloat(),
            reading?.deviceZ.csvFloat(),
            reading?.longitudinalMetersPerSecondSquared.csvFloat(),
            reading?.lateralMetersPerSecondSquared.csvFloat(),
            reading?.verticalMetersPerSecondSquared.csvFloat(),
            reading?.rotationRadiansPerSecond.csvFloat(),
            reading?.rotationX.csvFloat(),
            reading?.rotationY.csvFloat(),
            reading?.rotationZ.csvFloat(),
            location?.speedKph.csvFloat(),
            location?.bearingDegrees.csvFloat(),
            location?.latitude.csvDouble(),
            location?.longitude.csvDouble(),
            reading?.verticalDominantBump.csvBoolean(),
            reading?.impactCandidate.csvBoolean(),
            reading?.sustainedCandidate.csvBoolean(),
            reading?.combinedCandidate.csvBoolean(),
            reading?.thresholdTriggered.csvBoolean(),
        ).joinToString(",")

        private fun Float?.csvFloat(): String =
            this?.let { String.format(Locale.US, "%.4f", it) }.orEmpty()

        private fun Double?.csvDouble(): String =
            this?.let { String.format(Locale.US, "%.7f", it) }.orEmpty()

        private fun Boolean?.csvBoolean(): String = when (this) {
            true -> "1"
            false -> "0"
            null -> ""
        }
    }
}
