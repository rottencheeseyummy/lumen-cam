package com.littlekenzy.lumencam.feature.lutstudio.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.CustomLut3DPayload
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.HdrLutMode
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutData
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutTierLimits
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Generates compact 256 px preview thumbnails, builds tier-aware [CustomLut3DPayload]s,
 * and computes real-time Histogram / Waveform / Vectorscope data for Look Builder.
 */
object LutThumbnailAndScopes {

    data class ScopeTelemetry(
        val rHist: IntArray,
        val gHist: IntArray,
        val bHist: IntArray,
        val lumaHist: IntArray,
        /** 64 columns × 32 rows waveform intensity [0..1]. */
        val waveform: FloatArray,
        /** Normalized (Cb, Cr) points in [-0.5..0.5] for vectorscope plotting. */
        val vectorPoints: List<Pair<Float, Float>>,
    )

    /** Builds a tier-adapted [CustomLut3DPayload] ready for [ActiveLut3DRegistry]. */
    fun buildPayload(
        id: String,
        lut: LutData,
        tier: DeviceTier,
        intensity: Float = 1f,
        hdrMode: HdrLutMode = HdrLutMode.SDR_THEN_EXPAND,
        hdrActive: Boolean = false,
        forceTetrahedral: Boolean? = null,
        forceFloat16: Boolean? = null,
        template: LookTemplate? = null,
        splitViewRatio: Float = -1f,
        falseColor: Boolean = false,
        revision: Long = System.nanoTime(),
    ): Pair<CustomLut3DPayload, String?> {
        val limits = LutTierLimits.forTier(tier)
        var note: String? = null
        val targetSize = if (lut.size > limits.maxCubeSize) {
            note = "Downsampled ${lut.size}³ → ${limits.maxCubeSize}³ for ${tier.name.lowercase()} GPU tier."
            limits.maxCubeSize
        } else if (lut.size < 17) {
            17
        } else {
            lut.size
        }
        val uniform = LutEvaluator.toUniform3D(lut, targetSize = targetSize, tetrahedral = true)
        val useTetra = forceTetrahedral ?: limits.useTetrahedral
        val useFloat16 = forceFloat16 ?: limits.useFloat16
        val dither = !useFloat16 || limits.use8BitDither

        val hs = template?.hueSatWeights?.takeIf { it.size == 8 }?.toFloatArray() ?: FloatArray(8)
        val payload = CustomLut3DPayload(
            id = id,
            title = lut.title,
            contentHash = uniform.contentHash,
            size = uniform.size,
            rgbData = uniform.data,
            domainMin = uniform.domainMin,
            domainMax = uniform.domainMax,
            intensity = intensity.coerceIn(0f, 1f),
            inputSpace = lut.inputSpace,
            outputSpace = lut.outputSpace,
            hdrMode = hdrMode,
            hdrActive = hdrActive,
            preferTetrahedral = useTetra,
            preferFloat16 = useFloat16,
            dither8Bit = dither,
            bakeIntoVideo = template?.bakeLutIntoVideo ?: true,
            halation = template?.halation ?: 0f,
            bloom = template?.bloom ?: 0f,
            chromaticAberration = template?.chromaticAberration ?: 0f,
            edgeSoftness = template?.edgeSoftness ?: 0f,
            gateWeave = template?.gateWeave ?: 0f,
            skinToneProtect = template?.skinToneProtect ?: 0f,
            hueSatWeights = hs,
            letterboxAspect = template?.letterbox?.ratio ?: 0f,
            splitViewRatio = splitViewRatio,
            falseColorOverlay = falseColor,
            revision = revision,
        )
        return payload to note
    }

    /**
     * Generates a rich photographic calibration test scene (sky, warm skin swatch, foliage,
     * golden highlights, deep shadows) when no live camera frame has been captured yet.
     */
    fun createReferenceSceneBitmap(width: Int = 256, height: Int = 160): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        // Sky-to-horizon warm dusk gradient
        paint.shader = LinearGradient(
            0f, 0f, 0f, height * 0.62f,
            intArrayOf(Color.rgb(34, 88, 158), Color.rgb(92, 152, 206), Color.rgb(242, 198, 148)),
            floatArrayOf(0f, 0.58f, 1f),
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.62f, paint)

        // Ground / foliage shadows
        paint.shader = LinearGradient(
            0f, height * 0.58f, 0f, height.toFloat(),
            intArrayOf(Color.rgb(58, 92, 54), Color.rgb(34, 48, 36), Color.rgb(22, 24, 28)),
            null,
            Shader.TileMode.CLAMP,
        )
        canvas.drawRect(0f, height * 0.58f, width.toFloat(), height.toFloat(), paint)
        paint.shader = null

        // Sun highlight disc
        paint.color = Color.rgb(255, 244, 214)
        canvas.drawCircle(width * 0.76f, height * 0.28f, height * 0.14f, paint)

        // Portrait skin-tone & Macbeth accent swatches strip at bottom-left
        val swatches = intArrayOf(
            Color.rgb(214, 158, 128), // light skin
            Color.rgb(162, 110, 84),  // deep skin
            Color.rgb(186, 56, 52),   // red
            Color.rgb(66, 148, 86),   // foliage green
            Color.rgb(54, 112, 188),  // cobalt blue
            Color.rgb(232, 194, 62),  // golden yellow
        )
        val sw = (width * 0.085f)
        val sy = height * 0.74f
        swatches.forEachIndexed { i, c ->
            paint.color = c
            canvas.drawRoundRect(
                10f + i * (sw + 4f), sy,
                10f + i * (sw + 4f) + sw, sy + height * 0.18f,
                6f, 6f, paint,
            )
        }
        return bmp
    }

    /**
     * Renders a graded thumbnail bitmap on CPU (guaranteed fast < 12 ms at 256×160, thread-safe,
     * works even without an EGL context during background batch import!).
     */
    fun renderThumbnailCpu(
        source: Bitmap,
        lut: LutData?,
        intensity: Float = 1f,
        template: LookTemplate? = null,
    ): Bitmap {
        val w = source.width
        val h = source.height
        val pixels = IntArray(w * h)
        source.getPixels(pixels, 0, w, 0, 0, w, h)

        val bakedCube: LutData? = if (template != null) {
            val layers = if (lut != null) listOf(lut to intensity) else emptyList()
            LutEvaluator.bakeLook(
                title = template.name,
                adjustments = template.adjustments,
                toneCurve = template.toneCurve,
                stackedLuts = layers,
                hueSatWeights = template.hueSatWeights,
                skinToneProtect = template.skinToneProtect,
                targetSize = 17,
            )
        } else {
            lut
        }

        val tmp = FloatArray(3)
        val mixAmt = if (template != null) 1f else intensity.coerceIn(0f, 1f)
        for (i in pixels.indices) {
            val px = pixels[i]
            val r = ((px ushr 16) and 0xFF) / 255f
            val g = ((px ushr 8) and 0xFF) / 255f
            val b = (px and 0xFF) / 255f
            val outR: Float; val outG: Float; val outB: Float
            if (bakedCube != null && mixAmt > 0.001f) {
                LutEvaluator.evaluate(bakedCube, r, g, b, tmp, tetrahedral = true)
                outR = (r + (tmp[0] - r) * mixAmt).coerceIn(0f, 1f)
                outG = (g + (tmp[1] - g) * mixAmt).coerceIn(0f, 1f)
                outB = (b + (tmp[2] - b) * mixAmt).coerceIn(0f, 1f)
            } else {
                outR = r; outG = g; outB = b
            }
            pixels[i] = (0xFF shl 24) or
                ((outR * 255f).roundToInt() shl 16) or
                ((outG * 255f).roundToInt() shl 8) or
                (outB * 255f).roundToInt()
        }
        return Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, w, 0, 0, w, h)
        }
    }

    /** Computes RGB+Luma Histogram, 64×32 Luma Waveform and Vectorscope points from a bitmap. */
    fun computeScopes(bitmap: Bitmap): ScopeTelemetry {
        val w = bitmap.width.coerceAtLeast(1)
        val h = bitmap.height.coerceAtLeast(1)
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val rH = IntArray(64); val gH = IntArray(64); val bH = IntArray(64); val yH = IntArray(64)
        val wfCols = 64; val wfRows = 32
        val waveform = FloatArray(wfCols * wfRows)
        val vectors = ArrayList<Pair<Float, Float>>(512)

        val stepY = max(1, h / 48)
        val stepX = max(1, w / 64)
        var maxWf = 1f
        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = pixels[y * w + x]
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                val luma = ((r * 54 + g * 183 + b * 19) shr 8).coerceIn(0, 255)
                rH[r shr 2]++; gH[g shr 2]++; bH[b shr 2]++; yH[luma shr 2]++

                val col = ((x * wfCols) / w).coerceIn(0, wfCols - 1)
                val row = ((luma * wfRows) / 256).coerceIn(0, wfRows - 1)
                val wIdx = row * wfCols + col
                waveform[wIdx] += 1f
                if (waveform[wIdx] > maxWf) maxWf = waveform[wIdx]

                if (vectors.size < 512) {
                    val rf = r / 255f; val gf = g / 255f; val bf = b / 255f
                    val cb = -0.168736f * rf - 0.331264f * gf + 0.5f * bf
                    val cr = 0.5f * rf - 0.418688f * gf - 0.081312f * bf
                    vectors.add(cb to cr)
                }
                x += stepX
            }
            y += stepY
        }
        for (i in waveform.indices) waveform[i] = (waveform[i] / maxWf).coerceIn(0f, 1f)
        return ScopeTelemetry(rH, gH, bH, yH, waveform, vectors)
    }
}
