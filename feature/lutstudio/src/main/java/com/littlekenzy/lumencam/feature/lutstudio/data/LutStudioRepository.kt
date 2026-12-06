package com.littlekenzy.lumencam.feature.lutstudio.data

import android.graphics.Bitmap
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.feature.lutstudio.data.db.CommunityRepoDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.CommunityRepoEntity
import com.littlekenzy.lumencam.feature.lutstudio.data.db.LutDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.LutEntity
import com.littlekenzy.lumencam.feature.lutstudio.data.db.TemplateDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.TemplateEntity
import com.littlekenzy.lumencam.feature.lutstudio.data.db.UsageEventDao
import com.littlekenzy.lumencam.feature.lutstudio.data.db.UsageEventEntity
import com.littlekenzy.lumencam.feature.lutstudio.domain.CommunityRepo
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutParseResult
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutType
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutParsers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for LUT Studio:
 *  - Imported LUT library + SHA-256 content-hash deduplication
 *  - 20 Built-in + User Look Templates
 *  - Weighted recency+frequency Usage Tracking (`Most Used` shelf)
 *  - Offline-capable Community repository index
 */
@Singleton
class LutStudioRepository @Inject constructor(
    private val lutDao: LutDao,
    private val templateDao: TemplateDao,
    private val usageDao: UsageEventDao,
    private val communityDao: CommunityRepoDao,
    val storage: LutStorageManager,
    val githubClient: GitHubLutClient,
) {
    private val cloudSync: TemplateCloudSyncProvider = NoOpTemplateCloudSyncProvider

    val luts: Flow<List<StoredLutItem>> = lutDao.observeAll().map { list -> list.map(::toStoredLut) }

    val templates: Flow<List<LookTemplate>> = templateDao.observeAll().map { list ->
        list.mapNotNull(::toTemplate)
    }

    val recentUsageEvents: Flow<List<UsageRanker.UsageRecord>> =
        usageDao.observeRecent(System.currentTimeMillis() - 90L * 86_400_000L).map { rows ->
            rows.map { r ->
                UsageRanker.UsageRecord(
                    itemId = r.itemId,
                    timestampMs = r.timestampMs,
                    weight = if (r.eventKind == "CAPTURE") 1.5 else 1.0,
                )
            }
        }

    val communityRepos: Flow<List<CommunityRepo>> = communityDao.observeAll().map { rows ->
        rows.map(::toCommunityRepo)
    }

    fun observeMostUsedTemplates(limit: Int = 6): Flow<List<LookTemplate>> =
        combine(templates, recentUsageEvents) { tpls, events ->
            UsageRanker.rankMostUsed(tpls, events, System.currentTimeMillis(), limit = limit)
        }

    /** Seeds the 20 built-in templates and bundled 13-repo curated community index once on startup. */
    suspend fun ensureSeeded() = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val entities = BuiltInTemplates.ALL_20.map { tpl ->
            TemplateEntity(
                id = tpl.id,
                name = tpl.name,
                category = tpl.category,
                isBuiltIn = true,
                isFavourite = tpl.isFavourite,
                isPinned = tpl.isPinned,
                pinnedOrder = tpl.pinnedOrder,
                applyOnLaunch = false,
                colourLabelHex = tpl.colourLabelHex,
                tagsCsv = tpl.tags.joinToString(","),
                payloadJson = TemplateJsonCodec.encode(tpl),
                usageCount = 0,
                lastUsedMs = 0L,
                createdAtMs = now,
                updatedAtMs = now,
            )
        }
        templateDao.insertAllIgnore(entities)

        if (communityDao.getCurated().isEmpty()) {
            val bundled = githubClient.loadBundledCuratedIndex()
            if (bundled.isNotEmpty()) {
                communityDao.upsertAll(bundled.map { toCommunityEntity(it, now) })
            }
        }
    }

    /** Returns an existing [StoredLutItem] if [contentHash] is already imported. */
    suspend fun findByHash(contentHash: String): StoredLutItem? = withContext(Dispatchers.IO) {
        lutDao.findByHash(contentHash)?.let(::toStoredLut)
    }

    /** Persists a parsed [LutData] into private storage & Room (skips if duplicate hash exists). */
    suspend fun saveImportedLut(
        lut: LutData,
        folder: String = lut.categoryHint.ifBlank { "Imported" },
        tags: List<String> = emptyList(),
        sceneReference: Bitmap? = null,
    ): Pair<StoredLutItem, Boolean> = withContext(Dispatchers.IO) {
        lutDao.findByHash(lut.contentHash)?.let { existing ->
            return@withContext toStoredLut(existing) to true
        }
        val id = "lut_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val (cubeFile, thumbFile) = storage.persistLut(id, lut, sceneReference)
        val now = System.currentTimeMillis()
        val entity = LutEntity(
            id = id,
            title = lut.title.ifBlank { "Untitled LUT" },
            filePath = cubeFile.absolutePath,
            thumbnailPath = thumbFile?.absolutePath,
            format = lut.format.name,
            lutType = lut.type.name,
            cubeSize = lut.size,
            inputSpace = lut.inputSpace.name,
            outputSpace = lut.outputSpace.name,
            author = lut.author,
            licence = lut.licence.ifBlank { "unknown" },
            sourceUrl = lut.sourceUrl,
            contentHash = lut.contentHash,
            folder = folder,
            tagsCsv = tags.joinToString(","),
            colourLabelHex = 0xFF5AC8FA,
            isFavourite = false,
            fileSizeBytes = cubeFile.length() + (thumbFile?.length() ?: 0L),
            importedAtMs = now,
            lastUsedMs = now,
            usageCount = 0,
        )
        lutDao.upsert(entity)
        toStoredLut(entity) to false
    }

    /** Loads the float cube data of a stored LUT from app-private storage. */
    suspend fun loadLutData(lutId: String): LutData? = withContext(Dispatchers.IO) {
        val entity = lutDao.getById(lutId) ?: return@withContext null
        val file = File(entity.filePath)
        if (!file.exists()) return@withContext null
        val parsed = FileInputStream(file).use { fis ->
            LutParsers.parseCube(file.name, fis, repair = true, sourceUrl = entity.sourceUrl)
        }
        (parsed as? LutParseResult.Success)?.lut?.copy(
            title = entity.title,
            inputSpace = ColorSpaceProfile.fromToken(entity.inputSpace),
            outputSpace = ColorSpaceProfile.fromToken(entity.outputSpace),
            author = entity.author,
            licence = entity.licence,
            sourceUrl = entity.sourceUrl,
            contentHash = entity.contentHash,
        )
    }

    suspend fun deleteLut(lutId: String) = withContext(Dispatchers.IO) {
        lutDao.deleteById(lutId)
        storage.deleteLutFiles(lutId)
    }

    suspend fun toggleLutFavourite(lutId: String, fav: Boolean) = withContext(Dispatchers.IO) {
        lutDao.setFavourite(lutId, fav)
    }

    suspend fun updateLutMetadata(
        lutId: String,
        title: String,
        folder: String,
        tags: List<String>,
        inputSpace: ColorSpaceProfile,
        colourLabelHex: Long,
    ) = withContext(Dispatchers.IO) {
        lutDao.updateMetadata(
            id = lutId,
            title = title.trim().ifBlank { "Untitled LUT" },
            folder = folder.trim().ifBlank { "Imported" },
            tagsCsv = tags.map { it.trim() }.filter { it.isNotEmpty() }.joinToString(","),
            inputSpace = inputSpace.name,
            colourLabelHex = colourLabelHex,
        )
    }

    suspend fun deleteUnusedLutsOlderThanDays(days: Int = 90): Int = withContext(Dispatchers.IO) {
        val cutoff = System.currentTimeMillis() - days.toLong() * 86_400_000L
        val stale = lutDao.findUnusedSince(cutoff)
        stale.forEach { e ->
            lutDao.deleteById(e.id)
            storage.deleteLutFiles(e.id)
        }
        stale.size
    }

    // ---- Templates ----

    suspend fun saveTemplate(template: LookTemplate): LookTemplate = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (template.applyOnLaunch) templateDao.clearApplyOnLaunch()
        val id = template.id.ifBlank { "tpl_${UUID.randomUUID().toString().replace("-", "").take(10)}" }
        val normalized = template.copy(id = id, updatedAtMs = now, createdAtMs = if (template.createdAtMs == 0L) now else template.createdAtMs)
        templateDao.upsert(
            TemplateEntity(
                id = normalized.id,
                name = normalized.name,
                category = normalized.category,
                isBuiltIn = normalized.isBuiltIn,
                isFavourite = normalized.isFavourite,
                isPinned = normalized.isPinned,
                pinnedOrder = normalized.pinnedOrder,
                applyOnLaunch = normalized.applyOnLaunch,
                colourLabelHex = normalized.colourLabelHex,
                tagsCsv = normalized.tags.joinToString(","),
                payloadJson = TemplateJsonCodec.encode(normalized),
                usageCount = normalized.usageCount,
                lastUsedMs = normalized.lastUsedMs,
                createdAtMs = normalized.createdAtMs,
                updatedAtMs = now,
            ),
        )
        normalized
    }

    suspend fun duplicateTemplate(template: LookTemplate): LookTemplate {
        val copy = template.copy(
            id = "tpl_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            name = "${template.name} Copy",
            isBuiltIn = false,
            applyOnLaunch = false,
            isPinned = false,
        )
        return saveTemplate(copy)
    }

    suspend fun deleteUserTemplate(id: String) = withContext(Dispatchers.IO) {
        templateDao.deleteUserTemplate(id)
    }

    suspend fun toggleTemplatePin(id: String, pinned: Boolean) = withContext(Dispatchers.IO) {
        templateDao.setPinned(id, pinned, if (pinned) (System.currentTimeMillis() / 1000L).toInt() else 0)
    }

    suspend fun toggleTemplateFavourite(id: String, fav: Boolean) = withContext(Dispatchers.IO) {
        templateDao.setFavourite(id, fav)
    }

    suspend fun getLaunchTemplate(): LookTemplate? = withContext(Dispatchers.IO) {
        templateDao.getApplyOnLaunch()?.let(::toTemplate)
    }

    /** Records an apply or capture usage event locally (zero telemetry, respects user toggle). */
    suspend fun recordUsage(itemId: String, isTemplate: Boolean, isCapture: Boolean) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        usageDao.insert(
            UsageEventEntity(
                itemId = itemId,
                itemKind = if (isTemplate) "TEMPLATE" else "LUT",
                eventKind = if (isCapture) "CAPTURE" else "APPLY",
                timestampMs = now,
            ),
        )
        if (isTemplate) templateDao.incrementUsage(itemId, now)
        else lutDao.incrementUsage(itemId, now)
    }

    suspend fun resetUsageStats() = withContext(Dispatchers.IO) {
        usageDao.clearAll()
        templateDao.resetAllUsageCounts()
    }

    /** Exports all templates as a single `.lmlut` backup zip bundle (and notifies optional sync hook). */
    suspend fun exportAllTemplatesBackupBundle(allTemplates: List<LookTemplate>): ByteArray = withContext(Dispatchers.IO) {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            allTemplates.forEach { tpl ->
                val safeName = tpl.name.replace(Regex("[^A-Za-z0-9._-]"), "_")
                zos.putNextEntry(ZipEntry("templates/${safeName}_${tpl.id}.json"))
                zos.write(TemplateJsonCodec.encode(tpl).toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        val bytes = baos.toByteArray()
        runCatching { cloudSync.pushTemplates(bytes) }
        bytes
    }

    suspend fun saveCommunityRepos(repos: List<CommunityRepo>) = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        communityDao.upsertAll(repos.map { toCommunityEntity(it, now) })
    }

    // ---- Mappers ----

    private fun toStoredLut(e: LutEntity): StoredLutItem = StoredLutItem(
        id = e.id,
        title = e.title,
        filePath = e.filePath,
        thumbnailPath = e.thumbnailPath,
        format = runCatching { LutFormat.valueOf(e.format) }.getOrDefault(LutFormat.CUBE),
        type = runCatching { LutType.valueOf(e.lutType) }.getOrDefault(LutType.LUT_3D),
        size = e.cubeSize,
        inputSpace = ColorSpaceProfile.fromToken(e.inputSpace),
        outputSpace = ColorSpaceProfile.fromToken(e.outputSpace),
        author = e.author,
        licence = e.licence,
        sourceUrl = e.sourceUrl,
        contentHash = e.contentHash,
        folder = e.folder,
        tags = e.tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() },
        colourLabelHex = e.colourLabelHex,
        isFavourite = e.isFavourite,
        fileSizeBytes = e.fileSizeBytes,
        importedAtMs = e.importedAtMs,
        lastUsedMs = e.lastUsedMs,
        usageCount = e.usageCount,
    )

    private fun toTemplate(e: TemplateEntity): LookTemplate? = TemplateJsonCodec.decode(e.payloadJson)?.copy(
        id = e.id,
        name = e.name,
        category = e.category,
        isBuiltIn = e.isBuiltIn,
        isFavourite = e.isFavourite,
        isPinned = e.isPinned,
        pinnedOrder = e.pinnedOrder,
        applyOnLaunch = e.applyOnLaunch,
        colourLabelHex = e.colourLabelHex,
        usageCount = e.usageCount,
        lastUsedMs = e.lastUsedMs,
        createdAtMs = e.createdAtMs,
        updatedAtMs = e.updatedAtMs,
    )

    private fun toCommunityRepo(e: CommunityRepoEntity): CommunityRepo = CommunityRepo(
        id = e.id,
        name = e.name,
        fullName = e.fullName,
        author = e.author,
        description = e.description,
        htmlUrl = e.htmlUrl,
        defaultBranch = e.defaultBranch,
        licence = e.licence,
        stars = e.stars,
        lutCount = e.lutCount,
        formats = e.formatsCsv.split(',').filter { it.isNotBlank() },
        tags = e.tagsCsv.split(',').filter { it.isNotBlank() },
        lutRootPath = e.lutRootPath,
        samplePaths = runCatching {
            val a = JSONArray(e.samplePathsJson)
            (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList()),
        isCurated = e.isCurated,
        updatedAt = e.updatedAt,
    )

    private fun toCommunityEntity(r: CommunityRepo, now: Long): CommunityRepoEntity = CommunityRepoEntity(
        id = r.id,
        name = r.name,
        fullName = r.fullName,
        author = r.author,
        description = r.description,
        htmlUrl = r.htmlUrl,
        defaultBranch = r.defaultBranch,
        licence = r.licence,
        stars = r.stars,
        lutCount = r.lutCount,
        formatsCsv = r.formats.joinToString(","),
        tagsCsv = r.tags.joinToString(","),
        lutRootPath = r.lutRootPath,
        samplePathsJson = JSONArray(r.samplePaths).toString(),
        isCurated = r.isCurated,
        updatedAt = r.updatedAt,
        cachedAtMs = now,
    )
}
