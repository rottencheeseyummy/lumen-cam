package com.littlekenzy.lumencam.rendering.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val TAG = "LumenEncoder"

/**
 * H.264/HEVC encoder fed through an input [Surface] (the GL renderer draws into it).
 * Encoded samples are pushed to [onSample] from a dedicated drain thread.
 */
class SurfaceVideoEncoder(
    val width: Int,
    val height: Int,
    bitrate: Int,
    frameRate: Int,
    iFrameIntervalSec: Int,
    preferHevc: Boolean,
    private val onFormat: (MediaFormat) -> Unit,
    private val onSample: (ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    realtime: Boolean = false,
) {
    private val codec: MediaCodec
    val inputSurface: Surface
    private val drained = CountDownLatch(1)
    @Volatile private var running = true

    init {
        val mime = if (preferHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        fun buildFormat(withOperatingRate: Boolean): MediaFormat = MediaFormat.createVideoFormat(mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_CAPTURE_RATE, frameRate)
            if (withOperatingRate && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && frameRate >= 60) {
                setInteger(MediaFormat.KEY_OPERATING_RATE, frameRate)
            }
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
            if (realtime || frameRate >= 60) {
                setInteger(MediaFormat.KEY_PRIORITY, 0)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                }
            }
        }
        codec = MediaCodec.createEncoderByType(mime)
        try {
            try {
                codec.configure(buildFormat(withOperatingRate = true), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (opErr: Throwable) {
                if (frameRate >= 60) {
                    Log.w(TAG, "Codec rejected KEY_OPERATING_RATE=$frameRate, retrying same 60fps format without operating-rate", opErr)
                    codec.configure(buildFormat(withOperatingRate = false), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } else throw opErr
            }
            inputSurface = codec.createInputSurface()
            codec.start()
        } catch (t: Throwable) {
            codec.release()
            throw t
        }
        thread(name = "LumenVideoDrain", isDaemon = true) { drainLoop() }
    }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> onFormat(codec.outputFormat)
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)
                        val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (buf != null && info.size > 0 && !isConfig) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            onSample(buf, info)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "video drain stopped", t)
        } finally {
            drained.countDown()
        }
    }

    /** Requests an immediate IDR keyframe from the hardware encoder on the next rendered frame. */
    fun requestSyncFrame() {
        if (!running) return
        runCatching {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        }
    }

    /** Signals end-of-stream and waits (bounded) for the drain thread to flush. */
    fun finish(timeoutMs: Long = 3000) {
        running = false
        runCatching { codec.signalEndOfInputStream() }
        drained.await(timeoutMs, TimeUnit.MILLISECONDS)
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
    }

    companion object {
        /** Encoders want dimensions that are multiples of 16. */
        fun align16(v: Int): Int = maxOf(16, (v / 16) * 16)
    }
}

/**
 * Thread-safe MediaMuxer wrapper. Samples that arrive before every expected track has
 * been added are copied and queued (never dropped – the first video sample is the key
 * frame and dropping it would corrupt the start of the file).
 */
class MuxerSink(path: String, private val expectedTracks: Int, orientationHint: Int) {
    private val muxer = MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private var added = 0
    private var started = false
    private var released = false
    private val pending = ArrayList<Triple<Int, ByteArray, MediaCodec.BufferInfo>>()
    var samplesWritten = 0
        private set

    init {
        muxer.setOrientationHint(((orientationHint % 360) + 360) % 360)
    }

    @Synchronized
    fun addTrack(format: MediaFormat): Int {
        val track = muxer.addTrack(format)
        added++
        if (added == expectedTracks) {
            muxer.start()
            started = true
            pending.forEach { (t, bytes, info) ->
                muxer.writeSampleData(t, ByteBuffer.wrap(bytes), info)
                samplesWritten++
            }
            pending.clear()
        }
        return track
    }

    @Synchronized
    fun write(track: Int, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (released || track < 0) return
        if (!started) {
            val copy = ByteArray(info.size)
            buffer.get(copy)
            val infoCopy = MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) }
            pending.add(Triple(track, copy, infoCopy))
            return
        }
        muxer.writeSampleData(track, buffer, info)
        samplesWritten++
    }

    @Synchronized
    fun release() {
        if (released) return
        released = true
        if (started) runCatching { muxer.stop() }.onFailure { Log.w(TAG, "muxer stop", it) }
        runCatching { muxer.release() }
    }
}

/**
 * Pause-aware monotonic clock shared by audio and video so both tracks stay in sync.
 */
class RecordingClock {
    private val startNs = System.nanoTime()
    private var pausedAt = 0L
    private var pausedTotal = 0L
    @Volatile var paused = false
        private set

    @Synchronized fun pause() {
        if (!paused) { paused = true; pausedAt = System.nanoTime() }
    }

    @Synchronized fun resume() {
        if (paused) { pausedTotal += System.nanoTime() - pausedAt; paused = false }
    }

    /** Elapsed recording time in ns excluding pauses, or -1 while paused. */
    @Synchronized fun elapsedNs(now: Long = System.nanoTime()): Long =
        if (paused) -1 else now - startNs - pausedTotal

    @Synchronized fun elapsedMsForUi(): Long {
        val now = if (paused) pausedAt else System.nanoTime()
        return (now - startNs - pausedTotal) / 1_000_000
    }
}
