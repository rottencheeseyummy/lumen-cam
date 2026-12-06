package com.littlekenzy.lumencam.feature.livetovideo.domain

import com.littlekenzy.lumencam.domain.model.MediaItem
import com.littlekenzy.lumencam.domain.repository.MediaRepository
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import kotlin.math.abs

/**
 * Auto Recap (Section 10):
 * Picks the best Live Photos from a date range (sharp, well exposed, temporally varied),
 * proposes a duration of ~3 s per clip (capped at 60 s), and hands off a ready-to-edit plan.
 */
class AutoRecapUseCase @Inject constructor(
    private val mediaRepository: MediaRepository,
    private val parseUseCase: ParseLivePhotoUseCase,
) {
    data class AutoRecapSelection(
        val selectedItems: List<MediaItem>,
        val sources: List<LivePhotoSource>,
        val proposedDurationSec: Double,
        val companionMap: Map<String, String>,
    )

    suspend operator fun invoke(
        fromTimeMs: Long,
        toTimeMs: Long,
        maxClips: Int = 15,
    ): AutoRecapSelection {
        val all = mediaRepository.observeMedia().first()
        val liveItems = all.filter { item ->
            item.isLive && item.dateTakenMs in fromTimeMs..toTimeMs
        }.sortedBy { it.dateTakenMs }

        if (liveItems.isEmpty()) {
            return AutoRecapSelection(emptyList(), emptyList(), 15.0, emptyMap())
        }

        val companionMap = liveItems.mapNotNull { i -> i.liveVideoUri?.let { i.uri to it } }.toMap()
        val parsed = parseUseCase(
            uris = liveItems.map { it.uri },
            allowStillFallback = false,
            companionVideoByStillUri = companionMap,
            analyzeClips = true,
        ).mapNotNull { (it as? ParseLivePhotoResult.Success)?.source }

        // Score every clip by quality + temporal diversity (avoid picking near-duplicate burst frames)
        val ranked = parsed.sortedByDescending { it.analysis?.qualityScore ?: 0.5f }
        val chosen = ArrayList<LivePhotoSource>()
        for (src in ranked) {
            if (chosen.size >= maxClips) break
            val tooCloseInTime = chosen.any { existing ->
                existing.captureTimeMs > 0L && src.captureTimeMs > 0L &&
                    abs(existing.captureTimeMs - src.captureTimeMs) < 4_000L
            }
            if (!tooCloseInTime || chosen.size < 3) {
                chosen += src
            }
        }
        val ordered = chosen.sortedBy { it.captureTimeMs }
        val chosenUris = ordered.map { it.sourceUri }.toSet()
        val chosenMedia = liveItems.filter { it.uri in chosenUris }
        val proposedDur = (ordered.size * 3.0).coerceIn(5.0, 60.0)

        return AutoRecapSelection(
            selectedItems = chosenMedia,
            sources = ordered,
            proposedDurationSec = proposedDur,
            companionMap = companionMap,
        )
    }
}
