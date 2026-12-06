package com.littlekenzy.lumencam.feature.livetovideo

import com.littlekenzy.lumencam.feature.livetovideo.data.LivePhotoBinaryParser
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LivePhotoParserTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun assetsDir(): File {
        val candidates = listOf(
            File("../../app/src/androidTest/assets/livephotos"),
            File("app/src/androidTest/assets/livephotos"),
            File("../app/src/androidTest/assets/livephotos"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app/src/androidTest/assets/livephotos from ${File(".").absolutePath}")
    }

    @Test
    fun parsesLumenCamNativeMotionPhoto() {
        val file = File(assetsDir(), "lumen_native_MV.jpg")
        val detected = LivePhotoBinaryParser.inspectFile(file, file.name)
        assertNotNull("LumenCam native Motion Photo must be detected", detected)
        assertEquals(LivePhotoFormat.LUMENCAM_NATIVE, detected!!.format)
        assertEquals(1_500_000L, detected.keyFrameTimestampUs)
        assertEquals(36L, detected.mp4LengthBytes)

        val outMp4 = tmp.newFile("lumen_extracted.mp4")
        assertTrue(LivePhotoBinaryParser.extractEmbeddedVideo(file, detected, outMp4))
        assertEquals(36L, outMp4.length())
    }

    @Test
    fun parsesPixelMicroVideoMotionPhoto() {
        val file = File(assetsDir(), "pixel_motion.jpg")
        val detected = LivePhotoBinaryParser.inspectFile(file, "PXL_20260101_120000.MP.jpg")
        assertNotNull(detected)
        assertEquals(LivePhotoFormat.PIXEL_MOTION_PHOTO, detected!!.format)
        assertEquals(1_200_000L, detected.keyFrameTimestampUs)

        val outMp4 = tmp.newFile("pixel_extracted.mp4")
        assertTrue(LivePhotoBinaryParser.extractEmbeddedVideo(file, detected, outMp4))
    }

    @Test
    fun parsesSamsungMotionPhotoDataMarker() {
        val file = File(assetsDir(), "samsung_motion.jpg")
        val detected = LivePhotoBinaryParser.inspectFile(file, file.name)
        assertNotNull(detected)
        assertEquals(LivePhotoFormat.SAMSUNG_MOTION_PHOTO, detected!!.format)
        assertEquals(36L, detected.mp4LengthBytes)

        val outMp4 = tmp.newFile("samsung_extracted.mp4")
        assertTrue(LivePhotoBinaryParser.extractEmbeddedVideo(file, detected, outMp4))
    }

    @Test
    fun parsesPlainShortMp4Video() {
        val file = File(assetsDir(), "plain_clip.mp4")
        val detected = LivePhotoBinaryParser.inspectFile(file, file.name)
        assertNotNull(detected)
        assertEquals(LivePhotoFormat.PLAIN_VIDEO, detected!!.format)
        assertEquals(0L, detected.mp4OffsetBytes)
        assertEquals(-1L, detected.keyFrameTimestampUs)
    }

    @Test
    fun matchesIphoneHeicAndMovPairByBaseNameAndTimestamp() {
        val candidates = listOf(
            LivePhotoBinaryParser.FileCandidate("content://media/1", "IMG_0001.HEIC", "image/heic", 1_700_000_000_000L),
            LivePhotoBinaryParser.FileCandidate("content://media/2", "IMG_0001.MOV", "video/quicktime", 1_700_000_000_500L),
            LivePhotoBinaryParser.FileCandidate("content://media/3", "LUMEN_20260101.jpg", "image/jpeg", 1_700_000_010_000L),
            LivePhotoBinaryParser.FileCandidate("content://media/4", "LUMEN_20260101_LIVE.mp4", "video/mp4", 1_700_000_010_200L),
        )
        val pairs = LivePhotoBinaryParser.matchPairedFiles(candidates)
        assertEquals(2, pairs.size)
        assertEquals(LivePhotoFormat.IPHONE_HEIC_MOV, pairs[0].format)
        assertEquals("content://media/1", pairs[0].still.uri)
        assertEquals("content://media/2", pairs[0].video.uri)
        assertEquals(LivePhotoFormat.PAIRED_STILL_VIDEO, pairs[1].format)
        assertEquals("content://media/3", pairs[1].still.uri)
        assertEquals("content://media/4", pairs[1].video.uri)
    }

    @Test
    fun plainHeicWithoutEmbeddedVideoReturnsNullForStillFallbackPrompt() {
        val file = File(assetsDir(), "iphone_IMG_0001.heic")
        val detected = LivePhotoBinaryParser.inspectFile(file, file.name)
        assertNull("Standalone HEIC without companion or embedded MP4 must trigger still fallback prompt", detected)
    }

    @Test
    fun jpegWithStrippedXmpAndAppendedMp4StillDetectsMotionVideo() {
        // Simulates a Motion Photo whose XMP header was stripped by a third-party picker/gallery
        val jpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10,
            'J'.code.toByte(), 'F'.code.toByte(), 'I'.code.toByte(), 'F'.code.toByte(),
            0, 1, 1, 0, 0, 1, 0, 1, 0, 0, 0xFF.toByte(), 0xD9.toByte(),
        )
        val mp4 = ByteArray(80)
        // ISO BMFF ftyp isom box at offset 0 of mp4
        mp4[3] = 20
        mp4[4] = 'f'.code.toByte(); mp4[5] = 't'.code.toByte(); mp4[6] = 'y'.code.toByte(); mp4[7] = 'p'.code.toByte()
        mp4[8] = 'i'.code.toByte(); mp4[9] = 's'.code.toByte(); mp4[10] = 'o'.code.toByte(); mp4[11] = 'm'.code.toByte()
        mp4[23] = 60
        mp4[24] = 'm'.code.toByte(); mp4[25] = 'd'.code.toByte(); mp4[26] = 'a'.code.toByte(); mp4[27] = 't'.code.toByte()

        val f = tmp.newFile("stripped_xmp_motion.jpg")
        f.writeBytes(jpeg + mp4)
        val detected = LivePhotoBinaryParser.inspectFile(f, f.name)
        assertNotNull("Appended MP4 after JPEG EOI must still be detected even if XMP is missing", detected)
        assertEquals(LivePhotoFormat.ANDROID_MOTION_PHOTO, detected!!.format)
        assertEquals(80L, detected.mp4LengthBytes)
    }
}
