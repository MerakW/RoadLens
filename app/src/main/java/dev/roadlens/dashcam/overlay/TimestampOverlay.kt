package dev.roadlens.dashcam.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import androidx.camera.core.CameraEffect
import androidx.camera.effects.OverlayEffect
import dev.roadlens.dashcam.R
import dev.roadlens.dashcam.motion.LongitudinalMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.abs

/**
 * Burns the local device time directly into CameraX frames.
 *
 * Because the effect targets both PREVIEW and VIDEO_CAPTURE, the timestamp shown
 * in the preview is the same timestamp encoded into the recorded output.
 */
class TimestampOverlay(
    private val context: Context,
    private val previewAspectRatio: () -> Float,
    private val telemetryText: () -> String,
    private val motionReading: () -> LongitudinalMotion.Reading?,
    private val onError: (Throwable) -> Unit,
) : AutoCloseable {

    private val thread = HandlerThread("RoadLensTimestampOverlay").apply { start() }
    private val handler = Handler(thread.looper)

    private val formatter = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val platePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(145, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val brandingTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(210, 255, 255, 255)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val brandingPlatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(100, 0, 0, 0)
        style = Paint.Style.FILL
    }

    private val motionPlatePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xD1000000.toInt()
    }
    private val motionRailPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val motionTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        textAlign = Paint.Align.CENTER
    }

    private var firstFrameLogged = false

    val effect: OverlayEffect = OverlayEffect(
        CameraEffect.PREVIEW or CameraEffect.VIDEO_CAPTURE,
        0,
        handler,
        { throwable ->
            Log.e(TAG, "OverlayEffect failed", throwable)
            onError(throwable)
        }
    ).apply {
        setOnDrawListener { frame ->
            val canvas = frame.overlayCanvas
            val cropRect = frame.cropRect

            // CameraX may feed the effect a 4:3 buffer even when VideoCapture
            // encodes 16:9 and PreviewView crops wider still. Keep the overlay
            // inside the centered area visible in both outputs.
            val visibleAspectRatio = previewAspectRatio()
                .coerceIn(VIDEO_ASPECT_RATIO, MAX_PREVIEW_ASPECT_RATIO)
            val visibleHeight = minOf(
                cropRect.height().toFloat(),
                cropRect.width().toFloat() / visibleAspectRatio
            )
            val visibleTop = cropRect.centerY() - (visibleHeight / 2f)
            val visibleBottom = visibleTop + visibleHeight

            if (!firstFrameLogged) {
                firstFrameLogged = true
                Log.i(
                    TAG,
                    "First overlay frame: size=${frame.size}, crop=$cropRect, " +
                        "rotation=${frame.rotationDegrees}, mirrored=${frame.isMirroring}, " +
                        "visibleAspectRatio=$visibleAspectRatio, " +
                        "visibleY=$visibleTop..$visibleBottom"
                )
            }

            // OverlayEffect reuses its overlay surface. Clear the previous draw.
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

            val timeText = formatter.format(Date())
            val telemetryLines = telemetryText()
                .lineSequence()
                .filter(String::isNotBlank)
                .take(MAX_TELEMETRY_LINES)
                .toList()
                .ifEmpty { listOf(context.getString(R.string.gps_standby)) }
            val textSize = max(28f, visibleHeight * 0.036f)
            textPaint.textSize = textSize

            val horizontalMargin = cropRect.width() * 0.032f
            val baseline = visibleBottom - (visibleHeight * 0.045f)
            val padding = textSize * 0.34f

            val timeMetrics = textPaint.fontMetrics
            val timeWidth = textPaint.measureText(timeText)

            val gpsTextSize = textSize * 0.72f
            textPaint.textSize = gpsTextSize
            val gpsMetrics = textPaint.fontMetrics
            val telemetryWidth = telemetryLines.maxOf(textPaint::measureText)
            val telemetryLineHeight = gpsTextSize * 1.18f
            val lastTelemetryBaseline = baseline + timeMetrics.top - (textSize * 0.22f)
            val firstTelemetryBaseline = lastTelemetryBaseline -
                telemetryLineHeight * (telemetryLines.size - 1)
            val telemetryBlockWidth = max(timeWidth, telemetryWidth) + (padding * 2f)
            val telemetryX = if (frame.isMirroring) {
                cropRect.right - horizontalMargin - telemetryBlockWidth + padding
            } else {
                cropRect.left + horizontalMargin + padding
            }

            canvas.drawRoundRect(
                telemetryX - padding,
                firstTelemetryBaseline + gpsMetrics.top - padding,
                telemetryX + max(timeWidth, telemetryWidth) + padding,
                baseline + timeMetrics.bottom + padding,
                padding * 0.45f,
                padding * 0.45f,
                platePaint
            )
            telemetryLines.forEachIndexed { index, line ->
                canvas.drawText(
                    line,
                    telemetryX,
                    firstTelemetryBaseline + telemetryLineHeight * index,
                    textPaint,
                )
            }
            textPaint.textSize = textSize
            canvas.drawText(timeText, telemetryX, baseline, textPaint)

            brandingTextPaint.textSize = textSize * 0.58f
            val brandingWidth = brandingTextPaint.measureText(BRANDING_TEXT)
            val brandingMetrics = brandingTextPaint.fontMetrics
            val brandingPaddingX = brandingTextPaint.textSize * 0.62f
            val brandingPaddingY = brandingTextPaint.textSize * 0.38f
            val brandingX = if (frame.isMirroring) {
                cropRect.left + horizontalMargin + brandingPaddingX
            } else {
                cropRect.right - horizontalMargin - brandingWidth - brandingPaddingX
            }
            canvas.drawRoundRect(
                brandingX - brandingPaddingX,
                baseline + brandingMetrics.top - brandingPaddingY,
                brandingX + brandingWidth + brandingPaddingX,
                baseline + brandingMetrics.bottom + brandingPaddingY,
                brandingPaddingY,
                brandingPaddingY,
                brandingPlatePaint,
            )
            canvas.drawText(BRANDING_TEXT, brandingX, baseline, brandingTextPaint)

            motionReading()?.let { motion ->
                drawMotion(
                    canvas = canvas,
                    reading = motion,
                    edge = if (frame.isMirroring) {
                        cropRect.left + horizontalMargin
                    } else {
                        cropRect.right - horizontalMargin
                    },
                    alignLeft = frame.isMirroring,
                    bottom = baseline + brandingMetrics.top - brandingPaddingY - padding,
                    textSize = textSize * 0.52f,
                    railHeight = visibleHeight * 0.13f,
                )
            }
            true
        }
    }

    private fun drawMotion(
        canvas: Canvas,
        reading: LongitudinalMotion.Reading,
        edge: Float,
        alignLeft: Boolean,
        bottom: Float,
        textSize: Float,
        railHeight: Float,
    ) {
        motionTextPaint.textSize = textSize
        val pad = textSize * 0.52f
        val width = motionTextPaint.measureText("+0.00 g") + pad * 2
        val left = if (alignLeft) edge else edge - width
        val centerX = left + width / 2
        val railTop = bottom - pad * 2 - textSize * 2.6f - railHeight
        val centerY = railTop + railHeight / 2
        val railHalfWidth = textSize * 0.20f
        val tint = when (reading.state) {
            LongitudinalMotion.State.ACCEL -> 0xFF73DCED
            LongitudinalMotion.State.DECEL -> 0xFFFFC46E
            LongitudinalMotion.State.COAST -> 0xFFD0D5D9
        }.toInt()

        canvas.drawRoundRect(
            left, railTop - pad, left + width, bottom, pad * 0.7f, pad * 0.7f, motionPlatePaint,
        )
        motionRailPaint.color = 0xFF777E84.toInt()
        canvas.drawRoundRect(
            centerX - railHalfWidth, railTop, centerX + railHalfWidth, railTop + railHeight,
            railHalfWidth, railHalfWidth, motionRailPaint,
        )
        if (reading.state != LongitudinalMotion.State.COAST) {
            motionRailPaint.color = tint
            val magnitude = (abs(reading.signedG) / 0.45f).coerceAtMost(1f) * railHeight / 2f
            val fillTop = if (reading.state == LongitudinalMotion.State.ACCEL) {
                centerY - magnitude
            } else centerY
            val fillBottom = if (reading.state == LongitudinalMotion.State.DECEL) {
                centerY + magnitude
            } else centerY
            canvas.drawRoundRect(
                centerX - railHalfWidth, fillTop, centerX + railHalfWidth, fillBottom,
                railHalfWidth, railHalfWidth, motionRailPaint,
            )
        }
        motionRailPaint.color = Color.WHITE
        canvas.drawRect(
            centerX - railHalfWidth * 2f, centerY - railHalfWidth / 4f,
            centerX + railHalfWidth * 2f, centerY + railHalfWidth / 4f, motionRailPaint,
        )
        motionTextPaint.color = tint
        val label = context.getString(when (reading.state) {
            LongitudinalMotion.State.ACCEL -> R.string.motion_state_accelerating
            LongitudinalMotion.State.DECEL -> R.string.motion_state_decelerating
            LongitudinalMotion.State.COAST -> R.string.motion_state_steady
        })
        canvas.drawText(label, centerX, bottom - pad - textSize * 1.25f, motionTextPaint)
        val value = if (reading.signedG == 0f) "0.00 g" else
            String.format(Locale.US, "%+.2f g", reading.signedG)
        motionTextPaint.color = Color.WHITE
        canvas.drawText(value, centerX, bottom - pad, motionTextPaint)
    }

    override fun close() {
        effect.close()
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "TimestampOverlay"
        private const val VIDEO_ASPECT_RATIO = 16f / 9f
        private const val MAX_PREVIEW_ASPECT_RATIO = 2.5f
        private const val MAX_TELEMETRY_LINES = 4
        private const val BRANDING_TEXT = "© RoadLens"
    }
}
