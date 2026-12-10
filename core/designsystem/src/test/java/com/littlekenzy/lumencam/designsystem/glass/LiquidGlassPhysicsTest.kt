package com.littlekenzy.lumencam.designsystem.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class LiquidGlassPhysicsTest {

    @Test
    fun stepSpring_underdampedOvershootsAndSettlesAtTarget() {
        val s = GlassSpring(0f, 0f)
        var maxVal = 0f
        var settled = false
        for (i in 0 until 240) {
            val moving = stepSpring(s, 1f, GlassSprings.PRESS, 1f / 60f)
            if (s.x > maxVal) maxVal = s.x
            if (!moving) {
                settled = true
                break
            }
        }
        assertTrue("Underdamped PRESS spring should overshoot slightly (> 1.0), got $maxVal", maxVal > 1.03f && maxVal < 1.25f)
        assertTrue("PRESS spring should settle cleanly within 4s", settled)
        assertEquals(1f, s.x, 1e-5f)
        assertEquals(0f, s.v, 1e-5f)
    }

    @Test
    fun stepSpring_criticallyDampedConvergesMonotonicallyWithoutOvershoot() {
        val s = GlassSpring(0f, 0f)
        var prev = s.x
        for (i in 0 until 120) {
            stepSpring(s, 1f, GlassSprings.SLIDER_VALUE, 1f / 60f)
            assertTrue("Critically damped spring must not overshoot (got ${s.x})", s.x <= 1.0005f)
            assertTrue("Critically damped spring must advance monotonically", s.x >= prev - 1e-5f)
            prev = s.x
        }
        assertEquals(1f, s.x, 1e-3f)
    }

    @Test
    fun rubberBand_isSymmetricBoundedAndNearLinearForSmallPulls() {
        val limit = 10f
        val small = rubberBand(1f, limit)
        assertTrue("Small pull should track smoothly", small > 0.45f && small < 1f)
        val huge = rubberBand(10_000f, limit)
        assertTrue("Huge pull must remain strictly below limit ($huge)", huge > 9.9f && huge < limit)
        assertEquals(-rubberBand(25f, limit), rubberBand(-25f, limit), 1e-5f)
        assertEquals(0f, rubberBand(10f, 0f), 1e-5f)
    }

    @Test
    fun computePullScale_preservesAreaApproximatelyAndCapsStretch() {
        val (sx, sy) = computePullScale(
            pullX = 12f,
            velX = 0f,
            pullY = 0f,
            velY = 0f,
            widthPx = 60f,
            heightPx = 60f,
            density = 1f,
            maxScaleDeltaCap = 0.08f,
        )
        assertTrue("Horizontal pull elongates X ($sx)", sx > 1.02f && sx <= 1.0801f)
        assertTrue("Horizontal pull thins Y ($sy)", sy < 1f && sy > 0.94f)
        // Area ≈ (1+kx)/sqrt(1+kx) = sqrt(1+kx) — bounded organic volume preservation.
        assertTrue("Combined scale stays organic", sx * sy in 0.98f..1.05f)
    }

    @Test
    fun computePressedLens_morphsFromFrostedRestPillToClearExpandedLens() {
        val rest = computePressedLens(0f, restW = 30f, restH = 18f, lensW = 52f, lensH = 29f)
        assertEquals(15f, rest.halfW, 1e-4f)
        assertEquals(9f, rest.halfH, 1e-4f)
        assertEquals(1f, rest.frost, 1e-4f)
        assertEquals(0f, rest.clear, 1e-4f)
        assertEquals(0f, rest.shadowOpacity, 1e-4f)

        val open = computePressedLens(1f, restW = 30f, restH = 18f, lensW = 52f, lensH = 29f)
        assertEquals(26f, open.halfW, 1e-4f)
        assertEquals(14.5f, open.halfH, 1e-4f)
        assertEquals(0f, open.frost, 1e-4f)
        assertEquals(1f, open.clear, 1e-4f)
        assertTrue("Clear glass lens emits rim, caustic, and shadow", open.rimIntensity > 0.5f && open.causticStrength > 0.05f && open.shadowOpacity > 0.1f)
    }

    @Test
    fun snapSliderFraction_handlesContinuousAndDiscreteSteps() {
        assertEquals(0.37f, snapSliderFraction(0.37f, steps = 0), 1e-5f)
        // steps = 3 -> 4 intervals (0.0, 0.25, 0.5, 0.75, 1.0)
        assertEquals(0.25f, snapSliderFraction(0.21f, steps = 3), 1e-5f)
        assertEquals(0.50f, snapSliderFraction(0.52f, steps = 3), 1e-5f)
        assertEquals(1.00f, snapSliderFraction(1.40f, steps = 3), 1e-5f)
        assertEquals(0.00f, snapSliderFraction(-0.20f, steps = 3), 1e-5f)
    }

    @Test
    fun stepSpring_returnsFalseImmediatelyWhenAlreadySettled() {
        val s = GlassSpring(100f, 0f)
        val moving = stepSpring(s, 100f, GlassSprings.SLIDE, 1f / 60f)
        assertFalse(moving)
        assertTrue(abs(s.x - 100f) < 1e-5f)
    }

    @Test
    fun lensDragSpring_tracksRapidlyWithoutOvershoot() {
        val s = GlassSpring(0f, 0f)
        repeat(3) {
            stepSpring(s, 100f, GlassSprings.LENS_DRAG, 1f / 60f)
            assertTrue("Critically damped LENS_DRAG must never overshoot (got ${s.x})", s.x <= 100.05f)
        }
        assertTrue("LENS_DRAG should cover > 95% in 3 frames at 60Hz (got ${s.x})", s.x > 95f)
    }

    @Test
    fun lensPressSpring_opensBrisklyWithSubtleBounce() {
        val s = GlassSpring(0f, 0f)
        repeat(8) {
            stepSpring(s, 1f, GlassSprings.LENS_PRESS, 1f / 60f)
        }
        assertTrue("LENS_PRESS should reach >= 0.95 within ~133ms (got ${s.x})", s.x >= 0.95f)
    }
}
