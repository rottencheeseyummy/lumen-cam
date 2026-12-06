package com.littlekenzy.lumencam.feature.lutstudio.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutParseResult
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutType
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.Locale
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.cbrt
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Production LUT parser supporting all 8 required formats (Section 2):
 *  - `.cube` (1D & 3D, sizes 2..129, streaming line reader, NaN/Inf/range validation + repair mode)
 *  - `.3dl` (Lustre / Flame, 10/12/16-bit variants + Mesh header)
 *  - `.png` / `.jpg` HALD CLUT (levels 4..16 auto-detected)
 *  - `.png` Strip LUT (horizontal `N^2 x N`, vertical `N x N^2`, and 8x8 GPUImage `512x512` grid)
 *  - `.look` (SpeedGrade XML embedded LUT table)
 *  - `.csp` (Cinespace 1D pre-LUT + 3D)
 *  - `.lmlut` (LumenCam Zip package: `lut.cube`, `look.json`, `meta.json`, `thumb.jpg`)
 *  - `.zip` packs (recursive safe extraction preserving folder categories; zip-bomb & traversal hardened)
 */
object LutParsers {

    const val MAX_SINGLE_LUT_BYTES: Long = 50L * 1024L * 1024L
    const val MAX_PACK_BYTES: Long = 300L * 1024L * 1024L
    const val MAX_ZIP_ENTRIES: Int = 2_000
    const val MAX_COMPRESSION_RATIO: Double = 60.0

    val SUPPORTED_EXTENSIONS = setOf("cube", "3dl", "png", "jpg", "jpeg", "look", "csp", "lmlut", "zip")

    data class ZipPackEntryResult(
        val relativePath: String,
        val categoryFolder: String,
        val result: LutParseResult,
    )

    /** Dispatches a single LUT stream based on file name extension. */
    fun parseSingle(
        fileName: String,
        input: InputStream,
        fileSizeBytes: Long = -1L,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        if (fileSizeBytes > MAX_SINGLE_LUT_BYTES) {
            return LutParseResult.Malformed(
                fileName = fileName,
                reason = "File exceeds the 50 MB single-LUT limit (${fileSizeBytes / (1024 * 1024)} MB).",
            )
        }
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        val res = when (ext) {
            "cube" -> parseCube(fileName, input, repair, sourceUrl, categoryHint)
            "3dl" -> parse3dl(fileName, input, repair, sourceUrl, categoryHint)
            "png", "jpg", "jpeg" -> parseImageLut(fileName, input, sourceUrl, categoryHint)
            "look" -> parseSpeedGradeLook(fileName, input, repair, sourceUrl, categoryHint)
            "csp" -> parseCinespace(fileName, input, repair, sourceUrl, categoryHint)
            "lmlut" -> parseLumenPackage(fileName, input, repair, sourceUrl, categoryHint)
            else -> LutParseResult.Malformed(fileName, "Unsupported LUT extension '.$ext'.")
        }
        return res
    }

    // ------------------------------------------------------------------ .cube (Adobe / Resolve)

    fun parseCube(
        fileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val reader = BufferedReader(InputStreamReader(LimitedInputStream(input, MAX_SINGLE_LUT_BYTES), Charsets.UTF_8))
        var title = fileName.substringBeforeLast('.')
        var lut1DSize = 0
        var lut3DSize = 0
        var domainMin = floatArrayOf(0f, 0f, 0f)
        var domainMax = floatArrayOf(1f, 1f, 1f)
        var author = ""
        var licence = "unknown"
        val comments = StringBuilder()

        var data: FloatArray? = null
        var expectedTriplets = 0
        var writtenTriplets = 0
        var repaired = 0
        val warnings = mutableListOf<String>()
        var lineNo = 0

        try {
            while (true) {
                val rawLine = reader.readLine() ?: break
                lineNo++
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#")) {
                    val c = line.removePrefix("#").trim()
                    if (comments.length < 4096) comments.append(c).append('\n')
                    val lower = c.lowercase(Locale.US)
                    if (author.isEmpty() && (lower.startsWith("author:") || lower.startsWith("created by:"))) {
                        author = c.substringAfter(':').trim()
                    }
                    if (licence == "unknown" && (lower.startsWith("license:") || lower.startsWith("licence:"))) {
                        licence = c.substringAfter(':').trim().ifBlank { "unknown" }
                    }
                    continue
                }

                val upper = line.uppercase(Locale.US)
                when {
                    upper.startsWith("TITLE") -> {
                        val rest = line.substring(5).trim()
                        title = rest.trim('"', '\'').ifBlank { title }
                    }
                    upper.startsWith("LUT_3D_SIZE") -> {
                        val s = line.substringAfter(' ').trim().toIntOrNull()
                            ?: return LutParseResult.Malformed(fileName, "Invalid LUT_3D_SIZE on line $lineNo.", lineNo)
                        if (s !in 2..129) {
                            return LutParseResult.Malformed(fileName, "LUT_3D_SIZE $s out of supported range 2..129 (line $lineNo).", lineNo)
                        }
                        lut3DSize = s
                        expectedTriplets = s * s * s
                        data = FloatArray(expectedTriplets * 3)
                    }
                    upper.startsWith("LUT_1D_SIZE") -> {
                        val s = line.substringAfter(' ').trim().toIntOrNull()
                            ?: return LutParseResult.Malformed(fileName, "Invalid LUT_1D_SIZE on line $lineNo.", lineNo)
                        if (s !in 2..65536) {
                            return LutParseResult.Malformed(fileName, "LUT_1D_SIZE $s out of supported range 2..65536 (line $lineNo).", lineNo)
                        }
                        lut1DSize = s
                        expectedTriplets = s
                        data = FloatArray(expectedTriplets * 3)
                    }
                    upper.startsWith("DOMAIN_MIN") -> {
                        val vals = parseThreeFloats(line.substring(10).trim())
                            ?: return LutParseResult.Malformed(fileName, "Malformed DOMAIN_MIN on line $lineNo.", lineNo)
                        domainMin = vals
                    }
                    upper.startsWith("DOMAIN_MAX") -> {
                        val vals = parseThreeFloats(line.substring(10).trim())
                            ?: return LutParseResult.Malformed(fileName, "Malformed DOMAIN_MAX on line $lineNo.", lineNo)
                        domainMax = vals
                    }
                    upper.startsWith("LUT_1D_INPUT_RANGE") || upper.startsWith("LUT_3D_INPUT_RANGE") -> {
                        val parts = line.split(Regex("\\s+"))
                        if (parts.size >= 3) {
                            val mn = parts[1].toFloatOrNull()
                            val mx = parts[2].toFloatOrNull()
                            if (mn != null && mx != null && mx > mn) {
                                domainMin = floatArrayOf(mn, mn, mn)
                                domainMax = floatArrayOf(mx, mx, mx)
                            }
                        }
                    }
                    line[0].isDigit() || line[0] == '-' || line[0] == '+' || line[0] == '.' -> {
                        val buf = data ?: return LutParseResult.Malformed(
                            fileName, "Data row found before LUT_3D_SIZE / LUT_1D_SIZE (line $lineNo).", lineNo,
                        )
                        if (writtenTriplets >= expectedTriplets) {
                            if (repair) {
                                repaired++
                                continue
                            }
                            return LutParseResult.Malformed(
                                fileName,
                                "Too many data rows: expected $expectedTriplets triplets (extra row at line $lineNo).",
                                lineNo,
                                canRepair = true,
                            )
                        }
                        val parts = splitThreeTokens(line)
                            ?: return LutParseResult.Malformed(fileName, "Expected 3 RGB values on line $lineNo.", lineNo)
                        val r = parts[0].toFloatOrNull()
                        val g = parts[1].toFloatOrNull()
                        val b = parts[2].toFloatOrNull()
                        if (r == null || g == null || b == null || !r.isFinite() || !g.isFinite() || !b.isFinite()) {
                            if (!repair) {
                                return LutParseResult.Malformed(
                                    fileName,
                                    "Invalid/NaN/Inf value on line $lineNo: '$line'.",
                                    lineNo,
                                    canRepair = true,
                                )
                            }
                            repaired++
                            buf[writtenTriplets * 3] = (r?.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)
                            buf[writtenTriplets * 3 + 1] = (g?.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)
                            buf[writtenTriplets * 3 + 2] = (b?.takeIf { it.isFinite() } ?: 0f).coerceIn(0f, 1f)
                        } else if (r < -2f || r > 4f || g < -2f || g > 4f || b < -2f || b > 4f) {
                            if (!repair) {
                                return LutParseResult.Malformed(
                                    fileName,
                                    "Out-of-range value on line $lineNo: ($r, $g, $b).",
                                    lineNo,
                                    canRepair = true,
                                )
                            }
                            repaired++
                            buf[writtenTriplets * 3] = r.coerceIn(0f, 1f)
                            buf[writtenTriplets * 3 + 1] = g.coerceIn(0f, 1f)
                            buf[writtenTriplets * 3 + 2] = b.coerceIn(0f, 1f)
                        } else {
                            buf[writtenTriplets * 3] = r
                            buf[writtenTriplets * 3 + 1] = g
                            buf[writtenTriplets * 3 + 2] = b
                        }
                        writtenTriplets++
                    }
                }
            }
        } catch (e: LimitExceededException) {
            return LutParseResult.Malformed(fileName, "File exceeds the 50 MB single-LUT limit.")
        }

        val finalData = data
        if (finalData == null || (lut3DSize == 0 && lut1DSize == 0)) {
            return LutParseResult.Malformed(fileName, "Missing LUT_3D_SIZE or LUT_1D_SIZE header.")
        }
        if (writtenTriplets < expectedTriplets) {
            return LutParseResult.Malformed(
                fileName,
                "Truncated .cube file: got $writtenTriplets of $expectedTriplets RGB entries.",
                lineNo,
                canRepair = false,
            )
        }
        for (c in 0..2) {
            if (domainMax[c] <= domainMin[c]) {
                return LutParseResult.Malformed(fileName, "Invalid DOMAIN_MIN / DOMAIN_MAX range.")
            }
        }
        if (repaired > 0) warnings += "Repaired $repaired out-of-range/NaN entries by clamping."

        val is3D = lut3DSize > 0
        val size = if (is3D) lut3DSize else lut1DSize
        val detectedSpace = ColorSpaceTransforms.detectInputSpace(fileName, title, comments.toString())
        return LutParseResult.Success(
            LutData(
                title = title,
                type = if (is3D) LutType.LUT_3D else LutType.LUT_1D,
                size = size,
                data = finalData,
                domainMin = domainMin,
                domainMax = domainMax,
                inputSpace = detectedSpace,
                outputSpace = ColorSpaceProfile.REC709_SRGB,
                format = LutFormat.CUBE,
                author = author,
                licence = licence,
                sourceUrl = sourceUrl,
                contentHash = LutEvaluator.sha256FloatArray(finalData, size),
                categoryHint = categoryHint,
                repairedCount = repaired,
                warnings = warnings,
            ),
        )
    }

    // ------------------------------------------------------------------ .3dl (Lustre / Flame)

    fun parse3dl(
        fileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val reader = BufferedReader(InputStreamReader(LimitedInputStream(input, MAX_SINGLE_LUT_BYTES), Charsets.UTF_8))
        val title = fileName.substringBeforeLast('.')
        var explicitOutBits = 0
        val shaperInts = mutableListOf<Int>()
        val rawTriplets = ArrayList<Int>(33 * 33 * 33 * 3)
        var maxVal = 0
        var lineNo = 0
        var comments = StringBuilder()

        try {
            while (true) {
                val rawLine = reader.readLine() ?: break
                lineNo++
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#")) {
                    if (comments.length < 2048) comments.append(line.removePrefix("#").trim()).append('\n')
                    continue
                }
                if (line.startsWith("Mesh", ignoreCase = true)) {
                    val parts = line.split(Regex("\\s+"))
                    if (parts.size >= 3) {
                        explicitOutBits = parts[2].toIntOrNull() ?: 0
                    }
                    continue
                }
                val tokens = line.split(Regex("\\s+"))
                // Shaper header row has N >= 2 monotonically increasing ints (e.g. 0 64 128 ... 1023)
                if (rawTriplets.isEmpty() && shaperInts.isEmpty() && tokens.size != 3 && tokens.size >= 2 && tokens.all { it.toIntOrNull() != null }) {
                    tokens.forEach { shaperInts.add(it.toInt()) }
                    continue
                }
                if (tokens.size == 3) {
                    val r = tokens[0].toIntOrNull()
                    val g = tokens[1].toIntOrNull()
                    val b = tokens[2].toIntOrNull()
                    if (r == null || g == null || b == null) {
                        if (!repair) return LutParseResult.Malformed(fileName, "Malformed .3dl integer triplet on line $lineNo.", lineNo, canRepair = true)
                        continue
                    }
                    rawTriplets.add(r); rawTriplets.add(g); rawTriplets.add(b)
                    maxVal = maxOf(maxVal, r, g, b)
                }
            }
        } catch (_: LimitExceededException) {
            return LutParseResult.Malformed(fileName, "File exceeds the 50 MB single-LUT limit.")
        }

        val count = rawTriplets.size / 3
        if (count < 8) return LutParseResult.Malformed(fileName, "Empty or invalid .3dl LUT ($count triplets).")
        val cubeSize = cbrt(count.toDouble()).roundToInt()
        if (cubeSize !in 2..129 || cubeSize * cubeSize * cubeSize != count) {
            return LutParseResult.Malformed(fileName, "Non-cubic .3dl entry count $count (expected N³).")
        }

        val denom = when {
            explicitOutBits in 8..16 -> ((1 shl explicitOutBits) - 1).toFloat()
            maxVal <= 1023 -> 1023f
            maxVal <= 4095 -> 4095f
            else -> 65535f
        }

        // Standard Autodesk Lustre .3dl iterates B fastest, then G, then R.
        // Convert into canonical R-fastest order ((b * N + g) * N + r) * 3.
        val data = FloatArray(count * 3)
        var src = 0
        val s2 = cubeSize * cubeSize
        for (r in 0 until cubeSize) {
            for (g in 0 until cubeSize) {
                for (b in 0 until cubeSize) {
                    val dst = (b * s2 + g * cubeSize + r) * 3
                    data[dst] = (rawTriplets[src++] / denom).coerceIn(0f, 1f)
                    data[dst + 1] = (rawTriplets[src++] / denom).coerceIn(0f, 1f)
                    data[dst + 2] = (rawTriplets[src++] / denom).coerceIn(0f, 1f)
                }
            }
        }

        return LutParseResult.Success(
            LutData(
                title = title,
                type = LutType.LUT_3D,
                size = cubeSize,
                data = data,
                inputSpace = ColorSpaceTransforms.detectInputSpace(fileName, title, comments.toString()),
                outputSpace = ColorSpaceProfile.REC709_SRGB,
                format = LutFormat.LUSTRE_3DL,
                sourceUrl = sourceUrl,
                contentHash = LutEvaluator.sha256FloatArray(data, cubeSize),
                categoryHint = categoryHint,
            ),
        )
    }

    // ------------------------------------------------------------------ HALD CLUT & Strip PNG / JPG

    fun parseImageLut(
        fileName: String,
        input: InputStream,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val bytes = try {
            LimitedInputStream(input, MAX_SINGLE_LUT_BYTES).readBytes()
        } catch (_: LimitExceededException) {
            return LutParseResult.Malformed(fileName, "Image LUT exceeds the 50 MB limit.")
        }
        val decoded = decodeImageRgba(bytes)
            ?: return LutParseResult.Malformed(fileName, "Could not decode image LUT '$fileName'.")
        return parseImageRgba(fileName, decoded.width, decoded.height, decoded.rgba, sourceUrl, categoryHint)
    }

    /**
     * Auto-detects image LUT geometry from `(width, height)`:
     *  - **HALD CLUT** (levels 4..16): `width == height == level^3` -> cubeSize `level^2` (note: level 8 = 512×512 = 64³; we distinguish HALD vs 8×8 GPUImage square lookup by inspecting corner/gradient layout!).
     *  - **Horizontal Strip**: `width == size * size && height == size` (e.g. `1024×32`, `4096×64`, `256×16`).
     *  - **Vertical Strip**: `height == size * size && width == size` (e.g. `32×1024`, `64×4096`).
     */
    fun parseImageRgba(
        fileName: String,
        width: Int,
        height: Int,
        rgba: ByteArray,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val title = fileName.substringBeforeLast('.')
        val space = ColorSpaceTransforms.detectInputSpace(fileName, title)

        // 1. Horizontal strip: width = N*N, height = N (e.g. 1024x32 -> N=32, 4096x64 -> N=64, 289x17 -> N=17)
        if (height in 4..129 && width == height * height) {
            val n = height
            val data = FloatArray(n * n * n * 3)
            for (b in 0 until n) {
                for (g in 0 until n) {
                    for (r in 0 until n) {
                        val px = b * n + r
                        val py = g
                        val src = (py * width + px) * 4
                        val dst = ((b * n + g) * n + r) * 3
                        data[dst] = (rgba[src].toInt() and 0xFF) / 255f
                        data[dst + 1] = (rgba[src + 1].toInt() and 0xFF) / 255f
                        data[dst + 2] = (rgba[src + 2].toInt() and 0xFF) / 255f
                    }
                }
            }
            return LutParseResult.Success(
                LutData(
                    title = title, type = LutType.LUT_3D, size = n, data = data,
                    inputSpace = space, format = LutFormat.STRIP_PNG, sourceUrl = sourceUrl,
                    contentHash = LutEvaluator.sha256FloatArray(data, n), categoryHint = categoryHint,
                ),
            )
        }

        // 2. Vertical strip: width = N, height = N*N (e.g. 32x1024 -> N=32)
        if (width in 4..129 && height == width * width) {
            val n = width
            val data = FloatArray(n * n * n * 3)
            for (b in 0 until n) {
                for (g in 0 until n) {
                    for (r in 0 until n) {
                        val px = r
                        val py = b * n + g
                        val src = (py * width + px) * 4
                        val dst = ((b * n + g) * n + r) * 3
                        data[dst] = (rgba[src].toInt() and 0xFF) / 255f
                        data[dst + 1] = (rgba[src + 1].toInt() and 0xFF) / 255f
                        data[dst + 2] = (rgba[src + 2].toInt() and 0xFF) / 255f
                    }
                }
            }
            return LutParseResult.Success(
                LutData(
                    title = title, type = LutType.LUT_3D, size = n, data = data,
                    inputSpace = space, format = LutFormat.STRIP_PNG, sourceUrl = sourceUrl,
                    contentHash = LutEvaluator.sha256FloatArray(data, n), categoryHint = categoryHint,
                ),
            )
        }

        // 3. Square HALD CLUT (levels 4..16: width == height == level^3) OR 8x8 GPUImage 512x512 lookup
        if (width == height) {
            // Check 512x512 ambiguity: HALD level 8 vs GPUImage 8x8 tiles of 64x64.
            // In GPUImage 8x8 layout, pixel (x=63, y=0) has high Red (end of tile 0), whereas in HALD level 8
            // pixel (x=63, y=0) ALSO has high Red (end of first R ramp), but at (x=0, y=1) GPUImage has G=1/63
            // while HALD level 8 has R=0, G=8/63 (since one row of 512 holds 8 green steps of 64!).
            if (width == 512 && isGpuImage8x8Layout(rgba)) {
                val n = 64
                val data = FloatArray(n * n * n * 3)
                for (b in 0 until n) {
                    val tileX = (b % 8) * 64
                    val tileY = (b / 8) * 64
                    for (g in 0 until n) {
                        for (r in 0 until n) {
                            val src = ((tileY + g) * 512 + (tileX + r)) * 4
                            val dst = ((b * n + g) * n + r) * 3
                            data[dst] = (rgba[src].toInt() and 0xFF) / 255f
                            data[dst + 1] = (rgba[src + 1].toInt() and 0xFF) / 255f
                            data[dst + 2] = (rgba[src + 2].toInt() and 0xFF) / 255f
                        }
                    }
                }
                return LutParseResult.Success(
                    LutData(
                        title = title, type = LutType.LUT_3D, size = n, data = data,
                        inputSpace = space, format = LutFormat.STRIP_PNG, sourceUrl = sourceUrl,
                        contentHash = LutEvaluator.sha256FloatArray(data, n), categoryHint = categoryHint,
                    ),
                )
            }

            val level = detectHaldLevel(width, height)
            if (level != null) {
                val cubeSize = level * level // 16..256 (for level 12 -> 144, level 16 -> 256)
                // If cubeSize > 65 (e.g. HALD level 12 = 144^3), sample directly onto a clean 65^3 cube
                // so memory stays compact and GPU-ready without needing 144^3 (35 MB float buffer).
                val outSize = if (cubeSize <= 65) cubeSize else 65
                val data = FloatArray(outSize * outSize * outSize * 3)
                val maxIn = (cubeSize - 1).toFloat()
                val invOut = 1f / (outSize - 1)
                var dst = 0
                for (b in 0 until outSize) {
                    val bi = ((b * invOut) * maxIn).roundToInt().coerceIn(0, cubeSize - 1)
                    for (g in 0 until outSize) {
                        val gi = ((g * invOut) * maxIn).roundToInt().coerceIn(0, cubeSize - 1)
                        for (r in 0 until outSize) {
                            val ri = ((r * invOut) * maxIn).roundToInt().coerceIn(0, cubeSize - 1)
                            // Canonical HALD index: linear index = ri + cubeSize * (gi + cubeSize * bi)
                            val lin = ri + cubeSize * (gi + cubeSize * bi)
                            val src = lin * 4
                            data[dst++] = (rgba[src].toInt() and 0xFF) / 255f
                            data[dst++] = (rgba[src + 1].toInt() and 0xFF) / 255f
                            data[dst++] = (rgba[src + 2].toInt() and 0xFF) / 255f
                        }
                    }
                }
                val note = if (cubeSize > 65) listOf("HALD level $level (${cubeSize}³) sampled to 65³ for mobile GPU.") else emptyList()
                return LutParseResult.Success(
                    LutData(
                        title = title, type = LutType.LUT_3D, size = outSize, data = data,
                        inputSpace = space, format = LutFormat.HALD_PNG, sourceUrl = sourceUrl,
                        contentHash = LutEvaluator.sha256FloatArray(data, outSize),
                        categoryHint = categoryHint, warnings = note,
                    ),
                )
            }
        }

        return LutParseResult.Malformed(
            fileName,
            "Unrecognised image LUT dimensions ${width}×${height}. Expected HALD CLUT (level 4–16) or Strip LUT (N²×N / N×N²).",
        )
    }

    /** Returns HALD level (4..16) if [width] == [height] == level³, else null. */
    fun detectHaldLevel(width: Int, height: Int): Int? {
        if (width != height) return null
        for (level in 4..16) {
            if (level * level * level == width) return level
        }
        return null
    }

    private fun isGpuImage8x8Layout(rgba: ByteArray): Boolean {
        // Check pixel (64, 0): in HALD level 8, (64,0) is R=0, G=1/63, B=0 (very dark).
        // In GPUImage 8x8 tiles, (64,0) is start of tile 1: R=0, G=0, B=1/63 (also dark),
        // whereas (448, 0) in HALD is R=0, G=7/63, B=0 (greenish) vs GPUImage R=0, G=0, B=7/63 (bluish).
        // Even stronger: (0, 64) in HALD is B=8/63, while (0, 63) in GPUImage is G=1.0, B=0 (bright green!).
        val idx063 = (63 * 512 + 0) * 4
        val g063 = (rgba[idx063 + 1].toInt() and 0xFF)
        val b063 = (rgba[idx063 + 2].toInt() and 0xFF)
        val idx064 = (64 * 512 + 0) * 4
        val g064 = (rgba[idx064 + 1].toInt() and 0xFF)
        // GPUImage tile boundary has sharp jump from G≈255 at y=63 down to G≈0 at y=64
        return (g063 - g064) > 100 && g063 > b063
    }

    // ------------------------------------------------------------------ .look (Adobe SpeedGrade XML)

    fun parseSpeedGradeLook(
        fileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val text = try {
            LimitedInputStream(input, MAX_SINGLE_LUT_BYTES).readBytes().toString(Charsets.UTF_8)
        } catch (_: LimitExceededException) {
            return LutParseResult.Malformed(fileName, "SpeedGrade .look exceeds the 50 MB limit.")
        }
        val title = Regex("<title>([^<]+)</title>", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)?.trim()
            ?: fileName.substringBeforeLast('.')
        val sizeMatch = Regex("<size>\"?(\\d+)\"?</size>", RegexOption.IGNORE_CASE).find(text)
            ?: return LutParseResult.Malformed(fileName, "Missing <size> tag in SpeedGrade .look file.")
        val size = sizeMatch.groupValues[1].toIntOrNull()
            ?: return LutParseResult.Malformed(fileName, "Invalid <size> in SpeedGrade .look file.")
        if (size !in 2..129) return LutParseResult.Malformed(fileName, "Unsupported .look LUT size $size.")

        val dataMatch = Regex("<data>\\s*\"?([\\s\\S]*?)\"?\\s*</data>", RegexOption.IGNORE_CASE).find(text)
            ?: return LutParseResult.Malformed(fileName, "Missing <data> block in SpeedGrade .look file.")
        val rawBody = dataMatch.groupValues[1].trim()
        val expectedFloats = size * size * size * 3
        val floats = FloatArray(expectedFloats)

        // SpeedGrade .look encodes LUT payload either as hex-encoded IEEE754 little-endian floats,
        // base64-encoded floats, or whitespace-separated decimal floats.
        val compact = rawBody.replace(Regex("\\s+"), "")
        val parsedOk = when {
            compact.length == expectedFloats * 8 && compact.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> {
                val bytes = ByteArray(expectedFloats * 4)
                for (i in bytes.indices) {
                    bytes[i] = compact.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
                val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until expectedFloats) {
                    val v = bb.float
                    if (!v.isFinite()) {
                        if (!repair) return LutParseResult.Malformed(fileName, "NaN/Inf in SpeedGrade .look hex LUT.", canRepair = true)
                        floats[i] = 0f
                    } else floats[i] = v
                }
                true
            }
            rawBody.contains(' ') || rawBody.contains('\n') -> {
                val toks = rawBody.split(Regex("\\s+")).filter { it.isNotEmpty() }
                if (toks.size < expectedFloats) {
                    return LutParseResult.Malformed(fileName, "Truncated .look LUT data: ${toks.size} < $expectedFloats floats.")
                }
                for (i in 0 until expectedFloats) {
                    val v = toks[i].toFloatOrNull()
                    if (v == null || !v.isFinite()) {
                        if (!repair) return LutParseResult.Malformed(fileName, "Invalid float in .look data.", canRepair = true)
                        floats[i] = 0f
                    } else floats[i] = v
                }
                true
            }
            else -> {
                runCatching {
                    val decoded = Base64.getDecoder().decode(compact)
                    if (decoded.size < expectedFloats * 4) return@runCatching false
                    val bb = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until expectedFloats) floats[i] = bb.float.takeIf { it.isFinite() } ?: 0f
                    true
                }.getOrDefault(false)
            }
        }
        if (!parsedOk) return LutParseResult.Malformed(fileName, "Unrecognised <data> encoding in .look file.")

        return LutParseResult.Success(
            LutData(
                title = title, type = LutType.LUT_3D, size = size, data = floats,
                inputSpace = ColorSpaceTransforms.detectInputSpace(fileName, title),
                format = LutFormat.SPEEDGRADE_LOOK, sourceUrl = sourceUrl,
                contentHash = LutEvaluator.sha256FloatArray(floats, size), categoryHint = categoryHint,
            ),
        )
    }

    // ------------------------------------------------------------------ .csp (Cinespace 1D pre-LUT + 3D)

    fun parseCinespace(
        fileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        val reader = BufferedReader(InputStreamReader(LimitedInputStream(input, MAX_SINGLE_LUT_BYTES), Charsets.UTF_8))
        val lines = mutableListOf<String>()
        try {
            while (true) {
                val l = reader.readLine() ?: break
                val t = l.trim()
                if (t.isNotEmpty() && !t.startsWith("#")) lines.add(t)
            }
        } catch (_: LimitExceededException) {
            return LutParseResult.Malformed(fileName, "Cinespace .csp exceeds the 50 MB limit.")
        }

        if (lines.size < 12 || !lines[0].equals("CSPLUTV100", ignoreCase = true)) {
            return LutParseResult.Malformed(fileName, "Missing CSPLUTV100 header in .csp file.", 1)
        }
        val kind = lines[1].uppercase(Locale.US)
        if (kind != "3D") {
            return LutParseResult.Malformed(fileName, "Only 3D Cinespace .csp files are supported (found '$kind').", 2)
        }

        var idx = 2
        // Optional BEGIN METADATA ... END METADATA block
        if (idx < lines.size && lines[idx].equals("BEGIN METADATA", ignoreCase = true)) {
            while (idx < lines.size && !lines[idx].equals("END METADATA", ignoreCase = true)) idx++
            idx++
        }

        // Parse 3 per-channel 1D pre-LUTs (R, G, B)
        val preIn = Array(3) { FloatArray(0) }
        val preOut = Array(3) { FloatArray(0) }
        for (ch in 0..2) {
            if (idx + 2 >= lines.size) return LutParseResult.Malformed(fileName, "Truncated 1D pre-LUT in .csp.")
            val n = lines[idx++].toIntOrNull()
                ?: return LutParseResult.Malformed(fileName, "Invalid pre-LUT length in .csp.", idx)
            val ins = lines[idx++].split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
            val outs = lines[idx++].split(Regex("\\s+")).mapNotNull { it.toFloatOrNull() }
            if (ins.size < n || outs.size < n) return LutParseResult.Malformed(fileName, "Incomplete pre-LUT channel $ch in .csp.")
            preIn[ch] = ins.take(n).toFloatArray()
            preOut[ch] = outs.take(n).toFloatArray()
        }

        // Bake irregular pre-LUTs onto a uniform 256-point per-channel 1D shaper
        val preSize = 256
        val preUniform = FloatArray(preSize * 3)
        for (ch in 0..2) {
            val xs = preIn[ch]
            val ys = preOut[ch]
            for (i in 0 until preSize) {
                val x = i / (preSize - 1f)
                preUniform[i * 3 + ch] = samplePiecewise1D(xs, ys, x)
            }
        }

        // 3D grid dimensions: "Nx Ny Nz"
        if (idx >= lines.size) return LutParseResult.Malformed(fileName, "Missing 3D cube size in .csp.")
        val dims = lines[idx++].split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        if (dims.size < 3 || dims[0] != dims[1] || dims[1] != dims[2] || dims[0] !in 2..129) {
            return LutParseResult.Malformed(fileName, "Unsupported non-uniform or out-of-range .csp cube size: $dims.")
        }
        val cubeSize = dims[0]
        val expected = cubeSize * cubeSize * cubeSize
        val data = FloatArray(expected * 3)
        var written = 0
        while (idx < lines.size && written < expected) {
            val toks = splitThreeTokens(lines[idx++])
                ?: return LutParseResult.Malformed(fileName, "Malformed RGB row in .csp.", idx)
            val r = toks[0].toFloatOrNull(); val g = toks[1].toFloatOrNull(); val b = toks[2].toFloatOrNull()
            if (r == null || g == null || b == null || !r.isFinite() || !g.isFinite() || !b.isFinite()) {
                if (!repair) return LutParseResult.Malformed(fileName, "NaN/Inf value in .csp.", idx, canRepair = true)
                data[written * 3] = 0f; data[written * 3 + 1] = 0f; data[written * 3 + 2] = 0f
            } else {
                data[written * 3] = r; data[written * 3 + 1] = g; data[written * 3 + 2] = b
            }
            written++
        }
        if (written < expected) return LutParseResult.Malformed(fileName, "Truncated .csp cube: got $written of $expected entries.")

        val title = fileName.substringBeforeLast('.')
        return LutParseResult.Success(
            LutData(
                title = title, type = LutType.LUT_3D, size = cubeSize, data = data,
                preLut1D = preUniform, preLutSize = preSize,
                inputSpace = ColorSpaceTransforms.detectInputSpace(fileName, title),
                format = LutFormat.CINESPACE_CSP, sourceUrl = sourceUrl,
                contentHash = LutEvaluator.sha256FloatArray(data, cubeSize), categoryHint = categoryHint,
            ),
        )
    }

    // ------------------------------------------------------------------ .lmlut (LumenCam Package)

    fun parseLumenPackage(
        fileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
        categoryHint: String = "",
    ): LutParseResult {
        var cubeBytes: ByteArray? = null
        var lookJson: String? = null
        var metaJson: String? = null

        ZipInputStream(LimitedInputStream(input, MAX_SINGLE_LUT_BYTES)).use { zis ->
            var entries = 0
            var totalUncompressed = 0L
            while (true) {
                val entry = zis.nextEntry ?: break
                entries++
                if (entries > 64) return LutParseResult.Malformed(fileName, "Too many entries in .lmlut package.")
                val name = sanitizeZipPath(entry.name)
                    ?: return LutParseResult.Malformed(fileName, "Rejected unsafe path '${entry.name}' in .lmlut.")
                if (entry.isDirectory) continue
                val payload = readZipEntryBounded(zis, MAX_SINGLE_LUT_BYTES - totalUncompressed)
                    ?: return LutParseResult.Malformed(fileName, "Uncompressed .lmlut exceeds size safety limit.")
                totalUncompressed += payload.size
                when (name.lowercase(Locale.US)) {
                    "lut.cube" -> cubeBytes = payload
                    "look.json" -> lookJson = payload.toString(Charsets.UTF_8)
                    "meta.json" -> metaJson = payload.toString(Charsets.UTF_8)
                }
            }
        }
        val cube = cubeBytes ?: return LutParseResult.Malformed(fileName, "Missing lut.cube inside .lmlut package.")
        val parsed = parseCube(fileName.substringBeforeLast('.') + ".cube", ByteArrayInputStream(cube), repair, sourceUrl, categoryHint)
        if (parsed !is LutParseResult.Success) return parsed

        val meta = metaJson.orEmpty()
        val title = extractJsonField(meta, "title") ?: parsed.lut.title
        val author = extractJsonField(meta, "author") ?: parsed.lut.author
        val description = extractJsonField(meta, "description") ?: parsed.lut.description
        val licence = extractJsonField(meta, "licence") ?: extractJsonField(meta, "license") ?: parsed.lut.licence
        val space = extractJsonField(meta, "inputSpace")?.let(ColorSpaceProfile::fromToken) ?: parsed.lut.inputSpace

        return LutParseResult.Success(
            lut = parsed.lut.copy(
                title = title,
                author = author,
                description = description,
                licence = licence,
                inputSpace = space,
                format = LutFormat.LUMEN_PACKAGE,
            ),
            embeddedTemplateJson = lookJson,
        )
    }

    // ------------------------------------------------------------------ .zip pack (Security hardened)

    /**
     * Safely unpacks a `.zip` LUT pack recursively while preserving folder names as categories.
     * Enforces Section 2 + Section 8 security constraints:
     *  - Max 300 MB total uncompressed pack size, max 50 MB per LUT, max 2,000 entries
     *  - Rejects path traversal (`../`, leading `/`, drive letters)
     *  - Rejects zip bombs (uncompressed / compressed ratio > 60× once uncompressed > 2 MB)
     */
    fun parseZipPack(
        zipFileName: String,
        input: InputStream,
        repair: Boolean = false,
        sourceUrl: String = "",
    ): Pair<List<ZipPackEntryResult>, String?> {
        val results = mutableListOf<ZipPackEntryResult>()
        var totalUncompressed = 0L
        var entryCount = 0

        try {
            ZipInputStream(LimitedInputStream(input, MAX_PACK_BYTES)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entryCount++
                    if (entryCount > MAX_ZIP_ENTRIES) {
                        return results to "Zip pack exceeded max $MAX_ZIP_ENTRIES entries limit."
                    }
                    val safePath = sanitizeZipPath(entry.name)
                        ?: return results to "Rejected unsafe zip entry path '${entry.name}' (path traversal blocked)."
                    if (entry.isDirectory) continue
                    val leaf = safePath.substringAfterLast('/')
                    if (leaf.startsWith(".") || safePath.startsWith("__MACOSX/")) continue
                    val ext = leaf.substringAfterLast('.', "").lowercase(Locale.US)
                    if (ext !in SUPPORTED_EXTENSIONS || ext == "zip") continue

                    val remainingPack = MAX_PACK_BYTES - totalUncompressed
                    val entryLimit = minOf(MAX_SINGLE_LUT_BYTES, remainingPack)
                    val bytes = readZipEntryBounded(zis, entryLimit)
                        ?: return results to "Zip pack exceeded 300 MB uncompressed safety limit (zip-bomb protection)."
                    totalUncompressed += bytes.size

                    // Zip-bomb compression ratio check
                    val compSize = entry.compressedSize
                    if (compSize > 0 && bytes.size > 2L * 1024L * 1024L && (bytes.size.toDouble() / compSize.toDouble()) > MAX_COMPRESSION_RATIO) {
                        return results to "Rejected suspicious compression ratio in '$safePath' (zip-bomb protection)."
                    }

                    val folder = safePath.substringBeforeLast('/', "").trim('/')
                    val category = folder.ifBlank { zipFileName.substringBeforeLast('.') }
                    val parsed = parseSingle(
                        fileName = leaf,
                        input = ByteArrayInputStream(bytes),
                        fileSizeBytes = bytes.size.toLong(),
                        repair = repair,
                        sourceUrl = sourceUrl,
                        categoryHint = category,
                    )
                    results += ZipPackEntryResult(safePath, category, parsed)
                }
            }
        } catch (_: LimitExceededException) {
            return results to "Zip pack exceeds the 300 MB limit."
        } catch (t: Throwable) {
            return results to "Failed to read zip pack: ${t.message}"
        }
        return results to null
    }

    /** Rejects any path traversal (`..`), absolute paths, Windows drive letters or NUL bytes. */
    fun sanitizeZipPath(rawPath: String): String? {
        if (rawPath.isBlank() || rawPath.contains('\u0000')) return null
        val normalized = rawPath.replace('\\', '/')
        if (normalized.startsWith("/") || normalized.matches(Regex("^[A-Za-z]:.*"))) return null
        val segments = normalized.split('/')
        for (seg in segments) {
            if (seg == "..") return null
        }
        return normalized.trimEnd('/')
    }

    // ------------------------------------------------------------------ Helpers

    private fun decodeImageRgba(bytes: ByteArray): MinimalPngCodec.RgbaImage? {
        // Prefer deterministic zero-colour-management PNG codec first (works on JVM & Android!)
        if (MinimalPngCodec.isPng(bytes)) {
            MinimalPngCodec.decodePng(ByteArrayInputStream(bytes))?.let { return it }
        }
        // Fallback to Android BitmapFactory (handles JPEG HALDs, interlaced PNG, WebP)
        return runCatching {
            val opts = BitmapFactory.Options().apply {
                inScaled = false
                inPremultiplied = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
            val w = bmp.width
            val h = bmp.height
            val buf = ByteBuffer.allocate(w * h * 4)
            bmp.copyPixelsToBuffer(buf)
            bmp.recycle()
            MinimalPngCodec.RgbaImage(w, h, buf.array())
        }.getOrNull()
    }

    private fun samplePiecewise1D(xs: FloatArray, ys: FloatArray, x: Float): Float {
        if (xs.isEmpty() || ys.isEmpty()) return x
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()
        for (i in 0 until xs.size - 1) {
            if (x <= xs[i + 1]) {
                val span = (xs[i + 1] - xs[i]).coerceAtLeast(1e-6f)
                val t = (x - xs[i]) / span
                return ys[i] + (ys[i + 1] - ys[i]) * t
            }
        }
        return ys.last()
    }

    private fun parseThreeFloats(str: String): FloatArray? {
        val parts = splitThreeTokens(str) ?: return null
        val a = parts[0].toFloatOrNull() ?: return null
        val b = parts[1].toFloatOrNull() ?: return null
        val c = parts[2].toFloatOrNull() ?: return null
        if (!a.isFinite() || !b.isFinite() || !c.isFinite()) return null
        return floatArrayOf(a, b, c)
    }

    private fun splitThreeTokens(line: String): Array<String>? {
        var i = 0
        val n = line.length
        fun nextToken(): String? {
            while (i < n && line[i] <= ' ') i++
            if (i >= n) return null
            val start = i
            while (i < n && line[i] > ' ') i++
            return line.substring(start, i)
        }
        val t0 = nextToken() ?: return null
        val t1 = nextToken() ?: return null
        val t2 = nextToken() ?: return null
        return arrayOf(t0, t1, t2)
    }

    private fun readZipEntryBounded(zis: ZipInputStream, maxBytes: Long): ByteArray? {
        if (maxBytes <= 0L) return null
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            val n = zis.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun extractJsonField(json: String, key: String): String? {
        val m = Regex("\"$key\"\\s*:\\s*\"([^\"]*)\"").find(json)
        return m?.groupValues?.get(1)?.ifBlank { null }
    }

    private class LimitExceededException : RuntimeException()

    private class LimitedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var readSoFar = 0L
        override fun read(): Int {
            val b = delegate.read()
            if (b != -1 && ++readSoFar > maxBytes) throw LimitExceededException()
            return b
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) {
                readSoFar += n
                if (readSoFar > maxBytes) throw LimitExceededException()
            }
            return n
        }
        override fun close() = delegate.close()
    }
}
