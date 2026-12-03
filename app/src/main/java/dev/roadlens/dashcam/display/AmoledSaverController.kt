package dev.roadlens.dashcam.display

import android.app.Activity
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.TextView
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.settings.AppSettings
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * AMOLED burn-in mitigation for Stage 1.
 *
 * Strategy:
 * - Keep the Activity awake so CameraX is not interrupted by the display
 *   timeout while recording.
 * - After a short preview window, cover the camera UI with black.
 * - Reduce display brightness to a near-minimum value.
 * - Keep only a small moving REC/time HUD and the recent-protection action.
 * - Tap the black screen to reveal the preview temporarily.
 */
class AmoledSaverController(
    private val activity: Activity,
    private val blackOverlay: View,
    private val movingStatusView: View,
    private val movingActionView: View,
    private val recordingPulseView: View,
    private val clockText: TextView,
    private val batteryIcon: ImageView,
    private val batteryText: TextView,
    private val eventText: TextView,
    private val settings: AppSettings,
    private val revealDurationMs: Long = 15_000L,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val clockFormatter = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var recording = false
    private var saverActive = false
    private var pulseBright = true
    private var pulseShifted = false
    private var originalBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var shiftIndex = (System.currentTimeMillis() % SHIFT_PATTERNS_DP.size).toInt()

    private val enterSaverRunnable = Runnable { enterSaver() }
    private val clearEventRunnable = Runnable {
        eventText.text = null
        eventText.visibility = View.GONE
    }
    private val clockRunnable = object : Runnable {
        override fun run() {
            if (!saverActive) return
            updateClock()
            handler.postDelayed(this, CLOCK_UPDATE_MS)
        }
    }
    private val pulseRunnable = object : Runnable {
        override fun run() {
            if (!saverActive) return
            pulseBright = !pulseBright
            if (pulseBright) {
                pulseShifted = !pulseShifted
                recordingPulseView.alpha = 1f
                recordingPulseView.translationX = if (pulseShifted) PULSE_SHIFT_X_PX else 0f
                recordingPulseView.translationY = if (pulseShifted) PULSE_SHIFT_Y_PX else 0f
            } else {
                recordingPulseView.alpha = 0f
            }
            handler.postDelayed(this, PULSE_INTERVAL_MS)
        }
    }
    private val periodicShiftRunnable = object : Runnable {
        override fun run() {
            if (!saverActive) return
            shiftSaverContent()
            handler.postDelayed(this, CONTENT_SHIFT_INTERVAL_MS)
        }
    }

    init {
        blackOverlay.setOnClickListener {
            if (recording) revealTemporarily()
        }
    }

    fun onRecordingStarted() {
        if (recording) return
        recording = true

        originalBrightness = activity.window.attributes.screenBrightness
        activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        blackOverlay.visibility = View.GONE
        saverActive = false
        scheduleSaver(settings.saverDelayMs)
    }

    fun onRecordingStopped() {
        recording = false
        handler.removeCallbacks(enterSaverRunnable)
        handler.removeCallbacks(clockRunnable)
        handler.removeCallbacks(clearEventRunnable)
        clearEventRunnable.run()
        stopSaverMotion()

        blackOverlay.visibility = View.GONE
        saverActive = false
        restoreBrightness()

        activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    fun revealTemporarily() {
        if (!recording) return

        blackOverlay.visibility = View.GONE
        saverActive = false
        handler.removeCallbacks(clockRunnable)
        stopSaverMotion()
        restoreBrightness()
        scheduleSaver(revealDurationMs)
    }

    fun showIncidentDetected() {
        showEventStatus(R.string.saver_incident_detected, INCIDENT_DETECTED_DISPLAY_MS)
    }

    fun showIncidentResult(success: Boolean) {
        showEventStatus(
            if (success) R.string.saver_incident_saved else R.string.saver_incident_failed,
            INCIDENT_RESULT_DISPLAY_MS,
        )
    }

    fun updateBattery(levelPercent: Int?, charging: Boolean) {
        batteryIcon.setImageResource(
            if (charging) R.drawable.ic_battery_charging else R.drawable.ic_battery,
        )
        batteryText.text = levelPercent?.let {
            activity.getString(R.string.battery_percent, it)
        } ?: activity.getString(R.string.battery_unknown)
        batteryIcon.contentDescription = if (levelPercent == null) {
            activity.getString(R.string.battery_status)
        } else if (charging) {
            activity.getString(R.string.battery_percent_charging, levelPercent)
        } else {
            activity.getString(R.string.battery_percent, levelPercent)
        }
    }

    private fun showEventStatus(textRes: Int, durationMs: Long) {
        eventText.setText(textRes)
        eventText.visibility = View.VISIBLE
        handler.removeCallbacks(clearEventRunnable)
        handler.postDelayed(clearEventRunnable, durationMs)
    }

    private fun scheduleSaver(delayMs: Long) {
        handler.removeCallbacks(enterSaverRunnable)
        handler.postDelayed(enterSaverRunnable, delayMs)
    }

    private fun enterSaver() {
        if (!recording) return

        saverActive = true
        shiftSaverContent()
        updateClock()
        blackOverlay.bringToFront()
        blackOverlay.visibility = View.VISIBLE
        handler.removeCallbacks(clockRunnable)
        handler.postDelayed(clockRunnable, CLOCK_UPDATE_MS)
        startSaverMotion()

        val params = activity.window.attributes
        params.screenBrightness = settings.saverBrightness
        activity.window.attributes = params
    }

    private fun restoreBrightness() {
        val params = activity.window.attributes
        params.screenBrightness = originalBrightness
        activity.window.attributes = params
    }

    private fun startSaverMotion() {
        stopSaverMotion()
        pulseBright = true
        pulseShifted = false
        recordingPulseView.alpha = 1f
        updateClock()
        handler.postDelayed(pulseRunnable, PULSE_INTERVAL_MS)
        handler.postDelayed(periodicShiftRunnable, CONTENT_SHIFT_INTERVAL_MS)
    }

    private fun stopSaverMotion() {
        handler.removeCallbacks(pulseRunnable)
        handler.removeCallbacks(periodicShiftRunnable)
        pulseBright = true
        pulseShifted = false
        recordingPulseView.alpha = 1f
        recordingPulseView.translationX = 0f
        recordingPulseView.translationY = 0f
    }

    private fun updateClock() {
        clockText.text = activity.getString(
            R.string.saver_recording_time,
            clockFormatter.format(Date()),
        )
    }

    private fun shiftSaverContent() {
        shiftIndex = (shiftIndex + 1) % SHIFT_PATTERNS_DP.size
        val (horizontalDp, verticalDp) = SHIFT_PATTERNS_DP[shiftIndex]
        val density = activity.resources.displayMetrics.density

        movingStatusView.translationX = horizontalDp * density
        movingStatusView.translationY = verticalDp * density
        movingActionView.translationX = verticalDp * density
        movingActionView.translationY = -horizontalDp * density
    }

    companion object {
        private const val CLOCK_UPDATE_MS = 1_000L
        private const val PULSE_INTERVAL_MS = 750L
        private const val CONTENT_SHIFT_INTERVAL_MS = 30_000L
        private const val INCIDENT_DETECTED_DISPLAY_MS = 10_000L
        private const val INCIDENT_RESULT_DISPLAY_MS = 5_000L
        private const val PULSE_SHIFT_X_PX = 2f
        private const val PULSE_SHIFT_Y_PX = 1f

        private val SHIFT_PATTERNS_DP = arrayOf(
            0f to 0f,
            24f to 8f,
            8f to 28f,
            32f to 20f,
        )
    }
}
