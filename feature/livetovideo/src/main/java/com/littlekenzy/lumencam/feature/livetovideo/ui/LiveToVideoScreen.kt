package com.littlekenzy.lumencam.feature.livetovideo.ui

import android.content.Intent
import android.net.Uri
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Compare
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Loop
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.hilt.navigation.compose.hiltViewModel
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportPhase
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineSegment
import java.util.Locale

/**
 * Full Liquid Glass "Live to Video" Editor Screen (Section 7):
 *  - Top: live video preview, play/pause, scrub, loop, tabular time readout, "Hold to compare",
 *    and total-length lock pill ("Locked to 20.0 s").
 *  - Middle: horizontal proportional-width glass timeline with thumbnails, per-segment badges,
 *    reorder & trim controls, TalkBack labels & large touch targets.
 *  - Bottom: glass tab bar (Duration, Clips, Quality, Look, Audio, Export) + rich panels.
 */
@Composable
fun LiveToVideoScreen(
    onBack: () -> Unit,
    vm: LiveToVideoViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

    // Keep screen on during active export when configured
    val isExporting = state.exportState.phase in setOf(
        ExportPhase.PARSING, ExportPhase.ANALYZING, ExportPhase.PLANNING,
        ExportPhase.RENDERING, ExportPhase.AUDIO, ExportPhase.MUXING,
        ExportPhase.VERIFYING, ExportPhase.SAVING,
    )
    DisposableEffect(isExporting, state.settings.keepScreenOn) {
        val keep = isExporting && state.settings.keepScreenOn
        view.keepScreenOn = keep
        onDispose { view.keepScreenOn = false }
    }

    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) vm.addUris(uris.map { it.toString() })
    }
    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { vm.selectMusicTrack(it.toString()) }
    }

    CameraGlassTheme {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF07080B))
                .statusBarsPadding()
                .navigationBarsPadding(),
        ) {
            // Top bar: Back, Locked-to-T glass pill, Hold-to-Compare
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                GlassIconButton(
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    contentDescription = "Back",
                    onClick = onBack,
                    overGpuGlass = false,
                )

                // Total-length lock indicator pill ("Locked to 20.0 s"; tap to unlock for Natural mode)
                val durText = String.format(
                    Locale.US,
                    if (state.settings.durationLocked) "Locked to %.1f s" else "Natural · %.1f s",
                    state.plan?.actualDurationSec ?: state.settings.targetDurationSec,
                )
                Row(
                    modifier = Modifier
                        .liquidGlass(CircleShape, overGpuGlass = false)
                        .clickable { vm.toggleDurationLock() }
                        .semantics { contentDescription = "$durText. Tap to toggle duration lock." }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = if (state.settings.durationLocked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                        contentDescription = null,
                        tint = if (state.settings.durationLocked) LumenColors.Gold else Color.White,
                        modifier = Modifier.size(14.dp),
                    )
                    Text(
                        text = durText,
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        style = TextStyle(fontFeatureSettings = "tnum"),
                    )
                }

                // Hold to compare (bypasses filter / stabilization)
                Box(
                    modifier = Modifier
                        .size(42.dp)
                        .liquidGlass(CircleShape, overGpuGlass = false)
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    vm.setHoldToCompare(true)
                                    tryAwaitRelease()
                                    vm.setHoldToCompare(false)
                                },
                            )
                        }
                        .semantics { contentDescription = "Hold to compare original without filters" },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Compare,
                        contentDescription = null,
                        tint = if (state.holdToCompare) LumenColors.Gold else Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Thermal / battery guard banner
            state.thermalWarning?.let { warn ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .liquidGlass(RoundedCornerShape(14.dp), overGpuGlass = false)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(warn, color = Color(0xFFFFCC80), fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    GlassChip("Lower quality", true, vm::lowerQualityForThermal, overGpuGlass = false)
                }
            }

            state.statusBanner?.let { banner ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 2.dp)
                        .liquidGlass(RoundedCornerShape(12.dp), overGpuGlass = false)
                        .clickable { vm.dismissBanner() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(banner, color = Color.White, fontSize = 11.sp, modifier = Modifier.weight(1f))
                    Text("Dismiss", color = LumenColors.Gold, fontSize = 11.sp)
                }
            }

            // TOP: Live Video Preview Canvas
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.42f)
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color.Black),
                contentAlignment = Alignment.Center,
            ) {
                val frame = state.previewFrame
                val previewAspect = (state.outputWidth.toFloat() / state.outputHeight.coerceAtLeast(1)).coerceIn(0.4f, 2.4f)
                if (state.loading) {
                    CircularProgressIndicator(color = LumenColors.Gold)
                } else if (state.sources.isEmpty()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text("Select Live Photos or short clips", color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GlassChip("Pick Media", true, { mediaPicker.launch("*/*") }, overGpuGlass = false)
                            GlassChip("Auto Recap", false, { vm.runAutoRecap(30) }, overGpuGlass = false)
                        }
                    }
                } else if (frame != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .aspectRatio(previewAspect, matchHeightConstraintsFirst = true)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(state.settings.solidFillColorArgb)),
                        contentAlignment = Alignment.Center,
                    ) {
                        val zoom = if (state.holdToCompare) 1f else frame.kenBurnsZoom * state.settings.stabilization.cropScale
                        Image(
                            bitmap = remember(frame.primary) { frame.primary.asImageBitmap() },
                            contentDescription = "Live video preview",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .fillMaxSize()
                                .graphicsLayer {
                                    scaleX = zoom
                                    scaleY = zoom
                                },
                        )
                        if (frame.secondary != null && frame.transitionT > 0.01f) {
                            Image(
                                bitmap = remember(frame.secondary) { frame.secondary.asImageBitmap() },
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .alpha(frame.transitionT.coerceIn(0f, 1f)),
                            )
                        }
                        if (state.holdToCompare) {
                            Text(
                                "ORIGINAL",
                                color = Color.Black,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(8.dp)
                                    .background(LumenColors.Gold, CircleShape)
                                    .padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
            }

            // Transport bar: Play/Pause, Scrub Slider, Tabular Time, Loop
            val totalUs = (state.plan?.actualDurationUs ?: 0L).coerceAtLeast(1L)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassIconButton(
                    icon = if (state.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = if (state.playing) "Pause preview" else "Play preview",
                    onClick = vm::togglePlayPause,
                    overGpuGlass = false,
                )
                Slider(
                    value = (state.playheadUs.toFloat() / totalUs.toFloat()).coerceIn(0f, 1f),
                    onValueChange = vm::scrubTo,
                    modifier = Modifier.weight(1f).semantics { contentDescription = "Timeline scrubber" },
                    colors = SliderDefaults.colors(
                        thumbColor = LumenColors.Gold,
                        activeTrackColor = LumenColors.Gold,
                        inactiveTrackColor = Color.White.copy(alpha = 0.22f),
                    ),
                )
                Text(
                    text = String.format(
                        Locale.US,
                        "%.1f / %.1f s",
                        state.playheadUs / 1_000_000.0,
                        (state.plan?.actualDurationUs ?: 0L) / 1_000_000.0,
                    ),
                    color = Color.White,
                    fontSize = 12.sp,
                    style = TextStyle(fontFeatureSettings = "tnum"),
                )
                GlassIconButton(
                    icon = Icons.Rounded.Loop,
                    contentDescription = "Loop preview",
                    onClick = vm::toggleLoopPreview,
                    active = state.loopPreview,
                    overGpuGlass = false,
                )
            }

            // MIDDLE: Proportional Horizontal Glass Timeline Strip
            val segments = state.plan?.segments.orEmpty()
            if (segments.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp)
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    segments.forEach { seg ->
                        TimelineSegmentCard(
                            seg = seg,
                            thumbnail = state.thumbnails[seg.source.id],
                            selected = state.selectedSegmentIndex == seg.index,
                            onClick = {
                                vm.selectSegment(if (state.selectedSegmentIndex == seg.index) null else seg.index)
                                vm.setTab(EditorTab.CLIPS)
                            },
                        )
                    }
                }
            }

            // BOTTOM: Glass Panel with Active Tab Content + Tab Bar
            GlassPanel(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(0.50f)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                cornerRadius = 24.dp,
                overGpuGlass = false,
            ) {
                Column(Modifier.fillMaxSize()) {
                    // Tab bar: Duration, Clips, Quality, Look, Audio, Export
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        EditorTab.entries.forEach { tab ->
                            GlassChip(
                                text = tab.label,
                                selected = state.activeTab == tab,
                                onClick = { vm.setTab(tab) },
                                overGpuGlass = false,
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when (state.activeTab) {
                            EditorTab.DURATION -> DurationPanel(state = state, vm = vm)
                            EditorTab.CLIPS -> ClipsPanel(
                                state = state,
                                vm = vm,
                                onAddMoreClips = { mediaPicker.launch("*/*") },
                            )
                            EditorTab.QUALITY -> QualityPanel(state = state, vm = vm)
                            EditorTab.LOOK -> LookPanel(state = state, vm = vm)
                            EditorTab.AUDIO -> AudioPanel(
                                state = state,
                                vm = vm,
                                onPickMusic = { musicPicker.launch("audio/*") },
                            )
                            EditorTab.EXPORT -> ExportPanel(
                                state = state,
                                vm = vm,
                                onShareUri = { uriStr ->
                                    val share = Intent(Intent.ACTION_SEND).apply {
                                        type = "video/mp4"
                                        putExtra(Intent.EXTRA_STREAM, Uri.parse(uriStr))
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(share, "Share Live Video"))
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    // Unsupported non-Live file prompt (Section 11)
    state.unsupportedPrompt?.let { prompt ->
        AlertDialog(
            onDismissRequest = vm::dismissStillFallback,
            title = { Text(prompt.displayName) },
            text = { Text(prompt.reason) },
            confirmButton = {
                TextButton(onClick = vm::acceptStillFallback) { Text("Add as still clip") }
            },
            dismissButton = {
                TextButton(onClick = vm::dismissStillFallback) { Text("Skip") }
            },
        )
    }
}

@Composable
private fun TimelineSegmentCard(
    seg: TimelineSegment,
    thumbnail: android.graphics.Bitmap?,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val widthDp = (seg.outputDurationSec * 36.0).coerceIn(72.0, 220.0).dp
    val talkBack = String.format(
        Locale.US,
        "Clip %d, %.1f seconds, %s",
        seg.index + 1,
        seg.outputDurationSec,
        seg.label,
    )
    Box(
        modifier = Modifier
            .width(widthDp)
            .fillMaxHeight()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xFF1A1D24))
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) LumenColors.Gold else Color.White.copy(alpha = 0.22f),
                shape = RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .semantics { contentDescription = talkBack },
    ) {
        if (thumbnail != null) {
            Image(
                bitmap = remember(thumbnail) { thumbnail.asImageBitmap() },
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(0.85f),
            )
        }
        // Clip number + duration badge
        Text(
            text = String.format(Locale.US, "#%d · %.1fs", seg.index + 1, seg.outputDurationSec),
            color = Color.White,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.62f), RoundedCornerShape(6.dp))
                .padding(horizontal = 5.dp, vertical = 1.dp),
        )
        // Per-segment timing label ("1.0x", "0.5x slow", "hold 0.8 s", "loop", "trimmed")
        Text(
            text = seg.label,
            color = LumenColors.Gold,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(4.dp)
                .background(Color.Black.copy(alpha = 0.70f), RoundedCornerShape(6.dp))
                .padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}
