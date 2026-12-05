package com.littlekenzy.lumencam.feature.eraser

import com.littlekenzy.lumencam.domain.media.EditProvenance
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.domain.media.XmpEditMetadata
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.ProcessingQuality
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTierBudget
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import com.littlekenzy.lumencam.feature.eraser.domain.TileEngine
import com.littlekenzy.lumencam.feature.eraser.ml.LiveLensHazeAnalyzer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class EraserPipelineTest {

    @Test
    fun maskOperations_unionSubtractDilateFeatherAndShadow() {
        val w = 64
        val h = 64
        val a = ByteArray(w * h)
        val b = ByteArray(w * h)
        MaskEngine.paintStroke(a, w, h, 16f, 16f, 32f, 16f, radiusPx = 5f, hardness = 1f, erase = false)
        MaskEngine.paintStroke(b, w, h, 32f, 16f, 48f, 16f, radiusPx = 5f, hardness = 1f, erase = false)

        val merged = MaskEngine.union(a, b)
        assertTrue(MaskEngine.coverageFraction(merged) > 0f)
        val countA = a.count { (it.toInt() and 0xFF) >= 128 }
        val countMerged = merged.count { (it.toInt() and 0xFF) >= 128 }
        assertTrue("Union should expand mask ($countMerged > $countA)", countMerged > countA)

        val subtracted = MaskEngine.subtract(merged, b)
        val countSub = subtracted.count { (it.toInt() and 0xFF) >= 128 }
        assertTrue("Subtract should remove stroke B ($countSub < $countMerged)", countSub < countMerged)

        val dilated = MaskEngine.dilate(a, w, h, radiusPx = 2)
        val countDilated = dilated.count { (it.toInt() and 0xFF) >= 128 }
        assertTrue("Dilate should grow mask ($countDilated > $countA)", countDilated > countA)

        val feathered = MaskEngine.feather(a, w, h, radiusPx = 2)
        val hasIntermediateAlpha = feathered.any { val v = it.toInt() and 0xFF; v in 1..254 }
        assertTrue("Feathering should create smooth transition alphas", hasIntermediateAlpha)

        val shadow = MaskEngine.expandShadowAndFootprint(a, w, h)
        assertTrue("Shadow expansion should cover more pixels below object", shadow.count { (it.toInt() and 0xFF) >= 128 } > countA)
    }

    @Test
    fun tileEngine_splitsLargeCanvasAndMergesSeamlessly() {
        val w = 1200
        val h = 900
        val base = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (0xFF shl 24) or ((x * 255 / w) shl 16) or ((y * 255 / h) shl 8) or 140
        }
        val mask = ByteArray(w * h)
        // Put masked square across tile seam at x=490..540, y=420..470
        for (y in 420 until 470) for (x in 490 until 540) {
            mask[y * w + x] = 255.toByte()
        }

        val tiles = TileEngine.computeTiles(w, h, mask, tileSize = 512, overlapPx = 64)
        assertTrue("Should generate multiple overlapping tiles", tiles.size >= 4)
        val activeTiles = tiles.filter { it.hasMaskPixels }
        assertTrue("Seam-crossing mask should touch >=2 overlapping tiles", activeTiles.size >= 2)

        // Simulate inpainting each active tile with the exact ground truth colour & verify seamless merge
        val processed = activeTiles.map { tile ->
            val tilePx = TileEngine.extractPixels(base, w, tile)
            tile to tilePx
        }
        val merged = TileEngine.mergeTiles(base, w, h, mask, processed, overlapPx = 64)
        var maxDiff = 0
        for (i in base.indices) {
            val dr = abs(((base[i] shr 16) and 0xFF) - ((merged[i] shr 16) and 0xFF))
            val dg = abs(((base[i] shr 8) and 0xFF) - ((merged[i] shr 8) and 0xFF))
            val db = abs((base[i] and 0xFF) - (merged[i] and 0xFF))
            maxDiff = maxOf(maxDiff, dr, dg, db)
        }
        assertTrue("Merged tiles should show zero seam discontinuity (maxDiff=$maxDiff)", maxDiff <= 2)
    }

    @Test
    fun patchMatchAndSpecializedTools_reconstructCleanBackground() {
        val w = 96
        val h = 96
        val bgColor = 0xFF4A90D9.toInt() // sky blue
        val pixels = IntArray(w * h) { bgColor }
        val mask = ByteArray(w * h)
        // Draw a red distraction square in the centre
        for (y in 40 until 56) for (x in 40 until 56) {
            pixels[y * w + x] = 0xFFE53935.toInt()
            mask[y * w + x] = 255.toByte()
        }

        val t0 = System.nanoTime()
        NativeEraserBridge.patchMatchInpaint(pixels, mask, w, h, seed = 1, patchRadius = 3)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertTrue("96x96 fallback inpaint should complete fast (${elapsedMs}ms)", elapsedMs < 3000.0)

        // Verify central pixel is no longer bright red and approximates sky blue
        val center = pixels[48 * w + 48]
        val r = (center shr 16) and 0xFF
        val b = center and 0xFF
        assertTrue("Inpainted centre should match blue sky (r=$r, b=$b)", b > r + 40)

        // Wire removal on horizontal dark wire over blue gradient
        val wirePx = IntArray(w * h) { bgColor }
        val wireMask = ByteArray(w * h)
        for (x in 10 until w - 10) {
            wirePx[30 * w + x] = 0xFF101010.toInt()
            wireMask[30 * w + x] = 255.toByte()
        }
        NativeEraserBridge.thinWireInpaint(wirePx, wireMask, w, h)
        val wireCenter = wirePx[30 * w + 48]
        assertTrue("Wire pixel should be restored to sky blue", (wireCenter and 0xFF) > 180)
    }

    @Test
    fun hazeDetector_triggersAfter2SecondsAndOnlyOncePerSession() {
        val analyzer = LiveLensHazeAnalyzer()
        val hazyBins = IntArray(64)
        // Concentrate histogram in narrow lifted band bins 18..30 (foggy/oily lens signature)
        for (i in 18..30) hazyBins[i] = 100

        assertFalse("Should not warn at t=0", analyzer.onHistogram(hazyBins, nowMs = 1000L))
        assertFalse("Should not warn at t=1500ms", analyzer.onHistogram(hazyBins, nowMs = 2500L))
        assertTrue("Should warn once haze persists >=2s", analyzer.onHistogram(hazyBins, nowMs = 3100L))
        assertFalse("Must warn at most once per session", analyzer.onHistogram(hazyBins, nowMs = 6000L))

        analyzer.resetSession()
        assertFalse(analyzer.onHistogram(hazyBins, nowMs = 7000L))
        assertTrue(analyzer.onHistogram(hazyBins, nowMs = 9500L))
    }

    @Test
    fun tierBudgetsAndXmpMetadata_respectDeviceTiersAndRoundTrip() {
        val low = EraserTierBudget.resolve(DeviceTier.LOW, ProcessingQuality.AUTO, thermalThrottled = false, lowBattery = false)
        val mid = EraserTierBudget.resolve(DeviceTier.MID, ProcessingQuality.AUTO, thermalThrottled = false, lowBattery = false)
        val high = EraserTierBudget.resolve(DeviceTier.HIGH, ProcessingQuality.AUTO, thermalThrottled = false, lowBattery = false)

        assertEquals(512, low.tileSize)
        assertFalse(low.allowPromptableSegmentation)
        assertFalse(low.allowOutpaintMl)

        assertEquals(512, mid.tileSize)
        assertTrue(mid.allowPromptableSegmentation)
        assertEquals(1.25f, mid.maxOutpaintFactor, 0.01f)

        assertEquals(1024, high.tileSize)
        assertEquals(1.5f, high.maxOutpaintFactor, 0.01f)

        // XMP metadata embedding check on a minimal valid JPEG header/EOI
        val tmp = File.createTempFile("lumen_xmp_test", ".jpg")
        try {
            tmp.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xDA.toByte(), 0x00, 0x02, 0xFF.toByte(), 0xD9.toByte()))
            val prov = EditProvenance(
                feature = "Magic Eraser",
                toolsUsed = listOf("MagicEraser", "Inpaint"),
                generatedRegions = listOf(GeneratedRegionMeta("inpaint", 0.2f, 0.3f, 0.4f, 0.5f)),
                modelSummary = "On-device LaMa / PatchMatch",
            )
            XmpEditMetadata.writeJpegXmp(tmp, prov)
            val content = tmp.readBytes().decodeToString()
            assertTrue("XMP should contain LumenCam provenance", content.contains("LumenCam"))
            assertTrue("XMP should record AI generated region", content.contains("inpaint"))
            assertNotNull(tmp.length())
        } finally {
            tmp.delete()
        }
    }
}
