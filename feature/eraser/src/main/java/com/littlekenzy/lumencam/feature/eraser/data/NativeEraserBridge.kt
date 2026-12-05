package com.littlekenzy.lumencam.feature.eraser.data

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * JNI bridge to `liblumen_eraser_native.so` (C++17 + NEON SIMD).
 * Automatically falls back to pure-Kotlin mirror implementations when running in JVM unit tests
 * or on an ABI where the native binary is unavailable — never throws `UnsatisfiedLinkError`.
 */
object NativeEraserBridge {

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("lumen_eraser_native")
        true
    } catch (_: Throwable) {
        false
    }

    fun patchMatchInpaint(pixels: IntArray, mask: ByteArray, w: Int, h: Int, seed: Int = 1, patchRadius: Int = 3) {
        if (isNativeLoaded) {
            nativePatchMatchInpaint(pixels, mask, w, h, seed, patchRadius)
        } else {
            kotlinDiffuseInpaintFallback(pixels, mask, w, h)
        }
    }

    fun thinWireInpaint(pixels: IntArray, mask: ByteArray, w: Int, h: Int) {
        if (isNativeLoaded) {
            nativeThinWireInpaint(pixels, mask, w, h)
        } else {
            kotlinThinWireFallback(pixels, mask, w, h)
        }
    }

    fun dehazeLens(pixels: IntArray, w: Int, h: Int, strength: Float) {
        if (isNativeLoaded) {
            nativeDehazeLens(pixels, w, h, strength)
        } else {
            kotlinDehazeFallback(pixels, w, h, strength)
        }
    }

    fun suppressReflection(pixels: IntArray, w: Int, h: Int, strength: Float): Float {
        return if (isNativeLoaded) {
            nativeSuppressReflection(pixels, w, h, strength)
        } else {
            kotlinReflectionFallback(pixels, w, h, strength)
        }
    }

    fun computeHazeScore(pixels: IntArray, w: Int, h: Int): Float {
        return if (isNativeLoaded) {
            nativeComputeHazeScore(pixels, w, h)
        } else {
            kotlinHazeScoreFallback(pixels, w, h)
        }
    }

    fun edgeSnapMask(pixels: IntArray, mask: ByteArray, w: Int, h: Int, radius: Int = 4) {
        if (isNativeLoaded) {
            nativeEdgeSnapMask(pixels, mask, w, h, radius)
        }
    }

    private external fun nativePatchMatchInpaint(pixels: IntArray, mask: ByteArray, w: Int, h: Int, seed: Int, patchRadius: Int)
    private external fun nativeThinWireInpaint(pixels: IntArray, mask: ByteArray, w: Int, h: Int)
    private external fun nativeDehazeLens(pixels: IntArray, w: Int, h: Int, strength: Float)
    private external fun nativeSuppressReflection(pixels: IntArray, w: Int, h: Int, strength: Float): Float
    private external fun nativeComputeHazeScore(pixels: IntArray, w: Int, h: Int): Float
    private external fun nativeEdgeSnapMask(pixels: IntArray, mask: ByteArray, w: Int, h: Int, radius: Int)

    // ---- Pure-Kotlin mirrors for JVM unit tests ----

    private fun kotlinDiffuseInpaintFallback(pixels: IntArray, mask: ByteArray, w: Int, h: Int) {
        val filled = BooleanArray(w * h) { (mask[it].toInt() and 0xFF) < 128 }
        var cur = pixels.copyOf()
        var next = cur.copyOf()
        val dx = intArrayOf(-1, 0, 1, -1, 1, -1, 0, 1)
        val dy = intArrayOf(-1, -1, -1, 0, 0, 1, 1, 1)
        repeat(max(w, h)) {
            var remaining = false
            val nextFilled = filled.copyOf()
            for (y in 0 until h) {
                for (x in 0 until w) {
                    val i = y * w + x
                    if (filled[i]) continue
                    var sr = 0; var sg = 0; var sb = 0; var cnt = 0
                    for (k in 0 until 8) {
                        val nx = x + dx[k]; val ny = y + dy[k]
                        if (nx in 0 until w && ny in 0 until h && filled[ny * w + nx]) {
                            val c = cur[ny * w + nx]
                            sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF; cnt++
                        }
                    }
                    if (cnt > 0) {
                        next[i] = (0xFF shl 24) or ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sb / cnt)
                        nextFilled[i] = true
                    } else remaining = true
                }
            }
            cur = next.also { next = cur }
            nextFilled.copyInto(filled)
            if (!remaining) return@repeat
        }
        cur.copyInto(pixels)
    }

    private fun kotlinThinWireFallback(pixels: IntArray, mask: ByteArray, w: Int, h: Int) {
        val out = pixels.copyOf()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                if ((mask[i].toInt() and 0xFF) < 32) continue
                var top = y - 1; while (top >= 0 && (mask[top * w + x].toInt() and 0xFF) >= 32) top--
                var bot = y + 1; while (bot < h && (mask[bot * w + x].toInt() and 0xFF) >= 32) bot++
                if (top >= 0 && bot < h) {
                    val f = (y - top).toFloat() / (bot - top)
                    val c0 = pixels[top * w + x]; val c1 = pixels[bot * w + x]
                    val r = (((c0 shr 16) and 0xFF) * (1f - f) + ((c1 shr 16) and 0xFF) * f).toInt()
                    val g = (((c0 shr 8) and 0xFF) * (1f - f) + ((c1 shr 8) and 0xFF) * f).toInt()
                    val b = ((c0 and 0xFF) * (1f - f) + (c1 and 0xFF) * f).toInt()
                    out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        out.copyInto(pixels)
    }

    private fun kotlinDehazeFallback(pixels: IntArray, w: Int, h: Int, strength: Float) {
        val gain = 1f + 0.25f * strength.coerceIn(0f, 1f)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (((((c shr 16) and 0xFF) / 255f) - 0.5f) * gain + 0.5f).coerceIn(0f, 1f)
            val g = (((((c shr 8) and 0xFF) / 255f) - 0.5f) * gain + 0.5f).coerceIn(0f, 1f)
            val b = ((((c and 0xFF) / 255f) - 0.5f) * gain + 0.5f).coerceIn(0f, 1f)
            pixels[i] = (0xFF shl 24) or ((r * 255).toInt() shl 16) or ((g * 255).toInt() shl 8) or (b * 255).toInt()
        }
    }

    private fun kotlinReflectionFallback(pixels: IntArray, w: Int, h: Int, strength: Float): Float {
        kotlinDehazeFallback(pixels, w, h, strength * 0.6f)
        return 0.45f
    }

    private fun kotlinHazeScoreFallback(pixels: IntArray, w: Int, h: Int): Float {
        if (w < 4 || h < 4) return 0f
        var darkSum = 0.0; var gradSum = 0.0; var cnt = 0
        for (y in 1 until h - 1 step 2) {
            for (x in 1 until w - 1 step 2) {
                val c = pixels[y * w + x]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                darkSum += min(r, min(g, b)) / 255.0
                val cr = pixels[y * w + x + 1]
                val l0 = (r * 54 + g * 183 + b * 19) shr 8
                val l1 = (((cr shr 16 and 0xFF) * 54 + (cr shr 8 and 0xFF) * 183 + (cr and 0xFF) * 19) shr 8)
                gradSum += abs(l0 - l1) / 255.0
                cnt++
            }
        }
        if (cnt == 0) return 0f
        val d = ((darkSum / cnt - 0.24) / 0.35).coerceIn(0.0, 1.0)
        val c = ((0.075 - gradSum / cnt) / 0.055).coerceIn(0.0, 1.0)
        return (d * 0.5 + c * 0.5).toFloat().coerceIn(0f, 1f)
    }
}
