package dev.roadlens.dashcam

import android.util.Log
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import dev.roadlens.dashcam.adas.OfflineVehicleAnalyzer
import dev.roadlens.dashcam.adas.VehicleAnalysis
import dev.roadlens.dashcam.adas.VehicleFrame
import dev.roadlens.dashcam.databinding.ActivityRecordingsBinding
import dev.roadlens.dashcam.service.RecordingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import java.io.File
import kotlin.math.abs

@OptIn(markerClass = [UnstableApi::class])
internal class VehicleReview(
    private val activity: AppCompatActivity,
    private val binding: ActivityRecordingsBinding,
    private val player: Player,
    private val showMessage: (Int) -> Unit,
    private val onJobChanged: () -> Unit,
) : Player.Listener {
    private var file: File? = null
    private var analysis: VehicleAnalysis? = null
    private var job: Job? = null
    private var boxesShown = false
    private var available = false
    private var foreground = false
    private val updateBoxes = Runnable { render() }
    val isAnalyzing: Boolean get() = job != null

    init {
        player.addListener(this)
        binding.vehicleAnalysisButton.setOnClickListener {
            when {
                isAnalyzing -> cancel()
                analysis != null -> {
                    boxesShown = !boxesShown
                    updateButton()
                    render()
                }
                available && !RecordingService.libraryWriteBlocked -> file?.let(::start)
            }
        }
    }

    fun select(file: File?) {
        if (this.file == file) return
        this.file = file
        analysis = null
        boxesShown = false
        cancel()
        render()
    }

    fun updateAvailability(available: Boolean) {
        this.available = available
        if (!available) cancel() else updateButton()
    }

    fun resume() {
        foreground = true
        if (!isAnalyzing) restorePlayback()
        render()
    }

    fun pause() {
        foreground = false
        cancel()
        render()
    }

    fun close() {
        pause()
        job = null
        player.removeListener(this)
    }

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(
                Player.EVENT_VIDEO_SIZE_CHANGED,
                Player.EVENT_POSITION_DISCONTINUITY,
                Player.EVENT_IS_PLAYING_CHANGED,
                Player.EVENT_PLAYBACK_STATE_CHANGED,
            )
        ) render()
    }

    private fun start(recording: File) {
        job = activity.lifecycleScope.launch(start = CoroutineStart.LAZY) {
            val activeJob = coroutineContext.job
            try {
                player.pause()
                player.stop()
                binding.playerView.hideController()
                binding.playerView.useController = false
                updateProgress(0)
                binding.vehicleAnalysisProgress.isVisible = true
                onJobChanged()
                val result = OfflineVehicleAnalyzer(activity.applicationContext).analyze(recording) { percent ->
                    if (percent % 5 == 0 || percent == 100) {
                        activity.runOnUiThread {
                            if (job === activeJob && activeJob.isActive) updateProgress(percent)
                        }
                    }
                }
                if (file == recording) {
                    if (result.frames.any { it.vehicles.isNotEmpty() }) {
                        analysis = result
                        boxesShown = true
                    } else {
                        showMessage(R.string.vehicle_analysis_empty)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Log.w(TAG, "Offline vehicle analysis failed", failure)
                showMessage(R.string.vehicle_analysis_failed)
            } catch (failure: LinkageError) {
                Log.w(TAG, "Offline detector could not load", failure)
                showMessage(R.string.vehicle_analysis_failed)
            } finally {
                if (job === activeJob) {
                    job = null
                    binding.vehicleAnalysisProgress.isVisible = false
                    if (file == recording) restorePlayback()
                    onJobChanged()
                    render()
                }
            }
        }
        job?.start()
    }

    private fun cancel() {
        job?.cancel()
        updateButton()
    }

    private fun restorePlayback() {
        if (!foreground || file == null || player.currentMediaItem == null) return
        binding.playerView.useController = true
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    private fun updateProgress(percent: Int) {
        binding.vehicleAnalysisProgress.text = activity.getString(R.string.vehicle_analysis_progress, percent)
    }

    private fun updateButton() {
        binding.vehicleAnalysisButton.isVisible = file != null
        binding.vehicleAnalysisButton.isEnabled = available && job?.isCancelled != true
        binding.vehicleAnalysisButton.setText(
            when {
                isAnalyzing -> R.string.vehicle_analysis_stop
                boxesShown -> R.string.vehicle_boxes_hide
                analysis != null -> R.string.vehicle_boxes_show
                else -> R.string.vehicle_analysis
            },
        )
    }

    private fun render() {
        binding.vehicleBoxes.removeCallbacks(updateBoxes)
        val videoSize = player.videoSize
        val sizeReady = videoSize.width > 0 && videoSize.height > 0
        if (!foreground || !boxesShown || !sizeReady ||
            player.playbackState != Player.STATE_READY && player.playbackState != Player.STATE_ENDED
        ) {
            binding.vehicleBoxes.show(emptyList(), 0f)
            return
        }
        val frame = nearestFrame(player.currentPosition)
        binding.vehicleBoxes.show(
            frame?.vehicles.orEmpty(),
            videoSize.width * videoSize.pixelWidthHeightRatio / videoSize.height,
        )
        if (player.isPlaying) binding.vehicleBoxes.postDelayed(updateBoxes, BOX_REFRESH_MS)
    }

    private fun nearestFrame(positionMs: Long): VehicleFrame? {
        val result = analysis ?: return null
        val frames = result.frames
        val found = frames.binarySearchBy(positionMs) { it.positionMs }
        if (found >= 0) return frames[found]
        val next = -found - 1
        val before = frames.getOrNull(next - 1)
        val after = frames.getOrNull(next)
        return listOfNotNull(before, after).minByOrNull { abs(it.positionMs - positionMs) }
            ?.takeIf { abs(it.positionMs - positionMs) <= result.sampleIntervalMs }
    }

    private companion object {
        const val TAG = "VehicleReview"
        const val BOX_REFRESH_MS = 80L
    }
}
