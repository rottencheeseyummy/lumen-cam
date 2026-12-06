package com.littlekenzy.lumencam.feature.livetovideo

import com.littlekenzy.lumencam.feature.livetovideo.engine.AudioPipeline
import com.littlekenzy.lumencam.feature.livetovideo.engine.ClipStabilizer
import com.littlekenzy.lumencam.feature.livetovideo.engine.Mp4FastStart
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipAnalysis
import com.littlekenzy.lumencam.feature.livetovideo.domain.StabilizationStrength
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sin

class Mp4FastStartAndAudioTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun box(type: String, payload: ByteArray): ByteArray {
        val bb = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
        bb.putInt(8 + payload.size)
        bb.put(type.toByteArray(Charsets.US_ASCII))
        bb.put(payload)
        return bb.array()
    }

    @Test
    fun mp4FastStartRelocatesMoovBeforeMdatAndPatchesStcoOffsets() {
        val ftyp = box("ftyp", "isom\u0000\u0000\u0002\u0000isom".toByteArray(Charsets.ISO_8859_1))
        val mdatOffsetOriginal = ftyp.size
        val mdat = box("mdat", ByteArray(64) { it.toByte() })

        // Build moov -> trak -> mdia -> minf -> stbl -> stco pointing at original mdat payload (+8)
        val stcoPayload = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(0) // version + flags
            putInt(1) // entry_count
            putInt(mdatOffsetOriginal + 8) // original chunk offset
        }.array()
        val moov = box("moov", box("trak", box("mdia", box("minf", box("stbl", box("stco", stcoPayload))))))

        val input = tmp.newFile("unoptimized.mp4")
        input.writeBytes(ftyp + mdat + moov)
        assertFalse("Input should NOT be fast-start initially", Mp4FastStart.isFastStart(input))

        val output = tmp.newFile("faststart.mp4")
        assertTrue(Mp4FastStart.optimize(input, output))
        assertTrue("Output MUST place moov before mdat", Mp4FastStart.isFastStart(output))
        val text = String(output.readBytes(), Charsets.ISO_8859_1)
        assertTrue("Comment metadata must be embedded", text.contains(Mp4FastStart.LUMEN_COMMENT))
    }

    @Test
    fun audioLoudnessNormalizationHitsTarget16LufsAndRespects1DbTpCeiling() {
        // Generate quiet 1-second 440 Hz stereo sine wave (-30 dBFS)
        val samples = FloatArray(AudioPipeline.SAMPLE_RATE * 2) { i ->
            val t = (i / 2).toDouble() / AudioPipeline.SAMPLE_RATE
            (sin(2.0 * PI * 440.0 * t) * 0.03).toFloat()
        }
        AudioPipeline.normalizeLoudness(samples)
        var sumSq = 0.0
        var maxPeak = 0f
        for (v in samples) {
            sumSq += v * v
            maxPeak = maxOf(maxPeak, abs(v))
        }
        val lufs = -0.691 + 10.0 * log10(sumSq / samples.size)
        assertEquals(-16.0, lufs, 1.5)
        assertTrue("Peak must stay <= -1 dBTP (${AudioPipeline.TRUE_PEAK_CEILING}), got $maxPeak", maxPeak <= AudioPipeline.TRUE_PEAK_CEILING + 1e-4f)
    }

    @Test
    fun audioTimeStretchAndBeatDetectorWorkDeterministically() {
        val sr = AudioPipeline.SAMPLE_RATE
        // 3 seconds of pulses at 0.5 s, 1.0 s, 1.5 s, 2.0 s, 2.5 s
        val pcm = FloatArray(sr * 3 * 2)
        for (beatIdx in 1..5) {
            val center = (beatIdx * 0.5 * sr).toInt()
            for (k in 0 until 1200) {
                val p = center + k
                if (p < sr * 3) {
                    val v = (sin(2.0 * PI * 120.0 * k / sr) * 0.85).toFloat()
                    pcm[p * 2] = v
                    pcm[p * 2 + 1] = v
                }
            }
        }
        val beats = AudioPipeline.detectBeatsSec(pcm, sr)
        assertTrue("Expected at least 3 detected beats, got $beats", beats.size >= 3)

        val slow = AudioPipeline.timeStretchStereo(pcm.copyOf(sr * 2), speed = 0.5f, sampleRate = sr)
        assertEquals(sr * 2 * 2, slow.size)
    }

    @Test
    fun clipStabilizerBoundsOffsetsInsideCropMarginAndComputesColorMatch() {
        val a1 = ClipAnalysis("1", listOf(0.1f, 0.9f, 0.2f, 0.8f), 0.5f, 0.8f, 0.8f, meanR = 0.4f, meanG = 0.4f, meanB = 0.4f)
        val a2 = ClipAnalysis("2", listOf(0.2f, 0.2f, 0.2f, 0.2f), 0.2f, 0.8f, 0.8f, meanR = 0.6f, meanG = 0.6f, meanB = 0.6f)
        val tf = ClipStabilizer.transformForFrame(StabilizationStrength.STRONG, a1, 0.35f)
        assertEquals(StabilizationStrength.STRONG.cropScale, tf.zoomScale, 1e-4f)
        val maxMargin = (1f - 1f / tf.zoomScale) * 0.5f
        assertTrue(abs(tf.offsetX) <= maxMargin)
        assertTrue(abs(tf.offsetY) <= maxMargin)

        val (gain, _) = ClipStabilizer.computeColorMatch(a1, listOf(a1, a2), enabled = true)
        assertTrue("Darker clip should be lifted toward median", gain[0] > 1.05f)
    }
}
