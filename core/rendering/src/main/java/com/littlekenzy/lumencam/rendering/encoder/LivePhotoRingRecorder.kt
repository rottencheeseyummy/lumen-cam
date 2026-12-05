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

/**
 * Live Photo engine: keeps the encoder running while armed and stores the *encoded*
 * H.264 samples of the last ~1.5 s in a ring buffer (a few MB instead of hundreds of MB
 * of raw frames). On capture it waits for the post-roll, then muxes
 * [last key frame before (shutter − preRoll)] … [shutter + postRoll] into an MP4.
 *
 * The key-frame interval is 1 s, so the trim policy keeps the buffer head on the newest
 * key frame that is still ≥ preRoll older than the newest sample.
 */
class LivePhotoRingRecorder(private val renderer: CameraRenderer) : LivePhotoRecorder {

    private class Sample(val data: ByteArray, val ptsUs: Long, val flags: Int) {
        val isKey: Boolean get() = flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
    }

    private val preRollUs = 1_500_000L
    private val maxBytes = 24L * 1024 * 1024

    private val _armed = MutableStateFlow(false)
    override val isArmed: StateFlow<Boolean> = _armed.asStateFlow()

    private val lock = Any()
    private val ring = ArrayDeque<Sample>()
    private var ringBytes = 0L
    private var format: MediaFormat? = null
    private var encoder: SurfaceVideoEncoder? = null
    private var sink: RenderSink? = null
    private val baseNs = System.nanoTime()

    override fun arm(width: Int, height: Int) {
        if (_armed.value) return
        val scale = minOf(1f, 1440f / maxOf(width, height))
        val w = SurfaceVideoEncoder.align16((width * scale).toInt())
        val h = SurfaceVideoEncoder.align16((height * scale).toInt())
        val enc = try {
            SurfaceVideoEncoder(w, h, 6_000_000, 30, 1, false,
                onFormat = { synchronized(lock) { format = it } },
                onSample = { buf, info -> push(buf, info) },
            )
        } catch (t: Throwable) {
            Log.w("LivePhoto", "Live Photo encoder unavailable", t)
            return
        }
        encoder = enc
        var last = -1L
        val s = RenderSink(enc.inputSurface, enc.width, enc.height) { now ->
            val pts = now - baseNs
            if (last >= 0 && pts - last < 33_000_000L) null else pts.also { last = it }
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
                val tooOld = nextKey.value.ptsUs <= newest - preRollUs - 3_000_000L // keep generous history for post-roll windows
                if (!tooOld && ringBytes < maxBytes) break
                repeat(nextKey.index) { ringBytes -= ring.removeFirst().data.size }
            }
        }
    }

    override fun disarm() {
        if (!_armed.value) return
        _armed.value = false
        val s = sink
        val e = encoder
        sink = null
        encoder = null
        runBlocking { s?.let { renderer.removeSink(it) } }
        e?.finish(1000)
        synchronized(lock) {
            ring.clear(); ringBytes = 0; format = null
        }
    }

    override suspend fun capture(output: File, orientationHint: Int, postRollMs: Long): Boolean {
        if (!_armed.value) return false
        val triggerUs = (System.nanoTime() - baseNs) / 1000
        delay(postRollMs)
        val endUs = triggerUs + postRollMs * 1000
        // Encoders deliver output with some latency (large on software encoders): wait
        // (bounded) until the ring actually contains the end of the post-roll window.
        var waited = 0L
        while (waited < 2000 && (synchronized(lock) { ring.lastOrNull()?.ptsUs } ?: 0L) < endUs - 40_000) {
            delay(50)
            waited += 50
        }
        val (fmt, clip) = synchronized(lock) {
            val f = format ?: return false
            val startKey = ring.lastOrNull { it.isKey && it.ptsUs <= triggerUs - preRollUs }
                ?: ring.firstOrNull { it.isKey }
                ?: return false
            f to ring.filter { it.ptsUs >= startKey.ptsUs && it.ptsUs <= endUs }
        }
        if (clip.isEmpty()) return false
        return withContext(Dispatchers.IO) {
            runCatching {
                val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxer.setOrientationHint(((orientationHint % 360) + 360) % 360)
                val track = muxer.addTrack(fmt)
                muxer.start()
                val base = clip.first().ptsUs
                val info = MediaCodec.BufferInfo()
                for (s in clip) {
                    info.set(0, s.data.size, s.ptsUs - base, s.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    muxer.writeSampleData(track, ByteBuffer.wrap(s.data), info)
                }
                muxer.stop()
                muxer.release()
                true
            }.onFailure { Log.w("LivePhoto", "mux failed", it); output.delete() }.getOrDefault(false)
        }
    }
}
