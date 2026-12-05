package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtInpainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Tiled on-device inpainting engine (Sections 2, 3, 5, 12):
 *  - Splits large photos into overlapping `512×512` or `1024×1024` tiles (memory-safe on 12–48 MP)
 *  - Runs LiteRT LaMa/MI-GAN when downloaded, with automatic native C++ NEON PatchMatch fallback
 *  - Supports thin-structure sky-gradient inpainting mode for wires/cables
 *  - Supports optional consent-gated [CloudInpaintService] for low-end devices when enabled
 *  - Runs automated post-fill quality checks (seam jump, blur ratio, color shift)
 */
class InpaintUseCase(
    private val liteRtInpainter: LiteRtInpainter,
    private val cloudService: CloudInpaintService,
) {
    data class InpaintResult(
        val bitmap: Bitmap,
        val quality: FillQualityReport,
        val usedMlModel: Boolean,
        val usedCloud: Boolean,
        val elapsedMs: Long,
    )

    suspend operator fun invoke(
        source: Bitmap,
        mask: ByteArray,
        maskW: Int,
        maskH: Int,
        budget: EraserTierBudget,
        thinWireMode: Boolean = false,
        variationSeed: Int = 1,
        allowCloud: Boolean = false,
        onProgress: (Float) -> Unit = {},
    ): InpaintResult = withContext(Dispatchers.Default) {
        val t0 = System.currentTimeMillis()
        val w = source.width
        val h = source.height
        val fullMask = MaskEngine.resize(mask, maskW, maskH, w, h)
        val softMask = MaskEngine.feather(fullMask, w, h, if (thinWireMode) 1 else 3)

        // Optional cloud path: strictly off unless user toggled Cloud Enhancement + accepted consent
        if (allowCloud && cloudService.isConfigured) {
            val cloudRes = cloudService.inpaintHighRes(source, softMask, w, h, variationSeed)
            cloudRes.getOrNull()?.let { cloudBmp ->
                val before = IntArray(w * h).also { source.getPixels(it, 0, w, 0, 0, w, h) }
                val after = IntArray(w * h).also { cloudBmp.getPixels(it, 0, w, 0, 0, w, h) }
                val report = MaskEngine.evaluateFillQuality(before, after, softMask, w, h)
                onProgress(1f)
                return@withContext InpaintResult(cloudBmp, report, usedMlModel = true, usedCloud = true, elapsedMs = System.currentTimeMillis() - t0)
            }
        }

        val basePixels = IntArray(w * h)
        source.getPixels(basePixels, 0, w, 0, 0, w, h)

        val tiles = TileEngine.computeTiles(w, h, softMask, tileSize = budget.tileSize, overlapPx = 64)
            .filter { it.hasMaskPixels }

        if (tiles.isEmpty()) {
            onProgress(1f)
            return@withContext InpaintResult(
                bitmap = source.copy(Bitmap.Config.ARGB_8888, true),
                quality = FillQualityReport(true, 0f, 1f, 0f),
                usedMlModel = false,
                usedCloud = false,
                elapsedMs = System.currentTimeMillis() - t0,
            )
        }

        var usedMl = false
        val processed = ArrayList<Pair<TileSpec, IntArray>>(tiles.size)
        tiles.forEachIndexed { idx, tile ->
            val tilePx = TileEngine.extractPixels(basePixels, w, tile)
            val tileM = TileEngine.extractMask(softMask, w, tile)
            if (thinWireMode) {
                NativeEraserBridge.thinWireInpaint(tilePx, tileM, tile.width, tile.height)
            } else {
                val mlOut = if (variationSeed == 1 && liteRtInpainter.isModelInstalled) {
                    liteRtInpainter.inpaintTile(tilePx, tileM, tile.width, tile.height)
                } else null
                if (mlOut != null) {
                    usedMl = true
                    mlOut.copyInto(tilePx)
                } else {
                    NativeEraserBridge.patchMatchInpaint(tilePx, tileM, tile.width, tile.height, seed = variationSeed, patchRadius = 3)
                }
            }
            processed += tile to tilePx
            onProgress((idx + 1).toFloat() / tiles.size)
        }

        val merged = TileEngine.mergeTiles(basePixels, w, h, softMask, processed, overlapPx = 64)
        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBmp.setPixels(merged, 0, w, 0, 0, w, h)

        val quality = MaskEngine.evaluateFillQuality(basePixels, merged, softMask, w, h)
        InpaintResult(
            bitmap = outBmp,
            quality = quality,
            usedMlModel = usedMl,
            usedCloud = false,
            elapsedMs = System.currentTimeMillis() - t0,
        )
    }
}
