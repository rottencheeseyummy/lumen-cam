package com.littlekenzy.lumencam.feature.livetovideo.engine

import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipOverrides
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.InterpolationMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import com.littlekenzy.lumencam.feature.livetovideo.domain.SegmentPlaybackMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelinePlan
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineSegment
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineStrategy
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Deterministic timeline planner converting N [LivePhotoSource]s and a target duration T
 * into an exact-length [TimelinePlan] (accurate to within 1 frame of T).
 *
 * Pure Kotlin with zero Android dependencies — 100% deterministic for identical inputs.
 */
object TimelinePlanner {

    const val MIN_SEGMENT_US: Long = 500_000L // 0.5 s
    const val SHUTTER_PHOTO_PAUSE_US: Long = 1_100_000L // 1.1 s crisp shutter-photo wide-out beat per cycle
    const val MAX_SPEED_UP: Float = 2.0f
    const val MAX_SLOW_WITH_INTERP: Float = 4.0f
    const val MAX_SLOW_NO_INTERP: Float = 2.0f

    fun plan(
        sources: List<LivePhotoSource>,
        settings: ExportSettings,
        overridesById: Map<String, ClipOverrides> = emptyMap(),
        interpolationAvailable: Boolean = true,
    ): TimelinePlan {
        if (sources.isEmpty()) {
            val fps = resolveFps(sources, settings)
            return TimelinePlan(
                segments = emptyList(),
                targetDurationUs = 0L,
                actualDurationUs = 0L,
                effectiveFps = fps,
                totalFrames = 0,
                startStillHoldUs = 0L,
                endStillHoldUs = 0L,
                strategy = settings.strategy,
                usesInterpolation = false,
            )
        }

        val fps = resolveFps(sources, settings)
        val frameUs = 1_000_000.0 / fps.toDouble()
        val canInterpolate = interpolationAvailable && settings.interpolation != InterpolationMethod.OFF
        val maxSlowRatio = if (canInterpolate) MAX_SLOW_WITH_INTERP else MAX_SLOW_NO_INTERP

        val n = sources.size
        val transitionKindGlobal = settings.transition
        val requestedTransUs = if (transitionKindGlobal == TransitionKind.NONE) {
            0L
        } else {
            (settings.transitionDurationSec.coerceIn(0.1, 1.0) * 1_000_000.0).roundToLong()
        }

        // Start & end still holds (0..3 s)
        val rawStartHoldUs = (settings.startStillHoldSec.coerceIn(0.0, 3.0) * 1_000_000.0).roundToLong()
        val rawEndHoldUs = (settings.endStillHoldSec.coerceIn(0.0, 3.0) * 1_000_000.0).roundToLong()

        // Resolve target duration T (if unlocked in Natural mode, sum raw clip durations minus transitions)
        val targetDurationSec = if (!settings.durationLocked && settings.strategy == TimelineStrategy.NATURAL) {
            val rawSumUs = sources.sumOf { it.rawDurationUs.coerceAtLeast(MIN_SEGMENT_US) }
            val estTransUs = if (n > 1) requestedTransUs * (n - 1) else 0L
            ((rawSumUs + rawStartHoldUs + rawEndHoldUs - estTransUs).coerceAtLeast(MIN_SEGMENT_US)) / 1_000_000.0
        } else {
            settings.targetDurationSec.coerceIn(1.0, 300.0)
        }

        val totalFrames = max(1, (targetDurationSec * fps).roundToInt())
        val targetDurationUs = ((totalFrames.toLong() * 1_000_000L) / fps.toLong())

        // Clamp start/end holds so clips always have at least 40% of total duration
        val maxCombinedHoldsUs = (targetDurationUs * 0.40).roundToLong()
        val holdScale = if (rawStartHoldUs + rawEndHoldUs > maxCombinedHoldsUs && rawStartHoldUs + rawEndHoldUs > 0) {
            maxCombinedHoldsUs.toDouble() / (rawStartHoldUs + rawEndHoldUs).toDouble()
        } else 1.0
        val startHoldFrames = ((rawStartHoldUs * holdScale) / frameUs).roundToInt().coerceAtLeast(0)
        val endHoldFrames = ((rawEndHoldUs * holdScale) / frameUs).roundToInt().coerceAtLeast(0)
        val startHoldUs = (startHoldFrames.toLong() * 1_000_000L) / fps
        val endHoldUs = (endHoldFrames.toLong() * 1_000_000L) / fps

        val netClipsFrames = (totalFrames - startHoldFrames - endHoldFrames).coerceAtLeast(n.coerceAtMost(totalFrames))
        val netClipsUs = (netClipsFrames.toLong() * 1_000_000L) / fps

        // Effective minimum segment floor (0.5 s normally, gracefully reduced only if N clips can't fit in T)
        val effectiveMinSegUs = min(MIN_SEGMENT_US, max(100_000L, netClipsUs / n))

        // Determine per-cut transition overlaps capped at 35% of the average clip duration
        val avgNetClipUs = netClipsUs / n
        val maxSafeTransUs = min(requestedTransUs, (avgNetClipUs * 0.35).roundToLong())
        val transFramesPerCut = IntArray(max(0, n - 1)) { idx ->
            val ov = overridesById[sources[idx].id]
            val kind = ov?.transitionOutOverride ?: transitionKindGlobal
            if (kind == TransitionKind.NONE || maxSafeTransUs <= 0L) 0
            else (maxSafeTransUs / frameUs).roundToInt().coerceAtLeast(1)
        }
        val totalTransFrames = transFramesPerCut.sum()
        val grossClipFrames = netClipsFrames + totalTransFrames

        // Step 1: Allocate exact frame count per segment according to the chosen strategy
        val segFrames = allocateSegmentFrames(
            sources = sources,
            settings = settings,
            overridesById = overridesById,
            grossClipFrames = grossClipFrames,
            minSegFrames = max(1, (effectiveMinSegUs / frameUs).roundToInt()),
            fps = fps,
        )

        // Ensure every cut transition does not exceed 45% of either adjacent segment
        var transAdjusted = false
        for (i in 0 until n - 1) {
            val limit = (min(segFrames[i], segFrames[i + 1]) * 0.45).toInt()
            if (transFramesPerCut[i] > limit) {
                val delta = transFramesPerCut[i] - limit
                transFramesPerCut[i] = limit
                // Trim the freed overlap frames back from the longer of the two segments so net total stays exact!
                if (segFrames[i] >= segFrames[i + 1] && segFrames[i] - delta >= 1) {
                    segFrames[i] -= delta
                } else if (segFrames[i + 1] - delta >= 1) {
                    segFrames[i + 1] -= delta
                }
                transAdjusted = true
            }
        }
        if (transAdjusted) {
            // Re-verify exact frame total
            val currentNet = segFrames.sum() - transFramesPerCut.sum()
            val diff = netClipsFrames - currentNet
            if (diff != 0) {
                val idx = segFrames.indices.maxByOrNull { segFrames[it] } ?: 0
                segFrames[idx] = (segFrames[idx] + diff).coerceAtLeast(1)
            }
        }

        // Optional Step 1b: Snap internal cuts to detected music beats when enabled
        var snappedToBeats = false
        val beats = settings.music?.takeIf { it.snapToBeat }?.detectedBeatsSec.orEmpty()
        if (beats.isNotEmpty() && n > 1 && settings.strategy != TimelineStrategy.MANUAL) {
            snappedToBeats = snapCutsToBeats(
                segFrames = segFrames,
                transFramesPerCut = transFramesPerCut,
                startHoldFrames = startHoldFrames,
                beatsSec = beats,
                fps = fps,
                minSegFrames = max(1, (effectiveMinSegUs / frameUs).roundToInt()),
            )
        }

        // Step 2: Build concrete per-segment playback plan (in/out points, speed, hold, bounce, loop, labels)
        val segments = ArrayList<TimelineSegment>(n)
        var cursorFrames = startHoldFrames
        var anyInterpolation = false

        for (i in 0 until n) {
            val src = sources[i]
            val ov = overridesById[src.id] ?: ClipOverrides()
            val outFrames = segFrames[i]
            val outDurUs = (outFrames.toLong() * 1_000_000L) / fps
            val transInFrames = if (i == 0) 0 else transFramesPerCut[i - 1]
            val transOutFrames = if (i == n - 1) 0 else transFramesPerCut[i]
            val transInKind = if (i == 0 || transInFrames == 0) {
                TransitionKind.NONE
            } else {
                overridesById[sources[i - 1].id]?.transitionOutOverride ?: transitionKindGlobal
            }
            val transOutKind = if (i == n - 1 || transOutFrames == 0) {
                TransitionKind.NONE
            } else {
                ov.transitionOutOverride ?: transitionKindGlobal
            }

            val planned = planSingleSegment(
                index = i,
                source = src,
                overrides = ov,
                outFrames = outFrames,
                outDurUs = outDurUs,
                fps = fps,
                settings = settings,
                maxSlowRatio = maxSlowRatio,
                transIn = transInKind,
                transInUs = (transInFrames.toLong() * 1_000_000L) / fps,
                transOut = transOutKind,
                transOutUs = (transOutFrames.toLong() * 1_000_000L) / fps,
                timelineStartUs = (cursorFrames.toLong() * 1_000_000L) / fps,
                timelineEndUs = ((cursorFrames + outFrames).toLong() * 1_000_000L) / fps,
            )
            if (planned.speed < 0.98f || fps > src.sourceFps * 1.15f) {
                anyInterpolation = true
            }
            segments += planned
            cursorFrames += outFrames - transOutFrames
        }

        val actualEndFrames = (if (segments.isEmpty()) 0 else cursorFrames) + endHoldFrames
        val actualDurationUs = (actualEndFrames.toLong() * 1_000_000L) / fps

        return TimelinePlan(
            segments = segments,
            targetDurationUs = targetDurationUs,
            actualDurationUs = actualDurationUs,
            effectiveFps = fps,
            totalFrames = actualEndFrames,
            startStillHoldUs = startHoldUs,
            endStillHoldUs = endHoldUs,
            strategy = settings.strategy,
            usesInterpolation = anyInterpolation && canInterpolate,
            snappedToBeats = snappedToBeats,
        )
    }

    private fun resolveFps(sources: List<LivePhotoSource>, settings: ExportSettings): Int {
        if (settings.fps > 0) return settings.fps.coerceIn(24, 60)
        val srcFps = sources.firstOrNull { !it.stillOnlyFallback }?.sourceFps ?: 30f
        return when {
            srcFps >= 55f -> 60
            srcFps >= 45f -> 50
            srcFps >= 27f -> 30
            srcFps >= 24.5f -> 25
            else -> 24
        }
    }

    private fun allocateSegmentFrames(
        sources: List<LivePhotoSource>,
        settings: ExportSettings,
        overridesById: Map<String, ClipOverrides>,
        grossClipFrames: Int,
        minSegFrames: Int,
        fps: Int,
    ): IntArray {
        val n = sources.size
        val out = IntArray(n)

        when (settings.strategy) {
            TimelineStrategy.EQUAL -> {
                val base = max(1, grossClipFrames / n)
                var rem = grossClipFrames - base * n
                for (i in 0 until n) {
                    out[i] = base + if (rem > 0) { rem--; 1 } else 0
                }
            }

            TimelineStrategy.MANUAL -> {
                var lockedSum = 0
                val unlockedIndices = ArrayList<Int>()
                for (i in 0 until n) {
                    val ov = overridesById[sources[i].id]
                    if (ov?.manualDurationSec != null) {
                        val f = max(1, (ov.manualDurationSec * fps).roundToInt())
                        out[i] = f
                        if (ov.lockedManual || unlockedIndices.size < n - 1) {
                            lockedSum += f
                        } else {
                            unlockedIndices += i
                        }
                    } else {
                        unlockedIndices += i
                    }
                }
                val remaining = grossClipFrames - lockedSum
                if (unlockedIndices.isNotEmpty() && remaining >= unlockedIndices.size) {
                    val base = remaining / unlockedIndices.size
                    var rem = remaining - base * unlockedIndices.size
                    for (idx in unlockedIndices) {
                        out[idx] = base + if (rem > 0) { rem--; 1 } else 0
                    }
                } else {
                    // Scale proportionally so locked total T is strictly preserved
                    val rawTotal = out.mapIndexed { i, v -> if (v > 0) v else max(1, grossClipFrames / n) }.sum().coerceAtLeast(1)
                    val weights = DoubleArray(n) { i ->
                        (if (out[i] > 0) out[i] else max(1, grossClipFrames / n)).toDouble() / rawTotal
                    }
                    distributeByWeights(weights, grossClipFrames, 1, out)
                }
            }

            TimelineStrategy.NATURAL -> {
                val weights = DoubleArray(n) { i ->
                    sources[i].rawDurationUs.coerceAtLeast(MIN_SEGMENT_US).toDouble()
                }
                distributeByWeights(weights, grossClipFrames, minSegFrames, out)
            }

            TimelineStrategy.KEY_FRAME_FOCUS -> {
                // Equal core focus plus slight bias for sharper clips
                val weights = DoubleArray(n) { i ->
                    val sharp = sources[i].analysis?.sharpness ?: 0.6f
                    0.85 + 0.30 * sharp
                }
                distributeByWeights(weights, grossClipFrames, minSegFrames, out)
            }

            TimelineStrategy.SMART -> {
                val weights = DoubleArray(n) { i ->
                    val a = sources[i].analysis
                    val motion = a?.averageMotion?.coerceIn(0.08f, 1f) ?: 0.35f
                    val quality = a?.qualityScore?.coerceIn(0.15f, 1f) ?: 0.65f
                    val durFactor = (sources[i].rawDurationSec.coerceIn(0.8, 6.0) / 3.0)
                    // Balanced weight: motion + sharpness/exposure quality + gentle raw duration affinity
                    (0.45 * motion + 0.35 * quality + 0.20 * durFactor).coerceIn(0.25, 2.0)
                }
                distributeByWeights(weights, grossClipFrames, minSegFrames, out)
            }
        }
        return out
    }

    private fun distributeByWeights(
        weights: DoubleArray,
        totalFrames: Int,
        minFramesPerClip: Int,
        out: IntArray,
    ) {
        val n = weights.size
        val floorPerClip = min(minFramesPerClip, max(1, totalFrames / n))
        val distributable = (totalFrames - floorPerClip * n).coerceAtLeast(0)
        val sumW = weights.sum().takeIf { it > 1e-9 } ?: n.toDouble()
        val exact = DoubleArray(n) { floorPerClip + distributable * (weights[it] / sumW) }
        var assigned = 0
        for (i in 0 until n) {
            out[i] = exact[i].toInt().coerceAtLeast(1)
            assigned += out[i]
        }
        var diff = totalFrames - assigned
        if (diff > 0) {
            // Largest remainder method (Hamilton apportionment) — 100% deterministic
            val order = (0 until n).sortedWith(compareByDescending<Int> { exact[it] - out[it] }.thenBy { it })
            var k = 0
            while (diff > 0) {
                out[order[k % n]]++
                diff--
                k++
            }
        } else if (diff < 0) {
            val order = (0 until n).sortedWith(compareByDescending<Int> { out[it] }.thenBy { it })
            var k = 0
            while (diff < 0) {
                val idx = order[k % n]
                if (out[idx] > 1) {
                    out[idx]--
                    diff++
                }
                k++
                if (k > n * 100) break
            }
        }
    }

    private fun snapCutsToBeats(
        segFrames: IntArray,
        transFramesPerCut: IntArray,
        startHoldFrames: Int,
        beatsSec: List<Double>,
        fps: Int,
        minSegFrames: Int,
    ): Boolean {
        var anySnapped = false
        val maxShiftFrames = (0.35 * fps).roundToInt()
        var cursor = startHoldFrames
        for (i in 0 until segFrames.size - 1) {
            val cutFrame = cursor + segFrames[i] - transFramesPerCut[i] / 2
            val cutSec = cutFrame.toDouble() / fps
            val nearestBeat = beatsSec.minByOrNull { abs(it - cutSec) }
            if (nearestBeat != null) {
                val beatFrame = (nearestBeat * fps).roundToInt()
                val shift = (beatFrame - cutFrame).coerceIn(-maxShiftFrames, maxShiftFrames)
                if (shift != 0 &&
                    segFrames[i] + shift >= minSegFrames &&
                    segFrames[i + 1] - shift >= minSegFrames
                ) {
                    segFrames[i] += shift
                    segFrames[i + 1] -= shift
                    anySnapped = true
                }
            }
            cursor += segFrames[i] - transFramesPerCut[i]
        }
        return anySnapped
    }

    private fun planSingleSegment(
        index: Int,
        source: LivePhotoSource,
        overrides: ClipOverrides,
        outFrames: Int,
        outDurUs: Long,
        fps: Int,
        settings: ExportSettings,
        maxSlowRatio: Float,
        transIn: TransitionKind,
        transInUs: Long,
        transOut: TransitionKind,
        transOutUs: Long,
        timelineStartUs: Long,
        timelineEndUs: Long,
    ): TimelineSegment {
        val rawDurUs = source.rawDurationUs.coerceAtLeast(100_000L)
        val keyUs = (overrides.customKeyFrameUs ?: source.keyFrameTimestampUs)
            .let { if (it in 0L..rawDurUs) it else rawDurUs / 2L }

        // Still-only clip: full duration is a still hold with Ken Burns
        if (source.stillOnlyFallback) {
            val label = String.format(Locale.US, "hold %.1f s", outDurUs / 1_000_000.0)
            return TimelineSegment(
                index = index,
                source = source,
                inPointUs = 0L,
                outPointUs = 0L,
                outputDurationUs = outDurUs,
                speed = 1f,
                holdFrames = outFrames,
                holdDurationUs = outDurUs,
                bounce = false,
                loopCount = 1,
                reversed = false,
                speedRamp = false,
                transitionIn = transIn,
                transitionInUs = transInUs,
                transitionOut = transOut,
                transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.STILL_HOLD,
                label = label,
                overrides = overrides,
                timelineStartUs = timelineStartUs,
                timelineEndUs = timelineEndUs,
            )
        }

        // User explicit speed override (0.25x..4x)
        overrides.speedOverride?.let { forcedSpeed ->
            val spd = forcedSpeed.coerceIn(0.25f, 4.0f)
            val neededRawUs = (outDurUs * spd.toDouble()).roundToLong()
            val (inUs, outUs) = centeredWindow(rawDurUs, keyUs, min(rawDurUs, neededRawUs))
            val playedOutUs = ((outUs - inUs) / spd.toDouble()).roundToLong()
            val extraHoldUs = (outDurUs - playedOutUs).coerceAtLeast(0L)
            val holdFrames = ((extraHoldUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            val mode = when {
                spd < 0.98f -> SegmentPlaybackMode.SLOW_MOTION
                spd > 1.02f -> SegmentPlaybackMode.SPEED_UP
                else -> SegmentPlaybackMode.NORMAL
            }
            val label = when {
                spd < 0.98f -> String.format(Locale.US, "%.2g× slow", spd)
                spd > 1.02f -> String.format(Locale.US, "%.2g×", spd)
                else -> "1.0×"
            }
            return TimelineSegment(
                index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                outputDurationUs = outDurUs, speed = spd, holdFrames = holdFrames,
                holdDurationUs = extraHoldUs, bounce = false, loopCount = 1,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = mode, label = label, overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // Key-frame focus strategy: hold at key frame for adjustable 0.3..2.0 s
        if (settings.strategy == TimelineStrategy.KEY_FRAME_FOCUS) {
            val reqHoldUs = (settings.keyFrameHoldSec.coerceIn(0.3, 2.0) * 1_000_000.0).roundToLong()
            val holdUs = min(reqHoldUs, (outDurUs * 0.65).roundToLong())
            val motionOutUs = (outDurUs - holdUs).coerceAtLeast(100_000L)
            val (inUs, outUs) = centeredWindow(rawDurUs, keyUs, min(rawDurUs, motionOutUs))
            val speed = ((outUs - inUs).toDouble() / motionOutUs.toDouble()).toFloat()
                .coerceIn(1f / maxSlowRatio, MAX_SPEED_UP)
            val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            return TimelineSegment(
                index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                outputDurationUs = outDurUs, speed = speed, holdFrames = holdFrames,
                holdDurationUs = holdUs, bounce = false, loopCount = 1,
                reversed = overrides.reversed, speedRamp = true,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.STILL_HOLD,
                label = String.format(Locale.US, "hold %.1f s", holdUs / 1_000_000.0),
                overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // Case A: Raw clip matches target segment closely (within ~18%) -> 1x complete Live Photo cycle
        val ratio = outDurUs.toDouble() / rawDurUs.toDouble()
        val hasShutterPhoto = source.stillUri != null && source.keyFrameTimestampUs >= 0L
        val allowed = settings.allowedFillMethods
        val allowSlow = FillMethod.SLOW_MOTION in allowed && settings.strategy != TimelineStrategy.NATURAL
        val allowHold = FillMethod.STILL_HOLD in allowed
        val allowBounce = FillMethod.BOUNCE in allowed
        val allowLoop = FillMethod.LOOP in allowed

        if (ratio in 0.94..1.20) {
            if (hasShutterPhoto && allowHold && outDurUs >= 1_500_000L && settings.strategy != TimelineStrategy.NATURAL) {
                val holdUs = min(SHUTTER_PHOTO_PAUSE_US, (outDurUs * 0.38).roundToLong())
                val motionUs = (outDurUs - holdUs).coerceAtLeast(600_000L)
                val (inUs, outUs) = centeredWindow(rawDurUs, keyUs, min(rawDurUs, motionUs))
                val spd = ((outUs - inUs).toDouble() / motionUs.toDouble()).toFloat().coerceIn(0.82f, 1.0f)
                val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
                return TimelineSegment(
                    index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                    outputDurationUs = outDurUs, speed = spd, holdFrames = holdFrames,
                    holdDurationUs = holdUs, bounce = false, loopCount = 1,
                    reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                    transitionIn = transIn, transitionInUs = transInUs,
                    transitionOut = transOut, transitionOutUs = transOutUs,
                    playbackMode = SegmentPlaybackMode.NORMAL,
                    label = "1× live",
                    overrides = overrides,
                    timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
                )
            }
            return TimelineSegment(
                index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
                outputDurationUs = outDurUs, speed = (rawDurUs.toDouble() / outDurUs.toDouble()).toFloat(),
                holdFrames = 0, holdDurationUs = 0L, bounce = false, loopCount = 1,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.NORMAL,
                label = "1.0×", overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // Case B: Raw clip LONGER than allotted segment -> trim around key frame or speed up <= 2x
        if (rawDurUs > outDurUs) {
            val highMotion = (source.analysis?.averageMotion ?: 0.3f) >= 0.55f
            val canSpeedUp = settings.strategy == TimelineStrategy.SMART && highMotion &&
                (rawDurUs.toDouble() / outDurUs.toDouble()) <= MAX_SPEED_UP
            if (canSpeedUp) {
                val spd = (rawDurUs.toDouble() / outDurUs.toDouble()).toFloat().coerceIn(1.05f, MAX_SPEED_UP)
                return TimelineSegment(
                    index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
                    outputDurationUs = outDurUs, speed = spd, holdFrames = 0, holdDurationUs = 0L,
                    bounce = false, loopCount = 1, reversed = overrides.reversed,
                    speedRamp = overrides.speedRampAtKeyFrame,
                    transitionIn = transIn, transitionInUs = transInUs,
                    transitionOut = transOut, transitionOutUs = transOutUs,
                    playbackMode = SegmentPlaybackMode.SPEED_UP,
                    label = String.format(Locale.US, "%.1f×", spd), overrides = overrides,
                    timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
                )
            }
            val (inUs, outUs) = centeredWindow(rawDurUs, keyUs, outDurUs)
            return TimelineSegment(
                index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                outputDurationUs = outDurUs, speed = 1f, holdFrames = 0, holdDurationUs = 0L,
                bounce = false, loopCount = 1, reversed = overrides.reversed,
                speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.TRIMMED,
                label = "trimmed", overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // Case C: Raw clip SHORTER than allotted segment ->
        //   Core Live-to-Video concept: repeat the complete Live Photo K times (2x, 3x, 4x, 5x...)
        //   determined by the user's chosen duration T! Each cycle plays smooth ~1.0x Live motion
        //   with a snappy 0.5 s shutter-photo freeze (NEVER a 5–12 s frozen photo, NEVER boomerang!).
        val slowOnlyMode = allowSlow && !allowHold && !allowBounce && !allowLoop

        // 1. Default multi-cycle Live Photo repeat ("2x live", "4x live", "5x live"...)
        if (allowLoop && ratio >= 1.45) {
            val nominalCycleUs = rawDurUs.toDouble()
            val loops = (outDurUs.toDouble() / nominalCycleUs).roundToInt().coerceAtLeast(2)
            val cycleDurUs = (outDurUs / loops).coerceAtLeast(500_000L)
            val perCycleHoldUs = if (hasShutterPhoto && allowHold && cycleDurUs >= 1_500_000L) {
                min(SHUTTER_PHOTO_PAUSE_US, (cycleDurUs * 0.38).roundToLong())
            } else 0L
            val motionPerCycleUs = (cycleDurUs - perCycleHoldUs).coerceAtLeast(400_000L)
            // Keep smooth ~1.0x speed inside each cycle (trim slightly if cycle < raw, or gentle 0.80..1.0x if slightly > raw)
            val (inUs, outUs) = if (rawDurUs > motionPerCycleUs) {
                centeredWindow(rawDurUs, keyUs, motionPerCycleUs)
            } else {
                0L to rawDurUs
            }
            val spd = ((outUs - inUs).toDouble() / motionPerCycleUs.toDouble()).toFloat()
                .coerceIn(0.78f, 1.05f)
            val holdFramesPerCycle = ((perCycleHoldUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            return TimelineSegment(
                index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                outputDurationUs = outDurUs, speed = spd, holdFrames = holdFramesPerCycle * loops,
                holdDurationUs = perCycleHoldUs, bounce = false, loopCount = loops,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.LOOP,
                label = "${loops}× live",
                overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // 2. Mild stretch (1.20x..1.45x): 1x Live Photo with 1.1 s shutter photo wide-out + gentle speed fit
        if (allowHold && ratio < 1.45) {
            val holdUs = min(SHUTTER_PHOTO_PAUSE_US, (outDurUs * 0.38).roundToLong().coerceAtLeast(850_000L))
            val motionUs = (outDurUs - holdUs).coerceAtLeast(500_000L)
            val (inUs, outUs) = if (rawDurUs > motionUs) centeredWindow(rawDurUs, keyUs, motionUs) else (0L to rawDurUs)
            val spd = ((outUs - inUs).toDouble() / motionUs.toDouble()).toFloat().coerceIn(0.80f, 1.0f)
            val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            return TimelineSegment(
                index = index, source = source, inPointUs = inUs, outPointUs = outUs,
                outputDurationUs = outDurUs, speed = spd, holdFrames = holdFrames,
                holdDurationUs = holdUs, bounce = false, loopCount = 1,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.STILL_HOLD,
                label = "1× live",
                overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // 3. Opt-in Bounce (ONLY when explicitly enabled by user and Loop disabled)
        if (allowBounce && ratio <= 3.0) {
            val bounceRawUs = rawDurUs * 2L
            val holdUs = (outDurUs - bounceRawUs).coerceAtLeast(0L)
            val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            return TimelineSegment(
                index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
                outputDurationUs = outDurUs, speed = 1f, holdFrames = holdFrames,
                holdDurationUs = holdUs, bounce = true, loopCount = 1,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.BOUNCE,
                label = "1.0× bounce", overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // 4. Slow-motion when user disabled Loop & Hold (or slow-only mode)
        val effectiveAutoSlowCap = if (slowOnlyMode) maxSlowRatio.toDouble() else min(maxSlowRatio.toDouble(), 1.5)
        if (allowSlow && ratio <= effectiveAutoSlowCap) {
            val spd = (rawDurUs.toDouble() / outDurUs.toDouble()).toFloat().coerceIn(1f / maxSlowRatio, 0.99f)
            return TimelineSegment(
                index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
                outputDurationUs = outDurUs, speed = spd, holdFrames = 0, holdDurationUs = 0L,
                bounce = false, loopCount = 1, reversed = overrides.reversed,
                speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.SLOW_MOTION,
                label = String.format(Locale.US, "%.2g× slow", spd), overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // 5. Explicit Still-Hold only mode (when Loop was disabled by user)
        if (allowHold) {
            val holdUs = (outDurUs - rawDurUs).coerceAtLeast(0L)
            val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
            return TimelineSegment(
                index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
                outputDurationUs = outDurUs, speed = 1f, holdFrames = holdFrames,
                holdDurationUs = holdUs, bounce = false, loopCount = 1,
                reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
                transitionIn = transIn, transitionInUs = transInUs,
                transitionOut = transOut, transitionOutUs = transOutUs,
                playbackMode = SegmentPlaybackMode.STILL_HOLD,
                label = String.format(Locale.US, "hold %.1f s", holdUs / 1_000_000.0),
                overrides = overrides,
                timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
            )
        }

        // Fallback if all fill methods were disabled by user: safe key-frame hold
        val holdUs = (outDurUs - rawDurUs).coerceAtLeast(0L)
        val holdFrames = ((holdUs.toDouble() * fps) / 1_000_000.0).roundToInt()
        return TimelineSegment(
            index = index, source = source, inPointUs = 0L, outPointUs = rawDurUs,
            outputDurationUs = outDurUs, speed = 1f, holdFrames = holdFrames,
            holdDurationUs = holdUs, bounce = false, loopCount = 1,
            reversed = overrides.reversed, speedRamp = overrides.speedRampAtKeyFrame,
            transitionIn = transIn, transitionInUs = transInUs,
            transitionOut = transOut, transitionOutUs = transOutUs,
            playbackMode = SegmentPlaybackMode.STILL_HOLD,
            label = String.format(Locale.US, "hold %.1f s", holdUs / 1_000_000.0),
            overrides = overrides,
            timelineStartUs = timelineStartUs, timelineEndUs = timelineEndUs,
        )
    }

    private fun centeredWindow(rawDurUs: Long, keyUs: Long, windowUs: Long): Pair<Long, Long> {
        val w = windowUs.coerceIn(100_000L, rawDurUs)
        var start = keyUs - w / 2L
        var end = start + w
        if (start < 0L) {
            end -= start
            start = 0L
        }
        if (end > rawDurUs) {
            start = (start - (end - rawDurUs)).coerceAtLeast(0L)
            end = rawDurUs
        }
        return start to end
    }
}
