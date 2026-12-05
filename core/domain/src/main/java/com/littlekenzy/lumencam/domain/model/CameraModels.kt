package com.littlekenzy.lumencam.domain.model

/**
 * Physical direction a camera faces.
 */
enum class LensFacing { BACK, FRONT, EXTERNAL }

/**
 * Optical role of a lens, derived at runtime from focal length / field of view.
 * Only lenses that actually exist on the device are ever surfaced to the UI.
 */
enum class LensKind(val shortLabel: String) {
    ULTRA_WIDE("0.5×"),
    WIDE("1×"),
    TELEPHOTO("Tele"),
    FRONT("Front"),
    DEPTH("Depth"),
    EXTERNAL("Ext"),
}

/**
 * A user-selectable lens.
 *
 * Modern phones often expose a single *logical* multi-camera (e.g. id "0") that hides
 * several physical sensors. Those physical sensors are reached through
 * CONTROL_ZOOM_RATIO, so a [CameraLens] may point to the same [cameraId] as another lens
 * but with a different [zoomRatio]. Stand-alone lenses (published as their own camera id)
 * get their own [cameraId] and a zoom ratio of 1.
 *
 * @property key stable unique key used for persistence and UI identity.
 * @property label text shown in the lens switcher ("0.5", "1", "3" …).
 */
data class CameraLens(
    val key: String,
    val cameraId: String,
    val facing: LensFacing,
    val kind: LensKind,
    val label: String,
    val zoomRatio: Float = 1f,
    val focalLengthMm: Float = 0f,
    val equivalentFocalMm: Float = 0f,
)

/** CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL mapped to an ordered enum. */
enum class HardwareLevel(val rank: Int) {
    LEGACY(0), LIMITED(1), EXTERNAL(1), FULL(2), LEVEL_3(3);
}

/** Integer range helper that does not depend on android.util.Range (unit-testable). */
data class IntSpan(val lower: Int, val upper: Int) {
    operator fun contains(v: Int) = v in lower..upper
    fun clamp(v: Int) = v.coerceIn(lower, upper)
}

data class LongSpan(val lower: Long, val upper: Long) {
    fun clamp(v: Long) = v.coerceIn(lower, upper)
}

data class FloatSpan(val lower: Float, val upper: Float) {
    fun clamp(v: Float) = v.coerceIn(lower, upper)
}

data class SizePx(val width: Int, val height: Int) {
    val area: Long get() = width.toLong() * height
    val longEdge: Int get() = maxOf(width, height)
    val shortEdge: Int get() = minOf(width, height)
}

/**
 * Everything the app learned about one camera id from CameraCharacteristics.
 * Every feature in the UI is gated on these flags so unsupported features are hidden
 * rather than crashing.
 */
data class CameraCapabilities(
    val cameraId: String,
    val facing: LensFacing,
    val hardwareLevel: HardwareLevel,
    val sensorOrientation: Int,
    val supportsRaw: Boolean,
    val supportsManualSensor: Boolean,
    val supportsManualFocus: Boolean,
    val supportsManualWhiteBalance: Boolean,
    val supportsOis: Boolean,
    val supportsVideoStabilization: Boolean,
    val supportsPreviewStabilization: Boolean = false,
    val supports60Fps: Boolean,
    val supportsHighSpeed: Boolean,
    val maxHighSpeedFps: Int,
    val supportsDepth: Boolean,
    val supportsLogicalMultiCamera: Boolean,
    val hasFlash: Boolean,
    val supportsHdrExtension: Boolean = false,
    val supportsNightExtension: Boolean = false,
    val supportsBokehExtension: Boolean = false,
    val zoomRange: FloatSpan = FloatSpan(1f, 1f),
    val isoRange: IntSpan? = null,
    val exposureTimeRangeNs: LongSpan? = null,
    val minFocusDistanceDiopters: Float = 0f,
    val evRange: IntSpan = IntSpan(0, 0),
    val evStep: Float = 0f,
    val aeFpsRanges: List<IntSpan> = emptyList(),
    val maxAeFps: Int = 30,
    val maxPreviewSize: SizePx? = null,
    val maxJpegSize: SizePx? = null,
    val rawSize: SizePx? = null,
) {
    val supportsManualExposure: Boolean get() = supportsManualSensor && isoRange != null && exposureTimeRangeNs != null
    val supportsExposureCompensation: Boolean get() = evRange.upper > evRange.lower
}

/** Raw hardware facts used by the tier classifier. */
data class DeviceSpecs(
    val totalRamMb: Long,
    val cpuCores: Int,
    val maxCpuFreqMhz: Int,
    val sdkInt: Int,
    val isLowRamDevice: Boolean,
    val mediaPerformanceClass: Int,
    val bestHardwareLevel: HardwareLevel,
    val glesVersionMajor: Int,
)

/**
 * Result of runtime capability detection for the whole device.
 */
data class DeviceProfile(
    val specs: DeviceSpecs,
    val detectedTier: DeviceTier,
    val lenses: List<CameraLens>,
    val capabilities: Map<String, CameraCapabilities>,
) {
    fun capabilitiesFor(lens: CameraLens?): CameraCapabilities? = lens?.let { capabilities[it.cameraId] }
    val backLenses: List<CameraLens> get() = lenses.filter { it.facing == LensFacing.BACK }
    val frontLenses: List<CameraLens> get() = lenses.filter { it.facing == LensFacing.FRONT }
    val defaultLens: CameraLens?
        get() = lenses.firstOrNull { it.facing == LensFacing.BACK && it.kind == LensKind.WIDE }
            ?: lenses.firstOrNull { it.facing == LensFacing.BACK }
            ?: lenses.firstOrNull()

    companion object {
        val EMPTY = DeviceProfile(
            specs = DeviceSpecs(0, 0, 0, 0, false, 0, HardwareLevel.LEGACY, 3),
            detectedTier = DeviceTier.MID,
            lenses = emptyList(),
            capabilities = emptyMap(),
        )
    }
}
