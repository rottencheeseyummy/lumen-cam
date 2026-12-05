package com.littlekenzy.lumencam.data.media

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import com.littlekenzy.lumencam.domain.model.SavedMedia
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Scoped-storage compliant MediaStore repository.
 *
 * Everything lives in the **DCIM/Lumen Cam** album:
 *  - API 29+: inserted with RELATIVE_PATH + IS_PENDING (no storage permission needed for
 *    our own files),
 *  - API 24–28: written to the public DCIM directory (WRITE_EXTERNAL_STORAGE, granted by
 *    the permission flow) and indexed through MediaStore with DATA.
 *
 * Live Photo motion clips are stored as `<name>_LIVE.mp4` next to the still; the gallery
 * hides them and attaches them to the matching JPEG. DNGs are attached to their JPEG twin.
 */
class MediaStoreRepository(private val context: Context) : MediaRepository {

    private val resolver: ContentResolver get() = context.contentResolver

    override suspend fun saveImage(file: File, displayName: String, mimeType: String, dateTakenMs: Long): SavedMedia =
        withContext(Dispatchers.IO) {
            val uri = insert(file, displayName, mimeType, dateTakenMs, isVideo = false)
            SavedMedia(uri.toString(), displayName, MediaType.PHOTO)
        }

    override suspend fun saveVideo(file: File, displayName: String, dateTakenMs: Long): SavedMedia =
        withContext(Dispatchers.IO) {
            val uri = insert(file, displayName, "video/mp4", dateTakenMs, isVideo = true)
            SavedMedia(uri.toString(), displayName, MediaType.VIDEO)
        }

    private fun insert(file: File, displayName: String, mimeType: String, dateTakenMs: Long, isVideo: Boolean): Uri {
        val collection = if (isVideo) videoCollection() else imageCollection()
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.DATE_ADDED, System.currentTimeMillis() / 1000)
            put(if (isVideo) MediaStore.Video.Media.DATE_TAKEN else MediaStore.Images.Media.DATE_TAKEN, dateTakenMs)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            values.put(MediaStore.MediaColumns.RELATIVE_PATH, RELATIVE_PATH)
            values.put(MediaStore.MediaColumns.IS_PENDING, 1)
            val uri = resolver.insert(collection, values) ?: error("MediaStore insert failed")
            try {
                resolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                    ?: error("Cannot open output stream")
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
            return uri
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), ALBUM).apply { mkdirs() }
            val dest = File(dir, displayName)
            file.inputStream().use { input -> dest.outputStream().use { input.copyTo(it) } }
            @Suppress("DEPRECATION")
            values.put(MediaStore.MediaColumns.DATA, dest.absolutePath)
            values.put(MediaStore.MediaColumns.SIZE, dest.length())
            return resolver.insert(collection, values) ?: Uri.fromFile(dest)
        }
    }

    override fun observeMedia(): Flow<List<MediaItem>> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(query())
            }
        }
        resolver.registerContentObserver(imageCollection(), true, observer)
        resolver.registerContentObserver(videoCollection(), true, observer)
        trySend(query())
        awaitClose { resolver.unregisterContentObserver(observer) }
    }.conflate().flowOn(Dispatchers.IO)

    private fun query(): List<MediaItem> = try {
        val images = queryCollection(imageCollection(), MediaType.PHOTO)
        val videos = queryCollection(videoCollection(), MediaType.VIDEO)
        pair(images + videos)
    } catch (t: Throwable) {
        Log.w("MediaStoreRepository", "query failed", t)
        emptyList()
    }

    private fun queryCollection(collection: Uri, type: MediaType): List<MediaItem> {
        val projection = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_ADDED,
            if (type == MediaType.VIDEO) MediaStore.Video.Media.DATE_TAKEN else MediaStore.Images.Media.DATE_TAKEN,
        )
        if (type == MediaType.VIDEO) projection += MediaStore.Video.Media.DURATION
        val (selection, args) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?" to arrayOf("$RELATIVE_PATH%")
        } else {
            @Suppress("DEPRECATION")
            "${MediaStore.MediaColumns.DATA} LIKE ?" to arrayOf("%/${Environment.DIRECTORY_DCIM}/$ALBUM/%")
        }
        val out = ArrayList<MediaItem>()
        resolver.query(collection, projection.toTypedArray(), selection, args, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val mimeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
            val wCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.WIDTH)
            val hCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.HEIGHT)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val addedCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
            val takenCol = c.getColumnIndexOrThrow(projection[7])
            val durCol = if (type == MediaType.VIDEO) c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION) else -1
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val taken = c.getLong(takenCol).takeIf { it > 0 } ?: (c.getLong(addedCol) * 1000)
                out += MediaItem(
                    id = id,
                    uri = ContentUris.withAppendedId(collection, id).toString(),
                    type = type,
                    displayName = c.getString(nameCol) ?: "",
                    mimeType = c.getString(mimeCol) ?: "",
                    dateTakenMs = taken,
                    width = c.getInt(wCol),
                    height = c.getInt(hCol),
                    durationMs = if (durCol >= 0) c.getLong(durCol) else 0L,
                    sizeBytes = c.getLong(sizeCol),
                    isRaw = (c.getString(mimeCol) ?: "").contains("dng", true),
                )
            }
        }
        return out
    }

    /** Attaches legacy Live Photo clips and DNG twins to their JPEG and flags Motion Photos. */
    private fun pair(all: List<MediaItem>): List<MediaItem> {
        fun base(name: String) = name.substringBeforeLast('.')
        val live = all.filter { it.type == MediaType.VIDEO && base(it.displayName).endsWith(LIVE_SUFFIX) }
            .associateBy { base(it.displayName).removeSuffix(LIVE_SUFFIX) }
        val raws = all.filter { it.isRaw }.associateBy { base(it.displayName) }
        val jpegBases = all.filter { it.type == MediaType.PHOTO && !it.isRaw }.map { base(it.displayName) }.toSet()
        return all.asSequence()
            .filterNot { it.type == MediaType.VIDEO && base(it.displayName).endsWith(LIVE_SUFFIX) }
            .filterNot { it.isRaw && base(it.displayName) in jpegBases }
            .map { item ->
                if (item.type == MediaType.PHOTO && !item.isRaw) {
                    val b = base(item.displayName)
                    val rawBase = b.removeSuffix(MOTION_SUFFIX)
                    val motion = b.endsWith(MOTION_SUFFIX, ignoreCase = true) ||
                        item.displayName.startsWith("MVIMG_", ignoreCase = true)
                    item.copy(
                        isMotionPhoto = motion,
                        liveVideoUri = live[b]?.uri,
                        rawCompanionUri = raws[b]?.uri ?: raws[rawBase]?.uri,
                        isRaw = raws.containsKey(b) || raws.containsKey(rawBase),
                    )
                } else item
            }
            .sortedByDescending { it.dateTakenMs }
            .toList()
    }

    override suspend fun delete(uris: List<String>): IntentSender? = withContext(Dispatchers.IO) {
        val parsed = uris.map(Uri::parse)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Android 11+: one system dialog for all items (also covers files from a previous install).
            val failed = parsed.filter { uri -> runCatching { resolver.delete(uri, null, null) > 0 }.getOrDefault(false).not() }
            return@withContext if (failed.isEmpty()) null else MediaStore.createDeleteRequest(resolver, failed).intentSender
        }
        for (uri in parsed) {
            try {
                resolver.delete(uri, null, null)
            } catch (e: SecurityException) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && e is RecoverableSecurityException) {
                    return@withContext e.userAction.actionIntent.intentSender
                }
                throw e
            }
        }
        null
    }

    override suspend fun copyToCache(uri: String): File = withContext(Dispatchers.IO) {
        val out = File(context.cacheDir, "edit_${System.nanoTime()}.jpg")
        resolver.openInputStream(Uri.parse(uri))?.use { input -> out.outputStream().use { input.copyTo(it) } }
            ?: error("Cannot read $uri")
        out
    }

    private fun imageCollection(): Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    } else MediaStore.Images.Media.EXTERNAL_CONTENT_URI

    private fun videoCollection(): Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
    } else MediaStore.Video.Media.EXTERNAL_CONTENT_URI

    companion object {
        const val ALBUM = "Lumen Cam"
        val RELATIVE_PATH = "${Environment.DIRECTORY_DCIM}/$ALBUM/"
        const val MOTION_SUFFIX = "_MP"
        const val LIVE_SUFFIX = "_LIVE"
    }
}
