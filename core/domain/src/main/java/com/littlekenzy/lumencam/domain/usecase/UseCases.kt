package com.littlekenzy.lumencam.domain.usecase

import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.LivePhotoRecorder
import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.DeviceProfile
import com.littlekenzy.lumencam.domain.model.FeatureFlags
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.domain.model.QualityProfile
import com.littlekenzy.lumencam.domain.model.SavedMedia
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.LocationRepository
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.ProcessOptions
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Picks the effective quality budget: manual override wins, otherwise the detected tier. */
class ResolveQualityProfileUseCase {
    operator fun invoke(profile: DeviceProfile, settings: AppSettings, flags: FeatureFlags): QualityProfile {
        val base = QualityProfile.forTier(settings.tierOverride ?: profile.detectedTier)
        return base.copy(
            glassRefraction = base.glassRefraction && flags.liquidGlassRefraction,
            livePhoto = base.livePhoto && flags.livePhoto,
            histogram = base.histogram && flags.histogram,
            focusPeaking = base.focusPeaking && flags.focusPeaking,
            portraitBlur = base.portraitBlur && flags.portraitMode,
        )
    }
}

/**
 * Filters the mode list against feature flags and the capabilities of the active camera.
 * Modes the hardware cannot support are hidden, never shown disabled-and-crashing.
 */
class GetAvailableModesUseCase {
    operator fun invoke(flags: FeatureFlags, caps: CameraCapabilities?): List<CaptureMode> =
        CaptureMode.entries.filter { mode ->
            when (mode) {
                CaptureMode.PHOTO, CaptureMode.VIDEO -> true
                CaptureMode.NIGHT -> flags.nightMode
                CaptureMode.CLEAN_SHOT -> flags.cleanShot
                CaptureMode.PORTRAIT -> flags.portraitMode
                CaptureMode.PRO -> flags.proMode && caps != null &&
                    (caps.supportsManualExposure || caps.supportsManualFocus || caps.supportsExposureCompensation)
                CaptureMode.SLOW_MOTION -> flags.slowMotion && caps != null && caps.maxAeFps >= 60
                CaptureMode.TIME_LAPSE -> flags.timeLapse
            }
        }
}

/**
 * Full still-capture pipeline:
 *  1. trigger the shutter on the active backend,
 *  2. (in parallel) finish the Live Photo motion clip,
 *  3. GPU-process the JPEG when a look / night boost / mirroring is required,
 *  4. stamp EXIF (geotag optional), save JPEG (+DNG, +MP4) to the "Lumen Cam" album.
 */
class CapturePhotoUseCase(
    private val processor: ImageProcessor,
    private val media: MediaRepository,
    private val location: LocationRepository,
    private val cacheDir: () -> File,
) {
    suspend operator fun invoke(
        controller: CameraController,
        request: PhotoRequest,
        look: LookState,
        settings: AppSettings,
        quality: QualityProfile,
        mode: CaptureMode,
        nightExtensionActive: Boolean,
        liveRecorder: LivePhotoRecorder?,
        flash: FlashMode = settings.flashMode,
        extraDigitalZoom: Float = 1f,
    ): SavedMedia = coroutineScope {
        val armedRecorder = liveRecorder?.takeIf { it.isArmed.value }
        val usesFlashPulse = armedRecorder != null && (flash == FlashMode.ON || flash == FlashMode.AUTO)

        // Without a flash pulse, start strict post-shutter Live Photo capture (preRollMs = 0,
        // ~2.5 s forward) right on shutter press so zero pre-shutter motion leaks into the clip.
        // With flash ON/AUTO, capture the flash-lit still FIRST so the LED fires immediately on
        // press, then record ~2.5 s cleanly after the flash finishes (zero dark pre-flash frames).
        var liveJob = if (armedRecorder != null && !usesFlashPulse) {
            async {
                val clip = File(cacheDir(), "live_${System.nanoTime()}.mp4")
                val shutterUs = armedRecorder.capture(clip, request.renderedFrameRotation, postRollMs = 2_500L, preRollMs = 0L)
                if (shutterUs != null && clip.length() > 0L) clip to shutterUs else {
                    clip.delete()
                    null
                }
            }
        } else {
            null
        }

        val photo = controller.capturePhoto(request)
        val baseName = MediaNames.base(photo.timestampMs)

        if (armedRecorder != null && usesFlashPulse) {
            // Flash just finished & the flash-lit JPEG is secured: record ~2.5 s strictly after
            // flash completion so no pre-shutter or dark pre-flash motion enters the Live Photo.
            liveJob = async {
                val clip = File(cacheDir(), "live_${System.nanoTime()}.mp4")
                val shutterUs = armedRecorder.capture(clip, request.renderedFrameRotation, postRollMs = 2_500L, preRollMs = 0L)
                if (shutterUs != null && clip.length() > 0L) clip to shutterUs else {
                    clip.delete()
                    null
                }
            }
        }

        // Finish Live Photo 60 fps CFR motion recording BEFORE launching heavy full-res GPU JPEG
        // processing so the GPU & RAM bus stay 100% dedicated to silky Live Photo encoding with
        // zero competing EGL context / 12 MP bitmap decode stalls!
        val liveClip = liveJob?.await()

        val geo = if (settings.geotag) location.currentLocation() else null
        val nightBoost = mode == CaptureMode.NIGHT && !nightExtensionActive
        val mirror = photo.facing == LensFacing.FRONT && settings.mirrorFrontPhotos
        var effectiveLook = if (nightBoost && look.curve.isIdentity) look.copy(curve = ToneCurve.NIGHT_LIFT) else look
        if (effectiveLook.portrait.enabled) {
            // The portrait focus point was picked on the display-upright viewfinder; the
            // saved JPEG is upright relative to the *world*, so rotate the point with it.
            val mirroredInPreview = photo.facing == LensFacing.FRONT
            effectiveLook = effectiveLook.copy(
                portrait = effectiveLook.portrait.rotated(request.renderedFrameRotation, flipX = mirroredInPreview && !mirror),
            )
        }

        val hasCustom3DLut = com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry.current
            ?.let { it.isValid && it.intensity > 0.001f } == true
        val needsCrop = processor.needsAspectCrop(photo.jpegFile, settings.aspectRatio)
        val needsDigitalZoom = extraDigitalZoom > 1.001f
        val finalJpeg: File
        if (!effectiveLook.isIdentity || hasCustom3DLut || mirror || needsCrop || needsDigitalZoom) {
            finalJpeg = File(cacheDir(), "$baseName.jpg")
            processor.process(
                input = photo.jpegFile,
                output = finalJpeg,
                look = effectiveLook,
                options = ProcessOptions(
                    jpegQuality = request.jpegQuality,
                    maxLongEdge = quality.maxProcessLongEdge,
                    aspectRatio = settings.aspectRatio,
                    digitalZoomCrop = extraDigitalZoom.coerceAtLeast(1f),
                    minOutputLongEdge = if (needsDigitalZoom) 2048 else 0,
                    mirror = mirror,
                    location = geo,
                ),
            )
            photo.jpegFile.delete()
        } else {
            finalJpeg = photo.jpegFile
            processor.stampExif(finalJpeg, geo)
        }

        // Embed Live Photo MP4 inside the JPEG as a single Android Motion Photo 1.0 file
        // (no separate .mp4 file polluting the gallery).
        val saved = if (liveClip != null) {
            val (clipFile, shutterUs) = liveClip
            val merged = File(cacheDir(), "${baseName}$MOTION_SUFFIX.jpg")
            try {
                MotionPhotoCodec.embed(finalJpeg, clipFile, merged, presentationTimestampUs = shutterUs)
                media.saveImage(merged, "${baseName}$MOTION_SUFFIX.jpg", "image/jpeg", photo.timestampMs)
            } catch (_: Throwable) {
                // Fall back to saving the plain JPEG if embedding fails for any reason.
                media.saveImage(finalJpeg, "$baseName.jpg", "image/jpeg", photo.timestampMs)
            } finally {
                clipFile.delete()
                merged.delete()
            }
        } else {
            media.saveImage(finalJpeg, "$baseName.jpg", "image/jpeg", photo.timestampMs)
        }
        finalJpeg.delete()

        val rawUri = photo.rawFile?.let { raw ->
            runCatching { media.saveImage(raw, "$baseName.dng", "image/x-adobe-dng", photo.timestampMs).uri }
                .also { raw.delete() }
                .getOrNull()
        }

        saved.copy(rawUri = rawUri)
    }

    companion object {
        const val MOTION_SUFFIX = "_MP"
        const val LIVE_SUFFIX = "_LIVE"
    }
}

class SaveVideoUseCase(private val media: MediaRepository) {
    suspend operator fun invoke(file: File, timestampMs: Long): SavedMedia {
        val saved = media.saveVideo(file, "${MediaNames.base(timestampMs, prefix = "LUMEN_VID_")}.mp4", timestampMs)
        file.delete()
        return saved
    }
}

class ObserveGalleryUseCase(private val media: MediaRepository) {
    operator fun invoke(): Flow<List<MediaItem>> = media.observeMedia()
}

class DeleteMediaUseCase(private val media: MediaRepository) {
    suspend operator fun invoke(items: List<MediaItem>) =
        media.delete(items.flatMap { listOfNotNull(it.uri, it.rawCompanionUri, it.liveVideoUri) })
}

/** Renders an edited image at full resolution on the GPU and saves it as a new photo. */
class ExportEditedImageUseCase(
    private val processor: ImageProcessor,
    private val media: MediaRepository,
    private val cacheDir: () -> File,
) {
    suspend operator fun invoke(source: MediaItem, look: LookState, options: ProcessOptions): SavedMedia {
        require(source.type == MediaType.PHOTO) { "Only photos can be edited" }
        val input = media.copyToCache(source.uri)
        val now = System.currentTimeMillis()
        val name = "${MediaNames.base(now, prefix = "LUMEN_EDIT_")}.jpg"
        val out = File(cacheDir(), name)
        try {
            processor.process(input, out, look, options)
            return media.saveImage(out, name, "image/jpeg", now)
        } finally {
            input.delete()
            out.delete()
        }
    }
}

object MediaNames {
    // ThreadLocal.withInitial is API 26+, so subclass for API 24 compatibility.
    private val format = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
    }
    fun base(timestampMs: Long, prefix: String = "LUMEN_"): String = prefix + format.get()!!.format(Date(timestampMs))
}
