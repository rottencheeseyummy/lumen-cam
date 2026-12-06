package com.littlekenzy.lumencam.feature.eraser.data

import com.littlekenzy.lumencam.domain.model.DeviceTier

enum class ModelKind {
    INPAINT_LAMA,
    PROMPT_SEGMENT_SAM,
    WIRE_DETECTOR,
    REFLECTION_SEPARATOR,
}

/**
 * Metadata for an on-demand downloadable ML model (commercial-safe licences documented in MODELS.md).
 */
data class ModelSpec(
    val id: String,
    val kind: ModelKind,
    val displayName: String,
    val fileName: String,
    val downloadUrl: String,
    /** Expected SHA-256 hex digest verified immediately after download. */
    val sha256: String,
    val approxSizeBytes: Long,
    val inputResolution: String,
    val licence: String,
    val minTier: DeviceTier,
    val description: String,
)

object ModelCatalog {

    val ALL: List<ModelSpec> = listOf(
        ModelSpec(
            id = "migan_places2_fp16",
            kind = ModelKind.INPAINT_LAMA,
            displayName = "MI-GAN Inpainting (512×512 FP16)",
            fileName = "migan_fp16.tflite",
            downloadUrl = "https://huggingface.co/litert-community/MI-GAN-512-Places2-LiteRT/resolve/main/migan_fp16.tflite",
            sha256 = "ef53f8dca69e5ce29629441128322c4d9a0a527b2a043703e0ab497f2463c25f",
            approxSizeBytes = 16_312_640L,
            inputResolution = "512×512 tiles",
            licence = "MIT",
            minTier = DeviceTier.LOW,
            description = "Fast GPU-accelerated on-device generative fill (MI-GAN Places2) for removing people, objects and expanding backgrounds.",
        ),
        ModelSpec(
            id = "mediapipe_magic_touch",
            kind = ModelKind.PROMPT_SEGMENT_SAM,
            displayName = "MagicTouch Tap Segmenter (512×512)",
            fileName = "magic_touch.tflite",
            downloadUrl = "https://storage.googleapis.com/mediapipe-models/interactive_segmenter/magic_touch/float32/1/magic_touch.tflite",
            sha256 = "e24338a717c1b7ad8d159666677ef400babb7f33b8ad60c4d96db4ecf694cd25",
            approxSizeBytes = 6_227_884L,
            inputResolution = "512×512",
            licence = "Apache-2.0",
            minTier = DeviceTier.MID,
            description = "Google MediaPipe interactive tap-to-select segmenter for crisp arbitrary object selection.",
        ),
    )

    fun byKind(kind: ModelKind): ModelSpec? = ALL.firstOrNull { it.kind == kind }
}
