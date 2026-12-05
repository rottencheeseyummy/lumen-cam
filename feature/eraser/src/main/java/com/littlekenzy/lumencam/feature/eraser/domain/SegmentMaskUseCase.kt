package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Generates selection masks from taps (MobileSAM / colour-boundary region), brush strokes
 * (with edge snapping), or detected regions (including automatic shadow + footprint expansion
 * when removing people).
 */
class SegmentMaskUseCase(
    private val segmenter: LiteRtSegmenter,
) {
    /** Tap-to-select any object at normalised `(normX, normY)` in `[0..1]`. */
    suspend fun fromTap(
        bitmap: Bitmap,
        normX: Float,
        normY: Float,
        maskW: Int,
        maskH: Int,
        allowPromptableSam: Boolean,
    ): ByteArray = withContext(Dispatchers.Default) {
        segmenter.segmentAtPoint(bitmap, normX, normY, maskW, maskH, allowPromptableSam)
    }

    /** Refines a coarse user brush mask to snap cleanly to nearby object edges. */
    suspend fun snapBrushMaskToEdges(
        bitmap: Bitmap,
        mask: ByteArray,
        maskW: Int,
        maskH: Int,
        radius: Int = 4,
    ): ByteArray = withContext(Dispatchers.Default) {
        val scaled = Bitmap.createScaledBitmap(bitmap, maskW, maskH, true)
        val px = IntArray(maskW * maskH)
        scaled.getPixels(px, 0, maskW, 0, 0, maskW, maskH)
        if (scaled !== bitmap) scaled.recycle()
        val copy = mask.copyOf()
        NativeEraserBridge.edgeSnapMask(px, copy, maskW, maskH, radius)
        copy
    }

    /** Converts a list of selected [DetectedRegion]s into one unified soft mask. */
    fun fromRegions(
        regions: List<DetectedRegion>,
        maskW: Int,
        maskH: Int,
        includePersonShadows: Boolean = true,
    ): ByteArray {
        var combined = MaskEngine.createEmpty(maskW, maskH)
        for (r in regions) {
            if (!r.selected) continue
            val regionMask = if (r.mask != null && r.maskWidth > 0 && r.maskHeight > 0) {
                MaskEngine.resize(r.mask, r.maskWidth, r.maskHeight, maskW, maskH)
            } else if (r.category == DetectionCategory.WIRE && r.wirePoints.size >= 2) {
                val m = MaskEngine.createEmpty(maskW, maskH)
                for (i in 0 until r.wirePoints.lastIndex) {
                    val (x0, y0) = r.wirePoints[i]
                    val (x1, y1) = r.wirePoints[i + 1]
                    MaskEngine.paintStroke(m, maskW, maskH, x0 * maskW, y0 * maskH, x1 * maskW, y1 * maskH, radiusPx = 4f, hardness = 0.85f)
                }
                m
            } else {
                val m = MaskEngine.createEmpty(maskW, maskH)
                MaskEngine.fillRect(m, maskW, maskH, r.left, r.top, r.right, r.bottom)
                m
            }

            val expanded = if (includePersonShadows &&
                (r.category == DetectionCategory.BACKGROUND_PERSON || r.category == DetectionCategory.MAIN_SUBJECT)
            ) {
                MaskEngine.expandShadowAndFootprint(regionMask, maskW, maskH)
            } else {
                regionMask
            }
            combined = MaskEngine.union(combined, expanded)
        }
        return MaskEngine.feather(MaskEngine.dilate(combined, maskW, maskH, 2), maskW, maskH, 2)
    }
}
