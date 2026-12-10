package com.littlekenzy.lumencam.data.settings

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.littlekenzy.lumencam.domain.model.AppSettings
import com.littlekenzy.lumencam.domain.model.SettingsJsonCodec
import com.littlekenzy.lumencam.domain.repository.SettingsRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.File

private const val TAG = "LumenSettingsRepo"
private const val MIRROR_PREFS = "lumen_settings_mirror"
private const val MIRROR_KEY_JSON = "settings_json"
private const val BACKUP_FILE = "lumen_settings_backup.json"
private const val TIER_AUTO_SENTINEL = "AUTO"

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "lumen_settings")

/**
 * Update-proof settings storage backed by Jetpack DataStore + dual atomic JSON mirrors
 * (`filesDir/lumen_settings_backup.json` and `SharedPreferences`).
 *
 * Guarantees user preferences survive every app update:
 * - Uses R8-proof explicit tokens via [SettingsJsonCodec] (immune to enum obfuscation).
 * - Mirrors every write atomically to JSON file + SharedPreferences.
 * - If DataStore is ever empty or unreadable after an update/crash, automatically recovers
 *   from the mirror backup instead of resetting to factory defaults.
 */
class DataStoreSettingsRepository(private val context: Context) : SettingsRepository {

    private val mirrorPrefs by lazy { context.getSharedPreferences(MIRROR_PREFS, Context.MODE_PRIVATE) }
    private val backupFile by lazy { File(context.filesDir, BACKUP_FILE) }

    private object Keys {
        val tier = stringPreferencesKey("tier_override")
        val raw = booleanPreferencesKey("raw_jpeg")
        val geotag = booleanPreferencesKey("geotag")
        val grid = booleanPreferencesKey("grid")
        val level = booleanPreferencesKey("level")
        val stabilization = stringPreferencesKey("stabilization")
        val live = booleanPreferencesKey("live_photo")
        val superResZoomMode = stringPreferencesKey("super_res_zoom_mode")
        val force100xZoom = booleanPreferencesKey("force_100x_zoom")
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
        // Persisted viewfinder & camera controls
        val captureMode = stringPreferencesKey("last_capture_mode")
        val flashMode = stringPreferencesKey("flash_mode")
        val timerMode = stringPreferencesKey("timer_mode")
        val hdrEnabled = booleanPreferencesKey("hdr_enabled")
        val focusPeaking = booleanPreferencesKey("focus_peaking")
        val zebraStripes = booleanPreferencesKey("zebra_stripes")
        val histogramEnabled = booleanPreferencesKey("histogram_enabled")
        val filterIntensity = floatPreferencesKey("filter_intensity")
        val portraitStrength = floatPreferencesKey("portrait_strength")
        val lookAdjustments = stringPreferencesKey("look_adjustments")
        val toneCurve = stringPreferencesKey("tone_curve")
        // Magic Eraser & Clean Shot
        val eraserAutoDetect = booleanPreferencesKey("eraser_auto_detect")
        val cleanShotDuration = stringPreferencesKey("clean_shot_duration")
        val processingQuality = stringPreferencesKey("processing_quality")
        val eraserSaveOriginal = booleanPreferencesKey("eraser_save_original")
        val showAiFilledOverlay = booleanPreferencesKey("show_ai_filled_overlay")
        val lensDirtWarning = booleanPreferencesKey("lens_dirt_warning")
        val cloudEnhancementEnabled = booleanPreferencesKey("cloud_enhancement_enabled")
        val cloudConsentAccepted = booleanPreferencesKey("cloud_consent_accepted")
        // Live to Video
        val ltvDefaultDurationSec = floatPreferencesKey("ltv_default_duration")
        val ltvDefaultStrategy = stringPreferencesKey("ltv_default_strategy")
        val ltvDefaultQuality = stringPreferencesKey("ltv_default_quality")
        val ltvDefaultCodec = stringPreferencesKey("ltv_default_codec")
        val ltvDefaultFps = intPreferencesKey("ltv_default_fps")
        val ltvDefaultAspect = stringPreferencesKey("ltv_default_aspect")
        val ltvAllowSlowMotion = booleanPreferencesKey("ltv_allow_slow")
        val ltvAllowStillHold = booleanPreferencesKey("ltv_allow_hold")
        val ltvAllowBounce = booleanPreferencesKey("ltv_allow_bounce")
        val ltvAllowLoop = booleanPreferencesKey("ltv_allow_loop")
        val ltvInterpolation = stringPreferencesKey("ltv_interpolation")
        val ltvBackgroundExport = booleanPreferencesKey("ltv_background_export")
        val ltvKeepScreenOn = booleanPreferencesKey("ltv_keep_screen_on")
        val ltvSaveProject = booleanPreferencesKey("ltv_save_project")
        // LUT Studio
        val lutDefaultIntensity = floatPreferencesKey("lut_default_intensity")
        val lutInterpolationMode = stringPreferencesKey("lut_interp_mode")
        val lutPrecisionMode = stringPreferencesKey("lut_precision_mode")
        val lutHdrMode = stringPreferencesKey("lut_hdr_mode")
        val lutWatchFolderEnabled = booleanPreferencesKey("lut_watch_folder")
        val lutMostUsedEnabled = booleanPreferencesKey("lut_most_used")
        val lutMostUsedShelfSize = intPreferencesKey("lut_shelf_size")
        val lutSmartSuggestions = booleanPreferencesKey("lut_smart_suggestions")
        val lutCommunityEnabled = booleanPreferencesKey("lut_community_enabled")
        val lutCommunityWifiOnly = booleanPreferencesKey("lut_community_wifi")
        val lutCommunityRefreshDays = intPreferencesKey("lut_community_refresh_days")
        val lutCommunityCacheLimitMb = intPreferencesKey("lut_community_cache_mb")
        val lutDefaultExportFormat = stringPreferencesKey("lut_export_format")
        val lutDefaultExportCubeSize = intPreferencesKey("lut_export_cube_size")
        val lutWriteExifTag = booleanPreferencesKey("lut_write_exif")
        val lutBakeIntoVideo = booleanPreferencesKey("lut_bake_video")
        val activeLutStudioTemplateId = stringPreferencesKey("lut_active_tpl_id")
        val activeLutStudioName = stringPreferencesKey("lut_active_name")
    }

    override val settings: Flow<AppSettings> = context.dataStore.data
        .catch { err ->
            Log.w(TAG, "DataStore read failed, falling back to mirror backup", err)
            emit(emptyPreferences())
        }
        .map { p ->
            if (p.asMap().isEmpty()) {
                readMirrorBackup() ?: AppSettings()
            } else {
                val parsed = read(p)
                // Keep mirror in sync on first read after upgrading from older builds.
                if (!backupFile.exists()) writeMirrorBackup(parsed)
                parsed
            }
        }
        .distinctUntilChanged()

    private fun read(p: Preferences): AppSettings {
        val d = readMirrorBackup() ?: AppSettings()
        val rawTier = p[Keys.tier]
        val resolvedTier = when {
            rawTier == null -> d.tierOverride
            rawTier.equals(TIER_AUTO_SENTINEL, ignoreCase = true) -> null
            else -> SettingsJsonCodec.decodeTier(rawTier) ?: d.tierOverride
        }
        return AppSettings(
            tierOverride = resolvedTier,
            saveRawWithJpeg = p[Keys.raw] ?: d.saveRawWithJpeg,
            geotag = p[Keys.geotag] ?: d.geotag,
            showGrid = p[Keys.grid] ?: d.showGrid,
            showLevel = p[Keys.level] ?: d.showLevel,
            stabilization = p[Keys.stabilization]?.let(SettingsJsonCodec::decodeStabilization) ?: d.stabilization,
            livePhoto = p[Keys.live] ?: d.livePhoto,
            superResZoomMode = p[Keys.superResZoomMode]?.let(SettingsJsonCodec::decodeSuperResZoomMode) ?: d.superResZoomMode,
            force100xZoom = p[Keys.force100xZoom] ?: d.force100xZoom,
            videoResolution = p[Keys.videoRes]?.let(SettingsJsonCodec::decodeResolution) ?: d.videoResolution,
            videoFps = p[Keys.videoFps] ?: d.videoFps,
            shutterSound = p[Keys.shutterSound] ?: d.shutterSound,
            shutterSoundStyle = p[Keys.shutterSoundStyle]?.let(SettingsJsonCodec::decodeShutterStyle) ?: d.shutterSoundStyle,
            shutterVolume = (p[Keys.shutterVolume] ?: d.shutterVolume).coerceIn(0.10f, 1.0f),
            haptics = p[Keys.haptics] ?: d.haptics,
            themeMode = p[Keys.theme]?.let(SettingsJsonCodec::decodeTheme) ?: d.themeMode,
            showPerformanceHud = p[Keys.hud] ?: d.showPerformanceHud,
            preferCamera2 = p[Keys.camera2] ?: d.preferCamera2,
            jpegQuality = p[Keys.jpegQuality] ?: d.jpegQuality,
            aspectRatio = p[Keys.aspect]?.let(SettingsJsonCodec::decodeAspect) ?: d.aspectRatio,
            lastFilterId = p[Keys.filter] ?: d.lastFilterId,
            volumeKeyShutter = p[Keys.volumeKey] ?: d.volumeKeyShutter,
            mirrorFrontPhotos = p[Keys.mirror] ?: d.mirrorFrontPhotos,
            glassReflectivity = (p[Keys.glassReflectivity] ?: d.glassReflectivity).coerceIn(0.15f, 0.85f),
            lastCaptureMode = p[Keys.captureMode]?.let(SettingsJsonCodec::decodeCaptureMode) ?: d.lastCaptureMode,
            flashMode = p[Keys.flashMode]?.let(SettingsJsonCodec::decodeFlash) ?: d.flashMode,
            timerMode = p[Keys.timerMode]?.let(SettingsJsonCodec::decodeTimer) ?: d.timerMode,
            hdrEnabled = p[Keys.hdrEnabled] ?: d.hdrEnabled,
            focusPeaking = p[Keys.focusPeaking] ?: d.focusPeaking,
            zebraStripes = p[Keys.zebraStripes] ?: d.zebraStripes,
            histogramEnabled = p[Keys.histogramEnabled] ?: d.histogramEnabled,
            filterIntensity = (p[Keys.filterIntensity] ?: d.filterIntensity).coerceIn(0f, 1f),
            portraitStrength = (p[Keys.portraitStrength] ?: d.portraitStrength).coerceIn(0f, 1f),
            lookAdjustments = p[Keys.lookAdjustments]?.let(SettingsJsonCodec::decodeAdjustments) ?: d.lookAdjustments,
            toneCurve = p[Keys.toneCurve]?.let(SettingsJsonCodec::decodeToneCurve) ?: d.toneCurve,
            eraserAutoDetect = p[Keys.eraserAutoDetect] ?: d.eraserAutoDetect,
            cleanShotDuration = p[Keys.cleanShotDuration]?.let(SettingsJsonCodec::decodeCleanShotDuration) ?: d.cleanShotDuration,
            processingQuality = p[Keys.processingQuality]?.let(SettingsJsonCodec::decodeProcessingQuality) ?: d.processingQuality,
            eraserSaveOriginal = p[Keys.eraserSaveOriginal] ?: d.eraserSaveOriginal,
            showAiFilledOverlay = p[Keys.showAiFilledOverlay] ?: d.showAiFilledOverlay,
            lensDirtWarning = p[Keys.lensDirtWarning] ?: d.lensDirtWarning,
            cloudEnhancementEnabled = p[Keys.cloudEnhancementEnabled] ?: d.cloudEnhancementEnabled,
            cloudConsentAccepted = p[Keys.cloudConsentAccepted] ?: d.cloudConsentAccepted,
            ltvDefaultDurationSec = p[Keys.ltvDefaultDurationSec] ?: d.ltvDefaultDurationSec,
            ltvDefaultStrategy = p[Keys.ltvDefaultStrategy] ?: d.ltvDefaultStrategy,
            ltvDefaultQuality = p[Keys.ltvDefaultQuality] ?: d.ltvDefaultQuality,
            ltvDefaultCodec = p[Keys.ltvDefaultCodec] ?: d.ltvDefaultCodec,
            ltvDefaultFps = p[Keys.ltvDefaultFps] ?: d.ltvDefaultFps,
            ltvDefaultAspect = p[Keys.ltvDefaultAspect] ?: d.ltvDefaultAspect,
            ltvAllowSlowMotion = p[Keys.ltvAllowSlowMotion] ?: d.ltvAllowSlowMotion,
            ltvAllowStillHold = p[Keys.ltvAllowStillHold] ?: d.ltvAllowStillHold,
            ltvAllowBounce = p[Keys.ltvAllowBounce] ?: d.ltvAllowBounce,
            ltvAllowLoop = p[Keys.ltvAllowLoop] ?: d.ltvAllowLoop,
            ltvInterpolation = p[Keys.ltvInterpolation] ?: d.ltvInterpolation,
            ltvBackgroundExport = p[Keys.ltvBackgroundExport] ?: d.ltvBackgroundExport,
            ltvKeepScreenOn = p[Keys.ltvKeepScreenOn] ?: d.ltvKeepScreenOn,
            ltvSaveProject = p[Keys.ltvSaveProject] ?: d.ltvSaveProject,
            lutDefaultIntensity = (p[Keys.lutDefaultIntensity] ?: d.lutDefaultIntensity).coerceIn(0f, 1f),
            lutInterpolationMode = p[Keys.lutInterpolationMode] ?: d.lutInterpolationMode,
            lutPrecisionMode = p[Keys.lutPrecisionMode] ?: d.lutPrecisionMode,
            lutHdrMode = p[Keys.lutHdrMode] ?: d.lutHdrMode,
            lutWatchFolderEnabled = p[Keys.lutWatchFolderEnabled] ?: d.lutWatchFolderEnabled,
            lutMostUsedEnabled = p[Keys.lutMostUsedEnabled] ?: d.lutMostUsedEnabled,
            lutMostUsedShelfSize = (p[Keys.lutMostUsedShelfSize] ?: d.lutMostUsedShelfSize).coerceIn(4, 8),
            lutSmartSuggestions = p[Keys.lutSmartSuggestions] ?: d.lutSmartSuggestions,
            lutCommunityEnabled = p[Keys.lutCommunityEnabled] ?: d.lutCommunityEnabled,
            lutCommunityWifiOnly = p[Keys.lutCommunityWifiOnly] ?: d.lutCommunityWifiOnly,
            lutCommunityRefreshDays = (p[Keys.lutCommunityRefreshDays] ?: d.lutCommunityRefreshDays).coerceIn(0, 30),
            lutCommunityCacheLimitMb = (p[Keys.lutCommunityCacheLimitMb] ?: d.lutCommunityCacheLimitMb).coerceIn(20, 500),
            lutDefaultExportFormat = p[Keys.lutDefaultExportFormat] ?: d.lutDefaultExportFormat,
            lutDefaultExportCubeSize = p[Keys.lutDefaultExportCubeSize] ?: d.lutDefaultExportCubeSize,
            lutWriteExifTag = p[Keys.lutWriteExifTag] ?: d.lutWriteExifTag,
            lutBakeIntoVideo = p[Keys.lutBakeIntoVideo] ?: d.lutBakeIntoVideo,
            activeLutStudioTemplateId = p[Keys.activeLutStudioTemplateId] ?: d.activeLutStudioTemplateId,
            activeLutStudioName = p[Keys.activeLutStudioName] ?: d.activeLutStudioName,
        )
    }

    override suspend fun update(transform: (AppSettings) -> AppSettings) {
        context.dataStore.edit { p ->
            val current = if (p.asMap().isEmpty()) readMirrorBackup() ?: AppSettings() else read(p)
            val n = transform(current)
            writeToPrefs(p, n)
            // Update mirror synchronously inside the edit transaction BEFORE DataStore emits
            // to collectors so read(p) never observes a stale mirror value.
            writeMirrorBackup(n)
        }
    }

    private fun writeToPrefs(p: MutablePreferences, n: AppSettings) {
        val tier = n.tierOverride
        p[Keys.tier] = if (tier == null) TIER_AUTO_SENTINEL else SettingsJsonCodec.encodeTier(tier)
        p[Keys.raw] = n.saveRawWithJpeg
        p[Keys.geotag] = n.geotag
        p[Keys.grid] = n.showGrid
        p[Keys.level] = n.showLevel
        p[Keys.stabilization] = SettingsJsonCodec.encodeStabilization(n.stabilization)
        p[Keys.live] = n.livePhoto
        p[Keys.superResZoomMode] = SettingsJsonCodec.encodeSuperResZoomMode(n.superResZoomMode)
        p[Keys.force100xZoom] = n.force100xZoom
        p[Keys.videoRes] = SettingsJsonCodec.encodeResolution(n.videoResolution)
        p[Keys.videoFps] = n.videoFps
        p[Keys.shutterSound] = n.shutterSound
        p[Keys.shutterSoundStyle] = SettingsJsonCodec.encodeShutterStyle(n.shutterSoundStyle)
        p[Keys.shutterVolume] = n.shutterVolume.coerceIn(0.10f, 1.0f)
        p[Keys.haptics] = n.haptics
        p[Keys.theme] = SettingsJsonCodec.encodeTheme(n.themeMode)
        p[Keys.hud] = n.showPerformanceHud
        p[Keys.camera2] = n.preferCamera2
        p[Keys.jpegQuality] = n.jpegQuality
        p[Keys.aspect] = SettingsJsonCodec.encodeAspect(n.aspectRatio)
        p[Keys.filter] = n.lastFilterId
        p[Keys.volumeKey] = n.volumeKeyShutter
        p[Keys.mirror] = n.mirrorFrontPhotos
        p[Keys.glassReflectivity] = n.glassReflectivity.coerceIn(0.15f, 0.85f)
        p[Keys.captureMode] = SettingsJsonCodec.encodeCaptureMode(n.lastCaptureMode)
        p[Keys.flashMode] = SettingsJsonCodec.encodeFlash(n.flashMode)
        p[Keys.timerMode] = SettingsJsonCodec.encodeTimer(n.timerMode)
        p[Keys.hdrEnabled] = n.hdrEnabled
        p[Keys.focusPeaking] = n.focusPeaking
        p[Keys.zebraStripes] = n.zebraStripes
        p[Keys.histogramEnabled] = n.histogramEnabled
        p[Keys.filterIntensity] = n.filterIntensity.coerceIn(0f, 1f)
        p[Keys.portraitStrength] = n.portraitStrength.coerceIn(0f, 1f)
        p[Keys.lookAdjustments] = SettingsJsonCodec.encodeAdjustments(n.lookAdjustments)
        p[Keys.toneCurve] = SettingsJsonCodec.encodeToneCurve(n.toneCurve)
        p[Keys.eraserAutoDetect] = n.eraserAutoDetect
        p[Keys.cleanShotDuration] = SettingsJsonCodec.encodeCleanShotDuration(n.cleanShotDuration)
        p[Keys.processingQuality] = SettingsJsonCodec.encodeProcessingQuality(n.processingQuality)
        p[Keys.eraserSaveOriginal] = n.eraserSaveOriginal
        p[Keys.showAiFilledOverlay] = n.showAiFilledOverlay
        p[Keys.lensDirtWarning] = n.lensDirtWarning
        p[Keys.cloudEnhancementEnabled] = n.cloudEnhancementEnabled
        p[Keys.cloudConsentAccepted] = n.cloudConsentAccepted
        p[Keys.ltvDefaultDurationSec] = n.ltvDefaultDurationSec
        p[Keys.ltvDefaultStrategy] = n.ltvDefaultStrategy
        p[Keys.ltvDefaultQuality] = n.ltvDefaultQuality
        p[Keys.ltvDefaultCodec] = n.ltvDefaultCodec
        p[Keys.ltvDefaultFps] = n.ltvDefaultFps
        p[Keys.ltvDefaultAspect] = n.ltvDefaultAspect
        p[Keys.ltvAllowSlowMotion] = n.ltvAllowSlowMotion
        p[Keys.ltvAllowStillHold] = n.ltvAllowStillHold
        p[Keys.ltvAllowBounce] = n.ltvAllowBounce
        p[Keys.ltvAllowLoop] = n.ltvAllowLoop
        p[Keys.ltvInterpolation] = n.ltvInterpolation
        p[Keys.ltvBackgroundExport] = n.ltvBackgroundExport
        p[Keys.ltvKeepScreenOn] = n.ltvKeepScreenOn
        p[Keys.ltvSaveProject] = n.ltvSaveProject
        p[Keys.lutDefaultIntensity] = n.lutDefaultIntensity.coerceIn(0f, 1f)
        p[Keys.lutInterpolationMode] = n.lutInterpolationMode
        p[Keys.lutPrecisionMode] = n.lutPrecisionMode
        p[Keys.lutHdrMode] = n.lutHdrMode
        p[Keys.lutWatchFolderEnabled] = n.lutWatchFolderEnabled
        p[Keys.lutMostUsedEnabled] = n.lutMostUsedEnabled
        p[Keys.lutMostUsedShelfSize] = n.lutMostUsedShelfSize.coerceIn(4, 8)
        p[Keys.lutSmartSuggestions] = n.lutSmartSuggestions
        p[Keys.lutCommunityEnabled] = n.lutCommunityEnabled
        p[Keys.lutCommunityWifiOnly] = n.lutCommunityWifiOnly
        p[Keys.lutCommunityRefreshDays] = n.lutCommunityRefreshDays.coerceIn(0, 30)
        p[Keys.lutCommunityCacheLimitMb] = n.lutCommunityCacheLimitMb.coerceIn(20, 500)
        p[Keys.lutDefaultExportFormat] = n.lutDefaultExportFormat
        p[Keys.lutDefaultExportCubeSize] = n.lutDefaultExportCubeSize
        p[Keys.lutWriteExifTag] = n.lutWriteExifTag
        p[Keys.lutBakeIntoVideo] = n.lutBakeIntoVideo
        p[Keys.activeLutStudioTemplateId] = n.activeLutStudioTemplateId
        p[Keys.activeLutStudioName] = n.activeLutStudioName
    }

    private fun readMirrorBackup(): AppSettings? {
        runCatching {
            if (backupFile.exists()) {
                val decoded = SettingsJsonCodec.decode(backupFile.readText(Charsets.UTF_8))
                if (decoded != null) return decoded
            }
        }
        return runCatching {
            mirrorPrefs.getString(MIRROR_KEY_JSON, null)?.let(SettingsJsonCodec::decode)
        }.getOrNull()
    }

    private fun writeMirrorBackup(s: AppSettings) {
        val json = SettingsJsonCodec.encode(s)
        runCatching {
            mirrorPrefs.edit().putString(MIRROR_KEY_JSON, json).apply()
        }
        runCatching {
            val tmp = File(context.filesDir, "$BACKUP_FILE.tmp")
            tmp.writeText(json, Charsets.UTF_8)
            if (!tmp.renameTo(backupFile)) {
                tmp.copyTo(backupFile, overwrite = true)
                tmp.delete()
            }
        }
    }
}
