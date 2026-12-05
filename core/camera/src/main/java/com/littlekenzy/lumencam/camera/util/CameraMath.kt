package com.littlekenzy.lumencam.camera.util

import android.hardware.camera2.params.RggbChannelVector
import android.util.Range
import android.view.Surface
import com.littlekenzy.lumencam.domain.model.IntSpan
import kotlin.math.ln
import kotlin.math.pow

/** Shared helpers for both camera backends. */
object CameraMath {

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
     *  - prefers variable [24..30, 60] (bright indoors at 30 fps, silky 60 fps in good light),
     *  - else [30, 30] or [24, 30] so indoor exposure never drops Live Photo to 12–15 fps.
     */
    fun pickSmoothPhotoFpsRange(ranges: List<IntSpan>): IntSpan? {
        if (ranges.isEmpty()) return null
        ranges.filter { it.lower in 24..30 && it.upper >= 60 }
            .maxByOrNull { it.lower }
            ?.let { return it }
        ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let { return it }
        ranges.filter { it.lower >= 20 && it.upper == 30 }
            .maxByOrNull { it.lower }
            ?.let { return it }
        return pickFpsRange(ranges, 30)
    }

    fun IntSpan.toRange(): Range<Int> = Range(lower, upper)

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
