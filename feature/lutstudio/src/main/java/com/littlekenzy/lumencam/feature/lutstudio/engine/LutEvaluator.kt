package com.littlekenzy.lumencam.feature.lutstudio.engine

import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutFormat
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/**
 * Pure-Kotlin 1D/3D LUT mathematical engine:
 *  - Exact **tetrahedral interpolation** (all 6 simplices) and **trilinear interpolation**
 *  - 1D pre-LUT shaper evaluation (for Cinespace `.csp`)
 *  - Arbitrary cube resampling (e.g. 65 -> 33 downsampling on Low/Mid devices, 1D -> 3D)
 *  - Multi-LUT stack pre-combiner (up to 3 LUTs baked into 1 single 3D cube for 1 GPU lookup)
 *  - Full LumenCam Look Baker (samples LookAdjustments + ToneCurve + Hue-vs-Sat + stacked LUTs
 *    onto a 17/33/65 identity lattice; spatial effects excluded and listed to the user)
 *  - Reference-image histogram Colour Match solver
 *  - Deterministic SHA-256 content hashing for deduplication & GPU texture caching
 */
object LutEvaluator {

    /** Creates an exact identity 3D LUT of size [size]³ (R fastest, G middle, B slowest). */
    fun identity3D(size: Int, title: String = "Identity"): LutData {
        require(size in 2..129) { "Unsupported 3D LUT size $size" }
        val data = FloatArray(size * size * size * 3)
        val inv = 1f / (size - 1)
        var idx = 0
        for (b in 0 until size) {
            val bf = b * inv
            for (g in 0 until size) {
                val gf = g * inv
                for (r in 0 until size) {
                    data[idx++] = r * inv
                    data[idx++] = gf
                    data[idx++] = bf
                }
            }
        }
        return LutData(
            title = title,
            type = LutType.LUT_3D,
            size = size,
            data = data,
            contentHash = sha256FloatArray(data, size),
        )
    }

    /** Creates an identity 1D LUT of [size] points. */
    fun identity1D(size: Int, title: String = "Identity 1D"): LutData {
        require(size in 2..65536)
        val data = FloatArray(size * 3)
        val inv = 1f / (size - 1)
        for (i in 0 until size) {
            val v = i * inv
            data[i * 3] = v
            data[i * 3 + 1] = v
            data[i * 3 + 2] = v
        }
        return LutData(
            title = title,
            type = LutType.LUT_1D,
            size = size,
            data = data,
            contentHash = sha256FloatArray(data, size),
        )
    }

    /** Evaluates [lut] at normalized RGB `(r, g, b)` into [out] using tetrahedral or trilinear interpolation. */
    fun evaluate(
        lut: LutData,
        rIn: Float,
        gIn: Float,
        bIn: Float,
        out: FloatArray,
        tetrahedral: Boolean = true,
    ) {
        val dMin = lut.domainMin
        val dMax = lut.domainMax
        var r = ((rIn - dMin[0]) / max(dMax[0] - dMin[0], 1e-6f)).coerceIn(0f, 1f)
        var g = ((gIn - dMin[1]) / max(dMax[1] - dMin[1], 1e-6f)).coerceIn(0f, 1f)
        var b = ((bIn - dMin[2]) / max(dMax[2] - dMin[2], 1e-6f)).coerceIn(0f, 1f)

        // Optional Cinespace 1D pre-shaper LUT
        val pre = lut.preLut1D
        if (pre != null && lut.preLutSize >= 2) {
            r = eval1DChannel(pre, lut.preLutSize, 0, r)
            g = eval1DChannel(pre, lut.preLutSize, 1, g)
            b = eval1DChannel(pre, lut.preLutSize, 2, b)
        }

        if (lut.type == LutType.LUT_1D) {
            out[0] = eval1DChannel(lut.data, lut.size, 0, r)
            out[1] = eval1DChannel(lut.data, lut.size, 1, g)
            out[2] = eval1DChannel(lut.data, lut.size, 2, b)
            return
        }

        if (tetrahedral) {
            eval3DTetrahedral(lut.data, lut.size, r, g, b, out)
        } else {
            eval3DTrilinear(lut.data, lut.size, r, g, b, out)
        }
    }

    private fun eval1DChannel(table: FloatArray, size: Int, ch: Int, x: Float): Float {
        val pos = x.coerceIn(0f, 1f) * (size - 1)
        val i0 = floor(pos).toInt().coerceIn(0, size - 1)
        val i1 = min(i0 + 1, size - 1)
        val f = pos - i0
        val v0 = table[i0 * 3 + ch]
        val v1 = table[i1 * 3 + ch]
        return v0 + (v1 - v0) * f
    }

    /**
     * Exact 6-tetrahedra 3D LUT interpolation (Sakamoto / ISO 17321 / ACES reference).
     * Eliminates cross-channel hue shift on saturated primaries compared to trilinear.
     */
    fun eval3DTetrahedral(
        data: FloatArray,
        size: Int,
        r: Float,
        g: Float,
        b: Float,
        out: FloatArray,
    ) {
        val maxIdx = size - 1
        val rx = r.coerceIn(0f, 1f) * maxIdx
        val gx = g.coerceIn(0f, 1f) * maxIdx
        val bx = b.coerceIn(0f, 1f) * maxIdx

        val r0 = floor(rx).toInt().coerceIn(0, maxIdx)
        val g0 = floor(gx).toInt().coerceIn(0, maxIdx)
        val b0 = floor(bx).toInt().coerceIn(0, maxIdx)
        val r1 = min(r0 + 1, maxIdx)
        val g1 = min(g0 + 1, maxIdx)
        val b1 = min(b0 + 1, maxIdx)

        val dr = rx - r0
        val dg = gx - g0
        val db = bx - b0

        val s2 = size * size
        fun idx(ri: Int, gi: Int, bi: Int) = (bi * s2 + gi * size + ri) * 3

        val i000 = idx(r0, g0, b0)
        val i111 = idx(r1, g1, b1)

        // Determine which of the 6 tetrahedra contains (dr, dg, db)
        when {
            dr >= dg -> when {
                dg >= db -> {
                    // T1: dr >= dg >= db
                    val i100 = idx(r1, g0, b0)
                    val i110 = idx(r1, g1, b0)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c100 = data[i100 + c]
                        val c110 = data[i110 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c100 - c000) * dr + (c110 - c100) * dg + (c111 - c110) * db
                    }
                }
                dr >= db -> {
                    // T2: dr >= db > dg
                    val i100 = idx(r1, g0, b0)
                    val i101 = idx(r1, g0, b1)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c100 = data[i100 + c]
                        val c101 = data[i101 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c100 - c000) * dr + (c111 - c101) * dg + (c101 - c100) * db
                    }
                }
                else -> {
                    // T3: db > dr >= dg
                    val i001 = idx(r0, g0, b1)
                    val i101 = idx(r1, g0, b1)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c001 = data[i001 + c]
                        val c101 = data[i101 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c101 - c001) * dr + (c111 - c101) * dg + (c001 - c000) * db
                    }
                }
            }
            else -> when {
                db >= dg -> {
                    // T4: db >= dg > dr
                    val i001 = idx(r0, g0, b1)
                    val i011 = idx(r0, g1, b1)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c001 = data[i001 + c]
                        val c011 = data[i011 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c111 - c011) * dr + (c011 - c001) * dg + (c001 - c000) * db
                    }
                }
                db >= dr -> {
                    // T5: dg > db >= dr
                    val i010 = idx(r0, g1, b0)
                    val i011 = idx(r0, g1, b1)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c010 = data[i010 + c]
                        val c011 = data[i011 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c111 - c011) * dr + (c010 - c000) * dg + (c011 - c010) * db
                    }
                }
                else -> {
                    // T6: dg > dr > db
                    val i010 = idx(r0, g1, b0)
                    val i110 = idx(r1, g1, b0)
                    for (c in 0..2) {
                        val c000 = data[i000 + c]; val c010 = data[i010 + c]
                        val c110 = data[i110 + c]; val c111 = data[i111 + c]
                        out[c] = c000 + (c110 - c010) * dr + (c010 - c000) * dg + (c111 - c110) * db
                    }
                }
            }
        }
    }

    fun eval3DTrilinear(
        data: FloatArray,
        size: Int,
        r: Float,
        g: Float,
        b: Float,
        out: FloatArray,
    ) {
        val maxIdx = size - 1
        val rx = r.coerceIn(0f, 1f) * maxIdx
        val gx = g.coerceIn(0f, 1f) * maxIdx
        val bx = b.coerceIn(0f, 1f) * maxIdx

        val r0 = floor(rx).toInt().coerceIn(0, maxIdx)
        val g0 = floor(gx).toInt().coerceIn(0, maxIdx)
        val b0 = floor(bx).toInt().coerceIn(0, maxIdx)
        val r1 = min(r0 + 1, maxIdx)
        val g1 = min(g0 + 1, maxIdx)
        val b1 = min(b0 + 1, maxIdx)

        val dr = rx - r0
        val dg = gx - g0
        val db = bx - b0

        val s2 = size * size
        fun idx(ri: Int, gi: Int, bi: Int) = (bi * s2 + gi * size + ri) * 3

        val i000 = idx(r0, g0, b0); val i100 = idx(r1, g0, b0)
        val i010 = idx(r0, g1, b0); val i110 = idx(r1, g1, b0)
        val i001 = idx(r0, g0, b1); val i101 = idx(r1, g0, b1)
        val i011 = idx(r0, g1, b1); val i111 = idx(r1, g1, b1)

        for (c in 0..2) {
            val c00 = data[i000 + c] + (data[i100 + c] - data[i000 + c]) * dr
            val c10 = data[i010 + c] + (data[i110 + c] - data[i010 + c]) * dr
            val c01 = data[i001 + c] + (data[i101 + c] - data[i001 + c]) * dr
            val c11 = data[i011 + c] + (data[i111 + c] - data[i011 + c]) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            out[c] = c0 + (c1 - c0) * db
        }
    }

    /**
     * Converts any 1D or 3D LUT (including `.csp` with 1D pre-LUT or 65pt LUT downsampled to 33pt)
     * into a normalized `[0, 1]` 3D LUT of size [targetSize]³ ready for GPU upload or export.
     */
    fun toUniform3D(lut: LutData, targetSize: Int = lut.size.coerceIn(17, 65), tetrahedral: Boolean = true): LutData {
        if (lut.type == LutType.LUT_3D && lut.size == targetSize && lut.preLut1D == null &&
            lut.domainMin.all { abs(it) < 1e-6f } && lut.domainMax.all { abs(it - 1f) < 1e-6f }
        ) {
            return lut
        }
        val out = FloatArray(targetSize * targetSize * targetSize * 3)
        val tmp = FloatArray(3)
        val inv = 1f / (targetSize - 1)
        var idx = 0
        for (b in 0 until targetSize) {
            val bf = b * inv
            for (g in 0 until targetSize) {
                val gf = g * inv
                for (r in 0 until targetSize) {
                    evaluate(lut, r * inv, gf, bf, tmp, tetrahedral = tetrahedral)
                    out[idx++] = tmp[0]
                    out[idx++] = tmp[1]
                    out[idx++] = tmp[2]
                }
            }
        }
        return lut.copy(
            type = LutType.LUT_3D,
            size = targetSize,
            data = out,
            domainMin = floatArrayOf(0f, 0f, 0f),
            domainMax = floatArrayOf(1f, 1f, 1f),
            preLut1D = null,
            preLutSize = 0,
            contentHash = sha256FloatArray(out, targetSize),
        )
    }

    /**
     * Pre-combines 1..3 stacked LUTs (with per-LUT intensity & optional input-space conversion)
     * into ONE single 3D LUT of size [targetSize]³ so the GPU always pays 1 texture lookup (Section 5).
     */
    fun combineStack(
        layers: List<Pair<LutData, Float>>,
        targetSize: Int = 33,
        workingSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
        tetrahedral: Boolean = true,
    ): LutData {
        if (layers.isEmpty()) return identity3D(targetSize, "Identity")
        val out = FloatArray(targetSize * targetSize * targetSize * 3)
        val tmp = FloatArray(3)
        val conv = FloatArray(3)
        val inv = 1f / (targetSize - 1)
        var idx = 0
        for (b in 0 until targetSize) {
            val bf = b * inv
            for (g in 0 until targetSize) {
                val gf = g * inv
                for (r in 0 until targetSize) {
                    var cr = r * inv
                    var cg = gf
                    var cb = bf
                    for ((lut, rawIntensity) in layers) {
                        val intensity = rawIntensity.coerceIn(0f, 1f)
                        if (intensity <= 0.0001f) continue
                        val inR: Float; val inG: Float; val inB: Float
                        if (lut.inputSpace != workingSpace) {
                            ColorSpaceTransforms.convertRgb(cr, cg, cb, workingSpace, lut.inputSpace, conv)
                            inR = conv[0]; inG = conv[1]; inB = conv[2]
                        } else {
                            inR = cr; inG = cg; inB = cb
                        }
                        evaluate(lut, inR, inG, inB, tmp, tetrahedral = tetrahedral)
                        val outR: Float; val outG: Float; val outB: Float
                        if (lut.outputSpace != workingSpace) {
                            ColorSpaceTransforms.convertRgb(tmp[0], tmp[1], tmp[2], lut.outputSpace, workingSpace, conv)
                            outR = conv[0]; outG = conv[1]; outB = conv[2]
                        } else {
                            outR = tmp[0]; outG = tmp[1]; outB = tmp[2]
                        }
                        cr = cr + (outR - cr) * intensity
                        cg = cg + (outG - cg) * intensity
                        cb = cb + (outB - cb) * intensity
                    }
                    out[idx++] = cr.coerceIn(0f, 1f)
                    out[idx++] = cg.coerceIn(0f, 1f)
                    out[idx++] = cb.coerceIn(0f, 1f)
                }
            }
        }
        val title = layers.joinToString(" + ") { it.first.title }.take(80)
        return LutData(
            title = title,
            type = LutType.LUT_3D,
            size = targetSize,
            data = out,
            inputSpace = workingSpace,
            outputSpace = workingSpace,
            format = LutFormat.CUBE,
            contentHash = sha256FloatArray(out, targetSize),
        )
    }

    /**
     * Evaluates the non-spatial colour chain of LumenCam (`grade.frag` colour stages + stacked LUTs)
     * onto an identity 3D lattice of [targetSize]³.
     *
     * Spatial effects (vignette, grain, halation, bloom, sharpening, gate weave, CA) CANNOT be
     * represented in a point-wise 3D LUT and are surfaced explicitly in [NON_BAKEABLE_EFFECTS].
     */
    val NON_BAKEABLE_EFFECTS = listOf(
        "Vignette",
        "Film grain",
        "Halation",
        "Bloom / Mist",
        "Sharpening",
        "Gate weave",
        "Chromatic aberration",
        "Edge softness",
    )

    fun bakeLook(
        title: String,
        adjustments: LookAdjustments,
        toneCurve: ToneCurve,
        stackedLuts: List<Pair<LutData, Float>> = emptyList(),
        hueSatWeights: List<Float> = emptyList(),
        skinToneProtect: Float = 0f,
        targetSize: Int = 33,
        intendedInputSpace: ColorSpaceProfile = ColorSpaceProfile.REC709_SRGB,
        author: String = "",
        description: String = "",
        licence: String = "CC0-1.0",
    ): LutData {
        require(targetSize in listOf(17, 33, 65) || targetSize in 2..129)
        val curveBytes = if (toneCurve.isIdentity) null else toneCurve.bakeRgba()
        val data = FloatArray(targetSize * targetSize * targetSize * 3)
        val tmp = FloatArray(3)
        val conv = FloatArray(3)
        val inv = 1f / (targetSize - 1)
        val hasHueSat = hueSatWeights.size == 8 && hueSatWeights.any { abs(it) > 1e-4f }
        var idx = 0

        for (b in 0 until targetSize) {
            val bf = b * inv
            for (g in 0 until targetSize) {
                val gf = g * inv
                for (r in 0 until targetSize) {
                    var cr = r * inv
                    var cg = gf
                    var cb = bf

                    // If baking for a Log input space, convert from Log -> Rec.709 working space first
                    if (intendedInputSpace != ColorSpaceProfile.REC709_SRGB) {
                        ColorSpaceTransforms.convertRgb(cr, cg, cb, intendedInputSpace, ColorSpaceProfile.REC709_SRGB, conv)
                        cr = conv[0]; cg = conv[1]; cb = conv[2]
                    }

                    // 1. Exposure (linear light with photographic highlight shoulder)
                    if (adjustments.exposure != 0f) {
                        val mult = 2f.pow(adjustments.exposure)
                        fun expCh(v: Float): Float {
                            var lin = max(v, 0f).pow(2.2f) * mult
                            if (adjustments.exposure > 0f) {
                                val knee = 0.78f; val hr = 0.22f
                                val over = max(lin - knee, 0f)
                                lin = min(lin, knee) + (over * hr) / (over + hr)
                            }
                            return lin.coerceIn(0f, 1f).pow(1f / 2.2f)
                        }
                        cr = expCh(cr); cg = expCh(cg); cb = expCh(cb)
                    }

                    // 2. White balance (warmth & tint)
                    if (adjustments.warmth != 0f || adjustments.tint != 0f) {
                        cr = (cr * (1f + 0.12f * adjustments.warmth)).coerceIn(0f, 1f)
                        cg = (cg * (1f - 0.08f * adjustments.tint)).coerceIn(0f, 1f)
                        cb = (cb * (1f - 0.12f * adjustments.warmth)).coerceIn(0f, 1f)
                    }

                    // 3. Shadows & highlights recovery
                    if (adjustments.shadows != 0f || adjustments.highlights != 0f) {
                        val l0 = (cr * 0.2126f + cg * 0.7152f + cb * 0.0722f).coerceIn(0f, 1f)
                        if (adjustments.shadows != 0f) {
                            val shMask = max(1f - l0, 0f).pow(2.2f)
                            val lift = max(adjustments.shadows, 0f) * 0.08f * shMask
                            val scale = adjustments.shadows * 0.75f * shMask
                            cr = (cr + cr * scale + lift).coerceIn(0f, 1f)
                            cg = (cg + cg * scale + lift).coerceIn(0f, 1f)
                            cb = (cb + cb * scale + lift).coerceIn(0f, 1f)
                        }
                        if (adjustments.highlights != 0f) {
                            val hiMask = max(l0, 0f).pow(2.0f)
                            val hDelta = adjustments.highlights * 0.45f * hiMask
                            cr = (cr + hDelta * (0.35f + 0.65f * cr)).coerceIn(0f, 1f)
                            cg = (cg + hDelta * (0.35f + 0.65f * cg)).coerceIn(0f, 1f)
                            cb = (cb + hDelta * (0.35f + 0.65f * cb)).coerceIn(0f, 1f)
                        }
                    }

                    // 4. Photographic Style Tone
                    if (adjustments.styleTone != 0f) {
                        val gamma = 2f.pow(-adjustments.styleTone * 0.52f)
                        cr = cr.coerceIn(0.0001f, 1f).pow(gamma)
                        cg = cg.coerceIn(0.0001f, 1f).pow(gamma)
                        cb = cb.coerceIn(0.0001f, 1f).pow(gamma)
                        if (adjustments.styleTone < 0f) {
                            val sAmt = (-adjustments.styleTone * 0.16f).coerceIn(0f, 0.18f)
                            cr = (cr - sAmt * sin(6.2831853f * cr) / 6.2831853f).coerceIn(0f, 1f)
                            cg = (cg - sAmt * sin(6.2831853f * cg) / 6.2831853f).coerceIn(0f, 1f)
                            cb = (cb - sAmt * sin(6.2831853f * cb) / 6.2831853f).coerceIn(0f, 1f)
                        }
                    }

                    // 5. Contrast
                    if (adjustments.contrast != 0f) {
                        val f = 1f + adjustments.contrast
                        cr = ((cr - 0.5f) * f + 0.5f).coerceIn(0f, 1f)
                        cg = ((cg - 0.5f) * f + 0.5f).coerceIn(0f, 1f)
                        cb = ((cb - 0.5f) * f + 0.5f).coerceIn(0f, 1f)
                    }

                    // 6. Vibrance + Style Color + Saturation + Skin Protection
                    val vibTotal = adjustments.vibrance + adjustments.styleColor * 0.42f
                    val satTotal = adjustments.saturation + adjustments.styleColor * 0.35f
                    val maxC = max(cr, max(cg, cb))
                    val minC = min(cr, min(cg, cb))
                    val chroma = maxC - minC
                    val skinMask = smoothstep(0f, 0.24f, cr - cg) *
                        smoothstep(0f, 0.18f, cg - cb) *
                        smoothstep(0.90f, 0.18f, chroma)
                    if (vibTotal != 0f) {
                        val l1 = cr * 0.2126f + cg * 0.7152f + cb * 0.0722f
                        val skinDamp = 0.65f + 0.30f * skinToneProtect.coerceIn(0f, 1f)
                        val vScale = max(1f + vibTotal * (1f - chroma) * (1f - skinDamp * skinMask) * 0.90f, 0f)
                        cr = (l1 + (cr - l1) * vScale).coerceIn(0f, 1f)
                        cg = (l1 + (cg - l1) * vScale).coerceIn(0f, 1f)
                        cb = (l1 + (cb - l1) * vScale).coerceIn(0f, 1f)
                    }
                    if (satTotal != 0f) {
                        val l2 = cr * 0.2126f + cg * 0.7152f + cb * 0.0722f
                        val sScale = max(1f + satTotal * (1f - 0.55f * skinToneProtect.coerceIn(0f, 1f) * skinMask), 0f)
                        cr = (l2 + (cr - l2) * sScale).coerceIn(0f, 1f)
                        cg = (l2 + (cg - l2) * sScale).coerceIn(0f, 1f)
                        cb = (l2 + (cb - l2) * sScale).coerceIn(0f, 1f)
                    }

                    // 7. 8-point Hue-vs-Sat curve
                    if (hasHueSat && chroma > 1e-4f) {
                        val hue01 = computeHue01(cr, cg, cb, maxC, chroma)
                        val pos = hue01 * 8f
                        val i0 = floor(pos).toInt() % 8
                        val i1 = (i0 + 1) % 8
                        val frac = pos - floor(pos)
                        val delta = hueSatWeights[i0] + (hueSatWeights[i1] - hueSatWeights[i0]) * frac
                        val lH = cr * 0.2126f + cg * 0.7152f + cb * 0.0722f
                        val mult = max(1f + delta * (1f - 0.5f * skinToneProtect * skinMask), 0f)
                        cr = (lH + (cr - lH) * mult).coerceIn(0f, 1f)
                        cg = (lH + (cg - lH) * mult).coerceIn(0f, 1f)
                        cb = (lH + (cb - lH) * mult).coerceIn(0f, 1f)
                    }

                    // 8. Split toning
                    if (adjustments.shadowTint != 0f || adjustments.highlightTint != 0f) {
                        val l3 = cr * 0.2126f + cg * 0.7152f + cb * 0.0722f
                        val sW = 1f - smoothstep(0f, 0.65f, l3)
                        val hW = smoothstep(0.35f, 1f, l3)
                        cr = (cr + adjustments.shadowTint * 0.10f * sW + adjustments.highlightTint * 0.10f * hW).coerceIn(0f, 1f)
                        cg = (cg + adjustments.shadowTint * 0.015f * sW + adjustments.highlightTint * 0.04f * hW).coerceIn(0f, 1f)
                        cb = (cb - adjustments.shadowTint * 0.11f * sW - adjustments.highlightTint * 0.10f * hW).coerceIn(0f, 1f)
                    }

                    // 9. RGB Tone Curve
                    if (curveBytes != null) {
                        cr = sampleCurveByte(curveBytes, cr, 0)
                        cg = sampleCurveByte(curveBytes, cg, 1)
                        cb = sampleCurveByte(curveBytes, cb, 2)
                    }

                    // 10. Stacked 3D LUTs
                    for ((lut, intensity) in stackedLuts) {
                        val w = intensity.coerceIn(0f, 1f)
                        if (w <= 0.0001f) continue
                        evaluate(lut, cr, cg, cb, tmp, tetrahedral = true)
                        cr += (tmp[0] - cr) * w
                        cg += (tmp[1] - cg) * w
                        cb += (tmp[2] - cb) * w
                    }

                    // 11. Matte fade (point-wise black lift)
                    if (adjustments.fade > 0f) {
                        val f = adjustments.fade.coerceIn(0f, 1f)
                        cr = cr + ((0.075f + cr * 0.89f) - cr) * f
                        cg = cg + ((0.075f + cg * 0.89f) - cg) * f
                        cb = cb + ((0.075f + cb * 0.89f) - cb) * f
                    }

                    data[idx++] = cr.coerceIn(0f, 1f)
                    data[idx++] = cg.coerceIn(0f, 1f)
                    data[idx++] = cb.coerceIn(0f, 1f)
                }
            }
        }

        return LutData(
            title = title,
            type = LutType.LUT_3D,
            size = targetSize,
            data = data,
            inputSpace = intendedInputSpace,
            outputSpace = ColorSpaceProfile.REC709_SRGB,
            format = LutFormat.CUBE,
            author = author,
            description = description,
            licence = licence,
            contentHash = sha256FloatArray(data, targetSize),
        )
    }

    /**
     * Generates a genuine colour-science 3D LUT from one of the 6 style starters or built-in looks.
     */
    fun generateStylizedCube(
        title: String,
        size: Int = 17,
        adjustments: LookAdjustments,
        toneCurve: ToneCurve = ToneCurve.IDENTITY,
        hueSatWeights: List<Float> = emptyList(),
        skinToneProtect: Float = 0.25f,
    ): LutData = bakeLook(
        title = title,
        adjustments = adjustments,
        toneCurve = toneCurve,
        hueSatWeights = hueSatWeights,
        skinToneProtect = skinToneProtect,
        targetSize = size,
        author = "LumenCam",
        licence = "MIT",
    )

    /**
     * Histogram-based colour match (Section 6): analyses a reference image's RGBA bytes and
     * computes [LookAdjustments] that steer the camera scene toward the reference palette/tone.
     */
    fun solveReferenceColourMatch(referenceRgba: ByteArray, pixelCount: Int): LookAdjustments {
        if (pixelCount <= 0 || referenceRgba.size < pixelCount * 4) return LookAdjustments()
        var sumR = 0.0; var sumG = 0.0; var sumB = 0.0
        var sumY = 0.0; var sumY2 = 0.0; var sumSat = 0.0
        var shR = 0.0; var shB = 0.0; var shCount = 0
        var hiR = 0.0; var hiB = 0.0; var hiCount = 0
        val step = max(1, pixelCount / 4096)
        var n = 0
        var i = 0
        while (i < pixelCount) {
            val base = i * 4
            val r = (referenceRgba[base].toInt() and 0xFF) / 255.0
            val g = (referenceRgba[base + 1].toInt() and 0xFF) / 255.0
            val b = (referenceRgba[base + 2].toInt() and 0xFF) / 255.0
            val y = 0.2126 * r + 0.7152 * g + 0.0722 * b
            val mx = max(r, max(g, b))
            val mn = min(r, min(g, b))
            sumR += r; sumG += g; sumB += b
            sumY += y; sumY2 += y * y
            sumSat += (mx - mn)
            if (y < 0.30) { shR += r; shB += b; shCount++ }
            if (y > 0.70) { hiR += r; hiB += b; hiCount++ }
            n++; i += step
        }
        if (n == 0) return LookAdjustments()
        val meanR = (sumR / n).toFloat()
        val meanG = (sumG / n).toFloat()
        val meanB = (sumB / n).toFloat()
        val meanY = (sumY / n).toFloat()
        val stdY = kotlin.math.sqrt(max(0.0, sumY2 / n - meanY * meanY)).toFloat()
        val meanSat = (sumSat / n).toFloat()

        val exposure = ((meanY - 0.46f) * 1.4f).coerceIn(-0.9f, 0.9f)
        val contrast = ((stdY - 0.23f) * 2.2f).coerceIn(-0.45f, 0.55f)
        val warmth = ((meanR - meanB) * 2.6f).coerceIn(-0.7f, 0.7f)
        val tint = (((meanR + meanB) * 0.5f - meanG) * 2.2f).coerceIn(-0.5f, 0.5f)
        val saturation = ((meanSat - 0.22f) * 2.1f).coerceIn(-0.6f, 0.6f)
        val shTint = if (shCount > 10) (((shR - shB) / shCount).toFloat() * 3.0f).coerceIn(-0.6f, 0.6f) else 0f
        val hiTint = if (hiCount > 10) (((hiR - hiB) / hiCount).toFloat() * 3.0f).coerceIn(-0.6f, 0.6f) else 0f

        return LookAdjustments(
            exposure = exposure,
            contrast = contrast,
            warmth = warmth,
            tint = tint,
            saturation = saturation,
            shadowTint = shTint,
            highlightTint = hiTint,
        )
    }

    /** Deterministic SHA-256 hex digest of raw file bytes. */
    fun sha256(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val sb = StringBuilder(64)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    /** Deterministic SHA-256 hex digest of a parsed LUT's quantized float payload (for dedup & caching). */
    fun sha256FloatArray(data: FloatArray, size: Int): String {
        val md = MessageDigest.getInstance("SHA-256")
        val hdr = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(size).array()
        md.update(hdr)
        val chunk = ByteBuffer.allocate(min(data.size, 4096) * 4).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 0
        while (offset < data.size) {
            chunk.clear()
            val end = min(offset + 4096, data.size)
            for (i in offset until end) {
                // Quantize at 10-bit resolution (0..1023) without decimal half-way ties
                val q = floor(data[i] * 1023.0 + 0.5).toInt()
                chunk.putInt(q)
            }
            md.update(chunk.array(), 0, chunk.position())
            offset = end
        }
        val digest = md.digest()
        val sb = StringBuilder(64)
        for (b in digest) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    private fun sampleCurveByte(bytes: ByteArray, vIn: Float, ch: Int): Float {
        val pos = vIn.coerceIn(0f, 1f) * 255f
        val i0 = floor(pos).toInt().coerceIn(0, 255)
        val i1 = min(i0 + 1, 255)
        val f = pos - i0
        val v0 = (bytes[i0 * 4 + ch].toInt() and 0xFF) / 255f
        val v1 = (bytes[i1 * 4 + ch].toInt() and 0xFF) / 255f
        return v0 + (v1 - v0) * f
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun computeHue01(r: Float, g: Float, b: Float, maxC: Float, chroma: Float): Float {
        val raw = when (maxC) {
            r -> ((g - b) / chroma) % 6f
            g -> (b - r) / chroma + 2f
            else -> (r - g) / chroma + 4f
        }
        val h = raw / 6f
        return if (h < 0f) h + 1f else h
    }
}
