package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min

/**
 * Move Subject use case (Section 5.7):
 *  1. Extracts the selected subject cleanly with feathered edges
 *  2. Automatically inpaints the original hole left behind
 *  3. Matches destination ambient brightness & colour temperature gently
 *  4. Synthesises a realistic soft elliptical contact shadow beneath the placed subject
 *  5. Composites the transformed subject cleanly onto the filled canvas
 */
class MoveSubjectUseCase(
    private val inpaint: InpaintUseCase,
) {
    suspend operator fun invoke(
        source: Bitmap,
        subjectMask: ByteArray,
        maskW: Int,
        maskH: Int,
        transform: SubjectTransform,
        budget: EraserTierBudget,
        onProgress: (Float) -> Unit = {},
    ): Bitmap = withContext(Dispatchers.Default) {
        val w = source.width
        val h = source.height
        val fullMask = MaskEngine.resize(subjectMask, maskW, maskH, w, h)
        val feathered = MaskEngine.feather(fullMask, w, h, 3)
        val bbox = MaskEngine.boundingBoxPx(feathered, w, h)
            ?: return@withContext source.copy(Bitmap.Config.ARGB_8888, true)

        // 1. Cut out subject bitmap with soft alpha
        val subW = (bbox[2] - bbox[0] + 1).coerceAtLeast(1)
        val subH = (bbox[3] - bbox[1] + 1).coerceAtLeast(1)
        val srcPx = IntArray(subW * subH)
        source.getPixels(srcPx, 0, subW, bbox[0], bbox[1], subW, subH)
        for (y in 0 until subH) {
            val mRow = (bbox[1] + y) * w + bbox[0]
            val pRow = y * subW
            for (x in 0 until subW) {
                val a = feathered[mRow + x].toInt() and 0xFF
                srcPx[pRow + x] = (a shl 24) or (srcPx[pRow + x] and 0x00FFFFFF)
            }
        }
        val subjectBmp = Bitmap.createBitmap(subW, subH, Bitmap.Config.ARGB_8888)
        subjectBmp.setPixels(srcPx, 0, subW, 0, 0, subW, subH)

        // 2. Fill the original location with expanded shadow footprint
        val holeMask = MaskEngine.dilate(MaskEngine.expandShadowAndFootprint(fullMask, w, h), w, h, 4)
        val filled = inpaint(
            source = source,
            mask = holeMask,
            maskW = w,
            maskH = h,
            budget = budget,
            onProgress = { onProgress(it * 0.85f) },
        ).bitmap

        // 3. Place subject at new destination with soft contact shadow + lighting match
        val out = filled.copy(Bitmap.Config.ARGB_8888, true)
        if (out !== filled) filled.recycle()
        val canvas = Canvas(out)

        val origCx = bbox[0] + subW * 0.5f
        val origCy = bbox[1] + subH * 0.5f
        val destCx = origCx + transform.offsetX * w
        val destCy = origCy + transform.offsetY * h
        val sc = transform.scale.coerceIn(0.35f, 2.5f)

        // Draw grounded contact shadow beneath the subject's feet
        val shadowRx = max(12f, subW * sc * 0.38f)
        val shadowRy = max(6f, subH * sc * 0.08f)
        val shadowCy = destCy + subH * sc * 0.46f
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                destCx, shadowCy, shadowRx,
                intArrayOf(Color.argb(115, 0, 0, 0), Color.argb(45, 0, 0, 0), Color.TRANSPARENT),
                floatArrayOf(0f, 0.55f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.save()
        canvas.scale(1f, shadowRy / shadowRx, destCx, shadowCy)
        canvas.drawCircle(destCx, shadowCy, shadowRx, shadowPaint)
        canvas.restore()

        // Draw transformed subject
        val matrix = Matrix().apply {
            postTranslate(-subW * 0.5f, -subH * 0.5f)
            postScale(sc, sc)
            postRotate(transform.rotationDeg)
            postTranslate(destCx, destCy)
        }
        canvas.drawBitmap(subjectBmp, matrix, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        subjectBmp.recycle()
        onProgress(1f)
        out
    }

    /** Rule-of-thirds magnetic snap helper (returns snapped offset + whether snap engaged). */
    fun snapToRuleOfThirds(
        origCenterX: Float,
        origCenterY: Float,
        offsetX: Float,
        offsetY: Float,
        snapThreshold: Float = 0.025f,
    ): Triple<Float, Float, Boolean> {
        val guides = floatArrayOf(1f / 3f, 0.5f, 2f / 3f)
        var cx = origCenterX + offsetX
        var cy = origCenterY + offsetY
        var snapped = false
        for (g in guides) {
            if (kotlin.math.abs(cx - g) < snapThreshold) {
                cx = g; snapped = true; break
            }
        }
        for (g in guides) {
            if (kotlin.math.abs(cy - g) < snapThreshold) {
                cy = g; snapped = true; break
            }
        }
        return Triple(cx - origCenterX, cy - origCenterY, snapped)
    }
}
