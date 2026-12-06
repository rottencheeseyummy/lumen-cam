package com.littlekenzy.lumencam.feature.lutstudio.engine

import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow

/**
 * Colour-science transfer functions shared between CPU LUT baking/stacking/testing and
 * mirrored identically in GLSL (`grade.frag` & `ltv_compose.frag`).
 *
 * Implements Rec.709/sRGB, Linear, ARRI LogC3, Sony S-Log3, Panasonic V-Log, Fujifilm F-Log,
 * Nikon N-Log, Cineon, ACEScct, Rec.2020 HLG and ST.2084 PQ.
 */
object ColorSpaceTransforms {

    fun srgbToLinear(v: Float): Float {
        val c = v.coerceIn(0f, 1f)
        return if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).pow(2.4f)
    }

    fun linearToSrgb(v: Float): Float {
        val c = max(v, 0f)
        return if (c <= 0.0031308f) c * 12.92f else 1.055f * c.pow(1f / 2.4f) - 0.055f
    }

    // ---- ARRI LogC3 (EI 800) ----
    fun linearToLogC(x: Float): Float {
        val c = max(x, 0f)
        val cut = 0.010591f
        val a = 5.555556f; val b = 0.052272f; val cc = 0.247190f; val d = 0.385537f; val e = 5.367655f; val f = 0.092809f
        return if (c > cut) cc * log10(a * c + b) + d else e * c + f
    }

    fun logCToLinear(y: Float): Float {
        val e = 5.367655f; val f = 0.092809f; val cut = 0.010591f
        val a = 5.555556f; val b = 0.052272f; val cc = 0.247190f; val d = 0.385537f
        return if (y > e * cut + f) (10f.pow((y - d) / cc) - b) / a else (y - f) / e
    }

    // ---- Sony S-Log3 ----
    fun linearToSLog3(x: Float): Float {
        val c = max(x, 0f)
        return if (c >= 0.01125f) {
            (420f + log10((c + 0.01f) / (0.18f + 0.01f)) * 261.5f) / 1023f
        } else {
            (c * (171.2102946929f - 95f) / 0.01125f + 95f) / 1023f
        }
    }

    fun sLog3ToLinear(y: Float): Float {
        return if (y >= 171.2102946929f / 1023f) {
            10f.pow((y * 1023f - 420f) / 261.5f) * (0.18f + 0.01f) - 0.01f
        } else {
            (y * 1023f - 95f) * 0.01125f / (171.2102946929f - 95f)
        }
    }

    // ---- Panasonic V-Log ----
    fun linearToVLog(x: Float): Float {
        val c = max(x, 0f)
        val cut = 0.01f; val b = 0.00873f; val cc = 0.241514f; val d = 0.598206f
        return if (c < cut) 5.6f * c + 0.125f else cc * log10(c + b) + d
    }

    fun vLogToLinear(y: Float): Float {
        val b = 0.00873f; val cc = 0.241514f; val d = 0.598206f
        return if (y < 0.181f) (y - 0.125f) / 5.6f else 10f.pow((y - d) / cc) - b
    }

    // ---- Fujifilm F-Log ----
    fun linearToFLog(x: Float): Float {
        val c = max(x, 0f)
        val a = 0.555556f; val b = 0.009468f; val cc = 0.344676f; val d = 0.790453f; val e = 8.735631f; val f = 0.092864f
        return if (c >= 0.00089f) cc * log10(a * c + b) + d else e * c + f
    }

    fun fLogToLinear(y: Float): Float {
        val a = 0.555556f; val b = 0.009468f; val cc = 0.344676f; val d = 0.790453f; val e = 8.735631f; val f = 0.092864f
        return if (y >= 0.100537775f) (10f.pow((y - d) / cc) - b) / a else (y - f) / e
    }

    // ---- Nikon N-Log ----
    fun linearToNLog(x: Float): Float {
        val c = max(x, 0f)
        return if (c < 0.328f) {
            (650f * (c + 0.0075f).pow(1f / 3f)) / 1023f
        } else {
            (150f * ln(c) + 619f) / 1023f
        }
    }

    fun nLogToLinear(y: Float): Float {
        val code = y * 1023f
        return if (code < 452f) {
            (code / 650f).pow(3f) - 0.0075f
        } else {
            kotlin.math.exp((code - 619f) / 150f)
        }
    }

    // ---- Cineon Log ----
    fun linearToCineon(x: Float): Float {
        val c = max(x, 1e-6f)
        return ((685f + 300f * log10(c)) / 1023f).coerceIn(0f, 1f)
    }

    fun cineonToLinear(y: Float): Float {
        return 10f.pow((y * 1023f - 685f) / 300f)
    }

    // ---- ACEScct ----
    fun linearToAcesCct(x: Float): Float {
        val c = max(x, 0f)
        return if (c <= 0.0078125f) {
            10.5402377416545f * c + 0.0729055341958355f
        } else {
            ((ln(c) / ln(2f)) + 9.72f) / 17.52f
        }
    }

    fun acesCctToLinear(y: Float): Float {
        return if (y <= 0.155251141552511f) {
            (y - 0.0729055341958355f) / 10.5402377416545f
        } else {
            2f.pow(y * 17.52f - 9.72f)
        }
    }

    // ---- Rec.2100 HLG ----
    fun linearToHlg(x: Float): Float {
        val c = max(x, 0f)
        val a = 0.17883277f; val b = 0.28466892f; val cc = 0.55991073f
        return if (c <= 1f / 12f) kotlin.math.sqrt(3f * c) else a * ln(12f * c - b) + cc
    }

    fun hlgToLinear(y: Float): Float {
        val c = max(y, 0f)
        val a = 0.17883277f; val b = 0.28466892f; val cc = 0.55991073f
        return if (c <= 0.5f) (c * c) / 3f else (kotlin.math.exp((c - cc) / a) + b) / 12f
    }

    // ---- Rec.2100 ST.2084 PQ ----
    fun linearToPq(x: Float): Float {
        val m1 = 0.15930176f; val m2 = 78.84375f; val c1 = 0.8359375f; val c2 = 18.851562f; val c3 = 18.6875f
        val y = max(x, 0f).pow(m1)
        return ((c1 + c2 * y) / (1f + c3 * y)).pow(m2)
    }

    fun pqToLinear(v: Float): Float {
        val m1 = 0.15930176f; val m2 = 78.84375f; val c1 = 0.8359375f; val c2 = 18.851562f; val c3 = 18.6875f
        val p = max(v, 0f).pow(1f / m2)
        val num = max(p - c1, 0f)
        val den = max(c2 - c3 * p, 1e-6f)
        return (num / den).pow(1f / m1)
    }

    fun toLinear(v: Float, space: ColorSpaceProfile): Float = when (space) {
        ColorSpaceProfile.REC709_SRGB -> srgbToLinear(v)
        ColorSpaceProfile.LINEAR_SRGB -> v
        ColorSpaceProfile.LOG_C -> logCToLinear(v)
        ColorSpaceProfile.S_LOG3 -> sLog3ToLinear(v)
        ColorSpaceProfile.V_LOG -> vLogToLinear(v)
        ColorSpaceProfile.F_LOG -> fLogToLinear(v)
        ColorSpaceProfile.N_LOG -> nLogToLinear(v)
        ColorSpaceProfile.CINEON -> cineonToLinear(v)
        ColorSpaceProfile.ACESCCT -> acesCctToLinear(v)
        ColorSpaceProfile.HLG -> hlgToLinear(v)
        ColorSpaceProfile.PQ -> pqToLinear(v)
    }

    fun fromLinear(v: Float, space: ColorSpaceProfile): Float = when (space) {
        ColorSpaceProfile.REC709_SRGB -> linearToSrgb(v)
        ColorSpaceProfile.LINEAR_SRGB -> v
        ColorSpaceProfile.LOG_C -> linearToLogC(v)
        ColorSpaceProfile.S_LOG3 -> linearToSLog3(v)
        ColorSpaceProfile.V_LOG -> linearToVLog(v)
        ColorSpaceProfile.F_LOG -> linearToFLog(v)
        ColorSpaceProfile.N_LOG -> linearToNLog(v)
        ColorSpaceProfile.CINEON -> linearToCineon(v)
        ColorSpaceProfile.ACESCCT -> linearToAcesCct(v)
        ColorSpaceProfile.HLG -> linearToHlg(v)
        ColorSpaceProfile.PQ -> linearToPq(v)
    }

    /** Converts RGB triplet between any two [ColorSpaceProfile] spaces via scene-linear light. */
    fun convertRgb(r: Float, g: Float, b: Float, from: ColorSpaceProfile, to: ColorSpaceProfile, out: FloatArray) {
        if (from == to) {
            out[0] = r; out[1] = g; out[2] = b
            return
        }
        val lr = toLinear(r, from)
        val lg = toLinear(g, from)
        val lb = toLinear(b, from)
        out[0] = fromLinear(lr, to).coerceIn(0f, 1f)
        out[1] = fromLinear(lg, to).coerceIn(0f, 1f)
        out[2] = fromLinear(lb, to).coerceIn(0f, 1f)
    }

    /**
     * Auto-detects the intended input colour space from file name, title and comments (Section 2).
     */
    fun detectInputSpace(fileName: String, title: String = "", comments: String = ""): ColorSpaceProfile {
        val hay = "$fileName $title $comments".lowercase()
        val hasWord: (String) -> Boolean = { pat -> Regex("(^|[^a-z0-9])$pat([^a-z0-9]|$)").containsMatchIn(hay) }
        return when {
            hay.contains("acescct") || hay.contains("aces_cct") || hay.contains("aces-cct") -> ColorSpaceProfile.ACESCCT
            hay.contains("slog3") || hay.contains("s-log3") || hay.contains("s_log3") || hay.contains("slog 3") -> ColorSpaceProfile.S_LOG3
            hay.contains("vlog") || hay.contains("v-log") || hay.contains("v_log") -> ColorSpaceProfile.V_LOG
            hay.contains("flog") || hay.contains("f-log") || hay.contains("f_log") -> ColorSpaceProfile.F_LOG
            hay.contains("nlog") || hay.contains("n-log") || hay.contains("n_log") -> ColorSpaceProfile.N_LOG
            hasWord("log[-_ ]?c[34]?") || hasWord("arri") -> ColorSpaceProfile.LOG_C
            hay.contains("cineon") || hay.contains("kodak_log") -> ColorSpaceProfile.CINEON
            hasWord("hlg") || hay.contains("rec2100_hlg") -> ColorSpaceProfile.HLG
            hasWord("st2084") || hay.contains("hdr10") || hasWord("pq") -> ColorSpaceProfile.PQ
            hasWord("linear") -> ColorSpaceProfile.LINEAR_SRGB
            else -> ColorSpaceProfile.REC709_SRGB
        }
    }
}
