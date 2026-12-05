package com.littlekenzy.lumencam.ui.editor

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Crop
import androidx.compose.material.icons.rounded.RotateRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.LabeledSlider
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.model.ExportQuality
import com.littlekenzy.lumencam.domain.model.FilterCategory
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.ui.camera.StyleSwatchChip
import com.littlekenzy.lumencam.ui.components.PhotographicStylePad
import com.littlekenzy.lumencam.ui.components.ToneCurveEditor
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun EditorScreen(
    onBack: () -> Unit,
    onDone: (String) -> Unit,
    onOpenMagicEraser: (String) -> Unit = {},
    vm: EditorViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    LaunchedEffect(Unit) { vm.done.collect { onDone(it) } }
    var qualityMenu by remember { mutableStateOf(false) }

    CameraGlassTheme {
        Column(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF0B0C0F))
                .padding(top = insets.calculateTopPadding(), bottom = insets.calculateBottomPadding()),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack, overGpuGlass = false)
                Text("Edit", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = vm::resetAll) { Text("Reset") }
                Box {
                    TextButton(onClick = { qualityMenu = true }) { Text(state.exportQuality.label) }
                    DropdownMenu(expanded = qualityMenu, onDismissRequest = { qualityMenu = false }) {
                        ExportQuality.entries.forEach { q ->
                            DropdownMenuItem(
                                text = { Text("${q.label} · JPEG ${q.jpegQuality}${if (q.maxLongEdge < Int.MAX_VALUE) " · ${q.maxLongEdge}px" else ""}") },
                                onClick = { vm.setExportQuality(q); qualityMenu = false },
                            )
                        }
                    }
                }
                Button(onClick = vm::export, enabled = !state.exporting && state.item != null) {
                    if (state.exporting) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Color.Black)
                    else Text("Save")
                }
            }

            // Preview
            BoxWithConstraints(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(12.dp),
                contentAlignment = Alignment.Center,
            ) {
                val bmp = state.preview
                if (bmp == null) {
                    CircularProgressIndicator(color = LumenColors.Gold)
                } else {
                    val imgAspect = bmp.width.toFloat() / bmp.height
                    val boxAspect = constraints.maxWidth.toFloat() / constraints.maxHeight
                    val density = LocalDensity.current
                    val (w, h) = if (imgAspect > boxAspect) {
                        constraints.maxWidth.toFloat() to constraints.maxWidth / imgAspect
                    } else {
                        constraints.maxHeight * imgAspect to constraints.maxHeight.toFloat()
                    }
                    Box(Modifier.size(with(density) { w.toDp() }, with(density) { h.toDp() })) {
                        Image(bmp, contentDescription = "Edited photo preview", contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                        if (state.tab == EditorTab.CROP) {
                            CropOverlay(
                                crop = state.crop,
                                aspect = state.cropAspect.ratio,
                                imageAspect = imgAspect,
                                onChange = vm::setCrop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                    if (state.rendering) {
                        CircularProgressIndicator(Modifier.align(Alignment.TopEnd).size(20.dp), strokeWidth = 2.dp, color = LumenColors.Gold)
                    }
                }
            }

            TabRow(selectedTabIndex = state.tab.ordinal, containerColor = Color.Transparent, contentColor = LumenColors.Gold) {
                EditorTab.entries.forEach { t ->
                    Tab(selected = t == state.tab, onClick = { vm.setTab(t) }, text = { Text(t.name.lowercase().replaceFirstChar { it.uppercase() }) })
                }
            }

            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 340.dp)
                    .padding(12.dp),
            ) {
                when (state.tab) {
                    EditorTab.CROP -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val imgAspect = state.preview?.let { it.width.toFloat() / it.height } ?: 1f
                            CropAspect.entries.forEach { a ->
                                GlassChip(a.label, a == state.cropAspect, { vm.setCropAspect(a, imgAspect) }, overGpuGlass = false, contentDescription = "Crop ${a.label}")
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            GlassIconButton(Icons.Rounded.RotateRight, "Rotate 90 degrees", vm::rotate, overGpuGlass = false)
                            GlassIconButton(Icons.Rounded.Crop, "Reset crop", { vm.setCrop(listOf(0f, 0f, 1f, 1f)) }, overGpuGlass = false)
                            state.item?.uri?.let { uri ->
                                GlassChip("Smart Fill / Erase", false, { onOpenMagicEraser(uri) }, overGpuGlass = false)
                            }
                            Text("Drag corners or the frame to crop", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    EditorTab.FILTER -> {
                        var category by remember(state.look.filter.category) { mutableStateOf(state.look.filter.category) }
                        val presets = remember(category) { FilterPreset.byCategory(category) }
                        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                FilterCategory.entries.forEach { cat ->
                                    GlassChip(cat.label, cat == category, { category = cat }, overGpuGlass = false, contentDescription = "Category ${cat.label}")
                                }
                            }
                            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                presets.forEach { f ->
                                    StyleSwatchChip(f, f.id == state.look.filter.id, { vm.setFilter(f) })
                                }
                            }
                            PhotographicStylePad(
                                tone = state.look.adjustments.styleTone,
                                color = state.look.adjustments.styleColor,
                                accentColor = Color(state.look.filter.swatchArgb),
                                onChange = { tone, color ->
                                    vm.setAdjustments(state.look.adjustments.copy(styleTone = tone, styleColor = color))
                                },
                            )
                            if (state.look.filter.lutAsset != null) {
                                LabeledSlider("Palette", state.look.filterIntensity, vm::setIntensity, "${(state.look.filterIntensity * 100).roundToInt()}%", range = 0f..1f)
                            }
                        }
                    }
                    EditorTab.ADJUST -> {
                        val a = state.look.adjustments
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Row(Modifier.padding(bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip("iPhone Pro", false, { vm.setAdjustments(LookAdjustments.IPHONE_PRO) }, overGpuGlass = false, contentDescription = "Apply iPhone Pro preset")
                                GlassChip("Pro Video", false, { vm.setAdjustments(LookAdjustments.PRO_VIDEO) }, overGpuGlass = false, contentDescription = "Apply Pro Video preset")
                            }
                            LabeledSlider("Exposure", a.exposure, { vm.setAdjustments(a.copy(exposure = it)) }, "%+.1f EV".format(a.exposure), range = -2f..2f, onReset = { vm.setAdjustments(a.copy(exposure = 0f)) })
                            LabeledSlider("Highlights", a.highlights, { vm.setAdjustments(a.copy(highlights = it)) }, "${(a.highlights * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(highlights = 0f)) })
                            LabeledSlider("Shadows", a.shadows, { vm.setAdjustments(a.copy(shadows = it)) }, "${(a.shadows * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(shadows = 0f)) })
                            LabeledSlider("Contrast", a.contrast, { vm.setAdjustments(a.copy(contrast = it)) }, "${(a.contrast * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(contrast = 0f)) })
                            LabeledSlider("Vibrance", a.vibrance, { vm.setAdjustments(a.copy(vibrance = it)) }, "${(a.vibrance * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(vibrance = 0f)) })
                            LabeledSlider("Saturation", a.saturation, { vm.setAdjustments(a.copy(saturation = it)) }, "${(a.saturation * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(saturation = 0f)) })
                            LabeledSlider("Warmth", a.warmth, { vm.setAdjustments(a.copy(warmth = it)) }, "${(a.warmth * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(warmth = 0f)) })
                            LabeledSlider("Tint", a.tint, { vm.setAdjustments(a.copy(tint = it)) }, "${(a.tint * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(tint = 0f)) })
                            LabeledSlider("Shadow tint", a.shadowTint, { vm.setAdjustments(a.copy(shadowTint = it)) }, "${(a.shadowTint * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(shadowTint = 0f)) })
                            LabeledSlider("Highlight tint", a.highlightTint, { vm.setAdjustments(a.copy(highlightTint = it)) }, "${(a.highlightTint * 100).roundToInt()}", onReset = { vm.setAdjustments(a.copy(highlightTint = 0f)) })
                            LabeledSlider("Fade", a.fade, { vm.setAdjustments(a.copy(fade = it)) }, "${(a.fade * 100).roundToInt()}", range = 0f..1f, onReset = { vm.setAdjustments(a.copy(fade = 0f)) })
                            LabeledSlider("Vignette", a.vignette, { vm.setAdjustments(a.copy(vignette = it)) }, "${(a.vignette * 100).roundToInt()}", range = 0f..1f, onReset = { vm.setAdjustments(a.copy(vignette = 0f)) })
                            LabeledSlider("Grain", a.grain, { vm.setAdjustments(a.copy(grain = it)) }, "${(a.grain * 100).roundToInt()}", range = 0f..1f, onReset = { vm.setAdjustments(a.copy(grain = 0f)) })
                            LabeledSlider("Sharpen", a.sharpen, { vm.setAdjustments(a.copy(sharpen = it)) }, "${(a.sharpen * 100).roundToInt()}", range = 0f..1f, onReset = { vm.setAdjustments(a.copy(sharpen = 0f)) })
                        }
                    }
                    EditorTab.CURVE -> Box(Modifier.verticalScroll(rememberScrollState())) {
                        ToneCurveEditor(state.look.curve, vm::setCurve, overGpuGlass = false)
                    }
                }
            }
        }
    }

    state.error?.let { msg ->
        AlertDialog(
            onDismissRequest = vm::dismissError,
            title = { Text("Editor") },
            text = { Text(msg) },
            confirmButton = { TextButton(onClick = { vm.dismissError(); if (state.item == null) onBack() }) { Text("OK") } },
        )
    }
}

/**
 * Crop rectangle with corner handles. Coordinates are normalised to the displayed image.
 * When [aspect] is set, corner drags keep the pixel aspect ratio.
 */
@Composable
private fun CropOverlay(
    crop: List<Float>,
    aspect: Float?,
    imageAspect: Float,
    onChange: (List<Float>) -> Unit,
    modifier: Modifier = Modifier,
) {
    val current by rememberUpdatedState(crop)
    var handle by remember { mutableIntStateOf(-1) } // 0..3 corners, 4 = move
    Canvas(
        modifier
            .semantics { contentDescription = "Crop area" }
            .pointerInput(aspect, imageAspect) {
                val touch = 36.dp.toPx()
                val minSize = 0.08f
                detectDragGestures(
                    onDragStart = { o ->
                        val c = current
                        val corners = listOf(
                            Offset(c[0] * size.width, c[1] * size.height), Offset(c[2] * size.width, c[1] * size.height),
                            Offset(c[0] * size.width, c[3] * size.height), Offset(c[2] * size.width, c[3] * size.height),
                        )
                        handle = corners.indexOfFirst { (it - o).getDistance() < touch }
                        if (handle < 0 && o.x / size.width in c[0]..c[2] && o.y / size.height in c[1]..c[3]) handle = 4
                    },
                    onDragEnd = { handle = -1 },
                    onDragCancel = { handle = -1 },
                ) { change, drag ->
                    if (handle < 0) return@detectDragGestures
                    change.consume()
                    val dx = drag.x / size.width
                    val dy = drag.y / size.height
                    var (l, t, r, b) = current
                    when (handle) {
                        4 -> {
                            val w = r - l
                            val h = b - t
                            l = (l + dx).coerceIn(0f, 1f - w); t = (t + dy).coerceIn(0f, 1f - h)
                            r = l + w; b = t + h
                        }
                        0 -> { l = (l + dx).coerceIn(0f, r - minSize); t = (t + dy).coerceIn(0f, b - minSize) }
                        1 -> { r = (r + dx).coerceIn(l + minSize, 1f); t = (t + dy).coerceIn(0f, b - minSize) }
                        2 -> { l = (l + dx).coerceIn(0f, r - minSize); b = (b + dy).coerceIn(t + minSize, 1f) }
                        3 -> { r = (r + dx).coerceIn(l + minSize, 1f); b = (b + dy).coerceIn(t + minSize, 1f) }
                    }
                    if (aspect != null && handle in 0..3) {
                        // normalised height for the requested pixel aspect
                        val wantH = (r - l) * imageAspect / aspect
                        if (handle == 0 || handle == 1) t = (b - wantH).coerceAtLeast(0f) else b = (t + wantH).coerceAtMost(1f)
                        if (abs((b - t) - wantH) > 1e-3f) {
                            // hit an edge: shrink width to match
                            val w = (b - t) * aspect / imageAspect
                            if (handle == 0 || handle == 2) l = r - w else r = l + w
                        }
                    }
                    onChange(listOf(l, t, r, b))
                }
            },
    ) {
        val c = crop
        val l = c[0] * size.width
        val t = c[1] * size.height
        val r = c[2] * size.width
        val b = c[3] * size.height
        val dim = Color.Black.copy(alpha = 0.55f)
        drawRect(dim, Offset.Zero, Size(size.width, t))
        drawRect(dim, Offset(0f, b), Size(size.width, size.height - b))
        drawRect(dim, Offset(0f, t), Size(l, b - t))
        drawRect(dim, Offset(r, t), Size(size.width - r, b - t))
        drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(1.5.dp.toPx()))
        for (i in 1..2) {
            drawLine(Color.White.copy(alpha = 0.4f), Offset(l + (r - l) * i / 3f, t), Offset(l + (r - l) * i / 3f, b))
            drawLine(Color.White.copy(alpha = 0.4f), Offset(l, t + (b - t) * i / 3f), Offset(r, t + (b - t) * i / 3f))
        }
        val hl = 18.dp.toPx()
        val sw = 4.dp.toPx()
        listOf(Offset(l, t) to Offset(1f, 1f), Offset(r, t) to Offset(-1f, 1f), Offset(l, b) to Offset(1f, -1f), Offset(r, b) to Offset(-1f, -1f))
            .forEach { (p, d) ->
                drawLine(LumenColors.Gold, p, Offset(p.x + hl * d.x, p.y), sw)
                drawLine(LumenColors.Gold, p, Offset(p.x, p.y + hl * d.y), sw)
            }
    }
}
