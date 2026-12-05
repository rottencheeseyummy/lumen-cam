package com.littlekenzy.lumencam.util

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaActionSound
import android.media.SoundPool
import com.littlekenzy.lumencam.domain.model.ShutterSoundStyle
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Low-latency, studio-tuned shutter & recording feedback engine.
 *
 * Unlike Android's stock [MediaActionSound] (which always fires at fixed loud system camera
 * volume), this engine synthesizes physically modeled mechanical shutter waveforms (Classic
 * mirrorless, Soft rangefinder, Crisp DSLR) and plays them through a polyphonic [SoundPool]
 * with perceptual volume scaling (`0.10..1.00`), so the click feels balanced and tactile —
 * never harsh or too faint.
 */
class ShutterSoundEngine(context: Context) {

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(4)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()

    private val systemSound = MediaActionSound()
    private var systemLoaded = false

    private val soundIds = HashMap<String, Int>(6)
    private val readyIds = HashSet<Int>(6)

    init {
        soundPool.setOnLoadCompleteListener { _, sampleId, status ->
            if (status == 0) synchronized(readyIds) { readyIds.add(sampleId) }
        }
        val dir = File(context.cacheDir, "shutter_sfx_v1").apply { mkdirs() }
        loadClip(dir, "classic") { ShutterSynth.classicMirrorless() }
        loadClip(dir, "soft") { ShutterSynth.softRangefinder() }
        loadClip(dir, "crisp") { ShutterSynth.crispDslr() }
        loadClip(dir, "rec_start") { ShutterSynth.recordStart() }
        loadClip(dir, "rec_stop") { ShutterSynth.recordStop() }
    }

    private fun loadClip(dir: File, key: String, buildPcm: () -> ShortArray) {
        runCatching {
            val file = File(dir, "$key.wav")
            if (!file.exists() || file.length() < 64L) {
                file.writeBytes(ShutterSynth.encodeWav(buildPcm()))
            }
            val id = soundPool.load(file.absolutePath, 1)
            if (id != 0) soundIds[key] = id
        }
    }

    fun playShutter(style: ShutterSoundStyle, volume: Float) {
        if (style == ShutterSoundStyle.SYSTEM) {
            ensureSystemLoaded()
            runCatching { systemSound.play(MediaActionSound.SHUTTER_CLICK) }
            return
        }
        val key = when (style) {
            ShutterSoundStyle.CLASSIC -> "classic"
            ShutterSoundStyle.SOFT -> "soft"
            ShutterSoundStyle.CRISP -> "crisp"
            ShutterSoundStyle.SYSTEM -> "classic"
        }
        playLoaded(key, volume)
    }

    fun playRecordStart(style: ShutterSoundStyle, volume: Float) {
        if (style == ShutterSoundStyle.SYSTEM) {
            ensureSystemLoaded()
            runCatching { systemSound.play(MediaActionSound.START_VIDEO_RECORDING) }
            return
        }
        playLoaded("rec_start", volume * 0.9f)
    }

    fun playRecordStop(style: ShutterSoundStyle, volume: Float) {
        if (style == ShutterSoundStyle.SYSTEM) {
            ensureSystemLoaded()
            runCatching { systemSound.play(MediaActionSound.STOP_VIDEO_RECORDING) }
            return
        }
        playLoaded("rec_stop", volume * 0.9f)
    }

    private fun playLoaded(key: String, rawVolume: Float) {
        val id = soundIds[key] ?: return
        val gain = perceptualGain(rawVolume)
        soundPool.play(id, gain, gain, 1, 0, 1.0f)
    }

    private fun ensureSystemLoaded() {
        if (!systemLoaded) {
            systemLoaded = true
            runCatching {
                systemSound.load(MediaActionSound.SHUTTER_CLICK)
                systemSound.load(MediaActionSound.START_VIDEO_RECORDING)
                systemSound.load(MediaActionSound.STOP_VIDEO_RECORDING)
            }
        }
    }

    fun release() {
        runCatching { soundPool.release() }
        runCatching { systemSound.release() }
    }

    companion object {
        /** Maps linear UI slider [0.10..1.00] to comfortable ear-calibrated gain [0.06..0.92]. */
        internal fun perceptualGain(slider: Float): Float {
            val v = slider.coerceIn(0.05f, 1.0f)
            return (v.toDouble().pow(1.35) * 0.92).toFloat().coerceIn(0.04f, 0.95f)
        }
    }
}

/**
 * Pure Kotlin deterministic DSP synthesizer for natural mechanical camera shutter sounds.
 * All clips are 44.1 kHz, 16-bit mono PCM, soft-limited so they sound clean at any volume.
 */
internal object ShutterSynth {
    const val SAMPLE_RATE = 44_100

    /** Balanced mirrorless dual-curtain mechanical shutter: warm body + crisp micro-snap. */
    fun classicMirrorless(): ShortArray = render(0.095) { t, n1, n2 ->
        // Curtain 1 open (0 ms): warm damped thump + crisp leaf snap
        val c1Body = dampedTone(t, 0.0, 195.0, 95.0, 0.014) * 0.50
        val c1Snap = burst(t, 0.0, 0.0012, 0.0065) * (sin(2.0 * PI * 2750.0 * t) * 0.42 + n1 * 0.34)
        // Curtain 2 close (26 ms): slightly tighter return leaf click
        val t2 = t - 0.026
        val c2Body = dampedTone(t2, 0.0, 290.0, 140.0, 0.011) * 0.36
        val c2Snap = burst(t2, 0.0, 0.0010, 0.0055) * (sin(2.0 * PI * 3600.0 * t2) * 0.32 + n2 * 0.24)
        (c1Body + c1Snap + c2Body + c2Snap) * 0.88
    }

    /** Quiet, smooth Leica-inspired rangefinder leaf shutter — discrete and never startling. */
    fun softRangefinder(): ShortArray = render(0.080) { t, n1, n2 ->
        val body = dampedTone(t, 0.0, 210.0, 120.0, 0.013) * 0.42
        val leaf = burst(t, 0.0, 0.0018, 0.0075) * (sin(2.0 * PI * 1850.0 * t) * 0.30 + n1 * 0.16)
        val t2 = t - 0.022
        val settle = burst(t2, 0.0, 0.0015, 0.0060) * (sin(2.0 * PI * 2200.0 * t2) * 0.18 + n2 * 0.10)
        (body + leaf + settle) * 0.78
    }

    /** Snappy tactile DSLR shutter with pronounced mechanical bite. */
    fun crispDslr(): ShortArray = render(0.115) { t, n1, n2 ->
        // Mirror flip + first curtain
        val mBody = dampedTone(t, 0.0, 155.0, 72.0, 0.016) * 0.56
        val mClick = burst(t, 0.0, 0.0008, 0.0055) * (sin(2.0 * PI * 3400.0 * t) * 0.45 + n1 * 0.42)
        // Second curtain snap (21 ms)
        val t2 = t - 0.021
        val c2 = dampedTone(t2, 0.0, 340.0, 170.0, 0.010) * 0.40 +
            burst(t2, 0.0, 0.0008, 0.0050) * (sin(2.0 * PI * 4500.0 * t2) * 0.38 + n2 * 0.32)
        // Subtle mirror return settle (48 ms)
        val t3 = t - 0.048
        val ret = dampedTone(t3, 0.0, 175.0, 95.0, 0.012) * 0.24
        (mBody + mClick + c2 + ret) * 0.90
    }

    /** Clean warm two-tone ascending chime for starting video recording. */
    fun recordStart(): ShortArray = render(0.155) { t, _, _ ->
        val note1 = tonePulse(t, 0.0, 660.0, 0.048) * 0.45
        val note2 = tonePulse(t - 0.052, 0.0, 880.0, 0.075) * 0.50
        (note1 + note2) * 0.72
    }

    /** Clean soft descending resolve chime for stopping video recording. */
    fun recordStop(): ShortArray = render(0.155) { t, _, _ ->
        val note1 = tonePulse(t, 0.0, 784.0, 0.048) * 0.42
        val note2 = tonePulse(t - 0.052, 0.0, 523.25, 0.080) * 0.48
        (note1 + note2) * 0.72
    }

    private fun render(durationSec: Double, sampleAt: (t: Double, n1: Double, n2: Double) -> Double): ShortArray {
        val count = (SAMPLE_RATE * durationSec).toInt().coerceAtLeast(1)
        val out = ShortArray(count)
        // Deterministic LCG + 1-pole smoothing for warm band-limited mechanical texture noise.
        var seed = 0x5A17_9C31L
        var lp1 = 0.0
        var lp2 = 0.0
        var prevHp = 0.0
        var prevRaw = 0.0
        for (i in 0 until count) {
            seed = (seed * 1664525L + 1013904223L) and 0xFFFF_FFFFL
            val white = (seed.toDouble() / 0x7FFF_FFFFL) - 1.0
            lp1 += (white - lp1) * 0.35
            lp2 += (white - lp2) * 0.55
            val bp1 = lp1 - prevHp * 0.65
            prevHp = lp1
            val hp2 = lp2 - prevRaw * 0.80
            prevRaw = lp2

            val t = i.toDouble() / SAMPLE_RATE
            val fadeOut = if (i > count - 160) (count - i).toDouble() / 160.0 else 1.0
            val raw = sampleAt(t, bp1, hp2) * fadeOut
            // Gentle soft-limiter at -2 dBFS keeps peaks clean and ear-friendly.
            val limited = tanh(raw * 1.15) * 0.78
            out[i] = (limited * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return out
    }

    private fun dampedTone(t: Double, delay: Double, fStart: Double, fEnd: Double, decay: Double): Double {
        val x = t - delay
        if (x < 0.0) return 0.0
        val attack = (x / 0.0012).coerceIn(0.0, 1.0)
        val env = attack * exp(-x / decay)
        val f = fEnd + (fStart - fEnd) * exp(-x / (decay * 0.6))
        return sin(2.0 * PI * f * x) * env
    }

    private fun burst(t: Double, delay: Double, attack: Double, decay: Double): Double {
        val x = t - delay
        if (x < 0.0) return 0.0
        val a = (x / attack).coerceIn(0.0, 1.0)
        return a * exp(-x / decay)
    }

    private fun tonePulse(t: Double, delay: Double, freq: Double, decay: Double): Double {
        val x = t - delay
        if (x < 0.0) return 0.0
        val attack = (x / 0.005).coerceIn(0.0, 1.0)
        return (sin(2.0 * PI * freq * x) + 0.18 * sin(4.0 * PI * freq * x)) * attack * exp(-x / decay)
    }

    /** Encodes 16-bit mono PCM samples into a standard RIFF WAV byte array. */
    fun encodeWav(samples: ShortArray): ByteArray {
        val dataBytes = samples.size * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataBytes)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16) // PCM chunk size
            putShort(1) // PCM format
            putShort(1) // Mono
            putInt(SAMPLE_RATE)
            putInt(SAMPLE_RATE * 2) // Byte rate
            putShort(2) // Block align
            putShort(16) // Bits per sample
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataBytes)
        }
        val body = ByteBuffer.allocate(dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (s in samples) body.putShort(s)
        return ByteArrayOutputStream(44 + dataBytes).apply {
            write(header.array())
            write(body.array())
        }.toByteArray()
    }
}
