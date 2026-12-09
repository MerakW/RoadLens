package dev.roadlens.dashcam

import android.accessibilityservice.AccessibilityServiceInfo
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ContentValues
import android.content.DialogInterface
import android.content.Intent
import android.content.res.Configuration
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.MenuItem
import android.view.ViewGroup
import android.widget.LinearLayout
import android.view.accessibility.AccessibilityManager
import android.view.animation.PathInterpolator
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updateLayoutParams
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.BaseTransientBottomBar
import com.google.android.material.snackbar.Snackbar
import dev.roadlens.dashcam.databinding.ActivityRecordingsBinding
import dev.roadlens.dashcam.location.PlaceNameResolver
import dev.roadlens.dashcam.motion.SensorTelemetryRecorder
import dev.roadlens.dashcam.service.RecordingService
import dev.roadlens.dashcam.settings.AppSettings
import dev.roadlens.dashcam.storage.RecordingMetadataStore
import dev.roadlens.dashcam.storage.SegmentStore
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

class RecordingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivityRecordingsBinding
    private lateinit var segmentStore: SegmentStore
    private lateinit var adapter: RecordingListAdapter
    private lateinit var placeNameResolver: PlaceNameResolver
    private lateinit var player: ExoPlayer
    private lateinit var vehicleReview: VehicleReview
    private lateinit var settings: AppSettings
    private var recordings: List<SegmentStore.StoredRecording> = emptyList()
    private var selectedRecording: SegmentStore.StoredRecording? = null
    private var videoAspectRatio = VIDEO_ASPECT_RATIO
    private val checkedPaths = linkedSetOf<String>()
    private lateinit var layoutManager: GridLayoutManager
    private var galleryMode = true
    private var operationInProgress = false
    private var progressTitle: String? = null
    private lateinit var viewModeAction: MenuItem
    private lateinit var selectAllAction: MenuItem
    private val showingGalleryPlayer: Boolean
        get() = galleryMode && selectedRecording != null
    private val splitView: Boolean
        get() = !galleryMode && resources.configuration.orientation ==
            Configuration.ORIENTATION_LANDSCAPE
    private var activeFeedback: Snackbar? = null
    private var feedbackDismissRunnable: Runnable? = null
    private val dateFormatter by lazy {
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", resources.configuration.locales[0])
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityRecordingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        hideSystemBars()
        applySafeAreaInsets()
        binding.root.addOnLayoutChangeListener { _, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                updatePlaybackLayout()
            }
        }

        settings = AppSettings(this)
        galleryMode = settings.recordingGalleryMode
        segmentStore = SegmentStore(this)
        placeNameResolver = PlaceNameResolver(this)
        adapter = RecordingListAdapter(this, ::onRecordingTapped, ::onRecordingHeld)
        adapter.galleryMode = galleryMode
        layoutManager = GridLayoutManager(this, columnCount())
        binding.recordingsList.layoutManager = layoutManager
        binding.recordingsList.adapter = adapter
        binding.recordingsList.onDragRange = ::addRangeToSelection

        player = ExoPlayer.Builder(this).build().also {
            it.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(videoSize: VideoSize) {
                    if (videoSize.width <= 0 || videoSize.height <= 0) return
                    videoAspectRatio = videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height
                    if (showingGalleryPlayer) updatePlaybackLayout()
                }

                override fun onPlayerError(error: PlaybackException) {
                    resetPlayerPresentation()
                    binding.emptyText.setText(R.string.playback_failed)
                    binding.emptyText.visibility = View.VISIBLE
                }
            })
            binding.playerView.player = it
        }
        vehicleReview = VehicleReview(this, binding, player, ::showFeedback, ::updateActionAvailability)
        resetPlayerPresentation()

        binding.recordingsToolbar.setNavigationOnClickListener { navigateBack() }
        binding.galleryBackButton.setOnClickListener { navigateBack() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = navigateBack()
        })
        viewModeAction = binding.recordingsToolbar.menu.add(R.string.recording_list_view).apply {
            setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
            setOnMenuItemClickListener {
                galleryMode = !galleryMode
                settings.recordingGalleryMode = galleryMode
                val firstVisible = layoutManager.findFirstVisibleItemPosition()
                adapter.galleryMode = galleryMode
                layoutManager.spanCount = columnCount()
                if (firstVisible >= 0) layoutManager.scrollToPositionWithOffset(firstVisible, 0)
                updatePresentation()
                true
            }
        }
        selectAllAction = binding.recordingsToolbar.menu.add(R.string.recording_select_all).apply {
            setOnMenuItemClickListener {
                for (position in 0 until adapter.itemCount) {
                    adapter.recordingAt(position)?.let { checkedPaths.add(it.file.absolutePath) }
                }
                updateSelection()
                true
            }
        }
        binding.filterChipGroup.check(
            savedInstanceState?.getInt(KEY_FILTER) ?: when (settings.defaultMediaLibraryTab) {
                AppSettings.MediaLibraryTab.ALL -> R.id.filterAll
                AppSettings.MediaLibraryTab.INCIDENT -> R.id.filterIncident
                AppSettings.MediaLibraryTab.SAVED -> R.id.filterManual
                AppSettings.MediaLibraryTab.LOOP -> R.id.filterLoop
            },
        )
        binding.filterChipGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            clearSelectedRecording()
            checkedPaths.clear()
            adapter.check(checkedPaths)
            val filter = selectedFilter(checkedIds.firstOrNull())
            adapter.submit(recordings, filter)
            layoutManager.scrollToPosition(0)
            updateCount()
            updatePresentation()
        }
        binding.exportButton.setOnClickListener {
            exportRecordings(actionTargets())
        }
        binding.shareButton.setOnClickListener { shareRecordings(actionTargets()) }
        binding.deleteButton.setOnClickListener { confirmDelete(actionTargets()) }
        loadRecordings()
        val restoredSelection = savedInstanceState?.getStringArrayList(KEY_CHECKED).orEmpty().toSet()
        recordings.filter { it.file.absolutePath in restoredSelection }.forEach {
            checkedPaths.add(it.file.absolutePath)
        }
        updateSelection()
        if (checkedPaths.isEmpty()) {
            val playingPath = savedInstanceState?.getString(KEY_PLAYING)
            recordings.firstOrNull { it.file.absolutePath == playingPath }?.let {
                play(it, savedInstanceState?.getLong(KEY_POSITION) ?: 0L, autoPlay = false)
            }
        }
        lifecycleScope.launch {
            RecordingService.libraryWriteStatus.collect { updateActionAvailability() }
        }
    }

    private fun columnCount(): Int = if (galleryMode) {
        (resources.configuration.screenWidthDp / 156).coerceIn(2, 6)
    } else 1

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val firstVisible = layoutManager.findFirstVisibleItemPosition()
        layoutManager.spanCount = columnCount()
        if (firstVisible >= 0) layoutManager.scrollToPositionWithOffset(firstVisible, 0)
        updatePresentation()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_FILTER, binding.filterChipGroup.checkedChipId)
        outState.putStringArrayList(KEY_CHECKED, ArrayList(checkedPaths))
        outState.putString(KEY_PLAYING, selectedRecording?.file?.absolutePath)
        outState.putLong(KEY_POSITION, player.currentPosition)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        vehicleReview.resume()
        updatePresentation()
    }

    private fun navigateBack() {
        when {
            checkedPaths.isNotEmpty() && !operationInProgress -> {
                checkedPaths.clear()
                updateSelection()
            }
            selectedRecording != null && !operationInProgress -> {
                clearSelectedRecording()
                updatePresentation()
            }
            else -> finish()
        }
    }

    private fun onRecordingTapped(recording: SegmentStore.StoredRecording) {
        if (operationInProgress) return
        if (checkedPaths.isEmpty()) {
            play(recording)
        } else {
            val path = recording.file.absolutePath
            if (!checkedPaths.remove(path)) checkedPaths.add(path)
            updateSelection()
        }
    }

    private fun onRecordingHeld(recording: SegmentStore.StoredRecording): Boolean {
        if (operationInProgress) return false
        if (checkedPaths.add(recording.file.absolutePath)) {
            if (selectedRecording != null) clearSelectedRecording()
            updateSelection()
        }
        binding.recordingsList.beginDragSelection()
        return true
    }

    private fun addRangeToSelection(range: IntRange) {
        if (operationInProgress || checkedPaths.isEmpty()) return
        var changed = false
        for (position in range) {
            val recording = adapter.recordingAt(position) ?: continue
            if (checkedPaths.add(recording.file.absolutePath)) changed = true
        }
        if (changed) updateSelection()
    }

    private fun updateSelection() {
        adapter.check(checkedPaths)
        updatePresentation()
    }

    private fun actionTargets(): List<SegmentStore.StoredRecording> =
        if (checkedPaths.isEmpty()) listOfNotNull(selectedRecording)
        else recordings.filter { it.file.absolutePath in checkedPaths }

    private fun updatePresentation() {
        val selecting = checkedPaths.isNotEmpty()
        val playing = selectedRecording != null
        val browsing = splitView || !playing
        binding.libraryPane.visibility = if (browsing) View.VISIBLE else View.GONE
        binding.playerPane.visibility = if (splitView || playing) View.VISIBLE else View.GONE
        binding.paneDivider.visibility = if (splitView) View.VISIBLE else View.GONE
        binding.selectedHeader.visibility = if (playing) View.VISIBLE else View.GONE
        binding.recordingsList.rangeSelectionEnabled = selecting && !operationInProgress
        updatePlaybackLayout()
        binding.recordingActions.visibility =
            if (selecting || playing || operationInProgress) View.VISIBLE else View.GONE
        binding.filterChipGroup.isEnabled = !operationInProgress
        for (index in 0 until binding.filterChipGroup.childCount) {
            binding.filterChipGroup.getChildAt(index).isEnabled = !operationInProgress
        }
        updateActionAvailability()
        binding.recordingsToolbar.title = progressTitle ?: if (selecting) {
            getString(R.string.recording_selected_count, checkedPaths.size)
        } else {
            getString(R.string.recordings)
        }
        binding.galleryProgressText.text = progressTitle
        binding.galleryProgressText.visibility = if (progressTitle != null) View.VISIBLE else View.GONE
        binding.recordingsToolbar.setNavigationIcon(
            if (selecting) R.drawable.ic_close_selection else R.drawable.ic_arrow_back,
        )
        binding.recordingsToolbar.setNavigationContentDescription(
            if (selecting) R.string.recording_exit_selection else R.string.back,
        )
        viewModeAction.isVisible = browsing && !selecting && !operationInProgress
        viewModeAction.setTitle(
            if (galleryMode) R.string.recording_list_view else R.string.recording_gallery_view,
        )
        viewModeAction.setIcon(
            if (galleryMode) R.drawable.ic_recordings_list else R.drawable.ic_recordings_grid,
        )
        selectAllAction.isVisible = selecting && !operationInProgress &&
            checkedPaths.size < adapter.itemCount
        if (!playing) updateEmptyPlayerMessage()
    }

    private fun updateActionAvailability() {
        val actionsEnabled = (checkedPaths.isNotEmpty() || selectedRecording != null) &&
            !operationInProgress
        binding.shareButton.isEnabled = actionsEnabled
        binding.exportButton.isEnabled = actionsEnabled && !vehicleReview.isAnalyzing &&
            (checkedPaths.size <= 1 || !RecordingService.libraryWriteBlocked)
        binding.deleteButton.isEnabled = actionsEnabled && !vehicleReview.isAnalyzing &&
            !RecordingService.libraryWriteBlocked
        vehicleReview.updateAvailability(
            selectedRecording != null && actionsEnabled && !RecordingService.libraryWriteBlocked,
        )
    }

    private fun updatePlaybackLayout() {
        val galleryPlayer = showingGalleryPlayer
        val root = binding.root
        val width = root.width - root.paddingLeft - root.paddingRight
        val height = root.height - root.paddingTop - root.paddingBottom
        val landscape = galleryPlayer && width > height && width >= dp(560)

        binding.recordingsToolbar.visibility = if (galleryPlayer) View.GONE else View.VISIBLE
        binding.galleryBackButton.visibility = if (galleryPlayer) View.VISIBLE else View.GONE
        binding.galleryDetails.visibility = if (galleryPlayer) View.VISIBLE else View.GONE
        val headerParent = if (galleryPlayer) binding.galleryDetailsContent else binding.playerPane
        val header = binding.selectedHeader
        if (header.parent != headerParent) {
            (header.parent as ViewGroup).removeView(header)
            headerParent.addView(header, 0)
        }
        val actions = binding.recordingActions
        val actionParent = if (galleryPlayer) binding.galleryDetailsContent else root
        if (actions.parent != actionParent) {
            (actions.parent as ViewGroup).removeView(actions)
            if (galleryPlayer) actionParent.addView(actions, 1) else actionParent.addView(actions)
        }
        actions.orientation = if (landscape) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        actions.setPaneSize(
            ViewGroup.LayoutParams.MATCH_PARENT,
            if (landscape) ViewGroup.LayoutParams.WRAP_CONTENT else dp(64),
            0f,
        )
        listOfNotNull(
            binding.vehicleAnalysisButton.takeIf { selectedRecording != null },
            binding.shareButton,
            binding.exportButton,
            binding.deleteButton,
        )
            .forEachIndexed { index, button ->
                button.setPaneSize(
                    if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                    dp(48),
                    if (landscape) 0f else 1f,
                )
                val params = button.layoutParams as LinearLayout.LayoutParams
                val start = if (!landscape && index > 0) dp(8) else 0
                val top = if (landscape && index > 0) dp(8) else 0
                if (params.marginStart != start || params.topMargin != top) {
                    button.updateLayoutParams<LinearLayout.LayoutParams> {
                        marginStart = start
                        topMargin = top
                    }
                }
            }
        binding.galleryDetailsContent.gravity = if (landscape) Gravity.CENTER_VERTICAL else Gravity.TOP

        binding.playerBody.orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        binding.videoFrame.setPaneSize(
            width = if (landscape) 0 else ViewGroup.LayoutParams.MATCH_PARENT,
            height = when {
                landscape -> ViewGroup.LayoutParams.MATCH_PARENT
                galleryPlayer && width > 0 && height > 0 ->
                    (width / videoAspectRatio).roundToInt().coerceAtMost(height * 2 / 3)
                else -> 0
            },
            weight = if (landscape || !galleryPlayer || width <= 0 || height <= 0) 1f else 0f,
        )
        if (galleryPlayer) {
            binding.galleryDetails.setPaneSize(
                width = if (landscape) {
                    (width - height * videoAspectRatio).roundToInt()
                        .coerceIn(dp(152), width / 3)
                } else ViewGroup.LayoutParams.MATCH_PARENT,
                height = if (landscape) ViewGroup.LayoutParams.MATCH_PARENT else 0,
                weight = if (landscape) 0f else 1f,
            )
        }
    }

    private fun View.setPaneSize(width: Int, height: Int, weight: Float) {
        val params = layoutParams as LinearLayout.LayoutParams
        if (params.width == width && params.height == height && params.weight == weight) return
        updateLayoutParams<LinearLayout.LayoutParams> {
            this.width = width
            this.height = height
            this.weight = weight
        }
    }

    private fun dp(value: Int): Int = (resources.displayMetrics.density * value).roundToInt()

    private fun loadRecordings() {
        recordings = segmentStore.listRecordings()
        adapter.submit(recordings, selectedFilter(binding.filterChipGroup.checkedChipId))
        updateCount()
        updatePresentation()
        resolveMissingPlaceNames()
    }

    private fun updateEmptyPlayerMessage() {
        val message = when {
            recordings.isEmpty() -> R.string.no_private_recordings
            adapter.itemCount == 0 -> R.string.no_matching_recordings
            else -> R.string.select_recording
        }
        binding.libraryEmptyText.setText(message)
        binding.libraryEmptyText.visibility = if (adapter.itemCount == 0) View.VISIBLE else View.GONE
        binding.recordingsList.visibility = if (adapter.itemCount == 0) View.GONE else View.VISIBLE
        binding.emptyText.setText(message)
        binding.emptyText.visibility = if (adapter.itemCount > 0) View.VISIBLE else View.GONE
    }

    private fun selectedFilter(checkedChipId: Int?): RecordingListAdapter.Filter =
        when (checkedChipId) {
            R.id.filterIncident -> RecordingListAdapter.Filter.INCIDENT
            R.id.filterManual -> RecordingListAdapter.Filter.MANUAL
            R.id.filterLoop -> RecordingListAdapter.Filter.LOOP
            else -> RecordingListAdapter.Filter.ALL
        }

    private fun updateCount() {
        binding.recordingCountText.text = resources.getQuantityString(
            R.plurals.recording_count,
            adapter.itemCount,
            adapter.itemCount,
        )
    }

    private fun resolveMissingPlaceNames() {
        recordings.forEach { recording ->
            if (!recording.metadata?.placeName.isNullOrBlank()) return@forEach
            val point = recording.metadata?.eventLocation
                ?: recording.metadata?.startLocation
                ?: recording.metadata?.endLocation
                ?: return@forEach
            placeNameResolver.resolve(point.latitude, point.longitude) { placeName ->
                if (isDestroyed || placeName.isNullOrBlank()) return@resolve
                segmentStore.updatePlaceName(recording, placeName)
                adapter.updatePlaceName(recording, placeName)
                if (selectedRecording?.file == recording.file) {
                    updateSelectedHeader(recording, placeName)
                }
            }
        }
    }

    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun play(
        recording: SegmentStore.StoredRecording,
        positionMs: Long = 0L,
        autoPlay: Boolean = true,
    ) {
        selectedRecording = recording
        vehicleReview.select(recording.file)
        videoAspectRatio = VIDEO_ASPECT_RATIO
        adapter.highlight(recording)
        binding.playerView.visibility = View.VISIBLE
        binding.playerView.useController = true
        binding.emptyText.visibility = View.GONE
        updateSelectedHeader(recording)
        updatePresentation()
        val eventOffsetMs = recording.metadata?.eventTriggeredAtMs
            ?.minus(recording.startedAtMs)
            ?.coerceIn(0L, recording.durationMs)
        binding.playerView.setExtraAdGroupMarkers(
            eventOffsetMs?.let { longArrayOf(it) } ?: longArrayOf(),
            eventOffsetMs?.let { booleanArrayOf(false) } ?: booleanArrayOf(),
        )
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(recording.file)), positionMs)
        player.playWhenReady = autoPlay
        player.prepare()
    }

    private fun updateSelectedHeader(
        recording: SegmentStore.StoredRecording,
        resolvedPlaceName: String? = null,
    ) {
        binding.selectedTitleText.text = getString(
            R.string.selected_recording_title,
            dateFormatter.format(Date(recording.startedAtMs)),
            formatDuration(recording.durationMs),
        )
        val eventOffsetMs = recording.metadata?.eventTriggeredAtMs
            ?.minus(recording.startedAtMs)
            ?.coerceIn(0L, recording.durationMs)
        binding.selectedMetaText.text = if (eventOffsetMs == null) {
            getString(
                R.string.selected_recording_meta,
                categoryLabel(recording),
                resolvedPlaceName ?: locationLabel(recording),
            )
        } else {
            getString(
                R.string.selected_recording_event_meta,
                categoryLabel(recording),
                formatDuration(eventOffsetMs),
                resolvedPlaceName ?: locationLabel(recording),
            )
        }
    }

    private fun confirmDelete(targets: List<SegmentStore.StoredRecording>) {
        if (targets.isEmpty() || operationInProgress) return
        if (RecordingService.libraryWriteBlocked) {
            showFeedback(R.string.recording_stop_to_delete)
            return
        }
        val single = targets.singleOrNull()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(
                if (single != null) getString(R.string.delete_recording_title)
                else getString(R.string.recording_delete_batch_title, targets.size),
            )
            .setMessage(
                if (single != null) getString(R.string.delete_recording_message, single.displayName)
                else getString(R.string.recording_delete_batch_message),
            )
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.delete_recording) { _, _ -> deleteRecordings(targets) }
            .create()
        dialog.setOnShowListener {
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setTextColor(
                ContextCompat.getColor(this, R.color.roadlens_on_surface_variant),
            )
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).setTextColor(
                ContextCompat.getColor(this, R.color.roadlens_error),
            )
        }
        dialog.show()
    }

    private fun shareRecordings(targets: List<SegmentStore.StoredRecording>) {
        if (targets.isEmpty() || operationInProgress) return
        if (targets.any { !it.file.isFile }) {
            showFeedback(R.string.recording_share_unavailable)
            return
        }
        val uris = targets.map { recording ->
            FileProvider.getUriForFile(this, "$packageName.recordings", recording.file)
        }
        val shareIntent = Intent(
            if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE,
        ).apply {
            type = "video/mp4"
            if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first())
            else putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            clipData = ClipData.newUri(contentResolver, targets.first().displayName, uris.first())
                .apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, getString(R.string.share_recording_chooser)))
    }

    private fun exportRecordings(targets: List<SegmentStore.StoredRecording>) {
        if (targets.isEmpty() || operationInProgress) return
        val batch = targets.size > 1
        if (batch && RecordingService.libraryWriteBlocked) {
            showFeedback(R.string.recording_stop_to_batch_export)
            return
        }
        operationInProgress = true
        progressTitle = getString(R.string.recording_export_progress, 0, targets.size)
        updatePresentation()
        Thread {
            var exported = 0
            var exportedSensorFiles = 0
            val diagnostics = targets.map { SensorTelemetryRecorder.sidecarFor(it.file).takeIf(File::isFile) }
            val sensorFiles = diagnostics.count { it != null }
            for ((index, recording) in targets.withIndex()) {
                if (batch && RecordingService.libraryWriteBlocked) break
                val sensorFile = diagnostics[index]
                if (runCatching { exportToRoadLensAlbum(recording) }.getOrDefault(false)) {
                    exported++
                    if (sensorFile != null && runCatching {
                            exportSensorDiagnostics(sensorFile, recording.displayName)
                        }.getOrDefault(false)
                    ) exportedSensorFiles++
                }
                runOnUiThread {
                    if (isDestroyed) return@runOnUiThread
                    progressTitle = getString(R.string.recording_export_progress, index + 1, targets.size)
                    binding.recordingsToolbar.title = progressTitle
                    binding.galleryProgressText.text = progressTitle
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                operationInProgress = false
                progressTitle = null
                updatePresentation()
                showFeedback(
                    when {
                        batch && sensorFiles > 0 -> getString(
                            R.string.recording_export_batch_debug_result,
                            exported, targets.size, exportedSensorFiles, sensorFiles,
                        )
                        batch -> getString(R.string.recording_export_batch_result, exported, targets.size)
                        exported == 0 -> getString(R.string.recording_export_failed)
                        exportedSensorFiles > 0 -> getString(R.string.recording_exported_with_diagnostics)
                        sensorFiles > 0 -> getString(R.string.recording_exported_diagnostics_failed)
                        else -> getString(R.string.recording_exported)
                    },
                )
            }
        }.start()
    }

    private fun exportSensorDiagnostics(sensorFile: File, videoDisplayName: String): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportSensorDiagnosticsThroughMediaStore(sensorFile, videoDisplayName)
        } else {
            exportSensorDiagnosticsLegacy(sensorFile, videoDisplayName)
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportSensorDiagnosticsThroughMediaStore(
        sensorFile: File,
        videoDisplayName: String,
    ): Boolean {
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(
                MediaStore.Downloads.DISPLAY_NAME,
                "${videoDisplayName.substringBeforeLast('.')}_sensors.csv",
            )
            put(MediaStore.Downloads.MIME_TYPE, "text/csv")
            put(
                MediaStore.Downloads.RELATIVE_PATH,
                "${Environment.DIRECTORY_DOWNLOADS}/$DIAGNOSTICS_DIRECTORY_NAME",
            )
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val destination = contentResolver.insert(collection, values) ?: return false
        val copied = runCatching {
            contentResolver.openOutputStream(destination, "w")?.use { output ->
                sensorFile.inputStream().use { input -> input.copyTo(output) }
            } != null
        }.getOrDefault(false)
        if (!copied) {
            contentResolver.delete(destination, null, null)
            return false
        }
        values.clear()
        values.put(MediaStore.Downloads.IS_PENDING, 0)
        return contentResolver.update(destination, values, null, null) > 0
    }

    @Suppress("DEPRECATION")
    private fun exportSensorDiagnosticsLegacy(
        sensorFile: File,
        videoDisplayName: String,
    ): Boolean {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            DIAGNOSTICS_DIRECTORY_NAME,
        )
        if (!directory.exists() && !directory.mkdirs()) return false
        val displayName = "${videoDisplayName.substringBeforeLast('.')}_sensors.csv"
        val destination = uniqueFile(directory, displayName)
        val copied = runCatching {
            sensorFile.copyTo(destination, overwrite = false)
            true
        }.getOrDefault(false)
        if (copied) {
            MediaScannerConnection.scanFile(
                this,
                arrayOf(destination.absolutePath),
                arrayOf("text/csv"),
                null,
            )
        }
        return copied
    }

    private fun exportToRoadLensAlbum(recording: SegmentStore.StoredRecording): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportThroughMediaStore(recording)
        } else {
            exportToLegacyMovies(recording)
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun exportThroughMediaStore(recording: SegmentStore.StoredRecording): Boolean {
        val collection = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, recording.displayName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                "${Environment.DIRECTORY_MOVIES}/$EXPORT_ALBUM_NAME",
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val destination = contentResolver.insert(collection, values) ?: return false
        val copied = runCatching {
            contentResolver.openOutputStream(destination, "w")?.use { output ->
                recording.file.inputStream().use { input -> input.copyTo(output) }
            } != null
        }.getOrDefault(false)
        if (!copied) {
            contentResolver.delete(destination, null, null)
            return false
        }
        values.clear()
        values.put(MediaStore.Video.Media.IS_PENDING, 0)
        return contentResolver.update(destination, values, null, null) > 0
    }

    @Suppress("DEPRECATION")
    private fun exportToLegacyMovies(recording: SegmentStore.StoredRecording): Boolean {
        val directory = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
            EXPORT_ALBUM_NAME,
        )
        if (!directory.exists() && !directory.mkdirs()) return false
        val destination = uniqueFile(directory, recording.displayName)
        val copied = runCatching {
            recording.file.copyTo(destination, overwrite = false)
            true
        }.getOrDefault(false)
        if (copied) {
            MediaScannerConnection.scanFile(
                this,
                arrayOf(destination.absolutePath),
                arrayOf("video/mp4"),
                null,
            )
        }
        return copied
    }

    private fun uniqueFile(directory: File, displayName: String): File {
        val direct = File(directory, displayName)
        if (!direct.exists()) return direct
        val stem = displayName.substringBeforeLast('.', displayName)
        val extension = displayName.substringAfterLast('.', "mp4")
        var suffix = 2
        while (true) {
            val candidate = File(directory, "${stem}_$suffix.$extension")
            if (!candidate.exists()) return candidate
            suffix += 1
        }
    }

    private fun deleteRecordings(targets: List<SegmentStore.StoredRecording>) {
        if (operationInProgress) return
        if (RecordingService.libraryWriteBlocked) {
            showFeedback(R.string.recording_stop_to_delete)
            return
        }
        // Release the playback source before removing files from the library.
        clearSelectedRecording()
        operationInProgress = true
        updatePresentation()
        Thread {
            val deleted = mutableSetOf<String>()
            for (recording in targets) {
                if (RecordingService.libraryWriteBlocked) break
                if (runCatching { segmentStore.deleteRecording(recording) }.getOrDefault(false)) {
                    deleted.add(recording.file.absolutePath)
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                operationInProgress = false
                checkedPaths.removeAll(deleted)
                if (deleted.isNotEmpty()) loadRecordings()
                updateSelection()
                showFeedback(
                    when {
                        targets.size > 1 -> getString(
                            R.string.recording_delete_batch_result, deleted.size, targets.size,
                        )
                        deleted.isNotEmpty() -> getString(R.string.recording_deleted)
                        else -> getString(R.string.recording_delete_failed)
                    },
                )
            }
        }.start()
    }

    private fun clearSelectedRecording() {
        selectedRecording = null
        adapter.highlight(null)
        resetPlayerPresentation()
    }

    @androidx.annotation.OptIn(markerClass = [UnstableApi::class])
    private fun resetPlayerPresentation() {
        vehicleReview.select(null)
        player.stop()
        player.clearMediaItems()
        binding.playerView.hideController()
        binding.playerView.useController = false
        binding.playerView.setExtraAdGroupMarkers(longArrayOf(), booleanArrayOf())
        binding.playerView.visibility = View.INVISIBLE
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
        return getString(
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

    private fun showFeedback(messageRes: Int) = showFeedback(getString(messageRes))

    private fun showFeedback(message: CharSequence) {
        feedbackDismissRunnable?.let(binding.recordingsRoot::removeCallbacks)
        activeFeedback?.dismiss()

        val useMotionFallback = shouldUseFeedbackMotionFallback()
        val snackbar = Snackbar.make(
            binding.recordingsRoot,
            message,
            if (useMotionFallback) Snackbar.LENGTH_INDEFINITE else FEEDBACK_DURATION_MS,
        )
        if (binding.recordingActions.visibility == View.VISIBLE &&
            !(showingGalleryPlayer && binding.playerBody.orientation == LinearLayout.HORIZONTAL)
        ) {
            snackbar.anchorView = binding.recordingActions
        }
        snackbar.animationMode = BaseTransientBottomBar.ANIMATION_MODE_SLIDE
        snackbar.setAction(R.string.close_message) {}
        if (useMotionFallback) {
            snackbar.view.alpha = 0f
            snackbar.view.findViewById<View>(com.google.android.material.R.id.snackbar_action)
                .setOnClickListener { hideFeedbackWithMotion(snackbar) }
        } else {
            snackbar.view.findViewById<View>(com.google.android.material.R.id.snackbar_action)
                .setOnClickListener { snackbar.dismiss() }
        }
        activeFeedback = snackbar
        snackbar.show()

        if (useMotionFallback) {
            snackbar.view.post {
                if (activeFeedback !== snackbar || !snackbar.view.isAttachedToWindow) return@post
                snackbar.view.translationY = snackbar.view.height.toFloat()
                snackbar.view.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(FEEDBACK_ENTER_DURATION_MS)
                    .setInterpolator(PathInterpolator(0.22f, 1f, 0.36f, 1f))
                    .start()
                feedbackDismissRunnable = Runnable { hideFeedbackWithMotion(snackbar) }.also {
                    binding.recordingsRoot.postDelayed(it, FEEDBACK_DURATION_MS.toLong())
                }
            }
        }
    }

    private fun hideFeedbackWithMotion(snackbar: Snackbar) {
        if (activeFeedback !== snackbar) return
        feedbackDismissRunnable?.let(binding.recordingsRoot::removeCallbacks)
        feedbackDismissRunnable = null
        snackbar.view.animate().cancel()
        snackbar.view.animate()
            .alpha(0f)
            .translationY(snackbar.view.height.toFloat())
            .setDuration(FEEDBACK_EXIT_DURATION_MS)
            .setInterpolator(PathInterpolator(0.4f, 0f, 1f, 1f))
            .withEndAction {
                if (activeFeedback === snackbar) activeFeedback = null
                snackbar.dismiss()
            }
            .start()
    }

    private fun shouldUseFeedbackMotionFallback(): Boolean {
        if (!ValueAnimator.areAnimatorsEnabled()) {
            return false
        }
        val accessibilityManager = getSystemService(AccessibilityManager::class.java)
            ?: return false
        val materialSuppressesMotion = accessibilityManager
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_SPOKEN)
            .isNotEmpty()
        return materialSuppressesMotion && !accessibilityManager.isTouchExplorationEnabled
    }

    private fun locationLabel(recording: SegmentStore.StoredRecording): String {
        recording.metadata?.placeName?.let { return it }
        val point = recording.metadata?.eventLocation
            ?: recording.metadata?.startLocation
            ?: recording.metadata?.endLocation
        return if (point == null) {
            getString(R.string.recording_location_unknown)
        } else {
            getString(
                R.string.recording_location_coordinates,
                point.latitude,
                point.longitude,
            )
        }
    }

    private fun formatDuration(durationMs: Long): String {
        val totalSeconds = TimeUnit.MILLISECONDS.toSeconds(durationMs)
        return String.format(Locale.US, "%02d:%02d", totalSeconds / 60, totalSeconds % 60)
    }

    override fun onStop() {
        vehicleReview.pause()
        player.pause()
        super.onStop()
    }

    override fun onDestroy() {
        feedbackDismissRunnable?.let(binding.recordingsRoot::removeCallbacks)
        activeFeedback?.dismiss()
        activeFeedback = null
        vehicleReview.close()
        binding.playerView.player = null
        player.release()
        adapter.close()
        placeNameResolver.close()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) hideSystemBars()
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
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            updatePlaybackLayout()
            insets
        }
        ViewCompat.requestApplyInsets(binding.root)
    }

    companion object {
        private const val KEY_FILTER = "filter"
        private const val KEY_CHECKED = "checked"
        private const val KEY_PLAYING = "playing"
        private const val KEY_POSITION = "position"
        private const val EXPORT_ALBUM_NAME = "RoadLens Exports"
        private const val DIAGNOSTICS_DIRECTORY_NAME = "RoadLens Diagnostics"
        private const val FEEDBACK_DURATION_MS = 2_500
        private const val FEEDBACK_ENTER_DURATION_MS = 220L
        private const val FEEDBACK_EXIT_DURATION_MS = 170L
        private const val VIDEO_ASPECT_RATIO = 16f / 9f
    }
}
