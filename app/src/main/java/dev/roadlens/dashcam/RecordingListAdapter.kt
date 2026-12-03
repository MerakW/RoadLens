package dev.roadlens.dashcam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.GradientDrawable
import android.media.MediaMetadataRetriever
import android.text.format.DateFormat
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.collection.LruCache
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.storage.RecordingMetadataStore
import dev.roadlens.dashcam.storage.SegmentStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RecordingListAdapter(
    private val context: Context,
    private val onRecordingSelected: (SegmentStore.StoredRecording) -> Unit,
    private val onRecordingLongPressed: (SegmentStore.StoredRecording) -> Boolean,
) : RecyclerView.Adapter<RecordingListAdapter.ViewHolder>(), AutoCloseable {

    enum class Filter { ALL, INCIDENT, MANUAL, LOOP }

    private val thumbnailExecutor = Executors.newSingleThreadExecutor()
    private val thumbnailCache = LruCache<String, Bitmap>(24)
    private val placeLabels = mutableMapOf<String, String>()
    private var shownRecordings: List<SegmentStore.StoredRecording> = emptyList()
    private var positionsByPath: Map<String, Int> = emptyMap()
    private var activeFilter = Filter.ALL
    private var selectedPath: String? = null
    private var checkedPaths: Set<String> = emptySet()
    var galleryMode: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            notifyDataSetChanged()
        }
    private val dateFormatter = context.resources.configuration.locales[0].let { locale ->
        SimpleDateFormat("${DateFormat.getBestDateTimePattern(locale, "MMMd")} · HH:mm", locale)
    }

    fun submit(recordings: List<SegmentStore.StoredRecording>, filter: Filter = activeFilter) {
        activeFilter = filter
        shownRecordings = recordings.filter { it.matches(filter) }
        positionsByPath = shownRecordings.mapIndexed { index, recording ->
            recording.file.absolutePath to index
        }.toMap()
        notifyDataSetChanged()
    }

    fun updatePlaceName(recording: SegmentStore.StoredRecording, placeName: String) {
        placeLabels[recording.file.absolutePath] = placeName
        positionsByPath[recording.file.absolutePath]?.let {
            notifyItemChanged(it, PAYLOAD_LOCATION)
        }
    }

    fun recordingAt(position: Int) = shownRecordings.getOrNull(position)

    fun highlight(recording: SegmentStore.StoredRecording?) {
        val oldPath = selectedPath
        selectedPath = recording?.file?.absolutePath
        if (oldPath == selectedPath) return
        notifySelectionChanged(setOfNotNull(oldPath, selectedPath))
    }

    fun check(paths: Set<String>) {
        val changed = (paths - checkedPaths) + (checkedPaths - paths)
        checkedPaths = paths.toSet()
        notifySelectionChanged(changed)
    }

    private fun notifySelectionChanged(paths: Set<String>) {
        paths.forEach { path ->
            positionsByPath[path]?.let { notifyItemChanged(it, PAYLOAD_SELECTION) }
        }
    }

    override fun getItemViewType(position: Int): Int =
        if (galleryMode) R.layout.recording_gallery_item else R.layout.recording_list_item

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
        ViewHolder(
            LayoutInflater.from(parent.context).inflate(viewType, parent, false) as MaterialCardView,
            viewType == R.layout.recording_gallery_item,
        )

    override fun getItemCount(): Int = shownRecordings.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(shownRecordings[position])
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: List<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
            return
        }
        if (PAYLOAD_LOCATION in payloads) holder.bindLocation(shownRecordings[position])
        if (PAYLOAD_SELECTION in payloads) holder.bindSelection(shownRecordings[position])
    }

    inner class ViewHolder(
        private val card: MaterialCardView,
        private val gallery: Boolean,
    ) : RecyclerView.ViewHolder(card) {
        private val time = card.findViewById<TextView>(R.id.recordingTime)
        private val category = card.findViewById<TextView>(R.id.recordingCategory)
        private val details = card.findViewById<TextView>(R.id.recordingDetails)
        private val location = card.findViewById<TextView>(R.id.recordingLocation)
        private val thumbnail = card.findViewById<ImageView>(R.id.recordingThumbnail)
        private val check = card.findViewById<ImageView>(R.id.recordingSelectionCheck)

        fun bind(recording: SegmentStore.StoredRecording) {
            time.text = dateFormatter.format(Date(recording.startedAtMs))
            category.text = categoryLabel(recording)
            category.background = GradientDrawable().apply {
                cornerRadius = context.resources.getDimension(R.dimen.shape_control_corner_radius)
                setColor(ContextCompat.getColor(context, categoryColor(recording)))
            }
            val duration = formatDuration(recording.durationMs)
            details.text = if (gallery) duration else context.getString(
                R.string.recording_item_details,
                duration,
                recording.sizeBytes / (1024L * 1024L),
                cameraLabel(recording),
            )
            bindLocation(recording)
            bindSelection(recording)
            card.setOnClickListener {
                recordingAt(bindingAdapterPosition)?.let(onRecordingSelected)
            }
            card.setOnLongClickListener {
                recordingAt(bindingAdapterPosition)?.let(onRecordingLongPressed) ?: false
            }
            bindThumbnail(recording)
        }

        fun bindSelection(recording: SegmentStore.StoredRecording) {
            val path = recording.file.absolutePath
            val checked = path in checkedPaths
            card.isSelected = checked || path == selectedPath
            card.strokeWidth = if (card.isSelected) {
                (2 * context.resources.displayMetrics.density).toInt()
            } else 0
            check.visibility = if (checked) View.VISIBLE else View.GONE
        }

        fun bindLocation(recording: SegmentStore.StoredRecording) {
            location.text = placeLabels[recording.file.absolutePath]
                ?: recording.metadata?.placeName
                ?: recording.location()?.let {
                    context.getString(
                        R.string.recording_location_coordinates,
                        it.latitude,
                        it.longitude,
                    )
                }
                ?: context.getString(R.string.recording_location_unknown)
        }

        private fun bindThumbnail(recording: SegmentStore.StoredRecording) {
            val path = recording.file.absolutePath
            thumbnailCache[path]?.let {
                thumbnail.setImageBitmap(it)
                return
            }
            thumbnail.setImageDrawable(null)
            thumbnailExecutor.execute {
                val bitmap = extractThumbnail(path) ?: return@execute
                thumbnailCache.put(path, bitmap)
                thumbnail.post {
                    if (bindingAdapterPosition != RecyclerView.NO_POSITION &&
                        shownRecordings.getOrNull(bindingAdapterPosition)?.file?.absolutePath == path
                    ) {
                        thumbnail.setImageBitmap(bitmap)
                    }
                }
            }
        }
    }

    private fun SegmentStore.StoredRecording.matches(filter: Filter): Boolean {
        val sources = metadata?.protectionSources.orEmpty()
        val isEventClip = metadata?.eventId != null && metadata.eventTriggeredAtMs != null
        return when (filter) {
            Filter.ALL -> true
            Filter.INCIDENT -> isEventClip &&
                sources.singleOrNull() == RecordingMetadataStore.ProtectionSource.INCIDENT
            Filter.MANUAL -> isEventClip &&
                sources.singleOrNull() == RecordingMetadataStore.ProtectionSource.MANUAL
            Filter.LOOP -> !isEventClip && !protected
        }
    }

    private fun categoryLabel(recording: SegmentStore.StoredRecording): String {
        val sources = recording.metadata?.protectionSources.orEmpty()
        val eventSource = if (
            recording.metadata?.eventId != null &&
            recording.metadata.eventTriggeredAtMs != null
        ) {
            sources.singleOrNull()
        } else {
            null
        }
        return context.getString(
            when (eventSource) {
                RecordingMetadataStore.ProtectionSource.INCIDENT -> R.string.recording_incident
                RecordingMetadataStore.ProtectionSource.MANUAL -> R.string.recording_manual
                null -> if (recording.protected) {
                    R.string.recording_protected_unknown
                } else {
                    R.string.normal_label
                }
            },
        )
    }

    private fun categoryColor(recording: SegmentStore.StoredRecording): Int {
        val sources = recording.metadata?.protectionSources.orEmpty()
        val eventSource = if (
            recording.metadata?.eventId != null &&
            recording.metadata.eventTriggeredAtMs != null
        ) {
            sources.singleOrNull()
        } else {
            null
        }
        return when (eventSource) {
            RecordingMetadataStore.ProtectionSource.INCIDENT ->
                R.color.recording_incident_container
            RecordingMetadataStore.ProtectionSource.MANUAL ->
                R.color.recording_manual_container
            null -> if (recording.protected) {
                R.color.recording_unknown_container
            } else {
                R.color.recording_loop_container
            }
        }
    }

    private fun cameraLabel(recording: SegmentStore.StoredRecording): String {
        return context.getString(
            when (AppSettings.CameraMode.fromId(recording.metadata?.cameraModeId)) {
                AppSettings.CameraMode.REAR_MAIN -> R.string.camera_mode_main
                AppSettings.CameraMode.REAR_ULTRA_WIDE -> R.string.camera_mode_ultra
                AppSettings.CameraMode.FRONT -> R.string.camera_mode_front
            },
        ).takeIf { recording.metadata?.cameraModeId != null }
            ?: context.getString(R.string.camera_mode_unknown)
    }

    private fun SegmentStore.StoredRecording.location(): RecordingMetadataStore.GeoPoint? =
        metadata?.eventLocation ?: metadata?.startLocation ?: metadata?.endLocation

    private fun extractThumbnail(path: String): Bitmap? = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(path)
            retriever.getScaledFrameAtTime(
                2_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 512, 288,
            )
        } finally {
            retriever.release()
        }
    }.getOrNull()

    private fun formatDuration(durationMs: Long): String {
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(durationMs)
        return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    override fun close() {
        thumbnailExecutor.shutdownNow()
        thumbnailCache.evictAll()
    }

    companion object {
        private const val PAYLOAD_LOCATION = "location"
        private const val PAYLOAD_SELECTION = "selection"
    }
}
