package com.littlekenzy.lumencam.ui.gallery

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.MediaType
import com.littlekenzy.lumencam.domain.usecase.DeleteMediaUseCase
import com.littlekenzy.lumencam.domain.usecase.ObserveGalleryUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class GalleryState(val loading: Boolean = true, val items: List<MediaItem> = emptyList())

@HiltViewModel
class GalleryViewModel @Inject constructor(
    observeGallery: ObserveGalleryUseCase,
    private val deleteMedia: DeleteMediaUseCase,
) : ViewModel() {

    val state: StateFlow<GalleryState> = observeGallery()
        .map { GalleryState(loading = false, items = it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), GalleryState())

    private val _selection = MutableStateFlow<Set<Long>>(emptySet())
    val selection: StateFlow<Set<Long>> = _selection.asStateFlow()

    private val _deleteRequests = MutableSharedFlow<IntentSender>(extraBufferCapacity = 1)
    /** Android 10+ may ask the user to confirm deletes – the UI launches these. */
    val deleteRequests: SharedFlow<IntentSender> = _deleteRequests

    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val errors: SharedFlow<String> = _errors

    fun toggleSelection(id: Long) = _selection.value.let { s -> _selection.value = if (id in s) s - id else s + id }
    fun clearSelection() { _selection.value = emptySet() }

    fun delete(items: List<MediaItem>) = viewModelScope.launch {
        runCatching { deleteMedia(items) }
            .onSuccess { sender -> sender?.let { _deleteRequests.tryEmit(it) } }
            .onFailure { _errors.tryEmit("Couldn't delete: ${it.message}") }
        clearSelection()
    }

    fun deleteSelected() = delete(state.value.items.filter { it.id in _selection.value })
}

/** Share sheet for one or many items (content URIs with temporary read grants). */
fun shareMedia(context: Context, items: List<MediaItem>) {
    if (items.isEmpty()) return
    val uris = ArrayList(items.map { Uri.parse(it.uri) })
    val mime = when {
        items.all { it.type == MediaType.PHOTO } -> "image/*"
        items.all { it.type == MediaType.VIDEO } -> "video/*"
        else -> "*/*"
    }
    val intent = if (uris.size == 1) {
        Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris.first())
    } else {
        Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
    }.setType(mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(intent, "Share").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
