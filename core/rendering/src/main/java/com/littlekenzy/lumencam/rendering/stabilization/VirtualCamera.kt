package com.littlekenzy.lumencam.rendering.stabilization

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * The steady camera the video should look like it was filmed with. Free of Android classes, so
 * unit tests can shake it.
 *
 * Per axis it is a critically damped spring towards the real orientation. Position and velocity
 * are both continuous, so the picture never jumps, whatever the stiffness does. The spring is
 *  - very soft while the phone is held: tremor and steps hardly move it,
 *  - stiffer while the user pans on purpose, and braked if it runs on after the pan has ended,
 *  - stiffest when the room for corrections runs out.
 *
 * Panning speed and error are measured in units of that room. It shrinks with zoom, so the same
 * numbers work at 1x and at 8x.
 */
internal class VirtualCamera {
    val actual = Quat.identity()
    val virtual = Quat.identity()

    /** Current roll of the real against the virtual camera (rad). */
    var rollError = 0.0
        private set

    private val bias = DoubleArray(3)
    private var stillSec = 0.0
    private val prevRate = DoubleArray(3)
    private val slow1 = DoubleArray(3)
    private val slow2 = DoubleArray(3)
    private val velocity = DoubleArray(3)
    private val usage = DoubleArray(3)
    private val room = DoubleArray(3)

    fun reset() {
        Quat.setIdentity(actual)
        Quat.setIdentity(virtual)
        rollError = 0.0
        stillSec = 0.0
        for (a in arrayOf(bias, prevRate, slow1, slow2, velocity, usage)) a.fill(0.0)
    }

    /**
     * Advances by [dt] seconds with the measured rates (rad/s) and returns the rotation from the
     * virtual to the real camera as `[pitch, yaw, roll]` (rad).
     */
    fun step(
        rx: Double,
        ry: Double,
        rz: Double,
        dt: Double,
        maxPitchRad: Double = 0.076,
        maxYawRad: Double = 0.076,
    ): DoubleArray {
        val rate = doubleArrayOf(rx, ry, rz)
        trackBias(rate, dt)
        room[0] = maxPitchRad
        room[1] = maxYawRad
        room[2] = StabilizedView.MAX_ROLL_RAD
        // Slow gyros deliver every 20 ms, too coarse for the stiffest spring.
        val n = ceil(dt / MAX_STEP_SEC - 1e-6).toInt().coerceAtLeast(1)
        val h = dt / n
        var error = DoubleArray(3)
        val from = prevRate.copyOf()
        for (k in 1..n) {
            // Middle of the interval between two samples: no half-sample lag.
            val f = (k - 0.5) / n
            val now = DoubleArray(3) { from[it] + (rate[it] - from[it]) * f }
            Quat.rotate(actual, now, h)
            error = follow(now, h)
        }
        rate.copyInto(prevRate)
        rollError = error[2]
        return error
    }

    private fun follow(rate: DoubleArray, h: Double): DoubleArray {
        val e = Quat.relative(virtual, actual)
        val slowGain = 1.0 - exp(-h / PAN_TAU_SEC)
        val release = 1.0 - exp(-h / RELEASE_TAU_SEC)
        var worst = 0.0
        for (i in 0..2) {
            // Shaking averages out over time, panning does not.
            slow1[i] += (rate[i] - slow1[i]) * slowGain
            slow2[i] += (slow1[i] - slow2[i]) * slowGain
            val used = abs(e[i]) / room[i]
            worst = maxOf(worst, used)
            // Released slowly, or the stiffness would pump with every step while walking.
            usage[i] = if (used > usage[i]) used else usage[i] + (used - usage[i]) * release

            val pan = smoothstep(PAN_START, PAN_FULL, abs(slow2[i]) / room[i])
            var w = HOLD + (PAN - HOLD) * pan
            w += (LIMIT - w).coerceAtLeast(0.0) * smoothstep(LIMIT_START, LIMIT_FULL, usage[i])
            // Past the target and still moving away: the pan is over. Coming back would look wrong.
            val brake = if (e[i] * velocity[i] >= 0.0) 0.0 else BRAKE *
                smoothstep(0.0, BRAKE_ERROR, used) * smoothstep(BRAKE_START, 3 * BRAKE_START, abs(velocity[i]) / room[i])
            velocity[i] += (w * w * e[i] - (2.0 * w + brake) * velocity[i]) * h
        }
        Quat.rotate(virtual, velocity, h)
        // A violent swing: the shown correction is long at its limit, so catching up is invisible.
        if (worst > MAX_LAG) Quat.mix(virtual, actual, 1.0 - MAX_LAG / worst).copyInto(virtual)
        return Quat.relative(virtual, actual)
    }

    /** Learns the zero offset of the gyro, but only while the phone lies still or on a tripod. */
    private fun trackBias(rate: DoubleArray, dt: Double) {
        val still = (0..2).all { abs(rate[it] - bias[it]) < STILL_RATE }
        stillSec = if (still) stillSec + dt else 0.0
        for (i in 0..2) {
            if (stillSec > 1.0) bias[i] = (bias[i] + (rate[i] - bias[i]) * (1.0 - exp(-dt / 2.0))).coerceIn(-MAX_BIAS, MAX_BIAS)
            rate[i] -= bias[i]
        }
    }

    private fun smoothstep(from: Double, to: Double, x: Double): Double {
        val t = ((x - from) / (to - from)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    // Tuned on simulated hand-holding, walking and pans at 1x, 3x and 6x, then checked on motion
    // that was not used for tuning. Stiffness in rad/s, pan speed in rooms per second.
    private companion object {
        const val HOLD = 0.35
        const val PAN = 6.5
        const val LIMIT = 12.8
        const val PAN_START = 3.9
        const val PAN_FULL = 8.0
        const val PAN_TAU_SEC = 0.26
        const val LIMIT_START = 0.78
        const val LIMIT_FULL = 1.52
        const val BRAKE = 23.0
        const val BRAKE_ERROR = 0.38
        const val BRAKE_START = 1.9
        const val RELEASE_TAU_SEC = 1.6
        const val MAX_LAG = 3.0
        const val MAX_STEP_SEC = 0.006
        const val STILL_RATE = 0.012
        const val MAX_BIAS = 0.03
    }
}

/** Unit quaternions as `[w, x, y, z]`. */
internal object Quat {
    fun identity() = doubleArrayOf(1.0, 0.0, 0.0, 0.0)

    fun setIdentity(q: DoubleArray) {
        q.fill(0.0)
        q[0] = 1.0
    }

    /** Turns [q] about its own axes at [rate] (rad/s) for [h] seconds. */
    fun rotate(q: DoubleArray, rate: DoubleArray, h: Double) {
        val speed = sqrt(rate[0] * rate[0] + rate[1] * rate[1] + rate[2] * rate[2])
        if (speed * h < 1e-12) return
        val s = sin(0.5 * speed * h) / speed
        val w = cos(0.5 * speed * h)
        val x = rate[0] * s
        val y = rate[1] * s
        val z = rate[2] * s
        val (a, b, c, d) = q
        q[0] = a * w - b * x - c * y - d * z
        q[1] = a * x + b * w + c * z - d * y
        q[2] = a * y - b * z + c * w + d * x
        q[3] = a * z + b * y - c * x + d * w
        normalize(q)
    }

    /** Point at [t] on the way from [a] to the nearby [b]; beyond 1 continues past it. */
    fun mix(a: DoubleArray, b: DoubleArray, t: Double): DoubleArray {
        val sign = if (a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3] < 0.0) -1.0 else 1.0
        return DoubleArray(4) { a[it] + (sign * b[it] - a[it]) * t }.also(::normalize)
    }

    /** Rotation vector (rad) that turns [from] into [to]. */
    fun relative(from: DoubleArray, to: DoubleArray): DoubleArray {
        val (a, b, c, d) = from
        val (e, f, g, h) = to
        var w = a * e + b * f + c * g + d * h
        var x = a * f - b * e - c * h + d * g
        var y = a * g + b * h - c * e - d * f
        var z = a * h - b * g + c * f - d * e
        if (w < 0.0) {
            w = -w; x = -x; y = -y; z = -z
        }
        val len = sqrt(x * x + y * y + z * z)
        if (len < 1e-12) return DoubleArray(3)
        val s = 2.0 * atan2(len, w) / len
        return doubleArrayOf(x * s, y * s, z * s)
    }

    private fun normalize(q: DoubleArray) {
        val inv = 1.0 / sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        for (i in 0..3) q[i] *= inv
    }
}
