package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.theme.GlassStyle
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Calibrated jelly spring matching the Liquid Glass reference
 * (SwiftUI response = 0.45, dampingFraction = 0.55 -> Compose dampingRatio = 0.55, stiffness ≈ 260).
 */
fun <T> liquidJellySpring() = spring<T>(dampingRatio = 0.55f, stiffness = 260f)

/** Checks Android's system Reduce Motion / Animator Duration Scale preference. */
@Composable
fun rememberReduceMotion(): Boolean {
    val context = LocalContext.current
    return remember(context) {
        runCatching {
            Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }.getOrDefault(false)
    }
}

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
 * Interactive liquid-stretch physics: tapping or dragging stretches the glass organically
 * toward the finger and settles back with a jelly spring (interruptible; disabled under Reduce Motion).
 * Observes pointers in the Initial pass without consuming them so clicks/taps remain unaffected.
 */
fun Modifier.liquidTouchStretch(
    enabled: Boolean = true,
    maxTranslateDp: Dp = 5.dp,
    maxScaleDelta: Float = 0.055f,
): Modifier = composed {
    val reduceMotion = rememberReduceMotion()
    if (!enabled || reduceMotion) return@composed this

    val scope = rememberCoroutineScope()
    val maxPx = with(LocalDensity.current) { maxTranslateDp.toPx() }
    val tx = remember { Animatable(0f) }
    val ty = remember { Animatable(0f) }
    val sx = remember { Animatable(1f) }
    val sy = remember { Animatable(1f) }

    this
        .graphicsLayer {
            translationX = tx.value
            translationY = ty.value
            scaleX = sx.value
            scaleY = sy.value
        }
        .pointerInput(enabled, maxPx, maxScaleDelta) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val invW = 1f / size.width.coerceAtLeast(1).toFloat()
                val invH = 1f / size.height.coerceAtLeast(1).toFloat()

                fun stretchToward(pos: Offset) {
                    val nx = ((pos.x - cx) * invW * 2f).coerceIn(-1.4f, 1.4f)
                    val ny = ((pos.y - cy) * invH * 2f).coerceIn(-1.4f, 1.4f)
                    val targetTx = nx.coerceIn(-1f, 1f) * maxPx
                    val targetTy = ny.coerceIn(-1f, 1f) * maxPx
                    // Volume-preserving anisotropic jelly stretch along pull axis
                    val pullX = abs(nx).coerceIn(0f, 1.2f)
                    val pullY = abs(ny).coerceIn(0f, 1.2f)
                    val targetSx = 1f + (pullX - pullY * 0.45f) * maxScaleDelta + 0.02f
                    val targetSy = 1f + (pullY - pullX * 0.45f) * maxScaleDelta + 0.015f
                    scope.launch { tx.snapTo(targetTx) }
                    scope.launch { ty.snapTo(targetTy) }
                    scope.launch { sx.snapTo(targetSx) }
                    scope.launch { sy.snapTo(targetSy) }
                }

                stretchToward(down.position)

                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val active = event.changes.firstOrNull { it.pressed }
                    if (active != null) stretchToward(active.position)
                } while (event.changes.any { it.pressed })

                // Release: settle back smoothly with interruptible jelly spring
                val settle = spring<Float>(dampingRatio = 0.48f, stiffness = 300f)
                scope.launch { tx.animateTo(0f, settle) }
                scope.launch { ty.animateTo(0f, settle) }
                scope.launch { sx.animateTo(1f, settle) }
                scope.launch { sy.animateTo(1f, settle) }
            }
        }
}

/**
 * Breathing colourful gradient glow (pink, violet, warm coral-orange) flowing inside a liquid-glass
 * capsule — faithful to the Liquid Glass reference ("Glows with your voice").
 */
fun Modifier.liquidGlassGlow(
    shape: Shape,
    active: Boolean,
    intensity: Float = 0.85f,
): Modifier = composed {
    if (!active) return@composed this
    val reduceMotion = rememberReduceMotion()
    val phase = if (reduceMotion) {
        0.5f
    } else {
        val transition = rememberInfiniteTransition(label = "liquidGlow")
        val p by transition.animateFloat(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 2800, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "glowPhase",
        )
        p
    }

    this.drawBehind {
        val outline = shape.createOutline(size, layoutDirection, this)
        val angle = phase * (2f * PI.toFloat())
        val breathe = if (reduceMotion) 0.78f else (0.72f + 0.28f * sin(angle * 2f))
        val a = (intensity * breathe).coerceIn(0f, 1f)

        val orangeCenter = Offset(size.width * (0.24f + 0.14f * cos(angle)), size.height * 0.92f)
        val pinkCenter = Offset(size.width * (0.52f + 0.16f * sin(angle)), size.height * 0.88f)
        val violetCenter = Offset(size.width * (0.78f - 0.14f * cos(angle * 0.8f)), size.height * 0.78f)
        val radius = maxOf(size.width, size.height) * 0.72f

        drawOutline(
            outline,
            Brush.radialGradient(
                colors = listOf(Color(0xFFFF7A3D).copy(alpha = 0.62f * a), Color.Transparent),
                center = orangeCenter,
                radius = radius,
            ),
        )
        drawOutline(
            outline,
            Brush.radialGradient(
                colors = listOf(Color(0xFFFF46C8).copy(alpha = 0.68f * a), Color.Transparent),
                center = pinkCenter,
                radius = radius * 0.92f,
            ),
        )
        drawOutline(
            outline,
            Brush.radialGradient(
                colors = listOf(Color(0xFF8B5CF6).copy(alpha = 0.56f * a), Color.Transparent),
                center = violetCenter,
                radius = radius * 0.95f,
            ),
        )
    }
}

/**
 * Crystal Liquid Glass surface for Compose (matching the thick refractive glass reference):
 *
 * - Over the camera (`overGpuGlass = true`): `composite.frag` renders real-time thick-edge
 *   Snell refraction, chromatic dispersion, and TIR dark band underneath; Compose adds the
 *   razor-bright double specular rim and crisp diagonal clearcoat reflection.
 * - Elsewhere (`overGpuGlass = false`, Settings / Gallery / Editor / Dialogs):
 *   - API 33+: AGSL RuntimeShader computes thick curved bevel normals, TIR dark inner shadow ring,
 *     razor-bright opposing diagonal white specular rims, and subtle prismatic dispersion.
 *   - API < 33: crisp multi-stop specular rim + clearcoat sheen fallback.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    overGpuGlass: Boolean = false,
    rimWidth: Dp = 1.15.dp,
): Modifier = composed {
    val style = LocalGlassStyle.current
    val sheen = rememberSheenShader(style)
    val rimBrush = remember(style) {
        if (style.isDark) {
            // Razor-bright opposing diagonal specular arcs (top-left & bottom-right)
            Brush.linearGradient(
                0.00f to Color(0xEBFFFFFF),
                0.24f to Color(0x66BFE9FF),
                0.50f to Color(0x1EFFFFFF),
                0.76f to Color(0x52F5C8FF),
                1.00f to Color(0xD6FFFFFF),
            )
        } else {
            Brush.linearGradient(
                0.00f to Color(0xFAFFFFFF),
                0.30f to Color(0x99BCE6FF),
                0.55f to Color(0x55F8D8F2),
                1.00f to Color(0xCCFFFFFF),
            )
        }
    }
    this
        .clip(shape)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            if (!overGpuGlass) drawOutline(outline, style.fill)
            if (sheen != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sheen.update(size.width, size.height, if (overGpuGlass) 0.48f else 1f)
                drawOutline(outline, sheen.brush)
            } else {
                drawOutline(
                    outline,
                    Brush.verticalGradient(
                        0.0f to Color.White.copy(alpha = if (style.isDark) 0.24f else 0.55f),
                        0.28f to Color.White.copy(alpha = if (style.isDark) 0.04f else 0.14f),
                        0.72f to Color.Transparent,
                        1.0f to Color(0xFFA8E6FF).copy(alpha = if (style.isDark) 0.14f else 0.20f),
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
 * AGSL Crystal Liquid Glass surface shader:
 *  - Thick curved pillow bevel with TIR dark inner shadow ring
 *  - Bright top-left & bottom-right specular clearcoat arcs
 *  - Subtle prismatic thin-film iridescence on grazing rim + anti-banding dither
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
    float bevel = clamp(1.0 - edgeDist / 28.0, 0.0, 1.0);
    float bevelCurve = bevel * bevel;
    float cosTheta = sqrt(max(1.0 - bevelCurve * 0.86, 0.06));

    // Schlick Fresnel + subtle prismatic rim iridescence
    float fresnel = 0.085 + (1.0 - 0.085) * pow(1.0 - cosTheta, 3.1);
    float filmNm = mix(175.0, 350.0, clamp(uv.x * 0.65 + uv.y * 0.35, 0.0, 1.0));
    float3 irid = evalIridescence(cosTheta, filmNm);

    // Dual crisp specular arcs (top-left key + bottom-right counter-rim)
    float topArc = smoothstep(0.42, 0.0, uv.y) * smoothstep(0.95, 0.05, uv.x);
    float botArc = smoothstep(0.62, 1.0, uv.y) * smoothstep(0.05, 0.95, uv.x);
    float rimGlow = smoothstep(5.5, 0.0, edgeDist) * (0.45 + 0.55 * max(topArc, botArc));

    // Signature dark TIR inner refraction band just inside the specular lip
    float tirDark = smoothstep(4.0, 0.0, abs(edgeDist - 6.5)) * 0.16 * strength;

    float grain = fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    float dark = tint.a;

    float whiteSpec = (topArc * mix(0.30, 0.16, dark) + botArc * mix(0.18, 0.10, dark) + rimGlow * 0.36 + fresnel * 0.16) * strength;
    float iridAmt = fresnel * bevelCurve * mix(0.26, 0.18, dark) * strength;

    float3 col = float3(1.0) * whiteSpec + irid * iridAmt - float3(tirDark) + grain * 0.008;
    float a = clamp(whiteSpec + iridAmt + tirDark, 0.0, 0.72);
    return half4(half3(clamp(col, 0.0, 1.0)), half(a));
}
"""
