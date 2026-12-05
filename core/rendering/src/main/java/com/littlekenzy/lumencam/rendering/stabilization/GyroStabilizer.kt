package com.littlekenzy.lumencam.rendering.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Gimbal-grade 3D quaternion Electronic Image Stabilisation (EIS) with rolling-shutter correction.
 *
 * Design principle: **smooth the virtual camera path, never the correction.**
 *
 *  - The correction applied to each frame is `actual ⊖ virtual` at full gain (1.0) and full
 *    bandwidth, so hand tremor (8–15 Hz), walking bob and micro-buzz are cancelled completely.
 *    The only motion left in the video is the virtual camera path itself.
 *  - The virtual path is a 3rd-order cascaded quaternion SLERP low-pass (≈2.2 s lock), adaptive to
 *    real pans (signed-velocity detector) and to crop-margin usage (continuous, jerk-free follow
 *    instead of a hard snap when the border is reached).
 *  - Exact timing per frame: `SENSOR_TIMESTAMP + exposure/2` for the first sensor row and
 *    `+ SENSOR_ROLLING_SHUTTER_SKEW` for the last row, both read live from capture results.
 *  - Rolling-shutter correction: two corrections per frame (first & last row) are blended per row
 *    on the GPU, removing the "jelly wobble" a single global correction leaves behind.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var thread: HandlerThread? = null

    val isAvailable: Boolean get() = gyro != null

    /** Action-grade crop margin (~10.9% border per side). */
    val cropMargin = 1.28f

    @Volatile var focalOverWidth = 0.85f
    @Volatile var focalOverHeight = 0.85f
    @Volatile var sensorPhysicalAspect = 4f / 3f

    /** Smoothed live exposure time (ns) of the stream, from capture results. */
    @Volatile var exposureTimeNs = DEFAULT_EXPOSURE_NS
        private set

    /** Smoothed live rolling-shutter readout skew (ns) — time between first and last sensor row. */
    @Volatile var readoutSkewNs = DEFAULT_SKEW_NS
        private set

    private val historySize = 512
    private val tsHistory = LongArray(historySize)
    private val corrHistory = Array(historySize) { FloatArray(3) }
    private var head = 0
    private var count = 0
    private val lock = Any()

    private val core = GimbalFilterCore()
    private val scratchFirst = FloatArray(3)
    private val scratchLast = FloatArray(3)
    private var lastTs = 0L

    fun start() {
        if (gyro == null || thread != null) return
        reset()
        val t = HandlerThread("LumenGyro", Process.THREAD_PRIORITY_URGENT_AUDIO).also { it.start() }
        thread = t
        val ok = try {
            sensorManager.registerListener(this, gyro, 5_000, Handler(t.looper))
        } catch (e: SecurityException) {
            sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME, Handler(t.looper))
        }
        if (!ok) stop()
    }

    fun stop() {
        sensorManager.unregisterListener(this)
        thread?.quitSafely()
        thread = null
        reset()
    }

    private fun reset() = synchronized(lock) {
        core.reset()
        lastTs = 0L
        head = 0
        count = 0
    }

    /**
     * Feeds live frame timing from capture results. Values are EMA-smoothed so AE changes never
     * cause a sudden timing jump (which would show up as a one-frame jolt).
     */
    fun updateFrameTiming(exposureNs: Long?, skewNs: Long?) {
        if (exposureNs != null && exposureNs > 0L) {
            val e = exposureNs.coerceIn(100_000L, 66_000_000L)
            exposureTimeNs = exposureTimeNs + ((e - exposureTimeNs) * TIMING_EMA).toLong()
        }
        if (skewNs != null && skewNs > 0L) {
            val s = skewNs.coerceIn(2_000_000L, 45_000_000L)
            readoutSkewNs = readoutSkewNs + ((s - readoutSkewNs) * TIMING_EMA).toLong()
        }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val ts = event.timestamp
        if (lastTs == 0L) {
            lastTs = ts
            return
        }
        val dt = (ts - lastTs) / 1e9
        lastTs = ts
        if (dt <= 0.0 || dt > 0.1) return

        val halfMargin = (1.0 - 1.0 / cropMargin) * 0.5
        val maxPitchRad = (halfMargin / focalOverHeight.toDouble().coerceAtLeast(0.45)).coerceIn(0.05, 0.18)
        val maxYawRad = (halfMargin / focalOverWidth.toDouble().coerceAtLeast(0.45)).coerceIn(0.05, 0.18)

        val err = core.step(
            rx = event.values[0].toDouble(),
            ry = event.values[1].toDouble(),
            rz = event.values[2].toDouble(),
            dt = dt,
            maxPitchRad = maxPitchRad,
            maxYawRad = maxYawRad,
        )

        synchronized(lock) {
            val slot = corrHistory[head]
            slot[0] = err[0].toFloat()
            slot[1] = err[1].toFloat()
            slot[2] = err[2].toFloat()
            tsHistory[head] = ts
            head = (head + 1) % historySize
            if (count < historySize) count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Single global correction `(dx, dy, rotationDeg)` at the exposure midpoint of the centre row.
     * Kept for callers that don't do rolling-shutter correction.
     */
    fun correctionAt(
        frameTimestampNs: Long,
        displayRotationDeg: Int,
        out: FloatArray,
        bufferAspect: Float = 9f / 16f,
    ) {
        val base = alignTimestampToBoottime(frameTimestampNs) + exposureTimeNs / 2L + readoutSkewNs / 2L
        sampleCorrection(base, scratchFirst)
        toUv(scratchFirst, displayRotationDeg, bufferAspect, out)
    }

    /**
     * Rolling-shutter-aware corrections for one frame: [outFirstRow] at the exposure midpoint of
     * the first sensor row and [outLastRow] at the last row. The renderer blends them per row.
     */
    fun correctionsForFrame(
        frameTimestampNs: Long,
        displayRotationDeg: Int,
        outFirstRow: FloatArray,
        outLastRow: FloatArray,
        bufferAspect: Float = 9f / 16f,
    ) {
        val first = alignTimestampToBoottime(frameTimestampNs) + exposureTimeNs / 2L
        val last = first + readoutSkewNs
        sampleCorrection(first, scratchFirst)
        sampleCorrection(last, scratchLast)
        toUv(scratchFirst, displayRotationDeg, bufferAspect, outFirstRow)
        toUv(scratchLast, displayRotationDeg, bufferAspect, outLastRow)
    }

    private fun sampleCorrection(targetTs: Long, c: FloatArray) {
        synchronized(lock) {
            if (count == 0) {
                c[0] = 0f; c[1] = 0f; c[2] = 0f
                return
            }
            val latestIdx = (head - 1 + historySize) % historySize
            val newest = tsHistory[latestIdx]
            if (abs(targetTs - newest) < 600_000_000L) {
                sampleAtLocked(targetTs, c)
            } else {
                // Camera & gyro clocks don't overlap (rare HAL quirk): use the freshest settled sample.
                sampleAtLocked(newest - HANN_HALF_WINDOW_NS, c)
            }
        }
    }

    /** Converts angular error `[pitch, yaw, roll]` (rad) into upright buffer-UV `(dx, dy, rotDeg)`. */
    private fun toUv(c: FloatArray, displayRotationDeg: Int, bufferAspect: Float, out: FloatArray) {
        // Exact 4:3 -> 16:9 HAL sensor crop compensation.
        val asp = bufferAspect.toDouble().coerceIn(0.4, 2.5)
        val streamLongOverShort = if (asp < 1.0) 1.0 / asp else asp
        val physAsp = sensorPhysicalAspect.toDouble().coerceIn(1.0, 2.5)
        val shortEdgeBoost = (streamLongOverShort / physAsp).coerceIn(1.0, 1.38)
        val effFocalW = (if (asp < 1.0) focalOverWidth * shortEdgeBoost else focalOverWidth.toDouble()) * TRANS_GAIN
        val effFocalH = (if (asp >= 1.0) focalOverHeight * shortEdgeBoost else focalOverHeight.toDouble()) * TRANS_GAIN

        // Pinhole projection (tan) instead of small-angle approximation: exact at every angle.
        var dx = tan(c[1].toDouble()) * effFocalW
        var dy = -tan(c[0].toDouble()) * effFocalH
        val rawRotRad = -c[2].toDouble() * ROLL_GAIN

        when (displayRotationDeg) {
            90 -> { val t = dx; dx = -dy; dy = t }
            180 -> { dx = -dx; dy = -dy }
            270 -> { val t = dx; dx = dy; dy = -t }
        }

        val rotRad = linearKneeClamp(rawRotRad, MAX_ROLL_RAD)
        val invMargin = 1.0 / cropMargin
        val halfMargin = (1.0 - invMargin) * 0.5
        val absSin = abs(sin(rotRad))
        val oneMinusCos = 1.0 - cos(rotRad)
        val rotCostX = 0.5 * invMargin * (absSin / asp + oneMinusCos)
        val rotCostY = 0.5 * invMargin * (absSin * asp + oneMinusCos)

        val availX = (halfMargin - rotCostX).coerceAtLeast(0.0)
        val availY = (halfMargin - rotCostY).coerceAtLeast(0.0)

        out[0] = linearKneeClamp(dx, availX).toFloat()
        out[1] = linearKneeClamp(dy, availY).toFloat()
        out[2] = (rotRad * (180.0 / PI)).toFloat()
    }

    /**
     * Samples the correction history at [centerTs]. Must be called under [lock] with `count >= 1`.
     *  - window fully available: tiny ±8 ms Hann de-noise (passes >98% of 10 Hz tremor)
     *  - inside history: exact linear interpolation between bracketing 200 Hz samples
     *  - just past the newest sample: short capped linear extrapolation (no lag, no overshoot)
     */
    private fun sampleAtLocked(centerTs: Long, out: FloatArray) {
        val latestIdx = (head - 1 + historySize) % historySize
        val newest = tsHistory[latestIdx]

        if (newest - centerTs >= HANN_HALF_WINDOW_NS && count >= 4) {
            val halfW = HANN_HALF_WINDOW_NS.toDouble()
            var wSum = 0.0
            var sx = 0.0
            var sy = 0.0
            var sz = 0.0
            var scanned = 0
            for (k in 0 until count) {
                val idx = (head - 1 - k + historySize * 2) % historySize
                val dt = tsHistory[idx] - centerTs
                if (dt > HANN_HALF_WINDOW_NS) continue
                if (dt < -HANN_HALF_WINDOW_NS) break
                val w = 0.5 * (1.0 + cos(PI * dt.toDouble() / halfW))
                val s = corrHistory[idx]
                sx += s[0] * w
                sy += s[1] * w
                sz += s[2] * w
                wSum += w
                scanned++
            }
            if (wSum > 1e-6 && scanned >= 2) {
                out[0] = (sx / wSum).toFloat()
                out[1] = (sy / wSum).toFloat()
                out[2] = (sz / wSum).toFloat()
                return
            }
        }

        if (centerTs >= newest) {
            val a = corrHistory[latestIdx]
            if (count >= 2) {
                val prevIdx = (latestIdx - 1 + historySize) % historySize
                val span = newest - tsHistory[prevIdx]
                if (span > 0L) {
                    val ahead = (centerTs - newest).coerceAtMost(MAX_EXTRAPOLATION_NS)
                    val f = (ahead.toDouble() / span.toDouble()).toFloat().coerceAtMost(2f)
                    val b = corrHistory[prevIdx]
                    out[0] = a[0] + (a[0] - b[0]) * f
                    out[1] = a[1] + (a[1] - b[1]) * f
                    out[2] = a[2] + (a[2] - b[2]) * f
                    return
                }
            }
            out[0] = a[0]; out[1] = a[1]; out[2] = a[2]
            return
        }

        var hi = latestIdx
        var lo = latestIdx
        for (k in 1 until count) {
            val idx = (head - 1 - k + historySize * 2) % historySize
            lo = idx
            if (tsHistory[idx] <= centerTs) break
            hi = idx
        }
        val tLo = tsHistory[lo]
        val tHi = tsHistory[hi]
        val frac = if (tHi > tLo) ((centerTs - tLo).toDouble() / (tHi - tLo).toDouble()).coerceIn(0.0, 1.0).toFloat() else 1f
        val a = corrHistory[lo]
        val b = corrHistory[hi]
        out[0] = a[0] + (b[0] - a[0]) * frac
        out[1] = a[1] + (b[1] - a[1]) * frac
        out[2] = a[2] + (b[2] - a[2]) * frac
    }

    private fun alignTimestampToBoottime(frameTs: Long): Long {
        val bootNow = SystemClock.elapsedRealtimeNanos()
        if (frameTs <= 0L) return bootNow - 32_000_000L
        val monoNow = System.nanoTime()
        val diffBoot = abs(frameTs - bootNow)
        val diffMono = abs(frameTs - monoNow)
        return when {
            diffBoot <= diffMono && diffBoot < 5_000_000_000L -> frameTs
            diffMono < diffBoot && diffMono < 5_000_000_000L -> frameTs + (bootNow - monoNow)
            else -> bootNow - 32_000_000L
        }
    }

    companion object {
        internal const val MAX_ROLL_RAD = 5.0 * PI / 180.0
        /** ±8 ms Hann de-noise window: removes MEMS sample noise, keeps >98% of 10 Hz tremor correction. */
        internal const val HANN_HALF_WINDOW_NS = 8_000_000L
        internal const val MAX_EXTRAPOLATION_NS = 8_000_000L
        /** Full gain: the correction cancels 100% of measured shake (virtual path carries all smoothing). */
        internal const val TRANS_GAIN = 1.0
        internal const val ROLL_GAIN = 1.0
        internal const val KNEE_FRACTION = 0.88
        private const val DEFAULT_EXPOSURE_NS = 16_000_000L
        private const val DEFAULT_SKEW_NS = 16_000_000L
        private const val TIMING_EMA = 0.25

        /**
         * C1-continuous linear-plus-soft-knee clamp:
         * - `|x| <= KNEE_FRACTION * limit`: exact 1:1 output
         * - beyond: smooth asymptotic tanh cushion up to `±limit`.
         */
        internal fun linearKneeClamp(value: Double, limit: Double): Double {
            if (limit <= 1e-6) return 0.0
            val knee = limit * KNEE_FRACTION
            val a = abs(value)
            if (a <= knee) return value
            val tail = limit - knee
            val compressed = knee + tail * tanh((a - knee) / tail)
            return if (value >= 0.0) compressed else -compressed
        }

        /** Pure Hann FIR helper matching [sampleAtLocked]'s de-noise window (exposed for JVM unit tests). */
        internal fun hannWindowAverage(
            tsNs: LongArray,
            values: DoubleArray,
            centerTsNs: Long,
            halfWindowNs: Long = HANN_HALF_WINDOW_NS,
        ): Double {
            val halfW = halfWindowNs.toDouble()
            var wSum = 0.0
            var acc = 0.0
            for (i in tsNs.indices) {
                val dt = tsNs[i] - centerTsNs
                if (abs(dt) <= halfWindowNs) {
                    val w = 0.5 * (1.0 + cos(PI * dt.toDouble() / halfW))
                    acc += values[i] * w
                    wSum += w
                }
            }
            return if (wSum > 1e-6) acc / wSum else 0.0
        }

        internal fun relativeAxisAngle(base: DoubleArray, target: DoubleArray): DoubleArray =
            GimbalFilterCore.relativeAxisAngle(base, target)
    }
}

/**
 * Pure Kotlin 3D quaternion gimbal filter (Android-free so JVM unit tests can simulate hand
 * tremor, walking bob, high-frequency buzz and intentional pans).
 *
 * Returns the correction `actual ⊖ virtual`. The virtual camera is a 3rd-order cascaded SLERP
 * low-pass whose time constant adapts smoothly to pans and to how much crop margin is in use.
 */
internal class GimbalFilterCore {
    private val tauLockSec = 2.2
    private val tauPanSec = 0.18
    private val tauMarginSec = 0.24
    private val panVelTauSec = 0.30

    private val qActual = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val qSmooth1 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val qSmooth2 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val qSmooth3 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val bias = DoubleArray(3)
    private val omegaSmooth = DoubleArray(3)
    private val prevOmega = DoubleArray(3)
    private var hasPrevOmega = false
    private var marginUse = 0.0

    fun reset() {
        setIdentity(qActual)
        setIdentity(qSmooth1)
        setIdentity(qSmooth2)
        setIdentity(qSmooth3)
        bias.fill(0.0)
        omegaSmooth.fill(0.0)
        prevOmega.fill(0.0)
        hasPrevOmega = false
        marginUse = 0.0
    }

    /** Advances the filter by [dt] seconds and returns `[pitchErr, yawErr, rollErr]` in radians. */
    fun step(
        rx: Double,
        ry: Double,
        rz: Double,
        dt: Double,
        maxPitchRad: Double = 0.11,
        maxYawRad: Double = 0.11,
        maxRollRad: Double = GyroStabilizer.MAX_ROLL_RAD,
    ): DoubleArray {
        // Track slow zero-rate gyro bias while the phone is nearly still.
        if (abs(rx) < 0.030 && abs(ry) < 0.030 && abs(rz) < 0.030) {
            val biasAlpha = 1.0 - exp(-dt / 4.0)
            bias[0] += (rx - bias[0]) * biasAlpha
            bias[1] += (ry - bias[1]) * biasAlpha
            bias[2] += (rz - bias[2]) * biasAlpha
        }

        val wx = softDeadband(rx - bias[0], 0.004)
        val wy = softDeadband(ry - bias[1], 0.004)
        val wz = softDeadband(rz - bias[2], 0.004)

        // 1. Exact 3D quaternion integration of the real camera orientation using the trapezoidal
        //    (interval-midpoint) rate: removes the half-sample (2.5 ms) phase lag of plain Euler,
        //    which otherwise leaves 15-30% of 10-18 Hz tremor uncorrected.
        val ix = if (hasPrevOmega) 0.5 * (wx + prevOmega[0]) else wx
        val iy = if (hasPrevOmega) 0.5 * (wy + prevOmega[1]) else wy
        val iz = if (hasPrevOmega) 0.5 * (wz + prevOmega[2]) else wz
        prevOmega[0] = wx; prevOmega[1] = wy; prevOmega[2] = wz
        hasPrevOmega = true
        val omegaMag = sqrt(ix * ix + iy * iy + iz * iz)
        val theta = omegaMag * dt
        if (theta > 1e-9) {
            val half = 0.5 * theta
            val s = sin(half) / omegaMag
            mulInPlace(qActual, cos(half), ix * s, iy * s, iz * s)
            normalize(qActual)
        }

        // 2. Signed-velocity low-pass: oscillating shake averages to ~0, real pans don't.
        val velAlpha = 1.0 - exp(-dt / panVelTauSec)
        omegaSmooth[0] += (wx - omegaSmooth[0]) * velAlpha
        omegaSmooth[1] += (wy - omegaSmooth[1]) * velAlpha
        omegaSmooth[2] += (wz - omegaSmooth[2]) * velAlpha
        val sustainedPanSpeed = sqrt(
            omegaSmooth[0] * omegaSmooth[0] + omegaSmooth[1] * omegaSmooth[1] + omegaSmooth[2] * omegaSmooth[2],
        )

        // 3. Smoothly adapted time constant (no hard switches -> no visible jolts).
        val panFactor = smoothstep(0.18, 0.60, sustainedPanSpeed)
        var tau = tauLockSec + (tauPanSec - tauLockSec) * panFactor
        val marginFactor = smoothstep(0.55, 1.0, marginUse)
        tau += (minOf(tau, tauMarginSec) - tau) * marginFactor
        val alpha = 1.0 - exp(-dt / (tau / 3.0))

        // 4. 3rd-order cascaded SLERP virtual camera: continuous position, velocity AND acceleration.
        slerpInPlace(qSmooth1, qActual, alpha)
        slerpInPlace(qSmooth2, qSmooth1, alpha)
        slerpInPlace(qSmooth3, qSmooth2, alpha)

        // 5. Safety net only at the very edge of the crop margin (rarely reached thanks to step 3).
        var err = relativeAxisAngle(qSmooth3, qActual)
        var normErr = normalizedErr(err, maxPitchRad, maxYawRad, maxRollRad)
        if (normErr > 0.97) {
            val excessFrac = ((normErr - 0.97) / normErr).coerceIn(0.0, 0.9)
            val pull = excessFrac * (1.0 - exp(-dt / 0.030))
            slerpInPlace(qSmooth1, qActual, pull)
            slerpInPlace(qSmooth2, qActual, pull)
            slerpInPlace(qSmooth3, qActual, pull)
            err = relativeAxisAngle(qSmooth3, qActual)
            normErr = normalizedErr(err, maxPitchRad, maxYawRad, maxRollRad)
        }
        marginUse = normErr
        return err
    }

    companion object {
        private fun normalizedErr(err: DoubleArray, maxPitch: Double, maxYaw: Double, maxRoll: Double): Double = maxOf(
            abs(err[0]) / maxPitch.coerceAtLeast(0.04),
            abs(err[1]) / maxYaw.coerceAtLeast(0.04),
            abs(err[2]) / maxRoll.coerceAtLeast(0.04),
        )

        private fun smoothstep(e0: Double, e1: Double, x: Double): Double {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0.0, 1.0)
            return t * t * (3.0 - 2.0 * t)
        }

        /** Smooth micro-noise gate that suppresses tiny MEMS gyro floor jitter without stepping. */
        private fun softDeadband(v: Double, threshold: Double): Double {
            val a = abs(v)
            if (a <= threshold) return 0.0
            val excess = a - threshold
            val smooth = excess * (excess / (excess + threshold * 0.5))
            return if (v >= 0.0) smooth else -smooth
        }

        private fun setIdentity(q: DoubleArray) {
            q[0] = 1.0; q[1] = 0.0; q[2] = 0.0; q[3] = 0.0
        }

        private fun normalize(q: DoubleArray) {
            val n = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            if (n > 1e-12) {
                val inv = 1.0 / n
                q[0] *= inv; q[1] *= inv; q[2] *= inv; q[3] *= inv
            } else {
                setIdentity(q)
            }
        }

        private fun mulInPlace(q: DoubleArray, bw: Double, bx: Double, by: Double, bz: Double) {
            val aw = q[0]; val ax = q[1]; val ay = q[2]; val az = q[3]
            q[0] = aw * bw - ax * bx - ay * by - az * bz
            q[1] = aw * bx + ax * bw + ay * bz - az * by
            q[2] = aw * by - ax * bz + ay * bw + az * bx
            q[3] = aw * bz + ax * by - ay * bx + az * bw
        }

        private fun slerpInPlace(a: DoubleArray, b: DoubleArray, t: Double) {
            var dot = a[0] * b[0] + a[1] * b[1] + a[2] * b[2] + a[3] * b[3]
            var bw = b[0]; var bx = b[1]; var by = b[2]; var bz = b[3]
            if (dot < 0.0) {
                dot = -dot
                bw = -bw; bx = -bx; by = -by; bz = -bz
            }
            if (dot > 0.9995) {
                a[0] += (bw - a[0]) * t
                a[1] += (bx - a[1]) * t
                a[2] += (by - a[2]) * t
                a[3] += (bz - a[3]) * t
                normalize(a)
                return
            }
            val omega = acos(dot.coerceIn(-1.0, 1.0))
            val sinO = sin(omega)
            val s0 = sin((1.0 - t) * omega) / sinO
            val s1 = sin(t * omega) / sinO
            a[0] = a[0] * s0 + bw * s1
            a[1] = a[1] * s0 + bx * s1
            a[2] = a[2] * s0 + by * s1
            a[3] = a[3] * s0 + bz * s1
            normalize(a)
        }

        fun relativeAxisAngle(base: DoubleArray, target: DoubleArray): DoubleArray {
            val bw = base[0]; val bx = -base[1]; val by = -base[2]; val bz = -base[3]
            val tw = target[0]; val tx = target[1]; val ty = target[2]; val tz = target[3]
            var rw = bw * tw - bx * tx - by * ty - bz * tz
            var rx = bw * tx + bx * tw + by * tz - bz * ty
            var ry = bw * ty - bx * tz + by * tw + bz * tx
            var rz = bw * tz + bx * ty - by * tx + bz * tw
            if (rw < 0.0) {
                rw = -rw; rx = -rx; ry = -ry; rz = -rz
            }
            val vMag = sqrt(rx * rx + ry * ry + rz * rz)
            if (vMag < 1e-10) return doubleArrayOf(0.0, 0.0, 0.0)
            val angle = 2.0 * atan2(vMag, rw)
            val scale = angle / vMag
            return doubleArrayOf(rx * scale, ry * scale, rz * scale)
        }
    }
}
