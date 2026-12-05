package com.littlekenzy.lumencam.data.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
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
        val maxGpu = gpu.queryMaxSize()
        val bitmap = decodeUpright(input, minOf(options.maxLongEdge, maxGpu), options)
        val processed = if (look.isIdentity) bitmap else gpu.render(bitmap, look, heavyShaders())
        if (processed !== bitmap) bitmap.recycle()
        withContext(Dispatchers.IO) {
            output.outputStream().use { processed.compress(Bitmap.CompressFormat.JPEG, options.jpegQuality.coerceIn(1, 100), it) }
            processed.recycle()
            copyExif(input, output, options.location)
        }
    }

    override suspend fun renderPreview(input: File, look: LookState, options: ProcessOptions, maxEdge: Int): Bitmap {
        val bitmap = decodeUpright(input, maxEdge, options)
        if (look.isIdentity) return bitmap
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

    /**
     * Decodes with inSampleSize (cheap downscale inside libjpeg) to roughly [maxEdge],
     * then applies EXIF orientation + editor rotation + mirror + crop in a single
     * Bitmap.createBitmap call.
     */
    private suspend fun decodeUpright(file: File, maxEdge: Int, options: ProcessOptions): Bitmap = withContext(Dispatchers.Default) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        require(bounds.outWidth > 0) { "Unreadable image" }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("Decode failed")

        val exifRotation = runCatching { ExifInterface(file.absolutePath).rotationDegrees }.getOrDefault(0)
        val exifFlip = runCatching { ExifInterface(file.absolutePath).isFlipped }.getOrDefault(false)
        val totalRotation = (exifRotation + options.extraRotation) % 360
        val longEdge = maxOf(decoded.width, decoded.height).toFloat()
        val scale = if (longEdge > maxEdge) maxEdge / longEdge else 1f

        val m = Matrix()
        if (exifFlip) m.postScale(-1f, 1f)
        m.postRotate(totalRotation.toFloat())
        if (options.mirror) m.postScale(-1f, 1f)
        if (scale != 1f) m.postScale(scale, scale)

        var upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
        if (upright !== decoded) decoded.recycle()

        options.crop?.let { c ->
            val l = (c[0].coerceIn(0f, 1f) * upright.width).toInt()
            val t = (c[1].coerceIn(0f, 1f) * upright.height).toInt()
            val r = (c[2].coerceIn(0f, 1f) * upright.width).toInt()
            val b = (c[3].coerceIn(0f, 1f) * upright.height).toInt()
            if (r - l > 8 && b - t > 8 && (r - l < upright.width || b - t < upright.height)) {
                val cropped = Bitmap.createBitmap(upright, l, t, r - l, b - t)
                if (cropped !== upright) upright.recycle()
                upright = cropped
            }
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
