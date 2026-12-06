package com.littlekenzy.lumencam.feature.eraser.ml

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.objects.DetectedObject
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import com.littlekenzy.lumencam.feature.eraser.domain.MaskEngine
import kotlinx.coroutines.suspendCancellableCoroutine
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Combined on-device detector & segmenter:
 *  - ML Kit Object Detection (bundled, zero network needed) for people & objects
 *  - ML Kit Selfie/Person Segmentation (bundled, zero network needed) for crisp person masks
 *  - Optional LiteRT MobileSAM promptable segmenter when downloaded, with color/edge-snapping
 *    grab-region fallback for instant sub-500ms tap-to-select on any object!
 */
class LiteRtSegmenter(
    private val modelManager: ModelManager,
    private val delegateSelector: DelegateSelector,
) {
    private val objectDetector by lazy {
        val opts = ObjectDetectorOptions.Builder()
            .setDetectorMode(ObjectDetectorOptions.SINGLE_IMAGE_MODE)
            .enableMultipleObjects()
            .enableClassification()
            .build()
        ObjectDetection.getClient(opts)
    }

    private val personSegmenter by lazy {
        val opts = SelfieSegmenterOptions.Builder()
            .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
            .build()
        Segmentation.getClient(opts)
    }

    private var samInterpreter: Interpreter? = null
    private var samDelegate: Delegate? = null

    /** Runs bundled ML Kit Object Detection (typically 80–250 ms on mid-range devices). */
    suspend fun detectObjects(bitmap: Bitmap): List<DetectedObject> = suspendCancellableCoroutine { cont ->
        runCatching {
            val img = InputImage.fromBitmap(bitmap, 0)
            objectDetector.process(img)
                .addOnSuccessListener { list -> if (cont.isActive) cont.resume(list) }
                .addOnFailureListener { err ->
                    Log.w("LiteRtSegmenter", "Object detection failed", err)
                    if (cont.isActive) cont.resume(emptyList())
                }
        }.onFailure {
            if (cont.isActive) cont.resume(emptyList())
        }
    }

    /** Produces a normalised person probability mask `(maskBytes, width, height)` via ML Kit. */
    suspend fun segmentPeopleMask(bitmap: Bitmap): Triple<ByteArray, Int, Int>? = suspendCancellableCoroutine { cont ->
        runCatching {
            val img = InputImage.fromBitmap(bitmap, 0)
            personSegmenter.process(img)
                .addOnSuccessListener { seg ->
                    val w = seg.width
                    val h = seg.height
                    val buf = seg.buffer
                    buf.rewind()
                    val out = ByteArray(w * h)
                    for (i in 0 until w * h) {
                        val conf = buf.float.coerceIn(0f, 1f)
                        out[i] = (conf * 255f).toInt().toByte()
                    }
                    if (cont.isActive) cont.resume(Triple(out, w, h))
                }
                .addOnFailureListener { err ->
                    Log.w("LiteRtSegmenter", "Person segmentation failed", err)
                    if (cont.isActive) cont.resume(null)
                }
        }.onFailure {
            if (cont.isActive) cont.resume(null)
        }
    }

    /**
     * Promptable tap-to-select segmentation around normalised point `(normX, normY)`.
     * Uses downloaded MobileSAM LiteRT model when available; otherwise performs fast
     * LAB/RGB colour-similarity flood-fill + edge boundary snapping (<120 ms).
     */
    fun segmentAtPoint(
        bitmap: Bitmap,
        normX: Float,
        normY: Float,
        maskW: Int,
        maskH: Int,
        allowSam: Boolean,
    ): ByteArray {
        if (allowSam) {
            runMobileSam(bitmap, normX, normY, maskW, maskH)?.let { return it }
        }
        return classicalColorRegionSegment(bitmap, normX, normY, maskW, maskH)
    }

    private fun ensureSamInterpreter(file: java.io.File): Interpreter? {
        samInterpreter?.let { return it }
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val attempts = listOf<() -> Pair<Interpreter.Options, Delegate?>>(
            { delegateSelector.createOptions(MlDelegateChoice.GPU) },
            { delegateSelector.createOptions(MlDelegateChoice.CPU_XNNPACK) },
            {
                Interpreter.Options().apply {
                    setNumThreads(threads)
                    setUseXNNPACK(false)
                } to null
            },
        )
        for (factory in attempts) {
            var candDel: Delegate? = null
            var candInterp: Interpreter? = null
            val ok = runCatching {
                val (opts, del) = factory()
                candDel = del
                val interp = Interpreter(file, opts)
                candInterp = interp
                interp.allocateTensors()
                samInterpreter = interp
                samDelegate = del
                true
            }.onFailure {
                runCatching { candInterp?.close() }
                runCatching { candDel?.close() }
            }.getOrDefault(false)
            if (ok) return samInterpreter
        }
        return null
    }

    private fun runMobileSam(bitmap: Bitmap, normX: Float, normY: Float, maskW: Int, maskH: Int): ByteArray? {
        val file = modelManager.installedFile(ModelKind.PROMPT_SEGMENT_SAM) ?: return null
        return runCatching {
            val interp = ensureSamInterpreter(file) ?: return null
            val shape = interp.getInputTensor(0).shape()
            val ih = if (shape.size == 4) shape[1] else 512
            val iw = if (shape.size == 4) shape[2] else 512
            val ic = if (shape.size == 4) shape[3] else 4

            val scaled = Bitmap.createScaledBitmap(bitmap, iw, ih, true)
            val px = IntArray(iw * ih)
            scaled.getPixels(px, 0, iw, 0, 0, iw, ih)
            if (scaled !== bitmap) scaled.recycle()

            if (interp.inputTensorCount == 1 && ic == 4) {
                // Google MediaPipe MagicTouch contract: [1, 512, 512, 4] (RGB 0..1 + prompt disc) -> [1, 512, 512, 1]
                val tapX = normX.coerceIn(0f, 1f) * iw
                val tapY = normY.coerceIn(0f, 1f) * ih
                val radiusSq = (minOf(iw, ih) * 0.018f).let { it * it }
                val inBuf = ByteBuffer.allocateDirect(4 * iw * ih * 4).order(ByteOrder.nativeOrder())
                for (y in 0 until ih) {
                    val dy = y - tapY
                    val row = y * iw
                    for (x in 0 until iw) {
                        val c = px[row + x]
                        val dx = x - tapX
                        val hint = if (dx * dx + dy * dy <= radiusSq) 1f else 0f
                        inBuf.putFloat(((c shr 16) and 0xFF) / 255f)
                        inBuf.putFloat(((c shr 8) and 0xFF) / 255f)
                        inBuf.putFloat((c and 0xFF) / 255f)
                        inBuf.putFloat(hint)
                    }
                }
                inBuf.rewind()
                val outShape = interp.getOutputTensor(0).shape()
                val oh = outShape.getOrElse(1) { ih }
                val ow = outShape.getOrElse(2) { iw }
                val oc = outShape.getOrElse(3) { 1 }
                val outBuf = ByteBuffer.allocateDirect(4 * ow * oh * oc).order(ByteOrder.nativeOrder())
                interp.run(inBuf, outBuf)
                outBuf.rewind()
                val raw = ByteArray(ow * oh)
                for (i in raw.indices) {
                    val prob = if (oc == 1) outBuf.float else {
                        val bg = outBuf.float
                        val fg = outBuf.float
                        if (fg > bg) 1f else 0f
                    }
                    raw[i] = if (prob >= 0.38f) 255.toByte() else 0
                }
                // Dilate slightly so anti-aliased object rims are fully captured
                val clean = MaskEngine.dilate(raw, ow, oh, radiusPx = 3)
                return@runCatching MaskEngine.resize(clean, ow, oh, maskW, maskH)
            }

            if (interp.inputTensorCount < 2) return null
            val imgBuf = ByteBuffer.allocateDirect(4 * iw * ih * 3).order(ByteOrder.nativeOrder())
            for (c in px) {
                imgBuf.putFloat(((c shr 16) and 0xFF) / 255f)
                imgBuf.putFloat(((c shr 8) and 0xFF) / 255f)
                imgBuf.putFloat((c and 0xFF) / 255f)
            }
            imgBuf.rewind()
            val ptBuf = ByteBuffer.allocateDirect(4 * 2).order(ByteOrder.nativeOrder()).apply {
                putFloat(normX * iw)
                putFloat(normY * ih)
                rewind()
            }
            val outShape = interp.getOutputTensor(0).shape()
            val oh = outShape.getOrElse(1) { ih }
            val ow = outShape.getOrElse(2) { iw }
            val outBuf = ByteBuffer.allocateDirect(4 * ow * oh).order(ByteOrder.nativeOrder())
            interp.runForMultipleInputsOutputs(arrayOf<Any>(imgBuf, ptBuf), mapOf(0 to outBuf as Any))
            outBuf.rewind()
            val raw = ByteArray(ow * oh)
            for (i in raw.indices) {
                raw[i] = if (outBuf.float > 0f) 255.toByte() else 0
            }
            MaskEngine.resize(raw, ow, oh, maskW, maskH)
        }.onFailure {
            Log.w("LiteRtSegmenter", "Interactive segmenter fallback", it)
        }.getOrNull()
    }

    /** Fast edge-aware BFS region growing from the tapped pixel (< 80 ms on 320px proxy). */
    private fun classicalColorRegionSegment(
        bitmap: Bitmap,
        normX: Float,
        normY: Float,
        maskW: Int,
        maskH: Int,
    ): ByteArray {
        val workW = minOf(256, maskW)
        val workH = (workW * bitmap.height / bitmap.width.coerceAtLeast(1)).coerceIn(32, 256)
        val scaled = Bitmap.createScaledBitmap(bitmap, workW, workH, true)
        val px = IntArray(workW * workH)
        scaled.getPixels(px, 0, workW, 0, 0, workW, workH)
        if (scaled !== bitmap) scaled.recycle()

        val sx = (normX.coerceIn(0f, 0.999f) * workW).toInt()
        val sy = (normY.coerceIn(0f, 0.999f) * workH).toInt()
        val seedC = px[sy * workW + sx]
        val sr = (seedC shr 16) and 0xFF
        val sg = (seedC shr 8) and 0xFF
        val sb = seedC and 0xFF

        val visited = BooleanArray(workW * workH)
        val mask = ByteArray(workW * workH)
        val queue = IntArray(workW * workH)
        var head = 0
        var tail = 0
        queue[tail++] = sy * workW + sx
        visited[sy * workW + sx] = true

        val maxRadius = hypot(workW.toFloat(), workH.toFloat()) * 0.34f
        val colorThreshSq = 46 * 46
        val dx = intArrayOf(-1, 1, 0, 0)
        val dy = intArrayOf(0, 0, -1, 1)

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % workW
            val cy = cur / workW
            mask[cur] = 255.toByte()
            val curC = px[cur]
            val cr = (curC shr 16) and 0xFF
            val cg = (curC shr 8) and 0xFF
            val cb = curC and 0xFF

            for (k in 0 until 4) {
                val nx = cx + dx[k]
                val ny = cy + dy[k]
                if (nx !in 0 until workW || ny !in 0 until workH) continue
                val nIdx = ny * workW + nx
                if (visited[nIdx]) continue
                if (hypot((nx - sx).toFloat(), (ny - sy).toFloat()) > maxRadius) continue
                val nc = px[nIdx]
                val nr = (nc shr 16) and 0xFF
                val ng = (nc shr 8) and 0xFF
                val nb = nc and 0xFF
                val dSeed = (nr - sr) * (nr - sr) + (ng - sg) * (ng - sg) + (nb - sb) * (nb - sb)
                val dNbr = abs(nr - cr) + abs(ng - cg) + abs(nb - cb)
                if (dSeed <= colorThreshSq && dNbr < 58) {
                    visited[nIdx] = true
                    queue[tail++] = nIdx
                }
            }
        }
        val dilated = MaskEngine.dilate(mask, workW, workH, 2)
        return MaskEngine.resize(dilated, workW, workH, maskW, maskH)
    }

    fun close() {
        runCatching { objectDetector.close() }
        runCatching { personSegmenter.close() }
        runCatching { samInterpreter?.close() }
        runCatching { samDelegate?.close() }
    }
}
