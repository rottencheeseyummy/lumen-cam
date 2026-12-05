package com.littlekenzy.lumencam.rendering.gl

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLUtils
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

private const val TAG = "LumenGL"

/** Small GLES 3.0 helpers shared by the preview renderer and the offscreen processor. */
object GlUtil {

    /** Full-screen triangle strip: x, y, u, v. */
    private val QUAD = floatArrayOf(
        -1f, -1f, 0f, 0f,
        1f, -1f, 1f, 0f,
        -1f, 1f, 0f, 1f,
        1f, 1f, 1f, 1f,
    )

    val quadBuffer: FloatBuffer = ByteBuffer.allocateDirect(QUAD.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(QUAD); position(0) }

    fun checkError(op: String) {
        val err = GLES30.glGetError()
        if (err != GLES30.GL_NO_ERROR) Log.w(TAG, "$op: glError 0x${Integer.toHexString(err)}")
    }

    fun createOesTexture(): Int {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex[0])
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return tex[0]
    }

    fun createTexture2D(width: Int, height: Int, filter: Int = GLES30.GL_LINEAR): Int {
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, width, height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        setParams2D(filter)
        return tex[0]
    }

    /**
     * Uploads an ARGB_8888 bitmap (memory layout = RGBA bytes) with an explicit
     * glTexImage2D. GLUtils.texImage2D silently fails on some drivers/bitmap colour spaces,
     * which produced black photos on the emulator – explicit upload is deterministic.
     */
    fun createTextureFromBitmap(bitmap: Bitmap, filter: Int = GLES30.GL_LINEAR): Int {
        val src = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else bitmap.copy(Bitmap.Config.ARGB_8888, false)
        val buf = ByteBuffer.allocateDirect(src.byteCount).order(ByteOrder.nativeOrder())
        src.copyPixelsToBuffer(buf)
        buf.position(0)
        val tex = IntArray(1)
        GLES30.glGenTextures(1, tex, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex[0])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, src.width, src.height, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        setParams2D(filter)
        if (src !== bitmap) src.recycle()
        return tex[0]
    }

    /** Creates or updates a 256×1 RGBA texture (tone-curve table). */
    fun uploadCurveTexture(existing: Int, rgba: ByteArray): Int {
        val tex = if (existing != 0) existing else IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tex)
        val buf = ByteBuffer.allocateDirect(rgba.size).order(ByteOrder.nativeOrder()).put(rgba).also { it.position(0) }
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, 256, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf)
        setParams2D(GLES30.GL_LINEAR)
        return tex
    }

    private fun setParams2D(filter: Int) {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, filter)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    fun deleteTexture(tex: Int) {
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
    }

    fun compileProgram(vertexSrc: String, fragmentSrc: String, name: String): Int {
        val vs = compileShader(GLES30.GL_VERTEX_SHADER, vertexSrc, "$name.vert")
        val fs = compileShader(GLES30.GL_FRAGMENT_SHADER, fragmentSrc, "$name.frag")
        val program = GLES30.glCreateProgram()
        GLES30.glAttachShader(program, vs)
        GLES30.glAttachShader(program, fs)
        GLES30.glBindAttribLocation(program, 0, "aPosition")
        GLES30.glBindAttribLocation(program, 1, "aTexCoord")
        GLES30.glLinkProgram(program)
        val status = IntArray(1)
        GLES30.glGetProgramiv(program, GLES30.GL_LINK_STATUS, status, 0)
        GLES30.glDeleteShader(vs)
        GLES30.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(program)
            GLES30.glDeleteProgram(program)
            throw IllegalStateException("Link failed for $name: $log")
        }
        return program
    }

    private fun compileShader(type: Int, src: String, name: String): Int {
        val shader = GLES30.glCreateShader(type)
        GLES30.glShaderSource(shader, src)
        GLES30.glCompileShader(shader)
        val status = IntArray(1)
        GLES30.glGetShaderiv(shader, GLES30.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(shader)
            GLES30.glDeleteShader(shader)
            throw IllegalStateException("Compile failed for $name: $log")
        }
        return shader
    }

    /** Binds the shared quad to attribute 0 (position) and 1 (uv) and draws it. */
    fun drawQuad() {
        quadBuffer.position(0)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        quadBuffer.position(2)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 2, GLES30.GL_FLOAT, false, 16, quadBuffer)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
    }

    fun maxTextureSize(): Int {
        val v = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, v, 0)
        val r = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_RENDERBUFFER_SIZE, r, 0)
        return minOf(v[0].takeIf { it > 0 } ?: 4096, r[0].takeIf { it > 0 } ?: 4096)
    }
}

/** RGBA8 colour-attachment framebuffer. */
class GlFramebuffer(val width: Int, val height: Int, filter: Int = GLES30.GL_LINEAR) {
    val texture: Int = GlUtil.createTexture2D(width, height, filter)
    val fbo: Int

    init {
        val ids = IntArray(1)
        GLES30.glGenFramebuffers(1, ids, 0)
        fbo = ids[0]
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, texture, 0)
        val status = GLES30.glCheckFramebufferStatus(GLES30.GL_FRAMEBUFFER)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        check(status == GLES30.GL_FRAMEBUFFER_COMPLETE) { "Framebuffer incomplete: 0x${Integer.toHexString(status)}" }
    }

    fun bind() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, fbo)
        GLES30.glViewport(0, 0, width, height)
    }

    fun release() {
        GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GlUtil.deleteTexture(texture)
    }
}

/**
 * Loads GLSL sources from `assets/shaders` and prepends `#version 300 es` plus feature
 * `#define`s. This is how the quality tiers compile lighter shader variants: low-end
 * devices get programs without the HEAVY branches instead of runtime `if`s.
 */
class ShaderLibrary(private val context: Context) {
    private val cache = HashMap<String, String>()

    fun source(file: String, defines: List<String> = emptyList(), oes: Boolean = false): String {
        val body = cache.getOrPut(file) {
            context.assets.open("shaders/$file").bufferedReader().use { it.readText() }
        }
        return buildString {
            append("#version 300 es\n")
            if (oes) append("#extension GL_OES_EGL_image_external_essl3 : require\n#define OES_INPUT 1\n")
            defines.forEach { append("#define ").append(it).append(" 1\n") }
            append(body.replace("INPUT_SAMPLER", if (oes) "samplerExternalOES" else "sampler2D"))
        }
    }

    fun program(vert: String, frag: String, defines: List<String> = emptyList(), oes: Boolean = false): Int =
        GlUtil.compileProgram(source(vert, defines, false), source(frag, defines, oes), "$vert+$frag${defines.joinToString(prefix = "[", postfix = "]")}")
}

/** Uniform location cache per program. */
class Uniforms(private val program: Int) {
    private val map = HashMap<String, Int>()
    operator fun get(name: String): Int = map.getOrPut(name) { GLES30.glGetUniformLocation(program, name) }
}
