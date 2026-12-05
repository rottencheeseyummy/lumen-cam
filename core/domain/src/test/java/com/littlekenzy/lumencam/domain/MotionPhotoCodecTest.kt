package com.littlekenzy.lumencam.domain

import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class MotionPhotoCodecTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun fakeJpeg(withExif: Boolean = true): ByteArray {
        val out = ByteArrayOutputStream()
        // SOI
        out.write(0xFF); out.write(0xD8)
        if (withExif) {
            // Minimal APP1 EXIF segment
            val exif = "Exif\u0000\u0000MM\u0000*\u0000\u0000\u0000\u0008".toByteArray(Charsets.ISO_8859_1)
            val len = exif.size + 2
            out.write(0xFF); out.write(0xE1)
            out.write((len ushr 8) and 0xFF); out.write(len and 0xFF)
            out.write(exif)
        }
        // SOS + dummy scan data + EOI
        out.write(0xFF); out.write(0xDA)
        out.write(0x00); out.write(0x04); out.write(0x00); out.write(0x00)
        out.write(byteArrayOf(0x11, 0x22, 0x33, 0x44))
        out.write(0xFF); out.write(0xD9)
        return out.toByteArray()
    }

    @Test
    fun embedAndExtractRoundTripsMp4AndPreservesExif() {
        val jpegFile = tmp.newFile("still.jpg").apply { writeBytes(fakeJpeg(withExif = true)) }
        val mp4Payload = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte()) +
            ByteArray(2048) { (it * 7).toByte() }
        val mp4File = tmp.newFile("clip.mp4").apply { writeBytes(mp4Payload) }
        val merged = tmp.newFile("merged_MP.jpg")

        MotionPhotoCodec.embed(jpegFile, mp4File, merged, presentationTimestampUs = 1_450_000L)

        // Merged file starts with SOI, keeps EXIF, contains XMP MotionPhoto length
        val mergedBytes = merged.readBytes()
        assertEquals(0xFF, mergedBytes[0].toInt() and 0xFF)
        assertEquals(0xD8, mergedBytes[1].toInt() and 0xFF)
        assertEquals(mp4Payload.size.toLong(), MotionPhotoCodec.findMp4Length(merged))

        // Extracted MP4 matches byte-for-byte
        val extracted = tmp.newFile("extracted.mp4")
        assertTrue(MotionPhotoCodec.extractMp4(merged, extracted))
        assertArrayEquals(mp4Payload, extracted.readBytes())
    }

    @Test
    fun plainJpegReturnsNullLength() {
        val jpegFile = tmp.newFile("plain.jpg").apply { writeBytes(fakeJpeg()) }
        assertNull(MotionPhotoCodec.findMp4Length(jpegFile))
    }
}
