package com.littlekenzy.lumencam.ui.gallery

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale
import com.littlekenzy.lumencam.designsystem.components.Badge
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import java.text.DateFormat
import java.util.Date

/** Full-screen pager: zoomable photos, Live Photo motion on long-press, video playback. */
@Composable
fun MediaViewerScreen(
    mediaId: Long,
    onBack: () -> Unit,
    onEdit: (MediaItem) -> Unit,
    onErase: (MediaItem) -> Unit = {},
    onExportAsVideo: (MediaItem, Double?) -> Unit = { _, _ -> },
    vm: GalleryViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val items = state.items
    val context = LocalContext.current
    if (state.loading) return
    if (items.isEmpty()) {
        LaunchedEffect(Unit) { onBack() }
        return
    }
    val start = items.indexOfFirst { it.id == mediaId }.coerceAtLeast(0)
    val pager = rememberPagerState(initialPage = start) { items.size }
    var chromeVisible by remember { mutableStateOf(true) }
    var playingLive by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    var showVideoMenu by remember { mutableStateOf(false) }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }
    LaunchedEffect(Unit) { vm.deleteRequests.collect { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) } }
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val current = items.getOrNull(pager.currentPage.coerceIn(0, items.lastIndex))

    CameraGlassTheme {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(
                state = pager,
                userScrollEnabled = !playingLive,
                modifier = Modifier.fillMaxSize(),
                key = { items[it].id },
            ) { page ->
                val item = items[page]
                when (item.type) {
                    MediaType.VIDEO -> VideoPlayer(item.uri, Modifier.fillMaxSize(), autoPlay = page == pager.currentPage)
                    MediaType.PHOTO -> ZoomablePhoto(
                        item = item,
                        isCurrentPage = page == pager.currentPage,
                        onTap = { chromeVisible = !chromeVisible },
                        onLivePlayingChanged = { if (page == pager.currentPage) playingLive = it },
                    )
                }
            }

            if (chromeVisible && current != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = insets.calculateTopPadding() + 8.dp, start = 12.dp, end = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back", onBack, overGpuGlass = false)
                    Spacer(Modifier.weight(1f))
                    if (current.isLive) {
                        Badge(
                            text = if (playingLive) "LIVE" else "LIVE · hold to play",
                            modifier = Modifier.padding(end = 6.dp),
                            color = if (playingLive) LumenColors.Gold else Color.Black.copy(alpha = 0.55f),
                            textColor = if (playingLive) Color.Black else Color.White,
                        )
                    }
                    if (current.isRaw) Badge("RAW", color = LumenColors.Gold, textColor = Color.Black)
                }
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = insets.calculateBottomPadding() + 16.dp)
                        .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.03f)
                        .liquidGlass(RoundedCornerShape(28.dp), rimWidth = 1.25.dp)
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassIconButton(Icons.Rounded.Share, "Share", { shareMedia(context, listOf(current)) }, overGpuGlass = false)
                    if (current.type == MediaType.PHOTO && !current.mimeType.contains("dng")) {
                        GlassIconButton(Icons.Rounded.AutoFixHigh, "Erase", { onErase(current) }, overGpuGlass = false)
                        GlassIconButton(Icons.Rounded.Edit, "Edit", { onEdit(current) }, overGpuGlass = false)
                    }
                    if (current.isLive || (current.type == MediaType.VIDEO && current.durationMs in 1L..15_000L)) {
                        Box {
                            GlassIconButton(Icons.Rounded.MovieCreation, "Export as Video", { showVideoMenu = true }, overGpuGlass = false)
                            DropdownMenu(expanded = showVideoMenu, onDismissRequest = { showVideoMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("Export as Video (Editor)") },
                                    onClick = { showVideoMenu = false; onExportAsVideo(current, null) },
                                )
                                DropdownMenuItem(
                                    text = { Text("Quick 3 s loop") },
                                    onClick = { showVideoMenu = false; onExportAsVideo(current, 3.0) },
                                )
                                DropdownMenuItem(
                                    text = { Text("Quick 5 s loop") },
                                    onClick = { showVideoMenu = false; onExportAsVideo(current, 5.0) },
                                )
                                DropdownMenuItem(
                                    text = { Text("Quick 10 s loop") },
                                    onClick = { showVideoMenu = false; onExportAsVideo(current, 10.0) },
                                )
                            }
                        }
                    }
                    GlassIconButton(Icons.Rounded.Info, "Details", { showInfo = true }, overGpuGlass = false)
                    GlassIconButton(Icons.Rounded.Delete, "Delete", { confirmDelete = true }, overGpuGlass = false)
                }
            }
        }
    }

    if (confirmDelete && current != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete this ${if (current.type == MediaType.VIDEO) "video" else "photo"}?") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; vm.delete(listOf(current)) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
    if (showInfo && current != null) {
        AlertDialog(
            onDismissRequest = { showInfo = false },
            title = { Text(current.displayName) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(DateFormat.getDateTimeInstance().format(Date(current.dateTakenMs)))
                    if (current.width > 0) Text("${current.width} × ${current.height}")
                    Text("%.1f MB · %s".format(current.sizeBytes / 1_048_576f, current.mimeType))
                    if (current.type == MediaType.VIDEO) Text("Duration ${formatDuration(current.durationMs)}")
                    if (current.rawCompanionUri != null) Text("RAW (DNG) companion saved")
                    if (current.isLive) Text("Motion Photo (embedded video)")
                }
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("OK") } },
        )
    }
}

@Composable
private fun ZoomablePhoto(
    item: MediaItem,
    isCurrentPage: Boolean,
    onTap: () -> Unit,
    onLivePlayingChanged: (Boolean) -> Unit,
) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
    var playLive by remember(item.id) { mutableStateOf(false) }
    val currentItem by rememberUpdatedState(item)
    val currentOnTap by rememberUpdatedState(onTap)
    val currentOnLiveChanged by rememberUpdatedState(onLivePlayingChanged)
    val haptics = LocalHapticFeedback.current
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale > 1f) offset + pan else Offset.Zero
    }
    LaunchedEffect(isCurrentPage) {
        if (!isCurrentPage && playLive) playLive = false
    }
    LaunchedEffect(playLive) { currentOnLiveChanged(playLive) }

    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(item.id) {
                val holdSlop = 28.dp.toPx()
                val tapSlop = viewConfiguration.touchSlop
                var lastTapTime = 0L
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    val downTime = System.currentTimeMillis()
                    var moved = 0f
                    var multi = false

                    val endedEarly = withTimeoutOrNull(240L) {
                        while (true) {
                            val event = awaitPointerEvent()
                            if (event.changes.size >= 2) {
                                multi = true
                                return@withTimeoutOrNull true
                            }
                            val c = event.changes.firstOrNull() ?: return@withTimeoutOrNull true
                            moved = maxOf(moved, (c.position - downPos).getDistance())
                            if (!c.pressed) return@withTimeoutOrNull true
                            if (moved > holdSlop) return@withTimeoutOrNull true
                        }
                    }

                    if (endedEarly == null && !multi && moved <= holdSlop && scale <= 1.05f && currentItem.isLive) {
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        playLive = true
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) break
                            }
                        } finally {
                            playLive = false
                        }
                    } else if (!multi && moved <= tapSlop && System.currentTimeMillis() - downTime < 240L) {
                        val now = System.currentTimeMillis()
                        if (now - lastTapTime < 280L) {
                            lastTapTime = 0L
                            if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                        } else {
                            lastTapTime = now
                            currentOnTap()
                        }
                    }
                }
            }
            .transformable(transform, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        val viewerContext = LocalContext.current
        // Decode up to 4096px native resolution instead of screen viewport size (~1080px) so
        // zooming 2.5x-6x onto small text/numbers stays crisp instead of stretching a thumbnail.
        val fullResRequest = remember(item.uri) {
            ImageRequest.Builder(viewerContext)
                .data(item.uri)
                .size(4096, 4096)
                .scale(Scale.FIT)
                .precision(Precision.INEXACT)
                .crossfade(false)
                .build()
        }
        AsyncImage(
            model = fullResRequest,
            contentDescription = item.displayName,
            contentScale = ContentScale.Fit,
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
        if (item.isLive && (isCurrentPage || playLive)) {
            LivePhotoOverlay(
                item = item,
                playing = playLive,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = offset.x
                        translationY = offset.y
                    },
            )
        }
        if (item.mimeType.contains("dng")) {
            Text(
                "RAW preview (embedded rendering may vary by device)",
                style = MaterialTheme.typography.bodySmall,
                color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp),
            )
        }
    }
}
