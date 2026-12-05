package com.littlekenzy.lumencam

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.littlekenzy.lumencam.feature.cleanshot.domain.AlignFramesUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.DetectMotionUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.FuseBackgroundUseCase
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented verification for Clean Shot native JNI alignment & temporal fusion (Section 12).
 */
@RunWith(AndroidJUnit4::class)
class CleanShotInstrumentedTest {

    @Test
    fun nativeCleanShotPipeline_fusesBurstWithoutCrash() = runBlocking {
        val w = 160
        val h = 120
        val bg = IntArray(w * h) { i ->
            val x = i % w
            val y = i / w
            (0xFF shl 24) or ((60 + x) shl 16) or ((80 + y) shl 8) or 130
        }
        val frames = (0 until 5).map { f ->
            val px = bg.copyOf()
            val ox = 16 + f * 24
            for (y in 30 until 90) for (x in ox until (ox + 18).coerceAtMost(w)) {
                px[y * w + x] = 0xFFDD2222.toInt()
            }
            px
        }

        val alignment = AlignFramesUseCase()(frames, w, h)
        val motion = DetectMotionUseCase(segmenter = null)(alignment, usePersonSegmentation = false)
        val fused = FuseBackgroundUseCase(inpaintUseCase = null).fusePixels(alignment, motion)

        assertEquals(w * h, fused.fusedPixels.size)
        assertTrue("Clean background fraction should exceed 90%", motion.cleanBackgroundFraction >= 0.90f)
    }
}
