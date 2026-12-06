package com.littlekenzy.lumencam.feature.livetovideo.domain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.LruCache
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.livetovideo.engine.ClipStabilizer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs

/**
 * Real-time preview engine for Live to Video (Section 6 & 7):
 *  - Starts in < 1 s and renders at tier-appropriate resolution (540p Low / 720p Mid / 1080p High)
 *  - Decodes one clip on demand with a bounded 36 MB LRU cache so peak RAM stays well below 400 MB
 *  - Deterministic timeline-to-source time mapping shared identically with the export pipeline!
 */
@Singleton
class RenderPreviewUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val frameCache = object : LruCache<String, Bitmap>(36 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.allocationByteCount
    }
    private val retrieverLock = Any()
    private val retrieverPool = LinkedHashMap<String, MediaMetadataRetriever>(4, 0.75f, true)

    data class TimelineFrameSample(
        val segmentA: TimelineSegment,
        val sourceTimeAUs: Long,
        val sourceTimeANextUs: Long?,
        val interpAlpha: Float,
        val kenBurnsZoomA: Float,
        val stabA: ClipStabilizer.FrameTransform,
        val inStillHoldA: Boolean = false,
        val segmentB: TimelineSegment? = null,
        val sourceTimeBUs: Long = 0L,
        val kenBurnsZoomB: Float = 1f,
        val stabB: ClipStabilizer.FrameTransform = ClipStabilizer.FrameTransform(1f, 0f, 0f),
        val transition: TransitionKind = TransitionKind.NONE,
        val transitionT: Float = 0f,
    )

    data class PreviewFrame(
        val primary: Bitmap,
        val secondary: Bitmap? = null,
        val transition: TransitionKind = TransitionKind.NONE,
        val transitionT: Float = 0f,
        val kenBurnsZoom: Float = 1f,
        val activeSegmentIndex: Int = 0,
        val activeVideoPath: String? = null,
        val activeStillUri: String? = null,
        val inStillHold: Boolean = false,
        val activeSourceTimeMs: Long = 0L,
        val activeSpeed: Float = 1f,
        val activeMuted: Boolean = false,
        val activeRotationDeg: Int = 0,
    )

    fun previewMaxShortEdge(tier: DeviceTier, reducedThermal: Boolean = false): Int {
        if (reducedThermal) return 480
        return when (tier) {
            DeviceTier.LOW -> 540
            DeviceTier.MID -> 720
            DeviceTier.HIGH -> 1080
        }
    }

    /**
     * Pure deterministic mapper from output timeline time [timelineUs] -> exact source timestamps,
     * interpolation alpha, Ken Burns zoom, stabilization and active transition overlap.
     * Shared identically between live preview and final export!
     */
    fun sampleAt(
        plan: TimelinePlan,
        settings: ExportSettings,
        timelineUs: Long,
    ): TimelineFrameSample? {
        if (plan.segments.isEmpty()) return null
        val tUs = timelineUs.coerceIn(0L, plan.actualDurationUs)

        // Start still hold -> hold first clip's key frame with gentle Ken Burns
        if (plan.startStillHoldUs > 0L && tUs < plan.startStillHoldUs) {
            val first = plan.segments.first()
            val p = (tUs.toFloat() / plan.startStillHoldUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val kb = if (settings.kenBurnsOnHold) 1f + settings.kenBurnsStrength * p else 1f
            val keyUs = first.source.keyFrameTimestampUs.coerceIn(0L, first.source.rawDurationUs)
            return TimelineFrameSample(
                segmentA = first,
                sourceTimeAUs = keyUs,
                sourceTimeANextUs = null,
                interpAlpha = 0f,
                kenBurnsZoomA = kb,
                stabA = ClipStabilizer.FrameTransform(1f, 0f, 0f),
                inStillHoldA = true,
            )
        }

        // End still hold -> hold last clip's key frame with gentle Ken Burns
        val endHoldStart = plan.actualDurationUs - plan.endStillHoldUs
        if (plan.endStillHoldUs > 0L && tUs >= endHoldStart) {
            val last = plan.segments.last()
            val p = ((tUs - endHoldStart).toFloat() / plan.endStillHoldUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val kb = if (settings.kenBurnsOnHold) 1f + settings.kenBurnsStrength * (1f - p * 0.5f) else 1f
            val keyUs = last.source.keyFrameTimestampUs.coerceIn(0L, last.source.rawDurationUs)
            return TimelineFrameSample(
                segmentA = last,
                sourceTimeAUs = keyUs,
                sourceTimeANextUs = null,
                interpAlpha = 0f,
                kenBurnsZoomA = kb,
                stabA = ClipStabilizer.FrameTransform(1f, 0f, 0f),
                inStillHoldA = true,
            )
        }

        // Find active segment(s) — during a transition window two adjacent segments overlap!
        var primarySeg = plan.segments.last()
        var nextSeg: TimelineSegment? = null
        var transKind = TransitionKind.NONE
        var transT = 0f

        for (i in plan.segments.indices) {
            val seg = plan.segments[i]
            if (tUs >= seg.timelineStartUs && tUs <= seg.timelineEndUs) {
                primarySeg = seg
                if (i < plan.segments.lastIndex && seg.transitionOut != TransitionKind.NONE && seg.transitionOutUs > 0L) {
                    val transStart = seg.timelineEndUs - seg.transitionOutUs
                    if (tUs >= transStart) {
                        nextSeg = plan.segments[i + 1]
                        transKind = seg.transitionOut
                        transT = ((tUs - transStart).toFloat() / seg.transitionOutUs.toFloat()).coerceIn(0f, 1f)
                    }
                }
                break
            }
        }

        val mappedA = mapSegmentTime(primarySeg, tUs - primarySeg.timelineStartUs, settings)
        val progA = ((tUs - primarySeg.timelineStartUs).toFloat() / primarySeg.outputDurationUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
        val stabA = ClipStabilizer.transformForFrame(settings.stabilization, primarySeg.source.analysis, progA)

        if (nextSeg != null) {
            val mappedB = mapSegmentTime(nextSeg, (tUs - nextSeg.timelineStartUs).coerceAtLeast(0L), settings)
            val progB = ((tUs - nextSeg.timelineStartUs).toFloat() / nextSeg.outputDurationUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val stabB = ClipStabilizer.transformForFrame(settings.stabilization, nextSeg.source.analysis, progB)
            return TimelineFrameSample(
                segmentA = primarySeg,
                sourceTimeAUs = mappedA.sourceUs,
                sourceTimeANextUs = mappedA.nextFrameUs,
                interpAlpha = mappedA.interpAlpha,
                kenBurnsZoomA = mappedA.kenBurnsZoom,
                stabA = stabA,
                inStillHoldA = mappedA.inStillHold,
                segmentB = nextSeg,
                sourceTimeBUs = mappedB.sourceUs,
                kenBurnsZoomB = mappedB.kenBurnsZoom,
                stabB = stabB,
                transition = transKind,
                transitionT = transT,
            )
        }

        return TimelineFrameSample(
            segmentA = primarySeg,
            sourceTimeAUs = mappedA.sourceUs,
            sourceTimeANextUs = mappedA.nextFrameUs,
            interpAlpha = mappedA.interpAlpha,
            kenBurnsZoomA = mappedA.kenBurnsZoom,
            stabA = stabA,
            inStillHoldA = mappedA.inStillHold,
        )
    }

    private data class MappedTime(
        val sourceUs: Long,
        val nextFrameUs: Long?,
        val interpAlpha: Float,
        val kenBurnsZoom: Float,
        val inStillHold: Boolean = false,
    )

    private fun mapSegmentTime(
        seg: TimelineSegment,
        localUs: Long,
        settings: ExportSettings,
    ): MappedTime {
        val clampedLocal = localUs.coerceIn(0L, seg.outputDurationUs)
        val spanUs = (seg.outPointUs - seg.inPointUs).coerceAtLeast(1L)
        val keyUs = (seg.overrides.customKeyFrameUs ?: seg.source.keyFrameTimestampUs)
            .let { if (it in seg.inPointUs..seg.outPointUs) it else (seg.inPointUs + seg.outPointUs) / 2L }

        if (seg.source.stillOnlyFallback) {
            val p = (clampedLocal.toFloat() / seg.outputDurationUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
            val kb = if (settings.kenBurnsOnHold) 1f + settings.kenBurnsStrength * p else 1f
            return MappedTime(0L, null, 0f, kb, inStillHold = true)
        }

        // Still-hold region centred around key frame -> showcase the crisp still photo!
        if (seg.holdDurationUs > 0L) {
            val motionDurUs = (seg.outputDurationUs - seg.holdDurationUs).coerceAtLeast(1L)
            val keyFraction = ((keyUs - seg.inPointUs).toDouble() / spanUs.toDouble()).coerceIn(0.15, 0.85)
            val holdStartLocal = (motionDurUs * keyFraction).toLong()
            val holdEndLocal = holdStartLocal + seg.holdDurationUs
            if (clampedLocal in holdStartLocal..holdEndLocal) {
                val hp = ((clampedLocal - holdStartLocal).toFloat() / seg.holdDurationUs.coerceAtLeast(1L)).coerceIn(0f, 1f)
                val kb = if (settings.kenBurnsOnHold) 1f + settings.kenBurnsStrength * hp else 1f
                return MappedTime(keyUs, null, 0f, kb, inStillHold = true)
            }
            val effectiveLocal = if (clampedLocal > holdEndLocal) clampedLocal - seg.holdDurationUs else clampedLocal
            return computePlayhead(seg, effectiveLocal, spanUs, keyUs)
        }

        return computePlayhead(seg, clampedLocal, spanUs, keyUs)
    }

    private fun computePlayhead(
        seg: TimelineSegment,
        effectiveLocalUs: Long,
        spanUs: Long,
        keyUs: Long,
    ): MappedTime {
        // Optional smooth speed ramp near the key frame (slow in -> slow out)
        val rawAdvanceUs = if (seg.speedRamp && seg.outputDurationUs > 0L) {
            val u = (effectiveLocalUs.toDouble() / seg.outputDurationUs.toDouble()).coerceIn(0.0, 1.0)
            // Ease curve slows down smoothly around u = 0.5
            val eased = u - 0.12 * kotlin.math.sin(u * 2.0 * Math.PI) / (2.0 * Math.PI)
            (eased * seg.outputDurationUs * seg.speed.toDouble()).toLong()
        } else {
            (effectiveLocalUs * seg.speed.toDouble()).toLong()
        }

        var posInSpan = when {
            seg.bounce -> {
                val cycle = spanUs * 2L
                val m = rawAdvanceUs % cycle
                if (m <= spanUs) m else cycle - m
            }
            seg.loopCount > 1 -> rawAdvanceUs % spanUs
            else -> rawAdvanceUs.coerceIn(0L, spanUs)
        }
        if (seg.reversed) posInSpan = (spanUs - posInSpan).coerceIn(0L, spanUs)

        val exactSourceUs = (seg.inPointUs + posInSpan).coerceIn(0L, seg.source.rawDurationUs)
        val srcFrameUs = (1_000_000.0 / seg.source.sourceFps.coerceIn(15f, 120f)).toLong().coerceAtLeast(8_000L)
        val prevFrameUs = (exactSourceUs / srcFrameUs) * srcFrameUs
        val nextFrameUs = (prevFrameUs + srcFrameUs).coerceAtMost(seg.source.rawDurationUs)
        val alpha = ((exactSourceUs - prevFrameUs).toFloat() / srcFrameUs.toFloat()).coerceIn(0f, 1f)
        val needNext = abs(nextFrameUs - prevFrameUs) > 1000L && alpha in 0.05f..0.95f
        return MappedTime(
            sourceUs = if (needNext) prevFrameUs else exactSourceUs,
            nextFrameUs = if (needNext) nextFrameUs else null,
            interpAlpha = if (needNext) alpha else 0f,
            kenBurnsZoom = 1f,
        )
    }

    /** Decodes a fast, memory-safe preview frame at [timelineUs] (<= 1080p/720p/540p by tier). */
    suspend fun renderPreviewFrame(
        plan: TimelinePlan,
        settings: ExportSettings,
        timelineUs: Long,
        tier: DeviceTier,
        reducedThermal: Boolean = false,
    ): PreviewFrame? = withContext(Dispatchers.IO) {
        val sample = sampleAt(plan, settings, timelineUs) ?: return@withContext null
        val maxEdge = previewMaxShortEdge(tier, reducedThermal)
        val bmpA = loadClipFrame(sample.segmentA.source, sample.sourceTimeAUs, maxEdge) ?: return@withContext null
        val bmpB = sample.segmentB?.let { loadClipFrame(it.source, sample.sourceTimeBUs, maxEdge) }
        PreviewFrame(
            primary = bmpA,
            secondary = bmpB,
            transition = sample.transition,
            transitionT = sample.transitionT,
            kenBurnsZoom = sample.kenBurnsZoomA,
            activeSegmentIndex = sample.segmentA.index,
            activeVideoPath = sample.segmentA.source.videoFilePath.takeIf { !sample.segmentA.source.stillOnlyFallback },
            activeStillUri = sample.segmentA.source.stillUri ?: sample.segmentA.source.sourceUri.takeIf { sample.segmentA.source.stillOnlyFallback },
            inStillHold = sample.inStillHoldA || sample.segmentA.source.stillOnlyFallback,
            activeSourceTimeMs = sample.sourceTimeAUs / 1000L,
            activeSpeed = sample.segmentA.speed,
            activeMuted = sample.segmentA.overrides.muted,
            activeRotationDeg = sample.segmentA.source.rotationDegrees,
        )
    }

    /** Fast thumbnail for the horizontal glass timeline strip. */
    suspend fun loadThumbnail(source: LivePhotoSource, maxSizePx: Int = 220): Bitmap? = withContext(Dispatchers.IO) {
        val keyUs = if (source.keyFrameTimestampUs >= 0L) source.keyFrameTimestampUs else source.rawDurationUs / 2L
        loadClipFrame(source, keyUs, maxSizePx)
    }

    fun clearPreviewCache() {
        frameCache.evictAll()
        synchronized(retrieverLock) {
            retrieverPool.values.forEach { runCatching { it.release() } }
            retrieverPool.clear()
        }
    }

    private fun loadClipFrame(source: LivePhotoSource, timeUs: Long, maxEdge: Int): Bitmap? {
        // Quantize preview lookup to 33 ms (~30 fps) with OPTION_CLOSEST so every real frame moves!
        val bucket = if (source.stillOnlyFallback) 0L else (timeUs / 33_000L)
        val cacheKey = "${source.id}_${bucket}_$maxEdge"
        frameCache.get(cacheKey)?.let { if (!it.isRecycled) return it }

        val bmp = if (source.videoFilePath != null && !source.stillOnlyFallback) {
            extractVideoFrame(source.videoFilePath, timeUs, maxEdge)
        } else {
            decodeStillBitmap(source.stillUri ?: source.sourceUri, source.rotationDegrees, maxEdge)
        } ?: decodeStillBitmap(source.stillUri ?: source.sourceUri, source.rotationDegrees, maxEdge)

        if (bmp != null) {
            frameCache.put(cacheKey, bmp)
        }
        return bmp
    }

    private fun extractVideoFrame(path: String, timeUs: Long, maxEdge: Int): Bitmap? {
        synchronized(retrieverLock) {
            val retriever = retrieverPool[path] ?: runCatching {
                if (retrieverPool.size >= 3) {
                    val oldest = retrieverPool.keys.first()
                    runCatching { retrieverPool.remove(oldest)?.release() }
                }
                MediaMetadataRetriever().apply { setDataSource(path) }.also { retrieverPool[path] = it }
            }.getOrNull() ?: return null

            return try {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, maxEdge, maxEdge)
                } else {
                    retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)?.let { raw ->
                        scaleDown(raw, maxEdge)
                    }
                }
            } catch (_: Throwable) {
                runCatching { retrieverPool.remove(path)?.release() }
                null
            }
        }
    }

    private fun decodeStillBitmap(uriString: String, rotationDeg: Int, maxEdge: Int): Bitmap? = runCatching {
        val uri = Uri.parse(uriString)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openUriStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longEdge = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = openUriStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val rotated = if (rotationDeg % 360 != 0) {
            val m = Matrix().apply { postRotate(rotationDeg.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also {
                if (it !== raw) raw.recycle()
            }
        } else raw
        scaleDown(rotated, maxEdge)
    }.getOrNull()

    private fun openUriStream(uri: Uri) = if (uri.scheme == "file") {
        java.io.File(uri.path.orEmpty()).takeIf { it.isFile }?.inputStream()
    } else {
        context.contentResolver.openInputStream(uri)
    }

    private fun scaleDown(src: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxEdge) return src
        val scale = maxEdge.toFloat() / longest.toFloat()
        val w = (src.width * scale).toInt().coerceAtLeast(16)
        val h = (src.height * scale).toInt().coerceAtLeast(16)
        return Bitmap.createScaledBitmap(src, w, h, true).also {
            if (it !== src) src.recycle()
        }
    }
}
