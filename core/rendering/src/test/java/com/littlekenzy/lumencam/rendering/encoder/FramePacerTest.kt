package com.littlekenzy.lumencam.rendering.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class FramePacerTest {

    private fun run(pacer: FramePacer, intervalNs: Double, frames: Int, jitterNs: Double = 0.0): List<Long> {
        val rnd = Random(1)
        return (0 until frames).mapNotNull { pacer.ptsFor((it * intervalNs + (rnd.nextDouble() - 0.5) * jitterNs + jitterNs).toLong()) }
    }

    @Test
    fun sensorSlightlyOffSixtyFpsNeverDropsOrRepeats() {
        for (fps in listOf(58.8, 59.94, 60.0, 60.2, 61.0)) {
            val pts = run(FramePacer(60), 1e9 / fps, 3600, jitterNs = 1_000_000.0)
            assertEquals("$fps fps", 3600, pts.size)
            val steps = pts.zipWithNext { a, b -> b - a }
            assertTrue(steps.all { abs(it - 1e9 / fps) <= 1_000_001.0 })
        }
    }

    @Test
    fun sixtyFpsSensorIsHalvedEvenlyForThirtyFpsVideo() {
        val pts = run(FramePacer(30), 1e9 / 60, 600, jitterNs = 1_000_000.0)
        assertEquals(300, pts.size)
        assertTrue(pts.zipWithNext { a, b -> b - a }.all { it in 32_000_000L..35_000_000L })
    }

    @Test
    fun slowSensorKeepsItsRealTiming() {
        assertEquals(100, run(FramePacer(60), 1e9 / 24, 100).size)
    }

    @Test
    fun framesFromBeforeTheStartOrWhilePausedAreSkipped() {
        val p = FramePacer(60)
        assertNull(p.ptsFor(-1L))
        assertEquals(0L, p.ptsFor(0L))
        assertNull(p.ptsFor(0L))
    }

    @Test
    fun slowMotionStretchesAndTimeLapseDecimates() {
        val slow = run(FramePacer(30, speed = 0.25f), 1e9 / 120, 120)
        assertEquals(120, slow.size)
        assertEquals(1e9 / 30, (slow[1] - slow[0]).toDouble(), 2.0)

        val lapse = run(FramePacer(30, speed = 15f), 1e9 / 30, 900)
        assertTrue(lapse.zipWithNext { a, b -> b - a }.all { it >= 33_333_333L })
        assertTrue("got ${lapse.size}", lapse.size in 57..60)
    }

    @Test
    fun sensorClockIsRecognised() {
        var mono = 50_000_000_000L
        val sleep = 7_000_000_000_000L
        fun clock() = FrameClock({ mono }, { mono + sleep })

        val boot = clock()
        val monotonic = clock()
        val vendor = clock()
        repeat(100) {
            mono += 16_666_667L
            val exposed = mono - 45_000_000L - Random(it).nextLong(8_000_000L)
            assertEquals(exposed, boot.toMonotonic(exposed + sleep))
            assertEquals(exposed, monotonic.toMonotonic(exposed))
        }
        // Unknown clock: spacing still follows the sensor, not the arrival.
        val a = vendor.toMonotonic(1_000L)
        mono += 25_000_000L
        assertEquals(16_666_667L, vendor.toMonotonic(1_000L + 16_666_667L) - a)
    }

    @Test
    fun audioTimelineIgnoresReadJitterButFollowsTheClock() {
        val rate = 44_100
        val samples = 2048
        val bufferUs = samples * 1e6 / rate
        val timeline = AudioTimeline(rate)
        val rnd = Random(2)
        val drift = 1.0002 // the microphone clock runs 0.02 % slow
        val pts = (1..20_000).map { timeline.next((it * bufferUs * drift + rnd.nextDouble() * 20_000).toLong(), samples) }
        val steps = pts.drop(200).zipWithNext { a, b -> (b - a) - bufferUs }
        assertTrue("max step error ${steps.maxOf { abs(it) }}", steps.all { abs(it) < 500 })
        val expectedLast = 19_999 * bufferUs * drift
        assertTrue(abs(pts.last() - expectedLast) < 25_000)
    }
}
