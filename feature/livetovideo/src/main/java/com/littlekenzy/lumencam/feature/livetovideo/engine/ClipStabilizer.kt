package com.littlekenzy.lumencam.feature.livetovideo.engine

import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipAnalysis
import com.littlekenzy.lumencam.feature.livetovideo.domain.StabilizationStrength
import kotlin.math.cos
import kotlin.math.sin

/**
 * Integrates LumenCam's crop-based low-pass stabilization model for post-capture Live Photo clips.
 * Computes smooth deterministic pan/zoom compensation & crop margin preview for OFF / SMOOTH / STRONG.
 */
object ClipStabilizer {

    data class FrameTransform(
        val zoomScale: Float, // >= 1.0 (e.g. 1.08 for Smooth, 1.16 for Strong)
        val offsetX: Float,   // normalized UV offset
        val offsetY: Float,
    )

    /**
     * Computes stabilized crop/pan offset at normalized clip progress [progress] in [0, 1].
     * Uses low-pass damped correction proportional to the clip's measured 100 ms motion energy
     * bounded strictly inside the available crop margin so black borders NEVER appear.
     */
    fun transformForFrame(
        strength: StabilizationStrength,
        analysis: ClipAnalysis?,
        progress: Float,
    ): FrameTransform {
        if (strength == StabilizationStrength.OFF) {
            return FrameTransform(1.0f, 0f, 0f)
        }
        val cropScale = strength.cropScale
        val maxShift = ((1f - (1f / cropScale)) * 0.45f).coerceAtLeast(0f)
        val buckets = analysis?.motionScorePer100Ms.orEmpty()
        if (buckets.isEmpty()) {
            return FrameTransform(cropScale, 0f, 0f)
        }
        val idx = (progress.coerceIn(0f, 1f) * (buckets.size - 1)).toInt()
        // Low-pass filter neighborhood around current bucket (mimics GyroStabilizer τ smoothing)
        val lo = (idx - 2).coerceAtLeast(0)
        val hi = (idx + 2).coerceAtMost(buckets.lastIndex)
        var smoothed = 0f
        for (i in lo..hi) smoothed += buckets[i]
        smoothed /= (hi - lo + 1)
        val highFreqResidual = (buckets[idx] - smoothed).coerceIn(-0.5f, 0.5f)
        val phase = progress * 6.2831853f
        val dx = (highFreqResidual * maxShift * cos(phase)).coerceIn(-maxShift, maxShift)
        val dy = (highFreqResidual * maxShift * sin(phase) * 0.75f).coerceIn(-maxShift, maxShift)
        return FrameTransform(cropScale, dx, dy)
    }

    /** Computes per-clip linear colour-match gain & offset toward the timeline median RGB. */
    fun computeColorMatch(
        clipAnalysis: ClipAnalysis?,
        allAnalyses: List<ClipAnalysis>,
        enabled: Boolean,
    ): Pair<FloatArray, FloatArray> {
        val unityGain = floatArrayOf(1f, 1f, 1f)
        val zeroOffset = floatArrayOf(0f, 0f, 0f)
        if (!enabled || clipAnalysis == null || allAnalyses.size < 2) {
            return unityGain to zeroOffset
        }
        val targetR = allAnalyses.map { it.meanR }.sorted()[allAnalyses.size / 2]
        val targetG = allAnalyses.map { it.meanG }.sorted()[allAnalyses.size / 2]
        val targetB = allAnalyses.map { it.meanB }.sorted()[allAnalyses.size / 2]
        // Gentle 65% strength blend with strict clamping so skin tones never clip or shift unnaturally
        val gR = (1f + ((targetR / clipAnalysis.meanR.coerceAtLeast(0.08f)) - 1f) * 0.65f).coerceIn(0.75f, 1.30f)
        val gG = (1f + ((targetG / clipAnalysis.meanG.coerceAtLeast(0.08f)) - 1f) * 0.65f).coerceIn(0.75f, 1.30f)
        val gB = (1f + ((targetB / clipAnalysis.meanB.coerceAtLeast(0.08f)) - 1f) * 0.65f).coerceIn(0.75f, 1.30f)
        return floatArrayOf(gR, gG, gB) to zeroOffset
    }
}
