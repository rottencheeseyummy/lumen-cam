package com.littlekenzy.lumencam.domain.model

import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** A control point on a tone curve, both axes in 0..1. */
data class CurvePoint(val x: Float, val y: Float)

enum class CurveChannel { MASTER, RED, GREEN, BLUE }

/**
 * RGB + master tone curve.
 *
 * The curve is evaluated with a *monotone* cubic Hermite spline (Fritsch–Carlson) so it
 * never overshoots between control points – the same behaviour photographers expect
 * from Lightroom/Photoshop curves. The spline is baked once on the CPU into a 256-entry
 * RGBA table (1 KB) which the GPU samples as a 256×1 texture: per-pixel work stays in the
 * shader, the CPU only touches 256 values when the user drags a point.
 */
data class ToneCurve(
    val master: List<CurvePoint> = DEFAULT_POINTS,
    val red: List<CurvePoint> = DEFAULT_POINTS,
    val green: List<CurvePoint> = DEFAULT_POINTS,
    val blue: List<CurvePoint> = DEFAULT_POINTS,
) {
    val isIdentity: Boolean
        get() = listOf(master, red, green, blue).all { it.isIdentityPoints() }

    fun points(channel: CurveChannel): List<CurvePoint> = when (channel) {
        CurveChannel.MASTER -> master
        CurveChannel.RED -> red
        CurveChannel.GREEN -> green
        CurveChannel.BLUE -> blue
    }

    fun with(channel: CurveChannel, points: List<CurvePoint>): ToneCurve {
        val sorted = normalize(points)
        return when (channel) {
            CurveChannel.MASTER -> copy(master = sorted)
            CurveChannel.RED -> copy(red = sorted)
            CurveChannel.GREEN -> copy(green = sorted)
            CurveChannel.BLUE -> copy(blue = sorted)
        }
    }

    /**
     * Bakes the curve into 256 RGBA bytes: channel c = curve_c(master(x)), alpha = 255.
     */
    fun bakeRgba(): ByteArray {
        val m = MonotoneSpline(master)
        val r = MonotoneSpline(red)
        val g = MonotoneSpline(green)
        val b = MonotoneSpline(blue)
        val out = ByteArray(256 * 4)
        for (i in 0 until 256) {
            val x = i / 255f
            val mx = m.eval(x)
            out[i * 4] = toByte(r.eval(mx))
            out[i * 4 + 1] = toByte(g.eval(mx))
            out[i * 4 + 2] = toByte(b.eval(mx))
            out[i * 4 + 3] = 255.toByte()
        }
        return out
    }

    /** Evaluates one channel's own spline – used by the curve editor to draw the line. */
    fun evaluate(channel: CurveChannel, x: Float): Float = MonotoneSpline(points(channel)).eval(x)

    companion object {
        val DEFAULT_POINTS = listOf(CurvePoint(0f, 0f), CurvePoint(1f, 1f))
        val IDENTITY = ToneCurve()

        /** Gentle S-curve preset. */
        val FILMIC = ToneCurve(
            master = listOf(CurvePoint(0f, 0.02f), CurvePoint(0.25f, 0.2f), CurvePoint(0.75f, 0.82f), CurvePoint(1f, 0.98f)),
        )

        /** Lifted-shadow curve used by Night mode post processing. */
        val NIGHT_LIFT = ToneCurve(
            master = listOf(CurvePoint(0f, 0f), CurvePoint(0.12f, 0.22f), CurvePoint(0.5f, 0.62f), CurvePoint(1f, 1f)),
        )

        fun normalize(points: List<CurvePoint>): List<CurvePoint> {
            val clamped = points.map { CurvePoint(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f)) }
                .sortedBy { it.x }
            // Remove points that collapse onto the same x (spline would divide by zero).
            val unique = ArrayList<CurvePoint>(clamped.size)
            for (p in clamped) {
                if (unique.isEmpty() || p.x - unique.last().x > 1e-3f) unique.add(p)
            }
            return if (unique.size < 2) DEFAULT_POINTS else unique
        }

        private fun toByte(v: Float): Byte = (v.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
    }
}

private fun List<CurvePoint>.isIdentityPoints(): Boolean = all { abs(it.x - it.y) < 1e-4f }

/**
 * Fritsch–Carlson monotone cubic interpolation.
 */
class MonotoneSpline(input: List<CurvePoint>) {
    private val xs: FloatArray
    private val ys: FloatArray
    private val ms: FloatArray

    init {
        val pts = ToneCurve.normalize(input)
        val n = pts.size
        xs = FloatArray(n) { pts[it].x }
        ys = FloatArray(n) { pts[it].y }
        ms = FloatArray(n)
        if (n == 2) {
            val s = (ys[1] - ys[0]) / (xs[1] - xs[0])
            ms[0] = s; ms[1] = s
        } else {
            val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / (xs[it + 1] - xs[it]) }
            ms[0] = d[0]
            ms[n - 1] = d[n - 2]
            for (i in 1 until n - 1) {
                ms[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
            }
            for (i in 0 until n - 1) {
                if (d[i] == 0f) {
                    ms[i] = 0f; ms[i + 1] = 0f
                } else {
                    val a = ms[i] / d[i]
                    val b = ms[i + 1] / d[i]
                    val h = a * a + b * b
                    if (h > 9f) {
                        val t = 3f / sqrt(h)
                        ms[i] = t * a * d[i]
                        ms[i + 1] = t * b * d[i]
                    }
                }
            }
        }
    }

    fun eval(x: Float): Float {
        val n = xs.size
        if (x <= xs[0]) return ys[0]
        if (x >= xs[n - 1]) return ys[n - 1]
        var i = 0
        while (i < n - 2 && x > xs[i + 1]) i++
        val h = xs[i + 1] - xs[i]
        val t = (x - xs[i]) / h
        val t2 = t * t
        val t3 = t2 * t
        val h00 = 2 * t3 - 3 * t2 + 1
        val h10 = t3 - 2 * t2 + t
        val h01 = -2 * t3 + 3 * t2
        val h11 = t3 - t2
        return (h00 * ys[i] + h10 * h * ms[i] + h01 * ys[i + 1] + h11 * h * ms[i + 1]).coerceIn(0f, 1f)
    }
}
