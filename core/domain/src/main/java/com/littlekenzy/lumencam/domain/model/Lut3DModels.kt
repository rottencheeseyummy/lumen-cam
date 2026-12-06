package com.littlekenzy.lumencam.domain.model

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Working / intended colour space of a 1D or 3D LUT.
 * [shaderCode] is passed directly to `grade.frag` and `ltv_compose.frag`.
 */
enum class ColorSpaceProfile(val label: String, val shaderCode: Int, val isLog: Boolean) {
    REC709_SRGB("Rec.709 / sRGB", 0, false),
    LINEAR_SRGB("Linear Rec.709", 1, false),
    LOG_C("ARRI LogC3", 2, true),
    S_LOG3("Sony S-Log3", 3, true),
    V_LOG("Panasonic V-Log", 4, true),
    F_LOG("Fujifilm F-Log", 5, true),
    N_LOG("Nikon N-Log", 6, true),
    CINEON("Cineon Log", 7, true),
    ACESCCT("ACEScct", 8, true),
    HLG("Rec.2020 HLG", 9, false),
    PQ("Rec.2020 PQ", 10, false);

    companion object {
        fun fromToken(token: String?): ColorSpaceProfile =
            entries.firstOrNull { it.name.equals(token, ignoreCase = true) } ?: REC709_SRGB
    }
}

/** How a 3D LUT interacts with HDR capture / preview / export. */
enum class HdrLutMode(val label: String, val shaderCode: Int) {
    /** Convert HDR -> SDR working range, apply LUT, then re-expand highlights smoothly. */
    SDR_THEN_EXPAND("Apply in SDR then expand", 0),
    /** Apply LUT directly in HLG working space (intended for HDR-native LUTs). */
    HLG_WORKING_SPACE("Apply in HLG working space", 1),
    /** Bypass the LUT whenever HDR capture is enabled. */
    OFF_IN_HDR("Off in HDR", 2);

    companion object {
        fun fromToken(token: String?): HdrLutMode =
            entries.firstOrNull { it.name.equals(token, ignoreCase = true) } ?: SDR_THEN_EXPAND
    }
}

/** 3D LUT interpolation quality preference. */
enum class LutInterpolationMode(val label: String) {
    AUTO("Auto (by device tier)"),
    TETRAHEDRAL("Tetrahedral (high quality)"),
    TRILINEAR("Trilinear (fast)");

    companion object {
        fun fromToken(token: String?): LutInterpolationMode =
            entries.firstOrNull { it.name.equals(token, ignoreCase = true) } ?: AUTO
    }
}

/** 3D LUT texture bit-depth preference. */
enum class LutPrecisionMode(val label: String) {
    AUTO("Auto (by device tier)"),
    FLOAT16("16-bit float"),
    UINT8_DITHER("8-bit + dither");

    companion object {
        fun fromToken(token: String?): LutPrecisionMode =
            entries.firstOrNull { it.name.equals(token, ignoreCase = true) } ?: AUTO
    }
}

/**
 * Runtime GPU payload representing the active single or stacked (pre-combined) 3D LUT
 * plus Look Builder film-emulation & scope controls.
 *
 * [rgbData] stores `size^3 * 3` floats in canonical `.cube` / OpenGL 3D texture order:
 * index = `(b * size * size + g * size + r) * 3` (R varies fastest, then G, then B).
 */
class CustomLut3DPayload(
    val id: String,
    val title: String,
    val contentHash: String,
    val size: Int,
    val rgbData: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val intensity: Float = 1f,
    val inputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val outputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val hdrMode: HdrLutMode = HdrLutMode.SDR_THEN_EXPAND,
    val hdrActive: Boolean = false,
    val preferTetrahedral: Boolean = true,
    val preferFloat16: Boolean = true,
    val dither8Bit: Boolean = false,
    /** When false in Video mode, LUT is shown on viewfinder only and recorded video stays flat/log. */
    val bakeIntoVideo: Boolean = true,
    /** Film emulation & cinematic Look Builder shader parameters (0 = neutral). */
    val halation: Float = 0f,
    val bloom: Float = 0f,
    val chromaticAberration: Float = 0f,
    val edgeSoftness: Float = 0f,
    val gateWeave: Float = 0f,
    val skinToneProtect: Float = 0f,
    /** 8-point Hue-vs-Sat offsets (-1..+1) at 0°, 45°, 90°, 135°, 180°, 225°, 270°, 315°. */
    val hueSatWeights: FloatArray = FloatArray(8),
    /** Letterbox aspect ratio (0 = off, 2.39f, 2.35f, 1.85f). */
    val letterboxAspect: Float = 0f,
    /** Split-view wipe X position in [0..1]; negative disables split compare. */
    val splitViewRatio: Float = -1f,
    /** IRE false-colour exposure overlay (for Look Builder scope monitoring). */
    val falseColorOverlay: Boolean = false,
    /** Optional version counter bumped when settings change with the same texture hash. */
    val revision: Long = 0L,
) {
    val isValid: Boolean
        get() = size >= 2 && rgbData.size == size * size * size * 3

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CustomLut3DPayload) return false
        return id == other.id &&
            contentHash == other.contentHash &&
            size == other.size &&
            intensity == other.intensity &&
            inputSpace == other.inputSpace &&
            outputSpace == other.outputSpace &&
            hdrMode == other.hdrMode &&
            hdrActive == other.hdrActive &&
            preferTetrahedral == other.preferTetrahedral &&
            preferFloat16 == other.preferFloat16 &&
            dither8Bit == other.dither8Bit &&
            bakeIntoVideo == other.bakeIntoVideo &&
            halation == other.halation &&
            bloom == other.bloom &&
            chromaticAberration == other.chromaticAberration &&
            edgeSoftness == other.edgeSoftness &&
            gateWeave == other.gateWeave &&
            skinToneProtect == other.skinToneProtect &&
            letterboxAspect == other.letterboxAspect &&
            splitViewRatio == other.splitViewRatio &&
            falseColorOverlay == other.falseColorOverlay &&
            revision == other.revision &&
            hueSatWeights.contentEquals(other.hueSatWeights)
    }

    override fun hashCode(): Int {
        var r = contentHash.hashCode()
        r = 31 * r + size
        r = 31 * r + intensity.hashCode()
        r = 31 * r + inputSpace.hashCode()
        r = 31 * r + hdrMode.hashCode()
        r = 31 * r + hdrActive.hashCode()
        r = 31 * r + preferTetrahedral.hashCode()
        r = 31 * r + preferFloat16.hashCode()
        r = 31 * r + bakeIntoVideo.hashCode()
        r = 31 * r + revision.hashCode()
        return r
    }
}

/**
 * Process-wide reactive bridge publishing the active 3D LUT / Look Builder GPU payload to
 * live preview (`CameraRenderer`), stills (`OffscreenImageProcessor`), video recording,
 * Clean Shot, and Live to Video (`GpuVideoCompositor`) without circular module dependencies.
 */
object ActiveLut3DRegistry {
    private val _active = MutableStateFlow<CustomLut3DPayload?>(null)
    val active: StateFlow<CustomLut3DPayload?> = _active.asStateFlow()

    @Volatile
    var current: CustomLut3DPayload? = null
        private set

    fun set(payload: CustomLut3DPayload?) {
        current = payload
        _active.value = payload
    }

    fun clear() = set(null)
}
