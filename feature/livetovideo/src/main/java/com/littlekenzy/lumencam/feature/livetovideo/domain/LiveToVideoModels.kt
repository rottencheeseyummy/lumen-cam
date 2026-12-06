package com.littlekenzy.lumencam.feature.livetovideo.domain

import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ToneCurve

enum class LivePhotoFormat(val label: String) {
    LUMENCAM_NATIVE("LumenCam Live"),
    ANDROID_MOTION_PHOTO("Android Motion Photo"),
    PIXEL_MOTION_PHOTO("Pixel Motion Photo"),
    SAMSUNG_MOTION_PHOTO("Samsung Motion Photo"),
    PAIRED_STILL_VIDEO("Paired Live Photo"),
    IPHONE_HEIC_MOV("iPhone Live Photo"),
    PLAIN_VIDEO("Short Video"),
    STILL_FALLBACK("Still Image"),
}

enum class ColorSpaceKind(val label: String) {
    SDR_BT709("SDR (BT.709)"),
    HDR_HLG("HDR (HLG)"),
    HDR_PQ("HDR (PQ)"),
}

/**
 * Unified representation of any parsed Live Photo, Motion Photo, paired still+video,
 * short video, or still fallback.
 */
data class LivePhotoSource(
    val id: String,
    val sourceUri: String,
    val displayName: String,
    val format: LivePhotoFormat,
    val stillUri: String?,
    val videoFilePath: String?,
    val videoUri: String?,
    val keyFrameTimestampUs: Long,
    val rawDurationUs: Long,
    val width: Int,
    val height: Int,
    val rotationDegrees: Int = 0,
    val sourceFps: Float = 30f,
    val isVariableFrameRate: Boolean = false,
    val hasAudio: Boolean = false,
    val colorSpace: ColorSpaceKind = ColorSpaceKind.SDR_BT709,
    val captureTimeMs: Long = 0L,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val stillOnlyFallback: Boolean = false,
    val warning: String? = null,
    val analysis: ClipAnalysis? = null,
) {
    val rawDurationSec: Double get() = rawDurationUs / 1_000_000.0
    val orientedWidth: Int get() = if (rotationDegrees % 180 != 0) height else width
    val orientedHeight: Int get() = if (rotationDegrees % 180 != 0) width else height
    val isHdr: Boolean get() = colorSpace != ColorSpaceKind.SDR_BT709
}

sealed interface ParseLivePhotoResult {
    data class Success(val source: LivePhotoSource) : ParseLivePhotoResult
    data class NotALivePhoto(
        val uri: String,
        val displayName: String,
        val canImportAsStill: Boolean,
        val reason: String,
    ) : ParseLivePhotoResult
    data class Failed(val uri: String, val message: String) : ParseLivePhotoResult
}

/** Cached per-clip content analysis used by Smart planning, Colour Match & face-aware crop. */
data class ClipAnalysis(
    val sourceId: String,
    /** Normalized motion intensity (0..1) sampled per 100 ms window. */
    val motionScorePer100Ms: List<Float>,
    val averageMotion: Float,
    /** Normalized sharpness score (0..1, Laplacian variance proxy). */
    val sharpness: Float,
    /** Exposure quality score (0..1, penalises clipped highlights/crushed blacks). */
    val exposureQuality: Float,
    /** Primary face center in normalized [0..1] image coords if detected. */
    val faceCenterX: Float? = null,
    val faceCenterY: Float? = null,
    val hasAudio: Boolean = false,
    val integratedLufs: Float = -20f,
    /** Average linear RGB colour profile for cross-clip Colour Match. */
    val meanR: Float = 0.5f,
    val meanG: Float = 0.5f,
    val meanB: Float = 0.5f,
    val lumaStd: Float = 0.2f,
) {
    val qualityScore: Float
        get() = (0.45f * sharpness + 0.30f * exposureQuality + 0.25f * averageMotion.coerceIn(0.1f, 1f))
            .coerceIn(0.05f, 1f)
}

// ------------------------------------------------------------------ Timeline & Duration

enum class TimelineStrategy(val label: String, val description: String) {
    SMART("Smart", "Motion-weighted timing around key frames"),
    EQUAL("Equal", "Every clip gets T / N seconds"),
    NATURAL("Natural", "Real speed; trims or holds edges to hit T"),
    KEY_FRAME_FOCUS("Key-frame", "Centred on each key frame with hold"),
    MANUAL("Manual", "Drag edges freely while total stays locked"),
}

enum class FillMethod(val label: String) {
    SLOW_MOTION("Slow motion"),
    STILL_HOLD("Key-frame hold"),
    BOUNCE("Bounce"),
    LOOP("Loop"),
}

enum class TransitionKind(val label: String) {
    NONE("None"),
    CROSSFADE("Crossfade"),
    DIP_BLACK("Dip black"),
    DIP_WHITE("Dip white"),
    SLIDE("Slide"),
    ZOOM("Zoom"),
    LIQUID_GLASS_MORPH("Liquid Glass"),
}

enum class AspectPreset(val label: String, val widthRatio: Int, val heightRatio: Int) {
    ORIGINAL("Original", 0, 0),
    RATIO_9_16("9:16", 9, 16),
    RATIO_16_9("16:9", 16, 9),
    RATIO_1_1("1:1", 1, 1),
    RATIO_4_5("4:5", 4, 5),
    RATIO_4_3("4:3", 4, 3),
    CUSTOM("Custom", 0, 0),
}

enum class FillMode(val label: String) {
    CROP("Crop"),
    FIT_BLUR("Fit · Blur"),
    FIT_COLOR("Fit · Color"),
}

enum class OutputResolution(val label: String, val shortEdge: Int, val longEdge: Int) {
    HD_720P("720p", 720, 1280),
    FHD_1080P("1080p", 1080, 1920),
    QHD_1440P("1440p", 1440, 2560),
    UHD_4K("4K", 2160, 3840),
    ORIGINAL("Original", 0, 0),
}

enum class BitratePreset(val label: String, val factor: Float) {
    LOW("Low", 0.55f),
    MEDIUM("Medium", 0.85f),
    HIGH("High", 1.0f),
    MAXIMUM("Maximum", 1.45f),
    CUSTOM("Custom", 1.0f),
}

enum class BitrateMode(val label: String) {
    VBR("VBR"),
    CBR("CBR"),
}

enum class VideoCodecChoice(val label: String, val mime: String) {
    H264("H.264", "video/avc"),
    HEVC("HEVC (H.265)", "video/hevc"),
}

enum class InterpolationMethod(val label: String) {
    AUTO("Auto"),
    OPTICAL_FLOW("GPU Optical Flow"),
    ML_RIFE("ML (RIFE)"),
    FRAME_BLEND("Frame Blending"),
    OFF("Off (Duplicate)"),
}

enum class StabilizationStrength(val label: String, val cropScale: Float, val smoothTauSec: Float) {
    OFF("Off", 1.0f, 0f),
    SMOOTH("Smooth", 1.08f, 0.25f),
    STRONG("Strong", 1.16f, 0.45f),
}

enum class AudioMode(val label: String) {
    ORIGINAL("Original"),
    MUTE("Mute"),
    MUSIC("Add music"),
}

enum class WatermarkPosition(val label: String) {
    TOP_LEFT("Top left"),
    TOP_RIGHT("Top right"),
    BOTTOM_LEFT("Bottom left"),
    BOTTOM_RIGHT("Bottom right"),
}

enum class PlatformPreset(
    val label: String,
    val durationSec: Double,
    val aspect: AspectPreset,
    val resolution: OutputResolution = OutputResolution.FHD_1080P,
    val fps: Int = 30,
) {
    REELS_15("Reels / TikTok 15 s", 15.0, AspectPreset.RATIO_9_16),
    REELS_30("Reels / TikTok 30 s", 30.0, AspectPreset.RATIO_9_16),
    SHORTS_60("YouTube Shorts 60 s", 60.0, AspectPreset.RATIO_9_16),
    IG_FEED_1_1("Instagram 1:1 · 30 s", 30.0, AspectPreset.RATIO_1_1),
    IG_FEED_4_5("Instagram 4:5 · 30 s", 30.0, AspectPreset.RATIO_4_5),
    STORY_15("Story 15 s", 15.0, AspectPreset.RATIO_9_16),
    WHATSAPP_30("WhatsApp Status 30 s", 30.0, AspectPreset.RATIO_9_16),
}

data class ClipOverrides(
    val speedOverride: Float? = null,
    val reversed: Boolean = false,
    val speedRampAtKeyFrame: Boolean = false,
    val filterId: String? = null,
    val filterIntensity: Float = 1f,
    val panX: Float = 0f,
    val panY: Float = 0f,
    val muted: Boolean = false,
    val customKeyFrameUs: Long? = null,
    val manualDurationSec: Double? = null,
    val lockedManual: Boolean = false,
    val transitionOutOverride: TransitionKind? = null,
)

data class MusicTrackConfig(
    val uri: String,
    val displayName: String,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = 0L,
    val volume: Float = 0.85f,
    val fadeInSec: Float = 0.6f,
    val fadeOutSec: Float = 1.0f,
    val duckOriginalAudio: Boolean = true,
    val snapToBeat: Boolean = false,
    val detectedBeatsSec: List<Double> = emptyList(),
)

data class ExportSettings(
    val targetDurationSec: Double = 15.0,
    val durationLocked: Boolean = true,
    val strategy: TimelineStrategy = TimelineStrategy.SMART,
    val keyFrameHoldSec: Double = 0.8,
    val allowedFillMethods: Set<FillMethod> = setOf(
        FillMethod.SLOW_MOTION,
        FillMethod.STILL_HOLD,
        FillMethod.BOUNCE,
        FillMethod.LOOP,
    ),
    val resolution: OutputResolution = OutputResolution.FHD_1080P,
    val upscaleToFill: Boolean = false,
    val fps: Int = 30, // 0 = Match source
    val bitratePreset: BitratePreset = BitratePreset.HIGH,
    val customBitrateMbps: Float = 12f,
    val bitrateMode: BitrateMode = BitrateMode.VBR,
    val codec: VideoCodecChoice = VideoCodecChoice.H264,
    val outputHdr: Boolean = false,
    val aspectPreset: AspectPreset = AspectPreset.RATIO_9_16,
    val customAspectW: Int = 9,
    val customAspectH: Int = 16,
    val fillMode: FillMode = FillMode.CROP,
    val faceAwareCrop: Boolean = true,
    val solidFillColorArgb: Long = 0xFF0B0C10,
    val kenBurnsOnHold: Boolean = true,
    val kenBurnsStrength: Float = 0.08f,
    val transition: TransitionKind = TransitionKind.CROSSFADE,
    val transitionDurationSec: Double = 0.4,
    val stabilization: StabilizationStrength = StabilizationStrength.OFF,
    val interpolation: InterpolationMethod = InterpolationMethod.AUTO,
    val globalFilterId: String = FilterPreset.ORIGINAL.id,
    val globalFilterIntensity: Float = 1f,
    val globalAdjustments: LookAdjustments = LookAdjustments(),
    val globalToneCurve: ToneCurve = ToneCurve.IDENTITY,
    val colorMatchEnabled: Boolean = false,
    val audioMode: AudioMode = AudioMode.ORIGINAL,
    val audioBitrateKbps: Int = 192,
    val music: MusicTrackConfig? = null,
    val startStillHoldSec: Double = 0.0,
    val endStillHoldSec: Double = 0.0,
    val watermarkEnabled: Boolean = false,
    val watermarkPosition: WatermarkPosition = WatermarkPosition.BOTTOM_RIGHT,
    val watermarkOpacity: Float = 0.65f,
    val dateOverlayEnabled: Boolean = false,
    val includeLocationMetadata: Boolean = false,
    val backgroundExport: Boolean = true,
    val keepScreenOn: Boolean = true,
    val saveProjectWithExport: Boolean = true,
) {
    fun resolveBitrateBps(width: Int, height: Int, effectiveFps: Int): Int {
        if (bitratePreset == BitratePreset.CUSTOM) {
            return (customBitrateMbps.coerceIn(1f, 100f) * 1_000_000f).toInt()
        }
        val pixels = width.toLong() * height.toLong()
        val baseMbps = when {
            pixels >= 3840L * 2160L * 8 / 10 -> if (effectiveFps >= 50) 68f else 45f
            pixels >= 2560L * 1440L * 8 / 10 -> if (effectiveFps >= 50) 34f else 22f
            pixels >= 1920L * 1080L * 8 / 10 -> if (effectiveFps >= 50) 18f else 12f
            else -> if (effectiveFps >= 50) 10f else 6.5f
        }
        val codecFactor = if (codec == VideoCodecChoice.HEVC) 0.72f else 1.0f
        return (baseMbps * bitratePreset.factor * codecFactor * 1_000_000f)
            .toInt()
            .coerceIn(1_500_000, 100_000_000)
    }

    fun estimateFileSizeBytes(width: Int, height: Int, effectiveFps: Int): Long {
        val videoBps = resolveBitrateBps(width, height, effectiveFps).toLong()
        val audioBps = if (audioMode == AudioMode.MUTE) 0L else audioBitrateKbps * 1000L
        return (((videoBps + audioBps) / 8.0) * targetDurationSec * 1.03).toLong()
    }

    fun estimateExportTimeSec(tier: DeviceTier, effectiveFps: Int, usesInterpolation: Boolean): Double {
        val resFactor = when (resolution) {
            OutputResolution.UHD_4K -> 3.0
            OutputResolution.QHD_1440P -> 1.8
            OutputResolution.FHD_1080P -> 1.0
            OutputResolution.HD_720P -> 0.65
            OutputResolution.ORIGINAL -> 1.1
        }
        val tierFactor = when (tier) {
            DeviceTier.LOW -> 2.1
            DeviceTier.MID -> 1.0
            DeviceTier.HIGH -> 0.55
        }
        val fpsFactor = effectiveFps / 30.0
        val interpFactor = if (usesInterpolation) 2.2 else 1.0
        return (targetDurationSec * 0.75 * resFactor * tierFactor * fpsFactor * interpFactor)
            .coerceAtLeast(1.5)
    }
}

enum class SegmentPlaybackMode {
    NORMAL,
    SLOW_MOTION,
    SPEED_UP,
    STILL_HOLD,
    BOUNCE,
    LOOP,
    TRIMMED,
}

data class TimelineSegment(
    val index: Int,
    val source: LivePhotoSource,
    val inPointUs: Long,
    val outPointUs: Long,
    /** Output timeline duration of this segment (including any hold frames). */
    val outputDurationUs: Long,
    /** Playback speed multiplier (>0). <1 = slow-mo, >1 = sped up. */
    val speed: Float,
    /** Number of still-hold frames at the key frame (or end). */
    val holdFrames: Int,
    val holdDurationUs: Long,
    val bounce: Boolean,
    val loopCount: Int,
    val reversed: Boolean,
    val speedRamp: Boolean,
    val transitionIn: TransitionKind,
    val transitionInUs: Long,
    val transitionOut: TransitionKind,
    val transitionOutUs: Long,
    val playbackMode: SegmentPlaybackMode,
    val label: String,
    val overrides: ClipOverrides = ClipOverrides(),
    val timelineStartUs: Long = 0L,
    val timelineEndUs: Long = 0L,
) {
    val outputDurationSec: Double get() = outputDurationUs / 1_000_000.0
}

data class TimelinePlan(
    val segments: List<TimelineSegment>,
    val targetDurationUs: Long,
    val actualDurationUs: Long,
    val effectiveFps: Int,
    val totalFrames: Int,
    val startStillHoldUs: Long,
    val endStillHoldUs: Long,
    val strategy: TimelineStrategy,
    val usesInterpolation: Boolean,
    val snappedToBeats: Boolean = false,
) {
    val actualDurationSec: Double get() = actualDurationUs / 1_000_000.0
    val readoutText: String
        get() {
            val n = segments.size
            val avg = if (n > 0) actualDurationSec / n else 0.0
            return String.format(
                java.util.Locale.US,
                "%.1f s · %d Live %s · ~%.1f s each",
                actualDurationSec,
                n,
                if (n == 1) "Photo" else "Photos",
                avg,
            )
        }
}

data class EncoderCapabilities(
    val tier: DeviceTier,
    val supportsAvcHardware: Boolean,
    val supportsHevcHardware: Boolean,
    val supportsHevcAny: Boolean,
    val supports4kAvc: Boolean,
    val supports4kHevc: Boolean,
    val supports1440p: Boolean,
    val supports1080p60: Boolean,
    val supports4k60: Boolean,
    val supportsHdrHlg: Boolean,
    val maxBitrateBps: Int,
    val avcEncoderName: String,
    val hevcEncoderName: String?,
    val mlInterpolationAvailable: Boolean,
    val gpuOpticalFlowAvailable: Boolean,
) {
    fun supports4k(codec: VideoCodecChoice): Boolean = when {
        tier == DeviceTier.LOW -> false
        codec == VideoCodecChoice.HEVC -> supports4kHevc
        else -> supports4kAvc
    }

    fun supports60Fps(resolution: OutputResolution): Boolean = when {
        tier == DeviceTier.LOW -> false
        resolution == OutputResolution.UHD_4K -> tier == DeviceTier.HIGH && supports4k60
        else -> supports1080p60
    }

    fun isSoftwareOnly(codec: VideoCodecChoice): Boolean = when (codec) {
        VideoCodecChoice.H264 -> !supportsAvcHardware
        VideoCodecChoice.HEVC -> !supportsHevcHardware
    }

    fun resolvedInterpolationLabel(requested: InterpolationMethod): String = when (requested) {
        InterpolationMethod.OFF -> "Off (Frame duplication)"
        InterpolationMethod.FRAME_BLEND -> "Frame blending"
        InterpolationMethod.ML_RIFE -> when {
            tier == DeviceTier.HIGH && mlInterpolationAvailable -> "ML RIFE (LiteRT)"
            gpuOpticalFlowAvailable && tier != DeviceTier.LOW -> "GPU Optical Flow (ML fallback)"
            else -> "Frame blending (tier fallback)"
        }
        InterpolationMethod.OPTICAL_FLOW -> when {
            gpuOpticalFlowAvailable && tier != DeviceTier.LOW -> "GPU Optical Flow"
            else -> "Frame blending (low-tier fallback)"
        }
        InterpolationMethod.AUTO -> when (tier) {
            DeviceTier.HIGH -> if (mlInterpolationAvailable) "ML RIFE (LiteRT) + GPU Optical Flow" else "GPU Optical Flow"
            DeviceTier.MID -> if (gpuOpticalFlowAvailable) "GPU Optical Flow" else "Frame blending"
            DeviceTier.LOW -> "Frame blending"
        }
    }
}

data class SavedPreset(
    val id: String,
    val name: String,
    val settings: ExportSettings,
    val createdAtMs: Long = System.currentTimeMillis(),
)

data class SavedProject(
    val id: String,
    val name: String,
    val sourceUris: List<String>,
    val overridesByUri: Map<String, ClipOverrides>,
    val settings: ExportSettings,
    val lastOutputUri: String? = null,
    val updatedAtMs: Long = System.currentTimeMillis(),
)

enum class ExportPhase(val label: String) {
    IDLE("Idle"),
    PARSING("Parsing Live Photos"),
    ANALYZING("Analyzing motion & faces"),
    PLANNING("Planning timeline"),
    RENDERING("Rendering frames"),
    AUDIO("Mixing & normalizing audio"),
    MUXING("Finalizing fast-start MP4"),
    VERIFYING("Verifying output"),
    SAVING("Saving to Movies/LumenCam"),
    PAUSED("Paused"),
    COMPLETED("Export complete"),
    CANCELLED("Cancelled"),
    FAILED("Export failed"),
}

data class ExportSummary(
    val outputUri: String,
    val outputPath: String?,
    val durationSec: Double,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: VideoCodecChoice,
    val bitrateMbps: Float,
    val fileSizeBytes: Long,
    val interpolationUsed: String,
    val encoderUsed: String,
    val usedSoftwareEncoder: Boolean,
    val elapsedMs: Long,
    val peakMemoryMb: Int,
    val verificationPassed: Boolean,
    val notes: List<String> = emptyList(),
)

data class ExportJobState(
    val jobId: String = "",
    val phase: ExportPhase = ExportPhase.IDLE,
    val progress: Float = 0f,
    val etaSeconds: Int? = null,
    val currentSegment: Int = 0,
    val totalSegments: Int = 0,
    val warning: String? = null,
    val error: String? = null,
    val summary: ExportSummary? = null,
)
