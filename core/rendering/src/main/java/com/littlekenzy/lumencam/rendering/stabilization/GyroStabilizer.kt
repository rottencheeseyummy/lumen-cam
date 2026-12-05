package com.littlekenzy.lumencam.rendering.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp

/**
 * Gyroscope-based Electronic Image Stabilisation (EIS).
 *
 * How it works
 * ------------
 * 1. **Integrate** the gyroscope's angular velocity (rad/s around the device x/y/z axes)
 *    into an absolute camera orientation θ(t). Hand shake is small, so the three axes are
 *    integrated independently (small-angle approximation) – no quaternion needed.
 * 2. **Estimate the intended path** S(t) by low-pass filtering θ(t) with a time constant
 *    of ~0.35 s. Pans and tilts the user *wants* survive the filter, jitter does not.
 * 3. **Correction** = θ(t) − S(t) (the shake). It is converted into an image-space
 *    transform with the pinhole model: a rotation of δ rad about the y/x axis moves the
 *    image by f·tan(δ) ≈ f·δ pixels, rotation about z rotates the image.
 * 4. The renderer applies the correction to the *texture coordinates* of a slightly
 *    zoomed-in crop ([cropMargin]); offsets are clamped so the crop never leaves the
 *    sensor image (no black borders).
 *
 * Every gyro sample is stored with its timestamp in a ring buffer. The renderer asks for
 * the correction at the *camera frame timestamp*, so the correction matches the moment
 * the frame was exposed rather than "now" (this matters: the camera pipeline is
 * 30–60 ms behind the gyro). If the clocks don't overlap the newest sample is used.
 *
 * Sign conventions are derived from the Android sensor frame (x right, y up, z out of
 * the screen) for the back camera; front camera stabilisation is disabled.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var thread: HandlerThread? = null

    val isAvailable: Boolean get() = gyro != null

    /** Visible fraction of the frame; 1/1.12 leaves a 6% border on each side for correction. */
    val cropMargin = 1.12f

    @Volatile var focalOverWidth = 0.75f
    @Volatile var focalOverHeight = 1.0f

    private val tauSec = 0.35
    private val historySize = 512
    private val tsHistory = LongArray(historySize)
    private val corrHistory = Array(historySize) { FloatArray(3) }
    private var head = 0
    private var count = 0
    private val lock = Any()

    // Integrated orientation and smoothed path, radians.
    private val angle = DoubleArray(3)
    private val smooth = DoubleArray(3)
    private val scratchCorr = FloatArray(3)
    private val dampedOut = FloatArray(3)
    private var lastTs = 0L

    fun start() {
        if (gyro == null || thread != null) return
        reset()
        val t = HandlerThread("LumenGyro").also { it.start() }
        thread = t
        // 5 ms (200 Hz) is the fastest rate allowed without HIGH_SAMPLING_RATE_SENSORS on
        // Android 12+; it is plenty for 30/60 fps video. SENSOR_DELAY_FASTEST would throw.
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
        angle.fill(0.0); smooth.fill(0.0); dampedOut.fill(0f); lastTs = 0L; head = 0; count = 0
    }

    override fun onSensorChanged(event: SensorEvent) {
        val ts = event.timestamp
        if (lastTs == 0L) {
            lastTs = ts
            return
        }
        val dt = (ts - lastTs) / 1e9
        lastTs = ts
        if (dt <= 0 || dt > 0.1) return

        // 1. integrate angular velocity.
        for (i in 0..2) angle[i] += event.values[i] * dt
        // 2. exponential low-pass = intended camera path (frame-rate independent alpha).
        val alpha = 1.0 - exp(-dt / tauSec)
        for (i in 0..2) smooth[i] += (angle[i] - smooth[i]) * alpha

        // 3. correction (shake) clamped to ±3° so a fast pan never produces a huge jump.
        val maxRad = 3.0 * PI / 180.0
        synchronized(lock) {
            val slot = corrHistory[head]
            for (i in 0..2) slot[i] = (angle[i] - smooth[i]).coerceIn(-maxRad, maxRad).toFloat()
            tsHistory[head] = ts
            head = (head + 1) % historySize
            if (count < historySize) count++
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * Correction for a frame. Returns (dx, dy, rotationDeg) in output-uv units, already
     * clamped to the available crop margin.
     *
     * @param displayRotationDeg display rotation (0/90/180/270) so device axes map to screen axes.
     */
    fun correctionAt(frameTimestampNs: Long, displayRotationDeg: Int, out: FloatArray) {
        val c = scratchCorr
        synchronized(lock) {
            if (count == 0) {
                out[0] = 0f; out[1] = 0f; out[2] = 0f
                return
            }
            val latestIdx = (head - 1 + historySize) % historySize
            val newest = tsHistory[latestIdx]
            if (abs(frameTimestampNs - newest) < 200_000_000L && count >= 2) {
                // Find the two samples bracketing frameTimestampNs and linearly interpolate
                // so fast pans & hand tremors stay silky smooth without discrete sample stepping.
                var hi = latestIdx
                var lo = latestIdx
                for (k in 1 until count) {
                    val idx = (head - 1 - k + historySize * 2) % historySize
                    if (tsHistory[idx] <= frameTimestampNs) {
                        lo = idx
                        break
                    }
                    hi = idx
                    lo = idx
                }
                val tLo = tsHistory[lo]
                val tHi = tsHistory[hi]
                val frac = if (tHi > tLo) ((frameTimestampNs - tLo).toFloat() / (tHi - tLo).toFloat()).coerceIn(0f, 1f) else 1f
                val a = corrHistory[lo]
                val b = corrHistory[hi]
                c[0] = a[0] + (b[0] - a[0]) * frac
                c[1] = a[1] + (b[1] - a[1]) * frac
                c[2] = a[2] + (b[2] - a[2]) * frac
            } else {
                corrHistory[latestIdx].copyInto(c)
            }
        }
        // Pinhole projection: yaw (about y) -> horizontal shift, pitch (about x) -> vertical.
        var dx = c[1] * focalOverWidth
        var dy = -c[0] * focalOverHeight
        val rot = -c[2] * (180f / PI.toFloat())
        // Map device axes to the rotated display.
        when (displayRotationDeg) {
            90 -> { val t = dx; dx = -dy; dy = t }
            180 -> { dx = -dx; dy = -dy }
            270 -> { val t = dx; dx = dy; dy = -t }
        }
        val limit = (1f - 1f / cropMargin) / 2f
        val tx = dx.coerceIn(-limit, limit)
        val ty = dy.coerceIn(-limit, limit)
        // Light temporal smoothing prevents micro-jitter when gyro and camera clocks drift.
        dampedOut[0] += (tx - dampedOut[0]) * 0.65f
        dampedOut[1] += (ty - dampedOut[1]) * 0.65f
        dampedOut[2] += (rot - dampedOut[2]) * 0.65f
        out[0] = dampedOut[0]
        out[1] = dampedOut[1]
        out[2] = dampedOut[2]
    }
}
