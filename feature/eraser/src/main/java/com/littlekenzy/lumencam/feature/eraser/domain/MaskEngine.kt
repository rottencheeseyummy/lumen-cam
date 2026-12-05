package com.littlekenzy.lumencam.feature.eraser.domain

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Pure-Kotlin soft-mask algebra (0..255 byte masks) — JVM unit-testable with zero Android deps.
 * Handles brush strokes (with hardness), union/subtract, shadow/reflection mask expansion,
 * wire strokes, feathering, and normalised bounding-box extraction.
 */
object MaskEngine {

    fun createEmpty(width: Int, height: Int): ByteArray = ByteArray(width * height)

    /** Paints a circular brush stroke segment from `(x0, y0)` to `(x1, y1)` in mask pixels. */
    fun paintStroke(
        mask: ByteArray,
        width: Int,
        height: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float,
        radiusPx: Float,
        hardness: Float = 0.7f,
        erase: Boolean = false,
    ) {
        val r = radiusPx.coerceAtLeast(1f)
        val dist = hypot(x1 - x0, y1 - y0)
        val steps = max(1, ceil(dist / max(1f, r * 0.25f)).toInt())
        val hard = hardness.coerceIn(0.05f, 1f)
        val innerR = r * hard

        for (s in 0..steps) {
            val t = s.toFloat() / steps
            val cx = x0 + (x1 - x0) * t
            val cy = y0 + (y1 - y0) * t
            val minX = max(0, floor(cx - r).toInt())
            val maxX = min(width - 1, ceil(cx + r).toInt())
            val minY = max(0, floor(cy - r).toInt())
            val maxY = min(height - 1, ceil(cy + r).toInt())
            for (y in minY..maxY) {
                val dy = y - cy
                val row = y * width
                for (x in minX..maxX) {
                    val d = hypot(x - cx, dy)
                    if (d > r) continue
                    val alpha = if (d <= innerR || r <= innerR) {
                        255
                    } else {
                        val frac = 1f - ((d - innerR) / (r - innerR)).coerceIn(0f, 1f)
                        (frac * frac * (3f - 2f * frac) * 255f).toInt()
                    }
                    val idx = row + x
                    val cur = mask[idx].toInt() and 0xFF
                    mask[idx] = if (erase) {
                        max(0, cur - alpha).toByte()
                    } else {
                        max(cur, alpha).toByte()
                    }
                }
            }
        }
    }

    /** Paints a normalised rectangle `[left, top, right, bottom]` into [mask]. */
    fun fillRect(
        mask: ByteArray,
        width: Int,
        height: Int,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        value: Int = 255,
    ) {
        val x0 = (left.coerceIn(0f, 1f) * width).toInt().coerceIn(0, width - 1)
        val y0 = (top.coerceIn(0f, 1f) * height).toInt().coerceIn(0, height - 1)
        val x1 = (right.coerceIn(0f, 1f) * width).toInt().coerceIn(x0, width - 1)
        val y1 = (bottom.coerceIn(0f, 1f) * height).toInt().coerceIn(y0, height - 1)
        val b = value.coerceIn(0, 255).toByte()
        for (y in y0..y1) {
            val row = y * width
            for (x in x0..x1) mask[row + x] = b
        }
    }

    /** Combines two masks of identical size via max (union). */
    fun union(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size)
        return ByteArray(a.size) { i -> max(a[i].toInt() and 0xFF, b[i].toInt() and 0xFF).toByte() }
    }

    /** Subtracts mask [b] from [a] cleanly (clamped at 0). */
    fun subtract(a: ByteArray, b: ByteArray): ByteArray {
        require(a.size == b.size)
        return ByteArray(a.size) { i -> max(0, (a[i].toInt() and 0xFF) - (b[i].toInt() and 0xFF)).toByte() }
    }

    /** Dilates a mask by [radiusPx] pixels (separable max filter). */
    fun dilate(mask: ByteArray, width: Int, height: Int, radiusPx: Int): ByteArray {
        if (radiusPx <= 0) return mask.copyOf()
        val tmp = ByteArray(mask.size)
        val out = ByteArray(mask.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var m = 0
                val x0 = max(0, x - radiusPx)
                val x1 = min(width - 1, x + radiusPx)
                for (k in x0..x1) m = max(m, mask[row + k].toInt() and 0xFF)
                tmp[row + x] = m.toByte()
            }
        }
        for (y in 0 until height) {
            val y0 = max(0, y - radiusPx)
            val y1 = min(height - 1, y + radiusPx)
            for (x in 0 until width) {
                var m = 0
                for (k in y0..y1) m = max(m, tmp[k * width + x].toInt() and 0xFF)
                out[y * width + x] = m.toByte()
            }
        }
        return out
    }

    /**
     * Expands a person mask in the direction of cast shadows and checks the ground below the feet
     * (Section 5.1) so removing a person also cleans their ground shadow & reflection.
     */
    fun expandShadowAndFootprint(
        mask: ByteArray,
        width: Int,
        height: Int,
        lightDirX: Float = 0.25f,
        lightDirY: Float = 0.65f,
    ): ByteArray {
        val bbox = boundingBoxPx(mask, width, height) ?: return mask.copyOf()
        val objH = (bbox[3] - bbox[1]).coerceAtLeast(8)
        val shiftX = (lightDirX * objH * 0.22f).toInt()
        val shiftY = (lightDirY * objH * 0.20f).toInt().coerceAtLeast(3)
        val out = mask.copyOf()
        // Focus shadow expansion on lower 40% of the person (legs + feet + ground contact)
        val lowerStartY = bbox[1] + (objH * 0.60f).toInt()
        for (y in lowerStartY..bbox[3]) {
            val row = y * width
            for (x in bbox[0]..bbox[2]) {
                val v = mask[row + x].toInt() and 0xFF
                if (v < 128) continue
                val steps = max(1, max(abs(shiftX), abs(shiftY)))
                for (s in 1..steps) {
                    val tx = (x + shiftX * s / steps).coerceIn(0, width - 1)
                    val ty = (y + shiftY * s / steps).coerceIn(0, height - 1)
                    val idx = ty * width + tx
                    val falloff = ((1f - s.toFloat() / (steps + 1)) * 235f).toInt()
                    val cur = out[idx].toInt() and 0xFF
                    if (falloff > cur) out[idx] = falloff.toByte()
                }
            }
        }
        return out
    }

    /** Soft box feathering to guarantee smooth, invisible seams around mask boundaries. */
    fun feather(mask: ByteArray, width: Int, height: Int, radiusPx: Int): ByteArray {
        if (radiusPx <= 0) return mask.copyOf()
        val tmp = FloatArray(mask.size)
        val out = ByteArray(mask.size)
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                var sum = 0f
                var cnt = 0
                val x0 = max(0, x - radiusPx)
                val x1 = min(width - 1, x + radiusPx)
                for (k in x0..x1) { sum += (mask[row + k].toInt() and 0xFF); cnt++ }
                tmp[row + x] = sum / cnt
            }
        }
        for (y in 0 until height) {
            val y0 = max(0, y - radiusPx)
            val y1 = min(height - 1, y + radiusPx)
            for (x in 0 until width) {
                var sum = 0f
                var cnt = 0
                for (k in y0..y1) { sum += tmp[k * width + x]; cnt++ }
                out[y * width + x] = (sum / cnt).toInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /** Returns `[minX, minY, maxX, maxY]` in pixel coordinates, or `null` if mask is empty. */
    fun boundingBoxPx(mask: ByteArray, width: Int, height: Int, threshold: Int = 32): IntArray? {
        var minX = width
        var minY = height
        var maxX = -1
        var maxY = -1
        for (y in 0 until height) {
            val row = y * width
            for (x in 0 until width) {
                if ((mask[row + x].toInt() and 0xFF) >= threshold) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                }
            }
        }
        return if (maxX >= minX && maxY >= minY) intArrayOf(minX, minY, maxX, maxY) else null
    }

    fun boundingBoxNormalised(mask: ByteArray, width: Int, height: Int): FloatArray? {
        val px = boundingBoxPx(mask, width, height) ?: return null
        return floatArrayOf(
            px[0].toFloat() / width,
            px[1].toFloat() / height,
            (px[2] + 1).toFloat() / width,
            (px[3] + 1).toFloat() / height,
        )
    }

    fun coverageFraction(mask: ByteArray, threshold: Int = 32): Float {
        if (mask.isEmpty()) return 0f
        var count = 0
        for (b in mask) if ((b.toInt() and 0xFF) >= threshold) count++
        return count.toFloat() / mask.size
    }

    /** Nearest-neighbour + bilinear resize of a byte mask from `(srcW, srcH)` to `(dstW, dstH)`. */
    fun resize(src: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray {
        if (srcW == dstW && srcH == dstH) return src.copyOf()
        val out = ByteArray(dstW * dstH)
        for (y in 0 until dstH) {
            val fy = (y.toFloat() / max(1, dstH - 1)) * (srcH - 1)
            val y0 = fy.toInt().coerceIn(0, srcH - 1)
            val y1 = (y0 + 1).coerceIn(0, srcH - 1)
            val wy = fy - y0
            for (x in 0 until dstW) {
                val fx = (x.toFloat() / max(1, dstW - 1)) * (srcW - 1)
                val x0 = fx.toInt().coerceIn(0, srcW - 1)
                val x1 = (x0 + 1).coerceIn(0, srcW - 1)
                val wx = fx - x0
                val v00 = src[y0 * srcW + x0].toInt() and 0xFF
                val v10 = src[y0 * srcW + x1].toInt() and 0xFF
                val v01 = src[y1 * srcW + x0].toInt() and 0xFF
                val v11 = src[y1 * srcW + x1].toInt() and 0xFF
                val top = v00 + (v10 - v00) * wx
                val bot = v01 + (v11 - v01) * wx
                out[y * dstW + x] = (top + (bot - top) * wy).toInt().coerceIn(0, 255).toByte()
            }
        }
        return out
    }

    /** Evaluates fill quality (seam jump, blur ratio, color shift) on ARGB pixel buffers. */
    fun evaluateFillQuality(
        beforePixels: IntArray,
        afterPixels: IntArray,
        mask: ByteArray,
        width: Int,
        height: Int,
    ): FillQualityReport {
        var borderJump = 0.0
        var borderCnt = 0
        var innerGrad = 0.0
        var innerCnt = 0
        var outerGrad = 0.0
        var outerCnt = 0
        var innerLuma = 0.0
        var outerLuma = 0.0

        fun luma(c: Int): Double = ((c shr 16 and 0xFF) * 0.2126 + (c shr 8 and 0xFF) * 0.7152 + (c and 0xFF) * 0.0722) / 255.0

        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val idx = row + x
                val inside = (mask[idx].toInt() and 0xFF) >= 128
                val lc = luma(afterPixels[idx])
                val grad = abs(lc - luma(afterPixels[idx + 1])) + abs(lc - luma(afterPixels[idx + width]))
                if (inside) {
                    innerGrad += grad; innerLuma += lc; innerCnt++
                    val onEdge = (mask[idx - 1].toInt() and 0xFF) < 64 || (mask[idx + 1].toInt() and 0xFF) < 64 ||
                        (mask[idx - width].toInt() and 0xFF) < 64 || (mask[idx + width].toInt() and 0xFF) < 64
                    if (onEdge) {
                        borderJump += grad
                        borderCnt++
                    }
                } else {
                    outerGrad += grad; outerLuma += lc; outerCnt++
                }
            }
        }
        val seamScore = if (borderCnt > 0) (borderJump / borderCnt).toFloat() else 0f
        val meanOutGrad = if (outerCnt > 0) (outerGrad / outerCnt).toFloat() else 0.05f
        val meanInGrad = if (innerCnt > 0) (innerGrad / innerCnt).toFloat() else meanOutGrad
        val blurRatio = if (meanOutGrad > 0.01f) (meanInGrad / meanOutGrad).coerceIn(0f, 2f) else 1f
        val colorShift = if (innerCnt > 0 && outerCnt > 0) {
            abs((innerLuma / innerCnt) - (outerLuma / outerCnt)).toFloat()
        } else 0f

        val passed = seamScore < 0.35f && colorShift < 0.32f
        val warning = when {
            seamScore >= 0.35f -> "A visible seam was detected near the edge. Tap Try again or Refine."
            colorShift >= 0.32f -> "Slight brightness shift detected. Tap Try again or Refine."
            else -> null
        }
        return FillQualityReport(
            passed = passed,
            seamJumpScore = seamScore,
            blurRatio = blurRatio,
            colorShift = colorShift,
            warningMessage = warning,
        )
    }
}
