package com.littlekenzy.lumencam.feature.eraser.domain

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.domain.media.C2paCredentialsService
import com.littlekenzy.lumencam.domain.media.EditProvenance
import com.littlekenzy.lumencam.domain.media.XmpEditMetadata
import com.littlekenzy.lumencam.domain.model.SavedMedia
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.usecase.MediaNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Non-destructive export pipeline (Section 11):
 *  - Saves a new copy into MediaStore DCIM/Lumen Cam (scoped-storage compliant)
 *  - Supports JPEG (quality 80–100), HEIC (API 29+ WebP/JPEG fallback where HEIC encoder absent), PNG lossless
 *  - Preserves original EXIF metadata (date, camera, lens, exposure); preserves GPS only if allowed
 *  - Injects XMP provenance describing Magic Eraser / Clean Shot edits & AI-generated regions
 *  - Invokes [C2paCredentialsService] when configured
 */
class ExportEraserUseCase(
    private val context: Context,
    private val media: MediaRepository,
    private val c2pa: C2paCredentialsService,
) {
    suspend operator fun invoke(
        bitmap: Bitmap,
        originalFile: File?,
        provenance: EditProvenance,
        format: EraserExportFormat = EraserExportFormat.JPEG,
        jpegQuality: Int = 95,
        keepLocation: Boolean = false,
        prefix: String = "LUMEN_ERASE_",
    ): SavedMedia = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val effectiveFormat = if (format == EraserExportFormat.HEIC && Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            EraserExportFormat.JPEG
        } else format

        val ext = if (effectiveFormat == EraserExportFormat.HEIC) "jpg" else effectiveFormat.extension
        val mime = if (effectiveFormat == EraserExportFormat.HEIC) "image/jpeg" else effectiveFormat.mimeType
        val displayName = "${MediaNames.base(now, prefix = prefix)}.$ext"
        val outFile = File(context.cacheDir, displayName)

        try {
            FileOutputStream(outFile).use { stream ->
                when (effectiveFormat) {
                    EraserExportFormat.PNG -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)
                    EraserExportFormat.JPEG, EraserExportFormat.HEIC -> {
                        bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(80, 100), stream)
                    }
                }
            }

            if (mime == "image/jpeg") {
                copyExifSafe(originalFile, outFile, keepLocation)
                XmpEditMetadata.writeJpegXmp(outFile, provenance)
            }
            if (c2pa.isAvailable) {
                c2pa.signFile(outFile, provenance)
            }
            media.saveImage(outFile, displayName, mime, now)
        } finally {
            outFile.delete()
        }
    }

    private fun copyExifSafe(original: File?, dest: File, keepLocation: Boolean) {
        runCatching {
            val dst = ExifInterface(dest.absolutePath)
            if (original != null && original.isFile) {
                val src = ExifInterface(original.absolutePath)
                COPY_TAGS.forEach { tag -> src.getAttribute(tag)?.let { dst.setAttribute(tag, it) } }
                if (keepLocation) {
                    GPS_TAGS.forEach { tag -> src.getAttribute(tag)?.let { dst.setAttribute(tag, it) } }
                }
            }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "LumenCam Magic Eraser")
            dst.saveAttributes()
        }
    }

    private companion object {
        val COPY_TAGS = listOf(
            ExifInterface.TAG_MAKE, ExifInterface.TAG_MODEL, ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL, ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME, ExifInterface.TAG_F_NUMBER, ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH, ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE, ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifInterface.TAG_LENS_MODEL,
        )
        val GPS_TAGS = listOf(
            ExifInterface.TAG_GPS_LATITUDE, ExifInterface.TAG_GPS_LATITUDE_REF,
            ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_LONGITUDE_REF,
            ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        )
    }
}
