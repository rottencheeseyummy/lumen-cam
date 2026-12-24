package com.littlekenzy.lumencam.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.littlekenzy.lumencam.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

sealed interface DownloadState {
    data object Idle : DownloadState
    data class Downloading(val downloadedBytes: Long, val totalBytes: Long) : DownloadState {
        val progress: Float?
            get() = if (totalBytes > 0L) (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else null
    }
    data class ReadyToInstall(val apkFile: File) : DownloadState
    data class Error(val message: String) : DownloadState
}

sealed interface InstallLaunchResult {
    data object Launched : InstallLaunchResult
    data object NeedsUnknownSourcesPermission : InstallLaunchResult
    data class Failed(val message: String) : InstallLaunchResult
}

/**
 * Downloads release APKs directly inside the app into `cacheDir/updates/` with real-time
 * byte progress and triggers Android's native Package Installer via [FileProvider].
 */
@Singleton
class ApkDownloader @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    /**
     * Streams [url] directly into an APK file in app cache, following GitHub CDN redirects.
     * Reuses a complete cached file of matching size if already downloaded.
     */
    suspend fun download(
        url: String,
        tagName: String,
        expectedSizeBytes: Long?,
        onProgress: (downloaded: Long, total: Long) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeTag = tagName.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, "LumenCam-$safeTag.apk")
        val part = File(dir, "LumenCam-$safeTag.apk.part")

        // Reuse already downloaded APK if intact.
        if (target.exists() && expectedSizeBytes != null && expectedSizeBytes > 0L && target.length() == expectedSizeBytes) {
            onProgress(expectedSizeBytes, expectedSizeBytes)
            return@withContext target
        }

        // Prune stale APKs from older releases.
        dir.listFiles()?.forEach { f ->
            if (f != target && f != part) runCatching { f.delete() }
        }

        var conn: HttpURLConnection? = null
        try {
            conn = openFollowingRedirects(url)
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("Server merespon HTTP $code")
            }
            val contentLen = conn.contentLengthLong.takeIf { it > 0L } ?: (expectedSizeBytes ?: -1L)
            onProgress(0L, contentLen)

            conn.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(16 * 1024)
                    var totalRead = 0L
                    var lastEmitMs = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        totalRead += n
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 60L || (contentLen > 0L && totalRead >= contentLen)) {
                            lastEmitMs = now
                            onProgress(totalRead, contentLen)
                        }
                    }
                    out.flush()
                    if (totalRead < 100_000L) {
                        throw IllegalStateException("File APK tidak valid atau terpotong")
                    }
                }
            }

            if (target.exists()) target.delete()
            if (!part.renameTo(target)) {
                part.copyTo(target, overwrite = true)
                part.delete()
            }
            val finalSize = target.length()
            onProgress(finalSize, finalSize)
            target
        } catch (t: Throwable) {
            runCatching { part.delete() }
            throw t
        } finally {
            conn?.disconnect()
        }
    }

    private fun openFollowingRedirects(initialUrl: String): HttpURLConnection {
        var current = initialUrl
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "LumenCam/${BuildConfig.VERSION_NAME}")
                setRequestProperty("Accept", "application/octet-stream, */*")
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw IllegalStateException("Redirect URL kosong")
                current = URL(URL(current), loc).toString()
            } else {
                return conn
            }
        }
        throw IllegalStateException("Terlalu banyak redirect saat download APK")
    }

    companion object {
        /** Opens Android's native APK installer directly for [apkFile], or Unknown Sources settings if needed. */
        fun installApk(context: Context, apkFile: File): InstallLaunchResult {
            if (!apkFile.exists() || apkFile.length() == 0L) {
                return InstallLaunchResult.Failed("File APK tidak ditemukan")
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
                return runCatching {
                    val settingsIntent = Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(settingsIntent)
                    InstallLaunchResult.NeedsUnknownSourcesPermission
                }.getOrElse {
                    InstallLaunchResult.Failed("Aktifkan izin install aplikasi di Settings")
                }
            }
            return runCatching {
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    apkFile,
                )
                // Not ACTION_VIEW: the LUT import filter of this app also matches it, so Android
                // would ask which app should open the APK.
                @Suppress("DEPRECATION")
                val installIntent = Intent(Intent.ACTION_INSTALL_PACKAGE).apply {
                    setDataAndType(uri, "application/vnd.android.package-archive")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(installIntent)
                InstallLaunchResult.Launched
            }.getOrElse { t ->
                InstallLaunchResult.Failed(t.message ?: "Gagal membuka installer Android")
            }
        }
    }
}
