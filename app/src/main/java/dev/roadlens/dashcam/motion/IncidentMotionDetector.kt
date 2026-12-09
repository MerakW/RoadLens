package dev.roadlens.dashcam.motion

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import dev.roadlens.dashcam.settings.AppSettings
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Conservative, opt-in motion heuristic for protecting nearby footage.
 *
 * This is deliberately not presented as crash detection. It reacts to a sharp
 * linear-acceleration spike, sustained strong acceleration, or strong combined
 * translation/rotation, then applies a short cooldown so one physical impact is
 * not reported repeatedly by adjacent sensor samples.
 */
class IncidentMotionDetector(
    context: Context,
    private val onIncident: (Reading) -> Unit,
    private val onSample: (Reading) -> Unit = {},
) : SensorEventListener {

    data class Reading(
        val wallTimeMs: Long,
        val elapsedRealtimeNanos: Long,
        val accelerationMetersPerSecondSquared: Float,
        val deviceX: Float,
        val deviceY: Float,
        val deviceZ: Float,
        val rotationRadiansPerSecond: Float,
        val rotationX: Float,
        val rotationY: Float,
        val rotationZ: Float,
        val longitudinalMetersPerSecondSquared: Float?,
        val lateralMetersPerSecondSquared: Float?,
        val verticalMetersPerSecondSquared: Float?,
        val verticalDominantBump: Boolean,
        val impactCandidate: Boolean,
        val sustainedCandidate: Boolean,
        val combinedCandidate: Boolean,
        val thresholdTriggered: Boolean,
    )

    private data class Thresholds(
        val impactAcceleration: Float,
        val verticalOnlyImpactAcceleration: Float,
        val sustainedLongitudinalAcceleration: Float,
        val sustainedDurationMs: Long,
        val combinedHorizontalAcceleration: Float,
        val combinedRotation: Float,
    )

    private data class VehicleAxes(
        val longitudinal: Float,
        val lateral: Float,
        val vertical: Float,
    )

    private data class PendingImpact(
        val reading: Reading,
        var sawUpwardBump: Boolean = false,
        var sawDownwardBump: Boolean = false,
    )

    private val sensorManager = context.applicationContext
        .getSystemService(SensorManager::class.java)
    private val linearAccelerationSensor =
        sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
    private val accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyroscope = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)

    private var running = false
    private var evaluateIncidents = true
    private var usesRawAccelerometer = false
    private var thresholds = thresholdsFor(AppSettings.IncidentSensitivity.BALANCED)
    private var armedAtMs = Long.MAX_VALUE
    private var lastIncidentAtMs = Long.MIN_VALUE
    private var sustainedStartedAtMs = 0L
    private var pendingImpact: PendingImpact? = null
    private var lastUpwardBumpNanos: Long? = null
    private var lastDownwardBumpNanos: Long? = null
    private var latestRotation = 0f
    private var latestRotationX = 0f
    private var latestRotationY = 0f
    private var latestRotationZ = 0f
    private var latestRotationAtMs = 0L
    private val gravity = FloatArray(3)
    private var gravityReady = false

    val isAvailable: Boolean
        get() = linearAccelerationSensor != null || accelerometer != null

    fun start(
        sensitivity: AppSettings.IncidentSensitivity,
        evaluateIncidents: Boolean = true,
    ): Boolean {
        stop()
        thresholds = thresholdsFor(sensitivity)
        this.evaluateIncidents = evaluateIncidents

        val acceleration = linearAccelerationSensor ?: accelerometer ?: return false
        usesRawAccelerometer = acceleration.type == Sensor.TYPE_ACCELEROMETER
        gravity.fill(0f)
        gravityReady = false
        sustainedStartedAtMs = 0L
        latestRotation = 0f
        latestRotationX = 0f
        latestRotationY = 0f
        latestRotationZ = 0f
        latestRotationAtMs = 0L
        armedAtMs = SystemClock.elapsedRealtime() + ARMING_DELAY_MS

        val accelerationRegistered = sensorManager.registerListener(
            this,
            acceleration,
            SensorManager.SENSOR_DELAY_GAME,
        )
        if (!accelerationRegistered) return false

        gyroscope?.let {
            sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
        }
        if (!usesRawAccelerometer) {
            gravitySensor?.let {
                sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
        running = true
        return true
    }

    fun stop() {
        if (running) sensorManager.unregisterListener(this)
        running = false
        sustainedStartedAtMs = 0L
        pendingImpact = null
        lastUpwardBumpNanos = null
        lastDownwardBumpNanos = null
        latestRotation = 0f
        latestRotationX = 0f
        latestRotationY = 0f
        latestRotationZ = 0f
        latestRotationAtMs = 0L
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return

        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            latestRotationX = event.values[0]
            latestRotationY = event.values[1]
            latestRotationZ = event.values[2]
            latestRotation = magnitude(
                latestRotationX,
                latestRotationY,
                latestRotationZ,
            )
            latestRotationAtMs = SystemClock.elapsedRealtime()
            return
        }

        if (event.sensor.type == Sensor.TYPE_GRAVITY) {
            for (axis in 0..2) gravity[axis] = event.values[axis]
            gravityReady = magnitude(gravity[0], gravity[1], gravity[2]) > MIN_GRAVITY_MAGNITUDE
            return
        }

        if (event.sensor.type != Sensor.TYPE_LINEAR_ACCELERATION &&
            event.sensor.type != Sensor.TYPE_ACCELEROMETER
        ) return

        val acceleration = if (usesRawAccelerometer) {
            for (axis in 0..2) {
                gravity[axis] = GRAVITY_FILTER_ALPHA * gravity[axis] +
                    (1f - GRAVITY_FILTER_ALPHA) * event.values[axis]
            }
            magnitude(
                event.values[0] - gravity[0],
                event.values[1] - gravity[1],
                event.values[2] - gravity[2],
            )
        } else {
            magnitude(event.values[0], event.values[1], event.values[2])
        }
        if (usesRawAccelerometer) {
            gravityReady = magnitude(gravity[0], gravity[1], gravity[2]) > MIN_GRAVITY_MAGNITUDE
        }
        val linearX = if (usesRawAccelerometer) event.values[0] - gravity[0] else event.values[0]
        val linearY = if (usesRawAccelerometer) event.values[1] - gravity[1] else event.values[1]
        val linearZ = if (usesRawAccelerometer) event.values[2] - gravity[2] else event.values[2]
        val vehicleAxes = resolveVehicleAxes(linearX, linearY, linearZ)

        val horizontalMagnitude = vehicleAxes?.let {
            magnitude(it.longitudinal, it.lateral, 0f)
        } ?: acceleration
        val verticalMagnitude = abs(vehicleAxes?.vertical ?: 0f)
        val verticalDominantBump = vehicleAxes != null &&
            verticalMagnitude >= BUMP_MIN_VERTICAL_ACCELERATION &&
            verticalMagnitude > horizontalMagnitude * BUMP_VERTICAL_DOMINANCE_RATIO
        val impact = acceleration >= thresholds.impactAcceleration &&
            (!verticalDominantBump ||
                acceleration >= thresholds.verticalOnlyImpactAcceleration)
        val now = SystemClock.elapsedRealtime()
        val detectionSuppressed = !evaluateIncidents || now < armedAtMs ||
            lastIncidentAtMs != Long.MIN_VALUE &&
            now - lastIncidentAtMs < INCIDENT_DEBOUNCE_MS
        if (!detectionSuppressed) {
            val longitudinalMagnitude = abs(vehicleAxes?.longitudinal ?: 0f)
            if (longitudinalMagnitude >= thresholds.sustainedLongitudinalAcceleration) {
                if (sustainedStartedAtMs == 0L) sustainedStartedAtMs = now
            } else {
                sustainedStartedAtMs = 0L
            }
        }
        val sustained = !detectionSuppressed && sustainedStartedAtMs != 0L &&
            now - sustainedStartedAtMs >= thresholds.sustainedDurationMs
        val combined = horizontalMagnitude >= thresholds.combinedHorizontalAcceleration &&
            now - latestRotationAtMs <= ROTATION_READING_MAX_AGE_MS &&
            latestRotation >= thresholds.combinedRotation
        val reading = Reading(
            wallTimeMs = System.currentTimeMillis(),
            elapsedRealtimeNanos = event.timestamp,
            accelerationMetersPerSecondSquared = acceleration,
            deviceX = linearX,
            deviceY = linearY,
            deviceZ = linearZ,
            rotationRadiansPerSecond = latestRotation,
            rotationX = latestRotationX,
            rotationY = latestRotationY,
            rotationZ = latestRotationZ,
            longitudinalMetersPerSecondSquared = vehicleAxes?.longitudinal,
            lateralMetersPerSecondSquared = vehicleAxes?.lateral,
            verticalMetersPerSecondSquared = vehicleAxes?.vertical,
            verticalDominantBump = verticalDominantBump,
            impactCandidate = impact,
            sustainedCandidate = sustained,
            combinedCandidate = combined,
            thresholdTriggered = false,
        )
        val confirmed = if (detectionSuppressed) null else confirmIncident(reading)
        if (confirmed == null) {
            onSample(reading)
            return
        }

        lastIncidentAtMs = now
        sustainedStartedAtMs = 0L
        pendingImpact = null
        onSample(reading.copy(thresholdTriggered = true))
        onIncident(confirmed.copy(thresholdTriggered = true))
    }

    private fun confirmIncident(reading: Reading): Reading? {
        val vertical = reading.verticalMetersPerSecondSquared
        val upward = (vertical ?: 0f) > 0f
        val previousSame = if (upward) lastUpwardBumpNanos else lastDownwardBumpNanos
        val previousOpposite = if (upward) lastDownwardBumpNanos else lastUpwardBumpNanos
        if (reading.verticalDominantBump && vertical != null) {
            if (upward) lastUpwardBumpNanos = reading.elapsedRealtimeNanos
            else lastDownwardBumpNanos = reading.elapsedRealtimeNanos
        }
        val immediateImpact = reading.impactCandidate &&
            (reading.accelerationMetersPerSecondSquared >= thresholds.verticalOnlyImpactAcceleration ||
                vertical == null)
        if (immediateImpact || reading.sustainedCandidate || reading.combinedCandidate) return reading

        val pending = pendingImpact
        if (pending != null) {
            val elapsedNanos = reading.elapsedRealtimeNanos - pending.reading.elapsedRealtimeNanos
            // A speed bump can register as a horizontal spike before its vertical rebound arrives.
            if (elapsedNanos <= IMPACT_CONFIRMATION_WINDOW_NANOS && reading.verticalDominantBump) {
                if (vertical != null && vertical > 0f) pending.sawUpwardBump = true
                if (vertical != null && vertical < 0f) pending.sawDownwardBump = true
            }
            if (elapsedNanos < IMPACT_CONFIRMATION_WINDOW_NANOS) return null
            pendingImpact = null
            if (!pending.sawUpwardBump || !pending.sawDownwardBump) return pending.reading
        }

        if (reading.impactCandidate) {
            val longitudinal = reading.longitudinalMetersPerSecondSquared
            val lateral = reading.lateralMetersPerSecondSquared
            // A near-vertical impact can be the third pulse of a bump already in progress.
            val completesBump = vertical != null && longitudinal != null && lateral != null &&
                abs(vertical) >= BUMP_MIN_VERTICAL_ACCELERATION &&
                abs(vertical) >= magnitude(longitudinal, lateral, 0f) &&
                previousSame != null && previousOpposite != null &&
                previousSame < previousOpposite &&
                reading.elapsedRealtimeNanos - previousSame <= IMPACT_LOOKBACK_NANOS
            pendingImpact = PendingImpact(reading, completesBump, completesBump)
        }
        return null
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun thresholdsFor(
        sensitivity: AppSettings.IncidentSensitivity,
    ): Thresholds = when (sensitivity) {
        AppSettings.IncidentSensitivity.HIGH -> Thresholds(
            impactAcceleration = 9.0f,
            verticalOnlyImpactAcceleration = 20.0f,
            sustainedLongitudinalAcceleration = 3.0f,
            sustainedDurationMs = 300L,
            combinedHorizontalAcceleration = 5.0f,
            combinedRotation = 2.5f,
        )

        AppSettings.IncidentSensitivity.BALANCED -> Thresholds(
            impactAcceleration = 14.0f,
            verticalOnlyImpactAcceleration = 28.0f,
            sustainedLongitudinalAcceleration = 3.8f,
            sustainedDurationMs = 350L,
            combinedHorizontalAcceleration = 7.0f,
            combinedRotation = 3.5f,
        )

        AppSettings.IncidentSensitivity.LOW -> Thresholds(
            impactAcceleration = 21.0f,
            verticalOnlyImpactAcceleration = 36.0f,
            sustainedLongitudinalAcceleration = 5.0f,
            sustainedDurationMs = 450L,
            combinedHorizontalAcceleration = 11.0f,
            combinedRotation = 5.0f,
        )
    }

    /**
     * A dash-mounted phone looks through its back surface, so the horizontal
     * projection of device -Z is the vehicle's longitudinal axis. Gravity gives
     * us a mount-independent vertical axis; the remaining component is lateral.
     */
    private fun resolveVehicleAxes(x: Float, y: Float, z: Float): VehicleAxes? {
        if (!gravityReady) return null
        val gravityMagnitude = magnitude(gravity[0], gravity[1], gravity[2])
        if (gravityMagnitude <= MIN_GRAVITY_MAGNITUDE) return null
        val verticalX = gravity[0] / gravityMagnitude
        val verticalY = gravity[1] / gravityMagnitude
        val verticalZ = gravity[2] / gravityMagnitude

        val cameraForwardX = 0f
        val cameraForwardY = 0f
        val cameraForwardZ = -1f
        val verticalProjection = cameraForwardX * verticalX +
            cameraForwardY * verticalY + cameraForwardZ * verticalZ
        var forwardX = cameraForwardX - verticalProjection * verticalX
        var forwardY = cameraForwardY - verticalProjection * verticalY
        var forwardZ = cameraForwardZ - verticalProjection * verticalZ
        val forwardMagnitude = magnitude(forwardX, forwardY, forwardZ)
        if (forwardMagnitude < MIN_FORWARD_PROJECTION) return null
        forwardX /= forwardMagnitude
        forwardY /= forwardMagnitude
        forwardZ /= forwardMagnitude

        val lateralX = verticalY * forwardZ - verticalZ * forwardY
        val lateralY = verticalZ * forwardX - verticalX * forwardZ
        val lateralZ = verticalX * forwardY - verticalY * forwardX
        return VehicleAxes(
            longitudinal = x * forwardX + y * forwardY + z * forwardZ,
            lateral = x * lateralX + y * lateralY + z * lateralZ,
            vertical = x * verticalX + y * verticalY + z * verticalZ,
        )
    }

    private fun magnitude(x: Float, y: Float, z: Float): Float =
        sqrt(x * x + y * y + z * z)

    companion object {
        private const val ARMING_DELAY_MS = 3_000L
        // A short cooldown collapses one multi-axis impact into one event while still
        // allowing a second collision in the same drive to be captured independently.
        private const val INCIDENT_DEBOUNCE_MS = 10_000L
        private const val IMPACT_LOOKBACK_NANOS = 100_000_000L
        private const val IMPACT_CONFIRMATION_WINDOW_NANOS = 160_000_000L
        private const val ROTATION_READING_MAX_AGE_MS = 250L
        private const val GRAVITY_FILTER_ALPHA = 0.8f
        private const val MIN_GRAVITY_MAGNITUDE = 4f
        private const val MIN_FORWARD_PROJECTION = 0.25f
        private const val BUMP_MIN_VERTICAL_ACCELERATION = 5f
        private const val BUMP_VERTICAL_DOMINANCE_RATIO = 1.35f
    }
}
