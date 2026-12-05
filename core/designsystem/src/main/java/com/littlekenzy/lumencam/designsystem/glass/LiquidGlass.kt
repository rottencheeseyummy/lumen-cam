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
 * rectangle here and the GL composite renders real refraction/dispersion/iridescence underneath.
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
 * Apple Liquid Glass surface for Compose (optical model from `ektogamat/apple-liquid-glass`):
 *
 * - Over the camera (`overGpuGlass = true`): the GL `composite.frag` already renders IOR 1.8
 *   refraction, 5-band chromatic dispersion, thin-film iridescence and clearcoat specular —
 *   so Compose adds only a razor-clean iridescent clearcoat rim and subtle surface sheen.
 * - Elsewhere (`overGpuGlass = false`, Gallery / Settings / Editor):
 *   - API 33+: an AGSL RuntimeShader computes a 3D beveled pillow normal, thin-film
 *     iridescence (`iridescence = 0.9`), clearcoat specular (`clearcoat = 0.4`, `roughness = 0.05`)
 *     and fine anti-banding dither.
 *   - API < 33: equivalent iridescent rim + clearcoat gradient fallback.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    overGpuGlass: Boolean = false,
    rimWidth: Dp = 0.85.dp,
): Modifier = composed {
    val style = LocalGlassStyle.current
    val sheen = rememberSheenShader(style)
    val rimBrush = remember(style) {
        if (style.isDark) {
            Brush.linearGradient(
                listOf(
                    Color(0x88FFFFFF),
                    Color(0x44AEE8FF),
                    Color(0x22FFD6F5),
                    Color(0x55FFFFFF),
                ),
            )
        } else {
            Brush.linearGradient(
                listOf(
                    Color(0xE6FFFFFF),
                    Color(0x88BCE6FF),
                    Color(0x66F8D8F2),
                    Color(0x33000000),
                ),
            )
        }
    }
    this
        .clip(shape)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            if (!overGpuGlass) drawOutline(outline, style.fill)
            if (sheen != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sheen.update(size.width, size.height, if (overGpuGlass) 0.35f else 1f)
                drawOutline(outline, sheen.brush)
            } else {
                drawOutline(
                    outline,
                    Brush.verticalGradient(
                        0f to Color.White.copy(alpha = if (style.isDark) 0.14f else 0.45f),
                        0.45f to Color.Transparent,
                        1f to Color(0xFF9BE7FF).copy(alpha = if (style.isDark) 0.06f else 0.12f),
                    ),
                )
            }
        }
        .border(rimWidth, rimBrush, shape)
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
 * AGSL Apple Liquid Glass surface shader (ported from `ektogamat/apple-liquid-glass`):
 *  - 3D rounded-pillow bevel normal from edge proximity
 *  - Schlick Fresnel (IOR 1.8) + thin-film interference iridescence along the bevel
 *  - Clearcoat top-left studio highlight + diagonal caustic sheen + anti-banding dither
 * Output is premultiplied alpha.
 */
private const val SHEEN_AGSL = """
uniform float2 size;
uniform float strength;
uniform float4 tint;

float3 evalIridescence(float cosTheta, float thicknessNm) {
    float opd = 2.0 * 1.38 * thicknessNm * max(cosTheta, 0.08);
    float3 phase = 6.2831853 * opd / float3(650.0, 510.0, 475.0);
    return 0.5 + 0.5 * cos(phase + float3(0.0, 1.8, 3.6));
}

half4 main(float2 p) {
    float2 sz = max(size, float2(1.0));
    float2 uv = p / sz;
    float edgeDist = min(min(p.x, sz.x - p.x), min(p.y, sz.y - p.y));
    float bevel = clamp(1.0 - edgeDist / 26.0, 0.0, 1.0);
    float bevelCurve = bevel * bevel;
    float cosTheta = sqrt(max(1.0 - bevelCurve * 0.82, 0.08));

    // Schlick Fresnel (IOR = 1.8 -> F0 = 0.0816) + thin-film iridescence
    float fresnel = 0.0816 + (1.0 - 0.0816) * pow(1.0 - cosTheta, 3.4);
    float filmNm = mix(170.0, 340.0, clamp(uv.x * 0.65 + uv.y * 0.35, 0.0, 1.0));
    float3 irid = evalIridescence(cosTheta, filmNm);

    // Clearcoat top specular + diagonal liquid caustic
    float top = smoothstep(0.55, 0.0, uv.y);
    float diag = uv.x * 0.78 + uv.y * 0.52;
    float caustic = smoothstep(0.14, 0.0, abs(diag - 0.40)) * 0.45 + smoothstep(0.07, 0.0, abs(diag - 0.60)) * 0.22;
    float grain = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5;

    float dark = tint.a;
    float whiteSpec = (top * mix(0.26, 0.11, dark) + caustic * mix(0.18, 0.09, dark) + fresnel * 0.18) * strength;
    float iridAmt = fresnel * bevelCurve * mix(0.24, 0.16, dark) * strength;
    float3 col = float3(1.0) * whiteSpec + irid * iridAmt + grain * 0.008;
    float a = clamp(whiteSpec + iridAmt, 0.0, 0.62);
    return half4(half3(col), half(a));
}
"""
