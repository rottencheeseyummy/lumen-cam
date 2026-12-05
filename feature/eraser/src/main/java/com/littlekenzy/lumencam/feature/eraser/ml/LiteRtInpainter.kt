package com.littlekenzy.lumencam.feature.eraser.ml

import android.util.Log
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.data.ModelManager
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * LiteRT (TensorFlow Lite) inpainting wrapper for downloaded LaMa / MI-GAN `512×512` models.
 * Automatically uses [DelegateSelector] (GPU -> NNAPI -> XNNPACK CPU) and cleanly returns `null`
 * if the model has not been downloaded yet or fails to run, letting [InpaintUseCase] fall back
 * transparently to the native C++ PatchMatch engine.
 */
class LiteRtInpainter(
    private val modelManager: ModelManager,
    private val delegateSelector: DelegateSelector,
) {
    private var interpreter: Interpreter? = null
    private var delegate: Delegate? = null
    private var loadedPath: String? = null
    private var inputW = 512
    private var inputH = 512

    val isModelInstalled: Boolean get() = modelManager.installedFile(ModelKind.INPAINT_LAMA) != null

    @Synchronized
    private fun ensureLoaded(): Interpreter? {
        val file = modelManager.installedFile(ModelKind.INPAINT_LAMA) ?: return null
        if (interpreter != null && loadedPath == file.absolutePath) return interpreter
        close()
        return runCatching {
            val (opts, del) = delegateSelector.createOptions()
            val interp = Interpreter(file, opts)
            val shape = interp.getInputTensor(0).shape() // [1, H, W, 3] or [1, 3, H, W]
            if (shape.size == 4) {
                if (shape[3] == 3) {
                    inputH = shape[1]; inputW = shape[2]
                } else if (shape[1] == 3) {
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
     * Runs LiteRT LaMa/MI-GAN inference on one tile `(tileW × tileH)`.
     * Returns newly filled ARGB pixel array of size `tileW * tileH`, or `null` if unavailable.
     */
    fun inpaintTile(
        tilePixels: IntArray,
        tileMask: ByteArray,
        tileW: Int,
        tileH: Int,
    ): IntArray? {
        val interp = ensureLoaded() ?: return null
        if (interp.inputTensorCount < 2) return null
        return runCatching {
            val mw = inputW
            val mh = inputH
            val imgBuf = ByteBuffer.allocateDirect(4 * mw * mh * 3).order(ByteOrder.nativeOrder())
            val maskBuf = ByteBuffer.allocateDirect(4 * mw * mh).order(ByteOrder.nativeOrder())
            val outBuf = ByteBuffer.allocateDirect(4 * mw * mh * 3).order(ByteOrder.nativeOrder())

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

            val inputs = arrayOf<Any>(imgBuf, maskBuf)
            val outputs = mapOf(0 to outBuf as Any)
            interp.runForMultipleInputsOutputs(inputs, outputs)
            outBuf.rewind()

            val modelOut = IntArray(mw * mh)
            for (i in 0 until mw * mh) {
                val r = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                val g = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                val b = (outBuf.float * 255f).toInt().coerceIn(0, 255)
                modelOut[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }

            // Resample back to tile dimensions
            val result = IntArray(tileW * tileH)
            for (y in 0 until tileH) {
                val my = (y * mh) / tileH
                for (x in 0 until tileW) {
                    val mx = (x * mw) / tileW
                    result[y * tileW + x] = modelOut[my * mw + mx]
                }
            }
            result
        }.onFailure {
            Log.w("LiteRtInpainter", "LiteRT inference failed, falling back to PatchMatch", it)
        }.getOrNull()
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
