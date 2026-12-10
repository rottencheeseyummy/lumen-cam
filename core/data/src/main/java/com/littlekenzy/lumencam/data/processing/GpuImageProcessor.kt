package com.littlekenzy.lumencam.data.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.GeoLocation
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.ProcessOptions
import com.littlekenzy.lumencam.rendering.processing.OffscreenImageProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * [ImageProcessor] backed by the offscreen GLES processor.
 *
 * CPU side is limited to what Skia/libjpeg do natively (decode, one affine transform for
 * EXIF rotation / crop / mirror, JPEG encode). Every colour operation runs on the GPU.
 */
class GpuImageProcessor(
    private val context: Context,
    private val gpu: OffscreenImageProcessor,
    private val heavyShaders: () -> Boolean,
) : ImageProcessor {

    override suspend fun process(input: File, output: File, look: LookState, options: ProcessOptions) {
        val hasCustom3DLut = com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry.current
            ?.let { it.isValid && it.intensity > 0.001f } == true
        val needsGpu = !look.isIdentity || hasCustom3DLut
        val maxEdge = if (needsGpu) minOf(options.maxLongEdge, gpu.queryMaxSize()) else options.maxLongEdge
        val bitmap = decodeUpright(input, maxEdge, options)
        val processed = if (!needsGpu) bitmap else gpu.render(bitmap, look, heavyShaders())
        if (processed !== bitmap) bitmap.recycle()
        withContext(Dispatchers.IO) {
            output.outputStream().use { processed.compress(Bitmap.CompressFormat.JPEG, options.jpegQuality.coerceIn(1, 100), it) }
            processed.recycle()
            copyExif(input, output, options.location)
        }
    }

    override suspend fun renderPreview(input: File, look: LookState, options: ProcessOptions, maxEdge: Int): Bitmap {
        val bitmap = decodeUpright(input, maxEdge, options)
        val hasCustom3DLut = com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry.current
            ?.let { it.isValid && it.intensity > 0.001f } == true
        if (look.isIdentity && !hasCustom3DLut) return bitmap
        val out = gpu.render(bitmap, look, heavyShaders())
        bitmap.recycle()
        return out
    }

    override suspend fun stampExif(file: File, location: GeoLocation?) = withContext(Dispatchers.IO) {
        runCatching {
            val exif = ExifInterface(file.absolutePath)
            writeCommonTags(exif, location)
            exif.saveAttributes()
        }.onFailure { Log.w("GpuImageProcessor", "EXIF stamp failed", it) }
        Unit
    }

    override fun needsAspectCrop(input: File, aspect: AspectRatioMode): Boolean {
        if (aspect == AspectRatioMode.FULL) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(input.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return aspect == AspectRatioMode.RATIO_1_1
        val rot = runCatching { ExifInterface(input.absolutePath).rotationDegrees }.getOrDefault(0)
        val uprightW = if (rot == 90 || rot == 270) bounds.outHeight else bounds.outWidth
        val uprightH = if (rot == 90 || rot == 270) bounds.outWidth else bounds.outHeight
        return computeAspectCropRect(uprightW, uprightH, aspect) != null
    }

    /**
     * Decodes with inSampleSize (cheap downscale inside libjpeg) to roughly [maxEdge],
     * then applies EXIF orientation + editor rotation + mirror + crop in a single
     * Bitmap.createBitmap call.
     */
    private suspend fun decodeUpright(file: File, maxEdge: Int, options: ProcessOptions): Bitmap = withContext(Dispatchers.Default) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unreadable image" }

        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        val ez = options.digitalZoomCrop.coerceAtLeast(1f)
        var actualRegionFraction = 1f

        // For hybrid zoom beyond hardware limits (e.g. 10x..100x), decode a proportional center
        // window via BitmapRegionDecoder at 1:1 sensor pixels so even 108 MP sensors use < 8 MB
        // RAM and lose zero native detail before cropping & upscaling.
        val regionDecoded: Bitmap? = if (ez >= 1.6f && options.crop == null) {
            val targetFrac = (1.35f / ez).coerceIn(0.01f, 1f)
            val regW = (rawW * targetFrac).roundToInt().coerceIn(minOf(48, rawW), rawW)
            val frac = regW.toFloat() / rawW.toFloat()
            val regH = (rawH * frac).roundToInt().coerceIn(minOf(48, rawH), rawH)
            val left = ((rawW - regW) / 2).coerceAtLeast(0)
            val top = ((rawH - regH) / 2).coerceAtLeast(0)
            val rect = Rect(left, top, (left + regW).coerceAtMost(rawW), (top + regH).coerceAtMost(rawH))
            runCatching {
                @Suppress("DEPRECATION")
                val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(file.absolutePath)
                } else {
                    BitmapRegionDecoder.newInstance(file.absolutePath, false)
                }
                try {
                    val bmp = decoder.decodeRegion(
                        rect,
                        BitmapFactory.Options().apply {
                            inSampleSize = 1
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        },
                    )
                    if (bmp != null) actualRegionFraction = frac
                    bmp
                } finally {
                    decoder.recycle()
                }
            }.getOrNull()
        } else null

        val decoded = regionDecoded ?: run {
            var sample = 1
            if (ez > 1.001f) {
                // Keep decoded full image within safe memory while preserving sensor detail for the zoom crop.
                while ((rawW.toLong() / sample) * (rawH.toLong() / sample) > 20_000_000L) sample *= 2
            } else {
                while (maxOf(rawW, rawH) / (sample * 2) >= maxEdge) sample *= 2
            }
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }) ?: error("Decode failed")
        }

        val exifRotation = runCatching { ExifInterface(file.absolutePath).rotationDegrees }.getOrDefault(0)
        val exifFlip = runCatching { ExifInterface(file.absolutePath).isFlipped }.getOrDefault(false)
        val totalRotation = (exifRotation + options.extraRotation) % 360
        val longEdge = maxOf(decoded.width, decoded.height).toFloat()
        val scale = if (ez <= 1.001f && longEdge > maxEdge) maxEdge / longEdge else 1f

        val m = Matrix()
        if (exifFlip) m.postScale(-1f, 1f)
        m.postRotate(totalRotation.toFloat())
        if (options.mirror) m.postScale(-1f, 1f)
        if (scale != 1f) m.postScale(scale, scale)

        var upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        if (upright !== decoded) decoded.recycle()

        val explicitCrop = options.crop
        if (explicitCrop != null) {
            val l = (explicitCrop[0].coerceIn(0f, 1f) * upright.width).toInt()
            val t = (explicitCrop[1].coerceIn(0f, 1f) * upright.height).toInt()
            val r = (explicitCrop[2].coerceIn(0f, 1f) * upright.width).toInt()
            val b = (explicitCrop[3].coerceIn(0f, 1f) * upright.height).toInt()
            if (r - l > 8 && b - t > 8 && (r - l < upright.width || b - t < upright.height)) {
                val cropped = Bitmap.createBitmap(upright, l, t, r - l, b - t)
                if (cropped !== upright) upright.recycle()
                upright = cropped
            }
        } else {
            options.aspectRatio?.let { aspect ->
                computeAspectCropRect(upright.width, upright.height, aspect)?.let { (l, t, w, h) ->
                    val cropped = Bitmap.createBitmap(upright, l, t, w, h)
                    if (cropped !== upright) upright.recycle()
                    upright = cropped
                }
            }
        }

        // Apply remaining hybrid digital zoom center-crop (exact match to GL viewfinder UV scale).
        val remainingEz = (ez * actualRegionFraction).coerceAtLeast(1f)
        if (remainingEz > 1.005f) {
            val cropW = (upright.width / remainingEz).roundToInt().coerceIn(minOf(16, upright.width), upright.width)
            val cropH = (upright.height / remainingEz).roundToInt().coerceIn(minOf(16, upright.height), upright.height)
            if (cropW < upright.width || cropH < upright.height) {
                val l = ((upright.width - cropW) / 2).coerceAtLeast(0)
                val t = ((upright.height - cropH) / 2).coerceAtLeast(0)
                val cropped = Bitmap.createBitmap(upright, l, t, cropW, cropH)
                if (cropped !== upright) upright.recycle()
                upright = cropped
            }
        }

        // Upscale tight hybrid zoom crops (or cap oversized crops) cleanly into [minOutputLongEdge..maxEdge].
        val curLong = maxOf(upright.width, upright.height)
        val minOut = options.minOutputLongEdge.coerceIn(0, minOf(maxEdge, 2560))
        val targetLong = when {
            curLong > maxEdge -> maxEdge
            minOut > 0 && curLong < minOut -> minOut
            else -> curLong
        }
        if (targetLong != curLong && curLong > 0) {
            val f = targetLong.toFloat() / curLong.toFloat()
            val outW = (upright.width * f).roundToInt().coerceAtLeast(16)
            val outH = (upright.height * f).roundToInt().coerceAtLeast(16)
            val scaled = Bitmap.createScaledBitmap(upright, outW, outH, true)
            if (scaled !== upright) upright.recycle()
            upright = scaled
        }
        upright
    }

    private fun copyExif(source: File, dest: File, location: GeoLocation?) {
        runCatching {
            val src = ExifInterface(source.absolutePath)
            val dst = ExifInterface(dest.absolutePath)
            COPY_TAGS.forEach { tag -> src.getAttribute(tag)?.let { dst.setAttribute(tag, it) } }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            writeCommonTags(dst, location)
            dst.saveAttributes()
        }.onFailure { Log.w("GpuImageProcessor", "EXIF copy failed", it) }
    }

    private fun writeCommonTags(exif: ExifInterface, location: GeoLocation?) {
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Lumen Cam")
        com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry.current?.takeIf { it.isValid && it.intensity > 0.001f }?.let { activeLut ->
            exif.setAttribute(
                ExifInterface.TAG_USER_COMMENT,
                "LumenCam LUT: ${activeLut.title} (${(activeLut.intensity * 100).toInt()}%, ${activeLut.size}^3, ${activeLut.contentHash.take(12)})",
            )
        }
        if (exif.getAttribute(ExifInterface.TAG_MAKE) == null) exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
        if (exif.getAttribute(ExifInterface.TAG_MODEL) == null) exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
        if (exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
            val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
            exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
            exif.setAttribute(ExifInterface.TAG_DATETIME, now)
        }
        if (location != null) {
            exif.setLatLong(location.latitude, location.longitude)
            location.altitude?.let { exif.setAltitude(it) }
        }
    }

    private companion object {
        val COPY_TAGS = listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        )
    }
}

/**
 * Computes a center-crop rectangle `[left, top, cropWidth, cropHeight]` for an upright image
 * of size [width] × [height] to match [aspect]. Returns `null` when [aspect] is `FULL` or
 * the image already matches within 2%.
 */
internal fun computeAspectCropRect(width: Int, height: Int, aspect: AspectRatioMode): IntArray? {
    if (width <= 8 || height <= 8 || aspect == AspectRatioMode.FULL) return null
    val targetRatio = when (aspect) {
        AspectRatioMode.RATIO_1_1 -> 1f
        AspectRatioMode.RATIO_16_9 -> if (width >= height) 16f / 9f else 9f / 16f
        AspectRatioMode.RATIO_4_3 -> if (width >= height) 4f / 3f else 3f / 4f
        AspectRatioMode.FULL -> return null
    }
    val currentRatio = width.toFloat() / height.toFloat()
    if (kotlin.math.abs(currentRatio - targetRatio) / targetRatio < 0.02f) return null
    val cropW: Int
    val cropH: Int
    if (currentRatio > targetRatio) {
        cropH = height
        cropW = (height * targetRatio).toInt().coerceIn(8, width)
    } else {
        cropW = width
        cropH = (width / targetRatio).toInt().coerceIn(8, height)
    }
    val left = ((width - cropW) / 2).coerceAtLeast(0)
    val top = ((height - cropH) / 2).coerceAtLeast(0)
    return intArrayOf(left, top, cropW, cropH)
}
