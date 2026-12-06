package com.littlekenzy.lumencam.feature.livetovideo.data

import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoFormat
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * Pure-Kotlin binary format parser for all Live Photo / Motion Photo container formats
 * (runs both on Android and in pure JVM unit tests):
 *  1. LumenCam native Motion Photo (`x:xmptk="Lumen Cam"` + MotionPhoto XMP + embedded MP4)
 *  2. Google Pixel / Android Motion Photo 1.0 (`Container:Directory` XMP) & MicroVideo v1 (`GCamera:MicroVideoOffset`)
 *  3. Samsung Motion Photo (`MotionPhoto_Data` trailing marker + optional XMP)
 *  4. HEIC / ISOBMFF Motion Photo (`ftyp` heic/mif1 with embedded XMP / trailing `ftyp` MP4 box)
 *  5. Paired still (JPEG/HEIC) + separate video (MOV/MP4) including iPhone HEIC + MOV pairs
 *  6. Plain MP4 / MOV short video
 */
object LivePhotoBinaryParser {

    private val SAMSUNG_MARKER = "MotionPhoto_Data".toByteArray(StandardCharsets.US_ASCII)
    private val FTYP_MAGIC = byteArrayOf('f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte())

    private val PRESENTATION_TS_REGEX = Regex(
        """(?:GCamera:MotionPhotoPresentationTimestampUs|GCamera:MicroVideoPresentationTimestampUs)="(-?\d+)"""",
    )
    private val ITEM_LENGTH_REGEX = Regex(
        """Item:Semantic="MotionPhoto"[^>]*?Item:Length="(\d+)"|Item:Length="(\d+)"[^>]*?Item:Semantic="MotionPhoto"""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val MICRO_VIDEO_OFFSET_REGEX = Regex("""GCamera:MicroVideoOffset="(\d+)"""")

    data class DetectedContainer(
        val format: LivePhotoFormat,
        val mp4OffsetBytes: Long,
        val mp4LengthBytes: Long,
        val keyFrameTimestampUs: Long,
        val isHeic: Boolean = false,
    )

    /** Inspects a file on disk and returns its embedded Motion Photo / video metadata if present. */
    fun inspectFile(file: File, displayName: String = file.name): DetectedContainer? {
        if (!file.isFile || file.length() < 16) return null
        val total = file.length()
        val headSize = minOf(total, 256L * 1024L).toInt()
        val head = ByteArray(headSize)
        file.inputStream().use { input ->
            var off = 0
            while (off < headSize) {
                val n = input.read(head, off, headSize - off)
                if (n <= 0) break
                off += n
            }
        }

        // 1. Check ISO BMFF magic (MP4 / MOV / HEIC)
        if (head.size >= 12 && matchesAt(head, 4, FTYP_MAGIC)) {
            val brand = String(head, 8, 4, StandardCharsets.US_ASCII).lowercase()
            val isHeicBrand = brand in setOf("heic", "heix", "hevc", "hevx", "mif1", "msf1")
            if (!isHeicBrand) {
                // Plain MP4 / MOV video container
                return DetectedContainer(
                    format = LivePhotoFormat.PLAIN_VIDEO,
                    mp4OffsetBytes = 0L,
                    mp4LengthBytes = total,
                    keyFrameTimestampUs = -1L,
                    isHeic = false,
                )
            }
            // HEIC container: check for embedded Motion Photo XMP or second ftyp MP4 stream
            val xmp = findXmpInBytes(head)
            if (xmp != null) {
                val mp4Len = parseMp4LengthFromXmp(xmp)
                if (mp4Len != null && mp4Len in 16 until total) {
                    val start = total - mp4Len
                    return DetectedContainer(
                        format = classifyXmpFormat(xmp, displayName),
                        mp4OffsetBytes = start,
                        mp4LengthBytes = mp4Len,
                        keyFrameTimestampUs = parsePresentationTsUs(xmp),
                        isHeic = true,
                    )
                }
            }
            val embeddedMp4 = findSecondaryMp4Offset(file, total)
            if (embeddedMp4 != null && total - embeddedMp4 >= 16) {
                return DetectedContainer(
                    format = LivePhotoFormat.ANDROID_MOTION_PHOTO,
                    mp4OffsetBytes = embeddedMp4,
                    mp4LengthBytes = total - embeddedMp4,
                    keyFrameTimestampUs = -1L,
                    isHeic = true,
                )
            }
            return null
        }

        // 2. Check JPEG SOI (FF D8)
        val isJpeg = head.size >= 4 && (head[0].toInt() and 0xFF) == 0xFF && (head[1].toInt() and 0xFF) == 0xD8
        if (!isJpeg) return null

        // 2a. XMP-based Motion Photo (LumenCam native, Google Pixel, Android Motion Photo 1.0, MicroVideo)
        val xmp = findXmpInBytes(head)
        val xmpLen = MotionPhotoCodec.findMp4Length(head) ?: xmp?.let(::parseMp4LengthFromXmp)
        if (xmpLen != null && xmpLen in 16 until total) {
            val offset = total - xmpLen
            return DetectedContainer(
                format = classifyXmpFormat(xmp.orEmpty(), displayName),
                mp4OffsetBytes = offset,
                mp4LengthBytes = xmpLen,
                keyFrameTimestampUs = parsePresentationTsUs(xmp.orEmpty()),
            )
        }

        // 2b. Samsung legacy/hybrid "MotionPhoto_Data" marker anywhere in file
        val samsungOffset = findSamsungMotionPhotoOffset(file, total)
        if (samsungOffset != null && total - samsungOffset >= 16) {
            return DetectedContainer(
                format = LivePhotoFormat.SAMSUNG_MOTION_PHOTO,
                mp4OffsetBytes = samsungOffset,
                mp4LengthBytes = total - samsungOffset,
                keyFrameTimestampUs = parsePresentationTsUs(xmp.orEmpty()),
            )
        }

        // 2c. Generic post-JPEG-EOI embedded MP4 fallback (handles Motion Photos whose XMP
        // was modified/stripped by OEM galleries or photo pickers)
        val postEoiMp4 = findSecondaryMp4Offset(file, total)
        if (postEoiMp4 != null && total - postEoiMp4 >= 64) {
            return DetectedContainer(
                format = LivePhotoFormat.ANDROID_MOTION_PHOTO,
                mp4OffsetBytes = postEoiMp4,
                mp4LengthBytes = total - postEoiMp4,
                keyFrameTimestampUs = parsePresentationTsUs(xmp.orEmpty()),
            )
        }

        return null
    }

    /** Extracts the embedded MP4 track from [sourceFile] into [outMp4]. */
    fun extractEmbeddedVideo(sourceFile: File, container: DetectedContainer, outMp4: File): Boolean {
        if (container.mp4LengthBytes <= 0L || container.mp4OffsetBytes + container.mp4LengthBytes > sourceFile.length()) {
            return false
        }
        RandomAccessFile(sourceFile, "r").use { raf ->
            raf.seek(container.mp4OffsetBytes)
            BufferedOutputStream(FileOutputStream(outMp4), 64 * 1024).use { out ->
                val buf = ByteArray(64 * 1024)
                var remaining = container.mp4LengthBytes
                while (remaining > 0L) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remaining -= n
                }
                if (remaining != 0L) {
                    outMp4.delete()
                    return false
                }
            }
        }
        return validateMp4Header(outMp4)
    }

    /** Validates that a video file begins with a valid ISO BMFF box (`ftyp`/`moov`/`mdat`/`wide`/`free`). */
    fun validateMp4Header(file: File): Boolean {
        if (!file.isFile || file.length() < 16L) return false
        val hdr = ByteArray(12)
        val n = file.inputStream().use { it.read(hdr) }
        if (n < 12) return false
        val boxType = String(hdr, 4, 4, StandardCharsets.US_ASCII)
        return boxType in setOf("ftyp", "moov", "mdat", "free", "wide")
    }

    /**
     * Pairs still images (JPEG/HEIC) with companion MOV/MP4 videos by base name and capture time.
     * Supports iPhone `IMG_1234.HEIC` + `IMG_1234.MOV` and LumenCam legacy `LUMEN_xxx.jpg` + `LUMEN_xxx_LIVE.mp4`.
     */
    fun matchPairedFiles(
        candidates: List<FileCandidate>,
        maxTimestampDeltaMs: Long = 3_000L,
    ): List<PairedMatch> {
        val stills = candidates.filter { it.isStill }
        val videos = candidates.filter { it.isVideo }
        val usedVideos = HashSet<String>()
        val results = ArrayList<PairedMatch>()

        for (still in stills) {
            val stillBase = normalizedBaseName(still.displayName)
            // Exact base-name match first (e.g. IMG_0001.HEIC + IMG_0001.MOV or LUMEN_1.jpg + LUMEN_1_LIVE.mp4)
            val byName = videos.firstOrNull { v ->
                v.uri !in usedVideos && (
                    normalizedBaseName(v.displayName).equals(stillBase, ignoreCase = true) ||
                        normalizedBaseName(v.displayName).removeSuffix("_live").equals(stillBase, ignoreCase = true)
                    )
            }
            val match = byName ?: videos.firstOrNull { v ->
                v.uri !in usedVideos &&
                    still.captureTimeMs > 0L && v.captureTimeMs > 0L &&
                    kotlin.math.abs(still.captureTimeMs - v.captureTimeMs) <= maxTimestampDeltaMs
            }
            if (match != null) {
                usedVideos += match.uri
                val isIphone = still.displayName.endsWith(".heic", ignoreCase = true) &&
                    match.displayName.endsWith(".mov", ignoreCase = true)
                results += PairedMatch(
                    still = still,
                    video = match,
                    format = if (isIphone) LivePhotoFormat.IPHONE_HEIC_MOV else LivePhotoFormat.PAIRED_STILL_VIDEO,
                )
            }
        }
        return results
    }

    data class FileCandidate(
        val uri: String,
        val displayName: String,
        val mimeType: String,
        val captureTimeMs: Long = 0L,
    ) {
        val isStill: Boolean
            get() = mimeType.startsWith("image/", ignoreCase = true) ||
                displayName.endsWith(".jpg", true) ||
                displayName.endsWith(".jpeg", true) ||
                displayName.endsWith(".heic", true) ||
                displayName.endsWith(".heif", true)
        val isVideo: Boolean
            get() = mimeType.startsWith("video/", ignoreCase = true) ||
                displayName.endsWith(".mp4", true) ||
                displayName.endsWith(".mov", true)
    }

    data class PairedMatch(
        val still: FileCandidate,
        val video: FileCandidate,
        val format: LivePhotoFormat,
    )

    fun normalizedBaseName(name: String): String =
        name.substringAfterLast('/').substringBeforeLast('.').trim()

    private fun classifyXmpFormat(xmp: String, displayName: String): LivePhotoFormat = when {
        xmp.contains("Lumen Cam", ignoreCase = true) || displayName.contains("_MV.", ignoreCase = true) ->
            LivePhotoFormat.LUMENCAM_NATIVE
        xmp.contains("Samsung", ignoreCase = true) || xmp.contains("MotionPhoto_Data") ->
            LivePhotoFormat.SAMSUNG_MOTION_PHOTO
        displayName.startsWith("PXL_", ignoreCase = true) || displayName.startsWith("MVIMG_", ignoreCase = true) ||
            xmp.contains("MicroVideoOffset") ->
            LivePhotoFormat.PIXEL_MOTION_PHOTO
        else -> LivePhotoFormat.ANDROID_MOTION_PHOTO
    }

    private fun parseMp4LengthFromXmp(xmp: String): Long? {
        ITEM_LENGTH_REGEX.find(xmp)?.let { m ->
            val len = (m.groupValues[1].ifEmpty { m.groupValues[2] }).toLongOrNull()
            if (len != null && len > 0L) return len
        }
        MICRO_VIDEO_OFFSET_REGEX.find(xmp)?.let { m ->
            val len = m.groupValues[1].toLongOrNull()
            if (len != null && len > 0L) return len
        }
        return null
    }

    private fun parsePresentationTsUs(xmp: String): Long {
        val m = PRESENTATION_TS_REGEX.find(xmp) ?: return -1L
        return m.groupValues[1].toLongOrNull() ?: -1L
    }

    private fun findXmpInBytes(bytes: ByteArray): String? {
        val text = String(bytes, StandardCharsets.ISO_8859_1)
        val start = text.indexOf("<x:xmpmeta")
        if (start < 0) return null
        val end = text.indexOf("</x:xmpmeta>", start)
        return if (end > start) text.substring(start, end + "</x:xmpmeta>".length) else text.substring(start)
    }

    private fun findSamsungMotionPhotoOffset(file: File, total: Long): Long? {
        val chunkSize = 64 * 1024
        val overlap = SAMSUNG_MARKER.size
        val buf = ByteArray(chunkSize + overlap)
        var filePos = 0L
        RandomAccessFile(file, "r").use { raf ->
            while (filePos < total) {
                raf.seek(filePos)
                val read = raf.read(buf)
                if (read <= 0) break
                val idx = indexOfBytes(buf, read, SAMSUNG_MARKER)
                if (idx >= 0) {
                    val dataStart = filePos + idx + SAMSUNG_MARKER.size
                    if (dataStart < total - 16) return dataStart
                }
                if (read < buf.size) break
                filePos += chunkSize
            }
        }
        return null
    }

    private fun findSecondaryMp4Offset(file: File, total: Long): Long? {
        if (total < 32) return null
        val chunkSize = 64 * 1024
        val buf = ByteArray(chunkSize + 16)
        var filePos = 16L // skip primary ftyp at byte 4..11 while catching any post-JPEG-EOI MP4
        RandomAccessFile(file, "r").use { raf ->
            while (filePos < total - 12) {
                raf.seek(filePos)
                val read = raf.read(buf)
                if (read < 12) break
                var i = 4
                while (i + 8 <= read) {
                    if (matchesAt(buf, i, FTYP_MAGIC)) {
                        val brand = String(buf, i + 4, 4, StandardCharsets.US_ASCII).lowercase()
                        if (brand in setOf("mp41", "mp42", "isom", "avc1", "qt  ", "iso2", "m4v ")) {
                            return filePos + i - 4
                        }
                    }
                    i++
                }
                if (read < buf.size) break
                filePos += chunkSize
            }
        }
        return null
    }

    private fun indexOfBytes(haystack: ByteArray, length: Int, needle: ByteArray): Int {
        outer@ for (i in 0..(length - needle.size)) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }

    private fun matchesAt(data: ByteArray, offset: Int, magic: ByteArray): Boolean {
        if (offset < 0 || offset + magic.size > data.size) return false
        for (i in magic.indices) {
            if (data[offset + i] != magic[i]) return false
        }
        return true
    }
}
