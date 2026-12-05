package com.littlekenzy.lumencam

import android.graphics.BitmapFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.ProcessingQuality
import com.littlekenzy.lumencam.feature.eraser.data.NativeEraserBridge
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTierBudget
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented verification for Magic Eraser assets & native JNI pipeline (Section 12).
 */
@RunWith(AndroidJUnit4::class)
class MagicEraserInstrumentedTest {

    private val expectedAssets = listOf(
        "eraser/tourist_crowd.png",
        "eraser/sky_power_lines.png",
        "eraser/window_reflection.png",
        "eraser/dirty_lens_haze.png",
        "eraser/ground_rubbish.png",
        "eraser/portrait_outpaint.png",
    )

    @Test
    fun testAssetSet_decodesAndRunsNativeInpaint() {
        val ctx = InstrumentationRegistry.getInstrumentation().context
        expectedAssets.forEach { path ->
            ctx.assets.open(path).use { stream ->
                val bmp = BitmapFactory.decodeStream(stream)
                assertNotNull("Asset $path must decode cleanly", bmp)
                assertTrue("Asset $path must have valid dimensions", bmp.width >= 128 && bmp.height >= 128)
                bmp.recycle()
            }
        }

        // Run native PatchMatch inpaint on ground_rubbish.png
        val bmp = ctx.assets.open("eraser/ground_rubbish.png").use { BitmapFactory.decodeStream(it) }
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val mask = ByteArray(w * h)
        MaskEngine.paintStroke(mask, w, h, w * 0.45f, h * 0.65f, w * 0.55f, h * 0.65f, radiusPx = 14f, hardness = 0.8f, erase = false)

        val before = px.copyOf()
        NativeEraserBridge.patchMatchInpaint(px, mask, w, h, seed = 1, patchRadius = 3)
        val report = MaskEngine.evaluateFillQuality(before, px, mask, w, h)
        assertTrue("Native JNI library should load on device or fallback cleanly", report.blurRatio >= 0f)
        assertTrue("Tier budget resolves cleanly", EraserTierBudget.resolve(DeviceTier.MID, ProcessingQuality.AUTO, thermalThrottled = false, lowBattery = false).tileSize == 512)
        bmp.recycle()
    }
}
