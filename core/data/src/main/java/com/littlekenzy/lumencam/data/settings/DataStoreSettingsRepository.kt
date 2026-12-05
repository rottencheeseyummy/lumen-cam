package com.littlekenzy.lumencam.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.DeviceTier
import com.littlekenzy.lumencam.domain.model.ShutterSoundStyle
import com.littlekenzy.lumencam.domain.model.StabilizationMode
import com.littlekenzy.lumencam.domain.model.ThemeMode
import com.littlekenzy.lumencam.domain.model.VideoResolution
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "lumen_settings")

/** DataStore-backed settings. Unknown/corrupt values fall back to defaults instead of crashing. */
class DataStoreSettingsRepository(private val context: Context) : SettingsRepository {

    private object Keys {
        val tier = stringPreferencesKey("tier_override")
        val raw = booleanPreferencesKey("raw_jpeg")
        val geotag = booleanPreferencesKey("geotag")
        val grid = booleanPreferencesKey("grid")
        val level = booleanPreferencesKey("level")
        val stabilization = stringPreferencesKey("stabilization")
        val live = booleanPreferencesKey("live_photo")
        val videoRes = stringPreferencesKey("video_res")
        val videoFps = intPreferencesKey("video_fps")
        val shutterSound = booleanPreferencesKey("shutter_sound")
        val shutterSoundStyle = stringPreferencesKey("shutter_sound_style")
        val shutterVolume = floatPreferencesKey("shutter_volume")
        val haptics = booleanPreferencesKey("haptics")
        val theme = stringPreferencesKey("theme")
        val hud = booleanPreferencesKey("perf_hud")
        val camera2 = booleanPreferencesKey("prefer_camera2")
        val jpegQuality = intPreferencesKey("jpeg_quality")
        val aspect = stringPreferencesKey("aspect")
        val filter = stringPreferencesKey("filter")
        val volumeKey = booleanPreferencesKey("volume_key")
        val mirror = booleanPreferencesKey("mirror_front")
        val glassReflectivity = floatPreferencesKey("glass_reflectivity")
    }

    override val settings: Flow<AppSettings> = context.dataStore.data
        .catch { emit(emptyPreferences()) }
        .map { read(it) }
        .distinctUntilChanged()

    private fun read(p: Preferences): AppSettings {
        val d = AppSettings()
        return AppSettings(
            tierOverride = p[Keys.tier]?.let { enumOrNull<DeviceTier>(it) },
            saveRawWithJpeg = p[Keys.raw] ?: d.saveRawWithJpeg,
            geotag = p[Keys.geotag] ?: d.geotag,
            showGrid = p[Keys.grid] ?: d.showGrid,
            showLevel = p[Keys.level] ?: d.showLevel,
            stabilization = p[Keys.stabilization]?.let { enumOrNull<StabilizationMode>(it) } ?: d.stabilization,
            livePhoto = p[Keys.live] ?: d.livePhoto,
            videoResolution = p[Keys.videoRes]?.let { enumOrNull<VideoResolution>(it) } ?: d.videoResolution,
            videoFps = p[Keys.videoFps] ?: d.videoFps,
            shutterSound = p[Keys.shutterSound] ?: d.shutterSound,
            shutterSoundStyle = p[Keys.shutterSoundStyle]?.let { enumOrNull<ShutterSoundStyle>(it) } ?: d.shutterSoundStyle,
            shutterVolume = (p[Keys.shutterVolume] ?: d.shutterVolume).coerceIn(0.10f, 1.0f),
            haptics = p[Keys.haptics] ?: d.haptics,
            themeMode = p[Keys.theme]?.let { enumOrNull<ThemeMode>(it) } ?: d.themeMode,
            showPerformanceHud = p[Keys.hud] ?: d.showPerformanceHud,
            preferCamera2 = p[Keys.camera2] ?: d.preferCamera2,
            jpegQuality = p[Keys.jpegQuality] ?: d.jpegQuality,
            aspectRatio = p[Keys.aspect]?.let { enumOrNull<AspectRatioMode>(it) } ?: d.aspectRatio,
            lastFilterId = p[Keys.filter] ?: d.lastFilterId,
            volumeKeyShutter = p[Keys.volumeKey] ?: d.volumeKeyShutter,
            mirrorFrontPhotos = p[Keys.mirror] ?: d.mirrorFrontPhotos,
            glassReflectivity = (p[Keys.glassReflectivity] ?: d.glassReflectivity).coerceIn(0.15f, 0.85f),
        )
    }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val current = read(p)
            val n = transform(current)
            val tier = n.tierOverride
            if (tier == null) p.remove(Keys.tier) else p[Keys.tier] = tier.name
            p[Keys.raw] = n.saveRawWithJpeg
            p[Keys.geotag] = n.geotag
            p[Keys.grid] = n.showGrid
            p[Keys.level] = n.showLevel
            p[Keys.stabilization] = n.stabilization.name
            p[Keys.live] = n.livePhoto
            p[Keys.videoRes] = n.videoResolution.name
            p[Keys.videoFps] = n.videoFps
            p[Keys.shutterSound] = n.shutterSound
            p[Keys.shutterSoundStyle] = n.shutterSoundStyle.name
            p[Keys.shutterVolume] = n.shutterVolume.coerceIn(0.10f, 1.0f)
            p[Keys.haptics] = n.haptics
            p[Keys.theme] = n.themeMode.name
            p[Keys.hud] = n.showPerformanceHud
            p[Keys.camera2] = n.preferCamera2
            p[Keys.jpegQuality] = n.jpegQuality
            p[Keys.aspect] = n.aspectRatio.name
            p[Keys.filter] = n.lastFilterId
            p[Keys.volumeKey] = n.volumeKeyShutter
            p[Keys.mirror] = n.mirrorFrontPhotos
            p[Keys.glassReflectivity] = n.glassReflectivity
        }
    }

    private inline fun <reified T : Enum<T>> enumOrNull(name: String): T? =
        runCatching { enumValueOf<T>(name) }.getOrNull()
}
