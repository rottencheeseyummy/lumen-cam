package com.littlekenzy.lumencam.rendering.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

class GyroStabilizerMathTest {

    @Test
    fun linearKneeClampIsExactOneToOneInsideLinearZoneAndSmoothlyBoundedOutside() {
        val limit = 0.095
        // Inside 78% linear zone: ZERO attenuation (100% shake cancellation)
        assertEquals(0.02, GyroStabilizer.linearKneeClamp(0.02, limit), 1e-12)
        assertEquals(-0.07, GyroStabilizer.linearKneeClamp(-0.07, limit), 1e-12)

        // Beyond knee: smoothly approaches limit without ever exceeding it
        val big = GyroStabilizer.linearKneeClamp(0.25, limit)
        assertTrue("Expected > knee ($big)", big > limit * 0.78)
        assertTrue("Expected < limit ($big)", big < limit)

        val negBig = GyroStabilizer.linearKneeClamp(-0.25, limit)
        assertEquals(-big, negBig, 1e-12)
    }

    @Test
    fun relativeAxisAngleRecoversExact3DRotation() {
        val angle = 5.0 * PI / 180.0
        val base = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        // Pure yaw rotation about Y axis
        val target = doubleArrayOf(cos(angle / 2.0), 0.0, sin(angle / 2.0), 0.0)
        val err = GyroStabilizer.relativeAxisAngle(base, target)
        assertEquals(0.0, err[0], 1e-9)
        assertEquals(angle, err[1], 1e-9)
        assertEquals(0.0, err[2], 1e-9)
    }
}
