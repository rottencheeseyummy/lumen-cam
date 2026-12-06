package com.littlekenzy.lumencam.feature.lutstudio.engine

import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.feature.lutstudio.domain.LicenceCategory
import com.littlekenzy.lumencam.feature.lutstudio.domain.LicenceClassifier
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutParseResult
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

class LutParserWriterTest {

    private fun sampleGradedLut(size: Int = 17) = LutEvaluator.bakeLook(
        title = "Teal Amber Test",
        adjustments = LookAdjustments(contrast = 0.15f, warmth = 0.2f, shadowTint = -0.25f, highlightTint = 0.2f),
        toneCurve = ToneCurve.IDENTITY,
        targetSize = size,
        author = "LumenCam QA",
        description = "Synthetic teal-amber look for round-trip tests",
        licence = "MIT",
    )

    @Test
    fun cube3D_roundTrip_within_1e4() {
        val original = sampleGradedLut(17)
        val out = ByteArrayOutputStream()
        LutWriters.writeCube3D(original, out, targetSize = 17)

        val parsed = LutParsers.parseCube("teal_amber.cube", ByteArrayInputStream(out.toByteArray()))
        assertTrue("Expected Success, got $parsed", parsed is LutParseResult.Success)
        val lut = (parsed as LutParseResult.Success).lut
        assertEquals(LutType.LUT_3D, lut.type)
        assertEquals(17, lut.size)
        assertEquals("Teal Amber Test", lut.title)
        assertEquals("LumenCam QA", lut.author)
        assertEquals("MIT", lut.licence)
        assertEquals(original.data.size, lut.data.size)

        var maxErr = 0f
        for (i in original.data.indices) {
            maxErr = maxOf(maxErr, abs(original.data[i] - lut.data[i]))
        }
        assertTrue("Max .cube round-trip error $maxErr exceeded 1e-4", maxErr < 1e-4f)
    }

    @Test
    fun cube1D_roundTrip_within_1e4() {
        val id1d = LutEvaluator.identity1D(64, "Gamma 1D")
        for (i in 0 until 64) {
            val t = i / 63f
            id1d.data[i * 3] = t * t
            id1d.data[i * 3 + 1] = t
            id1d.data[i * 3 + 2] = kotlin.math.sqrt(t)
        }
        val out = ByteArrayOutputStream()
        LutWriters.writeCube1D(id1d, out, size = 64)

        val parsed = LutParsers.parseCube("gamma1d.cube", ByteArrayInputStream(out.toByteArray()))
        assertTrue(parsed is LutParseResult.Success)
        val lut = (parsed as LutParseResult.Success).lut
        assertEquals(LutType.LUT_1D, lut.type)
        assertEquals(64, lut.size)
        for (i in id1d.data.indices) {
            assertTrue(abs(id1d.data[i] - lut.data[i]) < 1e-4f)
        }
    }

    @Test
    fun lustre3dl_roundTrip_12bit_accurate() {
        val original = sampleGradedLut(17)
        val out = ByteArrayOutputStream()
        LutWriters.write3dl(original, out, targetSize = 17, outputBits = 12)

        val parsed = LutParsers.parse3dl("grade.3dl", ByteArrayInputStream(out.toByteArray()))
        assertTrue("Expected Success, got $parsed", parsed is LutParseResult.Success)
        val lut = (parsed as LutParseResult.Success).lut
        assertEquals(LutFormat.LUSTRE_3DL, lut.format)
        assertEquals(17, lut.size)
        // 12-bit quantization tolerance is 0.5 / 4095 ≈ 1.22e-4
        var maxErr = 0f
        for (i in original.data.indices) {
            maxErr = maxOf(maxErr, abs(original.data[i] - lut.data[i]))
        }
        assertTrue("Max .3dl error $maxErr exceeded 12-bit tolerance", maxErr < 3e-4f)
    }

    @Test
    fun haldPng_levelDetection_and_roundTrip() {
        assertEquals(4, LutParsers.detectHaldLevel(64, 64))
        assertEquals(8, LutParsers.detectHaldLevel(512, 512))
        assertEquals(12, LutParsers.detectHaldLevel(1728, 1728))
        assertEquals(16, LutParsers.detectHaldLevel(4096, 4096))
        assertEquals(10, LutParsers.detectHaldLevel(1000, 1000))
        assertNull(LutParsers.detectHaldLevel(999, 999))

        val original = sampleGradedLut(16)
        val out = ByteArrayOutputStream()
        LutWriters.writeHaldPng(original, out, level = 4) // 64x64 HALD = 16^3

        val parsed = LutParsers.parseImageLut("hald_level4.png", ByteArrayInputStream(out.toByteArray()))
        assertTrue("Expected HALD Success, got $parsed", parsed is LutParseResult.Success)
        val lut = (parsed as LutParseResult.Success).lut
        assertEquals(LutFormat.HALD_PNG, lut.format)
        assertEquals(16, lut.size)
        // 8-bit PNG quantization tolerance: <= 1/255 ≈ 0.004
        val probeIn = floatArrayOf(0.25f, 0.5f, 0.75f)
        val expected = FloatArray(3)
        val actual = FloatArray(3)
        LutEvaluator.evaluate(original, probeIn[0], probeIn[1], probeIn[2], expected)
        LutEvaluator.evaluate(lut, probeIn[0], probeIn[1], probeIn[2], actual)
        for (c in 0..2) {
            assertTrue("HALD mismatch ch=$c exp=${expected[c]} act=${actual[c]}", abs(expected[c] - actual[c]) < 0.01f)
        }
    }

    @Test
    fun stripPng_horizontalAndVerticalOrientation_detected() {
        val original = sampleGradedLut(16)
        // Horizontal strip 256x16
        val hOut = ByteArrayOutputStream()
        LutWriters.writeStripPng(original, hOut, size = 16)
        val hParsed = LutParsers.parseImageLut("strip_horiz.png", ByteArrayInputStream(hOut.toByteArray()))
        assertTrue("Horizontal strip failed: $hParsed", hParsed is LutParseResult.Success)
        assertEquals(LutFormat.STRIP_PNG, (hParsed as LutParseResult.Success).lut.format)
        assertEquals(16, hParsed.lut.size)

        // Vertical strip 16x256
        val n = 16
        val vRgb = ByteArray(n * n * n * 3)
        val inv = 1f / (n - 1)
        val tmp = FloatArray(3)
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    LutEvaluator.evaluate(original, r * inv, g * inv, b * inv, tmp)
                    val px = r
                    val py = b * n + g
                    val dst = (py * n + px) * 3
                    vRgb[dst] = (tmp[0].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    vRgb[dst + 1] = (tmp[1].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                    vRgb[dst + 2] = (tmp[2].coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                }
            }
        }
        val vOut = ByteArrayOutputStream()
        MinimalPngCodec.writeRgbPng(n, n * n, vRgb, vOut)
        val vParsed = LutParsers.parseImageLut("strip_vert.png", ByteArrayInputStream(vOut.toByteArray()))
        assertTrue("Vertical strip failed: $vParsed", vParsed is LutParseResult.Success)
        assertEquals(16, (vParsed as LutParseResult.Success).lut.size)
        assertEquals(hParsed.lut.contentHash, vParsed.lut.contentHash)
    }

    @Test
    fun speedGradeLook_and_cinespaceCsp_and_lmlut_parseCleanly() {
        val orig = LutEvaluator.identity3D(5, "SG Identity")
        // .look with hex little-endian floats
        val bb = ByteBuffer.allocate(orig.data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        orig.data.forEach { bb.putFloat(it) }
        val hex = bb.array().joinToString("") { String.format("%02X", it) }
        val lookXml = "<look><LUT><title>SG Look</title><size>5</size><data>$hex</data></LUT></look>"
        val lookRes = LutParsers.parseSpeedGradeLook("test.look", lookXml.byteInputStream())
        assertTrue("Expected .look Success, got $lookRes", lookRes is LutParseResult.Success)
        assertEquals(5, (lookRes as LutParseResult.Success).lut.size)

        // .csp with 1D pre-LUT + 3D 3x3x3
        val csp = buildString {
            appendLine("CSPLUTV100")
            appendLine("3D")
            repeat(3) {
                appendLine("2")
                appendLine("0.0 1.0")
                appendLine("0.0 1.0")
            }
            appendLine("3 3 3")
            val id3 = LutEvaluator.identity3D(3)
            for (i in 0 until 27) {
                appendLine("${id3.data[i * 3]} ${id3.data[i * 3 + 1]} ${id3.data[i * 3 + 2]}")
            }
        }
        val cspRes = LutParsers.parseCinespace("cine_slog3.csp", csp.byteInputStream())
        assertTrue("Expected .csp Success, got $cspRes", cspRes is LutParseResult.Success)
        assertEquals(ColorSpaceProfile.S_LOG3, (cspRes as LutParseResult.Success).lut.inputSpace)
        assertNotNull(cspRes.lut.preLut1D)

        // .lmlut round-trip
        val lmOut = ByteArrayOutputStream()
        LutWriters.writeLumenPackage(orig, """{"name":"Test Look","videoFps":24}""", lmOut, cubeSize = 17)
        val lmRes = LutParsers.parseLumenPackage("test.lmlut", ByteArrayInputStream(lmOut.toByteArray()))
        assertTrue("Expected .lmlut Success, got $lmRes", lmRes is LutParseResult.Success)
        val ok = lmRes as LutParseResult.Success
        assertEquals(LutFormat.LUMEN_PACKAGE, ok.lut.format)
        assertTrue(ok.embeddedTemplateJson?.contains("Test Look") == true)
    }

    @Test
    fun malformedCube_rejectedWithLineNumber_andRepairableWhenNaN() {
        val badNan = """
            TITLE "Broken NaN"
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 NaN 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val strict = LutParsers.parseCube("bad.cube", badNan.byteInputStream(), repair = false)
        assertTrue(strict is LutParseResult.Malformed)
        val mal = strict as LutParseResult.Malformed
        assertEquals(5, mal.lineNumber)
        assertTrue(mal.canRepair)

        val repaired = LutParsers.parseCube("bad.cube", badNan.byteInputStream(), repair = true)
        assertTrue(repaired is LutParseResult.Success)
        assertEquals(1, (repaired as LutParseResult.Success).lut.repairedCount)

        // Truncated cube cannot be repaired
        val truncated = "LUT_3D_SIZE 3\n0 0 0\n1 1 1\n"
        val truncRes = LutParsers.parseCube("trunc.cube", truncated.byteInputStream(), repair = false)
        assertTrue(truncRes is LutParseResult.Malformed)
        assertTrue(!(truncRes as LutParseResult.Malformed).canRepair)
    }

    @Test
    fun inputColorSpaceDetection_matchesMajorLogProfiles() {
        assertEquals(ColorSpaceProfile.S_LOG3, ColorSpaceTransforms.detectInputSpace("Sony_S-Log3_Cine.cube"))
        assertEquals(ColorSpaceProfile.LOG_C, ColorSpaceTransforms.detectInputSpace("ARRI_LogC_2383.cube"))
        assertEquals(ColorSpaceProfile.V_LOG, ColorSpaceTransforms.detectInputSpace("Lumix_V-Log_Warm.cube"))
        assertEquals(ColorSpaceProfile.F_LOG, ColorSpaceTransforms.detectInputSpace("XT4_FLog_Classic.cube"))
        assertEquals(ColorSpaceProfile.N_LOG, ColorSpaceTransforms.detectInputSpace("Z8_N-Log_Natural.cube"))
        assertEquals(ColorSpaceProfile.CINEON, ColorSpaceTransforms.detectInputSpace("Kodak_Cineon_Print.cube"))
        assertEquals(ColorSpaceProfile.ACESCCT, ColorSpaceTransforms.detectInputSpace("ACEScct_ShowLUT.cube"))
        assertEquals(ColorSpaceProfile.REC709_SRGB, ColorSpaceTransforms.detectInputSpace("Everyday_Rec709.cube"))
    }

    @Test
    fun contentHash_deduplicatesIdenticalLuts_andDistinguishesDifferent() {
        val a = sampleGradedLut(17)
        val out = ByteArrayOutputStream()
        LutWriters.writeCube3D(a, out, targetSize = 17)
        val b = (LutParsers.parseCube("renamed_copy.cube", ByteArrayInputStream(out.toByteArray())) as LutParseResult.Success).lut
        val c = LutEvaluator.identity3D(17)

        assertEquals(a.contentHash, b.contentHash)
        assertNotEquals(a.contentHash, c.contentHash)
    }

    @Test
    fun bakeLook_identityLook_producesIdentityLutWithin_1e3() {
        val baked = LutEvaluator.bakeLook(
            title = "Neutral",
            adjustments = LookAdjustments(),
            toneCurve = ToneCurve.IDENTITY,
            targetSize = 17,
        )
        val identity = LutEvaluator.identity3D(17)
        var maxErr = 0f
        for (i in identity.data.indices) {
            maxErr = maxOf(maxErr, abs(baked.data[i] - identity.data[i]))
        }
        assertTrue("Identity BakeLook error $maxErr exceeded 1e-3", maxErr < 1e-3f)
    }

    @Test
    fun stackedLuts_preCombinedCube_matchesSequentialApplicationWithin_1e3() {
        val lutA = LutEvaluator.bakeLook(
            title = "Warm Contrast",
            adjustments = LookAdjustments(warmth = 0.25f, contrast = 0.12f),
            toneCurve = ToneCurve.IDENTITY,
            targetSize = 33,
        )
        val lutB = LutEvaluator.bakeLook(
            title = "Cool Shadows",
            adjustments = LookAdjustments(shadowTint = -0.30f, fade = 0.08f),
            toneCurve = ToneCurve.IDENTITY,
            targetSize = 33,
        )
        val combined = LutEvaluator.combineStack(
            layers = listOf(lutA to 0.8f, lutB to 0.6f),
            targetSize = 33,
        )
        val seqA = FloatArray(3)
        val seqB = FloatArray(3)
        val combOut = FloatArray(3)
        val probes = listOf(
            floatArrayOf(0.15f, 0.25f, 0.35f),
            floatArrayOf(0.50f, 0.50f, 0.50f),
            floatArrayOf(0.82f, 0.44f, 0.21f),
            floatArrayOf(0.20f, 0.72f, 0.64f),
            floatArrayOf(0.90f, 0.85f, 0.78f),
        )
        var maxErr = 0f
        for (p in probes) {
            // Sequential application
            LutEvaluator.evaluate(lutA, p[0], p[1], p[2], seqA, tetrahedral = true)
            val m1r = p[0] + (seqA[0] - p[0]) * 0.8f
            val m1g = p[1] + (seqA[1] - p[1]) * 0.8f
            val m1b = p[2] + (seqA[2] - p[2]) * 0.8f
            LutEvaluator.evaluate(lutB, m1r, m1g, m1b, seqB, tetrahedral = true)
            val expR = m1r + (seqB[0] - m1r) * 0.6f
            val expG = m1g + (seqB[1] - m1g) * 0.6f
            val expB = m1b + (seqB[2] - m1b) * 0.6f

            // Combined 3D LUT lookup
            LutEvaluator.evaluate(combined, p[0], p[1], p[2], combOut, tetrahedral = true)
            maxErr = maxOf(maxErr, abs(expR - combOut[0]), abs(expG - combOut[1]), abs(expB - combOut[2]))
        }
        assertTrue("Stacked vs sequential max error $maxErr exceeded 1e-3", maxErr < 1e-3f)
    }

    @Test
    fun zipSafety_rejectsPathTraversal_andPreservesFolderCategories() {
        assertNull(LutParsers.sanitizeZipPath("../evil.cube"))
        assertNull(LutParsers.sanitizeZipPath("folder/../../etc/passwd"))
        assertNull(LutParsers.sanitizeZipPath("/absolute/path.cube"))
        assertNull(LutParsers.sanitizeZipPath("C:\\windows\\evil.cube"))
        assertEquals("Film/Kodak.cube", LutParsers.sanitizeZipPath("Film/Kodak.cube"))

        // Traversal zip must fail cleanly
        val evilZip = ByteArrayOutputStream()
        ZipOutputStream(evilZip).use { zos ->
            zos.putNextEntry(ZipEntry("../escape.cube"))
            zos.write("LUT_3D_SIZE 2\n".toByteArray())
            zos.closeEntry()
        }
        val (_, err) = LutParsers.parseZipPack("evil.zip", ByteArrayInputStream(evilZip.toByteArray()))
        assertNotNull(err)
        assertTrue(err!!.contains("traversal", ignoreCase = true))

        // Valid nested pack preserves category folder
        val cubeBytes = ByteArrayOutputStream().also { LutWriters.writeCube3D(LutEvaluator.identity3D(5), it, 5) }.toByteArray()
        val goodZip = ByteArrayOutputStream()
        ZipOutputStream(goodZip).use { zos ->
            zos.putNextEntry(ZipEntry("Cinematic/Teal.cube"))
            zos.write(cubeBytes)
            zos.closeEntry()
        }
        val (entries, okErr) = LutParsers.parseZipPack("pack.zip", ByteArrayInputStream(goodZip.toByteArray()))
        assertNull(okErr)
        assertEquals(1, entries.size)
        assertEquals("Cinematic", entries[0].categoryFolder)
        assertTrue(entries[0].result is LutParseResult.Success)
    }

    @Test
    fun licenceClassifier_coversAllCategories() {
        assertEquals(LicenceCategory.FREE_TO_USE, LicenceClassifier.classify("MIT"))
        assertEquals(LicenceCategory.FREE_TO_USE, LicenceClassifier.classify("CC0-1.0"))
        assertEquals(LicenceCategory.FREE_TO_USE, LicenceClassifier.classify("Apache-2.0"))
        assertEquals(LicenceCategory.FREE_TO_USE, LicenceClassifier.classify("CC-BY-4.0"))
        assertEquals(LicenceCategory.SHARE_ALIKE, LicenceClassifier.classify("CC-BY-SA-4.0"))
        assertEquals(LicenceCategory.SHARE_ALIKE, LicenceClassifier.classify("GPL-3.0"))
        assertEquals(LicenceCategory.NON_COMMERCIAL, LicenceClassifier.classify("CC-BY-NC-4.0"))
        assertEquals(LicenceCategory.UNKNOWN, LicenceClassifier.classify("unknown"))
        assertEquals(LicenceCategory.UNKNOWN, LicenceClassifier.classify("NOASSERTION"))
        assertEquals(LicenceCategory.UNKNOWN, LicenceClassifier.classify(""))
    }
}
