package com.littlekenzy.lumencam.rendering.stabilization

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class GyroStabilizerMathTest {

    private fun deg(d: Double) = d * PI / 180.0

    /**
     * Yaw motion that remains visible in the video: the real angle minus the correction that is
     * actually shown, i.e. after limiting it to the [room].
     */
    private fun film(seconds: Double, room: Double = 0.076, dt: Double = 0.005, bias: Double = 0.0, rate: (Double) -> Double): DoubleArray {
        val camera = VirtualCamera()
        var angle = 0.0
        return DoubleArray((seconds / dt).toInt()) { i ->
            angle += (rate(i * dt) + rate((i - 1).coerceAtLeast(0) * dt)) / 2 * dt
            val e = camera.step(0.0, rate(i * dt) + bias, 0.0, dt, room, room)
            angle - StabilizedView.kneeClamp(e[1], room)
        }
    }

    private fun swing(film: DoubleArray, fromSec: Double, dt: Double = 0.005): Double {
        val part = film.drop((fromSec / dt).toInt())
        return (part.max() - part.min()) / 2
    }

    private fun shake(amp: Double, hz: Double): (Double) -> Double = { amp * 2 * PI * hz * cos(2 * PI * hz * it) }

    @Test
    fun tremorAndWalkingDisappear() {
        // Late enough that the slow settling after switching on has ended.
        assertTrue(swing(film(24.0, rate = shake(deg(1.0), 10.0)), 20.0) < deg(1.0) * 0.01)
        assertTrue(swing(film(24.0, rate = shake(deg(0.6), 18.0)), 20.0) < deg(0.6) * 0.01)
        assertTrue(swing(film(24.0, rate = shake(deg(2.5), 1.9)), 20.0) < deg(2.5) * 0.02)
    }

    @Test
    fun slowGyroGivesTheSamePicture() {
        assertTrue(swing(film(24.0, dt = 0.02, rate = shake(deg(2.0), 2.0)), 20.0, 0.02) < deg(2.0) * 0.02)
    }

    @Test
    fun panIsSmoothFollowsAndStopsWithoutCreeping() {
        for (speed in listOf(12.0, 35.0, 80.0)) for (room in listOf(0.076, 0.025)) {
            val v = deg(speed)
            val ramp = { t: Double -> t.coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) } }
            val video = film(9.0, room) { t -> v * ramp((t - 2) / 0.35) * (1 - ramp((t - 5) / 0.35)) }
            val real = v * 3.0
            val dt = 0.005
            // Never further from the real direction than the crop allows.
            assertEquals("$speed at $room", real, video.last(), room)
            // It does not run past the end of the pan and swing back.
            assertTrue("$speed at $room swings back ${video.max() - video.last()}", video.max() - video.last() < room * 0.05)
            // Settled one second after the pan ended.
            val late = video.drop((6.4 / dt).toInt())
            assertTrue("$speed at $room creep ${late.max() - late.min()}", late.max() - late.min() < room * 0.8)
            // No jolt: the visible speed changes gradually, never faster than the user could turn.
            val speeds = video.toList().zipWithNext { a, b -> (b - a) / dt }
            val jump = speeds.zipWithNext { a, b -> abs(b - a) }.max()
            assertTrue("$speed at $room jolt $jump", jump < v * 0.12)
        }
    }

    @Test
    fun gyroOffsetDoesNotTiltAnOtherwiseStillPicture() {
        val video = film(40.0, bias = 0.006) { 0.0 }
        assertTrue(abs(video.last()) < 0.076 * 0.1)
    }

    @Test
    fun zoomedInTheCorrectionStaysInsideTheFrame() {
        val focal = 1.1 * 8
        val view = StabilizedView(9.0 / 16.0, 1 / 1.28, 1 / 1.28, 0)
        val room = view.room(0.0, focal, focal)
        assertEquals((1 - 1 / 1.28) / 2 / focal, room.yaw, 1e-9)
        val e = doubleArrayOf(0.4, -0.4, 0.2)
        val first = FloatArray(3)
        val last = FloatArray(3)
        view.corrections(arrayOf(e, doubleArrayOf(0.39, -0.39, 0.2), doubleArrayOf(0.41, -0.41, 0.2)), focal, focal, first, last)
        for (c in listOf(first, last)) assertInside(c, 9.0 / 16.0, 1 / 1.28, 1 / 1.28)
    }

    /** All corners of the visible rectangle must map into the camera buffer. */
    private fun assertInside(c: FloatArray, aspect: Double, w: Double, h: Double) {
        val r = Math.toRadians(c[2].toDouble())
        for (sx in listOf(-0.5, 0.5)) for (sy in listOf(-0.5, 0.5)) {
            val x = sx * w * aspect
            val y = sy * h
            assertTrue(abs((x * cos(r) - y * sin(r)) / aspect + c[0]) <= 0.5 + 1e-6)
            assertTrue(abs(x * sin(r) + y * cos(r) + c[1]) <= 0.5 + 1e-6)
        }
    }

    @Test
    fun rowsAreCorrectedAtTheirOwnExposureTowardsOneTarget() {
        // Phone turning at a constant 0.5 rad/s while the virtual camera stands still.
        val h = OrientationHistory(64)
        for (i in 0..40) {
            val t = i * 5_000_000L
            val a = 0.5 * t / 1e9
            h.add(t, doubleArrayOf(cos(a / 2), 0.0, sin(a / 2), 0.0), Quat.identity())
        }
        val (mid, first, last) = h.errorsAt(102_500_000L, 8_000_000L)!!
        assertEquals(0.5 * 0.1025, mid[1], 1e-7)
        assertEquals(0.5 * 0.0945, first[1], 1e-7)
        assertEquals(0.5 * 0.1105, last[1], 1e-7)
        // Up to 8 ms beyond the newest sample the motion continues.
        assertEquals(0.5 * 0.206, h.errorsAt(206_000_000L, 0L)!![0][1], 1e-6)
        assertNull(OrientationHistory(8).errorsAt(0L, 0L))
    }

    @Test
    fun kneeIsExactInsideAndBoundedOutside() {
        assertEquals(0.06, StabilizedView.kneeClamp(0.06, 0.1), 1e-12)
        val big = StabilizedView.kneeClamp(0.25, 0.1)
        assertTrue(big > 0.09 && big <= 0.1)
        assertEquals(-big, StabilizedView.kneeClamp(-0.25, 0.1), 1e-12)
    }

    @Test
    fun relativeRecoversTheRotation() {
        val a = deg(5.0)
        val r = Quat.relative(Quat.identity(), doubleArrayOf(cos(a / 2), 0.0, sin(a / 2), 0.0))
        assertEquals(a, r[1], 1e-9)
        assertEquals(0.0, r[0], 1e-12)
        assertEquals(0.0, r[2], 1e-12)
    }
}
