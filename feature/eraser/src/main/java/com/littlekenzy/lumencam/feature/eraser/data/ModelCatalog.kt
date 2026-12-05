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
    /** Expected SHA-256 hex digest (blank skips strict hash check for user-sideloaded dev builds). */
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
            id = "lama_dilated_fp16",
            kind = ModelKind.INPAINT_LAMA,
            displayName = "LaMa Inpainting (512×512 FP16)",
            fileName = "lama_dilated_fp16.tflite",
            downloadUrl = "https://huggingface.co/qualcomm/LaMa-Dilated/resolve/main/LaMa-Dilated_float.tflite",
            sha256 = "",
            approxSizeBytes = 28L * 1024 * 1024,
            inputResolution = "512×512 tiles",
            licence = "Apache-2.0",
            minTier = DeviceTier.LOW,
            description = "On-device generative fill for removing people, objects and expanding backgrounds.",
        ),
        ModelSpec(
            id = "efficient_sam_int8",
            kind = ModelKind.PROMPT_SEGMENT_SAM,
            displayName = "MobileSAM Prompt Segmenter (INT8)",
            fileName = "mobilesam_int8.tflite",
            downloadUrl = "https://huggingface.co/qualcomm/MobileSAM/resolve/main/MobileSAM_Quantized.tflite",
            sha256 = "",
            approxSizeBytes = 19L * 1024 * 1024,
            inputResolution = "1024×1024",
            licence = "Apache-2.0",
            minTier = DeviceTier.MID,
            description = "Tap-to-select any arbitrary object with sub-second boundary precision.",
        ),
    )

    fun byKind(kind: ModelKind): ModelSpec? = ALL.firstOrNull { it.kind == kind }
}
