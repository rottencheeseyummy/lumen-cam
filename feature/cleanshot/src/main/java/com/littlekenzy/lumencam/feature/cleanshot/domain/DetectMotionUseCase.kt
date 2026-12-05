package com.littlekenzy.lumencam.feature.cleanshot.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Clean Shot Stage 2: Motion & person segmentation analysis (Section 7).
 *
 * Combines temporal pixel variance across aligned burst frames with on-device person segmentation
 * so **both** fast-moving passers-by and slow-walking / standing people are reliably masked out.
 * Also builds:
 *  - A 16×16 background cleanliness heatmap (`0f = occluded`, `1f = clean background observed`)
 *  - `cleanBackgroundFraction` (`0f..1f`)
 *  - `staticGapMask` highlighting pixels occluded in EVERY frame (handed to Magic Eraser inpainting)
 */
class DetectMotionUseCase(
    private val segmenter: LiteRtSegmenter? = null,
) {

    suspend operator fun invoke(
        alignment: AlignmentOutput,
        usePersonSegmentation: Boolean = true,
        motionThreshold: Int = 28,
        onProgress: (Float) -> Unit = {},
    ): MotionAnalysis = withContext(Dispatchers.Default) {
        val frames = alignment.alignedFrames
        val n = frames.size
        val w = alignment.width
        val h = alignment.height
        val total = w * h

        // 1. Optional ML Kit person segmentation per frame (downscaled for speed, resized back)
        val mlPersonMasks = Array<ByteArray?>(n) { null }
        if (usePersonSegmentation && segmenter != null) {
            val segW = minOf(384, w)
            val segH = (segW * h / w.coerceAtLeast(1)).coerceIn(32, 384)
            val tmpBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            for (f in 0 until n) {
                tmpBmp.setPixels(frames[f], 0, w, 0, 0, w, h)
                val scaled = Bitmap.createScaledBitmap(tmpBmp, segW, segH, true)
                val seg = segmenter.segmentPeopleMask(scaled)
                if (scaled !== tmpBmp) scaled.recycle()
                if (seg != null) {
                    val (rawMask, mw, mh) = seg
                    val dilated = MaskEngine.dilate(rawMask, mw, mh, 2)
                    mlPersonMasks[f] = MaskEngine.resize(dilated, mw, mh, w, h)
                }
                onProgress(0.45f * (f + 1) / n)
            }
            tmpBmp.recycle()
        }

        // 2. Per-pixel temporal median reference + motion outlier mask per frame
        val combinedMasks = analyzeTemporalMotion(
            frames = frames,
            precomputedPersonMasks = mlPersonMasks,
            width = w,
            height = h,
            motionThreshold = motionThreshold,
        )
        onProgress(0.85f)

        // 3. Build 16×16 cleanliness heatmap + static gap mask (occluded in ALL frames)
        val staticGap = ByteArray(total)
        val grid = FloatArray(16 * 16)
        val cellCounts = IntArray(16 * 16)
        val cellClean = IntArray(16 * 16)

        for (y in 0 until h) {
            val gy = (y * 16 / h).coerceIn(0, 15)
            val row = y * w
            for (x in 0 until w) {
                val idx = row + x
                var cleanFrames = 0
                for (f in 0 until n) {
                    if ((combinedMasks[f][idx].toInt() and 0xFF) < 128) cleanFrames++
                }
                val gx = (x * 16 / w).coerceIn(0, 15)
                val cell = gy * 16 + gx
                cellCounts[cell]++
                if (cleanFrames == 0) {
                    staticGap[idx] = 255.toByte()
                } else {
                    cellClean[cell]++
                }
            }
        }

        var cleanSum = 0f
        var activeCells = 0
        for (i in 0 until 256) {
            if (cellCounts[i] > 0) {
                val frac = cellClean[i].toFloat() / cellCounts[i].toFloat()
                grid[i] = frac
                cleanSum += frac
                activeCells++
            } else {
                grid[i] = 1f
            }
        }
        val cleanFraction = if (activeCells > 0) cleanSum / activeCells else 1f
        onProgress(1f)

        MotionAnalysis(
            personMasks = combinedMasks,
            motionHeatmap = grid,
            cleanBackgroundFraction = cleanFraction,
            staticGapMask = staticGap,
        )
    }

    companion object {
        /**
         * Pure-pixel temporal motion + person-mask combiner (also directly unit-testable on JVM).
         */
        fun analyzeTemporalMotion(
            frames: List<IntArray>,
            precomputedPersonMasks: Array<ByteArray?>,
            width: Int,
            height: Int,
            motionThreshold: Int = 28,
        ): List<ByteArray> {
            val n = frames.size
            val total = width * height
            val masks = List(n) { f ->
                precomputedPersonMasks.getOrNull(f)?.copyOf() ?: ByteArray(total)
            }
            if (n < 2) return masks

            val rBuf = IntArray(n)
            val gBuf = IntArray(n)
            val bBuf = IntArray(n)

            for (i in 0 until total) {
                for (f in 0 until n) {
                    val c = frames[f][i]
                    rBuf[f] = (c shr 16) and 0xFF
                    gBuf[f] = (c shr 8) and 0xFF
                    bBuf[f] = c and 0xFF
                }
                val medR = medianOf(rBuf, n)
                val medG = medianOf(gBuf, n)
                val medB = medianOf(bBuf, n)

                for (f in 0 until n) {
                    val c = frames[f][i]
                    val diff = abs(((c shr 16) and 0xFF) - medR) +
                        abs(((c shr 8) and 0xFF) - medG) +
                        abs((c and 0xFF) - medB)
                    if (diff > motionThreshold * 3) {
                        masks[f][i] = 255.toByte()
                    }
                }
            }
            return masks
        }

        /**
         * Fast live 16×16 cleanliness estimate during burst capture (runs on small proxy frames).
         */
        fun computeLiveHeatmap(proxyFrames: List<IntArray>, w: Int, h: Int): Pair<FloatArray, Float> {
            val n = proxyFrames.size
            if (n < 2) return FloatArray(256) { 0.35f } to 0.35f
            val masks = analyzeTemporalMotion(proxyFrames, Array(n) { null }, w, h, motionThreshold = 24)
            val grid = FloatArray(256)
            val counts = IntArray(256)
            val clean = IntArray(256)
            for (y in 0 until h) {
                val gy = (y * 16 / h).coerceIn(0, 15)
                for (x in 0 until w) {
                    val idx = y * w + x
                    var unoccluded = 0
                    for (f in 0 until n) if ((masks[f][idx].toInt() and 0xFF) < 128) unoccluded++
                    val cell = gy * 16 + (x * 16 / w).coerceIn(0, 15)
                    counts[cell]++
                    // A cell is considered cleanly observed once >=2 frames agree on background
                    if (unoccluded >= maxOf(2, n / 2)) clean[cell]++
                }
            }
            var sum = 0f
            var active = 0
            for (i in 0 until 256) {
                if (counts[i] > 0) {
                    grid[i] = clean[i].toFloat() / counts[i].toFloat()
                    sum += grid[i]
                    active++
                }
            }
            val frac = if (active > 0) sum / active else 1f
            return grid to frac
        }

        private fun medianOf(arr: IntArray, n: Int): Int {
            // Small insertion sort in-place on a local copy (n <= 16)
            val tmp = arr.copyOf(n)
            for (i in 1 until n) {
                val v = tmp[i]
                var j = i - 1
                while (j >= 0 && tmp[j] > v) {
                    tmp[j + 1] = tmp[j]
                    j--
                }
                tmp[j + 1] = v
            }
            return tmp[n / 2]
        }
    }
}
