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

/** Theme-dependent glass tint (rgb + strength). */
data class GlassTint(val r: Float, val g: Float, val b: Float, val amount: Float) {
    companion object {
        val DARK = GlassTint(0.08f, 0.09f, 0.11f, 0.30f)
        val LIGHT = GlassTint(0.96f, 0.97f, 1f, 0.38f)
    }
}
