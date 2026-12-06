package com.littlekenzy.lumencam.feature.livetovideo.engine

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import java.io.File
import kotlin.math.abs

/**
 * Stage 8 Output Verifier: validates that every exported MP4 matches the planned duration
 * (within 1 frame), target resolution, codec MIME, non-empty video stream and fast-start atom order.
 */
object OutputVerifier {

    data class VerificationReport(
        val passed: Boolean,
        val actualDurationMs: Long,
        val actualWidth: Int,
        val actualHeight: Int,
        val actualMime: String?,
        val fastStart: Boolean,
        val issues: List<String>,
    )

    fun verify(
        mp4File: File,
        expectedDurationUs: Long,
        expectedWidth: Int,
        expectedHeight: Int,
        expectedFps: Int,
        expectedMime: String,
    ): VerificationReport {
        val issues = ArrayList<String>()
        if (!mp4File.isFile || mp4File.length() < 1024L) {
            return VerificationReport(false, 0L, 0, 0, null, false, listOf("Output file is missing or empty"))
        }

        var actualDurMs = 0L
        var actualW = 0
        var actualH = 0
        var actualMime: String? = null

        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        try {
            retriever.setDataSource(mp4File.absolutePath)
            actualDurMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            actualW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            actualH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0

            extractor.setDataSource(mp4File.absolutePath)
            var videoTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrack = i
                    actualMime = mime
                    break
                }
            }
            if (videoTrack < 0) {
                issues += "No video track present in output MP4"
            } else {
                extractor.selectTrack(videoTrack)
                if (extractor.sampleTime < 0L) issues += "Video track contains zero samples"
            }
        } catch (t: Throwable) {
            issues += "Output MP4 is unreadable: ${t.message}"
        } finally {
            runCatching { extractor.release() }
            runCatching { retriever.release() }
        }

        // Exact duration check: within 1 frame (+20 ms MediaMuxer container rounding tolerance)
        val expectedMs = expectedDurationUs / 1000L
        val frameMs = (1000.0 / expectedFps.coerceIn(24, 60)).toLong() + 20L
        if (abs(actualDurMs - expectedMs) > frameMs) {
            issues += "Duration mismatch: expected ${expectedMs}ms ± ${frameMs}ms, got ${actualDurMs}ms"
        }

        if (actualW != expectedWidth || actualH != expectedHeight) {
            issues += "Resolution mismatch: expected ${expectedWidth}x${expectedHeight}, got ${actualW}x${actualH}"
        }

        if (actualMime != null && !actualMime.equals(expectedMime, ignoreCase = true)) {
            issues += "Codec mismatch: expected $expectedMime, got $actualMime"
        }

        val fastStart = Mp4FastStart.isFastStart(mp4File)
        if (!fastStart) {
            issues += "MP4 moov atom is not at file start"
        }

        return VerificationReport(
            passed = issues.isEmpty(),
            actualDurationMs = actualDurMs,
            actualWidth = actualW,
            actualHeight = actualH,
            actualMime = actualMime,
            fastStart = fastStart,
            issues = issues,
        )
    }
}
