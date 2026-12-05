package com.littlekenzy.lumencam.feature.eraser.domain

import android.graphics.Bitmap
import com.littlekenzy.lumencam.domain.media.GeneratedRegionMeta
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.ProcessingQuality

/** All 8 tools exposed in the Magic Eraser Liquid Glass toolbar. */
enum class EraserTool(val label: String) {
    AUTO("Auto"),
    PEOPLE("People"),
    OBJECTS("Objects"),
    WIRES("Wires"),
    REFLECTION("Reflection"),
    LENS_FIX("Lens Fix"),
    EXPAND("Expand"),
    MOVE("Move"),
}

enum class DetectionCategory {
    MAIN_SUBJECT,
    BACKGROUND_PERSON,
    WIRE,
    SMALL_DISTRACTION,
    DUST_SPOT,
    REFLECTION,
    LENS_HAZE,
}

/** A detected candidate object, person, wire or distraction on the image. */
data class DetectedRegion(
    val id: String,
    val label: String,
    val accessibilityLabel: String,
    val category: DetectionCategory,
    val confidence: Float,
    /** Normalised bounding box in [0..1] image coordinates. */
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    /** Selected for removal (main subject is NEVER selected by default). */
    val selected: Boolean = false,
    /** Optional polyline points (x, y in 0..1) for wires/cables. */
    val wirePoints: List<Pair<Float, Float>> = emptyList(),
    /** Optional per-pixel soft mask in mask-space coordinates. */
    val mask: ByteArray? = null,
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
)

/** Aspect presets for Expand Background (Outpainting). */
enum class OutpaintPreset(val label: String, val targetAspect: Float?) {
    FREE("Free", null),
    SQUARE("1:1", 1f),
    PORTRAIT_4_5("4:5", 4f / 5f),
    STORY_9_16("9:16", 9f / 16f),
    WIDE_16_9("16:9", 16f / 9f),
}

/** Padding fractions (0..0.5 of image dimension) for outpainting. */
data class OutpaintPadding(
    val leftFrac: Float = 0f,
    val topFrac: Float = 0f,
    val rightFrac: Float = 0f,
    val bottomFrac: Float = 0f,
) {
    val isNonZero: Boolean get() = leftFrac > 0.005f || topFrac > 0.005f || rightFrac > 0.005f || bottomFrac > 0.005f
    fun maxScaleRatio(): Float = maxOf(1f + leftFrac + rightFrac, 1f + topFrac + bottomFrac)
}

/** Transform applied to a moved subject before blending it back into the filled canvas. */
data class SubjectTransform(
    val offsetX: Float = 0f, // normalised delta (-1..1)
    val offsetY: Float = 0f,
    val scale: Float = 1f,
    val rotationDeg: Float = 0f,
)

enum class EraserExportFormat(val label: String, val extension: String, val mimeType: String) {
    JPEG("JPEG", "jpg", "image/jpeg"),
    HEIC("HEIC", "heic", "image/heic"),
    PNG("PNG (Lossless)", "png", "image/png"),
}

/** Result of automated post-fill quality checks (Section 12). */
data class FillQualityReport(
    val passed: Boolean,
    val seamJumpScore: Float,
    val blurRatio: Float,
    val colorShift: Float,
    val warningMessage: String? = null,
)

/** Single undo/redo snapshot in the 30+ step persistent edit history. */
data class EditHistoryEntry(
    val stepId: Int,
    val tool: EraserTool,
    val description: String,
    val timestampMs: Long,
    val generatedRegion: GeneratedRegionMeta? = null,
    val bitmapPath: String,
)

/** Runtime capability budget derived from [DeviceTier], [ProcessingQuality], and thermal/battery state. */
data class EraserTierBudget(
    val tier: DeviceTier,
    val tileSize: Int,
    val allowPromptableSegmentation: Boolean,
    val allowOutpaintMl: Boolean,
    val maxOutpaintFactor: Float,
    val maxWorkingLongEdge: Int,
    val throttledReason: String? = null,
) {
    companion object {
        fun resolve(
            tier: DeviceTier,
            quality: ProcessingQuality,
            thermalThrottled: Boolean,
            lowBattery: Boolean,
        ): EraserTierBudget {
            var base = when (tier) {
                DeviceTier.LOW -> EraserTierBudget(
                    tier = tier,
                    tileSize = 512,
                    allowPromptableSegmentation = false,
                    allowOutpaintMl = false,
                    maxOutpaintFactor = 1.2f,
                    maxWorkingLongEdge = 2048,
                )
                DeviceTier.MID -> EraserTierBudget(
                    tier = tier,
                    tileSize = 512,
                    allowPromptableSegmentation = true,
                    allowOutpaintMl = true,
                    maxOutpaintFactor = 1.25f,
                    maxWorkingLongEdge = 3840,
                )
                DeviceTier.HIGH -> EraserTierBudget(
                    tier = tier,
                    tileSize = 1024,
                    allowPromptableSegmentation = true,
                    allowOutpaintMl = true,
                    maxOutpaintFactor = 1.5f,
                    maxWorkingLongEdge = 4096,
                )
            }
            base = when (quality) {
                ProcessingQuality.FAST -> base.copy(tileSize = 512, maxWorkingLongEdge = minOf(base.maxWorkingLongEdge, 2048))
                ProcessingQuality.BALANCED -> base.copy(maxWorkingLongEdge = minOf(base.maxWorkingLongEdge, 3200))
                ProcessingQuality.BEST, ProcessingQuality.AUTO -> base
            }
            val reason = when {
                thermalThrottled -> "Device is warm — lowered processing resolution to stay cool."
                lowBattery -> "Battery below 15% — lowered processing resolution to save power."
                else -> null
            }
            return if (reason != null) {
                base.copy(
                    tileSize = 512,
                    maxWorkingLongEdge = minOf(base.maxWorkingLongEdge, 1920),
                    throttledReason = reason,
                )
            } else {
                base
            }
        }
    }
}

/**
 * Optional cloud enhancement boundary (Section 9).
 * Off by default; never invoked unless the user enables Cloud Enhancement in Settings AND
 * accepts explicit consent. No API keys are hard-coded in the app.
 */
interface CloudInpaintService {
    val isConfigured: Boolean
    suspend fun inpaintHighRes(
        image: Bitmap,
        mask: ByteArray,
        maskW: Int,
        maskH: Int,
        variationSeed: Int,
    ): Result<Bitmap>
}
