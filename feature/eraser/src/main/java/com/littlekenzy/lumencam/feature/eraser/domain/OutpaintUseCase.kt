package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Expand Background (Outpainting) use case (Section 5.6):
 *  - Supports aspect presets (`1:1`, `4:5`, `9:16`, `16:9`) or free drag padding
 *  - Enforces device-tier expansion caps (`Low: basic mirror+blur`, `Mid: 1.25×`, `High: 1.5×`)
 *  - Generates up to 3 variations users can swipe between
 *  - Marks generated padding bands in edit history metadata
 */
class OutpaintUseCase(
    private val inpaint: InpaintUseCase,
) {
    data class OutpaintResult(
        val variations: List<Bitmap>,
        val isBasicFallback: Boolean,
        val generatedRegions: List<GeneratedRegionMeta>,
    )

    fun paddingForPreset(width: Int, height: Int, preset: OutpaintPreset, maxFactor: Float): OutpaintPadding {
        val target = preset.targetAspect ?: return OutpaintPadding(0.10f, 0.10f, 0.10f, 0.10f)
        val cur = width.toFloat() / height.coerceAtLeast(1)
        val maxExtra = (maxFactor - 1f).coerceIn(0.05f, 0.5f)
        return if (target > cur) {
            val need = ((target / cur) - 1f).coerceIn(0f, maxExtra)
            OutpaintPadding(leftFrac = need * 0.5f, rightFrac = need * 0.5f)
        } else {
            val need = ((cur / target) - 1f).coerceIn(0f, maxExtra)
            OutpaintPadding(topFrac = need * 0.5f, bottomFrac = need * 0.5f)
        }
    }

    suspend operator fun invoke(
        source: Bitmap,
        padding: OutpaintPadding,
        budget: EraserTierBudget,
        variationCount: Int = 3,
        allowCloud: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): OutpaintResult = withContext(Dispatchers.Default) {
        val maxAdd = (budget.maxOutpaintFactor - 1f).coerceIn(0.05f, 0.5f)
        val lFrac = padding.leftFrac.coerceIn(0f, maxAdd)
        val rFrac = padding.rightFrac.coerceIn(0f, maxAdd)
        val tFrac = padding.topFrac.coerceIn(0f, maxAdd)
        val bFrac = padding.bottomFrac.coerceIn(0f, maxAdd)

        val padL = (source.width * lFrac).roundToInt()
        val padR = (source.width * rFrac).roundToInt()
        val padT = (source.height * tFrac).roundToInt()
        val padB = (source.height * bFrac).roundToInt()
        val newW = (source.width + padL + padR).coerceAtMost(budget.maxWorkingLongEdge)
        val newH = (source.height + padT + padB).coerceAtMost(budget.maxWorkingLongEdge)
        val scaleX = newW.toFloat() / (source.width + padL + padR).coerceAtLeast(1)
        val scaleY = newH.toFloat() / (source.height + padT + padB).coerceAtLeast(1)
        val s = min(scaleX, scaleY)
        val drawW = (source.width * s).roundToInt().coerceAtLeast(1)
        val drawH = (source.height * s).roundToInt().coerceAtLeast(1)
        val offX = (padL * s).roundToInt()
        val offY = (padT * s).roundToInt()

        // Create mirror-padded base canvas + mask covering added border strips
        val canvasBmp = Bitmap.createBitmap(newW, newH, Bitmap.Config.ARGB_8888)
        val srcScaled = if (drawW != source.width || drawH != source.height) {
            Bitmap.createScaledBitmap(source, drawW, drawH, true)
        } else source
        Canvas(canvasBmp).drawBitmap(srcScaled, offX.toFloat(), offY.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))

        // Populate padded border with reflected edge pixels (also serves as Low-tier basic fallback)
        val px = IntArray(newW * newH)
        canvasBmp.getPixels(px, 0, newW, 0, 0, newW, newH)
        val mask = ByteArray(newW * newH)
        for (y in 0 until newH) {
            val sy = reflectIndex(y - offY, drawH) + offY
            for (x in 0 until newW) {
                val inside = x in offX until (offX + drawW) && y in offY until (offY + drawH)
                if (!inside) {
                    val sx = reflectIndex(x - offX, drawW) + offX
                    px[y * newW + x] = px[sy * newW + sx]
                    mask[y * newW + x] = 255.toByte()
                }
            }
        }
        canvasBmp.setPixels(px, 0, newW, 0, 0, newW, newH)
        if (srcScaled !== source) srcScaled.recycle()

        val regions = buildList {
            if (offX > 0) add(GeneratedRegionMeta("Expand", 0f, 0f, offX.toFloat() / newW, 1f))
            if (offX + drawW < newW) add(GeneratedRegionMeta("Expand", (offX + drawW).toFloat() / newW, 0f, 1f, 1f))
            if (offY > 0) add(GeneratedRegionMeta("Expand", 0f, 0f, 1f, offY.toFloat() / newH))
            if (offY + drawH < newH) add(GeneratedRegionMeta("Expand", 0f, (offY + drawH).toFloat() / newH, 1f, 1f))
        }

        // Low tier: basic mirror + subtle blur edge fill (clearly labelled as basic)
        if (!budget.allowOutpaintMl) {
            onProgress(1f)
            return@withContext OutpaintResult(
                variations = listOf(canvasBmp),
                isBasicFallback = true,
                generatedRegions = regions,
            )
        }

        // Mid / High tier: run tiled inpainting across up to 3 seeds for swipeable variations
        val count = variationCount.coerceIn(1, 3)
        val variants = ArrayList<Bitmap>(count)
        for (v in 1..count) {
            val res = inpaint(
                source = canvasBmp,
                mask = mask,
                maskW = newW,
                maskH = newH,
                budget = budget,
                thinWireMode = false,
                variationSeed = v * 17 + 3,
                allowCloud = allowCloud,
                onProgress = { p -> onProgress(((v - 1) + p) / count) },
            )
            variants += res.bitmap
        }
        canvasBmp.recycle()
        OutpaintResult(variations = variants, isBasicFallback = false, generatedRegions = regions)
    }

    private fun reflectIndex(idx: Int, size: Int): Int {
        if (size <= 1) return 0
        var v = idx
        while (v < 0 || v >= size) {
            v = if (v < 0) -v else 2 * size - 2 - v
        }
        return v.coerceIn(0, size - 1)
    }
}
