package com.littlekenzy.lumencam.feature.lutstudio.engine

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.abs

/**
 * Pure-Kotlin 8-bit RGB/RGBA PNG reader & writer (RFC 2083).
 *
 * Used directly by [LutWriters] for lossless HALD/Strip PNG export and by [LutParsers] so
 * HALD CLUT & Strip LUT PNG decoding works deterministically both on Android devices (with zero
 * colour-management/premultiplication distortion) and in pure JVM unit tests.
 */
object MinimalPngCodec {

    private val SIGNATURE = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    data class RgbaImage(val width: Int, val height: Int, val rgba: ByteArray)

    fun isPng(bytes: ByteArray): Boolean {
        if (bytes.size < 8) return false
        for (i in 0 until 8) if (bytes[i] != SIGNATURE[i]) return false
        return true
    }

    /** Writes an 8-bit non-interlaced RGB PNG (colorType=2, bitDepth=8) with Sub scanline filter. */
    fun writeRgbPng(width: Int, height: Int, rgb: ByteArray, out: OutputStream) {
        require(width > 0 && height > 0) { "Invalid PNG dimensions ${width}x$height" }
        require(rgb.size == width * height * 3) { "Expected ${width * height * 3} RGB bytes, got ${rgb.size}" }
        out.write(SIGNATURE)

        // IHDR
        val ihdr = ByteArrayOutputStream(13)
        DataOutputStream(ihdr).use { d ->
            d.writeInt(width)
            d.writeInt(height)
            d.writeByte(8) // bit depth
            d.writeByte(2) // RGB truecolour
            d.writeByte(0) // deflate
            d.writeByte(0) // adaptive filter
            d.writeByte(0) // non-interlaced
        }
        writeChunk(out, "IHDR", ihdr.toByteArray())

        // IDAT
        val idatRaw = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        DeflaterOutputStream(idatRaw, deflater).use { z ->
            val stride = width * 3
            val rowBuf = ByteArray(stride + 1)
            for (y in 0 until height) {
                val base = y * stride
                rowBuf[0] = 1 // Filter type 1 (Sub) compresses smooth LUT ramps very tightly
                for (i in 0 until stride) {
                    val cur = rgb[base + i].toInt() and 0xFF
                    val left = if (i >= 3) rgb[base + i - 3].toInt() and 0xFF else 0
                    rowBuf[i + 1] = ((cur - left) and 0xFF).toByte()
                }
                z.write(rowBuf)
            }
        }
        deflater.end()
        writeChunk(out, "IDAT", idatRaw.toByteArray())
        writeChunk(out, "IEND", ByteArray(0))
        out.flush()
    }

    /** Decodes an 8-bit or 16-bit non-interlaced RGB/RGBA/Grayscale PNG into 8-bit RGBA bytes. */
    fun decodePng(input: InputStream): RgbaImage? {
        val din = DataInputStream(input)
        val sig = ByteArray(8)
        if (readFullySafe(din, sig) < 8 || !isPng(sig)) return null

        var width = 0
        var height = 0
        var bitDepth = 0
        var colorType = 0
        var interlace = 0
        val idat = ByteArrayOutputStream()

        while (true) {
            val len = try { din.readInt() } catch (_: Exception) { break }
            if (len < 0 || len > 128 * 1024 * 1024) return null
            val typeBytes = ByteArray(4)
            if (readFullySafe(din, typeBytes) < 4) return null
            val type = String(typeBytes, Charsets.US_ASCII)
            val payload = ByteArray(len)
            if (len > 0 && readFullySafe(din, payload) < len) return null
            val crcBuf = ByteArray(4)
            if (readFullySafe(din, crcBuf) < 4) return null

            when (type) {
                "IHDR" -> {
                    if (payload.size < 13) return null
                    val h = DataInputStream(ByteArrayInputStream(payload))
                    width = h.readInt()
                    height = h.readInt()
                    bitDepth = h.readUnsignedByte()
                    colorType = h.readUnsignedByte()
                    h.readUnsignedByte() // compression
                    h.readUnsignedByte() // filter
                    interlace = h.readUnsignedByte()
                }
                "IDAT" -> idat.write(payload)
                "IEND" -> break
            }
        }

        if (width <= 0 || height <= 0 || width.toLong() * height.toLong() > 32_000_000L) return null
        if (interlace != 0) return null
        if (bitDepth != 8 && bitDepth != 16) return null
        val channels = when (colorType) {
            0 -> 1 // Grayscale
            2 -> 3 // RGB
            6 -> 4 // RGBA
            else -> return null
        }
        val bytesPerSample = bitDepth / 8
        val bpp = channels * bytesPerSample
        val stride = width * bpp

        val raw = InflaterInputStream(ByteArrayInputStream(idat.toByteArray())).use { it.readBytes() }
        if (raw.size < height * (stride + 1)) return null

        val prevRow = ByteArray(stride)
        val curRow = ByteArray(stride)
        val rgba = ByteArray(width * height * 4)

        var pos = 0
        for (y in 0 until height) {
            val filter = raw[pos++].toInt() and 0xFF
            for (i in 0 until stride) {
                val x = raw[pos++].toInt() and 0xFF
                val a = if (i >= bpp) curRow[i - bpp].toInt() and 0xFF else 0
                val b = prevRow[i].toInt() and 0xFF
                val c = if (i >= bpp) prevRow[i - bpp].toInt() and 0xFF else 0
                val recon = when (filter) {
                    0 -> x
                    1 -> (x + a) and 0xFF
                    2 -> (x + b) and 0xFF
                    3 -> (x + ((a + b) ushr 1)) and 0xFF
                    4 -> (x + paeth(a, b, c)) and 0xFF
                    else -> return null
                }
                curRow[i] = recon.toByte()
            }
            val rowOut = y * width * 4
            for (px in 0 until width) {
                val srcIdx = px * bpp
                val dstIdx = rowOut + px * 4
                when (channels) {
                    1 -> {
                        val v = curRow[srcIdx]
                        rgba[dstIdx] = v; rgba[dstIdx + 1] = v; rgba[dstIdx + 2] = v; rgba[dstIdx + 3] = 0xFF.toByte()
                    }
                    3 -> {
                        rgba[dstIdx] = curRow[srcIdx]
                        rgba[dstIdx + 1] = curRow[srcIdx + bytesPerSample]
                        rgba[dstIdx + 2] = curRow[srcIdx + 2 * bytesPerSample]
                        rgba[dstIdx + 3] = 0xFF.toByte()
                    }
                    4 -> {
                        rgba[dstIdx] = curRow[srcIdx]
                        rgba[dstIdx + 1] = curRow[srcIdx + bytesPerSample]
                        rgba[dstIdx + 2] = curRow[srcIdx + 2 * bytesPerSample]
                        rgba[dstIdx + 3] = curRow[srcIdx + 3 * bytesPerSample]
                    }
                }
            }
            System.arraycopy(curRow, 0, prevRow, 0, stride)
        }
        return RgbaImage(width, height, rgba)
    }

    private fun paeth(a: Int, b: Int, c: Int): Int {
        val p = a + b - c
        val pa = abs(p - a)
        val pb = abs(p - b)
        val pc = abs(p - c)
        return when {
            pa <= pb && pa <= pc -> a
            pb <= pc -> b
            else -> c
        }
    }

    private fun readFullySafe(din: InputStream, buf: ByteArray): Int {
        var offset = 0
        while (offset < buf.size) {
            val n = din.read(buf, offset, buf.size - offset)
            if (n <= 0) break
            offset += n
        }
        return offset
    }

    private fun writeChunk(out: OutputStream, type: String, payload: ByteArray) {
        val typeBytes = type.toByteArray(Charsets.US_ASCII)
        val header = ByteArrayOutputStream(8)
        DataOutputStream(header).use { d ->
            d.writeInt(payload.size)
            d.write(typeBytes)
        }
        out.write(header.toByteArray())
        if (payload.isNotEmpty()) out.write(payload)
        val crc = CRC32().apply {
            update(typeBytes)
            if (payload.isNotEmpty()) update(payload)
        }.value.toInt()
        val crcOut = ByteArrayOutputStream(4)
        DataOutputStream(crcOut).use { it.writeInt(crc) }
        out.write(crcOut.toByteArray())
    }
}
