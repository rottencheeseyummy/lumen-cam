package com.littlekenzy.lumencam.feature.livetovideo.data

import android.content.Context
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.AspectPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.AudioMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.BitrateMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.BitratePreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.ClipOverrides
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportJobState
import com.littlekenzy.lumencam.feature.livetovideo.domain.ExportSettings
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.FillMode
import com.littlekenzy.lumencam.feature.livetovideo.domain.InterpolationMethod
import com.littlekenzy.lumencam.feature.livetovideo.domain.OutputResolution
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedPreset
import com.littlekenzy.lumencam.feature.livetovideo.domain.SavedProject
import com.littlekenzy.lumencam.feature.livetovideo.domain.StabilizationStrength
import com.littlekenzy.lumencam.feature.livetovideo.domain.TimelineStrategy
import com.littlekenzy.lumencam.feature.livetovideo.domain.TransitionKind
import com.littlekenzy.lumencam.feature.livetovideo.domain.VideoCodecChoice
import com.littlekenzy.lumencam.feature.livetovideo.domain.WatermarkPosition
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

object LiveToVideoJsonCodec {
    fun encodeSettings(s: ExportSettings): JSONObject = JSONObject().apply {
        put("targetDurationSec", s.targetDurationSec)
        put("durationLocked", s.durationLocked)
        put("strategy", s.strategy.name)
        put("keyFrameHoldSec", s.keyFrameHoldSec)
        put("allowedFillMethods", JSONArray(s.allowedFillMethods.map { it.name }))
        put("resolution", s.resolution.name)
        put("upscaleToFill", s.upscaleToFill)
        put("fps", s.fps)
        put("bitratePreset", s.bitratePreset.name)
        put("customBitrateMbps", s.customBitrateMbps.toDouble())
        put("bitrateMode", s.bitrateMode.name)
        put("codec", s.codec.name)
        put("outputHdr", s.outputHdr)
        put("aspectPreset", s.aspectPreset.name)
        put("customAspectW", s.customAspectW)
        put("customAspectH", s.customAspectH)
        put("fillMode", s.fillMode.name)
        put("faceAwareCrop", s.faceAwareCrop)
        put("solidFillColorArgb", s.solidFillColorArgb)
        put("kenBurnsOnHold", s.kenBurnsOnHold)
        put("kenBurnsStrength", s.kenBurnsStrength.toDouble())
        put("transition", s.transition.name)
        put("transitionDurationSec", s.transitionDurationSec)
        put("stabilization", s.stabilization.name)
        put("interpolation", s.interpolation.name)
        put("globalFilterId", s.globalFilterId)
        put("globalFilterIntensity", s.globalFilterIntensity.toDouble())
        put("colorMatchEnabled", s.colorMatchEnabled)
        put("audioMode", s.audioMode.name)
        put("audioBitrateKbps", s.audioBitrateKbps)
        put("startStillHoldSec", s.startStillHoldSec)
        put("endStillHoldSec", s.endStillHoldSec)
        put("watermarkEnabled", s.watermarkEnabled)
        put("watermarkPosition", s.watermarkPosition.name)
        put("watermarkOpacity", s.watermarkOpacity.toDouble())
        put("dateOverlayEnabled", s.dateOverlayEnabled)
        put("includeLocationMetadata", s.includeLocationMetadata)
        put("backgroundExport", s.backgroundExport)
        put("keepScreenOn", s.keepScreenOn)
        put("saveProjectWithExport", s.saveProjectWithExport)
    }

    fun decodeSettings(o: JSONObject): ExportSettings {
        val d = ExportSettings()
        val fillsArr = o.optJSONArray("allowedFillMethods")
        val fills = if (fillsArr != null) {
            (0 until fillsArr.length()).mapNotNull { i ->
                runCatching { FillMethod.valueOf(fillsArr.getString(i)) }.getOrNull()
            }.toSet()
        } else d.allowedFillMethods

        return ExportSettings(
            targetDurationSec = o.optDouble("targetDurationSec", d.targetDurationSec).coerceIn(1.0, 300.0),
            durationLocked = o.optBoolean("durationLocked", d.durationLocked),
            strategy = enumOrDefault(o.optString("strategy"), d.strategy),
            keyFrameHoldSec = o.optDouble("keyFrameHoldSec", d.keyFrameHoldSec).coerceIn(0.3, 2.0),
            allowedFillMethods = fills,
            resolution = enumOrDefault(o.optString("resolution"), d.resolution),
            upscaleToFill = o.optBoolean("upscaleToFill", d.upscaleToFill),
            fps = o.optInt("fps", d.fps),
            bitratePreset = enumOrDefault(o.optString("bitratePreset"), d.bitratePreset),
            customBitrateMbps = o.optDouble("customBitrateMbps", d.customBitrateMbps.toDouble()).toFloat(),
            bitrateMode = enumOrDefault(o.optString("bitrateMode"), d.bitrateMode),
            codec = enumOrDefault(o.optString("codec"), d.codec),
            outputHdr = o.optBoolean("outputHdr", d.outputHdr),
            aspectPreset = enumOrDefault(o.optString("aspectPreset"), d.aspectPreset),
            customAspectW = o.optInt("customAspectW", d.customAspectW),
            customAspectH = o.optInt("customAspectH", d.customAspectH),
            fillMode = enumOrDefault(o.optString("fillMode"), d.fillMode),
            faceAwareCrop = o.optBoolean("faceAwareCrop", d.faceAwareCrop),
            solidFillColorArgb = o.optLong("solidFillColorArgb", d.solidFillColorArgb),
            kenBurnsOnHold = o.optBoolean("kenBurnsOnHold", d.kenBurnsOnHold),
            kenBurnsStrength = o.optDouble("kenBurnsStrength", d.kenBurnsStrength.toDouble()).toFloat(),
            transition = enumOrDefault(o.optString("transition"), d.transition),
            transitionDurationSec = o.optDouble("transitionDurationSec", d.transitionDurationSec).coerceIn(0.1, 1.0),
            stabilization = enumOrDefault(o.optString("stabilization"), d.stabilization),
            interpolation = enumOrDefault(o.optString("interpolation"), d.interpolation),
            globalFilterId = o.optString("globalFilterId", FilterPreset.ORIGINAL.id),
            globalFilterIntensity = o.optDouble("globalFilterIntensity", d.globalFilterIntensity.toDouble()).toFloat(),
            colorMatchEnabled = o.optBoolean("colorMatchEnabled", d.colorMatchEnabled),
            audioMode = enumOrDefault(o.optString("audioMode"), d.audioMode),
            audioBitrateKbps = o.optInt("audioBitrateKbps", d.audioBitrateKbps),
            startStillHoldSec = o.optDouble("startStillHoldSec", d.startStillHoldSec),
            endStillHoldSec = o.optDouble("endStillHoldSec", d.endStillHoldSec),
            watermarkEnabled = o.optBoolean("watermarkEnabled", d.watermarkEnabled),
            watermarkPosition = enumOrDefault(o.optString("watermarkPosition"), d.watermarkPosition),
            watermarkOpacity = o.optDouble("watermarkOpacity", d.watermarkOpacity.toDouble()).toFloat(),
            dateOverlayEnabled = o.optBoolean("dateOverlayEnabled", d.dateOverlayEnabled),
            includeLocationMetadata = o.optBoolean("includeLocationMetadata", d.includeLocationMetadata),
            backgroundExport = o.optBoolean("backgroundExport", d.backgroundExport),
            keepScreenOn = o.optBoolean("keepScreenOn", d.keepScreenOn),
            saveProjectWithExport = o.optBoolean("saveProjectWithExport", d.saveProjectWithExport),
        )
    }

    fun encodeOverrides(ov: ClipOverrides): JSONObject = JSONObject().apply {
        ov.speedOverride?.let { put("speedOverride", it.toDouble()) }
        put("reversed", ov.reversed)
        put("speedRampAtKeyFrame", ov.speedRampAtKeyFrame)
        ov.filterId?.let { put("filterId", it) }
        put("filterIntensity", ov.filterIntensity.toDouble())
        put("panX", ov.panX.toDouble())
        put("panY", ov.panY.toDouble())
        put("muted", ov.muted)
        ov.customKeyFrameUs?.let { put("customKeyFrameUs", it) }
        ov.manualDurationSec?.let { put("manualDurationSec", it) }
        put("lockedManual", ov.lockedManual)
        ov.transitionOutOverride?.let { put("transitionOutOverride", it.name) }
    }

    fun decodeOverrides(o: JSONObject): ClipOverrides = ClipOverrides(
        speedOverride = if (o.has("speedOverride")) o.getDouble("speedOverride").toFloat() else null,
        reversed = o.optBoolean("reversed", false),
        speedRampAtKeyFrame = o.optBoolean("speedRampAtKeyFrame", false),
        filterId = o.optString("filterId").takeIf { it.isNotBlank() },
        filterIntensity = o.optDouble("filterIntensity", 1.0).toFloat(),
        panX = o.optDouble("panX", 0.0).toFloat(),
        panY = o.optDouble("panY", 0.0).toFloat(),
        muted = o.optBoolean("muted", false),
        customKeyFrameUs = if (o.has("customKeyFrameUs")) o.getLong("customKeyFrameUs") else null,
        manualDurationSec = if (o.has("manualDurationSec")) o.getDouble("manualDurationSec") else null,
        lockedManual = o.optBoolean("lockedManual", false),
        transitionOutOverride = o.optString("transitionOutOverride").takeIf { it.isNotBlank() }?.let {
            runCatching { TransitionKind.valueOf(it) }.getOrNull()
        },
    )

    private inline fun <reified T : Enum<T>> enumOrDefault(name: String, default: T): T =
        runCatching { enumValueOf<T>(name) }.getOrDefault(default)
}

/** Stores user-saved Live to Video presets ("Reels 20 s 1080p60", etc.). */
@Singleton
class PresetRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val file: File
        get() = File(context.filesDir, "ltv_presets.json")

    private val _presets = MutableStateFlow<List<SavedPreset>>(loadAll())
    val presets: StateFlow<List<SavedPreset>> = _presets.asStateFlow()

    fun savePreset(name: String, settings: ExportSettings): SavedPreset {
        val preset = SavedPreset(
            id = UUID.randomUUID().toString(),
            name = name.trim().ifBlank { "Custom Preset" },
            settings = settings,
        )
        val updated = (_presets.value + preset).sortedByDescending { it.createdAtMs }
        persist(updated)
        _presets.value = updated
        return preset
    }

    fun deletePreset(id: String) {
        val updated = _presets.value.filterNot { it.id == id }
        persist(updated)
        _presets.value = updated
    }

    private fun loadAll(): List<SavedPreset> = runCatching {
        if (!file.isFile) return defaultStarterPresets()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            SavedPreset(
                id = o.getString("id"),
                name = o.getString("name"),
                settings = LiveToVideoJsonCodec.decodeSettings(o.getJSONObject("settings")),
                createdAtMs = o.optLong("createdAtMs", 0L),
            )
        }
    }.getOrElse { defaultStarterPresets() }

    private fun persist(list: List<SavedPreset>) {
        runCatching {
            val arr = JSONArray()
            for (p in list) {
                arr.put(
                    JSONObject().apply {
                        put("id", p.id)
                        put("name", p.name)
                        put("createdAtMs", p.createdAtMs)
                        put("settings", LiveToVideoJsonCodec.encodeSettings(p.settings))
                    },
                )
            }
            file.writeText(arr.toString())
        }
    }

    private fun defaultStarterPresets(): List<SavedPreset> = listOf(
        SavedPreset(
            id = "builtin_reels_20",
            name = "Reels 20 s · 1080p60",
            settings = ExportSettings(targetDurationSec = 20.0, aspectPreset = AspectPreset.RATIO_9_16, fps = 60),
        ),
        SavedPreset(
            id = "builtin_shorts_60",
            name = "Shorts 60 s · 1080p30",
            settings = ExportSettings(targetDurationSec = 60.0, aspectPreset = AspectPreset.RATIO_9_16, fps = 30),
        ),
    )
}

/** Stores editable Live to Video projects so users can reopen and re-export at any duration/aspect. */
@Singleton
class ProjectRepository @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val dir: File
        get() = File(context.filesDir, "ltv_projects").apply { mkdirs() }

    private val _projects = MutableStateFlow<List<SavedProject>>(loadAll())
    val projects: StateFlow<List<SavedProject>> = _projects.asStateFlow()

    fun saveProject(project: SavedProject): SavedProject {
        val stamped = project.copy(updatedAtMs = System.currentTimeMillis())
        runCatching {
            val o = JSONObject().apply {
                put("id", stamped.id)
                put("name", stamped.name)
                put("sourceUris", JSONArray(stamped.sourceUris))
                val ovObj = JSONObject()
                stamped.overridesByUri.forEach { (k, v) -> ovObj.put(k, LiveToVideoJsonCodec.encodeOverrides(v)) }
                put("overrides", ovObj)
                put("settings", LiveToVideoJsonCodec.encodeSettings(stamped.settings))
                stamped.lastOutputUri?.let { put("lastOutputUri", it) }
                put("updatedAtMs", stamped.updatedAtMs)
            }
            File(dir, "${stamped.id}.json").writeText(o.toString())
        }
        _projects.value = loadAll()
        return stamped
    }

    fun getProject(id: String): SavedProject? = _projects.value.firstOrNull { it.id == id }
        ?: loadFile(File(dir, "$id.json"))

    fun deleteProject(id: String) {
        File(dir, "$id.json").delete()
        _projects.value = loadAll()
    }

    private fun loadAll(): List<SavedProject> = dir.listFiles()
        ?.filter { it.extension == "json" }
        ?.mapNotNull(::loadFile)
        ?.sortedByDescending { it.updatedAtMs }
        .orEmpty()

    private fun loadFile(file: File): SavedProject? = runCatching {
        if (!file.isFile) return null
        val o = JSONObject(file.readText())
        val urisArr = o.getJSONArray("sourceUris")
        val uris = List(urisArr.length()) { urisArr.getString(it) }
        val ovObj = o.optJSONObject("overrides") ?: JSONObject()
        val overrides = LinkedHashMap<String, ClipOverrides>()
        ovObj.keys().forEach { k ->
            overrides[k] = LiveToVideoJsonCodec.decodeOverrides(ovObj.getJSONObject(k))
        }
        SavedProject(
            id = o.getString("id"),
            name = o.optString("name", "Live Project"),
            sourceUris = uris,
            overridesByUri = overrides,
            settings = LiveToVideoJsonCodec.decodeSettings(o.getJSONObject("settings")),
            lastOutputUri = o.optString("lastOutputUri").takeIf { it.isNotBlank() },
            updatedAtMs = o.optLong("updatedAtMs", file.lastModified()),
        )
    }.getOrNull()
}

/** Tracks live export job states, pause/cancel flags & last-used quick preset settings. */
@Singleton
class ExportJobRepository @Inject constructor() {
    private val _jobs = MutableStateFlow<Map<String, ExportJobState>>(emptyMap())
    val jobs: StateFlow<Map<String, ExportJobState>> = _jobs.asStateFlow()

    private val pausedFlags = ConcurrentHashMap<String, Boolean>()
    private val cancelledFlags = ConcurrentHashMap<String, Boolean>()

    @Volatile var lastUsedSettings: ExportSettings = ExportSettings()

    fun update(state: ExportJobState) {
        _jobs.update { it + (state.jobId to state) }
    }

    fun setPaused(jobId: String, paused: Boolean) {
        pausedFlags[jobId] = paused
    }

    fun isPaused(jobId: String): Boolean = pausedFlags[jobId] == true

    fun cancel(jobId: String) {
        cancelledFlags[jobId] = true
        pausedFlags[jobId] = false
    }

    fun isCancelled(jobId: String): Boolean = cancelledFlags[jobId] == true

    fun clearFlags(jobId: String) {
        pausedFlags.remove(jobId)
        cancelledFlags.remove(jobId)
    }
}

/**
 * In-memory handoff bridge allowing Gallery multi-select, MediaViewer single/quick-loop,
 * Clean Shot burst, and Android Share Sheet to open LiveToVideoScreen with any number of URIs.
 */
@Singleton
class LiveToVideoSessionBridge @Inject constructor() {
    data class LaunchPayload(
        val uris: List<String> = emptyList(),
        val companionVideoByStillUri: Map<String, String> = emptyMap(),
        val initialDurationSec: Double? = null,
        val quickLoopAutoExport: Boolean = false,
        val projectId: String? = null,
        val titleHint: String? = null,
    )

    @Volatile private var pending: LaunchPayload? = null

    fun stage(payload: LaunchPayload) {
        pending = payload
    }

    fun consume(): LaunchPayload? = pending.also { pending = null }
}
