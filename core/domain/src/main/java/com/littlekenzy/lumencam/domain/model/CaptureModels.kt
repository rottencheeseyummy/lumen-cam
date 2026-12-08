package com.littlekenzy.lumencam.domain.model

/**
 * Capture modes. Each mode declares whether it records video and which capability it
 * needs; the mode switcher filters this list against the live [CameraCapabilities].
 */
enum class CaptureMode(val label: String, val isVideo: Boolean) {
    NIGHT("Night", false),
    CLEAN_SHOT("Clean", false),
    PORTRAIT("Portrait", false),
    PHOTO("Photo", false),
    VIDEO("Video", true),
    SLOW_MOTION("Slo-mo", true),
    TIME_LAPSE("Time-lapse", true),
    PRO("Pro", false);
}

enum class FlashMode { OFF, AUTO, ON, TORCH }

/** Viewfinder / output aspect ratios. FULL follows the sensor-native 16:9-ish full screen. */
enum class AspectRatioMode(val label: String, val widthOverHeight: Float) {
    RATIO_4_3("4:3", 3f / 4f),
    RATIO_16_9("16:9", 9f / 16f),
    RATIO_1_1("1:1", 1f),
    FULL("Full", 0f);
}

enum class TimerMode(val seconds: Int) { OFF(0), THREE(3), TEN(10) }

enum class VideoResolution(val label: String, val longEdge: Int, val shortEdge: Int) {
    HD("720p", 1280, 720),
    FHD("1080p", 1920, 1080),
    UHD("4K", 3840, 2160),
}

enum class StabilizationMode { OFF, STANDARD, GYRO_EIS }

enum class CameraBackend { CAMERAX, CAMERA2 }

/**
 * Manual sensor overrides. A `null` field means "automatic".
 */
data class ManualSettings(
    val iso: Int? = null,
    val exposureTimeNs: Long? = null,
    /** Lens focus distance in diopters (0 = infinity). */
    val focusDiopters: Float? = null,
    val whiteBalanceKelvin: Int? = null,
    val evIndex: Int = 0,
) {
    val isFullyAuto: Boolean
        get() = iso == null && exposureTimeNs == null && focusDiopters == null && whiteBalanceKelvin == null && evIndex == 0

    companion object {
        val AUTO = ManualSettings()

        /** Standard photographic shutter stops for the Pro dial (ns). */
        val SHUTTER_STOPS_NS: List<Long> = listOf(
            1_000_000_000L / 8000, 1_000_000_000L / 4000, 1_000_000_000L / 2000, 1_000_000_000L / 1000,
            1_000_000_000L / 500, 1_000_000_000L / 250, 1_000_000_000L / 125, 1_000_000_000L / 60,
            1_000_000_000L / 30, 1_000_000_000L / 15, 1_000_000_000L / 8, 1_000_000_000L / 4,
            1_000_000_000L / 2, 1_000_000_000L, 2_000_000_000L, 4_000_000_000L,
        )

        fun formatShutter(ns: Long): String =
            if (ns >= 1_000_000_000L) "${ns / 1_000_000_000L}\"" else "1/${(1_000_000_000.0 / ns).toInt()}"
    }
}

/** Everything a CameraController needs to (re)configure a session. */
data class SessionConfig(
    val lens: CameraLens,
    val mode: CaptureMode,
    val aspect: AspectRatioMode,
    val quality: QualityProfile,
    val flash: FlashMode,
    val captureRaw: Boolean,
    val stabilization: StabilizationMode,
    val targetFps: Int,
    val videoResolution: VideoResolution,
    val useExtensions: Boolean = true,
    /** Request the OEM HDR extension in Photo mode when available. */
    val hdr: Boolean = false,
    /** Keep a smooth 30–60 fps AE floor in Photo mode when Live Photo is armed. */
    val livePhoto: Boolean = false,
    /** Hardware JPEG encoder quality (70..100) for CameraX ImageCapture. */
    val jpegQuality: Int = 95,
)

data class PhotoRequest(
    /**
     * Physical device orientation in OrientationEventListener convention, snapped to
     * 0/90/180/270 (absolute, relative to the natural orientation). Drives EXIF/JPEG orientation.
     */
    val deviceOrientationDegrees: Int,
    /** Clockwise rotation that makes the *rendered* (display-upright) frame upright. */
    val renderedFrameRotation: Int,
    val captureRaw: Boolean,
    val jpegQuality: Int,
    val burst: Boolean = false,
    /** Invoked at the exact moment sensor still exposure starts (after AF convergence). */
    val onCaptureStarted: (() -> Unit)? = null,
)
