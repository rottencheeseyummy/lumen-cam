package com.littlekenzy.lumencam.rendering.encoder

/**
 * Strict Constant Frame Rate (CFR) PTS pacer for forced 60 fps (or target-fps) video recording.
 *
 * Guarantees that every emitted video frame carries an exact `frameIndex * 1e9 / targetFps`
 * nanosecond presentation timestamp synchronized to the wall-clock [RecordingClock]:
 *  - When the camera sensor delivers genuine 60 fps frames, each frame maps 1:1 to its exact
 *    16.666 ms slot with zero jitter.
 *  - When low-light auto-exposure or an OEM camera HAL temporarily drops sensor output below
 *    60 fps (e.g. 30–48 fps), [drainDuePtsNs] emits the missing 16.666 ms slot(s) (capped per tick
 *    to avoid bursts) so the final MP4 is strictly `60.00 fps` and stays locked to audio.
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
     * Given the current pause-adjusted recording elapsed time [elapsedNs], returns the ordered
     * list of presentation timestamps (ns) that should be encoded now (0, 1, or up to [maxBurst]
     * catch-up slots). Returns empty if recording is paused (`elapsedNs < 0`) or the next slot
     * is not due yet.
     */
    fun drainDuePtsNs(elapsedNs: Long, maxBurst: Int = 3): List<Long> {
        if (elapsedNs < 0L) return emptyList()
        if (emittedFrames == 0L) {
            emittedFrames = 1L
            lastPtsNs = 0L
            return listOf(0L)
        }

        // Next scheduled slot index based on exact rational fps cadence
        val dueSlotCount = (elapsedNs * targetFps) / 1_000_000_000L + 1L
        val missing = (dueSlotCount - emittedFrames).coerceAtLeast(0L)
        if (missing == 0L) return emptyList()

        // If a massive stall (> 12 frames) occurred, snap forward cleanly rather than freezing GL
        if (missing > 12L) {
            emittedFrames = dueSlotCount - 1L
        }
        val toEmit = minOf(dueSlotCount - emittedFrames, maxBurst.toLong()).toInt().coerceAtLeast(1)
        val out = ArrayList<Long>(toEmit)
        repeat(toEmit) {
            val pts = (emittedFrames * 1_000_000_000L) / targetFps
            if (pts > lastPtsNs) {
                lastPtsNs = pts
                out += pts
            }
            emittedFrames++
        }
        return out
    }
}
