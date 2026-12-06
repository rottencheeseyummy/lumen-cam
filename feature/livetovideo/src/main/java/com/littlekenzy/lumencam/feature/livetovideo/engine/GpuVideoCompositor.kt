package com.littlekenzy.lumencam.feature.livetovideo.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.opengl.GLUtils
import android.view.Surface
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.feature.livetovideo.domain.ColorSpaceKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.WatermarkPosition
import com.littlekenzy.lumencam.rendering.gl.EglCore
import com.littlekenzy.lumencam.rendering.gl.GlFramebuffer
import com.littlekenzy.lumencam.rendering.gl.GlUtil
import com.littlekenzy.lumencam.rendering.gl.Lut3DTextureCache
import com.littlekenzy.lumencam.rendering.gl.LutTextureCache
import com.littlekenzy.lumencam.rendering.gl.Uniforms
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * OpenGL ES 3.0 GPU compositor for Live to Video export & preview:
 *  - GPU optical-flow / frame-blending interpolation (`ltv_optflow.frag`)
 *  - Crop / Fit-Blur / Fit-Color framing + face-aware pan + Ken Burns + stabilization
 *  - HDR (HLG/PQ) -> SDR ACES filmic tone-mapping + Lanczos-like upscale sharpening
 *  - Cross-clip Colour Match + LumenCam 64^3 LUTs + ToneCurve + LookAdjustments
 *  - All 6 transitions including subtle Liquid-glass morph
 *  - Optional watermark & capture date/time overlay
 */
class GpuVideoCompositor(
    private val context: Context,
    val outputWidth: Int,
    val outputHeight: Int,
    targetSurface: Surface? = null,
) {
    private val egl = EglCore()
    private val surface: EGLSurface = if (targetSurface != null) {
        egl.createWindowSurface(targetSurface)
    } else {
        egl.createPbufferSurface(outputWidth, outputHeight)
    }

    private val composeProgram: Int
    private val optFlowProgram: Int
    private val composeU: Uniforms
    private val optFlowU: Uniforms
    private val luts = LutTextureCache(context)
    private val luts3D = Lut3DTextureCache(maxEntries = 4)

    private var texAPrev = 0
    private var texANext = 0
    private var texB = 0
    private var curveTex = 0
    private var overlayTex = 0
    private var interpFbo: GlFramebuffer? = null
    private var lastCurve: ToneCurve? = null

    data class FrameParams(
        val frameA: Bitmap,
        val frameANext: Bitmap? = null,
        val interpAlpha: Float = 0f,
        val interpGpuMode: Int = 0, // 0=dup, 1=blend, 2=optical flow
        val frameB: Bitmap? = null,
        val transition: TransitionKind = TransitionKind.NONE,
        val transitionT: Float = 0f,
        val uvRectA: FloatArray = floatArrayOf(1f, 1f, 0f, 0f),
        val uvRectB: FloatArray = floatArrayOf(1f, 1f, 0f, 0f),
        val fillMode: FillMode = FillMode.CROP,
        val solidColorArgb: Long = 0xFF0B0C10,
        val upscaleSharpen: Boolean = false,
        val sourceColorSpace: ColorSpaceKind = ColorSpaceKind.SDR_BT709,
        val outputHdr: Boolean = false,
        val colorMatchGain: FloatArray = floatArrayOf(1f, 1f, 1f),
        val colorMatchOffset: FloatArray = floatArrayOf(0f, 0f, 0f),
        val filterId: String = FilterPreset.ORIGINAL.id,
        val filterIntensity: Float = 1f,
        val adjustments: LookAdjustments = LookAdjustments(),
        val toneCurve: ToneCurve = ToneCurve.IDENTITY,
        val bypassLook: Boolean = false,
        val overlayAlpha: Float = 0f,
    )

    init {
        egl.makeCurrent(surface)
        val vert = context.assets.open("shaders/ltv/ltv_quad.vert").bufferedReader().readText()
        val composeFrag = context.assets.open("shaders/ltv/ltv_compose.frag").bufferedReader().readText()
        val optFlowFrag = context.assets.open("shaders/ltv/ltv_optflow.frag").bufferedReader().readText()

        composeProgram = GlUtil.compileProgram(vert, composeFrag, "ltv_compose")
        optFlowProgram = GlUtil.compileProgram(vert, optFlowFrag, "ltv_optflow")
        composeU = Uniforms(composeProgram)
        optFlowU = Uniforms(optFlowProgram)

        texAPrev = create2dTexture()
        texANext = create2dTexture()
        texB = create2dTexture()
        curveTex = create2dTexture()
        overlayTex = create2dTexture()
        luts3D.probeCapabilities()
    }

    /** Uploads an optional watermark / date-time overlay rendered once per export. */
    fun uploadOverlay(
        watermarkEnabled: Boolean,
        watermarkPosition: WatermarkPosition,
        dateOverlayEnabled: Boolean,
        captureTimeMs: Long,
    ): Boolean {
        if (!watermarkEnabled && !dateOverlayEnabled) return false
        val bmp = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val scale = (minOf(outputWidth, outputHeight) / 1080f).coerceIn(0.6f, 2.5f)
        val margin = 36f * scale

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 30f * scale
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setShadowLayer(6f * scale, 0f, 2f * scale, Color.argb(170, 0, 0, 0))
        }

        if (watermarkEnabled) {
            val text = "LumenCam"
            val tw = paint.measureText(text)
            val fm = paint.fontMetrics
            val x = when (watermarkPosition) {
                WatermarkPosition.TOP_LEFT, WatermarkPosition.BOTTOM_LEFT -> margin
                WatermarkPosition.TOP_RIGHT, WatermarkPosition.BOTTOM_RIGHT -> outputWidth - margin - tw
            }
            val y = when (watermarkPosition) {
                WatermarkPosition.TOP_LEFT, WatermarkPosition.TOP_RIGHT -> margin - fm.ascent
                WatermarkPosition.BOTTOM_LEFT, WatermarkPosition.BOTTOM_RIGHT -> outputHeight - margin - fm.descent
            }
            canvas.drawText(text, x, y, paint)
        }

        if (dateOverlayEnabled && captureTimeMs > 0L) {
            val dateText = SimpleDateFormat("yyyy · MM · dd   HH:mm", Locale.US).format(Date(captureTimeMs))
            paint.textSize = 24f * scale
            paint.typeface = Typeface.MONOSPACE
            val tw = paint.measureText(dateText)
            val fm = paint.fontMetrics
            val x = if (watermarkEnabled && watermarkPosition == WatermarkPosition.BOTTOM_LEFT) {
                outputWidth - margin - tw
            } else {
                margin
            }
            val y = outputHeight - margin - fm.descent
            canvas.drawText(dateText, x, y, paint)
        }

        egl.makeCurrent(surface)
        uploadBitmap(overlayTex, bmp)
        bmp.recycle()
        return true
    }

    /** Renders one composed output frame into the bound Surface with exact PTS [ptsNs]. */
    fun renderFrame(params: FrameParams, ptsNs: Long) {
        egl.makeCurrent(surface)
        uploadBitmap(texAPrev, params.frameA)

        // Stage A: Optional GPU optical-flow / frame-blend interpolation into interpFbo
        val activeClipATex = if (params.frameANext != null && params.interpAlpha > 0.005f && params.interpAlpha < 0.995f && params.interpGpuMode > 0) {
            uploadBitmap(texANext, params.frameANext)
            val iw = params.frameA.width.coerceAtLeast(16)
            val ih = params.frameA.height.coerceAtLeast(16)
            val fbo = ensureInterpFbo(iw, ih)
            fbo.bind()
            GLES30.glUseProgram(optFlowProgram)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texAPrev)
            GLES30.glUniform1i(optFlowU["uPrevFrame"], 0)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texANext)
            GLES30.glUniform1i(optFlowU["uNextFrame"], 1)
            GLES30.glUniform2f(optFlowU["uTexelSize"], 1f / iw, 1f / ih)
            GLES30.glUniform1f(optFlowU["uAlpha"], params.interpAlpha)
            GLES30.glUniform1i(optFlowU["uMode"], params.interpGpuMode)
            GlUtil.drawQuad()
            fbo.texture
        } else {
            texAPrev
        }

        if (params.frameB != null && params.transitionT > 0.001f) {
            uploadBitmap(texB, params.frameB)
        }

        // Upload tone curve if changed
        if (lastCurve != params.toneCurve) {
            uploadCurve(params.toneCurve)
            lastCurve = params.toneCurve
        }

        val lutTex = luts.get(FilterPreset.byId(params.filterId).lutAsset)

        // Stage B: Full composition pass -> encoder/preview surface
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, outputWidth, outputHeight)
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        GLES30.glUseProgram(composeProgram)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, activeClipATex)
        GLES30.glUniform1i(composeU["uClipA"], 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (params.frameB != null) texB else activeClipATex)
        GLES30.glUniform1i(composeU["uClipB"], 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, lutTex)
        GLES30.glUniform1i(composeU["uLut"], 2)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTex)
        GLES30.glUniform1i(composeU["uCurve"], 3)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, overlayTex)
        GLES30.glUniform1i(composeU["uOverlay"], 4)

        val customLut = ActiveLut3DRegistry.current
        val lut3DTex = luts3D.getOrUpload(customLut)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut3DTex)
        GLES30.glUniform1i(composeU["uLut3D"], 5)
        val useCustom3D = customLut != null && customLut.isValid && customLut.intensity > 0.001f && !params.bypassLook
        GLES30.glUniform1f(composeU["uLut3DMix"], if (useCustom3D) customLut!!.intensity.coerceIn(0f, 1f) else 0f)
        GLES30.glUniform1f(composeU["uLut3DSize"], if (useCustom3D) customLut!!.size.toFloat() else 2f)
        GLES30.glUniform1i(composeU["uLut3DTetra"], if (useCustom3D && customLut!!.preferTetrahedral) 1 else 0)
        GLES30.glUniform1f(composeU["uDither8Bit"], if (useCustom3D && customLut!!.dither8Bit) 1f else 0f)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)

        GLES30.glUniform4fv(composeU["uUvRectA"], 1, params.uvRectA, 0)
        GLES30.glUniform4fv(composeU["uUvRectB"], 1, params.uvRectB, 0)
        GLES30.glUniform2f(
            composeU["uSrcTexelA"],
            1f / params.frameA.width.coerceAtLeast(1),
            1f / params.frameA.height.coerceAtLeast(1),
        )
        GLES30.glUniform1i(composeU["uFillMode"], params.fillMode.ordinal)
        val sc = params.solidColorArgb
        GLES30.glUniform3f(
            composeU["uSolidColor"],
            ((sc ushr 16) and 0xFF) / 255f,
            ((sc ushr 8) and 0xFF) / 255f,
            (sc and 0xFF) / 255f,
        )
        GLES30.glUniform1i(composeU["uUpscaleSharpen"], if (params.upscaleSharpen) 1 else 0)
        val toneMapMode = when {
            params.outputHdr -> 0
            params.sourceColorSpace == ColorSpaceKind.HDR_HLG -> 1
            params.sourceColorSpace == ColorSpaceKind.HDR_PQ -> 2
            else -> 0
        }
        GLES30.glUniform1i(composeU["uToneMapMode"], toneMapMode)

        val transCode = when (params.transition) {
            TransitionKind.NONE -> 0
            TransitionKind.CROSSFADE -> 1
            TransitionKind.DIP_BLACK -> 2
            TransitionKind.DIP_WHITE -> 3
            TransitionKind.SLIDE -> 4
            TransitionKind.ZOOM -> 5
            TransitionKind.LIQUID_GLASS_MORPH -> 6
        }
        GLES30.glUniform1i(composeU["uTransitionType"], transCode)
        GLES30.glUniform1f(composeU["uTransitionT"], params.transitionT.coerceIn(0f, 1f))

        GLES30.glUniform3fv(composeU["uColorMatchGain"], 1, params.colorMatchGain, 0)
        GLES30.glUniform3fv(composeU["uColorMatchOffset"], 1, params.colorMatchOffset, 0)

        GLES30.glUniform1i(composeU["uBypassLook"], if (params.bypassLook) 1 else 0)
        GLES30.glUniform1f(composeU["uLutMix"], if (lutTex != 0) params.filterIntensity.coerceIn(0f, 1f) else 0f)
        GLES30.glUniform1f(composeU["uCurveOn"], if (!params.toneCurve.isIdentity) 1f else 0f)
        val a = params.adjustments
        GLES30.glUniform1f(composeU["uExposure"], a.exposure)
        GLES30.glUniform1f(composeU["uContrast"], a.contrast)
        GLES30.glUniform1f(composeU["uSaturation"], a.saturation)
        GLES30.glUniform1f(composeU["uWarmth"], a.warmth)
        GLES30.glUniform1f(composeU["uTint"], a.tint)
        GLES30.glUniform1f(composeU["uVignette"], a.vignette)

        GLES30.glUniform1i(composeU["uHasOverlay"], if (params.overlayAlpha > 0.001f) 1 else 0)
        GLES30.glUniform1f(composeU["uOverlayAlpha"], params.overlayAlpha)

        GlUtil.drawQuad()
        egl.setPresentationTime(surface, ptsNs)
        egl.swapBuffers(surface)
    }

    /** Computes `(scaleX, scaleY, offsetX, offsetY)` UV transform for aspect crop/fit, face-aware pan, Ken Burns & stabilization. */
    companion object {
        fun computeUvRect(
            srcW: Int,
            srcH: Int,
            dstW: Int,
            dstH: Int,
            fillMode: FillMode,
            panX: Float,
            panY: Float,
            faceX: Float?,
            faceY: Float?,
            faceAware: Boolean,
            kenBurnsZoom: Float,
            stab: ClipStabilizer.FrameTransform,
        ): FloatArray {
            val srcAspect = srcW.toFloat() / srcH.coerceAtLeast(1)
            val dstAspect = dstW.toFloat() / dstH.coerceAtLeast(1)
            var sx = 1f
            var sy = 1f
            if (fillMode == FillMode.CROP) {
                if (srcAspect > dstAspect) {
                    sx = dstAspect / srcAspect
                } else {
                    sy = srcAspect / dstAspect
                }
            } else {
                // Fit inside frame (UVs > 1 outside content -> blur/solid backdrop)
                if (srcAspect > dstAspect) {
                    sy = srcAspect / dstAspect
                } else {
                    sx = dstAspect / srcAspect
                }
            }
            val totalZoom = (kenBurnsZoom * stab.zoomScale).coerceAtLeast(1f)
            sx /= totalZoom
            sy /= totalZoom

            val maxOffX = ((1f - sx) * 0.5f).coerceAtLeast(0f)
            val maxOffY = ((1f - sy) * 0.5f).coerceAtLeast(0f)
            val faceOffX = if (faceAware && faceX != null) (faceX - 0.5f) * 0.8f else 0f
            val faceOffY = if (faceAware && faceY != null) (faceY - 0.5f) * 0.8f else 0f
            val ox = (panX * maxOffX + faceOffX + stab.offsetX).coerceIn(-maxOffX, maxOffX)
            val oy = (panY * maxOffY + faceOffY + stab.offsetY).coerceIn(-maxOffY, maxOffY)
            return floatArrayOf(sx, sy, ox, oy)
        }
    }

    private fun ensureInterpFbo(w: Int, h: Int): GlFramebuffer {
        val cur = interpFbo
        if (cur != null && cur.width == w && cur.height == h) return cur
        cur?.release()
        return GlFramebuffer(w, h).also { interpFbo = it }
    }

    private fun create2dTexture(): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return ids[0]
    }

    private fun uploadBitmap(texId: Int, bmp: Bitmap) {
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texId)
        GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, bmp, 0)
    }

    private fun uploadCurve(curve: ToneCurve) {
        curveTex = GlUtil.uploadCurveTexture(curveTex, curve.bakeRgba())
    }

    fun release() {
        runCatching { egl.makeCurrent(surface) }
        interpFbo?.release()
        luts.release()
        luts3D.release()
        GlUtil.deleteTexture(texAPrev)
        GlUtil.deleteTexture(texANext)
        GlUtil.deleteTexture(texB)
        GlUtil.deleteTexture(curveTex)
        GlUtil.deleteTexture(overlayTex)
        if (composeProgram != 0) GLES30.glDeleteProgram(composeProgram)
        if (optFlowProgram != 0) GLES30.glDeleteProgram(optFlowProgram)
        egl.releaseSurface(surface)
        egl.release()
    }
}
