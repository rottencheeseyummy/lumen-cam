package com.littlekenzy.lumencam.rendering.processing

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import com.littlekenzy.lumencam.domain.model.ActiveLut3DRegistry
import com.littlekenzy.lumencam.domain.model.CustomLut3DPayload
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.rendering.gl.EglCore
import com.littlekenzy.lumencam.rendering.gl.GlFramebuffer
import com.littlekenzy.lumencam.rendering.gl.GlUtil
import com.littlekenzy.lumencam.rendering.gl.GradeBinder
import com.littlekenzy.lumencam.rendering.gl.Lut3DTextureCache
import com.littlekenzy.lumencam.rendering.gl.LutTextureCache
import com.littlekenzy.lumencam.rendering.gl.ShaderLibrary
import com.littlekenzy.lumencam.rendering.gl.Uniforms
import kotlinx.coroutines.suspendCancellableCoroutine
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Headless GPU processor for stills (captured photos and the editor).
 *
 * Runs the exact same `grade.frag` / `blur.frag` / `portrait.frag` shaders as the live
 * preview on its own EGL context + pbuffer, so the saved photo matches the viewfinder.
 * The only CPU work is the upload (GLUtils.texImage2D) and one glReadPixels – there are
 * no per-pixel loops in Kotlin.
 */
class OffscreenImageProcessor(private val context: Context) {

    private val thread = HandlerThread("LumenOffscreenGL").apply { start() }
    private val handler = Handler(thread.looper)
    private var egl: EglCore? = null
    private lateinit var shaders: ShaderLibrary
    private lateinit var luts: LutTextureCache
    private val luts3D = Lut3DTextureCache(maxEntries = 8)
    private val programs = HashMap<Boolean, Pair<Int, Uniforms>>()
    private var blurProgram = 0
    private lateinit var blurU: Uniforms
    private var portraitProgram = 0
    private lateinit var portraitU: Uniforms
    private var curveTex = 0
    var maxTextureSize: Int = 4096
        private set

    private fun ensureGl() {
        if (egl != null) return
        val core = EglCore()
        val pb = core.createPbufferSurface()
        core.makeCurrent(pb)
        egl = core
        shaders = ShaderLibrary(context)
        luts = LutTextureCache(context)
        luts3D.probeCapabilities()
        blurProgram = shaders.program("quad.vert", "blur.frag")
        blurU = Uniforms(blurProgram)
        portraitProgram = shaders.program("quad.vert", "portrait.frag")
        portraitU = Uniforms(portraitProgram)
        maxTextureSize = GlUtil.maxTextureSize()
    }

    private fun gradeProgram(heavy: Boolean): Pair<Int, Uniforms> = programs.getOrPut(heavy) {
        val p = shaders.program("quad.vert", "grade.frag", if (heavy) listOf("HEAVY") else emptyList(), oes = false)
        p to Uniforms(p)
    }

    /** Max edge the GPU can process in one pass (query before decoding huge images). */
    suspend fun queryMaxSize(): Int = runOnGl { ensureGl(); maxTextureSize }

    /**
     * Applies [look] (plus optional custom 3D LUT override, defaulting to [ActiveLut3DRegistry.current])
     * to [src] and returns a new bitmap of the same size. [src] is not recycled.
     */
    suspend fun render(
        src: Bitmap,
        look: LookState,
        heavy: Boolean,
        customLut3D: CustomLut3DPayload? = ActiveLut3DRegistry.current,
    ): Bitmap = runOnGl {
        ensureGl()
        val w = src.width
        val h = src.height
        require(w <= maxTextureSize && h <= maxTextureSize) { "Image ${w}x$h exceeds GPU limit $maxTextureSize" }

        val input = GlUtil.createTextureFromBitmap(src)
        val graded = GlFramebuffer(w, h)
        var portrait: GlFramebuffer? = null
        var blurA: GlFramebuffer? = null
        var blurB: GlFramebuffer? = null
        try {
            val lut = luts.get(look.filter.lutAsset)
            val lut3DTex = luts3D.getOrUpload(customLut3D)
            curveTex = GlUtil.uploadCurveTexture(curveTex, look.curve.bakeRgba())

            graded.bind()
            val (prog, u) = gradeProgram(heavy)
            GLES30.glUseProgram(prog)
            GLES30.glUniformMatrix4fv(u["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
            GradeBinder.bind(
                u, look, input, oes = false, lutTex = lut, curveTex = curveTex,
                timeSec = 0.37f, inputTexelX = 1f / w, inputTexelY = 1f / h, outputAspect = w.toFloat() / h,
                lut3DTex = lut3DTex, lut3D = customLut3D,
            )
            GlUtil.drawQuad()
            var result = graded

            if (look.portrait.enabled) {
                // Blur radius scales with resolution so the bokeh looks the same as on the preview.
                val ds = 4
                val bw = (w / ds).coerceAtLeast(8)
                val bh = (h / ds).coerceAtLeast(8)
                blurA = GlFramebuffer(bw, bh)
                blurB = GlFramebuffer(bw, bh)
                GLES30.glUseProgram(blurProgram)
                GLES30.glUniformMatrix4fv(blurU["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
                GLES30.glUniform1i(blurU["uInput"], 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                var src2 = graded.texture
                val spread = 1.6f * (maxOf(w, h) / 1920f).coerceAtLeast(1f)
                repeat(3) { i ->
                    val k = spread * (1f + i * 0.75f)
                    blurA.bind()
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, src2)
                    GLES30.glUniform2f(blurU["uStep"], k / bw, 0f)
                    GlUtil.drawQuad()
                    blurB.bind()
                    GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurA.texture)
                    GLES30.glUniform2f(blurU["uStep"], 0f, k / bh)
                    GlUtil.drawQuad()
                    src2 = blurB.texture
                }
                val out = GlFramebuffer(w, h)
                portrait = out
                out.bind()
                GLES30.glUseProgram(portraitProgram)
                GLES30.glUniformMatrix4fv(portraitU["uUvMatrix"], 1, false, GradeBinder.IDENTITY, 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, graded.texture)
                GLES30.glUniform1i(portraitU["uSharp"], 0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, blurB.texture)
                GLES30.glUniform1i(portraitU["uBlur"], 1)
                // Bitmap row 0 is uploaded to t = 0, so texture space is top-left origin here.
                GLES30.glUniform2f(portraitU["uFocus"], look.portrait.focusX, look.portrait.focusY)
                GLES30.glUniform1f(portraitU["uRadius"], look.portrait.radius)
                GLES30.glUniform1f(portraitU["uStrength"], look.portrait.strength)
                GLES30.glUniform1f(portraitU["uAspect"], w.toFloat() / h)
                GlUtil.drawQuad()
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
                result = out
            }

            // Read back. FBO row 0 holds image row 0 (see class docs), so no flip is needed.
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, result.fbo)
            val buf = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            GLES30.glPixelStorei(GLES30.GL_PACK_ALIGNMENT, 1)
            GLES30.glReadPixels(0, 0, w, h, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
            buf.position(0)
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            out.copyPixelsFromBuffer(buf)
            out
        } finally {
            GlUtil.deleteTexture(input)
            graded.release()
            portrait?.release()
            blurA?.release()
            blurB?.release()
        }
    }

    private suspend fun <T> runOnGl(block: () -> T): T = suspendCancellableCoroutine { cont ->
        handler.post {
            try {
                cont.resume(block())
            } catch (t: Throwable) {
                cont.resumeWithException(t)
            }
        }
    }

    fun release() {
        handler.post {
            egl?.let {
                luts.release()
                luts3D.release()
                it.release()
            }
            egl = null
            thread.quitSafely()
        }
    }
}
