package com.littlekenzy.lumencam.feature.eraser.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.feature.eraser.domain.EditHistoryEntry
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTool
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Persistent 30+ step undo/redo edit history store per photo URI (Section 6).
 * Users can close Magic Eraser and reopen the same photo later with full edit history intact.
 */
class EditHistoryStore(private val context: Context) {

    private val rootDir: File by lazy { File(context.filesDir, "eraser_history").apply { mkdirs() } }

    fun sessionDir(photoKey: String): File {
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(photoKey.toByteArray())
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return File(rootDir, hash).apply { mkdirs() }
    }

    suspend fun saveStep(
        photoKey: String,
        stepId: Int,
        tool: EraserTool,
        description: String,
        bitmap: Bitmap,
        generatedRegion: GeneratedRegionMeta? = null,
    ): EditHistoryEntry = withContext(Dispatchers.IO) {
        val dir = sessionDir(photoKey)
        val file = File(dir, "step_$stepId.png")
        FileOutputStream(file).use { out ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
        }
        val entry = EditHistoryEntry(
            stepId = stepId,
            tool = tool,
            description = description,
            timestampMs = System.currentTimeMillis(),
            generatedRegion = generatedRegion,
            bitmapPath = file.absolutePath,
        )
        appendManifest(dir, entry)
        trimOldSteps(dir)
        entry
    }

    suspend fun loadHistory(photoKey: String): List<EditHistoryEntry> = withContext(Dispatchers.IO) {
        val dir = sessionDir(photoKey)
        val manifest = File(dir, "manifest.tsv")
        if (!manifest.isFile) return@withContext emptyList()
        manifest.readLines().mapNotNull { line ->
            val p = line.split('\t')
            if (p.size < 5) return@mapNotNull null
            val path = p[4]
            if (!File(path).isFile) return@mapNotNull null
            val region = if (p.size >= 11 && p[5].isNotBlank()) {
                GeneratedRegionMeta(
                    tool = p[5],
                    left = p[6].toFloatOrNull() ?: 0f,
                    top = p[7].toFloatOrNull() ?: 0f,
                    right = p[8].toFloatOrNull() ?: 1f,
                    bottom = p[9].toFloatOrNull() ?: 1f,
                    source = p[10],
                )
            } else null
            EditHistoryEntry(
                stepId = p[0].toIntOrNull() ?: return@mapNotNull null,
                tool = runCatching { EraserTool.valueOf(p[1]) }.getOrDefault(EraserTool.AUTO),
                description = p[2],
                timestampMs = p[3].toLongOrNull() ?: 0L,
                generatedRegion = region,
                bitmapPath = path,
            )
        }
    }

    suspend fun loadBitmap(entry: EditHistoryEntry): Bitmap? = withContext(Dispatchers.IO) {
        val f = File(entry.bitmapPath)
        if (!f.isFile) return@withContext null
        BitmapFactory.decodeFile(f.absolutePath)?.copy(Bitmap.Config.ARGB_8888, true)
    }

    suspend fun clearSession(photoKey: String) = withContext(Dispatchers.IO) {
        sessionDir(photoKey).deleteRecursively()
        Unit
    }

    private fun appendManifest(dir: File, entry: EditHistoryEntry) {
        val manifest = File(dir, "manifest.tsv")
        val r = entry.generatedRegion
        val line = listOf(
            entry.stepId.toString(),
            entry.tool.name,
            entry.description.replace('\t', ' ').replace('\n', ' '),
            entry.timestampMs.toString(),
            entry.bitmapPath,
            r?.tool.orEmpty(),
            r?.left?.toString().orEmpty(),
            r?.top?.toString().orEmpty(),
            r?.right?.toString().orEmpty(),
            r?.bottom?.toString().orEmpty(),
            r?.source.orEmpty(),
        ).joinToString("\t") + "\n"
        manifest.appendText(line)
    }

    private fun trimOldSteps(dir: File) {
        val files = dir.listFiles { f -> f.name.startsWith("step_") && f.name.endsWith(".png") } ?: return
        if (files.size <= MAX_PERSISTED_STEPS) return
        files.sortedBy { it.lastModified() }
            .take(files.size - MAX_PERSISTED_STEPS)
            .forEach { it.delete() }
    }

    companion object {
        const val MAX_PERSISTED_STEPS = 35
    }
}
