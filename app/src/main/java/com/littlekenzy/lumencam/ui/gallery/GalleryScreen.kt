package com.littlekenzy.lumencam.ui.gallery

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayCircle
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.littlekenzy.lumencam.designsystem.components.Badge
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import com.littlekenzy.lumencam.ui.permissions.Permissions

/**
 * Built-in gallery for the "Lumen Cam" album: adaptive grid, LIVE / RAW / video badges,
 * long-press a Live Photo to play its motion inline, select mode for share/delete.
 */
@Composable
fun GalleryScreen(
    onBack: () -> Unit,
    onOpen: (MediaItem) -> Unit,
    onMakeVideo: (List<MediaItem>) -> Unit = {},
    onOpenLiveToVideo: () -> Unit = {},
    vm: GalleryViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val selection by vm.selection.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var confirmDelete by remember { mutableStateOf(false) }
    var hasReadAccess by remember { mutableStateOf(Permissions.allGranted(context, Permissions.READ_MEDIA)) }
    val readLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasReadAccess = Permissions.allGranted(context, Permissions.READ_MEDIA)
    }
    val deleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { }
    LaunchedEffect(Unit) {
        vm.deleteRequests.collect { deleteLauncher.launch(IntentSenderRequest.Builder(it).build()) }
    }
    val selecting = selection.isNotEmpty()
    val insets = WindowInsets.safeDrawing.asPaddingValues()

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (!state.loading && state.items.isEmpty()) {
            EmptyGallery(
                showPermissionHint = !hasReadAccess,
                onGrant = { readLauncher.launch(Permissions.READ_MEDIA) },
                modifier = Modifier.align(Alignment.Center),
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(112.dp),
            contentPadding = PaddingValues(
                start = 2.dp, end = 2.dp,
                top = insets.calculateTopPadding() + 68.dp,
                bottom = insets.calculateBottomPadding() + 16.dp,
            ),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            items(state.items, key = { it.id }) { item ->
                GalleryCell(
                    item = item,
                    selected = item.id in selection,
                    selecting = selecting,
                    onClick = { if (selecting) vm.toggleSelection(item.id) else onOpen(item) },
                    onSelect = { vm.toggleSelection(item.id) },
                )
            }
        }

        // Glass top bar
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = insets.calculateTopPadding() + 8.dp, start = 12.dp, end = 12.dp)
                .liquidGlass(RoundedCornerShape(24.dp))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selecting) {
                GlassIconButton(Icons.Rounded.Close, "Cancel selection", vm::clearSelection, overGpuGlass = false, tint = MaterialTheme.colorScheme.onSurface)
                Text("${selection.size} selected", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                Spacer(Modifier.weight(1f))
                GlassIconButton(Icons.Rounded.MovieCreation, "Make Video", {
                    val ordered = selection.mapNotNull { id -> state.items.firstOrNull { it.id == id } }
                    if (ordered.isNotEmpty()) {
                        vm.clearSelection()
                        onMakeVideo(ordered)
                    }
                }, overGpuGlass = false, tint = MaterialTheme.colorScheme.onSurface)
                GlassIconButton(Icons.Rounded.Share, "Share selected", {
                    shareMedia(context, state.items.filter { it.id in selection })
                }, overGpuGlass = false, tint = MaterialTheme.colorScheme.onSurface)
                GlassIconButton(Icons.Rounded.Delete, "Delete selected", { confirmDelete = true }, overGpuGlass = false, tint = MaterialTheme.colorScheme.onSurface)
            } else {
                GlassIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "Back to camera", onBack, overGpuGlass = false, tint = MaterialTheme.colorScheme.onSurface)
                Column(Modifier.weight(1f)) {
                    Text("Lumen Cam", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
                    Text("${state.items.size} items · long-press Live to play", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (state.items.isNotEmpty()) {
                    GlassChip(
                        text = "Select",
                        selected = false,
                        onClick = { state.items.firstOrNull()?.let { vm.toggleSelection(it.id) } },
                        overGpuGlass = false,
                    )
                }
                GlassChip(text = "Make Video", selected = true, onClick = onOpenLiveToVideo, overGpuGlass = false)
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete ${selection.size} items?") },
            text = { Text("RAW and Live Photo companions are deleted too.") },
            confirmButton = { TextButton(onClick = { confirmDelete = false; vm.deleteSelected() }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun GalleryCell(
    item: MediaItem,
    selected: Boolean,
    selecting: Boolean,
    onClick: () -> Unit,
    onSelect: () -> Unit,
) {
    var playingLive by remember(item.id) { mutableStateOf(false) }
    val currentItem by rememberUpdatedState(item)
    val currentSelecting by rememberUpdatedState(selecting)
    val currentOnClick by rememberUpdatedState(onClick)
    val currentOnSelect by rememberUpdatedState(onSelect)
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .aspectRatio(1f)
            .clip(RoundedCornerShape(4.dp))
            .background(Color(0xFF1A1C20))
            .semantics {
                contentDescription = buildString {
                    append(if (item.type == MediaType.VIDEO) "Video" else "Photo")
                    if (item.isLive) append(", Live Photo")
                    if (item.isRaw) append(", RAW")
                }
                stateDescription = if (selected) "Selected" else ""
            }
            .pointerInput(item.id) {
                val holdSlop = 24.dp.toPx()
                val tapSlop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val downPos = down.position
                    val downTime = System.currentTimeMillis()
                    var moved = 0f

                    val endedEarly = withTimeoutOrNull(240L) {
                        while (true) {
                            val event = awaitPointerEvent()
                            val c = event.changes.firstOrNull() ?: return@withTimeoutOrNull true
                            moved = maxOf(moved, (c.position - downPos).getDistance())
                            if (!c.pressed || moved > holdSlop) return@withTimeoutOrNull true
                        }
                    }

                    if (endedEarly == null && moved <= holdSlop) {
                        if (currentItem.isLive && !currentSelecting) {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            playingLive = true
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.none { it.pressed }) break
                                }
                            } finally {
                                playingLive = false
                            }
                        } else {
                            // Non-live item (or already selecting): long-press selects.
                            val lifted = withTimeoutOrNull(200L) {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val c = event.changes.firstOrNull() ?: return@withTimeoutOrNull true
                                    moved = maxOf(moved, (c.position - downPos).getDistance())
                                    if (!c.pressed || moved > holdSlop) return@withTimeoutOrNull true
                                }
                            }
                            if (lifted == null && moved <= holdSlop) {
                                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                currentOnSelect()
                                while (true) {
                                    val event = awaitPointerEvent()
                                    event.changes.forEach { it.consume() }
                                    if (event.changes.none { it.pressed }) break
                                }
                            }
                        }
                    } else if (moved <= tapSlop && System.currentTimeMillis() - downTime < 240L) {
                        currentOnClick()
                    }
                }
            },
    ) {
        AsyncImage(
            model = item.uri,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        if (playingLive && item.isLive) {
            LivePhotoOverlay(item = item, playing = true, modifier = Modifier.fillMaxSize(), fillCrop = true)
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(0.65f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.45f))),
        )
        Row(
            Modifier.align(Alignment.BottomStart).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (item.isLive) {
                Badge(
                    "LIVE",
                    color = if (playingLive) LumenColors.Gold else Color.Black.copy(alpha = 0.55f),
                    textColor = if (playingLive) Color.Black else Color.White,
                )
            }
            if (item.isRaw) Badge("RAW", color = LumenColors.Gold.copy(alpha = 0.85f), textColor = Color.Black)
        }
        if (item.type == MediaType.VIDEO) {
            Row(Modifier.align(Alignment.BottomEnd).padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.PlayCircle, null, tint = Color.White, modifier = Modifier.size(14.dp))
                Text(" ${formatDuration(item.durationMs)}", style = MaterialTheme.typography.labelSmall, color = Color.White)
            }
        }
        if (selecting) {
            Icon(
                Icons.Rounded.CheckCircle,
                null,
                tint = if (selected) LumenColors.Gold else Color.White.copy(alpha = 0.5f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(22.dp)
                    .background(Color.Black.copy(alpha = 0.3f), CircleShape),
            )
        }
    }
}

@Composable
private fun EmptyGallery(showPermissionHint: Boolean, onGrant: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Icon(Icons.Rounded.PhotoLibrary, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(56.dp))
        Text("No photos yet", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onBackground)
        Text(
            "Everything you shoot with Lumen Cam appears here.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (showPermissionHint) {
            TextButton(onClick = onGrant) { Text("Show photos from earlier installs") }
        }
    }
}

fun formatDuration(ms: Long): String {
    val s = ms / 1000
    return "%d:%02d".format(s / 60, s % 60)
}
