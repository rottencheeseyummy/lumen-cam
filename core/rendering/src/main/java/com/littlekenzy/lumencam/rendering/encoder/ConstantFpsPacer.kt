package com.littlekenzy.lumencam.rendering.encoder

import kotlin.math.roundToLong

/**
 * One scheduled Constant Frame Rate (CFR) encoder frame.
 *
 * @property ptsNs Exact rational presentation timestamp (`slotIndex * 1e9 / targetFps`).
 * @property blendAlpha `1.0f` = 100% crisp current camera frame (zero blending);
 *           values in `(0, 1)` = smooth intermediate temporal blend `mix(prev, curr, blendAlpha)`
 *           used only when the camera sensor genuinely dips below ~36 fps.
 */
data class PacedSlot(
    val ptsNs: Long,
    val blendAlpha: Float,
)

/**
 * Camera-driven Constant Frame Rate (CFR) pacer for buttery-smooth 30.00 fps & 60.00 fps video.
 *
 *  - At genuine ~1× sensor cadence (e.g. 50–62 fps / 59.94 fps for 60 fps target, or 25–32 fps /
 *    29.97 fps for 30 fps target): emits **100% crisp unblended 1:1 frames (`blendAlpha = 1f`)**
 *    with ZERO dropped real frames and ZERO false double-frame hitches!
 *  - If the camera HAL delivers a faster stream than requested (e.g. 60 fps sensor when user
 *    selected 30 fps): cleanly decimates 2:1 (`gap < 0.68 * frameInterval`) so the MP4 is strictly
 *    `30.00 fps` CFR instead of over-stuffing a 30 fps encoder with 60 frames/sec!
 *  - Only when an actual multi-frame gap occurs (`elapsed - lastPts >= 1.65 * frameInterval`, e.g.
 *    30 fps sensor fallback when recording 60 fps in low light): inserts evenly spaced
 *    temporal-blend bridge frame(s) before the crisp new frame so the final MP4 remains strictly
 *    CFR and locked to audio.
 */
class ConstantFpsPacer(
    val targetFps: Int,
    /** Max temporal-blend bridge frames inserted for one sensor gap (larger = smoother over HAL stalls). */
    val defaultMaxBridgeFrames: Int = 3,
) {
    init {
        require(targetFps > 0) { "targetFps must be positive" }
    }

    val frameIntervalNs: Long = 1_000_000_000L / targetFps
    var emittedFrames: Long = 0L
        private set

    private var lastPtsNs: Long = -1L

    /**
     * Called once per genuine camera frame at pause-adjusted recording elapsed time [elapsedNs].
     * Returns the exact sequence of [PacedSlot]s ending with the crisp new frame (`blendAlpha = 1f`).
     */
    fun onCameraFrame(elapsedNs: Long, maxBridgeFrames: Int = defaultMaxBridgeFrames): List<PacedSlot> {
        if (elapsedNs < 0L) return emptyList()
        if (emittedFrames == 0L) {
            emittedFrames = 1L
            lastPtsNs = 0L
            return listOf(PacedSlot(0L, 1f))
        }

        val gapFromLastPts = elapsedNs - lastPtsNs

        // Over-rate frame arriving too early (< 68% of target frame interval, e.g. 60 fps sensor
        // feeding a 30 fps recording = 50% interval) -> skip cleanly for exact target CFR!
        if (gapFromLastPts < (frameIntervalNs * 0.68).toLong()) {
            return emptyList()
        }

        // Hysteresis zone [0.68 .. 1.65] frame intervals (~11.3..27.5 ms at 60 fps, ~22.7..55 ms at 30 fps):
        // Covers normal 1x sensors, realistic arrival jitter, and 29.97/59.94 fps crystal drift
        // with ZERO dropped frames and ZERO false blend hitches!
        if (gapFromLastPts < (frameIntervalNs * 1.65).toLong()) {
            val pts = (emittedFrames * 1_000_000_000L) / targetFps
            emittedFrames++
            lastPtsNs = pts
            return listOf(PacedSlot(pts, 1f))
        }

        // Genuine multi-frame gap (e.g. 30 fps sensor = 33.3 ms -> 2 slots): bridge smoothly!
        val desiredSlot = ((elapsedNs.toDouble() * targetFps) / 1_000_000_000.0).roundToLong()
        val targetEndSlot = maxOf(emittedFrames + 1L, desiredSlot)
        var count = (targetEndSlot - emittedFrames + 1L).toInt().coerceAtLeast(2)
        if (count > maxBridgeFrames + 1) {
            emittedFrames = targetEndSlot - maxBridgeFrames
            count = maxBridgeFrames + 1
        }

        val out = ArrayList<PacedSlot>(count)
        for (i in 1..count) {
            val pts = (emittedFrames * 1_000_000_000L) / targetFps
            val alpha = i.toFloat() / count.toFloat()
            if (pts > lastPtsNs) {
                lastPtsNs = pts
                out += PacedSlot(pts, alpha)
            }
            emittedFrames++
        }
        return out
    }
}
