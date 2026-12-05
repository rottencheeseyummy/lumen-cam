package com.littlekenzy.lumencam.feature.eraser.ml

import android.content.Context
import android.os.Build
import android.util.Log
import org.tensorflow.lite.Delegate
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import org.tensorflow.lite.nnapi.NnApiDelegate

enum class MlDelegateChoice(val label: String) {
    GPU("LiteRT GPU"),
    NNAPI("NNAPI"),
    CPU_XNNPACK("CPU (XNNPACK)"),
}

/**
 * Automatically probes and selects the fastest stable LiteRT delegate for the current device
 * (GPU -> NNAPI where stable on Android 10–14 -> multi-threaded XNNPACK CPU) and caches the
 * choice in SharedPreferences per device fingerprint so startup has zero probe overhead.
 */
class DelegateSelector(private val context: Context) {

    private val prefs by lazy { context.getSharedPreferences("lumen_ml_delegate", Context.MODE_PRIVATE) }

    fun selectBestDelegate(): MlDelegateChoice {
        val fingerprint = "${Build.FINGERPRINT}|${Build.VERSION.SDK_INT}"
        val cachedFp = prefs.getString("fp", null)
        val cachedChoice = prefs.getString("choice", null)
        if (cachedFp == fingerprint && cachedChoice != null) {
            runCatching { MlDelegateChoice.valueOf(cachedChoice) }.getOrNull()?.let { return it }
        }

        val choice = probeDelegate()
        prefs.edit().putString("fp", fingerprint).putString("choice", choice.name).apply()
        return choice
    }

    private fun probeDelegate(): MlDelegateChoice {
        // 1. Prefer LiteRT GPU delegate when device advertises compatibility
        val gpuSupported = runCatching {
            CompatibilityList().use { it.isDelegateSupportedOnThisDevice }
        }.getOrDefault(false)
        if (gpuSupported) return MlDelegateChoice.GPU

        // 2. NNAPI on Android 10–14 (deprecated in Android 15+)
        if (Build.VERSION.SDK_INT in Build.VERSION_CODES.Q..Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return MlDelegateChoice.NNAPI
        }

        // 3. Universal multi-threaded XNNPACK CPU fallback
        return MlDelegateChoice.CPU_XNNPACK
    }

    /** Creates configured [Interpreter.Options] + owning [Delegate] (caller closes delegate). */
    fun createOptions(preferred: MlDelegateChoice = selectBestDelegate()): Pair<Interpreter.Options, Delegate?> {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)
        val opts = Interpreter.Options().apply {
            setNumThreads(threads)
            setUseXNNPACK(true)
        }
        val delegate: Delegate? = when (preferred) {
            MlDelegateChoice.GPU -> runCatching {
                val compat = CompatibilityList()
                val gOpts = compat.bestOptionsForThisDevice
                compat.close()
                GpuDelegate(gOpts)
            }.onFailure { Log.w("DelegateSelector", "GPU delegate init failed, falling back", it) }.getOrNull()
            MlDelegateChoice.NNAPI -> runCatching {
                NnApiDelegate()
            }.onFailure { Log.w("DelegateSelector", "NNAPI delegate init failed, falling back", it) }.getOrNull()
            MlDelegateChoice.CPU_XNNPACK -> null
        }
        if (delegate != null) {
            opts.addDelegate(delegate)
        }
        return opts to delegate
    }
}
