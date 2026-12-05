package com.littlekenzy.lumencam.ui.editor

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.model.ExportQuality
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.repository.ImageProcessor
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.ProcessOptions
import com.littlekenzy.lumencam.domain.usecase.ExportEditedImageUseCase
import com.littlekenzy.lumencam.domain.usecase.ObserveGalleryUseCase
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import javax.inject.Inject

enum class EditorTab { CROP, FILTER, ADJUST, CURVE }

enum class CropAspect(val label: String, val ratio: Float?) {
    FREE("Free", null), SQUARE("1:1", 1f), FOUR_THREE("4:3", 4f / 3f), THREE_FOUR("3:4", 3f / 4f), SIXTEEN_NINE("16:9", 16f / 9f)
}

data class EditorState(
    val item: MediaItem? = null,
    val preview: ImageBitmap? = null,
    val look: LookState = LookState(),
    val rotation: Int = 0,
    /** left, top, right, bottom in 0..1 of the rotated image. */
    val crop: List<Float> = listOf(0f, 0f, 1f, 1f),
    val cropAspect: CropAspect = CropAspect.FREE,
    val tab: EditorTab = EditorTab.FILTER,
    val exportQuality: ExportQuality = ExportQuality.HIGH,
    val rendering: Boolean = false,
    val exporting: Boolean = false,
    val error: String? = null,
)

/**
 * Post-capture editor: crop/rotate, LUT filter + intensity, adjustments, tone curve and
 * export at a chosen quality. The preview is re-rendered on the GPU (debounced) at
 * ≤1440 px; export renders the full-resolution image with the same shaders.
 */
@OptIn(FlowPreview::class)
@HiltViewModel
class EditorViewModel @Inject constructor(
    savedState: SavedStateHandle,
    private val observeGallery: ObserveGalleryUseCase,
    private val media: MediaRepository,
    private val processor: ImageProcessor,
    private val exportImage: ExportEditedImageUseCase,
) : ViewModel() {

    private val mediaId: Long = savedState.get<Long>("id") ?: savedState.get<String>("id")?.toLongOrNull() ?: -1L
    private val _state = MutableStateFlow(EditorState())
    val state: StateFlow<EditorState> = _state.asStateFlow()
    private val _done = MutableSharedFlow<String>(extraBufferCapacity = 1)
    /** Emits a user message after a successful export. */
    val done: SharedFlow<String> = _done
    private var source: File? = null

    init {
        viewModelScope.launch {
            val item = observeGallery().first().firstOrNull { it.id == mediaId }
            if (item == null) {
                _state.update { it.copy(error = "Photo not found") }
                return@launch
            }
            _state.update { it.copy(item = item) }
            source = runCatching { media.copyToCache(item.uri) }.getOrElse {
                _state.update { s -> s.copy(error = "Couldn't open photo: ${it.message}") }
                return@launch
            }
            _state.map { it.look to it.rotation }
                .distinctUntilChanged()
                .debounce(70)
                .collect { (look, rotation) -> renderPreview(look, rotation) }
        }
    }

    private suspend fun renderPreview(look: LookState, rotation: Int) {
        val file = source ?: return
        _state.update { it.copy(rendering = true) }
        runCatching {
            processor.renderPreview(file, look, ProcessOptions(jpegQuality = 90, maxLongEdge = 1440, extraRotation = rotation), maxEdge = 1440)
        }.onSuccess { bmp ->
            _state.update { it.copy(preview = bmp.asImageBitmap(), rendering = false) }
        }.onFailure { t ->
            _state.update { it.copy(rendering = false, error = "Preview failed: ${t.message}") }
        }
    }

    fun setTab(tab: EditorTab) = _state.update { it.copy(tab = tab) }
    fun setFilter(f: FilterPreset) = _state.update { it.copy(look = it.look.copy(filter = f)) }
    fun setIntensity(v: Float) = _state.update { it.copy(look = it.look.copy(filterIntensity = v)) }
    fun setAdjustments(a: LookAdjustments) = _state.update { it.copy(look = it.look.copy(adjustments = a)) }
    fun setCurve(c: ToneCurve) = _state.update { it.copy(look = it.look.copy(curve = c)) }
    fun setCrop(c: List<Float>) = _state.update { it.copy(crop = c) }
    fun setExportQuality(q: ExportQuality) = _state.update { it.copy(exportQuality = q) }
    fun dismissError() = _state.update { it.copy(error = null) }

    fun rotate() = _state.update {
        val c = it.crop
        // Rotate the crop rectangle together with the image (90° clockwise).
        it.copy(rotation = (it.rotation + 90) % 360, crop = listOf(1f - c[3], c[0], 1f - c[1], c[2]))
    }

    fun setCropAspect(a: CropAspect, imageAspect: Float) = _state.update { s ->
        val ratio = a.ratio ?: return@update s.copy(cropAspect = a)
        // Largest centred rect with the requested pixel aspect.
        var w = 1f
        var h = imageAspect / ratio
        if (h > 1f) { w = ratio / imageAspect; h = 1f }
        val l = (1f - w) / 2f
        val t = (1f - h) / 2f
        s.copy(cropAspect = a, crop = listOf(l, t, l + w, t + h))
    }

    fun resetAll() = _state.update { it.copy(look = LookState(), rotation = 0, crop = listOf(0f, 0f, 1f, 1f), cropAspect = CropAspect.FREE) }

    fun export() {
        val st = _state.value
        val item = st.item ?: return
        if (st.exporting) return
        _state.update { it.copy(exporting = true) }
        viewModelScope.launch {
            val crop = st.crop.takeIf { it != listOf(0f, 0f, 1f, 1f) }?.toFloatArray()
            runCatching {
                exportImage(
                    item, st.look,
                    ProcessOptions(
                        jpegQuality = st.exportQuality.jpegQuality,
                        maxLongEdge = st.exportQuality.maxLongEdge.coerceAtMost(8192),
                        extraRotation = st.rotation,
                        crop = crop,
                    ),
                )
            }.onSuccess {
                _done.tryEmit("Saved ${it.displayName}")
            }.onFailure { t ->
                _state.update { it.copy(error = "Export failed: ${t.message}") }
            }
            _state.update { it.copy(exporting = false) }
        }
    }

    override fun onCleared() {
        source?.delete()
        super.onCleared()
    }
}
