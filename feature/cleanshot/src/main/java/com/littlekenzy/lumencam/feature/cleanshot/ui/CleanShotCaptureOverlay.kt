package com.littlekenzy.lumencam.feature.cleanshot.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotCaptureProgress

/**
 * Live Clean Shot Mode viewfinder overlay (Section 7):
 *  - Subtle 16×16 cleanliness heatmap showing areas still occluded by moving people fading out
 *    as clean background pixels are collected
 *  - Circular Liquid Glass progress ring
 *  - Dynamic guidance banner ("Hold steady...", "Keep the phone still", "Tripod detected")
 *  - Stop Early chip once >= 2 frames are captured
 */
@Composable
fun CleanShotCaptureOverlay(
    progress: CleanShotCaptureProgress,
    onStopEarly: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!progress.active) return

    val frameFrac = if (progress.targetFrames > 0) {
        (progress.capturedFrames.toFloat() / progress.targetFrames).coerceIn(0f, 1f)
    } else 0f
    val smoothProgress by animateFloatAsState(
        targetValue = maxOf(frameFrac, progress.cleanBackgroundFraction * 0.85f).coerceIn(0f, 1f),
        animationSpec = tween(220),
        label = "cleanShotProgress",
    )

    Box(modifier = modifier.fillMaxSize()) {
        // 16×16 live cleanliness heatmap (fades transparent as each cell reaches clean=1.0)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cellW = size.width / 16f
            val cellH = size.height / 16f
            for (gy in 0 until 16) {
                for (gx in 0 until 16) {
                    val clean = progress.heatmapGrid.getOrElse(gy * 16 + gx) { 1f }.coerceIn(0f, 1f)
                    val occluded = 1f - clean
                    if (occluded > 0.12f) {
                        drawRect(
                            color = LumenColors.Gold.copy(alpha = (occluded * 0.24f).coerceIn(0f, 0.24f)),
                            topLeft = Offset(gx * cellW, gy * cellH),
                            size = Size(cellW, cellH),
                        )
                    }
                }
            }
        }

        // Top-center status pill + circular progress badge
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 74.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .liquidGlass(CircleShape, overGpuGlass = false)
                    .background(
                        if (progress.excessiveMotionWarning) LumenColors.Record.copy(alpha = 0.45f)
                        else Color.Black.copy(alpha = 0.48f),
                        CircleShape,
                    )
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(modifier = Modifier.size(28.dp), contentAlignment = Alignment.Center) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawArc(
                            color = Color.White.copy(alpha = 0.22f),
                            startAngle = 0f,
                            sweepAngle = 360f,
                            useCenter = false,
                            style = Stroke(width = 3.dp.toPx()),
                        )
                        drawArc(
                            color = if (progress.excessiveMotionWarning) LumenColors.Record else LumenColors.Gold,
                            startAngle = -90f,
                            sweepAngle = 360f * smoothProgress,
                            useCenter = false,
                            style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
                        )
                    }
                    Text(
                        text = "${progress.capturedFrames}",
                        color = Color.White,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
                Text(
                    text = progress.statusText,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }

            if (progress.capturedFrames >= 2) {
                GlassChip(
                    text = "Finish now",
                    selected = false,
                    onClick = onStopEarly,
                    overGpuGlass = false,
                )
            }
        }
    }
}
