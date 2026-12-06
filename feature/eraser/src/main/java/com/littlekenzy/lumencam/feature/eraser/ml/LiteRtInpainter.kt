package com.littlekenzy.lumencam.feature.eraser.ml

import android.util.Log
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteRT (TensorFlow Lite) inpainting wrapper supporting:
 *  - **MI-GAN Places2 FP16** (1 input `[1, 4, 512, 512]` NCHW `concat(keepMask - 0.5, rgb * keepMask)`
 *    in `[-1, 1]` -> 1 output `[1, 3, 512, 512]` in `[-1, 1]`), and
 *  - **LaMa 2-input models** (`image [1, H, W, 3]` + `mask [1, H, W, 1]` -> `[1, H, W, 3]`).
 *
 * Automatically uses [DelegateSelector] (GPU -> NNAPI -> XNNPACK CPU) and returns `null` cleanly
 * if not downloaded or unsupported, letting [InpaintUseCase] fall back to native C++ PatchMatch.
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

    val isModelInstalled: Boolean get() = modelManager.installedFile(ModelKind.INPAINT_LAMA) != null

    @Synchronized
    private fun ensureLoaded(): Interpreter? {
        val file = modelManager.installedFile(ModelKind.INPAINT_LAMA) ?: return null
        if (interpreter != null && loadedPath == file.absolutePath) return interpreter
        close()
        return runCatching {
            val (opts, del) = delegateSelector.createOptions()
            val interp = Interpreter(file, opts)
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
            interp
        }.onFailure {
            Log.w("LiteRtInpainter", "LiteRT model init failed, using native PatchMatch fallback", it)
            close()
        }.getOrNull()
    }

    /**
     * Runs LiteRT MI-GAN / LaMa inference on one tile `(tileW × tileH)`.
     * Returns newly filled ARGB pixel array of size `tileW * tileH`, or `null` if unavailable.
     */
    fun inpaintTile(
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
    ): IntArray? {
        val interp = ensureLoaded() ?: return null
        return runCatching {
            val mw = inputW
            val mh = inputH
            val modelOut = when (layout) {
                ModelLayout.MIGAN_4CH_NCHW -> runMiGanNchw(interp, tilePixels, tileMask, tileW, tileH, mw, mh)
                ModelLayout.MIGAN_4CH_NHWC -> runMiGanNhwc(interp, tilePixels, tileMask, tileW, tileH, mw, mh)
                ModelLayout.LAMA_2INPUT_NHWC -> runLamaTwoInput(interp, tilePixels, tileMask, tileW, tileH, mw, mh)
            }

            // Resample back to exact tile dimensions
            val result = IntArray(tileW * tileH)
            for (y in 0 until tileH) {
                val my = (y * mh) / tileH
                val mRow = my * mw
                val dRow = y * tileW
                for (x in 0 until tileW) {
                    val mx = (x * mw) / tileW
                    result[dRow + x] = modelOut[mRow + mx]
                }
            }
            result
        }.onFailure {
            Log.w("LiteRtInpainter", "LiteRT inference failed, falling back to PatchMatch", it)
        }.getOrNull()
    }

    /**
     * MI-GAN exact tensor contract:
     * `in[1, 4, H, W] = concat(keepMask - 0.5, rgb * keepMask)` where `keepMask = 1` for known pixels
     * and `0` for masked holes, `rgb` in `[-1, 1]` -> `out[1, 3, H, W]` in `[-1, 1]`.
     */
    private fun runMiGanNchw(
        interp: Interpreter,
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
        mw: Int,
        mh: Int,
    ): IntArray {
        val plane = mw * mh
        val inArr = FloatArray(4 * plane)
        for (y in 0 until mh) {
            val sy = (y * tileH) / mh
            val sRow = sy * tileW
            val dRow = y * mw
            for (x in 0 until mw) {
                val sx = (x * tileW) / mw
                val idx = dRow + x
                val c = tilePixels[sRow + sx]
                val erase = (tileMask[sRow + sx].toInt() and 0xFF) >= 128
                val keep = if (erase) 0f else 1f
                val r = (((c shr 16) and 0xFF) / 127.5f - 1f) * keep
                val g = (((c shr 8) and 0xFF) / 127.5f - 1f) * keep
                val b = ((c and 0xFF) / 127.5f - 1f) * keep
                inArr[idx] = keep - 0.5f
                inArr[plane + idx] = r
                inArr[2 * plane + idx] = g
                inArr[3 * plane + idx] = b
            }
        }
        val inBuf = ByteBuffer.allocateDirect(4 * inArr.size).order(ByteOrder.nativeOrder())
        inBuf.asFloatBuffer().put(inArr)
        inBuf.rewind()

        val outBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())
        interp.run(inBuf, outBuf)
        outBuf.rewind()
        val outArr = FloatArray(3 * plane)
        outBuf.asFloatBuffer().get(outArr)

        val modelOut = IntArray(plane)
        for (i in 0 until plane) {
            val r = ((outArr[i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val g = ((outArr[plane + i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            val b = ((outArr[2 * plane + i] + 1f) * 127.5f).toInt().coerceIn(0, 255)
            modelOut[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return modelOut
    }

    private fun runMiGanNhwc(
        interp: Interpreter,
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
        mw: Int,
        mh: Int,
    ): IntArray {
        val plane = mw * mh
        val inBuf = ByteBuffer.allocateDirect(4 * 4 * plane).order(ByteOrder.nativeOrder())
        for (y in 0 until mh) {
            val sy = (y * tileH) / mh
            val sRow = sy * tileW
            for (x in 0 until mw) {
                val sx = (x * tileW) / mw
                val c = tilePixels[sRow + sx]
                val keep = if ((tileMask[sRow + sx].toInt() and 0xFF) >= 128) 0f else 1f
                inBuf.putFloat(keep - 0.5f)
                inBuf.putFloat((((c shr 16) and 0xFF) / 127.5f - 1f) * keep)
                inBuf.putFloat((((c shr 8) and 0xFF) / 127.5f - 1f) * keep)
                inBuf.putFloat(((c and 0xFF) / 127.5f - 1f) * keep)
            }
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

    private fun runLamaTwoInput(
        interp: Interpreter,
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
        mw: Int,
        mh: Int,
    ): IntArray {
        val plane = mw * mh
        val imgBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())
        val maskBuf = ByteBuffer.allocateDirect(4 * plane).order(ByteOrder.nativeOrder())
        val outBuf = ByteBuffer.allocateDirect(4 * 3 * plane).order(ByteOrder.nativeOrder())

        for (y in 0 until mh) {
            val sy = (y * tileH) / mh
            val sRow = sy * tileW
            for (x in 0 until mw) {
                val sx = (x * tileW) / mw
                val c = tilePixels[sRow + sx]
                val m = if ((tileMask[sRow + sx].toInt() and 0xFF) >= 128) 1f else 0f
                imgBuf.putFloat(((c shr 16) and 0xFF) / 255f)
                imgBuf.putFloat(((c shr 8) and 0xFF) / 255f)
                imgBuf.putFloat((c and 0xFF) / 255f)
                maskBuf.putFloat(m)
            }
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
