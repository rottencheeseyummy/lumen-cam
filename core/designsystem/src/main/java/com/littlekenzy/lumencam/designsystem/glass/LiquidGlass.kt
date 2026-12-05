package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.foundation.border
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.theme.GlassStyle
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle

/**
 * A glass rectangle in root (window) pixels. Over the camera, every control registers its
 * rectangle here and the GL composite renders real refraction/blur underneath it.
 */
@Immutable
data class GlassRect(val bounds: Rect, val cornerRadiusPx: Float, val order: Int)

/** Collects the glass shapes currently on screen (observable snapshot state). */
class GlassRegistry {
    val regions: SnapshotStateMap<Any, GlassRect> = mutableStateMapOf()
}

val LocalGlassRegistry = compositionLocalOf<GlassRegistry?> { null }

/**
 * Registers this element's bounds as a liquid-glass region for the GPU composite.
 * No-op when no [GlassRegistry] is provided (non-camera screens).
 */
fun Modifier.glassRegion(key: Any, cornerRadius: Dp, order: Int = 0): Modifier = composed {
    val registry = LocalGlassRegistry.current ?: return@composed this
    val radiusPx = with(LocalDensity.current) { cornerRadius.toPx() }
    DisposableEffect(key) { onDispose { registry.regions.remove(key) } }
    this.onGloballyPositioned { coords ->
        val b = coords.boundsInRoot()
        if (b.width > 0f && b.height > 0f) {
            val r = GlassRect(b, radiusPx, order)
            if (registry.regions[key] != r) registry.regions[key] = r
        } else {
            registry.regions.remove(key)
        }
    }
}

/**
 * Liquid-glass surface for Compose.
 *
 * - API 33+: an AGSL RuntimeShader paints a physically-inspired sheen (top light falloff,
 *   a diagonal caustic band and fine grain that kills banding) as a ShaderBrush.
 * - API < 33: equivalent gradient brushes.
 * - Always: a 1 dp specular rim (bright top edge, fading bottom edge).
 *
 * @param overGpuGlass true when the GL renderer already draws blur/refraction behind this
 * element (camera screen) – then only the sheen and rim are added, no extra fill.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    overGpuGlass: Boolean = false,
    rimWidth: Dp = 1.dp,
): Modifier = composed {
    val style = LocalGlassStyle.current
    val sheen = rememberSheenShader(style)
    this
        .clip(shape)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            if (!overGpuGlass) drawOutline(outline, style.fill)
            if (sheen != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sheen.update(size.width, size.height, if (overGpuGlass) 0.55f else 1f)
                drawOutline(outline, sheen.brush)
            } else {
                drawOutline(
                    outline,
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = if (style.isDark) 0.10f else 0.35f),
                        0.55f to Color.Transparent,
                    ),
                )
            }
        }
        .border(rimWidth, Brush.verticalGradient(listOf(style.rimTop, style.rimBottom)), shape)
}

private class SheenShader(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(w: Float, h: Float, strength: Float) {
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("strength", strength)
    }
}

@Composable
private fun rememberSheenShader(style: GlassStyle): SheenShader? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember(style) { createSheen(style) }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createSheen(style: GlassStyle): SheenShader {
    val shader = RuntimeShader(SHEEN_AGSL)
    val c = Color(style.tint.toArgb())
    shader.setFloatUniform("tint", c.red, c.green, c.blue, if (style.isDark) 1f else 0f)
    return SheenShader(shader, ShaderBrush(shader))
}

/**
 * AGSL glass sheen. Output is premultiplied alpha.
 *  - `top`: light falling on the glass from above (strong on the upper 40%).
 *  - `band`: a soft diagonal caustic, the signature "liquid" highlight.
 *  - `grain`: ±1% noise to avoid gradient banding on 8-bit panels.
 */
private const val SHEEN_AGSL = """
uniform float2 size;
uniform float strength;
uniform float4 tint;

half4 main(float2 p) {
    float2 uv = p / max(size, float2(1.0));
    float top = smoothstep(0.62, 0.0, uv.y);
    float diag = uv.x * 0.8 + uv.y * 0.55;
    float band = smoothstep(0.16, 0.0, abs(diag - 0.42)) * 0.6 + smoothstep(0.08, 0.0, abs(diag - 0.62)) * 0.25;
    float grain = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    float dark = tint.a;
    float a = (top * mix(0.22, 0.10, dark) + band * mix(0.16, 0.09, dark) + grain * 0.015) * strength;
    a = clamp(a, 0.0, 0.5);
    return half4(half3(1.0) * a, a);
}
"""
