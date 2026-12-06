package com.littlekenzy.lumencam.feature.lutstudio.domain

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.HdrLutMode
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.LutInterpolationMode
import com.littlekenzy.lumencam.domain.model.LutPrecisionMode
import com.littlekenzy.lumencam.domain.model.StabilizationMode
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.lutstudio.data.GitHubLutClient
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStudioRepository
import com.littlekenzy.lumencam.feature.lutstudio.data.TemplateJsonCodec
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutEvaluator
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutParsers
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutThumbnailAndScopes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import javax.inject.Inject
import javax.inject.Singleton

/** Bridge staging incoming share/drag-drop LUT files & live camera frame into LUT Studio UI. */
@Singleton
class LutStudioSessionBridge @Inject constructor() {
    data class PendingImport(
        val uris: List<String> = emptyList(),
        val pastedUrl: String? = null,
        val initialTab: String = "HOME", // HOME, IMPORTER, BUILDER, COMMUNITY
    )

    private val _pending = MutableStateFlow<PendingImport?>(null)
    val pending: StateFlow<PendingImport?> = _pending.asStateFlow()

    @Volatile
    var latestSceneFrame: Bitmap? = null

    fun stageImport(uris: List<String>, pastedUrl: String? = null, initialTab: String = "IMPORTER") {
        _pending.value = PendingImport(uris, pastedUrl, initialTab)
    }

    fun consume(): PendingImport? {
        val p = _pending.value
        _pending.value = null
        return p
    }
}

/** Staged file candidate previewed on the Importer screen before final confirmation. */
data class StagedImportCandidate(
    val id: String,
    val fileName: String,
    val categoryFolder: String,
    val result: LutParseResult,
    val alreadyInLibrary: Boolean = false,
    val selected: Boolean = result is LutParseResult.Success && !alreadyInLibrary,
    val overrideInputSpace: ColorSpaceProfile? = null,
    val thumbnail: Bitmap? = null,
)

class ParseLutUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: LutStudioRepository,
) {
    suspend fun parseUri(uri: Uri, repair: Boolean = false, sourceUrl: String = ""): List<StagedImportCandidate> =
        withContext(Dispatchers.IO) {
            val (name, size) = repo.storage.queryDisplayNameAndSize(uri)
            val ext = name.substringAfterLast('.', "").lowercase()
            val out = mutableListOf<StagedImportCandidate>()
            context.contentResolver.openInputStream(uri)?.use { stream ->
                if (ext == "zip") {
                    val (entries, err) = LutParsers.parseZipPack(name, stream, repair = repair, sourceUrl = sourceUrl)
                    if (err != null && entries.isEmpty()) {
                        out += StagedImportCandidate(
                            id = "${uri}_err", fileName = name, categoryFolder = "Imported",
                            result = LutParseResult.Malformed(name, err), selected = false,
                        )
                    } else {
                        entries.forEachIndexed { i, e ->
                            val dup = (e.result as? LutParseResult.Success)?.lut?.let { repo.findByHash(it.contentHash) != null } ?: false
                            out += StagedImportCandidate(
                                id = "${uri}_$i", fileName = e.relativePath.substringAfterLast('/'),
                                categoryFolder = e.categoryFolder, result = e.result,
                                alreadyInLibrary = dup,
                                selected = e.result is LutParseResult.Success && !dup,
                            )
                        }
                    }
                } else {
                    val res = LutParsers.parseSingle(name, stream, fileSizeBytes = size, repair = repair, sourceUrl = sourceUrl)
                    val dup = (res as? LutParseResult.Success)?.lut?.let { repo.findByHash(it.contentHash) != null } ?: false
                    out += StagedImportCandidate(
                        id = uri.toString(), fileName = name, categoryFolder = "Imported",
                        result = res, alreadyInLibrary = dup,
                        selected = res is LutParseResult.Success && !dup,
                    )
                }
            } ?: run {
                out += StagedImportCandidate(
                    id = uri.toString(), fileName = name, categoryFolder = "Imported",
                    result = LutParseResult.Malformed(name, "Could not open file stream."), selected = false,
                )
            }
            out
        }

    suspend fun parseFile(file: File, repair: Boolean = false, sourceUrl: String = ""): List<StagedImportCandidate> =
        withContext(Dispatchers.IO) {
            val ext = file.extension.lowercase()
            val out = mutableListOf<StagedImportCandidate>()
            FileInputStream(file).use { stream ->
                if (ext == "zip") {
                    val (entries, err) = LutParsers.parseZipPack(file.name, stream, repair = repair, sourceUrl = sourceUrl)
                    if (err != null && entries.isEmpty()) {
                        out += StagedImportCandidate(file.absolutePath, file.name, "Imported", LutParseResult.Malformed(file.name, err), selected = false)
                    } else {
                        entries.forEachIndexed { i, e ->
                            val dup = (e.result as? LutParseResult.Success)?.lut?.let { repo.findByHash(it.contentHash) != null } ?: false
                            out += StagedImportCandidate(
                                id = "${file.absolutePath}_$i", fileName = e.relativePath.substringAfterLast('/'),
                                categoryFolder = e.categoryFolder, result = e.result,
                                alreadyInLibrary = dup, selected = e.result is LutParseResult.Success && !dup,
                            )
                        }
                    }
                } else {
                    val res = LutParsers.parseSingle(file.name, stream, fileSizeBytes = file.length(), repair = repair, sourceUrl = sourceUrl)
                    val dup = (res as? LutParseResult.Success)?.lut?.let { repo.findByHash(it.contentHash) != null } ?: false
                    out += StagedImportCandidate(
                        id = file.absolutePath, fileName = file.name, categoryFolder = "Imported",
                        result = res, alreadyInLibrary = dup, selected = res is LutParseResult.Success && !dup,
                    )
                }
            }
            out
        }
}

class ImportLutUseCase @Inject constructor(
    private val repo: LutStudioRepository,
    private val bridge: LutStudioSessionBridge,
) {
    data class ImportSummary(val importedCount: Int, val duplicateCount: Int, val templatesImported: Int)

    suspend operator fun invoke(candidates: List<StagedImportCandidate>): ImportSummary {
        var imported = 0; var dups = 0; var tpls = 0
        for (c in candidates) {
            if (!c.selected) continue
            val ok = c.result as? LutParseResult.Success ?: continue
            val finalLut = if (c.overrideInputSpace != null) ok.lut.copy(inputSpace = c.overrideInputSpace) else ok.lut
            val (_, isDup) = repo.saveImportedLut(finalLut, folder = c.categoryFolder, sceneReference = bridge.latestSceneFrame)
            if (isDup) dups++ else imported++
            ok.embeddedTemplateJson?.let { json ->
                TemplateJsonCodec.decode(json)?.let { tpl ->
                    repo.saveTemplate(tpl.copy(isBuiltIn = false))
                    tpls++
                }
            }
        }
        return ImportSummary(imported, dups, tpls)
    }
}

class BakeLookUseCase @Inject constructor(
    private val repo: LutStudioRepository,
) {
    suspend operator fun invoke(
        template: LookTemplate,
        targetSize: Int = 33,
        intendedInputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
        author: String = template.author,
        description: String = template.description,
        licence: String = template.licence,
    ): LutData = withContext(Dispatchers.Default) {
        val stacked = template.lutStack.filter { it.enabled }.mapNotNull { entry ->
            repo.loadLutData(entry.lutId)?.let { it to entry.intensity }
        }
        LutEvaluator.bakeLook(
            title = template.name,
            adjustments = template.adjustments,
            toneCurve = template.toneCurve,
            stackedLuts = stacked,
            hueSatWeights = template.hueSatWeights,
            skinToneProtect = template.skinToneProtect,
            targetSize = targetSize,
            intendedInputSpace = intendedInputSpace,
            author = author,
            description = description,
            licence = licence,
        )
    }
}

class ExportLutUseCase @Inject constructor(
    private val repo: LutStudioRepository,
    private val bridge: LutStudioSessionBridge,
) {
    enum class Destination { PUBLIC_FOLDER, SHARE_FILE, SAF_URI }

    data class Request(
        val lut: LutData,
        val format: LutFormat,
        val cubeSize: Int = 33,
        val haldLevel: Int = 8,
        val templateForPackage: LookTemplate? = null,
        val destination: Destination = Destination.PUBLIC_FOLDER,
        val safUri: Uri? = null,
    )

    suspend operator fun invoke(req: Request): Result<String> = withContext(Dispatchers.IO) {
        val licCat = LicenceClassifier.classify(req.lut.licence)
        if (!licCat.allowsRedistribution && req.lut.sourceUrl.isNotBlank()) {
            return@withContext Result.failure(
                SecurityException("Export blocked: '${req.lut.title}' has licence '${req.lut.licence}' which does not permit redistribution."),
            )
        }
        val safeBase = req.lut.title.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "LumenCam_Look" }
        val ext = req.format.extension
        val fileName = "$safeBase.$ext"
        val mime = when (req.format) {
            LutFormat.HALD_PNG, LutFormat.STRIP_PNG -> "image/png"
            LutFormat.LUMEN_PACKAGE -> "application/zip"
            else -> "text/plain"
        }
        val lookJson = req.templateForPackage?.let(TemplateJsonCodec::encode)
        val thumb = if (req.format == LutFormat.LUMEN_PACKAGE) repo.storage.renderThumbBytes(req.lut, bridge.latestSceneFrame) else null

        when (req.destination) {
            Destination.SAF_URI -> {
                val uri = req.safUri ?: return@withContext Result.failure(IllegalArgumentException("No SAF destination selected."))
                repo.storage.writeExportToUri(uri, req.lut, req.format, req.cubeSize, req.haldLevel, lookJson, thumb)
                    .map { uri.toString() }
            }
            Destination.SHARE_FILE -> runCatching {
                repo.storage.writeExportToShareCache(fileName, req.lut, req.format, req.cubeSize, req.haldLevel, lookJson, thumb).absolutePath
            }
            Destination.PUBLIC_FOLDER -> repo.storage.writeExportToPublicFolder(
                fileName, mime, req.lut, req.format, req.cubeSize, req.haldLevel, lookJson, thumb,
            )
        }
    }
}

class TrackUsageUseCase @Inject constructor(
    private val repo: LutStudioRepository,
    private val settingsRepo: SettingsRepository,
) {
    suspend operator fun invoke(itemId: String, isTemplate: Boolean, isCapture: Boolean = false) {
        val settings = settingsRepo.settings.first()
        if (!settings.lutMostUsedEnabled) return
        repo.recordUsage(itemId, isTemplate = isTemplate, isCapture = isCapture)
    }
}

/**
 * Applies a [LookTemplate] or a single [StoredLutItem] to the live camera pipeline,
 * respecting [TemplateApplyScope], tier precision caps, and returning a crisp summary
 * string for the glass toast (Section 9).
 */
class ApplyLookUseCase @Inject constructor(
    private val repo: LutStudioRepository,
    private val settingsRepo: SettingsRepository,
    private val trackUsage: TrackUsageUseCase,
) {
    data class ApplySummary(val summaryText: String, val downsampleNote: String? = null)

    suspend fun applyTemplate(template: LookTemplate, tier: DeviceTier): ApplySummary = withContext(Dispatchers.Default) {
        val settings = settingsRepo.settings.first()
        val limits = LutTierLimits.forTier(tier)
        val interpPref = LutInterpolationMode.fromToken(settings.lutInterpolationMode)
        val precPref = LutPrecisionMode.fromToken(settings.lutPrecisionMode)
        val hdrLutPref = HdrLutMode.fromToken(settings.lutHdrMode)

        val forceTetra = when (interpPref) {
            LutInterpolationMode.TETRAHEDRAL -> true
            LutInterpolationMode.TRILINEAR -> false
            LutInterpolationMode.AUTO -> null
        }
        val forceF16 = when (precPref) {
            LutPrecisionMode.FLOAT16 -> true
            LutPrecisionMode.UINT8_DITHER -> false
            LutPrecisionMode.AUTO -> null
        }

        // Load & combine custom LUT stack if present (capped by device tier)
        var downsampleNote: String? = null
        val activeLayers = template.lutStack.filter { it.enabled }.take(limits.maxStackedLuts)
        if (activeLayers.isNotEmpty()) {
            val loaded = activeLayers.mapNotNull { entry ->
                repo.loadLutData(entry.lutId)?.let { it to entry.intensity }
            }
            if (loaded.isNotEmpty()) {
                val combined = if (loaded.size == 1 && loaded[0].second >= 0.999f) {
                    loaded[0].first
                } else {
                    LutEvaluator.combineStack(loaded, targetSize = limits.maxCubeSize.coerceAtMost(33))
                }
                val (payload, note) = LutThumbnailAndScopes.buildPayload(
                    id = template.id,
                    lut = combined,
                    tier = tier,
                    intensity = template.lutIntensity,
                    hdrMode = template.hdrLutMode,
                    hdrActive = template.hdrMode != "OFF" || settings.hdrEnabled,
                    forceTetrahedral = forceTetra,
                    forceFloat16 = forceF16,
                    template = template,
                )
                downsampleNote = note
                ActiveLut3DRegistry.set(payload)
            } else {
                ActiveLut3DRegistry.clear()
            }
        } else {
            // Even without custom .cube stack, push Look Builder cinematic params if any are active
            val hasCineFx = template.halation > 0f || template.bloom > 0f || template.chromaticAberration > 0f ||
                template.edgeSoftness > 0f || template.letterbox != LetterboxPreset.OFF ||
                template.hueSatWeights.any { kotlin.math.abs(it) > 1e-4f } || !template.bakeLutIntoVideo
            if (hasCineFx) {
                val idLut = LutEvaluator.identity3D(17, template.name)
                val (payload, _) = LutThumbnailAndScopes.buildPayload(
                    id = template.id,
                    lut = idLut,
                    tier = tier,
                    intensity = 0f,
                    hdrMode = hdrLutPref,
                    hdrActive = template.hdrMode != "OFF",
                    forceTetrahedral = forceTetra,
                    forceFloat16 = forceF16,
                    template = template,
                )
                ActiveLut3DRegistry.set(payload)
            } else {
                ActiveLut3DRegistry.clear()
            }
        }

        // Persist camera & look settings according to applyScope
        val changes = mutableListOf<String>()
        changes += template.name
        settingsRepo.update { cur ->
            var next = cur.copy(
                lastFilterId = FilterPreset.byId(template.builtInFilterId).id,
                filterIntensity = template.lutIntensity,
                lookAdjustments = template.adjustments.copy(
                    vignette = maxOf(template.adjustments.vignette, template.vignette),
                    grain = maxOf(template.adjustments.grain, template.filmGrain),
                    sharpen = maxOf(template.adjustments.sharpen, template.sharpness),
                ),
                toneCurve = template.toneCurve,
                activeLutStudioTemplateId = template.id,
                activeLutStudioName = template.name,
                lutBakeIntoVideo = template.bakeLutIntoVideo,
            )
            if (template.applyScope == TemplateApplyScope.COLOUR_AND_QUALITY || template.applyScope == TemplateApplyScope.EVERYTHING) {
                val stab = runCatching { StabilizationMode.valueOf(template.stabilization) }.getOrDefault(cur.stabilization)
                next = next.copy(
                    jpegQuality = template.photoQuality.coerceIn(50, 100),
                    videoResolution = template.videoResolution,
                    videoFps = template.videoFps,
                    stabilization = stab,
                    aspectRatio = template.aspectRatio,
                    livePhoto = template.livePhoto,
                    saveRawWithJpeg = template.photoFormat.contains("RAW"),
                )
                changes += "${template.videoResolution.label} ${template.videoFps}p"
            }
            if (template.applyScope == TemplateApplyScope.EVERYTHING) {
                val hdrOn = template.hdrMode != "OFF"
                next = next.copy(hdrEnabled = hdrOn)
                if (hdrOn) changes += "HDR"
                if (template.letterbox != LetterboxPreset.OFF) changes += template.letterbox.label
                if (!template.bakeLutIntoVideo) changes += "Preview-only LUT"
            }
            next
        }
        trackUsage(template.id, isTemplate = true)
        ApplySummary(changes.joinToString(" · "), downsampleNote)
    }

    suspend fun applySingleLut(item: StoredLutItem, tier: DeviceTier, intensityOverride: Float? = null): ApplySummary =
        withContext(Dispatchers.Default) {
            val settings = settingsRepo.settings.first()
            val lut = repo.loadLutData(item.id)
                ?: return@withContext ApplySummary("LUT file missing on storage")
            val intensity = intensityOverride ?: settings.lutDefaultIntensity
            val (payload, note) = LutThumbnailAndScopes.buildPayload(
                id = item.id,
                lut = lut,
                tier = tier,
                intensity = intensity,
                hdrMode = HdrLutMode.fromToken(settings.lutHdrMode),
                hdrActive = settings.hdrEnabled,
            )
            ActiveLut3DRegistry.set(payload)
            settingsRepo.update {
                it.copy(
                    lastFilterId = FilterPreset.ORIGINAL.id,
                    filterIntensity = intensity,
                    activeLutStudioTemplateId = item.id,
                    activeLutStudioName = item.title,
                )
            }
            trackUsage(item.id, isTemplate = false)
            ApplySummary("${item.title} · ${(intensity * 100).toInt()}%", note)
        }
}

class FetchCommunityIndexUseCase @Inject constructor(
    private val repo: LutStudioRepository,
) {
    suspend fun loadCurated(): List<CommunityRepo> {
        repo.ensureSeeded()
        return repo.githubClient.loadBundledCuratedIndex().also { list ->
            if (list.isNotEmpty()) repo.saveCommunityRepos(list)
        }
    }

    suspend fun searchGitHub(query: String): Result<List<CommunityRepo>> =
        repo.githubClient.searchRepositories(query).onSuccess { list ->
            if (list.isNotEmpty()) repo.saveCommunityRepos(list)
        }
}

class DownloadLutPackUseCase @Inject constructor(
    private val repo: LutStudioRepository,
    private val parseLut: ParseLutUseCase,
) {
    suspend fun downloadSingleFile(
        file: GitHubTreeFile,
        repoLicence: String,
        author: String,
        sourceHtmlUrl: String,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<List<StagedImportCandidate>> {
        val dest = File(repo.storage.cacheDir, "downloads/${file.name.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
        val downloaded = repo.githubClient.downloadFile(
            url = file.downloadUrl,
            destFile = dest,
            enforceGitHubAllowlist = true,
            isCancelled = isCancelled,
            onProgress = onProgress,
        ).getOrElse { return Result.failure(it) }
        val candidates = parseLut.parseFile(downloaded, sourceUrl = sourceHtmlUrl).map { c ->
            val r = c.result
            if (r is LutParseResult.Success) {
                c.copy(
                    result = r.copy(
                        lut = r.lut.copy(
                            licence = if (r.lut.licence == "unknown") repoLicence else r.lut.licence,
                            author = r.lut.author.ifBlank { author },
                            sourceUrl = sourceHtmlUrl,
                        ),
                    ),
                )
            } else c
        }
        return Result.success(candidates)
    }

    suspend fun downloadFullRepoZip(
        communityRepo: CommunityRepo,
        isCancelled: () -> Boolean = { false },
        onProgress: (Long, Long) -> Unit = { _, _ -> },
    ): Result<List<StagedImportCandidate>> {
        val dest = File(repo.storage.cacheDir, "downloads/${communityRepo.fullName.replace('/', '_')}.zip")
        val zipFile = repo.githubClient.downloadRepoZipball(
            fullName = communityRepo.fullName,
            branch = communityRepo.defaultBranch,
            destZip = dest,
            isCancelled = isCancelled,
            onProgress = onProgress,
        ).getOrElse { return Result.failure(it) }
        val candidates = parseLut.parseFile(zipFile, sourceUrl = communityRepo.htmlUrl).map { c ->
            val r = c.result
            if (r is LutParseResult.Success) {
                c.copy(
                    result = r.copy(
                        lut = r.lut.copy(
                            licence = if (r.lut.licence == "unknown") communityRepo.licence else r.lut.licence,
                            author = r.lut.author.ifBlank { communityRepo.author },
                            sourceUrl = communityRepo.htmlUrl,
                        ),
                    ),
                )
            } else c
        }
        return Result.success(candidates)
    }
}
