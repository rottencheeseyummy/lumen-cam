package com.littlekenzy.lumencam.feature.eraser.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.media.EditProvenance
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.feature.eraser.data.EditHistoryStore
import com.littlekenzy.lumencam.feature.eraser.data.ModelCatalog
import com.littlekenzy.lumencam.feature.eraser.data.ModelDownloadState
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import com.littlekenzy.lumencam.feature.eraser.domain.DetectedRegion
import com.littlekenzy.lumencam.feature.eraser.domain.DetectionCategory
import com.littlekenzy.lumencam.feature.eraser.domain.EditHistoryEntry
import com.littlekenzy.lumencam.feature.eraser.domain.EraserExportFormat
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTierBudget
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTool
import com.littlekenzy.lumencam.feature.eraser.domain.ExportEraserUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.FillQualityReport
import com.littlekenzy.lumencam.feature.eraser.domain.InpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import com.littlekenzy.lumencam.feature.eraser.domain.MoveSubjectUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.OutpaintPadding
import com.littlekenzy.lumencam.feature.eraser.domain.OutpaintPreset
import com.littlekenzy.lumencam.feature.eraser.domain.OutpaintUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.SegmentMaskUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.SpecializedToolsUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.SubjectTransform
import com.littlekenzy.lumencam.feature.eraser.domain.DetectObjectsUseCase
import com.littlekenzy.lumencam.feature.eraser.ml.DelegateSelector
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

data class MagicEraserUiState(
    val loading: Boolean = true,
    val processing: Boolean = false,
    val progress: Float = 0f,
    val processingLabel: String = "",
    val photoKey: String = "",
    val originalBitmap: Bitmap? = null,
    val currentBitmap: Bitmap? = null,
    val activeTool: EraserTool = EraserTool.AUTO,
    val detectedRegions: List<DetectedRegion> = emptyList(),
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val maskRevision: Int = 0,
    val hasMask: Boolean = false,
    // Brush controls
    val brushSizeFraction: Float = 0.045f,
    val brushHardness: Float = 0.90f,
    val brushEraseMode: Boolean = false,
    val edgeSnapping: Boolean = true,
    val tapSelectMode: Boolean = false,
    // Tool-specific controls
    val reflectionStrength: Float = 0.65f,
    val hazeStrength: Float = 0.55f,
    val detectedHazeScore: Float = 0f,
    val straightenAngleDeg: Float = 0f,
    val outpaintPreset: OutpaintPreset = OutpaintPreset.SQUARE,
    val outpaintPadding: OutpaintPadding = OutpaintPadding(0.10f, 0.10f, 0.10f, 0.10f),
    val outpaintVariations: List<Bitmap> = emptyList(),
    val outpaintSelectedVariation: Int = 0,
    val outpaintIsBasicFallback: Boolean = false,
    val moveTransform: SubjectTransform = SubjectTransform(),
    val moveSnappedToGrid: Boolean = false,
    // Comparison & history
    val compareSliderEnabled: Boolean = false,
    val compareSplit: Float = 0.5f,
    val canUndo: Boolean = false,
    val canRedo: Boolean = false,
    val canTryAgain: Boolean = false,
    val lastQualityReport: FillQualityReport? = null,
    val showAiOverlay: Boolean = true,
    val generatedRegions: List<GeneratedRegionMeta> = emptyList(),
    // Device budget & messages
    val budget: EraserTierBudget? = null,
    val delegateLabel: String = "",
    val bannerMessage: String? = null,
    val showModelDownloadBanner: Boolean = false,
    val exportFormat: EraserExportFormat = EraserExportFormat.JPEG,
    val exportQuality: Int = 95,
    val saving: Boolean = false,
    val sourceUri: String? = null,
)

@HiltViewModel
class MagicEraserViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val mediaRepo: MediaRepository,
    private val settingsRepo: SettingsRepository,
    private val profileRepo: DeviceProfileRepository,
    private val detectObjects: DetectObjectsUseCase,
    private val segmentMask: SegmentMaskUseCase,
    private val inpaint: InpaintUseCase,
    private val outpaint: OutpaintUseCase,
    private val moveSubject: MoveSubjectUseCase,
    private val specializedTools: SpecializedToolsUseCase,
    private val exportEraser: ExportEraserUseCase,
    private val historyStore: EditHistoryStore,
    private val modelManager: ModelManager,
    private val delegateSelector: DelegateSelector,
    private val thermalMonitor: ThermalBatteryMonitor,
) : ViewModel() {

    private val _state = MutableStateFlow(MagicEraserUiState())
    val state: StateFlow<MagicEraserUiState> = _state.asStateFlow()
    val modelStates: StateFlow<Map<String, ModelDownloadState>> = modelManager.states

    private val _events = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val events: SharedFlow<String> = _events

    private var sourceCacheFile: File? = null
    private var activeMask: ByteArray = ByteArray(0)
    private var lastAppliedMask: ByteArray? = null
    private var lastAppliedBase: Bitmap? = null
    private var lastAppliedThinWire: Boolean = false
    private var lastVariationSeed: Int = 1

    // In-memory 30+ step undo/redo ring mirrored to persistent EditHistoryStore
    private val undoStack = ArrayList<EditHistoryEntry>()
    private var historyIndex = -1
    private var nextStepId = 1

    fun loadFromUri(uriString: String) {
        if (_state.value.photoKey == uriString && _state.value.currentBitmap != null) return
        viewModelScope.launch {
            _state.update { it.copy(loading = true, photoKey = uriString, sourceUri = uriString, bannerMessage = null) }
            try {
                val settings = settingsRepo.settings.first()
                val profile = runCatching { profileRepo.profile() }.getOrNull()
                val tier = settings.tierOverride ?: profile?.detectedTier ?: DeviceTier.MID
                val health = thermalMonitor.snapshot()
                val budget = EraserTierBudget.resolve(tier, settings.processingQuality, health.thermalThrottled, health.lowBattery)
                val delegate = delegateSelector.selectBestDelegate()

                val cached = withContext(Dispatchers.IO) { copyUriToTemp(uriString) }
                sourceCacheFile = cached
                val loaded = withContext(Dispatchers.Default) { decodeUprightBounded(cached, budget.maxWorkingLongEdge) }

                // Check if persistent history exists for this photo
                val persisted = historyStore.loadHistory(uriString)
                undoStack.clear()
                val workingBitmap: Bitmap
                if (persisted.isNotEmpty()) {
                    undoStack.addAll(persisted)
                    historyIndex = undoStack.lastIndex
                    nextStepId = (undoStack.maxOfOrNull { it.stepId } ?: 0) + 1
                    workingBitmap = historyStore.loadBitmap(undoStack.last()) ?: loaded.copy(Bitmap.Config.ARGB_8888, true)
                } else {
                    workingBitmap = loaded.copy(Bitmap.Config.ARGB_8888, true)
                    val initial = historyStore.saveStep(uriString, 0, EraserTool.AUTO, "Original", workingBitmap)
                    undoStack += initial
                    historyIndex = 0
                    nextStepId = 1
                }

                val maskW = minOf(512, workingBitmap.width)
                val maskH = (maskW * workingBitmap.height / workingBitmap.width.coerceAtLeast(1)).coerceAtLeast(32)
                activeMask = MaskEngine.createEmpty(maskW, maskH)

                val needModelHint = modelManager.installedFile(ModelKind.INPAINT_LAMA) == null
                _state.update {
                    it.copy(
                        loading = false,
                        originalBitmap = loaded,
                        currentBitmap = workingBitmap,
                        maskWidth = maskW,
                        maskHeight = maskH,
                        maskRevision = it.maskRevision + 1,
                        hasMask = false,
                        canUndo = historyIndex > 0,
                        canRedo = false,
                        generatedRegions = undoStack.mapNotNull { e -> e.generatedRegion },
                        showAiOverlay = settings.showAiFilledOverlay,
                        budget = budget,
                        delegateLabel = delegate.label,
                        bannerMessage = budget.throttledReason,
                        showModelDownloadBanner = needModelHint,
                        exportQuality = settings.jpegQuality,
                    )
                }

                if (settings.eraserAutoDetect) {
                    runAutoDetection(workingBitmap)
                }
            } catch (t: Throwable) {
                _state.update { it.copy(loading = false, bannerMessage = "Couldn't open photo: ${t.message}") }
            }
        }
    }

    fun loadFromFilePath(filePath: String) {
        loadFromUri(Uri.fromFile(File(filePath)).toString())
    }

    fun getMaskSnapshot(): Triple<ByteArray, Int, Int> =
        Triple(activeMask.copyOf(), _state.value.maskWidth, _state.value.maskHeight)

    private fun runAutoDetection(bitmap: Bitmap) {
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Detecting objects…", progress = 0.35f) }
            val summary = runCatching { detectObjects(bitmap) }.getOrNull()
            _state.update { st ->
                st.copy(
                    processing = false,
                    progress = 1f,
                    detectedRegions = summary?.regions.orEmpty(),
                    detectedHazeScore = summary?.hazeScore ?: 0f,
                    bannerMessage = when {
                        summary?.hasSignificantHaze == true -> "Lens haze detected. Try Lens Fix for a clearer photo."
                        st.budget?.throttledReason != null -> st.budget.throttledReason
                        else -> null
                    },
                )
            }
        }
    }

    fun selectTool(tool: EraserTool) {
        clearOutpaintPreview()
        _state.update {
            it.copy(
                activeTool = tool,
                tapSelectMode = tool == EraserTool.OBJECTS && (it.budget?.allowPromptableSegmentation == true),
                bannerMessage = null,
            )
        }
    }

    fun toggleRegion(regionId: String) {
        val updated = _state.value.detectedRegions.map { r ->
            if (r.id == regionId) r.copy(selected = !r.selected) else r
        }
        rebuildMaskFromRegions(updated)
    }

    /** 1-tap Remove all background people (never touches main subject). */
    fun removeAllBackgroundPeople() {
        val updated = _state.value.detectedRegions.map { r ->
            r.copy(selected = r.category == DetectionCategory.BACKGROUND_PERSON)
        }
        if (updated.none { it.selected }) {
            showBanner("No background people detected. Paint over anyone you want to remove.")
            return
        }
        rebuildMaskFromRegions(updated)
        applyErase(thinWireMode = false, description = "Remove background people")
    }

    /** 1-tap Remove all detected power lines / wires. */
    fun removeAllWires() {
        val updated = _state.value.detectedRegions.map { r ->
            r.copy(selected = r.category == DetectionCategory.WIRE)
        }
        if (updated.none { it.selected }) {
            showBanner("No power lines detected. Draw a stroke along any wire to remove it.")
            return
        }
        rebuildMaskFromRegions(updated)
        applyErase(thinWireMode = true, description = "Remove power lines")
    }

    /** 1-tap Remove all sensor dust spots. */
    fun removeAllDustSpots() {
        val updated = _state.value.detectedRegions.map { r ->
            r.copy(selected = r.category == DetectionCategory.DUST_SPOT)
        }
        if (updated.none { it.selected }) {
            showBanner("No dust spots detected.")
            return
        }
        rebuildMaskFromRegions(updated)
        applyErase(thinWireMode = false, description = "Remove dust spots")
    }

    private fun rebuildMaskFromRegions(regions: List<DetectedRegion>) {
        val st = _state.value
        if (st.maskWidth <= 0 || st.maskHeight <= 0) return
        activeMask = segmentMask.fromRegions(regions, st.maskWidth, st.maskHeight, includePersonShadows = true)
        _state.update {
            it.copy(
                detectedRegions = regions,
                maskRevision = it.maskRevision + 1,
                hasMask = MaskEngine.coverageFraction(activeMask) > 0.0005f,
            )
        }
    }

    fun paintBrushStroke(nx0: Float, ny0: Float, nx1: Float, ny1: Float) {
        val st = _state.value
        if (st.maskWidth <= 0 || st.maskHeight <= 0) return
        val radiusPx = (st.brushSizeFraction * minOf(st.maskWidth, st.maskHeight)).coerceAtLeast(3f)
        MaskEngine.paintStroke(
            mask = activeMask,
            width = st.maskWidth,
            height = st.maskHeight,
            x0 = nx0 * st.maskWidth,
            y0 = ny0 * st.maskHeight,
            x1 = nx1 * st.maskWidth,
            y1 = ny1 * st.maskHeight,
            radiusPx = if (st.activeTool == EraserTool.WIRES) (radiusPx * 0.45f).coerceAtLeast(2.5f) else radiusPx,
            hardness = st.brushHardness,
            erase = st.brushEraseMode,
        )
        _state.update {
            it.copy(
                maskRevision = it.maskRevision + 1,
                hasMask = MaskEngine.coverageFraction(activeMask) > 0.0003f,
            )
        }
    }

    fun onBrushStrokeFinished() {
        val st = _state.value
        val bmp = st.currentBitmap ?: return
        if (!st.edgeSnapping || st.brushEraseMode || !st.hasMask) return
        viewModelScope.launch {
            activeMask = segmentMask.snapBrushMaskToEdges(bmp, activeMask, st.maskWidth, st.maskHeight, radius = 3)
            _state.update { it.copy(maskRevision = it.maskRevision + 1) }
        }
    }

    fun onTapCanvas(normX: Float, normY: Float) {
        val st = _state.value
        val bmp = st.currentBitmap ?: return
        // First check if tap hit a detected region box
        val hit = st.detectedRegions.firstOrNull { r ->
            normX in r.left..r.right && normY in r.top..r.bottom
        }
        if (hit != null && (st.activeTool == EraserTool.AUTO || st.activeTool == EraserTool.PEOPLE || st.activeTool == EraserTool.WIRES)) {
            toggleRegion(hit.id)
            return
        }
        // Promptable tap-to-select segmentation (Objects / Move tools)
        if (st.activeTool == EraserTool.OBJECTS || st.activeTool == EraserTool.MOVE || st.tapSelectMode) {
            viewModelScope.launch {
                _state.update { it.copy(processing = true, processingLabel = "Selecting object…", progress = 0.5f) }
                val seg = segmentMask.fromTap(
                    bitmap = bmp,
                    normX = normX,
                    normY = normY,
                    maskW = st.maskWidth,
                    maskH = st.maskHeight,
                    allowPromptableSam = st.budget?.allowPromptableSegmentation == true,
                )
                activeMask = if (st.activeTool == EraserTool.MOVE) seg else MaskEngine.union(activeMask, seg)
                _state.update {
                    it.copy(
                        processing = false,
                        progress = 1f,
                        maskRevision = it.maskRevision + 1,
                        hasMask = MaskEngine.coverageFraction(activeMask) > 0.0005f,
                    )
                }
            }
        }
    }

    fun clearMask() {
        val st = _state.value
        if (st.maskWidth > 0 && st.maskHeight > 0) {
            activeMask = MaskEngine.createEmpty(st.maskWidth, st.maskHeight)
        }
        _state.update {
            it.copy(
                detectedRegions = it.detectedRegions.map { r -> r.copy(selected = false) },
                maskRevision = it.maskRevision + 1,
                hasMask = false,
            )
        }
    }

    fun setBrushSize(v: Float) = _state.update { it.copy(brushSizeFraction = v.coerceIn(0.012f, 0.14f)) }
    fun setBrushHardness(v: Float) = _state.update { it.copy(brushHardness = v.coerceIn(0.1f, 1f)) }
    fun setBrushEraseMode(erase: Boolean) = _state.update { it.copy(brushEraseMode = erase) }
    fun setEdgeSnapping(enabled: Boolean) = _state.update { it.copy(edgeSnapping = enabled) }
    fun setTapSelectMode(enabled: Boolean) = _state.update { it.copy(tapSelectMode = enabled) }
    fun setReflectionStrength(v: Float) = _state.update { it.copy(reflectionStrength = v.coerceIn(0f, 1f)) }
    fun setHazeStrength(v: Float) = _state.update { it.copy(hazeStrength = v.coerceIn(0f, 1f)) }
    fun setStraightenAngle(deg: Float) = _state.update { it.copy(straightenAngleDeg = deg.coerceIn(-15f, 15f)) }
    fun toggleCompareSlider() = _state.update { it.copy(compareSliderEnabled = !it.compareSliderEnabled) }
    fun setCompareSplit(f: Float) = _state.update { it.copy(compareSplit = f.coerceIn(0.05f, 0.95f)) }
    fun setExportFormat(f: EraserExportFormat) = _state.update { it.copy(exportFormat = f) }
    fun setExportQuality(q: Int) = _state.update { it.copy(exportQuality = q.coerceIn(80, 100)) }

    /** Executes Magic Eraser inpainting on the current mask (handles OOM gracefully by downscaling). */
    fun applyErase(thinWireMode: Boolean = _state.value.activeTool == EraserTool.WIRES, description: String = "Erase object") {
        val st = _state.value
        val src = st.currentBitmap ?: return
        val budget = st.budget ?: return
        if (!st.hasMask) {
            showBanner("Select or paint an area first.")
            return
        }
        val maskSnapshot = activeMask.copyOf()
        lastAppliedMask = maskSnapshot
        lastAppliedBase = src.copy(Bitmap.Config.ARGB_8888, true)
        lastAppliedThinWire = thinWireMode
        lastVariationSeed = 1

        runInpaintInternal(src, maskSnapshot, st.maskWidth, st.maskHeight, budget, thinWireMode, seed = 1, description = description)
    }

    /** Generates a new fill variation for the most recent removal ("Try again"). */
    fun tryAgainVariation() {
        val base = lastAppliedBase ?: return
        val mask = lastAppliedMask ?: return
        val st = _state.value
        val budget = st.budget ?: return
        lastVariationSeed++
        runInpaintInternal(
            src = base,
            maskSnapshot = mask,
            maskW = st.maskWidth,
            maskH = st.maskHeight,
            budget = budget,
            thinWireMode = lastAppliedThinWire,
            seed = lastVariationSeed,
            description = "Fill variation #$lastVariationSeed",
        )
    }

    private fun runInpaintInternal(
        src: Bitmap,
        maskSnapshot: ByteArray,
        maskW: Int,
        maskH: Int,
        budget: EraserTierBudget,
        thinWireMode: Boolean,
        seed: Int,
        description: String,
    ) {
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = if (thinWireMode) "Removing wires…" else "Removing & filling…", progress = 0.05f) }
            val settings = settingsRepo.settings.first()
            val allowCloud = settings.cloudEnhancementEnabled && settings.cloudConsentAccepted
            val result = try {
                inpaint(
                    source = src,
                    mask = maskSnapshot,
                    maskW = maskW,
                    maskH = maskH,
                    budget = budget,
                    thinWireMode = thinWireMode,
                    variationSeed = seed,
                    allowCloud = allowCloud,
                    onProgress = { p -> _state.update { it.copy(progress = p) } },
                )
            } catch (_: OutOfMemoryError) {
                // Section 13: automatically lower resolution on low-memory devices and continue
                val smaller = Bitmap.createScaledBitmap(src, (src.width * 0.65f).toInt().coerceAtLeast(256), (src.height * 0.65f).toInt().coerceAtLeast(256), true)
                inpaint(smaller, maskSnapshot, maskW, maskH, budget.copy(tileSize = 512), thinWireMode, seed, allowCloud)
            }

            val box = MaskEngine.boundingBoxNormalised(maskSnapshot, maskW, maskH)
            val regionMeta = box?.let {
                GeneratedRegionMeta(
                    tool = _state.value.activeTool.label,
                    left = it[0], top = it[1], right = it[2], bottom = it[3],
                    source = when {
                        result.usedCloud -> "cloud"
                        result.usedMlModel -> "on-device-litert"
                        else -> "on-device-patchmatch"
                    },
                )
            }
            pushHistoryStep(_state.value.activeTool, description, result.bitmap, regionMeta)
            clearMask()
            _state.update {
                it.copy(
                    processing = false,
                    progress = 1f,
                    canTryAgain = true,
                    lastQualityReport = result.quality,
                    bannerMessage = result.quality.warningMessage
                        ?: "${result.engineLabel} · ${"%.1f".format(result.elapsedMs / 1000f)} s",
                )
            }
        }
    }

    fun applyReflectionRemoval() {
        val src = _state.value.currentBitmap ?: return
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Reducing glass reflections…", progress = 0.4f) }
            val res = specializedTools.removeReflection(src, _state.value.reflectionStrength)
            pushHistoryStep(EraserTool.REFLECTION, "Reduce reflections (${(_state.value.reflectionStrength * 100).toInt()}%)", res.bitmap, null)
            _state.update {
                it.copy(
                    processing = false,
                    progress = 1f,
                    bannerMessage = res.lowConfidenceNotice ?: "Reflections reduced",
                )
            }
        }
    }

    fun applyLensFix() {
        val src = _state.value.currentBitmap ?: return
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Cleaning lens haze…", progress = 0.4f) }
            val fixed = specializedTools.cleanLensSmudges(src, _state.value.hazeStrength)
            pushHistoryStep(EraserTool.LENS_FIX, "Fix haze (${(_state.value.hazeStrength * 100).toInt()}%)", fixed, null)
            _state.update { it.copy(processing = false, progress = 1f, bannerMessage = "Haze & glow reduced") }
        }
    }

    /** Straighten horizon & auto Smart Fill empty corners (Section 5.8). */
    fun applyStraightenSmartFill() {
        val st = _state.value
        val src = st.currentBitmap ?: return
        val budget = st.budget ?: return
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Filling straightened edges…", progress = 0.1f) }
            val out = specializedTools.straightenAndSmartFill(src, st.straightenAngleDeg, budget) { p ->
                _state.update { it.copy(progress = p) }
            }
            pushHistoryStep(
                EraserTool.EXPAND,
                "Smart Fill edges (${"%.1f".format(st.straightenAngleDeg)}°)",
                out,
                GeneratedRegionMeta("SmartFill", 0f, 0f, 1f, 1f),
            )
            _state.update { it.copy(processing = false, progress = 1f, straightenAngleDeg = 0f, bannerMessage = "Edges filled seamlessly") }
        }
    }

    fun selectOutpaintPreset(preset: OutpaintPreset) {
        val st = _state.value
        val bmp = st.currentBitmap ?: return
        val maxF = st.budget?.maxOutpaintFactor ?: 1.25f
        val pad = outpaint.paddingForPreset(bmp.width, bmp.height, preset, maxF)
        _state.update { it.copy(outpaintPreset = preset, outpaintPadding = pad) }
    }

    fun setOutpaintPadding(pad: OutpaintPadding) = _state.update { it.copy(outpaintPreset = OutpaintPreset.FREE, outpaintPadding = pad) }

    fun generateOutpaint() {
        val st = _state.value
        val src = st.currentBitmap ?: return
        val budget = st.budget ?: return
        if (!st.outpaintPadding.isNonZero) {
            showBanner("Choose a ratio or expand an edge first.")
            return
        }
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Expanding background…", progress = 0.05f) }
            val settings = settingsRepo.settings.first()
            val res = outpaint(
                source = src,
                padding = st.outpaintPadding,
                budget = budget,
                variationCount = if (budget.allowOutpaintMl) 3 else 1,
                allowCloud = settings.cloudEnhancementEnabled && settings.cloudConsentAccepted,
                onProgress = { p -> _state.update { it.copy(progress = p) } },
            )
            _state.update {
                it.copy(
                    processing = false,
                    progress = 1f,
                    outpaintVariations = res.variations,
                    outpaintSelectedVariation = 0,
                    outpaintIsBasicFallback = res.isBasicFallback,
                    bannerMessage = if (res.isBasicFallback) {
                        "Basic edge fill applied (device tier limit). Swipe or tap Apply."
                    } else {
                        "${res.variations.size} variations ready — swipe to compare, then tap Apply."
                    },
                )
            }
        }
    }

    fun selectOutpaintVariation(index: Int) {
        _state.update { st ->
            st.copy(outpaintSelectedVariation = index.coerceIn(0, (st.outpaintVariations.size - 1).coerceAtLeast(0)))
        }
    }

    fun commitOutpaintVariation() {
        val st = _state.value
        val chosen = st.outpaintVariations.getOrNull(st.outpaintSelectedVariation) ?: return
        viewModelScope.launch {
            val copy = chosen.copy(Bitmap.Config.ARGB_8888, true)
            pushHistoryStep(
                EraserTool.EXPAND,
                "Expand background (${st.outpaintPreset.label})",
                copy,
                GeneratedRegionMeta("Expand", 0f, 0f, 1f, 1f, if (st.outpaintIsBasicFallback) "basic-fill" else "on-device"),
            )
            clearOutpaintPreview()
            val maskW = minOf(512, copy.width)
            val maskH = (maskW * copy.height / copy.width.coerceAtLeast(1)).coerceAtLeast(32)
            activeMask = MaskEngine.createEmpty(maskW, maskH)
            _state.update { it.copy(maskWidth = maskW, maskHeight = maskH, maskRevision = it.maskRevision + 1, bannerMessage = "Background expanded") }
        }
    }

    private fun clearOutpaintPreview() {
        _state.value.outpaintVariations.forEach { runCatching { it.recycle() } }
        _state.update { it.copy(outpaintVariations = emptyList(), outpaintSelectedVariation = 0) }
    }

    fun updateMoveTransform(dx: Float, dy: Float, scaleMul: Float = 1f, rotDeltaDeg: Float = 0f): Boolean {
        val st = _state.value
        val bbox = MaskEngine.boundingBoxNormalised(activeMask, st.maskWidth, st.maskHeight)
        val origCx = if (bbox != null) (bbox[0] + bbox[2]) * 0.5f else 0.5f
        val origCy = if (bbox != null) (bbox[1] + bbox[3]) * 0.5f else 0.5f
        val (snappedX, snappedY, snapped) = moveSubject.snapToRuleOfThirds(
            origCx, origCy,
            st.moveTransform.offsetX + dx,
            st.moveTransform.offsetY + dy,
        )
        _state.update {
            it.copy(
                moveTransform = it.moveTransform.copy(
                    offsetX = snappedX.coerceIn(-0.6f, 0.6f),
                    offsetY = snappedY.coerceIn(-0.6f, 0.6f),
                    scale = (it.moveTransform.scale * scaleMul).coerceIn(0.4f, 2.2f),
                    rotationDeg = it.moveTransform.rotationDeg + rotDeltaDeg,
                ),
                moveSnappedToGrid = snapped,
            )
        }
        return snapped
    }

    fun applyMoveSubject() {
        val st = _state.value
        val src = st.currentBitmap ?: return
        val budget = st.budget ?: return
        if (!st.hasMask) {
            showBanner("Tap a subject to select it before moving.")
            return
        }
        val maskCopy = activeMask.copyOf()
        viewModelScope.launch {
            _state.update { it.copy(processing = true, processingLabel = "Moving subject & filling…", progress = 0.1f) }
            val result = moveSubject(src, maskCopy, st.maskWidth, st.maskHeight, st.moveTransform, budget) { p ->
                _state.update { it.copy(progress = p) }
            }
            val box = MaskEngine.boundingBoxNormalised(maskCopy, st.maskWidth, st.maskHeight)
            pushHistoryStep(
                EraserTool.MOVE,
                "Move subject",
                result,
                box?.let { GeneratedRegionMeta("MoveSubject", it[0], it[1], it[2], it[3]) },
            )
            clearMask()
            _state.update { it.copy(processing = false, progress = 1f, moveTransform = SubjectTransform(), moveSnappedToGrid = false, bannerMessage = "Subject moved") }
        }
    }

    fun undo() {
        if (historyIndex <= 0) return
        viewModelScope.launch {
            historyIndex--
            val entry = undoStack[historyIndex]
            val bmp = historyStore.loadBitmap(entry) ?: return@launch
            _state.update {
                it.copy(
                    currentBitmap = bmp,
                    canUndo = historyIndex > 0,
                    canRedo = historyIndex < undoStack.lastIndex,
                    generatedRegions = undoStack.take(historyIndex + 1).mapNotNull { e -> e.generatedRegion },
                )
            }
        }
    }

    fun redo() {
        if (historyIndex >= undoStack.lastIndex) return
        viewModelScope.launch {
            historyIndex++
            val entry = undoStack[historyIndex]
            val bmp = historyStore.loadBitmap(entry) ?: return@launch
            _state.update {
                it.copy(
                    currentBitmap = bmp,
                    canUndo = historyIndex > 0,
                    canRedo = historyIndex < undoStack.lastIndex,
                    generatedRegions = undoStack.take(historyIndex + 1).mapNotNull { e -> e.generatedRegion },
                )
            }
        }
    }

    private suspend fun pushHistoryStep(
        tool: EraserTool,
        description: String,
        bitmap: Bitmap,
        region: GeneratedRegionMeta?,
    ) {
        if (historyIndex < undoStack.lastIndex) {
            undoStack.subList(historyIndex + 1, undoStack.size).clear()
        }
        val entry = historyStore.saveStep(_state.value.photoKey, nextStepId++, tool, description, bitmap, region)
        undoStack += entry
        if (undoStack.size > EditHistoryStore.MAX_PERSISTED_STEPS) {
            undoStack.removeAt(0)
        }
        historyIndex = undoStack.lastIndex
        _state.update {
            it.copy(
                currentBitmap = bitmap,
                canUndo = historyIndex > 0,
                canRedo = false,
                generatedRegions = undoStack.mapNotNull { e -> e.generatedRegion },
            )
        }
    }

    fun downloadRecommendedInpaintModel() {
        val spec = ModelCatalog.byKind(ModelKind.INPAINT_LAMA) ?: return
        viewModelScope.launch {
            modelManager.download(spec).collect { dl ->
                when (dl) {
                    is ModelDownloadState.Ready -> _state.update {
                        it.copy(showModelDownloadBanner = false, bannerMessage = "AI inpainting model ready on-device.")
                    }
                    is ModelDownloadState.Error -> _state.update {
                        it.copy(bannerMessage = dl.message)
                    }
                    else -> Unit
                }
            }
        }
    }

    fun dismissModelBanner() = _state.update { it.copy(showModelDownloadBanner = false) }
    fun dismissBanner() = _state.update { it.copy(bannerMessage = null) }

    fun saveCopy(replaceOriginal: Boolean = false) {
        val st = _state.value
        val bmp = st.currentBitmap ?: return
        if (st.saving) return
        viewModelScope.launch {
            _state.update { it.copy(saving = true) }
            try {
                val settings = settingsRepo.settings.first()
                val provenance = EditProvenance(
                    feature = "Magic Eraser",
                    toolsUsed = undoStack.drop(1).map { it.tool.label }.ifEmpty { listOf("Magic Eraser") },
                    generatedRegions = st.generatedRegions,
                    modelSummary = if (modelManager.installedFile(ModelKind.INPAINT_LAMA) != null) {
                        "LaMa-Dilated FP16 (${st.delegateLabel})"
                    } else {
                        "Native C++ PatchMatch NEON"
                    },
                    usedCloud = false,
                )
                val saved = exportEraser(
                    bitmap = bmp,
                    originalFile = sourceCacheFile,
                    provenance = provenance,
                    format = st.exportFormat,
                    jpegQuality = st.exportQuality,
                    keepLocation = settings.geotag,
                )
                if (replaceOriginal && st.sourceUri != null && st.sourceUri.startsWith("content://")) {
                    runCatching { mediaRepo.delete(listOf(st.sourceUri)) }
                }
                _events.tryEmit("Saved ${saved.displayName}")
            } catch (t: Throwable) {
                showBanner("Save failed: ${t.message}")
            } finally {
                _state.update { it.copy(saving = false) }
            }
        }
    }

    private fun showBanner(msg: String) = _state.update { it.copy(bannerMessage = msg) }

    private fun copyUriToTemp(uriString: String): File {
        val uri = Uri.parse(uriString)
        if (uri.scheme == "file" && uri.path != null) {
            return File(uri.path!!)
        }
        val tmp = File(context.cacheDir, "eraser_src_${System.nanoTime()}.jpg")
        context.contentResolver.openInputStream(uri)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: error("Cannot read $uriString")
        return tmp
    }

    private fun decodeUprightBounded(file: File, maxLongEdge: Int): Bitmap {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        var sample = 1
        while (maxOf(opts.outWidth, opts.outHeight) / (sample * 2) >= maxLongEdge) sample *= 2
        val raw = BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }) ?: error("Unable to decode image")
        val rot = runCatching { ExifInterface(file.absolutePath).rotationDegrees }.getOrDefault(0)
        val longEdge = maxOf(raw.width, raw.height).toFloat()
        val sc = if (longEdge > maxLongEdge) maxLongEdge / longEdge else 1f
        if (rot == 0 && sc == 1f) return raw
        val m = Matrix().apply {
            if (rot != 0) postRotate(rot.toFloat())
            if (sc != 1f) postScale(sc, sc)
        }
        val out = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (out !== raw) raw.recycle()
        return out
    }
}
