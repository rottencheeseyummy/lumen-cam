package com.littlekenzy.lumencam.camera.camera2

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import com.littlekenzy.lumencam.camera.util.CameraMath
import com.littlekenzy.lumencam.camera.util.CameraMath.toRange
import com.littlekenzy.lumencam.domain.camera.CameraController
import com.littlekenzy.lumencam.domain.camera.CameraOperationException
import com.littlekenzy.lumencam.domain.camera.CameraSessionState
import com.littlekenzy.lumencam.domain.camera.CapturedPhoto
import com.littlekenzy.lumencam.domain.camera.ExposureInfo
import com.littlekenzy.lumencam.domain.camera.PreviewInput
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
import com.littlekenzy.lumencam.domain.model.VideoResolution
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

private const val TAG = "Camera2Controller"

/**
 * Advanced backend on raw Camera2, used for Pro mode when the device advertises the RAW
 * and/or MANUAL_SENSOR capabilities.
 *
 * What it adds over CameraX:
 *  - RAW_SENSOR capture written as DNG via DngCreator (+ JPEG in the same request),
 *  - per-request manual ISO / shutter / focus distance / white balance (Kelvin -> gains),
 *  - exact control of every CaptureRequest (precapture metering, AF trigger, regions).
 *
 * Preview goes to the same GPU [PreviewTarget] as CameraX. All camera callbacks run on a
 * private HandlerThread; public suspend functions are serialised with a [Mutex].
 */
class Camera2Controller(
    private val context: Context,
    private val capabilitiesProvider: (String) -> CameraCapabilities?,
) : CameraController {

    override val backend = CameraBackend.CAMERA2

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val _state = MutableStateFlow<CameraSessionState>(CameraSessionState.Idle)
    override val state: StateFlow<CameraSessionState> = _state.asStateFlow()
    private val _exposure = MutableStateFlow<ExposureInfo?>(null)
    override val exposureInfo: StateFlow<ExposureInfo?> = _exposure.asStateFlow()

    private val mutex = Mutex()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var highSpeedSession: CameraConstrainedHighSpeedCaptureSession? = null
    private var highSpeedRange: android.util.Range<Int>? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var input: PreviewInput? = null
    private var target: PreviewTarget? = null
    private var config: SessionConfig? = null
    private var chars: CameraCharacteristics? = null
    private var caps: CameraCapabilities? = null
    private var previewBuilder: CaptureRequest.Builder? = null

    @Volatile private var zoom = 1f
    @Volatile private var manual = ManualSettings.AUTO
    @Volatile private var flash = FlashMode.OFF
    @Volatile private var effectiveTargetFps = 30
    @Volatile private var displayRotation = Surface.ROTATION_0
    @Volatile private var lastAeState: Int? = null
    @Volatile private var lastAfState: Int? = null
    @Volatile private var aeAfLocked = false
    @Volatile private var evRelockTemporarilyUnlocked = false
    private var meteringRegion: MeteringRectangle? = null
    private var autoCancelRunnable: Runnable? = null
    private var pendingLockRunnable: Runnable? = null
    private var lastExposureUpdate = 0L
    private val zoomQueued = AtomicBoolean(false)
    @Volatile private var lastZoomRequestMs = 0L

    override suspend fun start(config: SessionConfig, target: PreviewTarget) = mutex.withLock {
        closeInternal()
        _state.value = CameraSessionState.Opening
        try {
            val id = config.lens.cameraId
            val ch = manager.getCameraCharacteristics(id)
            chars = ch
            caps = capabilitiesProvider(id)
            this.config = config
            this.target = target
            zoom = config.lens.zoomRatio
            flash = config.flash

            val t = HandlerThread("LumenCamera2").also { it.start() }
            thread = t
            val h = Handler(t.looper)
            handler = h

            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?: throw CameraOperationException("Camera has no stream configuration")
            val aspect = if ((config.mode.isVideo && config.videoResolution == VideoResolution.UHD) ||
                config.aspect == AspectRatioMode.RATIO_16_9 || config.aspect == AspectRatioMode.FULL
            ) 16f / 9f else 4f / 3f
            val requestedMaxLong = if (config.mode.isVideo) {
                config.videoResolution.longEdge
            } else {
                config.quality.previewMaxLongEdge
            }
            val surfaceSizes = map.getOutputSizes(SurfaceTexture::class.java)
            val want60Fps = config.mode == CaptureMode.VIDEO && config.targetFps >= 60
            // Prefer smooth single-frame TEMPLATE_RECORD whenever standard AE ranges support 60 fps
            // (ConstrainedHighSpeed batches 2 frames at a time and makes live preview jerky on many OEMs).
            val hasStandard60 = caps?.aeFpsRanges?.any { it.upper >= 60 } == true
            // Preserve the selected resolution even if only smaller streams advertise 60 fps.
            val standardSize = chooseSize(surfaceSizes, aspect, requestedMaxLong)
            val highSpeedCandidate = if (want60Fps && !hasStandard60) {
                findHighSpeed60Config(map, aspect, requestedMaxLong)?.takeIf { (size, _) ->
                    size.width.toLong() * size.height >= standardSize.width.toLong() * standardSize.height
                }
            } else null

            var previewSize = highSpeedCandidate?.first ?: standardSize

            if (!config.mode.isVideo) {
                val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList().orEmpty()
                val jpegSize = CameraMath.rankStillAndroidSizes(jpegSizes, aspect).firstOrNull()
                    ?: chooseSize(map.getOutputSizes(ImageFormat.JPEG), aspect, Int.MAX_VALUE)
                jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2)
                if (config.captureRaw && caps?.supportsRaw == true) {
                    map.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width.toLong() * it.height }?.let {
                        rawReader = ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 2)
                    }
                }
            }

            effectiveTargetFps = resolveEffectiveFps(map, previewSize, config.targetFps)

            val dev = openCamera(id, h)
            device = dev

            // Try requested resolution first (using ConstrainedHighSpeed when needed for true 60 fps
            // on phones whose standard AE ranges omit fixed [60, 60]); fall back cleanly if rejected.
            var inp = target.acquireInput(previewSize.width, previewSize.height)
            input = inp
            pushStreamTransform()

            var usedHighSpeed: CameraConstrainedHighSpeedCaptureSession? = null
            var usedHsRange: android.util.Range<Int>? = null
            val sess: CameraCaptureSession = if (highSpeedCandidate != null && jpegReader == null && rawReader == null) {
                try {
                    val hs = createHighSpeedSession(dev, listOf(inp.surface), h)
                    usedHighSpeed = hs
                    usedHsRange = highSpeedCandidate.second
                    hs
                } catch (t: Throwable) {
                    Log.w(TAG, "High-speed 60fps session rejected, falling back to standard TEMPLATE_RECORD", t)
                    createSession(dev, listOf(inp.surface), h)
                }
            } else {
                try {
                    val surfaces = listOfNotNull(inp.surface, jpegReader?.surface, rawReader?.surface)
                    createSession(dev, surfaces, h)
                } catch (t: Throwable) {
                    if (config.mode.isVideo && maxOf(previewSize.width, previewSize.height) > 1920) {
                        Log.w(TAG, "4K SurfaceTexture session rejected (${previewSize.width}x${previewSize.height}), falling back to 1080p", t)
                        target.releaseInput(inp)
                        previewSize = chooseSize(
                            sizes = surfaceSizes,
                            aspect = aspect,
                            maxLong = 1920,
                        )
                        effectiveTargetFps = resolveEffectiveFps(map, previewSize, config.targetFps)
                        inp = target.acquireInput(previewSize.width, previewSize.height)
                        input = inp
                        pushStreamTransform()
                        createSession(dev, listOf(inp.surface), h)
                    } else {
                        throw t
                    }
                }
            }
            session = sess
            highSpeedSession = usedHighSpeed
            highSpeedRange = usedHsRange

            val template = if (config.mode.isVideo) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW
            previewBuilder = dev.createCaptureRequest(template).apply {
                addTarget(inp.surface)
                applyCommon(this, still = false)
            }
            setRepeatingInternal(sess, previewBuilder!!, h)

            _state.value = CameraSessionState.Ready(
                cameraId = id,
                backend = backend,
                activeExtension = if (rawReader != null) "RAW" else null,
                previewWidth = previewSize.width,
                previewHeight = previewSize.height,
                maxFps = effectiveTargetFps,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "start failed", t)
            closeInternal()
            _state.value = CameraSessionState.Error(
                (t as? CameraOperationException)?.message ?: CameraMath.friendlyError(t),
            )
        }
    }

    override suspend fun stop() = mutex.withLock {
        closeInternal()
        _state.value = CameraSessionState.Idle
    }

    private fun closeInternal() {
        autoCancelRunnable?.let { handler?.removeCallbacks(it) }
        pendingLockRunnable?.let { handler?.removeCallbacks(it) }
        autoCancelRunnable = null
        pendingLockRunnable = null
        aeAfLocked = false
        evRelockTemporarilyUnlocked = false
        lastAeState = null
        lastAfState = null
        runCatching { session?.close() }
        runCatching { device?.close() }
        runCatching { jpegReader?.close() }
        runCatching { rawReader?.close() }
        input?.let { target?.releaseInput(it) }
        thread?.quitSafely()
        session = null; highSpeedSession = null; highSpeedRange = null; device = null; jpegReader = null; rawReader = null
        input = null; previewBuilder = null; thread = null; handler = null
        meteringRegion = null
        zoomQueued.set(false)
    }

    @SuppressLint("MissingPermission")
    private suspend fun openCamera(id: String, h: Handler): CameraDevice = suspendCancellableCoroutine { cont ->
        try {
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (cont.isActive) cont.resume(camera) else camera.close()
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (cont.isActive) cont.resumeWithException(CameraOperationException("The camera was disconnected."))
                    else _state.value = CameraSessionState.Error("The camera is in use by another app.")
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    val msg = when (error) {
                        ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "The camera is in use by another app."
                        ERROR_CAMERA_DISABLED -> "The camera is disabled by a device policy."
                        else -> "The camera stopped unexpectedly (code $error)."
                    }
                    if (cont.isActive) cont.resumeWithException(CameraOperationException(msg))
                    else _state.value = CameraSessionState.Error(msg)
                }
            }, h)
        } catch (e: CameraAccessException) {
            cont.resumeWithException(CameraOperationException(CameraMath.friendlyError(e), e))
        } catch (e: SecurityException) {
            cont.resumeWithException(CameraOperationException("Camera permission is required.", e))
        }
    }

    @Suppress("DEPRECATION") // SessionConfiguration is API 28+, we support API 24.
    private suspend fun createSession(dev: CameraDevice, surfaces: List<Surface>, h: Handler): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            dev.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) = cont.resume(session)
                override fun onConfigureFailed(session: CameraCaptureSession) {
                    cont.resumeWithException(CameraOperationException("This camera configuration isn't supported."))
                }
            }, h)
        }

    @Suppress("DEPRECATION")
    private suspend fun createHighSpeedSession(
        dev: CameraDevice,
        surfaces: List<Surface>,
        h: Handler,
    ): CameraConstrainedHighSpeedCaptureSession = suspendCancellableCoroutine { cont ->
        dev.createConstrainedHighSpeedCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                val hs = session as? CameraConstrainedHighSpeedCaptureSession
                if (hs != null) cont.resume(hs)
                else cont.resumeWithException(CameraOperationException("High-speed session unavailable"))
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                cont.resumeWithException(CameraOperationException("High-speed 60fps session rejected"))
            }
        }, h)
    }

    /** Finds a fixed [60, 60] (or [>=55, 60]) high-speed video size+fps config matching requested resolution. */
    private fun findHighSpeed60Config(
        map: android.hardware.camera2.params.StreamConfigurationMap,
        aspect: Float,
        maxLong: Int,
    ): Pair<Size, android.util.Range<Int>>? = runCatching {
        val sizes = map.highSpeedVideoSizes?.toList().orEmpty()
        fun ratio(s: Size) = maxOf(s.width, s.height).toFloat() / minOf(s.width, s.height)
        val candidates = sizes
            .filter { maxOf(it.width, it.height) <= maxLong && abs(ratio(it) - aspect) < 0.05f }
            .sortedByDescending { it.width.toLong() * it.height }
        for (sz in candidates) {
            val ranges = map.getHighSpeedVideoFpsRangesFor(sz)?.toList().orEmpty()
            val fixed60 = ranges.firstOrNull { it.lower == 60 && it.upper == 60 }
            if (fixed60 != null) return@runCatching sz to fixed60
        }
        null
    }.getOrNull()

    private fun setRepeatingInternal(sess: CameraCaptureSession, b: CaptureRequest.Builder, h: Handler) {
        val hs = highSpeedSession
        if (hs != null && hs === sess) {
            val burst = hs.createHighSpeedRequestList(b.build())
            hs.setRepeatingBurst(burst, previewCallback, h)
        } else {
            sess.setRepeatingRequest(b.build(), previewCallback, h)
        }
    }

    private fun captureTriggerInternal(sess: CameraCaptureSession, b: CaptureRequest.Builder, h: Handler) {
        val hs = highSpeedSession
        if (hs != null && hs === sess) {
            val burst = hs.createHighSpeedRequestList(b.build())
            hs.captureBurst(burst, previewCallback, h)
        } else {
            sess.capture(b.build(), previewCallback, h)
        }
    }

    private fun resolveEffectiveFps(
        map: android.hardware.camera2.params.StreamConfigurationMap,
        size: Size,
        requestedFps: Int,
    ): Int {
        if (requestedFps <= 30) return requestedFps
        // Always attempt 60 fps when requested; some OEM HALs report conservative 33 ms
        // minFrameDuration on SurfaceTexture even while supporting [60, 60] TEMPLATE_RECORD.
        val minDurationNs = runCatching { map.getOutputMinFrameDuration(SurfaceTexture::class.java, size) }.getOrDefault(0L)
        if (minDurationNs <= 0L) return requestedFps
        val maxSupported = (1_000_000_000.0 / minDurationNs).toInt()
        return if (maxSupported in 1 until 45 && maxOf(size.width, size.height) > 1920) 30 else requestedFps
    }

    private fun chooseSize(
        sizes: Array<Size>?,
        aspect: Float,
        maxLong: Int,
    ): Size {
        val list = sizes?.toList().orEmpty()
        if (list.isEmpty()) return Size(1280, 720)
        fun ratio(s: Size) = maxOf(s.width, s.height).toFloat() / minOf(s.width, s.height)
        val fitting = list.filter { abs(ratio(it) - aspect) < 0.02f && maxOf(it.width, it.height) <= maxLong }
        fitting.maxByOrNull { it.width.toLong() * it.height }?.let { return it }
        val anyAspect = list.filter { maxOf(it.width, it.height) <= maxLong }
            .sortedWith(compareBy<Size> { abs(ratio(it) - aspect) }.thenByDescending { it.width.toLong() * it.height })
        return anyAspect.firstOrNull() ?: list.minByOrNull { it.width.toLong() * it.height }!!
    }

    /** Pushes sensor->display rotation to the renderer (see PreviewTarget docs for the convention). */
    private fun pushStreamTransform() {
        val ch = chars ?: return
        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
        val display = CameraMath.surfaceRotationToDegrees(displayRotation)
        val rotation = if (front) (sensor + display) % 360 else (sensor - display + 360) % 360
        target?.setStreamTransform(rotation, front)
    }

    /** Applies AE/AF/AWB/zoom/fps/stabilisation to any request builder. */
    private fun applyCommon(b: CaptureRequest.Builder, still: Boolean) {
        val c = caps
        val cfg = config ?: return
        val ch = chars ?: return
        val m = manual
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        val manualExposure = c?.supportsManualExposure == true && (m.iso != null || m.exposureTimeNs != null)
        if (manualExposure) {
            val exp = c!!.exposureTimeRangeNs!!.clamp(m.exposureTimeNs ?: 16_666_666L)
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, c.isoRange!!.clamp(m.iso ?: 400))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, if (still) exp else maxOf(exp, 33_333_333L))
            if (flash == FlashMode.TORCH) b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
        } else {
            val aeMode = when {
                c?.hasFlash != true -> CameraMetadata.CONTROL_AE_MODE_ON
                flash == FlashMode.AUTO -> CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH
                flash == FlashMode.ON -> CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
                else -> CameraMetadata.CONTROL_AE_MODE_ON
            }
            b.set(CaptureRequest.CONTROL_AE_MODE, aeMode)
            b.set(CaptureRequest.FLASH_MODE, if (flash == FlashMode.TORCH) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeAfLocked && !evRelockTemporarilyUnlocked)
            if (c != null && c.supportsExposureCompensation) {
                b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.evRange.clamp(m.evIndex))
            }
        }

        val afModes = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf()
        val focus = m.focusDiopters
        if (c?.supportsManualFocus == true && focus != null) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, focus.coerceIn(0f, c.minFocusDistanceDiopters))
        } else {
            val continuous = if (cfg.mode.isVideo) CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            when {
                (meteringRegion != null || aeAfLocked) && CameraMetadata.CONTROL_AF_MODE_AUTO in afModes ->
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                continuous in afModes -> b.set(CaptureRequest.CONTROL_AF_MODE, continuous)
                CameraMetadata.CONTROL_AF_MODE_AUTO in afModes -> b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
            }
        }
        meteringRegion?.let { r ->
            if ((ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(r))
            if ((ch.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, arrayOf(r))
        }

        val kelvin = m.whiteBalanceKelvin
        if (c?.supportsManualWhiteBalance == true && kelvin != null) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            b.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
            b.set(CaptureRequest.COLOR_CORRECTION_GAINS, CameraMath.kelvinToGains(kelvin))
            b.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, IDENTITY_TRANSFORM)
        } else {
            b.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, aeAfLocked && !evRelockTemporarilyUnlocked)
        }

        applyZoom(b, ch, c)

        if (still) {
            // Request full-detail hardware ISP sharpening, noise reduction, shading & aberration
            // correction for crisp fine text and edges.
            val edgeModes = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES) ?: intArrayOf()
            if (CameraMetadata.EDGE_MODE_HIGH_QUALITY in edgeModes) {
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_HIGH_QUALITY)
            }
            val nrModes = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES) ?: intArrayOf()
            if (CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrModes) {
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_HIGH_QUALITY)
            }
            val shadingModes = ch.get(CameraCharacteristics.SHADING_AVAILABLE_MODES) ?: intArrayOf()
            if (CameraMetadata.SHADING_MODE_HIGH_QUALITY in shadingModes) {
                b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_HIGH_QUALITY)
            }
            val aberrationModes = ch.get(CameraCharacteristics.COLOR_CORRECTION_AVAILABLE_ABERRATION_MODES) ?: intArrayOf()
            if (CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY in aberrationModes) {
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
            }
        }
        if (!cfg.mode.isVideo) {
            val antibanding = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: intArrayOf()
            if (CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO in antibanding) {
                b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO)
            }
        }
        if (!still && c != null) {
            val hsRange = highSpeedRange
            var fixedRate = hsRange != null
            if (hsRange != null) {
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, hsRange)
            } else {
                val range = when (cfg.mode) {
                    CaptureMode.NIGHT -> CameraMath.pickFpsRange(c.aeFpsRanges, 30, lowLight = true)
                    CaptureMode.SLOW_MOTION -> CameraMath.pickFpsRange(c.aeFpsRanges, c.maxAeFps)
                    CaptureMode.VIDEO, CaptureMode.TIME_LAPSE -> CameraMath.pickFpsRange(c.aeFpsRanges, effectiveTargetFps)
                    CaptureMode.PHOTO -> if (cfg.livePhoto) CameraMath.pickSmoothPhotoFpsRange(c.aeFpsRanges) else null
                    else -> null
                }
                range?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it.toRange()) }
                fixedRate = range != null && range.lower == range.upper
            }
            if (cfg.mode == CaptureMode.VIDEO) {
                b.set(CaptureRequest.CONTROL_CAPTURE_INTENT, CameraMetadata.CONTROL_CAPTURE_INTENT_VIDEO_RECORD)
                // Keep ISP post-processing fast during video recording so both 30 fps and 60 fps
                // sustain rock-steady frame pacing without mid-recording ISP stalls.
                b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_FAST)
                b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_FAST)
                b.set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CameraMetadata.COLOR_CORRECTION_ABERRATION_MODE_FAST)
                b.set(CaptureRequest.SHADING_MODE, CameraMetadata.SHADING_MODE_FAST)
                if (effectiveTargetFps >= 60 && !fixedRate) {
                    // With a variable range, antibanding under 50/60 Hz light can pull 60 fps down
                    // to 30. A fixed range cannot drop, and there it prevents rolling flicker bands.
                    b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF)
                }
            }
        }
        if (c?.supportsOis == true) {
            val wantOis = if (cfg.mode.isVideo) {
                cfg.stabilization == StabilizationMode.STANDARD
            } else {
                cfg.stabilization != StabilizationMode.OFF
            }
            b.set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (wantOis) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
        }
        if (cfg.mode.isVideo && (c?.supportsPreviewStabilization == true || c?.supportsVideoStabilization == true)) {
            // Many Qualcomm/MediaTek/Samsung HALs hard-cap sensor output to 30 fps whenever
            // HAL software EIS is turned on. Disable HAL EIS at 60 fps (OIS stays active for
            // STANDARD; GPU Gyro EIS stays active at full 60 fps for GYRO_EIS).
            val allowHalEis = cfg.stabilization == StabilizationMode.STANDARD && effectiveTargetFps < 60
            val hwMode = when {
                allowHalEis && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && c.supportsPreviewStabilization ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION
                allowHalEis && c.supportsVideoStabilization ->
                    CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else -> CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            }
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, hwMode)
        }
    }

    private fun applyZoom(b: CaptureRequest.Builder, ch: CameraCharacteristics, c: CameraCapabilities?) {
        val ratio = c?.zoomRange?.clamp(zoom) ?: zoom
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && ch.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio)
        } else {
            val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return
            val r = ratio.coerceAtLeast(1f)
            val w = (active.width() / r).toInt()
            val h = (active.height() / r).toInt()
            val l = (active.width() - w) / 2
            val t = (active.height() - h) / 2
            b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            lastAeState = result.get(CaptureResult.CONTROL_AE_STATE)
            val afState = result.get(CaptureResult.CONTROL_AF_STATE)
            lastAfState = afState
            val now = System.currentTimeMillis()
            if (now - lastExposureUpdate < 200) return
            lastExposureUpdate = now
            _exposure.value = ExposureInfo(
                iso = result.get(CaptureResult.SENSOR_SENSITIVITY),
                exposureTimeNs = result.get(CaptureResult.SENSOR_EXPOSURE_TIME),
                focusDistanceDiopters = result.get(CaptureResult.LENS_FOCUS_DISTANCE),
                afLocked = afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED,
                rollingShutterSkewNs = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW),
            )
        }
    }

    private fun refreshRepeating() {
        val sess = session ?: return
        val b = previewBuilder ?: return
        val h = handler ?: return
        runCatching {
            applyCommon(b, still = false)
            setRepeatingInternal(sess, b, h)
        }.onFailure { Log.w(TAG, "repeating request failed", it) }
    }

    override suspend fun capturePhoto(request: PhotoRequest): CapturedPhoto = mutex.withLock {
        val dev = device ?: throw CameraOperationException("Camera not ready")
        val sess = session ?: throw CameraOperationException("Camera not ready")
        val jpeg = jpegReader ?: throw CameraOperationException("Photo capture isn't available")
        val h = handler ?: throw CameraOperationException("Camera not ready")
        val ch = chars!!
        val cfg = config!!

        val instantFlash = caps?.hasFlash == true && flash == FlashMode.ON
        if (instantFlash) {
            previewBuilder?.let { pb ->
                runCatching {
                    pb.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_TORCH)
                    sess.setRepeatingRequest(pb.build(), previewCallback, h)
                }
            }
            delay(180)
        }

        val didLockAf = if (!request.burst && manual.focusDiopters == null && !aeAfLocked && (caps?.minFocusDistanceDiopters ?: 0f) > 0f) {
            runAfConvergenceIfNeeded(sess, h)
        } else false

        val needsPrecapture = caps?.hasFlash == true && (flash == FlashMode.AUTO || flash == FlashMode.ON) &&
            !(caps?.supportsManualExposure == true && (manual.iso != null || manual.exposureTimeNs != null))
        if (needsPrecapture) runPrecapture(sess, h)

        val sensor = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val front = cfg.lens.facing == LensFacing.FRONT
        val dev0 = ((request.deviceOrientationDegrees + 45) / 90 * 90) % 360
        val jpegOrientation = if (front) (sensor - dev0 + 360) % 360 else (sensor + dev0) % 360

        val raw = if (request.captureRaw) rawReader else null
        val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jpeg.surface)
            raw?.let { addTarget(it.surface) }
            applyCommon(this, still = true)
            set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation)
            set(CaptureRequest.JPEG_QUALITY, request.jpegQuality.coerceIn(1, 100).toByte())
        }

        val jpegImage = CompletableDeferred<Image>()
        val rawImage = CompletableDeferred<Image>()
        val result = CompletableDeferred<TotalCaptureResult>()
        val startedNotified = AtomicBoolean(false)
        jpeg.setOnImageAvailableListener({ r -> r.acquireNextImage()?.let { if (!jpegImage.complete(it)) it.close() } }, h)
        raw?.setOnImageAvailableListener({ r -> r.acquireNextImage()?.let { if (!rawImage.complete(it)) it.close() } }, h)

        sess.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureStarted(session: CameraCaptureSession, request2: CaptureRequest, timestamp: Long, frameNumber: Long) {
                if (startedNotified.compareAndSet(false, true)) request.onCaptureStarted?.invoke()
            }

            override fun onCaptureCompleted(session: CameraCaptureSession, request2: CaptureRequest, r: TotalCaptureResult) {
                if (startedNotified.compareAndSet(false, true)) request.onCaptureStarted?.invoke()
                result.complete(r)
            }

            override fun onCaptureFailed(session: CameraCaptureSession, request2: CaptureRequest, failure: CaptureFailure) {
                result.completeExceptionally(CameraOperationException("The capture failed (reason ${failure.reason})."))
                jpegImage.completeExceptionally(CameraOperationException("The capture failed."))
                rawImage.completeExceptionally(CameraOperationException("The capture failed."))
            }
        }, h)

        val ts = System.currentTimeMillis()
        val jpegFile = File(context.cacheDir, "cap2_$ts.jpg")
        var rawFile: File? = null
        try {
            withTimeout(6000) {
                val img = jpegImage.await()
                withContext(Dispatchers.IO) {
                    try {
                        val buf = img.planes[0].buffer
                        val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                        jpegFile.writeBytes(bytes)
                    } finally {
                        img.close()
                    }
                }
                if (raw != null) {
                    val rimg = rawImage.await()
                    val res = result.await()
                    rawFile = File(context.cacheDir, "cap2_$ts.dng")
                    withContext(Dispatchers.IO) {
                        try {
                            DngCreator(ch, res).use { dng ->
                                dng.setOrientation(exifOrientation(jpegOrientation))
                                FileOutputStream(rawFile!!).use { out -> dng.writeImage(out, rimg) }
                            }
                        } finally {
                            rimg.close()
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            jpegFile.delete()
            rawFile?.delete()
            throw (t as? CameraOperationException) ?: CameraOperationException("Photo capture failed: ${t.message}", t)
        } finally {
            if (didLockAf) {
                previewBuilder?.let { pb ->
                    runCatching {
                        pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                        sess.capture(pb.build(), previewCallback, h)
                        pb.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    }
                }
            }
            if (needsPrecapture || instantFlash || didLockAf) {
                previewBuilder?.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
                refreshRepeating()
            }
        }
        CapturedPhoto(jpegFile = jpegFile, rawFile = rawFile, timestampMs = ts, facing = cfg.lens.facing)
    }

    /**
     * Ensures AF has settled before firing TEMPLATE_STILL_CAPTURE.
     * Returns `true` if an explicit AF lock trigger was sent and must be cancelled after capture.
     */
    private suspend fun runAfConvergenceIfNeeded(sess: CameraCaptureSession, h: Handler): Boolean {
        fun isFocused(s: Int?) =
            s == CaptureResult.CONTROL_AF_STATE_PASSIVE_FOCUSED || s == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
        fun isScanning(s: Int?) =
            s == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN || s == CaptureResult.CONTROL_AF_STATE_ACTIVE_SCAN

        if (isFocused(lastAfState)) return false
        if (isScanning(lastAfState)) {
            val scanDeadline = System.currentTimeMillis() + 600L
            while (System.currentTimeMillis() < scanDeadline && isScanning(lastAfState)) {
                delay(25)
            }
            if (isFocused(lastAfState)) return false
        }
        val b = previewBuilder ?: return false
        runCatching {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            sess.capture(b.build(), previewCallback, h)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        }.onFailure { return false }
        val lockDeadline = System.currentTimeMillis() + 850L
        delay(50)
        while (System.currentTimeMillis() < lockDeadline) {
            val s = lastAfState
            if (s == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || s == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED) {
                break
            }
            delay(25)
        }
        return true
    }

    /** Standard AE precapture metering sequence so flash exposures are correct. */
    private suspend fun runPrecapture(sess: CameraCaptureSession, h: Handler) {
        val b = previewBuilder ?: return
        runCatching {
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            sess.capture(b.build(), previewCallback, h)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
        }
        val deadline = System.currentTimeMillis() + 1000
        delay(100)
        while (System.currentTimeMillis() < deadline) {
            val s = lastAeState
            if (s == CaptureResult.CONTROL_AE_STATE_CONVERGED || s == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED ||
                s == CaptureResult.CONTROL_AE_STATE_LOCKED
            ) break
            delay(33)
        }
    }

    private fun exifOrientation(degrees: Int) = when (degrees) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    override fun setZoomRatio(ratio: Float) {
        zoom = ratio
        // A pinch or slider drag reports up to 120 changes per second. Submitting a new repeating
        // request for each floods the camera service and makes the preview hitch, so send the
        // latest value at most once per frame.
        val h = handler ?: return
        if (zoomQueued.compareAndSet(false, true)) h.postAtTime(applyZoomTask, lastZoomRequestMs + ZOOM_INTERVAL_MS)
    }

    private val applyZoomTask = Runnable {
        zoomQueued.set(false)
        lastZoomRequestMs = SystemClock.uptimeMillis()
        refreshRepeating()
    }

    override fun focusAndMeter(bufferX: Float, bufferY: Float, lock: Boolean) {
        val h = handler ?: return
        h.post {
            val ch = chars ?: return@post
            val sess = session ?: return@post
            val b = previewBuilder ?: return@post
            val active = ch.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return@post

            autoCancelRunnable?.let { h.removeCallbacks(it) }
            pendingLockRunnable?.let { h.removeCallbacks(it) }
            autoCancelRunnable = null
            pendingLockRunnable = null
            aeAfLocked = false
            evRelockTemporarilyUnlocked = false

            val rect = CameraMath.computeMeteringRect(
                activeW = active.width(),
                activeH = active.height(),
                bufferX = bufferX,
                bufferY = bufferY,
                zoomRatio = zoom,
                boxFraction = 0.08f,
            )
            meteringRegion = MeteringRectangle(
                rect[0], rect[1], rect[2], rect[3], MeteringRectangle.METERING_WEIGHT_MAX - 1,
            )
            runCatching {
                applyCommon(b, still = false)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
                captureTriggerInternal(sess, b, h)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                setRepeatingInternal(sess, b, h)
            }

            if (lock) {
                val lockTask = Runnable {
                    aeAfLocked = true
                    refreshRepeating()
                }
                pendingLockRunnable = lockTask
                h.postDelayed(lockTask, 380)
            } else {
                val cancelTask = Runnable {
                    if (aeAfLocked) return@Runnable
                    clearMeteringAndUnlockInternal(b, h)
                }
                autoCancelRunnable = cancelTask
                h.postDelayed(cancelTask, 6000)
            }
        }
    }

    override fun setAeAfLock(locked: Boolean) {
        val h = handler ?: return
        h.post {
            val b = previewBuilder ?: return@post
            autoCancelRunnable?.let { h.removeCallbacks(it) }
            pendingLockRunnable?.let { h.removeCallbacks(it) }
            autoCancelRunnable = null
            pendingLockRunnable = null
            evRelockTemporarilyUnlocked = false
            if (locked) {
                aeAfLocked = true
                refreshRepeating()
            } else {
                clearMeteringAndUnlockInternal(b, h)
            }
        }
    }

    override fun cancelFocusAndMeter() {
        setAeAfLock(false)
    }

    private fun clearMeteringAndUnlockInternal(b: CaptureRequest.Builder, h: Handler) {
        aeAfLocked = false
        evRelockTemporarilyUnlocked = false
        meteringRegion = null
        runCatching {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session?.let { captureTriggerInternal(it, b, h) }
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
        }
        refreshRepeating()
    }

    override fun setFlashMode(mode: FlashMode) {
        flash = mode
        handler?.post { refreshRepeating() }
    }

    override fun setManualSettings(settings: ManualSettings) {
        val evChanged = settings.evIndex != manual.evIndex
        manual = settings
        val h = handler ?: return
        h.post {
            if (aeAfLocked && evChanged) {
                pendingLockRunnable?.let { h.removeCallbacks(it) }
                evRelockTemporarilyUnlocked = true
                refreshRepeating()
                val relock = Runnable {
                    evRelockTemporarilyUnlocked = false
                    if (aeAfLocked) refreshRepeating()
                }
                pendingLockRunnable = relock
                h.postDelayed(relock, 420)
            } else {
                refreshRepeating()
            }
        }
    }

    override fun setDisplayRotation(surfaceRotation: Int) {
        displayRotation = surfaceRotation
        pushStreamTransform()
    }

    companion object {
        private const val ZOOM_INTERVAL_MS = 16L
        private val IDENTITY_TRANSFORM = ColorSpaceTransform(
            intArrayOf(1, 1, 0, 1, 0, 1, 0, 1, 1, 1, 0, 1, 0, 1, 0, 1, 1, 1),
        )
    }
}
