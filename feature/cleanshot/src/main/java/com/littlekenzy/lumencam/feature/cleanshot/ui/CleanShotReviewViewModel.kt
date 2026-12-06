package com.littlekenzy.lumencam.feature.cleanshot.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.littlekenzy.lumencam.domain.media.EditProvenance
import com.littlekenzy.lumencam.domain.media.MotionPhotoCodec
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import com.littlekenzy.lumencam.domain.usecase.MediaNames
import com.littlekenzy.lumencam.feature.cleanshot.data.CleanShotSessionCache
import com.littlekenzy.lumencam.feature.cleanshot.domain.CleanShotResult
import com.littlekenzy.lumencam.feature.cleanshot.domain.FuseBackgroundUseCase
import com.littlekenzy.lumencam.feature.eraser.domain.EraserExportFormat
import com.littlekenzy.lumencam.feature.eraser.domain.ExportEraserUseCase
import com.littlekenzy.lumencam.feature.eraser.ml.LiteRtSegmenter
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject

data class CleanShotReviewUiState(
    val result: CleanShotResult? = null,
    val displayCleanBitmap: Bitmap? = null,
    val compareSplit: Float = 0.5f,
    val compareActive: Boolean = false,
    val keepSubjectMode: Boolean = false,
    val keptSubjectCount: Int = 0,
    val showSourceOverlay: Boolean = false,
    val saveAsMotionPhoto: Boolean = false,
    val busy: Boolean = false,
    val statusBanner: String? = null,
    val savedNotice: String? = null,
)

@HiltViewModel
class CleanShotReviewViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val sessionCache: CleanShotSessionCache,
    private val segmenter: LiteRtSegmenter,
    private val fuseBackground: FuseBackgroundUseCase,
    private val exportUseCase: ExportEraserUseCase,
    private val settingsRepo: SettingsRepository,
    private val mediaRepo: MediaRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(CleanShotReviewUiState())
    val state: StateFlow<CleanShotReviewUiState> = _state.asStateFlow()

    private val keptSubjects = ArrayList<Pair<Int, ByteArray>>()

    init {
        val cached = sessionCache.latestResult
        _state.update {
            it.copy(
                result = cached,
                displayCleanBitmap = cached?.cleanBitmap,
                statusBanner = if (cached != null && cached.aiFilledRegions.isNotEmpty()) {
                    "Some areas were filled with AI"
                } else null,
            )
        }
    }

    fun toggleCompare() = _state.update { it.copy(compareActive = !it.compareActive) }
    fun setCompareSplit(frac: Float) = _state.update { it.copy(compareSplit = frac.coerceIn(0.05f, 0.95f)) }
    fun toggleKeepSubjectMode() = _state.update { it.copy(keepSubjectMode = !it.keepSubjectMode) }
    fun toggleSourceOverlay() = _state.update { it.copy(showSourceOverlay = !it.showSourceOverlay) }
    fun toggleMotionPhoto() = _state.update { it.copy(saveAsMotionPhoto = !it.saveAsMotionPhoto) }

    /**
     * Tapping a person in Keep Subject mode segments them on the reference frame and composites
     * them cleanly back into the clean background from the sharpest aligned frame.
     */
    fun keepSubjectAt(normX: Float, normY: Float) {
        val res = _state.value.result ?: return
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, statusBanner = "Keeping selected person…") }
            val updated = withContext(Dispatchers.Default) {
                val mask = segmenter.segmentAtPoint(
                    bitmap = res.referenceBitmap,
                    normX = normX,
                    normY = normY,
                    maskW = res.width,
                    maskH = res.height,
                    allowSam = true,
                )
                val donorIdx = res.referenceIndex.coerceIn(0, (res.alignedFrames.size - 1).coerceAtLeast(0))
                keptSubjects += (donorIdx to mask)

                val basePixels = IntArray(res.width * res.height)
                res.cleanBitmap.getPixels(basePixels, 0, res.width, 0, 0, res.width, res.height)
                val donorPx = res.alignedFrames.getOrElse(donorIdx) {
                    IntArray(res.width * res.height).also { res.referenceBitmap.getPixels(it, 0, res.width, 0, 0, res.width, res.height) }
                }
                val srcCopy = res.sourceMap.copyOf()
                for ((idx, m) in keptSubjects) {
                    val framePx = res.alignedFrames.getOrElse(idx) { donorPx }
                    fuseBackground.compositeSubject(basePixels, framePx, m, srcCopy, res.width, res.height)
                }
                Bitmap.createBitmap(res.width, res.height, Bitmap.Config.ARGB_8888).apply {
                    setPixels(basePixels, 0, res.width, 0, 0, res.width, res.height)
                }
            }
            _state.update {
                it.copy(
                    displayCleanBitmap = updated,
                    keptSubjectCount = keptSubjects.size,
                    busy = false,
                    statusBanner = "Kept ${keptSubjects.size} subject(s) in Clean Shot",
                )
            }
        }
    }

    fun clearKeptSubjects() {
        keptSubjects.clear()
        val res = _state.value.result ?: return
        _state.update {
            it.copy(
                displayCleanBitmap = res.cleanBitmap,
                keptSubjectCount = 0,
                statusBanner = null,
            )
        }
    }

    /** Exports current Clean Shot frame to a temp cache file and returns its `file://` URI for Magic Eraser. */
    fun prepareForMagicEraser(onReady: (String) -> Unit) {
        val bmp = _state.value.displayCleanBitmap ?: return
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                val out = File(context.cacheDir, "cleanshot_fix_${System.currentTimeMillis()}.jpg")
                FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 97, it) }
                sessionCache.exportedForEraserFile?.delete()
                sessionCache.exportedForEraserFile = out
                out
            }
            onReady(android.net.Uri.fromFile(file).toString())
        }
    }

    /** Exports aligned Clean Shot burst frames to cache so Live to Video can turn the burst into a clip. */
    fun prepareBurstForLiveToVideo(onReady: (List<String>) -> Unit) {
        val res = _state.value.result ?: return
        viewModelScope.launch {
            val uris = withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "cleanshot_burst_${System.currentTimeMillis()}").apply { mkdirs() }
                val out = ArrayList<String>()
                if (res.alignedFrames.isNotEmpty()) {
                    res.alignedFrames.forEachIndexed { idx, pixels ->
                        val bmp = Bitmap.createBitmap(res.width, res.height, Bitmap.Config.ARGB_8888).apply {
                            setPixels(pixels, 0, res.width, 0, 0, res.width, res.height)
                        }
                        val f = File(dir, "burst_${idx + 1}.jpg")
                        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
                        bmp.recycle()
                        out += android.net.Uri.fromFile(f).toString()
                    }
                } else {
                    val f = File(dir, "clean.jpg")
                    FileOutputStream(f).use { res.cleanBitmap.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                    out += android.net.Uri.fromFile(f).toString()
                }
                out
            }
            if (uris.isNotEmpty()) onReady(uris)
        }
    }

    /** Saves the Clean Shot photo (or both clean + original when [saveOriginalAlso] is true). */
    fun save(saveOriginalAlso: Boolean, onDone: () -> Unit) {
        val res = _state.value.result ?: return
        val cleanBmp = _state.value.displayCleanBitmap ?: return
        if (_state.value.busy) return
        viewModelScope.launch {
            _state.update { it.copy(busy = true, statusBanner = if (saveOriginalAlso) "Saving clean + original…" else "Saving Clean Shot…") }
            val settings = settingsRepo.settings.first()
            val provenance = EditProvenance(
                feature = "Clean Shot",
                toolsUsed = buildList {
                    add("CleanShot")
                    if (res.aiFilledRegions.isNotEmpty()) add("MagicEraserGapFill")
                    if (keptSubjects.isNotEmpty()) add("KeepSubject")
                },
                generatedRegions = res.aiFilledRegions,
                modelSummary = "On-device Multi-Frame Fusion + Magic Eraser",
            )
            exportUseCase(
                bitmap = cleanBmp,
                originalFile = null,
                provenance = provenance,
                format = EraserExportFormat.JPEG,
                jpegQuality = 95,
                keepLocation = settings.geotag,
                prefix = "LUMEN_CLEAN_",
            )
            if (saveOriginalAlso) {
                exportUseCase(
                    bitmap = res.referenceBitmap,
                    originalFile = null,
                    provenance = EditProvenance(
                        feature = "Clean Shot",
                        toolsUsed = listOf("CleanShotOriginal"),
                        generatedRegions = emptyList(),
                        modelSummary = "Original reference capture",
                    ),
                    format = EraserExportFormat.JPEG,
                    jpegQuality = 95,
                    keepLocation = settings.geotag,
                    prefix = "LUMEN_ORIG_",
                )
            }
            _state.update {
                it.copy(
                    busy = false,
                    savedNotice = if (saveOriginalAlso) "Saved clean & original photos" else "Saved Clean Shot",
                )
            }
            onDone()
        }
    }

    fun discard() {
        sessionCache.clear()
    }
}
