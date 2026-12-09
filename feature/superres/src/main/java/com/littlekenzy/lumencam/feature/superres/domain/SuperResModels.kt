package com.littlekenzy.lumencam.feature.superres.domain

import com.littlekenzy.lumencam.domain.model.CameraLens
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.ProcessingQuality
import com.littlekenzy.lumencam.domain.model.SuperResZoomMode
import kotlin.math.max
import kotlin.math.roundToInt

enum class SuperResPhase { IDLE, CAPTURING, ALIGNING, FUSING, SAVING }

/** Live capture/fusion status rendered in the viewfinder banner during Super-Res Zoom. */
data class SuperResProgress(
    val active: Boolean = false,
    val capturedFrames: Int = 0,
    val targetFrames: Int = 0,
    val phase: SuperResPhase = SuperResPhase.IDLE,
    val upscaleFactor: Int = 2,
    val digitalZoom: Float = 1f,
    val statusText: String = "",
)

/** Diagnostics returned after a Super-Resolution Zoom fusion completes. */
data class SuperResMetrics(
    val refIndex: Int,
    val totalCaptured: Int,
    val fusedFrames: Int,
    val avgSubPixelShiftPx: Float,
    val alignmentRmse: Float,
    val inputWidth: Int,
    val inputHeight: Int,
    val outputWidth: Int,
    val outputHeight: Int,
    val upscaleFactor: Int,
    val elapsedMs: Long,
)

/**
 * Tier- and memory-aware runtime budget for handheld Multi-Frame Super-Resolution.
 * Kept free of Android framework dependencies so policy and budget logic are JVM-testable.
 */
data class SuperResBudget(
    val frameCount: Int,
    val maxWorkLongEdge: Int,
    val upscaleFactor: Int,
    val maxOutputLongEdge: Int,
    val pacingDelayMs: Long,
) {
    companion object {
        const val AUTO_MIN_DIGITAL_ZOOM = 1.5f

        /**
         * Computes digital magnification above the highest physical optical lens active at
         * [currentZoom]. Single-lens devices have `baseOptical = 1f`, so 3× zoom yields 3.0×
         * digital zoom. Logical multi-camera phones with a 3× optical telephoto lens yield
         * 1.0× at 3× zoom and 2.0× digital zoom at 6× zoom.
         */
        fun computeEffectiveDigitalZoom(
            currentZoom: Float,
            activeLens: CameraLens?,
            lensesForFacing: List<CameraLens>,
        ): Float {
            if (activeLens == null) return currentZoom.coerceAtLeast(1f)
            val sameCameraLenses = lensesForFacing.filter { it.cameraId == activeLens.cameraId }
            val baseOptical = sameCameraLenses
                .filter { it.zoomRatio <= currentZoom + 0.02f }
                .maxOfOrNull { it.zoomRatio }
                ?.takeIf { it > 0.05f }
                ?: activeLens.zoomRatio.takeIf { it > 0.05f }
                ?: 1f
            return (currentZoom / baseOptical).coerceAtLeast(1f)
        }

        /** Decides whether Super-Resolution Zoom should trigger for this capture. */
        fun shouldActivate(
            mode: SuperResZoomMode,
            captureMode: CaptureMode,
            effectiveDigitalZoom: Float,
            flagEnabled: Boolean,
        ): Boolean {
            if (!flagEnabled) return false
            if (captureMode != CaptureMode.PHOTO && captureMode != CaptureMode.PRO) return false
            return when (mode) {
                SuperResZoomMode.OFF -> false
                SuperResZoomMode.ALWAYS -> true
                SuperResZoomMode.AUTO -> effectiveDigitalZoom >= AUTO_MIN_DIGITAL_ZOOM
            }
        }

        /**
         * Resolves a memory- and thermal-safe MFSR budget for the device tier.
         * Ensures LOW-tier devices stay well within RAM bounds while still fusing enough
         * handheld frames for crisp multi-frame upscaling.
         */
        fun resolve(
            tier: DeviceTier,
            quality: ProcessingQuality,
            effectiveDigitalZoom: Float,
            fullW: Int,
            fullH: Int,
            throttled: Boolean,
        ): SuperResBudget {
            var baseFrames = when (tier) {
                DeviceTier.LOW -> if (throttled) 4 else 6
                DeviceTier.MID -> if (throttled) 6 else 8
                DeviceTier.HIGH -> if (throttled) 7 else 10
            }
            var maxWork = when (tier) {
                DeviceTier.LOW -> if (throttled) 1024 else 1280
                DeviceTier.MID -> if (throttled) 1440 else 1600
                DeviceTier.HIGH -> if (throttled) 1600 else 2000
            }
            var maxOut = when (tier) {
                DeviceTier.LOW -> if (throttled) 2048 else 2560
                DeviceTier.MID -> if (throttled) 2880 else 3200
                DeviceTier.HIGH -> if (throttled) 3200 else 4096
            }

            when (quality) {
                ProcessingQuality.FAST -> {
                    baseFrames = (baseFrames - 2).coerceAtLeast(4)
                    maxWork = (maxWork * 0.85f).roundToInt().coerceAtLeast(640)
                    maxOut = (maxOut * 0.85f).roundToInt().coerceAtLeast(1600)
                }
                ProcessingQuality.BEST -> {
                    if (!throttled) {
                        baseFrames = (baseFrames + 2).coerceAtMost(12)
                        maxWork = (maxWork * 1.15f).roundToInt().coerceAtMost(2048)
                        maxOut = (maxOut * 1.15f).roundToInt().coerceAtMost(4096)
                    }
                }
                ProcessingQuality.AUTO, ProcessingQuality.BALANCED -> Unit
            }

            val z = effectiveDigitalZoom.coerceAtLeast(1f)
            val fullLong = max(fullW, fullH).coerceAtLeast(640)
            val targetWorkLong = ((fullLong / z) * 1.15f).roundToInt().coerceIn(480, maxWork)
            val upscale = if (z >= 3.5f && targetWorkLong * 3 <= maxOut) 3 else 2

            return SuperResBudget(
                frameCount = baseFrames,
                maxWorkLongEdge = maxWork,
                upscaleFactor = upscale,
                maxOutputLongEdge = maxOut,
                pacingDelayMs = 18L,
            )
        }

        /**
         * Computes even `(workW, workH, upscaleFactor)` dimensions for decoding burst JPEGs
         * close to the native sensor crop grid so HAL digital-zoom smear is discarded while
         * preserving sub-pixel shifts and respecting tier output caps.
         */
        fun computeWorkingDimensions(
            fullW: Int,
            fullH: Int,
            effectiveDigitalZoom: Float,
            budget: SuperResBudget,
        ): Triple<Int, Int, Int> {
            val safeW = fullW.coerceAtLeast(16)
            val safeH = fullH.coerceAtLeast(16)
            val z = effectiveDigitalZoom.coerceAtLeast(1f)
            val fullLong = max(safeW, safeH)
            val nativeLong = ((fullLong / z) * 1.15f).roundToInt()

            var upscale = budget.upscaleFactor.coerceIn(2, 3)
            var maxWorkForOut = budget.maxOutputLongEdge / upscale
            if (upscale == 3 && nativeLong > maxWorkForOut && nativeLong <= budget.maxOutputLongEdge / 2) {
                upscale = 2
                maxWorkForOut = budget.maxOutputLongEdge / upscale
            }

            val capLong = minOf(budget.maxWorkLongEdge, maxWorkForOut, fullLong)
            val targetLong = nativeLong.coerceIn(minOf(480, capLong), capLong)
            val scale = targetLong.toFloat() / fullLong.toFloat()

            val workW = ((safeW * scale).roundToInt() and 0x7FFFFFFE).coerceAtLeast(16)
            val workH = ((safeH * scale).roundToInt() and 0x7FFFFFFE).coerceAtLeast(16)
            return Triple(workW, workH, upscale)
        }
    }
}
