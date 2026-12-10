package com.littlekenzy.lumencam.domain

import com.littlekenzy.lumencam.domain.model.FloatSpan
import com.littlekenzy.lumencam.domain.model.ZoomMath
import org.junit.Assert.assertEquals
import org.junit.Test

class ZoomMathTest {

    @Test
    fun split_staysPureHardwareWithinLensLimits() {
        val hw = FloatSpan(0.6f, 8f)
        val s = ZoomMath.split(requestedZoom = 5f, hardwareRange = hw, force100x = true)
        assertEquals(5f, s.displayZoom, 1e-4f)
        assertEquals(5f, s.hardwareZoom, 1e-4f)
        assertEquals(1f, s.extraDigitalZoom, 1e-4f)
    }

    @Test
    fun split_forces100xBeyondHardwareCapUsingMaxHardwarePlusHybrid() {
        val hw = FloatSpan(1f, 8f)
        val s = ZoomMath.split(requestedZoom = 100f, hardwareRange = hw, force100x = true)
        assertEquals(100f, s.displayZoom, 1e-4f)
        assertEquals(8f, s.hardwareZoom, 1e-4f)
        assertEquals(12.5f, s.extraDigitalZoom, 1e-4f)
    }

    @Test
    fun split_clampsToHardwareMaxWhenForce100xDisabled() {
        val hw = FloatSpan(0.5f, 10f)
        val s = ZoomMath.split(requestedZoom = 100f, hardwareRange = hw, force100x = false)
        assertEquals(10f, s.displayZoom, 1e-4f)
        assertEquals(10f, s.hardwareZoom, 1e-4f)
        assertEquals(1f, s.extraDigitalZoom, 1e-4f)
    }

    @Test
    fun split_handlesBudgetSingleLensWithNoHardwareZoom() {
        val hw = FloatSpan(1f, 1f)
        val s = ZoomMath.split(requestedZoom = 100f, hardwareRange = hw, force100x = true)
        assertEquals(100f, s.displayZoom, 1e-4f)
        assertEquals(1f, s.hardwareZoom, 1e-4f)
        assertEquals(100f, s.extraDigitalZoom, 1e-4f)
    }

    @Test
    fun logSliderMapping_roundTripsAcrossFullRange() {
        val minZ = 0.5f
        val maxZ = 100f
        for (z in listOf(0.5f, 1f, 2f, 5f, 10f, 30f, 50f, 100f)) {
            val f = ZoomMath.zoomToLogFraction(z, minZ, maxZ)
            val back = ZoomMath.logFractionToZoom(f, minZ, maxZ)
            assertEquals("Round-trip failed for $z", z, back, 1e-3f)
        }
        // Geometric midpoint of 1..100 is 10x -> fraction = 0.5
        assertEquals(0.5f, ZoomMath.zoomToLogFraction(10f, 1f, 100f), 1e-4f)
        assertEquals(10f, ZoomMath.logFractionToZoom(0.5f, 1f, 100f), 1e-3f)
    }
}
