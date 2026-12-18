package com.littlekenzy.lumencam.camera.util

import android.hardware.camera2.params.RggbChannelVector
import android.util.Range
import android.util.Size
import android.view.Surface
import com.littlekenzy.lumencam.domain.model.IntSpan
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Shared helpers for both camera backends. */
object CameraMath {

    // Keep exposure flexible in dim scenes. Fixed 60 can force a noisy high ISO.
    fun photoPreviewRange(ranges: List<IntSpan>): IntSpan? =
        ranges.filter { it.upper == 60 && it.lower in 1..30 }.maxByOrNull { it.lower }

    /** OrientationEventListener degrees (0/90/180/270) -> Surface.ROTATION_* (CameraX target rotation). */
    fun surfaceRotationForOrientation(orientationDegrees: Int): Int = when (((orientationDegrees % 360) + 360) % 360) {
        in 45..134 -> Surface.ROTATION_270
        in 135..224 -> Surface.ROTATION_180
        in 225..314 -> Surface.ROTATION_90
        else -> Surface.ROTATION_0
    }

    fun surfaceRotationToDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    /**
     * Picks the best AE target fps range for a desired frame rate.
     *  - exact [fps, fps] range preferred (constant frame rate for video),
     *  - otherwise the range whose upper bound matches with the widest lower bound.
     * [lowLight] = prefer the range with the lowest lower bound (longer exposures, Night).
     */
    fun pickFpsRange(ranges: List<IntSpan>, fps: Int, lowLight: Boolean = false): IntSpan? {
        if (ranges.isEmpty()) return null
        if (lowLight) {
            return ranges.filter { it.upper <= 30 }.minWithOrNull(compareBy<IntSpan> { it.lower }.thenByDescending { it.upper })
        }
        ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        val matching = ranges.filter { it.upper == fps }
        if (matching.isNotEmpty()) return matching.maxByOrNull { it.lower }
        return ranges.filter { it.upper <= fps }.maxByOrNull { it.upper } ?: ranges.minByOrNull { it.upper }
    }

    /**
     * Picks a smooth AE FPS range for Live Photo capture in Photo mode:
     *  - prefers variable `[24..30, 60]` (bright indoors at 30 fps, silky native 60 fps in good light),
     *  - else `[15..23, 60]` or `[60, 60]` if the HAL exposes 60 fps,
     *  - else `[30, 30]` or highest lower-bound `upper == 30` so indoor Live Photo never drops to 12–15 fps.
     */
    fun pickSmoothPhotoFpsRange(ranges: List<IntSpan>): IntSpan? {
        if (ranges.isEmpty()) return null
        ranges.filter { it.lower in 24..30 && it.upper >= 60 }
            .maxByOrNull { it.lower }
            ?.let { return it }
        ranges.filter { it.lower in 15..23 && it.upper >= 60 }
            .maxByOrNull { it.lower }
            ?.let { return it }
        ranges.firstOrNull { it.lower >= 60 && it.upper >= 60 }?.let { return it }
        ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
        ranges.filter { it.lower >= 20 && it.upper == 30 }
            .maxByOrNull { it.lower }
            ?.let { return it }
        return pickFpsRange(ranges, 30)
    }

    fun IntSpan.toRange(): Range<Int> = Range(lower, upper)

    /**
     * Ranks still JPEG resolutions so photos NEVER collapse to low-res 1080p/720p when the
     * user selects 16:9 or Full on an OEM HAL whose full sensor resolution is only exposed in 4:3.
     *
     * Rule:
     *  - If the largest size matching [targetAspect] (within 4%) has at least 55% of the sensor's
     *    maximum JPEG pixel area (e.g. 4000×2250 = 9 MP vs 4000×3000 = 12 MP -> 75%), prefer
     *    high-res aspect-matching sizes first (largest -> smallest), followed by the rest.
     *  - Otherwise (e.g. HAL only exposes 1920×1080 = 2 MP for 16:9 while offering 4000×3000 =
     *    12 MP in 4:3), put full-sensor high-res sizes first so capture stays razor sharp and
     *    post-processing cleanly crops to the requested aspect ratio.
     */
    fun rankStillSizes(
        sizes: List<Pair<Int, Int>>,
        targetAspect: Float,
        minAreaFraction: Float = 0.55f,
    ): List<Pair<Int, Int>> {
        if (sizes.size <= 1) return sizes
        fun area(s: Pair<Int, Int>) = s.first.toLong() * s.second.toLong()
        fun ratio(s: Pair<Int, Int>): Float {
            val lo = minOf(s.first, s.second).coerceAtLeast(1)
            val hi = maxOf(s.first, s.second)
            return hi.toFloat() / lo.toFloat()
        }
        val maxArea = sizes.maxOf { area(it) }.coerceAtLeast(1L)
        val minAcceptable = (maxArea * minAreaFraction).toLong()
        val matchingHighRes = sizes
            .filter { abs(ratio(it) - targetAspect) / targetAspect <= 0.04f && area(it) >= minAcceptable }
            .sortedByDescending { area(it) }
        val remaining = sizes
            .filterNot { it in matchingHighRes }
            .sortedWith(
                compareByDescending<Pair<Int, Int>> { area(it) }
                    .thenBy { abs(ratio(it) - targetAspect) },
            )
        return matchingHighRes + remaining
    }

    /** Convenience overload for Android [Size] lists (CameraX ResolutionFilter / Camera2). */
    fun rankStillAndroidSizes(sizes: List<Size>, targetAspect: Float): List<Size> {
        if (sizes.size <= 1) return sizes
        val ranked = rankStillSizes(sizes.map { it.width to it.height }, targetAspect)
        val byDim = sizes.groupBy { it.width to it.height }
        val out = ArrayList<Size>(sizes.size)
        val seen = HashSet<Pair<Int, Int>>(sizes.size)
        for (dim in ranked) {
            if (seen.add(dim)) byDim[dim]?.let { out.addAll(it) }
        }
        return out
    }

    /**
     * Computes a Camera2 active-array metering rectangle `[left, top, width, height]` from
     * normalized preview buffer coordinates `(bufferX, bufferY)`, accounting for digital zoom
     * and clamping strictly inside `[0..activeW, 0..activeH]` so HALs never reject out-of-bounds
     * AF/AE regions.
     */
    fun computeMeteringRect(
        activeW: Int,
        activeH: Int,
        bufferX: Float,
        bufferY: Float,
        zoomRatio: Float = 1f,
        boxFraction: Float = 0.08f,
    ): IntArray {
        val w = activeW.coerceAtLeast(2)
        val h = activeH.coerceAtLeast(2)
        val z = zoomRatio.coerceAtLeast(1f)
        val cropW = (w / z).coerceAtLeast(2f)
        val cropH = (h / z).coerceAtLeast(2f)
        val cropLeft = (w - cropW) * 0.5f
        val cropTop = (h - cropH) * 0.5f
        val cx = cropLeft + bufferX.coerceIn(0f, 1f) * cropW
        val cy = cropTop + bufferY.coerceIn(0f, 1f) * cropH
        val box = (minOf(cropW, cropH) * boxFraction.coerceIn(0.03f, 0.35f)).roundToInt().coerceIn(2, minOf(w, h))
        val left = (cx - box * 0.5f).roundToInt().coerceIn(0, (w - box).coerceAtLeast(0))
        val top = (cy - box * 0.5f).roundToInt().coerceIn(0, (h - box).coerceAtLeast(0))
        return intArrayOf(left, top, box, box)
    }

    /**
     * Approximate per-channel white balance gains for a colour temperature (Kelvin), from the
     * Tanner Helland black-body fit. Gains are the inverse of the illuminant colour,
     * normalised to green, which is what COLOR_CORRECTION_GAINS expects.
     */
    fun kelvinToGains(kelvin: Int): RggbChannelVector {
        val t = kelvin.coerceIn(2000, 10000) / 100.0
        val r: Double
        val g: Double
        val b: Double
        if (t <= 66) {
            r = 255.0
            g = 99.4708025861 * ln(t) - 161.1195681661
            b = if (t <= 19) 0.0 else 138.5177312231 * ln(t - 10) - 305.0447927307
        } else {
            r = 329.698727446 * (t - 60).pow(-0.1332047592)
            g = 288.1221695283 * (t - 60).pow(-0.0755148492)
            b = 255.0
        }
        val rn = (r.coerceIn(1.0, 255.0)) / 255.0
        val gn = (g.coerceIn(1.0, 255.0)) / 255.0
        val bn = (b.coerceIn(1.0, 255.0)) / 255.0
        val rg = (gn / rn).toFloat().coerceIn(0.5f, 4f)
        val bg = (gn / bn).toFloat().coerceIn(0.5f, 4f)
        return RggbChannelVector(rg, 1f, 1f, bg)
    }

    /** Converts camera exceptions into short, user-facing messages. */
    fun friendlyError(t: Throwable): String {
        val msg = t.message.orEmpty()
        return when {
            msg.contains("in use", true) || msg.contains("CAMERA_IN_USE", true) -> "The camera is being used by another app."
            msg.contains("disabled", true) -> "The camera is disabled by a device policy."
            msg.contains("permission", true) -> "Camera permission is required."
            else -> "Camera error: ${msg.ifBlank { t.javaClass.simpleName }}"
        }
    }
}
