package com.littlekenzy.lumencam.feature.cleanshot.domain

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.feature.cleanshot.data.CleanShotSessionCache
import com.littlekenzy.lumencam.feature.cleanshot.data.FrameBufferStore
import com.littlekenzy.lumencam.feature.cleanshot.processing.NativeCleanShotBridge
import com.littlekenzy.lumencam.feature.cleanshot.processing.TripodDetector
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTierBudget
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import com.littlekenzy.lumencam.rendering.processing.OffscreenImageProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * End-to-end Clean Shot burst capture & processing orchestrator (Section 7).
 *
 *  1. Locks AE/AWB/AF on the first frame so brightness & colour remain consistent across the burst.
 *  2. Monitors gyroscope via [TripodDetector] to distinguish tripod vs handheld & flag excessive shake.
 *  3. Captures frames into [FrameBufferStore] (memory-limited with disk spill), updating a live 16×16
 *     cleanliness heatmap after each shot.
 *  4. Supports Smart Duration (stops early once ~95% background is clean) and user Stop Early.
 *  5. Runs [AlignFramesUseCase] -> [DetectMotionUseCase] -> [FuseBackgroundUseCase].
 *  6. Applies active [LookState] via [OffscreenImageProcessor] if non-identity.
 *  7. Stores output in [CleanShotSessionCache] and always deletes all temporary burst files.
 */
class CaptureBurstUseCase(
    private val frameStore: FrameBufferStore,
    private val tripodDetector: TripodDetector,
    private val alignFrames: AlignFramesUseCase,
    private val detectMotion: DetectMotionUseCase,
    private val fuseBackground: FuseBackgroundUseCase,
    private val sessionCache: CleanShotSessionCache,
    private val thermalMonitor: ThermalBatteryMonitor,
    private val offscreenGpu: OffscreenImageProcessor,
) {
    sealed interface Outcome {
        data class Success(val result: CleanShotResult) : Outcome
        data class Failed(val message: String) : Outcome
    }

    private val stopEarlyFlag = AtomicBoolean(false)

    fun requestStopEarly() {
        stopEarlyFlag.set(true)
    }

    suspend operator fun invoke(
        controller: CameraController,
        tier: DeviceTier,
        settings: AppSettings,
        look: LookState,
        displayRotation: Int,
        mirrorFront: Boolean,
        onProgress: (CleanShotCaptureProgress) -> Unit,
    ): Outcome = withContext(Dispatchers.Default) {
        stopEarlyFlag.set(false)
        frameStore.clear()
        tripodDetector.start()

        val health = thermalMonitor.snapshot()
        val throttled = health.thermalThrottled || health.lowBattery
        val effectiveTier = if (throttled && tier == DeviceTier.HIGH) DeviceTier.MID else tier
        val budget = CleanShotBudget.resolve(effectiveTier, settings.cleanShotDuration, onTripod = false)
        val proxyFrames = ArrayList<IntArray>()
        val proxyW = 128
        var proxyH = 96
        val startMs = System.currentTimeMillis()
        var targetW = 0
        var targetH = 0

        try {
            onProgress(
                CleanShotCaptureProgress(
                    active = true,
                    capturedFrames = 0,
                    targetFrames = budget.targetFrames,
                    elapsedMs = 0L,
                    maxDurationMs = budget.maxDurationSec * 1000L,
                    statusText = if (throttled) {
                        "Device warm/low battery — using lower resolution. Hold steady."
                    } else {
                        "Hold steady. Moving people will be removed."
                    },
                )
            )

            // Capture loop
            var frameIdx = 0
            while (true) {
                val onTripod = tripodDetector.isOnTripod
                val activeBudget = CleanShotBudget.resolve(effectiveTier, settings.cleanShotDuration, onTripod)
                val elapsed = System.currentTimeMillis() - startMs
                if (frameIdx >= activeBudget.targetFrames) break
                if (frameIdx >= 3 && elapsed >= activeBudget.maxDurationSec * 1000L) break
                if (frameIdx >= 2 && stopEarlyFlag.get()) break

                val captured = controller.capturePhoto(
                    PhotoRequest(
                        deviceOrientationDegrees = displayRotation,
                        renderedFrameRotation = displayRotation,
                        captureRaw = false,
                        jpegQuality = 92,
                        burst = true,
                    )
                )

                // Lock AE/AWB/AF right after frame 1 so subsequent frames match exposure & color
                if (frameIdx == 0) {
                    controller.setAeAfLock(true)
                }

                val bmp = decodeScaledUpright(
                    file = captured.jpegFile,
                    maxEdge = activeBudget.maxLongEdgePx,
                    mirror = mirrorFront,
                    forcedW = targetW,
                    forcedH = targetH,
                )
                captured.jpegFile.delete()
                if (bmp == null) continue

                if (targetW == 0) {
                    targetW = bmp.width
                    targetH = bmp.height
                    proxyH = (proxyW * targetH / targetW.coerceAtLeast(1)).coerceIn(32, 160)
                }

                val proxyBmp = Bitmap.createScaledBitmap(bmp, proxyW, proxyH, true)
                val proxyPx = IntArray(proxyW * proxyH)
                proxyBmp.getPixels(proxyPx, 0, proxyW, 0, 0, proxyW, proxyH)
                if (proxyBmp !== bmp) proxyBmp.recycle()
                proxyFrames += proxyPx

                val sharpness = NativeCleanShotBridge.frameQuality(proxyPx, proxyW, proxyH)
                frameStore.addFrame(frameIdx, bmp, sharpness)
                bmp.recycle()
                frameIdx++

                val (heatmap, cleanFrac) = DetectMotionUseCase.computeLiveHeatmap(proxyFrames, proxyW, proxyH)
                val shaking = tripodDetector.isMovingTooMuch
                val statusMsg = when {
                    shaking -> "Keep the phone still"
                    onTripod -> "Tripod detected · ${frameIdx}/${activeBudget.targetFrames} frames"
                    else -> "Capturing ${frameIdx}/${activeBudget.targetFrames} · ${(cleanFrac * 100).toInt()}% clean"
                }
                onProgress(
                    CleanShotCaptureProgress(
                        active = true,
                        capturedFrames = frameIdx,
                        targetFrames = activeBudget.targetFrames,
                        elapsedMs = System.currentTimeMillis() - startMs,
                        maxDurationMs = activeBudget.maxDurationSec * 1000L,
                        cleanBackgroundFraction = cleanFrac,
                        heatmapGrid = heatmap,
                        onTripod = onTripod,
                        excessiveMotionWarning = shaking,
                        statusText = statusMsg,
                    )
                )

                // Smart Duration stops early once >=95% of background cells are cleanly observed
                if (activeBudget.smartDuration && frameIdx >= 4 && cleanFrac >= 0.95f) break

                // Pace captures smoothly so moving people actually walk across the frame
                val gapMs = if (onTripod) 750L else 420L
                delay(gapMs)
            }

            if (frameStore.size() < 2) {
                return@withContext Outcome.Failed("Too much movement. Try again and hold the phone steady.")
            }

            // Processing phase
            onProgress(
                CleanShotCaptureProgress(
                    active = true,
                    capturedFrames = frameStore.size(),
                    targetFrames = frameStore.size(),
                    elapsedMs = System.currentTimeMillis() - startMs,
                    maxDurationMs = budget.maxDurationSec * 1000L,
                    cleanBackgroundFraction = 1f,
                    statusText = "Aligning ${frameStore.size()} frames…",
                )
            )

            val entries = frameStore.snapshotEntries()
            val rawFrames = entries.map { frameStore.loadPixels(it) }
            val alignment = alignFrames(rawFrames, targetW, targetH)
            if (alignment.alignedFrames.size < 2 && rawFrames.size >= 3) {
                return@withContext Outcome.Failed("Too much movement. Try again and hold the phone steady.")
            }

            onProgress(
                CleanShotCaptureProgress(
                    active = true,
                    capturedFrames = frameStore.size(),
                    targetFrames = frameStore.size(),
                    elapsedMs = System.currentTimeMillis() - startMs,
                    maxDurationMs = budget.maxDurationSec * 1000L,
                    cleanBackgroundFraction = 1f,
                    statusText = "Removing moving people…",
                )
            )
            val motion = detectMotion(alignment, usePersonSegmentation = true)

            onProgress(
                CleanShotCaptureProgress(
                    active = true,
                    capturedFrames = frameStore.size(),
                    targetFrames = frameStore.size(),
                    elapsedMs = System.currentTimeMillis() - startMs,
                    maxDurationMs = budget.maxDurationSec * 1000L,
                    cleanBackgroundFraction = motion.cleanBackgroundFraction,
                    heatmapGrid = motion.motionHeatmap,
                    statusText = "Fusing clean background…",
                )
            )
            val eraserBudget = EraserTierBudget.resolve(
                tier = effectiveTier,
                quality = settings.processingQuality,
                thermalThrottled = health.thermalThrottled,
                lowBattery = health.lowBattery,
            )
            var result = fuseBackground(
                alignment = alignment,
                motion = motion,
                eraserBudget = eraserBudget,
                allowCloud = settings.cloudEnhancementEnabled && settings.cloudConsentAccepted,
            )

            // Apply active camera look/filter seamlessly so Clean Shot matches LumenCam's look
            if (!look.isIdentity) {
                val graded = offscreenGpu.render(result.cleanBitmap, look, effectiveTier != DeviceTier.LOW)
                if (graded !== result.cleanBitmap) {
                    result.cleanBitmap.recycle()
                    result = result.copy(cleanBitmap = graded)
                }
            }

            sessionCache.latestResult = result
            Outcome.Success(result)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Outcome.Failed(t.message ?: "Clean Shot failed. Try again.")
        } finally {
            controller.setAeAfLock(false)
            tripodDetector.stop()
            frameStore.clear()
            onProgress(CleanShotCaptureProgress(active = false))
        }
    }

    private fun decodeScaledUpright(
        file: File,
        maxEdge: Int,
        mirror: Boolean,
        forcedW: Int,
        forcedH: Int,
    ): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxEdge) sample *= 2
        val raw = BitmapFactory.decodeFile(
            file.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
        ) ?: return null

        val rot = runCatching { ExifInterface(file.absolutePath).rotationDegrees }.getOrDefault(0)
        val longEdge = maxOf(raw.width, raw.height).toFloat()
        val scale = if (longEdge > maxEdge) maxEdge / longEdge else 1f
        val m = Matrix().apply {
            if (rot != 0) postRotate(rot.toFloat())
            if (mirror) postScale(-1f, 1f)
            if (scale < 1f) postScale(scale, scale)
        }
        val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        if (upright !== raw) raw.recycle()
        if (forcedW > 0 && forcedH > 0 && (upright.width != forcedW || upright.height != forcedH)) {
            val exact = Bitmap.createScaledBitmap(upright, forcedW, forcedH, true)
            if (exact !== upright) upright.recycle()
            return exact
        }
        return upright
    }
}
