package com.littlekenzy.lumencam.feature.livetovideo.ui

import android.content.Intent
import android.graphics.Matrix
import android.net.Uri
import android.view.TextureView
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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.viewinterop.AndroidView
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.media3.common.MediaItem as ExoMediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import coil.compose.AsyncImage
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import com.littlekenzy.lumencam.feature.livetovideo.domain.AudioMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportPhase
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineSegment
import java.io.File
import java.util.Locale
import kotlin.math.abs

/**
 * Full Liquid Glass "Live to Video" Editor Screen (Section 7):
 *  - Top: hardware-accelerated live moving video preview (ExoPlayer TextureView for Live Photos &
 *    videos + smooth Ken Burns for still clips), play/pause, scrub, loop, tabular time readout,
 *    "Hold to compare", and total-length lock pill ("Locked to 20.0 s").
 *  - Middle: horizontal proportional-width glass timeline with thumbnails, per-segment badges,
 *    "+ Add" chip, reorder & trim controls, TalkBack labels & large touch targets.
 *  - Bottom: glass tab bar (Duration, Clips, Quality, Look, Audio, Export) + rich panels.
 *  - Built-in Multi-Select Live Photo & Video Library Picker modal so users can select many
 *    Live Photos & clips at once to fill 15 s / 30 s / 60 s effortlessly.
 */
@Composable
fun LiveToVideoScreen(
    onBack: () -> Unit,
    vm: LiveToVideoViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current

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

    val deviceFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isNotEmpty()) vm.addUris(uris.map { it.toString() }, allowStillFallback = true)
    }
    val musicPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let { vm.selectMusicTrack(it.toString()) }
    }

    CameraGlassTheme {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xFF07080B)),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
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

                // TOP: Live Hardware Video Preview Canvas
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
                            Text("Select Live Photos or videos", color = Color.White.copy(alpha = 0.85f), fontSize = 14.sp)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                GlassChip("Pick Live Photos", true, vm::openLibraryPicker, overGpuGlass = false)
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
                            val videoPath = frame.activeVideoPath
                            val showVideoLayer = videoPath != null && !frame.inStillHold

                            // High-res Photo / Key-frame layer (always crisp for regular Photos AND Live Photo still-holds!)
                            if (frame.activeStillUri != null && frame.inStillHold) {
                                AsyncImage(
                                    model = frame.activeStillUri,
                                    contentDescription = "Photo preview",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer {
                                            scaleX = zoom
                                            scaleY = zoom
                                        },
                                )
                            } else {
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
                            }

                            // Single reused hardware ExoPlayer TextureView — plays forward smoothly at 1.0x,
                            // pauses cleanly during the shutter-photo freeze ("cekrek -> diem dulu"),
                            // and NEVER loops back-and-forth like an IG Boomerang!
                            LiveSegmentVideoPreview(
                                videoPath = videoPath,
                                visible = showVideoLayer,
                                playing = state.playing && showVideoLayer,
                                loopVideo = frame.activeLoopClip,
                                scrubToken = state.scrubToken,
                                sourceTimeMs = frame.activeSourceTimeMs,
                                speed = frame.activeSpeed,
                                muted = frame.activeMuted || state.settings.audioMode == AudioMode.MUTE,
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

                // MIDDLE: Proportional Horizontal Glass Timeline Strip + Quick "+ Add" button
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
                            val isPlayingThis = state.previewFrame?.activeSegmentIndex == seg.index
                            TimelineSegmentCard(
                                seg = seg,
                                thumbnail = state.thumbnails[seg.source.id],
                                selected = state.selectedSegmentIndex == seg.index,
                                activePlayback = isPlayingThis,
                                onClick = {
                                    vm.selectSegment(if (state.selectedSegmentIndex == seg.index) null else seg.index)
                                    vm.setTab(EditorTab.CLIPS)
                                },
                            )
                        }
                        // Quick "+" card right at the end of timeline to stack more Live Photos!
                        Box(
                            modifier = Modifier
                                .width(58.dp)
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(12.dp))
                                .liquidGlass(RoundedCornerShape(12.dp), overGpuGlass = false)
                                .clickable(onClick = vm::openLibraryPicker)
                                .semantics { contentDescription = "Add more Live Photos or videos" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Rounded.Add, contentDescription = null, tint = LumenColors.Gold, modifier = Modifier.size(22.dp))
                                Text("Add", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                            }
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
                                    onAddMoreClips = vm::openLibraryPicker,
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

            // Built-in Multi-Select Live Photo & Video Picker overlay
            if (state.showLibraryPicker) {
                LivePhotoLibraryPickerOverlay(
                    items = state.galleryItems,
                    onConfirm = { picked -> vm.addGalleryMediaItems(picked) },
                    onPickDeviceFiles = {
                        vm.closeLibraryPicker()
                        deviceFilePicker.launch("*/*")
                    },
                    onDismiss = vm::closeLibraryPicker,
                )
            }
        }
    }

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

/**
 * Single reused hardware-accelerated ExoPlayer TextureView for buttery 30/60 fps Live Photo
 * preview playback.
 *
 * CRITICAL: Never calls `seekTo` on the 33 ms playhead timer during normal playback (which would
 * flush MediaCodec and cause slow-mo stutter). Only seeks when the clip changes, the user scrubs
 * (`scrubToken` increments), or while paused.
 */
@Composable
private fun LiveSegmentVideoPreview(
    videoPath: String?,
    visible: Boolean,
    playing: Boolean,
    loopVideo: Boolean,
    scrubToken: Int,
    sourceTimeMs: Long,
    speed: Float,
    muted: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var textureView by remember { mutableStateOf<TextureView?>(null) }
    var videoW by remember { mutableIntStateOf(0) }
    var videoH by remember { mutableIntStateOf(0) }
    var hasFirstFrame by remember { mutableStateOf(false) }
    var loadedPath by remember { mutableStateOf<String?>(null) }

    val player = remember {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }

    DisposableEffect(player) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                hasFirstFrame = true
            }
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoW = videoSize.width
                    videoH = videoSize.height
                    textureView?.let { applyCenterCropMatrix(it, videoW, videoH) }
                }
            }
        }
        player.addListener(listener)
        onDispose {
            player.removeListener(listener)
            player.clearVideoTextureView(textureView)
            player.release()
        }
    }

    // Swap media ONLY when switching to a different video clip
    LaunchedEffect(player, videoPath) {
        if (videoPath == null) {
            player.playWhenReady = false
            loadedPath = null
            hasFirstFrame = false
        } else if (videoPath != loadedPath) {
            loadedPath = videoPath
            hasFirstFrame = false
            player.setMediaItem(ExoMediaItem.fromUri(Uri.fromFile(File(videoPath))))
            player.seekTo(sourceTimeMs.coerceAtLeast(0L))
            player.prepare()
            player.playWhenReady = playing
        }
    }

    // Update speed/volume/repeat/play state without interrupting decoder buffer
    LaunchedEffect(player, playing, loopVideo, speed, muted) {
        player.repeatMode = if (loopVideo) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.volume = if (muted) 0f else 1f
        player.playbackParameters = PlaybackParameters(speed.coerceIn(0.25f, 4f))
        player.playWhenReady = playing && videoPath != null
    }

    // Seek ONLY when user explicitly scrubs or timeline loops back (NEVER during normal playback!)
    LaunchedEffect(player, scrubToken) {
        if (scrubToken > 0 && videoPath != null) {
            player.seekTo(sourceTimeMs.coerceAtLeast(0L))
        }
    }

    AndroidView(
        modifier = modifier.alpha(if (visible && hasFirstFrame) 1f else 0f),
        factory = { ctx ->
            TextureView(ctx).apply {
                isOpaque = false
                textureView = this
                player.setVideoTextureView(this)
                addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    if (videoW > 0 && videoH > 0) applyCenterCropMatrix(v as TextureView, videoW, videoH)
                }
            }
        },
        update = { tv ->
            textureView = tv
            player.setVideoTextureView(tv)
            if (videoW > 0 && videoH > 0) applyCenterCropMatrix(tv, videoW, videoH)
        },
    )
}

private fun applyCenterCropMatrix(tv: TextureView, videoW: Int, videoH: Int) {
    val viewW = tv.width.toFloat()
    val viewH = tv.height.toFloat()
    if (viewW <= 0f || viewH <= 0f || videoW <= 0 || videoH <= 0) return
    val viewAspect = viewW / viewH
    val videoAspect = videoW.toFloat() / videoH.toFloat()
    var sx = 1f
    var sy = 1f
    if (videoAspect > viewAspect) {
        sx = videoAspect / viewAspect
    } else {
        sy = viewAspect / videoAspect
    }
    val m = Matrix()
    m.setScale(sx, sy, viewW / 2f, viewH / 2f)
    tv.setTransform(m)
}

@Composable
private fun LivePhotoLibraryPickerOverlay(
    items: List<MediaItem>,
    onConfirm: (List<MediaItem>) -> Unit,
    onPickDeviceFiles: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Default to All (0) so BOTH Live Photos, regular Photos, and Videos are immediately visible!
    var filter by remember { mutableIntStateOf(0) } // 0=All, 1=Live, 2=Photos, 3=Videos
    val selectedOrder = remember { mutableStateListOf<Long>() }

    val filtered = remember(items, filter) {
        val usable = items.filterNot { it.mimeType.contains("dng", true) }
        when (filter) {
            1 -> usable.filter { it.isLive }
            2 -> usable.filter { it.type == MediaType.PHOTO && !it.isLive }
            3 -> usable.filter { it.type == MediaType.VIDEO }
            else -> usable
        }
    }

    val estRawSec = selectedOrder.sumOf { id ->
        val item = items.firstOrNull { it.id == id }
        when {
            item == null -> 0.0
            item.type == MediaType.VIDEO && item.durationMs > 0L -> item.durationMs / 1000.0
            else -> 3.0
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xEE08090D))
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        Column(Modifier.fillMaxSize().padding(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                GlassIconButton(Icons.Rounded.Close, "Close picker", onDismiss, overGpuGlass = false)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("Pick Live Photos & Videos", color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (selectedOrder.isEmpty()) "Tap as many clips as you want"
                        else String.format(Locale.US, "%d selected · ~%.0f s raw", selectedOrder.size, estRawSec),
                        color = LumenColors.Gold,
                        fontSize = 11.sp,
                    )
                }
                GlassChip("Device files", false, onPickDeviceFiles, overGpuGlass = false)
            }

            Spacer(Modifier.height(10.dp))

            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val usableCount = items.count { !it.mimeType.contains("dng", true) }
                val liveCount = items.count { it.isLive }
                val photoCount = items.count { it.type == MediaType.PHOTO && !it.isLive && !it.mimeType.contains("dng", true) }
                val vidCount = items.count { it.type == MediaType.VIDEO }
                GlassChip("All ($usableCount)", filter == 0, { filter = 0 }, overGpuGlass = false)
                GlassChip("Live ($liveCount)", filter == 1, { filter = 1 }, overGpuGlass = false)
                GlassChip("Photos ($photoCount)", filter == 2, { filter = 2 }, overGpuGlass = false)
                GlassChip("Videos ($vidCount)", filter == 3, { filter = 3 }, overGpuGlass = false)
                if (filtered.isNotEmpty()) {
                    GlassChip(
                        text = if (selectedOrder.size == filtered.size) "Clear" else "Select all",
                        selected = false,
                        onClick = {
                            if (selectedOrder.size == filtered.size) {
                                selectedOrder.clear()
                            } else {
                                selectedOrder.clear()
                                filtered.take(30).forEach { selectedOrder.add(it.id) }
                            }
                        },
                        overGpuGlass = false,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            if (filtered.isEmpty()) {
                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (filter == 0) "No Live Photos in Lumen Cam album yet" else "No items in this filter",
                            color = Color.White.copy(alpha = 0.72f),
                            fontSize = 13.sp,
                        )
                        GlassChip("Pick from Device Files", true, onPickDeviceFiles, overGpuGlass = false)
                    }
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(104.dp),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                ) {
                    items(filtered, key = { it.id }) { item ->
                        val orderIdx = selectedOrder.indexOf(item.id)
                        val isPicked = orderIdx >= 0
                        Box(
                            modifier = Modifier
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .border(
                                    width = if (isPicked) 2.5.dp else 0.dp,
                                    color = if (isPicked) LumenColors.Gold else Color.Transparent,
                                    shape = RoundedCornerShape(8.dp),
                                )
                                .clickable {
                                    if (isPicked) selectedOrder.remove(item.id) else selectedOrder.add(item.id)
                                },
                        ) {
                            AsyncImage(
                                model = item.uri,
                                contentDescription = item.displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            if (item.isLive) {
                                Text(
                                    "LIVE",
                                    color = Color.Black,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(4.dp)
                                        .background(LumenColors.Gold, RoundedCornerShape(4.dp))
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            } else if (item.type == MediaType.VIDEO) {
                                val sec = (item.durationMs / 1000L).coerceAtLeast(1L)
                                Text(
                                    "${sec}s",
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(4.dp)
                                        .background(Color.Black.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            } else {
                                Text(
                                    "PHOTO",
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier
                                        .align(Alignment.BottomStart)
                                        .padding(4.dp)
                                        .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(4.dp))
                                        .padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                            if (isPicked) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(5.dp)
                                        .size(22.dp)
                                        .background(LumenColors.Gold, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("${orderIdx + 1}", color = Color.Black, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassChip(
                    text = if (selectedOrder.isEmpty()) "Select clips above" else "Add ${selectedOrder.size} Clips to Timeline",
                    selected = selectedOrder.isNotEmpty(),
                    onClick = {
                        val picked = selectedOrder.mapNotNull { id -> items.firstOrNull { it.id == id } }
                        if (picked.isNotEmpty()) onConfirm(picked)
                    },
                    overGpuGlass = false,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun TimelineSegmentCard(
    seg: TimelineSegment,
    thumbnail: android.graphics.Bitmap?,
    selected: Boolean,
    activePlayback: Boolean,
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
                width = if (selected || activePlayback) 2.dp else 1.dp,
                color = when {
                    selected -> LumenColors.Gold
                    activePlayback -> Color.White
                    else -> Color.White.copy(alpha = 0.22f)
                },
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
                modifier = Modifier.fillMaxSize().alpha(0.88f),
            )
        } else {
            AsyncImage(
                model = seg.source.stillUri ?: seg.source.sourceUri,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().alpha(0.88f),
            )
        }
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
