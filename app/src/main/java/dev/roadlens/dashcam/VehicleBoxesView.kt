package dev.roadlens.dashcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import dev.roadlens.dashcam.adas.TrackedVehicle
import dev.roadlens.dashcam.adas.VehicleLabel

internal class VehicleBoxesView(context: Context, attrs: AttributeSet) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val videoBounds = RectF()
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xff98efdd.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
    }
    private val labelBackground = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xee142926.toInt()
    }
    private val labelText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xffe9fff9.toInt()
        textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, resources.displayMetrics)
    }
    private var vehicles: List<TrackedVehicle> = emptyList()
    private var aspectRatio = 0f

    fun show(vehicles: List<TrackedVehicle>, aspectRatio: Float) {
        if (this.vehicles === vehicles && this.aspectRatio == aspectRatio) return
        this.vehicles = vehicles
        this.aspectRatio = aspectRatio
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (vehicles.isEmpty() || aspectRatio <= 0f || width <= 0 || height <= 0) return
        val videoWidth = minOf(width.toFloat(), height * aspectRatio)
        val videoHeight = videoWidth / aspectRatio
        val left = (width - videoWidth) / 2
        val top = (height - videoHeight) / 2
        videoBounds.set(left, top, left + videoWidth, top + videoHeight)
        canvas.save()
        canvas.clipRect(videoBounds)
        for (vehicle in vehicles) {
            val boxLeft = left + vehicle.left * videoWidth
            val boxTop = top + vehicle.top * videoHeight
            val boxRight = left + vehicle.right * videoWidth
            val boxBottom = top + vehicle.bottom * videoHeight
            canvas.drawRoundRect(boxLeft, boxTop, boxRight, boxBottom, 3 * density, 3 * density, line)

            val label = context.getString(R.string.vehicle_track_label, vehicleLabel(vehicle.label), vehicle.id)
            val padding = 4 * density
            val labelHeight = labelText.descent() - labelText.ascent() + 2 * padding
            val labelWidth = labelText.measureText(label) + 2 * padding
            val labelLeft = boxLeft.coerceAtMost(videoBounds.right - labelWidth).coerceAtLeast(left)
            val labelTop = (boxTop - labelHeight).coerceAtLeast(top)
            canvas.drawRoundRect(
                labelLeft, labelTop, labelLeft + labelWidth, labelTop + labelHeight,
                3 * density, 3 * density, labelBackground,
            )
            canvas.drawText(label, labelLeft + padding, labelTop + padding - labelText.ascent(), labelText)
        }
        canvas.restore()
    }

    private fun vehicleLabel(label: VehicleLabel): String = context.getString(
        when (label) {
            VehicleLabel.CAR -> R.string.vehicle_car
            VehicleLabel.MOTORCYCLE -> R.string.vehicle_motorcycle
            VehicleLabel.BUS -> R.string.vehicle_bus
            VehicleLabel.TRUCK -> R.string.vehicle_truck
        },
    )
}
