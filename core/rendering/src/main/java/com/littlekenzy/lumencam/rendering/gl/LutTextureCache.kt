package com.littlekenzy.lumencam.rendering.gl

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30
import android.util.Log

/**
 * Per-GL-context cache of LUT textures loaded from `assets/luts`. LUT PNGs must not be
 * premultiplied/scaled, so they are decoded with inScaled = false.
 */
class LutTextureCache(private val context: Context) {
    private val textures = HashMap<String, Int>()

    fun get(asset: String?): Int {
        if (asset == null) return 0
        textures[asset]?.let { return it }
        val tex = try {
            val opts = BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = context.assets.open(asset).use { BitmapFactory.decodeStream(it, null, opts) }
                ?: return 0
            val id = GlUtil.createTextureFromBitmap(bmp, GLES30.GL_LINEAR)
            bmp.recycle()
            id
        } catch (t: Throwable) {
            Log.w("LutTextureCache", "Failed to load LUT $asset", t)
            0
        }
        if (tex != 0) textures[asset] = tex
        return tex
    }

    fun release() {
        textures.values.forEach { GlUtil.deleteTexture(it) }
        textures.clear()
    }
}
