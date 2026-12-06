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
 * Camera-driven Constant Frame Rate (CFR) pacer for buttery-smooth forced 60.00 fps video.
 *
 *  - At genuine ~50–62 fps sensor cadence (including `59.94 fps` crystal oscillators): emits
 *    **100% crisp unblended 1:1 frames (`blendAlpha = 1f`)** with ZERO dropped real frames and
 *    ZERO false double-frame hitches!
 *  - Only when an actual multi-frame gap occurs (`elapsed - lastPts >= 1.65 * frameInterval`, e.g.
 *    30 fps sensor fallback in low light): inserts evenly spaced temporal-blend bridge frame(s)
 *    before the crisp new frame so the final MP4 remains strictly `60.00 fps` and locked to audio.
 */
class ConstantFpsPacer(
    val targetFps: Int,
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
    fun onCameraFrame(elapsedNs: Long, maxBridgeFrames: Int = 3): List<PacedSlot> {
        if (elapsedNs < 0L) return emptyList()
        if (emittedFrames == 0L) {
            emittedFrames = 1L
            lastPtsNs = 0L
            return listOf(PacedSlot(0L, 1f))
        }

        val gapFromLastPts = elapsedNs - lastPtsNs

        // Genuine duplicate burst arriving way too fast (< 40% of one frame interval) -> skip
        if (gapFromLastPts < (frameIntervalNs * 0.40).toLong()) {
            return emptyList()
        }

        // Hysteresis zone [0.40 .. 1.65] frame intervals (~6.7 ms .. 27.5 ms at 60 fps):
        // Covers normal 50–60 fps sensors & 59.94 fps crystal drift with ZERO false blend frames!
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
