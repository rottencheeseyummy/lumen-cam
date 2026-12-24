package com.littlekenzy.lumencam.rendering.encoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import com.littlekenzy.lumencam.domain.camera.LivePhotoRecorder
import com.littlekenzy.lumencam.rendering.pipeline.CameraRenderer
import com.littlekenzy.lumencam.rendering.pipeline.RenderSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs

private const val TAG = "LivePhoto"

/**
 * Live Photo recorder built on a rolling buffer of *encoded* H.264 frames.
 *
 * While armed, the viewfinder is continuously encoded and only the last few seconds are kept in
 * RAM. When a photo is taken the clip is cut around the instant the still was really exposed:
 * motion from before the shutter, the photo in the middle, motion after it.
 *
 * All frames carry their sensor exposure time (see [FramePacer]), and the still's exposure time is
 * on the same clock, so the photo lines up with its own moment in the clip even when autofocus or
 * the flash delays the exposure long after the tap.
 *
 * Creating and tearing down a hardware codec blocks for tens of milliseconds, so [arm] and
 * [disarm] only record the request; the work runs on a background thread, strictly in order.
 */
class LivePhotoRingRecorder(private val renderer: CameraRenderer) : LivePhotoRecorder {

    private data class Spec(val width: Int, val height: Int, val fps: Int)

    private class Session(val spec: Spec, val ring: SampleRing) {
        lateinit var encoder: SurfaceVideoEncoder
        lateinit var sink: RenderSink
        /** [System.nanoTime] instant of presentation time zero. */
        @Volatile var baseNs = -1L
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val control = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    private val _armed = MutableStateFlow(false)
    override val isArmed: StateFlow<Boolean> = _armed.asStateFlow()

    @Volatile private var wanted: Spec? = null
    @Volatile private var session: Session? = null

    override fun arm(width: Int, height: Int) = arm(width, height, 60)

    override fun arm(width: Int, height: Int, targetFps: Int) {
        val scale = minOf(1f, MAX_LONG_EDGE / maxOf(width, height))
        val spec = Spec(
            width = SurfaceVideoEncoder.align16((width * scale).toInt()),
            height = SurfaceVideoEncoder.align16((height * scale).toInt()),
            fps = if (targetFps >= 60) 60 else 30,
        )
        if (spec == wanted) return
        wanted = spec
        _armed.value = false
        control.launch { reconcile() }
    }

    override fun disarm() {
        if (wanted == null) return
        wanted = null
        _armed.value = false
        control.launch { reconcile() }
    }

    /** Brings the running encoder in line with [wanted]; runs on [control] only. */
    private suspend fun reconcile() {
        while (session?.spec != wanted) {
            session?.let { old ->
                session = null
                // The GL thread may already be gone when the screen is torn down.
                withTimeoutOrNull(1_000) { renderer.removeSink(old.sink) }
                old.encoder.finish(1000)
            }
            val spec = wanted ?: break
            try {
                session = open(spec)
            } catch (t: Throwable) {
                Log.w(TAG, "Live Photo encoder unavailable", t)
                if (wanted == spec) wanted = null
            }
        }
        _armed.value = session != null && session?.spec == wanted
    }

    private fun open(spec: Spec): Session {
        val s = Session(spec, SampleRing())
        s.encoder = SurfaceVideoEncoder(
            width = spec.width,
            height = spec.height,
            bitrate = if (spec.fps >= 60) 14_000_000 else 10_000_000,
            frameRate = spec.fps,
            // Clips can only start on a key frame: a short interval keeps the pre-roll length even.
            iFrameIntervalSec = KEY_INTERVAL_SEC,
            preferHevc = false,
            realtime = true,
            onFormat = { s.ring.format = it },
            onSample = { buf, info -> s.ring.add(buf, info) },
        )
        val pacer = FramePacer(spec.fps)
        s.sink = RenderSink(
            surface = s.encoder.inputSurface,
            width = s.encoder.width,
            height = s.encoder.height,
            background = true,
            isActive = { s.ring.held },
            ptsFor = { exposedAtNs ->
                if (s.baseNs < 0L) s.baseNs = exposedAtNs
                pacer.ptsFor(exposedAtNs - s.baseNs)
            },
        )
        renderer.addSink(s.sink)
        return s
    }

    override suspend fun capture(
        output: File,
        orientationHint: Int,
        shutterNs: Deferred<Long>?,
        postRollMs: Long,
        preRollMs: Long,
    ): Long? {
        val s = session ?: return null
        val tapNs = System.nanoTime()
        s.ring.hold()
        val clip = try {
            // Autofocus, flash metering and torch warm-up can delay the exposure well past the tap.
            val stillNs = shutterNs?.let { withTimeoutOrNull(SHUTTER_TIMEOUT_MS) { it.await() } } ?: tapNs
            if (s.baseNs < 0L) return null
            val stillUs = (stillNs - s.baseNs) / 1000L
            val endUs = stillUs + postRollMs * 1000L
            // Frames reach the ring some time after exposure; stop early if the camera goes away.
            withTimeoutOrNull(postRollMs + FLUSH_TIMEOUT_MS) {
                while (session === s && s.ring.newestPtsUs < endUs) delay(20)
            }
            s.ring.cut(stillUs, preRollMs * 1000L, postRollMs * 1000L)
        } finally {
            s.ring.release()
        } ?: return null
        return withContext(Dispatchers.IO) { mux(clip, output, orientationHint) }
    }

    private fun mux(clip: Clip, output: File, orientationHint: Int): Long? = runCatching {
        val base = clip.samples.first().ptsUs
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            muxer.setOrientationHint(((orientationHint % 360) + 360) % 360)
            val track = muxer.addTrack(clip.format)
            muxer.start()
            val info = MediaCodec.BufferInfo()
            for (s in clip.samples) {
                info.set(0, s.data.size, s.ptsUs - base, s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
            }
            muxer.stop()
        } finally {
            muxer.release()
        }
        clip.stillPtsUs - base
    }.onFailure {
        Log.w(TAG, "mux failed", it)
        output.delete()
    }.getOrNull()

    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
        val isKey: Boolean get() = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
    }

    private class Clip(val format: MediaFormat, val samples: List<Sample>, val stillPtsUs: Long)

    /** Rolling window of encoded frames. Always starts on a key frame once trimmed. */
    private class SampleRing {
        private val samples = ArrayDeque<Sample>()
        private var bytes = 0L
        private var holds = 0
        @Volatile var format: MediaFormat? = null
        @Volatile var newestPtsUs = -1L
            private set
        /** True while a photo is being captured: nothing it may still need is trimmed. */
        @Volatile var held = false
            private set

        @Synchronized fun hold() {
            holds++
            held = true
        }

        @Synchronized fun release() {
            holds--
            held = holds > 0
        }

        @Synchronized fun add(buf: ByteBuffer, info: MediaCodec.BufferInfo) {
            // Frame differences are useless until the first key frame has been seen.
            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
            if (samples.isEmpty() && !key) return
            val data = ByteArray(info.size).also { buf.get(it) }
            samples.addLast(Sample(data, info.presentationTimeUs, info.flags))
            bytes += data.size
            newestPtsUs = info.presentationTimeUs
            // A group of pictures only becomes disposable when a newer key frame arrives.
            if (key) trim()
        }

        private fun trim() {
            while (true) {
                val next = (1 until samples.size).firstOrNull { samples[it].isKey } ?: return
                val expired = !held && samples[next].ptsUs <= newestPtsUs - IDLE_HISTORY_US
                if (!expired && bytes <= MAX_BYTES) return
                repeat(next) { bytes -= samples.removeFirst().data.size }
            }
        }

        @Synchronized fun cut(stillUs: Long, preUs: Long, postUs: Long): Clip? {
            val f = format ?: return null
            val window = selectClipWindow(
                ptsUs = LongArray(samples.size) { samples[it].ptsUs },
                isKey = BooleanArray(samples.size) { samples[it].isKey },
                stillUs = stillUs,
                preRollUs = preUs,
                postRollUs = postUs,
            ) ?: return null
            return Clip(f, samples.subList(window.first, window.last + 1).toList(), window.stillPtsUs)
        }
    }

    internal data class ClipWindow(val first: Int, val last: Int, val stillPtsUs: Long)

    companion object {
        /** 1280 px stays crisp on a phone screen and cheap enough to encode all the time. */
        private const val MAX_LONG_EDGE = 1280f
        private const val KEY_INTERVAL_SEC = 0.5f
        private const val IDLE_HISTORY_US = 2_200_000L
        private const val MAX_BYTES = 28L * 1024 * 1024
        private const val SHUTTER_TIMEOUT_MS = 6_000L
        private const val FLUSH_TIMEOUT_MS = 1_500L

        /**
         * Picks the frames of a clip around the still exposed at [stillUs].
         *
         * The clip has to start on a key frame, so the one closest to `still - preRoll` is used.
         * [ClipWindow.stillPtsUs] is the time of the frame closest to the still. Shortly after the
         * camera opened there is less history than asked for; the clip is then just shorter.
         */
        internal fun selectClipWindow(
            ptsUs: LongArray,
            isKey: BooleanArray,
            stillUs: Long,
            preRollUs: Long,
            postRollUs: Long,
        ): ClipWindow? {
            val keys = ptsUs.indices.filter { isKey[it] }
            if (keys.isEmpty()) return null
            val wantedStart = stillUs - preRollUs
            val first = keys.filter { ptsUs[it] <= stillUs }.minByOrNull { abs(ptsUs[it] - wantedStart) }
                ?: keys.first()
            val last = (first until ptsUs.size).last { it == first || ptsUs[it] <= stillUs + postRollUs }
            val still = (first..last).minBy { abs(ptsUs[it] - stillUs) }
            return ClipWindow(first, last, ptsUs[still])
        }
    }
}
