package com.littlekenzy.lumencam.rendering.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstantFpsPacerTest {

    @Test
    fun forced60Fps_producesExact60FramesPerSecondUnder30FpsSensorInput() {
        val pacer = ConstantFpsPacer(60)
        val emittedPts = ArrayList<Long>()

        // Simulate 2 seconds where camera frames arrive at 30 fps (every 33.333 ms)
        // and the GL pacer checks every 16.667 ms.
        for (tick in 0..120) {
            val elapsedNs = (tick * 1_000_000_000L) / 60L
            emittedPts += pacer.drainDuePtsNs(elapsedNs)
        }

        // Exactly 121 frames covering t=0.000s..2.000s -> 60.00 fps exact CFR
        assertEquals(121, emittedPts.size)
        assertEquals(0L, emittedPts.first())
        assertEquals(2_000_000_000L, emittedPts.last())
        for (i in 1 until emittedPts.size) {
            val dt = emittedPts[i] - emittedPts[i - 1]
            assertTrue("Frame interval must be strictly ~16.67ms (got ${dt}ns)", dt in 16_666_000L..16_667_500L)
        }
    }

    @Test
    fun forced60Fps_handles30FpsArrivalBurstWithoutDroppingBelow60Fps() {
        val pacer = ConstantFpsPacer(60)
        val emittedPts = ArrayList<Long>()

        // Simulate 1 second with ONLY 30 fps ticks (no intermediate pacer ticks):
        // pacer emits 2 CFR frames per 33.33ms tick so MP4 stays strictly 60.00 fps.
        for (tick in 0..30) {
            val elapsedNs = (tick * 1_000_000_000L) / 30L
            emittedPts += pacer.drainDuePtsNs(elapsedNs)
        }
        assertEquals(61, emittedPts.size)
        assertEquals(1_000_000_000L, emittedPts.last())
    }

    @Test
    fun forced60Fps_pausesCleanlyWhenElapsedNegative() {
        val pacer = ConstantFpsPacer(60)
        assertEquals(listOf(0L), pacer.drainDuePtsNs(0L))
        assertTrue(pacer.drainDuePtsNs(-1L).isEmpty())
        assertEquals(1L, pacer.emittedFrames)
    }
}
