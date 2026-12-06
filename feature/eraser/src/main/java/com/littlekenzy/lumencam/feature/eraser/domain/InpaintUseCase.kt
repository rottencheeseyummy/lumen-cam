package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtInpainter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Production Context-Aware Generative Inpainting Engine:
 *
 * Unlike naive fixed-grid tiling (which cuts large objects across tiles and starves the neural
 * network of surrounding background context), this engine mirrors Google Pixel Magic Eraser &
 * Photoshop Content-Aware Fill:
 *  1. **Crisp Halo-Free Masking:** Binarises the user's brush/tap mask (`>= 48 -> 255`) so soft
 *     brush falloff NEVER ghosts the original object back on top of the fill, then dilates outward
 *     by `8..28 px` to swallow anti-aliased rims and edge shadows completely.
 *  2. **Per-Cluster Context Square Crops (`2.8×` object size):** Finds connected object clusters
 *     and extracts a generous square window around each cluster so 65–85% of MI-GAN's `512×512`
 *     receptive field sees surrounding walls, floor, sky, and perspective geometry.
 *  3. **True Neural Variations ("Try again"):** Jitters context framing & optional horizontal flip
 *     so MI-GAN generates genuine new AI reconstructions on every variation tap.
 *  4. **Seamless Tone + Sensor Micro-Grain Matching:** Matches boundary ring colour bias and local
 *     high-frequency luminance grain so upscaled neural fills blend invisibly into crisp 12 MP photos,
 *     composited with a tight background-only feathered seam.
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
        val engineLabel: String = "PatchMatch",
    )

    private data class ClusterBox(val left: Int, val top: Int, val right: Int, val bottom: Int)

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
        val resizedMask = MaskEngine.resize(mask, maskW, maskH, w, h)

        // 1. Binarise mask so soft brush strokes NEVER leave ghosted remnants of the object!
        val binaryMask = ByteArray(w * h) { i ->
            if ((resizedMask[i].toInt() and 0xFF) >= 48) 255.toByte() else 0
        }
        val bbox = MaskEngine.boundingBoxPx(binaryMask, w, h)
        if (bbox == null) {
            onProgress(1f)
            return@withContext InpaintResult(
                bitmap = source.copy(Bitmap.Config.ARGB_8888, true),
                quality = FillQualityReport(true, 0f, 1f, 0f),
                usedMlModel = false,
                usedCloud = false,
                elapsedMs = System.currentTimeMillis() - t0,
                engineLabel = "None",
            )
        }

        // 2. Dilate outward to swallow object anti-aliased fringe & edge shadows cleanly
        val objSpan = max(bbox[2] - bbox[0] + 1, bbox[3] - bbox[1] + 1)
        val dilatePx = if (thinWireMode) {
            2
        } else {
            val baseDilate = (objSpan * 0.022f).toInt().coerceIn(7, 24)
            baseDilate + ((variationSeed - 1) % 3) * 3
        }
        val dilatedMask = MaskEngine.dilate(binaryMask, w, h, radiusPx = dilatePx)
        // Outer feather lives OUTSIDE the object edge (tight 3-5 px pure-background seam)
        val featherPx = if (thinWireMode) 1 else (dilatePx / 3).coerceIn(3, 6)
        val compositeMask = MaskEngine.feather(
            MaskEngine.dilate(dilatedMask, w, h, radiusPx = featherPx),
            w, h,
            radiusPx = featherPx,
        )
        // Guarantee 100% opaque replacement (255) everywhere inside the core dilated object mask!
        for (i in dilatedMask.indices) {
            if ((dilatedMask[i].toInt() and 0xFF) >= 128) compositeMask[i] = 255.toByte()
        }

        // Optional cloud path: strictly off unless user toggled Cloud Enhancement + accepted consent
        if (allowCloud && cloudService.isConfigured) {
            val cloudRes = cloudService.inpaintHighRes(source, compositeMask, w, h, variationSeed)
            cloudRes.getOrNull()?.let { cloudBmp ->
                val before = IntArray(w * h).also { source.getPixels(it, 0, w, 0, 0, w, h) }
                val after = IntArray(w * h).also { cloudBmp.getPixels(it, 0, w, 0, 0, w, h) }
                val report = MaskEngine.evaluateFillQuality(before, after, compositeMask, w, h)
                onProgress(1f)
                return@withContext InpaintResult(
                    bitmap = cloudBmp,
                    quality = report,
                    usedMlModel = true,
                    usedCloud = true,
                    elapsedMs = System.currentTimeMillis() - t0,
                    engineLabel = "Cloud AI",
                )
            }
        }

        val basePixels = IntArray(w * h)
        source.getPixels(basePixels, 0, w, 0, 0, w, h)

        // Wire mode uses fast directional sky-gradient interpolation in tiles
        if (thinWireMode) {
            val tiles = TileEngine.computeTiles(w, h, compositeMask, tileSize = budget.tileSize, overlapPx = 64)
                .filter { it.hasMaskPixels }
            val processed = ArrayList<Pair<TileSpec, IntArray>>(tiles.size)
            tiles.forEachIndexed { idx, tile ->
                val tilePx = TileEngine.extractPixels(basePixels, w, tile)
                val tileM = TileEngine.extractMask(compositeMask, w, tile)
                NativeEraserBridge.thinWireInpaint(tilePx, tileM, tile.width, tile.height)
                processed += tile to tilePx
                onProgress((idx + 1).toFloat() / tiles.size.coerceAtLeast(1))
            }
            val merged = TileEngine.mergeTiles(basePixels, w, h, compositeMask, processed, overlapPx = 64)
            val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { setPixels(merged, 0, w, 0, 0, w, h) }
            val quality = MaskEngine.evaluateFillQuality(basePixels, merged, compositeMask, w, h)
            return@withContext InpaintResult(outBmp, quality, usedMlModel = false, usedCloud = false, elapsedMs = System.currentTimeMillis() - t0, engineLabel = "Wire Gradient Fill")
        }

        // 3. Connected-component object clustering so each removed object gets a full rich context window!
        val clusters = findObjectClusters(dilatedMask, w, h)
        val workingPixels = basePixels.copyOf()
        var usedMl = false
        var engineLabel = "Multi-Scale PatchMatch"

        clusters.forEachIndexed { idx, cluster ->
            val crop = buildContextCrop(cluster, w, h, variationSeed)
            val cropPx = TileEngine.extractPixels(workingPixels, w, crop)
            val cropHardMask = TileEngine.extractMask(dilatedMask, w, crop)
            val cropSoftMask = TileEngine.extractMask(compositeMask, w, crop)

            val mirrorFlip = (variationSeed % 2 == 0)
            val mlOut = if (liteRtInpainter.isModelInstalled) {
                liteRtInpainter.inpaintTile(
                    tilePixels = cropPx,
                    tileMask = cropHardMask,
                    tileW = crop.width,
                    tileH = crop.height,
                    mirrorHorizontal = mirrorFlip,
                )
            } else null

            val filledCrop = if (mlOut != null) {
                usedMl = true
                engineLabel = liteRtInpainter.activeBackendLabel
                // Match boundary tone & subtle sensor micro-grain so upscaled 512px neural fill looks crisp at 12 MP
                matchBoundaryToneAndGrain(
                    original = cropPx,
                    generated = mlOut,
                    hardMask = cropHardMask,
                    w = crop.width,
                    h = crop.height,
                    seed = variationSeed * 31 + idx,
                )
                mlOut
            } else {
                // Offline multi-scale C++ PatchMatch fallback (capped at 768px for crisp & fast results)
                runOfflineContextPatchMatch(cropPx, cropHardMask, crop.width, crop.height, variationSeed)
            }

            // Composite cleanly into full-res working canvas using the background-feathered mask
            for (y in 0 until crop.height) {
                val fullRow = (crop.top + y) * w + crop.left
                val cropRow = y * crop.width
                for (x in 0 until crop.width) {
                    val m = cropSoftMask[cropRow + x].toInt() and 0xFF
                    if (m == 0) continue
                    val fIdx = fullRow + x
                    val genC = filledCrop[cropRow + x]
                    if (m >= 250) {
                        workingPixels[fIdx] = genC
                    } else {
                        val a = m / 255f
                        val o = workingPixels[fIdx]
                        val r = (((o shr 16) and 0xFF) * (1f - a) + ((genC shr 16) and 0xFF) * a).toInt().coerceIn(0, 255)
                        val g = (((o shr 8) and 0xFF) * (1f - a) + ((genC shr 8) and 0xFF) * a).toInt().coerceIn(0, 255)
                        val b = ((o and 0xFF) * (1f - a) + (genC and 0xFF) * a).toInt().coerceIn(0, 255)
                        workingPixels[fIdx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            onProgress((idx + 1).toFloat() / clusters.size.coerceAtLeast(1))
        }

        val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        outBmp.setPixels(workingPixels, 0, w, 0, 0, w, h)

        val quality = MaskEngine.evaluateFillQuality(basePixels, workingPixels, compositeMask, w, h)
        InpaintResult(
            bitmap = outBmp,
            quality = quality,
            usedMlModel = usedMl,
            usedCloud = false,
            elapsedMs = System.currentTimeMillis() - t0,
            engineLabel = engineLabel,
        )
    }

    /**
     * Builds a generous square context crop (`~2.8×` the object span, min `512px`) so MI-GAN sees
     * 65–85% clean surrounding scene around the erased object.
     */
    private fun buildContextCrop(cluster: ClusterBox, imgW: Int, imgH: Int, variationSeed: Int): TileSpec {
        val bw = cluster.right - cluster.left + 1
        val bh = cluster.bottom - cluster.top + 1
        val scaleFactor = when ((variationSeed - 1) % 3) {
            1 -> 3.15f
            2 -> 2.50f
            else -> 2.85f
        }
        val desiredSide = max(512, (max(bw, bh) * scaleFactor).toInt())
        val cropW = min(imgW, desiredSide)
        val cropH = min(imgH, desiredSide)

        // Slight jitter on "Try again" so MI-GAN sees a fresh spatial alignment
        val jitterFrac = when ((variationSeed - 1) % 4) {
            1 -> 0.05f
            2 -> -0.05f
            3 -> 0.03f
            else -> 0f
        }
        val cx = (cluster.left + cluster.right) / 2 + (bw * jitterFrac).toInt()
        val cy = (cluster.top + cluster.bottom) / 2 - (bh * jitterFrac).toInt()
        val left = (cx - cropW / 2).coerceIn(0, (imgW - cropW).coerceAtLeast(0))
        val top = (cy - cropH / 2).coerceIn(0, (imgH - cropH).coerceAtLeast(0))
        return TileSpec(left, top, cropW, cropH, hasMaskPixels = true)
    }

    /**
     * Finds connected masked object clusters on a fast coarse grid so distant erased objects each
     * receive their own crisp `512×512` context crop rather than stretching one crop across the whole photo.
     */
    private fun findObjectClusters(mask: ByteArray, w: Int, h: Int): List<ClusterBox> {
        val gw = 96
        val gh = (gw * h / w.coerceAtLeast(1)).coerceIn(32, 96)
        val grid = BooleanArray(gw * gh)
        for (gy in 0 until gh) {
            val y0 = gy * h / gh
            val y1 = ((gy + 1) * h / gh).coerceAtMost(h)
            for (gx in 0 until gw) {
                val x0 = gx * w / gw
                val x1 = ((gx + 1) * w / gw).coerceAtMost(w)
                var hit = false
                outer@ for (y in y0 until y1 step max(1, (y1 - y0) / 3)) {
                    val row = y * w
                    for (x in x0 until x1 step max(1, (x1 - x0) / 3)) {
                        if ((mask[row + x].toInt() and 0xFF) >= 128) {
                            hit = true; break@outer
                        }
                    }
                }
                grid[gy * gw + gx] = hit
            }
        }

        val visited = BooleanArray(gw * gh)
        val queue = IntArray(gw * gh)
        val rawBoxes = ArrayList<ClusterBox>()
        val dx = intArrayOf(-1, 1, 0, 0, -1, 1, -1, 1)
        val dy = intArrayOf(0, 0, -1, 1, -1, -1, 1, 1)

        for (i in grid.indices) {
            if (!grid[i] || visited[i]) continue
            var head = 0; var tail = 0
            queue[tail++] = i; visited[i] = true
            var minGx = gw; var minGy = gh; var maxGx = 0; var maxGy = 0
            while (head < tail) {
                val cur = queue[head++]
                val cx = cur % gw; val cy = cur / gw
                if (cx < minGx) minGx = cx; if (cx > maxGx) maxGx = cx
                if (cy < minGy) minGy = cy; if (cy > maxGy) maxGy = cy
                for (k in 0 until 8) {
                    val nx = cx + dx[k]; val ny = cy + dy[k]
                    if (nx in 0 until gw && ny in 0 until gh) {
                        val nIdx = ny * gw + nx
                        if (grid[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }
            val l = (minGx * w / gw).coerceIn(0, w - 1)
            val t = (minGy * h / gh).coerceIn(0, h - 1)
            val r = (((maxGx + 1) * w / gw) + 2).coerceIn(l, w - 1)
            val b = (((maxGy + 1) * h / gh) + 2).coerceIn(t, h - 1)
            rawBoxes += ClusterBox(l, t, r, b)
        }

        if (rawBoxes.isEmpty()) {
            val bb = MaskEngine.boundingBoxPx(mask, w, h) ?: return emptyList()
            return listOf(ClusterBox(bb[0], bb[1], bb[2], bb[3]))
        }

        // Merge clusters that are close together so nearby strokes share one coherent fill
        val mergeMargin = max(w, h) / 14
        val merged = rawBoxes.toMutableList()
        var changed = true
        while (changed && merged.size > 1) {
            changed = false
            outer@ for (i in 0 until merged.size) {
                for (j in i + 1 until merged.size) {
                    val a = merged[i]; val b = merged[j]
                    val near = a.left - mergeMargin <= b.right && a.right + mergeMargin >= b.left &&
                        a.top - mergeMargin <= b.bottom && a.bottom + mergeMargin >= b.top
                    if (near) {
                        merged[i] = ClusterBox(min(a.left, b.left), min(a.top, b.top), max(a.right, b.right), max(a.bottom, b.bottom))
                        merged.removeAt(j)
                        changed = true
                        break@outer
                    }
                }
            }
        }
        return merged
    }

    /**
     * Aligns boundary-ring colour/brightness bias and injects matching sensor micro-grain
     * so upscaled `512×512` neural patches blend seamlessly into crisp 12 MP photos.
     */
    private fun matchBoundaryToneAndGrain(
        original: IntArray,
        generated: IntArray,
        hardMask: ByteArray,
        w: Int,
        h: Int,
        seed: Int,
    ) {
        val outerRing = MaskEngine.subtract(MaskEngine.dilate(hardMask, w, h, radiusPx = 10), hardMask)
        var dR = 0.0; var dG = 0.0; var dB = 0.0; var ringCnt = 0
        var hfSqSum = 0.0; var hfCnt = 0

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                if ((outerRing[idx].toInt() and 0xFF) < 128) continue
                val o = original[idx]
                val g = generated[idx]
                dR += ((o shr 16) and 0xFF) - ((g shr 16) and 0xFF)
                dG += ((o shr 8) and 0xFF) - ((g shr 8) and 0xFF)
                dB += (o and 0xFF) - (g and 0xFF)
                ringCnt++

                // Measure local high-frequency sensor grain on the clean original ring
                val lC = ((o shr 16) and 0xFF) * 0.3f + ((o shr 8) and 0xFF) * 0.59f + (o and 0xFF) * 0.11f
                val oL = original[idx - 1]; val oR = original[idx + 1]
                val oU = original[idx - w]; val oD = original[idx + w]
                val lAvg = ((((oL shr 16) and 0xFF) + ((oR shr 16) and 0xFF) + ((oU shr 16) and 0xFF) + ((oD shr 16) and 0xFF)) * 0.075f +
                    (((oL shr 8) and 0xFF) + ((oR shr 8) and 0xFF) + ((oU shr 8) and 0xFF) + ((oD shr 8) and 0xFF)) * 0.1475f +
                    ((oL and 0xFF) + (oR and 0xFF) + (oU and 0xFF) + (oD and 0xFF)) * 0.0275f)
                val diff = lC - lAvg
                if (kotlin.math.abs(diff) < 16f) { // ignore strong structural edges, measure fine grain only
                    hfSqSum += diff * diff
                    hfCnt++
                }
            }
        }
        if (ringCnt < 16) return
        val corrR = (dR / ringCnt).toFloat().coerceIn(-18f, 18f) * 0.65f
        val corrG = (dG / ringCnt).toFloat().coerceIn(-18f, 18f) * 0.65f
        val corrB = (dB / ringCnt).toFloat().coerceIn(-18f, 18f) * 0.65f
        val grainStd = if (hfCnt > 32) sqrt(hfSqSum / hfCnt).toFloat().coerceIn(0f, 5.5f) * 0.55f else 0f

        var rng = (seed * 0x9E3779B9L).toInt()
        if (rng == 0) rng = 0x13579BDF
        for (i in generated.indices) {
            if ((hardMask[i].toInt() and 0xFF) < 32) continue
            val c = generated[i]
            var noise = 0f
            if (grainStd > 0.4f) {
                rng = rng xor (rng shl 13); rng = rng xor (rng ushr 17); rng = rng xor (rng shl 5)
                val u1 = ((rng and 0xFFFF) / 65535f) - 0.5f
                rng = rng xor (rng shl 13); rng = rng xor (rng ushr 17); rng = rng xor (rng shl 5)
                val u2 = ((rng and 0xFFFF) / 65535f) - 0.5f
                noise = (u1 + u2) * grainStd
            }
            val r = (((c shr 16) and 0xFF) + corrR + noise).toInt().coerceIn(0, 255)
            val g = (((c shr 8) and 0xFF) + corrG + noise).toInt().coerceIn(0, 255)
            val b = ((c and 0xFF) + corrB + noise).toInt().coerceIn(0, 255)
            generated[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    /** Offline fallback: caps huge crops to 640px for fast multi-scale C++ PatchMatch, then rescales cleanly. */
    private fun runOfflineContextPatchMatch(
        cropPx: IntArray,
        cropMask: ByteArray,
        cw: Int,
        ch: Int,
        seed: Int,
    ): IntArray {
        val maxWork = 640
        if (max(cw, ch) <= maxWork) {
            val copy = cropPx.copyOf()
            NativeEraserBridge.patchMatchInpaint(copy, cropMask, cw, ch, seed = seed, patchRadius = 4)
            return copy
        }
        val scale = maxWork.toFloat() / max(cw, ch)
        val ww = (cw * scale).toInt().coerceAtLeast(64)
        val wh = (ch * scale).toInt().coerceAtLeast(64)
        val srcBmp = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888).apply { setPixels(cropPx, 0, cw, 0, 0, cw, ch) }
        val smallBmp = Bitmap.createScaledBitmap(srcBmp, ww, wh, true)
        srcBmp.recycle()
        val smallPx = IntArray(ww * wh).also { smallBmp.getPixels(it, 0, ww, 0, 0, ww, wh) }
        smallBmp.recycle()
        val smallMask = MaskEngine.resize(cropMask, cw, ch, ww, wh)
        NativeEraserBridge.patchMatchInpaint(smallPx, smallMask, ww, wh, seed = seed, patchRadius = 4)

        val filledSmall = Bitmap.createBitmap(ww, wh, Bitmap.Config.ARGB_8888).apply { setPixels(smallPx, 0, ww, 0, 0, ww, wh) }
        val upBmp = Bitmap.createScaledBitmap(filledSmall, cw, ch, true)
        filledSmall.recycle()
        val out = IntArray(cw * ch).also { upBmp.getPixels(it, 0, cw, 0, 0, cw, ch) }
        upBmp.recycle()
        matchBoundaryToneAndGrain(cropPx, out, cropMask, cw, ch, seed)
        return out
    }
}
