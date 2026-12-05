package com.littlekenzy.lumencam.feature.cleanshot.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.domain.model.CleanShotDuration
import com.littlekenzy.lumencam.domain.model.DeviceTier
import java.io.File

/** Runtime budget per tier for Clean Shot Mode (Section 3 & Section 7). */
data class CleanShotBudget(
    val tier: DeviceTier,
    val targetFrames: Int,
    val maxLongEdgePx: Int,
    val maxDurationSec: Int,
    val smartDuration: Boolean,
) {
    companion object {
        fun resolve(tier: DeviceTier, duration: CleanShotDuration, onTripod: Boolean): CleanShotBudget {
            val baseFrames = when (tier) {
                DeviceTier.LOW -> 5
                DeviceTier.MID -> 8
                DeviceTier.HIGH -> 12
            }
            val maxEdge = when (tier) {
                DeviceTier.LOW -> 3264 // ~8 MP
                DeviceTier.MID -> 4032 // ~12 MP
                DeviceTier.HIGH -> 4608 // full sensor resolution cap
            }
            val durSec = if (onTripod && duration == CleanShotDuration.SMART) 15 else duration.maxSeconds
            return CleanShotBudget(
                tier = tier,
                targetFrames = if (onTripod) minOf(baseFrames + 4, 16) else baseFrames,
                maxLongEdgePx = maxEdge,
                maxDurationSec = durSec,
                smartDuration = duration.isSmart,
            )
        }
    }
}

/** One captured burst frame stored either in memory or spilled safely to disk cache. */
data class BurstFrameEntry(
    val index: Int,
    val timestampMs: Long,
    val width: Int,
    val height: Int,
    val sharpnessScore: Float,
    val diskFile: File? = null,
    val pixels: IntArray? = null,
)

/** Live progress emitted during Clean Shot capture (drives circular ring + cleanliness heatmap). */
data class CleanShotCaptureProgress(
    val active: Boolean = false,
    val capturedFrames: Int = 0,
    val targetFrames: Int = 8,
    val elapsedMs: Long = 0L,
    val maxDurationMs: Long = 8000L,
    /** Fraction of background cells verified clean (`0f..1f`; Smart Duration stops near 0.95). */
    val cleanBackgroundFraction: Float = 0f,
    /** 16×16 cleanliness heatmap (`0f = moving/occluded`, `1f = clean background`). */
    val heatmapGrid: FloatArray = FloatArray(16 * 16),
    val onTripod: Boolean = false,
    val excessiveMotionWarning: Boolean = false,
    val statusText: String = "Hold steady. Moving people will be removed.",
)

/** Result of aligning all burst frames to the sharpest reference frame. */
data class AlignmentOutput(
    val referenceIndex: Int,
    val alignedFrames: List<IntArray>,
    val sharpnessWeights: FloatArray,
    val keptIndices: List<Int>,
    val discardedCount: Int,
    val width: Int,
    val height: Int,
)

/** Motion & person segmentation masks across all aligned frames. */
data class MotionAnalysis(
    val personMasks: List<ByteArray>,
    val motionHeatmap: FloatArray, // 16×16 summary
    val cleanBackgroundFraction: Float,
    val staticGapMask: ByteArray, // pixels occluded in EVERY frame -> Magic Eraser AI fill
)

/** Final output of the Clean Shot pipeline presented on the Review Screen. */
data class CleanShotResult(
    val cleanBitmap: Bitmap,
    val referenceBitmap: Bitmap,
    /** 0 = reference frame, 1 = donor frame, 2 = AI-filled gap. */
    val sourceMap: ByteArray,
    val width: Int,
    val height: Int,
    val usedFramesCount: Int,
    val discardedFramesCount: Int,
    val aiFilledRegions: List<GeneratedRegionMeta>,
    val ghostCountFixed: Int,
    val elapsedMs: Long,
    val alignedFrames: List<IntArray> = emptyList(),
    val referenceIndex: Int = 0,
)
