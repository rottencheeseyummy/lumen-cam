package com.littlekenzy.lumencam.rendering.encoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.littlekenzy.lumencam.domain.camera.LivePhotoRecorder
import com.littlekenzy.lumencam.rendering.pipeline.CameraRenderer
import com.littlekenzy.lumencam.rendering.pipeline.RenderSink
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Live Photo engine: keeps the H.264 encoder warm while armed so shutter press has zero
 * cold-start latency.
 *
 * By default (`preRollMs == 0L`), capture is **strictly post-shutter**: at the exact instant the
 * user clicks the shutter button, we record the strict cutoff timestamp of already-submitted
 * pre-shutter frames, request an immediate IDR sync frame (`PARAMETER_KEY_REQUEST_SYNC_FRAME`),
 * record smooth 30/60 fps motion for `postRollMs` (~2.0 s), and mux ONLY samples starting at the
 * first post-shutter keyframe — guaranteeing zero pre-shutter aiming/lifting motion leaks into
 * the saved Live Photo.
 *
 * If a caller explicitly passes `preRollMs > 0L`, the rolling ring buffer supports pre+post
 * window muxing as well.
 */
class LivePhotoRingRecorder(private val renderer: CameraRenderer) : LivePhotoRecorder {

    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
        val isKey: Boolean get() = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
    }

    private val minHistoryUs = 5_500_000L
    private val maxBytes = 28L * 1024 * 1024

    private val _armed = MutableStateFlow(false)
    override val isArmed: StateFlow<Boolean> = _armed.asStateFlow()

    private val lock = Any()
    private val ring = ArrayDeque<Sample>()
    private var ringBytes = 0L
    private var format: MediaFormat? = null
    private var encoder: SurfaceVideoEncoder? = null
    private var sink: RenderSink? = null
    @Volatile private var activeCaptures = 0
    @Volatile private var lastSubmittedPtsUs = -1L

    override fun arm(width: Int, height: Int) {
        if (_armed.value) return
        val scale = minOf(1f, 1440f / maxOf(width, height))
        val w = SurfaceVideoEncoder.align16((width * scale).toInt())
        val h = SurfaceVideoEncoder.align16((height * scale).toInt())
        val enc = try {
            // High bitrate + realtime priority + no B-frames (API 29+) for silky 30/60 fps motion.
            SurfaceVideoEncoder(
                width = w,
                height = h,
                bitrate = 10_000_000,
                frameRate = 60,
                iFrameIntervalSec = 1,
                preferHevc = false,
                realtime = true,
                onFormat = { synchronized(lock) { format = it } },
                onSample = { buf, info -> push(buf, info) },
            )
        } catch (t: Throwable) {
            Log.w("LivePhoto", "Live Photo encoder unavailable", t)
            return
        }
        encoder = enc
        lastSubmittedPtsUs = -1L
        var lastRawNs = -1L
        var accPtsNs = 0L
        val s = RenderSink(enc.inputSurface, enc.width, enc.height) { frameTsNs, wallNowNs ->
            // Delta-accumulate hardware camera sensor timestamps for jitter-free 30/60 fps pacing,
            // while remaining immune to sensor-clock discontinuities on lens switches or HAL stalls.
            val raw = if (frameTsNs > 0L) frameTsNs else wallNowNs
            if (lastRawNs < 0L) {
                lastRawNs = raw
                lastSubmittedPtsUs = 0L
                return@RenderSink 0L
            }
            val delta = raw - lastRawNs
            if (delta in 0L until 12_000_000L) return@RenderSink null
            lastRawNs = raw
            accPtsNs += if (delta in 12_000_000L..500_000_000L) delta else 33_333_333L
            lastSubmittedPtsUs = accPtsNs / 1000L
            accPtsNs
        }
        sink = s
        renderer.addSink(s)
        _armed.value = true
    }

    private fun push(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
        val bytes = ByteArray(info.size)
        buf.get(bytes)
        synchronized(lock) {
            ring.addLast(Sample(bytes, info.presentationTimeUs, info.flags))
            ringBytes += bytes.size
            val newest = info.presentationTimeUs
            while (true) {
                val nextKey = ring.withIndex().firstOrNull { it.index > 0 && it.value.isKey } ?: break
                val tooOld = nextKey.value.ptsUs <= newest - minHistoryUs
                if (!tooOld && ringBytes < maxBytes) break
                repeat(nextKey.index) { ringBytes -= ring.removeFirst().data.size }
            }
        }
    }

    override fun disarm() {
        if (!_armed.value) return
        _armed.value = false
        // Give any in-flight capture() a moment to snapshot the ring before we tear down
        // (e.g. user shoots a Live Photo and taps the Gallery thumbnail within 1.5 s).
        val deadline = System.currentTimeMillis() + 350
        while (activeCaptures > 0 && System.currentTimeMillis() < deadline) {
            runCatching { Thread.sleep(20) }
        }
        val s = sink
        val e = encoder
        sink = null
        encoder = null
        lastSubmittedPtsUs = -1L
        runBlocking { s?.let { renderer.removeSink(it) } }
        e?.finish(1000)
        synchronized(lock) {
            ring.clear(); ringBytes = 0; format = null
        }
    }

    override suspend fun capture(
        output: File,
        orientationHint: Int,
        postRollMs: Long,
        preRollMs: Long,
    ): Long? {
        if (!_armed.value) return null
        activeCaptures++
        val preUs = preRollMs.coerceAtLeast(0L) * 1000L
        val postUs = postRollMs.coerceAtLeast(500L) * 1000L
        val snapshot = try {
            val lastDrainedPtsUs = synchronized(lock) { ring.lastOrNull()?.ptsUs }
            val lastSubmitted = lastSubmittedPtsUs
            // Anchor in the encoder's own PTS domain while excluding any frames already queued
            // inside MediaCodec before the shutter press when `preRollMs == 0L`.
            val anchorPtsUs: Long? = if (preUs == 0L) {
                encoder?.requestSyncFrame()
                val preCutoffUs = when {
                    lastDrainedPtsUs != null && lastSubmitted >= 0L && abs(lastSubmitted - lastDrainedPtsUs) < 500_000L ->
                        maxOf(lastSubmitted, lastDrainedPtsUs)
                    lastDrainedPtsUs != null -> lastDrainedPtsUs
                    lastSubmitted >= 0L -> lastSubmitted
                    else -> -1L
                }
                if (preCutoffUs >= 0L) preCutoffUs + 1L else 0L
            } else {
                lastDrainedPtsUs
            }

            var waited = 0L
            var retriedSync = false
            while (waited < postRollMs && _armed.value) {
                delay(50)
                waited += 50
                if (preUs == 0L && !retriedSync && waited >= 150L && anchorPtsUs != null) {
                    val hasPostKey = synchronized(lock) {
                        ring.any { it.isKey && it.ptsUs >= anchorPtsUs }
                    }
                    if (!hasPostKey) {
                        retriedSync = true
                        encoder?.requestSyncFrame()
                    }
                }
            }
            // Wait (bounded) for the post-shutter IDR keyframe + full post-roll duration to flush.
            if (_armed.value && anchorPtsUs != null) {
                var extra = 0L
                while (extra < 1500L && _armed.value) {
                    val ready = synchronized(lock) {
                        val newest = ring.lastOrNull()?.ptsUs ?: return@synchronized false
                        if (preUs == 0L) {
                            val firstPostKey = ring.firstOrNull { it.isKey && it.ptsUs >= anchorPtsUs }?.ptsUs
                            firstPostKey != null && newest >= firstPostKey + postUs - 40_000L
                        } else {
                            newest >= anchorPtsUs + postUs - 40_000L
                        }
                    }
                    if (ready) break
                    delay(50)
                    extra += 50
                }
            }
            synchronized(lock) {
                val f = format ?: return null
                if (ring.isEmpty()) return null
                val ptsList = LongArray(ring.size) { ring[it].ptsUs }
                val keyList = BooleanArray(ring.size) { ring[it].isKey }
                val window = selectLiveClipWindow(ptsList, keyList, anchorPtsUs, preUs, postUs) ?: return null
                val clip = ring.subList(window.startIndex, window.endIndexInclusive + 1).toList()
                if (clip.isEmpty()) return null
                Triple(f, clip, window.anchorPtsUs)
            }
        } finally {
            activeCaptures--
        }
        val (fmt, clip, anchor) = snapshot
        val base = clip.first().ptsUs
        val shutterOffsetUs = (anchor - base).coerceAtLeast(0L)
        return withContext(Dispatchers.IO) {
            runCatching {
                val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer.setOrientationHint(((orientationHint % 360) + 360) % 360)
                val track = muxer.addTrack(fmt)
                muxer.start()
                var lastPts = -1L
                val info = MediaCodec.BufferInfo()
                for (s in clip) {
                    val pts = (s.ptsUs - base).coerceAtLeast(lastPts + 1)
                    lastPts = pts
                    info.set(0, s.data.size, pts, s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
                }
                muxer.stop()
                muxer.release()
                shutterOffsetUs
            }.onFailure { Log.w("LivePhoto", "mux failed", it); output.delete() }.getOrNull()
        }
    }

    internal data class ClipWindow(
        val startIndex: Int,
        val endIndexInclusive: Int,
        val anchorPtsUs: Long,
    )

    companion object {
        /**
         * Selects `[startIndex..endIndexInclusive]` starting on a valid H.264 IDR keyframe.
         *
         * - When `preRollUs <= 0L` (**post-shutter mode**): strictly starts at the **first keyframe
         *   at or after [requestedAnchorUs]** so zero motion from before the shutter tap is ever
         *   included, and spans `postRollUs` forward from that keyframe (`anchorPtsUs == startUs`).
         * - When `preRollUs > 0L` (legacy pre+post mode): starts at the nearest keyframe at or
         *   before `anchor - preRollUs` and ends at `anchor + postRollUs`.
         */
        internal fun selectLiveClipWindow(
            ptsUs: LongArray,
            isKey: BooleanArray,
            requestedAnchorUs: Long?,
            preRollUs: Long,
            postRollUs: Long,
        ): ClipWindow? {
            if (ptsUs.isEmpty()) return null
            val newest = ptsUs.last()

            if (preRollUs <= 0L) {
                val anchor = (requestedAnchorUs ?: (newest - postRollUs)).coerceIn(ptsUs.first(), newest)
                var startIdx = ptsUs.indices.firstOrNull { isKey[it] && ptsUs[it] >= anchor } ?: -1
                if (startIdx < 0) {
                    // Stream ended before any post-shutter keyframe arrived: fall back to newest
                    // available keyframe so capture still produces a valid MP4 instead of failing.
                    startIdx = ptsUs.indices.lastOrNull { isKey[it] } ?: return null
                }
                val startUs = ptsUs[startIdx]
                val endUs = (startUs + postRollUs).coerceAtMost(newest)
                var endIdx = startIdx
                for (i in startIdx until ptsUs.size) {
                    if (ptsUs[i] <= endUs) endIdx = i else break
                }
                return ClipWindow(startIdx, endIdx, startUs)
            }

            val anchor = (requestedAnchorUs ?: (newest - postRollUs)).coerceIn(ptsUs.first(), newest)
            val endUs = (anchor + postRollUs).coerceAtMost(newest)
            val targetStartUs = anchor - preRollUs

            var startIdx = -1
            for (i in ptsUs.indices.reversed()) {
                if (isKey[i] && ptsUs[i] <= targetStartUs) {
                    startIdx = i
                    break
                }
            }
            if (startIdx < 0) {
                startIdx = ptsUs.indices.firstOrNull { isKey[it] && ptsUs[it] <= endUs }
                    ?: ptsUs.indices.firstOrNull { isKey[it] }
                    ?: return null
            }

            val upperUs = if (endUs <= ptsUs[startIdx]) newest else endUs
            var endIdx = startIdx
            for (i in startIdx until ptsUs.size) {
                if (ptsUs[i] <= upperUs) endIdx = i else break
            }
            return ClipWindow(startIdx, endIdx, anchor)
        }
    }
}
