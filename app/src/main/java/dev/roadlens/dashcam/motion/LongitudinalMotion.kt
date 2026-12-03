package dev.roadlens.dashcam.motion

import kotlin.math.abs

class LongitudinalMotion {
    enum class State { COAST, ACCEL, DECEL }

    data class Reading(val state: State, val signedG: Float)

    private data class Sample(val timestampNanos: Long, val reading: Reading)

    @Volatile
    private var latest: Sample? = null
    private var filteredG = 0f
    private var state = State.COAST
    private var candidate = State.COAST
    private var candidateSinceNanos = 0L
    private var warmupSinceNanos = 0L
    private var lastTimestampNanos = 0L

    fun update(timestampNanos: Long, longitudinal: Float?, vertical: Float?, bump: Boolean) {
        if (longitudinal == null || !longitudinal.isFinite() || vertical == null ||
            !vertical.isFinite()
        ) {
            reset()
            return
        }
        if (lastTimestampNanos != 0L && timestampNanos <= lastTimestampNanos) return
        val deltaNanos = timestampNanos - lastTimestampNanos
        if (lastTimestampNanos == 0L || deltaNanos > STALE_NANOS) {
            reset()
            warmupSinceNanos = timestampNanos
        } else {
            val deltaSeconds = deltaNanos / 1_000_000_000f
            val smoothing = deltaSeconds / (FILTER_SECONDS + deltaSeconds)
            // Suppress a short chassis or mount jolt before it can flip the display.
            val verticalShock = abs(vertical) >= 3.5f && abs(vertical) > abs(longitudinal) * 1.3f
            val input = if (bump || verticalShock) 0f
                else (longitudinal / STANDARD_GRAVITY).coerceIn(-0.8f, 0.8f)
            filteredG += smoothing * (input - filteredG)
        }
        lastTimestampNanos = timestampNanos
        if (timestampNanos - warmupSinceNanos < WARMUP_NANOS) return

        val next = when {
            filteredG >= ENTER_G -> State.ACCEL
            filteredG <= -ENTER_G -> State.DECEL
            state == State.ACCEL && filteredG >= EXIT_G -> State.ACCEL
            state == State.DECEL && filteredG <= -EXIT_G -> State.DECEL
            else -> State.COAST
        }
        if (next != candidate) {
            candidate = next
            candidateSinceNanos = timestampNanos
        }
        if (next == State.COAST || timestampNanos - candidateSinceNanos >= CONFIRM_NANOS) {
            state = next
        } else if (state != next) {
            state = State.COAST
        }
        val signedG = if (abs(filteredG) < EXIT_G) 0f else filteredG
        latest = Sample(timestampNanos, Reading(state, signedG))
    }

    fun readingAt(nowNanos: Long): Reading? =
        latest?.takeIf { nowNanos - it.timestampNanos in 0..STALE_NANOS }?.reading

    fun reset() {
        latest = null
        filteredG = 0f
        state = State.COAST
        candidate = State.COAST
        candidateSinceNanos = 0L
        warmupSinceNanos = 0L
        lastTimestampNanos = 0L
    }

    private companion object {
        const val STANDARD_GRAVITY = 9.80665f
        const val FILTER_SECONDS = 0.25f
        const val ENTER_G = 0.065f
        const val EXIT_G = 0.035f
        const val CONFIRM_NANOS = 120_000_000L
        const val WARMUP_NANOS = 300_000_000L
        const val STALE_NANOS = 600_000_000L
    }
}
