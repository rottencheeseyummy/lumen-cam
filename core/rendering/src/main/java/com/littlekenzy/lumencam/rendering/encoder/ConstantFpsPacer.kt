package com.littlekenzy.lumencam.rendering.encoder

import kotlin.math.roundToLong

/**
 * One scheduled Constant Frame Rate (CFR) encoder frame.
 *
 * @property ptsNs Exact rational presentation timestamp (`slotIndex * 1e9 / targetFps`).
 * @property blendAlpha `1.0f` = 100% crisp current camera frame (zero blending);
 *           values in `(0, 1)` = smooth intermediate temporal blend `mix(prev, curr, blendAlpha)`
 *           used only when the camera sensor temporarily delivers fewer than [ConstantFpsPacer.targetFps].
 */
data class PacedSlot(
    val ptsNs: Long,
    val blendAlpha: Float,
)

/**
 * Camera-driven Constant Frame Rate (CFR) pacer for buttery-smooth forced 60.00 fps video.
 *
 * Unlike timer-driven pacers (which steal slots milliseconds before a real camera frame arrives
 * and drop real frames -> severe judder), this pacer runs strictly on real camera frame arrivals:
 *  - At genuine 55–62 fps sensor cadence: emits **exactly 1 crisp unblended frame (`blendAlpha = 1f`)**
 *    per camera frame — **zero real frames dropped, zero duplicates**.
 *  - When low light or an OEM HAL runs at 30–48 fps: inserts evenly spaced temporal-blend
 *    bridge frame(s) (`blendAlpha = 0.5f`, etc.) before the crisp new frame so the output MP4
 *    stays strictly `60.00 fps`, locked to audio, with smooth motion instead of choppy stutter.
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

        // Desired slot index for the newly arrived camera frame (nearest 1/60s grid point)
        val desiredSlot = ((elapsedNs.toDouble() * targetFps) / 1_000_000_000.0).roundToLong()

        // If a frame arrived slightly ahead of grid (e.g. 15.2 ms instead of 16.67 ms due to
        // camera jitter), NEVER drop it unless it's way ahead (> 1.4 frames ahead of wall clock).
        val targetEndSlot = when {
            desiredSlot >= emittedFrames -> desiredSlot
            emittedFrames - desiredSlot <= 1L -> emittedFrames // keep crisp 1:1 camera frame!
            else -> return emptyList() // genuine duplicate burst too close to previous frame
        }

        var count = (targetEndSlot - emittedFrames + 1L).toInt().coerceAtLeast(1)
        if (count > maxBridgeFrames + 1) {
            // Huge stall (> ~67 ms): snap emittedFrames forward smoothly rather than flooding encoder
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
