package com.littlekenzy.lumencam.ui.gallery

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.littlekenzy.lumencam.designsystem.components.Badge
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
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
    var confirmDelete by remember { mutableStateOf(false) }
    var showInfo by remember { mutableStateOf(false) }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }
    LaunchedEffect(Unit) { vm.deleteRequests.collect { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) } }
    val insets = WindowInsets.safeDrawing.asPaddingValues()
    val current = items.getOrNull(pager.currentPage.coerceIn(0, items.lastIndex))

    CameraGlassTheme {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize(), key = { items[it].id }) { page ->
                val item = items[page]
                when (item.type) {
                    MediaType.VIDEO -> VideoPlayer(item.uri, Modifier.fillMaxSize(), autoPlay = page == pager.currentPage)
                    MediaType.PHOTO -> ZoomablePhoto(item, onTap = { chromeVisible = !chromeVisible })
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
                    if (current.isLive) Badge("LIVE · hold to play", Modifier.padding(end = 6.dp))
                    if (current.isRaw) Badge("RAW", color = LumenColors.Gold, textColor = Color.Black)
                }
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = insets.calculateBottomPadding() + 16.dp)
                        .liquidGlass(RoundedCornerShape(28.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassIconButton(Icons.Rounded.Share, "Share", { shareMedia(context, listOf(current)) }, overGpuGlass = false)
                    if (current.type == MediaType.PHOTO && !current.mimeType.contains("dng")) {
                        GlassIconButton(Icons.Rounded.Edit, "Edit", { onEdit(current) }, overGpuGlass = false)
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
                    if (current.isLive) Text("Live Photo motion clip attached")
                }
            },
            confirmButton = { TextButton(onClick = { showInfo = false }) { Text("OK") } },
        )
    }
}

@Composable
private fun ZoomablePhoto(item: MediaItem, onTap: () -> Unit) {
    var scale by remember(item.id) { mutableFloatStateOf(1f) }
    var offset by remember(item.id) { mutableStateOf(Offset.Zero) }
    var playLive by remember(item.id) { mutableStateOf(false) }
    val transform = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 6f)
        offset = if (scale > 1f) offset + pan else Offset.Zero
    }
    Box(
        Modifier
            .fillMaxSize()
            .pointerInput(item.id) {
                detectTapGestures(
                    onTap = { onTap() },
                    onDoubleTap = {
                        if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f
                    },
                    onPress = {
                        if (item.isLive) {
                            val released = kotlinx.coroutines.withTimeoutOrNull(300) { tryAwaitRelease() }
                            if (released == null) {
                                playLive = true
                                tryAwaitRelease()
                                playLive = false
                            }
                        }
                    },
                )
            }
            .transformable(transform, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = item.uri,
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
        val liveUri = item.liveVideoUri
        if (playLive && liveUri != null) {
            VideoPlayer(liveUri, Modifier.fillMaxSize(), live = true)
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
