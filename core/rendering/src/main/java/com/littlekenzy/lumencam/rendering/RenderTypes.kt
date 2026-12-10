package com.littlekenzy.lumencam.rendering

/** A rounded-rect glass control reported by Compose, in surface pixels (top-left origin). */
data class GlassRegion(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float,
    val cornerRadius: Float,
)

/** Viewfinder rectangle inside the full-screen render surface (px, top-left origin). */
data class PreviewRect(val left: Float, val top: Float, val width: Float, val height: Float) {
    val aspect: Float get() = if (height > 0f) width / height else 1f
}

/** Measured render statistics – shown in the performance HUD ("measured, not assumed"). */
data class RenderStats(
    val fps: Float = 0f,
    /** Average CPU-side time spent issuing GL work per frame, in ms. */
    val frameCpuMs: Float = 0f,
    val sceneWidth: Int = 0,
    val sceneHeight: Int = 0,
    val cameraWidth: Int = 0,
    val cameraHeight: Int = 0,
    val tierLabel: String = "",
    val droppedFrames: Int = 0,
)

/** Theme-dependent glass tint (rgb + strength), calibrated to bilalgursen/liquid-glass v3.2. */
data class GlassTint(val r: Float, val g: Float, val b: Float, val amount: Float) {
    companion object {
        // Dark glass neutral charcoal tint (#282828 from GlassCard DARK) with clear camera transparency.
        val DARK = GlassTint(0.157f, 0.157f, 0.157f, 0.28f)
        val LIGHT = GlassTint(0.98f, 0.985f, 1.0f, 0.36f)
    }
}
