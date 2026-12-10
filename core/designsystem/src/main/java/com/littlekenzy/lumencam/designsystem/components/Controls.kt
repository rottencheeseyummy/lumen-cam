package com.littlekenzy.lumencam.designsystem.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.glass.GlassSlider
import com.littlekenzy.lumencam.designsystem.glass.glassRegion
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidGlassGlow
import com.littlekenzy.lumencam.designsystem.glass.liquidJellySpring
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.designsystem.glass.rememberReduceMotion
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import com.littlekenzy.lumencam.designsystem.theme.LumenColors

enum class ShutterVisual { PHOTO, VIDEO, RECORDING, BUSY }

/**
 * Crystal Liquid-Glass shutter button.
 * Thick refractive glass dome with opposing diagonal specular rims, breathing pink/violet/orange
 * glow while recording, organic touch-stretch toward the finger, and jelly-spring morphing
 * between white photo disc, coral-red video disc, and crisp white rounded-square stop glyph.
 * Tap = [onClick]; press-and-hold (≥ 380 ms) = [onLongPressStart]/[onLongPressEnd] (burst).
 */
@Composable
fun ShutterButton(
    visual: ShutterVisual,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onLongPressStart: (() -> Unit)? = null,
    onLongPressEnd: (() -> Unit)? = null,
    contentDescription: String,
) {
    val click by rememberUpdatedState(onClick)
    val lpStart by rememberUpdatedState(onLongPressStart)
    val lpEnd by rememberUpdatedState(onLongPressEnd)
    val reduceMotion = rememberReduceMotion()
    val pressed = remember { androidx.compose.runtime.mutableStateOf(false) }

    val scaleState = animateFloatAsState(
        targetValue = if (pressed.value) 0.93f else 1f,
        animationSpec = if (reduceMotion) snap() else liquidJellySpring(),
        label = "shutterScale",
    )
    val ringBrush = remember {
        Brush.linearGradient(
            0f to Color.White.copy(alpha = 0.90f),
            0.50f to Color.White.copy(alpha = 0.42f),
            1f to Color.White.copy(alpha = 0.80f),
        )
    }
    val innerSize by animateDpAsState(
        targetValue = when (visual) {
            ShutterVisual.RECORDING -> 28.dp
            ShutterVisual.BUSY -> 48.dp
            else -> 58.dp
        },
        animationSpec = if (reduceMotion) snap() else liquidJellySpring(),
        label = "inner",
    )
    val corner by animateDpAsState(
        targetValue = if (visual == ShutterVisual.RECORDING) 8.dp else 29.dp,
        animationSpec = if (reduceMotion) snap() else liquidJellySpring(),
        label = "corner",
    )
    val color by animateColorAsState(
        targetValue = when (visual) {
            ShutterVisual.PHOTO -> Color.White
            ShutterVisual.BUSY -> Color.White.copy(alpha = 0.55f)
            ShutterVisual.VIDEO -> LumenColors.Record
            ShutterVisual.RECORDING -> Color.White
        },
        label = "color",
    )

    Box(
        modifier = modifier
            .size(82.dp)
            .glassRegion("shutter", 41.dp, order = 10)
            .liquidTouchStretch(enabled = enabled, maxTranslateDp = 6.dp, maxScaleDelta = 0.06f)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.4.dp)
            .liquidGlassGlow(CircleShape, active = visual == ShutterVisual.RECORDING, intensity = 0.85f)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    awaitFirstDown()
                    pressed.value = true
                    // Box the result so "timed out" (null) differs from "cancelled" (Box(null)).
                    val early = withTimeoutOrNull(380) { arrayOf(waitForUpOrCancellation()) }
                    if (early != null) {
                        pressed.value = false
                        if (early[0] != null) click()
                    } else if (lpStart != null) {
                        lpStart?.invoke()
                        waitForUpOrCancellation()
                        pressed.value = false
                        lpEnd?.invoke()
                    } else {
                        val up = waitForUpOrCancellation()
                        pressed.value = false
                        if (up != null) click()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(82.dp)) {
            drawCircle(
                brush = ringBrush,
                radius = size.minDimension / 2f - 5.dp.toPx(),
                style = Stroke(width = 2.2.dp.toPx()),
            )
        }
        Box(
            Modifier
                .size(innerSize)
                .clip(RoundedCornerShape(corner))
                .background(color),
        )
    }
}

/** Circular liquid-glass icon button, 44 dp touch target, with liquid touch-stretch and jelly spring. */
@Composable
fun GlassIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    tint: Color = LocalGlassStyle.current.content,
    iconRotation: Float = 0f,
    active: Boolean = false,
    glassKey: Any? = null,
    overGpuGlass: Boolean = true,
    enabled: Boolean = true,
) {
    val reduceMotion = rememberReduceMotion()
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scaleState = animateFloatAsState(
        targetValue = if (pressed) 1.06f else 1f,
        animationSpec = if (reduceMotion) snap() else liquidJellySpring(),
        label = "btn",
    )
    Box(
        modifier = modifier
            .size(size)
            .then(if (glassKey != null) Modifier.glassRegion(glassKey, size / 2) else Modifier)
            .liquidTouchStretch(enabled = enabled, maxTranslateDp = 4.dp, maxScaleDelta = 0.055f)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .liquidGlass(CircleShape, overGpuGlass = overGpuGlass, rimWidth = 1.dp, pressLight = enabled)
            .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.86f) else Color.Transparent, CircleShape)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = if (active) Color.Black else tint.copy(alpha = if (enabled) 1f else 0.35f),
            modifier = Modifier.size(size * 0.5f).graphicsLayer { rotationZ = iconRotation },
        )
    }
}

/** Text pill (zoom levels, chips) with crystal double-rim glass and jelly stretch. */
@Composable
fun GlassChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    contentDescription: String = text,
    glassKey: Any? = null,
    overGpuGlass: Boolean = true,
    minWidth: Dp = 40.dp,
    textRotation: Float = 0f,
) {
    val style = LocalGlassStyle.current
    val reduceMotion = rememberReduceMotion()
    val scaleState = animateFloatAsState(
        targetValue = if (selected) 1.05f else 1f,
        animationSpec = if (reduceMotion) snap() else liquidJellySpring(),
        label = "chip",
    )
    Box(
        modifier = modifier
            .then(if (glassKey != null) Modifier.glassRegion(glassKey, 18.dp) else Modifier)
            .liquidTouchStretch(maxTranslateDp = 3.5.dp, maxScaleDelta = 0.045f)
            .graphicsLayer {
                val s = scaleState.value
                scaleX = s
                scaleY = s
            }
            .liquidGlass(RoundedCornerShape(18.dp), overGpuGlass = overGpuGlass, rimWidth = 1.dp, pressLight = true)
            .background(if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.22f) else Color.Transparent, RoundedCornerShape(18.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                this.contentDescription = contentDescription
                stateDescription = if (selected) "Selected" else "Not selected"
            }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) MaterialTheme.colorScheme.primary else style.content,
            modifier = Modifier.widthIn(min = minWidth).graphicsLayer { rotationZ = textRotation },
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            maxLines = 1,
        )
    }
}

/** Large crystal liquid-glass panel container (sheets, pro controls). */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    glassKey: Any? = null,
    cornerRadius: Dp = 26.dp,
    overGpuGlass: Boolean = true,
    glowActive: Boolean = false,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .then(if (glassKey != null) Modifier.glassRegion(glassKey, cornerRadius) else Modifier)
            .liquidGlass(shape, overGpuGlass = overGpuGlass, rimWidth = 1.dp, pressLight = false)
            .liquidGlassGlow(shape, active = glowActive, intensity = 0.45f)
            .padding(contentPadding),
    ) { content() }
}

/** Labelled Liquid Glass v3.2 slider with live value text and clear-lens thumb morph. */
@Composable
fun LabeledSlider(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
    valueText: String,
    modifier: Modifier = Modifier,
    range: ClosedFloatingPointRange<Float> = -1f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    onReset: (() -> Unit)? = null,
) {
    val style = LocalGlassStyle.current
    Column(modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = style.contentMuted)
            Spacer(Modifier.weight(1f))
            Text(
                valueText,
                style = MaterialTheme.typography.labelMedium,
                color = style.content,
                modifier = if (onReset != null) Modifier.clickable(onClickLabel = "Reset $label") { onReset() } else Modifier,
            )
        }
        GlassSlider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            steps = steps,
            enabled = enabled,
            activeTrackColor = MaterialTheme.colorScheme.primary,
            inactiveTrackColor = style.content.copy(alpha = 0.22f),
            modifier = Modifier.semantics { contentDescription = label },
        )
    }
}

/** Small capsule badge (LIVE, RAW, HDR …). */
@Composable
fun Badge(text: String, modifier: Modifier = Modifier, color: Color = Color.Black.copy(alpha = 0.55f), textColor: Color = Color.White) {
    Box(
        modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color)
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, color = textColor)
    }
}

/** Live luminance histogram (64 bins). */
@Composable
fun Histogram(bins: IntArray?, modifier: Modifier = Modifier, color: Color = Color.White) {
    Canvas(modifier) {
        val b = bins ?: return@Canvas
        val max = (b.maxOrNull() ?: 1).coerceAtLeast(1).toFloat()
        val w = size.width / b.size
        b.forEachIndexed { i, v ->
            val h = (v / max) * size.height
            drawRect(color.copy(alpha = 0.75f), topLeft = Offset(i * w, size.height - h), size = Size(w + 0.5f, h))
        }
    }
}
