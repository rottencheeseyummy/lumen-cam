package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.channels.Channel
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.Shape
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Calibrated press/morph spring matching `bilalgursen/liquid-glass` v3.2 (`SPRINGS.press`:
 * `omega = 16 rad/s`, `zeta = 0.60` -> Compose `stiffness = omega^2 = 256f`, `dampingRatio = 0.60f`).
 */
fun <T> liquidJellySpring() = spring<T>(dampingRatio = 0.60f, stiffness = 256f)

/**
 * Smooth glide spring matching `bilalgursen/liquid-glass` v3.2 (`SPRINGS.slide`:
 * `omega = 14 rad/s`, `zeta = 0.75` -> Compose `stiffness = 196f`, `dampingRatio = 0.75f`).
 */
fun <T> liquidSlideSpring() = spring<T>(dampingRatio = 0.75f, stiffness = 196f)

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
 * rectangle here and the GL composite (`composite.frag`) renders real-time Liquid Glass v3.2
 * refraction, chromatic dispersion, and live-scene mirror rim bounce underneath.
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

private class PullState {
    val sx = GlassSpring()
    val sy = GlassSpring()
    @Volatile var held = false
    @Volatile var targetX = 0f
    @Volatile var targetY = 0f
    @Volatile var widthPx = 1f
    @Volatile var heightPx = 1f
}

/**
 * Interactive gel-pull physics ported from `PULL` in `bilalgursen/liquid-glass` v3.2 (`engine.ts`):
 * - Uses Apple's scroll-view `rubberBand` (`resistance = 0.55`) with a critically damped follow
 *   spring while held (`0.18s + 0.0005*size`) so dragging tracks smoothly without jitter.
 * - Stretches with volume-preserving anisotropy (`sx = (1+kx)/sqrt(1+ky)`, `sy = (1+ky)/sqrt(1+kx)`).
 * - Swings back like gel on release (`release = 0.5s`, `releaseBounce = 0.42`).
 * - Single `withFrameNanos` loop that sleeps at 0% CPU when idle; never consumes pointer clicks.
 */
fun Modifier.liquidTouchStretch(
    enabled: Boolean = true,
    maxTranslateDp: Dp = 5.dp,
    maxScaleDelta: Float = 0.055f,
): Modifier = composed {
    val reduceMotion = rememberReduceMotion()
    if (!enabled || reduceMotion) return@composed this

    val density = LocalDensity.current
    val densityVal = density.density.coerceAtLeast(1f)
    val maxPx = with(density) { maxTranslateDp.toPx() }

    val sim = remember { PullState() }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    val tx = remember { mutableFloatStateOf(0f) }
    val ty = remember { mutableFloatStateOf(0f) }
    val scaleXState = remember { mutableFloatStateOf(1f) }
    val scaleYState = remember { mutableFloatStateOf(1f) }

    LaunchedEffect(maxScaleDelta) {
        while (true) {
            wakeChannel.receive()
            var lastNs = 0L
            while (true) {
                val stillMoving = withFrameNanos { now ->
                    val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) * 1e-9f).coerceIn(1e-4f, 0.05f)
                    lastNs = now
                    val held = sim.held
                    val sizeDp = max(sim.widthPx, sim.heightPx) / densityVal
                    val spec = if (held) GlassSprings.pullFollow(sizeDp) else GlassSprings.PULL_RELEASE
                    val mx = stepSpring(sim.sx, if (held) sim.targetX else 0f, spec, dt)
                    val my = stepSpring(sim.sy, if (held) sim.targetY else 0f, spec, dt)

                    tx.floatValue = sim.sx.x
                    ty.floatValue = sim.sy.x
                    val (csx, csy) = computePullScale(
                        pullX = sim.sx.x,
                        velX = sim.sx.v,
                        pullY = sim.sy.x,
                        velY = sim.sy.v,
                        widthPx = sim.widthPx,
                        heightPx = sim.heightPx,
                        density = densityVal,
                        maxScaleDeltaCap = maxScaleDelta.coerceAtLeast(0.01f),
                    )
                    scaleXState.floatValue = csx
                    scaleYState.floatValue = csy
                    held || mx || my
                }
                if (!stillMoving) break
            }
        }
    }

    this
        .graphicsLayer {
            translationX = tx.floatValue
            translationY = ty.floatValue
            scaleX = scaleXState.floatValue
            scaleY = scaleYState.floatValue
        }
        .pointerInput(enabled, maxPx, densityVal) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                val w = size.width.coerceAtLeast(1).toFloat()
                val h = size.height.coerceAtLeast(1).toFloat()
                sim.widthPx = w
                sim.heightPx = h

                val sizeDp = max(w, h) / densityVal
                val isSmall = sizeDp <= GlassPullConstants.SMALL_UNTIL_DP
                val specLimitPx = if (isSmall) {
                    (GlassPullConstants.SMALL_REACH_DP + GlassPullConstants.SMALL_REACH_PER_DP * sizeDp) * densityVal
                } else {
                    min(
                        GlassPullConstants.REACH_MAX_DP,
                        GlassPullConstants.REACH_DP + GlassPullConstants.REACH_PER_DP * sizeDp,
                    ) * densityVal
                }
                val limitPx = min(maxPx, specLimitPx).coerceAtLeast(1f)

                fun updateTarget(pos: Offset) {
                    val dx = if (isSmall) {
                        pos.x - down.position.x
                    } else {
                        pos.x - pos.x.coerceIn(0f, w)
                    }
                    val dy = if (isSmall) {
                        pos.y - down.position.y
                    } else {
                        pos.y - pos.y.coerceIn(0f, h)
                    }
                    sim.targetX = rubberBand(dx, limitPx, GlassPullConstants.RESISTANCE)
                    sim.targetY = rubberBand(dy, limitPx, GlassPullConstants.RESISTANCE)
                }

                sim.held = true
                updateTarget(down.position)
                wakeChannel.trySend(Unit)

                do {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val active = event.changes.firstOrNull { it.pressed }
                    if (active != null) updateTarget(active.position)
                } while (event.changes.any { it.pressed })

                sim.held = false
                sim.targetX = 0f
                sim.targetY = 0f
                wakeChannel.trySend(Unit)
            }
        }
}

/**
 * Breathing colourful gradient glow (pink, violet, warm coral-orange) flowing inside a liquid-glass
 * capsule (recording shutter / active download indicator).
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

private class PressLightState {
    val glow = GlassSpring()
    @Volatile var held = false
    @Volatile var x = 0f
    @Volatile var y = 0f
}

/**
 * Liquid Glass v3.2 surface for Compose, ported from `bilalgursen/liquid-glass` (`GlassCard` /
 * `GlassLayer` / `LIGHT`, MIT):
 *
 * - Over the camera (`overGpuGlass = true`): `composite.frag` renders real-time refraction,
 *   chromatic dispersion, live-scene `MIRROR` bounce, and soft shadow underneath; Compose adds
 *   the razor-clean Glisse diagonal bezel shine, hairline rim, and `LIGHT` internal press glow
 *   where the finger lands.
 * - Elsewhere (`overGpuGlass = false`, Settings / Gallery / Editor / Dialogs):
 *   - API 33+: AGSL RuntimeShader renders the quarter-circle optical bevel, gamma-aware `dim()`
 *     top reflection & multi-band inner shading, crisp diagonal 1.22dp rim shine, and warm bottom
 *     caustic without artificial rainbow noise.
 *   - API < 33: clean multi-stop frosted specular gradient + crisp inner hairline rim.
 */
fun Modifier.liquidGlass(
    shape: Shape,
    overGpuGlass: Boolean = false,
    rimWidth: Dp = 1.dp,
    pressLight: Boolean = overGpuGlass,
): Modifier = composed {
    val style = LocalGlassStyle.current
    val density = LocalDensity.current
    val densityVal = density.density.coerceAtLeast(1f)
    val reduceMotion = rememberReduceMotion()
    val sheen = rememberSheenShader(style)

    // Clean GlassCard / Glisse diagonal white specular rim (no gaudy neon tint).
    val rimBrush = remember(style, overGpuGlass) {
        if (style.isDark) {
            Brush.linearGradient(
                0.00f to Color.White.copy(alpha = if (overGpuGlass) 0.56f else 0.45f),
                0.28f to Color.White.copy(alpha = if (overGpuGlass) 0.16f else 0.14f),
                0.52f to Color.White.copy(alpha = 0.05f),
                0.78f to Color.White.copy(alpha = if (overGpuGlass) 0.18f else 0.14f),
                1.00f to Color.White.copy(alpha = if (overGpuGlass) 0.46f else 0.34f),
            )
        } else {
            Brush.linearGradient(
                0.00f to Color.White.copy(alpha = 0.94f),
                0.45f to Color.White.copy(alpha = 0.42f),
                1.00f to Color.Black.copy(alpha = 0.08f),
            )
        }
    }

    // Fallback sheen brush for API < 33 (remembered once per style instead of allocating per draw).
    val fallbackSheenBrush = remember(style) {
        Brush.verticalGradient(
            0.00f to Color.White.copy(alpha = if (style.isDark) 0.14f else 0.48f),
            0.30f to Color.White.copy(alpha = if (style.isDark) 0.02f else 0.10f),
            0.78f to Color.Transparent,
            1.00f to Color(0xFFFFEBD9).copy(alpha = if (style.isDark) 0.06f else 0.10f),
        )
    }

    // Internal press light (LIGHT from bilalgursen/liquid-glass engine.ts).
    val lightSim = if (pressLight && !reduceMotion) remember { PressLightState() } else null
    val lightWake = if (pressLight && !reduceMotion) remember { Channel<Unit>(Channel.CONFLATED) } else null
    val lightLevel = if (pressLight && !reduceMotion) remember { mutableFloatStateOf(0f) } else null

    if (lightSim != null && lightWake != null && lightLevel != null) {
        LaunchedEffect(lightSim) {
            while (true) {
                lightWake.receive()
                var lastNs = 0L
                while (true) {
                    val moving = withFrameNanos { now ->
                        val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) * 1e-9f).coerceIn(1e-4f, 0.05f)
                        lastNs = now
                        val held = lightSim.held
                        val spec = if (held) GlassSprings.LIGHT_RISE else GlassSprings.LIGHT_FADE
                        val m = stepSpring(lightSim.glow, if (held) 1f else 0f, spec, dt)
                        lightLevel.floatValue = lightSim.glow.x.coerceIn(0f, 1.15f)
                        held || m
                    }
                    if (!moving) break
                }
            }
        }
    }

    val base = this
        .clip(shape)
        .drawBehind {
            val outline = shape.createOutline(size, layoutDirection, this)
            if (!overGpuGlass) drawOutline(outline, style.fill)
            if (sheen != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sheen.update(size.width, size.height, densityVal, if (overGpuGlass) 0.38f else 1f)
                drawOutline(outline, sheen.brush)
            } else {
                drawOutline(outline, fallbackSheenBrush)
            }
        }
        .border(rimWidth, rimBrush, shape)

    if (lightSim != null && lightWake != null && lightLevel != null) {
        base
            .drawWithContent {
                drawContent()
                val lvl = lightLevel.floatValue.coerceIn(0f, 1f)
                if (lvl > 0.003f) {
                    val peak = if (style.isDark) GlassLightConstants.STRENGTH_DARK else GlassLightConstants.STRENGTH_LIGHT
                    val span = (GlassLightConstants.SIZE_RATIO * max(size.width, size.height))
                        .coerceIn(GlassLightConstants.SIZE_MIN_DP * densityVal, GlassLightConstants.SIZE_MAX_DP * densityVal)
                    drawRect(
                        brush = Brush.radialGradient(
                            0.0f to Color.White.copy(alpha = peak * lvl),
                            0.65f to Color.White.copy(alpha = peak * 0.35f * lvl),
                            1.0f to Color.Transparent,
                            center = Offset(lightSim.x, lightSim.y),
                            radius = span,
                        ),
                    )
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    // LIGHT stays anchored where the press landed (exact engine.ts rule).
                    lightSim.x = down.position.x
                    lightSim.y = down.position.y
                    lightSim.held = true
                    lightWake.trySend(Unit)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                    } while (event.changes.any { it.pressed })
                    lightSim.held = false
                    lightWake.trySend(Unit)
                }
            }
    } else {
        base
    }
}

private class SheenShader(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(w: Float, h: Float, density: Float, strength: Float) {
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("density", density)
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
 * AGSL Liquid Glass v3.2 surface shader ported from `bilalgursen/liquid-glass` (`engine.ts`, MIT):
 *  - Quarter-circle optical bevel height profile
 *  - Soft top clearcoat reflection + multi-band subtle inner depth
 *  - Glisse / iOS 1.22dp diagonal bezel rim shine (top-left key + bottom-right echo)
 *  - Warm bottom caustic (`#ffeadb`) + subtle anti-banding dither
 */
private const val SHEEN_AGSL = """
uniform float2 size;
uniform float density;
uniform float strength;
uniform float4 tint;

half4 main(float2 p) {
    float2 sz = max(size, float2(1.0));
    float2 uv = p / sz;
    float dens = max(density, 1.0);
    float dark = tint.a;

    float2 c = sz * 0.5;
    float2 q = p - c;
    float edgeDist = min(min(p.x, sz.x - p.x), min(p.y, sz.y - p.y));

    // Quarter-circle bevel height matching bilalgursen/liquid-glass height()
    float bevelPx = clamp(min(sz.x, sz.y) * 0.36, 12.0 * dens, 34.0 * dens);
    float u = clamp(edgeDist / max(bevelPx, 1.0), 0.0, 1.0);
    float t = pow(max(u, 1e-4), 1.0 / 1.4);
    float h = sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
    float depth = clamp(1.0 - h, 0.0, 1.0);

    // Approximate outward edge normal for Glisse diagonal shine + warm bottom caustic
    float2 dir = normalize(q / max(c, float2(1.0)) + float2(1e-5));
    float toLight = abs(dir.x + dir.y);
    float along = edgeDist / (1.22 * dens * sqrt(max(1.0, toLight)));
    float bezelShine = along < 1.0
        ? (0.34 * pow(min(1.0, toLight), 1.5) * (1.0 - pow(max(along, 1e-4), 1.5)))
        : 0.0;

    // Subtle upper clearcoat sheen + studio rim glow
    float topSheen = smoothstep(0.55, 0.0, uv.y) * (1.0 - uv.x * 0.14) * mix(0.24, 0.11, dark);
    float rimGlow = smoothstep(3.2 * dens, 0.0, edgeDist) * (0.25 + 0.75 * clamp(toLight * 0.7, 0.0, 1.0)) * mix(0.22, 0.15, dark);

    // Subtle warm bottom caustic (engine.ts line 1580: vec3(1.0, 0.92, 0.86))
    float down = clamp(dir.y, 0.0, 1.0);
    float caustic = smoothstep(0.68, 0.98, depth) * down * mix(0.10, 0.08, dark);

    // Subtle inner depth ring (no harsh black TIR band)
    float innerShade = smoothstep(bevelPx * 0.24, 0.0, abs(edgeDist - bevelPx * 0.22)) * mix(0.05, 0.09, dark) * strength;

    float grain = (fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453) - 0.5) * 0.006;

    float whiteAmt = (topSheen + rimGlow + bezelShine) * strength;
    float causticAmt = caustic * strength;
    float alpha = clamp(whiteAmt + causticAmt + innerShade, 0.0, 0.62);
    float3 premul = float3(1.0) * whiteAmt + float3(1.0, 0.92, 0.86) * causticAmt + grain * alpha;
    return half4(half3(clamp(premul, 0.0, alpha)), half(alpha));
}
"""
