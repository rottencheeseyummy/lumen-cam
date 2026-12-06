package com.littlekenzy.lumencam.feature.eraser.ui

import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.Redo
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Compare
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.components.LabeledSlider
import com.littlekenzy.lumencam.designsystem.glass.LiquidPicker
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.feature.eraser.data.ModelCatalog
import com.littlekenzy.lumencam.feature.eraser.data.ModelDownloadState
import com.littlekenzy.lumencam.feature.eraser.data.ModelKind
import com.littlekenzy.lumencam.feature.eraser.domain.DetectionCategory
import com.littlekenzy.lumencam.feature.eraser.domain.EraserExportFormat
import com.littlekenzy.lumencam.feature.eraser.domain.EraserTool
import com.littlekenzy.lumencam.feature.eraser.domain.OutpaintPreset
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Magic Eraser full-screen Liquid Glass editor (Section 6).
 */
@Composable
fun MagicEraserScreen(
    sourceUri: String,
    onBack: () -> Unit,
    onSaved: (String) -> Unit,
    vm: MagicEraserViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val modelStates by vm.modelStates.collectAsStateWithLifecycle()
    val view = LocalView.current
    val insets = WindowInsets.safeDrawing.asPaddingValues()

    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var holdingOriginal by remember { mutableStateOf(false) }
    var showExportDialog by remember { mutableStateOf(false) }

    LaunchedEffect(sourceUri) { vm.loadFromUri(sourceUri) }
    LaunchedEffect(Unit) { vm.events.collect { msg -> onSaved(msg) } }

    CameraGlassTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF0A0B0F))
                .padding(top = insets.calculateTopPadding(), bottom = insets.calculateBottomPadding()),
        ) {
            // ---- Top Liquid Glass Bar ----
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack, size = 40.dp, overGpuGlass = false)
                Text("Magic Eraser", style = MaterialTheme.typography.titleMedium, color = Color.White, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                GlassIconButton(
                    Icons.AutoMirrored.Rounded.Undo, "Undo",
                    onClick = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); vm.undo() },
                    size = 38.dp, overGpuGlass = false, enabled = state.canUndo && !state.processing,
                )
                GlassIconButton(
                    Icons.AutoMirrored.Rounded.Redo, "Redo",
                    onClick = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); vm.redo() },
                    size = 38.dp, overGpuGlass = false, enabled = state.canRedo && !state.processing,
                )
                GlassIconButton(
                    Icons.Rounded.Compare, "Before and after slider",
                    onClick = vm::toggleCompareSlider,
                    size = 38.dp, overGpuGlass = false, active = state.compareSliderEnabled,
                )
                Button(
                    onClick = { showExportDialog = true },
                    enabled = !state.saving && !state.processing && state.currentBitmap != null,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(containerColor = LumenColors.Gold, contentColor = Color.Black),
                ) {
                    if (state.saving) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = Color.Black)
                    else Text("Save", fontWeight = FontWeight.Bold)
                }
            }

            // ---- Optional Model Download Banner (offline-safe) ----
            val inpaintModelSpec = ModelCatalog.byKind(ModelKind.INPAINT_LAMA)
            val dlState = inpaintModelSpec?.let { modelStates[it.id] }
            if (state.showModelDownloadBanner && inpaintModelSpec != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .liquidGlass(RoundedCornerShape(18.dp), overGpuGlass = false)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Rounded.Download, null, tint = LumenColors.Gold, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (dlState is ModelDownloadState.Downloading) {
                                "Downloading AI Fill (${(dlState.progress * 100).toInt()}%)…"
                            } else {
                                "Using offline fast fill. Download AI model (16 MB) for best quality."
                            },
                            color = Color.White,
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (dlState is ModelDownloadState.Downloading) {
                            LinearProgressIndicator(
                                progress = { dlState.progress },
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                                color = LumenColors.Gold,
                            )
                        }
                    }
                    if (dlState !is ModelDownloadState.Downloading) {
                        GlassChip("Download", true, vm::downloadRecommendedInpaintModel, overGpuGlass = false)
                        TextButton(onClick = vm::dismissModelBanner) { Text("Later", color = Color.White.copy(0.7f)) }
                    }
                }
            }

            // ---- Full-screen Interactive Canvas (up to 8× zoom & pan) ----
            BoxWithConstraints(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clipToBounds()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                contentAlignment = Alignment.Center,
            ) {
                val displayBmp = when {
                    holdingOriginal -> state.originalBitmap
                    state.outpaintVariations.isNotEmpty() -> state.outpaintVariations.getOrNull(state.outpaintSelectedVariation)
                    else -> state.currentBitmap
                }
                if (state.loading || displayBmp == null) {
                    CircularProgressIndicator(color = LumenColors.Gold)
                } else {
                    val imgAspect = displayBmp.width.toFloat() / displayBmp.height.coerceAtLeast(1)
                    val boxAspect = constraints.maxWidth.toFloat() / constraints.maxHeight.coerceAtLeast(1)
                    val density = LocalDensity.current
                    val (fitW, fitH) = if (imgAspect > boxAspect) {
                        constraints.maxWidth.toFloat() to constraints.maxWidth / imgAspect
                    } else {
                        constraints.maxHeight * imgAspect to constraints.maxHeight.toFloat()
                    }
                    val fitWdp = with(density) { fitW.toDp() }
                    val fitHdp = with(density) { fitH.toDp() }

                    val shimmerPhase = rememberInfiniteTransition(label = "shimmer").animateFloat(
                        initialValue = 0f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing), RepeatMode.Restart),
                        label = "shimmerP",
                    )

                    Box(
                        modifier = Modifier
                            .size(fitWdp, fitHdp)
                            .graphicsLayer {
                                scaleX = zoom
                                scaleY = zoom
                                translationX = pan.x
                                translationY = pan.y
                                rotationZ = state.straightenAngleDeg
                            }
                            .pointerInput(state.activeTool, state.tapSelectMode, state.brushSizeFraction, state.brushEraseMode, state.compareSliderEnabled) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false)
                                    val downPos = down.position
                                    var prev = downPos
                                    var moved = false
                                    var multi = false
                                    val downTime = System.currentTimeMillis()
                                    val isPaintTool = !state.tapSelectMode &&
                                        (state.activeTool == EraserTool.OBJECTS || state.activeTool == EraserTool.WIRES || state.activeTool == EraserTool.AUTO)

                                    do {
                                        val ev = awaitPointerEvent()
                                        if (ev.changes.size >= 2) {
                                            multi = true
                                            val z = ev.calculateZoom()
                                            val p = ev.calculatePan()
                                            zoom = (zoom * z).coerceIn(1f, 8f)
                                            pan = if (zoom <= 1.01f) Offset.Zero else pan + p
                                            ev.changes.forEach { it.consume() }
                                        } else if (!multi) {
                                            val c = ev.changes.first()
                                            val cur = c.position
                                            val delta = cur - prev
                                            if (delta.getDistance() > 3f) moved = true
                                            if (state.compareSliderEnabled && moved) {
                                                vm.setCompareSplit((cur.x / size.width).coerceIn(0.05f, 0.95f))
                                                c.consume()
                                            } else if (state.activeTool == EraserTool.MOVE && state.hasMask && moved) {
                                                val snapped = vm.updateMoveTransform(delta.x / size.width, delta.y / size.height)
                                                if (snapped) view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                                c.consume()
                                            } else if (isPaintTool && moved) {
                                                vm.paintBrushStroke(
                                                    prev.x / size.width, prev.y / size.height,
                                                    cur.x / size.width, cur.y / size.height,
                                                )
                                                c.consume()
                                            } else if (!moved && System.currentTimeMillis() - downTime > 380L && !state.hasMask) {
                                                holdingOriginal = true
                                            }
                                            prev = cur
                                        }
                                    } while (ev.changes.any { it.pressed })

                                    if (holdingOriginal) {
                                        holdingOriginal = false
                                    } else if (!multi) {
                                        if (!moved) {
                                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                                            vm.onTapCanvas(downPos.x / size.width, downPos.y / size.height)
                                        } else if (isPaintTool) {
                                            vm.onBrushStrokeFinished()
                                        }
                                    }
                                }
                            },
                    ) {
                        val currentImg = remember(displayBmp) { displayBmp.asImageBitmap() }
                        val origImg = remember(state.originalBitmap) { state.originalBitmap?.asImageBitmap() }

                        Image(
                            bitmap = currentImg,
                            contentDescription = "Photo canvas",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )

                        // Before / After split slider overlay
                        if (state.compareSliderEnabled && origImg != null) {
                            Canvas(Modifier.fillMaxSize()) {
                                val splitX = size.width * state.compareSplit
                                clipRect(right = splitX) {
                                    drawImage(origImg, dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()))
                                }
                                drawLine(Color.White, Offset(splitX, 0f), Offset(splitX, size.height), strokeWidth = 2.dp.toPx())
                                drawCircle(Color.White, radius = 12.dp.toPx(), center = Offset(splitX, size.height * 0.5f))
                            }
                        }

                        // Soft neutral semi-transparent mask + liquid shimmer while processing (NO neon!)
                        if (!holdingOriginal && (state.hasMask || state.detectedRegions.isNotEmpty() || state.activeTool == EraserTool.MOVE)) {
                            val (maskBytes, mW, mH) = remember(state.maskRevision) { vm.getMaskSnapshot() }
                            Canvas(Modifier.fillMaxSize()) {
                                // Detected outlines (subtle neutral glass outlines, never neon)
                                for (r in state.detectedRegions) {
                                    val l = r.left * size.width
                                    val t = r.top * size.height
                                    val w = (r.right - r.left) * size.width
                                    val h = (r.bottom - r.top) * size.height
                                    if (r.category == DetectionCategory.WIRE && r.wirePoints.size >= 2) {
                                        val p0 = r.wirePoints.first()
                                        val p1 = r.wirePoints.last()
                                        drawLine(
                                            color = if (r.selected) Color.White.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.55f),
                                            start = Offset(p0.first * size.width, p0.second * size.height),
                                            end = Offset(p1.first * size.width, p1.second * size.height),
                                            strokeWidth = (if (r.selected) 3.dp else 1.8.dp).toPx(),
                                        )
                                    } else {
                                        val strokeCol = when {
                                            r.selected -> Color.White.copy(alpha = 0.88f)
                                            r.category == DetectionCategory.MAIN_SUBJECT -> Color.White.copy(alpha = 0.25f)
                                            else -> Color.White.copy(alpha = 0.55f)
                                        }
                                        drawRoundRect(
                                            color = if (r.selected) Color(0x55E2E6EE) else Color.Transparent,
                                            topLeft = Offset(l, t),
                                            size = Size(w, h),
                                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()),
                                        )
                                        drawRoundRect(
                                            color = strokeCol,
                                            topLeft = Offset(l, t),
                                            size = Size(w, h),
                                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()),
                                            style = Stroke(width = (if (r.selected) 2.dp else 1.2.dp).toPx()),
                                        )
                                    }
                                }

                                // Soft neutral painted mask overlay (step-sampled for 60 fps canvas draw)
                                if (state.hasMask && mW > 0 && mH > 0) {
                                    val step = maxOf(2, mW / 96)
                                    val cellW = size.width * step / mW
                                    val cellH = size.height * step / mH
                                    val shimmerShift = shimmerPhase.value * size.width
                                    for (my in 0 until mH step step) {
                                        val row = my * mW
                                        for (mx in 0 until mW step step) {
                                            val v = maskBytes[row + mx].toInt() and 0xFF
                                            if (v < 32) continue
                                            val px = mx.toFloat() / mW * size.width
                                            val py = my.toFloat() / mH * size.height
                                            val shimmerBoost = if (state.processing) {
                                                val d = abs((px + py * 0.5f) - shimmerShift) / (size.width * 0.22f)
                                                (1f - d.coerceIn(0f, 1f)) * 0.28f
                                            } else 0f
                                            drawRect(
                                                color = Color(0xFFE8ECF2).copy(alpha = (v / 255f) * 0.42f + shimmerBoost),
                                                topLeft = Offset(px, py),
                                                size = Size(cellW + 1f, cellH + 1f),
                                            )
                                        }
                                    }
                                }

                                // Rule-of-thirds magnetic snap guides during Move Subject
                                if (state.activeTool == EraserTool.MOVE && state.hasMask) {
                                    val guideAlpha = if (state.moveSnappedToGrid) 0.72f else 0.28f
                                    val guideColor = if (state.moveSnappedToGrid) LumenColors.Gold.copy(guideAlpha) else Color.White.copy(guideAlpha)
                                    for (i in 1..2) {
                                        drawLine(guideColor, Offset(size.width * i / 3f, 0f), Offset(size.width * i / 3f, size.height), 1.2.dp.toPx())
                                        drawLine(guideColor, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), 1.2.dp.toPx())
                                    }
                                }
                            }
                        }
                    }

                    // Floating status pills (Hold to compare / Processing / Quality / Banner)
                    if (holdingOriginal) {
                        Box(
                            Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 10.dp)
                                .liquidGlass(CircleShape, overGpuGlass = false)
                                .padding(horizontal = 14.dp, vertical = 6.dp),
                        ) {
                            Text("ORIGINAL", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp)
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = state.processing,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
                    ) {
                        Row(
                            Modifier
                                .liquidGlass(CircleShape, overGpuGlass = false)
                                .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = LumenColors.Gold)
                            Text("${state.processingLabel} ${(state.progress * 100).toInt()}%", color = Color.White, style = MaterialTheme.typography.labelMedium)
                        }
                    }

                    state.bannerMessage?.let { msg ->
                        if (!state.processing) {
                            Row(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 10.dp, start = 16.dp, end = 16.dp)
                                    .liquidGlass(CircleShape, overGpuGlass = false)
                                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                                    .clickable { vm.dismissBanner() }
                                    .padding(horizontal = 14.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Text(msg, color = Color.White, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }

            // ---- Tool-Specific Liquid Glass Control Panel ----
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                overGpuGlass = false,
                cornerRadius = 22.dp,
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Suggested detected chips (TalkBack labelled)
                    if (state.detectedRegions.isNotEmpty() &&
                        (state.activeTool == EraserTool.AUTO || state.activeTool == EraserTool.PEOPLE || state.activeTool == EraserTool.WIRES)
                    ) {
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            state.detectedRegions.filter { it.category != DetectionCategory.MAIN_SUBJECT }.forEach { r ->
                                GlassChip(
                                    text = "Suggested · ${r.label}",
                                    selected = r.selected,
                                    onClick = { view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); vm.toggleRegion(r.id) },
                                    overGpuGlass = false,
                                    contentDescription = r.accessibilityLabel,
                                )
                            }
                        }
                    }

                    when (state.activeTool) {
                        EraserTool.AUTO, EraserTool.PEOPLE -> {
                            Row(
                                Modifier.horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                GlassChip("Remove background people", false, vm::removeAllBackgroundPeople, overGpuGlass = false)
                                GlassChip("Remove dust spots", false, vm::removeAllDustSpots, overGpuGlass = false)
                                if (state.hasMask) {
                                    GlassChip("Erase selected", true, {
                                        view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                                        vm.applyErase()
                                    }, overGpuGlass = false)
                                    GlassChip("Clear", false, vm::clearMask, overGpuGlass = false)
                                }
                                if (state.canTryAgain) {
                                    GlassChip("Try again", false, vm::tryAgainVariation, overGpuGlass = false)
                                }
                            }
                            Text(
                                "Hold photo to compare · Pinch up to 8× · ${state.delegateLabel}",
                                color = Color.White.copy(alpha = 0.65f),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }

                        EraserTool.OBJECTS -> {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (state.budget?.allowPromptableSegmentation == true) {
                                    GlassChip("Tap select", state.tapSelectMode, { vm.setTapSelectMode(!state.tapSelectMode) }, overGpuGlass = false)
                                }
                                GlassChip("Mask eraser", state.brushEraseMode, { vm.setBrushEraseMode(!state.brushEraseMode) }, overGpuGlass = false)
                                GlassChip("Edge snap", state.edgeSnapping, { vm.setEdgeSnapping(!state.edgeSnapping) }, overGpuGlass = false)
                                if (state.hasMask) {
                                    GlassChip("Erase", true, { vm.applyErase() }, overGpuGlass = false)
                                    GlassChip("Clear", false, vm::clearMask, overGpuGlass = false)
                                }
                                if (state.canTryAgain) {
                                    GlassChip("Try again", false, vm::tryAgainVariation, overGpuGlass = false)
                                }
                            }
                            if (!state.tapSelectMode) {
                                LabeledSlider(
                                    "Brush size", state.brushSizeFraction, vm::setBrushSize,
                                    "${(state.brushSizeFraction * 100).roundToInt()}%", range = 0.012f..0.14f,
                                )
                                LabeledSlider(
                                    "Hardness", state.brushHardness, vm::setBrushHardness,
                                    "${(state.brushHardness * 100).roundToInt()}%", range = 0.1f..1f,
                                )
                            }
                        }

                        EraserTool.WIRES -> {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip("Remove all wires", true, vm::removeAllWires, overGpuGlass = false)
                                if (state.hasMask) {
                                    GlassChip("Erase drawn wire", true, { vm.applyErase(thinWireMode = true, description = "Remove wire") }, overGpuGlass = false)
                                    GlassChip("Clear", false, vm::clearMask, overGpuGlass = false)
                                }
                            }
                            Text("Draw along any missed cable — thin-structure fill preserves sky gradients.", color = Color.White.copy(0.7f), style = MaterialTheme.typography.bodySmall)
                        }

                        EraserTool.REFLECTION -> {
                            LabeledSlider(
                                "Reflection reduction", state.reflectionStrength, vm::setReflectionStrength,
                                "${(state.reflectionStrength * 100).roundToInt()}%", range = 0f..1f,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip("Apply reflection fix", true, vm::applyReflectionRemoval, overGpuGlass = false)
                                GlassChip("Manual mask", false, { vm.selectTool(EraserTool.OBJECTS) }, overGpuGlass = false)
                            }
                        }

                        EraserTool.LENS_FIX -> {
                            LabeledSlider(
                                "Fix haze & glow", state.hazeStrength, vm::setHazeStrength,
                                "${(state.hazeStrength * 100).roundToInt()}%", range = 0f..1f,
                            )
                            GlassChip("Apply Lens Fix", true, vm::applyLensFix, overGpuGlass = false)
                        }

                        EraserTool.EXPAND -> {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutpaintPreset.entries.forEach { preset ->
                                    GlassChip(preset.label, state.outpaintPreset == preset, { vm.selectOutpaintPreset(preset) }, overGpuGlass = false)
                                }
                                GlassChip("Generate", true, vm::generateOutpaint, overGpuGlass = false)
                            }
                            if (state.outpaintVariations.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    state.outpaintVariations.indices.forEach { idx ->
                                        GlassChip("Var ${idx + 1}", state.outpaintSelectedVariation == idx, { vm.selectOutpaintVariation(idx) }, overGpuGlass = false)
                                    }
                                    GlassChip("Apply", true, vm::commitOutpaintVariation, overGpuGlass = false)
                                }
                            } else {
                                LabeledSlider(
                                    "Horizon straighten + Smart Fill", state.straightenAngleDeg, vm::setStraightenAngle,
                                    "${"%.1f".format(state.straightenAngleDeg)}°", range = -15f..15f,
                                    onReset = { vm.setStraightenAngle(0f) },
                                )
                                if (abs(state.straightenAngleDeg) > 0.3f) {
                                    GlassChip("Fill edges", true, vm::applyStraightenSmartFill, overGpuGlass = false)
                                }
                            }
                        }

                        EraserTool.MOVE -> {
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip("Scale −", false, { vm.updateMoveTransform(0f, 0f, scaleMul = 0.9f) }, overGpuGlass = false)
                                GlassChip("Scale +", false, { vm.updateMoveTransform(0f, 0f, scaleMul = 1.1f) }, overGpuGlass = false)
                                GlassChip("Rotate −5°", false, { vm.updateMoveTransform(0f, 0f, rotDeltaDeg = -5f) }, overGpuGlass = false)
                                GlassChip("Rotate +5°", false, { vm.updateMoveTransform(0f, 0f, rotDeltaDeg = 5f) }, overGpuGlass = false)
                                if (state.hasMask) {
                                    GlassChip("Place & Fill", true, vm::applyMoveSubject, overGpuGlass = false)
                                }
                            }
                            Text(
                                if (state.hasMask) "Drag subject on photo (snaps to rule of thirds), then tap Place & Fill."
                                else "Tap a subject to select it, then drag to reposition.",
                                color = Color.White.copy(0.7f),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            }

            // ---- Bottom Fluid Liquid-Glass 8-Tool Picker ----
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .height(44.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .matchParentSize()
                        .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.2.dp),
                )
                LiquidPicker(
                    items = EraserTool.entries.map { it.label },
                    selectedIndex = state.activeTool.ordinal,
                    onSelect = { idx ->
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        vm.selectTool(EraserTool.entries[idx])
                    },
                    contentDescriptionPrefix = "Eraser tool",
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }
    }

    if (showExportDialog) {
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("Save Magic Eraser Photo") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Original photo is preserved by default (non-destructive copy with XMP edit metadata).", style = MaterialTheme.typography.bodySmall)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        EraserExportFormat.entries.forEach { f ->
                            GlassChip(f.label, state.exportFormat == f, { vm.setExportFormat(f) }, overGpuGlass = false)
                        }
                    }
                    if (state.exportFormat != EraserExportFormat.PNG) {
                        LabeledSlider(
                            "Quality", state.exportQuality.toFloat(), { vm.setExportQuality(it.roundToInt()) },
                            "${state.exportQuality}", range = 80f..100f,
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = { showExportDialog = false; vm.saveCopy(replaceOriginal = false) }) {
                    Text("Save Copy")
                }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (state.sourceUri?.startsWith("content://") == true) {
                        TextButton(onClick = { showExportDialog = false; vm.saveCopy(replaceOriginal = true) }) {
                            Text("Replace Original")
                        }
                    }
                    TextButton(onClick = { showExportDialog = false }) { Text("Cancel") }
                }
            },
        )
    }
}
