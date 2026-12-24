package com.littlekenzy.lumencam.rendering.encoder

import android.os.SystemClock

/**
 * Maps camera `SENSOR_TIMESTAMP`s onto [System.nanoTime].
 *
 * Depending on the HAL a sensor timestamp counts either from boot *including* deep sleep
 * (`TIMESTAMP_SOURCE_REALTIME`) or excluding it (`UNKNOWN`, monotonic). The offset is resolved once
 * and then held, so scheduling jitter of the GL thread never reaches the encoded timestamps.
 */
class FrameClock(
    private val monotonicNs: () -> Long = System::nanoTime,
    private val boottimeNs: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private var offsetNs = 0L
    private var resolved = false

    /** Exposure start of a frame on the [System.nanoTime] clock. */
    fun toMonotonic(sensorTimestampNs: Long): Long {
        val now = monotonicNs()
        if (sensorTimestampNs <= 0L) return now - TYPICAL_LATENCY_NS
        if (!resolved || now - (sensorTimestampNs + offsetNs) !in PLAUSIBLE_AGE_NS) {
            val bootOffset = now - boottimeNs()
            offsetNs = listOf(0L, bootOffset)
                .filter { now - (sensorTimestampNs + it) in PLAUSIBLE_AGE_NS }
                .minByOrNull { kotlin.math.abs(now - (sensorTimestampNs + it)) }
                // Vendor clock unrelated to either: anchor on arrival, then follow the sensor.
                ?: (now - TYPICAL_LATENCY_NS - sensorTimestampNs)
            resolved = true
        }
        return sensorTimestampNs + offsetNs
    }

    private companion object {
        const val TYPICAL_LATENCY_NS = 40_000_000L
        val PLAUSIBLE_AGE_NS = -20_000_000L..2_000_000_000L
    }
}

/**
 * Turns the exposure time of each camera frame into its presentation time.
 *
 * Every frame keeps the spacing at which it was really exposed: motion between two frames then
 * always matches the time they are shown apart, which is what the eye reads as smooth. Nothing is
 * snapped to a grid (a sensor running at 59.9 or 60.1 fps would periodically repeat or drop a
 * frame) and nothing is synthesised (a cross-fade of two frames shows up as a double image).
 *
 * Frames are only dropped when the sensor runs clearly faster than [maxFps], e.g. a 60 fps stream
 * while recording 30 fps, or time-lapse.
 *
 * @param speed 1 = normal, < 1 = slow motion, > 1 = time-lapse.
 */
class FramePacer(maxFps: Int, private val speed: Float = 1f) {
    private val minGapNs: Long
    private var lastPtsNs = -1L

    init {
        require(maxFps > 0) { "maxFps must be positive" }
        require(speed > 0f) { "speed must be positive" }
        val interval = 1_000_000_000L / maxFps
        // 0.7 sits between a jittery on-time frame (>= 0.85) and a 2x over-rate frame (0.5).
        minGapNs = if (speed > 1f) interval else (interval * 0.7).toLong()
    }

    /** Presentation time for a frame exposed at [elapsedNs], or null to skip it. */
    fun ptsFor(elapsedNs: Long): Long? {
        if (elapsedNs < 0L) return null
        val pts = (elapsedNs / speed.toDouble()).toLong()
        if (lastPtsNs >= 0L && pts - lastPtsNs < minGapNs) return null
        lastPtsNs = pts
        return pts
    }
}
