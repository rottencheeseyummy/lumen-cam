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
import kotlin.math.tanh

/**
 * Gimbal-grade 3D Quaternion Electronic Image Stabilisation (EIS) with Zero-Phase
 * Exposure-Window Anti-Buzz Filtering.
 *
 * Key architecture:
 * 1. **High-priority 200 Hz 3D quaternion integration** with stationary gyro bias tracking.
 * 2. **Signed-velocity pan detector (`omegaSmooth`)**: distinguishes oscillating hand shake
 *    from sustained intentional pans so shakes never collapse lock (`tauLock = 1.65 s`).
 * 3. **Zero-phase symmetric Hann FIR filter over the 200 Hz history ring (`±18 ms` window)**:
 *    because camera frames arrive ~30–50 ms after exposure start, both past and future gyro
 *    samples around `targetTs` already exist in the ring buffer. Averaging symmetrically with
 *    a Hann window introduces **0 ms phase lag** while rejecting out-of-phase 8–100 Hz rapid
 *    hand tremors / micro-vibrations that otherwise cause "earthquake buzzing".
 * 4. **Calibrated gain (`0.88` translation / `0.85` roll) + `1.28×` crop margin + C1 linear-knee
 *    limiter**: guarantees strong shake lock without over-correcting or reversing phase.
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

    /** Rolling-shutter center readout + half-exposure offset in ns (~12 ms default). */
    @Volatile var exposureMidpointOffsetNs = 12_000_000L

    private val historySize = 512
    private val tsHistory = LongArray(historySize)
    private val corrHistory = Array(historySize) { FloatArray(3) }
    private var head = 0
    private var count = 0
    private val lock = Any()

    private val core = GimbalFilterCore()
    private val scratchCorr = FloatArray(3)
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
     * Computes exact stabilization `(dx, dy, rotationDeg)` in upright sensor-buffer UV units.
     */
    fun correctionAt(
        frameTimestampNs: Long,
        displayRotationDeg: Int,
        out: FloatArray,
        bufferAspect: Float = 9f / 16f,
    ) {
        val c = scratchCorr
        val targetTs = alignTimestampToBoottime(frameTimestampNs) + exposureMidpointOffsetNs
        synchronized(lock) {
            if (count == 0) {
                out[0] = 0f; out[1] = 0f; out[2] = 0f
                return
            }
            val latestIdx = (head - 1 + historySize) % historySize
            val newest = tsHistory[latestIdx]
            val deltaToNewest = targetTs - newest

            if (count >= 2 && abs(deltaToNewest) < 600_000_000L) {
                // Zero-phase symmetric Hann FIR average over [targetTs - 18ms, targetTs + 18ms]:
                // kills 8-100 Hz high-frequency hand buzz / shutter aliasing with ZERO phase lag.
                sampleZeroPhaseHannLocked(targetTs, c)
            } else {
                // Fallback when camera & gyro clocks don't overlap: average the newest 36ms window
                // so rapid tremors still stay buttery smooth instead of buzzing.
                sampleZeroPhaseHannLocked(newest - HANN_HALF_WINDOW_NS, c)
            }
        }

        // Exact 4:3 -> 16:9 HAL sensor crop compensation with calibrated anti-overcorrection gain.
        val asp = bufferAspect.toDouble().coerceIn(0.4, 2.5)
        val streamLongOverShort = if (asp < 1.0) 1.0 / asp else asp
        val physAsp = sensorPhysicalAspect.toDouble().coerceIn(1.0, 2.5)
        val shortEdgeBoost = (streamLongOverShort / physAsp).coerceIn(1.0, 1.38).toFloat()
        val effFocalW = (if (asp < 1.0) focalOverWidth * shortEdgeBoost else focalOverWidth) * TRANS_GAIN
        val effFocalH = (if (asp >= 1.0) focalOverHeight * shortEdgeBoost else focalOverHeight) * TRANS_GAIN

        var dx = c[1] * effFocalW
        var dy = -c[0] * effFocalH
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

        out[0] = linearKneeClamp(dx.toDouble(), availX).toFloat()
        out[1] = linearKneeClamp(dy.toDouble(), availY).toFloat()
        out[2] = (rotRad * (180.0 / PI)).toFloat()
    }

    /**
     * Evaluates a symmetric Hann-weighted FIR average centered at [centerTs] across the
     * 200 Hz ring buffer. Must be called under [lock] with `count >= 1`.
     */
    private fun sampleZeroPhaseHannLocked(centerTs: Long, out: FloatArray) {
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
            val u = dt.toDouble() / halfW // [-1, +1]
            val w = 0.5 * (1.0 + cos(PI * u))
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
        // If centerTs sits just outside the window, linearly interpolate nearest bracket.
        val latestIdx = (head - 1 + historySize) % historySize
        var hi = latestIdx
        var lo = latestIdx
        for (k in 1 until count) {
            val idx = (head - 1 - k + historySize * 2) % historySize
            if (tsHistory[idx] <= centerTs) {
                lo = idx
                break
            }
            hi = idx
            lo = idx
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
        internal const val MAX_ROLL_RAD = 4.5 * PI / 180.0
        /** ±24 ms symmetric Hann FIR window (48 ms total) — kills >15 Hz buzz with 0 ms phase lag. */
        internal const val HANN_HALF_WINDOW_NS = 24_000_000L
        /** Slightly conservative optical gain prevents out-of-phase reverse-bounce amplification. */
        internal const val TRANS_GAIN = 0.88f
        internal const val ROLL_GAIN = 0.85

        /**
         * C1-continuous linear-plus-soft-knee clamp:
         * - `|x| <= 0.82 * limit`: exact 1:1 output
         * - `|x| > 0.82 * limit`: smooth asymptotic tanh cushion up to `±limit`.
         */
        internal fun linearKneeClamp(value: Double, limit: Double): Double {
            if (limit <= 1e-6) return 0.0
            val knee = limit * 0.82
            val a = abs(value)
            if (a <= knee) return value
            val tail = limit - knee
            val compressed = knee + tail * tanh((a - knee) / tail)
            return if (value >= 0.0) compressed else -compressed
        }

        /** Pure Hann FIR helper matching [sampleZeroPhaseHannLocked] (exposed for JVM unit tests). */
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
 * Pure Kotlin 3D quaternion gimbal stabilization filter (Android-free so JVM unit tests can
 * directly simulate sinusoidal hand tremors, high-frequency buzzing, and intentional pans).
 */
internal class GimbalFilterCore {
    private val tauLockSec = 1.65
    private val tauPanSec = 0.16
    private val panVelTauSec = 0.26

    private val qActual = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val qSmooth1 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val qSmooth2 = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val bias = DoubleArray(3)
    private val omegaSmooth = DoubleArray(3)
    private val omega4Hz = DoubleArray(3)
    private var hfEnergy = 0.0

    fun reset() {
        setIdentity(qActual)
        setIdentity(qSmooth1)
        setIdentity(qSmooth2)
        bias.fill(0.0)
        omegaSmooth.fill(0.0)
        omega4Hz.fill(0.0)
        hfEnergy = 0.0
    }

    /** Advances the 3D quaternion filter by [dt] seconds and returns `[pitchErr, yawErr, rollErr]` in radians. */
    fun step(
        rx: Double,
        ry: Double,
        rz: Double,
        dt: Double,
        maxPitchRad: Double = 0.11,
        maxYawRad: Double = 0.11,
        maxRollRad: Double = GyroStabilizer.MAX_ROLL_RAD,
    ): DoubleArray {
        // Track slow zero-rate gyro bias when phone is nearly still.
        if (abs(rx) < 0.030 && abs(ry) < 0.030 && abs(rz) < 0.030) {
            val biasAlpha = 1.0 - exp(-dt / 4.0)
            bias[0] += (rx - bias[0]) * biasAlpha
            bias[1] += (ry - bias[1]) * biasAlpha
            bias[2] += (rz - bias[2]) * biasAlpha
        }

        val wx = softDeadband(rx - bias[0], 0.008)
        val wy = softDeadband(ry - bias[1], 0.008)
        val wz = softDeadband(rz - bias[2], 0.008)

        // 1. Exact 3D quaternion integration.
        val omegaMag = sqrt(wx * wx + wy * wy + wz * wz)
        val theta = omegaMag * dt
        if (theta > 1e-8) {
            val half = 0.5 * theta
            val s = sin(half) / omegaMag
            mulInPlace(qActual, cos(half), wx * s, wy * s, wz * s)
            normalize(qActual)
        }

        // 2. Signed 3D velocity low-pass to detect REAL sustained pans vs oscillatory hand shake.
        val velAlpha = 1.0 - exp(-dt / panVelTauSec)
        omegaSmooth[0] += (wx - omegaSmooth[0]) * velAlpha
        omegaSmooth[1] += (wy - omegaSmooth[1]) * velAlpha
        omegaSmooth[2] += (wz - omegaSmooth[2]) * velAlpha
        val sustainedPanSpeed = sqrt(
            omegaSmooth[0] * omegaSmooth[0] +
                omegaSmooth[1] * omegaSmooth[1] +
                omegaSmooth[2] * omegaSmooth[2],
        )

        val panFactor = ((sustainedPanSpeed - 0.20) / 0.45).coerceIn(0.0, 1.0)
        val tau = tauLockSec + (tauPanSec - tauLockSec) * panFactor
        val alpha = 1.0 - exp(-dt / (tau * 0.5))

        slerpInPlace(qSmooth1, qActual, alpha)
        slerpInPlace(qSmooth2, qSmooth1, alpha)

        // 2b. High-frequency (>4 Hz) vibration energy envelope: detects rapid hand shiver /
        //     micro-buzz where camera shutter phase lag would otherwise amplify tremor into an
        //     "earthquake" effect, and smoothly damps correction gain during the shiver burst.
        val lp4Alpha = 1.0 - exp(-dt / 0.040)
        omega4Hz[0] += (wx - omega4Hz[0]) * lp4Alpha
        omega4Hz[1] += (wy - omega4Hz[1]) * lp4Alpha
        omega4Hz[2] += (wz - omega4Hz[2]) * lp4Alpha
        val dxHf = wx - omega4Hz[0]
        val dyHf = wy - omega4Hz[1]
        val dzHf = wz - omega4Hz[2]
        val hfInst = sqrt(dxHf * dxHf + dyHf * dyHf + dzHf * dzHf)
        val envTau = if (hfInst > hfEnergy) 0.035 else 0.22
        hfEnergy += (hfInst - hfEnergy) * (1.0 - exp(-dt / envTau))
        val buzzRatio = (hfEnergy - 0.55).coerceAtLeast(0.0) / 1.15
        val buzzDamp = (1.0 / (1.0 + buzzRatio * buzzRatio)).coerceIn(0.35, 1.0)

        // 3. Per-axis normalized elastic anti-windup.
        var err = relativeAxisAngle(qSmooth2, qActual)
        val normErr = maxOf(
            abs(err[0]) / maxPitchRad.coerceAtLeast(0.04),
            abs(err[1]) / maxYawRad.coerceAtLeast(0.04),
            abs(err[2]) / maxRollRad.coerceAtLeast(0.04),
        )
        if (normErr > 0.92) {
            val excessFrac = ((normErr - 0.92) / normErr).coerceIn(0.0, 0.92)
            val pull = excessFrac * (1.0 - exp(-dt / 0.040))
            slerpInPlace(qSmooth1, qActual, pull)
            slerpInPlace(qSmooth2, qActual, pull)
            err = relativeAxisAngle(qSmooth2, qActual)
        }
        return doubleArrayOf(err[0] * buzzDamp, err[1] * buzzDamp, err[2] * buzzDamp)
    }

    companion object {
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
