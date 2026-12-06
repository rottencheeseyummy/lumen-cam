package com.littlekenzy.lumencam.feature.eraser.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

sealed interface ModelDownloadState {
    data object NotDownloaded : ModelDownloadState
    data class Downloading(val progress: Float, val downloadedBytes: Long, val totalBytes: Long) : ModelDownloadState
    data class Ready(val file: File, val sizeBytes: Long) : ModelDownloadState
    data class Error(val message: String, val offline: Boolean = false) : ModelDownloadState
}

/**
 * Manages on-demand model downloads, SHA-256 checksum verification, storage reporting and deletion.
 * Keeps base APK size small (<15 MB increase) while supporting full offline fallback to C++ PatchMatch.
 */
class ModelManager(private val context: Context) {

    private val modelsDir: File by lazy { File(context.filesDir, "ml_models").apply { mkdirs() } }
    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, ModelDownloadState>> = _states.asStateFlow()

    init {
        refreshStates()
    }

    fun refreshStates() {
        val map = LinkedHashMap<String, ModelDownloadState>()
        for (spec in ModelCatalog.ALL) {
            val f = fileFor(spec)
            map[spec.id] = if (f.isFile && f.length() > 1024L) {
                ModelDownloadState.Ready(f, f.length())
            } else {
                ModelDownloadState.NotDownloaded
            }
        }
        _states.value = map
    }

    fun fileFor(spec: ModelSpec): File = File(modelsDir, spec.fileName)

    fun installedFile(kind: ModelKind): File? {
        val spec = ModelCatalog.byKind(kind) ?: return null
        val f = fileFor(spec)
        return if (f.isFile && f.length() > 1024L) f else null
    }

    fun totalInstalledBytes(): Long = ModelCatalog.ALL.sumOf { spec ->
        val f = fileFor(spec)
        if (f.isFile) f.length() else 0L
    }

    fun isNetworkAvailable(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(net) ?: return false
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } else {
            @Suppress("DEPRECATION")
            cm.activeNetworkInfo?.isConnected == true
        }
    }

    fun download(spec: ModelSpec): Flow<ModelDownloadState> = flow {
        if (!isNetworkAvailable()) {
            val err = ModelDownloadState.Error(
                "Magic Eraser needs a one-time download. Connect to Wi-Fi to continue.",
                offline = true,
            )
            updateState(spec.id, err)
            emit(err)
            return@flow
        }

        val target = fileFor(spec)
        val tmp = File(modelsDir, "${spec.fileName}.part")
        updateState(spec.id, ModelDownloadState.Downloading(0f, 0L, spec.approxSizeBytes))
        emit(ModelDownloadState.Downloading(0f, 0L, spec.approxSizeBytes))

        try {
            val conn = openFollowingRedirects(spec.downloadUrl)
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                error("Server returned HTTP $code")
            }
            val total = conn.contentLengthLong.takeIf { it > 0L } ?: spec.approxSizeBytes
            val md = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var lastEmit = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        md.update(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmit >= 120L) {
                            lastEmit = now
                            val p = (downloaded.toFloat() / total.coerceAtLeast(1L)).coerceIn(0f, 0.99f)
                            val st = ModelDownloadState.Downloading(p, downloaded, total)
                            updateState(spec.id, st)
                            emit(st)
                        }
                    }
                }
            }
            conn.disconnect()

            if (spec.sha256.isNotBlank()) {
                val actualHex = md.digest().joinToString("") { "%02x".format(it) }
                if (!actualHex.equals(spec.sha256, ignoreCase = true)) {
                    tmp.delete()
                    error("Checksum verification failed")
                }
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            val ready = ModelDownloadState.Ready(target, target.length())
            updateState(spec.id, ready)
            emit(ready)
        } catch (t: Throwable) {
            tmp.delete()
            val err = ModelDownloadState.Error(t.message ?: "Model download failed")
            updateState(spec.id, err)
            emit(err)
        }
    }.flowOn(Dispatchers.IO)

    suspend fun deleteModel(spec: ModelSpec) = withContext(Dispatchers.IO) {
        fileFor(spec).delete()
        File(modelsDir, "${spec.fileName}.part").delete()
        updateState(spec.id, ModelDownloadState.NotDownloaded)
    }

    suspend fun deleteAllModels() = withContext(Dispatchers.IO) {
        ModelCatalog.ALL.forEach { spec ->
            fileFor(spec).delete()
            File(modelsDir, "${spec.fileName}.part").delete()
        }
        refreshStates()
    }

    private fun updateState(id: String, state: ModelDownloadState) {
        _states.value = _states.value.toMutableMap().apply { put(id, state) }
    }

    /** Manually follows HTTP 301/302/303/307/308 redirects (incl. cross-host HF LFS/XetHub CDN). */
    private fun openFollowingRedirects(initialUrl: String, maxHops: Int = 8): HttpURLConnection {
        var current = initialUrl
        repeat(maxHops) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "LumenCam-Android/1.2")
                setRequestProperty("Accept", "*/*")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) error("Redirect HTTP $code missing Location header")
                current = URL(URL(current), loc).toString()
            } else {
                return conn
            }
        }
        error("Too many HTTP redirects while downloading model")
    }
}
