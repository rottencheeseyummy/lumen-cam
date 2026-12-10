package com.littlekenzy.lumencam.domain.model

import kotlin.math.exp
import kotlin.math.ln

/**
 * Pure-Kotlin math for Force 100× Hybrid Zoom: splits any requested display zoom into
 * maximum native hardware lens/HAL zoom + smooth GPU/crop hybrid magnification beyond the
 * hardware ceiling, plus logarithmic slider mapping.
 */
data class HybridZoomSplit(
    val displayZoom: Float,
    val hardwareZoom: Float,
    val extraDigitalZoom: Float,
)

object ZoomMath {
    const val FORCE_100X_MAX = 100f

    fun effectiveMaxZoom(hardwareRange: FloatSpan?, force100x: Boolean): Float {
        val hwMax = hardwareRange?.upper?.coerceAtLeast(1f) ?: 1f
        return if (force100x) maxOf(hwMax, FORCE_100X_MAX) else hwMax
    }

    /**
     * Splits [requestedZoom] into:
     *  - [HybridZoomSplit.hardwareZoom]: always clamped strictly inside [hardwareRange] so CameraX/Camera2 never fail.
     *  - [HybridZoomSplit.extraDigitalZoom]: `displayZoom / hardwareZoom` (`1.0f` while within hardware limits;
     *    `> 1.0f` once pushing past the hardware cap up to 100×).
     */
    fun split(
        requestedZoom: Float,
        hardwareRange: FloatSpan?,
        force100x: Boolean,
    ): HybridZoomSplit {
        val hwMin = hardwareRange?.lower?.coerceAtLeast(0.1f) ?: 1f
        val hwMax = hardwareRange?.upper?.coerceAtLeast(hwMin) ?: 1f
        val maxZ = if (force100x) maxOf(hwMax, FORCE_100X_MAX) else hwMax
        val display = requestedZoom.coerceIn(hwMin, maxZ)
        val hw = display.coerceIn(hwMin, hwMax)
        val extra = if (hw > 1e-4f) (display / hw).coerceAtLeast(1f) else 1f
        return HybridZoomSplit(
            displayZoom = display,
            hardwareZoom = hw,
            extraDigitalZoom = extra,
        )
    }

    /** Maps a zoom ratio `[minZoom..maxZoom]` to a `[0..1]` logarithmic slider position. */
    fun zoomToLogFraction(zoom: Float, minZoom: Float, maxZoom: Float): Float {
        val lo = minZoom.coerceAtLeast(0.1f)
        val hi = maxZoom.coerceAtLeast(lo)
        if (hi <= lo + 1e-4f) return 0f
        val z = zoom.coerceIn(lo, hi)
        return (ln(z / lo) / ln(hi / lo)).coerceIn(0f, 1f)
    }

    /** Inverse of [zoomToLogFraction]: maps `[0..1]` logarithmic slider position back to zoom ratio. */
    fun logFractionToZoom(fraction: Float, minZoom: Float, maxZoom: Float): Float {
        val lo = minZoom.coerceAtLeast(0.1f)
        val hi = maxZoom.coerceAtLeast(lo)
        if (hi <= lo + 1e-4f) return lo
        val f = fraction.coerceIn(0f, 1f)
        return (lo * exp(f * ln(hi / lo))).coerceIn(lo, hi)
    }
}
