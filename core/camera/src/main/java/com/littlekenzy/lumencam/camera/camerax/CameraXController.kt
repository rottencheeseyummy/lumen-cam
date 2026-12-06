package com.littlekenzy.lumencam.camera.camerax

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Log
import android.util.Size
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.Observer
import com.littlekenzy.lumencam.camera.util.CameraMath
import com.littlekenzy.lumencam.camera.util.CameraMath.toRange
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.CameraOperationException
import com.littlekenzy.lumencam.domain.camera.CameraSessionState
import com.littlekenzy.lumencam.domain.camera.CapturedPhoto
import com.littlekenzy.lumencam.domain.camera.ExposureInfo
import com.littlekenzy.lumencam.domain.camera.PreviewTarget
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.domain.model.SessionConfig
import com.littlekenzy.lumencam.domain.model.StabilizationMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

private const val TAG = "CameraXController"

/**
 * Primary camera backend built on CameraX.
 *
 *  - Preview is delivered into the GPU pipeline through a custom SurfaceProvider (no
 *    PreviewView), so the renderer owns presentation.
 *  - CameraX Extensions provide OEM Night / Bokeh / HDR when the device ships them.
 *  - Manual ISO / shutter / focus / white balance go through Camera2Interop on devices
 *    with MANUAL_SENSOR; everything else silently stays automatic.
 *  - The controller owns a private LifecycleOwner so the ViewModel decides exactly when
 *    the camera is open (start = RESUMED, stop = CREATED -> CameraX closes the device).
 */
@OptIn(ExperimentalCamera2Interop::class)
class CameraXController(
    private val context: Context,
    private val capabilitiesProvider: (String) -> CameraCapabilities?,
) : CameraController {

    override val backend = CameraBackend.CAMERAX

    private val _state = MutableStateFlow<CameraSessionState>(CameraSessionState.Idle)
    override val state: StateFlow<CameraSessionState> = _state.asStateFlow()
    private val _exposure = MutableStateFlow<ExposureInfo?>(null)
    override val exposureInfo: StateFlow<ExposureInfo?> = _exposure.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainExecutor = ContextCompat.getMainExecutor(context)
    private val captureExecutor = Executors.newSingleThreadExecutor()
    private val owner = ControllerLifecycleOwner()

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var camera: Camera? = null
    private var preview: Preview? = null
    private var imageCapture: ImageCapture? = null
    private var config: SessionConfig? = null
    private var stateObserver: Observer<CameraState>? = null
    private var manual = ManualSettings.AUTO
    private var flash = FlashMode.OFF
    private var lastExposureUpdate = 0L
    private var aeAfLocked = false
    private var evRelockTemporarilyUnlocked = false
    private var hasManualInterop = false
    private var lastMeterPoint: Pair<Float, Float>? = null
    private var aeLockJob: Job? = null
    @Volatile private var displayRotation = android.view.Surface.ROTATION_0

    override fun setDisplayRotation(surfaceRotation: Int) {
        displayRotation = surfaceRotation
        preview?.targetRotation = surfaceRotation
    }

    override suspend fun start(config: SessionConfig, target: PreviewTarget) = withContext(Dispatchers.Main.immediate) {
        _state.value = CameraSessionState.Opening
        try {
            val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
            val caps = capabilitiesProvider(config.lens.cameraId)
            val baseSelector = selectorFor(config.lens.cameraId)
            if (!p.hasCamera(baseSelector)) throw CameraOperationException("This lens is not available")

            val extensionMode = extensionModeFor(config)
            var ext: String? = null
            var selector = baseSelector
            if (extensionMode != null) {
                val em = extensions ?: runCatching { ExtensionsManager.getInstanceAsync(context, p).await() }
                    .getOrNull()?.also { extensions = it }
                if (em != null && runCatching { em.isExtensionAvailable(baseSelector, extensionMode) }.getOrDefault(false)) {
                    selector = em.getExtensionEnabledCameraSelector(baseSelector, extensionMode)
                    ext = extensionName(extensionMode)
                }
            }

            // Try with extension first, then without, then with conservative defaults.
            val attempts = buildList {
                add(Triple(selector, ext, true))
                if (ext != null) add(Triple(baseSelector, null, true))
                add(Triple(baseSelector, null, false))
            }
            var bound: Camera? = null
            var usedExt: String? = null
            var lastError: Throwable? = null
            for ((sel, e, tuned) in attempts) {
                try {
                    p.unbindAll()
                    val useCases = buildUseCases(config, caps, target, tuned = tuned && e == null)
                    bound = p.bindToLifecycle(owner, sel, *useCases.toTypedArray())
                    usedExt = e
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "bind attempt failed (ext=$e tuned=$tuned)", t)
                    lastError = t
                }
            }
            val cam = bound ?: throw CameraOperationException(CameraMath.friendlyError(lastError ?: IllegalStateException("bind failed")), lastError)
            camera = cam
            this@CameraXController.config = config
            owner.resume()
            observeState(cam, config, usedExt)

            cam.cameraControl.setZoomRatio(config.lens.zoomRatio)
            aeLockJob?.cancel()
            aeAfLocked = false
            evRelockTemporarilyUnlocked = false
            hasManualInterop = false
            lastMeterPoint = null
            flash = config.flash
            applyFlash()
            applyManual(manual)
            val res = preview?.resolutionInfo?.resolution
            _state.value = CameraSessionState.Ready(
                cameraId = config.lens.cameraId,
                backend = backend,
                activeExtension = usedExt,
                previewWidth = res?.width ?: 0,
                previewHeight = res?.height ?: 0,
                maxFps = config.targetFps,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            _state.value = CameraSessionState.Error(
                (t as? CameraOperationException)?.message ?: CameraMath.friendlyError(t),
            )
        }
    }

    private fun buildUseCases(config: SessionConfig, caps: CameraCapabilities?, target: PreviewTarget, tuned: Boolean): List<UseCase> {
        val ratio = when (config.aspect) {
            AspectRatioMode.RATIO_16_9, AspectRatioMode.FULL -> AspectRatio.RATIO_16_9
            else -> AspectRatio.RATIO_4_3
        }
        val aspectStrategy = AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO)

        val longEdge = if (config.mode.isVideo) {
            minOf(config.videoResolution.longEdge, config.quality.maxVideoLongEdge)
        } else config.quality.previewMaxLongEdge
        val shortEdge = if (ratio == AspectRatio.RATIO_16_9) longEdge * 9 / 16 else longEdge * 3 / 4
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(aspectStrategy)
            .setResolutionStrategy(ResolutionStrategy(Size(longEdge, shortEdge), ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
            .build()

        val previewBuilder = Preview.Builder()
            .setResolutionSelector(previewSelector)
            .setTargetRotation(displayRotation)

        val extender = Camera2Interop.Extender(previewBuilder)
        extender.setSessionCaptureCallback(exposureCallback)
        if (tuned && caps != null) {
            val fpsRange = when (config.mode) {
                CaptureMode.NIGHT -> CameraMath.pickFpsRange(caps.aeFpsRanges, 30, lowLight = true)
                CaptureMode.SLOW_MOTION -> CameraMath.pickFpsRange(caps.aeFpsRanges, caps.maxAeFps)
                CaptureMode.VIDEO, CaptureMode.TIME_LAPSE -> CameraMath.pickFpsRange(caps.aeFpsRanges, config.targetFps)
                CaptureMode.PHOTO -> if (config.livePhoto) CameraMath.pickSmoothPhotoFpsRange(caps.aeFpsRanges) else null
                else -> null
            }
            fpsRange?.let {
                val range = it.toRange()
                // Set BOTH CameraX's target frame rate and Camera2 AE range so OEM HALs
                // don't override our 30/60 fps floor with a variable 7-30 fps preview range.
                previewBuilder.setTargetFrameRate(range)
                extender.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }
            if (config.mode.isVideo) {
                // Switch the hardware ISP to its low-latency video pipeline (avoids heavy still-ISP stalls).
                extender.setCaptureRequestOption(
                    CaptureRequest.CONTROL_CAPTURE_INTENT,
                    CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD,
                )
            }
            // Hardware Preview EIS + OIS for STANDARD: on Android 13+ (API 33+), PREVIEW_STABILIZATION
            // actually stabilizes the Preview SurfaceTexture stream that our GL recorder captures.
            // In GYRO_EIS mode both hardware EIS and OIS are explicitly disabled so our 3D quaternion
            // gyro stabilizer has a clean, uncompensated optical stream (zero double-correction).
            if (config.mode.isVideo && (caps.supportsPreviewStabilization || caps.supportsVideoStabilization)) {
                val wantStandard = config.stabilization == StabilizationMode.STANDARD
                val usePreviewStab = wantStandard &&
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    caps.supportsPreviewStabilization
                previewBuilder.setPreviewStabilizationEnabled(usePreviewStab)
                val hwMode = when {
                    usePreviewStab -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                    wantStandard && caps.supportsVideoStabilization -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                    else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
                }
                extender.setCaptureRequestOption(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, hwMode)
            }
            if (caps.supportsOis) {
                val wantOis = if (config.mode.isVideo) {
                    config.stabilization == StabilizationMode.STANDARD
                } else {
                    config.stabilization != StabilizationMode.OFF
                }
                extender.setCaptureRequestOption(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    if (wantOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                    else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
                )
            }
        }
        val pv = previewBuilder.build()
        val mirrored = config.lens.facing == LensFacing.FRONT
        pv.setSurfaceProvider(mainExecutor) { request -> provideSurface(request, target, mirrored) }
        preview = pv

        val useCases = mutableListOf<UseCase>(pv)
        imageCapture = null
        if (!config.mode.isVideo) {
            val captureSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(aspectStrategy)
                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                .build()
            val ic = ImageCapture.Builder()
                .setCaptureMode(
                    if (config.mode == CaptureMode.PHOTO) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                    else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY,
                )
                .setResolutionSelector(captureSelector)
                .setTargetRotation(displayRotation)
                .setJpegQuality(95)
                .build()
            imageCapture = ic
            useCases.add(ic)
        }
        return useCases
    }

    /** Hands the renderer's SurfaceTexture to CameraX and forwards rotation updates. */
    private fun provideSurface(request: SurfaceRequest, target: PreviewTarget, mirrored: Boolean) {
        scope.launch {
            val res = request.resolution
            val input = try {
                target.acquireInput(res.width, res.height)
            } catch (t: Throwable) {
                request.willNotProvideSurface()
                _state.value = CameraSessionState.Error(t.message ?: "Preview surface unavailable", recoverable = false)
                return@launch
            }
            request.setTransformationInfoListener(mainExecutor) { info ->
                target.setStreamTransform(info.rotationDegrees, mirrored)
            }
            request.provideSurface(input.surface, mainExecutor) { target.releaseInput(input) }
        }
    }

    private val exposureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val now = System.currentTimeMillis()
            if (now - lastExposureUpdate < 200) return
            lastExposureUpdate = now
            _exposure.value = ExposureInfo(
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                afLocked = result.get(CaptureResult.CONTROL_AF_STATE) == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            )
        }
    }

    private fun observeState(cam: Camera, config: SessionConfig, ext: String?) {
        stateObserver?.let { camera?.cameraInfo?.cameraState?.removeObserver(it) }
        val obs = Observer<CameraState> { s ->
            val err = s.error
            if (err != null) {
                _state.value = CameraSessionState.Error(messageFor(err.code), recoverable = err.type == CameraState.ErrorType.RECOVERABLE)
            } else if (s.type == CameraState.Type.OPEN && _state.value is CameraSessionState.Error) {
                val res = preview?.resolutionInfo?.resolution
                _state.value = CameraSessionState.Ready(config.lens.cameraId, backend, ext, res?.width ?: 0, res?.height ?: 0, config.targetFps)
            }
        }
        cam.cameraInfo.cameraState.observe(owner, obs)
        stateObserver = obs
    }

    private fun messageFor(code: Int): String = when (code) {
        CameraState.ERROR_CAMERA_IN_USE, CameraState.ERROR_MAX_CAMERAS_IN_USE -> "The camera is in use by another app."
        CameraState.ERROR_CAMERA_DISABLED -> "The camera is disabled by a device policy."
        CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED -> "Turn off Do Not Disturb to use the camera."
        CameraState.ERROR_STREAM_CONFIG -> "This camera configuration isn't supported. Try another mode."
        CameraState.ERROR_CAMERA_FATAL_ERROR -> "The camera stopped unexpectedly. Reopen the app."
        else -> "The camera is temporarily unavailable."
    }

    override suspend fun stop() = withContext(Dispatchers.Main.immediate) {
        aeLockJob?.cancel()
        aeAfLocked = false
        evRelockTemporarilyUnlocked = false
        lastMeterPoint = null
        stateObserver?.let { camera?.cameraInfo?.cameraState?.removeObserver(it) }
        stateObserver = null
        owner.pause()
        provider?.unbindAll()
        camera = null
        preview = null
        imageCapture = null
        _state.value = CameraSessionState.Idle
    }

    override suspend fun capturePhoto(request: PhotoRequest): CapturedPhoto = withContext(Dispatchers.Main.immediate) {
        val ic = imageCapture ?: throw CameraOperationException("Photo capture isn't available in this mode")
        val cfg = config ?: throw CameraOperationException("Camera not ready")
        val cam = camera
        ic.targetRotation = CameraMath.surfaceRotationForOrientation(request.deviceOrientationDegrees)

        // When Flash is ON, light the LED IMMEDIATELY on shutter press (<20 ms) instead of
        // waiting through a dark 400-600 ms CameraX precapture lag, let AE settle briefly on
        // the flash-lit scene, capture the flash-lit JPEG, then switch the LED cleanly off.
        val instantFlash = flash == FlashMode.ON && cam?.cameraInfo?.hasFlashUnit() == true
        if (instantFlash && cam != null) {
            runCatching { withTimeoutOrNull(250) { cam.cameraControl.enableTorch(true).await() } }
            delay(180)
        }

        ic.flashMode = when (flash) {
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
        val ts = System.currentTimeMillis()
        val file = File(context.cacheDir, "cap_$ts.jpg")
        val options = ImageCapture.OutputFileOptions.Builder(file)
            .setMetadata(ImageCapture.Metadata().apply { isReversedHorizontal = false })
            .build()
        try {
            suspendCancellableCoroutine { cont ->
                ic.takePicture(options, captureExecutor, object : ImageCapture.OnImageSavedCallback {
                    override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                        cont.resume(Unit)
                    }

                    override fun onError(exception: ImageCaptureException) {
                        file.delete()
                        cont.resumeWithException(CameraOperationException(captureMessage(exception), exception))
                    }
                })
            }
        } finally {
            if (instantFlash && cam != null && flash != FlashMode.TORCH) {
                runCatching { cam.cameraControl.enableTorch(false) }
            }
        }
        CapturedPhoto(jpegFile = file, rawFile = null, timestampMs = ts, facing = cfg.lens.facing)
    }

    private fun captureMessage(e: ImageCaptureException) = when (e.imageCaptureError) {
        ImageCapture.ERROR_FILE_IO -> "Couldn't write the photo – is storage full?"
        ImageCapture.ERROR_CAMERA_CLOSED -> "The camera closed before the photo was taken."
        ImageCapture.ERROR_CAPTURE_FAILED -> "The capture failed. Try again."
        else -> "Photo capture failed (${e.message})"
    }

    override fun setZoomRatio(ratio: Float) {
        val cam = camera ?: return
        val zs = cam.cameraInfo.zoomState.value
        val clamped = if (zs != null) ratio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio) else ratio
        cam.cameraControl.setZoomRatio(clamped)
    }

    override fun focusAndMeter(bufferX: Float, bufferY: Float, lock: Boolean) {
        val cam = camera ?: return
        val pv = preview ?: return
        aeLockJob?.cancel()
        evRelockTemporarilyUnlocked = false
        lastMeterPoint = bufferX to bufferY
        // Always release AE lock briefly so the HAL meters down onto the newly tapped lamp first.
        aeAfLocked = false
        applyManual(manual)
        runCatching {
            val point = SurfaceOrientedMeteringPointFactory(1f, 1f, pv).createPoint(bufferX, bufferY)
            val builder = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            if (lock) {
                builder.disableAutoCancel()
            } else {
                builder.setAutoCancelDuration(6, TimeUnit.SECONDS)
            }
            val action = builder.build()
            if (cam.cameraInfo.isFocusMeteringSupported(action)) {
                cam.cameraControl.startFocusAndMetering(action)
            }
        }.onFailure { Log.w(TAG, "focus failed", it) }

        if (lock) {
            // Allow ~380 ms for AE to converge on the tapped light source before freezing CONTROL_AE_LOCK.
            aeLockJob = scope.launch {
                delay(380)
                aeAfLocked = true
                applyManual(manual)
            }
        }
    }

    override fun setAeAfLock(locked: Boolean) {
        val cam = camera ?: return
        aeLockJob?.cancel()
        evRelockTemporarilyUnlocked = false
        if (locked) {
            // Re-anchor the current metering point without auto-cancel, then immediately freeze AE/AWB lock
            // at the exposure that has already converged on screen.
            val pv = preview
            val pt = lastMeterPoint ?: (0.5f to 0.5f)
            if (pv != null) {
                runCatching {
                    val point = SurfaceOrientedMeteringPointFactory(1f, 1f, pv).createPoint(pt.first, pt.second)
                    val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                        .disableAutoCancel()
                        .build()
                    if (cam.cameraInfo.isFocusMeteringSupported(action)) {
                        cam.cameraControl.startFocusAndMetering(action)
                    }
                }
            }
            aeAfLocked = true
            applyManual(manual)
        } else {
            cancelFocusAndMeter()
        }
    }

    override fun cancelFocusAndMeter() {
        val cam = camera ?: return
        aeLockJob?.cancel()
        aeAfLocked = false
        evRelockTemporarilyUnlocked = false
        lastMeterPoint = null
        applyManual(manual)
        runCatching { cam.cameraControl.cancelFocusAndMetering() }
    }

    override fun setFlashMode(mode: FlashMode) {
        flash = mode
        applyFlash()
    }

    private fun applyFlash() {
        val cam = camera ?: return
        if (!cam.cameraInfo.hasFlashUnit()) return
        cam.cameraControl.enableTorch(flash == FlashMode.TORCH)
        imageCapture?.flashMode = when (flash) {
            FlashMode.AUTO -> ImageCapture.FLASH_MODE_AUTO
            FlashMode.ON -> ImageCapture.FLASH_MODE_ON
            else -> ImageCapture.FLASH_MODE_OFF
        }
    }

    override fun setManualSettings(settings: ManualSettings) {
        val evChanged = settings.evIndex != manual.evIndex
        manual = settings
        if (aeAfLocked && evChanged) {
            // Camera2 HALs ignore EV compensation changes while CONTROL_AE_LOCK is true:
            // briefly unlock so the new brightness applies cleanly, then re-lock automatically.
            aeLockJob?.cancel()
            evRelockTemporarilyUnlocked = true
            applyManual(settings)
            aeLockJob = scope.launch {
                delay(420)
                evRelockTemporarilyUnlocked = false
                if (aeAfLocked) applyManual(manual)
            }
        } else {
            applyManual(settings)
        }
    }

    /** Manual sensor control through Camera2Interop; only keys the hardware supports are set. */
    @SuppressLint("UnsafeOptInUsageError")
    private fun applyManual(s: ManualSettings) {
        val cam = camera ?: return
        val caps = config?.let { capabilitiesProvider(it.lens.cameraId) }
        val evRange = cam.cameraInfo.exposureState.exposureCompensationRange
        if (cam.cameraInfo.exposureState.isExposureCompensationSupported) {
            cam.cameraControl.setExposureCompensationIndex(s.evIndex.coerceIn(evRange.lower, evRange.upper))
        }
        if (caps == null) return
        val c2 = Camera2CameraControl.from(cam.cameraControl)
        val b = CaptureRequestOptions.Builder()
        var any = false
        val manualExposure = caps.supportsManualExposure && (s.iso != null || s.exposureTimeNs != null)
        if (manualExposure) {
            val iso = caps.isoRange!!.clamp(s.iso ?: 400)
            val exp = caps.exposureTimeRangeNs!!.clamp(s.exposureTimeNs ?: 16_666_666L)
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, iso)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.setCaptureRequestOption(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(exp, 33_333_333L))
            any = true
        } else if (aeAfLocked && !evRelockTemporarilyUnlocked) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AE_LOCK, true)
            if (s.whiteBalanceKelvin == null) {
                b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_LOCK, true)
            }
            any = true
        }
        val focus = s.focusDiopters
        if (caps.supportsManualFocus && focus != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, caps.minFocusDistanceDiopters))
            any = true
        }
        val kelvin = s.whiteBalanceKelvin
        if (caps.supportsManualWhiteBalance && kelvin != null) {
            b.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_GAINS, CameraMath.kelvinToGains(kelvin))
            b.setCaptureRequestOption(CaptureRequest.COLOR_CORRECTION_TRANSFORM, IDENTITY_TRANSFORM)
            any = true
        }
        if (any) {
            c2.setCaptureRequestOptions(b.build())
            hasManualInterop = true
        } else if (hasManualInterop) {
            c2.clearCaptureRequestOptions()
            hasManualInterop = false
        }
    }

    private fun selectorFor(cameraId: String): CameraSelector = CameraSelector.Builder()
        .addCameraFilter { infos -> infos.filter { Camera2CameraInfo.from(it).cameraId == cameraId } }
        .build()

    private fun extensionModeFor(config: SessionConfig): Int? {
        if (!config.useExtensions) return null
        return when (config.mode) {
            CaptureMode.NIGHT -> ExtensionMode.NIGHT
            CaptureMode.PORTRAIT -> ExtensionMode.BOKEH
            CaptureMode.PHOTO -> if (config.hdr) ExtensionMode.HDR else null
            else -> null
        }
    }

    private fun extensionName(mode: Int) = when (mode) {
        ExtensionMode.NIGHT -> "NIGHT"
        ExtensionMode.BOKEH -> "BOKEH"
        ExtensionMode.HDR -> "HDR"
        else -> "AUTO"
    }

    /** Asks the extensions manager which OEM extensions exist for a camera id. */
    suspend fun probeExtensions(cameraId: String): Set<String> = withContext(Dispatchers.Main.immediate) {
        val p = provider ?: ProcessCameraProvider.getInstance(context).await().also { provider = it }
        val em = extensions ?: runCatching { ExtensionsManager.getInstanceAsync(context, p).await() }.getOrNull()?.also { extensions = it }
            ?: return@withContext emptySet()
        val sel = selectorFor(cameraId)
        if (!runCatching { p.hasCamera(sel) }.getOrDefault(false)) return@withContext emptySet()
        buildSet {
            listOf(ExtensionMode.HDR, ExtensionMode.NIGHT, ExtensionMode.BOKEH).forEach { m ->
                if (runCatching { em.isExtensionAvailable(sel, m) }.getOrDefault(false)) add(extensionName(m))
            }
        }
    }

    private class ControllerLifecycleOwner : LifecycleOwner {
        private val registry = LifecycleRegistry(this).apply { currentState = Lifecycle.State.CREATED }
        override val lifecycle: Lifecycle get() = registry
        fun resume() { registry.currentState = Lifecycle.State.RESUMED }
        fun pause() { registry.currentState = Lifecycle.State.CREATED }
    }

    companion object {
        private val IDENTITY_TRANSFORM = ColorSpaceTransform(
            intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1),
        )
    }
}
