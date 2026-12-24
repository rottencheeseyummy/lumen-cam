package com.littlekenzy.lumencam.rendering.encoder

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.util.Log
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Microphone -> AAC-LC encoder. Timestamps come from the shared [RecordingClock] so audio
 * stays aligned with the GPU-rendered video frames, including across pause/resume.
 * Caller must hold RECORD_AUDIO (checked by the recorder before construction).
 */
class AudioEncoder(
    private val clock: RecordingClock,
) {
    private lateinit var muxer: MuxerSink
    private val sampleRate = 44_100
    private val codec: MediaCodec
    private val record: AudioRecord
    private val bufferSize: Int
    @Volatile private var running = true
    private var worker: Thread? = null
    private var track = -1
    private var lastPtsUs = -1L
    private val timeline = AudioTimeline(sampleRate)

    init {
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        bufferSize = maxOf(minBuf * 2, 8192)
        record = createRecord()
        check(record.state == AudioRecord.STATE_INITIALIZED) { "AudioRecord init failed" }
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    @SuppressLint("MissingPermission")
    private fun createRecord() = AudioRecord(
        MediaRecorder.AudioSource.CAMCORDER,
        sampleRate,
        AudioFormat.CHANNEL_IN_MONO,
        AudioFormat.ENCODING_PCM_16BIT,
        bufferSize,
    )

    fun start(muxer: MuxerSink) {
        this.muxer = muxer
        codec.start()
        record.startRecording()
        worker = thread(name = "LumenAudio", isDaemon = true) { loop() }
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        val pcm = ByteArray(bufferSize / 2)
        try {
            while (running) {
                val read = record.read(pcm, 0, pcm.size)
                if (read <= 0) continue
                val elapsed = clock.elapsedNs()
                if (elapsed >= 0) {
                    val pts = timeline.next(elapsed / 1000, read / 2)
                    lastPtsUs = pts
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        buf.clear()
                        val n = minOf(read, buf.remaining())
                        buf.put(pcm, 0, n)
                        codec.queueInputBuffer(inIdx, 0, n, pts, 0)
                    }
                }
                drain(info, false)
            }
            val inIdx = codec.dequeueInputBuffer(10_000)
            if (inIdx >= 0) codec.queueInputBuffer(inIdx, 0, 0, lastPtsUs + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(info, true)
        } catch (t: Throwable) {
            Log.w("LumenAudio", "audio loop stopped", t)
        }
    }

    private fun drain(info: MediaCodec.BufferInfo, untilEos: Boolean) {
        var spins = 0
        while (true) {
            val idx = codec.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
            when {
                idx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!untilEos || ++spins > 100) return
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> track = muxer.addTrack(codec.outputFormat)
                idx >= 0 -> {
                    val buf = codec.getOutputBuffer(idx)
                    val isConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    if (buf != null && info.size > 0 && !isConfig) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.write(track, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    fun stop() {
        running = false
        worker?.join(2000)
        if (worker == null) {
            runCatching { record.release() }
            runCatching { codec.release() }
            return
        }
        runCatching { record.stop() }
        runCatching { record.release() }
        runCatching { codec.stop() }
        runCatching { codec.release() }
    }
}

/**
 * Timestamps for consecutive PCM buffers. Buffers are read in irregular bursts, so stamping them
 * with their arrival time makes the sound track stretch and crackle. Counting samples is exact;
 * the arrival time only pulls the count gently towards the video clock.
 */
internal class AudioTimeline(private val sampleRate: Int) {
    private var nextUs = -1.0
    private var lastUs = -1L

    /** @param readAtUs recording time at which the buffer of [samples] frames was fully read. */
    fun next(readAtUs: Long, samples: Int): Long {
        val durationUs = samples * 1_000_000.0 / sampleRate
        val arrivalUs = readAtUs - durationUs
        val errorUs = arrivalUs - nextUs
        nextUs = if (nextUs < 0.0 || abs(errorUs) > RESYNC_US) arrivalUs else nextUs + errorUs * PULL
        nextUs = nextUs.coerceAtLeast(0.0)
        val pts = maxOf(nextUs.toLong(), lastUs + 1)
        lastUs = pts
        nextUs += durationUs
        return pts
    }

    private companion object {
        const val PULL = 0.02
        const val RESYNC_US = 150_000.0
    }
}
