package com.littlekenzy.lumencam.feature.cleanshot.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.feature.cleanshot.processing.NativeCleanShotBridge
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTierBudget
import com.littlekenzy.lumencam.feature.eraser.domain.InpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

/**
 * Clean Shot Stage 3: Patch-coherent background fusion, multi-band blending, ghost check,
 * Magic Eraser AI gap filling, and Keep Subject compositing (Section 7).
 */
class FuseBackgroundUseCase(
    private val inpaintUseCase: InpaintUseCase? = null,
) {

    data class PixelFusionOutput(
        val fusedPixels: IntArray,
        val sourceMap: ByteArray,
        val ghostCountFixed: Int,
        val gapPixelCount: Int,
    )

    suspend operator fun invoke(
        alignment: AlignmentOutput,
        motion: MotionAnalysis,
        eraserBudget: EraserTierBudget,
        keepSubjectMasks: List<Pair<Int, ByteArray>> = emptyList(),
        allowCloud: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): CleanShotResult = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val w = alignment.width
        val h = alignment.height

        val pixelFusion = fusePixels(alignment, motion)
        onProgress(0.55f)

        val fusedPx = pixelFusion.fusedPixels
        val sourceMap = pixelFusion.sourceMap

        // Apply any Keep Subject selections (composite cleanly from best frame with feathered alpha)
        for ((frameIdx, subjectMask) in keepSubjectMasks) {
            val donor = alignment.alignedFrames.getOrNull(frameIdx) ?: continue
            compositeSubject(fusedPx, donor, subjectMask, sourceMap, w, h)
        }
        onProgress(0.7f)

        var cleanBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        cleanBitmap.setPixels(fusedPx, 0, w, 0, 0, w, h)

        val aiRegions = ArrayList<GeneratedRegionMeta>()
        // Fill remaining static gaps (occluded in EVERY frame) with Magic Eraser inpainting
        if (pixelFusion.gapPixelCount > 16 && inpaintUseCase != null) {
            val gapMask = ByteArray(w * h) { i -> if (sourceMap[i] == 2.toByte()) 255.toByte() else 0 }
            val bbox = MaskEngine.boundingBoxNormalised(gapMask, w, h)
            val fillResult = inpaintUseCase(
                source = cleanBitmap,
                mask = gapMask,
                maskW = w,
                maskH = h,
                budget = eraserBudget,
                allowCloud = allowCloud,
                onProgress = { p -> onProgress(0.7f + 0.28f * p) },
            )
            cleanBitmap.recycle()
            cleanBitmap = fillResult.bitmap
            if (bbox != null) {
                aiRegions += GeneratedRegionMeta(
                    tool = "clean_shot_gap_fill",
                    left = bbox[0],
                    top = bbox[1],
                    right = bbox[2],
                    bottom = bbox[3],
                )
            }
        }

        val refBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        refBitmap.setPixels(alignment.alignedFrames[alignment.referenceIndex], 0, w, 0, 0, w, h)
        onProgress(1f)

        CleanShotResult(
            cleanBitmap = cleanBitmap,
            referenceBitmap = refBitmap,
            sourceMap = sourceMap,
            width = w,
            height = h,
            usedFramesCount = alignment.alignedFrames.size,
            discardedFramesCount = alignment.discardedCount,
            aiFilledRegions = aiRegions,
            ghostCountFixed = pixelFusion.ghostCountFixed,
            elapsedMs = System.currentTimeMillis() - t0,
            alignedFrames = alignment.alignedFrames,
            referenceIndex = alignment.referenceIndex,
        )
    }

    /**
     * Pure-pixel temporal fusion + ghost detection/repair (runs natively via JNI on device and
     * in pure Kotlin during JVM unit tests).
     */
    fun fusePixels(
        alignment: AlignmentOutput,
        motion: MotionAnalysis,
    ): PixelFusionOutput {
        val w = alignment.width
        val h = alignment.height
        val total = w * h
        val outPixels = IntArray(total)
        val outSource = ByteArray(total)

        NativeCleanShotBridge.fuseBackground(
            frames = alignment.alignedFrames.toTypedArray(),
            personMasks = motion.personMasks.toTypedArray(),
            sharpnessWeights = alignment.sharpnessWeights,
            refIdx = alignment.referenceIndex,
            w = w,
            h = h,
            outPixels = outPixels,
            outSourceMap = outSource,
        )

        // Ghost check pass: detect mid-alpha / double-edge ghost anomalies where fused pixel
        // disagrees strongly with every clean donor pixel at that location, and snap to cleanest donor.
        val ghostsFixed = repairGhosts(
            frames = alignment.alignedFrames,
            masks = motion.personMasks,
            refIdx = alignment.referenceIndex,
            fused = outPixels,
            sourceMap = outSource,
            w = w,
            h = h,
        )

        var gapPixels = 0
        for (i in 0 until total) {
            if (outSource[i] == 2.toByte()) gapPixels++
        }
        return PixelFusionOutput(outPixels, outSource, ghostsFixed, gapPixels)
    }

    /**
     * Re-composites a chosen subject mask from [donorFrame] into [targetPixels] with feathered edges.
     */
    fun compositeSubject(
        targetPixels: IntArray,
        donorFrame: IntArray,
        subjectMask: ByteArray,
        sourceMap: ByteArray,
        w: Int,
        h: Int,
    ) {
        val soft = MaskEngine.feather(subjectMask, w, h, radiusPx = 3)
        for (i in targetPixels.indices) {
            val a = (soft[i].toInt() and 0xFF) / 255f
            if (a <= 0.01f) continue
            val dst = targetPixels[i]
            val src = donorFrame[i]
            val r = (((dst shr 16) and 0xFF) * (1f - a) + ((src shr 16) and 0xFF) * a).toInt().coerceIn(0, 255)
            val g = (((dst shr 8) and 0xFF) * (1f - a) + ((src shr 8) and 0xFF) * a).toInt().coerceIn(0, 255)
            val b = ((dst and 0xFF) * (1f - a) + (src and 0xFF) * a).toInt().coerceIn(0, 255)
            targetPixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            if (a > 0.5f) sourceMap[i] = 0
        }
    }

    private fun repairGhosts(
        frames: List<IntArray>,
        masks: List<ByteArray>,
        refIdx: Int,
        fused: IntArray,
        sourceMap: ByteArray,
        w: Int,
        h: Int,
    ): Int {
        if (frames.size < 2) return 0
        var fixedCount = 0
        val patch = 16
        for (py in 0 until h step patch) {
            val y1 = minOf(h, py + patch)
            for (px in 0 until w step patch) {
                val x1 = minOf(w, px + patch)
                var suspicious = 0
                var sampled = 0
                for (y in py until y1 step 2) {
                    val row = y * w
                    for (x in px until x1 step 2) {
                        val idx = row + x
                        if (sourceMap[idx] == 2.toByte()) continue
                        sampled++
                        val fc = fused[idx]
                        val fr = (fc shr 16) and 0xFF
                        val fg = (fc shr 8) and 0xFF
                        val fb = fc and 0xFF
                        var minDist = Int.MAX_VALUE
                        for (f in frames.indices) {
                            if ((masks[f][idx].toInt() and 0xFF) >= 128) continue
                            val c = frames[f][idx]
                            val d = abs(((c shr 16) and 0xFF) - fr) +
                                abs(((c shr 8) and 0xFF) - fg) +
                                abs((c and 0xFF) - fb)
                            if (d < minDist) minDist = d
                        }
                        if (minDist in 64..900) suspicious++
                    }
                }
                if (sampled > 0 && suspicious.toFloat() / sampled > 0.35f) {
                    // Ghost patch detected: replace patch with single most-unoccluded frame
                    val bestFrame = frames.indices.minByOrNull { f ->
                        var occ = 0
                        for (y in py until y1 step 2) for (x in px until x1 step 2) {
                            if ((masks[f][y * w + x].toInt() and 0xFF) >= 128) occ++
                        }
                        occ * 10 + if (f == refIdx) 0 else 1
                    } ?: refIdx
                    val tag: Byte = if (bestFrame == refIdx) 0 else 1
                    for (y in py until y1) {
                        val row = y * w
                        for (x in px until x1) {
                            val idx = row + x
                            fused[idx] = frames[bestFrame][idx]
                            sourceMap[idx] = tag
                        }
                    }
                    fixedCount++
                }
            }
        }
        return fixedCount
    }
}
