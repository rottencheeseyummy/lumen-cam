package com.littlekenzy.lumencam.feature.lutstudio.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.HdrLutMode
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.lutstudio.data.BuiltInTemplates
import com.littlekenzy.lumencam.feature.lutstudio.data.GitHubLutClient
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStorageStats
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStudioRepository
import com.littlekenzy.lumencam.feature.lutstudio.domain.ApplyLookUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.BakeLookUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.ColourStyleStarter
import com.littlekenzy.lumencam.feature.lutstudio.domain.CommunityRepo
import com.littlekenzy.lumencam.feature.lutstudio.domain.DownloadLutPackUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.ExportLutUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.FetchCommunityIndexUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.GitHubRateLimitInfo
import com.littlekenzy.lumencam.feature.lutstudio.domain.GitHubTreeFile
import com.littlekenzy.lumencam.feature.lutstudio.domain.ImportLutUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookBuilderTab
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutParseResult
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutStackEntry
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutStudioSessionBridge
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutTierLimits
import com.littlekenzy.lumencam.feature.lutstudio.domain.ParseLutUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.ScopeMode
import com.littlekenzy.lumencam.feature.lutstudio.domain.StagedImportCandidate
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutEvaluator
import com.littlekenzy.lumencam.feature.lutstudio.engine.LutThumbnailAndScopes
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

enum class StudioDestination(val label: String) {
    LIBRARY("Library"),
    BUILDER("Look Builder"),
    IMPORTER("Import"),
    EXPORTER("Export"),
    COMMUNITY("Community"),
}

enum class LibrarySort(val label: String) {
    MOST_USED("Most Used"),
    RECENT("Recent"),
    NAME("Name"),
    SIZE("Size"),
}

data class LutStudioUiState(
    val destination: StudioDestination = StudioDestination.LIBRARY,
    val tier: DeviceTier = DeviceTier.MID,
    val luts: List<StoredLutItem> = emptyList(),
    val templates: List<LookTemplate> = emptyList(),
    val mostUsedTemplates: List<LookTemplate> = emptyList(),
    val storageStats: LutStorageStats = LutStorageStats(0, 0, 0, 0),
    // Library filtering & bulk actions
    val searchQuery: String = "",
    val selectedFolder: String = "All",
    val favouritesOnly: Boolean = false,
    val sortMode: LibrarySort = LibrarySort.MOST_USED,
    val bulkSelectedLutIds: Set<String> = emptySet(),
    val detailsLut: StoredLutItem? = null,
    // Importer
    val stagedCandidates: List<StagedImportCandidate> = emptyList(),
    val importUrlText: String = "",
    val importingBusy: Boolean = false,
    // Look Builder
    val builderTemplate: LookTemplate = BuiltInTemplates.ALL_20.first(),
    val compareTemplateB: LookTemplate? = null,
    val showingTemplateB: Boolean = false,
    val builderTab: LookBuilderTab = LookBuilderTab.COLOUR,
    val splitViewEnabled: Boolean = false,
    val splitViewRatio: Float = 0.5f,
    val holdOriginal: Boolean = false,
    val scopeMode: ScopeMode = ScopeMode.HISTOGRAM,
    val previewBitmap: Bitmap? = null,
    val rawPreviewBitmap: Bitmap? = null,
    val scopeTelemetry: LutThumbnailAndScopes.ScopeTelemetry? = null,
    // Exporter & Bake Look
    val exportSourceLutId: String? = null, // null = Bake current Look Builder
    val exportFormat: LutFormat = LutFormat.CUBE,
    val exportCubeSize: Int = 33,
    val exportHaldLevel: Int = 8,
    val exportInputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val exportAuthor: String = "LumenCam User",
    val exportDescription: String = "",
    val exportLicence: String = "CC0-1.0",
    val exportingBusy: Boolean = false,
    // Community Browser
    val communityEnabled: Boolean = true,
    val communityRepos: List<CommunityRepo> = emptyList(),
    val communitySearchQuery: String = "",
    val communityPasteUrl: String = "",
    val communityBusy: Boolean = false,
    val communityError: String? = null,
    val rateLimitInfo: GitHubRateLimitInfo = GitHubRateLimitInfo(),
    val openedRepo: CommunityRepo? = null,
    val openedRepoFiles: List<GitHubTreeFile> = emptyList(),
    val pendingLicenceConfirmRepo: CommunityRepo? = null,
    val pendingLicenceConfirmFile: GitHubTreeFile? = null,
    val downloadProgressLabel: String? = null,
    val downloadProgressFraction: Float = 0f,
    // One-shot UI message / toast
    val toastMessage: String? = null,
)

@HiltViewModel
class LutStudioViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repo: LutStudioRepository,
    private val settingsRepo: SettingsRepository,
    private val profileRepo: DeviceProfileRepository,
    private val bridge: LutStudioSessionBridge,
    private val parseLut: ParseLutUseCase,
    private val importLut: ImportLutUseCase,
    private val bakeLook: BakeLookUseCase,
    private val exportLut: ExportLutUseCase,
    private val applyLook: ApplyLookUseCase,
    private val fetchCommunity: FetchCommunityIndexUseCase,
    private val downloadPack: DownloadLutPackUseCase,
) : ViewModel() {

    private val _state = MutableStateFlow(LutStudioUiState())
    val state: StateFlow<LutStudioUiState> = _state.asStateFlow()

    private val downloadCancelled = AtomicBoolean(false)
    private var previewJob: Job? = null
    private var downloadJob: Job? = null
    private val referenceBaseBitmap: Bitmap by lazy {
        bridge.latestSceneFrame?.let { Bitmap.createScaledBitmap(it, 320, 200, true) }
            ?: LutThumbnailAndScopes.createReferenceSceneBitmap(320, 200)
    }

    init {
        viewModelScope.launch {
            repo.ensureSeeded()
            val profile = runCatching { profileRepo.profile() }.getOrNull()
            val settings = settingsRepo.settings.first()
            val tier = settings.tierOverride ?: profile?.detectedTier ?: DeviceTier.MID
            _state.update {
                it.copy(
                    tier = tier,
                    communityEnabled = settings.lutCommunityEnabled,
                    exportFormat = runCatching { LutFormat.valueOf(settings.lutDefaultExportFormat) }.getOrDefault(LutFormat.CUBE),
                    exportCubeSize = settings.lutDefaultExportCubeSize,
                    rawPreviewBitmap = referenceBaseBitmap,
                )
            }
            refreshStorageStats()
            renderBuilderPreview()

            // Optional watch folder auto-import on launch
            if (settings.lutWatchFolderEnabled) scanWatchFolder(silent = true)

            // Consume any staged share/drag-drop intent
            bridge.consume()?.let { pending ->
                when (pending.initialTab) {
                    "BUILDER" -> _state.update { it.copy(destination = StudioDestination.BUILDER) }
                    "COMMUNITY" -> _state.update { it.copy(destination = StudioDestination.COMMUNITY) }
                    "IMPORTER" -> _state.update { it.copy(destination = StudioDestination.IMPORTER) }
                }
                if (pending.uris.isNotEmpty()) stageUris(pending.uris.map(Uri::parse))
                if (!pending.pastedUrl.isNullOrBlank()) {
                    _state.update { it.copy(importUrlText = pending.pastedUrl, destination = StudioDestination.IMPORTER) }
                    importFromUrl(pending.pastedUrl)
                }
            }
        }

        viewModelScope.launch {
            combine(
                repo.luts,
                repo.templates,
                repo.observeMostUsedTemplates(8),
                repo.communityRepos,
                settingsRepo.settings,
            ) { luts, tpls, mostUsed, community, settings ->
                Tuple5(luts, tpls, mostUsed.take(settings.lutMostUsedShelfSize.coerceIn(4, 8)), community, settings)
            }.collect { (luts, tpls, mostUsed, community, settings) ->
                _state.update {
                    it.copy(
                        luts = luts,
                        templates = tpls,
                        mostUsedTemplates = mostUsed,
                        communityRepos = community,
                        communityEnabled = settings.lutCommunityEnabled,
                        rateLimitInfo = repo.githubClient.rateLimit,
                    )
                }
            }
        }
    }

    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    fun setDestination(dest: StudioDestination) = _state.update { it.copy(destination = dest) }
    fun consumeToast() = _state.update { it.copy(toastMessage = null) }
    private fun showToast(msg: String) = _state.update { it.copy(toastMessage = msg) }

    // ------------------------------------------------------------------ Library & Storage

    fun setSearchQuery(q: String) = _state.update { it.copy(searchQuery = q) }
    fun setSelectedFolder(folder: String) = _state.update { it.copy(selectedFolder = folder) }
    fun toggleFavouritesOnly() = _state.update { it.copy(favouritesOnly = !it.favouritesOnly) }
    fun setSortMode(sort: LibrarySort) = _state.update { it.copy(sortMode = sort) }
    fun openDetails(item: StoredLutItem?) = _state.update { it.copy(detailsLut = item) }

    fun toggleBulkSelect(lutId: String) = _state.update { st ->
        val next = if (lutId in st.bulkSelectedLutIds) st.bulkSelectedLutIds - lutId else st.bulkSelectedLutIds + lutId
        st.copy(bulkSelectedLutIds = next)
    }

    fun clearBulkSelect() = _state.update { it.copy(bulkSelectedLutIds = emptySet()) }

    fun bulkDeleteSelected() = viewModelScope.launch {
        val ids = _state.value.bulkSelectedLutIds
        ids.forEach { repo.deleteLut(it) }
        _state.update { it.copy(bulkSelectedLutIds = emptySet()) }
        refreshStorageStats()
        showToast("Deleted ${ids.size} LUT(s)")
    }

    fun bulkMoveToFolder(folder: String) = viewModelScope.launch {
        val ids = _state.value.bulkSelectedLutIds
        val map = _state.value.luts.associateBy { it.id }
        ids.forEach { id ->
            val item = map[id] ?: return@forEach
            repo.updateLutMetadata(id, item.title, folder, item.tags, item.inputSpace, item.colourLabelHex)
        }
        _state.update { it.copy(bulkSelectedLutIds = emptySet()) }
        showToast("Moved ${ids.size} LUT(s) to $folder")
    }

    fun toggleLutFavourite(item: StoredLutItem) = viewModelScope.launch {
        repo.toggleLutFavourite(item.id, !item.isFavourite)
    }

    fun updateLutDetails(
        item: StoredLutItem,
        title: String,
        folder: String,
        tagsCsv: String,
        inputSpace: ColorSpaceProfile,
        colourLabelHex: Long,
    ) = viewModelScope.launch {
        val tags = tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        repo.updateLutMetadata(item.id, title, folder, tags, inputSpace, colourLabelHex)
        _state.update { it.copy(detailsLut = null) }
        showToast("Updated '$title'")
    }

    fun deleteLut(item: StoredLutItem) = viewModelScope.launch {
        repo.deleteLut(item.id)
        _state.update { it.copy(detailsLut = null) }
        refreshStorageStats()
        showToast("Deleted '${item.title}'")
    }

    fun toggleTemplatePin(tpl: LookTemplate) = viewModelScope.launch {
        repo.toggleTemplatePin(tpl.id, !tpl.isPinned)
        showToast(if (!tpl.isPinned) "Pinned '${tpl.name}' to Most Used" else "Unpinned '${tpl.name}'")
    }

    fun toggleTemplateFavourite(tpl: LookTemplate) = viewModelScope.launch {
        repo.toggleTemplateFavourite(tpl.id, !tpl.isFavourite)
    }

    fun duplicateTemplate(tpl: LookTemplate) = viewModelScope.launch {
        val copy = repo.duplicateTemplate(tpl)
        showToast("Duplicated '${copy.name}'")
    }

    fun deleteTemplate(tpl: LookTemplate) = viewModelScope.launch {
        if (tpl.isBuiltIn) return@launch
        repo.deleteUserTemplate(tpl.id)
        showToast("Deleted '${tpl.name}'")
    }

    fun applyTemplateToCamera(tpl: LookTemplate, onApplied: () -> Unit = {}) = viewModelScope.launch {
        val res = applyLook.applyTemplate(tpl, _state.value.tier)
        val msg = if (res.downsampleNote != null) "${res.summaryText} · ${res.downsampleNote}" else res.summaryText
        showToast("Applied: $msg")
        onApplied()
    }

    fun applyLutToCamera(item: StoredLutItem, onApplied: () -> Unit = {}) = viewModelScope.launch {
        val res = applyLook.applySingleLut(item, _state.value.tier)
        val msg = if (res.downsampleNote != null) "${res.summaryText} · ${res.downsampleNote}" else res.summaryText
        showToast("Applied: $msg")
        onApplied()
    }

    fun openTemplateInBuilder(tpl: LookTemplate) {
        _state.update { it.copy(builderTemplate = tpl, destination = StudioDestination.BUILDER) }
        renderBuilderPreview()
    }

    fun addLutToBuilderStack(item: StoredLutItem) {
        val cur = _state.value.builderTemplate
        val limits = LutTierLimits.forTier(_state.value.tier)
        if (cur.lutStack.size >= limits.maxStackedLuts) {
            showToast("Device tier (${_state.value.tier.name}) supports up to ${limits.maxStackedLuts} stacked LUT(s).")
            return
        }
        val next = cur.copy(
            lutStack = cur.lutStack + LutStackEntry(
                lutId = item.id,
                title = item.title,
                intensity = 0.85f,
                inputSpace = item.inputSpace,
                enabled = true,
            ),
        )
        _state.update { it.copy(builderTemplate = next, destination = StudioDestination.BUILDER) }
        renderBuilderPreview()
    }

    fun refreshStorageStats() = viewModelScope.launch(Dispatchers.IO) {
        val stats = repo.storage.computeStats()
        _state.update { it.copy(storageStats = stats) }
    }

    fun clearCommunityCache() = viewModelScope.launch(Dispatchers.IO) {
        repo.storage.clearCommunityCache(0L)
        refreshStorageStats()
        showToast("Cleared LUT Studio cache")
    }

    fun deleteUnused90Days() = viewModelScope.launch {
        val n = repo.deleteUnusedLutsOlderThanDays(90)
        refreshStorageStats()
        showToast(if (n > 0) "Removed $n LUT(s) unused for 90+ days" else "No LUTs unused for 90+ days")
    }

    fun backupAllTemplatesToShare() = viewModelScope.launch {
        val bytes = repo.exportAllTemplatesBackupBundle(_state.value.templates)
        val file = withContext(Dispatchers.IO) {
            File(repo.storage.cacheDir, "LumenCam_Templates_Backup.lmlut").apply { writeBytes(bytes) }
        }
        shareFile(file, "application/zip", "LumenCam Templates Backup")
    }

    // ------------------------------------------------------------------ Importer

    fun setImportUrlText(text: String) = _state.update { it.copy(importUrlText = text) }

    fun stageUris(uris: List<Uri>) = viewModelScope.launch {
        if (uris.isEmpty()) return@launch
        _state.update { it.copy(importingBusy = true, destination = StudioDestination.IMPORTER) }
        val added = mutableListOf<StagedImportCandidate>()
        for (u in uris) {
            added += parseLut.parseUri(u).map { enrichThumbnail(it) }
        }
        _state.update { st -> st.copy(stagedCandidates = st.stagedCandidates + added, importingBusy = false) }
    }

    fun importFromUrl(rawUrl: String) = viewModelScope.launch {
        val url = rawUrl.trim()
        if (url.isBlank()) return@launch
        _state.update { it.copy(importingBusy = true) }
        val target = repo.githubClient.parsePastedUrl(url).getOrElse { err ->
            _state.update { it.copy(importingBusy = false) }
            showToast(err.message ?: "Invalid URL")
            return@launch
        }
        when (target) {
            is GitHubLutClient.ParsedUrlTarget.DirectFile -> {
                val dest = File(repo.storage.cacheDir, "url_imports/${target.fileName.replace(Regex("[^A-Za-z0-9._-]"), "_")}")
                val res = repo.githubClient.downloadFile(target.downloadUrl, dest)
                res.fold(
                    onSuccess = { file ->
                        val parsed = parseLut.parseFile(file, sourceUrl = target.sourceUrl).map { enrichThumbnail(it) }
                        _state.update { st -> st.copy(stagedCandidates = st.stagedCandidates + parsed, importingBusy = false) }
                    },
                    onFailure = { err ->
                        _state.update { it.copy(importingBusy = false) }
                        showToast(err.message ?: "Download failed")
                    },
                )
            }
            is GitHubLutClient.ParsedUrlTarget.GitHubRepository -> {
                _state.update { it.copy(importingBusy = false, destination = StudioDestination.COMMUNITY) }
                openGitHubRepoByFullName(target.fullName, target.branch)
            }
        }
    }

    fun scanWatchFolder(silent: Boolean = false) = viewModelScope.launch {
        val files = withContext(Dispatchers.IO) { repo.storage.scanWatchFolder() }
        if (files.isEmpty()) {
            if (!silent) showToast("No LUT files found in Pictures/LumenCam/LUTs/")
            return@launch
        }
        val staged = mutableListOf<StagedImportCandidate>()
        for (f in files) {
            staged += parseLut.parseFile(f).filter { !it.alreadyInLibrary }
        }
        if (silent) {
            val summary = importLut(staged)
            if (summary.importedCount > 0) showToast("Watch folder imported ${summary.importedCount} new LUT(s)")
        } else {
            val withThumbs = staged.map { enrichThumbnail(it) }
            _state.update { st -> st.copy(stagedCandidates = st.stagedCandidates + withThumbs, destination = StudioDestination.IMPORTER) }
        }
    }

    fun toggleCandidateSelected(id: String) = _state.update { st ->
        st.copy(stagedCandidates = st.stagedCandidates.map { if (it.id == id) it.copy(selected = !it.selected) else it })
    }

    fun overrideCandidateInputSpace(id: String, space: ColorSpaceProfile) = _state.update { st ->
        st.copy(stagedCandidates = st.stagedCandidates.map { if (it.id == id) it.copy(overrideInputSpace = space) else it })
    }

    fun tryRepairCandidate(candidate: StagedImportCandidate) = viewModelScope.launch {
        val uri = runCatching { Uri.parse(candidate.id) }.getOrNull() ?: return@launch
        val repairedList = if (uri.scheme == "content" || uri.scheme == "file") {
            parseLut.parseUri(uri, repair = true)
        } else {
            val f = File(candidate.id)
            if (f.exists()) parseLut.parseFile(f, repair = true) else emptyList()
        }
        val replacement = repairedList.firstOrNull()?.let { enrichThumbnail(it) }
        if (replacement != null) {
            _state.update { st ->
                st.copy(stagedCandidates = st.stagedCandidates.map { if (it.id == candidate.id) replacement else it })
            }
        }
    }

    fun confirmImportSelected() = viewModelScope.launch {
        _state.update { it.copy(importingBusy = true) }
        val summary = importLut(_state.value.stagedCandidates)
        _state.update { it.copy(stagedCandidates = emptyList(), importingBusy = false, destination = StudioDestination.LIBRARY) }
        refreshStorageStats()
        showToast("Imported ${summary.importedCount} LUT(s) (${summary.duplicateCount} already in library)")
    }

    fun clearStagedCandidates() = _state.update { it.copy(stagedCandidates = emptyList()) }

    private suspend fun enrichThumbnail(c: StagedImportCandidate): StagedImportCandidate = withContext(Dispatchers.Default) {
        val ok = c.result as? LutParseResult.Success ?: return@withContext c
        val thumb = runCatching {
            LutThumbnailAndScopes.renderThumbnailCpu(referenceBaseBitmap, ok.lut, intensity = 1f)
        }.getOrNull()
        c.copy(thumbnail = thumb)
    }

    // ------------------------------------------------------------------ Look Builder

    fun setBuilderTab(tab: LookBuilderTab) = _state.update { it.copy(builderTab = tab) }
    fun setScopeMode(mode: ScopeMode) = _state.update { it.copy(scopeMode = mode) }
    fun toggleSplitView() = _state.update { it.copy(splitViewEnabled = !it.splitViewEnabled) }
    fun setSplitViewRatio(ratio: Float) = _state.update { it.copy(splitViewRatio = ratio.coerceIn(0.05f, 0.95f)) }
    fun setHoldOriginal(hold: Boolean) = _state.update { it.copy(holdOriginal = hold) }
    fun setCompareTemplateB(tpl: LookTemplate?) = _state.update { it.copy(compareTemplateB = tpl, showingTemplateB = tpl != null) }
    fun toggleABCompare() {
        if (_state.value.compareTemplateB == null) return
        _state.update { it.copy(showingTemplateB = !it.showingTemplateB) }
        renderBuilderPreview()
    }

    fun updateBuilderTemplate(transform: (LookTemplate) -> LookTemplate) {
        _state.update { it.copy(builderTemplate = transform(it.builderTemplate)) }
        renderBuilderPreview()
    }

    fun applyStyleStarter(starter: ColourStyleStarter) {
        updateBuilderTemplate { BuiltInTemplates.applyStarter(it, starter) }
        showToast("Applied ${starter.label} starter")
    }

    fun matchReferenceImageUri(uri: Uri) = viewModelScope.launch(Dispatchers.IO) {
        val matched = runCatching {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val bmp = BitmapFactory.decodeStream(stream) ?: return@use null
                val scaled = Bitmap.createScaledBitmap(bmp, 128, 128, true)
                val buf = ByteBuffer.allocate(128 * 128 * 4)
                scaled.copyPixelsToBuffer(buf)
                if (scaled !== bmp) scaled.recycle()
                bmp.recycle()
                LutEvaluator.solveReferenceColourMatch(buf.array(), 128 * 128)
            }
        }.getOrNull()
        if (matched != null) {
            updateBuilderTemplate { it.copy(adjustments = matched) }
            showToast("Matched colours from reference image")
        } else {
            showToast("Could not decode reference image")
        }
    }

    fun saveBuilderAsTemplate(
        name: String,
        category: String,
        tagsCsv: String,
        applyOnLaunch: Boolean,
        scope: com.littlekenzy.lumencam.feature.lutstudio.domain.TemplateApplyScope,
    ) = viewModelScope.launch {
        val cur = _state.value.builderTemplate
        val saved = repo.saveTemplate(
            cur.copy(
                id = if (cur.isBuiltIn) "" else cur.id,
                name = name.trim().ifBlank { "My Custom Look" },
                category = category.trim().ifBlank { "Custom" },
                tags = tagsCsv.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                isBuiltIn = false,
                applyOnLaunch = applyOnLaunch,
                applyScope = scope,
            ),
        )
        _state.update { it.copy(builderTemplate = saved) }
        showToast("Saved template '${saved.name}'")
    }

    private fun renderBuilderPreview() {
        previewJob?.cancel()
        previewJob = viewModelScope.launch(Dispatchers.Default) {
            val st = _state.value
            val tpl = if (st.showingTemplateB && st.compareTemplateB != null) st.compareTemplateB else st.builderTemplate
            val layers = tpl.lutStack.filter { it.enabled }.mapNotNull { entry ->
                repo.loadLutData(entry.lutId)?.let { it to entry.intensity }
            }
            val combined = if (layers.isNotEmpty()) {
                LutEvaluator.combineStack(layers, targetSize = 17)
            } else null
            val graded = LutThumbnailAndScopes.renderThumbnailCpu(referenceBaseBitmap, combined, tpl.lutIntensity, tpl)
            val scopes = LutThumbnailAndScopes.computeScopes(graded)
            _state.update { it.copy(previewBitmap = graded, scopeTelemetry = scopes) }
        }
    }

    // ------------------------------------------------------------------ Exporter & Bake Look

    fun setExportSourceLutId(id: String?) = _state.update { it.copy(exportSourceLutId = id) }
    fun setExportFormat(fmt: LutFormat) = _state.update { it.copy(exportFormat = fmt) }
    fun setExportCubeSize(size: Int) = _state.update { it.copy(exportCubeSize = size) }
    fun setExportHaldLevel(level: Int) = _state.update { it.copy(exportHaldLevel = level) }
    fun setExportInputSpace(space: ColorSpaceProfile) = _state.update { it.copy(exportInputSpace = space) }
    fun setExportAuthor(s: String) = _state.update { it.copy(exportAuthor = s) }
    fun setExportDescription(s: String) = _state.update { it.copy(exportDescription = s) }
    fun setExportLicence(s: String) = _state.update { it.copy(exportLicence = s) }

    fun runExport(destination: ExportLutUseCase.Destination, safUri: Uri? = null) = viewModelScope.launch {
        _state.update { it.copy(exportingBusy = true) }
        val st = _state.value
        val lut: LutData = if (st.exportSourceLutId != null) {
            repo.loadLutData(st.exportSourceLutId) ?: run {
                _state.update { it.copy(exportingBusy = false) }
                showToast("Source LUT file not found")
                return@launch
            }
        } else {
            bakeLook(
                template = st.builderTemplate,
                targetSize = st.exportCubeSize,
                intendedInputSpace = st.exportInputSpace,
                author = st.exportAuthor,
                description = st.exportDescription,
                licence = st.exportLicence,
            )
        }

        val res = exportLut(
            ExportLutUseCase.Request(
                lut = lut,
                format = st.exportFormat,
                cubeSize = st.exportCubeSize,
                haldLevel = st.exportHaldLevel,
                templateForPackage = if (st.exportFormat == LutFormat.LUMEN_PACKAGE) st.builderTemplate else null,
                destination = destination,
                safUri = safUri,
            ),
        )
        _state.update { it.copy(exportingBusy = false) }
        res.fold(
            onSuccess = { path ->
                refreshStorageStats()
                if (destination == ExportLutUseCase.Destination.SHARE_FILE) {
                    val mime = when (st.exportFormat) {
                        LutFormat.HALD_PNG, LutFormat.STRIP_PNG -> "image/png"
                        LutFormat.LUMEN_PACKAGE -> "application/zip"
                        else -> "application/octet-stream"
                    }
                    shareFile(File(path), mime, "Share ${lut.title}")
                } else {
                    showToast("Exported '${lut.title}' (${st.exportFormat.displayName})")
                }
            },
            onFailure = { err -> showToast(err.message ?: "Export failed") },
        )
    }

    private fun shareFile(file: File, mime: String, chooserTitle: String) {
        runCatching {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(Intent.createChooser(intent, chooserTitle).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { showToast("Share failed: ${it.message}") }
    }

    // ------------------------------------------------------------------ Community Browser (GitHub)

    fun setCommunitySearchQuery(q: String) = _state.update { it.copy(communitySearchQuery = q) }
    fun setCommunityPasteUrl(u: String) = _state.update { it.copy(communityPasteUrl = u) }

    fun searchCommunityGitHub() = viewModelScope.launch {
        if (!_state.value.communityEnabled) {
            showToast("Community LUTs are disabled in Settings → LUT Studio.")
            return@launch
        }
        _state.update { it.copy(communityBusy = true, communityError = null) }
        val res = fetchCommunity.searchGitHub(_state.value.communitySearchQuery)
        res.fold(
            onSuccess = { _state.update { it.copy(communityBusy = false, rateLimitInfo = repo.githubClient.rateLimit) } },
            onFailure = { err -> _state.update { it.copy(communityBusy = false, communityError = err.message, rateLimitInfo = repo.githubClient.rateLimit) } },
        )
    }

    fun openCommunityRepo(cRepo: CommunityRepo) {
        _state.update { it.copy(openedRepo = cRepo, openedRepoFiles = emptyList(), communityBusy = true, communityError = null) }
        viewModelScope.launch {
            val res = repo.githubClient.fetchRepoTree(cRepo.fullName, cRepo.defaultBranch)
            res.fold(
                onSuccess = { (meta, files) ->
                    _state.update {
                        it.copy(
                            openedRepo = meta?.copy(isCurated = cRepo.isCurated) ?: cRepo,
                            openedRepoFiles = files,
                            communityBusy = false,
                            rateLimitInfo = repo.githubClient.rateLimit,
                        )
                    }
                },
                onFailure = { err ->
                    _state.update { it.copy(communityBusy = false, communityError = err.message ?: "Offline — unable to fetch tree") }
                },
            )
        }
    }

    fun openGitHubRepoByFullName(fullName: String, branch: String = "main") {
        val placeholder = CommunityRepo(
            id = fullName, name = fullName.substringAfter('/'), fullName = fullName,
            author = fullName.substringBefore('/'), description = "", htmlUrl = "https://github.com/$fullName",
            defaultBranch = branch, licence = "unknown", stars = 0, lutCount = 0, formats = emptyList(), tags = emptyList(), isCurated = false,
        )
        openCommunityRepo(placeholder)
    }

    fun closeOpenedRepo() = _state.update { it.copy(openedRepo = null, openedRepoFiles = emptyList()) }

    fun requestDownloadCommunityFile(cRepo: CommunityRepo, file: GitHubTreeFile) {
        if (cRepo.licenceCategory.requiresConfirm) {
            _state.update { it.copy(pendingLicenceConfirmRepo = cRepo, pendingLicenceConfirmFile = file) }
        } else {
            executeDownloadFile(cRepo, file)
        }
    }

    fun requestDownloadFullRepoPack(cRepo: CommunityRepo) {
        if (cRepo.licenceCategory.requiresConfirm) {
            _state.update { it.copy(pendingLicenceConfirmRepo = cRepo, pendingLicenceConfirmFile = null) }
        } else {
            executeDownloadFullPack(cRepo)
        }
    }

    fun confirmPendingLicenceDownload() {
        val r = _state.value.pendingLicenceConfirmRepo ?: return
        val f = _state.value.pendingLicenceConfirmFile
        _state.update { it.copy(pendingLicenceConfirmRepo = null, pendingLicenceConfirmFile = null) }
        if (f != null) executeDownloadFile(r, f) else executeDownloadFullPack(r)
    }

    fun dismissLicenceDialog() = _state.update { it.copy(pendingLicenceConfirmRepo = null, pendingLicenceConfirmFile = null) }

    fun cancelActiveDownload() {
        downloadCancelled.set(true)
        downloadJob?.cancel()
        _state.update { it.copy(downloadProgressLabel = null, downloadProgressFraction = 0f) }
    }

    private fun executeDownloadFile(cRepo: CommunityRepo, file: GitHubTreeFile) {
        downloadCancelled.set(false)
        downloadJob = viewModelScope.launch {
            _state.update { it.copy(downloadProgressLabel = "Downloading ${file.name}…", downloadProgressFraction = 0.05f) }
            val res = downloadPack.downloadSingleFile(
                file = file,
                repoLicence = cRepo.licence,
                author = cRepo.author,
                sourceHtmlUrl = cRepo.htmlUrl,
                isCancelled = { downloadCancelled.get() },
                onProgress = { dl, tot ->
                    val frac = if (tot > 0L) (dl.toFloat() / tot).coerceIn(0f, 1f) else 0.5f
                    _state.update { it.copy(downloadProgressFraction = frac) }
                },
            )
            _state.update { it.copy(downloadProgressLabel = null, downloadProgressFraction = 0f) }
            res.fold(
                onSuccess = { list ->
                    val enriched = list.map { enrichThumbnail(it) }
                    _state.update { st ->
                        st.copy(
                            stagedCandidates = st.stagedCandidates + enriched,
                            destination = StudioDestination.IMPORTER,
                        )
                    }
                    showToast("Ready to import ${file.name}")
                },
                onFailure = { err -> showToast(err.message ?: "Download failed") },
            )
        }
    }

    private fun executeDownloadFullPack(cRepo: CommunityRepo) {
        downloadCancelled.set(false)
        downloadJob = viewModelScope.launch {
            _state.update { it.copy(downloadProgressLabel = "Downloading ${cRepo.name}…", downloadProgressFraction = 0.05f) }
            val res = downloadPack.downloadFullRepoZip(
                communityRepo = cRepo,
                isCancelled = { downloadCancelled.get() },
                onProgress = { dl, tot ->
                    val frac = if (tot > 0L) (dl.toFloat() / tot).coerceIn(0f, 1f) else 0.4f
                    _state.update { it.copy(downloadProgressFraction = frac, downloadProgressLabel = "Downloading ${cRepo.name} (${dl / 1024} KB)…") }
                },
            )
            _state.update { it.copy(downloadProgressLabel = null, downloadProgressFraction = 0f) }
            res.fold(
                onSuccess = { list ->
                    val enriched = list.take(120).map { enrichThumbnail(it) }
                    _state.update { st ->
                        st.copy(
                            stagedCandidates = st.stagedCandidates + enriched,
                            destination = StudioDestination.IMPORTER,
                        )
                    }
                    showToast("Unpacked ${enriched.size} LUT(s) from ${cRepo.name}")
                },
                onFailure = { err -> showToast(err.message ?: "Pack download failed") },
            )
        }
    }

    fun openReportRepositoryUrl(cRepo: CommunityRepo) {
        val url = "${repo.githubClient.reportIssueUrl}&body=${Uri.encode("Repository: ${cRepo.htmlUrl}\nReason: ")}"
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }
}
