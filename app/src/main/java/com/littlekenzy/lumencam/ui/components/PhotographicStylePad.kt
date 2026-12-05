package com.littlekenzy.lumencam.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * iPhone 16/17 Pro-style 2D Photographic Style Control Pad.
 *
 *  - Horizontal axis (X): **Color** (-1 muted .. +1 rich vibrant)
 *  - Vertical axis (Y): **Tone** (-1 deep sculptural mood .. +1 bright airy lift)
 *  - Drag anywhere or tap to position; double-tap to reset to neutral (0, 0).
 *  - Soft magnetic snap near 0 with a subtle haptic tick.
 */
@Composable
fun PhotographicStylePad(
    tone: Float,
    color: Float,
    accentColor: Color,
    onChange: (tone: Float, color: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = LocalGlassStyle.current
    val haptics = LocalHapticFeedback.current
    val curTone by rememberUpdatedState(tone)
    val curColor by rememberUpdatedState(color)
    val curChange by rememberUpdatedState(onChange)

    fun mapOffset(pos: Offset, width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        var c = ((pos.x / width) * 2f - 1f).coerceIn(-1f, 1f)
        var t = (1f - (pos.y / height) * 2f).coerceIn(-1f, 1f)
        // Subtle magnetic center snap like iPhone's Photographic Styles pad
        val snappedC = abs(c) < 0.05f
        val snappedT = abs(t) < 0.05f
        if (snappedC) c = 0f
        if (snappedT) t = 0f
        if ((snappedC && curColor != 0f) || (snappedT && curTone != 0f)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
        curChange(t, c)
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Tone ${signedPct(tone)} · Color ${signedPct(color)}",
                style = MaterialTheme.typography.labelMedium,
                color = style.content,
            )
            Spacer(Modifier.weight(1f))
            if (tone != 0f || color != 0f) {
                TextButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onChange(0f, 0f)
                    },
                ) {
                    Text("Reset", style = MaterialTheme.typography.labelMedium)
                }
            }
        }

        val shape = RoundedCornerShape(16.dp)
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(104.dp)
                .clip(shape)
                .background(
                    Brush.linearGradient(
                        listOf(
                            Color.Black.copy(alpha = 0.28f),
                            accentColor.copy(alpha = 0.14f),
                        ),
                    ),
                )
                .border(1.dp, Color.White.copy(alpha = 0.16f), shape)
                .semantics {
                    contentDescription = "Photographic Style pad. Tone ${(tone * 100).roundToInt()}, Color ${(color * 100).roundToInt()}"
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { mapOffset(it, size.width.toFloat(), size.height.toFloat()) },
                        onDoubleTap = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            curChange(0f, 0f)
                        },
                    )
                }
                .pointerInput(Unit) {
                    detectDragGestures(
                        onDragStart = { mapOffset(it, size.width.toFloat(), size.height.toFloat()) },
                        onDrag = { change, _ ->
                            change.consume()
                            mapOffset(change.position, size.width.toFloat(), size.height.toFloat())
                        },
                    )
                },
        ) {
            val cols = 9
            val rows = 5
            val padX = 18.dp.toPx()
            val padY = 14.dp.toPx()
            val usableW = (size.width - padX * 2).coerceAtLeast(1f)
            val usableH = (size.height - padY * 2).coerceAtLeast(1f)

            // Tactile dot-matrix grid (iPhone 16/17 Pro Photographic Style aesthetic)
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val x = padX + usableW * (c.toFloat() / (cols - 1))
                    val y = padY + usableH * (r.toFloat() / (rows - 1))
                    val isCenter = (c == cols / 2) && (r == rows / 2)
                    val onAxis = (c == cols / 2) || (r == rows / 2)
                    drawCircle(
                        color = when {
                            isCenter -> Color.White.copy(alpha = 0.65f)
                            onAxis -> Color.White.copy(alpha = 0.30f)
                            else -> Color.White.copy(alpha = 0.16f)
                        },
                        radius = if (isCenter) 3.dp.toPx() else 1.6.dp.toPx(),
                        center = Offset(x, y),
                    )
                }
            }

            // Active reticle position
            val rx = padX + usableW * ((curColor + 1f) * 0.5f)
            val ry = padY + usableH * ((1f - curTone) * 0.5f)
            val center = Offset(rx, ry)

            // Soft radial glow around reticle
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(accentColor.copy(alpha = 0.45f), Color.Transparent),
                    center = center,
                    radius = 28.dp.toPx(),
                ),
                radius = 28.dp.toPx(),
                center = center,
            )
            // Outer glass ring + glowing center dot
            drawCircle(
                color = Color.White,
                radius = 11.dp.toPx(),
                center = center,
                style = Stroke(width = 2.dp.toPx()),
            )
            drawCircle(
                color = LumenColors.Gold,
                radius = 4.5.dp.toPx(),
                center = center,
            )
        }
    }
}

private fun signedPct(v: Float): String {
    val n = (v * 100).roundToInt()
    return when {
        n > 0 -> "+$n"
        else -> "$n"
    }
}
