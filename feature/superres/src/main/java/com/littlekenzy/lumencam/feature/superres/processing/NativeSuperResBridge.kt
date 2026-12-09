package com.littlekenzy.lumencam.feature.superres.processing

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * JNI bridge to `liblumen_superres_native.so` (C++17 handheld multi-frame super-resolution:
 * sub-pixel pyramid + Lucas-Kanade tile registration, 3x3 patch-mean ghost rejection,
 * anisotropic edge-aligned kernel splatting, multi-frame Iterative Back-Projection, and
 * luma-only halo-clamped micro-contrast), with a faithful pure-Kotlin mirror for JVM unit tests.
 */
object NativeSuperResBridge {

    private const val TILE_SIZE = 16

    val isNativeLoaded: Boolean = try {
        System.loadLibrary("lumen_superres_native")
        true
    } catch (_: Throwable) {
        false
    }

    fun frameSharpness(pixels: IntArray, w: Int, h: Int): Float =
        if (isNativeLoaded) nativeFrameSharpness(pixels, w, h) else kotlinFrameSharpness(pixels, w, h)

    fun superResolve(
        frames: Array<IntArray>,
        w: Int,
        h: Int,
        upscale: Int,
        digitalZoom: Float,
        outPixels: IntArray,
        outMetrics: FloatArray,
    ): Int = if (isNativeLoaded) {
        nativeSuperResolve(frames, w, h, upscale, digitalZoom, outPixels, outMetrics)
    } else {
        kotlinSuperResolve(frames, w, h, upscale, digitalZoom, outPixels, outMetrics)
    }

    private external fun nativeFrameSharpness(pixels: IntArray, w: Int, h: Int): Float
    private external fun nativeSuperResolve(
        frames: Array<IntArray>,
        w: Int,
        h: Int,
        upscale: Int,
        digitalZoom: Float,
        outPixels: IntArray,
        outMetrics: FloatArray,
    ): Int

    // ---- Pure-Kotlin mirror of superres_native.cpp for JVM unit tests ----

    private fun argbR(c: Int): Int = (c shr 16) and 0xFF
    private fun argbG(c: Int): Int = (c shr 8) and 0xFF
    private fun argbB(c: Int): Int = c and 0xFF

    private fun packArgb(a: Int, r: Int, g: Int, b: Int): Int =
        (a.coerceIn(0, 255) shl 24) or
            (r.coerceIn(0, 255) shl 16) or
            (g.coerceIn(0, 255) shl 8) or
            b.coerceIn(0, 255)

    private fun lumaOf(c: Int): Float =
        argbR(c) * 0.2126f + argbG(c) * 0.7152f + argbB(c) * 0.0722f

    private fun kotlinFrameSharpness(px: IntArray, w: Int, h: Int): Float {
        if (w < 6 || h < 6) return 0f
        val x0 = if (w >= 20) w / 5 else 1
        val x1 = if (w >= 20) (w * 4) / 5 else w - 1
        val y0 = if (h >= 20) h / 5 else 1
        val y1 = if (h >= 20) (h * 4) / 5 else h - 1
        val step = max(1, min(w, h) / 180)

        var gradSum = 0.0
        var lumaSum = 0.0
        var cnt = 0
        var y = max(1, y0)
        while (y < min(h - 1, y1)) {
            val rowOff = y * w
            val upOff = (y - 1) * w
            val dnOff = (y + 1) * w
            var x = max(1, x0)
            while (x < min(w - 1, x1)) {
                val c = lumaOf(px[rowOff + x])
                val l = lumaOf(px[rowOff + x - 1])
                val r = lumaOf(px[rowOff + x + 1])
                val u = lumaOf(px[upOff + x])
                val d = lumaOf(px[dnOff + x])
                val gx = r - l
                val gy = d - u
                val lap = abs(4f * c - l - r - u - d)
                gradSum += sqrt((gx * gx + gy * gy).toDouble()) * 0.65 + lap * 0.35
                lumaSum += c
                cnt++
                x += step
            }
            y += step
        }
        if (cnt == 0) return 0f
        val meanLuma = lumaSum / cnt
        val exposurePenalty = abs(meanLuma - 122.0) / 128.0
        return ((gradSum / cnt) * (1.0 - 0.25 * exposurePenalty)).toFloat()
    }

    private fun downsample2x(src: FloatArray, w: Int, h: Int): Triple<FloatArray, Int, Int> {
        val ow = max(1, w / 2)
        val oh = max(1, h / 2)
        val dst = FloatArray(ow * oh)
        for (y in 0 until oh) {
            val sy0 = min(h - 1, y * 2)
            val sy1 = min(h - 1, sy0 + 1)
            for (x in 0 until ow) {
                val sx0 = min(w - 1, x * 2)
                val sx1 = min(w - 1, sx0 + 1)
                dst[y * ow + x] = 0.25f * (
                    src[sy0 * w + sx0] + src[sy0 * w + sx1] +
                        src[sy1 * w + sx0] + src[sy1 * w + sx1]
                    )
            }
        }
        return Triple(dst, ow, oh)
    }

    private fun sampleBilinearGray(img: FloatArray, w: Int, h: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = min(w - 1, x0 + 1)
        val y1 = min(h - 1, y0 + 1)
        val fx = cx - x0
        val fy = cy - y0
        val t = img[y0 * w + x0] + (img[y0 * w + x1] - img[y0 * w + x0]) * fx
        val b = img[y1 * w + x0] + (img[y1 * w + x1] - img[y1 * w + x0]) * fx
        return t + (b - t) * fy
    }

    private fun sampleBilinearRgb(px: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = min(w - 1, x0 + 1)
        val y1 = min(h - 1, y0 + 1)
        val fx = cx - x0
        val fy = cy - y0
        val c00 = px[y0 * w + x0]
        val c10 = px[y0 * w + x1]
        val c01 = px[y1 * w + x0]
        val c11 = px[y1 * w + x1]
        fun ch(shift: Int): Int {
            val v00 = (c00 shr shift) and 0xFF
            val v10 = (c10 shr shift) and 0xFF
            val v01 = (c01 shr shift) and 0xFF
            val v11 = (c11 shr shift) and 0xFF
            val t = v00 + (v10 - v00) * fx
            val b = v01 + (v11 - v01) * fx
            return (t + (b - t) * fy).roundToInt()
        }
        return packArgb(255, ch(16), ch(8), ch(0))
    }

    private fun searchIntegerWindow(
        ref: FloatArray,
        src: FloatArray,
        w: Int,
        h: Int,
        cx: Int,
        cy: Int,
        radius: Int,
    ): Pair<Int, Int> {
        val marginX = max(1, w / 8)
        val marginY = max(1, h / 8)
        val step = max(1, min(w, h) / 48)
        var bestSad = Double.MAX_VALUE
        var bestDx = cx
        var bestDy = cy
        for (dy in (cy - radius)..(cy + radius)) {
            for (dx in (cx - radius)..(cx + radius)) {
                var sad = 0.0
                var cnt = 0
                var y = marginY
                while (y < h - marginY) {
                    val sy = y + dy
                    if (sy in 0 until h) {
                        var x = marginX
                        while (x < w - marginX) {
                            val sx = x + dx
                            if (sx in 0 until w) {
                                sad += abs(ref[y * w + x] - src[sy * w + sx])
                                cnt++
                            }
                            x += step
                        }
                    }
                    y += step
                }
                if (cnt > 8) {
                    val mean = sad / cnt + 0.02 * (abs(dx) + abs(dy))
                    if (mean < bestSad) {
                        bestSad = mean
                        bestDx = dx
                        bestDy = dy
                    }
                }
            }
        }
        return bestDx to bestDy
    }

    private fun estimateGlobalFlow(
        ref0: FloatArray, ref1: FloatArray, ref2: FloatArray,
        src0: FloatArray, src1: FloatArray, src2: FloatArray,
        w0: Int, h0: Int, w1: Int, h1: Int, w2: Int, h2: Int,
    ): Triple<Float, Float, Float> {
        val r2 = (min(w2, h2) / 5).coerceIn(2, 12)
        val (dx2, dy2) = searchIntegerWindow(ref2, src2, w2, h2, 0, 0, r2)
        val (dx1, dy1) = searchIntegerWindow(ref1, src1, w1, h1, dx2 * 2, dy2 * 2, 2)
        val (dx0, dy0) = searchIntegerWindow(ref0, src0, w0, h0, dx1 * 2, dy1 * 2, 2)

        var u = dx0.toFloat()
        var v = dy0.toFloat()
        val marginX = max(2, w0 / 10)
        val marginY = max(2, h0 / 10)
        val step = max(1, min(w0, h0) / 120)

        for (iter in 0 until 6) {
            var h00 = 0.0
            var h01 = 0.0
            var h11 = 0.0
            var b0 = 0.0
            var b1 = 0.0
            var cnt = 0
            var y = marginY
            while (y < h0 - marginY) {
                val sy = y + v
                if (sy >= 1f && sy < h0 - 2f) {
                    var x = marginX
                    while (x < w0 - marginX) {
                        val sx = x + u
                        if (sx >= 1f && sx < w0 - 2f) {
                            val gx = 0.5f * (ref0[y * w0 + x + 1] - ref0[y * w0 + x - 1])
                            val gy = 0.5f * (ref0[(y + 1) * w0 + x] - ref0[(y - 1) * w0 + x])
                            val err = ref0[y * w0 + x] - sampleBilinearGray(src0, w0, h0, sx, sy)
                            h00 += gx * gx
                            h01 += gx * gy
                            h11 += gy * gy
                            b0 += gx * err
                            b1 += gy * err
                            cnt++
                        }
                        x += step
                    }
                }
                y += step
            }
            if (cnt < 8) break
            h00 += 1e-2
            h11 += 1e-2
            val det = h00 * h11 - h01 * h01
            if (abs(det) < 1e-6) break
            val du = ((h11 * b0 - h01 * b1) / det).toFloat().coerceIn(-0.75f, 0.75f)
            val dv = ((h00 * b1 - h01 * b0) / det).toFloat().coerceIn(-0.75f, 0.75f)
            u += du
            v += dv
            if (abs(du) < 0.005f && abs(dv) < 0.005f) break
        }

        var sqErr = 0.0
        var cnt = 0
        var y = marginY
        while (y < h0 - marginY) {
            val sy = y + v
            if (sy >= 0f && sy <= h0 - 1f) {
                var x = marginX
                while (x < w0 - marginX) {
                    val sx = x + u
                    if (sx >= 0f && sx <= w0 - 1f) {
                        val d = ref0[y * w0 + x] - sampleBilinearGray(src0, w0, h0, sx, sy)
                        sqErr += d * d
                        cnt++
                    }
                    x += step
                }
            }
            y += step
        }
        val rmse = if (cnt > 0) sqrt(sqErr / cnt).toFloat() else 999f
        return Triple(u, v, rmse)
    }

    private fun refineTileFlow(
        ref0: FloatArray,
        src0: FloatArray,
        w: Int,
        h: Int,
        gU: Float,
        gV: Float,
        tw: Int,
        th: Int,
    ): Pair<FloatArray, FloatArray> {
        val tileU = FloatArray(tw * th) { gU }
        val tileV = FloatArray(tw * th) { gV }
        for (ty in 0 until th) {
            val y0 = ty * TILE_SIZE
            val y1 = min(h, y0 + TILE_SIZE)
            for (tx in 0 until tw) {
                val x0 = tx * TILE_SIZE
                val x1 = min(w, x0 + TILE_SIZE)
                val tilePixels = max(1, (x1 - x0) * (y1 - y0))
                val reg = 45.0 * tilePixels
                var u = gU
                var v = gV
                val ys = max(1, y0)
                val ye = min(h - 1, y1)
                val xs = max(1, x0)
                val xe = min(w - 1, x1)
                for (iter in 0 until 4) {
                    var h00 = reg
                    var h01 = 0.0
                    var h11 = reg
                    var b0 = reg * (gU - u)
                    var b1 = reg * (gV - v)
                    var cnt = 0
                    for (y in ys until ye) {
                        val sy = y + v
                        if (sy < 0f || sy > h - 1f) continue
                        for (x in xs until xe) {
                            val sx = x + u
                            if (sx < 0f || sx > w - 1f) continue
                            val gx = 0.5f * (ref0[y * w + x + 1] - ref0[y * w + x - 1])
                            val gy = 0.5f * (ref0[(y + 1) * w + x] - ref0[(y - 1) * w + x])
                            val err = ref0[y * w + x] - sampleBilinearGray(src0, w, h, sx, sy)
                            h00 += gx * gx
                            h01 += gx * gy
                            h11 += gy * gy
                            b0 += gx * err
                            b1 += gy * err
                            cnt++
                        }
                    }
                    if (cnt < 8) break
                    val det = h00 * h11 - h01 * h01
                    if (abs(det) < 1e-6) break
                    val du = ((h11 * b0 - h01 * b1) / det).toFloat().coerceIn(-0.6f, 0.6f)
                    val dv = ((h00 * b1 - h01 * b0) / det).toFloat().coerceIn(-0.6f, 0.6f)
                    u = (u + du).coerceIn(gU - 2.25f, gU + 2.25f)
                    v = (v + dv).coerceIn(gV - 2.25f, gV + 2.25f)
                    if (abs(du) < 0.005f && abs(dv) < 0.005f) break
                }
                tileU[ty * tw + tx] = u
                tileV[ty * tw + tx] = v
            }
        }
        return tileU to tileV
    }

    private fun sampleTileFlow(
        tileU: FloatArray,
        tileV: FloatArray,
        tw: Int,
        th: Int,
        rxApprox: Float,
        ryApprox: Float,
        out: FloatArray,
    ) {
        val tx = ((rxApprox + 0.5f) / TILE_SIZE - 0.5f).coerceIn(0f, max(0, tw - 1).toFloat())
        val ty = ((ryApprox + 0.5f) / TILE_SIZE - 0.5f).coerceIn(0f, max(0, th - 1).toFloat())
        val x0 = floor(tx).toInt()
        val y0 = floor(ty).toInt()
        val x1 = min(tw - 1, x0 + 1)
        val y1 = min(th - 1, y0 + 1)
        val fx = tx - x0
        val fy = ty - y0
        fun lerp2(arr: FloatArray): Float {
            val t = arr[y0 * tw + x0] + (arr[y0 * tw + x1] - arr[y0 * tw + x0]) * fx
            val b = arr[y1 * tw + x0] + (arr[y1 * tw + x1] - arr[y1 * tw + x0]) * fx
            return t + (b - t) * fy
        }
        out[0] = lerp2(tileU)
        out[1] = lerp2(tileV)
    }

    private data class ValidFrameData(
        val frameIdx: Int,
        val weight: Float,
        val gU: Float,
        val gV: Float,
        val tileU: FloatArray,
        val tileV: FloatArray,
        val robustness: ByteArray,
    )

    private fun kotlinSuperResolve(
        frames: Array<IntArray>,
        w: Int,
        h: Int,
        upscale: Int,
        digitalZoom: Float,
        outPixels: IntArray,
        outMetrics: FloatArray,
    ): Int {
        val nFrames = frames.size
        if (nFrames <= 0 || w <= 0 || h <= 0 || upscale < 1) return 0

        val sharpScores = FloatArray(nFrames) { kotlinFrameSharpness(frames[it], w, h) }
        var refIdx = 0
        var bestSharp = -1f
        for (i in 0 until nFrames) {
            if (sharpScores[i] > bestSharp) {
                bestSharp = sharpScores[i]
                refIdx = i
            }
        }

        val nPix = w * h
        val refPx = frames[refIdx]
        val refL0 = FloatArray(nPix) { lumaOf(refPx[it]) }
        val (refL1, w1, h1) = downsample2x(refL0, w, h)
        val (refL2, w2, h2) = downsample2x(refL1, w1, h1)

        val refMeanR = FloatArray(nPix)
        val refMeanG = FloatArray(nPix)
        val refMeanB = FloatArray(nPix)
        val refSigma = FloatArray(nPix)
        for (y in 0 until h) {
            val ym = max(0, y - 1)
            val yp = min(h - 1, y + 1)
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                var sr = 0f
                var sg = 0f
                var sb = 0f
                var sl = 0f
                var sl2 = 0f
                for (yy in ym..yp) {
                    for (xx in xm..xp) {
                        val c = refPx[yy * w + xx]
                        sr += argbR(c)
                        sg += argbG(c)
                        sb += argbB(c)
                        val l = refL0[yy * w + xx]
                        sl += l
                        sl2 += l * l
                    }
                }
                val invCnt = 1f / ((xp - xm + 1) * (yp - ym + 1)).toFloat()
                val idx = y * w + x
                refMeanR[idx] = sr * invCnt
                refMeanG[idx] = sg * invCnt
                refMeanB[idx] = sb * invCnt
                val meanL = sl * invCnt
                refSigma[idx] = sqrt(max(0f, sl2 * invCnt - meanL * meanL))
            }
        }

        val rawJxx = FloatArray(nPix)
        val rawJxy = FloatArray(nPix)
        val rawJyy = FloatArray(nPix)
        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val gx = (
                    -refL0[(y - 1) * w + (x - 1)] + refL0[(y - 1) * w + (x + 1)] -
                        2f * refL0[y * w + (x - 1)] + 2f * refL0[y * w + (x + 1)] -
                        refL0[(y + 1) * w + (x - 1)] + refL0[(y + 1) * w + (x + 1)]
                    ) * 0.125f
                val gy = (
                    -refL0[(y - 1) * w + (x - 1)] - 2f * refL0[(y - 1) * w + x] - refL0[(y - 1) * w + (x + 1)] +
                        refL0[(y + 1) * w + (x - 1)] + 2f * refL0[(y + 1) * w + x] + refL0[(y + 1) * w + (x + 1)]
                    ) * 0.125f
                val idx = y * w + x
                rawJxx[idx] = gx * gx
                rawJxy[idx] = gx * gy
                rawJyy[idx] = gy * gy
            }
        }

        val knx = FloatArray(nPix)
        val kny = FloatArray(nPix)
        val kInvPerp = FloatArray(nPix)
        val kInvPar = FloatArray(nPix)
        val detailGain = FloatArray(nPix)
        for (y in 0 until h) {
            val ym = max(0, y - 1)
            val yp = min(h - 1, y + 1)
            for (x in 0 until w) {
                val xm = max(0, x - 1)
                val xp = min(w - 1, x + 1)
                var jxx = 0f
                var jxy = 0f
                var jyy = 0f
                for (yy in ym..yp) {
                    for (xx in xm..xp) {
                        val k = yy * w + xx
                        jxx += rawJxx[k]
                        jxy += rawJxy[k]
                        jyy += rawJyy[k]
                    }
                }
                val invCnt = 1f / ((xp - xm + 1) * (yp - ym + 1)).toFloat()
                jxx *= invCnt
                jxy *= invCnt
                jyy *= invCnt
                val diff = jxx - jyy
                val d = sqrt(diff * diff + 4f * jxy * jxy)
                val l1 = 0.5f * (jxx + jyy + d)
                val l2 = 0.5f * (jxx + jyy - d)
                val coh = (l1 - l2) / (l1 + l2 + 25f)
                var nx = 1f
                var ny = 0f
                if (d > 1e-4f) {
                    val theta = 0.5f * atan2(2f * jxy, diff)
                    nx = cos(theta)
                    ny = sin(theta)
                }
                val sigPerp = 0.44f - 0.17f * coh
                val sigPar = 0.44f + 0.10f * coh
                val idx = y * w + x
                detailGain[idx] = (((jxx + jyy) - 180f) / 650f).coerceIn(0.08f, 1f)
                knx[idx] = nx
                kny[idx] = ny
                kInvPerp[idx] = 0.5f / (sigPerp * sigPerp)
                kInvPar[idx] = 0.5f / (sigPar * sigPar)
            }
        }

        val tw = (w + TILE_SIZE - 1) / TILE_SIZE
        val th = (h + TILE_SIZE - 1) / TILE_SIZE
        val validFrames = ArrayList<ValidFrameData>(nFrames)
        validFrames += ValidFrameData(
            frameIdx = refIdx,
            weight = 1.25f,
            gU = 0f,
            gV = 0f,
            tileU = FloatArray(tw * th),
            tileV = FloatArray(tw * th),
            robustness = ByteArray(nPix) { 0xFF.toByte() },
        )

        var sumSubPixelShift = 0.0
        var sumRmse = 0.0
        var altUsedCount = 0
        val flowTmp = FloatArray(2)

        for (f in 0 until nFrames) {
            if (f == refIdx) continue
            val srcPx = frames[f]
            val srcL0 = FloatArray(nPix) { lumaOf(srcPx[it]) }
            val (srcL1, sw1, sh1) = downsample2x(srcL0, w, h)
            val (srcL2, sw2, sh2) = downsample2x(srcL1, sw1, sh1)
            val (gU, gV, rmse) = estimateGlobalFlow(refL0, refL1, refL2, srcL0, srcL1, srcL2, w, h, w1, h1, w2, h2)
            if (rmse > 28f || abs(gU) > w * 0.14f || abs(gV) > h * 0.14f) continue

            val (tileU, tileV) = refineTileFlow(refL0, srcL0, w, h, gU, gV, tw, th)
            val rob = ByteArray(nPix)
            for (y in 0 until h) {
                val ym = max(0, y - 1)
                val yp = min(h - 1, y + 1)
                for (x in 0 until w) {
                    val xm = max(0, x - 1)
                    val xp = min(w - 1, x + 1)
                    sampleTileFlow(tileU, tileV, tw, th, x - gU, y - gV, flowTmp)
                    val rx = x - flowTmp[0]
                    val ry = y - flowTmp[1]
                    if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) continue
                    var sr = 0f
                    var sg = 0f
                    var sb = 0f
                    for (yy in ym..yp) {
                        for (xx in xm..xp) {
                            val c = srcPx[yy * w + xx]
                            sr += argbR(c)
                            sg += argbG(c)
                            sb += argbB(c)
                        }
                    }
                    val invCnt = 1f / ((xp - xm + 1) * (yp - ym + 1)).toFloat()
                    val mr = sr * invCnt
                    val mg = sg * invCnt
                    val mb = sb * invCnt
                    val rr = sampleBilinearGray(refMeanR, w, h, rx, ry)
                    val rg = sampleBilinearGray(refMeanG, w, h, rx, ry)
                    val rb = sampleBilinearGray(refMeanB, w, h, rx, ry)
                    val sigma0 = sampleBilinearGray(refSigma, w, h, rx, ry)
                    val diff = (abs(mr - rr) + abs(mg - rg) + abs(mb - rb)) / 3f
                    val tau = max(10f, 1.8f * sigma0 + 7f)
                    val rWeight = when {
                        diff <= tau -> 1f
                        diff >= 2.2f * tau -> 0f
                        else -> 1f - (diff - tau) / (1.2f * tau)
                    }
                    rob[y * w + x] = (rWeight * 255f).roundToInt().coerceIn(0, 255).toByte()
                }
            }

            val sharpRatio = if (bestSharp > 1e-3f) sharpScores[f] / bestSharp else 1f
            val fWeight = 0.45f + 0.55f * sharpRatio.coerceIn(0.35f, 1.1f)
            val fx = abs(gU - round(gU))
            val fy = abs(gV - round(gV))
            sumSubPixelShift += sqrt((fx * fx + fy * fy).toDouble())
            sumRmse += rmse
            altUsedCount++

            validFrames += ValidFrameData(f, fWeight, gU, gV, tileU, tileV, rob)
        }

        val outW = w * upscale
        val outH = h * upscale
        val outPix = outW * outH
        val invS = 1f / upscale
        val splatRad = ceil(1.1f * upscale).toInt()

        val accR = FloatArray(outPix)
        val accG = FloatArray(outPix)
        val accB = FloatArray(outPix)
        val accW = FloatArray(outPix)

        for (vf in validFrames) {
            val srcPx = frames[vf.frameIdx]
            val isRef = vf.frameIdx == refIdx
            for (sy in 0 until h) {
                for (sx in 0 until w) {
                    val sIdx = sy * w + sx
                    val rWeight = if (isRef) 1f else (vf.robustness[sIdx].toInt() and 0xFF) / 255f
                    if (rWeight < 0.02f) continue
                    var u = 0f
                    var v = 0f
                    if (!isRef) {
                        sampleTileFlow(vf.tileU, vf.tileV, tw, th, sx - vf.gU, sy - vf.gV, flowTmp)
                        u = flowTmp[0]
                        v = flowTmp[1]
                    }
                    val rx = sx - u
                    val ry = sy - v
                    if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) continue

                    val ox = (rx + 0.5f) * upscale - 0.5f
                    val oy = (ry + 0.5f) * upscale - 0.5f

                    val rxi = rx.roundToInt().coerceIn(0, w - 1)
                    val ryi = ry.roundToInt().coerceIn(0, h - 1)
                    val kIdx = ryi * w + rxi
                    val nx = knx[kIdx]
                    val ny = kny[kIdx]
                    val tx = -ny
                    val ty = nx
                    val invPerp = kInvPerp[kIdx]
                    val invPar = kInvPar[kIdx]

                    val hx0 = max(0, floor(ox).toInt() - splatRad)
                    val hx1 = min(outW - 1, ceil(ox).toInt() + splatRad)
                    val hy0 = max(0, floor(oy).toInt() - splatRad)
                    val hy1 = min(outH - 1, ceil(oy).toInt() + splatRad)

                    val c = srcPx[sIdx]
                    val cr = argbR(c).toFloat()
                    val cg = argbG(c).toFloat()
                    val cb = argbB(c).toFloat()
                    val baseW = vf.weight * rWeight

                    for (hy in hy0..hy1) {
                        val dyLr = (hy - oy) * invS
                        for (hx in hx0..hx1) {
                            val dxLr = (hx - ox) * invS
                            val dPerp = dxLr * nx + dyLr * ny
                            val dPar = dxLr * tx + dyLr * ty
                            val expo = dPerp * dPerp * invPerp + dPar * dPar * invPar
                            if (expo > 6.5f) continue
                            val kw = baseW * exp(-expo)
                            val oIdx = hy * outW + hx
                            accR[oIdx] += cr * kw
                            accG[oIdx] += cg * kw
                            accB[oIdx] += cb * kw
                            accW[oIdx] += kw
                        }
                    }
                }
            }
        }

        val hrR = ShortArray(outPix)
        val hrG = ShortArray(outPix)
        val hrB = ShortArray(outPix)
        for (hy in 0 until outH) {
            val ryFb = (hy + 0.5f) * invS - 0.5f
            for (hx in 0 until outW) {
                val oIdx = hy * outW + hx
                val wt = accW[oIdx]
                val fr: Float
                val fg: Float
                val fb: Float
                if (wt > 1e-4f) {
                    val invW = 1f / wt
                    fr = accR[oIdx] * invW
                    fg = accG[oIdx] * invW
                    fb = accB[oIdx] * invW
                } else {
                    val rxFb = (hx + 0.5f) * invS - 0.5f
                    val c = sampleBilinearRgb(refPx, w, h, rxFb, ryFb)
                    fr = argbR(c).toFloat()
                    fg = argbG(c).toFloat()
                    fb = argbB(c).toFloat()
                }
                hrR[oIdx] = (fr * 16f).roundToInt().coerceIn(0, 4080).toShort()
                hrG[oIdx] = (fg * 16f).roundToInt().coerceIn(0, 4080).toShort()
                hrB[oIdx] = (fb * 16f).roundToInt().coerceIn(0, 4080).toShort()
            }
        }

        // Multi-frame Iterative Back-Projection (3 iterations)
        val halfFoot = 0.5f * upscale
        val ibpAlpha = 0.75f
        for (iter in 0 until 3) {
            accR.fill(0f)
            accG.fill(0f)
            accB.fill(0f)
            accW.fill(0f)

            for (vf in validFrames) {
                val srcPx = frames[vf.frameIdx]
                val isRef = vf.frameIdx == refIdx
                for (sy in 0 until h) {
                    for (sx in 0 until w) {
                        val sIdx = sy * w + sx
                        val rWeight = if (isRef) 1f else (vf.robustness[sIdx].toInt() and 0xFF) / 255f
                        if (rWeight < 0.05f) continue
                        var u = 0f
                        var v = 0f
                        if (!isRef) {
                            sampleTileFlow(vf.tileU, vf.tileV, tw, th, sx - vf.gU, sy - vf.gV, flowTmp)
                            u = flowTmp[0]
                            v = flowTmp[1]
                        }
                        val rx = sx - u
                        val ry = sy - v
                        if (rx < -0.5f || rx > w - 0.5f || ry < -0.5f || ry > h - 0.5f) continue

                        val ox = (rx + 0.5f) * upscale - 0.5f
                        val oy = (ry + 0.5f) * upscale - 0.5f
                        val fLeft = ox - halfFoot
                        val fRight = ox + halfFoot
                        val fTop = oy - halfFoot
                        val fBot = oy + halfFoot
                        val hx0 = max(0, floor(fLeft + 0.5f).toInt())
                        val hx1 = min(outW - 1, ceil(fRight - 0.5f).toInt())
                        val hy0 = max(0, floor(fTop + 0.5f).toInt())
                        val hy1 = min(outH - 1, ceil(fBot - 0.5f).toInt())

                        var predR = 0f
                        var predG = 0f
                        var predB = 0f
                        var psfSum = 0f
                        for (hy in hy0..hy1) {
                            val wy = min(hy + 0.5f, fBot) - max(hy - 0.5f, fTop)
                            if (wy <= 0f) continue
                            for (hx in hx0..hx1) {
                                val wx = min(hx + 0.5f, fRight) - max(hx - 0.5f, fLeft)
                                if (wx <= 0f) continue
                                val pW = wx * wy
                                val oIdx = hy * outW + hx
                                predR += hrR[oIdx] * pW
                                predG += hrG[oIdx] * pW
                                predB += hrB[oIdx] * pW
                                psfSum += pW
                            }
                        }
                        if (psfSum < 1e-4f) continue
                        val invPsf = (1f / 16f) / psfSum
                        predR *= invPsf
                        predG *= invPsf
                        predB *= invPsf

                        val c = srcPx[sIdx]
                        val resR = (argbR(c) - predR).coerceIn(-48f, 48f)
                        val resG = (argbG(c) - predG).coerceIn(-48f, 48f)
                        val resB = (argbB(c) - predB).coerceIn(-48f, 48f)
                        val bpScale = vf.weight * rWeight

                        for (hy in hy0..hy1) {
                            val wy = min(hy + 0.5f, fBot) - max(hy - 0.5f, fTop)
                            if (wy <= 0f) continue
                            for (hx in hx0..hx1) {
                                val wx = min(hx + 0.5f, fRight) - max(hx - 0.5f, fLeft)
                                if (wx <= 0f) continue
                                val pW = wx * wy * bpScale
                                val oIdx = hy * outW + hx
                                accR[oIdx] += resR * pW
                                accG[oIdx] += resG * pW
                                accB[oIdx] += resB * pW
                                accW[oIdx] += pW
                            }
                        }
                    }
                }
            }

            for (hy in 0 until outH) {
                val lrRow = min(h - 1, hy / upscale) * w
                for (hx in 0 until outW) {
                    val oIdx = hy * outW + hx
                    val wt = accW[oIdx]
                    if (wt > 1e-4f) {
                        val dg = detailGain[lrRow + min(w - 1, hx / upscale)]
                        val scale = (ibpAlpha * dg * 16f) / wt
                        hrR[oIdx] = (hrR[oIdx] + accR[oIdx] * scale).roundToInt().coerceIn(0, 4080).toShort()
                        hrG[oIdx] = (hrG[oIdx] + accG[oIdx] * scale).roundToInt().coerceIn(0, 4080).toShort()
                        hrB[oIdx] = (hrB[oIdx] + accB[oIdx] * scale).roundToInt().coerceIn(0, 4080).toShort()
                    }
                }
            }
        }

        // Luma-only halo-clamped optical micro-contrast
        val hrY = FloatArray(outPix) {
            (hrR[it] * 0.2126f + hrG[it] * 0.7152f + hrB[it] * 0.0722f) / 16f
        }
        val sharpenAmt = (0.14f + 0.03f * max(0f, digitalZoom - 1.5f)).coerceIn(0.14f, 0.26f)
        for (y in 0 until outH) {
            val ym = max(0, y - 1)
            val yp = min(outH - 1, y + 1)
            val lrRow = min(h - 1, y / upscale) * w
            for (x in 0 until outW) {
                val xm = max(0, x - 1)
                val xp = min(outW - 1, x + 1)
                val idx = y * outW + x
                val centerY = hrY[idx]
                val blurY = (
                    hrY[ym * outW + xm] + 2f * hrY[ym * outW + x] + hrY[ym * outW + xp] +
                        2f * hrY[y * outW + xm] + 4f * centerY + 2f * hrY[y * outW + xp] +
                        hrY[yp * outW + xm] + 2f * hrY[yp * outW + x] + hrY[yp * outW + xp]
                    ) / 16f
                var minY = centerY
                var maxY = centerY
                for (yy in ym..yp) {
                    for (xx in xm..xp) {
                        val lv = hrY[yy * outW + xx]
                        if (lv < minY) minY = lv
                        if (lv > maxY) maxY = lv
                    }
                }
                val dg = detailGain[lrRow + min(w - 1, x / upscale)]
                val sharpY = (centerY + (sharpenAmt * dg) * (centerY - blurY)).coerceIn(minY - 6f, maxY + 6f)
                val deltaY = sharpY - centerY
                val r = (hrR[idx] / 16f + deltaY).roundToInt()
                val g = (hrG[idx] / 16f + deltaY).roundToInt()
                val b = (hrB[idx] / 16f + deltaY).roundToInt()
                outPixels[idx] = packArgb(255, r, g, b)
            }
        }

        val fusedCount = altUsedCount + 1
        if (outMetrics.size >= 5) {
            outMetrics[0] = refIdx.toFloat()
            outMetrics[1] = fusedCount.toFloat()
            outMetrics[2] = if (altUsedCount > 0) (sumSubPixelShift / altUsedCount).toFloat() else 0f
            outMetrics[3] = if (altUsedCount > 0) (sumRmse / altUsedCount).toFloat() else 0f
            outMetrics[4] = upscale.toFloat()
        }
        return fusedCount
    }
}
