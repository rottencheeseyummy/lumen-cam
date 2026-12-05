package com.littlekenzy.lumencam.rendering.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class GyroStabilizerMathTest {

    private val dt = 0.005 // 200 Hz gyro

    /**
     * Runs a single-axis (yaw) motion profile through the gimbal core and returns the maximum
     * residual motion left in the video (|actual - correction|, i.e. the virtual camera path)
     * after [settleSec], with the correction sampled through the same ±8 ms Hann de-noise
     * window the renderer uses.
     */
    private fun residualAfter(
        seconds: Double,
        settleSec: Double,
        angleAt: (Double) -> Double,
        rateAt: (Double) -> Double,
    ): Double {
        val core = GimbalFilterCore()
        val n = (seconds / dt).toInt()
        val ts = LongArray(n)
        val corr = DoubleArray(n)
        val actual = DoubleArray(n)
        for (i in 0 until n) {
            val t = i * dt
            ts[i] = (t * 1e9).toLong()
            actual[i] = angleAt(t)
            corr[i] = core.step(rx = 0.0, ry = rateAt(t), rz = 0.0, dt = dt)[1]
        }
        var maxResidual = 0.0
        val start = (settleSec / dt).toInt()
        for (i in start until n - 4) {
            val c = GyroStabilizer.hannWindowAverage(ts, corr, ts[i])
            maxResidual = maxOf(maxResidual, abs(actual[i] - c))
        }
        return maxResidual
    }

    @Test
    fun linearKneeClampIsExactOneToOneInsideLinearZoneAndSmoothlyBoundedOutside() {
        val limit = 0.10
        assertEquals(0.02, GyroStabilizer.linearKneeClamp(0.02, limit), 1e-12)
        assertEquals(-0.08, GyroStabilizer.linearKneeClamp(-0.08, limit), 1e-12)

        val big = GyroStabilizer.linearKneeClamp(0.25, limit)
        assertTrue("Expected > knee ($big)", big > limit * GyroStabilizer.KNEE_FRACTION)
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
    fun physiologicalHandTremor10HzIsCancelledOver95Percent() {
        val amp = 1.0 * PI / 180.0
        val w = 2.0 * PI * 10.0
        val residual = residualAfter(9.0, 6.0, { amp * sin(w * it) }, { amp * w * cos(w * it) })
        val pct = (1.0 - residual / amp) * 100.0
        assertTrue("Expected >= 95% 10 Hz tremor cancellation, got ${"%.1f".format(pct)}%", pct >= 95.0)
    }

    @Test
    fun rapidHandBuzz18HzIsCancelledInsteadOfLeakingThrough() {
        val amp = 0.6 * PI / 180.0
        val w = 2.0 * PI * 18.0
        val residual = residualAfter(9.0, 6.0, { amp * sin(w * it) }, { amp * w * cos(w * it) })
        val pct = (1.0 - residual / amp) * 100.0
        assertTrue("Expected >= 90% 18 Hz buzz cancellation, got ${"%.1f".format(pct)}%", pct >= 90.0)
    }

    @Test
    fun walkingBob2HzIsCancelledOver95Percent() {
        val amp = 3.5 * PI / 180.0
        val w = 2.0 * PI * 2.0
        val residual = residualAfter(10.0, 7.0, { amp * sin(w * it) }, { amp * w * cos(w * it) })
        val pct = (1.0 - residual / amp) * 100.0
        assertTrue("Expected >= 95% walking bob cancellation, got ${"%.1f".format(pct)}%", pct >= 95.0)
    }

    @Test
    fun mixedMultiFrequencyShakeLeavesNearlyMotionlessVideo() {
        val a1 = 0.5 * PI / 180.0
        val a2 = 0.4 * PI / 180.0
        val a3 = 0.3 * PI / 180.0
        val w1 = 2.0 * PI * 6.0
        val w2 = 2.0 * PI * 9.5
        val w3 = 2.0 * PI * 13.0
        val residual = residualAfter(
            10.0, 7.0,
            { a1 * sin(w1 * it) + a2 * sin(w2 * it + 1.0) + a3 * sin(w3 * it + 2.0) },
            { a1 * w1 * cos(w1 * it) + a2 * w2 * cos(w2 * it + 1.0) + a3 * w3 * cos(w3 * it + 2.0) },
        )
        val total = a1 + a2 + a3
        assertTrue(
            "Expected residual < 5% of combined shake, got ${"%.1f".format(residual / total * 100)}%",
            residual < total * 0.05,
        )
    }

    @Test
    fun sustainedIntentionalPanFollowsSmoothlyWithinCropBounds() {
        val core = GimbalFilterCore()
        val panSpeed = 0.70
        var maxErr = 0.0
        var maxStep = 0.0
        var prev = 0.0
        for (i in 0 until 800) {
            val corr = core.step(rx = 0.0, ry = panSpeed, rz = 0.0, dt = dt, maxYawRad = 0.11)
            if (i > 100) {
                maxErr = maxOf(maxErr, abs(corr[1]))
                maxStep = maxOf(maxStep, abs(corr[1] - prev))
            }
            prev = corr[1]
        }
        assertTrue("Expected pan lag bounded near crop limit, got $maxErr rad", maxErr < 0.13)
        // No jolts: correction never jumps more than 0.004 rad between 5 ms gyro steps.
        assertTrue("Expected jerk-free pan follow, max per-step jump $maxStep rad", maxStep < 0.004)
    }

    @Test
    fun hannWindowIsZeroPhaseAndPassesTremorBand() {
        // A pure 10 Hz sine sampled at 200 Hz must come out of the ±8 ms window with >97% amplitude
        // and zero time shift (the centre sample's value is preserved at peaks).
        val n = 400
        val ts = LongArray(n) { (it * dt * 1e9).toLong() }
        val w = 2.0 * PI * 10.0
        val v = DoubleArray(n) { sin(w * it * dt) }
        val peakIdx = 205 // sin peak at t = 1.025 s
        val filtered = GyroStabilizer.hannWindowAverage(ts, v, ts[peakIdx])
        assertTrue("Expected >= 97% passband at 10 Hz, got $filtered", filtered >= 0.97 * v[peakIdx])
    }
}
