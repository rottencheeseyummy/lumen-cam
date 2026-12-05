package com.littlekenzy.lumencam.data.processing

import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class AspectCropTest {

    @Test
    fun ratio1to1_cropsPortrait4to3ToExactSquare() {
        val rect = computeAspectCropRect(3000, 4000, AspectRatioMode.RATIO_1_1)
        assertNotNull(rect)
        assertArrayEquals(intArrayOf(0, 500, 3000, 3000), rect)
    }

    @Test
    fun ratio1to1_cropsLandscape4to3ToExactSquare() {
        val rect = computeAspectCropRect(4000, 3000, AspectRatioMode.RATIO_1_1)
        assertNotNull(rect)
        assertArrayEquals(intArrayOf(500, 0, 3000, 3000), rect)
    }

    @Test
    fun ratio1to1_skipsCropWhenAlreadySquare() {
        assertNull(computeAspectCropRect(3000, 3000, AspectRatioMode.RATIO_1_1))
    }

    @Test
    fun ratio16to9_cropsPortrait4to3ToPortrait9to16() {
        val rect = computeAspectCropRect(3000, 4000, AspectRatioMode.RATIO_16_9)
        assertNotNull(rect)
        // Height 4000 * 9/16 = 2250 width, centered inside 3000 -> left = 375
        assertEquals(375, rect!![0])
        assertEquals(0, rect[1])
        assertEquals(2250, rect[2])
        assertEquals(4000, rect[3])
    }

    @Test
    fun ratio4to3_skipsCropWhenAlready4to3() {
        assertNull(computeAspectCropRect(3000, 4000, AspectRatioMode.RATIO_4_3))
        assertNull(computeAspectCropRect(4000, 3000, AspectRatioMode.RATIO_4_3))
    }

    @Test
    fun fullMode_neverCrops() {
        assertNull(computeAspectCropRect(3000, 4000, AspectRatioMode.FULL))
    }
}
