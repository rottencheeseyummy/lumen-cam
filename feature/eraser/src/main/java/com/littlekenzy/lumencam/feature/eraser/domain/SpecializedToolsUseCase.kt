package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Specialized computational photography tools for Magic Eraser:
 *  - [removeReflection]: window / glass reflection separation with adjustable strength + honesty check
 *  - [cleanLensSmudges]: dark-channel dehaze + local contrast recovery + glow suppression
 *  - [smartFillEmptyCorners]: detects transparent/empty corners after straightening/rotation and fills them seamlessly
 */
class SpecializedToolsUseCase(
    private val inpaint: InpaintUseCase,
) {
    data class ReflectionResult(
        val bitmap: Bitmap,
        val confidence: Float,
        val lowConfidenceNotice: String?,
    )

    suspend fun removeReflection(source: Bitmap, strength: Float): ReflectionResult = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val px = IntArray(w * h)
        source.getPixels(px, 0, w, 0, 0, w, h)
        val conf = NativeEraserBridge.suppressReflection(px, w, h, strength.coerceIn(0f, 1f))
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        val notice = if (conf < 0.22f) {
            "Glass reflection couldn't be separated cleanly. Try painting the glare manually with Objects."
        } else null
        ReflectionResult(out, conf, notice)
    }

    suspend fun cleanLensSmudges(source: Bitmap, strength: Float): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val px = IntArray(w * h)
        source.getPixels(px, 0, w, 0, 0, w, h)
        NativeEraserBridge.dehazeLens(px, w, h, strength.coerceIn(0f, 1f))
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        out
    }

    /**
     * Rotates/straightens [source] by [angleDeg] and automatically fills the empty triangular
     * corners via [InpaintUseCase] (Section 5.8 Smart Fill).
     */
    suspend fun straightenAndSmartFill(
        source: Bitmap,
        angleDeg: Float,
        budget: EraserTierBudget,
        onProgress: (Float) -> Unit = {},
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val rotated = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(rotated)
        val m = Matrix().apply { postRotate(angleDeg, w * 0.5f, h * 0.5f) }
        canvas.drawBitmap(source, m, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))

        val px = IntArray(w * h)
        rotated.getPixels(px, 0, w, 0, 0, w, h)
        val mask = ByteArray(w * h)
        var emptyCount = 0
        for (i in px.indices) {
            val alpha = (px[i] ushr 24) and 0xFF
            if (alpha < 250) {
                mask[i] = 255.toByte()
                px[i] = (0xFF shl 24)
                emptyCount++
            }
        }
        if (emptyCount == 0) {
            onProgress(1f)
            return@withContext rotated
        }
        rotated.setPixels(px, 0, w, 0, 0, w, h)
        val dilated = MaskEngine.dilate(mask, w, h, 3)
        val filled = inpaint(
            source = rotated,
            mask = dilated,
            maskW = w,
            maskH = h,
            budget = budget,
            onProgress = onProgress,
        ).bitmap
        rotated.recycle()
        filled
    }

    /** Fills any transparent / alpha<250 pixels already present in [source] (one-tap "Fill edges"). */
    suspend fun smartFillTransparentEdges(
        source: Bitmap,
        budget: EraserTierBudget,
        onProgress: (Float) -> Unit = {},
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val px = IntArray(w * h)
        source.getPixels(px, 0, w, 0, 0, w, h)
        val mask = ByteArray(w * h)
        var anyEmpty = false
        for (i in px.indices) {
            if (((px[i] ushr 24) and 0xFF) < 250) {
                mask[i] = 255.toByte()
                anyEmpty = true
            }
        }
        if (!anyEmpty) {
            onProgress(1f)
            return@withContext source.copy(Bitmap.Config.ARGB_8888, true)
        }
        inpaint(source, MaskEngine.dilate(mask, w, h, 2), w, h, budget, onProgress = onProgress).bitmap
    }
}
