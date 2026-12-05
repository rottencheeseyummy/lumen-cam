package com.littlekenzy.lumencam.rendering.gl

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.littlekenzy.lumencam.domain.model.LookState

/**
 * Binds the uniforms of `grade.frag` for a [LookState]. Shared by the live preview
 * renderer and the offscreen photo processor so preview == saved photo.
 *
 * Texture units: 0 = input (OES or 2D), 1 = LUT, 2 = tone curve.
 */
object GradeBinder {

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

        val a = look.adjustments
        GLES30.glUniform1f(u["uLutMix"], if (lutTex != 0) look.filterIntensity.coerceIn(0f, 1f) else 0f)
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
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    val IDENTITY: FloatArray = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0) }
}
