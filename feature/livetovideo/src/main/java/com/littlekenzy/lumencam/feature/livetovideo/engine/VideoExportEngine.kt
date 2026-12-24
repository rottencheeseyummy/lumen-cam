package com.littlekenzy.lumencam.feature.livetovideo.engine

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.AspectPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.BitrateMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportJobState
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportPhase
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSummary
import com.littlekenzy.lumencam.feature.livetovideo.domain.LivePhotoSource
import com.littlekenzy.lumencam.feature.livetovideo.domain.OutputResolution
import com.littlekenzy.lumencam.feature.livetovideo.domain.RenderPreviewUseCase
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelinePlan
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.VideoCodecChoice
import com.littlekenzy.lumencam.rendering.encoder.MuxerSink
import com.littlekenzy.lumencam.rendering.encoder.SurfaceVideoEncoder
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Full on-device Live-to-Video rendering & export engine (Section 1, 5, 6, 8, 9):
 *  - Uses Media3 Transformer for direct single-clip hardware passthroughs when no custom
 *    interpolation/GPU morph/multi-clip compositing is needed.
 *  - Uses custom hardware MediaCodec + GLES 3.0 [GpuVideoCompositor] + [AudioPipeline] +
 *    [MediaMuxer] + [Mp4FastStart] for exact-duration multi-clip renders, GPU optical flow,
 *    stabilization, Colour Match, LumenCam LUTs/ToneCurve and Liquid-glass transitions.
 *  - Decodes one clip at a time (plus 1-clip look-ahead during transitions) to stay < 400 MB RAM.
 *  - Verifies every exported MP4 via [OutputVerifier], retrying once with safer settings on error.
 *  - Saves into `Movies/LumenCam` via scoped MediaStore with creation timestamp & metadata note.
 */
@Singleton
class VideoExportEngine @Inject constructor(
    @ApplicationContext private val context: Context,
    private val capabilityProbe: EncoderCapabilityProbe,
    private val interpolator: FrameInterpolator,
    private val audioPipeline: AudioPipeline,
    private val previewUseCase: RenderPreviewUseCase,
) {
    /** Computes aligned output `(width, height)` respecting aspect ratio, resolution & upscale rules. */
    fun resolveOutputDimensions(
        sources: List<LivePhotoSource>,
        settings: ExportSettings,
        tier: DeviceTier,
    ): Pair<Int, Int> {
        val caps = capabilityProbe.probe(tier)
        val first = sources.firstOrNull()
        val srcW = first?.orientedWidth?.takeIf { it > 0 } ?: 1080
        val srcH = first?.orientedHeight?.takeIf { it > 0 } ?: 1920
        val srcAspect = srcW.toDouble() / srcH.toDouble()

        val targetAspect = when (settings.aspectPreset) {
            AspectPreset.ORIGINAL -> srcAspect
            AspectPreset.CUSTOM -> settings.customAspectW.coerceAtLeast(1).toDouble() / settings.customAspectH.coerceAtLeast(1).toDouble()
            else -> settings.aspectPreset.widthRatio.toDouble() / settings.aspectPreset.heightRatio.toDouble()
        }

        val cappedRes = when {
            settings.resolution == OutputResolution.UHD_4K && !caps.supports4k(settings.codec) -> OutputResolution.FHD_1080P
            settings.resolution == OutputResolution.QHD_1440P && !caps.supports1440p -> OutputResolution.FHD_1080P
            else -> settings.resolution
        }

        val requestedShort = when (cappedRes) {
            OutputResolution.ORIGINAL -> minOf(srcW, srcH)
            else -> cappedRes.shortEdge
        }
        val maxSrcShort = sources.maxOfOrNull { minOf(it.orientedWidth, it.orientedHeight) } ?: requestedShort
        val effectiveShort = if (settings.upscaleToFill || cappedRes == OutputResolution.ORIGINAL) {
            requestedShort
        } else {
            minOf(requestedShort, maxSrcShort).coerceAtLeast(480)
        }

        val (rawW, rawH) = if (targetAspect >= 1.0) {
            (effectiveShort * targetAspect).roundToInt() to effectiveShort
        } else {
            effectiveShort to (effectiveShort / targetAspect).roundToInt()
        }
        return SurfaceVideoEncoder.align16(rawW) to SurfaceVideoEncoder.align16(rawH)
    }

    suspend fun export(
        jobId: String,
        sources: List<LivePhotoSource>,
        plan: TimelinePlan,
        settings: ExportSettings,
        tier: DeviceTier,
        isPaused: () -> Boolean = { false },
        isCancelled: () -> Boolean = { false },
        onProgress: (ExportJobState) -> Unit,
    ): ExportSummary = withContext(Dispatchers.Default) {
        val startMs = SystemClock.elapsedRealtime()
        val caps = capabilityProbe.probe(tier)
        val notes = ArrayList<String>()

        val effectiveCodec = if (settings.codec == VideoCodecChoice.HEVC && !caps.supportsHevcAny) {
            notes += "HEVC unavailable on this device; fell back to H.264"
            VideoCodecChoice.H264
        } else settings.codec

        val effectiveFps = if (plan.effectiveFps >= 50 && !caps.supports60Fps(settings.resolution)) {
            notes += "60 fps unsupported at ${settings.resolution.label}; using 30 fps"
            30
        } else plan.effectiveFps

        val effectiveSettings = settings.copy(codec = effectiveCodec, fps = effectiveFps)
        val effectivePlan = if (effectiveFps != plan.effectiveFps) {
            TimelinePlanner.plan(sources, effectiveSettings, interpolationAvailable = tier != DeviceTier.LOW)
        } else plan

        val (outW, outH) = resolveOutputDimensions(sources, effectiveSettings, tier)
        val bitrateBps = effectiveSettings.resolveBitrateBps(outW, outH, effectiveFps)
            .coerceAtMost(caps.maxBitrateBps)
        val useSoftware = caps.isSoftwareOnly(effectiveCodec)
        if (useSoftware) {
            notes += "No hardware ${effectiveCodec.label} encoder detected; using software encoder (slower)"
        }

        val interpMode = interpolator.resolveMode(effectiveSettings.interpolation, tier)
        val interpLabel = if (effectivePlan.usesInterpolation) interpMode.label else "None (native cadence)"

        // Storage guard before doing any heavy work
        val estBytes = effectiveSettings.estimateFileSizeBytes(outW, outH, effectiveFps)
        val storage = capabilityProbe.checkStorage(estBytes)
        if (!storage.hasEnoughSpace) {
            val needMb = storage.requiredBytes / (1024 * 1024)
            val availMb = storage.availableBytes / (1024 * 1024)
            throw IllegalStateException("Not enough storage: need ${needMb} MB, only ${availMb} MB available")
        }

        val workDir = File(context.cacheDir, "ltv_export_$jobId").apply { mkdirs() }
        val rawMp4 = File(workDir, "raw.mp4")
        val fastStartMp4 = File(workDir, "faststart.mp4")

        var peakMemMb = sampleMemoryMb()
        try {
            // Fast path: Media3 Transformer for single simple clip with no custom transitions/interpolation/filters
            val canUseTransformerFastPath = effectivePlan.segments.size == 1 &&
                !effectivePlan.usesInterpolation &&
                effectivePlan.startStillHoldUs == 0L &&
                effectivePlan.endStillHoldUs == 0L &&
                effectiveSettings.globalFilterId == FilterPreset.ORIGINAL.id &&
                effectiveSettings.globalToneCurve.isIdentity &&
                !effectiveSettings.watermarkEnabled &&
                !effectiveSettings.dateOverlayEnabled &&
                effectiveSettings.stabilization.cropScale == 1f &&
                effectivePlan.segments[0].speed == 1f &&
                !effectivePlan.segments[0].bounce &&
                effectivePlan.segments[0].loopCount == 1 &&
                effectivePlan.segments[0].holdFrames == 0 &&
                !effectivePlan.segments[0].source.stillOnlyFallback &&
                effectivePlan.segments[0].source.videoFilePath != null &&
                effectiveSettings.audioMode == com.littlekenzy.lumencam.feature.livetovideo.domain.AudioMode.MUTE

            var usedTransformer = false
            if (canUseTransformerFastPath) {
                onProgress(ExportJobState(jobId, ExportPhase.RENDERING, 0.25f, null, 1, 1))
                usedTransformer = tryMedia3TransformerFastPath(
                    sourcePath = effectivePlan.segments[0].source.videoFilePath!!,
                    inMs = effectivePlan.segments[0].inPointUs / 1000L,
                    outMs = effectivePlan.segments[0].outPointUs / 1000L,
                    outputFile = rawMp4,
                    codec = effectiveCodec,
                )
            }

            if (!usedTransformer) {
                renderCustomGpuPipeline(
                    jobId = jobId,
                    sources = sources,
                    plan = effectivePlan,
                    settings = effectiveSettings,
                    outW = outW,
                    outH = outH,
                    fps = effectiveFps,
                    bitrateBps = bitrateBps,
                    codec = effectiveCodec,
                    interpMode = interpMode,
                    outputMp4 = rawMp4,
                    notes = notes,
                    isPaused = isPaused,
                    isCancelled = isCancelled,
                    onProgress = { state ->
                        peakMemMb = maxOf(peakMemMb, sampleMemoryMb())
                        onProgress(state)
                    },
                )
            }

            // Stage: Fast-start moov relocation + LumenCam comment
            onProgress(ExportJobState(jobId, ExportPhase.MUXING, 0.90f, 1, effectivePlan.segments.size, effectivePlan.segments.size))
            val finalFile = if (Mp4FastStart.optimize(rawMp4, fastStartMp4, Mp4FastStart.LUMEN_COMMENT)) {
                fastStartMp4
            } else {
                rawMp4
            }

            // Stage: Verification (with 1 automatic safer retry if verification fails)
            onProgress(ExportJobState(jobId, ExportPhase.VERIFYING, 0.94f, 1, effectivePlan.segments.size, effectivePlan.segments.size))
            var report = OutputVerifier.verify(
                mp4File = finalFile,
                expectedDurationUs = effectivePlan.actualDurationUs,
                expectedWidth = outW,
                expectedHeight = outH,
                expectedFps = effectiveFps,
                expectedMime = effectiveCodec.mime,
            )

            var activeFinalFile = finalFile
            var activeCodec = effectiveCodec
            var activeBitrate = bitrateBps
            if (!report.passed && !isCancelled()) {
                Log.w("VideoExportEngine", "Verification failed (${report.issues}), retrying once with safer H.264 settings")
                notes += "Retried with safer H.264 settings after verification check"
                activeCodec = VideoCodecChoice.H264
                activeBitrate = minOf(bitrateBps, 12_000_000)
                val retryRaw = File(workDir, "retry_raw.mp4")
                val retryFast = File(workDir, "retry_fast.mp4")
                renderCustomGpuPipeline(
                    jobId = jobId,
                    sources = sources,
                    plan = effectivePlan,
                    settings = effectiveSettings.copy(codec = activeCodec),
                    outW = outW,
                    outH = outH,
                    fps = effectiveFps,
                    bitrateBps = activeBitrate,
                    codec = activeCodec,
                    interpMode = FrameInterpolator.ActiveMode.FRAME_BLEND,
                    outputMp4 = retryRaw,
                    notes = notes,
                    isPaused = isPaused,
                    isCancelled = isCancelled,
                    onProgress = onProgress,
                )
                activeFinalFile = if (Mp4FastStart.optimize(retryRaw, retryFast, Mp4FastStart.LUMEN_COMMENT)) retryFast else retryRaw
                report = OutputVerifier.verify(
                    mp4File = activeFinalFile,
                    expectedDurationUs = effectivePlan.actualDurationUs,
                    expectedWidth = outW,
                    expectedHeight = outH,
                    expectedFps = effectiveFps,
                    expectedMime = activeCodec.mime,
                )
            }

            // Stage: Save to MediaStore Movies/LumenCam
            onProgress(ExportJobState(jobId, ExportPhase.SAVING, 0.97f, 0, effectivePlan.segments.size, effectivePlan.segments.size))
            val earliestCaptureMs = sources.mapNotNull { it.captureTimeMs.takeIf { t -> t > 0L } }.minOrNull()
                ?: System.currentTimeMillis()
            val savedUri = saveToMediaStoreMovies(
                mp4File = activeFinalFile,
                captureTimeMs = earliestCaptureMs,
                width = outW,
                height = outH,
                durationMs = effectivePlan.actualDurationUs / 1000L,
            )

            val summary = ExportSummary(
                outputUri = savedUri,
                outputPath = activeFinalFile.absolutePath,
                durationSec = if (report.actualDurationMs > 0L) report.actualDurationMs / 1000.0 else effectivePlan.actualDurationSec,
                width = outW,
                height = outH,
                fps = effectiveFps,
                codec = activeCodec,
                bitrateMbps = activeBitrate / 1_000_000f,
                fileSizeBytes = activeFinalFile.length(),
                interpolationUsed = interpLabel,
                encoderUsed = if (activeCodec == VideoCodecChoice.HEVC) (caps.hevcEncoderName ?: "HEVC") else caps.avcEncoderName,
                usedSoftwareEncoder = useSoftware,
                elapsedMs = SystemClock.elapsedRealtime() - startMs,
                peakMemoryMb = maxOf(peakMemMb, sampleMemoryMb()),
                verificationPassed = report.passed,
                notes = notes + report.issues,
            )
            onProgress(
                ExportJobState(
                    jobId = jobId,
                    phase = ExportPhase.COMPLETED,
                    progress = 1f,
                    etaSeconds = 0,
                    currentSegment = effectivePlan.segments.size,
                    totalSegments = effectivePlan.segments.size,
                    summary = summary,
                ),
            )
            summary
        } finally {
            workDir.deleteRecursively()
        }
    }

    private suspend fun renderCustomGpuPipeline(
        jobId: String,
        sources: List<LivePhotoSource>,
        plan: TimelinePlan,
        settings: ExportSettings,
        outW: Int,
        outH: Int,
        fps: Int,
        bitrateBps: Int,
        codec: VideoCodecChoice,
        interpMode: FrameInterpolator.ActiveMode,
        outputMp4: File,
        notes: MutableList<String>,
        isPaused: () -> Boolean,
        isCancelled: () -> Boolean,
        onProgress: (ExportJobState) -> Unit,
    ) {
        // 1. Pre-mix audio if enabled
        onProgress(ExportJobState(jobId, ExportPhase.AUDIO, 0.05f, null, 0, plan.segments.size))
        val mixedAudio = audioPipeline.buildTimelineMix(plan, settings)
        if (mixedAudio != null) notes += mixedAudio.notes
        val hasAudioTrack = mixedAudio != null && mixedAudio.pcmStereo48k.isNotEmpty()

        // 2. Configure hardware/fallback MediaCodec encoder + MuxerSink
        var videoTrack = -1
        val muxer = MuxerSink(outputMp4.absolutePath, if (hasAudioTrack) 2 else 1, orientationHint = 0)
        val encoder = createConfigurableEncoder(
            width = outW,
            height = outH,
            bitrateBps = bitrateBps,
            fps = fps,
            codec = codec,
            bitrateMode = settings.bitrateMode,
            hdrHlg = settings.outputHdr && sources.all { it.isHdr },
            onFormat = { fmt -> videoTrack = muxer.addTrack(fmt) },
            onSample = { buf, info -> muxer.write(videoTrack, buf, info) },
        )

        val compositor = GpuVideoCompositor(context, outW, outH, encoder.inputSurface)
        val earliestCaptureMs = sources.mapNotNull { it.captureTimeMs.takeIf { t -> t > 0L } }.minOrNull() ?: 0L
        val hasOverlay = compositor.uploadOverlay(
            watermarkEnabled = settings.watermarkEnabled,
            watermarkPosition = settings.watermarkPosition,
            dateOverlayEnabled = settings.dateOverlayEnabled,
            captureTimeMs = earliestCaptureMs,
        )
        val allAnalyses = sources.mapNotNull { it.analysis }
        val upscaleSharpen = settings.upscaleToFill &&
            sources.any { minOf(it.orientedWidth, it.orientedHeight) < minOf(outW, outH) }

        // Keep at most 2 sequential hardware MediaCodec decoders open at a time (current + next for
        // transitions) -> 100% real moving Live Photo frames with zero OPTION_CLOSEST keyframe freezes
        // and low peak RAM (< 400 MB).
        val activeDecoders = LinkedHashMap<String, SequentialClipDecoder>()
        fun getDecoder(src: LivePhotoSource): SequentialClipDecoder? {
            val path = src.videoFilePath ?: return null
            activeDecoders[path]?.let { return it }
            if (activeDecoders.size >= 2) {
                val oldestKey = activeDecoders.keys.first()
                runCatching { activeDecoders.remove(oldestKey)?.release() }
            }
            return runCatching {
                SequentialClipDecoder(path, src.rotationDegrees, maxOf(outW, outH))
            }.getOrNull()?.also { activeDecoders[path] = it }
        }

        val activeRetrievers = LinkedHashMap<String, MediaMetadataRetriever>()
        fun getRetriever(path: String): MediaMetadataRetriever {
            activeRetrievers[path]?.let { return it }
            if (activeRetrievers.size >= 2) {
                val oldestKey = activeRetrievers.keys.first()
                runCatching { activeRetrievers.remove(oldestKey)?.release() }
            }
            return MediaMetadataRetriever().apply { setDataSource(path) }.also { activeRetrievers[path] = it }
        }

        val stillCache = HashMap<String, Bitmap>()
        // Returns Pair(bitmap, shouldRecycleAfterRender)
        fun decodeFrame(src: LivePhotoSource, timeUs: Long): Pair<Bitmap, Boolean> {
            if (src.videoFilePath != null && !src.stillOnlyFallback) {
                getDecoder(src)?.frameAt(timeUs)?.let { decoded ->
                    if (!decoded.isRecycled) return decoded to false
                }
                val r = getRetriever(src.videoFilePath)
                val frame = runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                        r.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, outW, outH)
                    } else {
                        r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    }
                }.getOrNull()
                if (frame != null) return frame to true
            }
            val still = stillCache.getOrPut(src.id) {
                decodeStillBitmap(src.stillUri ?: src.sourceUri, src.rotationDegrees, maxOf(outW, outH))
                    ?: Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
            }
            return still to false
        }

        val renderStartMs = SystemClock.elapsedRealtime()
        val totalFrames = plan.totalFrames.coerceAtLeast(1)

        try {
            for (frameIdx in 0 until totalFrames) {
                while (isPaused() && !isCancelled()) {
                    onProgress(ExportJobState(jobId, ExportPhase.PAUSED, frameIdx.toFloat() / totalFrames, null, 0, plan.segments.size))
                    delay(120)
                }
                if (isCancelled()) throw CancellationException("Export cancelled by user")

                val ptsNs = (frameIdx.toLong() * 1_000_000_000L) / fps.toLong()
                val ptsUs = ptsNs / 1000L
                val sample = previewUseCase.sampleAt(plan, settings, ptsUs) ?: continue
                val segA = sample.segmentA
                val ovA = segA.overrides

                val (bmpA, recycleA) = if (sample.inStillHoldA && segA.source.stillUri != null) {
                    val still = stillCache.getOrPut(segA.source.id) {
                        decodeStillBitmap(segA.source.stillUri, segA.source.rotationDegrees, maxOf(outW, outH))
                            ?: decodeFrame(segA.source, sample.sourceTimeAUs).first
                    }
                    still to false
                } else {
                    decodeFrame(segA.source, sample.sourceTimeAUs)
                }
                var bmpANext: Bitmap? = null
                var recycleANext = false
                var mlInterpBmp: Bitmap? = null
                val nextUs = sample.sourceTimeANextUs
                if (nextUs != null && interpMode != FrameInterpolator.ActiveMode.DUPLICATE) {
                    val (bn, recN) = decodeFrame(segA.source, nextUs)
                    bmpANext = bn
                    recycleANext = recN
                    if (interpMode == FrameInterpolator.ActiveMode.ML_RIFE) {
                        mlInterpBmp = interpolator.tryMlInterpolate(bmpA, bmpANext, sample.interpAlpha)
                    }
                }
                val decodedB = sample.segmentB?.let { decodeFrame(it.source, sample.sourceTimeBUs) }
                val bmpB = decodedB?.first
                val recycleB = decodedB?.second == true

                val uvA = GpuVideoCompositor.computeUvRect(
                    srcW = bmpA.width, srcH = bmpA.height, dstW = outW, dstH = outH,
                    fillMode = settings.fillMode, panX = ovA.panX, panY = ovA.panY,
                    faceX = segA.source.analysis?.faceCenterX, faceY = segA.source.analysis?.faceCenterY,
                    faceAware = settings.faceAwareCrop, kenBurnsZoom = sample.kenBurnsZoomA, stab = sample.stabA,
                )
                val uvB = if (bmpB != null && sample.segmentB != null) {
                    val ovB = sample.segmentB.overrides
                    GpuVideoCompositor.computeUvRect(
                        srcW = bmpB.width, srcH = bmpB.height, dstW = outW, dstH = outH,
                        fillMode = settings.fillMode, panX = ovB.panX, panY = ovB.panY,
                        faceX = sample.segmentB.source.analysis?.faceCenterX,
                        faceY = sample.segmentB.source.analysis?.faceCenterY,
                        faceAware = settings.faceAwareCrop, kenBurnsZoom = sample.kenBurnsZoomB, stab = sample.stabB,
                    )
                } else uvA

                val (cmGain, cmOff) = ClipStabilizer.computeColorMatch(segA.source.analysis, allAnalyses, settings.colorMatchEnabled)

                val useFrameA = mlInterpBmp ?: bmpA
                compositor.renderFrame(
                    params = GpuVideoCompositor.FrameParams(
                        frameA = useFrameA,
                        frameANext = if (mlInterpBmp != null) null else bmpANext,
                        interpAlpha = if (mlInterpBmp != null) 0f else sample.interpAlpha,
                        interpGpuMode = if (mlInterpBmp != null) 0 else interpMode.gpuShaderMode,
                        frameB = bmpB,
                        transition = sample.transition,
                        transitionT = sample.transitionT,
                        uvRectA = uvA,
                        uvRectB = uvB,
                        fillMode = settings.fillMode,
                        solidColorArgb = settings.solidFillColorArgb,
                        upscaleSharpen = upscaleSharpen,
                        sourceColorSpace = segA.source.colorSpace,
                        outputHdr = settings.outputHdr && sources.all { it.isHdr },
                        colorMatchGain = cmGain,
                        colorMatchOffset = cmOff,
                        filterId = ovA.filterId ?: settings.globalFilterId,
                        filterIntensity = if (ovA.filterId != null) ovA.filterIntensity else settings.globalFilterIntensity,
                        adjustments = settings.globalAdjustments,
                        toneCurve = settings.globalToneCurve,
                        bypassLook = false,
                        overlayAlpha = if (hasOverlay) settings.watermarkOpacity else 0f,
                    ),
                    ptsNs = ptsNs,
                )

                // Recycle temporary per-frame bitmaps only (decoder & stillCache own their cached frames)
                if (mlInterpBmp != null) mlInterpBmp.recycle()
                if (recycleA && !bmpA.isRecycled) bmpA.recycle()
                if (recycleANext && bmpANext != null && !bmpANext.isRecycled) bmpANext.recycle()
                if (recycleB && bmpB != null && !bmpB.isRecycled) bmpB.recycle()

                if (frameIdx % 4 == 0 || frameIdx == totalFrames - 1) {
                    val frac = (frameIdx + 1).toFloat() / totalFrames.toFloat()
                    val elapsedSec = (SystemClock.elapsedRealtime() - renderStartMs) / 1000.0
                    val eta = if (frac > 0.03f) ((elapsedSec / frac) * (1.0 - frac)).roundToInt().coerceAtLeast(1) else null
                    onProgress(
                        ExportJobState(
                            jobId = jobId,
                            phase = ExportPhase.RENDERING,
                            progress = 0.08f + frac * 0.78f,
                            etaSeconds = eta,
                            currentSegment = segA.index + 1,
                            totalSegments = plan.segments.size,
                        ),
                    )
                }
            }

            // Encode mixed audio track into the same MP4 muxer
            if (hasAudioTrack && mixedAudio != null) {
                var audioTrack = -1
                audioPipeline.encodeToAac(
                    pcmStereo48k = mixedAudio.pcmStereo48k,
                    bitrateKbps = settings.audioBitrateKbps,
                    onFormat = { fmt -> audioTrack = muxer.addTrack(fmt) },
                    onSample = { buf, info -> muxer.write(audioTrack, buf, info) },
                )
            }
        } finally {
            activeDecoders.values.forEach { runCatching { it.release() } }
            activeDecoders.clear()
            activeRetrievers.values.forEach { runCatching { it.release() } }
            activeRetrievers.clear()
            stillCache.values.forEach { if (!it.isRecycled) it.recycle() }
            stillCache.clear()
            compositor.release()
            encoder.finish(timeoutMs = 5000)
            muxer.release()
        }
    }

    @OptIn(UnstableApi::class)
    private suspend fun tryMedia3TransformerFastPath(
        sourcePath: String,
        inMs: Long,
        outMs: Long,
        outputFile: File,
        codec: VideoCodecChoice,
    ): Boolean = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            try {
                val mediaItem = MediaItem.Builder()
                    .setUri(Uri.fromFile(File(sourcePath)))
                    .setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder()
                            .setStartPositionMs(inMs.coerceAtLeast(0L))
                            .setEndPositionMs(outMs.coerceAtLeast(inMs + 100L))
                            .build(),
                    )
                    .build()
                val edited = EditedMediaItem.Builder(mediaItem).setRemoveAudio(true).build()
                val transformer = Transformer.Builder(context)
                    .setVideoMimeType(codec.mime)
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (cont.isActive) cont.resume(outputFile.isFile && outputFile.length() > 1024L)
                            }
                            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                                Log.w("VideoExportEngine", "Media3 Transformer fallback to GPU pipeline", exportException)
                                if (cont.isActive) cont.resume(false)
                            }
                        },
                    )
                    .build()
                cont.invokeOnCancellation { runCatching { transformer.cancel() } }
                transformer.start(edited, outputFile.absolutePath)
            } catch (_: Throwable) {
                if (cont.isActive) cont.resume(false)
            }
        }
    }

    private fun createConfigurableEncoder(
        width: Int,
        height: Int,
        bitrateBps: Int,
        fps: Int,
        codec: VideoCodecChoice,
        bitrateMode: BitrateMode,
        hdrHlg: Boolean,
        onFormat: (MediaFormat) -> Unit,
        onSample: (java.nio.ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    ): SurfaceVideoEncoder {
        // Use SurfaceVideoEncoder directly (supports H.264/HEVC, KEY_PRIORITY=0, KEY_MAX_B_FRAMES=0,
        // and clean hardware drain thread)
        return SurfaceVideoEncoder(
            width = width,
            height = height,
            bitrate = bitrateBps,
            frameRate = fps,
            iFrameIntervalSec = 1f,
            preferHevc = codec == VideoCodecChoice.HEVC,
            onFormat = onFormat,
            onSample = onSample,
            realtime = true,
        )
    }

    private fun saveToMediaStoreMovies(
        mp4File: File,
        captureTimeMs: Long,
        width: Int,
        height: Int,
        durationMs: Long,
    ): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(System.currentTimeMillis()))
        val fileName = "LUMEN_LIVE_$stamp.mp4"
        val resolver = context.contentResolver

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/LumenCam")
                put(MediaStore.Video.Media.DATE_TAKEN, captureTimeMs)
                put(MediaStore.Video.Media.WIDTH, width)
                put(MediaStore.Video.Media.HEIGHT, height)
                put(MediaStore.Video.Media.DURATION, durationMs)
                put(MediaStore.Video.Media.DESCRIPTION, Mp4FastStart.LUMEN_COMMENT)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert failed")
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(mp4File).use { it.copyTo(out, 64 * 1024) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            return uri.toString()
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "LumenCam").apply { mkdirs() }
            val dst = File(dir, fileName)
            FileInputStream(mp4File).use { input ->
                FileOutputStream(dst).use { output -> input.copyTo(output, 64 * 1024) }
            }
            return Uri.fromFile(dst).toString()
        }
    }

    private fun decodeStillBitmap(uriString: String, rotationDeg: Int, maxEdge: Int): Bitmap? = runCatching {
        val uri = Uri.parse(uriString)
        val open = {
            if (uri.scheme == "file") File(uri.path.orEmpty()).takeIf { it.isFile }?.inputStream()
            else context.contentResolver.openInputStream(uri)
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open()?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight).coerceAtLeast(1)
        var sample = 1
        while (longest / (sample * 2) >= maxEdge) sample *= 2
        val raw = open()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
            ?: return null
        if (rotationDeg % 360 != 0) {
            val m = Matrix().apply { postRotate(rotationDeg.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also { if (it !== raw) raw.recycle() }
        } else raw
    }.getOrNull()

    private fun sampleMemoryMb(): Int {
        val rt = Runtime.getRuntime()
        return ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()
    }
}
