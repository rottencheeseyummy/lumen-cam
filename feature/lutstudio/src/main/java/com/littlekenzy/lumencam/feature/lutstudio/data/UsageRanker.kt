package com.littlekenzy.lumencam.feature.lutstudio.data

import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.SceneHint
import kotlin.math.exp
import kotlin.math.ln

/**
 * Weighted recency + frequency ranking for the **Most Used** shelf and **Smart Suggestions** (Section 7).
 *
 * Half-life decay = 14 days:
 *   `score(item) = sum_events( exp(-ln(2) * ageDays / 14.0) )`
 * Pinned items always precede unpinned items in ascending [LookTemplate.pinnedOrder].
 */
object UsageRanker {

    const val HALF_LIFE_DAYS: Double = 14.0
    private const val MS_PER_DAY: Double = 86_400_000.0

    data class UsageRecord(
        val itemId: String,
        val timestampMs: Long,
        val weight: Double = 1.0,
    )

    /** Computes decayed weighted usage score per item ID at [nowMs]. */
    fun scoreByItem(events: List<UsageRecord>, nowMs: Long): Map<String, Double> {
        val scores = HashMap<String, Double>()
        val lambda = ln(2.0) / HALF_LIFE_DAYS
        for (ev in events) {
            val ageDays = ((nowMs - ev.timestampMs).coerceAtLeast(0L)).toDouble() / MS_PER_DAY
            val decayed = ev.weight * exp(-lambda * ageDays)
            scores[ev.itemId] = (scores[ev.itemId] ?: 0.0) + decayed
        }
        return scores
    }

    /** Ranks templates for the Most Used shelf (pinned first, then weighted score, then total count). */
    fun rankMostUsed(
        templates: List<LookTemplate>,
        events: List<UsageRecord>,
        nowMs: Long,
        limit: Int = 6,
    ): List<LookTemplate> {
        val scores = scoreByItem(events, nowMs)
        return templates
            .sortedWith(
                compareByDescending<LookTemplate> { it.isPinned }
                    .thenBy { if (it.isPinned) it.pinnedOrder else Int.MAX_VALUE }
                    .thenByDescending { scores[it.id] ?: (it.usageCount * 0.01) }
                    .thenByDescending { it.lastUsedMs }
                    .thenBy { it.name },
            )
            .take(limit.coerceIn(1, 20))
    }

    /** Returns up to [limit] (default 3) context-aware templates for the detected [scene]. */
    fun suggestForScene(
        templates: List<LookTemplate>,
        scene: SceneHint,
        events: List<UsageRecord>,
        nowMs: Long,
        limit: Int = 3,
    ): List<LookTemplate> {
        val scores = scoreByItem(events, nowMs)
        return templates
            .filter { scene in it.sceneHints }
            .sortedWith(
                compareByDescending<LookTemplate> { (scores[it.id] ?: 0.0) + if (it.isFavourite) 0.5 else 0.0 }
                    .thenByDescending { it.usageCount }
                    .thenBy { it.name },
            )
            .take(limit)
            .ifEmpty { rankMostUsed(templates, events, nowMs, limit) }
    }

    /** Heuristic scene classifier from live luma histogram (64 bins) + HDR/mode cues. */
    fun classifySceneFromHistogram(
        histogram: IntArray?,
        isPortraitMode: Boolean,
        isHdr: Boolean,
        isActionFps60: Boolean,
    ): SceneHint {
        if (isPortraitMode) return SceneHint.PORTRAIT
        if (isActionFps60) return SceneHint.ACTION
        if (histogram == null || histogram.size < 64) {
            return if (isHdr) SceneHint.HIGH_DR else SceneHint.DAYLIGHT
        }
        var total = 0L
        var dark = 0L
        var bright = 0L
        for (i in 0 until 64) {
            val c = histogram[i].toLong()
            total += c
            if (i < 14) dark += c
            if (i > 52) bright += c
        }
        if (total <= 0L) return SceneHint.DAYLIGHT
        val darkFrac = dark.toFloat() / total
        val brightFrac = bright.toFloat() / total
        return when {
            darkFrac > 0.55f -> SceneHint.LOW_LIGHT
            (darkFrac > 0.22f && brightFrac > 0.16f) || isHdr -> SceneHint.HIGH_DR
            else -> SceneHint.DAYLIGHT
        }
    }
}
