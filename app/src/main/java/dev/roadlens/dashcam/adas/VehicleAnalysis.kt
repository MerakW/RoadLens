package dev.roadlens.dashcam.adas

internal enum class VehicleLabel { CAR, MOTORCYCLE, BUS, TRUCK }

internal data class TrackedVehicle(
    val id: Int,
    val label: VehicleLabel,
    val score: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)

internal data class VehicleFrame(val positionMs: Long, val vehicles: List<TrackedVehicle>)

internal data class VehicleAnalysis(
    val frames: List<VehicleFrame>,
    val sampleIntervalMs: Long = 250L,
)

internal data class VehicleDetection(
    val label: VehicleLabel,
    val score: Float,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
)
