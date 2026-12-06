package com.littlekenzy.lumencam.feature.livetovideo.data

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.feature.livetovideo.domain.ColorSpaceKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoFormat
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android Live Photo parser supporting LumenCam native Motion Photos, Android / Pixel / Samsung
 * Motion Photos, paired still+MOV/MP4 (including iPhone HEIC+MOV), plain short videos, and
 * graceful still-image fallback for corrupt or non-Live inputs.
 */
@Singleton
class LivePhotoParser @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val cacheRoot: File
        get() = File(context.cacheDir, "ltv_parsed").apply { mkdirs() }

    /**
     * Parses a batch of incoming URIs, automatically pairing sibling still+video files
     * (such as iPhone `IMG_0001.HEIC` + `IMG_0001.MOV` or LumenCam legacy `_LIVE.mp4`)
     * while preserving the user's selection order.
     */
    suspend fun parseAll(
        uris: List<String>,
        allowStillFallback: Boolean = false,
        companionVideoByStillUri: Map<String, String> = emptyMap(),
    ): List<ParseLivePhotoResult> = withContext(Dispatchers.IO) {
        val metaByUri = uris.associateWith { queryUriMeta(it) }
        val candidates = uris.map { uri ->
            val m = metaByUri[uri]!!
            LivePhotoBinaryParser.FileCandidate(
                uri = uri,
                displayName = m.displayName,
                mimeType = m.mimeType,
                captureTimeMs = m.lastModifiedMs,
            )
        }
        val paired = LivePhotoBinaryParser.matchPairedFiles(candidates)
        val pairedVideoUris = paired.map { it.video.uri }.toSet()
        val pairedByStillUri = paired.associateBy { it.still.uri }

        val results = ArrayList<ParseLivePhotoResult>(uris.size)
        for (uri in uris) {
            if (uri in pairedVideoUris) continue
            val pair = pairedByStillUri[uri]
            if (pair != null) {
                results += parsePaired(pair.still.uri, pair.video.uri, pair.format)
            } else {
                val explicitCompanion = companionVideoByStillUri[uri]
                if (explicitCompanion != null) {
                    results += parsePaired(uri, explicitCompanion, LivePhotoFormat.LUMENCAM_NATIVE)
                } else {
                    results += parseSingle(uri, allowStillFallback = allowStillFallback)
                }
            }
        }
        results
    }

    suspend fun parseSingle(
        uriString: String,
        allowStillFallback: Boolean = false,
        explicitCompanionVideoUri: String? = null,
    ): ParseLivePhotoResult = withContext(Dispatchers.IO) {
        if (explicitCompanionVideoUri != null) {
            return@withContext parsePaired(uriString, explicitCompanionVideoUri, LivePhotoFormat.LUMENCAM_NATIVE)
        }
        val meta = queryUriMeta(uriString)
        val localFile = copyUriToCache(uriString, meta.displayName)
            ?: return@withContext ParseLivePhotoResult.Failed(uriString, "Could not open ${meta.displayName}")

        val detected = LivePhotoBinaryParser.inspectFile(localFile, meta.displayName)
        if (detected == null) {
            if (!allowStillFallback) {
                return@withContext ParseLivePhotoResult.NotALivePhoto(
                    uri = uriString,
                    displayName = meta.displayName,
                    canImportAsStill = meta.mimeType.startsWith("image/", true) ||
                        meta.displayName.endsWith(".jpg", true) ||
                        meta.displayName.endsWith(".jpeg", true) ||
                        meta.displayName.endsWith(".png", true) ||
                        meta.displayName.endsWith(".heic", true),
                    reason = "This file is not a Live Photo. Add it as a still clip instead?",
                )
            }
            return@withContext buildStillFallback(uriString, localFile, meta, warning = null)
        }

        if (detected.format == LivePhotoFormat.PLAIN_VIDEO) {
            return@withContext parseVideoFile(
                id = stableId(uriString),
                sourceUri = uriString,
                stillUri = null,
                videoUri = uriString,
                videoFile = localFile,
                displayName = meta.displayName,
                format = LivePhotoFormat.PLAIN_VIDEO,
                keyFrameTimestampUs = -1L,
                captureTimeMs = meta.lastModifiedMs,
                lat = null,
                lon = null,
            )
        }

        val extractedMp4 = File(cacheRoot, "${stableId(uriString)}_motion.mp4")
        val extracted = LivePhotoBinaryParser.extractEmbeddedVideo(localFile, detected, extractedMp4)
        val exif = readExif(localFile)
        if (!extracted) {
            return@withContext buildStillFallback(
                uriString = uriString,
                stillFile = localFile,
                meta = meta,
                warning = "Video track is corrupt; using still frame with Ken Burns.",
            )
        }

        val parsed = parseVideoFile(
            id = stableId(uriString),
            sourceUri = uriString,
            stillUri = uriString,
            videoUri = Uri.fromFile(extractedMp4).toString(),
            videoFile = extractedMp4,
            displayName = meta.displayName,
            format = detected.format,
            keyFrameTimestampUs = detected.keyFrameTimestampUs,
            captureTimeMs = exif.dateTakenMs.takeIf { it > 0L } ?: meta.lastModifiedMs,
            lat = exif.lat,
            lon = exif.lon,
        )
        if (parsed is ParseLivePhotoResult.Failed) {
            return@withContext buildStillFallback(
                uriString = uriString,
                stillFile = localFile,
                meta = meta,
                warning = "Video track is corrupt; using still frame with Ken Burns.",
            )
        }
        parsed
    }

    private fun parsePaired(
        stillUri: String,
        videoUri: String,
        format: LivePhotoFormat,
    ): ParseLivePhotoResult {
        val stillMeta = queryUriMeta(stillUri)
        val videoMeta = queryUriMeta(videoUri)
        val stillFile = copyUriToCache(stillUri, stillMeta.displayName)
        val videoFile = copyUriToCache(videoUri, videoMeta.displayName)
        val exif = stillFile?.let(::readExif) ?: ExifMeta()

        if (videoFile == null || !LivePhotoBinaryParser.validateMp4Header(videoFile)) {
            if (stillFile != null) {
                return buildStillFallback(
                    uriString = stillUri,
                    stillFile = stillFile,
                    meta = stillMeta,
                    warning = "Paired video track is unreadable; using still frame with Ken Burns.",
                )
            }
            return ParseLivePhotoResult.Failed(stillUri, "Paired video could not be read")
        }

        val parsed = parseVideoFile(
            id = stableId("$stillUri|$videoUri"),
            sourceUri = stillUri,
            stillUri = stillUri,
            videoUri = videoUri,
            videoFile = videoFile,
            displayName = stillMeta.displayName,
            format = format,
            keyFrameTimestampUs = -1L, // midpoint assigned in parseVideoFile when unknown
            captureTimeMs = exif.dateTakenMs.takeIf { it > 0L } ?: stillMeta.lastModifiedMs,
            lat = exif.lat,
            lon = exif.lon,
        )
        if (parsed is ParseLivePhotoResult.Failed && stillFile != null) {
            return buildStillFallback(
                uriString = stillUri,
                stillFile = stillFile,
                meta = stillMeta,
                warning = "Paired video track is corrupt; using still frame with Ken Burns.",
            )
        }
        return parsed
    }

    private fun parseVideoFile(
        id: String,
        sourceUri: String,
        stillUri: String?,
        videoUri: String,
        videoFile: File,
        displayName: String,
        format: LivePhotoFormat,
        keyFrameTimestampUs: Long,
        captureTimeMs: Long,
        lat: Double?,
        lon: Double?,
    ): ParseLivePhotoResult {
        val retriever = MediaMetadataRetriever()
        val extractor = MediaExtractor()
        try {
            retriever.setDataSource(videoFile.absolutePath)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val hasAudioMeta = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"

            extractor.setDataSource(videoFile.absolutePath)
            var videoTrack = -1
            var audioTrack = -1
            var colorSpace = ColorSpaceKind.SDR_BT709
            var nominalFps = 30f
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") && videoTrack < 0) {
                    videoTrack = i
                    if (fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        runCatching { nominalFps = fmt.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }
                            .onFailure {
                                runCatching { nominalFps = fmt.getFloat(MediaFormat.KEY_FRAME_RATE) }
                            }
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) {
                        colorSpace = when (fmt.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) {
                            MediaFormat.COLOR_TRANSFER_HLG -> ColorSpaceKind.HDR_HLG
                            MediaFormat.COLOR_TRANSFER_ST2084 -> ColorSpaceKind.HDR_PQ
                            else -> ColorSpaceKind.SDR_BT709
                        }
                    }
                } else if (mime.startsWith("audio/") && audioTrack < 0) {
                    audioTrack = i
                }
            }
            if (videoTrack < 0 || w <= 0 || h <= 0 || durMs <= 0L) {
                return ParseLivePhotoResult.Failed(sourceUri, "Video track has no playable frames")
            }

            // Detect VFR by sampling presentation timestamp deltas on the first 24 samples
            extractor.selectTrack(videoTrack)
            val deltas = ArrayList<Long>(24)
            var prevTs = -1L
            var sampled = 0
            while (sampled < 24) {
                val ts = extractor.sampleTime
                if (ts < 0L) break
                if (prevTs >= 0L && ts > prevTs) deltas += (ts - prevTs)
                prevTs = ts
                sampled++
                if (!extractor.advance()) break
            }
            val isVfr = if (deltas.size >= 4) {
                val minD = deltas.min()
                val maxD = deltas.max()
                maxD > minD * 1.35
            } else false
            if (deltas.isNotEmpty()) {
                val avgUs = deltas.average()
                if (avgUs > 5000.0) {
                    nominalFps = (1_000_000.0 / avgUs).toFloat().coerceIn(10f, 120f)
                }
            }

            val rawDurUs = durMs * 1000L
            val resolvedKeyFrameUs = when {
                format == LivePhotoFormat.PLAIN_VIDEO -> -1L
                keyFrameTimestampUs in 0L..rawDurUs -> keyFrameTimestampUs
                else -> rawDurUs / 2L
            }

            return ParseLivePhotoResult.Success(
                LivePhotoSource(
                    id = id,
                    sourceUri = sourceUri,
                    displayName = displayName,
                    format = format,
                    stillUri = stillUri,
                    videoFilePath = videoFile.absolutePath,
                    videoUri = videoUri,
                    keyFrameTimestampUs = resolvedKeyFrameUs,
                    rawDurationUs = rawDurUs,
                    width = w,
                    height = h,
                    rotationDegrees = ((rot % 360) + 360) % 360,
                    sourceFps = nominalFps,
                    isVariableFrameRate = isVfr,
                    hasAudio = hasAudioMeta || audioTrack >= 0,
                    colorSpace = colorSpace,
                    captureTimeMs = captureTimeMs,
                    latitude = lat,
                    longitude = lon,
                ),
            )
        } catch (t: Throwable) {
            return ParseLivePhotoResult.Failed(sourceUri, t.message ?: "Failed to parse video")
        } finally {
            runCatching { extractor.release() }
            runCatching { retriever.release() }
        }
    }

    private fun buildStillFallback(
        uriString: String,
        stillFile: File,
        meta: UriMeta,
        warning: String?,
    ): ParseLivePhotoResult {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(stillFile.absolutePath, opts)
        val w = opts.outWidth.coerceAtLeast(1080)
        val h = opts.outHeight.coerceAtLeast(1080)
        val exif = readExif(stillFile)
        return ParseLivePhotoResult.Success(
            LivePhotoSource(
                id = stableId(uriString),
                sourceUri = uriString,
                displayName = meta.displayName,
                format = LivePhotoFormat.STILL_FALLBACK,
                stillUri = uriString,
                videoFilePath = null,
                videoUri = null,
                keyFrameTimestampUs = 0L,
                rawDurationUs = 3_000_000L, // 3 s default still clip duration
                width = w,
                height = h,
                rotationDegrees = exif.rotationDegrees,
                sourceFps = 30f,
                hasAudio = false,
                colorSpace = ColorSpaceKind.SDR_BT709,
                captureTimeMs = exif.dateTakenMs.takeIf { it > 0L } ?: meta.lastModifiedMs,
                latitude = exif.lat,
                longitude = exif.lon,
                stillOnlyFallback = true,
                warning = warning,
            ),
        )
    }

    private data class UriMeta(
        val displayName: String,
        val mimeType: String,
        val lastModifiedMs: Long,
    )

    private fun queryUriMeta(uriString: String): UriMeta {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            val mime = guessMime(f.name)
            return UriMeta(f.name.ifBlank { "clip" }, mime, f.lastModified())
        }
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "clip"
        var modified = System.currentTimeMillis()
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.takeIf { it.isNotBlank() }?.let { name = it }
                }
            }
        }
        val mime = context.contentResolver.getType(uri) ?: guessMime(name)
        return UriMeta(name, mime, modified)
    }

    private fun copyUriToCache(uriString: String, displayName: String): File? {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file") {
            val f = File(uri.path.orEmpty())
            if (f.isFile) return f
        }
        val ext = displayName.substringAfterLast('.', "bin").take(8)
        val out = File(cacheRoot, "${stableId(uriString)}.$ext")
        if (out.isFile && out.length() > 16L) return out
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { output -> input.copyTo(output, 64 * 1024) }
            }
            out.takeIf { it.isFile && it.length() > 0L }
        }.getOrNull()
    }

    private data class ExifMeta(
        val rotationDegrees: Int = 0,
        val dateTakenMs: Long = 0L,
        val lat: Double? = null,
        val lon: Double? = null,
    )

    private fun readExif(file: File): ExifMeta = runCatching {
        val exif = ExifInterface(file.absolutePath)
        val rot = when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
        val latLon = exif.latLong
        val dt = exif.dateTimeOriginal ?: exif.dateTime ?: 0L
        ExifMeta(rot, dt, latLon?.getOrNull(0), latLon?.getOrNull(1))
    }.getOrDefault(ExifMeta())

    private fun guessMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "heic", "heif" -> "image/heic"
        "png" -> "image/png"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        else -> "application/octet-stream"
    }

    private fun stableId(input: String): String {
        val md = MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
        return md.take(8).joinToString("") { "%02x".format(it) }
    }
}
