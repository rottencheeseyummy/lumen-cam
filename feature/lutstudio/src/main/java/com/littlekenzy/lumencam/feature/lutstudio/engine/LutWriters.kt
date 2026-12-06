package com.littlekenzy.lumencam.feature.lutstudio.engine

import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutType
import java.io.BufferedWriter
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

/**
 * Production LUT exporter writing all 5 required formats (Section 2 + Section 4):
 *  - `.cube` (3D at 17, 33 or 65 points; 1D optional)
 *  - `.3dl` (Autodesk Lustre 12-bit integer)
 *  - HALD `.png` (level 8 -> 512×512 [64³] or level 12 -> 1728×1728 [144³])
 *  - Strip `.png` (`N² × N` horizontal, e.g. `1024×32` or `4096×64`)
 *  - `.lmlut` (Zip package: `lut.cube`, `look.json`, `meta.json`, optional `thumb.jpg`)
 */
object LutWriters {

    fun writeCube3D(
        lut: LutData,
        out: OutputStream,
        targetSize: Int = lut.size.coerceIn(17, 65),
    ) {
        val uniform = LutEvaluator.toUniform3D(lut, targetSize = targetSize)
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("# Created by LumenCam LUT Studio\n")
        if (uniform.author.isNotBlank()) w.write("# Author: ${uniform.author}\n")
        if (uniform.description.isNotBlank()) w.write("# Description: ${uniform.description.replace('\n', ' ')}\n")
        if (uniform.licence.isNotBlank()) w.write("# Licence: ${uniform.licence}\n")
        w.write("# InputSpace: ${uniform.inputSpace.name}\n")
        w.write("TITLE \"${uniform.title.replace("\"", "")}\"\n")
        w.write("LUT_3D_SIZE ${uniform.size}\n")
        w.write("DOMAIN_MIN 0.000000 0.000000 0.000000\n")
        w.write("DOMAIN_MAX 1.000000 1.000000 1.000000\n")

        val data = uniform.data
        val triplets = data.size / 3
        val sb = StringBuilder(40)
        for (i in 0 until triplets) {
            sb.setLength(0)
            sb.append(String.format(Locale.US, "%.9f %.9f %.9f\n", data[i * 3], data[i * 3 + 1], data[i * 3 + 2]))
            w.write(sb.toString())
        }
        w.flush()
    }

    fun writeCube1D(lut: LutData, out: OutputStream, size: Int = if (lut.type == LutType.LUT_1D) lut.size else 256) {
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("# Created by LumenCam LUT Studio\n")
        if (lut.author.isNotBlank()) w.write("# Author: ${lut.author}\n")
        if (lut.licence.isNotBlank()) w.write("# Licence: ${lut.licence}\n")
        w.write("TITLE \"${lut.title.replace("\"", "")}\"\n")
        w.write("LUT_1D_SIZE $size\n")
        w.write("DOMAIN_MIN 0.000000 0.000000 0.000000\n")
        w.write("DOMAIN_MAX 1.000000 1.000000 1.000000\n")
        val tmp = FloatArray(3)
        val inv = 1f / (size - 1)
        for (i in 0 until size) {
            val v = i * inv
            LutEvaluator.evaluate(lut, v, v, v, tmp, tetrahedral = true)
            w.write(String.format(Locale.US, "%.9f %.9f %.9f\n", tmp[0], tmp[1], tmp[2]))
        }
        w.flush()
    }

    /** Writes an Autodesk Lustre `.3dl` (12-bit 0..4095 output range, B-fastest inside G inside R). */
    fun write3dl(
        lut: LutData,
        out: OutputStream,
        targetSize: Int = lut.size.coerceIn(17, 65),
        outputBits: Int = 12,
    ) {
        val uniform = LutEvaluator.toUniform3D(lut, targetSize = targetSize)
        val n = uniform.size
        val maxInt = (1 shl outputBits) - 1
        val w = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8))
        w.write("# Created by LumenCam LUT Studio\n")
        w.write("Mesh 0 $outputBits\n")
        // Shaper header row (0..1023 across n steps)
        val shaper = (0 until n).joinToString(" ") { i -> ((i.toFloat() / (n - 1)) * 1023f).roundToInt().toString() }
        w.write(shaper)
        w.write("\n")

        val data = uniform.data
        val s2 = n * n
        for (r in 0 until n) {
            for (g in 0 until n) {
                for (b in 0 until n) {
                    val idx = (b * s2 + g * n + r) * 3
                    val ri = (data[idx].coerceIn(0f, 1f) * maxInt).roundToInt()
                    val gi = (data[idx + 1].coerceIn(0f, 1f) * maxInt).roundToInt()
                    val bi = (data[idx + 2].coerceIn(0f, 1f) * maxInt).roundToInt()
                    w.write("$ri $gi $bi\n")
                }
            }
        }
        w.flush()
    }

    /** Writes a lossless HALD CLUT PNG at [level] (supported: 4..12; default 8 = 512×512 [64³], 12 = 1728×1728 [144³]). */
    fun writeHaldPng(lut: LutData, out: OutputStream, level: Int = 8) {
        require(level in 4..12) { "HALD level must be 4..12 (got $level)" }
        val dim = level * level * level
        val cubeSize = level * level
        val rgb = ByteArray(dim * dim * 3)
        val inv = 1f / (cubeSize - 1)
        val tmp = FloatArray(3)
        var dst = 0
        for (b in 0 until cubeSize) {
            val bf = b * inv
            for (g in 0 until cubeSize) {
                val gf = g * inv
                for (r in 0 until cubeSize) {
                    LutEvaluator.evaluate(lut, r * inv, gf, bf, tmp, tetrahedral = true)
                    rgb[dst++] = (tmp[0].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    rgb[dst++] = (tmp[1].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    rgb[dst++] = (tmp[2].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                }
            }
        }
        MinimalPngCodec.writeRgbPng(dim, dim, rgb, out)
    }

    /** Writes a lossless horizontal Strip PNG (`size² × size`, e.g. `1024×32` for 32pt or `4096×64` for 64pt). */
    fun writeStripPng(lut: LutData, out: OutputStream, size: Int = 32) {
        require(size in 8..64) { "Strip LUT size must be 8..64 (got $size)" }
        val width = size * size
        val height = size
        val rgb = ByteArray(width * height * 3)
        val inv = 1f / (size - 1)
        val tmp = FloatArray(3)
        for (b in 0 until size) {
            val bf = b * inv
            for (g in 0 until size) {
                val gf = g * inv
                for (r in 0 until size) {
                    LutEvaluator.evaluate(lut, r * inv, gf, bf, tmp, tetrahedral = true)
                    val px = b * size + r
                    val py = g
                    val dst = (py * width + px) * 3
                    rgb[dst] = (tmp[0].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    rgb[dst + 1] = (tmp[1].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                    rgb[dst + 2] = (tmp[2].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
                }
            }
        }
        MinimalPngCodec.writeRgbPng(width, height, rgb, out)
    }

    /** Writes a `.lmlut` LumenCam Look Package (`lut.cube`, `look.json`, `meta.json`, optional `thumb.jpg`). */
    fun writeLumenPackage(
        lut: LutData,
        lookJson: String,
        out: OutputStream,
        cubeSize: Int = 33,
        thumbJpeg: ByteArray? = null,
    ) {
        ZipOutputStream(out).use { zos ->
            // 1. lut.cube
            val cubeBuf = ByteArrayOutputStream()
            writeCube3D(lut, cubeBuf, targetSize = cubeSize)
            zos.putNextEntry(ZipEntry("lut.cube"))
            zos.write(cubeBuf.toByteArray())
            zos.closeEntry()

            // 2. look.json
            zos.putNextEntry(ZipEntry("look.json"))
            zos.write(lookJson.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // 3. meta.json
            val meta = buildString {
                append("{\n")
                append("  \"formatVersion\": 1,\n")
                append("  \"title\": \"${esc(lut.title)}\",\n")
                append("  \"author\": \"${esc(lut.author)}\",\n")
                append("  \"description\": \"${esc(lut.description)}\",\n")
                append("  \"licence\": \"${esc(lut.licence)}\",\n")
                append("  \"inputSpace\": \"${lut.inputSpace.name}\",\n")
                append("  \"outputSpace\": \"${lut.outputSpace.name}\",\n")
                append("  \"cubeSize\": $cubeSize,\n")
                append("  \"contentHash\": \"${lut.contentHash}\"\n")
                append("}\n")
            }
            zos.putNextEntry(ZipEntry("meta.json"))
            zos.write(meta.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            // 4. Optional thumb.jpg
            if (thumbJpeg != null && thumbJpeg.isNotEmpty()) {
                zos.putNextEntry(ZipEntry("thumb.jpg"))
                zos.write(thumbJpeg)
                zos.closeEntry()
            }
        }
    }

    private fun esc(s: String): String =
        s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")
}
