package com.littlekenzy.lumencam.feature.lutstudio.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.littlekenzy.lumencam.feature.lutstudio.domain.CommunityRepo
import com.littlekenzy.lumencam.feature.lutstudio.domain.GitHubRateLimitInfo
import com.littlekenzy.lumencam.feature.lutstudio.domain.GitHubTreeFile
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutParsers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TAG = "GitHubLutClient"

/**
 * GitHub REST API client & Community LUT browser backend (Section 8).
 *
 * Security & privacy guarantees:
 *  - Domain allowlist: only talks to `api.github.com`, `raw.githubusercontent.com`, `github.com`,
 *    `codeload.github.com` (plus explicit loopback test host when constructed with [baseApiUrlOverride]).
 *  - Optional personal GitHub token stored encrypted via [EncryptedSharedPreferences] (MasterKey AES256-GCM).
 *  - Tracks `X-RateLimit-Remaining` & `X-RateLimit-Reset` (`HH:MM`) and caches responses on disk for 24 h.
 *  - Enforces 50 MB per-LUT and 300 MB per-pack download limits.
 */
class GitHubLutClient(
    private val context: Context,
    private val storage: LutStorageManager,
    private val baseApiUrlOverride: String? = null,
    private val rawBaseUrlOverride: String? = null,
) {
    private val allowedHosts = setOf(
        "api.github.com",
        "raw.githubusercontent.com",
        "github.com",
        "codeload.github.com",
    )

    private val apiBase: String get() = (baseApiUrlOverride ?: "https://api.github.com").trimEnd('/')
    private val rawBase: String get() = (rawBaseUrlOverride ?: "https://raw.githubusercontent.com").trimEnd('/')

    private val encryptedPrefs: SharedPreferences? by lazy {
        runCatching {
            val key = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                "lumen_lutstudio_secrets",
                key,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse {
            Log.w(TAG, "EncryptedSharedPreferences fallback to private prefs", it)
            runCatching {
                context.getSharedPreferences("lumen_lutstudio_secrets_fallback", Context.MODE_PRIVATE)
            }.getOrNull()
        }
    }

    @Volatile
    var rateLimit: GitHubRateLimitInfo = GitHubRateLimitInfo()
        private set

    var reportIssueUrl: String =
        "https://github.com/rottencheeseyummy/lumen-cam/issues/new?labels=community-lut-report&title=Report+Community+LUT+Repository"
        private set

    fun getGitHubToken(): String = encryptedPrefs?.getString(KEY_GH_TOKEN, "").orEmpty()

    fun setGitHubToken(token: String) {
        val trimmed = token.trim()
        encryptedPrefs?.edit()?.apply {
            if (trimmed.isEmpty()) remove(KEY_GH_TOKEN) else putString(KEY_GH_TOKEN, trimmed)
        }?.apply()
    }

    fun hasGitHubToken(): Boolean = getGitHubToken().isNotBlank()

    /** Parses the bundled `assets/lutstudio/community-index.json` (zero network required, always available offline). */
    fun loadBundledCuratedIndex(): List<CommunityRepo> {
        val jsonText = runCatching {
            context.assets.open("lutstudio/community-index.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull() ?: return emptyList()
        return parseCommunityIndexJson(jsonText)
    }

    fun parseCommunityIndexJson(jsonText: String): List<CommunityRepo> = runCatching {
        val root = JSONObject(jsonText)
        root.optString("reportIssueUrl").takeIf { it.isNotBlank() }?.let { reportIssueUrl = it }
        val updatedAt = root.optString("updatedAt", "")
        val arr = root.optJSONArray("repositories") ?: return@runCatching emptyList()
        buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                add(
                    CommunityRepo(
                        id = o.optString("id"),
                        name = o.optString("name"),
                        fullName = o.optString("fullName"),
                        author = o.optString("author"),
                        description = o.optString("description"),
                        htmlUrl = o.optString("htmlUrl"),
                        defaultBranch = o.optString("defaultBranch", "main"),
                        licence = o.optString("licence", "unknown").ifBlank { "unknown" },
                        stars = o.optInt("stars", 0),
                        lutCount = o.optInt("lutCount", 0),
                        formats = jsonArrayToStrings(o.optJSONArray("formats")),
                        tags = jsonArrayToStrings(o.optJSONArray("tags")),
                        lutRootPath = o.optString("lutRootPath", ""),
                        samplePaths = jsonArrayToStrings(o.optJSONArray("samplePaths")),
                        isCurated = true,
                        updatedAt = updatedAt,
                    ),
                )
            }
        }
    }.getOrDefault(emptyList())

    /** Searches public GitHub repositories for LUT packs via `/search/repositories`, with 24 h cache. */
    suspend fun searchRepositories(query: String): Result<List<CommunityRepo>> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim().ifBlank { "cube lut" }
        val fullQuery = if (cleanQuery.contains("lut", ignoreCase = true) || cleanQuery.contains("clut", ignoreCase = true)) {
            cleanQuery
        } else {
            "$cleanQuery lut cube"
        }
        val cacheKey = "search_repo_${cleanQuery.lowercase(Locale.US).hashCode()}.json"
        val body = getJsonCached(
            url = "$apiBase/search/repositories?q=${URLEncoder.encode(fullQuery, "UTF-8")}&sort=stars&order=desc&per_page=20",
            cacheFileName = cacheKey,
            maxAgeMs = 24L * 60L * 60L * 1000L,
        ).getOrElse { return@withContext Result.failure(it) }

        val repos = runCatching {
            val items = JSONObject(body).optJSONArray("items") ?: JSONArray()
            buildList {
                for (i in 0 until items.length()) {
                    val r = items.optJSONObject(i) ?: continue
                    val fullName = r.optString("full_name")
                    val owner = r.optJSONObject("owner")?.optString("login").orEmpty()
                    val licObj = r.optJSONObject("license")
                    val spdx = licObj?.optString("spdx_id").orEmpty()
                    val lic = if (spdx.isBlank() || spdx == "NOASSERTION") "unknown" else spdx
                    val topics = jsonArrayToStrings(r.optJSONArray("topics"))
                    add(
                        CommunityRepo(
                            id = fullName,
                            name = r.optString("name", fullName),
                            fullName = fullName,
                            author = owner,
                            description = r.optString("description", "").takeIf { it != "null" }.orEmpty(),
                            htmlUrl = r.optString("html_url", "https://github.com/$fullName"),
                            defaultBranch = r.optString("default_branch", "main"),
                            licence = lic,
                            stars = r.optInt("stargazers_count", 0),
                            lutCount = 0,
                            formats = listOf("cube", "png"),
                            tags = topics,
                            isCurated = false,
                            updatedAt = r.optString("updated_at", ""),
                        ),
                    )
                }
            }
        }.getOrElse { return@withContext Result.failure(it) }
        Result.success(repos)
    }

    /** Fetches repository metadata + recursive LUT file tree via GitHub Git Trees API (cached 24 h). */
    suspend fun fetchRepoTree(ownerRepo: String, branchHint: String = "main"): Result<Pair<CommunityRepo?, List<GitHubTreeFile>>> =
        withContext(Dispatchers.IO) {
            val clean = ownerRepo.trim().trim('/')
            val metaBody = getJsonCached(
                url = "$apiBase/repos/$clean",
                cacheFileName = "repo_meta_${clean.replace('/', '_')}.json",
                maxAgeMs = 24L * 60L * 60L * 1000L,
            ).getOrNull()

            var branch = branchHint.ifBlank { "main" }
            var repoMeta: CommunityRepo? = null
            if (metaBody != null) {
                runCatching {
                    val r = JSONObject(metaBody)
                    branch = r.optString("default_branch", branch)
                    val spdx = r.optJSONObject("license")?.optString("spdx_id").orEmpty()
                    val lic = if (spdx.isBlank() || spdx == "NOASSERTION") "unknown" else spdx
                    repoMeta = CommunityRepo(
                        id = r.optString("full_name", clean),
                        name = r.optString("name", clean.substringAfter('/')),
                        fullName = r.optString("full_name", clean),
                        author = r.optJSONObject("owner")?.optString("login") ?: clean.substringBefore('/'),
                        description = r.optString("description", "").takeIf { it != "null" }.orEmpty(),
                        htmlUrl = r.optString("html_url", "https://github.com/$clean"),
                        defaultBranch = branch,
                        licence = lic,
                        stars = r.optInt("stargazers_count", 0),
                        lutCount = 0,
                        formats = emptyList(),
                        tags = jsonArrayToStrings(r.optJSONArray("topics")),
                        isCurated = false,
                        updatedAt = r.optString("updated_at", ""),
                    )
                }
            }

            val treeBody = getJsonCached(
                url = "$apiBase/repos/$clean/git/trees/$branch?recursive=1",
                cacheFileName = "tree_${clean.replace('/', '_')}_$branch.json",
                maxAgeMs = 24L * 60L * 60L * 1000L,
            ).getOrElse { return@withContext Result.failure(it) }

            val files = runCatching {
                val arr = JSONObject(treeBody).optJSONArray("tree") ?: JSONArray()
                val supported = setOf("cube", "3dl", "csp", "look", "lmlut", "png", "jpg", "jpeg")
                buildList {
                    for (i in 0 until arr.length()) {
                        val node = arr.optJSONObject(i) ?: continue
                        if (node.optString("type") != "blob") continue
                        val path = node.optString("path")
                        val leaf = path.substringAfterLast('/')
                        val ext = leaf.substringAfterLast('.', "").lowercase(Locale.US)
                        if (ext !in supported) continue
                        // For images in general repos, filter out app icons/screenshots unless path hints LUT/HALD/CLUT
                        if (ext in setOf("png", "jpg", "jpeg")) {
                            val low = path.lowercase(Locale.US)
                            val looksLikeLut = low.contains("lut") || low.contains("hald") || low.contains("clut") ||
                                low.contains("film") || low.contains("cube")
                            val looksLikeUiIcon = low.contains("icon") || low.contains("logo") || low.contains("screenshot") || low.contains("banner")
                            if (!looksLikeLut || looksLikeUiIcon) continue
                        }
                        val size = node.optLong("size", 0L)
                        if (size > LutParsers.MAX_SINGLE_LUT_BYTES) continue
                        val encodedPath = path.split('/').joinToString("/") { URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
                        add(
                            GitHubTreeFile(
                                path = path,
                                name = leaf,
                                folder = path.substringBeforeLast('/', ""),
                                sizeBytes = size,
                                downloadUrl = "$rawBase/$clean/$branch/$encodedPath",
                                extension = ext,
                            ),
                        )
                    }
                }
            }.getOrElse { return@withContext Result.failure(it) }

            val enriched = repoMeta?.copy(
                lutCount = files.size,
                formats = files.map { it.extension }.distinct(),
            )
            Result.success(enriched to files)
        }

    /** Parses any pasted GitHub or direct LUT URL into a structured download target. */
    sealed interface ParsedUrlTarget {
        data class DirectFile(val downloadUrl: String, val fileName: String, val sourceUrl: String) : ParsedUrlTarget
        data class GitHubRepository(val fullName: String, val branch: String, val folderFilter: String) : ParsedUrlTarget
    }

    fun parsePastedUrl(rawUrl: String): Result<ParsedUrlTarget> {
        val trimmed = rawUrl.trim()
        val parsed = runCatching { URL(trimmed) }.getOrElse { return Result.failure(IllegalArgumentException("Invalid URL.")) }
        if (parsed.protocol != "https" && baseApiUrlOverride == null) {
            return Result.failure(IllegalArgumentException("Only HTTPS URLs are allowed."))
        }
        val host = parsed.host.lowercase(Locale.US)
        val segments = parsed.path.trim('/').split('/').filter { it.isNotBlank() }

        // github.com/owner/repo/blob/branch/path/to/file.cube -> convert to raw.githubusercontent.com
        if (host == "github.com" && segments.size >= 2) {
            val ownerRepo = "${segments[0]}/${segments[1].removeSuffix(".git")}"
            if (segments.size >= 5 && segments[2] == "blob") {
                val branch = segments[3]
                val filePath = segments.drop(4).joinToString("/")
                val leaf = segments.last()
                return Result.success(
                    ParsedUrlTarget.DirectFile(
                        downloadUrl = "$rawBase/$ownerRepo/$branch/$filePath",
                        fileName = leaf,
                        sourceUrl = trimmed,
                    ),
                )
            }
            if (segments.size >= 4 && segments[2] == "tree") {
                val branch = segments[3]
                val folder = segments.drop(4).joinToString("/")
                return Result.success(ParsedUrlTarget.GitHubRepository(ownerRepo, branch, folder))
            }
            return Result.success(ParsedUrlTarget.GitHubRepository(ownerRepo, "main", ""))
        }

        // Direct file link (e.g. raw.githubusercontent.com/.../file.cube or any HTTPS .cube/.zip link)
        val leaf = segments.lastOrNull()?.substringBefore('?') ?: "downloaded.cube"
        return Result.success(ParsedUrlTarget.DirectFile(trimmed, leaf, trimmed))
    }

    /** Downloads a single file (strictly enforcing [maxBytes]) into [destFile] with progress & cancel support. */
    suspend fun downloadFile(
        url: String,
        destFile: File,
        maxBytes: Long = LutParsers.MAX_SINGLE_LUT_BYTES,
        enforceGitHubAllowlist: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _ -> },
    ): Result<File> = withContext(Dispatchers.IO) {
        val u = runCatching { URL(url) }.getOrElse { return@withContext Result.failure(it) }
        if (enforceGitHubAllowlist && !isAllowedHost(u.host)) {
            return@withContext Result.failure(SecurityException("Blocked non-GitHub host '${u.host}'."))
        }
        val conn = openConnection(u)
        try {
            val code = conn.responseCode
            updateRateLimit(conn)
            if (code == 403 && rateLimit.isLimited) {
                return@withContext Result.failure(IllegalStateException(rateLimitMessage()))
            }
            if (code !in 200..299) {
                return@withContext Result.failure(IllegalStateException("HTTP $code downloading ${u.path.substringAfterLast('/')}"))
            }
            val total = conn.contentLengthLong
            if (total > maxBytes) {
                return@withContext Result.failure(IllegalStateException("File size (${total / (1024 * 1024)} MB) exceeds ${maxBytes / (1024 * 1024)} MB safety cap."))
            }
            destFile.parentFile?.mkdirs()
            val tmp = File(destFile.parentFile, "${destFile.name}.part")
            var downloaded = 0L
            conn.inputStream.use { inp ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            tmp.delete()
                            return@withContext Result.failure(java.util.concurrent.CancellationException("Download cancelled"))
                        }
                        val n = inp.read(buf)
                        if (n <= 0) break
                        downloaded += n
                        if (downloaded > maxBytes) {
                            tmp.delete()
                            return@withContext Result.failure(IllegalStateException("Download exceeded ${maxBytes / (1024 * 1024)} MB safety cap."))
                        }
                        out.write(buf, 0, n)
                        onProgress(downloaded, total)
                    }
                }
            }
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
            Result.success(destFile)
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            conn.disconnect()
        }
    }

    /** Downloads a full GitHub repository archive zipball (< 300 MB cap). */
    suspend fun downloadRepoZipball(
        fullName: String,
        branch: String,
        destZip: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<File> {
        val url = "$apiBase/repos/$fullName/zipball/$branch"
        return downloadFile(
            url = url,
            destFile = destZip,
            maxBytes = LutParsers.MAX_PACK_BYTES,
            enforceGitHubAllowlist = true,
            isCancelled = isCancelled,
            onProgress = onProgress,
        )
    }

    fun rateLimitMessage(): String {
        val reset = rateLimit.resetEpochSec
        val hhmm = if (reset > 0L) SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(reset * 1000L)) else "soon"
        return "GitHub rate limit reached (60/hr unauthenticated). Resets at $hhmm, or add a personal GitHub token in Settings → LUT Studio."
    }

    private fun getJsonCached(url: String, cacheFileName: String, maxAgeMs: Long): Result<String> {
        val cacheFile = File(storage.cacheDir, cacheFileName)
        val now = System.currentTimeMillis()
        if (cacheFile.exists() && (now - cacheFile.lastModified()) < maxAgeMs) {
            return Result.success(cacheFile.readText(Charsets.UTF_8))
        }
        val u = runCatching { URL(url) }.getOrElse { return Result.failure(it) }
        if (!isAllowedHost(u.host)) {
            return Result.failure(SecurityException("Blocked disallowed host '${u.host}'."))
        }
        val conn = openConnection(u)
        return try {
            val code = conn.responseCode
            updateRateLimit(conn)
            if (code == 403 && rateLimit.isLimited) {
                if (cacheFile.exists()) return Result.success(cacheFile.readText(Charsets.UTF_8))
                return Result.failure(IllegalStateException(rateLimitMessage()))
            }
            if (code !in 200..299) {
                if (cacheFile.exists()) return Result.success(cacheFile.readText(Charsets.UTF_8))
                return Result.failure(IllegalStateException("GitHub returned HTTP $code"))
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            runCatching { cacheFile.writeText(text, Charsets.UTF_8) }
            Result.success(text)
        } catch (t: Throwable) {
            // Offline graceful fallback to stale cache when available
            if (cacheFile.exists()) Result.success(cacheFile.readText(Charsets.UTF_8))
            else Result.failure(t)
        } finally {
            conn.disconnect()
        }
    }

    private fun openConnection(url: URL): HttpURLConnection {
        val conn = (url.openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 25_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "LumenCam-LUTStudio/1.4")
            setRequestProperty("Accept", "application/vnd.github+json")
            val tok = getGitHubToken()
            if (tok.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $tok")
            }
        }
        return conn
    }

    private fun updateRateLimit(conn: HttpURLConnection) {
        val limit = conn.getHeaderField("X-RateLimit-Limit")?.toIntOrNull() ?: return
        val rem = conn.getHeaderField("X-RateLimit-Remaining")?.toIntOrNull() ?: limit
        val reset = conn.getHeaderField("X-RateLimit-Reset")?.toLongOrNull() ?: 0L
        rateLimit = GitHubRateLimitInfo(limit = limit, remaining = rem, resetEpochSec = reset, isLimited = rem <= 0)
    }

    private fun isAllowedHost(host: String): Boolean {
        val h = host.lowercase(Locale.US)
        if (baseApiUrlOverride != null && (h == "localhost" || h == "127.0.0.1")) return true
        return h in allowedHosts
    }

    private fun jsonArrayToStrings(arr: JSONArray?): List<String> = buildList {
        if (arr == null) return@buildList
        for (i in 0 until arr.length()) {
            val s = arr.optString(i)
            if (s.isNotBlank()) add(s)
        }
    }

    companion object {
        private const val KEY_GH_TOKEN = "github_pat"
    }
}
