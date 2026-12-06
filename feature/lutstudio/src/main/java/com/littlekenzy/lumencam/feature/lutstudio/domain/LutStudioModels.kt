package com.littlekenzy.lumencam.feature.lutstudio.domain

import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.HdrLutMode
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.model.VideoResolution

enum class LutType { LUT_1D, LUT_3D }

enum class LutFormat(val extension: String, val displayName: String) {
    CUBE("cube", "Adobe / Resolve (.cube)"),
    LUSTRE_3DL("3dl", "Lustre / Flame (.3dl)"),
    HALD_PNG("png", "HALD CLUT (.png)"),
    STRIP_PNG("png", "Strip LUT (.png)"),
    SPEEDGRADE_LOOK("look", "SpeedGrade (.look)"),
    CINESPACE_CSP("csp", "Cinespace (.csp)"),
    LUMEN_PACKAGE("lmlut", "LumenCam Look (.lmlut)"),
    ZIP_PACK("zip", "LUT Pack (.zip)");
}

enum class LicenceCategory(val badge: String, val requiresConfirm: Boolean, val allowsRedistribution: Boolean) {
    FREE_TO_USE("Free to use", requiresConfirm = false, allowsRedistribution = true),
    SHARE_ALIKE("Share-alike / conditions", requiresConfirm = false, allowsRedistribution = true),
    NON_COMMERCIAL("Non-commercial", requiresConfirm = true, allowsRedistribution = false),
    UNKNOWN("Unknown — check author", requiresConfirm = true, allowsRedistribution = false);
}

/**
 * Unified parsed LUT representation shared by every parser, writer, GPU uploader and stack combiner.
 *
 * - For [LutType.LUT_3D]: [data] has length `size * size * size * 3`, indexed as
 *   `((b * size + g) * size + r) * 3` (R fastest, then G, then B — canonical `.cube` & GL 3D order).
 * - For [LutType.LUT_1D]: [data] has length `size * 3`, indexed as `i * 3 + channel`.
 * - Optional [preLut1D] (from `.csp` Cinespace files): per-channel 1D pre-shaper applied before 3D lookup.
 */
data class LutData(
    val title: String,
    val type: LutType,
    val size: Int,
    val data: FloatArray,
    val domainMin: FloatArray = floatArrayOf(0f, 0f, 0f),
    val domainMax: FloatArray = floatArrayOf(1f, 1f, 1f),
    val preLut1D: FloatArray? = null,
    val preLutSize: Int = 0,
    val inputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val outputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val format: LutFormat = LutFormat.CUBE,
    val author: String = "",
    val description: String = "",
    val licence: String = "unknown",
    val sourceUrl: String = "",
    val contentHash: String = "",
    val categoryHint: String = "",
    val repairedCount: Int = 0,
    val warnings: List<String> = emptyList(),
) {
    val expectedFloatCount: Int
        get() = when (type) {
            LutType.LUT_1D -> size * 3
            LutType.LUT_3D -> size * size * size * 3
        }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LutData) return false
        return title == other.title && type == other.type && size == other.size &&
            contentHash == other.contentHash && inputSpace == other.inputSpace &&
            outputSpace == other.outputSpace && format == other.format &&
            data.contentEquals(other.data)
    }

    override fun hashCode(): Int = 31 * contentHash.hashCode() + size
}

/** Structured parse result supporting both strict rejection (with line number) and repair mode. */
sealed interface LutParseResult {
    data class Success(val lut: LutData, val embeddedTemplateJson: String? = null) : LutParseResult
    data class Malformed(
        val fileName: String,
        val reason: String,
        val lineNumber: Int? = null,
        val canRepair: Boolean = false,
    ) : LutParseResult
}

/** Device-tier LUT engine limits (Section 5). */
data class LutTierLimits(
    val maxStackedLuts: Int,
    val maxCubeSize: Int,
    val useFloat16: Boolean,
    val useTetrahedral: Boolean,
    val use8BitDither: Boolean,
    val maxPreviewDownloadBytes: Long,
) {
    companion object {
        fun forTier(tier: DeviceTier): LutTierLimits = when (tier) {
            DeviceTier.LOW -> LutTierLimits(
                maxStackedLuts = 1,
                maxCubeSize = 33,
                useFloat16 = false,
                useTetrahedral = false,
                use8BitDither = true,
                maxPreviewDownloadBytes = 1L * 1024L * 1024L,
            )
            DeviceTier.MID -> LutTierLimits(
                maxStackedLuts = 2,
                maxCubeSize = 33,
                useFloat16 = true,
                useTetrahedral = true,
                use8BitDither = false,
                maxPreviewDownloadBytes = 2L * 1024L * 1024L,
            )
            DeviceTier.HIGH -> LutTierLimits(
                maxStackedLuts = 3,
                maxCubeSize = 65,
                useFloat16 = true,
                useTetrahedral = true,
                use8BitDither = false,
                maxPreviewDownloadBytes = 5L * 1024L * 1024L,
            )
        }
    }
}

/** One layer in a stacked LUT chain (up to 3 LUTs pre-combined into a single GPU 3D texture). */
data class LutStackEntry(
    val lutId: String,
    val title: String,
    val intensity: Float = 1f,
    val inputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val enabled: Boolean = true,
)

enum class TemplateApplyScope(val label: String) {
    COLOUR_ONLY("Colour only"),
    COLOUR_AND_QUALITY("Colour + Quality"),
    EVERYTHING("Everything (Colour + Quality + HDR + Cinematic)");

    companion object {
        fun fromToken(s: String?): TemplateApplyScope =
            entries.firstOrNull { it.name.equals(s, ignoreCase = true) } ?: EVERYTHING
    }
}

enum class FilmGrainSize(val label: String) { FINE("Fine"), MEDIUM("Medium"), COARSE("Coarse") }

enum class LetterboxPreset(val label: String, val ratio: Float) {
    OFF("Off", 0f),
    CINEMASCOPE_239("2.39:1", 2.39f),
    ANAMORPHIC_235("2.35:1", 2.35f),
    WIDESCREEN_185("1.85:1", 1.85f);

    companion object {
        fun fromRatio(r: Float): LetterboxPreset =
            entries.minByOrNull { kotlin.math.abs(it.ratio - r) }?.takeIf { kotlin.math.abs(it.ratio - r) < 0.05f } ?: OFF
    }
}

enum class ColourStyleStarter(val label: String, val subtitle: String) {
    TEAL_ORANGE("Teal & Orange", "Blockbuster shadow/skin separation"),
    BLEACH_BYPASS("Bleach Bypass", "High-contrast desaturated silver"),
    KODAK_WARM("Kodak-Style Warm", "Golden highlights, rich skin tones"),
    FUJI_CHROME("Fuji-Style Chrome", "Cool shadows, crisp greens & reds"),
    PASTEL_SOFT("Pastel Soft", "Airy lifted shadows & soft hues"),
    MONOCHROME("Monochrome", "High-acutance silver gelatin B&W"),
}

enum class LookBuilderTab(val label: String) {
    COLOUR("Colour"),
    QUALITY("Quality"),
    HDR("HDR"),
    CINEMATIC("Cinematic"),
}

enum class ScopeMode(val label: String) {
    NONE("Off"),
    HISTOGRAM("Histogram"),
    WAVEFORM("Waveform"),
    VECTORSCOPE("Vectorscope"),
    FALSE_COLOUR("False Colour"),
}

enum class SceneHint(val label: String) {
    DAYLIGHT("Daylight"),
    LOW_LIGHT("Low Light"),
    PORTRAIT("Portrait"),
    HIGH_DR("High DR / Backlit"),
    ACTION("Action / Motion"),
    LANDSCAPE("Landscape"),
}

/**
 * Full Look Builder & Template specification (Section 6 + Section 7).
 * Persisted in Room (`TemplateEntity`) and exportable inside `.lmlut` packages as `look.json`.
 */
data class LookTemplate(
    val id: String,
    val name: String,
    val category: String,
    val description: String = "",
    val author: String = "LumenCam",
    val licence: String = "MIT",
    val isBuiltIn: Boolean = false,
    val tags: List<String> = emptyList(),
    val colourLabelHex: Long = 0xFF5AC8FA,
    val applyScope: TemplateApplyScope = TemplateApplyScope.EVERYTHING,
    val applyOnLaunch: Boolean = false,
    val isFavourite: Boolean = false,
    val isPinned: Boolean = false,
    val pinnedOrder: Int = 0,
    val coverSwatchStart: Long = 0xFF1D3557,
    val coverSwatchEnd: Long = 0xFFE76F51,
    val thumbnailPath: String? = null,
    // ---- Colour tab ----
    val builtInFilterId: String = "original",
    val lutStack: List<LutStackEntry> = emptyList(),
    val lutIntensity: Float = 1f,
    val inputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
    val adjustments: LookAdjustments = LookAdjustments(),
    val toneCurve: ToneCurve = ToneCurve.IDENTITY,
    val hueSatWeights: List<Float> = List(8) { 0f },
    val skinToneProtect: Float = 0.25f,
    // ---- Quality tab ----
    val photoFormat: String = "JPEG", // JPEG, HEIF, RAW_DNG, RAW_PLUS_JPEG
    val photoQuality: Int = 95,
    val photoResolution: String = "FULL", // FULL, 12MP, 48MP
    val videoResolution: VideoResolution = VideoResolution.FHD,
    val videoFps: Int = 30, // 24, 25, 30, 48, 50, 60
    val videoCodec: String = "H264", // H264, HEVC
    val bitDepth: Int = 8, // 8 or 10
    val videoBitratePreset: String = "STANDARD", // STANDARD, HIGH, MASTER
    val stabilization: String = "STANDARD", // OFF, STANDARD, GYRO_EIS
    val aspectRatio: AspectRatioMode = AspectRatioMode.RATIO_4_3,
    val livePhoto: Boolean = false,
    val noiseReduction: String = "BALANCED", // OFF, LOW, BALANCED, HIGH
    val sharpness: Float = 0f,
    // ---- HDR tab ----
    val hdrMode: String = "AUTO", // OFF, AUTO, ALWAYS
    val ultraHdrGainMap: Boolean = true,
    val videoHdrFormat: String = "SDR", // SDR, HLG, HDR10
    val hdrLutMode: HdrLutMode = HdrLutMode.SDR_THEN_EXPAND,
    val highlightProtection: Float = 0.25f,
    val shadowLift: Float = 0.1f,
    val toneMappingStrength: Float = 0.5f,
    // ---- Cinematic tab ----
    val shutterAngleLock180: Boolean = false,
    val cineProfile: String = "REC709", // REC709, FLAT, LOG
    val bakeLutIntoVideo: Boolean = true,
    val letterbox: LetterboxPreset = LetterboxPreset.OFF,
    val filmGrain: Float = 0f,
    val filmGrainSize: FilmGrainSize = FilmGrainSize.FINE,
    val halation: Float = 0f,
    val bloom: Float = 0f,
    val gateWeave: Float = 0f,
    val vignette: Float = 0f,
    val chromaticAberration: Float = 0f,
    val edgeSoftness: Float = 0f,
    val portraitBlur: Float = 0f,
    val sceneHints: List<SceneHint> = emptyList(),
    // Usage metadata populated from Room
    val usageCount: Int = 0,
    val lastUsedMs: Long = 0L,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

/** Summary item for imported / cached LUTs stored in Room + app-private storage. */
data class StoredLutItem(
    val id: String,
    val title: String,
    val filePath: String,
    val thumbnailPath: String?,
    val format: LutFormat,
    val type: LutType,
    val size: Int,
    val inputSpace: ColorSpaceProfile,
    val outputSpace: ColorSpaceProfile,
    val author: String,
    val licence: String,
    val sourceUrl: String,
    val contentHash: String,
    val folder: String,
    val tags: List<String>,
    val colourLabelHex: Long,
    val isFavourite: Boolean,
    val fileSizeBytes: Long,
    val importedAtMs: Long,
    val lastUsedMs: Long,
    val usageCount: Int,
) {
    val licenceCategory: LicenceCategory get() = LicenceClassifier.classify(licence)
}

/** Curated or searched public GitHub LUT repository (Section 8). */
data class CommunityRepo(
    val id: String,
    val name: String,
    val fullName: String,
    val author: String,
    val description: String,
    val htmlUrl: String,
    val defaultBranch: String,
    val licence: String,
    val stars: Int,
    val lutCount: Int,
    val formats: List<String>,
    val tags: List<String>,
    val lutRootPath: String = "",
    val samplePaths: List<String> = emptyList(),
    val isCurated: Boolean = true,
    val updatedAt: String = "",
) {
    val licenceCategory: LicenceCategory get() = LicenceClassifier.classify(licence)
}

data class GitHubTreeFile(
    val path: String,
    val name: String,
    val folder: String,
    val sizeBytes: Long,
    val downloadUrl: String,
    val extension: String,
)

data class GitHubRateLimitInfo(
    val limit: Int = 60,
    val remaining: Int = 60,
    val resetEpochSec: Long = 0L,
    val isLimited: Boolean = false,
)

/** Deterministic SPDX licence classification (Section 8 + Section 14). */
object LicenceClassifier {
    private val FREE_TOKENS = setOf(
        "MIT", "CC0-1.0", "CC0", "UNLICENSE", "0BSD", "ISC", "BSD-2-CLAUSE", "BSD-3-CLAUSE",
        "APACHE-2.0", "CC-BY-4.0", "CC-BY-3.0", "WTFPL", "ZLIB", "PUBLIC DOMAIN",
    )
    private val SHARE_ALIKE_TOKENS = setOf(
        "CC-BY-SA-4.0", "CC-BY-SA-3.0", "GPL-3.0", "GPL-3.0-ONLY", "GPL-3.0-OR-LATER",
        "GPL-2.0", "GPL-2.0-ONLY", "GPL-2.0-OR-LATER", "LGPL-3.0", "LGPL-2.1",
        "AGPL-3.0", "MPL-2.0", "EPL-2.0", "EUPL-1.2",
    )

    fun classify(rawLicence: String?): LicenceCategory {
        val norm = rawLicence?.trim()?.uppercase().orEmpty()
        if (norm.isBlank() || norm == "UNKNOWN" || norm == "NOASSERTION" || norm == "NONE" || norm == "OTHER") {
            return LicenceCategory.UNKNOWN
        }
        if (norm.contains("-NC") || norm.contains("NON-COMMERCIAL") || norm.contains("NONCOMMERCIAL") || norm.contains("PERSONAL ONLY")) {
            return LicenceCategory.NON_COMMERCIAL
        }
        if (norm in FREE_TOKENS || norm.startsWith("MIT") || norm.startsWith("CC0") || norm.startsWith("APACHE") || norm.startsWith("BSD")) {
            return LicenceCategory.FREE_TO_USE
        }
        if (norm in SHARE_ALIKE_TOKENS || norm.contains("-SA") || norm.contains("GPL") || norm.contains("MPL")) {
            return LicenceCategory.SHARE_ALIKE
        }
        if (norm.startsWith("CC-BY")) {
            return LicenceCategory.FREE_TO_USE
        }
        return LicenceCategory.UNKNOWN
    }
}
