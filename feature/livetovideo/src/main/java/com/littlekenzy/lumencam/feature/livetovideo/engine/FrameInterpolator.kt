package com.littlekenzy.lumencam.feature.livetovideo.engine

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.livetovideo.domain.InterpolationMethod
import dagger.hilt.android.qualifiers.ApplicationContext
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Tier-aware frame interpolation selector & optional RIFE-style LiteRT runner.
 *
 *  - High tier: uses optional quantised RIFE TFLite model (`rife_int8.tflite`) if downloaded,
 *    otherwise GPU optical flow (`ltv_optflow.frag`).
 *  - Mid tier: GPU optical flow (`ltv_optflow.frag`).
 *  - Low tier: GPU frame blending (`uMode = 1`) or frame duplication (`uMode = 0`).
 */
@Singleton
class FrameInterpolator @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val modelFile: File
        get() = File(context.filesDir, "models/rife_int8.tflite")

    @Volatile private var interpreter: Interpreter? = null
    @Volatile private var gpuDelegate: GpuDelegate? = null
    @Volatile private var triedLoad = false

    fun isMlModelAvailable(): Boolean = modelFile.isFile && modelFile.length() > 64 * 1024

    enum class ActiveMode(val gpuShaderMode: Int, val label: String) {
        DUPLICATE(0, "Frame duplication"),
        FRAME_BLEND(1, "Frame blending"),
        GPU_OPTICAL_FLOW(2, "GPU optical flow"),
        ML_RIFE(2, "ML RIFE (LiteRT)"),
    }

    fun resolveMode(requested: InterpolationMethod, tier: DeviceTier): ActiveMode = when (requested) {
        InterpolationMethod.OFF -> ActiveMode.DUPLICATE
        InterpolationMethod.FRAME_BLEND -> ActiveMode.FRAME_BLEND
        InterpolationMethod.OPTICAL_FLOW -> if (tier == DeviceTier.LOW) ActiveMode.FRAME_BLEND else ActiveMode.GPU_OPTICAL_FLOW
        InterpolationMethod.ML_RIFE -> when {
            tier == DeviceTier.HIGH && isMlModelAvailable() -> ActiveMode.ML_RIFE
            tier != DeviceTier.LOW -> ActiveMode.GPU_OPTICAL_FLOW
            else -> ActiveMode.FRAME_BLEND
        }
        InterpolationMethod.AUTO -> when (tier) {
            DeviceTier.HIGH -> if (isMlModelAvailable()) ActiveMode.ML_RIFE else ActiveMode.GPU_OPTICAL_FLOW
            DeviceTier.MID -> ActiveMode.GPU_OPTICAL_FLOW
            DeviceTier.LOW -> ActiveMode.FRAME_BLEND
        }
    }

    /**
     * Runs optional RIFE-style LiteRT interpolation on [prev] & [next] at midpoint [alpha] (0..1)
     * when `ML_RIFE` is active on a HIGH-tier device; returns null if unavailable so the caller
     * falls through seamlessly to GPU optical flow in `ltv_optflow.frag`.
     */
    fun tryMlInterpolate(prev: Bitmap, next: Bitmap, alpha: Float): Bitmap? {
        if (!isMlModelAvailable()) return null
        val interp = ensureInterpreter() ?: return null
        return runCatching {
            val w = 256
            val h = 256
            val a = Bitmap.createScaledBitmap(prev, w, h, true)
            val b = Bitmap.createScaledBitmap(next, w, h, true)
            val input = ByteBuffer.allocateDirect(w * h * 6 * 4).order(ByteOrder.nativeOrder())
            val pa = IntArray(w * h)
            val pb = IntArray(w * h)
            a.getPixels(pa, 0, w, 0, 0, w, h)
            b.getPixels(pb, 0, w, 0, 0, w, h)
            for (i in 0 until w * h) {
                val ca = pa[i]; val cb = pb[i]
                input.putFloat(((ca ushr 16) and 0xFF) / 255f)
                input.putFloat(((ca ushr 8) and 0xFF) / 255f)
                input.putFloat((ca and 0xFF) / 255f)
                input.putFloat(((cb ushr 16) and 0xFF) / 255f)
                input.putFloat(((cb ushr 8) and 0xFF) / 255f)
                input.putFloat((cb and 0xFF) / 255f)
            }
            input.rewind()
            val output = ByteBuffer.allocateDirect(w * h * 3 * 4).order(ByteOrder.nativeOrder())
            interp.run(input, output)
            output.rewind()
            val outPx = IntArray(w * h)
            for (i in 0 until w * h) {
                val r = (output.float.coerceIn(0f, 1f) * 255f).toInt()
                val g = (output.float.coerceIn(0f, 1f) * 255f).toInt()
                val bl = (output.float.coerceIn(0f, 1f) * 255f).toInt()
                outPx[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or bl
            }
            a.recycle()
            b.recycle()
            val rawOut = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
                setPixels(outPx, 0, w, 0, 0, w, h)
            }
            if (prev.width != w || prev.height != h) {
                Bitmap.createScaledBitmap(rawOut, prev.width, prev.height, true).also { rawOut.recycle() }
            } else rawOut
        }.onFailure {
            Log.w("FrameInterpolator", "ML RIFE inference failed, falling back to GPU optical flow", it)
        }.getOrNull()
    }

    @Synchronized
    private fun ensureInterpreter(): Interpreter? {
        if (interpreter != null) return interpreter
        if (triedLoad) return null
        triedLoad = true
        return runCatching {
            val opts = Interpreter.Options().setNumThreads(4)
            runCatching {
                val delegate = GpuDelegate()
                opts.addDelegate(delegate)
                gpuDelegate = delegate
            }
            Interpreter(modelFile, opts).also { interpreter = it }
        }.onFailure {
            Log.w("FrameInterpolator", "Could not initialize RIFE LiteRT model", it)
        }.getOrNull()
    }

    fun release() {
        runCatching { interpreter?.close() }
        runCatching { gpuDelegate?.close() }
        interpreter = null
        gpuDelegate = null
        triedLoad = false
    }
}
