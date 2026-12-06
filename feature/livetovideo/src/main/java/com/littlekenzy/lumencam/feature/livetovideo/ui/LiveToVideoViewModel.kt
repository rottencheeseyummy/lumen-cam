package com.littlekenzy.lumencam.feature.livetovideo.ui

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.livetovideo.data.ClipAnalyzer
import com.littlekenzy.lumencam.feature.livetovideo.data.ExportJobRepository
import com.littlekenzy.lumencam.feature.livetovideo.data.LiveToVideoSessionBridge
import com.littlekenzy.lumencam.feature.livetovideo.data.PresetRepository
import com.littlekenzy.lumencam.feature.livetovideo.data.ProjectRepository
import com.littlekenzy.lumencam.feature.livetovideo.domain.AspectPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.AudioMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.AutoRecapUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.BitrateMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.BitratePreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipOverrides
import com.littlekenzy.lumencam.feature.livetovideo.domain.EncoderCapabilities
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportJobState
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportPhase
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportVideoUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.InterpolationMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import com.littlekenzy.lumencam.feature.livetovideo.domain.MusicTrackConfig
import com.littlekenzy.lumencam.feature.livetovideo.domain.OutputResolution
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoResult
import com.littlekenzy.lumencam.feature.livetovideo.domain.ParseLivePhotoUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.PlanTimelineUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.PlatformPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedProject
import com.littlekenzy.lumencam.feature.livetovideo.domain.StabilizationStrength
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelinePlan
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineStrategy
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.VideoCodecChoice
import com.littlekenzy.lumencam.feature.livetovideo.domain.WatermarkPosition
import com.littlekenzy.lumencam.feature.livetovideo.engine.AudioPipeline
import com.littlekenzy.lumencam.feature.livetovideo.engine.EncoderCapabilityProbe
import com.littlekenzy.lumencam.feature.livetovideo.engine.VideoExportEngine
import com.littlekenzy.lumencam.feature.livetovideo.worker.LiveToVideoWorkScheduler
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import javax.inject.Inject

enum class EditorTab(val label: String) {
    DURATION("Duration"),
    CLIPS("Clips"),
    QUALITY("Quality"),
    LOOK("Look"),
    AUDIO("Audio"),
    EXPORT("Export"),
}

data class UnsupportedStillPrompt(
    val uri: String,
    val displayName: String,
    val reason: String,
)

data class LiveToVideoUiState(
    val loading: Boolean = true,
    val projectId: String = UUID.randomUUID().toString(),
    val projectName: String = "Live to Video",
    val sources: List<LivePhotoSource> = emptyList(),
    val thumbnails: Map<String, Bitmap> = emptyMap(),
    val overrides: Map<String, ClipOverrides> = emptyMap(),
    val settings: ExportSettings = ExportSettings(),
    val plan: TimelinePlan? = null,
    val tier: DeviceTier = DeviceTier.MID,
    val capabilities: EncoderCapabilities? = null,
    val outputWidth: Int = 1080,
    val outputHeight: Int = 1920,
    val estimatedSizeBytes: Long = 0L,
    val estimatedExportSec: Double = 0.0,
    val activeTab: EditorTab = EditorTab.DURATION,
    val selectedSegmentIndex: Int? = null,
    val playing: Boolean = false,
    val loopPreview: Boolean = true,
    val playheadUs: Long = 0L,
    val scrubToken: Int = 0,
    val previewFrame: RenderPreviewUseCase.PreviewFrame? = null,
    val holdToCompare: Boolean = false,
    val thermalWarning: String? = null,
    val storageWarning: String? = null,
    val statusBanner: String? = null,
    val unsupportedPrompt: UnsupportedStillPrompt? = null,
    val exportState: ExportJobState = ExportJobState(),
    val presets: List<SavedPreset> = emptyList(),
    val savedProjects: List<SavedProject> = emptyList(),
    val galleryItems: List<MediaItem> = emptyList(),
    val showLibraryPicker: Boolean = false,
    val recapBusy: Boolean = false,
)

@HiltViewModel
class LiveToVideoViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionBridge: LiveToVideoSessionBridge,
    private val parseUseCase: ParseLivePhotoUseCase,
    private val planUseCase: PlanTimelineUseCase,
    private val previewUseCase: RenderPreviewUseCase,
    private val exportUseCase: ExportVideoUseCase,
    private val autoRecapUseCase: AutoRecapUseCase,
    private val videoExportEngine: VideoExportEngine,
    private val capabilityProbe: EncoderCapabilityProbe,
    private val audioPipeline: AudioPipeline,
    private val presetRepo: PresetRepository,
    private val projectRepo: ProjectRepository,
    private val jobRepo: ExportJobRepository,
    private val workScheduler: LiveToVideoWorkScheduler,
    private val clipAnalyzer: ClipAnalyzer,
    private val deviceProfileRepo: DeviceProfileRepository,
    private val mediaRepo: MediaRepository,
    private val settingsRepo: SettingsRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(LiveToVideoUiState())
    val state: StateFlow<LiveToVideoUiState> = _state.asStateFlow()

    private var playbackJob: Job? = null
    private var activeExportJob: Job? = null
    private var activeExportId: String? = null

    init {
        viewModelScope.launch {
            presetRepo.presets.collect { list -> _state.update { it.copy(presets = list) } }
        }
        viewModelScope.launch {
            projectRepo.projects.collect { list -> _state.update { it.copy(savedProjects = list) } }
        }
        viewModelScope.launch {
            mediaRepo.observeMedia().collect { list -> _state.update { it.copy(galleryItems = list) } }
        }
        viewModelScope.launch {
            jobRepo.jobs.collect { map ->
                val id = activeExportId ?: return@collect
                map[id]?.let { st -> _state.update { it.copy(exportState = st) } }
            }
        }
        bootstrap()
    }

    private fun bootstrap() = viewModelScope.launch {
        val appSettings = runCatching { settingsRepo.settings.first() }.getOrNull()
        val detectedTier = runCatching { deviceProfileRepo.profile().detectedTier }.getOrDefault(DeviceTier.MID)
        val tier = appSettings?.tierOverride ?: detectedTier
        val caps = capabilityProbe.probe(tier)
        val thermal = capabilityProbe.checkThermalAndBattery()

        var initialSettings = defaultSettingsFromApp(appSettings, caps)
        val payload = sessionBridge.consume()

        _state.update {
            it.copy(
                tier = tier,
                capabilities = caps,
                settings = initialSettings,
                thermalWarning = thermal.warningMessage,
            )
        }

        if (payload?.projectId != null) {
            val saved = projectRepo.getProject(payload.projectId)
            if (saved != null) {
                initialSettings = saved.settings
                _state.update {
                    it.copy(
                        projectId = saved.id,
                        projectName = saved.name,
                        settings = saved.settings,
                    )
                }
                addUrisInternal(saved.sourceUris, emptyMap(), saved.overridesByUri, allowStill = true)
                return@launch
            }
        }

        if (payload != null && payload.uris.isNotEmpty()) {
            if (payload.initialDurationSec != null) {
                initialSettings = initialSettings.copy(targetDurationSec = payload.initialDurationSec)
                _state.update { it.copy(settings = initialSettings) }
            }
            if (!payload.titleHint.isNullOrBlank()) {
                _state.update { it.copy(projectName = payload.titleHint) }
            }
            addUrisInternal(
                uris = payload.uris,
                companionMap = payload.companionVideoByStillUri,
                restoredOverrides = emptyMap(),
                allowStill = payload.quickLoopAutoExport,
            )
            if (payload.quickLoopAutoExport && _state.value.sources.isNotEmpty()) {
                _state.update { it.copy(activeTab = EditorTab.EXPORT) }
                startExport(inBackground = false)
            }
        } else {
            _state.update { it.copy(loading = false, showLibraryPicker = true) }
        }
    }

    private fun defaultSettingsFromApp(
        app: com.littlekenzy.lumencam.domain.model.AppSettings?,
        caps: EncoderCapabilities,
    ): ExportSettings {
        val base = jobRepo.lastUsedSettings
        if (app == null) return base
        val strategy = runCatching { TimelineStrategy.valueOf(app.ltvDefaultStrategy) }.getOrDefault(TimelineStrategy.SMART)
        val bitratePreset = runCatching { BitratePreset.valueOf(app.ltvDefaultQuality) }.getOrDefault(BitratePreset.HIGH)
        val codec = runCatching { VideoCodecChoice.valueOf(app.ltvDefaultCodec) }.getOrDefault(VideoCodecChoice.H264)
        val aspect = runCatching { AspectPreset.valueOf(app.ltvDefaultAspect) }.getOrDefault(AspectPreset.RATIO_9_16)
        val interp = runCatching { InterpolationMethod.valueOf(app.ltvInterpolation) }.getOrDefault(InterpolationMethod.AUTO)
        val allowed = buildSet {
            if (app.ltvAllowSlowMotion) add(FillMethod.SLOW_MOTION)
            if (app.ltvAllowStillHold) add(FillMethod.STILL_HOLD)
            if (app.ltvAllowBounce) add(FillMethod.BOUNCE)
            if (app.ltvAllowLoop) add(FillMethod.LOOP)
        }.ifEmpty { setOf(FillMethod.STILL_HOLD) }
        val safeFps = if (app.ltvDefaultFps >= 50 && !caps.supports60Fps(OutputResolution.FHD_1080P)) 30 else app.ltvDefaultFps
        return base.copy(
            targetDurationSec = app.ltvDefaultDurationSec.toDouble().coerceIn(1.0, 300.0),
            strategy = strategy,
            bitratePreset = bitratePreset,
            codec = if (codec == VideoCodecChoice.HEVC && !caps.supportsHevcAny) VideoCodecChoice.H264 else codec,
            fps = safeFps,
            aspectPreset = aspect,
            allowedFillMethods = allowed,
            interpolation = interp,
            backgroundExport = app.ltvBackgroundExport,
            keepScreenOn = app.ltvKeepScreenOn,
            saveProjectWithExport = app.ltvSaveProject,
            includeLocationMetadata = app.geotag,
        )
    }

    fun openLibraryPicker() = _state.update { it.copy(showLibraryPicker = true) }
    fun closeLibraryPicker() = _state.update { it.copy(showLibraryPicker = false) }

    fun addGalleryMediaItems(items: List<MediaItem>) {
        if (items.isEmpty()) return
        _state.update { it.copy(showLibraryPicker = false) }
        val companions = items.mapNotNull { i -> i.liveVideoUri?.let { i.uri to it } }.toMap()
        viewModelScope.launch {
            addUrisInternal(
                uris = items.map { it.uri },
                companionMap = companions,
                restoredOverrides = emptyMap(),
                allowStill = true,
            )
        }
    }

    fun addUris(uris: List<String>, allowStillFallback: Boolean = false) {
        viewModelScope.launch {
            addUrisInternal(uris, emptyMap(), emptyMap(), allowStillFallback)
        }
    }

    fun acceptStillFallback() {
        val prompt = _state.value.unsupportedPrompt ?: return
        _state.update { it.copy(unsupportedPrompt = null) }
        addUris(listOf(prompt.uri), allowStillFallback = true)
    }

    fun dismissStillFallback() {
        _state.update { it.copy(unsupportedPrompt = null) }
    }

    private suspend fun addUrisInternal(
        uris: List<String>,
        companionMap: Map<String, String>,
        restoredOverrides: Map<String, ClipOverrides>,
        allowStill: Boolean,
    ) {
        _state.update { it.copy(loading = true) }
        val results = parseUseCase(
            uris = uris,
            allowStillFallback = allowStill,
            companionVideoByStillUri = companionMap,
            analyzeClips = true,
        )
        val newSources = ArrayList<LivePhotoSource>()
        var unsupported: UnsupportedStillPrompt? = null
        var warnBanner: String? = null

        for (r in results) {
            when (r) {
                is ParseLivePhotoResult.Success -> {
                    newSources += r.source
                    if (r.source.warning != null) warnBanner = r.source.warning
                }
                is ParseLivePhotoResult.NotALivePhoto -> {
                    if (r.canImportAsStill) {
                        unsupported = UnsupportedStillPrompt(r.uri, r.displayName, r.reason)
                    } else {
                        warnBanner = "Skipped unsupported file: ${r.displayName}"
                    }
                }
                is ParseLivePhotoResult.Failed -> warnBanner = r.message
            }
        }

        val combined = _state.value.sources + newSources
        val mergedOverrides = HashMap(_state.value.overrides)
        for (s in newSources) {
            restoredOverrides[s.sourceUri]?.let { mergedOverrides[s.id] = it }
        }

        _state.update {
            it.copy(
                loading = false,
                sources = combined,
                overrides = mergedOverrides,
                unsupportedPrompt = unsupported,
                statusBanner = warnBanner ?: it.statusBanner,
            )
        }
        replanAndRefreshPreview()
        // Auto-start smooth moving video preview as soon as clips are loaded!
        if (combined.isNotEmpty() && !_state.value.playing) {
            startPreviewPlayback()
        }

        // Load thumbnails lazily in background
        for (src in newSources) {
            viewModelScope.launch {
                val bmp = previewUseCase.loadThumbnail(src)
                if (bmp != null) {
                    _state.update { st -> st.copy(thumbnails = st.thumbnails + (src.id to bmp)) }
                }
            }
        }
    }

    fun runAutoRecap(daysBack: Int = 30) {
        viewModelScope.launch {
            _state.update { it.copy(recapBusy = true, statusBanner = "Picking sharpest Live Photos…") }
            val now = System.currentTimeMillis()
            val from = now - daysBack.toLong() * 24L * 3600L * 1000L
            val recap = autoRecapUseCase(from, now, maxClips = 15)
            if (recap.sources.isEmpty()) {
                _state.update {
                    it.copy(
                        recapBusy = false,
                        statusBanner = "No Live Photos found in the last $daysBack days",
                    )
                }
                return@launch
            }
            _state.update {
                it.copy(
                    recapBusy = false,
                    sources = recap.sources,
                    projectName = "Auto Recap (${recap.sources.size} clips)",
                    settings = it.settings.copy(targetDurationSec = recap.proposedDurationSec),
                    statusBanner = "Auto Recap ready · ${recap.sources.size} Live Photos · ${"%.0f".format(recap.proposedDurationSec)} s",
                )
            }
            replanAndRefreshPreview()
            for (src in recap.sources) {
                viewModelScope.launch {
                    previewUseCase.loadThumbnail(src)?.let { bmp ->
                        _state.update { st -> st.copy(thumbnails = st.thumbnails + (src.id to bmp)) }
                    }
                }
            }
        }
    }

    fun openSavedProject(project: SavedProject) {
        viewModelScope.launch {
            _state.update {
                it.copy(
                    projectId = project.id,
                    projectName = project.name,
                    sources = emptyList(),
                    overrides = emptyMap(),
                    settings = project.settings,
                    statusBanner = "Loaded project: ${project.name}",
                )
            }
            addUrisInternal(project.sourceUris, emptyMap(), project.overridesByUri, allowStill = true)
        }
    }

    // --------------------------------------------------------------- Timeline & Settings intents

    fun setTab(tab: EditorTab) = _state.update { it.copy(activeTab = tab) }
    fun selectSegment(index: Int?) = _state.update { it.copy(selectedSegmentIndex = index) }
    fun setHoldToCompare(active: Boolean) = _state.update { it.copy(holdToCompare = active) }
    fun dismissBanner() = _state.update { it.copy(statusBanner = null) }

    fun setTargetDuration(sec: Double) {
        val snapped = (kotlin.math.round(sec.coerceIn(1.0, 300.0) * 10.0) / 10.0)
        updateSettings { it.copy(targetDurationSec = snapped, durationLocked = true) }
    }

    fun toggleDurationLock() {
        val currentlyLocked = _state.value.settings.durationLocked
        if (currentlyLocked) {
            updateSettings { it.copy(durationLocked = false, strategy = TimelineStrategy.NATURAL) }
        } else {
            val curSec = _state.value.plan?.actualDurationSec ?: _state.value.settings.targetDurationSec
            updateSettings { it.copy(durationLocked = true, targetDurationSec = (kotlin.math.round(curSec * 10.0) / 10.0).coerceIn(1.0, 300.0)) }
        }
    }

    fun applyPlatformPreset(preset: PlatformPreset) {
        updateSettings {
            it.copy(
                targetDurationSec = preset.durationSec,
                durationLocked = true,
                aspectPreset = preset.aspect,
                resolution = preset.resolution,
                fps = preset.fps,
            )
        }
    }

    fun applySavedPreset(preset: SavedPreset) {
        updateSettings { preset.settings }
        _state.update { it.copy(statusBanner = "Applied preset: ${preset.name}") }
    }

    fun saveCurrentAsPreset(name: String) {
        val saved = presetRepo.savePreset(name, _state.value.settings)
        _state.update { it.copy(statusBanner = "Saved preset \"${saved.name}\"") }
    }

    fun deletePreset(id: String) = presetRepo.deletePreset(id)

    fun updateSettings(transform: (ExportSettings) -> ExportSettings) {
        val next = transform(_state.value.settings)
        jobRepo.lastUsedSettings = next
        _state.update { it.copy(settings = next) }
        replanAndRefreshPreview()
    }

    fun toggleFillMethod(method: FillMethod) {
        updateSettings { s ->
            val next = if (method in s.allowedFillMethods) s.allowedFillMethods - method else s.allowedFillMethods + method
            s.copy(allowedFillMethods = next.ifEmpty { setOf(FillMethod.STILL_HOLD) })
        }
    }

    fun sortByCaptureTime() {
        _state.update { it.copy(sources = it.sources.sortedBy { s -> s.captureTimeMs }) }
        replanAndRefreshPreview()
    }

    fun moveClip(fromIndex: Int, toIndex: Int) {
        val list = _state.value.sources.toMutableList()
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return
        val item = list.removeAt(fromIndex)
        list.add(toIndex, item)
        _state.update { it.copy(sources = list, selectedSegmentIndex = toIndex) }
        replanAndRefreshPreview()
    }

    fun duplicateClip(index: Int) {
        val list = _state.value.sources.toMutableList()
        val orig = list.getOrNull(index) ?: return
        val copy = orig.copy(id = "${orig.id}_dup_${System.nanoTime() % 10000}")
        list.add(index + 1, copy)
        val thumb = _state.value.thumbnails[orig.id]
        _state.update {
            it.copy(
                sources = list,
                thumbnails = if (thumb != null) it.thumbnails + (copy.id to thumb) else it.thumbnails,
            )
        }
        replanAndRefreshPreview()
    }

    fun removeClip(index: Int) {
        val list = _state.value.sources.toMutableList()
        if (index !in list.indices) return
        list.removeAt(index)
        _state.update { it.copy(sources = list, selectedSegmentIndex = null) }
        replanAndRefreshPreview()
    }

    fun updateClipOverride(sourceId: String, transform: (ClipOverrides) -> ClipOverrides) {
        val current = _state.value.overrides[sourceId] ?: ClipOverrides()
        val updated = transform(current)
        _state.update { it.copy(overrides = it.overrides + (sourceId to updated)) }
        replanAndRefreshPreview()
    }

    fun trimSegmentManual(index: Int, newDurationSec: Double) {
        val seg = _state.value.plan?.segments?.getOrNull(index) ?: return
        val clamped = newDurationSec.coerceIn(0.3, 60.0)
        _state.update {
            it.copy(
                settings = it.settings.copy(strategy = TimelineStrategy.MANUAL, durationLocked = true),
                overrides = it.overrides + (
                    seg.source.id to (it.overrides[seg.source.id] ?: ClipOverrides()).copy(
                        manualDurationSec = clamped,
                        lockedManual = true,
                    )
                    ),
            )
        }
        replanAndRefreshPreview()
    }

    fun selectMusicTrack(uriString: String) {
        viewModelScope.launch {
            val name = runCatching {
                val uri = Uri.parse(uriString)
                context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                } ?: uri.lastPathSegment ?: "Music track"
            }.getOrDefault("Music track")
            _state.update { it.copy(statusBanner = "Analyzing beats in $name…") }
            val beats = audioPipeline.analyzeMusicBeats(uriString)
            updateSettings {
                it.copy(
                    audioMode = AudioMode.MUSIC,
                    music = MusicTrackConfig(
                        uri = uriString,
                        displayName = name,
                        detectedBeatsSec = beats,
                        snapToBeat = beats.isNotEmpty(),
                    ),
                )
            }
            _state.update {
                it.copy(
                    statusBanner = if (beats.isNotEmpty()) "Added $name · ${beats.size} beats detected" else "Added $name",
                )
            }
        }
    }

    fun lowerQualityForThermal() {
        updateSettings {
            it.copy(
                resolution = OutputResolution.HD_720P,
                fps = 30,
                interpolation = InterpolationMethod.FRAME_BLEND,
            )
        }
        _state.update { it.copy(thermalWarning = null, statusBanner = "Switched to cooler 720p30 export") }
    }

    // --------------------------------------------------------------- Preview Playback

    fun togglePlayPause() {
        if (_state.value.playing) {
            pausePreview()
        } else {
            startPreviewPlayback()
        }
    }

    fun toggleLoopPreview() = _state.update { it.copy(loopPreview = !it.loopPreview) }

    fun scrubTo(fraction: Float) {
        val plan = _state.value.plan ?: return
        val targetUs = (plan.actualDurationUs * fraction.coerceIn(0f, 1f)).toLong()
        _state.update { it.copy(playheadUs = targetUs, scrubToken = it.scrubToken + 1) }
        refreshPreviewFrame(targetUs)
    }

    private fun startPreviewPlayback() {
        val plan = _state.value.plan ?: return
        if (plan.actualDurationUs <= 0L) return
        playbackJob?.cancel()
        _state.update { it.copy(playing = true) }
        playbackJob = viewModelScope.launch {
            var lastWallMs = System.currentTimeMillis()
            var lastSegIndex = -1
            var lastCycleIdx = -1
            var lastInHold = false
            while (isActive && _state.value.playing) {
                val now = System.currentTimeMillis()
                val dtUs = ((now - lastWallMs).coerceIn(16L, 100L)) * 1000L
                lastWallMs = now
                val st = _state.value
                val curPlan = st.plan ?: break
                var nextUs = st.playheadUs + dtUs
                var wrapped = false
                if (nextUs >= curPlan.actualDurationUs) {
                    if (st.loopPreview) {
                        nextUs = 0L
                        wrapped = true
                    } else {
                        _state.update { it.copy(playing = false, playheadUs = curPlan.actualDurationUs) }
                        break
                    }
                }
                val sample = previewUseCase.sampleAt(curPlan, st.settings, nextUs)
                if (sample != null) {
                    val seg = sample.segmentA
                    val videoPath = seg.source.videoFilePath.takeIf { !seg.source.stillOnlyFallback }
                    val stillUri = seg.source.stillUri ?: seg.source.sourceUri.takeIf { seg.source.stillOnlyFallback }
                    val inHold = sample.inStillHoldA || seg.source.stillOnlyFallback
                    val startedNewCycle = lastSegIndex == seg.index && sample.cycleIndexA != lastCycleIdx
                    val resumedFromShutterHold = lastInHold && !inHold
                    lastInHold = inHold
                    lastCycleIdx = sample.cycleIndexA
                    val prev = st.previewFrame
                    if (prev != null && lastSegIndex == seg.index && !wrapped) {
                        // Sync ExoPlayer ONLY at exact cycle starts (1x -> 2x -> 3x -> 4x live) or
                        // when resuming post-roll after the snappy 0.5 s shutter photo pause!
                        _state.update {
                            it.copy(
                                playheadUs = nextUs,
                                scrubToken = if (startedNewCycle || resumedFromShutterHold) it.scrubToken + 1 else it.scrubToken,
                                previewFrame = prev.copy(
                                    transition = sample.transition,
                                    transitionT = sample.transitionT,
                                    kenBurnsZoom = sample.kenBurnsZoomA,
                                    activeSegmentIndex = seg.index,
                                    activeVideoPath = videoPath,
                                    activeStillUri = stillUri,
                                    inStillHold = inHold,
                                    activeLoopClip = false,
                                    activeSourceTimeMs = sample.sourceTimeAUs / 1000L,
                                    activeSpeed = seg.speed,
                                    activeMuted = seg.overrides.muted,
                                    activeRotationDeg = seg.source.rotationDegrees,
                                ),
                            )
                        }
                    } else {
                        lastSegIndex = seg.index
                        _state.update {
                            it.copy(
                                playheadUs = nextUs,
                                scrubToken = it.scrubToken + 1,
                            )
                        }
                        renderPreviewFrameNow(nextUs)
                    }
                } else {
                    _state.update { it.copy(playheadUs = nextUs) }
                }
                delay(33L)
            }
        }
    }

    private fun pausePreview() {
        playbackJob?.cancel()
        _state.update { it.copy(playing = false) }
    }

    private fun replanAndRefreshPreview() {
        val st = _state.value
        val plan = planUseCase(
            sources = st.sources,
            settings = st.settings,
            overridesById = st.overrides,
            interpolationAvailable = st.tier != DeviceTier.LOW,
        )
        val (w, h) = videoExportEngine.resolveOutputDimensions(st.sources, st.settings, st.tier)
        val estBytes = st.settings.estimateFileSizeBytes(w, h, plan.effectiveFps)
        val estSec = st.settings.estimateExportTimeSec(st.tier, plan.effectiveFps, plan.usesInterpolation)
        val storage = capabilityProbe.checkStorage(estBytes)
        val storageWarn = if (!storage.hasEnoughSpace) {
            "Not enough storage: need ${storage.requiredBytes / (1024 * 1024)} MB, only ${storage.availableBytes / (1024 * 1024)} MB available"
        } else null
        val clampedHead = st.playheadUs.coerceIn(0L, plan.actualDurationUs)
        _state.update {
            it.copy(
                plan = plan,
                outputWidth = w,
                outputHeight = h,
                estimatedSizeBytes = estBytes,
                estimatedExportSec = estSec,
                storageWarning = storageWarn,
                playheadUs = clampedHead,
            )
        }
        refreshPreviewFrame(clampedHead)
    }

    private fun refreshPreviewFrame(timeUs: Long) {
        viewModelScope.launch { renderPreviewFrameNow(timeUs) }
    }

    private suspend fun renderPreviewFrameNow(timeUs: Long) {
        val st = _state.value
        val plan = st.plan ?: return
        val frame = previewUseCase.renderPreviewFrame(
            plan = plan,
            settings = st.settings,
            timelineUs = timeUs,
            tier = st.tier,
            reducedThermal = st.thermalWarning != null,
        )
        if (frame != null) {
            _state.update { it.copy(previewFrame = frame) }
        }
    }

    // --------------------------------------------------------------- Export & Batch

    fun buildCurrentProject(): SavedProject {
        val st = _state.value
        val ovByUri = st.sources.mapNotNull { src ->
            st.overrides[src.id]?.let { src.sourceUri to it }
        }.toMap()
        return SavedProject(
            id = st.projectId,
            name = st.projectName,
            sourceUris = st.sources.map { it.sourceUri },
            overridesByUri = ovByUri,
            settings = st.settings,
            lastOutputUri = st.exportState.summary?.outputUri,
        )
    }

    fun startExport(inBackground: Boolean = false) {
        val st = _state.value
        val plan = st.plan ?: return
        if (st.sources.isEmpty()) return
        pausePreview()

        val project = buildCurrentProject()
        if (st.settings.saveProjectWithExport) {
            projectRepo.saveProject(project)
        }

        if (inBackground && st.settings.backgroundExport) {
            val id = workScheduler.enqueueBackgroundExport(project)
            activeExportId = id
            _state.update {
                it.copy(
                    exportState = ExportJobState(id, ExportPhase.PARSING, 0.02f),
                    statusBanner = "Export running in background notification",
                )
            }
            return
        }

        val jobId = UUID.randomUUID().toString()
        activeExportId = jobId
        jobRepo.clearFlags(jobId)
        activeExportJob?.cancel()
        activeExportJob = viewModelScope.launch {
            try {
                val summary = exportUseCase(
                    sources = st.sources,
                    plan = plan,
                    settings = st.settings,
                    tier = st.tier,
                    jobId = jobId,
                    isPaused = { jobRepo.isPaused(jobId) },
                    isCancelled = { jobRepo.isCancelled(jobId) },
                    onProgress = { progress ->
                        jobRepo.update(progress)
                        _state.update { it.copy(exportState = progress) }
                    },
                )
                if (st.settings.saveProjectWithExport) {
                    projectRepo.saveProject(project.copy(lastOutputUri = summary.outputUri))
                }
            } catch (_: CancellationException) {
                _state.update { it.copy(exportState = ExportJobState(jobId, ExportPhase.CANCELLED)) }
            } catch (t: Throwable) {
                _state.update {
                    it.copy(
                        exportState = ExportJobState(
                            jobId = jobId,
                            phase = ExportPhase.FAILED,
                            error = t.message ?: "Export failed",
                        ),
                    )
                }
            } finally {
                jobRepo.clearFlags(jobId)
            }
        }
    }

    fun exportBatchPresets(selectedPresets: List<SavedPreset>) {
        if (selectedPresets.isEmpty() || _state.value.sources.isEmpty()) return
        val ids = workScheduler.enqueueBatchPresets(buildCurrentProject(), selectedPresets)
        activeExportId = ids.firstOrNull()
        _state.update {
            it.copy(statusBanner = "Queued ${ids.size} preset exports in background")
        }
    }

    fun pauseOrResumeExport() {
        val id = activeExportId ?: return
        val next = !jobRepo.isPaused(id)
        jobRepo.setPaused(id, next)
    }

    fun cancelExport() {
        val id = activeExportId ?: return
        jobRepo.cancel(id)
        activeExportJob?.cancel()
        workScheduler.cancelAll()
        _state.update { it.copy(exportState = ExportJobState(id, ExportPhase.CANCELLED)) }
    }

    fun prepareExportAnotherVersion(aspect: AspectPreset) {
        updateSettings { it.copy(aspectPreset = aspect) }
        _state.update { it.copy(exportState = ExportJobState(), activeTab = EditorTab.QUALITY) }
    }

    fun clearAnalysisCache() {
        clipAnalyzer.clearCache()
        _state.update { it.copy(statusBanner = "Cleared Live to Video analysis cache") }
    }

    override fun onCleared() {
        super.onCleared()
        playbackJob?.cancel()
        previewUseCase.clearPreviewCache()
    }
}
