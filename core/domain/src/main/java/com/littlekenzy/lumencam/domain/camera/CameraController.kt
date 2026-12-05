package com.littlekenzy.lumencam.domain.camera

import android.view.Surface
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.LensFacing
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.PhotoRequest
import com.littlekenzy.lumencam.domain.model.SessionConfig
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Backend-agnostic camera contract.
 *
 * The UI/ViewModel never touches CameraX or Camera2 directly. Two implementations exist:
 *  - `CameraXController` (default): broadest device compatibility, CameraX Extensions
 *    (HDR / Night / Bokeh) and manual control through Camera2Interop.
 *  - `Camera2Controller`: swapped in for Pro + RAW (DNG) on devices that advertise the
 *    RAW / MANUAL_SENSOR capabilities. Gives per-frame request control.
 *
 * Both render their preview into a [PreviewTarget] that is owned by the GPU pipeline, so
 * filters, liquid glass, EIS and recording work identically regardless of backend.
 */
interface CameraController {
    val backend: CameraBackend
    val state: StateFlow<CameraSessionState>

    /** Live auto-exposure/focus metadata from capture results (for the Pro HUD). */
    val exposureInfo: StateFlow<ExposureInfo?>

    /** Opens (or reconfigures) the camera and streams into [target]. Idempotent. */
    suspend fun start(config: SessionConfig, target: PreviewTarget)

    /** Releases the camera device. Safe to call repeatedly (lifecycle ON_STOP). */
    suspend fun stop()

    /** Captures a still. Throws [CameraOperationException] with a user-readable message on failure. */
    suspend fun capturePhoto(request: PhotoRequest): CapturedPhoto

    fun setZoomRatio(ratio: Float)

    /**
     * Tap-to-focus/meter. Coordinates are normalised *buffer* coordinates (0..1, top-left).
     * When [lock] is true, AE/AF stays locked on this point instead of auto-cancelling.
     */
    fun focusAndMeter(bufferX: Float, bufferY: Float, lock: Boolean = false)

    /** Locks or unlocks current exposure & focus (AE/AF Lock). */
    fun setAeAfLock(locked: Boolean) = Unit

    /** Cancels any active tap focus/metering and returns to continuous auto exposure/focus. */
    fun cancelFocusAndMeter() = Unit

    fun setFlashMode(mode: FlashMode)

    fun setManualSettings(settings: ManualSettings)

    /** Display rotation (android.view.Surface.ROTATION_*) used for preview orientation. */
    fun setDisplayRotation(surfaceRotation: Int)
}

/** Builds controllers on demand so the active backend can be swapped at runtime. */
interface CameraControllerFactory {
    fun create(backend: CameraBackend): CameraController
    fun isBackendAvailable(backend: CameraBackend, cameraId: String): Boolean
}

sealed interface CameraSessionState {
    data object Idle : CameraSessionState
    data object Opening : CameraSessionState
    data class Ready(
        val cameraId: String,
        val backend: CameraBackend,
        /** CameraX extension in use (e.g. "HDR", "NIGHT", "BOKEH") or null. */
        val activeExtension: String? = null,
        val previewWidth: Int = 0,
        val previewHeight: Int = 0,
        val maxFps: Int = 30,
    ) : CameraSessionState

    data class Error(val message: String, val recoverable: Boolean = true) : CameraSessionState
}

data class ExposureInfo(
    val iso: Int?,
    val exposureTimeNs: Long?,
    val focusDistanceDiopters: Float?,
    val afLocked: Boolean = false,
    /** SENSOR_ROLLING_SHUTTER_SKEW: time between the first and last sensor row readout (ns). */
    val rollingShutterSkewNs: Long? = null,
)

/**
 * A captured still before post-processing. [jpegFile] carries the camera's EXIF
 * (including orientation). [rawFile] is a DNG written via DngCreator, when requested.
 */
data class CapturedPhoto(
    val jpegFile: File,
    val rawFile: File?,
    val timestampMs: Long,
    val facing: LensFacing,
)

class CameraOperationException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * The GPU preview pipeline as seen by camera backends.
 */
interface PreviewTarget {
    /** Creates a fresh external-OES SurfaceTexture input with the given buffer size. */
    suspend fun acquireInput(width: Int, height: Int): PreviewInput

    /** Releases an input once the camera no longer produces into it. */
    fun releaseInput(input: PreviewInput)

    /**
     * Rotation (clockwise, degrees) needed to bring the sensor buffer upright for the
     * current display rotation, and whether the image must be mirrored (front camera).
     */
    fun setStreamTransform(rotationDegrees: Int, mirrored: Boolean)

    /** Maps normalised view coordinates to normalised buffer coordinates (both top-left origin). */
    fun viewToBuffer(viewX: Float, viewY: Float): Pair<Float, Float>
}

class PreviewInput(val id: Long, val surface: Surface, val width: Int, val height: Int)
