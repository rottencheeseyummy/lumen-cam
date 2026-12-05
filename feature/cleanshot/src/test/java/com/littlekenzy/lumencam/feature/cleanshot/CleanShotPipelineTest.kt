package com.littlekenzy.lumencam.feature.cleanshot

import com.littlekenzy.lumencam.domain.model.CleanShotDuration
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.cleanshot.domain.AlignFramesUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotBudget
import com.littlekenzy.lumencam.feature.cleanshot.domain.DetectMotionUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.FuseBackgroundUseCase
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class CleanShotPipelineTest {

    @Test
    fun cleanShotBudget_scalesByDeviceTierAndTripod() {
        val low = CleanShotBudget.resolve(DeviceTier.LOW, CleanShotDuration.SMART, onTripod = false)
        val mid = CleanShotBudget.resolve(DeviceTier.MID, CleanShotDuration.SMART, onTripod = false)
        val high = CleanShotBudget.resolve(DeviceTier.HIGH, CleanShotDuration.SMART, onTripod = false)
        val tripod = CleanShotBudget.resolve(DeviceTier.MID, CleanShotDuration.SMART, onTripod = true)

        assertEquals(5, low.targetFrames)
        assertEquals(8, mid.targetFrames)
        assertEquals(12, high.targetFrames)
        assertTrue("Tripod should allow more frames and longer Smart duration", tripod.targetFrames > mid.targetFrames && tripod.maxDurationSec > mid.maxDurationSec)
    }

    @Test
    fun alignMotionFuse_removesMovingPersonAndRecoversStaticBackground() = runTest {
        val w = 96
        val h = 72
        // Static textured background (checker + gradient so homography has rich features)
        val staticBg = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            val checker = if (((x / 8) + (y / 8)) % 2 == 0) 20 else 0
            val r = (70 + x + checker).coerceIn(0, 255)
            val g = (110 + y + checker).coerceIn(0, 255)
            val b = (150 + checker).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }

        // Build 6 burst frames where a bright red "walking tourist" moves across x = 12, 24, 36, 48, 60, 72
        // and frame 2 has a small 2px handheld shift!
        val frames = (0 until 6).map { f ->
            val px = staticBg.copyOf()
            val shiftX = if (f == 2) 2 else 0
            if (shiftX != 0) {
                for (y in 0 until h) for (x in 0 until w) {
                    val sx = (x - shiftX).coerceIn(0, w - 1)
                    px[y * w + x] = staticBg[y * w + sx]
                }
            }
            val personX = 10 + f * 13
            for (y in 20 until 54) {
                for (x in personX until (personX + 12).coerceAtMost(w)) {
                    px[y * w + x] = 0xFFFF2020.toInt()
                }
            }
            px
        }

        val alignUseCase = AlignFramesUseCase()
        val motionUseCase = DetectMotionUseCase(segmenter = null)
        val fuseUseCase = FuseBackgroundUseCase(inpaintUseCase = null)

        val t0 = System.nanoTime()
        val alignment = alignUseCase(frames, w, h)
        val motion = motionUseCase(alignment, usePersonSegmentation = false, motionThreshold = 22)
        val fused = fuseUseCase.fusePixels(alignment, motion)
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0

        assertTrue("All 6 frames should align cleanly", alignment.alignedFrames.size >= 5)
        assertTrue("Background should be >90% clean (${motion.cleanBackgroundFraction})", motion.cleanBackgroundFraction >= 0.90f)
        assertTrue("Fusion pipeline should run fast (${elapsedMs}ms)", elapsedMs < 3000.0)

        // Compare fused output against ground-truth static background (excluding 3px warp border)
        var maxErrCount = 0
        var totalChecked = 0
        for (y in 4 until h - 4) {
            for (x in 4 until w - 4) {
                val idx = y * w + x
                val a = staticBg[idx]
                val b = fused.fusedPixels[idx]
                val diff = abs(((a shr 16) and 0xFF) - ((b shr 16) and 0xFF)) +
                    abs(((a shr 8) and 0xFF) - ((b shr 8) and 0xFF)) +
                    abs((a and 0xFF) - (b and 0xFF))
                if (diff > 45) maxErrCount++
                totalChecked++
            }
        }
        val cleanRatio = 1f - maxErrCount.toFloat() / totalChecked
        assertTrue("Moving tourist must be removed cleanly (recovered ${(cleanRatio * 100).toInt()}% of static background)", cleanRatio > 0.94f)
    }

    @Test
    fun alignFrames_discardsSeverelyShakenFrame() = runTest {
        val w = 64
        val h = 64
        val good = IntArray(w * h) { i ->
            val x = i % w; val y = i / w
            (0xFF shl 24) or ((x * 3) shl 16) or ((y * 3) shl 8) or 120
        }
        // Frame 2 is completely inverted/garbled (simulating violent camera drop)
        val garbage = IntArray(w * h) { i ->
            if ((i % 2) == 0) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val alignment = AlignFramesUseCase()(listOf(good, good.copyOf(), garbage, good.copyOf()), w, h, maxAlignmentRmse = 35f)
        assertTrue("Garbage frame should be discarded (discarded=${alignment.discardedCount})", alignment.discardedCount >= 1)
    }
}
