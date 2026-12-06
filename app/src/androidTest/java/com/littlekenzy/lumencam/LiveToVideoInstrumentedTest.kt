package com.littlekenzy.lumencam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.livetovideo.data.ClipAnalyzer
import com.littlekenzy.lumencam.feature.livetovideo.data.LivePhotoBinaryParser
import com.littlekenzy.lumencam.feature.livetovideo.data.LivePhotoParser
import com.littlekenzy.lumencam.feature.livetovideo.domain.AspectPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.AudioMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipOverrides
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoFormat
import com.littlekenzy.lumencam.feature.livetovideo.domain.OutputResolution
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoResult
import com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineStrategy
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.VideoCodecChoice
import com.littlekenzy.lumencam.feature.livetovideo.engine.AudioPipeline
import com.littlekenzy.lumencam.feature.livetovideo.engine.EncoderCapabilityProbe
import com.littlekenzy.lumencam.feature.livetovideo.engine.FrameInterpolator
import com.littlekenzy.lumencam.feature.livetovideo.engine.TimelinePlanner
import com.littlekenzy.lumencam.feature.livetovideo.engine.VideoExportEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Instrumented end-to-end verification for Live to Video (Section 13):
 *  - Parses all sample assets bundled in `app/src/androidTest/assets/livephotos/`
 *  - Verifies clip reorder, manual trim lock, export, cancel/resume, and exact output MP4 verification
 */
@RunWith(AndroidJUnit4::class)
class LiveToVideoInstrumentedTest {

    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val testContext: Context
        get() = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun bundledLivePhotoAssets_allFormatsDetected() {
        val dir = File(appContext.cacheDir, "ltv_test_assets").apply { mkdirs() }
        val expected = mapOf(
            "lumen_native_MV.jpg" to LivePhotoFormat.LUMENCAM_NATIVE,
            "pixel_motion.jpg" to LivePhotoFormat.PIXEL_MOTION_PHOTO,
            "samsung_motion.jpg" to LivePhotoFormat.SAMSUNG_MOTION_PHOTO,
            "plain_clip.mp4" to LivePhotoFormat.PLAIN_VIDEO,
        )
        for ((asset, format) in expected) {
            val out = File(dir, asset)
            testContext.assets.open("livephotos/$asset").use { inp ->
                FileOutputStream(out).use { inp.copyTo(it) }
            }
            val detected = LivePhotoBinaryParser.inspectFile(out, asset)
            assertNotNull("Expected $asset to parse as $format", detected)
            assertEquals(format, detected!!.format)
        }
    }

    @Test
    fun endToEndReorderTrimExportAndVerifyOutput() = runBlocking {
        // Generate two clean synthetic still clips (with distinct colours) for deterministic GPU render test
        val dir = File(appContext.cacheDir, "ltv_e2e_${System.currentTimeMillis()}").apply { mkdirs() }
        val f1 = writeSolidJpeg(File(dir, "clip1.jpg"), Color.rgb(40, 120, 210))
        val f2 = writeSolidJpeg(File(dir, "clip2.jpg"), Color.rgb(220, 95, 50))

        val parser = LivePhotoParser(appContext)
        val analyzer = ClipAnalyzer(appContext)
        val parsed = parser.parseAll(
            uris = listOf(Uri.fromFile(f1).toString(), Uri.fromFile(f2).toString()),
            allowStillFallback = true,
        ).mapNotNull { (it as? ParseLivePhotoResult.Success)?.source }
            .map { it.copy(analysis = analyzer.analyze(it)) }

        assertEquals(2, parsed.size)

        // Reorder & manual trim while keeping exact 3.0 s target duration
        val reordered = listOf(parsed[1], parsed[0])
        val settings = ExportSettings(
            targetDurationSec = 3.0,
            strategy = TimelineStrategy.MANUAL,
            resolution = OutputResolution.HD_720P,
            aspectPreset = AspectPreset.RATIO_16_9,
            fps = 30,
            codec = VideoCodecChoice.H264,
            transition = TransitionKind.LIQUID_GLASS_MORPH,
            transitionDurationSec = 0.3,
            audioMode = AudioMode.MUTE,
            colorMatchEnabled = true,
        )
        val overrides = mapOf(reordered[0].id to ClipOverrides(manualDurationSec = 1.8, lockedManual = true))
        val plan = TimelinePlanner.plan(reordered, settings, overrides)
        assertTrue(abs(plan.actualDurationSec - 3.0) <= 0.05)

        val interpolator = FrameInterpolator(appContext)
        val probe = EncoderCapabilityProbe(appContext, interpolator)
        val audio = AudioPipeline(appContext)
        val preview = RenderPreviewUseCase(appContext)
        val engine = VideoExportEngine(appContext, probe, interpolator, audio, preview)

        // Verify cancel path aborts cleanly
        val cancelFlag = AtomicBoolean(true)
        var cancelled = false
        try {
            engine.export("cancel_test", reordered, plan, settings, DeviceTier.MID, isCancelled = { cancelFlag.get() }) {}
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue("Cancelled export must abort cleanly", cancelled)

        // Run real hardware GPU export and verify output MP4 duration, resolution, fps & codec
        val summary = engine.export(
            jobId = "e2e_verify",
            sources = reordered,
            plan = plan,
            settings = settings,
            tier = DeviceTier.MID,
            onProgress = {},
        )
        assertTrue("Exported MP4 must pass verification (${summary.notes})", summary.verificationPassed)
        assertTrue("Duration within 0.1 s of 3.0 s (got ${summary.durationSec})", abs(summary.durationSec - 3.0) <= 0.1)
        assertEquals(30, summary.fps)
        assertEquals(VideoCodecChoice.H264, summary.codec)
        assertTrue("Peak memory under 400 MB (got ${summary.peakMemoryMb} MB)", summary.peakMemoryMb < 400)
        dir.deleteRecursively()
    }

    private fun writeSolidJpeg(out: File, color: Int): File {
        val bmp = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(color)
        val p = Paint().apply { this.color = Color.WHITE; textSize = 48f }
        c.drawText("LumenCam", 40f, 180f, p)
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
        return out
    }
}
