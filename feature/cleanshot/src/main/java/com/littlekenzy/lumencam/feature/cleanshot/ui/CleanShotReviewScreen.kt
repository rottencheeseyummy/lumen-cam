package com.littlekenzy.lumencam.feature.cleanshot.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors

/**
 * Clean Shot Review Screen (Section 7):
 *  - Before / After Compare slider
 *  - Keep Subject (tap any person from original frame to restore them cleanly)
 *  - Fix Area (hands off directly to Magic Eraser)
 *  - Save / Save All (clean + original) + AI/Donor source attribution overlay
 */
@Composable
fun CleanShotReviewScreen(
    onBack: () -> Unit,
    onOpenMagicEraser: (String) -> Unit,
    onMakeVideoFromBurst: (List<String>) -> Unit = {},
    onSaved: () -> Unit,
    viewModel: CleanShotReviewViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsState()
    val res = state.result
    val cleanBmp = state.displayCleanBitmap

    CameraGlassTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            if (res == null || cleanBmp == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text("No Clean Shot available", color = Color.White, fontSize = 15.sp)
                    GlassChip(text = "Back to camera", selected = false, onClick = onBack, overGpuGlass = false)
                }
                return@Box
            }

            val cleanImg = remember(cleanBmp) { cleanBmp.asImageBitmap() }
            val refImg = remember(res.referenceBitmap) { res.referenceBitmap.asImageBitmap() }
            val overlayBmp = remember(res.sourceMap, state.showSourceOverlay) {
                if (!state.showSourceOverlay) null else buildSourceOverlayBitmap(res.sourceMap, res.width, res.height)
            }

            // Main interactive preview canvas
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(state.keepSubjectMode, state.compareActive) {
                        if (state.compareActive) {
                            detectHorizontalDragGestures { change, _ ->
                                val frac = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0.05f, 0.95f)
                                viewModel.setCompareSplit(frac)
                            }
                        } else if (state.keepSubjectMode) {
                            detectTapGestures { offset ->
                                val nx = (offset.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val ny = (offset.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                viewModel.keepSubjectAt(nx, ny)
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                if (state.compareActive) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val splitX = size.width * state.compareSplit
                        val dstSize = IntSize(size.width.toInt(), size.height.toInt())
                        clipRect(left = 0f, top = 0f, right = splitX, bottom = size.height) {
                            drawImage(refImg, dstOffset = IntOffset.Zero, dstSize = dstSize)
                        }
                        clipRect(left = splitX, top = 0f, right = size.width, bottom = size.height) {
                            drawImage(cleanImg, dstOffset = IntOffset.Zero, dstSize = dstSize)
                        }
                        drawLine(
                            color = LumenColors.Gold,
                            start = Offset(splitX, 0f),
                            end = Offset(splitX, size.height),
                            strokeWidth = 3.dp.toPx(),
                        )
                    }
                } else {
                    Image(
                        bitmap = if (state.keepSubjectMode) refImg else cleanImg,
                        contentDescription = "Clean Shot result",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }

                if (overlayBmp != null) {
                    Image(
                        bitmap = remember(overlayBmp) { overlayBmp.asImageBitmap() },
                        contentDescription = "Source attribution overlay",
                        contentScale = ContentScale.Fit,
                        alpha = 0.55f,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }

            // Top Liquid Glass Bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                GlassIconButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    onClick = {
                        viewModel.discard()
                        onBack()
                    },
                    overGpuGlass = false,
                )

                Column(
                    modifier = Modifier
                        .liquidGlass(CircleShape, overGpuGlass = false)
                        .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        .padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "Clean Shot",
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "${res.usedFramesCount} frames fused · ${res.elapsedMs}ms" +
                            if (res.ghostCountFixed > 0) " · ${res.ghostCountFixed} ghost(s) repaired" else "",
                        color = Color.White.copy(alpha = 0.72f),
                        fontSize = 11.sp,
                    )
                }

                GlassIconButton(
                    icon = Icons.Rounded.Layers,
                    contentDescription = "Show AI and donor overlay",
                    onClick = { viewModel.toggleSourceOverlay() },
                    active = state.showSourceOverlay,
                    overGpuGlass = false,
                )
            }

            val banner = when {
                state.keepSubjectMode -> "Tap any person to keep them in the clean photo"
                state.statusBanner != null -> state.statusBanner
                else -> null
            }
            if (banner != null) {
                Text(
                    text = banner,
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                        .padding(top = 68.dp)
                        .liquidGlass(CircleShape, overGpuGlass = false)
                        .background(Color.Black.copy(alpha = 0.5f), CircleShape)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }

            // Bottom Liquid Glass Review Dock
            GlassPanel(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(14.dp),
                cornerRadius = 26.dp,
                overGpuGlass = false,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        GlassChip(
                            text = if (state.compareActive) "Done compare" else "Compare",
                            selected = state.compareActive,
                            onClick = { viewModel.toggleCompare() },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1f),
                        )
                        GlassChip(
                            text = if (state.keptSubjectCount > 0) "Keep (${state.keptSubjectCount})" else "Keep Subject",
                            selected = state.keepSubjectMode,
                            onClick = { viewModel.toggleKeepSubjectMode() },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1f),
                        )
                        GlassChip(
                            text = "Fix Area",
                            selected = false,
                            onClick = { viewModel.prepareForMagicEraser(onOpenMagicEraser) },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1f),
                        )
                        GlassChip(
                            text = "Make Video",
                            selected = false,
                            onClick = { viewModel.prepareBurstForLiveToVideo(onMakeVideoFromBurst) },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1f),
                        )
                    }

                    if (state.keptSubjectCount > 0) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                        ) {
                            GlassChip(
                                text = "Reset kept subjects",
                                selected = false,
                                onClick = { viewModel.clearKeptSubjects() },
                                overGpuGlass = false,
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        GlassChip(
                            text = "Save All",
                            selected = false,
                            onClick = { viewModel.save(saveOriginalAlso = true, onDone = onSaved) },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1f),
                        )
                        GlassChip(
                            text = "Save Clean",
                            selected = true,
                            onClick = { viewModel.save(saveOriginalAlso = false, onDone = onSaved) },
                            overGpuGlass = false,
                            modifier = Modifier.weight(1.3f),
                        )
                    }
                }
            }

            if (state.busy) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator(color = LumenColors.Gold, modifier = Modifier.size(44.dp))
                }
            }
        }
    }
}

private fun buildSourceOverlayBitmap(sourceMap: ByteArray, w: Int, h: Int): Bitmap {
    val ow = (w / 4).coerceAtLeast(16)
    val oh = (h / 4).coerceAtLeast(16)
    val px = IntArray(ow * oh)
    for (y in 0 until oh) {
        val sy = (y * h / oh).coerceIn(0, h - 1)
        for (x in 0 until ow) {
            val sx = (x * w / ow).coerceIn(0, w - 1)
            px[y * ow + x] = when (sourceMap[sy * w + sx].toInt()) {
                1 -> 0x9934C759.toInt() // Green = donor frame replaced moving person
                2 -> 0xCCFF9F0A.toInt() // Amber = AI-filled gap
                else -> 0x00000000      // Transparent = original reference
            }
        }
    }
    return Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888).apply {
        setPixels(px, 0, ow, 0, 0, ow, oh)
    }
}
