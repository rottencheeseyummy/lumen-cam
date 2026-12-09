package com.littlekenzy.lumencam.domain.model

/**
 * Compile-time feature toggles. Every major subsystem can be switched off here (or via
 * DI in tests) without touching the rest of the code base. Runtime capability checks are
 * applied *on top* of these flags.
 */
data class FeatureFlags(
    val livePhoto: Boolean = true,
    val portraitMode: Boolean = true,
    val nightMode: Boolean = true,
    val proMode: Boolean = true,
    val slowMotion: Boolean = true,
    val timeLapse: Boolean = true,
    val gyroEis: Boolean = true,
    val liquidGlassRefraction: Boolean = true,
    val camera2Backend: Boolean = true,
    val cameraXExtensions: Boolean = true,
    val rawCapture: Boolean = true,
    val histogram: Boolean = true,
    val focusPeaking: Boolean = true,
    val magicEraser: Boolean = true,
    val cleanShot: Boolean = true,
    val superResZoom: Boolean = true,
    /** Vulkan renderer is a stub; kept off until implemented. */
    val vulkanRenderer: Boolean = false,
)
