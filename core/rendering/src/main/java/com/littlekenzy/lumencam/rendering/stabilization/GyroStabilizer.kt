package com.littlekenzy.lumencam.rendering.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Gyroscope-based Electronic Image Stabilisation (EIS).
 *
 * Pipeline
 * --------
 * 1. **Bias-compensated 200 Hz integration**: integrates angular velocity into camera
 *    orientation θ(t) while gently tracking zero-rate gyro bias when stationary.
 * 2. **Velocity-adaptive 2-pole path filter with elastic anti-windup**: estimates the
 *    intended smooth camera trajectory S(t). Hand tremors are strongly damped (τ ≈ 0.45 s),
 *    while deliberate pans smoothly shorten τ (→ 0.14 s) and pull S(t) with an elastic
 *    anti-windup spring so the correction never slams into the crop wall or sticks/snaps.
 * 3. **Clock-domain aligned interpolation**: auto-detects whether the camera HAL timestamps
 *    frames in CLOCK_BOOTTIME or CLOCK_MONOTONIC, aligns to the gyro's CLOCK_BOOTTIME, adds
 *    half-exposure midpoint latency compensation, and linearly interpolates the 200 Hz ring.
 * 4. **Coupled soft-knee crop limiting**: reserves the exact corner margin consumed by
 *    aspect-corrected roll rotation and applies smooth `tanh` soft-saturation to translation
 *    and roll so motion stays continuous and never exposes black borders.
 *
 * Sign conventions follow the Android sensor frame (x right, y up, z out of screen) for
 * the back camera; front camera stabilisation is disabled.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var thread: HandlerThread? = null

    val isAvailable: Boolean get() = gyro != null

    /**
     * Visible fraction of the sensor frame; 1/1.15 leaves ~6.5% margin on each side for
     * combined translation + roll correction without clipping corners.
     */
    val cropMargin = 1.15f

    @Volatile var focalOverWidth = 0.75f
    @Volatile var focalOverHeight = 1.0f

    /** Half-exposure + readout center offset in ns (~8 ms default for 30/60 fps video). */
    @Volatile var exposureMidpointOffsetNs = 8_000_000L

    private val tauSlowSec = 0.45
    private val tauFastSec = 0.14
    private val maxRollRad = 2.8 * PI / 180.0
    private val historySize = 512
    private val tsHistory = LongArray(historySize)
    private val corrHistory = Array(historySize) { FloatArray(3) }
    private var head = 0
    private var count = 0
    private val lock = Any()

    // Integrated orientation, 2-pole smoothed path, and online zero-rate bias (rad / rad/s).
    private val angle = DoubleArray(3)
    private val smooth1 = DoubleArray(3)
    private val smooth2 = DoubleArray(3)
    private val bias = DoubleArray(3)
    private val scratchCorr = FloatArray(3)
    private var lastTs = 0L

    fun start() {
        if (gyro == null || thread != null) return
        reset()
        val t = HandlerThread("LumenGyro").also { it.start() }
        thread = t
        // 5 ms (200 Hz) is the fastest rate allowed without HIGH_SAMPLING_RATE_SENSORS on
        // Android 12+; plenty for 30/60 fps video without triggering SecurityException.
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
        angle.fill(0.0)
        smooth1.fill(0.0)
        smooth2.fill(0.0)
        bias.fill(0.0)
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

        val rx = event.values[0].toDouble()
        val ry = event.values[1].toDouble()
        val rz = event.values[2].toDouble()

        // Track slow gyro zero-rate bias only when the device is nearly stationary.
        if (abs(rx) < 0.035 && abs(ry) < 0.035 && abs(rz) < 0.035) {
            val biasAlpha = 1.0 - exp(-dt / 4.0)
            bias[0] += (rx - bias[0]) * biasAlpha
            bias[1] += (ry - bias[1]) * biasAlpha
            bias[2] += (rz - bias[2]) * biasAlpha
        }

        val wx = rx - bias[0]
        val wy = ry - bias[1]
        val wz = rz - bias[2]

        // 1. Integrate bias-corrected angular velocity.
        angle[0] += wx * dt
        angle[1] += wy * dt
        angle[2] += wz * dt

        // 2. Velocity-adaptive 2-pole low-pass filter for the intended camera trajectory.
        //    Fast deliberate pans smoothly shorten tau so the frame glides without hitting walls.
        val omegaMag = sqrt(wx * wx + wy * wy + wz * wz)
        val panFactor = ((omegaMag - 0.15) / 0.70).coerceIn(0.0, 1.0)
        val tau = tauSlowSec + (tauFastSec - tauSlowSec) * panFactor
        // Each cascaded pole uses tau * 0.5 for crisp critically-damped step response.
        val alpha = 1.0 - exp(-dt / (tau * 0.5))

        // Available angular margin before soft saturation begins.
        val halfMargin = (1.0 - 1.0 / cropMargin) * 0.5
        val maxPitchRad = (halfMargin / focalOverHeight.toDouble().coerceAtLeast(0.35)).coerceIn(0.025, 0.12)
        val maxYawRad = (halfMargin / focalOverWidth.toDouble().coerceAtLeast(0.35)).coerceIn(0.025, 0.12)
        val softLimits = doubleArrayOf(maxPitchRad * 0.85, maxYawRad * 0.85, maxRollRad * 0.85)

        for (i in 0..2) {
            smooth1[i] += (angle[i] - smooth1[i]) * alpha
            smooth2[i] += (smooth1[i] - smooth2[i]) * alpha

            // Elastic anti-windup: when deviation nears crop margin, gently pull the path
            // along with the camera so stopping a pan never causes stick-slip snapping.
            val err = angle[i] - smooth2[i]
            val lim = softLimits[i]
            if (abs(err) > lim) {
                val excess = err - (if (err > 0) lim else -lim)
                val pull = excess * (1.0 - exp(-dt / 0.055))
                smooth1[i] += pull
                smooth2[i] += pull
            }
        }

        synchronized(lock) {
            val slot = corrHistory[head]
            for (i in 0..2) slot[i] = (angle[i] - smooth2[i]).toFloat()
            tsHistory[head] = ts
            head = (head + 1) % historySize
            if (count < historySize) count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Computes the exact stabilization transform for a camera frame.
     *
     * Returns `(dx, dy, rotationDeg)` in upright sensor-buffer UV units, smoothly soft-limited
     * so combined translation + aspect-corrected roll never clips outside the sensor buffer.
     *
     * @param frameTimestampNs   [android.graphics.SurfaceTexture.getTimestamp] of the frame.
     * @param displayRotationDeg Display rotation (0/90/180/270) mapping device axes to screen.
     * @param bufferAspect       Upright buffer aspect ratio (`upW / upH`), used to reserve the
     *                           exact corner margin consumed by roll rotation.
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

            if (count >= 2 && abs(deltaToNewest) < 250_000_000L) {
                if (deltaToNewest <= 0L) {
                    // Normal path: targetTs lies inside the ring buffer — linearly interpolate.
                    var hi = latestIdx
                    var lo = latestIdx
                    for (k in 1 until count) {
                        val idx = (head - 1 - k + historySize * 2) % historySize
                        if (tsHistory[idx] <= targetTs) {
                            lo = idx
                            break
                        }
                        hi = idx
                        lo = idx
                    }
                    val tLo = tsHistory[lo]
                    val tHi = tsHistory[hi]
                    val frac = if (tHi > tLo) {
                        ((targetTs - tLo).toDouble() / (tHi - tLo).toDouble()).coerceIn(0.0, 1.0).toFloat()
                    } else 1f
                    val a = corrHistory[lo]
                    val b = corrHistory[hi]
                    c[0] = a[0] + (b[0] - a[0]) * frac
                    c[1] = a[1] + (b[1] - a[1]) * frac
                    c[2] = a[2] + (b[2] - a[2]) * frac
                } else {
                    // Frame is slightly ahead of newest gyro packet: gently extrapolate up to 12 ms.
                    val prevIdx = (latestIdx - 1 + historySize) % historySize
                    val span = (newest - tsHistory[prevIdx]).coerceAtLeast(1_000_000L)
                    val extrapFrac = (deltaToNewest.coerceAtMost(12_000_000L).toFloat() / span.toFloat()).coerceIn(0f, 1.5f)
                    val a = corrHistory[prevIdx]
                    val b = corrHistory[latestIdx]
                    c[0] = b[0] + (b[0] - a[0]) * extrapFrac
                    c[1] = b[1] + (b[1] - a[1]) * extrapFrac
                    c[2] = b[2] + (b[2] - a[2]) * extrapFrac
                }
            } else {
                corrHistory[latestIdx].copyInto(c)
            }
        }

        // Pinhole projection: yaw (about y) -> horizontal shift, pitch (about x) -> vertical.
        var dx = c[1] * focalOverWidth
        var dy = -c[0] * focalOverHeight
        val rawRotRad = -c[2].toDouble()

        // Map device axes to the rotated display.
        when (displayRotationDeg) {
            90 -> { val t = dx; dx = -dy; dy = t }
            180 -> { dx = -dx; dy = -dy }
            270 -> { val t = dx; dx = dy; dy = -t }
        }

        // Soft-limit roll first, then reserve the exact rotated-corner cost from translation margin.
        val rotRad = softClamp(rawRotRad, maxRollRad)
        val invMargin = 1.0 / cropMargin
        val halfMargin = (1.0 - invMargin) * 0.5
        val asp = bufferAspect.toDouble().coerceIn(0.4, 2.5)
        val absSin = abs(sin(rotRad))
        val oneMinusCos = 1.0 - cos(rotRad)
        val rotCostX = 0.5 * invMargin * (absSin / asp + oneMinusCos)
        val rotCostY = 0.5 * invMargin * (absSin * asp + oneMinusCos)

        val availX = (halfMargin - rotCostX).coerceAtLeast(0.0)
        val availY = (halfMargin - rotCostY).coerceAtLeast(0.0)

        out[0] = softClamp(dx.toDouble(), availX).toFloat()
        out[1] = softClamp(dy.toDouble(), availY).toFloat()
        out[2] = (rotRad * (180.0 / PI)).toFloat()
    }

    /** Maps a camera frame timestamp onto CLOCK_BOOTTIME (SensorEvent.timestamp domain). */
    private fun alignTimestampToBoottime(frameTs: Long): Long {
        val bootNow = SystemClock.elapsedRealtimeNanos()
        if (frameTs <= 0L) return bootNow - 25_000_000L
        val monoNow = System.nanoTime()
        val diffBoot = abs(frameTs - bootNow)
        val diffMono = abs(frameTs - monoNow)
        return when {
            diffBoot <= diffMono && diffBoot < 5_000_000_000L -> frameTs
            diffMono < diffBoot && diffMono < 5_000_000_000L -> frameTs + (bootNow - monoNow)
            else -> bootNow - 25_000_000L
        }
    }

    private fun softClamp(value: Double, limit: Double): Double {
        if (limit <= 1e-6) return 0.0
        return limit * tanh(value / limit)
    }
}
