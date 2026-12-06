package com.littlekenzy.lumencam.feature.lutstudio.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutThumbnailAndScopes
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutWriters
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/** Plug-in hook for optional future cloud template sync (Section 7 — no backend built). */
interface TemplateCloudSyncProvider {
    val providerName: String
    suspend fun pushTemplates(bundleBytes: ByteArray): Result<Unit>
    suspend fun pullTemplates(): Result<ByteArray?>
}

object NoOpTemplateCloudSyncProvider : TemplateCloudSyncProvider {
    override val providerName: String = "Local Only"
    override suspend fun pushTemplates(bundleBytes: ByteArray): Result<Unit> = Result.success(Unit)
    override suspend fun pullTemplates(): Result<ByteArray?> = Result.success(null)
}

data class LutStorageStats(
    val lutsBytes: Long,
    val thumbnailsBytes: Long,
    val communityCacheBytes: Long,
    val exportsBytes: Long,
) {
    val totalBytes: Long get() = lutsBytes + thumbnailsBytes + communityCacheBytes + exportsBytes
}

/**
 * Manages app-private LUT storage (`files/luts/<id>/`), community cache (`cache/lutstudio/`),
 * watch folder (`Pictures/LumenCam/LUTs/`), and exports (`Pictures/LumenCam/LUTs/Exports/` or SAF).
 */
class LutStorageManager(private val context: Context) {

    val lutsRootDir: File get() = File(context.filesDir, "luts").apply { mkdirs() }
    val cacheDir: File get() = File(context.cacheDir, "lutstudio").apply { mkdirs() }
    val exportsFallbackDir: File
        get() = File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir, "LumenCam/LUTs/Exports")
            .apply { mkdirs() }

    /** Saves a parsed [LutData] into `files/luts/<id>/lut.cube` and renders its 256 px thumbnail. */
    fun persistLut(
        id: String,
        lut: LutData,
        sceneReference: Bitmap? = null,
    ): Pair<File, File?> {
        val dir = File(lutsRootDir, id).apply { mkdirs() }
        val cubeFile = File(dir, "lut.cube")
        FileOutputStream(cubeFile).use { fos ->
            if (lut.type == com.littlekenzy.lumencam.feature.lutstudio.domain.LutType.LUT_1D) {
                LutWriters.writeCube1D(lut, fos, size = lut.size)
            } else {
                LutWriters.writeCube3D(lut, fos, targetSize = lut.size.coerceIn(17, 65))
            }
        }
        val thumbFile = runCatching {
            val base = sceneReference ?: LutThumbnailAndScopes.createReferenceSceneBitmap(256, 160)
            val graded = LutThumbnailAndScopes.renderThumbnailCpu(base, lut, intensity = 1f)
            val tf = File(dir, "thumb.jpg")
            FileOutputStream(tf).use { graded.compress(Bitmap.CompressFormat.JPEG, 86, it) }
            graded.recycle()
            if (sceneReference == null) base.recycle()
            tf
        }.getOrNull()
        return cubeFile to thumbFile
    }

    fun deleteLutFiles(id: String) {
        File(lutsRootDir, id).deleteRecursively()
    }

    /** Writes an exported LUT into a user-selected SAF [Uri]. */
    fun writeExportToUri(
        uri: Uri,
        lut: LutData,
        format: LutFormat,
        cubeSize: Int,
        haldLevel: Int,
        lookJson: String?,
        thumbBytes: ByteArray?,
    ): Result<Unit> = runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            writeToStream(out, lut, format, cubeSize, haldLevel, lookJson, thumbBytes)
        } ?: error("Could not open destination URI for writing.")
    }

    /** Writes an exported LUT into `Pictures/LumenCam/LUTs/Exports/` (MediaStore on API 29+). */
    fun writeExportToPublicFolder(
        fileName: String,
        mimeType: String,
        lut: LutData,
        format: LutFormat,
        cubeSize: Int,
        haldLevel: Int,
        lookJson: String?,
        thumbBytes: ByteArray?,
    ): Result<String> = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val collection = if (mimeType.startsWith("image/")) {
                MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            } else {
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            }
            val relPath = "${Environment.DIRECTORY_PICTURES}/LumenCam/LUTs/Exports"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(collection, values)
            if (uri != null) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    writeToStream(out, lut, format, cubeSize, haldLevel, lookJson, thumbBytes)
                }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                context.contentResolver.update(uri, done, null, null)
                return@runCatching uri.toString()
            }
        }
        val outFile = File(exportsFallbackDir, fileName)
        FileOutputStream(outFile).use { out ->
            writeToStream(out, lut, format, cubeSize, haldLevel, lookJson, thumbBytes)
        }
        outFile.absolutePath
    }

    /** Creates a shareable temp file in cache for Android Share Sheet export. */
    fun writeExportToShareCache(
        fileName: String,
        lut: LutData,
        format: LutFormat,
        cubeSize: Int,
        haldLevel: Int,
        lookJson: String?,
        thumbBytes: ByteArray?,
    ): File {
        val dir = File(cacheDir, "exports").apply { mkdirs() }
        val file = File(dir, fileName)
        FileOutputStream(file).use { out ->
            writeToStream(out, lut, format, cubeSize, haldLevel, lookJson, thumbBytes)
        }
        return file
    }

    private fun writeToStream(
        out: OutputStream,
        lut: LutData,
        format: LutFormat,
        cubeSize: Int,
        haldLevel: Int,
        lookJson: String?,
        thumbBytes: ByteArray?,
    ) {
        when (format) {
            LutFormat.CUBE -> LutWriters.writeCube3D(lut, out, targetSize = cubeSize)
            LutFormat.LUSTRE_3DL -> LutWriters.write3dl(lut, out, targetSize = cubeSize)
            LutFormat.HALD_PNG -> LutWriters.writeHaldPng(lut, out, level = haldLevel)
            LutFormat.STRIP_PNG -> LutWriters.writeStripPng(lut, out, size = if (cubeSize >= 64) 64 else 32)
            LutFormat.LUMEN_PACKAGE -> LutWriters.writeLumenPackage(
                lut = lut,
                lookJson = lookJson ?: "{}",
                out = out,
                cubeSize = cubeSize,
                thumbJpeg = thumbBytes,
            )
            else -> LutWriters.writeCube3D(lut, out, targetSize = cubeSize)
        }
    }

    /** Scans the optional device watch folder `Pictures/LumenCam/LUTs/` for new LUT files. */
    fun scanWatchFolder(): List<File> {
        val candidates = listOf(
            File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "LumenCam/LUTs"),
            File(context.getExternalFilesDir(Environment.DIRECTORY_PICTURES) ?: context.filesDir, "LumenCam/LUTs"),
        )
        val out = mutableListOf<File>()
        val supported = com.littlekenzy.lumencam.feature.lutstudio.engine.LutParsers.SUPPORTED_EXTENSIONS
        for (dir in candidates) {
            if (!dir.exists() || !dir.isDirectory) continue
            dir.walkTopDown().maxDepth(3).forEach { f ->
                if (f.isFile && f.parentFile?.name != "Exports") {
                    val ext = f.extension.lowercase()
                    if (ext in supported) out += f
                }
            }
        }
        return out
    }

    fun queryDisplayNameAndSize(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "imported.cube"
        var size = -1L
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val nIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (nIdx >= 0) name = c.getString(nIdx) ?: name
                    if (sIdx >= 0 && !c.isNull(sIdx)) size = c.getLong(sIdx)
                }
            }
        }
        return name to size
    }

    fun computeStats(): LutStorageStats {
        var luts = 0L; var thumbs = 0L
        lutsRootDir.walkTopDown().forEach { f ->
            if (f.isFile) {
                if (f.name.endsWith(".jpg") || f.name.endsWith(".webp")) thumbs += f.length()
                else luts += f.length()
            }
        }
        val cache = dirSize(cacheDir)
        val exports = dirSize(exportsFallbackDir)
        return LutStorageStats(luts, thumbs, cache, exports)
    }

    fun clearCommunityCache(maxBytesCap: Long = 0L) {
        if (maxBytesCap <= 0L) {
            cacheDir.deleteRecursively()
            cacheDir.mkdirs()
            return
        }
        val files = cacheDir.walkTopDown().filter { it.isFile }.sortedBy { it.lastModified() }.toList()
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= maxBytesCap) break
            total -= f.length()
            f.delete()
        }
    }

    fun renderThumbBytes(lut: LutData, sceneReference: Bitmap? = null): ByteArray? = runCatching {
        val base = sceneReference ?: LutThumbnailAndScopes.createReferenceSceneBitmap(256, 160)
        val graded = LutThumbnailAndScopes.renderThumbnailCpu(base, lut, intensity = 1f)
        val baos = ByteArrayOutputStream()
        graded.compress(Bitmap.CompressFormat.JPEG, 85, baos)
        graded.recycle()
        if (sceneReference == null) base.recycle()
        baos.toByteArray()
    }.getOrNull()

    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var sum = 0L
        dir.walkTopDown().forEach { if (it.isFile) sum += it.length() }
        return sum
    }
}
