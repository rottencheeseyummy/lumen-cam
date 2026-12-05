package com.littlekenzy.lumencam.feature.cleanshot.processing

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * JNI bridge to `liblumen_cleanshot_native.so` (C++17 alignment, warping, multi-frame
 * patch-coherent background fusion & multi-band seam blending), with pure-Kotlin mirrors
 * for JVM unit tests.
 */
object NativeCleanShotBridge {

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("lumen_cleanshot_native")
        true
    } catch (_: Throwable) {
        false
    }

    fun frameQuality(pixels: IntArray, w: Int, h: Int): Float =
        if (isNativeLoaded) nativeFrameQuality(pixels, w, h) else kotlinFrameQuality(pixels, w, h)

    fun estimateHomography(refPx: IntArray, srcPx: IntArray, w: Int, h: Int, outH: FloatArray): Float =
        if (isNativeLoaded) nativeEstimateHomography(refPx, srcPx, w, h, outH) else kotlinEstimateHomography(refPx, srcPx, w, h, outH)

    fun warpFrame(src: IntArray, dst: IntArray, w: Int, h: Int, homography: FloatArray) {
        if (isNativeLoaded) nativeWarpFrame(src, dst, w, h, homography) else kotlinWarpFrame(src, dst, w, h, homography)
    }

    fun fuseBackground(
        frames: Array<IntArray>,
        personMasks: Array<ByteArray?>,
        sharpnessWeights: FloatArray,
        refIdx: Int,
        w: Int,
        h: Int,
        outPixels: IntArray,
        outSourceMap: ByteArray,
    ) {
        if (isNativeLoaded) {
            nativeFuseBackground(frames, personMasks, sharpnessWeights, refIdx, w, h, outPixels, outSourceMap)
        } else {
            kotlinFuseBackground(frames, personMasks, sharpnessWeights, refIdx, w, h, outPixels, outSourceMap)
        }
    }

    private external fun nativeFrameQuality(pixels: IntArray, w: Int, h: Int): Float
    private external fun nativeEstimateHomography(refPx: IntArray, srcPx: IntArray, w: Int, h: Int, outH: FloatArray): Float
    private external fun nativeWarpFrame(src: IntArray, dst: IntArray, w: Int, h: Int, H: FloatArray)
    private external fun nativeFuseBackground(
        frames: Array<IntArray>,
        personMasks: Array<ByteArray?>,
        sharpnessWeights: FloatArray,
        refIdx: Int,
        w: Int,
        h: Int,
        outPixels: IntArray,
        outSource: ByteArray,
    )

    // ---- Pure-Kotlin mirrors for JVM unit tests ----

    private fun luma(c: Int): Int = (((c shr 16) and 0xFF) * 54 + ((c shr 8) and 0xFF) * 183 + (c and 0xFF) * 19) shr 8

    private fun kotlinFrameQuality(pixels: IntArray, w: Int, h: Int): Float {
        if (w < 4 || h < 4) return 0f
        var lapSum = 0.0; var lumaSum = 0.0; var cnt = 0
        for (y in 1 until h - 1 step 2) {
            for (x in 1 until w - 1 step 2) {
                val c = luma(pixels[y * w + x])
                val lap = abs(4 * c - luma(pixels[y * w + x - 1]) - luma(pixels[y * w + x + 1]) -
                    luma(pixels[(y - 1) * w + x]) - luma(pixels[(y + 1) * w + x]))
                lapSum += lap; lumaSum += c; cnt++
            }
        }
        if (cnt == 0) return 0f
        val exposurePenalty = abs(lumaSum / cnt - 122.0) / 128.0
        return ((lapSum / cnt) * (1.0 - 0.35 * exposurePenalty)).toFloat()
    }

    private fun kotlinEstimateHomography(refPx: IntArray, srcPx: IntArray, w: Int, h: Int, outH: FloatArray): Float {
        var bestDx = 0; var bestDy = 0; var bestCost = Long.MAX_VALUE
        val search = min(8, min(w, h) / 6)
        for (dy in -search..search) {
            for (dx in -search..search) {
                var sad = 0L; var cnt = 0
                for (y in search until h - search step 4) {
                    for (x in search until w - search step 4) {
                        sad += abs(luma(refPx[y * w + x]) - luma(srcPx[(y + dy) * w + (x + dx)]))
                        cnt++
                    }
                }
                if (cnt > 0 && sad < bestCost) {
                    bestCost = sad; bestDx = dx; bestDy = dy
                }
            }
        }
        outH[0] = 1f; outH[1] = 0f; outH[2] = bestDx.toFloat()
        outH[3] = 0f; outH[4] = 1f; outH[5] = bestDy.toFloat()
        outH[6] = 0f; outH[7] = 0f; outH[8] = 1f
        var sq = 0.0; var cnt = 0
        for (y in search until h - search step 2) {
            for (x in search until w - search step 2) {
                val d = luma(refPx[y * w + x]) - luma(srcPx[(y + bestDy) * w + (x + bestDx)])
                sq += d * d; cnt++
            }
        }
        return if (cnt > 0) sqrt(sq / cnt).toFloat() else 0f
    }

    private fun kotlinWarpFrame(src: IntArray, dst: IntArray, w: Int, h: Int, H: FloatArray) {
        for (y in 0 until h) {
            for (x in 0 until w) {
                val sx = (H[0] * x + H[1] * y + H[2]).toInt().coerceIn(0, w - 1)
                val sy = (H[3] * x + H[4] * y + H[5]).toInt().coerceIn(0, h - 1)
                dst[y * w + x] = src[sy * w + sx]
            }
        }
    }

    private fun kotlinFuseBackground(
        frames: Array<IntArray>,
        personMasks: Array<ByteArray?>,
        sharpnessWeights: FloatArray,
        refIdx: Int,
        w: Int,
        h: Int,
        outPixels: IntArray,
        outSourceMap: ByteArray,
    ) {
        val nFrames = frames.size
        val tile = 8
        val tw = (w + tile - 1) / tile
        val th = (h + tile - 1) / tile
        for (ty in 0 until th) {
            val y0 = ty * tile; val y1 = min(h, y0 + tile)
            for (tx in 0 until tw) {
                val x0 = tx * tile; val x1 = min(w, x0 + tile)
                val cIdx = ((y0 + y1) / 2) * w + (x0 + x1) / 2
                val clean = (0 until nFrames).filter { f ->
                    val m = personMasks.getOrNull(f)
                    m == null || (m[cIdx].toInt() and 0xFF) < 128
                }
                if (clean.isEmpty()) {
                    for (y in y0 until y1) for (x in x0 until x1) {
                        val i = y * w + x
                        outPixels[i] = frames[refIdx][i]
                        outSourceMap[i] = 2
                    }
                    continue
                }
                val rList = clean.map { f -> (frames[f][cIdx] shr 16) and 0xFF }.sorted()
                val gList = clean.map { f -> (frames[f][cIdx] shr 8) and 0xFF }.sorted()
                val bList = clean.map { f -> frames[f][cIdx] and 0xFF }.sorted()
                val medR = rList[rList.size / 2]; val medG = gList[gList.size / 2]; val medB = bList[bList.size / 2]
                val chosen = clean.minBy { f ->
                    val c = frames[f][cIdx]
                    abs(((c shr 16) and 0xFF) - medR) + abs(((c shr 8) and 0xFF) - medG) + abs((c and 0xFF) - medB) -
                        (if (f == refIdx) 4f else 0f) - sharpnessWeights[f] * 2f
                }
                val srcTag: Byte = if (chosen == refIdx) 0 else 1
                for (y in y0 until y1) for (x in x0 until x1) {
                    val i = y * w + x
                    outPixels[i] = frames[chosen][i]
                    outSourceMap[i] = srcTag
                }
            }
        }
    }
}
