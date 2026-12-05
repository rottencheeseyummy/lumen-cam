package com.littlekenzy.lumencam.rendering.encoder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivePhotoWindowTest {

    /** Generates 6 seconds of 30 fps PTS stamps with a keyframe every 1.0 second. */
    private fun makeRing(seconds: Int = 6, fps: Int = 30): Pair<LongArray, BooleanArray> {
        val n = seconds * fps
        val stepUs = 1_000_000L / fps
        val pts = LongArray(n) { it * stepUs }
        val keys = BooleanArray(n) { it % fps == 0 }
        return pts to keys
    }

    @Test
    fun flashLivePhoto_keepsFullPostRollAfterFlashAndTotalsAround3Seconds() {
        val (pts, keys) = makeRing(seconds = 6, fps = 30)
        // Flash capture finished at t = 3.2 s; recorder waited 1.8 s post-roll until t = 5.0 s.
        val flashFinishUs = 3_200_000L
        val w = LivePhotoRingRecorder.selectLiveClipWindow(
            ptsUs = pts,
            isKey = keys,
            requestedAnchorUs = flashFinishUs,
            preRollUs = 1_200_000L,
            postRollUs = 1_800_000L,
        )
        assertNotNull(w)
        w!!
        assertTrue("Clip must start on a keyframe", keys[w.startIndex])
        val startUs = pts[w.startIndex]
        val endUs = pts[w.endIndexInclusive]
        val postRollActual = endUs - w.anchorPtsUs
        val totalDuration = endUs - startUs
        assertTrue("Expected >= 1.75 s post-roll after flash, got ${postRollActual / 1e6} s", postRollActual >= 1_750_000L)
        assertTrue("Expected ~3.0 s total duration (2.8..3.8 s), got ${totalDuration / 1e6} s", totalDuration in 2_800_000L..3_800_000L)
        assertTrue("Anchor (flash-lit still) must lie inside the clip", w.anchorPtsUs in startUs..endUs)
    }

    @Test
    fun normalLivePhoto_centers3SecondWindowAroundShutter() {
        val (pts, keys) = makeRing(seconds = 6, fps = 30)
        val shutterUs = 3_000_000L
        val w = LivePhotoRingRecorder.selectLiveClipWindow(
            ptsUs = pts,
            isKey = keys,
            requestedAnchorUs = shutterUs,
            preRollUs = 1_500_000L,
            postRollUs = 1_500_000L,
        )
        assertNotNull(w)
        w!!
        assertTrue(keys[w.startIndex])
        val duration = pts[w.endIndexInclusive] - pts[w.startIndex]
        assertTrue("Expected >= 2.8 s duration, got ${duration / 1e6} s", duration >= 2_800_000L)
        assertEquals(shutterUs, w.anchorPtsUs)
    }
}
