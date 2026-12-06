package com.littlekenzy.lumencam.feature.livetovideo.domain

import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.feature.livetovideo.engine.VideoExportEngine
import java.util.UUID
import javax.inject.Inject

/** Domain Use Case coordinating a full Live-to-Video export. */
class ExportVideoUseCase @Inject constructor(
    private val engine: VideoExportEngine,
) {
    suspend operator fun invoke(
        sources: List<LivePhotoSource>,
        plan: TimelinePlan,
        settings: ExportSettings,
        tier: DeviceTier,
        jobId: String = UUID.randomUUID().toString(),
        isPaused: () -> Boolean = { false },
        isCancelled: () -> Boolean = { false },
        onProgress: (ExportJobState) -> Unit,
    ): ExportSummary = engine.export(
        jobId = jobId,
        sources = sources,
        plan = plan,
        settings = settings,
        tier = tier,
        isPaused = isPaused,
        isCancelled = isCancelled,
        onProgress = onProgress,
    )
}
