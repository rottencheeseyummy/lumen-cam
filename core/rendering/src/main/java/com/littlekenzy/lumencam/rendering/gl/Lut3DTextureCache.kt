package com.littlekenzy.lumencam.rendering.gl

import android.opengl.GLES30
import android.util.Log
import com.littlekenzy.lumencam.domain.model.CustomLut3DPayload
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

private const val TAG = "Lut3DTextureCache"

data class GlLut3DCapabilities(
    val supported: Boolean,
    val max3DTextureSize: Int,
    val supportsFloat16: Boolean,
)

/**
 * Per-GL-context LRU cache of OpenGL ES 3.0 `GL_TEXTURE_3D` colour cubes.
 *
 * Shared by live preview (`CameraRenderer`), photo capture (`OffscreenImageProcessor`),
 * video recording, Clean Shot, and Live to Video (`GpuVideoCompositor`) so switching
 * custom 3D LUTs takes < 1 ms and never stutters the viewfinder.
 */
class Lut3DTextureCache(private val maxEntries: Int = 8) {

    private data class Entry(val key: String, val texId: Int, var lastUseTick: Long)

    private val entries = LinkedHashMap<String, Entry>()
    private var tick = 0L
    private var dummyTex = 0

    var capabilities: GlLut3DCapabilities = GlLut3DCapabilities(true, 256, true)
        private set

    fun probeCapabilities(): GlLut3DCapabilities {
        val v = IntArray(1)
        GLES30.glGetIntegerv(GLES30.GL_MAX_3D_TEXTURE_SIZE, v, 0)
        val max3D = v[0].takeIf { it >= 16 } ?: 256
        // OpenGL ES 3.0 core mandates GL_RGBA16F texture filtering with GL_LINEAR.
        val caps = GlLut3DCapabilities(
            supported = max3D >= 16,
            max3DTextureSize = max3D,
            supportsFloat16 = max3D >= 16,
        )
        capabilities = caps
        return caps
    }

    /** Returns a valid 1×1×1 3D texture to keep `sampler3D uLut3D` always complete on every driver. */
    fun dummyTexture(): Int {
        if (dummyTex != 0) return dummyTex
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val tex = ids[0]
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        val buf = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        buf.put(0).put(0).put(0).put(255.toByte()).position(0)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            1, 1, 1, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        setParams3D()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        dummyTex = tex
        return tex
    }

    fun getOrUpload(payload: CustomLut3DPayload?): Int {
        if (payload == null || !payload.isValid) return dummyTexture()
        val caps = capabilities
        if (!caps.supported || payload.size > caps.max3DTextureSize) return dummyTexture()

        val useHalf = payload.preferFloat16 && caps.supportsFloat16
        val key = "${payload.contentHash}_${payload.size}_$useHalf"
        entries[key]?.let { existing ->
            existing.lastUseTick = ++tick
            return existing.texId
        }

        // Evict least-recently-used texture if full
        if (entries.size >= maxEntries) {
            val lru = entries.values.minByOrNull { it.lastUseTick }
            if (lru != null) {
                entries.remove(lru.key)
                GlUtil.deleteTexture(lru.texId)
            }
        }

        val texId = try {
            upload3D(payload.size, payload.rgbData, useHalf)
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to upload 3D LUT ${payload.title} (${payload.size}^3)", t)
            return dummyTexture()
        }
        if (texId != 0) {
            entries[key] = Entry(key, texId, ++tick)
            return texId
        }
        return dummyTexture()
    }

    private fun upload3D(size: Int, rgb: FloatArray, useFloat16: Boolean): Int {
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        val tex = ids[0]
        if (tex == 0) return 0

        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, tex)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        val voxelCount = size * size * size

        if (useFloat16) {
            val bb = ByteBuffer.allocateDirect(voxelCount * 4 * 2).order(ByteOrder.nativeOrder())
            val sb = bb.asShortBuffer()
            val oneHalf = floatToHalf(1f)
            var src = 0
            for (i in 0 until voxelCount) {
                sb.put(floatToHalf(rgb[src++]))
                sb.put(floatToHalf(rgb[src++]))
                sb.put(floatToHalf(rgb[src++]))
                sb.put(oneHalf)
            }
            bb.position(0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA16F,
                size, size, size, 0, GLES30.GL_RGBA, GLES30.GL_HALF_FLOAT, bb,
            )
        } else {
            val bb = ByteBuffer.allocateDirect(voxelCount * 4).order(ByteOrder.nativeOrder())
            var src = 0
            for (i in 0 until voxelCount) {
                bb.put((rgb[src++].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                bb.put((rgb[src++].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                bb.put((rgb[src++].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                bb.put(0xFF.toByte())
            }
            bb.position(0)
            GLES30.glTexImage3D(
                GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
                size, size, size, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, bb,
            )
        }
        setParams3D()
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        GlUtil.checkError("uploadLut3D")
        return tex
    }

    private fun setParams3D() {
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
    }

    fun release() {
        entries.values.forEach { GlUtil.deleteTexture(it.texId) }
        entries.clear()
        GlUtil.deleteTexture(dummyTex)
        dummyTex = 0
    }

    companion object {
        /** IEEE-754 binary32 -> binary16 (half-float) conversion (API 24+ safe, zero allocations). */
        fun floatToHalf(value: Float): Short {
            val bits = java.lang.Float.floatToRawIntBits(value)
            val sign = (bits ushr 16) and 0x8000
            val exp = ((bits ushr 23) and 0xFF) - 127
            val mant = bits and 0x007FFFFF
            return when {
                exp > 15 -> (sign or 0x7BFF).toShort() // clamp finite max half (~65504)
                exp < -14 -> {
                    if (exp < -24) sign.toShort()
                    else {
                        val sub = (mant or 0x00800000) ushr (-exp - 14 + 13)
                        (sign or sub).toShort()
                    }
                }
                else -> (sign or ((exp + 15) shl 10) or (mant ushr 13)).toShort()
            }
        }
    }
}
