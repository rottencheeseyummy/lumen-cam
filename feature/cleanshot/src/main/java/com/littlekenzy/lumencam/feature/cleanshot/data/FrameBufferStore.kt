package com.littlekenzy.lumencam.feature.cleanshot.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.littlekenzy.lumencam.feature.cleanshot.domain.BurstFrameEntry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/**
 * Memory-limited Clean Shot burst ring buffer (Section 7).
 * Keeps frames in RAM up to a safe fraction of free heap, automatically spilling older/extra
 * frames to `cacheDir/cleanshot_tmp/` when memory is low, and always cleans up temporary files
 * after processing or app close.
 */
class FrameBufferStore(private val context: Context) {

    private val tempDir: File by lazy { File(context.cacheDir, "cleanshot_tmp").apply { mkdirs() } }
    private val entries = ArrayList<BurstFrameEntry>()
    private var inMemoryBytes = 0L

    fun size(): Int = entries.size

    suspend fun addFrame(
        index: Int,
        bitmap: Bitmap,
        sharpnessScore: Float,
        timestampMs: Long = System.currentTimeMillis(),
    ): BurstFrameEntry = withContext(Dispatchers.IO) {
        val w = bitmap.width
        val h = bitmap.height
        val frameBytes = w.toLong() * h * 4L
        val maxRamBudget = (Runtime.getRuntime().maxMemory() * 0.22).toLong().coerceIn(32L * 1024 * 1024, 160L * 1024 * 1024)

        val entry = if (inMemoryBytes + frameBytes <= maxRamBudget) {
            val px = IntArray(w * h)
            bitmap.getPixels(px, 0, w, 0, 0, w, h)
            inMemoryBytes += frameBytes
            BurstFrameEntry(index, timestampMs, w, h, sharpnessScore, diskFile = null, pixels = px)
        } else {
            val file = File(tempDir, "frame_${index}_${System.nanoTime()}.jpg")
            FileOutputStream(file).use { out -> bitmap.compress(Bitmap.CompressFormat.JPEG, 96, out) }
            BurstFrameEntry(index, timestampMs, w, h, sharpnessScore, diskFile = file, pixels = null)
        }
        entries += entry
        entry
    }

    suspend fun loadPixels(entry: BurstFrameEntry): IntArray = withContext(Dispatchers.IO) {
        entry.pixels?.let { return@withContext it }
        val file = entry.diskFile ?: error("Frame ${entry.index} has neither pixels nor disk file")
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: error("Unable to decode spilled frame")
        val px = IntArray(bmp.width * bmp.height)
        bmp.getPixels(px, 0, bmp.width, 0, 0, bmp.width, bmp.height)
        bmp.recycle()
        px
    }

    fun snapshotEntries(): List<BurstFrameEntry> = entries.toList()

    /** Deletes all temporary spilled frames and frees RAM references. */
    fun clear() {
        entries.forEach { it.diskFile?.delete() }
        entries.clear()
        inMemoryBytes = 0L
        tempDir.listFiles()?.forEach { it.delete() }
    }
}
