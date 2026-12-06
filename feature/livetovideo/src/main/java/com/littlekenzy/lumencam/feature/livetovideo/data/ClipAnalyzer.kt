package com.littlekenzy.lumencam.feature.livetovideo.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.media.FaceDetector
import android.media.MediaMetadataRetriever
import android.net.Uri
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipAnalysis
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Analyses each Live Photo clip once and caches the result on disk:
 *  - motion score per 100 ms (frame-to-frame luminance MAD)
 *  - sharpness (Laplacian energy)
 *  - exposure quality
 *  - face center (Android FaceDetector on RGB_565 key frame) for face-aware auto-centering
 *  - average RGB & contrast for cross-clip Colour Match
 */
@Singleton
class ClipAnalyzer @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val cacheDir: File
        get() = File(context.cacheDir, "ltv_analysis").apply { mkdirs() }

    suspend fun analyze(source: LivePhotoSource): ClipAnalysis = withContext(Dispatchers.Default) {
        readCached(source.id)?.let { return@withContext it }

        val result = runCatching {
            if (source.videoFilePath != null && !source.stillOnlyFallback) {
                analyzeVideo(source)
            } else {
                analyzeStill(source)
            }
        }.getOrElse {
            ClipAnalysis(
                sourceId = source.id,
                motionScorePer100Ms = listOf(0.25f),
                averageMotion = 0.25f,
                sharpness = 0.6f,
                exposureQuality = 0.7f,
                hasAudio = source.hasAudio,
            )
        }
        writeCached(result)
        result
    }

    fun clearCache() {
        cacheDir.listFiles()?.forEach { it.delete() }
    }

    fun cacheSizeBytes(): Long = cacheDir.listFiles()?.sumOf { it.length() } ?: 0L

    private fun analyzeVideo(source: LivePhotoSource): ClipAnalysis {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(source.videoFilePath)
            val durUs = source.rawDurationUs.coerceAtLeast(100_000L)
            val totalBuckets = (durUs / 100_000L).toInt().coerceIn(1, 30)
            val sampleStepUs = (durUs / totalBuckets.coerceAtLeast(1)).coerceAtLeast(100_000L)
            val motionBuckets = ArrayList<Float>(totalBuckets)
            var prevLuma: FloatArray? = null

            var keyBitmap: Bitmap? = null
            val keyUs = if (source.keyFrameTimestampUs >= 0L) source.keyFrameTimestampUs else durUs / 2L

            // Sample up to 12 evenly spaced timestamps to stay super fast (<150 ms/clip) and interpolate 100ms bins
            val probeCount = minOf(totalBuckets, 12).coerceAtLeast(2)
            val probeScores = FloatArray(probeCount)
            for (i in 0 until probeCount) {
                val tsUs = (durUs * i) / probeCount.coerceAtLeast(1)
                val raw = retriever.getFrameAtTime(tsUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: continue
                val small = Bitmap.createScaledBitmap(raw, 64, 64, true)
                val luma = extractLuma64(small)
                if (prevLuma != null) {
                    var mad = 0f
                    for (k in luma.indices) mad += abs(luma[k] - prevLuma[k])
                    probeScores[i] = ((mad / luma.size) * 4.5f).coerceIn(0f, 1f)
                }
                prevLuma = luma
                if (keyBitmap == null && abs(tsUs - keyUs) <= sampleStepUs * 2) {
                    keyBitmap = raw.copy(Bitmap.Config.RGB_565, false)
                }
                small.recycle()
                raw.recycle()
            }

            if (keyBitmap == null) {
                retriever.getFrameAtTime(keyUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let {
                    keyBitmap = it.copy(Bitmap.Config.RGB_565, false)
                    it.recycle()
                }
            }

            for (b in 0 until totalBuckets) {
                val p = (b * (probeCount - 1)) / (totalBuckets - 1).coerceAtLeast(1)
                motionBuckets += probeScores[p.coerceIn(0, probeCount - 1)]
            }

            val metrics = keyBitmap?.let { computeImageMetrics(it) } ?: ImageMetrics()
            keyBitmap?.recycle()

            val avgMotion = if (motionBuckets.isEmpty()) 0.25f else motionBuckets.average().toFloat()
            return ClipAnalysis(
                sourceId = source.id,
                motionScorePer100Ms = motionBuckets,
                averageMotion = avgMotion,
                sharpness = metrics.sharpness,
                exposureQuality = metrics.exposureQuality,
                faceCenterX = metrics.faceX,
                faceCenterY = metrics.faceY,
                hasAudio = source.hasAudio,
                meanR = metrics.meanR,
                meanG = metrics.meanG,
                meanB = metrics.meanB,
                lumaStd = metrics.lumaStd,
            )
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun analyzeStill(source: LivePhotoSource): ClipAnalysis {
        val bmp = decodeStillSampled(source.stillUri ?: source.sourceUri)
        val metrics = bmp?.let { computeImageMetrics(it) } ?: ImageMetrics()
        bmp?.recycle()
        return ClipAnalysis(
            sourceId = source.id,
            motionScorePer100Ms = List(10) { 0.08f },
            averageMotion = 0.08f,
            sharpness = metrics.sharpness,
            exposureQuality = metrics.exposureQuality,
            faceCenterX = metrics.faceX,
            faceCenterY = metrics.faceY,
            hasAudio = false,
            meanR = metrics.meanR,
            meanG = metrics.meanG,
            meanB = metrics.meanB,
            lumaStd = metrics.lumaStd,
        )
    }

    private fun decodeStillSampled(uriString: String): Bitmap? = runCatching {
        val uri = Uri.parse(uriString)
        val opts = BitmapFactory.Options().apply {
            inSampleSize = 4
            inPreferredConfig = Bitmap.Config.RGB_565
        }
        if (uri.scheme == "file") {
            BitmapFactory.decodeFile(uri.path, opts)
        } else {
            context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        }
    }.getOrNull()

    private data class ImageMetrics(
        val sharpness: Float = 0.6f,
        val exposureQuality: Float = 0.7f,
        val faceX: Float? = null,
        val faceY: Float? = null,
        val meanR: Float = 0.5f,
        val meanG: Float = 0.5f,
        val meanB: Float = 0.5f,
        val lumaStd: Float = 0.2f,
    )

    private fun computeImageMetrics(bmp: Bitmap): ImageMetrics {
        // Ensure even width for Android FaceDetector
        val fw = (minOf(bmp.width, 320) and 0xFFFE).coerceAtLeast(64)
        val fh = (fw * bmp.height / bmp.width.coerceAtLeast(1)).coerceIn(64, 320)
        val scaled = Bitmap.createScaledBitmap(bmp, fw, fh, true)
        val rgb565 = if (scaled.config == Bitmap.Config.RGB_565) scaled else scaled.copy(Bitmap.Config.RGB_565, false)

        var faceX: Float? = null
        var faceY: Float? = null
        runCatching {
            val faces = arrayOfNulls<FaceDetector.Face>(3)
            val found = FaceDetector(rgb565.width, rgb565.height, 3).findFaces(rgb565, faces)
            if (found > 0) {
                val best = faces.filterNotNull().maxByOrNull { it.confidence() }
                if (best != null && best.confidence() >= 0.35f) {
                    val mid = android.graphics.PointF()
                    best.getMidPoint(mid)
                    faceX = (mid.x / rgb565.width.toFloat()).coerceIn(0.1f, 0.9f)
                    faceY = (mid.y / rgb565.height.toFloat()).coerceIn(0.1f, 0.9f)
                }
            }
        }

        val small = Bitmap.createScaledBitmap(rgb565, 64, 64, true)
        val px = IntArray(64 * 64)
        small.getPixels(px, 0, 64, 0, 0, 64, 64)
        val luma = FloatArray(px.size)
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
        var sumL = 0.0; var clipped = 0
        for (i in px.indices) {
            val c = px[i]
            val r = Color.red(c) / 255f
            val g = Color.green(c) / 255f
            val b = Color.blue(c) / 255f
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            luma[i] = y
            sumR += r; sumG += g; sumB += b; sumL += y
            if (y < 0.04f || y > 0.96f) clipped++
        }
        val n = px.size.toDouble()
        val meanL = (sumL / n).toFloat()
        var varL = 0.0
        var lapSum = 0.0
        for (y in 1 until 63) {
            for (x in 1 until 63) {
                val idx = y * 64 + x
                val dl = luma[idx] - meanL
                varL += dl * dl
                val lap = 4f * luma[idx] - luma[idx - 1] - luma[idx + 1] - luma[idx - 64] - luma[idx + 64]
                lapSum += lap * lap
            }
        }
        val lumaStd = sqrt(varL / (62 * 62)).toFloat().coerceIn(0.02f, 0.5f)
        val sharpness = (sqrt(lapSum / (62 * 62)).toFloat() * 5.0f).coerceIn(0.05f, 1f)
        val clipPenalty = (clipped / n.toFloat())
        val midBias = 1f - abs(meanL - 0.5f) * 1.4f
        val exposureQuality = (midBias * (1f - clipPenalty * 0.7f)).coerceIn(0.1f, 1f)

        small.recycle()
        if (rgb565 !== scaled) rgb565.recycle()
        if (scaled !== bmp) scaled.recycle()

        return ImageMetrics(
            sharpness = sharpness,
            exposureQuality = exposureQuality,
            faceX = faceX,
            faceY = faceY,
            meanR = (sumR / n).toFloat().coerceIn(0.05f, 0.95f),
            meanG = (sumG / n).toFloat().coerceIn(0.05f, 0.95f),
            meanB = (sumB / n).toFloat().coerceIn(0.05f, 0.95f),
            lumaStd = lumaStd,
        )
    }

    private fun extractLuma64(small: Bitmap): FloatArray {
        val px = IntArray(64 * 64)
        small.getPixels(px, 0, 64, 0, 0, 64, 64)
        return FloatArray(px.size) { i ->
            val c = px[i]
            (0.2126f * Color.red(c) + 0.7152f * Color.green(c) + 0.0722f * Color.blue(c)) / 255f
        }
    }

    private fun readCached(sourceId: String): ClipAnalysis? = runCatching {
        val f = File(cacheDir, "$sourceId.json")
        if (!f.isFile) return null
        val o = JSONObject(f.readText())
        val arr = o.getJSONArray("motion")
        val motion = List(arr.length()) { arr.getDouble(it).toFloat() }
        ClipAnalysis(
            sourceId = sourceId,
            motionScorePer100Ms = motion,
            averageMotion = o.getDouble("avgMotion").toFloat(),
            sharpness = o.getDouble("sharpness").toFloat(),
            exposureQuality = o.getDouble("exposure").toFloat(),
            faceCenterX = if (o.isNull("faceX")) null else o.getDouble("faceX").toFloat(),
            faceCenterY = if (o.isNull("faceY")) null else o.getDouble("faceY").toFloat(),
            hasAudio = o.optBoolean("hasAudio", false),
            integratedLufs = o.optDouble("lufs", -20.0).toFloat(),
            meanR = o.optDouble("meanR", 0.5).toFloat(),
            meanG = o.optDouble("meanG", 0.5).toFloat(),
            meanB = o.optDouble("meanB", 0.5).toFloat(),
            lumaStd = o.optDouble("lumaStd", 0.2).toFloat(),
        )
    }.getOrNull()

    private fun writeCached(a: ClipAnalysis) {
        runCatching {
            val o = JSONObject().apply {
                put("motion", JSONArray(a.motionScorePer100Ms.map { it.toDouble() }))
                put("avgMotion", a.averageMotion.toDouble())
                put("sharpness", a.sharpness.toDouble())
                put("exposure", a.exposureQuality.toDouble())
                put("faceX", a.faceCenterX?.toDouble() ?: JSONObject.NULL)
                put("faceY", a.faceCenterY?.toDouble() ?: JSONObject.NULL)
                put("hasAudio", a.hasAudio)
                put("lufs", a.integratedLufs.toDouble())
                put("meanR", a.meanR.toDouble())
                put("meanG", a.meanG.toDouble())
                put("meanB", a.meanB.toDouble())
                put("lumaStd", a.lumaStd.toDouble())
            }
            File(cacheDir, "${a.sourceId}.json").writeText(o.toString())
        }
    }
}
