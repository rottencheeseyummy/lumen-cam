package com.littlekenzy.lumencam.domain.camera

import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Records the GPU-processed preview stream (filters + EIS baked in) to an MP4.
 * Implemented by the rendering layer with MediaCodec + MediaMuxer.
 */
interface VideoRecorder {
    val state: StateFlow<RecordingState>

    /** Starts recording; throws if the encoder cannot be configured. */
    suspend fun start(spec: RecordingSpec)

    /** Stops and finalises the file. Returns the finished MP4 or null if nothing was written. */
    suspend fun stop(): File?

    fun pause()
    fun resume()
}

data class RecordingSpec(
    val output: File,
    val width: Int,
    val height: Int,
    val bitrate: Int,
    /** Frame rate the camera delivers. */
    val captureFps: Int,
    /**
     * Playback speed factor applied to timestamps:
     *  1  = normal video,
     *  <1 = slow motion (e.g. 0.25 = 4× slower),
     *  >1 = time-lapse (e.g. 30 = 30× faster, frames are decimated).
     */
    val speed: Float = 1f,
    val recordAudio: Boolean,
    /** Rotation hint written into the MP4 container (0/90/180/270). */
    val orientationHint: Int = 0,
    val preferHevc: Boolean = false,
)

sealed interface RecordingState {
    data object Idle : RecordingState
    data class Recording(val elapsedMs: Long, val paused: Boolean = false) : RecordingState
    data class Failed(val message: String) : RecordingState
}

/**
 * Keeps the Live Photo H.264 encoder warm while armed for instant, zero-latency motion capture.
 * By default (`preRollMs = 0L`), clips start strictly on shutter press (no pre-shutter motion).
 */
interface LivePhotoRecorder {
    val isArmed: StateFlow<Boolean>
    fun arm(width: Int, height: Int)

    /** Arms with a constant output frame rate (30 or 60 fps) matched to the camera's AE range. */
    fun arm(width: Int, height: Int, targetFps: Int) = arm(width, height)
    fun disarm()

    /**
     * Writes the captured motion clip to [output]. [orientationHint] is the clockwise rotation
     * written into the MP4. Returns the shutter presentation timestamp (µs) inside the clip,
     * or null if not armed / no frames.
     */
    suspend fun capture(
        output: File,
        orientationHint: Int,
        postRollMs: Long = 2_500L,
        preRollMs: Long = 0L,
    ): Long?
}
