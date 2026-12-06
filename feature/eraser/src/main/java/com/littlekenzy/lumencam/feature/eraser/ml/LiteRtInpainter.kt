package com.littlekenzy.lumencam.feature.eraser.ml

import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteRT (TensorFlow Lite) inpainting wrapper supporting:
 *  - **MI-GAN Places2 FP16** (`[1, 4, 512, 512]` NCHW `concat(keepMask - 0.5, rgb * keepMask)`
 *    in `[-1, 1]` -> `[1, 3, 512, 512]` in `[-1, 1]`), and
 *  - **LaMa 2-input models** (`image [1, H, W, 3]` + `mask [1, H, W, 1]` -> `[1, H, W, 3]`).
 *
 * CRITICAL: XNNPACK declines FP16 `DEPTHWISE_CONV_2D` in MI-GAN and fails `allocateTensors()`,
 * so this loader explicitly disables XNNPACK when initialising FP16 graphs and tests each backend
 * with `allocateTensors()` in order: **GPU (FP16) → NNAPI → Multi-threaded CPU Reference**.
 */
class LiteRtInpainter(
    private val modelManager: ModelManager,
    private val delegateSelector: DelegateSelector,
) {
    private enum class ModelLayout { MIGAN_4CH_NCHW, MIGAN_4CH_NHWC, LAMA_2INPUT_NHWC }

    private var interpreter: Interpreter? = null
    private var delegate: Delegate? = null
    private var loadedPath: String? = null
    private var inputW = 512
    private var inputH = 512
    private var layout = ModelLayout.MIGAN_4CH_NCHW

    @Volatile var activeBackendLabel: String = "PatchMatch"
        private set

    val isModelInstalled: Boolean get() = modelManager.installedFile(ModelKind.INPAINT_LAMA) != null

    @Synchronized
    private fun ensureLoaded(): Interpreter? {
        val file = modelManager.installedFile(ModelKind.INPAINT_LAMA) ?: return null
        if (interpreter != null && loadedPath == file.absolutePath) return interpreter
        close()

        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val isFp16MiGan = file.name.contains("migan", ignoreCase = true) || file.name.contains("fp16", ignoreCase = true)

        // Ordered fallback attempts; each verifies `allocateTensors()` before accepting.
        val attempts = buildList<Pair<String, () -> Pair<Interpreter.Options, Delegate?>>> {
            // 1. GPU delegate (FP16-friendly, XNNPACK off so FP16 DEPTHWISE_CONV_2D never crashes allocateTensors)
            add("MI-GAN AI (GPU)" to {
                val compat = CompatibilityList()
                val supported = compat.isDelegateSupportedOnThisDevice
                val gOpts = compat.bestOptionsForThisDevice.apply {
                    setPrecisionLossAllowed(true)
                }
                compat.close()
                if (!supported) error("GPU delegate not supported")
                val del = GpuDelegate(gOpts)
                val opts = Interpreter.Options().apply {
                    setNumThreads(threads)
                    setUseXNNPACK(false)
                    addDelegate(del)
                }
                opts to del
            })
            // 2. NNAPI on Android 10–14 (XNNPACK off for FP16 safety)
            if (Build.VERSION.SDK_INT in Build.VERSION_CODES.Q..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                add("MI-GAN AI (NNAPI)" to {
                    val del = NnApiDelegate()
                    val opts = Interpreter.Options().apply {
                        setNumThreads(threads)
                        setUseXNNPACK(false)
                        addDelegate(del)
                    }
                    opts to del
                })
            }
            // 3. XNNPACK CPU (only for non-FP16 models; MI-GAN FP16 skips XNNPACK directly to CPU ref)
            if (!isFp16MiGan) {
                add("AI (CPU XNNPACK)" to {
                    val opts = Interpreter.Options().apply {
                        setNumThreads(threads)
                        setUseXNNPACK(true)
                    }
                    opts to null
                })
            }
            // 4. Universal multi-threaded CPU reference kernels (guaranteed to work on 100% of phones)
            add("MI-GAN AI (CPU)" to {
                val opts = Interpreter.Options().apply {
                    setNumThreads(threads)
                    setUseXNNPACK(false)
                }
                opts to null
            })
        }

        for ((label, factory) in attempts) {
            var candidateDel: Delegate? = null
            var candidateInterp: Interpreter? = null
            val ok = runCatching {
                val (opts, del) = factory()
                candidateDel = del
                val interp = Interpreter(file, opts)
                candidateInterp = interp
                interp.allocateTensors()

                val shape = interp.getInputTensor(0).shape()
                if (interp.inputTensorCount == 1 && shape.size == 4) {
                    if (shape[1] == 4) {
                        layout = ModelLayout.MIGAN_4CH_NCHW
                        inputH = shape[2]; inputW = shape[3]
                    } else {
                        layout = ModelLayout.MIGAN_4CH_NHWC
                        inputH = shape[1]; inputW = shape[2]
                    }
                } else if (interp.inputTensorCount >= 2 && shape.size == 4) {
                    layout = ModelLayout.LAMA_2INPUT_NHWC
                    if (shape[3] == 3) {
                        inputH = shape[1]; inputW = shape[2]
                    } else {
                        inputH = shape[2]; inputW = shape[3]
                    }
                }
                interpreter = interp
                delegate = del
                loadedPath = file.absolutePath
                activeBackendLabel = label
                Log.i("LiteRtInpainter", "Loaded ${file.name} on $label (layout=$layout, ${inputW}x${inputH})")
                true
            }.onFailure { err ->
                Log.w("LiteRtInpainter", "Backend '$label' failed for ${file.name}: ${err.message}")
                runCatching { candidateInterp?.close() }
                runCatching { candidateDel?.close() }
            }.getOrDefault(false)
            if (ok) return interpreter
        }
        activeBackendLabel = "PatchMatch"
        return null
    }

    /**
     * Runs LiteRT MI-GAN / LaMa inference on a context crop `(tileW × tileH)`.
     * Uses smooth bilinear Bitmap scaling in/out so there is zero nearest-neighbour aliasing.
     */
    fun inpaintTile(
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
        mirrorHorizontal: Boolean = false,
    ): IntArray? {
        val interp = ensureLoaded() ?: return null
        return runCatching {
            val mw = inputW
            val mh = inputH

            // High-quality bilinear downscale to model input resolution (512×512)
            val scaledPx = scalePixelsBilinear(tilePixels, tileW, tileH, mw, mh, mirrorHorizontal)
            val scaledMask = scaleMaskBilinear(tileMask, tileW, tileH, mw, mh, mirrorHorizontal)

            val modelOut = when (layout) {
                ModelLayout.MIGAN_4CH_NCHW -> runMiGanNchw(interp, scaledPx, scaledMask, mw, mh)
                ModelLayout.MIGAN_4CH_NHWC -> runMiGanNhwc(interp, scaledPx, scaledMask, mw, mh)
                ModelLayout.LAMA_2INPUT_NHWC -> runLamaTwoInput(interp, scaledPx, scaledMask, mw, mh)
            }

            // Smooth bilinear upscale back to exact crop dimensions
            scalePixelsBilinear(modelOut, mw, mh, tileW, tileH, mirrorHorizontal)
        }.onFailure {
            Log.w("LiteRtInpainter", "LiteRT inference failed on $activeBackendLabel: ${it.message}", it)
            // If GPU inference threw at runtime, invalidate so next call retries CPU cleanly
            if (activeBackendLabel.contains("GPU")) close()
        }.getOrNull()
    }

    private fun scalePixelsBilinear(src: IntArray, sw: Int, sh: Int, dw: Int, dh: Int, flipX: Boolean): IntArray {
        if (sw == dw && sh == dh && !flipX) return src
        val srcBmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        srcBmp.setPixels(src, 0, sw, 0, 0, sw, sh)
        val scaledBmp = if (sw == dw && sh == dh) srcBmp else Bitmap.createScaledBitmap(srcBmp, dw, dh, true)
        val out = IntArray(dw * dh)
        scaledBmp.getPixels(out, 0, dw, 0, 0, dw, dh)
        if (scaledBmp !== srcBmp) scaledBmp.recycle()
        srcBmp.recycle()
        if (flipX) {
            for (y in 0 until dh) {
                val row = y * dw
                var l = 0; var r = dw - 1
                while (l < r) {
                    val tmp = out[row + l]; out[row + l] = out[row + r]; out[row + r] = tmp
                    l++; r--
                }
            }
        }
        return out
    }

    private fun scaleMaskBilinear(src: ByteArray, sw: Int, sh: Int, dw: Int, dh: Int, flipX: Boolean): ByteArray {
        val out = ByteArray(dw * dh)
        for (y in 0 until dh) {
            val fy = y.toFloat() * (sh - 1) / (dh - 1).coerceAtLeast(1)
            val y0 = fy.toInt().coerceIn(0, sh - 1)
            val y1 = (y0 + 1).coerceAtMost(sh - 1)
            val wy = fy - y0
            val dRow = y * dw
            for (x in 0 until dw) {
                val tx = if (flipX) (dw - 1 - x) else x
                val fx = tx.toFloat() * (sw - 1) / (dw - 1).coerceAtLeast(1)
                val x0 = fx.toInt().coerceIn(0, sw - 1)
                val x1 = (x0 + 1).coerceAtMost(sw - 1)
                val wx = fx - x0
                val v00 = src[y0 * sw + x0].toInt() and 0xFF
                val v10 = src[y0 * sw + x1].toInt() and 0xFF
                val v01 = src[y1 * sw + x0].toInt() and 0xFF
                val v11 = src[y1 * sw + x1].toInt() and 0xFF
                val top = v00 + (v10 - v00) * wx
                val bot = v01 + (v11 - v01) * wx
                // Keep conservative max so no edge pixel of the masked object ever leaks unmasked!
                val interpVal = (top + (bot - top) * wy).toInt()
                val peak = maxOf(v00, v10, v01, v11)
                out[dRow + x] = (if (peak >= 128 || interpVal >= 96) 255 else 0).toByte()
            }
        }
        return out
    }

    /**
     * MI-GAN verified tensor contract:
     * `in[1, 4, H, W] = concat(keepMask - 0.5, rgb * keepMask)` where `keepMask = 1` for known pixels
     * and `0` for masked holes, `rgb` in `[-1, 1]` -> `out[1, 3, H, W]` in `[-1, 1]`.
     */
    private fun runMiGanNchw(interp: Interpreter, px: IntArray, mask: ByteArray, mw: Int, mh: Int): IntArray {
        val plane = mw * mh
        val inArr = FloatArray(4 * plane)
        for (i in 0 until plane) {
            val c = px[i]
            val keep = if ((mask[i].toInt() and 0xFF) >= 96) 0f else 1f
            inArr[i] = keep - 0.5f
            inArr[plane + i] = (((c shr 16) and 0xFF) / 127.5f - 1f) * keep
            inArr[2 * plane + i] = (((c shr 8) and 0xFF) / 127.5f - 1f) * keep
            inArr[3 * plane + i] = ((c and 0xFF) / 127.5f - 1f) * keep
        }
        val inBuf = ByteBuffer.allocateDirect(4 * inArr.size).order(ByteOrder.nativeOrder())
        inBuf.asFloatBuffer().put(inArr)
        inBuf.rewind()

        val outBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())
        interp.run(inBuf, outBuf)
        outBuf.rewind()
        val outArr = FloatArray(3 * plane)
        outBuf.asFloatBuffer().get(outArr)

        return IntArray(plane) { i ->
            val r = ((outArr[i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val g = ((outArr[plane + i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val b = ((outArr[2 * plane + i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun runMiGanNhwc(interp: Interpreter, px: IntArray, mask: ByteArray, mw: Int, mh: Int): IntArray {
        val plane = mw * mh
        val inBuf = ByteBuffer.allocateDirect(4 * 4 * plane).order(ByteOrder.nativeOrder())
        for (i in 0 until plane) {
            val c = px[i]
            val keep = if ((mask[i].toInt() and 0xFF) >= 96) 0f else 1f
            inBuf.putFloat(keep - 0.5f)
            inBuf.putFloat((((c shr 16) and 0xFF) / 127.5f - 1f) * keep)
            inBuf.putFloat((((c shr 8) and 0xFF) / 127.5f - 1f) * keep)
            inBuf.putFloat(((c and 0xFF) / 127.5f - 1f) * keep)
        }
        inBuf.rewind()
        val outBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())
        interp.run(inBuf, outBuf)
        outBuf.rewind()
        return IntArray(plane) {
            val r = ((outBuf.float + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val g = ((outBuf.float + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val b = ((outBuf.float + 1f) * 127.5f).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    private fun runLamaTwoInput(interp: Interpreter, px: IntArray, mask: ByteArray, mw: Int, mh: Int): IntArray {
        val plane = mw * mh
        val imgBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())
        val maskBuf = ByteBuffer.allocateDirect(4 * plane).order(ByteOrder.nativeOrder())
        val outBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())

        for (i in 0 until plane) {
            val c = px[i]
            val m = if ((mask[i].toInt() and 0xFF) >= 96) 1f else 0f
            imgBuf.putFloat(((c shr 16) and 0xFF) / 255f)
            imgBuf.putFloat(((c shr 8) and 0xFF) / 255f)
            imgBuf.putFloat((c and 0xFF) / 255f)
            maskBuf.putFloat(m)
        }
        imgBuf.rewind()
        maskBuf.rewind()
        outBuf.rewind()
        interp.runForMultipleInputsOutputs(arrayOf<Any>(imgBuf, maskBuf), mapOf(0 to outBuf as Any))
        outBuf.rewind()

        return IntArray(plane) {
            val r = (outBuf.float * 255f).toInt().coerceIn(0, 255)
            val g = (outBuf.float * 255f).toInt().coerceIn(0, 255)
            val b = (outBuf.float * 255f).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
    }

    @Synchronized
    fun close() {
        runCatching { interpreter?.close() }
        runCatching { delegate?.close() }
        interpreter = null
        delegate = null
        loadedPath = null
    }
}
