package com.littlekenzy.lumencam.domain.model

enum class FilterCategory(val label: String) {
    PRO_STYLE("Pro Styles"),
    CREATIVE("Film & Creative"),
}

/**
 * A LUT-based colour grade / Photographic Style. [lutAsset] points to a 512×512 PNG in
 * `core/rendering/src/main/assets/luts/` encoding a 64³ colour cube as an 8×8 grid of
 * 64×64 tiles (GPUImage "lookup" layout). `null` = neutral standard.
 */
data class FilterPreset(
    val id: String,
    val displayName: String,
    val lutAsset: String?,
    val category: FilterCategory = FilterCategory.PRO_STYLE,
    /** Accent swatch colour (ARGB) shown in style chips for quick visual scanning. */
    val swatchArgb: Long = 0xFFE8E8E8,
) {
    companion object {
        val ORIGINAL = FilterPreset("original", "Standard", null, FilterCategory.PRO_STYLE, 0xFFE5E5EA)

        val BUILT_IN: List<FilterPreset> = listOf(
            // Flagship iPhone 16/17 Pro Photographic Styles & Pro Video Cine
            ORIGINAL,
            FilterPreset("amber", "Amber", "luts/amber.png", FilterCategory.PRO_STYLE, 0xFFE9A84C),
            FilterPreset("rose_gold", "Rose Gold", "luts/rose_gold.png", FilterCategory.PRO_STYLE, 0xFFE6A4A0),
            FilterPreset("vibrant_pro", "Vibrant", "luts/vibrant_pro.png", FilterCategory.PRO_STYLE, 0xFF34C759),
            FilterPreset("luminous", "Luminous", "luts/luminous.png", FilterCategory.PRO_STYLE, 0xFFFDF6E3),
            FilterPreset("dramatic", "Dramatic", "luts/dramatic.png", FilterCategory.PRO_STYLE, 0xFF4A6FA5),
            FilterPreset("pro_cine", "Pro Cine", "luts/pro_cine.png", FilterCategory.PRO_STYLE, 0xFF2FA4B8),
            FilterPreset("quiet", "Quiet", "luts/quiet.png", FilterCategory.PRO_STYLE, 0xFF8E9AA0),
            FilterPreset("cozy", "Cozy", "luts/cozy.png", FilterCategory.PRO_STYLE, 0xFFD98A4E),
            FilterPreset("ethereal", "Ethereal", "luts/ethereal.png", FilterCategory.PRO_STYLE, 0xFFDCC9E8),
            FilterPreset("stark_bw", "Stark B&W", "luts/stark_bw.png", FilterCategory.PRO_STYLE, 0xFF636366),
            // Classic Film & Creative LUTs
            FilterPreset("cinema", "Cinema", "luts/cinema.png", FilterCategory.CREATIVE, 0xFF2C7DA0),
            FilterPreset("golden", "Golden", "luts/golden.png", FilterCategory.CREATIVE, 0xFFF4B942),
            FilterPreset("vivid", "Vivid", "luts/vivid.png", FilterCategory.CREATIVE, 0xFFFF6B4A),
            FilterPreset("chrome", "Chrome", "luts/chrome.png", FilterCategory.CREATIVE, 0xFF5B86E5),
            FilterPreset("fade", "Fade", "luts/fade.png", FilterCategory.CREATIVE, 0xFFB8ADA0),
            FilterPreset("arctic", "Arctic", "luts/arctic.png", FilterCategory.CREATIVE, 0xFF7EC8E3),
            FilterPreset("neon", "Neon", "luts/neon.png", FilterCategory.CREATIVE, 0xFFB54DFF),
            FilterPreset("noir", "Noir", "luts/noir.png", FilterCategory.CREATIVE, 0xFF3A3A3C),
            FilterPreset("mono", "Mono", "luts/mono.png", FilterCategory.CREATIVE, 0xFF98989D),
        )

        fun byCategory(category: FilterCategory): List<FilterPreset> =
            if (category == FilterCategory.PRO_STYLE) BUILT_IN.filter { it.category == FilterCategory.PRO_STYLE }
            else listOf(ORIGINAL) + BUILT_IN.filter { it.category == FilterCategory.CREATIVE }

        fun byId(id: String?): FilterPreset = BUILT_IN.firstOrNull { it.id == id } ?: ORIGINAL
    }
}

/**
 * Global tone & pro colour-grading adjustments evaluated in a single GPU pass (`grade.frag`)
 * for preview, video recording, Live Photos, stills and the post-capture editor.
 * All values are normalised: 0 = neutral.
 */
data class LookAdjustments(
    /** Exposure in EV stops, -2..2. */
    val exposure: Float = 0f,
    /** Smooth highlight recovery / boost, -1..1. */
    val highlights: Float = 0f,
    /** Shadow lift / sculptural deepen, -1..1. */
    val shadows: Float = 0f,
    val contrast: Float = 0f,
    /** Skin-tone-protecting smart saturation, -1..1. */
    val vibrance: Float = 0f,
    val saturation: Float = 0f,
    /** Warm/cool white balance shift, -1..1. */
    val warmth: Float = 0f,
    /** Green/magenta shift, -1..1. */
    val tint: Float = 0f,
    /** iPhone Pro Photographic Style 2D pad Y-axis: -1 (moody/deep) .. +1 (bright/airy). */
    val styleTone: Float = 0f,
    /** iPhone Pro Photographic Style 2D pad X-axis: -1 (muted) .. +1 (rich vibrant). */
    val styleColor: Float = 0f,
    /** Split-toning shadows: -1 (cool teal) .. +1 (warm amber). */
    val shadowTint: Float = 0f,
    /** Split-toning highlights: -1 (cool silver) .. +1 (warm gold). */
    val highlightTint: Float = 0f,
    /** Filmic matte black-point lift, 0..1. */
    val fade: Float = 0f,
    val vignette: Float = 0f,
    val grain: Float = 0f,
    val sharpen: Float = 0f,
) {
    val isNeutral: Boolean
        get() = exposure == 0f && highlights == 0f && shadows == 0f && contrast == 0f &&
            vibrance == 0f && saturation == 0f && warmth == 0f && tint == 0f &&
            styleTone == 0f && styleColor == 0f && shadowTint == 0f && highlightTint == 0f &&
            fade == 0f && vignette == 0f && grain == 0f && sharpen == 0f

    companion object {
        /** Balanced iPhone 17 Pro-like smart HDR polish (great baseline for Photo & Video). */
        val IPHONE_PRO = LookAdjustments(
            highlights = -0.18f,
            shadows = 0.14f,
            contrast = 0.08f,
            vibrance = 0.16f,
            warmth = 0.06f,
            styleTone = -0.05f,
            styleColor = 0.10f,
        )

        /** Theatrical Pro Video teal-and-amber cinematic grade. */
        val PRO_VIDEO = LookAdjustments(
            highlights = -0.25f,
            shadows = -0.08f,
            contrast = 0.14f,
            vibrance = 0.12f,
            shadowTint = -0.30f,
            highlightTint = 0.25f,
            fade = 0.12f,
            vignette = 0.18f,
        )
    }
}

/** Synthetic depth-of-field parameters (used when no hardware Bokeh extension exists). */
data class PortraitParams(
    val enabled: Boolean = false,
    /** Focus centre in normalised view coordinates (0..1, origin top-left). */
    val focusX: Float = 0.5f,
    val focusY: Float = 0.45f,
    /** Radius of the in-focus ellipse relative to the short edge. */
    val radius: Float = 0.28f,
    /** Strength 0..1. */
    val strength: Float = 0.8f,
) {
    /**
     * Rotates the focus point clockwise by [degrees] (0/90/180/270) around the frame
     * centre, optionally mirroring x first. Used to map a viewfinder tap onto the saved photo.
     */
    fun rotated(degrees: Int, flipX: Boolean = false): PortraitParams {
        val x0 = if (flipX) 1f - focusX else focusX
        val y0 = focusY
        val (x, y) = when (((degrees % 360) + 360) % 360) {
            90 -> (1f - y0) to x0
            180 -> (1f - x0) to (1f - y0)
            270 -> y0 to (1f - x0)
            else -> x0 to y0
        }
        return copy(focusX = x, focusY = y)
    }
}

/** Complete "look" applied to preview, captured photos, video and the editor. */
data class LookState(
    val filter: FilterPreset = FilterPreset.ORIGINAL,
    val filterIntensity: Float = 1f,
    val adjustments: LookAdjustments = LookAdjustments(),
    val curve: ToneCurve = ToneCurve.IDENTITY,
    val portrait: PortraitParams = PortraitParams(),
) {
    val isIdentity: Boolean
        get() = (filter.lutAsset == null || filterIntensity == 0f) && adjustments.isNeutral &&
            curve.isIdentity && !portrait.enabled
}
