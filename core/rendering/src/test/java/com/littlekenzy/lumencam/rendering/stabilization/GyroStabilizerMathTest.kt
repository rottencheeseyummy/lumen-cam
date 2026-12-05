package com.littlekenzy.lumencam.rendering.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class GyroStabilizerMathTest {

    @Test
    fun linearKneeClampIsExactOneToOneInsideLinearZoneAndSmoothlyBoundedOutside() {
        val limit = 0.10
        assertEquals(0.02, GyroStabilizer.linearKneeClamp(0.02, limit), 1e-12)
        assertEquals(-0.08, GyroStabilizer.linearKneeClamp(-0.08, limit), 1e-12)

        val big = GyroStabilizer.linearKneeClamp(0.25, limit)
        assertTrue("Expected > knee ($big)", big > limit * 0.82)
        assertTrue("Expected < limit ($big)", big < limit)
        assertEquals(-big, GyroStabilizer.linearKneeClamp(-0.25, limit), 1e-12)
    }

    @Test
    fun relativeAxisAngleRecoversExact3DRotation() {
        val angle = 5.0 * PI / 180.0
        val base = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
        val target = doubleArrayOf(cos(angle / 2.0), 0.0, sin(angle / 2.0), 0.0)
        val err = GyroStabilizer.relativeAxisAngle(base, target)
        assertEquals(0.0, err[0], 1e-9)
        assertEquals(angle, err[1], 1e-9)
        assertEquals(0.0, err[2], 1e-9)
    }

    @Test
    fun walkingAndHandShakeCancelsOver90PercentOfTremor() {
        val core = GimbalFilterCore()
        val dt = 0.005
        val ampRad = 3.5 * PI / 180.0
        val freqHz = 2.0
        val w = 2.0 * PI * freqHz

        var maxResidualRad = 0.0
        for (i in 0 until 800) {
            val t = i * dt
            val actualAngle = ampRad * sin(w * t)
            val omega = ampRad * w * cos(w * t)
            val corr = core.step(rx = 0.0, ry = omega, rz = 0.0, dt = dt)
            if (t >= 1.0) {
                val residual = abs(actualAngle - corr[1])
                if (residual > maxResidualRad) maxResidualRad = residual
            }
        }
        val rejectionPct = (1.0 - maxResidualRad / ampRad) * 100.0
        assertTrue(
            "Expected >= 90% walking shake cancellation, got ${"%.1f".format(rejectionPct)}%",
            rejectionPct >= 90.0,
        )
    }

    @Test
    fun rapidHighFrequencyHandBuzzIsDampedInsteadOfAmplified() {
        // Simulate rapid 18 Hz hand shiver / buzz (which would amplify under camera phase lag
        // if left undamped). Verify Hann FIR + buzz damper heavily attenuates the oscillation.
        val core = GimbalFilterCore()
        val dt = 0.005
        val n = 400
        val tsNs = LongArray(n)
        val rawCorr = DoubleArray(n)
        val ampRad = 1.5 * PI / 180.0
        val w = 2.0 * PI * 18.0

        for (i in 0 until n) {
            val t = i * dt
            tsNs[i] = (t * 1e9).toLong()
            val omega = ampRad * w * cos(w * t)
            rawCorr[i] = core.step(rx = 0.0, ry = omega, rz = 0.0, dt = dt)[1]
        }

        var maxFiltered = 0.0
        for (i in 150 until 320) {
            val v = abs(GyroStabilizer.hannWindowAverage(tsNs, rawCorr, tsNs[i]))
            if (v > maxFiltered) maxFiltered = v
        }
        assertTrue(
            "Expected 18 Hz buzz damped below 30% of input amplitude, got ${"%.1f".format(maxFiltered / ampRad * 100)}%",
            maxFiltered < ampRad * 0.30,
        )
    }

    @Test
    fun sustainedIntentionalPanFollowsSmoothlyWithinCropBounds() {
        val core = GimbalFilterCore()
        val dt = 0.005
        val panSpeed = 0.70
        var maxErr = 0.0
        for (i in 0 until 600) {
            val corr = core.step(rx = 0.0, ry = panSpeed, rz = 0.0, dt = dt, maxYawRad = 0.11)
            if (i > 100) maxErr = maxOf(maxErr, abs(corr[1]))
        }
        assertTrue("Expected pan lag bounded safely near crop limit, got $maxErr rad", maxErr < 0.15)
    }
}
