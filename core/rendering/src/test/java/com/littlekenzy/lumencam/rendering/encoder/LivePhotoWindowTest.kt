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

    @Test
    fun postShutterLivePhoto_excludesAllPreShutterFramesAndStartsOnPostShutterKeyframe() {
        val (pts, keys) = makeRing(seconds = 6, fps = 30)
        // Simulate requestSyncFrame() emitting an IDR keyframe right after shutter tap at t = 2.50 s.
        val shutterTapUs = 2_500_000L
        val syncIdx = pts.indexOfFirst { it > shutterTapUs }
        keys[syncIdx] = true

        val w = LivePhotoRingRecorder.selectLiveClipWindow(
            ptsUs = pts,
            isKey = keys,
            requestedAnchorUs = shutterTapUs + 1L,
            preRollUs = 0L,
            postRollUs = 2_000_000L,
        )
        assertNotNull(w)
        w!!
        assertTrue("Clip must start on an IDR keyframe", keys[w.startIndex])
        assertTrue(
            "Start PTS (${pts[w.startIndex]}) must be strictly after shutter tap ($shutterTapUs) — zero pre-shutter motion",
            pts[w.startIndex] > shutterTapUs,
        )
        assertEquals("Anchor should align with clip start (0 us offset)", pts[w.startIndex], w.anchorPtsUs)
        val duration = pts[w.endIndexInclusive] - pts[w.startIndex]
        assertTrue("Expected full ~2.0 s post-roll duration, got ${duration / 1e6} s", duration in 1_900_000L..2_050_000L)
    }

    @Test
    fun postShutterLivePhoto_waitsForNextPeriodicKeyframeWithoutLeakingPriorFrames() {
        val (pts, keys) = makeRing(seconds = 6, fps = 30)
        // Even if an OEM encoder ignores requestSyncFrame, the next 1.0 s periodic keyframe at t = 3.0 s
        // must be chosen rather than walking backwards to t = 2.0 s (pre-shutter!).
        val shutterTapUs = 2_400_000L
        val w = LivePhotoRingRecorder.selectLiveClipWindow(
            ptsUs = pts,
            isKey = keys,
            requestedAnchorUs = shutterTapUs + 1L,
            preRollUs = 0L,
            postRollUs = 2_000_000L,
        )
        assertNotNull(w)
        w!!
        assertTrue("Clip must start on a keyframe", keys[w.startIndex])
        assertTrue("Must NEVER walk backwards before shutter tap", pts[w.startIndex] > shutterTapUs)
        val duration = pts[w.endIndexInclusive] - pts[w.startIndex]
        assertTrue("Expected full ~2.0 s post-roll after keyframe, got ${duration / 1e6} s", duration >= 1_950_000L)
    }

    @Test
    fun postShutterLivePhoto_60fpsCfrProducesFull2500msSmoothClip() {
        val (pts, keys) = makeRing(seconds = 4, fps = 60)
        // Fresh capture-gated 60 fps session starting at pts = 0 with immediate IDR keyframe.
        val w = LivePhotoRingRecorder.selectLiveClipWindow(
            ptsUs = pts,
            isKey = keys,
            requestedAnchorUs = 0L,
            preRollUs = 0L,
            postRollUs = 2_500_000L,
        )
        assertNotNull(w)
        w!!
        assertEquals(0, w.startIndex)
        assertTrue(keys[w.startIndex])
        val frameCount = w.endIndexInclusive - w.startIndex + 1
        assertTrue("Expected ~150 frames at locked 60 fps over 2.5 s, got $frameCount", frameCount >= 149)
        val duration = pts[w.endIndexInclusive] - pts[w.startIndex]
        assertTrue("Expected ~2.5 s duration, got ${duration / 1e6} s", duration in 2_450_000L..2_550_000L)
    }
}
