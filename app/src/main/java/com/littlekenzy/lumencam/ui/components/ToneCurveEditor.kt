package com.littlekenzy.lumencam.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import com.littlekenzy.lumencam.domain.model.CurveChannel
import com.littlekenzy.lumencam.domain.model.CurvePoint
import com.littlekenzy.lumencam.domain.model.ToneCurve
import kotlin.math.hypot

/**
 * Interactive RGB tone-curve editor.
 *  - drag a point to move it, tap empty space to add one, double-tap a point to remove it
 *    (end points can't be removed),
 *  - the line is drawn from the same monotone spline the GPU table is baked from, so what
 *    you see is exactly what the shader applies.
 */
@Composable
fun ToneCurveEditor(
    curve: ToneCurve,
    onChange: (ToneCurve) -> Unit,
    modifier: Modifier = Modifier,
    overGpuGlass: Boolean = true,
) {
    var channel by remember { mutableStateOf(CurveChannel.MASTER) }
    val current by rememberUpdatedState(curve)
    val change by rememberUpdatedState(onChange)
    var dragIndex by remember { mutableIntStateOf(-1) }
    val style = LocalGlassStyle.current

    Column(modifier) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CurveChannel.entries.forEach { c ->
                GlassChip(
                    text = when (c) { CurveChannel.MASTER -> "RGB"; CurveChannel.RED -> "R"; CurveChannel.GREEN -> "G"; CurveChannel.BLUE -> "B" },
                    selected = c == channel,
                    onClick = { channel = c },
                    contentDescription = "Curve channel ${c.name.lowercase()}",
                    overGpuGlass = overGpuGlass,
                )
            }
            TextButton(onClick = { change(current.with(channel, ToneCurve.DEFAULT_POINTS)) }) { Text("Reset") }
        }
        val lineColor = when (channel) {
            CurveChannel.MASTER -> style.content
            CurveChannel.RED -> Color(0xFFFF5A5A)
            CurveChannel.GREEN -> Color(0xFF5AE07A)
            CurveChannel.BLUE -> Color(0xFF5AA8FF)
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .aspectRatio(1.6f)
                .semantics { contentDescription = "Tone curve editor, ${channel.name.lowercase()} channel" }
                .pointerInput(channel) {
                    fun toCurve(o: Offset) = CurvePoint((o.x / size.width).coerceIn(0f, 1f), (1f - o.y / size.height).coerceIn(0f, 1f))
                    fun hit(o: Offset): Int {
                        val pts = current.points(channel)
                        val r = 28.dp.toPx()
                        return pts.indexOfFirst { p -> hypot(p.x * size.width - o.x, (1f - p.y) * size.height - o.y) < r }
                    }
                    detectTapGestures(
                        onDoubleTap = { o ->
                            val i = hit(o)
                            val pts = current.points(channel)
                            if (i > 0 && i < pts.size - 1) change(current.with(channel, pts.filterIndexed { idx, _ -> idx != i }))
                        },
                        onTap = { o ->
                            if (hit(o) < 0 && current.points(channel).size < 8) {
                                change(current.with(channel, current.points(channel) + toCurve(o)))
                            }
                        },
                    )
                }
                .pointerInput(channel) {
                    detectDragGestures(
                        onDragStart = { o ->
                            val pts = current.points(channel)
                            val r = 28.dp.toPx()
                            dragIndex = pts.indexOfFirst { p -> hypot(p.x * size.width - o.x, (1f - p.y) * size.height - o.y) < r }
                        },
                        onDragEnd = { dragIndex = -1 },
                        onDragCancel = { dragIndex = -1 },
                        onDrag = { change2, _ ->
                            val i = dragIndex
                            if (i < 0) return@detectDragGestures
                            change2.consume()
                            val pts = current.points(channel).toMutableList()
                            if (i >= pts.size) return@detectDragGestures
                            val o = change2.position
                            var x = (o.x / size.width).coerceIn(0f, 1f)
                            val y = (1f - o.y / size.height).coerceIn(0f, 1f)
                            // keep end points pinned on x, interior points between neighbours
                            x = when (i) {
                                0 -> 0f
                                pts.lastIndex -> 1f
                                else -> x.coerceIn(pts[i - 1].x + 0.02f, pts[i + 1].x - 0.02f)
                            }
                            pts[i] = CurvePoint(x, y)
                            change(current.with(channel, pts))
                        },
                    )
                },
        ) {
            val w = size.width
            val h = size.height
            val grid = style.content.copy(alpha = 0.15f)
            for (k in 1..3) {
                drawLine(grid, Offset(w * k / 4f, 0f), Offset(w * k / 4f, h))
                drawLine(grid, Offset(0f, h * k / 4f), Offset(w, h * k / 4f))
            }
            drawLine(style.content.copy(alpha = 0.25f), Offset(0f, h), Offset(w, 0f))
            val path = Path()
            val steps = 64
            for (s in 0..steps) {
                val x = s / steps.toFloat()
                val y = curve.evaluate(channel, x)
                val px = x * w
                val py = (1f - y) * h
                if (s == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            drawPath(path, lineColor, style = Stroke(width = 2.5.dp.toPx()))
            curve.points(channel).forEach { p ->
                drawCircle(Color.Black.copy(alpha = 0.5f), 9.dp.toPx(), Offset(p.x * w, (1f - p.y) * h))
                drawCircle(lineColor, 6.dp.toPx(), Offset(p.x * w, (1f - p.y) * h))
            }
        }
        Text(
            "Tap to add · drag to shape · double-tap to remove",
            style = MaterialTheme.typography.bodySmall,
            color = style.contentMuted,
        )
    }
}
