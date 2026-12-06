package com.littlekenzy.lumencam.rendering.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConstantFpsPacerTest {

    @Test
    fun true60FpsSensor_emitsPureUnblendedFramesWithZeroDropsEvenUnderJitter() {
        val pacer = ConstantFpsPacer(60)
        val slots = ArrayList<PacedSlot>()

        // Simulate 120 genuine camera frames with realistic ±1.5 ms sensor/GL arrival jitter
        for (i in 0 until 120) {
            val jitterNs = if (i % 2 == 0) 1_200_000L else -1_100_000L
            val elapsedNs = if (i == 0) 0L else ((i * 1_000_000_000L) / 60L + jitterNs).coerceAtLeast(0L)
            slots += pacer.onCameraFrame(elapsedNs)
        }

        // Every single real camera frame is kept 1:1 with zero dropped frames and blendAlpha == 1f
        assertEquals(120, slots.size)
        assertTrue("True 60 fps sensor should emit 100% crisp unblended frames", slots.all { it.blendAlpha == 1f })
        for (i in 1 until slots.size) {
            val dt = slots[i].ptsNs - slots[i - 1].ptsNs
            assertTrue("Exact 16.67ms CFR spacing (got ${dt}ns)", dt in 16_666_000L..16_667_500L)
        }
    }

    @Test
    fun ntsc5994FpsCrystal_emitsZeroFalseBlendFramesOver10Seconds() {
        val pacer = ConstantFpsPacer(60)
        val slots = ArrayList<PacedSlot>()
        for (i in 0 until 600) {
            val elapsedNs = (i * 1_000_000_000.0 / 59.94).toLong()
            slots += pacer.onCameraFrame(elapsedNs)
        }
        assertEquals(600, slots.size)
        assertTrue("59.94 fps crystal drift must never trigger false blend hitches", slots.all { it.blendAlpha == 1f })
    }

    @Test
    fun sensorAt30Fps_bridgesWithSmoothHalfwayTemporalBlendToExact60Fps() {
        val pacer = ConstantFpsPacer(60)
        val slots = ArrayList<PacedSlot>()

        // Simulate 1 second of 30 fps sensor frames (0..30)
        for (tick in 0..30) {
            val elapsedNs = (tick * 1_000_000_000L) / 30L
            slots += pacer.onCameraFrame(elapsedNs)
        }

        // 31 sensor frames -> exactly 61 CFR output frames (60.00 fps) alternating blend(0.5) + crisp(1.0)
        assertEquals(61, slots.size)
        assertEquals(0L, slots.first().ptsNs)
        assertEquals(1_000_000_000L, slots.last().ptsNs)
        assertEquals(0.5f, slots[1].blendAlpha, 0.01f)
        assertEquals(1.0f, slots[2].blendAlpha, 0.01f)
        for (i in 1 until slots.size) {
            val dt = slots[i].ptsNs - slots[i - 1].ptsNs
            assertTrue("Exact 16.67ms CFR spacing (got ${dt}ns)", dt in 16_666_000L..16_667_500L)
        }
    }

    @Test
    fun forced60Fps_pausesCleanlyWhenElapsedNegative() {
        val pacer = ConstantFpsPacer(60)
        assertEquals(listOf(PacedSlot(0L, 1f)), pacer.onCameraFrame(0L))
        assertTrue(pacer.onCameraFrame(-1L).isEmpty())
        assertEquals(1L, pacer.emittedFrames)
    }

    @Test
    fun target30Fps_with60FpsSensor_decimatesCleanlyToExact30FpsNever60Fps() {
        val pacer = ConstantFpsPacer(30)
        val slots = ArrayList<PacedSlot>()

        // Simulate 1 second of a 60 fps camera stream (61 frames: 0..60) while user selected 30 fps
        for (i in 0..60) {
            val elapsedNs = (i * 1_000_000_000L) / 60L
            slots += pacer.onCameraFrame(elapsedNs)
        }

        // Must output EXACTLY 31 frames (30.00 fps CFR), never 60 fps, with 100% crisp unblended frames
        assertEquals(31, slots.size)
        assertEquals(0L, slots.first().ptsNs)
        assertEquals(1_000_000_000L, slots.last().ptsNs)
        assertTrue("30 fps decimation should keep 100% crisp unblended frames", slots.all { it.blendAlpha == 1f })
        for (i in 1 until slots.size) {
            val dt = slots[i].ptsNs - slots[i - 1].ptsNs
            assertTrue("Exact 33.33ms CFR spacing (got ${dt}ns)", dt in 33_332_000L..33_334_500L)
        }
    }

    @Test
    fun target30Fps_withJittery30FpsSensor_keepsAllFramesCrisp1to1() {
        val pacer = ConstantFpsPacer(30)
        val slots = ArrayList<PacedSlot>()

        // Simulate 90 real 30 fps frames with ±4 ms arrival jitter
        for (i in 0 until 90) {
            val jitterNs = if (i % 2 == 0) 4_000_000L else -4_000_000L
            val elapsedNs = if (i == 0) 0L else ((i * 1_000_000_000L) / 30L + jitterNs).coerceAtLeast(0L)
            slots += pacer.onCameraFrame(elapsedNs)
        }

        assertEquals(90, slots.size)
        assertTrue("30 fps sensor should emit 100% crisp unblended frames", slots.all { it.blendAlpha == 1f })
        for (i in 1 until slots.size) {
            val dt = slots[i].ptsNs - slots[i - 1].ptsNs
            assertTrue("Exact 33.33ms CFR spacing (got ${dt}ns)", dt in 33_332_000L..33_334_500L)
        }
    }

    @Test
    fun target30Fps_ntsc2997Crystal_emitsZeroFalseBlendFramesOver10Seconds() {
        val pacer = ConstantFpsPacer(30)
        val slots = ArrayList<PacedSlot>()
        for (i in 0 until 300) {
            val elapsedNs = (i * 1_000_000_000.0 / 29.97).toLong()
            slots += pacer.onCameraFrame(elapsedNs)
        }
        assertEquals(300, slots.size)
        assertTrue("29.97 fps crystal drift must never trigger false blend hitches", slots.all { it.blendAlpha == 1f })
    }
}
