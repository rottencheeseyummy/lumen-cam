package com.littlekenzy.lumencam.feature.cleanshot.domain

import com.littlekenzy.lumencam.feature.cleanshot.processing.NativeCleanShotBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Clean Shot Stage 1: Frame selection & alignment (Section 7).
 *
 *  1. Scores every burst frame for sharpness & balanced exposure via [NativeCleanShotBridge.frameQuality].
 *  2. Selects the sharpest, best-exposed frame as the reference frame.
 *  3. Estimates projective homography (RANSAC + block/feature correspondences in native C++) and
 *     warps each frame onto the reference coordinate grid.
 *  4. Automatically discards frames whose alignment RMSE exceeds [maxAlignmentRmse] (motion blur
 *     or severe handheld shake).
 */
class AlignFramesUseCase {

    suspend operator fun invoke(
        rawFrames: List<IntArray>,
        width: Int,
        height: Int,
        maxAlignmentRmse: Float = 42f,
        onProgress: (Float) -> Unit = {},
    ): AlignmentOutput = withContext(Dispatchers.Default) {
        require(rawFrames.isNotEmpty()) { "Clean Shot requires at least 1 frame" }

        val qualities = FloatArray(rawFrames.size) { i ->
            NativeCleanShotBridge.frameQuality(rawFrames[i], width, height)
        }
        val refIdx = qualities.indices.maxByOrNull { qualities[it] } ?: 0
        val maxQ = qualities.maxOrNull()?.coerceAtLeast(1f) ?: 1f

        val refPixels = rawFrames[refIdx]
        val aligned = ArrayList<IntArray>(rawFrames.size)
        val keptWeights = ArrayList<Float>(rawFrames.size)
        val keptIndices = ArrayList<Int>(rawFrames.size)
        var discarded = 0
        var mappedRefIdx = 0

        rawFrames.forEachIndexed { idx, frame ->
            if (idx == refIdx) {
                mappedRefIdx = aligned.size
                aligned += frame.copyOf()
                keptWeights += (qualities[idx] / maxQ).coerceIn(0.1f, 1f)
                keptIndices += idx
            } else {
                val hMat = FloatArray(9)
                val rmse = NativeCleanShotBridge.estimateHomography(refPixels, frame, width, height, hMat)
                if (rmse <= maxAlignmentRmse) {
                    val warped = IntArray(width * height)
                    NativeCleanShotBridge.warpFrame(frame, warped, width, height, hMat)
                    aligned += warped
                    keptWeights += (qualities[idx] / maxQ).coerceIn(0.1f, 1f)
                    keptIndices += idx
                } else {
                    discarded++
                }
            }
            onProgress((idx + 1).toFloat() / rawFrames.size)
        }

        AlignmentOutput(
            referenceIndex = mappedRefIdx,
            alignedFrames = aligned,
            sharpnessWeights = keptWeights.toFloatArray(),
            keptIndices = keptIndices,
            discardedCount = discarded,
            width = width,
            height = height,
        )
    }
}
