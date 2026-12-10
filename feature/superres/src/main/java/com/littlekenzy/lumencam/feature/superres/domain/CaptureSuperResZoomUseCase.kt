package com.littlekenzy.lumencam.feature.superres.domain

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Build
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.CapturedPhoto
import com.littlekenzy.lumencam.domain.camera.LivePhotoRecorder
import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.GeoLocation
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.domain.model.QualityProfile
import com.littlekenzy.lumencam.domain.model.SavedMedia
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.LocationRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.ProcessOptions
import com.littlekenzy.lumencam.domain.usecase.CapturePhotoUseCase
import com.littlekenzy.lumencam.domain.usecase.MediaNames
import com.littlekenzy.lumencam.feature.eraser.ml.ThermalBatteryMonitor
import com.littlekenzy.lumencam.feature.superres.processing.NativeSuperResBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val TAG = "SuperResZoom"

data class SuperResCaptureResult(
    val saved: SavedMedia,
    val metrics: SuperResMetrics?,
)

/**
 * Full Super-Resolution Zoom (Multi-Frame Upscaling) capture pipeline:
 *  1. Captures a rapid handheld burst (`4..10` frames) with locked AE/AF after frame 0 so
 *     natural hand-shake supplies fractional sub-pixel shifts while exposure/focus stay uniform.
 *  2. Decodes each burst JPEG directly with `inSampleSize` near the native sensor crop grid
 *     (staying within RAM limits on LOW-tier devices) and deletes burst JPEGs as soon as read.
 *  3. Runs [NativeSuperResBridge.superResolve] (sub-pixel Lucas-Kanade registration, 3×3
 *     patch-mean ghost rejection, anisotropic splatting, Iterative Back-Projection, and luma
 *     halo-clamped micro-contrast) to synthesize a crisp `2×` or `3×` super-resolved photo.
 *  4. Preserves EXIF metadata, applies active look/LUT/mirror/aspect crop without downscaling,
 *     embeds optional Live Photo motion clip, and saves to MediaStore (`DCIM/Lumen Cam`).
 */
class CaptureSuperResZoomUseCase(
    private val context: Context,
    private val processor: ImageProcessor,
    private val media: MediaRepository,
    private val location: LocationRepository,
    private val thermalMonitor: ThermalBatteryMonitor,
) {

    suspend operator fun invoke(
        controller: CameraController,
        request: PhotoRequest,
        look: LookState,
        settings: AppSettings,
        quality: QualityProfile,
        tier: DeviceTier,
        digitalZoom: Float,
        displayZoom: Float,
        extraDigitalZoom: Float = 1f,
        hasFlash: Boolean,
        flash: FlashMode,
        wasAeAfLocked: Boolean,
        liveRecorder: LivePhotoRecorder?,
        onProgress: (SuperResProgress) -> Unit,
    ): SuperResCaptureResult = coroutineScope {
        val startMs = System.currentTimeMillis()
        val health = thermalMonitor.snapshot()
        val throttled = health.thermalThrottled || health.lowBattery
        val initialBudget = SuperResBudget.resolve(
            tier = tier,
            quality = settings.processingQuality,
            effectiveDigitalZoom = digitalZoom,
            fullW = 4000,
            fullH = 3000,
            throttled = throttled,
        )

        val armedRecorder = liveRecorder?.takeIf { it.isArmed.value }
        val usesFlashTorch = hasFlash && flash == FlashMode.ON
        val usesFlashAutoSuppress = hasFlash && flash == FlashMode.AUTO

        var liveJob = if (armedRecorder != null && !usesFlashTorch) {
            async {
                val clip = File(context.cacheDir, "live_sr_${System.nanoTime()}.mp4")
                val shutterUs = armedRecorder.capture(
                    clip,
                    request.renderedFrameRotation,
                    postRollMs = 2_500L,
                    preRollMs = 0L,
                )
                if (shutterUs != null && clip.length() > 0L) clip to shutterUs else {
                    clip.delete()
                    null
                }
            }
        } else null

        val burstPhotos = ArrayList<CapturedPhoto>(initialBudget.frameCount)
        var lockedDuringBurst = false
        var flashChanged = false

        try {
            onProgress(
                SuperResProgress(
                    active = true,
                    capturedFrames = 0,
                    targetFrames = initialBudget.frameCount,
                    phase = SuperResPhase.CAPTURING,
                    upscaleFactor = initialBudget.upscaleFactor,
                    digitalZoom = displayZoom,
                    statusText = "Hold steady · 0/${initialBudget.frameCount}",
                ),
            )

            // Hold continuous torch instead of strobing 6-10 separate flashes during burst.
            if (usesFlashTorch) {
                controller.setFlashMode(FlashMode.TORCH)
                flashChanged = true
                delay(150)
            } else if (usesFlashAutoSuppress) {
                controller.setFlashMode(FlashMode.OFF)
                flashChanged = true
            }

            // Capture burst rapidly so natural hand-shake creates sub-pixel shifts without scene drift.
            for (i in 0 until initialBudget.frameCount) {
                val frameReq = PhotoRequest(
                    deviceOrientationDegrees = request.deviceOrientationDegrees,
                    renderedFrameRotation = request.renderedFrameRotation,
                    captureRaw = false,
                    jpegQuality = request.jpegQuality.coerceAtLeast(90),
                    burst = i > 0,
                    onCaptureStarted = if (i == 0) request.onCaptureStarted else null,
                )
                val photo = runCatching { controller.capturePhoto(frameReq) }.getOrElse { err ->
                    if (i == 0) throw err
                    Log.w(TAG, "Burst frame $i failed, continuing with ${burstPhotos.size} frames", err)
                    break
                }
                burstPhotos += photo
                if (i == 0 && !wasAeAfLocked) {
                    controller.setAeAfLock(true)
                    lockedDuringBurst = true
                }
                onProgress(
                    SuperResProgress(
                        active = true,
                        capturedFrames = burstPhotos.size,
                        targetFrames = initialBudget.frameCount,
                        phase = SuperResPhase.CAPTURING,
                        upscaleFactor = initialBudget.upscaleFactor,
                        digitalZoom = displayZoom,
                        statusText = "Hold steady · ${burstPhotos.size}/${initialBudget.frameCount}",
                    ),
                )
                if (i < initialBudget.frameCount - 1 && initialBudget.pacingDelayMs > 0L) {
                    delay(initialBudget.pacingDelayMs)
                }
            }
        } finally {
            if (lockedDuringBurst) {
                runCatching { controller.setAeAfLock(false) }
            }
            if (flashChanged) {
                runCatching { controller.setFlashMode(flash) }
            }
        }

        // Start strict post-flash Live Photo capture if armed with flash ON
        if (armedRecorder != null && usesFlashTorch && liveJob == null) {
            liveJob = async {
                val clip = File(context.cacheDir, "live_sr_${System.nanoTime()}.mp4")
                val shutterUs = armedRecorder.capture(
                    clip,
                    request.renderedFrameRotation,
                    postRollMs = 2_500L,
                    preRollMs = 0L,
                )
                if (shutterUs != null && clip.length() > 0L) clip to shutterUs else {
                    clip.delete()
                    null
                }
            }
        }

        // Finish Live Photo 60 fps CFR recording BEFORE multi-frame decode & heavy native C++17
        // Super-Res fusion so CPU/GPU stay 100% uncontested during the Live Photo motion clip.
        val liveClip = liveJob?.await()

        val refPhoto = burstPhotos.first()
        val baseName = MediaNames.base(refPhoto.timestampMs)
        val geo = if (settings.geotag) location.currentLocation() else null

        val ez = extraDigitalZoom.coerceAtLeast(1f)
        val isHybridForceZoom = ez > 1.001f

        // Fallback cleanly to single-frame save if fewer than 2 frames succeeded.
        if (burstPhotos.size < 2) {
            val saved = finishAndSave(
                sourceJpeg = refPhoto.jpegFile,
                baseName = baseName,
                timestampMs = refPhoto.timestampMs,
                facing = refPhoto.facing,
                request = request,
                look = look,
                settings = settings,
                quality = quality,
                geo = geo,
                minLongEdge = quality.maxProcessLongEdge,
                digitalZoomCrop = ez,
                minOutputLongEdge = if (isHybridForceZoom) 2048 else 0,
                liveClip = liveClip,
                deleteSourceAfter = true,
            )
            return@coroutineScope SuperResCaptureResult(saved = saved, metrics = null)
        }

        // Compute working dimensions from actual Frame 0 upright (and hybrid-zoom ROI if > hardware max).
        val (fullUprightW, fullUprightH) = readUprightDimensions(refPhoto.jpegFile)
        val (roiW, roiH) = computeHybridRoiDimensions(fullUprightW, fullUprightH, settings.aspectRatio, ez)
        val budget = SuperResBudget.resolve(
            tier = tier,
            quality = settings.processingQuality,
            effectiveDigitalZoom = if (isHybridForceZoom) maxOf(digitalZoom, 4f) else digitalZoom,
            fullW = roiW,
            fullH = roiH,
            throttled = throttled,
        )
        val (workW, workH, upscale) = if (isHybridForceZoom) {
            // Preserve 1:1 native sensor pixels inside the tight 100x ROI before 3x MFSR reconstruction.
            val capWork = budget.maxWorkLongEdge.coerceAtMost(budget.maxOutputLongEdge / 3)
            val roiLong = maxOf(roiW, roiH).coerceAtLeast(32)
            val s = if (roiLong > capWork) capWork.toFloat() / roiLong.toFloat() else 1f
            val wEven = ((roiW * s).roundToInt() and 0x7FFFFFFE).coerceAtLeast(48)
            val hEven = ((roiH * s).roundToInt() and 0x7FFFFFFE).coerceAtLeast(48)
            val up = if (maxOf(wEven, hEven) * 3 <= budget.maxOutputLongEdge) 3 else 2
            Triple(wEven, hEven, up)
        } else {
            SuperResBudget.computeWorkingDimensions(
                fullW = fullUprightW,
                fullH = fullUprightH,
                effectiveDigitalZoom = digitalZoom,
                budget = budget,
            )
        }
        val outW = workW * upscale
        val outH = workH * upscale

        var fusedJpeg: File? = null
        try {
            onProgress(
                SuperResProgress(
                    active = true,
                    capturedFrames = burstPhotos.size,
                    targetFrames = burstPhotos.size,
                    phase = SuperResPhase.ALIGNING,
                    upscaleFactor = upscale,
                    digitalZoom = displayZoom,
                    statusText = "Aligning ${burstPhotos.size} frames…",
                ),
            )

            // Decode each burst JPEG upright into workW x workH IntArray, releasing files immediately
            val frameArrays = withContext(Dispatchers.Default) {
                val decoded = ArrayList<IntArray>(burstPhotos.size)
                for (idx in burstPhotos.indices) {
                    val f = burstPhotos[idx].jpegFile
                    val px = decodeUprightPixels(
                        file = f,
                        targetW = workW,
                        targetH = workH,
                        extraDigitalZoom = ez,
                        aspectRatio = if (isHybridForceZoom) settings.aspectRatio else null,
                    )
                    if (idx > 0) f.delete() // Keep frame 0 for EXIF copy
                    if (px != null) decoded += px
                }
                decoded
            }

            if (frameArrays.size < 2) {
                val saved = finishAndSave(
                    sourceJpeg = refPhoto.jpegFile,
                    baseName = baseName,
                    timestampMs = refPhoto.timestampMs,
                    facing = refPhoto.facing,
                    request = request,
                    look = look,
                    settings = settings,
                    quality = quality,
                    geo = geo,
                    minLongEdge = quality.maxProcessLongEdge,
                    digitalZoomCrop = ez,
                    minOutputLongEdge = if (isHybridForceZoom) 2048 else 0,
                    liveClip = liveClip,
                    deleteSourceAfter = true,
                )
                return@coroutineScope SuperResCaptureResult(saved = saved, metrics = null)
            }

            onProgress(
                SuperResProgress(
                    active = true,
                    capturedFrames = frameArrays.size,
                    targetFrames = frameArrays.size,
                    phase = SuperResPhase.FUSING,
                    upscaleFactor = upscale,
                    digitalZoom = displayZoom,
                    statusText = "Fusing ${frameArrays.size} frames · ${upscale}× SR",
                ),
            )

            val metricsArr = FloatArray(5)
            val outPixels = IntArray(outW * outH)
            val fusedFrames = withContext(Dispatchers.Default) {
                NativeSuperResBridge.superResolve(
                    frames = frameArrays.toTypedArray(),
                    w = workW,
                    h = workH,
                    upscale = upscale,
                    digitalZoom = digitalZoom,
                    outPixels = outPixels,
                    outMetrics = metricsArr,
                )
            }
            frameArrays.clear()

            val elapsedMs = System.currentTimeMillis() - startMs
            val metrics = SuperResMetrics(
                refIndex = metricsArr[0].toInt(),
                totalCaptured = burstPhotos.size,
                fusedFrames = fusedFrames.coerceAtLeast(1),
                avgSubPixelShiftPx = metricsArr[2],
                alignmentRmse = metricsArr[3],
                inputWidth = workW,
                inputHeight = workH,
                outputWidth = outW,
                outputHeight = outH,
                upscaleFactor = upscale,
                elapsedMs = elapsedMs,
            )

            onProgress(
                SuperResProgress(
                    active = true,
                    capturedFrames = metrics.fusedFrames,
                    targetFrames = metrics.totalCaptured,
                    phase = SuperResPhase.SAVING,
                    upscaleFactor = upscale,
                    digitalZoom = displayZoom,
                    statusText = "Saving ${outW}×${outH}…",
                ),
            )

            val srFile = File(context.cacheDir, "${baseName}_sr_raw.jpg")
            fusedJpeg = srFile
            withContext(Dispatchers.IO) {
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                try {
                    bmp.setPixels(outPixels, 0, outW, 0, 0, outW, outH)
                    srFile.outputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, request.jpegQuality.coerceIn(75, 100), out)
                    }
                } finally {
                    bmp.recycle()
                }
                copyExifWithSuperResTag(
                    source = refPhoto.jpegFile,
                    dest = srFile,
                    displayZoom = displayZoom,
                    metrics = metrics,
                    location = geo,
                )
            }
            refPhoto.jpegFile.delete()

            val saved = finishAndSave(
                sourceJpeg = srFile,
                baseName = baseName,
                timestampMs = refPhoto.timestampMs,
                facing = refPhoto.facing,
                request = request,
                look = look,
                settings = settings,
                quality = quality,
                geo = geo,
                minLongEdge = maxOf(quality.maxProcessLongEdge, maxOf(outW, outH)),
                digitalZoomCrop = 1f,
                minOutputLongEdge = if (isHybridForceZoom && maxOf(outW, outH) < 2048) 2048 else 0,
                liveClip = liveClip,
                deleteSourceAfter = true,
            )
            fusedJpeg = null
            SuperResCaptureResult(saved = saved, metrics = metrics)
        } finally {
            burstPhotos.forEach { runCatching { it.jpegFile.delete() } }
            fusedJpeg?.let { runCatching { it.delete() } }
            liveClip?.first?.let { if (it.exists()) runCatching { it.delete() } }
        }
    }

    private suspend fun finishAndSave(
        sourceJpeg: File,
        baseName: String,
        timestampMs: Long,
        facing: LensFacing,
        request: PhotoRequest,
        look: LookState,
        settings: AppSettings,
        quality: QualityProfile,
        geo: GeoLocation?,
        minLongEdge: Int,
        digitalZoomCrop: Float = 1f,
        minOutputLongEdge: Int = 0,
        liveClip: Pair<File, Long>?,
        deleteSourceAfter: Boolean,
    ): SavedMedia {
        val mirror = facing == LensFacing.FRONT && settings.mirrorFrontPhotos
        var effectiveLook = look
        if (effectiveLook.portrait.enabled) {
            val mirroredInPreview = facing == LensFacing.FRONT
            effectiveLook = effectiveLook.copy(
                portrait = effectiveLook.portrait.rotated(
                    request.renderedFrameRotation,
                    flipX = mirroredInPreview && !mirror,
                ),
            )
        }
        val hasCustom3DLut = ActiveLut3DRegistry.current
            ?.let { it.isValid && it.intensity > 0.001f } == true
        val needsCrop = processor.needsAspectCrop(sourceJpeg, settings.aspectRatio)
        val needsZoomOrUpscale = digitalZoomCrop > 1.001f || minOutputLongEdge > 0

        val finalJpeg: File
        if (!effectiveLook.isIdentity || hasCustom3DLut || mirror || needsCrop || needsZoomOrUpscale) {
            finalJpeg = File(context.cacheDir, "$baseName.jpg")
            processor.process(
                input = sourceJpeg,
                output = finalJpeg,
                look = effectiveLook,
                options = ProcessOptions(
                    jpegQuality = request.jpegQuality,
                    maxLongEdge = maxOf(quality.maxProcessLongEdge, minLongEdge),
                    aspectRatio = settings.aspectRatio,
                    digitalZoomCrop = digitalZoomCrop.coerceAtLeast(1f),
                    minOutputLongEdge = minOutputLongEdge,
                    mirror = mirror,
                    location = geo,
                ),
            )
            if (deleteSourceAfter) sourceJpeg.delete()
        } else {
            finalJpeg = sourceJpeg
            processor.stampExif(finalJpeg, geo)
        }

        val saved = if (liveClip != null) {
            val (clipFile, shutterUs) = liveClip
            val merged = File(context.cacheDir, "${baseName}${CapturePhotoUseCase.MOTION_SUFFIX}.jpg")
            try {
                MotionPhotoCodec.embed(finalJpeg, clipFile, merged, presentationTimestampUs = shutterUs)
                media.saveImage(merged, "${baseName}${CapturePhotoUseCase.MOTION_SUFFIX}.jpg", "image/jpeg", timestampMs)
            } catch (_: Throwable) {
                media.saveImage(finalJpeg, "$baseName.jpg", "image/jpeg", timestampMs)
            } finally {
                clipFile.delete()
                merged.delete()
            }
        } else {
            media.saveImage(finalJpeg, "$baseName.jpg", "image/jpeg", timestampMs)
        }
        finalJpeg.delete()
        return saved
    }

    private fun readUprightDimensions(file: File): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth.coerceAtLeast(640)
        val rawH = bounds.outHeight.coerceAtLeast(480)
        val rot = runCatching { ExifInterface(file.absolutePath).rotationDegrees }.getOrDefault(0)
        return if (rot == 90 || rot == 270) rawH to rawW else rawW to rawH
    }

    private fun computeHybridRoiDimensions(
        uprightW: Int,
        uprightH: Int,
        aspect: AspectRatioMode,
        extraDigitalZoom: Float,
    ): Pair<Int, Int> {
        val (aw, ah) = aspectCroppedSize(uprightW, uprightH, aspect)
        val ez = extraDigitalZoom.coerceAtLeast(1f)
        if (ez <= 1.001f) return uprightW to uprightH
        val rw = (aw / ez).roundToInt().coerceIn(minOf(48, aw), aw)
        val rh = (ah / ez).roundToInt().coerceIn(minOf(48, ah), ah)
        return rw to rh
    }

    private fun aspectCroppedSize(width: Int, height: Int, aspect: AspectRatioMode): Pair<Int, Int> {
        if (width <= 8 || height <= 8 || aspect == AspectRatioMode.FULL) return width to height
        val targetRatio = when (aspect) {
            AspectRatioMode.RATIO_1_1 -> 1f
            AspectRatioMode.RATIO_16_9 -> if (width >= height) 16f / 9f else 9f / 16f
            AspectRatioMode.RATIO_4_3 -> if (width >= height) 4f / 3f else 3f / 4f
            AspectRatioMode.FULL -> return width to height
        }
        val currentRatio = width.toFloat() / height.toFloat()
        if (abs(currentRatio - targetRatio) / targetRatio < 0.02f) return width to height
        return if (currentRatio > targetRatio) {
            (height * targetRatio).toInt().coerceIn(8, width) to height
        } else {
            width to (width / targetRatio).toInt().coerceIn(8, height)
        }
    }

    /**
     * Decodes a burst JPEG upright into an exact `[targetW] × [targetH]` ARGB_8888 IntArray
     * without holding multiple full-sensor bitmaps in memory. When [extraDigitalZoom] > 1, extracts
     * the exact center ROI via [BitmapRegionDecoder] at 1:1 sensor resolution before resizing.
     * Does NOT apply front-camera mirroring (handled uniformly in [finishAndSave]).
     */
    private fun decodeUprightPixels(
        file: File,
        targetW: Int,
        targetH: Int,
        extraDigitalZoom: Float = 1f,
        aspectRatio: AspectRatioMode? = null,
    ): IntArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        val ez = extraDigitalZoom.coerceAtLeast(1f)
        var actualRegionFraction = 1f

        val regionBmp: Bitmap? = if (ez >= 1.5f) {
            val targetFrac = (1.35f / ez).coerceIn(0.01f, 1f)
            val regW = (rawW * targetFrac).roundToInt().coerceIn(minOf(48, rawW), rawW)
            val frac = regW.toFloat() / rawW.toFloat()
            val regH = (rawH * frac).roundToInt().coerceIn(minOf(48, rawH), rawH)
            val left = ((rawW - regW) / 2).coerceAtLeast(0)
            val top = ((rawH - regH) / 2).coerceAtLeast(0)
            val rect = Rect(left, top, (left + regW).coerceAtMost(rawW), (top + regH).coerceAtMost(rawH))
            runCatching {
                @Suppress("DEPRECATION")
                val decoder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    BitmapRegionDecoder.newInstance(file.absolutePath)
                } else {
                    BitmapRegionDecoder.newInstance(file.absolutePath, false)
                }
                try {
                    val bmp = decoder.decodeRegion(
                        rect,
                        BitmapFactory.Options().apply {
                            inSampleSize = 1
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        },
                    )
                    if (bmp != null) actualRegionFraction = frac
                    bmp
                } finally {
                    decoder.recycle()
                }
            }.getOrNull()
        } else null

        val decoded = regionBmp ?: run {
            val targetLong = maxOf(targetW, targetH)
            var sample = 1
            if (ez > 1.001f) {
                while ((rawW.toLong() / sample) * (rawH.toLong() / sample) > 20_000_000L) sample *= 2
            } else {
                while (maxOf(rawW, rawH) / (sample * 2) >= targetLong) sample *= 2
            }
            BitmapFactory.decodeFile(
                file.absolutePath,
                BitmapFactory.Options().apply {
                    inSampleSize = sample
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                },
            ) ?: return null
        }

        val exif = runCatching { ExifInterface(file.absolutePath) }.getOrNull()
        val rot = exif?.rotationDegrees ?: 0
        val flipped = exif?.isFlipped ?: false

        var upright = if (rot != 0 || flipped) {
            val m = Matrix().apply {
                if (flipped) postScale(-1f, 1f)
                if (rot != 0) postRotate(rot.toFloat())
            }
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }

        if (aspectRatio != null && aspectRatio != AspectRatioMode.FULL) {
            val (cw, ch) = aspectCroppedSize(upright.width, upright.height, aspectRatio)
            if (cw < upright.width || ch < upright.height) {
                val l = ((upright.width - cw) / 2).coerceAtLeast(0)
                val t = ((upright.height - ch) / 2).coerceAtLeast(0)
                val cropped = Bitmap.createBitmap(upright, l, t, cw, ch)
                if (cropped !== upright) upright.recycle()
                upright = cropped
            }
        }

        val remainingEz = (ez * actualRegionFraction).coerceAtLeast(1f)
        if (remainingEz > 1.005f) {
            val cw = (upright.width / remainingEz).roundToInt().coerceIn(minOf(16, upright.width), upright.width)
            val ch = (upright.height / remainingEz).roundToInt().coerceIn(minOf(16, upright.height), upright.height)
            if (cw < upright.width || ch < upright.height) {
                val l = ((upright.width - cw) / 2).coerceAtLeast(0)
                val t = ((upright.height - ch) / 2).coerceAtLeast(0)
                val cropped = Bitmap.createBitmap(upright, l, t, cw, ch)
                if (cropped !== upright) upright.recycle()
                upright = cropped
            }
        }

        val finalBmp = if (upright.width != targetW || upright.height != targetH) {
            Bitmap.createScaledBitmap(upright, targetW, targetH, true).also {
                if (it !== upright) upright.recycle()
            }
        } else {
            upright
        }

        val pixels = IntArray(targetW * targetH)
        finalBmp.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        finalBmp.recycle()
        return pixels
    }

    private fun copyExifWithSuperResTag(
        source: File,
        dest: File,
        displayZoom: Float,
        metrics: SuperResMetrics,
        location: GeoLocation?,
    ) {
        runCatching {
            val src = ExifInterface(source.absolutePath)
            val dst = ExifInterface(dest.absolutePath)
            COPY_EXIF_TAGS.forEach { tag ->
                src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
            }
            dst.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL.toString())
            dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Lumen Cam")
            val comment = String.format(
                Locale.US,
                "LumenCam Super-Res Zoom %.1fx (%d frames, %dx MFSR, shift %.2fpx)",
                displayZoom,
                metrics.fusedFrames,
                metrics.upscaleFactor,
                metrics.avgSubPixelShiftPx,
            )
            dst.setAttribute(ExifInterface.TAG_USER_COMMENT, comment)
            if (dst.getAttribute(ExifInterface.TAG_MAKE) == null) dst.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
            if (dst.getAttribute(ExifInterface.TAG_MODEL) == null) dst.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
            if (dst.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL) == null) {
                val now = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date())
                dst.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, now)
                dst.setAttribute(ExifInterface.TAG_DATETIME, now)
            }
            if (location != null) {
                dst.setLatLong(location.latitude, location.longitude)
                location.altitude?.let { dst.setAltitude(it) }
            }
            dst.saveAttributes()
        }.onFailure { Log.w(TAG, "EXIF copy for Super-Res failed", it) }
    }

    private companion object {
        val COPY_EXIF_TAGS = listOf(
            ExifInterface.TAG_MAKE,
            ExifInterface.TAG_MODEL,
            ExifInterface.TAG_DATETIME,
            ExifInterface.TAG_DATETIME_ORIGINAL,
            ExifInterface.TAG_DATETIME_DIGITIZED,
            ExifInterface.TAG_EXPOSURE_TIME,
            ExifInterface.TAG_F_NUMBER,
            ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
            ExifInterface.TAG_FOCAL_LENGTH,
            ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
            ExifInterface.TAG_FLASH,
            ExifInterface.TAG_WHITE_BALANCE,
            ExifInterface.TAG_EXPOSURE_BIAS_VALUE,
            ExifInterface.TAG_LENS_MODEL,
            ExifInterface.TAG_SUBSEC_TIME_ORIGINAL,
            ExifInterface.TAG_OFFSET_TIME_ORIGINAL,
        )
    }
}
