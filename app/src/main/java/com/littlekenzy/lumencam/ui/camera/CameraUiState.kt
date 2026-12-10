package com.littlekenzy.lumencam.ui.camera

import com.littlekenzy.lumencam.domain.camera.CameraSessionState
import com.littlekenzy.lumencam.domain.camera.RecordingState
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.CameraLens
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceProfile
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.QualityProfile
import com.littlekenzy.lumencam.domain.model.TimerMode
import com.littlekenzy.lumencam.domain.model.ZoomMath
import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotCaptureProgress
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import com.littlekenzy.lumencam.feature.superres.domain.SuperResBudget
import com.littlekenzy.lumencam.feature.superres.domain.SuperResProgress

enum class CameraPanel { NONE, FILTERS, ADJUST, CURVES, PRO, QUICK }

/** Immutable snapshot of everything the camera screen renders. */
data class CameraUiState(
    val loading: Boolean = true,
    val profile: DeviceProfile? = null,
    val settings: AppSettings = AppSettings(),
    val quality: QualityProfile = QualityProfile.forTier(DeviceTier.MID),
    val lens: CameraLens? = null,
    val caps: CameraCapabilities? = null,
    val modes: List<CaptureMode> = listOf(CaptureMode.PHOTO, CaptureMode.VIDEO),
    val mode: CaptureMode = CaptureMode.PHOTO,
    val flash: FlashMode = FlashMode.OFF,
    val timer: TimerMode = TimerMode.OFF,
    val hdr: Boolean = false,
    val zoom: Float = 1f,
    val look: LookState = LookState(),
    val manual: ManualSettings = ManualSettings.AUTO,
    val backend: CameraBackend = CameraBackend.CAMERAX,
    val session: CameraSessionState = CameraSessionState.Idle,
    val recording: RecordingState = RecordingState.Idle,
    val capturing: Boolean = false,
    val liveCapturing: Boolean = false,
    val burstCount: Int = 0,
    val countdown: Int? = null,
    val lastMedia: MediaItem? = null,
    val message: String? = null,
    val focusPoint: Pair<Float, Float>? = null,
    val focusTick: Int = 0,
    val aeAfLocked: Boolean = false,
    val panel: CameraPanel = CameraPanel.NONE,
    val peaking: Boolean = false,
    val zebra: Boolean = false,
    val histogram: Boolean = false,
    val liveArmed: Boolean = false,
    val eisActive: Boolean = false,
    /** Rotation for icons so they stay upright while the UI is portrait-locked. */
    val iconRotation: Float = 0f,
    /** Live Clean Shot Mode burst progress & cleanliness heatmap overlay. */
    val cleanShotProgress: CleanShotCaptureProgress = CleanShotCaptureProgress(),
    /** Live Super-Resolution Zoom multi-frame burst & fusion progress. */
    val superResProgress: SuperResProgress = SuperResProgress(),
    /** Brief post-capture preview URI offering a one-tap "Erase" jump into Magic Eraser. */
    val quickEraseUri: String? = null,
    /** One-per-session lens smudge/haze warning banner when persistent haze is detected. */
    val lensDirtBanner: String? = null,
    /** LUT Studio quick shelves & scene suggestions integrated into the Camera filter strip. */
    val mostUsedTemplates: List<LookTemplate> = emptyList(),
    val studioTemplates: List<LookTemplate> = emptyList(),
    val importedLuts: List<StoredLutItem> = emptyList(),
    val smartSuggestions: List<LookTemplate> = emptyList(),
    val activeCustomLutName: String? = null,
    val showQuickSwitchWheel: Boolean = false,
    val showZoomSlider: Boolean = false,
) {
    val aspect: AspectRatioMode get() = settings.aspectRatio
    val activeExtension: String? get() = (session as? CameraSessionState.Ready)?.activeExtension
    val isRecording: Boolean get() = recording is RecordingState.Recording
    val lensesForFacing: List<CameraLens>
        get() = profile?.lenses?.filter { it.facing == (lens?.facing ?: LensFacing.BACK) }.orEmpty()
    val canFlip: Boolean get() = profile?.let { p -> p.backLenses.isNotEmpty() && p.frontLenses.isNotEmpty() } == true
    val ready: Boolean get() = session is CameraSessionState.Ready
    val minZoom: Float get() = caps?.zoomRange?.lower ?: 1f
    val maxZoom: Float get() = ZoomMath.effectiveMaxZoom(caps?.zoomRange, settings.force100xZoom)
    val hardwareZoom: Float
        get() = ZoomMath.split(zoom, caps?.zoomRange, settings.force100xZoom).hardwareZoom
    val extraDigitalZoom: Float
        get() = ZoomMath.split(zoom, caps?.zoomRange, settings.force100xZoom).extraDigitalZoom
    val effectiveDigitalZoom: Float
        get() = SuperResBudget.computeEffectiveDigitalZoom(zoom, lens, lensesForFacing)
    val superResZoomArmed: Boolean
        get() = SuperResBudget.shouldActivate(
            mode = settings.superResZoomMode,
            captureMode = mode,
            effectiveDigitalZoom = effectiveDigitalZoom,
            flagEnabled = true,
        )

    /** Look actually sent to the GPU: synthetic bokeh only in Portrait without an OEM Bokeh extension. */
    fun effectiveLook(): LookState {
        val portraitOn = mode == CaptureMode.PORTRAIT && activeExtension != "BOKEH" && quality.portraitBlur
        return look.copy(portrait = look.portrait.copy(enabled = portraitOn))
    }
}
