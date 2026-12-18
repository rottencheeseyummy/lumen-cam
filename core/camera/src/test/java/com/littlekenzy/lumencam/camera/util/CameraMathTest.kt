package com.littlekenzy.lumencam.camera.util

import com.littlekenzy.lumencam.domain.model.IntSpan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMathTest {

    @Test
    fun normalPreviewPrefersFlexible60AndOtherwiseLeavesExposureToCamera() {
        val unsupported = listOf(IntSpan(15, 30), IntSpan(60, 60), IntSpan(30, 120))
        assertEquals(null, CameraMath.photoPreviewRange(unsupported))
        assertEquals(null, CameraMath.photoPreviewRange(emptyList()))
        val ranges = unsupported + listOf(IntSpan(15, 60), IntSpan(30, 60))
        assertEquals(IntSpan(30, 60), CameraMath.photoPreviewRange(ranges))
    }

    @Test
    fun rankStillSizes_avoidsLowRes16to9WhenFullSensorIs4to3() {
        val halSizes = listOf(
            4000 to 3000, // 12 MP 4:3
            1920 to 1080, // 2 MP 16:9 (common OEM HAL fallback)
            1280 to 720,  // 0.9 MP 16:9
            1600 to 1200,
        )
        val ranked = CameraMath.rankStillSizes(halSizes, targetAspect = 16f / 9f)
        assertEquals(4000 to 3000, ranked.first())
    }

    @Test
    fun rankStillSizes_keepsTrueHighRes16to9() {
        val halSizes = listOf(
            4000 to 3000, // 12 MP 4:3
            4000 to 2250, // 9 MP 16:9 (75% of 12 MP >= 55% threshold)
            1920 to 1080,
        )
        val ranked = CameraMath.rankStillSizes(halSizes, targetAspect = 16f / 9f)
        assertEquals(4000 to 2250, ranked.first())
    }

    @Test
    fun rankStillSizes_picksLargest4to3In4to3Mode() {
        val halSizes = listOf(
            1920 to 1080,
            4000 to 3000,
            4000 to 2250,
            3264 to 2448,
        )
        val ranked = CameraMath.rankStillSizes(halSizes, targetAspect = 4f / 3f)
        assertEquals(4000 to 3000, ranked.first())
    }

    @Test
    fun computeMeteringRect_mapsZoomAndClampsCornersInsideActiveArray() {
        val w = 4000
        val h = 3000

        // 2x zoom: visible crop is [1000..3000] x [750..2250]; tap at (0, 0) maps to (1000, 750)
        val topLeftZoomed = CameraMath.computeMeteringRect(w, h, 0f, 0f, zoomRatio = 2f, boxFraction = 0.08f)
        val box = topLeftZoomed[2]
        assertEquals(120, box) // 8% of min(2000, 1500) = 120
        assertEquals(1000 - box / 2, topLeftZoomed[0])
        assertEquals(750 - box / 2, topLeftZoomed[1])

        // Extreme bottom-right tap at 1x zoom must never exceed active array bounds
        val bottomRight = CameraMath.computeMeteringRect(w, h, 1f, 1f, zoomRatio = 1f, boxFraction = 0.08f)
        assertTrue(bottomRight[0] >= 0)
        assertTrue(bottomRight[1] >= 0)
        assertTrue(bottomRight[0] + bottomRight[2] <= w)
        assertTrue(bottomRight[1] + bottomRight[3] <= h)
    }

    @Test
    fun pickSmoothPhotoFpsRange_prefers60FpsRangesForLivePhoto() {
        val withVar60 = listOf(
            com.littlekenzy.lumencam.domain.model.IntSpan(15, 30),
            com.littlekenzy.lumencam.domain.model.IntSpan(30, 30),
            com.littlekenzy.lumencam.domain.model.IntSpan(24, 60),
            com.littlekenzy.lumencam.domain.model.IntSpan(30, 60),
        )
        assertEquals(com.littlekenzy.lumencam.domain.model.IntSpan(30, 60), CameraMath.pickSmoothPhotoFpsRange(withVar60))

        val only15to60 = listOf(
            com.littlekenzy.lumencam.domain.model.IntSpan(15, 30),
            com.littlekenzy.lumencam.domain.model.IntSpan(15, 60),
            com.littlekenzy.lumencam.domain.model.IntSpan(30, 30),
        )
        assertEquals(com.littlekenzy.lumencam.domain.model.IntSpan(15, 60), CameraMath.pickSmoothPhotoFpsRange(only15to60))

        val only30 = listOf(
            com.littlekenzy.lumencam.domain.model.IntSpan(15, 30),
            com.littlekenzy.lumencam.domain.model.IntSpan(30, 30),
        )
        assertEquals(com.littlekenzy.lumencam.domain.model.IntSpan(30, 30), CameraMath.pickSmoothPhotoFpsRange(only30))
    }
}
