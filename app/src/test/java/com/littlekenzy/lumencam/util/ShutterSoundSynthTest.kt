package com.littlekenzy.lumencam.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ShutterSoundSynthTest {

    @Test
    fun allShutterPresetsGenerateCleanBoundedWaveforms() {
        val clips = listOf(
            ShutterSynth.classicMirrorless(),
            ShutterSynth.softRangefinder(),
            ShutterSynth.crispDslr(),
            ShutterSynth.recordStart(),
            ShutterSynth.recordStop(),
        )
        for (pcm in clips) {
            assertTrue("Clip must have audio samples", pcm.size > 1000)
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue("Peak should be audible ($peak)", peak > 3000)
            assertTrue("Peak should stay cleanly below hard clip ($peak)", peak < 30000)
            val wav = ShutterSynth.encodeWav(pcm)
            assertEquals(44 + pcm.size * 2, wav.size)
            assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
            assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        }
    }

    @Test
    fun perceptualGainIsMonotonicAndComfortable() {
        val low = ShutterSoundEngine.perceptualGain(0.10f)
        val mid = ShutterSoundEngine.perceptualGain(0.55f)
        val high = ShutterSoundEngine.perceptualGain(1.0f)
        assertTrue(low in 0.03f..0.12f)
        assertTrue(mid in 0.30f..0.55f)
        assertTrue(high in 0.85f..0.95f)
        assertTrue(low < mid && mid < high)
    }
}
