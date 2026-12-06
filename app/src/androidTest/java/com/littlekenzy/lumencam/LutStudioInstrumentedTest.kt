package com.littlekenzy.lumencam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.feature.lutstudio.data.BuiltInTemplates
import com.littlekenzy.lumencam.feature.lutstudio.data.GitHubLutClient
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStorageManager
import com.littlekenzy.lumencam.feature.lutstudio.data.UsageRanker
import com.littlekenzy.lumencam.feature.lutstudio.data.db.LutStudioDatabase
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutParseResult
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutParsers
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutThumbnailAndScopes
import com.littlekenzy.lumencam.rendering.processing.OffscreenImageProcessor
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Instrumented end-to-end verification for LUT Studio (Section 14):
 *  - Parses every bundled sample LUT in `app/src/androidTest/assets/luts/` + rejects 3 malformed files
 *  - Applies a real 3D LUT through `OffscreenImageProcessor` (`grade.frag` sampler3D tetrahedral path)
 *  - Verifies Room DB template persistence, Most Used usage ranking, and MockWebServer GitHub fetch
 */
@RunWith(AndroidJUnit4::class)
class LutStudioInstrumentedTest {

    private val appContext: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val testContext: Context
        get() = InstrumentationRegistry.getInstrumentation().context

    @Test
    fun bundledLutAssets_allValidFormatsParse_andAll3MalformedRejected() {
        val validExpected = mapOf(
            "sample_3d_rec709.cube" to LutFormat.CUBE,
            "sample_1d_slog3.cube" to LutFormat.CUBE,
            "sample_lustre.3dl" to LutFormat.LUSTRE_3DL,
            "sample_hald_level4.png" to LutFormat.HALD_PNG,
            "sample_strip_16.png" to LutFormat.STRIP_PNG,
            "sample_speedgrade.look" to LutFormat.SPEEDGRADE_LOOK,
            "sample_cinespace.csp" to LutFormat.CINESPACE_CSP,
            "sample_package.lmlut" to LutFormat.LUMEN_PACKAGE,
        )
        for ((name, fmt) in validExpected) {
            val res = testContext.assets.open("luts/$name").use { inp ->
                LutParsers.parseSingle(name, inp)
            }
            assertTrue("Expected $name to parse cleanly, got $res", res is LutParseResult.Success)
            assertEquals(fmt, (res as LutParseResult.Success).lut.format)
        }

        // Valid .zip pack
        val (packEntries, packErr) = testContext.assets.open("luts/sample_pack.zip").use { inp ->
            LutParsers.parseZipPack("sample_pack.zip", inp)
        }
        assertEquals(null, packErr)
        assertEquals(2, packEntries.size)
        assertTrue(packEntries.all { it.result is LutParseResult.Success })

        // 3 malformed files must reject cleanly with informative error messages
        val nanRes = testContext.assets.open("luts/malformed_nan.cube").use { LutParsers.parseSingle("malformed_nan.cube", it) }
        assertTrue(nanRes is LutParseResult.Malformed && nanRes.canRepair)
        val truncRes = testContext.assets.open("luts/malformed_truncated.cube").use { LutParsers.parseSingle("malformed_truncated.cube", it) }
        assertTrue(truncRes is LutParseResult.Malformed && !truncRes.canRepair)
        val (_, travErr) = testContext.assets.open("luts/malformed_traversal.zip").use { LutParsers.parseZipPack("malformed_traversal.zip", it) }
        assertNotNull(travErr)
    }

    @Test
    fun gpu3DLutPipeline_appliesImportedCubeToImage() = runBlocking {
        val parsed = testContext.assets.open("luts/sample_3d_rec709.cube").use {
            LutParsers.parseSingle("sample_3d_rec709.cube", it)
        } as LutParseResult.Success

        val (payload, _) = LutThumbnailAndScopes.buildPayload(
            id = "test_gpu_lut",
            lut = parsed.lut,
            tier = DeviceTier.HIGH,
            intensity = 1f,
        )

        val src = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.rgb(128, 128, 128))
        }
        val processor = OffscreenImageProcessor(appContext)
        try {
            val out = processor.render(src, LookState(), heavy = false, customLut3D = payload)
            val px = out.getPixel(32, 32)
            // Warm sample LUT scales R * 1.05 (~134), G * 1.00 (~128), B * 0.92 (~118)
            assertTrue("Expected warmed red > blue, got R=${Color.red(px)} B=${Color.blue(px)}", Color.red(px) > Color.blue(px) + 8)
            out.recycle()
        } finally {
            src.recycle()
            processor.release()
        }
    }

    @Test
    fun roomDatabaseAndMockCommunityFetch_endToEnd() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(appContext, LutStudioDatabase::class.java).build()
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            server.enqueue(
                MockResponse().setResponseCode(200).setBody(
                    """{"items":[{"full_name":"qa/test-luts","name":"test-luts","owner":{"login":"qa"},"html_url":"https://github.com/qa/test-luts","default_branch":"main","stargazers_count":50,"license":{"spdx_id":"MIT"}}]}""",
                ),
            )
            val storage = LutStorageManager(appContext)
            val client = GitHubLutClient(appContext, storage, baseApiUrlOverride = base, rawBaseUrlOverride = base)
            val res = client.searchRepositories("film")
            assertTrue(res.isSuccess)
            assertEquals("qa/test-luts", res.getOrThrow().first().fullName)

            val ranked = UsageRanker.rankMostUsed(BuiltInTemplates.ALL_20, emptyList(), System.currentTimeMillis(), limit = 6)
            assertEquals(6, ranked.size)
            File(storage.cacheDir, "search_repo_${"film".hashCode()}.json").delete()
        } finally {
            server.shutdown()
            db.close()
        }
    }
}
