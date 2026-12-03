package dev.roadlens.dashcam.storage

import android.content.ContentUris
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.camera.video.FileOutputOptions
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.motion.SensorTelemetryRecorder
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Stage 4A storage.
 *
 * New clips are kept in the app-specific external Movies directory. Android's
 * gallery does not index this location, while RoadLens can still list, play,
 * protect, and prune the files without broad storage permissions.
 */
class SegmentStore(context: Context) {
    data class PendingSegment(
        val file: File,
        val displayName: String,
        val startedAtMs: Long,
        val outputOptions: FileOutputOptions,
    )

    data class Segment(
        val file: File,
        val uri: Uri,
        val displayName: String,
        val startedAtMs: Long,
        val durationMs: Long,
    )

    data class StoredRecording(
        val file: File,
        val displayName: String,
        val startedAtMs: Long,
        val durationMs: Long,
        val sizeBytes: Long,
        val protected: Boolean,
        val metadata: RecordingMetadataStore.Metadata?,
    )

    data class Stats(
        val totalBytes: Long,
        val segmentCount: Int,
        val protectedCount: Int,
    )

    data class ImportResult(
        val importedCount: Int,
        val failedCount: Int,
    )

    data class EventClipResult(
        val recording: StoredRecording,
        val triggerOffsetMs: Long,
    )

    data class RecoveryResult(
        val recoveredCount: Int,
        val removedEmptyCount: Int,
        val unreadableCount: Int,
    )

    private data class PublicRecording(
        val uri: Uri,
        val displayName: String,
        val startedAtMs: Long,
        val sizeBytes: Long,
        val protected: Boolean,
    )

    private enum class MediaTrackKind { VIDEO, AUDIO }

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val settings = AppSettings(appContext)
    private val metadataStore = RecordingMetadataStore()
    private val rootDirectory = File(
        requireNotNull(appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)) {
            "External app storage is unavailable"
        },
        DIRECTORY_NAME,
    ).apply { mkdirs() }
    private val protectedDirectory = File(rootDirectory, PROTECTED_DIRECTORY_NAME).apply {
        mkdirs()
    }

    private val fileNameFormatter =
        SimpleDateFormat("'RL_'yyyyMMdd_HHmmss_SSS'.mp4'", Locale.US)

    init {
        File(rootDirectory, NO_MEDIA_FILE_NAME).runCatching {
            if (!exists()) createNewFile()
        }
    }

    @Synchronized
    fun createSegmentOutput(): PendingSegment {
        val startedAtMs = System.currentTimeMillis()
        val displayName = fileNameFormatter.format(Date(startedAtMs))
        val file = File(rootDirectory, displayName)
        return PendingSegment(
            file = file,
            displayName = displayName,
            startedAtMs = startedAtMs,
            outputOptions = FileOutputOptions.Builder(file).build(),
        )
    }

    fun finalizeSegment(
        pending: PendingSegment,
        durationMs: Long,
    ): Segment = Segment(
        file = pending.file,
        uri = Uri.fromFile(pending.file),
        displayName = pending.displayName,
        startedAtMs = pending.startedAtMs,
        durationMs = durationMs,
    )

    fun listRecordings(): List<StoredRecording> =
        recordingFiles(includeProtected = true)
            .mapNotNull { file ->
                storedRecording(file).takeIf { it.sizeBytes > 0L && it.durationMs > 0L }
            }
            .sortedByDescending { it.startedAtMs }

    fun latestRecording(): StoredRecording? = listRecordings().firstOrNull()

    fun stats(): Stats {
        val recordings = listRecordings()
        return Stats(
            totalBytes = recordings.sumOf { it.sizeBytes },
            segmentCount = recordings.size,
            protectedCount = recordings.count { it.protected },
        )
    }

    fun usableBytes(): Long = rootDirectory.usableSpace

    /** Recovers playable files left without metadata after a process/power interruption. */
    fun recoverInterruptedRecordings(): RecoveryResult {
        var recovered = 0
        var removedEmpty = 0
        var unreadable = 0
        val recoveryCutoffMs = System.currentTimeMillis() - RECOVERY_MIN_AGE_MS

        val candidates = rootDirectory.listFiles()
            ?.filter {
                it.isRecordingFile() &&
                    it.lastModified() <= recoveryCutoffMs &&
                    metadataStore.read(it) == null
            }
            .orEmpty()
        for (file in candidates) {
            if (file.length() == 0L) {
                if (file.delete()) {
                    SensorTelemetryRecorder.deleteSidecar(file)
                    removedEmpty += 1
                }
                continue
            }

            val durationMs = readDurationMs(file)
            if (durationMs <= 0L) {
                // Never destroy a non-empty file automatically. A future repair tool
                // or desktop utility may still be able to recover its media samples.
                unreadable += 1
                continue
            }

            val parsedStart = runCatching { fileNameFormatter.parse(file.name)?.time }.getOrNull()
            val startedAtMs = parsedStart
                ?: (file.lastModified() - durationMs).coerceAtLeast(0L)
            metadataStore.writeFinalized(
                videoFile = file,
                startedAtMs = startedAtMs,
                durationMs = durationMs,
                cameraModeId = null,
                startLocation = null,
                endLocation = null,
            )
            recovered += 1
        }

        return RecoveryResult(recovered, removedEmpty, unreadable)
    }

    /** Deletes only normal clips, oldest first. Protected clips are never pruned. */
    fun pruneOldest(): Int {
        val allRecordings = listRecordings()
        val normalRecordings = allRecordings
            .filterNot { it.protected }
            .sortedBy { it.startedAtMs }
        var totalBytes = allRecordings.sumOf { it.sizeBytes }
        var deleted = 0

        for (recording in normalRecordings) {
            val overQuota = totalBytes > settings.storageLimitBytes
            val lowFreeSpace = usableBytes() < DEFAULT_MIN_FREE_BYTES
            if (!overQuota && !lowFreeSpace) break

            if (recording.file.delete()) {
                metadataStore.delete(recording.file)
                SensorTelemetryRecorder.deleteSidecar(recording.file)
                totalBytes -= recording.sizeBytes
                deleted += 1
            }
        }

        return deleted
    }

    /** Protects complete newest files until they cover at least [windowMs]. */
    fun protectRecent(
        windowMs: Long,
        newestSegment: Segment,
        protectionSource: RecordingMetadataStore.ProtectionSource,
        incidentEventId: String? = null,
    ): Int {
        val recordings = listRecordings()
        var coveredMs = 0L
        var changed = 0

        for (recording in recordings) {
            if (coveredMs >= windowMs) break

            val duration = when {
                recording.file.absolutePath == newestSegment.file.absolutePath ->
                    newestSegment.durationMs
                recording.durationMs > 0L -> recording.durationMs
                else -> DEFAULT_SEGMENT_DURATION_MS
            }

            val protectedFile = if (recording.protected) {
                recording.file
            } else {
                moveToProtected(recording.file)?.also { changed += 1 }
            }
            if (protectedFile != null) {
                metadataStore.addProtection(
                    videoFile = protectedFile,
                    source = protectionSource,
                    incidentEventId = incidentEventId,
                    fallbackStartedAtMs = recording.startedAtMs,
                    fallbackDurationMs = duration,
                )
            }
            coveredMs += duration.coerceAtLeast(1L)
        }

        return changed
    }

    fun recordMetadata(
        segment: Segment,
        cameraModeId: String?,
        startLocation: RecordingMetadataStore.GeoPoint?,
        endLocation: RecordingMetadataStore.GeoPoint?,
    ) {
        metadataStore.writeFinalized(
            videoFile = segment.file,
            startedAtMs = segment.startedAtMs,
            durationMs = segment.durationMs,
            cameraModeId = cameraModeId,
            startLocation = startLocation,
            endLocation = endLocation,
        )
    }

    fun updatePlaceName(recording: StoredRecording, placeName: String) {
        metadataStore.setPlaceName(recording.file, placeName)
    }

    fun deleteRecording(recording: StoredRecording): Boolean {
        val deleted = recording.file.delete()
        if (deleted) {
            metadataStore.delete(recording.file)
            SensorTelemetryRecorder.deleteSidecar(recording.file)
        }
        return deleted
    }

    /**
     * Losslessly remuxes a wall-clock range from finalized loop chunks into one
     * event MP4. The active camera encoder is never stopped by this operation.
     */
    fun createEventClip(
        eventId: String,
        source: RecordingMetadataStore.ProtectionSource,
        triggerAtMs: Long,
        windowStartMs: Long,
        windowEndMs: Long,
        eventLocation: RecordingMetadataStore.GeoPoint?,
    ): EventClipResult? {
        val inputs = recordingFiles(includeProtected = false)
            .map(::storedRecording)
            .filter { recording ->
                recording.metadata != null &&
                recording.durationMs > 0L &&
                    recording.startedAtMs <= windowEndMs &&
                    recording.startedAtMs + recording.durationMs >= windowStartMs
            }
            .sortedBy { it.startedAtMs }
        if (inputs.isEmpty()) return null

        val prefix = if (source == RecordingMetadataStore.ProtectionSource.INCIDENT) {
            "INC"
        } else {
            "SAVE"
        }
        val displayName = "RL_${prefix}_${EVENT_FILE_FORMATTER.format(Date(triggerAtMs))}.mp4"
        val destination = uniqueDestination(protectedDirectory, displayName)
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var firstAbsolutePtsUs = -1L
        var lastOutputPtsUs = -1L
        var firstInput: StoredRecording? = null
        var lastInput: StoredRecording? = null

        val completed = runCatching {
            val referenceFormats = inputs.asSequence()
                .mapNotNull { recording -> readTrackFormats(recording.file) }
                .firstOrNull { MediaTrackKind.VIDEO in it }
                ?: return@runCatching false
            val outputTracks = linkedMapOf<MediaTrackKind, Int>()
            muxer = MediaMuxer(
                destination.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            ).also { output ->
                readRotation(inputs.first().file)?.let(output::setOrientationHint)
                referenceFormats[MediaTrackKind.VIDEO]?.let {
                    outputTracks[MediaTrackKind.VIDEO] = output.addTrack(it)
                }
                referenceFormats[MediaTrackKind.AUDIO]?.let {
                    outputTracks[MediaTrackKind.AUDIO] = output.addTrack(it)
                }
                output.start()
                muxerStarted = true
            }
            val lastTrackPtsUs = mutableMapOf<MediaTrackKind, Long>()
            var wroteVideo = false

            for (recording in inputs) {
                val extractor = MediaExtractor()
                try {
                    extractor.setDataSource(recording.file.absolutePath)
                    val inputTracks = mutableMapOf<Int, MediaTrackKind>()
                    for (index in 0 until extractor.trackCount) {
                        val kind = extractor.getTrackFormat(index).trackKind() ?: continue
                        if (kind !in outputTracks || kind in inputTracks.values) continue
                        inputTracks[index] = kind
                        extractor.selectTrack(index)
                    }
                    if (MediaTrackKind.VIDEO !in inputTracks.values) continue

                    val relativeStartUs = TimeUnit.MILLISECONDS.toMicros(
                        (windowStartMs - recording.startedAtMs).coerceAtLeast(0L),
                    )
                    extractor.seekTo(relativeStartUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    val bufferSize = inputTracks.keys.maxOfOrNull { index ->
                        extractor.getTrackFormat(index)
                            .getIntegerOrNull(MediaFormat.KEY_MAX_INPUT_SIZE)
                            ?: 0
                    }?.coerceAtLeast(EVENT_COPY_BUFFER_BYTES) ?: EVENT_COPY_BUFFER_BYTES
                    val buffer = ByteBuffer.allocateDirect(bufferSize)
                    val info = MediaCodec.BufferInfo()

                    while (true) {
                        val inputTrack = extractor.sampleTrackIndex
                        if (inputTrack < 0) break
                        val kind = inputTracks[inputTrack]
                        if (kind == null) {
                            extractor.advance()
                            continue
                        }
                        buffer.clear()
                        val sampleSize = extractor.readSampleData(buffer, 0)
                        if (sampleSize < 0) break
                        val sampleTimeUs = extractor.sampleTime
                        if (sampleTimeUs < 0L) break
                        val absolutePtsUs = TimeUnit.MILLISECONDS.toMicros(recording.startedAtMs) +
                            sampleTimeUs
                        if (absolutePtsUs > TimeUnit.MILLISECONDS.toMicros(windowEndMs)) break

                        if (firstAbsolutePtsUs < 0L) {
                            firstAbsolutePtsUs = absolutePtsUs
                            firstInput = recording
                        }
                        var outputPtsUs = (absolutePtsUs - firstAbsolutePtsUs).coerceAtLeast(0L)
                        val previousTrackPtsUs = lastTrackPtsUs[kind] ?: -1L
                        if (outputPtsUs <= previousTrackPtsUs) {
                            outputPtsUs = previousTrackPtsUs + 1L
                        }
                        var codecFlags = 0
                        if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                        }
                        if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0) {
                            codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
                        }
                        info.set(0, sampleSize, outputPtsUs, codecFlags)
                        muxer?.writeSampleData(requireNotNull(outputTracks[kind]), buffer, info)
                        lastTrackPtsUs[kind] = outputPtsUs
                        lastOutputPtsUs = maxOf(lastOutputPtsUs, outputPtsUs)
                        if (kind == MediaTrackKind.VIDEO) wroteVideo = true
                        lastInput = recording
                        extractor.advance()
                    }
                } finally {
                    extractor.release()
                }
            }
            val videoEndUs = lastTrackPtsUs[MediaTrackKind.VIDEO] ?: -1L
            val audioExpected = MediaTrackKind.AUDIO in outputTracks
            val audioEndUs = lastTrackPtsUs[MediaTrackKind.AUDIO] ?: -1L
            val audioTailComplete = !audioExpected ||
                audioEndUs >= 0L && videoEndUs - audioEndUs <= MAX_EVENT_AUDIO_TAIL_GAP_US
            if (!audioTailComplete) {
                Log.w(
                    TAG,
                    "Event kept with incomplete audio tail because video is authoritative: " +
                        "videoEndUs=$videoEndUs audioEndUs=$audioEndUs",
                )
            }
            wroteVideo && lastOutputPtsUs >= 0L
        }.getOrDefault(false)

        if (muxerStarted) runCatching { muxer?.stop() }
        runCatching { muxer?.release() }
        if (!completed || destination.length() <= 0L || firstAbsolutePtsUs < 0L) {
            destination.delete()
            return null
        }

        val startedAtMs = TimeUnit.MICROSECONDS.toMillis(firstAbsolutePtsUs)
        val durationMs = TimeUnit.MICROSECONDS.toMillis(lastOutputPtsUs).coerceAtLeast(1L)
        metadataStore.writeEvent(
            videoFile = destination,
            startedAtMs = startedAtMs,
            durationMs = durationMs,
            cameraModeId = firstInput?.metadata?.cameraModeId,
            startLocation = firstInput?.metadata?.startLocation,
            endLocation = lastInput?.metadata?.endLocation,
            source = source,
            eventId = eventId,
            eventTriggeredAtMs = triggerAtMs,
            eventLocation = eventLocation,
        )
        return EventClipResult(
            recording = storedRecording(destination),
            triggerOffsetMs = (triggerAtMs - startedAtMs).coerceIn(0L, durationMs),
        )
    }

    /**
     * User-triggered copy/verify/delete migration from the former public
     * MediaStore folders. A public row is deleted only after a complete private
     * copy is verified. If deletion is not allowed, the private copy is removed
     * to avoid silently creating duplicates.
     */
    fun importPublicRecordings(): ImportResult {
        var imported = 0
        var failed = 0

        for (recording in queryPublicRecordings()) {
            val directory = if (recording.protected) protectedDirectory else rootDirectory
            val destination = uniqueDestination(directory, recording.displayName)
            val copied = runCatching {
                resolver.openInputStream(recording.uri)?.use { input ->
                    destination.outputStream().use { output -> input.copyTo(output) }
                } != null
            }.getOrDefault(false)

            val verified = copied && destination.length() > 0L &&
                (recording.sizeBytes <= 0L || destination.length() == recording.sizeBytes)
            if (!verified) {
                destination.delete()
                failed += 1
                continue
            }

            destination.setLastModified(recording.startedAtMs)
            val sourceDeleted = runCatching {
                resolver.delete(recording.uri, null, null) > 0
            }.getOrDefault(false)
            if (sourceDeleted) {
                imported += 1
            } else {
                destination.delete()
                failed += 1
            }
        }

        return ImportResult(imported, failed)
    }

    private fun queryPublicRecordings(): List<PublicRecording> {
        val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        }
        val pathColumn = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            MediaStore.MediaColumns.RELATIVE_PATH
        } else {
            MediaStore.Video.Media.DATA
        }
        val projection = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.DATE_TAKEN,
            MediaStore.Video.Media.SIZE,
            pathColumn,
        )
        val (selection, arguments) = publicSelection()
        val recordings = mutableListOf<PublicRecording>()

        runCatching {
            resolver.query(
                collection,
                projection,
                selection,
                arguments,
                "${MediaStore.Video.Media.DATE_TAKEN} ASC",
            )?.use { cursor ->
                val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
                val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
                val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_TAKEN)
                val sizeColumn = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
                val publicPathColumn = cursor.getColumnIndexOrThrow(pathColumn)

                while (cursor.moveToNext()) {
                    val path = cursor.getString(publicPathColumn).orEmpty()
                    recordings += PublicRecording(
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(idColumn)),
                        displayName = cursor.getString(nameColumn).orEmpty(),
                        startedAtMs = cursor.getLong(dateColumn),
                        sizeBytes = cursor.getLong(sizeColumn),
                        protected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            path == PUBLIC_PROTECTED_RELATIVE_PATH
                        } else {
                            path.contains("${File.separator}RoadLens${File.separator}Protected")
                        },
                    )
                }
            }
        }
        return recordings
    }

    private fun publicSelection(): Pair<String, Array<String>> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "(${MediaStore.MediaColumns.RELATIVE_PATH}=? OR " +
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?) AND " +
                "${MediaStore.MediaColumns.MIME_TYPE}=? AND " +
                "${MediaStore.MediaColumns.IS_PENDING}=0" to arrayOf(
                PUBLIC_NORMAL_RELATIVE_PATH,
                PUBLIC_PROTECTED_RELATIVE_PATH,
                MIME_TYPE,
            )
        } else {
            "${MediaStore.Video.Media.DATA} LIKE ? AND " +
                "${MediaStore.MediaColumns.MIME_TYPE}=?" to arrayOf(
                File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
                    "RoadLens",
                ).path + File.separator + "%",
                MIME_TYPE,
            )
        }
    }

    private fun recordingFiles(includeProtected: Boolean): List<File> {
        val normal = rootDirectory.listFiles()
            ?.filter { it.isRecordingFile() }
            .orEmpty()
        if (!includeProtected) return normal

        val protected = protectedDirectory.listFiles()
            ?.filter { it.isRecordingFile() }
            .orEmpty()
        return normal + protected
    }

    private fun storedRecording(file: File): StoredRecording {
        val metadata = metadataStore.read(file)
        return StoredRecording(
            file = file,
            displayName = file.name,
            startedAtMs = metadata?.startedAtMs?.takeIf { it > 0L }
                ?: file.lastModified().takeIf { it > 0L }
                ?: 0L,
            durationMs = metadata?.durationMs?.takeIf { it > 0L } ?: readDurationMs(file),
            sizeBytes = file.length() + SensorTelemetryRecorder.sidecarFor(file).length(),
            protected = file.parentFile?.absolutePath == protectedDirectory.absolutePath,
            metadata = metadata,
        )
    }

    private fun readDurationMs(file: File): Long {
        if (!file.exists() || file.length() == 0L) return 0L
        return runCatching {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?: 0L
            } finally {
                retriever.release()
            }
        }.getOrDefault(0L)
    }

    private fun readRotation(file: File): Int? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull()
        } finally {
            retriever.release()
        }
    }.getOrNull()

    private fun readTrackFormats(file: File): Map<MediaTrackKind, MediaFormat>? = runCatching {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            buildMap {
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val kind = format.trackKind() ?: continue
                    if (kind !in this) put(kind, format)
                }
            }
        } finally {
            extractor.release()
        }
    }.getOrNull()

    private fun MediaFormat.trackKind(): MediaTrackKind? =
        getString(MediaFormat.KEY_MIME)?.let { mime ->
            when {
                mime.startsWith("video/") -> MediaTrackKind.VIDEO
                mime.startsWith("audio/") -> MediaTrackKind.AUDIO
                else -> null
            }
        }

    private fun MediaFormat.getIntegerOrNull(key: String): Int? =
        if (containsKey(key)) getInteger(key) else null

    private fun moveToProtected(source: File): File? {
        if (!source.exists() || source.parentFile == protectedDirectory) return source

        val destination = uniqueDestination(protectedDirectory, source.name)
        if (source.renameTo(destination)) {
            metadataStore.move(source, destination)
            SensorTelemetryRecorder.moveSidecar(source, destination)
            return destination
        }

        return runCatching {
            source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output) }
            }
            if (destination.length() != source.length()) {
                destination.delete()
                null
            } else {
                destination.setLastModified(source.lastModified())
                if (!source.delete()) {
                    destination.delete()
                    null
                } else {
                    metadataStore.move(source, destination)
                    SensorTelemetryRecorder.moveSidecar(source, destination)
                    destination
                }
            }
        }.getOrElse {
            destination.delete()
            null
        }
    }

    private fun uniqueDestination(directory: File, name: String): File {
        val preferred = File(directory, name)
        if (!preferred.exists()) return preferred

        val stem = name.substringBeforeLast('.', name)
        val extension = name.substringAfterLast('.', "mp4")
        return File(directory, "${stem}_${System.currentTimeMillis()}.$extension")
    }

    private fun File.isRecordingFile(): Boolean =
        isFile && extension.equals("mp4", ignoreCase = true)

    companion object {
        private const val TAG = "SegmentStore"
        private const val MAX_EVENT_AUDIO_TAIL_GAP_US = 250_000L
        const val DEFAULT_MIN_FREE_BYTES = 1L * 1024L * 1024L * 1024L
        const val DEFAULT_SEGMENT_DURATION_MS = 3L * 60L * 1000L

        private const val EVENT_COPY_BUFFER_BYTES = 4 * 1024 * 1024
        private const val RECOVERY_MIN_AGE_MS = 30_000L
        private const val DIRECTORY_NAME = "RoadLens"
        private const val PROTECTED_DIRECTORY_NAME = "Protected"
        private const val NO_MEDIA_FILE_NAME = ".nomedia"
        private const val MIME_TYPE = "video/mp4"
        private const val PUBLIC_NORMAL_RELATIVE_PATH = "Movies/RoadLens/"
        private const val PUBLIC_PROTECTED_RELATIVE_PATH = "Movies/RoadLens/Protected/"
        private val EVENT_FILE_FORMATTER =
            SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
    }
}
