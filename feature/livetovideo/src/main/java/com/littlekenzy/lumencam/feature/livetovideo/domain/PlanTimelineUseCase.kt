package com.littlekenzy.lumencam.feature.livetovideo.domain

import com.littlekenzy.lumencam.feature.livetovideo.engine.TimelinePlanner
import javax.inject.Inject

/**
 * Domain Use Case wrapping the deterministic [TimelinePlanner].
 * Recalculates instantaneously on any change to T, clips, strategy or overrides.
 */
class PlanTimelineUseCase @Inject constructor() {
    operator fun invoke(
        sources: List<LivePhotoSource>,
        settings: ExportSettings,
        overridesById: Map<String, ClipOverrides> = emptyMap(),
        interpolationAvailable: Boolean = true,
    ): TimelinePlan = TimelinePlanner.plan(
        sources = sources,
        settings = settings,
        overridesById = overridesById,
        interpolationAvailable = interpolationAvailable,
    )
}
