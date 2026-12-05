package com.littlekenzy.lumencam.update

import android.content.Context
import android.util.Log
import com.littlekenzy.lumencam.BuildConfig
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "GitHubUpdateChecker"
private const val PREFS_NAME = "lumen_update_prefs"
private const val KEY_SNOOZE_UNTIL = "snooze_until_ms"
private const val KEY_SNOOZED_TAG = "snoozed_tag"
private const val ONE_DAY_MS = 24L * 60L * 60L * 1000L

data class AppUpdateInfo(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val releasePageUrl: String,
    val apkDownloadUrl: String?,
    val apkSizeBytes: Long?,
) {
    val bestDownloadUrl: String get() = apkDownloadUrl ?: releasePageUrl
}

/**
 * Checks GitHub Releases (`rottencheeseyummy/lumen-cam`) for a newer version than
 * [BuildConfig.VERSION_NAME], with persistent 24-hour "remind me tomorrow" snooze support.
 */
@Singleton
class GitHubUpdateChecker @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs by lazy { context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE) }

    /**
     * Queries GitHub Releases latest endpoint on [Dispatchers.IO].
     *
     * @param force When false (automatic startup check), skips showing an update that the
     *              user snoozed within the last 24 hours (unless an even newer version arrived).
     */
    suspend fun checkForUpdate(
        force: Boolean = false,
        currentVersion: String = BuildConfig.VERSION_NAME,
    ): AppUpdateInfo? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val snoozeUntil = prefs.getLong(KEY_SNOOZE_UNTIL, 0L)
        val snoozedTag = prefs.getString(KEY_SNOOZED_TAG, null)

        val release = fetchLatestRelease() ?: return@withContext null
        if (!VersionComparator.isNewer(remote = release.versionName, current = currentVersion)) {
            return@withContext null
        }
        if (!force && now < snoozeUntil && snoozedTag == release.tagName) {
            return@withContext null
        }
        release
    }

    /** Snoozes the update prompt for this release tag for 24 hours (1 day). */
    fun remindInOneDay(tagName: String, nowMs: Long = System.currentTimeMillis()) {
        prefs.edit()
            .putLong(KEY_SNOOZE_UNTIL, nowMs + ONE_DAY_MS)
            .putString(KEY_SNOOZED_TAG, tagName)
            .apply()
    }

    fun clearSnooze() {
        prefs.edit().remove(KEY_SNOOZE_UNTIL).remove(KEY_SNOOZED_TAG).apply()
    }

    private fun fetchLatestRelease(): AppUpdateInfo? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(LATEST_RELEASE_API)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 8_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "LumenCam/${BuildConfig.VERSION_NAME}")
            }
            if (conn.responseCode !in 200..299) {
                Log.w(TAG, "GitHub release check returned HTTP ${conn.responseCode}")
                return null
            }
            val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            parseReleaseJson(body)
        } catch (t: Throwable) {
            Log.d(TAG, "Update check skipped (${t.javaClass.simpleName}: ${t.message})")
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        const val REPO_RELEASES_URL = "https://github.com/rottencheeseyummy/lumen-cam/releases"
        const val LATEST_RELEASE_API = "https://api.github.com/repos/rottencheeseyummy/lumen-cam/releases/latest"

        internal fun parseReleaseJson(rawJson: String): AppUpdateInfo? {
            val obj = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
            if (obj.optBoolean("draft", false)) return null
            val tag = obj.optString("tag_name", "").trim()
            if (tag.isEmpty()) return null

            val normalized = VersionComparator.normalize(tag)
            val title = obj.optString("name", "").trim().ifEmpty { "Lumen Cam $tag" }
            val htmlUrl = obj.optString("html_url", "").trim().ifEmpty { "$REPO_RELEASES_URL/tag/$tag" }
            val rawNotes = obj.optString("body", "").trim()

            // Prefer *-release.apk, fall back to any .apk asset.
            var apkUrl: String? = null
            var apkSize: Long? = null
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                var fallbackUrl: String? = null
                var fallbackSize: Long? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    val name = asset.optString("name", "")
                    val download = asset.optString("browser_download_url", "").trim()
                    val size = asset.optLong("size", 0L).takeIf { it > 0L }
                    if (name.endsWith(".apk", ignoreCase = true) && download.isNotEmpty()) {
                        if (name.contains("release", ignoreCase = true)) {
                            apkUrl = download
                            apkSize = size
                            break
                        } else if (fallbackUrl == null) {
                            fallbackUrl = download
                            fallbackSize = size
                        }
                    }
                }
                if (apkUrl == null) {
                    apkUrl = fallbackUrl
                    apkSize = fallbackSize
                }
            }

            return AppUpdateInfo(
                tagName = tag,
                versionName = normalized,
                title = title,
                releaseNotes = cleanReleaseNotes(rawNotes),
                releasePageUrl = htmlUrl,
                apkDownloadUrl = apkUrl,
                apkSizeBytes = apkSize,
            )
        }

        private fun cleanReleaseNotes(markdown: String): String {
            if (markdown.isBlank()) return "Versi terbaru Lumen Cam sudah tersedia dengan peningkatan performa dan stabilitas."
            val lines = markdown.removePrefix("\uFEFF")
                .lines()
                .takeWhile { !it.trimStart().startsWith("### SHA-256", ignoreCase = true) }
                .map { line ->
                    line.trim()
                        .replace(Regex("^#{1,6}\\s+"), "")
                        .replace("**", "")
                        .replace("`", "")
                        .replace("*", "")
                }
                .filter { it.isNotEmpty() }
            return lines.joinToString("\n").ifBlank {
                "Versi terbaru Lumen Cam sudah tersedia."
            }
        }
    }
}

/** Semantic version comparator handling leading `v`, variable segment counts, and prereleases. */
object VersionComparator {
    fun normalize(raw: String): String = raw.trim().removePrefix("v").removePrefix("V")

    fun isNewer(remote: String, current: String): Boolean = compare(remote, current) > 0

    fun compare(a: String, b: String): Int {
        val na = normalize(a)
        val nb = normalize(b)
        val (coreA, preA) = splitPre(na)
        val (coreB, preB) = splitPre(nb)

        val partsA = coreA.split('.').map { it.toIntOrNull() ?: 0 }
        val partsB = coreB.split('.').map { it.toIntOrNull() ?: 0 }
        val maxLen = maxOf(partsA.size, partsB.size)
        for (i in 0 until maxLen) {
            val va = partsA.getOrElse(i) { 0 }
            val vb = partsB.getOrElse(i) { 0 }
            if (va != vb) return va.compareTo(vb)
        }
        // Stable release beats prerelease of the same core version (e.g. 1.2.0 > 1.2.0-beta1).
        return when {
            preA == null && preB == null -> 0
            preA == null -> 1
            preB == null -> -1
            else -> preA.compareTo(preB)
        }
    }

    private fun splitPre(v: String): Pair<String, String?> {
        val idx = v.indexOf('-')
        return if (idx >= 0) v.substring(0, idx) to v.substring(idx + 1) else v to null
    }
}
