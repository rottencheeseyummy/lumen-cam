package com.littlekenzy.lumencam.feature.lutstudio.ui

import android.content.ClipDescription
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.FileUpload
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.PushPin
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draganddrop.toAndroidDragEvent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.rememberAsyncImagePainter
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.designsystem.theme.LumenTheme
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import java.io.File

/**
 * Root LUT Studio screen (Section 9):
 *  - Library Home (Most Used shelf, My Templates, Imported LUTs, Folders/Tags/Favourites, Storage)
 *  - Look Builder (Colour, Quality, HDR, Cinematic + Scopes + Split/A-B Compare)
 *  - Importer (SAF multi-select, Paste URL, Watch folder, Multi-window Drag-and-Drop)
 *  - Exporter & Bake Look (.cube, .3dl, HALD PNG, Strip PNG, .lmlut)
 *  - Community Browser (Verified GitHub LUT packs + Search + Tree Browser + Licence Gates)
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun LutStudioScreen(
    onBack: () -> Unit,
    vm: LutStudioViewModel = hiltViewModel(),
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val context = LocalContext.current

    LaunchedEffect(state.toastMessage) {
        val m = state.toastMessage ?: return@LaunchedEffect
        Toast.makeText(context, m, Toast.LENGTH_SHORT).show()
        vm.consumeToast()
    }

    // Multi-window / tablet drag-and-drop receiver (Section 3)
    val dropTarget = remember {
        object : DragAndDropTarget {
            override fun onDrop(event: DragAndDropEvent): Boolean {
                val clip = event.toAndroidDragEvent().clipData ?: return false
                val uris = buildList {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let(::add)
                    }
                }
                if (uris.isNotEmpty()) {
                    vm.stageUris(uris)
                    return true
                }
                return false
            }
        }
    }

    val pickFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) vm.stageUris(uris)
    }

    LumenTheme(darkTheme = true) {
        CameraGlassTheme {
            Surface(
                modifier = Modifier.fillMaxSize(),
                color = LumenColors.Graphite,
                contentColor = Color.White,
            ) {
                CompositionLocalProvider(LocalContentColor provides Color.White) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .background(LumenColors.Graphite)
                            .statusBarsPadding()
                            .navigationBarsPadding()
                            .dragAndDropTarget(
                                shouldStartDragAndDrop = { event ->
                                    event.toAndroidDragEvent().clipDescription?.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST) == true ||
                                        event.toAndroidDragEvent().clipDescription?.mimeTypeCount?.let { it > 0 } == true
                                },
                                target = dropTarget,
                            ),
                    ) {
                        // Liquid Glass Header Bar
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            IconButton(
                                onClick = onBack,
                                modifier = Modifier
                                    .size(40.dp)
                                    .liquidGlass(CircleShape),
                            ) {
                                Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back", tint = Color.White)
                            }
                            Column(Modifier.weight(1f)) {
                                Text("LUT Studio", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = Color.White)
                                Text(
                                    "${state.templates.size} templates · ${state.luts.size} imported LUTs · ${state.tier.name} GPU",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color.White.copy(alpha = 0.75f),
                                )
                            }
                            GlassChip(
                                text = "Import",
                                selected = false,
                                onClick = { pickFilesLauncher.launch(arrayOf("*/*")) },
                                overGpuGlass = false,
                            )
                        }

                        // Destination Glass Navigation Strip
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            StudioDestination.entries.forEach { dest ->
                                GlassChip(
                                    text = dest.label,
                                    selected = state.destination == dest,
                                    onClick = { vm.setDestination(dest) },
                                    overGpuGlass = false,
                                )
                            }
                        }

                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when (state.destination) {
                                StudioDestination.LIBRARY -> LibraryHomeContent(
                                    state = state,
                                    vm = vm,
                                    onApplyDone = onBack,
                                    onPickFiles = { pickFilesLauncher.launch(arrayOf("*/*")) },
                                )
                                StudioDestination.BUILDER -> LookBuilderContent(
                                    state = state,
                                    vm = vm,
                                    onAppliedToCamera = onBack,
                                )
                                StudioDestination.IMPORTER -> LutImporterContent(
                                    state = state,
                                    vm = vm,
                                    onPickFiles = { pickFilesLauncher.launch(arrayOf("*/*")) },
                                )
                                StudioDestination.EXPORTER -> LutExporterContent(
                                    state = state,
                                    vm = vm,
                                )
                                StudioDestination.COMMUNITY -> CommunityBrowserContent(
                                    state = state,
                                    vm = vm,
                                )
                            }
                        }
                    }

                    // LUT Details & Metadata Edit Sheet (Section 9)
                    state.detailsLut?.let { item ->
                        LutDetailsDialog(
                            item = item,
                            onDismiss = { vm.openDetails(null) },
                            onSave = { title, folder, tags, space, color ->
                                vm.updateLutDetails(item, title, folder, tags, space, color)
                            },
                            onExport = {
                                vm.openDetails(null)
                                vm.setExportSourceLutId(item.id)
                                vm.setDestination(StudioDestination.EXPORTER)
                            },
                            onDelete = { vm.deleteLut(item) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LibraryHomeContent(
    state: LutStudioUiState,
    vm: LutStudioViewModel,
    onApplyDone: () -> Unit,
    onPickFiles: () -> Unit,
) {
    var showStorageCard by remember { mutableStateOf(false) }
    val folders = remember(state.luts) {
        listOf("All") + state.luts.map { it.folder }.distinct().sorted()
    }
    val filteredLuts = remember(state.luts, state.searchQuery, state.selectedFolder, state.favouritesOnly, state.sortMode) {
        state.luts
            .filter { state.selectedFolder == "All" || it.folder == state.selectedFolder }
            .filter { !state.favouritesOnly || it.isFavourite }
            .filter {
                val q = state.searchQuery.trim()
                q.isEmpty() || it.title.contains(q, true) || it.author.contains(q, true) ||
                    it.folder.contains(q, true) || it.tags.any { t -> t.contains(q, true) }
            }
            .let { list ->
                when (state.sortMode) {
                    LibrarySort.MOST_USED -> list.sortedByDescending { it.usageCount }
                    LibrarySort.RECENT -> list.sortedByDescending { it.importedAtMs }
                    LibrarySort.NAME -> list.sortedBy { it.title.lowercase() }
                    LibrarySort.SIZE -> list.sortedByDescending { it.fileSizeBytes }
                }
            }
    }
    val filteredTemplates = remember(state.templates, state.searchQuery, state.favouritesOnly) {
        state.templates
            .filter { !state.favouritesOnly || it.isFavourite }
            .filter {
                val q = state.searchQuery.trim()
                q.isEmpty() || it.name.contains(q, true) || it.category.contains(q, true) ||
                    it.tags.any { t -> t.contains(q, true) }
            }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Bulk actions bar when LUTs are multi-selected
        if (state.bulkSelectedLutIds.isNotEmpty()) {
            item {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .liquidGlass(RoundedCornerShape(18.dp))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("${state.bulkSelectedLutIds.size} selected", modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                    GlassChip(text = "Move to Film", selected = false, onClick = { vm.bulkMoveToFolder("Film") }, overGpuGlass = false)
                    GlassChip(text = "Delete", selected = true, onClick = { vm.bulkDeleteSelected() }, overGpuGlass = false)
                    TextButton(onClick = { vm.clearBulkSelect() }) { Text("Done") }
                }
            }
        }

        // Search + Filter + Storage Toggle
        item {
            Column(
                Modifier
                    .fillMaxWidth()
                    .liquidGlass(RoundedCornerShape(20.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.searchQuery,
                    onValueChange = vm::setSearchQuery,
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Search templates, LUTs, tags, authors…", color = Color.White.copy(alpha = 0.6f)) },
                    leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = Color.White.copy(alpha = 0.8f)) },
                    shape = RoundedCornerShape(14.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White,
                        cursorColor = LumenColors.Gold,
                        focusedBorderColor = LumenColors.Gold,
                        unfocusedBorderColor = Color.White.copy(alpha = 0.32f),
                    ),
                )
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    GlassChip(text = "★ Favourites", selected = state.favouritesOnly, onClick = vm::toggleFavouritesOnly, overGpuGlass = false)
                    LibrarySort.entries.forEach { sort ->
                        GlassChip(text = sort.label, selected = state.sortMode == sort, onClick = { vm.setSortMode(sort) }, overGpuGlass = false)
                    }
                    GlassChip(text = "Storage", selected = showStorageCard, onClick = { showStorageCard = !showStorageCard; vm.refreshStorageStats() }, overGpuGlass = false)
                }
            }
        }

        // Storage Management Card (Section 9)
        if (showStorageCard) {
            item {
                val s = state.storageStats
                fun mb(b: Long) = "%.2f MB".format(b / (1024f * 1024f))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .liquidGlass(RoundedCornerShape(20.dp))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.Storage, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("Storage · ${mb(s.totalBytes)}", style = MaterialTheme.typography.titleMedium)
                    }
                    Text(
                        "LUTs: ${mb(s.lutsBytes)} · Thumbnails: ${mb(s.thumbnailsBytes)} · Cache: ${mb(s.communityCacheBytes)} · Exports: ${mb(s.exportsBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassChip(text = "Clear cache", selected = false, onClick = vm::clearCommunityCache, overGpuGlass = false)
                        GlassChip(text = "Delete unused 90d", selected = false, onClick = vm::deleteUnused90Days, overGpuGlass = false)
                        GlassChip(text = "Backup templates", selected = false, onClick = vm::backupAllTemplatesToShare, overGpuGlass = false)
                    }
                }
            }
        }

        // Most Used Shelf (Section 7)
        if (state.mostUsedTemplates.isNotEmpty()) {
            item {
                Text("Most Used", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(state.mostUsedTemplates, key = { "mu_${it.id}" }) { tpl ->
                        TemplateShelfCard(
                            tpl = tpl,
                            onApply = { vm.applyTemplateToCamera(tpl, onApplyDone) },
                            onEdit = { vm.openTemplateInBuilder(tpl) },
                            onPin = { vm.toggleTemplatePin(tpl) },
                        )
                    }
                }
            }
        }

        // Imported LUTs Section
        item {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Imported LUTs (${filteredLuts.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = onPickFiles) {
                    Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Import LUT")
                }
            }
            if (folders.size > 1) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()).padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    folders.forEach { f ->
                        GlassChip(text = f, selected = state.selectedFolder == f, onClick = { vm.setSelectedFolder(f) }, overGpuGlass = false)
                    }
                }
            }
        }

        if (filteredLuts.isEmpty()) {
            item {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .liquidGlass(RoundedCornerShape(18.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text("No imported LUTs yet", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Import .cube, .3dl, HALD .png, strip .png, .look, .csp, .lmlut or .zip packs — or browse Community packs from GitHub.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GlassChip(text = "Browse Files", selected = true, onClick = onPickFiles, overGpuGlass = false)
                        GlassChip(text = "Community Packs", selected = false, onClick = { vm.setDestination(StudioDestination.COMMUNITY) }, overGpuGlass = false)
                    }
                }
            }
        } else {
            items(filteredLuts, key = { it.id }) { item ->
                val isSelected = item.id in state.bulkSelectedLutIds
                Row(
                    Modifier
                        .fillMaxWidth()
                        .liquidGlass(RoundedCornerShape(18.dp))
                        .clickable {
                            if (state.bulkSelectedLutIds.isNotEmpty()) vm.toggleBulkSelect(item.id)
                            else vm.applyLutToCamera(item, onApplyDone)
                        }
                        .padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .size(width = 68.dp, height = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(item.colourLabelHex).copy(alpha = 0.25f))
                            .clickable { vm.toggleBulkSelect(item.id) },
                        contentAlignment = Alignment.Center,
                    ) {
                        val thumb = item.thumbnailPath?.let(::File)?.takeIf { it.exists() }
                        if (thumb != null) {
                            Image(
                                painter = rememberAsyncImagePainter(thumb),
                                contentDescription = item.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        } else {
                            Text("${item.size}³", style = MaterialTheme.typography.labelMedium)
                        }
                        if (isSelected) {
                            Icon(Icons.Rounded.CheckCircle, contentDescription = "Selected", tint = MaterialTheme.colorScheme.primary)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium)
                        Text(
                            "${item.size}pt · ${item.inputSpace.label} · ${item.folder} · ${item.licenceCategory.badge}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = { vm.addLutToBuilderStack(item) }) {
                        Icon(Icons.Rounded.Add, contentDescription = "Stack in Look Builder")
                    }
                    IconButton(onClick = { vm.toggleLutFavourite(item) }) {
                        Icon(
                            if (item.isFavourite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            contentDescription = "Favourite",
                            tint = if (item.isFavourite) Color(0xFFFF4D6D) else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { vm.openDetails(item) }) {
                        Icon(Icons.Rounded.Info, contentDescription = "Details")
                    }
                }
            }
        }

        // My Templates + 20 Built-In Templates Section
        item {
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Templates (${filteredTemplates.size})", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { vm.setDestination(StudioDestination.BUILDER) }) {
                    Icon(Icons.Rounded.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("New Look")
                }
            }
        }

        items(filteredTemplates, key = { it.id }) { tpl ->
            TemplateRowCard(
                tpl = tpl,
                onApply = { vm.applyTemplateToCamera(tpl, onApplyDone) },
                onEdit = { vm.openTemplateInBuilder(tpl) },
                onPin = { vm.toggleTemplatePin(tpl) },
                onFav = { vm.toggleTemplateFavourite(tpl) },
                onDuplicate = { vm.duplicateTemplate(tpl) },
                onDelete = { vm.deleteTemplate(tpl) },
            )
        }
    }
}

@Composable
private fun TemplateShelfCard(
    tpl: LookTemplate,
    onApply: () -> Unit,
    onEdit: () -> Unit,
    onPin: () -> Unit,
) {
    Column(
        Modifier
            .width(156.dp)
            .liquidGlass(RoundedCornerShape(18.dp))
            .clickable(onClick = onApply)
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(62.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Brush.linearGradient(listOf(Color(tpl.coverSwatchStart), Color(tpl.coverSwatchEnd)))),
        ) {
            IconButton(
                onClick = onPin,
                modifier = Modifier.align(Alignment.TopEnd).size(28.dp),
            ) {
                Icon(
                    Icons.Rounded.PushPin,
                    contentDescription = "Pin",
                    tint = if (tpl.isPinned) Color(0xFFFFD166) else Color.White.copy(alpha = 0.7f),
                    modifier = Modifier.size(16.dp),
                )
            }
            Text(
                "${tpl.videoResolution.label} ${tpl.videoFps}p",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
        Text(tpl.name, style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
            Text(tpl.category, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(
                "Edit",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.clickable(onClick = onEdit),
            )
        }
    }
}

@Composable
private fun TemplateRowCard(
    tpl: LookTemplate,
    onApply: () -> Unit,
    onEdit: () -> Unit,
    onPin: () -> Unit,
    onFav: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .liquidGlass(RoundedCornerShape(18.dp))
            .clickable(onClick = onApply)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Brush.linearGradient(listOf(Color(tpl.coverSwatchStart), Color(tpl.coverSwatchEnd)))),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (tpl.bakeLutIntoVideo) "${tpl.videoFps}p" else "LOG",
                style = MaterialTheme.typography.labelSmall,
                color = Color.White,
                fontWeight = FontWeight.Bold,
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(tpl.name, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (tpl.applyOnLaunch) {
                    Text(
                        "LAUNCH",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Text(
                "${tpl.category} · ${tpl.videoResolution.label} ${tpl.videoFps}fps · HDR ${tpl.hdrMode}" +
                    if (tpl.usageCount > 0) " · ${tpl.usageCount}×" else "",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(onClick = onPin, modifier = Modifier.size(34.dp)) {
            Icon(
                Icons.Rounded.PushPin,
                contentDescription = "Pin to Most Used",
                tint = if (tpl.isPinned) Color(0xFFFFD166) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = onFav, modifier = Modifier.size(34.dp)) {
            Icon(
                if (tpl.isFavourite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                contentDescription = "Favourite",
                tint = if (tpl.isFavourite) Color(0xFFFF4D6D) else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(onClick = onEdit, modifier = Modifier.size(34.dp)) {
            Icon(Icons.Rounded.Edit, contentDescription = "Edit in Look Builder", modifier = Modifier.size(18.dp))
        }
        if (tpl.isBuiltIn) {
            IconButton(onClick = onDuplicate, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.ContentCopy, contentDescription = "Duplicate", modifier = Modifier.size(18.dp))
            }
        } else {
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Rounded.Delete, contentDescription = "Delete", modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun LutDetailsDialog(
    item: StoredLutItem,
    onDismiss: () -> Unit,
    onSave: (String, String, String, ColorSpaceProfile, Long) -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    var title by remember(item.id) { mutableStateOf(item.title) }
    var folder by remember(item.id) { mutableStateOf(item.folder) }
    var tags by remember(item.id) { mutableStateOf(item.tags.joinToString(", ")) }
    var space by remember(item.id) { mutableStateOf(item.inputSpace) }
    var colour by remember(item.id) { mutableStateOf(item.colourLabelHex) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("LUT Details") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Title") }, singleLine = true)
                OutlinedTextField(value = folder, onValueChange = { folder = it }, label = { Text("Folder") }, singleLine = true)
                OutlinedTextField(value = tags, onValueChange = { tags = it }, label = { Text("Tags (comma separated)") }, singleLine = true)
                Text(
                    "Format: ${item.format.displayName} (${item.size}³)\n" +
                        "Author: ${item.author.ifBlank { "Unknown" }} · Licence: ${item.licence} (${item.licenceCategory.badge})\n" +
                        "Hash: ${item.contentHash.take(16)}… · Used ${item.usageCount}×",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("Input Colour Space", style = MaterialTheme.typography.labelMedium)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(
                        ColorSpaceProfile.REC709_SRGB,
                        ColorSpaceProfile.S_LOG3,
                        ColorSpaceProfile.LOG_C,
                        ColorSpaceProfile.V_LOG,
                        ColorSpaceProfile.F_LOG,
                        ColorSpaceProfile.ACESCCT,
                    ).forEach { sp ->
                        GlassChip(text = sp.label, selected = space == sp, onClick = { space = sp }, overGpuGlass = false)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0xFF5AC8FA, 0xFFFF9F1C, 0xFF2EC4B6, 0xFFFF4D6D, 0xFF9B5DE5).forEach { hex ->
                        Box(
                            Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Color(hex))
                                .clickable { colour = hex },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (colour == hex) Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(title, folder, tags, space, colour) }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onExport) { Text("Export") }
                TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}
