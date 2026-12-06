package com.littlekenzy.lumencam.feature.lutstudio.data

import com.littlekenzy.lumencam.feature.lutstudio.domain.SceneHint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LutUsageAndCommunityTest {

    @Test
    fun builtInTemplates_has20DistinctTemplates_andJsonRoundTripsLosslessly() {
        assertEquals(20, BuiltInTemplates.ALL_20.size)
        val ids = BuiltInTemplates.ALL_20.map { it.id }.toSet()
        assertEquals(20, ids.size)

        for (tpl in BuiltInTemplates.ALL_20) {
            val encoded = TemplateJsonCodec.encode(tpl)
            val decoded = TemplateJsonCodec.decode(encoded)
            assertNotNull("Failed decoding ${tpl.id}", decoded)
            assertEquals(tpl.id, decoded!!.id)
            assertEquals(tpl.name, decoded.name)
            assertEquals(tpl.videoFps, decoded.videoFps)
            assertEquals(tpl.bakeLutIntoVideo, decoded.bakeLutIntoVideo)
            assertEquals(tpl.letterbox, decoded.letterbox)
            assertEquals(tpl.hdrLutMode, decoded.hdrLutMode)
        }
    }

    @Test
    fun usageRanker_recentHeavyUsageBeatsOldUsage_andPinnedAlwaysComesFirst() {
        val now = 1_750_000_000_000L
        val dayMs = 86_400_000L
        val tpls = BuiltInTemplates.ALL_20.map { t ->
            if (t.id == "builtin_mono_classic") t.copy(isPinned = true, pinnedOrder = 1) else t
        }

        val events = buildList {
            // Item A ("builtin_film_warm"): 6 uses 45 days ago (decayed ~3.2 half-lives -> score ~0.65)
            repeat(6) { add(UsageRanker.UsageRecord("builtin_film_warm", now - 45L * dayMs)) }
            // Item B ("builtin_street_night"): 3 uses today (score ~3.0) -> MUST beat older 6 uses!
            repeat(3) { add(UsageRanker.UsageRecord("builtin_street_night", now - 1000L)) }
            // Item C ("builtin_soft_portrait"): 2 uses 2 days ago (score ~1.81) -> MUST rank 2nd unpinned!
            repeat(2) { add(UsageRanker.UsageRecord("builtin_soft_portrait", now - 2L * dayMs)) }
        }

        val ranked = UsageRanker.rankMostUsed(tpls, events, nowMs = now, limit = 6)
        assertEquals(6, ranked.size)
        assertEquals("Pinned item must stay #1", "builtin_mono_classic", ranked[0].id)
        assertEquals("Recent 3x must beat 45-day-old 6x", "builtin_street_night", ranked[1].id)
        assertEquals("2-day-old 2x must rank ahead of 45-day-old 6x", "builtin_soft_portrait", ranked[2].id)
        assertEquals("45-day-old 6x still ranks ahead of unused", "builtin_film_warm", ranked[3].id)
    }

    @Test
    fun smartSuggestions_returns3ContextRelevantTemplates() {
        val now = 1_750_000_000_000L
        val lowLight = UsageRanker.suggestForScene(BuiltInTemplates.ALL_20, SceneHint.LOW_LIGHT, emptyList(), now, limit = 3)
        assertEquals(3, lowLight.size)
        assertTrue(lowLight.all { SceneHint.LOW_LIGHT in it.sceneHints })

        val portrait = UsageRanker.suggestForScene(BuiltInTemplates.ALL_20, SceneHint.PORTRAIT, emptyList(), now, limit = 3)
        assertEquals(3, portrait.size)
        assertTrue(portrait.all { SceneHint.PORTRAIT in it.sceneHints })

        // Verify histogram scene heuristic
        val darkHist = IntArray(64) { if (it < 10) 100 else 2 }
        assertEquals(SceneHint.LOW_LIGHT, UsageRanker.classifySceneFromHistogram(darkHist, isPortraitMode = false, isHdr = false, isActionFps60 = false))
        val brightHist = IntArray(64) { if (it in 20..45) 100 else 5 }
        assertEquals(SceneHint.DAYLIGHT, UsageRanker.classifySceneFromHistogram(brightHist, isPortraitMode = false, isHdr = false, isActionFps60 = false))
        assertEquals(SceneHint.PORTRAIT, UsageRanker.classifySceneFromHistogram(brightHist, isPortraitMode = true, isHdr = false, isActionFps60 = false))
    }

    @Test
    fun bundledCommunityIndexJson_containsAtLeast10VerifiedPublicGitHubRepos() {
        val file = java.io.File("src/main/assets/lutstudio/community-index.json")
        assertTrue("Expected bundled community-index.json at ${file.absolutePath}", file.exists())
        val text = file.readText(Charsets.UTF_8)
        val root = org.json.JSONObject(text)
        val arr = root.getJSONArray("repositories")
        assertTrue("Expected >= 10 curated repos, got ${arr.length()}", arr.length() >= 10)
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            assertTrue(o.getString("htmlUrl").startsWith("https://github.com/"))
            assertTrue(o.getString("fullName").contains("/"))
            assertTrue(o.getString("licence").isNotBlank())
            assertTrue(o.getInt("lutCount") >= 3)
        }
    }

    @Test
    fun githubClient_mockWebServer_searchTreeAndRateLimitAndUrlParse() = kotlinx.coroutines.test.runTest {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            // 1. Search response with MIT + unknown licences + rate limit header
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .addHeader("X-RateLimit-Limit", "60")
                    .addHeader("X-RateLimit-Remaining", "42")
                    .addHeader("X-RateLimit-Reset", "1800000000")
                    .setBody(
                        """
                        {
                          "items": [
                            {
                              "full_name": "demo/film-luts",
                              "name": "film-luts",
                              "owner": { "login": "demo" },
                              "description": "Free film cubes",
                              "html_url": "https://github.com/demo/film-luts",
                              "default_branch": "main",
                              "stargazers_count": 123,
                              "license": { "spdx_id": "MIT" },
                              "topics": ["lut", "film"]
                            }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )
            // 2. Repo metadata + recursive git tree
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody("""{"full_name":"demo/film-luts","name":"film-luts","owner":{"login":"demo"},"default_branch":"main","stargazers_count":123,"license":{"spdx_id":"MIT"}}"""),
            )
            server.enqueue(
                okhttp3.mockwebserver.MockResponse()
                    .setResponseCode(200)
                    .setBody(
                        """
                        {
                          "tree": [
                            { "path": "Film/KodakWarm.cube", "type": "blob", "size": 32000 },
                            { "path": "README.md", "type": "blob", "size": 1000 },
                            { "path": "assets/icon.png", "type": "blob", "size": 2000 },
                            { "path": "hald/FujiChrome_hald.png", "type": "blob", "size": 45000 }
                          ]
                        }
                        """.trimIndent(),
                    ),
            )

            // Use a temp dir-backed dummy Context via Reflection/anonymous subclass for cache path
            val tmpDir = java.nio.file.Files.createTempDirectory("gh_lut_test").toFile()
            val ctx = object : android.content.ContextWrapper(null) {
                override fun getFilesDir(): java.io.File = java.io.File(tmpDir, "files").apply { mkdirs() }
                override fun getCacheDir(): java.io.File = java.io.File(tmpDir, "cache").apply { mkdirs() }
                override fun getSharedPreferences(name: String?, mode: Int): android.content.SharedPreferences? = null
            }
            val storage = LutStorageManager(ctx)
            val client = GitHubLutClient(ctx, storage, baseApiUrlOverride = base, rawBaseUrlOverride = base)

            // URL parser tests
            val blobRes = client.parsePastedUrl("https://github.com/demo/film-luts/blob/main/Film/KodakWarm.cube")
            assertTrue(blobRes.isSuccess)
            val direct = blobRes.getOrNull() as GitHubLutClient.ParsedUrlTarget.DirectFile
            assertEquals("KodakWarm.cube", direct.fileName)
            assertTrue(direct.downloadUrl.endsWith("/demo/film-luts/main/Film/KodakWarm.cube"))

            val repoUrl = client.parsePastedUrl("https://github.com/demo/film-luts")
            assertTrue(repoUrl.getOrNull() is GitHubLutClient.ParsedUrlTarget.GitHubRepository)

            // Search API test
            val searchRes = client.searchRepositories("film")
            assertTrue("Expected search success, got $searchRes", searchRes.isSuccess)
            val items = searchRes.getOrThrow()
            assertEquals(1, items.size)
            assertEquals("demo/film-luts", items[0].fullName)
            assertEquals("MIT", items[0].licence)
            assertEquals(42, client.rateLimit.remaining)

            // Tree API test (skips README.md and assets/icon.png; keeps .cube & hald .png!)
            val treeRes = client.fetchRepoTree("demo/film-luts", "main")
            assertTrue("Expected tree success, got $treeRes", treeRes.isSuccess)
            val files = treeRes.getOrThrow().second
            assertEquals(2, files.size)
            assertTrue(files.any { it.name == "KodakWarm.cube" })
            assertTrue(files.any { it.name == "FujiChrome_hald.png" })

            tmpDir.deleteRecursively()
        } finally {
            server.shutdown()
        }
    }
}
