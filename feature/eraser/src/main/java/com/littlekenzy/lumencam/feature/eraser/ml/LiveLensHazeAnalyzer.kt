package com.littlekenzy.lumencam.feature.eraser.ml

/**
 * Lightweight pre-capture lens smudge / haze detector (Section 5.5).
 *
 * Inspects the 64-bin live luminance histogram (already computed off the main thread by
 * `CameraRenderer` with zero extra GPU readbacks!) and tracks whether lifted blacks + narrow
 * contrast (the signature of fingerprint oil / fog haze) persist for > 2 seconds.
 * Triggers `"Lens looks dirty. Wipe it for a sharper photo."` at most once per session.
 */
class LiveLensHazeAnalyzer {

    private var hazySinceMs: Long = 0L
    private var warnedThisSession: Boolean = false

    fun resetSession() {
        hazySinceMs = 0L
        warnedThisSession = false
    }

    /**
     * Evaluates one histogram snapshot. Returns `true` the first time persistent lens haze
     * (> 2000 ms) is detected in this session.
     */
    fun onHistogram(bins: IntArray?, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (warnedThisSession || bins == null || bins.size < 64) return false
        val total = bins.sum().coerceAtLeast(1)

        // Check dark floor (bins 0..10) and dynamic spread (10th to 90th percentile bin)
        var acc = 0
        var p10 = 0
        var p90 = 63
        var p10Found = false
        var p90Found = false
        for (i in 0 until 64) {
            acc += bins[i]
            val frac = acc.toFloat() / total
            if (!p10Found && frac >= 0.10f) { p10 = i; p10Found = true }
            if (!p90Found && frac >= 0.90f) { p90 = i; p90Found = true }
        }
        val spread = p90 - p10
        // Signature of fingerprint oil / haze veil: lifted black floor (p10 >= 14) + flat contrast (spread <= 18)
        val isHazyNow = p10 >= 14 && spread <= 18 && p90 <= 56
        if (isHazyNow) {
            if (hazySinceMs == 0L) hazySinceMs = nowMs
            if (nowMs - hazySinceMs >= 2_000L) {
                warnedThisSession = true
                return true
            }
        } else {
            hazySinceMs = 0L
        }
        return false
    }
}
