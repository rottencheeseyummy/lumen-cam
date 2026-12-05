package com.littlekenzy.lumencam.feature.eraser.domain

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min

/** Coordinates of one overlapping processing tile in full-image pixel space. */
data class TileSpec(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val hasMaskPixels: Boolean,
)

/**
 * Memory-safe overlapping tile splitter and cosine-feathered tile merger (Section 3).
 *
 * Splits large 12–48 MP photos into `512×512` or `1024×1024` tiles with overlap (default 64 px),
 * skips tiles that contain no masked pixels, and blends processed tiles back using separable
 * raised-cosine feather weights so tile borders are mathematically invisible.
 */
object TileEngine {

    fun computeTiles(
        imageWidth: Int,
        imageHeight: Int,
        mask: ByteArray,
        tileSize: Int = 512,
        overlapPx: Int = 64,
    ): List<TileSpec> {
        require(imageWidth > 0 && imageHeight > 0 && tileSize >= 64)
        val effTileW = min(tileSize, imageWidth)
        val effTileH = min(tileSize, imageHeight)
        val strideX = max(32, effTileW - overlapPx)
        val strideY = max(32, effTileH - overlapPx)

        val xs = buildAxisStarts(imageWidth, effTileW, strideX)
        val ys = buildAxisStarts(imageHeight, effTileH, strideY)

        val out = ArrayList<TileSpec>(xs.size * ys.size)
        for (top in ys) {
            for (left in xs) {
                var hasMask = false
                outer@ for (y in top until top + effTileH) {
                    val row = y * imageWidth
                    for (x in left until left + effTileW) {
                        if ((mask[row + x].toInt() and 0xFF) >= 32) {
                            hasMask = true
                            break@outer
                        }
                    }
                }
                out += TileSpec(left, top, effTileW, effTileH, hasMask)
            }
        }
        return out
    }

    /** Extracts ARGB pixels for a single [tile] from a full-image pixel array. */
    fun extractPixels(fullPixels: IntArray, fullWidth: Int, tile: TileSpec): IntArray {
        val dst = IntArray(tile.width * tile.height)
        for (y in 0 until tile.height) {
            System.arraycopy(fullPixels, (tile.top + y) * fullWidth + tile.left, dst, y * tile.width, tile.width)
        }
        return dst
    }

    /** Extracts mask bytes for a single [tile] from a full-image mask. */
    fun extractMask(fullMask: ByteArray, fullWidth: Int, tile: TileSpec): ByteArray {
        val dst = ByteArray(tile.width * tile.height)
        for (y in 0 until tile.height) {
            System.arraycopy(fullMask, (tile.top + y) * fullWidth + tile.left, dst, y * tile.width, tile.width)
        }
        return dst
    }

    /**
     * Merges processed overlapping tiles into [basePixels] using raised-cosine feathering along
     * interior overlap borders so adjacent tiles blend with zero seam discontinuity.
     */
    fun mergeTiles(
        basePixels: IntArray,
        fullWidth: Int,
        fullHeight: Int,
        fullMask: ByteArray,
        processedTiles: List<Pair<TileSpec, IntArray>>,
        overlapPx: Int = 64,
    ): IntArray {
        val n = fullWidth * fullHeight
        val accR = FloatArray(n)
        val accG = FloatArray(n)
        val accB = FloatArray(n)
        val accW = FloatArray(n)
        val feather = max(8, overlapPx / 2)

        for ((tile, tilePx) in processedTiles) {
            val featherLeft = tile.left > 0
            val featherRight = tile.left + tile.width < fullWidth
            val featherTop = tile.top > 0
            val featherBottom = tile.top + tile.height < fullHeight

            for (y in 0 until tile.height) {
                val wy = edgeWeight(y, tile.height, feather, featherTop, featherBottom)
                val fullY = tile.top + y
                val fullRow = fullY * fullWidth
                val tileRow = y * tile.width
                for (x in 0 until tile.width) {
                    val wx = edgeWeight(x, tile.width, feather, featherLeft, featherRight)
                    val w = max(1e-4f, wx * wy)
                    val idx = fullRow + tile.left + x
                    val c = tilePx[tileRow + x]
                    accR[idx] += ((c shr 16) and 0xFF) * w
                    accG[idx] += ((c shr 8) and 0xFF) * w
                    accB[idx] += (c and 0xFF) * w
                    accW[idx] += w
                }
            }
        }

        val out = basePixels.copyOf()
        for (i in 0 until n) {
            val w = accW[i]
            val m = fullMask[i].toInt() and 0xFF
            if (w > 0f && m > 0) {
                val inv = 1f / w
                val fr = (accR[i] * inv).toInt().coerceIn(0, 255)
                val fg = (accG[i] * inv).toInt().coerceIn(0, 255)
                val fb = (accB[i] * inv).toInt().coerceIn(0, 255)
                if (m >= 250) {
                    out[i] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                } else {
                    val alpha = m / 255f
                    val orig = basePixels[i]
                    val r = (((orig shr 16) and 0xFF) * (1f - alpha) + fr * alpha).toInt().coerceIn(0, 255)
                    val g = (((orig shr 8) and 0xFF) * (1f - alpha) + fg * alpha).toInt().coerceIn(0, 255)
                    val b = ((orig and 0xFF) * (1f - alpha) + fb * alpha).toInt().coerceIn(0, 255)
                    out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        return out
    }

    private fun edgeWeight(pos: Int, size: Int, feather: Int, fadeStart: Boolean, fadeEnd: Boolean): Float {
        var w = 1f
        if (fadeStart && pos < feather) {
            val t = pos.toFloat() / feather
            w *= (0.5 * (1.0 - cos(PI * t))).toFloat()
        }
        if (fadeEnd && pos >= size - feather) {
            val t = (size - 1 - pos).toFloat() / feather
            w *= (0.5 * (1.0 - cos(PI * t))).toFloat()
        }
        return w
    }

    private fun buildAxisStarts(total: Int, tileSize: Int, stride: Int): List<Int> {
        if (total <= tileSize) return listOf(0)
        val out = ArrayList<Int>()
        var pos = 0
        while (pos + tileSize < total) {
            out += pos
            pos += stride
        }
        val last = total - tileSize
        if (out.isEmpty() || out.last() != last) out += last
        return out
    }
}
