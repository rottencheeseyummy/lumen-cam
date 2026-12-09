package com.littlekenzy.lumencam.feature.superres

import com.littlekenzy.lumencam.domain.model.CameraLens
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LensKind
import com.littlekenzy.lumencam.domain.model.ProcessingQuality
import com.littlekenzy.lumencam.domain.model.SuperResZoomMode
import com.littlekenzy.lumencam.feature.superres.domain.SuperResBudget
import com.littlekenzy.lumencam.feature.superres.processing.NativeSuperResBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class SuperResPipelineTest {

    @Test
    fun subPixelHandShakeRecoversHigherPsnrThanBilinearUpscale() {
        val hrW = 160
        val hrH = 120
        val lrW = 80
        val lrH = 60
        val upscale = 2

        val gt = generateHighFreqGroundTruth(hrW, hrH)

        // 8 realistic handheld sub-pixel shifts in LR pixels (includes integer + fractional offsets)
        val shiftsLr = listOf(
            0.00f to 0.00f,
            0.48f to 0.00f,
            0.00f to 0.50f,
            0.50f to 0.48f,
            -0.46f to 0.24f,
            0.25f to -0.46f,
            1.25f to -0.75f,
            -0.75f to 1.25f,
        )

        val burst = shiftsLr.map { (dxLr, dyLr) ->
            downsampleWithBoxPsf(gt, hrW, hrH, lrW, lrH, upscale, dxLr, dyLr)
        }.toTypedArray()

        val outPixels = IntArray(hrW * hrH)
        val outMetrics = FloatArray(5)
        val fused = NativeSuperResBridge.superResolve(
            frames = burst,
            w = lrW,
            h = lrH,
            upscale = upscale,
            digitalZoom = 2.0f,
            outPixels = outPixels,
            outMetrics = outMetrics,
        )

        assertTrue("Expected >= 6 fused frames, got $fused", fused >= 6)
        assertTrue("Expected positive sub-pixel hand-shake shift, got ${outMetrics[2]}", outMetrics[2] > 0.15f)

        val refIdx = outMetrics[0].toInt()
        val (refDxLr, refDyLr) = shiftsLr[refIdx]
        val gtAlignedToRef = IntArray(hrW * hrH) { idx ->
            val hx = idx % hrW
            val hy = idx / hrW
            sampleBilinear(gt, hrW, hrH, hx - refDxLr * upscale, hy - refDyLr * upscale)
        }
        val bilinearRef = upscaleBilinear(burst[refIdx], lrW, lrH, hrW, hrH)

        val psnrSr = computePsnrInterior(outPixels, gtAlignedToRef, hrW, hrH, border = 12)
        val psnrBilinear = computePsnrInterior(bilinearRef, gtAlignedToRef, hrW, hrH, border = 12)

        assertTrue(
            "Super-Res PSNR (${"%.2f".format(psnrSr)} dB) must beat Bilinear PSNR (${"%.2f".format(psnrBilinear)} dB)",
            psnrSr > psnrBilinear + 0.8,
        )
    }

    @Test
    fun movingObjectGhostIsRejectedInFusedOutput() {
        val hrW = 128
        val hrH = 96
        val lrW = 64
        val lrH = 48
        val upscale = 2

        val gt = generateHighFreqGroundTruth(hrW, hrH)
        val shifts = listOf(
            0.0f to 0.0f,
            0.45f to 0.0f,
            0.0f to 0.45f,
            0.45f to 0.45f,
            -0.35f to 0.25f,
            0.25f to -0.35f,
        )
        val burst = shifts.map { (dx, dy) ->
            downsampleWithBoxPsf(gt, hrW, hrH, lrW, lrH, upscale, dx, dy)
        }.toTypedArray()

        // Inject a bright moving white rectangle into alternate frame 2 (outside central sharpness ROI)
        for (y in 6 until 18) {
            for (x in 6 until 18) {
                burst[2][y * lrW + x] = packArgb(255, 250, 250, 250)
            }
        }

        val outPixels = IntArray(hrW * hrH)
        val outMetrics = FloatArray(5)
        val fused = NativeSuperResBridge.superResolve(burst, lrW, lrH, upscale, 2.0f, outPixels, outMetrics)
        assertTrue(fused >= 5)

        val refIdx = outMetrics[0].toInt()
        assertTrue("Expected a clean reference frame != 2, got $refIdx", refIdx != 2)
        val (refDxLr, refDyLr) = shifts[refIdx]
        val gtAlignedToRef = IntArray(hrW * hrH) { idx ->
            sampleBilinear(gt, hrW, hrH, (idx % hrW) - refDxLr * upscale, (idx / hrW) - refDyLr * upscale)
        }

        // Check the ghost-affected region against static ground truth (must NOT have bright artifact)
        var sumDiff = 0.0
        var cnt = 0
        for (y in 14 until 34) {
            for (x in 14 until 34) {
                val idx = y * hrW + x
                sumDiff += abs(luma(outPixels[idx]) - luma(gtAlignedToRef[idx]))
                cnt++
            }
        }
        val meanDiff = sumDiff / cnt
        assertTrue("Ghosting leaked into fused output (mean luma diff $meanDiff)", meanDiff < 18.0)
    }

    @Test
    fun multiFrameFusionReducesSensorNoiseVariance() {
        val lrW = 48
        val lrH = 48
        val upscale = 2
        val hrW = lrW * upscale
        val hrH = lrH * upscale

        // Uniform 128 gray surface with independent per-frame zero-mean sensor noise
        val rng = java.util.Random(42L)
        val frames = Array(6) {
            IntArray(lrW * lrH) {
                val noise = (rng.nextGaussian() * 9.0).roundToInt().coerceIn(-25, 25)
                val v = (128 + noise).coerceIn(0, 255)
                packArgb(255, v, v, v)
            }
        }

        val outPixels = IntArray(hrW * hrH)
        val outMetrics = FloatArray(5)
        NativeSuperResBridge.superResolve(frames, lrW, lrH, upscale, 2.0f, outPixels, outMetrics)

        val refVar = varianceInterior(frames[0], lrW, lrH, border = 4)
        val outVar = varianceInterior(outPixels, hrW, hrH, border = 8)
        assertTrue("Expected fused variance ($outVar) < 0.55 * single frame variance ($refVar)", outVar < refVar * 0.55)
    }

    @Test
    fun triggerPolicyAndDigitalZoomBudgetBehaveCorrectlyAcrossTiers() {
        val wideSingle = CameraLens("back-wide", "0", LensFacing.BACK, LensKind.WIDE, "1", zoomRatio = 1f)
        val uw = CameraLens("back-uw", "0", LensFacing.BACK, LensKind.ULTRA_WIDE, "0.6", zoomRatio = 0.6f)
        val tele3x = CameraLens("back-tele-3", "0", LensFacing.BACK, LensKind.TELEPHOTO, "3", zoomRatio = 3f)

        // Single-lens phone: 2.0x zoom is 2.0x digital zoom -> AUTO triggers!
        assertEquals(2.0f, SuperResBudget.computeEffectiveDigitalZoom(2.0f, wideSingle, listOf(wideSingle)), 0.01f)
        assertTrue(SuperResBudget.shouldActivate(SuperResZoomMode.AUTO, CaptureMode.PHOTO, 2.0f, flagEnabled = true))
        assertFalse(SuperResBudget.shouldActivate(SuperResZoomMode.AUTO, CaptureMode.PHOTO, 1.2f, flagEnabled = true))
        assertTrue(SuperResBudget.shouldActivate(SuperResZoomMode.ALWAYS, CaptureMode.PHOTO, 1.0f, flagEnabled = true))
        assertFalse(SuperResBudget.shouldActivate(SuperResZoomMode.ALWAYS, CaptureMode.VIDEO, 3.0f, flagEnabled = true))
        assertFalse(SuperResBudget.shouldActivate(SuperResZoomMode.OFF, CaptureMode.PHOTO, 4.0f, flagEnabled = true))

        // Logical multi-camera: 3.0x optical tele has 1.0x digital zoom (no MFSR); 5.0x is 1.67x digital zoom (triggers!)
        val multi = listOf(uw, wideSingle, tele3x)
        assertEquals(1.0f, SuperResBudget.computeEffectiveDigitalZoom(3.0f, tele3x, multi), 0.01f)
        assertEquals(1.667f, SuperResBudget.computeEffectiveDigitalZoom(5.0f, tele3x, multi), 0.02f)

        // Memory-safe budget checks for LOW vs HIGH & throttled
        val lowBudget = SuperResBudget.resolve(DeviceTier.LOW, ProcessingQuality.AUTO, 4.0f, 4000, 3000, throttled = false)
        assertEquals(6, lowBudget.frameCount)
        assertTrue(lowBudget.maxOutputLongEdge <= 2560)
        val (lw, lh, lUp) = SuperResBudget.computeWorkingDimensions(4000, 3000, 4.0f, lowBudget)
        assertTrue(lw * lUp <= 2560 && lh * lUp <= 2560)

        val lowThrottled = SuperResBudget.resolve(DeviceTier.LOW, ProcessingQuality.AUTO, 2.0f, 4000, 3000, throttled = true)
        assertEquals(4, lowThrottled.frameCount)
        assertTrue(lowThrottled.maxOutputLongEdge <= 2048)

        val highBudget = SuperResBudget.resolve(DeviceTier.HIGH, ProcessingQuality.BEST, 4.0f, 4000, 3000, throttled = false)
        assertEquals(12, highBudget.frameCount)
        assertEquals(3, highBudget.upscaleFactor)
    }

    // ---- Test helpers ----

    private fun generateHighFreqGroundTruth(w: Int, h: Int): IntArray {
        val out = IntArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Crisp rings, sharp diagonal bars & text-like grid lines (2-3 HR px strokes)
                val bg = 110.0 + 40.0 * sin(2.0 * PI * (x * 0.05 + y * 0.03)) +
                    25.0 * cos(2.0 * PI * (x * 0.04 - y * 0.06))
                val dx = x - w * 0.5
                val dy = y - h * 0.5
                val dist = sqrt(dx * dx + dy * dy)
                val ring = abs(dist - 24.0) < 1.6 || abs(dist - 12.0) < 1.3
                val bar = ((x + y) % 7) in 0..2 && x in 20 until (w - 20) && y in 16 until (h - 16)
                val v = when {
                    ring -> 235
                    bar -> 35
                    else -> bg.roundToInt().coerceIn(0, 255)
                }
                val r = v
                val g = (v * 0.96).roundToInt().coerceIn(0, 255)
                val b = (v * 0.90).roundToInt().coerceIn(0, 255)
                out[y * w + x] = packArgb(255, r, g, b)
            }
        }
        return out
    }

    /**
     * Simulates capturing an LR sensor frame shifted by `(dxLr, dyLr)` in LR pixels using
     * exact bilinear sampling of a `2×2` HR box sensor PSF: `src(rx + u, ry + v) ~= ref(rx, ry)`.
     */
    private fun downsampleWithBoxPsf(
        gt: IntArray,
        gtW: Int,
        gtH: Int,
        lrW: Int,
        lrH: Int,
        upscale: Int,
        dxLr: Float,
        dyLr: Float,
    ): IntArray {
        val out = IntArray(lrW * lrH)
        for (sy in 0 until lrH) {
            for (sx in 0 until lrW) {
                val rx = sx - dxLr
                val ry = sy - dyLr
                val ox = (rx + 0.5f) * upscale - 0.5f
                val oy = (ry + 0.5f) * upscale - 0.5f
                var sr = 0f
                var sg = 0f
                var sb = 0f
                val offsets = floatArrayOf(-0.5f, 0.5f)
                for (oyOff in offsets) {
                    for (oxOff in offsets) {
                        val c = sampleBilinear(gt, gtW, gtH, ox + oxOff, oy + oyOff)
                        sr += (c shr 16) and 0xFF
                        sg += (c shr 8) and 0xFF
                        sb += c and 0xFF
                    }
                }
                out[sy * lrW + sx] = packArgb(255, (sr * 0.25f).roundToInt(), (sg * 0.25f).roundToInt(), (sb * 0.25f).roundToInt())
            }
        }
        return out
    }

    private fun sampleBilinear(px: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = minOf(w - 1, x0 + 1)
        val y1 = minOf(h - 1, y0 + 1)
        val fx = cx - x0
        val fy = cy - y0
        val c00 = px[y0 * w + x0]
        val c10 = px[y0 * w + x1]
        val c01 = px[y1 * w + x0]
        val c11 = px[y1 * w + x1]
        fun ch(shift: Int): Int {
            val t = ((c00 shr shift) and 0xFF) + (((c10 shr shift) and 0xFF) - ((c00 shr shift) and 0xFF)) * fx
            val b = ((c01 shr shift) and 0xFF) + (((c11 shr shift) and 0xFF) - ((c01 shr shift) and 0xFF)) * fx
            return (t + (b - t) * fy).roundToInt()
        }
        return packArgb(255, ch(16), ch(8), ch(0))
    }

    private fun upscaleBilinear(lr: IntArray, lrW: Int, lrH: Int, hrW: Int, hrH: Int): IntArray {
        val scale = hrW.toFloat() / lrW.toFloat()
        val out = IntArray(hrW * hrH)
        for (hy in 0 until hrH) {
            val ry = (hy + 0.5f) / scale - 0.5f
            for (hx in 0 until hrW) {
                val rx = (hx + 0.5f) / scale - 0.5f
                out[hy * hrW + hx] = sampleBilinear(lr, lrW, lrH, rx, ry)
            }
        }
        return out
    }

    private fun computePsnrInterior(a: IntArray, b: IntArray, w: Int, h: Int, border: Int): Double {
        var mse = 0.0
        var cnt = 0
        for (y in border until h - border) {
            for (x in border until w - border) {
                val ca = a[y * w + x]
                val cb = b[y * w + x]
                val dr = ((ca shr 16) and 0xFF) - ((cb shr 16) and 0xFF)
                val dg = ((ca shr 8) and 0xFF) - ((cb shr 8) and 0xFF)
                val db = (ca and 0xFF) - (cb and 0xFF)
                mse += (dr * dr + dg * dg + db * db) / 3.0
                cnt++
            }
        }
        mse /= cnt.coerceAtLeast(1)
        return if (mse < 1e-6) 99.0 else 10.0 * (ln((255.0 * 255.0) / mse) / ln(10.0))
    }

    private fun varianceInterior(px: IntArray, w: Int, h: Int, border: Int): Double {
        var sum = 0.0
        var sum2 = 0.0
        var cnt = 0
        for (y in border until h - border) {
            for (x in border until w - border) {
                val l = luma(px[y * w + x])
                sum += l
                sum2 += l * l
                cnt++
            }
        }
        val mean = sum / cnt.coerceAtLeast(1)
        return sum2 / cnt.coerceAtLeast(1) - mean * mean
    }

    private fun luma(c: Int): Double =
        ((c shr 16) and 0xFF) * 0.2126 + ((c shr 8) and 0xFF) * 0.7152 + (c and 0xFF) * 0.0722

    private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
        (a.coerceIn(0, 255) shl 24) or
            (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or
            b.coerceIn(0, 255)
}
