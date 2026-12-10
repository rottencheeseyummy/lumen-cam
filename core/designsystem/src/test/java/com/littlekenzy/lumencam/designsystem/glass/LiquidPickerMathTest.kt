package com.littlekenzy.lumencam.designsystem.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LiquidPickerMathTest {

    private val tabs = listOf(
        0f to 80f,     // 0: PHOTO (0..80)
        80f to 90f,    // 1: PORTRAIT (80..170)
        170f to 75f,   // 2: VIDEO (170..245)
        245f to 65f,   // 3: PRO (245..310)
    )

    @Test
    fun resolveScrubTabIndex_picksTabContainingFinger() {
        assertEquals(0, resolveScrubTabIndex(40f, tabs))
        assertEquals(1, resolveScrubTabIndex(120f, tabs))
        assertEquals(2, resolveScrubTabIndex(200f, tabs))
        assertEquals(3, resolveScrubTabIndex(290f, tabs))
    }

    @Test
    fun resolveScrubTabIndex_clampsOutOfBoundsToNearestEdgeTab() {
        assertEquals(0, resolveScrubTabIndex(-50f, tabs))
        assertEquals(3, resolveScrubTabIndex(500f, tabs))
    }

    @Test
    fun resolveScrubTabIndex_handlesEmptyList() {
        assertEquals(0, resolveScrubTabIndex(100f, emptyList()))
    }

    @Test
    fun computeLensMagnification_isUnityWhenIdle() {
        assertEquals(1f, computeLensMagnification(40f, 40f, 45f, lensProgress = 0f), 1e-4f)
    }

    @Test
    fun computeLensMagnification_peaksAtLensCenterAndDecaysSmoothly() {
        val atCenter = computeLensMagnification(125f, 125f, 45f, lensProgress = 1f)
        val nearEdge = computeLensMagnification(160f, 125f, 45f, lensProgress = 1f)
        val farAway = computeLensMagnification(280f, 125f, 45f, lensProgress = 1f)

        assertEquals(1.24f, atCenter, 1e-4f)
        assertTrue("Expected edge scale ($nearEdge) between 1.0 and center ($atCenter)", nearEdge > 1.0f && nearEdge < atCenter)
        assertEquals(1f, farAway, 1e-4f)
    }

    @Test
    fun resolveScrubTabIndex_arrayOverloadMatchesListOverload() {
        val lefts = floatArrayOf(0f, 80f, 170f, 245f)
        val widths = floatArrayOf(80f, 90f, 75f, 65f)
        assertEquals(0, resolveScrubTabIndex(-20f, lefts, widths, 4))
        assertEquals(0, resolveScrubTabIndex(40f, lefts, widths, 4))
        assertEquals(1, resolveScrubTabIndex(120f, lefts, widths, 4))
        assertEquals(2, resolveScrubTabIndex(200f, lefts, widths, 4))
        assertEquals(3, resolveScrubTabIndex(290f, lefts, widths, 4))
        assertEquals(3, resolveScrubTabIndex(600f, lefts, widths, 4))
        assertEquals(0, resolveScrubTabIndex(40f, lefts, widths, 0))
    }
}
