package com.littlekenzy.lumencam.rendering.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePhotoWindowTest {

    private val pre = 1_500_000L
    private val post = 1_500_000L

    /** [seconds] of 60 fps frames with a key frame every half second. */
    private fun frames(seconds: Double): Pair<LongArray, BooleanArray> {
        val n = (seconds * 60).toInt()
        return LongArray(n) { it * 1_000_000L / 60 } to BooleanArray(n) { it % 30 == 0 }
    }

    private fun select(pts: LongArray, keys: BooleanArray, still: Long) =
        LivePhotoRingRecorder.selectClipWindow(pts, keys, still, pre, post)

    @Test
    fun stillSitsInTheMiddleOfTheMotion() {
        val (pts, keys) = frames(6.0)
        // Whatever the phase to the key frames, both halves stay close to the requested length.
        for (still in 2_000_000L..4_000_000L step 37_000L) {
            val w = select(pts, keys, still)!!
            assertTrue(keys[w.first])
            assertTrue("before: ${still - pts[w.first]}", still - pts[w.first] in 1_240_000L..1_760_000L)
            assertTrue("after: ${pts[w.last] - still}", pts[w.last] - still in 1_480_000L..1_500_000L)
            assertTrue("still: ${w.stillPtsUs - still}", kotlin.math.abs(w.stillPtsUs - still) <= 8_400L)
        }
    }

    @Test
    fun photoRightAfterOpeningTheCameraKeepsWhatThereIs() {
        val (pts, keys) = frames(2.0)
        val w = select(pts, keys, 400_000L)!!
        assertEquals(0, w.first)
        assertEquals(400_000.0, w.stillPtsUs.toDouble(), 8_400.0)
    }

    @Test
    fun stallDuringTheStillPicksTheNearestFrame() {
        val (allPts, allKeys) = frames(6.0)
        // The camera stops the preview for 400 ms while it takes the picture at 3.1 s.
        val keep = allPts.indices.filter { allPts[it] !in 3_050_000L..3_450_000L }
        val pts = LongArray(keep.size) { allPts[keep[it]] }
        val keys = BooleanArray(keep.size) { allKeys[keep[it]] }
        val w = select(pts, keys, 3_100_000L)!!
        assertTrue(w.stillPtsUs in 3_000_000L..3_050_000L)
    }

    @Test
    fun withoutKeyFrameThereIsNoClip() {
        val (pts, keys) = frames(1.0)
        assertNull(select(pts, BooleanArray(keys.size), 500_000L))
        assertNull(select(LongArray(0), BooleanArray(0), 0L))
    }
}
