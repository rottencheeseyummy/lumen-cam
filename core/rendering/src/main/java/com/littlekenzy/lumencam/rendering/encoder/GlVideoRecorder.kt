package com.littlekenzy.lumencam.rendering.encoder

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.littlekenzy.lumencam.domain.camera.RecordingSpec
import com.littlekenzy.lumencam.domain.camera.RecordingState
import com.littlekenzy.lumencam.domain.camera.VideoRecorder
import com.littlekenzy.lumencam.rendering.pipeline.CameraRenderer
import com.littlekenzy.lumencam.rendering.pipeline.RenderSink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Records the GPU output of [CameraRenderer] – filters, curves, portrait blur and gyro
 * EIS are therefore baked into the video, identical to what the viewfinder shows.
 *
 * Slow motion and time-lapse are implemented by re-timing presentation timestamps:
 *  - slow motion: frames captured at 60/120 fps are written with timestamps stretched by
 *    1/speed, so they play back at 30 fps → 2×/4× slower (audio disabled).
 *  - time-lapse: timestamps are compressed by `speed` and frames are decimated to keep a
 *    30 fps output (audio disabled).
 */
class GlVideoRecorder(
    private val context: Context,
    private val renderer: CameraRenderer,
) : VideoRecorder {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    override val state: StateFlow<RecordingState> = _state.asStateFlow()

    private var session: Session? = null

    private class Session(
        val spec: RecordingSpec,
        val muxer: MuxerSink,
        val video: SurfaceVideoEncoder,
        val audio: AudioEncoder?,
        val clock: RecordingClock,
        val sink: RenderSink,
        val ticker: Job,
    )

    override suspend fun start(spec: RecordingSpec) = withContext(Dispatchers.IO) {
        check(session == null) { "Already recording" }
        val canAudio = spec.recordAudio && spec.speed == 1f &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val clock = RecordingClock()
        // Create the mic encoder first: if it fails we fall back to a silent, single-track file.
        val audio = if (canAudio) {
            runCatching { AudioEncoder(clock) }
                .onFailure { Log.w("GlVideoRecorder", "audio unavailable, recording silent", it) }
                .getOrNull()
        } else null
        val muxer = MuxerSink(spec.output.absolutePath, if (audio != null) 2 else 1, spec.orientationHint)
        var videoTrack = -1
        val outputFps = if (spec.speed == 1f) spec.captureFps else 30
        val video = try {
            createEncoderWithFallback(spec, outputFps,
                onFormat = { videoTrack = muxer.addTrack(it) },
                onSample = { buf, info -> muxer.write(videoTrack, buf, info) },
            )
        } catch (t: Throwable) {
            audio?.stop()
            muxer.release()
            spec.output.delete()
            throw t
        }

        val minFrameIntervalNs = 1_000_000_000L / outputFps
        var lastOutPts = -1L
        var baseSensorTs = -1L
        var lastSensorTs = -1L
        var sensorPausedNs = 0L
        var wasPaused = false
        val sink = RenderSink(video.inputSurface, video.width, video.height) { frameTs, _ ->
            val wallElapsed = clock.elapsedNs()
            if (wallElapsed < 0) {
                wasPaused = true
                return@RenderSink null
            }
            // Prefer hardware camera sensor timestamps for rock-steady frame pacing (immune to
            // GL render jitter), while staying anchored to RecordingClock for A/V sync & pauses.
            val rawElapsed = if (frameTs > 0L) {
                if (baseSensorTs < 0L) {
                    baseSensorTs = frameTs - wallElapsed
                    lastSensorTs = frameTs
                    wallElapsed
                } else {
                    if (wasPaused && lastSensorTs > 0L) {
                        val gap = frameTs - lastSensorTs
                        if (gap > minFrameIntervalNs) sensorPausedNs += (gap - minFrameIntervalNs)
                        wasPaused = false
                    }
                    val dt = frameTs - lastSensorTs
                    if (dt <= 0L || dt > 500_000_000L) {
                        // Sensor clock jumped or stalled: re-anchor cleanly to wall clock.
                        baseSensorTs = frameTs - wallElapsed - sensorPausedNs
                        lastSensorTs = frameTs
                        wallElapsed
                    } else {
                        lastSensorTs = frameTs
                        val sensorElapsed = frameTs - baseSensorTs - sensorPausedNs
                        // Gently prevent long-term drift vs audio RecordingClock (> 40 ms).
                        if (kotlin.math.abs(sensorElapsed - wallElapsed) > 40_000_000L) {
                            baseSensorTs += (sensorElapsed - wallElapsed) / 4L
                            frameTs - baseSensorTs - sensorPausedNs
                        } else {
                            sensorElapsed
                        }
                    }
                }
            } else {
                wasPaused = false
                wallElapsed
            }
            if (rawElapsed < 0L) return@RenderSink null
            val out = (rawElapsed / spec.speed.toDouble()).toLong()
            if (spec.speed > 1f && lastOutPts >= 0 && out - lastOutPts < minFrameIntervalNs) return@RenderSink null
            if (out <= lastOutPts) return@RenderSink null
            lastOutPts = out
            out
        }

        audio?.start(muxer)
        renderer.addSink(sink)
        val ticker = scope.launch {
            var lastSec = -1L
            var lastPaused = false
            while (isActive) {
                val ms = clock.elapsedMsForUi()
                val sec = ms / 1000L
                val paused = clock.paused
                if (sec != lastSec || paused != lastPaused) {
                    lastSec = sec
                    lastPaused = paused
                    _state.value = RecordingState.Recording(ms, paused)
                }
                delay(250)
            }
        }
        session = Session(spec, muxer, video, audio, clock, sink, ticker)
        _state.value = RecordingState.Recording(0)
    }

    private fun createEncoderWithFallback(
        spec: RecordingSpec,
        fps: Int,
        onFormat: (android.media.MediaFormat) -> Unit,
        onSample: (java.nio.ByteBuffer, android.media.MediaCodec.BufferInfo) -> Unit,
    ): SurfaceVideoEncoder {
        val candidates = listOf(1f, 1920f / maxOf(spec.width, spec.height), 1280f / maxOf(spec.width, spec.height))
            .filter { it <= 1f }
            .distinct()
        var last: Throwable? = null
        for (scale in candidates) {
            val w = SurfaceVideoEncoder.align16((spec.width * scale).toInt())
            val h = SurfaceVideoEncoder.align16((spec.height * scale).toInt())
            try {
                return SurfaceVideoEncoder(w, h, (spec.bitrate * scale * scale).toInt().coerceAtLeast(2_000_000), fps, 1, spec.preferHevc, onFormat, onSample)
            } catch (t: Throwable) {
                Log.w("GlVideoRecorder", "encoder ${w}x$h failed, trying smaller", t)
                last = t
            }
        }
        throw IllegalStateException("No video encoder could be configured", last)
    }

    override suspend fun stop(): File? = withContext(Dispatchers.IO) {
        val s = session ?: return@withContext null
        session = null
        s.ticker.cancel()
        // Freeze the clock first: audio stops producing samples at the same instant the
        // last video frame is drawn, so both tracks end together.
        s.clock.pause()
        renderer.removeSink(s.sink)
        s.audio?.stop()
        s.video.finish(timeoutMs = 5000)
        val written = s.muxer.samplesWritten
        s.muxer.release()
        _state.value = RecordingState.Idle
        if (written > 0 && s.spec.output.length() > 0) s.spec.output else {
            s.spec.output.delete()
            null
        }
    }

    override fun pause() {
        session?.clock?.pause()
    }

    override fun resume() {
        session?.clock?.resume()
    }
}
