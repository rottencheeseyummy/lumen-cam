package com.littlekenzy.lumencam.feature.livetovideo

import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipAnalysis
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipOverrides
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.InterpolationMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoFormat
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import com.littlekenzy.lumencam.feature.livetovideo.domain.MusicTrackConfig
import com.littlekenzy.lumencam.feature.livetovideo.domain.SegmentPlaybackMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineStrategy
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.engine.TimelinePlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class TimelinePlannerTest {

    private fun fakeClip(
        index: Int,
        durationSec: Double = 3.0,
        motion: Float = 0.4f,
        sharpness: Float = 0.7f,
    ): LivePhotoSource = LivePhotoSource(
        id = "clip_$index",
        sourceUri = "content://media/$index",
        displayName = "LUMEN_${index}_MV.jpg",
        format = LivePhotoFormat.LUMENCAM_NATIVE,
        stillUri = "content://media/$index",
        videoFilePath = "/tmp/clip_$index.mp4",
        videoUri = "file:///tmp/clip_$index.mp4",
        keyFrameTimestampUs = (durationSec * 500_000.0).toLong(),
        rawDurationUs = (durationSec * 1_000_000.0).toLong(),
        width = 1920,
        height = 1080,
        sourceFps = 30f,
        analysis = ClipAnalysis(
            sourceId = "clip_$index",
            motionScorePer100Ms = List(10) { motion },
            averageMotion = motion,
            sharpness = sharpness,
            exposureQuality = 0.8f,
        ),
    )

    private fun assertExactWithinOneFrame(targetSec: Double, actualUs: Long, fps: Int) {
        val frameUs = 1_000_000L / fps
        val expectedUs = (targetSec * 1_000_000.0).toLong()
        assertTrue(
            "Expected ${expectedUs}us ± ${frameUs}us, got ${actualUs}us (diff=${abs(actualUs - expectedUs)}us)",
            abs(actualUs - expectedUs) <= frameUs + 1_000L,
        )
    }

    @Test
    fun allFiveStrategiesHitExactTargetDurationWithinOneFrame() {
        val clips = (1..6).map { fakeClip(it, durationSec = 3.0, motion = 0.2f + it * 0.1f) }
        for (strategy in TimelineStrategy.entries) {
            val settings = ExportSettings(
                targetDurationSec = 20.0,
                strategy = strategy,
                fps = 30,
                transition = TransitionKind.CROSSFADE,
                transitionDurationSec = 0.4,
            )
            val plan = TimelinePlanner.plan(clips, settings)
            assertEquals("Strategy $strategy must emit 6 segments", 6, plan.segments.size)
            assertExactWithinOneFrame(20.0, plan.actualDurationUs, 30)
        }
    }

    @Test
    fun singleClipEdgeCases_shorterAndLongerThanRaw() {
        val clip = listOf(fakeClip(1, durationSec = 3.0))
        // T shorter than clip (1.2 s)
        val shortPlan = TimelinePlanner.plan(
            clip,
            ExportSettings(targetDurationSec = 1.2, fps = 30, transition = TransitionKind.NONE),
        )
        assertExactWithinOneFrame(1.2, shortPlan.actualDurationUs, 30)
        assertEquals(SegmentPlaybackMode.TRIMMED, shortPlan.segments.first().playbackMode)

        // T far longer than clip (18.0 s)
        val longPlan = TimelinePlanner.plan(
            clip,
            ExportSettings(targetDurationSec = 18.0, fps = 30, transition = TransitionKind.NONE),
        )
        assertExactWithinOneFrame(18.0, longPlan.actualDurationUs, 30)
        assertTrue(longPlan.segments.first().playbackMode in setOf(SegmentPlaybackMode.LOOP, SegmentPlaybackMode.BOUNCE))
    }

    @Test
    fun fiftyClipsInTenSeconds_hitsExactTenSecondsWithoutCrashing() {
        val clips = (1..50).map { fakeClip(it, durationSec = 2.5) }
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(targetDurationSec = 10.0, fps = 30, transition = TransitionKind.CROSSFADE, transitionDurationSec = 0.2),
        )
        assertEquals(50, plan.segments.size)
        assertExactWithinOneFrame(10.0, plan.actualDurationUs, 30)
        assertTrue(plan.segments.all { it.outputDurationUs > 0L })
    }

    @Test
    fun workedExample_twoClipsToThirtySeconds_fillsViaLoopOrBounce() {
        val clips = listOf(fakeClip(1, durationSec = 3.0), fakeClip(2, durationSec = 3.0))
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(targetDurationSec = 30.0, fps = 30, transition = TransitionKind.CROSSFADE, transitionDurationSec = 0.5),
        )
        assertExactWithinOneFrame(30.0, plan.actualDurationUs, 30)
        assertTrue(plan.segments.all { it.playbackMode == SegmentPlaybackMode.LOOP || it.playbackMode == SegmentPlaybackMode.BOUNCE })
    }

    @Test
    fun workedExample_fifteenClipsToTenSeconds_trimsCleanlyToExactTenSeconds() {
        val clips = (1..15).map { fakeClip(it, durationSec = 3.0) }
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(targetDurationSec = 10.0, fps = 30, transition = TransitionKind.CROSSFADE, transitionDurationSec = 0.3),
        )
        assertEquals(15, plan.segments.size)
        assertExactWithinOneFrame(10.0, plan.actualDurationUs, 30)
        assertTrue("Each segment stays >= 0.5 s", plan.segments.all { it.outputDurationUs >= 500_000L })
    }

    @Test
    fun tenthSecondPrecision_13point7SecondsAt60Fps() {
        val clips = (1..4).map { fakeClip(it, durationSec = 3.0) }
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(targetDurationSec = 13.7, fps = 60, transition = TransitionKind.LIQUID_GLASS_MORPH, transitionDurationSec = 0.4),
        )
        assertExactWithinOneFrame(13.7, plan.actualDurationUs, 60)
    }

    @Test
    fun smartStrategyRespectsSlowMotionCapWithoutInterpolation() {
        val clips = listOf(fakeClip(1, durationSec = 2.0), fakeClip(2, durationSec = 2.0))
        val plan = TimelinePlanner.plan(
            sources = clips,
            settings = ExportSettings(
                targetDurationSec = 10.0,
                fps = 30,
                interpolation = InterpolationMethod.OFF,
                transition = TransitionKind.NONE,
            ),
            interpolationAvailable = false,
        )
        assertExactWithinOneFrame(10.0, plan.actualDurationUs, 30)
        // Without interpolation, speed must never go below 0.5x (2x slow-mo max)
        assertTrue(plan.segments.all { it.speed >= 0.5f - 1e-3f })
    }

    @Test
    fun manualStrategyLocksTotalWhenOneClipTrimmed() {
        val clips = (1..4).map { fakeClip(it, durationSec = 3.0) }
        val overrides = mapOf(
            "clip_1" to ClipOverrides(manualDurationSec = 6.0, lockedManual = true),
        )
        val plan = TimelinePlanner.plan(
            sources = clips,
            settings = ExportSettings(
                targetDurationSec = 15.0,
                strategy = TimelineStrategy.MANUAL,
                fps = 30,
                transition = TransitionKind.NONE,
            ),
            overridesById = overrides,
        )
        assertExactWithinOneFrame(15.0, plan.actualDurationUs, 30)
        assertEquals(6.0, plan.segments[0].outputDurationSec, 0.05)
        // Remaining 3 unlocked clips split the remaining 9.0 s (~3.0 s each)
        assertEquals(3.0, plan.segments[1].outputDurationSec, 0.1)
    }

    @Test
    fun startAndEndStillHoldsAccountedInExactTotal() {
        val clips = (1..3).map { fakeClip(it, durationSec = 3.0) }
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(
                targetDurationSec = 12.0,
                fps = 30,
                startStillHoldSec = 1.0,
                endStillHoldSec = 1.5,
                transition = TransitionKind.CROSSFADE,
                transitionDurationSec = 0.4,
            ),
        )
        assertExactWithinOneFrame(12.0, plan.actualDurationUs, 30)
        assertEquals(1_000_000L, plan.startStillHoldUs)
        assertEquals(1_500_000L, plan.endStillHoldUs)
    }

    @Test
    fun snapToBeatAlignsCutsWhilePreservingExactDuration() {
        val clips = (1..4).map { fakeClip(it, durationSec = 3.0) }
        val beats = listOf(0.0, 2.6, 5.2, 7.8, 10.4, 12.0)
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(
                targetDurationSec = 12.0,
                strategy = TimelineStrategy.EQUAL,
                fps = 30,
                transition = TransitionKind.NONE,
                music = MusicTrackConfig(
                    uri = "content://audio/1",
                    displayName = "beat.mp3",
                    snapToBeat = true,
                    detectedBeatsSec = beats,
                ),
            ),
        )
        assertExactWithinOneFrame(12.0, plan.actualDurationUs, 30)
        assertTrue("Expected cuts to snap toward beats", plan.snappedToBeats)
    }

    @Test
    fun plannerIs100PercentDeterministic() {
        val clips = (1..6).map { fakeClip(it, durationSec = 2.8, motion = 0.15f * it, sharpness = 0.5f + 0.05f * it) }
        val settings = ExportSettings(targetDurationSec = 20.0, strategy = TimelineStrategy.SMART, fps = 60)
        val a = TimelinePlanner.plan(clips, settings)
        val b = TimelinePlanner.plan(clips, settings)
        assertEquals(a, b)
    }

    @Test
    fun fillMethodTogglesRespectedWhenSlowMotionDisabled() {
        val clips = listOf(fakeClip(1, durationSec = 2.0))
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(
                targetDurationSec = 3.5,
                fps = 30,
                transition = TransitionKind.NONE,
                allowedFillMethods = setOf(FillMethod.STILL_HOLD),
            ),
        )
        assertExactWithinOneFrame(3.5, plan.actualDurationUs, 30)
        assertEquals(SegmentPlaybackMode.STILL_HOLD, plan.segments.first().playbackMode)
        assertEquals(1f, plan.segments.first().speed, 0.01f)
    }

    @Test
    fun smartDefaultAvoidsChoppyDeepSlowMoAndKeepsSmoothNaturalSpeed() {
        // 3 Live Photos (3 s each = 9 s raw) stretched to 15 s -> must stay smooth (~1.0x + photo hold)
        // instead of dropping to choppy 0.5x/0.25x slow-mo!
        val clips = (1..3).map { fakeClip(it, durationSec = 3.0) }
        val plan = TimelinePlanner.plan(
            clips,
            ExportSettings(
                targetDurationSec = 15.0,
                strategy = TimelineStrategy.SMART,
                fps = 30,
                transition = TransitionKind.CROSSFADE,
                transitionDurationSec = 0.4,
            ),
        )
        assertExactWithinOneFrame(15.0, plan.actualDurationUs, 30)
        assertTrue("Smart default must stay >= 0.75x smooth speed (got ${plan.segments.map { it.speed }})",
            plan.segments.all { it.speed >= 0.74f })
    }

    @Test
    fun defaultLivePhotoPausesBrieflyOnShutterPhotoWithZeroBoomerang() {
        val defaultSettings = ExportSettings(targetDurationSec = 15.0, fps = 30)
        assertTrue("Bounce (IG Boomerang) must be OFF by default", FillMethod.BOUNCE !in defaultSettings.allowedFillMethods)

        val clips = (1..3).map { fakeClip(it, durationSec = 3.0) }
        val plan = TimelinePlanner.plan(clips, defaultSettings)
        assertExactWithinOneFrame(15.0, plan.actualDurationUs, 30)
        assertTrue("No segment should bounce like an IG Boomerang by default", plan.segments.none { it.bounce })
        assertTrue(
            "Shutter photo pause should be ~1.0-1.1 s per cycle (got ${plan.segments.map { it.holdDurationUs }})",
            plan.segments.all { it.holdDurationUs in 900_000L..1_150_000L && it.speed >= 0.78f },
        )
    }

    @Test
    fun singleLivePhotoTo12Seconds_repeatsFourTimesLiveWithWideOutPhotoMoment() {
        val clip = listOf(fakeClip(1, durationSec = 3.0))
        val plan = TimelinePlanner.plan(
            clip,
            ExportSettings(targetDurationSec = 12.0, fps = 30, transition = TransitionKind.NONE),
        )
        assertExactWithinOneFrame(12.0, plan.actualDurationUs, 30)
        val seg = plan.segments.first()
        assertEquals(4, seg.loopCount)
        assertEquals("4× live", seg.label)
        assertTrue("Per-cycle photo hold should be ~1.1 s, got ${seg.holdDurationUs}", seg.holdDurationUs in 950_000L..1_150_000L)
        assertTrue("Must play forward (no boomerang)", !seg.bounce)

        // Verify wide-out (zoom-out pull-back) curve opens smoothly from 1.18x -> 1.00x
        val zStart = com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase.wideOutZoom(0f)
        val zMid = com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase.wideOutZoom(0.5f)
        val zEnd = com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase.wideOutZoom(1f)
        assertEquals(1.18f, zStart, 0.01f)
        assertTrue("Zoom must smoothly pull back / widen out ($zStart -> $zMid -> $zEnd)", zStart > zMid && zMid > zEnd)
        assertEquals(1.00f, zEnd, 0.001f)
    }
}
