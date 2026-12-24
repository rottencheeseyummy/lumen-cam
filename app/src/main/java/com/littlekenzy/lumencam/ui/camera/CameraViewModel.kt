package com.littlekenzy.lumencam.ui.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.view.Surface
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.camera.capability.CameraCapabilityDetector
import com.littlekenzy.lumencam.camera.util.CameraMath
import com.littlekenzy.lumencam.di.CameraPipelineFactory
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.CameraControllerFactory
import com.littlekenzy.lumencam.domain.camera.CameraSessionState
import com.littlekenzy.lumencam.domain.camera.ExposureInfo
import com.littlekenzy.lumencam.domain.camera.RecordingSpec
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.CameraLens
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FeatureFlags
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.domain.model.SessionConfig
import com.littlekenzy.lumencam.domain.model.StabilizationMode
import com.littlekenzy.lumencam.domain.model.SuperResZoomMode
import com.littlekenzy.lumencam.domain.model.TimerMode
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.model.VideoResolution
import com.littlekenzy.lumencam.domain.model.ZoomMath
import com.littlekenzy.lumencam.domain.repository.DeviceProfileRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.domain.usecase.CapturePhotoUseCase
import com.littlekenzy.lumencam.domain.usecase.GetAvailableModesUseCase
import com.littlekenzy.lumencam.domain.usecase.ObserveGalleryUseCase
import com.littlekenzy.lumencam.domain.usecase.ResolveQualityProfileUseCase
import com.littlekenzy.lumencam.domain.usecase.SaveVideoUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.CaptureBurstUseCase
import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotCaptureProgress
import com.littlekenzy.lumencam.feature.eraser.ml.LiveLensHazeAnalyzer
import com.littlekenzy.lumencam.feature.lutstudio.data.LutStudioRepository
import com.littlekenzy.lumencam.feature.lutstudio.data.UsageRanker
import com.littlekenzy.lumencam.feature.lutstudio.domain.ApplyLookUseCase
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import com.littlekenzy.lumencam.feature.lutstudio.domain.TrackUsageUseCase
import com.littlekenzy.lumencam.feature.lutstudio.worker.RecordingGuard
import com.littlekenzy.lumencam.feature.superres.domain.CaptureSuperResZoomUseCase
import com.littlekenzy.lumencam.feature.superres.domain.SuperResBudget
import com.littlekenzy.lumencam.feature.superres.domain.SuperResProgress
import com.littlekenzy.lumencam.rendering.GlassRegion
import com.littlekenzy.lumencam.rendering.PreviewRect
import com.littlekenzy.lumencam.util.HardwareKeyBus
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import kotlin.math.pow
import kotlin.math.roundToInt

/** One-shot UI side effects (sound / haptics / permission prompts). */
sealed interface CameraEvent {
    data object ShutterFeedback : CameraEvent
    data object RecordStartFeedback : CameraEvent
    data object RecordStopFeedback : CameraEvent
    data object RequestMicPermission : CameraEvent
    data object OpenCleanShotReview : CameraEvent
    data class LightHaptic(val strong: Boolean = false) : CameraEvent
}

/**
 * Orchestrates the camera screen: device profile → session config → controller
 * (CameraX or Camera2) → GPU renderer, plus capture, recording, Live Photo, EIS,
 * look/filters and manual controls.
 *
 * Session (re)configuration requests are funnelled through a CONFLATED channel and a
 * mutex, so rapid UI changes (mode swipes, lens taps) coalesce into at most one pending
 * rebind and never race each other.
 */
@HiltViewModel
class CameraViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val profileRepo: DeviceProfileRepository,
    private val settingsRepo: SettingsRepository,
    private val controllerFactory: CameraControllerFactory,
    pipelineFactory: CameraPipelineFactory,
    private val flags: FeatureFlags,
    private val resolveQuality: ResolveQualityProfileUseCase,
    private val availableModes: GetAvailableModesUseCase,
    private val capturePhoto: CapturePhotoUseCase,
    private val saveVideo: SaveVideoUseCase,
    observeGallery: ObserveGalleryUseCase,
    private val keyBus: HardwareKeyBus,
    private val detector: CameraCapabilityDetector,
    private val captureCleanShotBurst: CaptureBurstUseCase,
    private val captureSuperResZoom: CaptureSuperResZoomUseCase,
    private val lutStudioRepo: LutStudioRepository,
    private val applyLook: ApplyLookUseCase,
    private val trackLutUsage: TrackUsageUseCase,
) : ViewModel() {

    val renderer = pipelineFactory.createRenderer()
    private val recorder = pipelineFactory.createRecorder(renderer)
    private val live = pipelineFactory.createLivePhoto(renderer)
    private val stabilizer = pipelineFactory.createStabilizer()

    private val _state = MutableStateFlow(CameraUiState())
    val state: StateFlow<CameraUiState> = _state.asStateFlow()
    val renderStats = renderer.stats
    val histogram = renderer.histogram
    val rendererError = renderer.error
    private val _exposure = MutableStateFlow<ExposureInfo?>(null)
    /** Live AE/AF readout (5 Hz) kept out of the main UI state to avoid full recompositions. */
    val exposure: StateFlow<ExposureInfo?> = _exposure.asStateFlow()

    private val _events = MutableSharedFlow<CameraEvent>(extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val events: SharedFlow<CameraEvent> = _events

    private var controller: CameraController? = null
    private val controllerJobs = mutableListOf<Job>()
    private val sessionMutex = Mutex()
    private val bindRequests = Channel<Unit>(Channel.CONFLATED)
    private var lastBound: SessionConfig? = null
    @Volatile private var started = false
    private var deviceOrientation = 0
    private var displayRotation = Surface.ROTATION_0
    private var burstJob: Job? = null
    private var cleanShotJob: Job? = null
    private var quickEraseJob: Job? = null
    private var timerJob: Job? = null
    private var messageJob: Job? = null
    private var lookPersistJob: Job? = null
    private var recordingStartMs = 0L
    private var cameraPrefsRestored = false
    private val lensHazeAnalyzer = LiveLensHazeAnalyzer()
    private val opticsCache = HashMap<String, Pair<Float, Float>?>()
    /** Frame rate the Live Photo buffer should run at, 0 = off. */
    private val liveFps = MutableStateFlow(0)

    init {
        viewModelScope.launch {
            val profile = runCatching { profileRepo.profile() }.getOrElse {
                showMessage("Couldn't read the cameras on this device.")
                return@launch
            }
            if (profile.lenses.isEmpty()) {
                _state.update { it.copy(loading = false, profile = profile, session = CameraSessionState.Error("No usable camera found on this device.", false)) }
                return@launch
            }
            val settings = settingsRepo.settings.first()
            val lens = profile.defaultLens
            val caps = profile.capabilitiesFor(lens)
            val modes = availableModes(flags, caps)
            val restoredMode = if (settings.lastCaptureMode in modes) settings.lastCaptureMode else CaptureMode.PHOTO
            // Never cold-start with the flashlight torch blazing unexpectedly; preserve OFF/AUTO/ON.
            val restoredFlash = if (settings.flashMode == FlashMode.TORCH) FlashMode.OFF else settings.flashMode
            cameraPrefsRestored = true
            _state.update {
                it.copy(
                    loading = false,
                    profile = profile,
                    settings = settings,
                    lens = lens,
                    caps = caps,
                    zoom = lens?.zoomRatio ?: 1f,
                    quality = resolveQuality(profile, settings, flags),
                    modes = modes,
                    mode = restoredMode,
                    flash = if (restoredMode.isVideo) FlashMode.OFF else restoredFlash,
                    timer = if (restoredMode.isVideo) TimerMode.OFF else settings.timerMode,
                    hdr = settings.hdrEnabled,
                    peaking = settings.focusPeaking,
                    zebra = settings.zebraStripes,
                    histogram = settings.histogramEnabled,
                    look = it.look.copy(
                        filter = FilterPreset.byId(settings.lastFilterId),
                        filterIntensity = settings.filterIntensity,
                        adjustments = settings.lookAdjustments,
                        curve = settings.toneCurve,
                        portrait = it.look.portrait.copy(strength = settings.portraitStrength),
                    ),
                )
            }
            requestBind()
        }

        viewModelScope.launch {
            settingsRepo.settings.collect { s ->
                val before = _state.value
                _state.update { st ->
                    val restoredLook = if (!cameraPrefsRestored) {
                        st.look.copy(
                            filter = FilterPreset.byId(s.lastFilterId),
                            filterIntensity = s.filterIntensity,
                            adjustments = s.lookAdjustments,
                            curve = s.toneCurve,
                            portrait = st.look.portrait.copy(strength = s.portraitStrength),
                        )
                    } else st.look
                    st.copy(
                        settings = s,
                        look = restoredLook,
                        quality = st.profile?.let { resolveQuality(it, s, flags) } ?: st.quality,
                    )
                }
                keyBus.isListening = started && s.volumeKeyShutter
                val after = _state.value
                renderer.setQuality(after.quality)
                renderer.setGlassReflectivity(s.glassReflectivity)
                if (before.settings.force100xZoom != s.force100xZoom && !s.force100xZoom) {
                    val split = ZoomMath.split(after.zoom, after.caps?.zoomRange, force100x = false)
                    if (split.displayZoom != after.zoom) {
                        _state.update { it.copy(zoom = split.displayZoom) }
                    }
                    controller?.setZoomRatio(split.hardwareZoom)
                    renderer.setExtraDigitalZoom(split.extraDigitalZoom)
                }
                if (before.settings.aspectRatio != s.aspectRatio || before.quality != after.quality ||
                    before.settings.saveRawWithJpeg != s.saveRawWithJpeg || before.settings.preferCamera2 != s.preferCamera2 ||
                    before.settings.videoResolution != s.videoResolution || before.settings.videoFps != s.videoFps ||
                    before.settings.stabilization != s.stabilization || before.settings.livePhoto != s.livePhoto ||
                    before.settings.jpegQuality != s.jpegQuality
                ) requestBind()
                updateLivePhoto()
            }
        }

        viewModelScope.launch { for (r in bindRequests) bindSession() }

        viewModelScope.launch {
            observeGallery().collect { list -> _state.update { it.copy(lastMedia = list.firstOrNull()) } }
        }
        viewModelScope.launch {
            recorder.state.collect { rs ->
                RecordingGuard.isRecordingVideo = rs is com.littlekenzy.lumencam.domain.camera.RecordingState.Recording
                _state.update { it.copy(recording = rs) }
            }
        }
        viewModelScope.launch {
            lutStudioRepo.ensureSeeded()
            val launchTpl = lutStudioRepo.getLaunchTemplate()
            if (launchTpl != null) {
                val tier = _state.value.settings.tierOverride ?: _state.value.profile?.detectedTier ?: DeviceTier.MID
                applyLook.applyTemplate(launchTpl, tier)
            }
        }
        viewModelScope.launch {
            combine(
                lutStudioRepo.observeMostUsedTemplates(8),
                lutStudioRepo.templates,
                lutStudioRepo.luts,
                ActiveLut3DRegistry.active,
            ) { mostUsed, tpls, luts, active3D ->
                Triple(mostUsed, tpls, luts to active3D)
            }.collect { (mostUsed, tpls, pair) ->
                val (luts, active3D) = pair
                val shelfLimit = _state.value.settings.lutMostUsedShelfSize.coerceIn(4, 8)
                _state.update {
                    it.copy(
                        mostUsedTemplates = mostUsed.take(shelfLimit),
                        studioTemplates = tpls,
                        importedLuts = luts,
                        activeCustomLutName = active3D?.takeIf { p -> p.isValid && p.intensity > 0.001f }?.title,
                    )
                }
                if (active3D != null) renderer.requestRender()
            }
        }
        viewModelScope.launch { keyBus.shutter.collect { onShutter() } }
        viewModelScope.launch {
            _state.map { it.effectiveLook() }.distinctUntilChanged().collect { renderer.setLook(it) }
        }
        viewModelScope.launch {
            _state.map { Triple(it.peaking, it.zebra, (it.histogram || it.settings.lensDirtWarning) && it.quality.histogram) }.distinctUntilChanged()
                .collect { (p, z, h) -> renderer.setAssists(p, z, h) }
        }
        viewModelScope.launch { live.isArmed.collect { armed -> _state.update { it.copy(liveArmed = armed) } } }
        viewModelScope.launch {
            // Follow the scene size: the clip must have the shape of the current viewfinder, also
            // after switching the aspect ratio, the lens or coming back from Video.
            combine(liveFps, renderer.sceneSize, deviceRunsHot()) { fps, size, hot -> (if (hot) minOf(fps, 30) else fps) to size }
                .distinctUntilChanged()
                .collectLatest { (fps, size) ->
                    val (w, h) = size
                    if (fps == 0 || w == 0) {
                        live.disarm()
                    } else {
                        delay(LIVE_SETTLE_MS) // the first frames of a new session can still change size
                        live.arm(w, h, fps)
                    }
                }
        }
        viewModelScope.launch(Dispatchers.Default) {
            renderer.histogram.collect { bins ->
                val st = _state.value
                if (st.settings.lutSmartSuggestions && st.studioTemplates.isNotEmpty()) {
                    val hint = UsageRanker.classifySceneFromHistogram(
                        histogram = bins,
                        isPortraitMode = st.mode == CaptureMode.PORTRAIT,
                        isHdr = st.hdr,
                        isActionFps60 = st.settings.videoFps >= 60,
                    )
                    val suggestions = UsageRanker.suggestForScene(
                        templates = st.studioTemplates,
                        scene = hint,
                        events = emptyList(),
                        nowMs = System.currentTimeMillis(),
                        limit = 3,
                    )
                    if (suggestions != st.smartSuggestions) {
                        _state.update { it.copy(smartSuggestions = suggestions) }
                    }
                }
                if (!st.settings.lensDirtWarning || !started || st.isRecording || st.cleanShotProgress.active) return@collect
                if (lensHazeAnalyzer.onHistogram(bins)) {
                    _state.update { it.copy(lensDirtBanner = "Lens looks dirty. Wipe it for a sharper photo.") }
                }
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    /** Camera screen visible (ON_START) and camera permission granted. */
    fun onStart() {
        started = true
        keyBus.isListening = _state.value.settings.volumeKeyShutter
        requestBind()
    }

    /** ON_STOP: release the camera so other apps can use it; finish any recording. */
    fun onStop() {
        started = false
        keyBus.isListening = false
        burstJob?.cancel()
        cleanShotJob?.cancel()
        quickEraseJob?.cancel()
        timerJob?.cancel()
        if (lookPersistJob?.isActive == true) persistLookDebounced(delayMs = 0L)
        _state.update { it.copy(countdown = null, burstCount = 0, cleanShotProgress = CleanShotCaptureProgress(), quickEraseUri = null) }
        viewModelScope.launch {
            sessionMutex.withLock {
                if (_state.value.isRecording) finishRecording()
                updateLivePhoto()
                stabilizer.stop()
                renderer.setStabilizer(null)
                controller?.stop()
                lastBound = null
                _state.update { it.copy(eisActive = false, aeAfLocked = false, focusPoint = null) }
            }
        }
    }

    fun onDisplayRotation(surfaceRotation: Int) {
        if (displayRotation == surfaceRotation) return
        displayRotation = surfaceRotation
        renderer.displayRotationDeg = CameraMath.surfaceRotationToDegrees(surfaceRotation)
        controller?.setDisplayRotation(surfaceRotation)
    }

    fun onDeviceOrientation(degrees: Int) {
        if (degrees == deviceOrientation) return
        deviceOrientation = degrees
        _state.update { it.copy(iconRotation = -degrees.toFloat()) }
    }

    private val renderedFrameRotation: Int
        get() = (deviceOrientation + CameraMath.surfaceRotationToDegrees(displayRotation)) % 360

    // --------------------------------------------------------------- session binding

    private fun requestBind() {
        bindRequests.trySend(Unit)
    }

    private fun chooseBackend(st: CameraUiState): CameraBackend {
        val lens = st.lens ?: return CameraBackend.CAMERAX
        // Use Camera2 TEMPLATE_RECORD for ALL Video mode recording (both 30 fps and 60 fps,
        // 1080p and 4K) so toggling 30 <-> 60 fps never tears down Camera2 <-> CameraX and
        // CONTROL_AE_TARGET_FPS_RANGE locks cleanly to [30, 30] or [60, 60] without OEM CameraX
        // Preview overrides.
        val wantsVideoCamera2 = st.mode == CaptureMode.VIDEO ||
            (st.mode.isVideo && st.settings.videoResolution == VideoResolution.UHD)
        val wantsProCamera2 = st.mode == CaptureMode.PRO &&
            ((st.settings.saveRawWithJpeg && flags.rawCapture && st.caps?.supportsRaw == true) || st.settings.preferCamera2)
        val wantsCamera2 = flags.camera2Backend && (wantsVideoCamera2 || wantsProCamera2)
        return if (wantsCamera2 && controllerFactory.isBackendAvailable(CameraBackend.CAMERA2, lens.cameraId)) CameraBackend.CAMERA2
        else CameraBackend.CAMERAX
    }

    private fun buildConfig(st: CameraUiState): SessionConfig? {
        val lens = st.lens ?: return null
        val caps = st.caps
        val fps = when (st.mode) {
            CaptureMode.VIDEO -> if (st.settings.videoFps >= 60) 60 else 30
            CaptureMode.SLOW_MOTION -> caps?.maxAeFps ?: 30
            else -> 30
        }
        return SessionConfig(
            lens = lens,
            mode = st.mode,
            aspect = st.aspect,
            quality = st.quality,
            flash = st.flash,
            captureRaw = st.mode == CaptureMode.PRO && st.settings.saveRawWithJpeg && caps?.supportsRaw == true && flags.rawCapture,
            stabilization = st.settings.stabilization,
            targetFps = fps,
            videoResolution = st.settings.videoResolution,
            useExtensions = flags.cameraXExtensions,
            hdr = st.hdr,
            livePhoto = st.mode == CaptureMode.PHOTO && st.settings.livePhoto && st.quality.livePhoto,
            jpegQuality = st.settings.jpegQuality,
        )
    }

    private suspend fun bindSession() = sessionMutex.withLock {
        if (!started) return@withLock
        val st = _state.value
        val config = buildConfig(st) ?: return@withLock
        val backend = chooseBackend(st)
        val current = controller
        val sameBackend = current?.backend == backend
        if (sameBackend && config.copy(flash = FlashMode.OFF) == lastBound?.copy(flash = FlashMode.OFF) &&
            current != null && current.state.value is CameraSessionState.Ready
        ) return@withLock

        if (!sameBackend) {
            current?.stop()
            controllerJobs.forEach { it.cancel() }
            controllerJobs.clear()
            val c = controllerFactory.create(backend)
            controller = c
            controllerJobs += viewModelScope.launch {
                c.state.collect { s ->
                    _state.update { it.copy(session = s) }
                    if (s is CameraSessionState.Error) showMessage(s.message)
                }
            }
            controllerJobs += viewModelScope.launch {
                c.exposureInfo.collect { info ->
                    _exposure.value = info
                    // Exact per-frame EIS timing: live exposure time + rolling-shutter readout skew.
                    if (info != null) stabilizer.updateFrameTiming(info.exposureTimeNs, info.rollingShutterSkewNs)
                }
            }
        }
        val c = controller!!
        c.setDisplayRotation(displayRotation)
        renderer.setQuality(config.quality)
        renderer.setMaxSceneLongEdge(
            if (config.mode.isVideo) config.videoResolution.longEdge else config.quality.previewMaxLongEdge,
        )
        c.setManualSettings(st.manual)
        c.start(config, renderer)
        lastBound = config
        _state.update { it.copy(backend = backend, aeAfLocked = false, focusPoint = null) }
        if (c.state.value is CameraSessionState.Ready) {
            val split = ZoomMath.split(_state.value.zoom, _state.value.caps?.zoomRange, _state.value.settings.force100xZoom)
            c.setZoomRatio(split.hardwareZoom)
            renderer.setExtraDigitalZoom(split.extraDigitalZoom)
            c.setFlashMode(_state.value.flash)
        }
        updateStabilization()
        updateLivePhoto()
    }

    // ----------------------------------------------------------------- user intents

    fun onModeSelected(mode: CaptureMode) {
        val st = _state.value
        if (mode == st.mode || st.isRecording) return
        if (mode.isVideo && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _events.tryEmit(CameraEvent.RequestMicPermission)
        }
        _state.update {
            it.copy(
                mode = mode,
                panel = if (mode == CaptureMode.PRO) CameraPanel.PRO else if (it.panel == CameraPanel.PRO) CameraPanel.NONE else it.panel,
                flash = if (mode.isVideo && it.flash != FlashMode.TORCH && it.flash != FlashMode.OFF) FlashMode.OFF else it.flash,
                timer = if (mode.isVideo) TimerMode.OFF else it.timer,
                manual = if (mode != CaptureMode.PRO) ManualSettings(evIndex = it.manual.evIndex) else it.manual,
            )
        }
        if (mode != CaptureMode.PRO) controller?.setManualSettings(_state.value.manual)
        viewModelScope.launch { settingsRepo.update { it.copy(lastCaptureMode = mode) } }
        _events.tryEmit(CameraEvent.LightHaptic())
        requestBind()
    }

    fun onLensSelected(lens: CameraLens) {
        val st = _state.value
        if (st.isRecording && lens.cameraId != st.lens?.cameraId) return
        val caps = st.profile?.capabilities?.get(lens.cameraId)
        val switchedCamera = lens.cameraId != st.lens?.cameraId
        _state.update {
            it.copy(
                lens = lens,
                caps = caps,
                zoom = lens.zoomRatio,
                modes = availableModes(flags, caps),
                aeAfLocked = if (switchedCamera) false else it.aeAfLocked,
                focusPoint = if (switchedCamera) null else it.focusPoint,
                showZoomSlider = if (switchedCamera) false else it.showZoomSlider,
            )
        }
        renderer.setExtraDigitalZoom(1f)
        if (lens.cameraId == st.lens?.cameraId) {
            controller?.setZoomRatio(lens.zoomRatio)
            updateStabilization()
        } else {
            if (_state.value.mode !in _state.value.modes) _state.update { it.copy(mode = CaptureMode.PHOTO) }
            requestBind()
        }
        _events.tryEmit(CameraEvent.LightHaptic())
    }

    fun onFlip() {
        val st = _state.value
        val profile = st.profile ?: return
        if (st.isRecording) return
        val target = if (st.lens?.facing == LensFacing.FRONT) profile.defaultLens else profile.frontLenses.firstOrNull()
        target?.let { onLensSelected(it) }
    }

    /** Pinch zoom: multiplies the current ratio, smoothly supporting up to 100× hybrid zoom. */
    fun onZoomBy(factor: Float) {
        val st = _state.value
        val range = st.caps?.zoomRange ?: return
        val boosted = if (st.settings.force100xZoom && st.zoom >= 6f && factor > 0f) {
            factor.pow(1.25f)
        } else factor
        applyDisplayZoom(st.zoom * boosted, range, st)
    }

    fun onZoomTo(ratio: Float) {
        val st = _state.value
        val range = st.caps?.zoomRange ?: return
        applyDisplayZoom(ratio, range, st)
    }

    fun onZoomLogFraction(fraction: Float) {
        val st = _state.value
        val range = st.caps?.zoomRange ?: return
        val maxZ = ZoomMath.effectiveMaxZoom(range, st.settings.force100xZoom)
        val target = ZoomMath.logFractionToZoom(fraction, range.lower, maxZ)
        applyDisplayZoom(target, range, st)
    }

    fun onToggleZoomSlider(show: Boolean? = null) {
        _state.update { it.copy(showZoomSlider = show ?: !it.showZoomSlider) }
    }

    private fun applyDisplayZoom(
        requestedZoom: Float,
        range: com.littlekenzy.lumencam.domain.model.FloatSpan,
        st: CameraUiState,
    ) {
        val split = ZoomMath.split(requestedZoom, range, st.settings.force100xZoom)
        val z = split.displayZoom
        if (z == st.zoom && split.extraDigitalZoom == st.extraDigitalZoom) return
        // Crossing into another physical lens of the same logical camera updates the chip.
        val lensForZoom = st.lensesForFacing.filter { it.cameraId == st.lens?.cameraId }
            .lastOrNull { split.hardwareZoom >= it.zoomRatio - 0.01f } ?: st.lens
        _state.update { it.copy(zoom = z, lens = lensForZoom ?: it.lens) }
        controller?.setZoomRatio(split.hardwareZoom)
        renderer.setExtraDigitalZoom(split.extraDigitalZoom)
        if (_state.value.eisActive) {
            (lensForZoom ?: st.lens)?.let { setStabilizerOptics(it, split.hardwareZoom) }
        }
    }

    fun onTapToFocus(viewX: Float, viewY: Float) {
        val prevEv = _state.value.manual.evIndex
        val (bx, by) = renderer.viewToBuffer(viewX, viewY)
        controller?.focusAndMeter(bx, by, lock = false)
        _state.update {
            it.copy(
                focusPoint = viewX to viewY,
                focusTick = it.focusTick + 1,
                aeAfLocked = false,
                manual = it.manual.copy(evIndex = 0),
                look = if (it.mode == CaptureMode.PORTRAIT) it.look.copy(portrait = it.look.portrait.copy(focusX = viewX, focusY = viewY)) else it.look,
            )
        }
        if (prevEv != 0) controller?.setManualSettings(_state.value.manual)
    }

    /** Long-press on the viewfinder: meters onto the tapped spot and locks AE/AF there. */
    fun onLongPressLock(viewX: Float, viewY: Float) {
        val prevEv = _state.value.manual.evIndex
        val (bx, by) = renderer.viewToBuffer(viewX, viewY)
        controller?.focusAndMeter(bx, by, lock = true)
        _state.update {
            it.copy(
                focusPoint = viewX to viewY,
                focusTick = it.focusTick + 1,
                aeAfLocked = true,
                manual = it.manual.copy(evIndex = 0),
                look = if (it.mode == CaptureMode.PORTRAIT) it.look.copy(portrait = it.look.portrait.copy(focusX = viewX, focusY = viewY)) else it.look,
            )
        }
        if (prevEv != 0) controller?.setManualSettings(_state.value.manual)
        _events.tryEmit(CameraEvent.LightHaptic(strong = true))
    }

    /** Toggles AE/AF Lock on the current metering point (button on FocusRing or AE/AF LOCK banner). */
    fun onToggleAeAfLock() {
        val st = _state.value
        val nextLocked = !st.aeAfLocked
        controller?.setAeAfLock(nextLocked)
        _state.update {
            it.copy(
                aeAfLocked = nextLocked,
                focusPoint = if (nextLocked) (it.focusPoint ?: (0.5f to 0.5f)) else null,
                focusTick = it.focusTick + 1,
                manual = if (nextLocked) it.manual else it.manual.copy(evIndex = 0),
            )
        }
        if (!nextLocked) controller?.setManualSettings(_state.value.manual)
        _events.tryEmit(CameraEvent.LightHaptic(strong = nextLocked))
    }

    fun onExposureCompensation(index: Int) {
        _state.update { it.copy(manual = it.manual.copy(evIndex = index)) }
        controller?.setManualSettings(_state.value.manual)
    }

    fun onCycleFlash() {
        val st = _state.value
        if (st.caps?.hasFlash != true) return
        val next = if (st.mode.isVideo) {
            if (st.flash == FlashMode.TORCH) FlashMode.OFF else FlashMode.TORCH
        } else when (st.flash) {
            FlashMode.OFF -> FlashMode.AUTO
            FlashMode.AUTO -> FlashMode.ON
            FlashMode.ON -> FlashMode.TORCH
            FlashMode.TORCH -> FlashMode.OFF
        }
        _state.update { it.copy(flash = next) }
        controller?.setFlashMode(next)
        viewModelScope.launch { settingsRepo.update { it.copy(flashMode = next) } }
    }

    fun onCycleTimer() {
        val next = when (_state.value.timer) {
            TimerMode.OFF -> TimerMode.THREE
            TimerMode.THREE -> TimerMode.TEN
            TimerMode.TEN -> TimerMode.OFF
        }
        _state.update { it.copy(timer = next) }
        viewModelScope.launch { settingsRepo.update { it.copy(timerMode = next) } }
    }

    fun onCycleAspect() {
        val next = when (_state.value.aspect) {
            AspectRatioMode.RATIO_4_3 -> AspectRatioMode.RATIO_16_9
            AspectRatioMode.RATIO_16_9 -> AspectRatioMode.RATIO_1_1
            AspectRatioMode.RATIO_1_1 -> AspectRatioMode.FULL
            AspectRatioMode.FULL -> AspectRatioMode.RATIO_4_3
        }
        viewModelScope.launch { settingsRepo.update { it.copy(aspectRatio = next) } }
    }

    fun onToggleHdr() {
        val next = !_state.value.hdr
        _state.update { it.copy(hdr = next) }
        viewModelScope.launch { settingsRepo.update { it.copy(hdrEnabled = next) } }
        requestBind()
    }

    fun onToggleLivePhoto() {
        viewModelScope.launch { settingsRepo.update { it.copy(livePhoto = !it.livePhoto) } }
    }

    fun onToggleSuperResZoom() {
        val next = if (_state.value.settings.superResZoomMode == SuperResZoomMode.OFF) {
            SuperResZoomMode.AUTO
        } else {
            SuperResZoomMode.OFF
        }
        _state.update { it.copy(settings = it.settings.copy(superResZoomMode = next)) }
        viewModelScope.launch { settingsRepo.update { it.copy(superResZoomMode = next) } }
        _events.tryEmit(CameraEvent.LightHaptic())
        showMessage(if (next == SuperResZoomMode.OFF) "Super-Res Zoom: Off" else "Super-Res Zoom: Auto")
    }

    fun onToggleVideoFps() {
        val next = if (_state.value.settings.videoFps >= 60) 30 else 60
        _state.update { it.copy(settings = it.settings.copy(videoFps = next)) }
        requestBind()
        viewModelScope.launch { settingsRepo.update { it.copy(videoFps = next) } }
        _events.tryEmit(CameraEvent.LightHaptic())
    }

    fun onTogglePanel(panel: CameraPanel) {
        _state.update { it.copy(panel = if (it.panel == panel) CameraPanel.NONE else panel) }
    }

    fun onFilterSelected(filter: FilterPreset) {
        ActiveLut3DRegistry.clear()
        _state.update { it.copy(look = it.look.copy(filter = filter), activeCustomLutName = null) }
        viewModelScope.launch { settingsRepo.update { it.copy(lastFilterId = filter.id, activeLutStudioTemplateId = "", activeLutStudioName = "") } }
        _events.tryEmit(CameraEvent.LightHaptic())
    }

    fun onApplyStudioTemplate(template: LookTemplate) = viewModelScope.launch {
        val st = _state.value
        val tier = st.settings.tierOverride ?: st.profile?.detectedTier ?: DeviceTier.MID
        val res = applyLook.applyTemplate(template, tier)
        _state.update {
            it.copy(
                look = it.look.copy(
                    filter = FilterPreset.byId(template.builtInFilterId),
                    filterIntensity = template.lutIntensity,
                    adjustments = template.adjustments.copy(
                        vignette = maxOf(template.adjustments.vignette, template.vignette),
                        grain = maxOf(template.adjustments.grain, template.filmGrain),
                        sharpen = maxOf(template.adjustments.sharpen, template.sharpness),
                    ),
                    curve = template.toneCurve,
                ),
                hdr = if (template.applyScope == com.littlekenzy.lumencam.feature.lutstudio.domain.TemplateApplyScope.EVERYTHING) {
                    template.hdrMode != "OFF"
                } else it.hdr,
                showQuickSwitchWheel = false,
            )
        }
        renderer.requestRender()
        showMessage(res.summaryText)
        _events.tryEmit(CameraEvent.LightHaptic(strong = true))
    }

    fun onApplyImportedLut(item: StoredLutItem) = viewModelScope.launch {
        val st = _state.value
        val tier = st.settings.tierOverride ?: st.profile?.detectedTier ?: DeviceTier.MID
        val res = applyLook.applySingleLut(item, tier)
        _state.update {
            it.copy(
                look = it.look.copy(filter = FilterPreset.ORIGINAL, filterIntensity = st.settings.lutDefaultIntensity),
                activeCustomLutName = item.title,
                showQuickSwitchWheel = false,
            )
        }
        renderer.requestRender()
        showMessage(res.summaryText)
        _events.tryEmit(CameraEvent.LightHaptic())
    }

    fun onToggleBakeLutIntoVideo() = viewModelScope.launch {
        val next = !_state.value.settings.lutBakeIntoVideo
        settingsRepo.update { it.copy(lutBakeIntoVideo = next) }
        val cur = ActiveLut3DRegistry.current
        if (cur != null) {
            ActiveLut3DRegistry.set(
                com.littlekenzy.lumencam.domain.model.CustomLut3DPayload(
                    id = cur.id, title = cur.title, contentHash = cur.contentHash, size = cur.size,
                    rgbData = cur.rgbData, domainMin = cur.domainMin, domainMax = cur.domainMax,
                    intensity = cur.intensity, inputSpace = cur.inputSpace, outputSpace = cur.outputSpace,
                    hdrMode = cur.hdrMode, hdrActive = cur.hdrActive, preferTetrahedral = cur.preferTetrahedral,
                    preferFloat16 = cur.preferFloat16, dither8Bit = cur.dither8Bit, bakeIntoVideo = next,
                    halation = cur.halation, bloom = cur.bloom, chromaticAberration = cur.chromaticAberration,
                    edgeSoftness = cur.edgeSoftness, gateWeave = cur.gateWeave, skinToneProtect = cur.skinToneProtect,
                    hueSatWeights = cur.hueSatWeights, letterboxAspect = cur.letterboxAspect,
                    splitViewRatio = cur.splitViewRatio, falseColorOverlay = cur.falseColorOverlay,
                    revision = System.nanoTime(),
                ),
            )
        }
        showMessage(if (next) "Video LUT: Baked in" else "Video LUT: Preview only (flat/log)")
    }

    fun onShowQuickSwitchWheel(show: Boolean) {
        _state.update { it.copy(showQuickSwitchWheel = show) }
        if (show) _events.tryEmit(CameraEvent.LightHaptic(strong = true))
    }

    fun onFilterIntensity(v: Float) {
        _state.update { it.copy(look = it.look.copy(filterIntensity = v)) }
        val cur = ActiveLut3DRegistry.current
        if (cur != null) {
            ActiveLut3DRegistry.set(
                com.littlekenzy.lumencam.domain.model.CustomLut3DPayload(
                    id = cur.id, title = cur.title, contentHash = cur.contentHash, size = cur.size,
                    rgbData = cur.rgbData, domainMin = cur.domainMin, domainMax = cur.domainMax,
                    intensity = v, inputSpace = cur.inputSpace, outputSpace = cur.outputSpace,
                    hdrMode = cur.hdrMode, hdrActive = cur.hdrActive, preferTetrahedral = cur.preferTetrahedral,
                    preferFloat16 = cur.preferFloat16, dither8Bit = cur.dither8Bit, bakeIntoVideo = cur.bakeIntoVideo,
                    halation = cur.halation, bloom = cur.bloom, chromaticAberration = cur.chromaticAberration,
                    edgeSoftness = cur.edgeSoftness, gateWeave = cur.gateWeave, skinToneProtect = cur.skinToneProtect,
                    hueSatWeights = cur.hueSatWeights, letterboxAspect = cur.letterboxAspect,
                    splitViewRatio = cur.splitViewRatio, falseColorOverlay = cur.falseColorOverlay,
                    revision = System.nanoTime(),
                ),
            )
        }
        persistLookDebounced()
    }

    fun onAdjustments(a: LookAdjustments) {
        _state.update { it.copy(look = it.look.copy(adjustments = a)) }
        persistLookDebounced()
    }

    fun onCurve(c: ToneCurve) {
        _state.update { it.copy(look = it.look.copy(curve = c)) }
        persistLookDebounced()
    }

    fun onPortraitStrength(v: Float) {
        _state.update { it.copy(look = it.look.copy(portrait = it.look.portrait.copy(strength = v))) }
        persistLookDebounced()
    }

    fun onResetLook() {
        _state.update { it.copy(look = it.look.copy(adjustments = LookAdjustments(), curve = ToneCurve.IDENTITY, filterIntensity = 1f)) }
        persistLookDebounced(delayMs = 0L)
    }

    private fun persistLookDebounced(delayMs: Long = 220L) {
        lookPersistJob?.cancel()
        lookPersistJob = viewModelScope.launch {
            if (delayMs > 0L) delay(delayMs)
            val l = _state.value.look
            settingsRepo.update {
                it.copy(
                    lastFilterId = l.filter.id,
                    filterIntensity = l.filterIntensity,
                    portraitStrength = l.portrait.strength,
                    lookAdjustments = l.adjustments,
                    toneCurve = l.curve,
                )
            }
        }
    }

    fun onManualSettings(m: ManualSettings) {
        _state.update { it.copy(manual = m) }
        controller?.setManualSettings(m)
    }

    fun onToggleAssist(peaking: Boolean? = null, zebra: Boolean? = null, histogram: Boolean? = null) {
        _state.update {
            it.copy(
                peaking = peaking ?: it.peaking,
                zebra = zebra ?: it.zebra,
                histogram = histogram ?: it.histogram,
            )
        }
        val st = _state.value
        viewModelScope.launch {
            settingsRepo.update {
                it.copy(
                    focusPeaking = st.peaking,
                    zebraStripes = st.zebra,
                    histogramEnabled = st.histogram,
                )
            }
        }
    }

    fun onToggleRaw() {
        viewModelScope.launch { settingsRepo.update { it.copy(saveRawWithJpeg = !it.saveRawWithJpeg) } }
    }

    fun onPreviewLayout(rect: PreviewRect) = renderer.setPreviewRect(rect)
    fun onGlassRegions(regions: List<GlassRegion>) = renderer.setGlassRegions(regions)

    fun consumeMessage() = _state.update { it.copy(message = null) }
    fun dismissLensDirtBanner() = _state.update { it.copy(lensDirtBanner = null) }
    fun dismissQuickErase() = _state.update { it.copy(quickEraseUri = null) }
    fun onStopCleanShotEarly() = captureCleanShotBurst.requestStopEarly()

    // -------------------------------------------------------------------- shutter

    fun onShutter() {
        val st = _state.value
        if (!st.ready || st.countdown != null) {
            if (st.countdown != null) cancelTimer()
            return
        }
        if (st.cleanShotProgress.active) {
            captureCleanShotBurst.requestStopEarly()
            return
        }
        when {
            st.mode.isVideo -> if (st.isRecording) stopRecording() else startRecording()
            st.mode == CaptureMode.CLEAN_SHOT -> startCleanShotCapture()
            st.timer != TimerMode.OFF -> startTimer(st.timer.seconds)
            else -> takePhoto()
        }
    }

    private fun startCleanShotCapture() {
        val st = _state.value
        val c = controller ?: return
        if (cleanShotJob?.isActive == true) return
        cleanShotJob = viewModelScope.launch {
            _state.update { it.copy(capturing = true) }
            _events.tryEmit(CameraEvent.ShutterFeedback)
            val outcome = captureCleanShotBurst(
                controller = c,
                tier = st.settings.tierOverride ?: st.profile?.detectedTier ?: com.littlekenzy.lumencam.domain.model.DeviceTier.MID,
                settings = st.settings,
                look = st.effectiveLook(),
                displayRotation = renderedFrameRotation,
                mirrorFront = st.lens?.facing == LensFacing.FRONT && st.settings.mirrorFrontPhotos,
                onProgress = { p -> _state.update { it.copy(cleanShotProgress = p) } },
            )
            _state.update { it.copy(capturing = false, cleanShotProgress = CleanShotCaptureProgress()) }
            when (outcome) {
                is CaptureBurstUseCase.Outcome.Success -> _events.tryEmit(CameraEvent.OpenCleanShotReview)
                is CaptureBurstUseCase.Outcome.Failed -> showMessage(outcome.message)
            }
        }
    }

    private fun startTimer(seconds: Int) {
        timerJob = viewModelScope.launch {
            for (s in seconds downTo 1) {
                _state.update { it.copy(countdown = s) }
                _events.tryEmit(CameraEvent.LightHaptic())
                delay(1000)
            }
            _state.update { it.copy(countdown = null) }
            takePhoto()
        }
    }

    private fun cancelTimer() {
        timerJob?.cancel()
        _state.update { it.copy(countdown = null) }
    }

    private fun takePhoto(fromBurst: Boolean = false) = viewModelScope.launch { capture(fromBurst) }

    private suspend fun capture(fromBurst: Boolean) {
        val st = _state.value
        val c = controller ?: return
        if (st.capturing && !fromBurst) return
        val liveActive = !fromBurst && live.isArmed.value
        val useSuperRes = !fromBurst &&
            SuperResBudget.shouldActivate(st.settings.superResZoomMode, st.mode, st.effectiveDigitalZoom, flags.superResZoom) &&
            !(st.mode == CaptureMode.PRO && c.backend == CameraBackend.CAMERA2 && st.settings.saveRawWithJpeg)
        _state.update { it.copy(capturing = true, liveCapturing = liveActive) }
        // Fire shutter sound/haptic/blink at the exact moment sensor exposure starts (after AF
        // settles) so the user never moves/lowers the phone mid-exposure from a premature click.
        val feedbackFired = AtomicBoolean(false)
        val emitShutterFeedback = {
            if (feedbackFired.compareAndSet(false, true)) {
                _events.tryEmit(CameraEvent.ShutterFeedback)
                renderer.triggerShutterFlash()
            }
        }
        try {
            val saved = if (useSuperRes) {
                val tier = st.settings.tierOverride ?: st.profile?.detectedTier ?: DeviceTier.MID
                val res = captureSuperResZoom(
                    controller = c,
                    request = PhotoRequest(
                        deviceOrientationDegrees = deviceOrientation,
                        renderedFrameRotation = renderedFrameRotation,
                        captureRaw = false,
                        jpegQuality = st.settings.jpegQuality,
                        burst = false,
                        onCaptureStarted = emitShutterFeedback,
                    ),
                    look = st.look.copy(portrait = st.effectiveLook().portrait),
                    settings = st.settings,
                    quality = st.quality,
                    tier = tier,
                    digitalZoom = st.effectiveDigitalZoom,
                    displayZoom = st.zoom,
                    extraDigitalZoom = st.extraDigitalZoom,
                    hasFlash = st.caps?.hasFlash == true,
                    flash = st.flash,
                    wasAeAfLocked = st.aeAfLocked,
                    liveRecorder = if (liveActive) live else null,
                    onProgress = { p -> _state.update { it.copy(superResProgress = p) } },
                )
                res.metrics?.takeIf { it.fusedFrames >= 2 }?.let { m ->
                    showMessage("Super-Res ${formatZoom(st.zoom)} · ${m.fusedFrames} frames (${m.outputWidth}×${m.outputHeight})")
                }
                res.saved
            } else {
                capturePhoto(
                    controller = c,
                    request = PhotoRequest(
                        deviceOrientationDegrees = deviceOrientation,
                        renderedFrameRotation = renderedFrameRotation,
                        captureRaw = c.backend == CameraBackend.CAMERA2 && st.settings.saveRawWithJpeg,
                        jpegQuality = st.settings.jpegQuality,
                        burst = fromBurst,
                        onCaptureStarted = emitShutterFeedback,
                    ),
                    look = st.look.copy(portrait = st.effectiveLook().portrait),
                    settings = st.settings,
                    quality = st.quality,
                    mode = st.mode,
                    nightExtensionActive = st.activeExtension == "NIGHT",
                    liveRecorder = if (liveActive) live else null,
                    extraDigitalZoom = st.extraDigitalZoom,
                )
            }
            emitShutterFeedback()
            if (!fromBurst) {
                showQuickErasePreview(saved.uri)
                val activeId = st.settings.activeLutStudioTemplateId
                if (activeId.isNotBlank()) {
                    viewModelScope.launch {
                        trackLutUsage(activeId, isTemplate = !activeId.startsWith("lut_"), isCapture = true)
                    }
                }
            }
        } catch (t: Throwable) {
            showMessage(t.message ?: "Capture failed")
        } finally {
            _state.update { it.copy(capturing = false, liveCapturing = false, superResProgress = SuperResProgress()) }
        }
    }

    private fun showQuickErasePreview(uri: String) {
        _state.update { it.copy(quickEraseUri = uri) }
        quickEraseJob?.cancel()
        quickEraseJob = viewModelScope.launch {
            delay(5000)
            _state.update { if (it.quickEraseUri == uri) it.copy(quickEraseUri = null) else it }
        }
    }

    /** Press-and-hold shutter in Photo mode = burst (max 20 frames). */
    fun onBurstStart() {
        val st = _state.value
        if (st.mode.isVideo || !st.ready || st.mode == CaptureMode.NIGHT) return
        burstJob?.cancel()
        burstJob = viewModelScope.launch {
            var n = 0
            while (isActive && n < 20) {
                capture(fromBurst = true)
                n++
                _state.update { it.copy(burstCount = n) }
            }
        }
    }

    fun onBurstEnd() {
        burstJob?.cancel()
        burstJob = null
        val n = _state.value.burstCount
        _state.update { it.copy(burstCount = 0) }
        if (n > 0) showMessage("$n burst photos saved")
    }

    // ------------------------------------------------------------------ recording

    private fun startRecording() = viewModelScope.launch {
        // If user tapped 30/60 fps and immediately hit Record, wait for any in-flight camera
        // rebind to finish so the sensor AE FPS matches the requested recording FPS.
        val initialTargetFps = if (_state.value.settings.videoFps >= 60) 60 else 30
        if (_state.value.mode == CaptureMode.VIDEO && lastBound?.targetFps != initialTargetFps) {
            bindSession()
        }
        val st = _state.value
        val (w, h) = withTimeoutOrNull(1_500) { renderer.sceneSize.first { it.first > 0 } } ?: run {
            showMessage("Camera is still starting")
            return@launch
        }
        val caps = st.caps
        val readyFps = (st.session as? CameraSessionState.Ready)?.maxFps?.takeIf { it > 0 }
        val captureFps = when (st.mode) {
            CaptureMode.VIDEO -> if (st.settings.videoFps >= 60) 60 else 30
            CaptureMode.SLOW_MOTION -> readyFps ?: lastBound?.targetFps ?: 30
            else -> 30
        }
        val speed = when (st.mode) {
            CaptureMode.SLOW_MOTION -> (30f / captureFps).coerceAtMost(1f)
            CaptureMode.TIME_LAPSE -> 15f
            else -> 1f
        }
        val fpsOut = if (speed == 1f) captureFps else 30
        val bitrate = (w.toLong() * h * fpsOut * 0.18).toLong().coerceIn(3_000_000L, 80_000_000L).toInt()
        val file = File(context.cacheDir, "rec_${System.currentTimeMillis()}.mp4")
        try {
            recorder.start(
                RecordingSpec(
                    output = file,
                    width = w,
                    height = h,
                    bitrate = bitrate,
                    captureFps = captureFps,
                    speed = speed,
                    recordAudio = st.mode == CaptureMode.VIDEO &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
                    orientationHint = renderedFrameRotation,
                    preferHevc = false,
                ),
            )
            recordingStartMs = System.currentTimeMillis()
            _events.tryEmit(CameraEvent.RecordStartFeedback)
            if (caps?.supportsHighSpeed == true && st.mode == CaptureMode.SLOW_MOTION && captureFps < 120) {
                showMessage("Slow motion at ${captureFps} fps (high-speed sessions need Camera2 high-speed support)")
            }
        } catch (t: Throwable) {
            showMessage("Couldn't start recording: ${t.message}")
        }
    }

    private fun stopRecording() = viewModelScope.launch {
        _events.tryEmit(CameraEvent.RecordStopFeedback)
        finishRecording()
        updateLivePhoto()
    }

    private suspend fun finishRecording() {
        val file = runCatching { recorder.stop() }.getOrNull()
        if (file == null) {
            showMessage("Recording was empty")
            return
        }
        runCatching { saveVideo(file, recordingStartMs) }
            .onFailure { showMessage("Couldn't save the video: ${it.message}") }
    }

    fun onPauseResumeRecording() {
        val rs = _state.value.recording
        if (rs is com.littlekenzy.lumencam.domain.camera.RecordingState.Recording) {
            if (rs.paused) recorder.resume() else recorder.pause()
        }
    }

    // ------------------------------------------------------------- EIS / Live Photo

    private fun updateStabilization() {
        val st = _state.value
        val lens = st.lens
        val wantEis = started && st.mode.isVideo && wantsGyroEis(st) &&
            flags.gyroEis && stabilizer.isAvailable && lens != null && lens.facing != LensFacing.FRONT &&
            runCatching { stabilizer.start() }.isSuccess
        if (wantEis) {
            setStabilizerOptics(lens, st.hardwareZoom)
            detector.sensorAspect(lens.cameraId)?.let { asp ->
                stabilizer.sensorPhysicalAspect = asp
            }
            renderer.setStabilizer(stabilizer)
        } else {
            renderer.setStabilizer(null)
            stabilizer.stop()
        }
        _state.update { it.copy(eisActive = wantEis) }
    }

    private fun setStabilizerOptics(lens: CameraLens, hardwareZoom: Float) {
        val (fw, fh) = opticsCache.getOrPut(lens.cameraId) { detector.focalRatios(lens.cameraId) } ?: return
        stabilizer.focalOverWidth = fw * hardwareZoom
        stabilizer.focalOverHeight = fh * hardwareZoom
        stabilizer.sensorCrop = hardwareZoom / lens.zoomRatio.coerceAtLeast(0.1f)
    }

    /**
     * Device stabilization is optical only at 60 fps, because most phones drop to 30 fps with their
     * electronic one. Without an optical stabilizer nothing would steady the video, so use ours.
     */
    private fun wantsGyroEis(st: CameraUiState): Boolean = when (st.settings.stabilization) {
        StabilizationMode.OFF -> false
        StabilizationMode.GYRO_EIS -> true
        StabilizationMode.STANDARD -> st.mode == CaptureMode.VIDEO &&
            controller?.backend == CameraBackend.CAMERA2 && st.caps?.supportsOis == false &&
            ((controller?.state?.value as? CameraSessionState.Ready)?.maxFps ?: 0) >= 60
    }

    private fun updateLivePhoto() {
        val st = _state.value
        val want = started && st.mode == CaptureMode.PHOTO && st.settings.livePhoto && st.quality.livePhoto && !st.isRecording
        liveFps.value = when {
            !want -> 0
            st.quality.allow60FpsVideo -> 60
            else -> 30
        }
    }

    // ------------------------------------------------------------------- helpers

    private fun showMessage(msg: String) {
        _state.update { it.copy(message = msg) }
        messageJob?.cancel()
        messageJob = viewModelScope.launch {
            delay(2800)
            _state.update { if (it.message == msg) it.copy(message = null) else it }
        }
    }

    /** Zoom ratio formatted for the zoom pill ("0.5×", "2.3×", "10×", "100×"). */
    fun formatZoom(z: Float): String {
        if (z >= 9.95f) return "${z.roundToInt()}×"
        val r = (z * 10).roundToInt() / 10f
        return if (r == r.toInt().toFloat()) "${r.toInt()}×" else "$r×"
    }

    /** True while the phone is hot enough that encoding at 60 fps all the time would throttle it. */
    private fun deviceRunsHot(): Flow<Boolean> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return flowOf(false)
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return callbackFlow {
            val listener = PowerManager.OnThermalStatusChangedListener { trySend(it >= PowerManager.THERMAL_STATUS_MODERATE) }
            trySend(power.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE)
            power.addThermalStatusListener(listener)
            awaitClose { power.removeThermalStatusListener(listener) }
        }
    }

    private companion object {
        const val LIVE_SETTLE_MS = 150L
    }

    override fun onCleared() {
        keyBus.isListening = false
        live.disarm()
        stabilizer.stop()
        val c = controller
        val r = recorder
        // Run teardown outside viewModelScope (already cancelled).
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
            runCatching { r.stop() }
            runCatching { c?.stop() }
            renderer.release()
        }
        super.onCleared()
    }
}
