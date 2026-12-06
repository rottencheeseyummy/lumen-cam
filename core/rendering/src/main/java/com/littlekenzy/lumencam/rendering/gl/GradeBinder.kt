package com.littlekenzy.lumencam.rendering.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.littlekenzy.lumencam.domain.model.CustomLut3DPayload
import com.littlekenzy.lumencam.domain.model.LookState

/**
 * Binds the uniforms of `grade.frag` for a [LookState] plus optional LUT Studio [CustomLut3DPayload].
 * Shared by the live preview renderer, video recording, Live Photo, Clean Shot and offscreen photo processor
 * so viewfinder == saved photo == recorded video.
 *
 * Texture units: 0 = input (OES or 2D), 1 = built-in 2D LUT, 2 = tone curve, 3 = custom 3D LUT.
 */
object GradeBinder {

    private val ZERO_HUE_SAT = FloatArray(8)

    fun bind(
        u: Uniforms,
        look: LookState,
        inputTex: Int,
        oes: Boolean,
        lutTex: Int,
        curveTex: Int,
        timeSec: Float,
        inputTexelX: Float,
        inputTexelY: Float,
        outputAspect: Float,
        lut3DTex: Int = 0,
        lut3D: CustomLut3DPayload? = null,
    ) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(if (oes) GLES11Ext.GL_TEXTURE_EXTERNAL_OES else GLES30.GL_TEXTURE_2D, inputTex)
        GLES30.glUniform1i(u["uInput"], 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glUniform1i(u["uLut"], 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTex)
        GLES30.glUniform1i(u["uCurve"], 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTex)
        GLES30.glUniform1i(u["uLut3D"], 3)

        val a = look.adjustments
        val customActive = lut3D != null && lut3D.isValid && lut3DTex != 0 && lut3D.intensity > 0.001f
        GLES30.glUniform1f(u["uLutMix"], if (lutTex != 0 && !customActive) look.filterIntensity.coerceIn(0f, 1f) else 0f)
        GLES30.glUniform1f(u["uCurveOn"], if (curveTex != 0 && !look.curve.isIdentity) 1f else 0f)
        GLES30.glUniform1f(u["uExposure"], a.exposure)
        GLES30.glUniform1f(u["uHighlights"], a.highlights)
        GLES30.glUniform1f(u["uShadows"], a.shadows)
        GLES30.glUniform1f(u["uContrast"], a.contrast)
        GLES30.glUniform1f(u["uVibrance"], a.vibrance)
        GLES30.glUniform1f(u["uSaturation"], a.saturation)
        GLES30.glUniform1f(u["uWarmth"], a.warmth)
        GLES30.glUniform1f(u["uTint"], a.tint)
        GLES30.glUniform1f(u["uStyleTone"], a.styleTone)
        GLES30.glUniform1f(u["uStyleColor"], a.styleColor)
        GLES30.glUniform1f(u["uShadowTint"], a.shadowTint)
        GLES30.glUniform1f(u["uHighlightTint"], a.highlightTint)
        GLES30.glUniform1f(u["uFade"], a.fade)
        GLES30.glUniform1f(u["uVignette"], a.vignette)
        GLES30.glUniform1f(u["uGrain"], a.grain)
        GLES30.glUniform1f(u["uSharpen"], a.sharpen)
        GLES30.glUniform1f(u["uTime"], timeSec)
        GLES30.glUniform2f(u["uInputTexel"], inputTexelX, inputTexelY)
        GLES30.glUniform1f(u["uAspect"], outputAspect)

        // LUT Studio 3D LUT + Look Builder uniforms
        GLES30.glUniform1f(u["uLut3DMix"], if (customActive) lut3D!!.intensity.coerceIn(0f, 1f) else 0f)
        GLES30.glUniform1f(u["uLut3DSize"], if (customActive) lut3D!!.size.toFloat() else 2f)
        GLES30.glUniform1i(u["uLut3DTetra"], if (customActive && lut3D!!.preferTetrahedral) 1 else 0)
        GLES30.glUniform1i(u["uLut3DInputSpace"], lut3D?.inputSpace?.shaderCode ?: 0)
        GLES30.glUniform1i(u["uLut3DHdrMode"], lut3D?.hdrMode?.shaderCode ?: 0)
        GLES30.glUniform1i(u["uHdrActive"], if (lut3D?.hdrActive == true) 1 else 0)
        GLES30.glUniform1f(u["uDither8Bit"], if (customActive && lut3D!!.dither8Bit) 1f else 0f)
        val dMin = lut3D?.domainMin ?: floatArrayOf(0f, 0f, 0f)
        val dMax = lut3D?.domainMax ?: floatArrayOf(1f, 1f, 1f)
        GLES30.glUniform3f(u["uLut3DDomainMin"], dMin[0], dMin[1], dMin[2])
        GLES30.glUniform3f(u["uLut3DDomainMax"], dMax[0], dMax[1], dMax[2])

        GLES30.glUniform1f(u["uSkinProtect"], lut3D?.skinToneProtect ?: 0f)
        val hs = lut3D?.hueSatWeights?.takeIf { it.size == 8 } ?: ZERO_HUE_SAT
        GLES30.glUniform1fv(u["uHueSat"], 8, hs, 0)
        GLES30.glUniform1f(u["uHueSatActive"], if (hs.any { kotlin.math.abs(it) > 1e-4f }) 1f else 0f)
        GLES30.glUniform1f(u["uHalation"], lut3D?.halation ?: 0f)
        GLES30.glUniform1f(u["uBloom"], lut3D?.bloom ?: 0f)
        GLES30.glUniform1f(u["uChromaticAberration"], lut3D?.chromaticAberration ?: 0f)
        GLES30.glUniform1f(u["uEdgeSoftness"], lut3D?.edgeSoftness ?: 0f)
        GLES30.glUniform1f(u["uLetterboxAspect"], lut3D?.letterboxAspect ?: 0f)
        GLES30.glUniform1f(u["uSplitViewRatio"], lut3D?.splitViewRatio ?: -1f)
        GLES30.glUniform1i(u["uFalseColor"], if (lut3D?.falseColorOverlay == true) 1 else 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    val IDENTITY: FloatArray = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
}
