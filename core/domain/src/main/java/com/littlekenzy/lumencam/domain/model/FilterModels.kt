package com.littlekenzy.lumencam.domain.model

/**
 * A LUT-based colour filter. [lutAsset] points to a 512×512 PNG in
 * `core/rendering/src/main/assets/luts/` that encodes a 64³ colour cube as an 8×8 grid
 * of 64×64 slices (the classic GPUImage "lookup" layout). `null` = identity.
 */
data class FilterPreset(
    val id: String,
    val displayName: String,
    val lutAsset: String?,
) {
    companion object {
        val ORIGINAL = FilterPreset("original", "Original", null)

        val BUILT_IN: List<FilterPreset> = listOf(
            ORIGINAL,
            FilterPreset("vivid", "Vivid", "luts/vivid.png"),
            FilterPreset("golden", "Golden", "luts/golden.png"),
            FilterPreset("cinema", "Cinema", "luts/cinema.png"),
            FilterPreset("chrome", "Chrome", "luts/chrome.png"),
            FilterPreset("fade", "Fade", "luts/fade.png"),
            FilterPreset("arctic", "Arctic", "luts/arctic.png"),
            FilterPreset("neon", "Neon", "luts/neon.png"),
            FilterPreset("noir", "Noir", "luts/noir.png"),
            FilterPreset("mono", "Mono", "luts/mono.png"),
        )

        fun byId(id: String?): FilterPreset = BUILT_IN.firstOrNull { it.id == id } ?: ORIGINAL
    }
}

/**
 * Global tone/colour adjustments evaluated in the grading shader.
 * All values are normalised: 0 = neutral.
 */
data class LookAdjustments(
    /** Exposure in EV stops, -2..2. */
    val exposure: Float = 0f,
    val contrast: Float = 0f,
    val saturation: Float = 0f,
    /** Warm/cool white balance shift, -1..1. */
    val warmth: Float = 0f,
    /** Green/magenta shift, -1..1. */
    val tint: Float = 0f,
    val vignette: Float = 0f,
    val grain: Float = 0f,
    val sharpen: Float = 0f,
) {
    val isNeutral: Boolean
        get() = exposure == 0f && contrast == 0f && saturation == 0f && warmth == 0f &&
            tint == 0f && vignette == 0f && grain == 0f && sharpen == 0f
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
