package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Metaball segmented picker (the camera mode switcher).
 *
 * The selection indicator is a liquid capsule driven by **spring physics**: the leading
 * edge follows the target with a stiff spring while the trailing edge uses a soft one, so
 * the capsule stretches like a drop of liquid and snaps back. A lagging "droplet" is
 * merged with the capsule using an SDF smooth-minimum (AGSL on API 33+), producing the
 * metaball tail; older devices draw the capsule only.
 */
@Composable
fun LiquidPicker(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    indicatorColor: Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f),
    selectedTextColor: Color = Color.Black,
    textColor: Color = Color.White.copy(alpha = 0.86f),
    contentDescriptionPrefix: String = "Mode",
) {
    val density = LocalDensity.current
    val reduceMotion = rememberReduceMotion()
    val positions = remember { mutableStateMapOf<Int, Pair<Float, Float>>() } // left, width (px)
    val left = remember { Animatable(0f) }
    val right = remember { Animatable(0f) }
    val lag = remember { Animatable(0f) }
    val scroll = rememberScrollState()
    val initialised = remember { booleanArrayOf(false) }

    val target = positions[selectedIndex]
    LaunchedEffect(target, selectedIndex, reduceMotion) {
        val t = target ?: return@LaunchedEffect
        val tl = t.first
        val tr = t.first + t.second
        if (!initialised[0] || reduceMotion) {
            left.snapTo(tl); right.snapTo(tr); lag.snapTo((tl + tr) / 2f)
            initialised[0] = true
            val viewport = scroll.viewportSize
            if (viewport > 0) scroll.scrollTo((((tl + tr) / 2f) - viewport / 2f).toInt().coerceIn(0, scroll.maxValue))
            return@LaunchedEffect
        }
        val movingRight = tr > right.value
        // Calibrated jelly-spring physics matching the Liquid Glass reference (response 0.45, damping 0.55)
        val stiff = spring<Float>(dampingRatio = 0.55f, stiffness = 310f)
        val soft = spring<Float>(dampingRatio = 0.48f, stiffness = 210f)
        val lagSpec = spring<Float>(dampingRatio = 0.46f, stiffness = 155f)
        coroutineScope {
            launch { left.animateTo(tl, if (movingRight) soft else stiff) }
            launch { right.animateTo(tr, if (movingRight) stiff else soft) }
            launch { lag.animateTo((tl + tr) / 2f, lagSpec) }
            // Keep the selected item centred like a wheel.
            launch {
                val viewport = scroll.viewportSize
                if (viewport > 0) scroll.animateScrollTo((((tl + tr) / 2f) - viewport / 2f).toInt().coerceIn(0, scroll.maxValue))
            }
        }
    }

    Box(
        modifier = modifier
            .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.035f)
            .horizontalScroll(scroll)
            .selectableGroup(),
    ) {
        val brush = rememberMetaballBrush()
        Canvas(Modifier.matchParentSize()) {
            if (positions.isEmpty()) return@Canvas
            val pad = with(density) { 4.dp.toPx() }
            val top = pad
            val bottom = size.height - pad
            val h = bottom - top
            val l = left.value
            val r = right.value
            val center = (l + r) / 2f
            val stretch = abs(lag.value - center)
            val dropR = (h * 0.42f * (stretch / (h * 1.2f)).coerceIn(0f, 1f))
            if (brush != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                brush.update(size.width, size.height, l, top, r, bottom, lag.value, size.height / 2f, dropR, indicatorColor)
                drawRect(brush.brush)
            } else {
                drawRoundRect(indicatorColor, topLeft = Offset(l, top), size = Size(r - l, h), cornerRadius = CornerRadius(h / 2f))
                if (dropR > 1f) drawCircle(indicatorColor, dropR, Offset(lag.value, size.height / 2f))
            }
        }
        Row(Modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
            items.forEachIndexed { index, label ->
                val selected = index == selectedIndex
                Box(
                    modifier = Modifier
                        .onGloballyPositioned { c ->
                            val p = c.positionInParent().x
                            val w = c.size.width.toFloat()
                            if (positions[index] != p to w) positions[index] = p to w
                        }
                        .selectable(selected = selected, role = Role.Tab, onClick = { onSelect(index) })
                        .semantics { contentDescription = "$contentDescriptionPrefix $label" }
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label.uppercase(),
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
                        color = if (selected) selectedTextColor else textColor,
                    )
                }
            }
        }
    }
}

private class MetaballBrush(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(w: Float, h: Float, l: Float, t: Float, r: Float, b: Float, dx: Float, dy: Float, dr: Float, color: Color) {
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("capsule", l, t, r, b)
        s.setFloatUniform("drop", dx, dy, dr)
        s.setFloatUniform("color", color.red, color.green, color.blue, color.alpha)
    }
}

@Composable
private fun rememberMetaballBrush(): MetaballBrush? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember { createMetaball() }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createMetaball(): MetaballBrush {
    val s = RuntimeShader(METABALL_AGSL)
    return MetaballBrush(s, ShaderBrush(s))
}

/**
 * Capsule SDF ∪ droplet SDF via polynomial smooth-min (k = 16 px) → liquid crystal bead.
 * Adds 3D dome clearcoat specular + subtle thin-film iridescent Fresnel rim matching
 * `ektogamat/apple-liquid-glass` (`CustomCursor.jsx` capsule). Premultiplied output.
 */
private const val METABALL_AGSL = """
uniform float2 size;
uniform float4 capsule;
uniform float3 drop;
uniform float4 color;

float sdCapsule(float2 p, float4 b) {
    float2 c = (b.xy + b.zw) * 0.5;
    float2 h = max((b.zw - b.xy) * 0.5, float2(0.5));
    float r = h.y;
    float2 q = abs(p - c) - h + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float smin(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
    return mix(b, a, h) - k * h * (1.0 - h);
}

half4 main(float2 p) {
    float d = sdCapsule(p, capsule);
    if (drop.z > 0.5) {
        d = smin(d, length(p - drop.xy) - drop.z, 16.0);
    }
    float a = clamp(0.5 - d, 0.0, 1.0);
    float h = max(capsule.w - capsule.y, 1.0);
    float edgeT = clamp(1.0 + d / max(h * 0.42, 4.0), 0.0, 1.0);
    float fresnel = pow(edgeT, 2.8);
    float hy = clamp((p.y - capsule.y) / h, 0.0, 1.0);
    float clearcoatTop = smoothstep(0.46, 0.0, hy) * 0.36;
    float clearcoatBot = smoothstep(0.62, 1.0, hy) * 0.18;
    // Crisp specular outer lip + subtle TIR dark accent just inside the rim
    float specRim = smoothstep(-2.4, -0.3, d) * 0.48;
    float tirDark = smoothstep(2.2, 0.0, abs(d + 3.2)) * 0.14;
    // Subtle prismatic iridescence along grazing bevel
    float3 irid = 0.5 + 0.5 * cos(float3(0.0, 2.0, 4.0) + (p.x * 0.035 + edgeT * 3.2));
    float3 c = color.rgb + float3(clearcoatTop + clearcoatBot + specRim)
             + mix(float3(1.0), irid, 0.42) * fresnel * 0.28 - float3(tirDark);
    half alpha = half(a * color.a);
    return half4(half3(clamp(c, 0.0, 1.0)) * alpha, alpha);
}
"""
