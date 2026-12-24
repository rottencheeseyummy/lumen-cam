package com.littlekenzy.lumencam.rendering.stabilization

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.littlekenzy.lumencam.rendering.encoder.FrameClock
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan
import kotlin.math.tanh

/**
 * Electronic image stabilisation from the gyroscope, with rolling-shutter correction.
 *
 * [VirtualCamera] follows the real camera orientation like a heavy tripod head. Each frame is
 * shifted and rotated by the difference between the two, so what remains visible is only the
 * smooth path of the virtual camera.
 *
 * The rows of a CMOS frame are exposed one after the other. The first and the last row therefore
 * get their own correction, both towards the *same* virtual orientation (that of the middle of the
 * frame), and the GPU blends in between. This also straightens the "jelly" of a moving camera.
 */
class GyroStabilizer(context: Context) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val gyro: Sensor? = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private var thread: HandlerThread? = null

    val isAvailable: Boolean get() = gyro != null

    /** The picture is enlarged by this factor; the hidden border is the room for corrections. */
    val cropMargin = 1.28f

    /** Focal length / sensor size along the short and long side of the phone, including zoom. */
    @Volatile var focalOverWidth = 0.85f
    @Volatile var focalOverHeight = 0.85f
    @Volatile var sensorPhysicalAspect = 4f / 3f

    /** Digital zoom of the active lens: only 1/x of the rows read out end up in the picture. */
    @Volatile var sensorCrop = 1f

    @Volatile private var exposureTimeNs = 16_000_000L
    @Volatile private var readoutSkewNs = 16_000_000L
    @Volatile private var view = StabilizedView(9.0 / 16.0, 1 / 1.28, 1 / 1.28, 0)

    private val lock = Any()
    private val camera = VirtualCamera()
    private val history = OrientationHistory(256)
    private var clock = FrameClock()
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
        camera.reset()
        history.clear()
        clock = FrameClock()
        lastTs = 0L
    }

    /** Feeds frame timing from capture results, eased so that AE changes never cause a jolt. */
    fun updateFrameTiming(exposureNs: Long?, skewNs: Long?) {
        if (exposureNs != null && exposureNs > 0L) {
            exposureTimeNs += ((exposureNs.coerceIn(100_000L, 66_000_000L) - exposureTimeNs) * TIMING_EMA).toLong()
        }
        if (skewNs != null && skewNs > 0L) {
            readoutSkewNs += ((skewNs.coerceIn(2_000_000L, 45_000_000L) - readoutSkewNs) * TIMING_EMA).toLong()
        }
    }

    override fun onSensorChanged(event: SensorEvent) = synchronized(lock) {
        val dt = (event.timestamp - lastTs) / 1e9
        val first = lastTs == 0L
        lastTs = event.timestamp
        if (first || dt <= 0.0 || dt > 0.1) return@synchronized
        val room = view.room(camera.rollError, shortFocal(view), focalOverHeight.toDouble())
        camera.step(
            event.values[0].toDouble(), event.values[1].toDouble(), event.values[2].toDouble(),
            dt, maxPitchRad = room.pitch, maxYawRad = room.yaw,
        )
        history.add(clock.toMonotonic(event.timestamp), camera.actual, camera.virtual)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /** A 16:9 stream cuts the short side of a 4:3 sensor, which acts like a longer lens there. */
    private fun shortFocal(v: StabilizedView): Double {
        val longOverShort = maxOf(v.aspect, 1.0 / v.aspect)
        return focalOverWidth * (longOverShort / sensorPhysicalAspect.coerceIn(1f, 2.5f)).coerceIn(1.0, 1.38)
    }

    /**
     * Corrections `(dx, dy, rotationDeg)` in upright buffer-UV for the first and last row of the
     * frame whose exposure began at [exposedAtNs] ([System.nanoTime] clock).
     *
     * @param aspect width / height of the upright camera buffer.
     * @param viewW visible part of the buffer width (0..1) after all cropping and digital zoom.
     */
    fun correctionsForFrame(
        exposedAtNs: Long,
        displayRotationDeg: Int,
        aspect: Float,
        viewW: Float,
        viewH: Float,
        outFirstRow: FloatArray,
        outLastRow: FloatArray,
    ) {
        val v = StabilizedView(aspect.toDouble().coerceIn(0.4, 2.5), viewW.toDouble(), viewH.toDouble(), displayRotationDeg)
        view = v
        val mid = exposedAtNs + (exposureTimeNs + readoutSkewNs) / 2L
        val halfSpan = (readoutSkewNs / 2L / sensorCrop.coerceAtLeast(1f)).toLong()
        val errors = synchronized(lock) { history.errorsAt(mid, halfSpan) }
        if (errors == null) {
            outFirstRow.fill(0f)
            outLastRow.fill(0f)
        } else {
            v.corrections(errors, shortFocal(v), focalOverHeight.toDouble(), outFirstRow, outLastRow)
        }
    }

    private companion object {
        const val TIMING_EMA = 0.25
    }
}

/** Ring of the real and the virtual orientation over the last second or so. */
internal class OrientationHistory(private val size: Int) {
    private val ts = LongArray(size)
    private val actual = Array(size) { DoubleArray(4) }
    private val virtual = Array(size) { DoubleArray(4) }
    private var head = 0
    private var count = 0

    fun clear() {
        head = 0
        count = 0
    }

    fun add(atNs: Long, actualQ: DoubleArray, virtualQ: DoubleArray) {
        ts[head] = atNs
        actualQ.copyInto(actual[head])
        virtualQ.copyInto(virtual[head])
        head = (head + 1) % size
        if (count < size) count++
    }

    /** Rotation from virtual to real camera at the middle, first and last row; null without data. */
    fun errorsAt(midNs: Long, halfSpanNs: Long): Array<DoubleArray>? {
        if (count < 2) return null
        val newest = ts[(head - 1 + size) % size]
        // Clocks that do not overlap (broken HAL): steady the picture as of now, skip the row timing.
        val overlap = abs(midNs - newest) < 600_000_000L
        val mid = if (overlap) midNs else newest
        val span = if (overlap) halfSpanNs else 0L
        val target = sample(virtual, mid)
        return Array(3) { i ->
            Quat.relative(target, sample(actual, mid + (if (i == 0) 0L else if (i == 1) -span else span)))
        }
    }

    private fun sample(from: Array<DoubleArray>, atNs: Long): DoubleArray {
        var hi = (head - 1 + size) % size
        var lo = (hi - 1 + size) % size
        var left = count - 2
        while (left > 0 && ts[lo] > atNs) {
            hi = lo
            lo = (lo - 1 + size) % size
            left--
        }
        // Slightly past the newest sample the motion is assumed to continue.
        val at = atNs.coerceAtMost(ts[hi] + MAX_AHEAD_NS).coerceAtLeast(ts[lo])
        val f = (at - ts[lo]).toDouble() / (ts[hi] - ts[lo]).coerceAtLeast(1L)
        return Quat.mix(from[lo], from[hi], f.coerceAtMost(3.0))
    }

    private companion object {
        const val MAX_AHEAD_NS = 8_000_000L
    }
}

/**
 * What part of the camera buffer is visible, and hence how far it can move before its edge shows.
 * All sizes are fractions of the upright buffer.
 */
internal class StabilizedView(
    val aspect: Double,
    private val width: Double,
    private val height: Double,
    private val displayRotationDeg: Int,
) {
    class Room(val pitch: Double, val yaw: Double)

    private fun freeX(roll: Double) = (0.5 * (1.0 - width * cos(roll) - height * abs(sin(roll)) / aspect)).coerceAtLeast(0.0)
    private fun freeY(roll: Double) = (0.5 * (1.0 - height * cos(roll) - width * abs(sin(roll)) * aspect)).coerceAtLeast(0.0)

    /** Largest pitch and yaw that can be corrected while also correcting [rollError]. */
    fun room(rollError: Double, focalShort: Double, focalLong: Double): Room {
        val roll = kneeClamp(rollError, MAX_ROLL_RAD)
        val sideways = displayRotationDeg == 90 || displayRotationDeg == 270
        val short = if (sideways) freeY(roll) else freeX(roll)
        val long = if (sideways) freeX(roll) else freeY(roll)
        return Room(
            pitch = (long / focalLong.coerceAtLeast(0.1)).coerceIn(MIN_ROOM_RAD, MAX_ROOM_RAD),
            yaw = (short / focalShort.coerceAtLeast(0.1)).coerceIn(MIN_ROOM_RAD, MAX_ROOM_RAD),
        )
    }

    /** [errors] = `[pitch, yaw, roll]` at the middle, first and last row. */
    fun corrections(errors: Array<DoubleArray>, focalShort: Double, focalLong: Double, first: FloatArray, last: FloatArray) {
        val (mid, a, b) = errors
        val m = shift(mid, focalShort, focalLong)
        val sa = shift(a, focalShort, focalLong)
        val sb = shift(b, focalShort, focalLong)
        val roll = kneeClamp(-mid[2], MAX_ROLL_RAD)
        val free = doubleArrayOf(freeX(roll), freeY(roll))
        for (i in 0..1) {
            // The rows differ by little. Keep that difference exact and limit the common part.
            val cap = free[i] * 0.5
            val da = (sa[i] - m[i]).coerceIn(-cap, cap)
            val db = (sb[i] - m[i]).coerceIn(-cap, cap)
            val common = kneeClamp(m[i], free[i] - maxOf(abs(da), abs(db)))
            first[i] = (common + da).toFloat()
            last[i] = (common + db).toFloat()
        }
        first[2] = Math.toDegrees(roll - (a[2] - mid[2])).toFloat()
        last[2] = Math.toDegrees(roll - (b[2] - mid[2])).toFloat()
    }

    private fun shift(e: DoubleArray, focalShort: Double, focalLong: Double): DoubleArray {
        val x = tan(e[1]) * focalShort
        val y = -tan(e[0]) * focalLong
        return when (displayRotationDeg) {
            90 -> doubleArrayOf(-y, x)
            180 -> doubleArrayOf(-x, -y)
            270 -> doubleArrayOf(y, -x)
            else -> doubleArrayOf(x, y)
        }
    }

    companion object {
        const val MAX_ROLL_RAD = 4.0 * PI / 180.0
        const val KNEE_FRACTION = 0.70
        private const val MIN_ROOM_RAD = 0.001
        /** More room than this would only make the picture trail further behind a pan. */
        private const val MAX_ROOM_RAD = 0.09

        /** Exact up to [KNEE_FRACTION] of [limit], then easing towards it without ever reaching it. */
        fun kneeClamp(value: Double, limit: Double): Double {
            if (limit <= 1e-6) return 0.0
            val knee = limit * KNEE_FRACTION
            val a = abs(value)
            if (a <= knee) return value
            val tail = limit - knee
            val out = knee + tail * tanh((a - knee) / tail)
            return if (value >= 0.0) out else -out
        }
    }
}
