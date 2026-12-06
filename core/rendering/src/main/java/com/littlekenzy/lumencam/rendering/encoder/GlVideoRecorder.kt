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
        var muxer: MuxerSink? = null
        var videoTrack = -1
        val outputFps = if (spec.speed == 1f) spec.captureFps else 30
        val (video, rotated90) = try {
            createEncoderWithFallback(
                spec = spec,
                fps = outputFps,
                onFormat = { fmt ->
                    val m = checkNotNull(muxer) { "Muxer not initialized before format callback" }
                    videoTrack = m.addTrack(fmt)
                },
                onSample = { buf, info -> muxer?.write(videoTrack, buf, info) },
            )
        } catch (t: Throwable) {
            audio?.stop()
            spec.output.delete()
            throw t
        }
        val effectiveOrientation = if (rotated90) (spec.orientationHint + 90) % 360 else spec.orientationHint
        val activeMuxer = try {
            MuxerSink(spec.output.absolutePath, if (audio != null) 2 else 1, effectiveOrientation)
        } catch (t: Throwable) {
            video.finish(timeoutMs = 1000)
            audio?.stop()
            spec.output.delete()
            throw t
        }
        muxer = activeMuxer

        val useCfrPacer = spec.speed == 1f && outputFps > 0
        val pacer = if (useCfrPacer) ConstantFpsPacer(outputFps) else null
        val minFrameIntervalNs = 1_000_000_000L / outputFps
        var lastOutPts = -1L
        var baseSensorTs = -1L
        var lastSensorTs = -1L
        var sensorPausedNs = 0L
        var wasPaused = false
        val sink = RenderSink(
            surface = video.inputSurface,
            width = video.width,
            height = video.height,
            rotate90 = rotated90,
            forcedCfrFps = if (useCfrPacer) outputFps else 0,
            slotsFor = pacer?.let { p ->
                { frameTs, nowNs ->
                    val wallElapsed = clock.elapsedNs(nowNs)
                    if (wallElapsed < 0L) {
                        wasPaused = true
                        emptyList()
                    } else {
                        // Track exact hardware camera timestamp elapsed (immune to GL scheduling jitter)
                        // anchored cleanly to RecordingClock for perfect audio sync.
                        val elapsed = if (frameTs > 0L) {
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
                                    baseSensorTs = frameTs - wallElapsed - sensorPausedNs
                                    lastSensorTs = frameTs
                                    wallElapsed
                                } else {
                                    lastSensorTs = frameTs
                                    val sensorElapsed = frameTs - baseSensorTs - sensorPausedNs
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
                        p.onCameraFrame(elapsed)
                    }
                }
            },
        ) { frameTs, _ ->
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

        audio?.start(activeMuxer)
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
        session = Session(spec, activeMuxer, video, audio, clock, sink, ticker)
        _state.value = RecordingState.Recording(0)
    }

    private data class EncoderAttempt(
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val hevc: Boolean,
        val rotate90: Boolean,
    )

    private fun createEncoderWithFallback(
        spec: RecordingSpec,
        fps: Int,
        onFormat: (android.media.MediaFormat) -> Unit,
        onSample: (java.nio.ByteBuffer, android.media.MediaCodec.BufferInfo) -> Unit,
    ): Pair<SurfaceVideoEncoder, Boolean> {
        val longEdge = maxOf(spec.width, spec.height)
        val isPortrait = spec.width < spec.height
        val scales = listOf(1f, 1920f / longEdge, 1280f / longEdge)
            .filter { it <= 1f }
            .distinct()

        val attempts = buildList {
            for (scale in scales) {
                val w = SurfaceVideoEncoder.align16((spec.width * scale).toInt())
                val h = SurfaceVideoEncoder.align16((spec.height * scale).toInt())
                val br = (spec.bitrate * scale * scale).toInt().coerceAtLeast(2_000_000)
                val isUhd = maxOf(w, h) > 1920
                add(EncoderAttempt(w, h, br, hevc = spec.preferHevc, rotate90 = false))
                if (isUhd && !spec.preferHevc) {
                    // Many mobile SoCs support 4K/4K60 in HEVC when H.264 refuses.
                    add(EncoderAttempt(w, h, br, hevc = true, rotate90 = false))
                }
                if (isPortrait && isUhd) {
                    // Many Snapdragon/MediaTek/Exynos encoders accept landscape 3840x2160
                    // while rejecting portrait 2160x3840; encode rotated + set MP4 orientationHint.
                    add(EncoderAttempt(h, w, br, hevc = spec.preferHevc, rotate90 = true))
                    if (!spec.preferHevc) {
                        add(EncoderAttempt(h, w, br, hevc = true, rotate90 = true))
                    }
                }
            }
        }

        var last: Throwable? = null
        for (a in attempts) {
            try {
                val enc = SurfaceVideoEncoder(
                    width = a.width,
                    height = a.height,
                    bitrate = a.bitrate,
                    frameRate = fps,
                    iFrameIntervalSec = 1,
                    preferHevc = a.hevc,
                    onFormat = onFormat,
                    onSample = onSample,
                    realtime = spec.speed == 1f,
                )
                return enc to a.rotate90
            } catch (t: Throwable) {
                Log.w("GlVideoRecorder", "encoder ${a.width}x${a.height} (hevc=${a.hevc}, rot90=${a.rotate90}) failed, trying next", t)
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
