package com.littlekenzy.lumencam.domain.model

import java.util.Locale

/**
 * Pure-Kotlin, R8-proof, forward/backward-compatible codec for [AppSettings].
 *
 * Uses explicit stable wire tokens for every enum so app updates never reset user preferences
 * even across refactors or minification. Missing/unknown fields always fall back cleanly to
 * [AppSettings] defaults.
 */
object SettingsJsonCodec {

    private const val SCHEMA_VERSION = 2

    fun encode(s: AppSettings): String {
        val pairs = linkedMapOf<String, String>(
            "schema" to SCHEMA_VERSION.toString(),
            "tierOverride" to quoteOrNull(s.tierOverride?.let(::encodeTier)),
            "saveRawWithJpeg" to s.saveRawWithJpeg.toString(),
            "geotag" to s.geotag.toString(),
            "showGrid" to s.showGrid.toString(),
            "showLevel" to s.showLevel.toString(),
            "stabilization" to quote(encodeStabilization(s.stabilization)),
            "livePhoto" to s.livePhoto.toString(),
            "superResZoomMode" to quote(encodeSuperResZoomMode(s.superResZoomMode)),
            "force100xZoom" to s.force100xZoom.toString(),
            "videoResolution" to quote(encodeResolution(s.videoResolution)),
            "videoFps" to s.videoFps.toString(),
            "shutterSound" to s.shutterSound.toString(),
            "shutterSoundStyle" to quote(encodeShutterStyle(s.shutterSoundStyle)),
            "shutterVolume" to fmt(s.shutterVolume),
            "haptics" to s.haptics.toString(),
            "themeMode" to quote(encodeTheme(s.themeMode)),
            "showPerformanceHud" to s.showPerformanceHud.toString(),
            "preferCamera2" to s.preferCamera2.toString(),
            "jpegQuality" to s.jpegQuality.toString(),
            "aspectRatio" to quote(encodeAspect(s.aspectRatio)),
            "lastFilterId" to quote(s.lastFilterId),
            "volumeKeyShutter" to s.volumeKeyShutter.toString(),
            "mirrorFrontPhotos" to s.mirrorFrontPhotos.toString(),
            "glassReflectivity" to fmt(s.glassReflectivity),
            "lastCaptureMode" to quote(encodeCaptureMode(s.lastCaptureMode)),
            "flashMode" to quote(encodeFlash(s.flashMode)),
            "timerMode" to quote(encodeTimer(s.timerMode)),
            "hdrEnabled" to s.hdrEnabled.toString(),
            "focusPeaking" to s.focusPeaking.toString(),
            "zebraStripes" to s.zebraStripes.toString(),
            "histogramEnabled" to s.histogramEnabled.toString(),
            "filterIntensity" to fmt(s.filterIntensity),
            "portraitStrength" to fmt(s.portraitStrength),
            "lookAdjustments" to quote(encodeAdjustments(s.lookAdjustments)),
            "toneCurve" to quote(encodeToneCurve(s.toneCurve)),
            "eraserAutoDetect" to s.eraserAutoDetect.toString(),
            "cleanShotDuration" to quote(encodeCleanShotDuration(s.cleanShotDuration)),
            "processingQuality" to quote(encodeProcessingQuality(s.processingQuality)),
            "eraserSaveOriginal" to s.eraserSaveOriginal.toString(),
            "showAiFilledOverlay" to s.showAiFilledOverlay.toString(),
            "lensDirtWarning" to s.lensDirtWarning.toString(),
            "cloudEnhancementEnabled" to s.cloudEnhancementEnabled.toString(),
            "cloudConsentAccepted" to s.cloudConsentAccepted.toString(),
            "ltvDefaultDurationSec" to fmt(s.ltvDefaultDurationSec),
            "ltvDefaultStrategy" to quote(s.ltvDefaultStrategy),
            "ltvDefaultQuality" to quote(s.ltvDefaultQuality),
            "ltvDefaultCodec" to quote(s.ltvDefaultCodec),
            "ltvDefaultFps" to s.ltvDefaultFps.toString(),
            "ltvDefaultAspect" to quote(s.ltvDefaultAspect),
            "ltvAllowSlowMotion" to s.ltvAllowSlowMotion.toString(),
            "ltvAllowStillHold" to s.ltvAllowStillHold.toString(),
            "ltvAllowBounce" to s.ltvAllowBounce.toString(),
            "ltvAllowLoop" to s.ltvAllowLoop.toString(),
            "ltvInterpolation" to quote(s.ltvInterpolation),
            "ltvBackgroundExport" to s.ltvBackgroundExport.toString(),
            "ltvKeepScreenOn" to s.ltvKeepScreenOn.toString(),
            "ltvSaveProject" to s.ltvSaveProject.toString(),
            "lutDefaultIntensity" to fmt(s.lutDefaultIntensity),
            "lutInterpolationMode" to quote(s.lutInterpolationMode),
            "lutPrecisionMode" to quote(s.lutPrecisionMode),
            "lutHdrMode" to quote(s.lutHdrMode),
            "lutWatchFolderEnabled" to s.lutWatchFolderEnabled.toString(),
            "lutMostUsedEnabled" to s.lutMostUsedEnabled.toString(),
            "lutMostUsedShelfSize" to s.lutMostUsedShelfSize.toString(),
            "lutSmartSuggestions" to s.lutSmartSuggestions.toString(),
            "lutCommunityEnabled" to s.lutCommunityEnabled.toString(),
            "lutCommunityWifiOnly" to s.lutCommunityWifiOnly.toString(),
            "lutCommunityRefreshDays" to s.lutCommunityRefreshDays.toString(),
            "lutCommunityCacheLimitMb" to s.lutCommunityCacheLimitMb.toString(),
            "lutDefaultExportFormat" to quote(s.lutDefaultExportFormat),
            "lutDefaultExportCubeSize" to s.lutDefaultExportCubeSize.toString(),
            "lutWriteExifTag" to s.lutWriteExifTag.toString(),
            "lutBakeIntoVideo" to s.lutBakeIntoVideo.toString(),
            "activeLutStudioTemplateId" to quote(s.activeLutStudioTemplateId),
            "activeLutStudioName" to quote(s.activeLutStudioName),
        )
        return pairs.entries.joinToString(prefix = "{", postfix = "}") { (k, v) -> "\"$k\":$v" }
    }

    fun decode(json: String): AppSettings? {
        val map = parseFlatJsonObject(json) ?: return null
        if (map.isEmpty()) return null
        val d = AppSettings()
        return AppSettings(
            tierOverride = map["tierOverride"]?.let(::decodeTier),
            saveRawWithJpeg = map["saveRawWithJpeg"]?.toBooleanStrictOrNull() ?: d.saveRawWithJpeg,
            geotag = map["geotag"]?.toBooleanStrictOrNull() ?: d.geotag,
            showGrid = map["showGrid"]?.toBooleanStrictOrNull() ?: d.showGrid,
            showLevel = map["showLevel"]?.toBooleanStrictOrNull() ?: d.showLevel,
            stabilization = map["stabilization"]?.let(::decodeStabilization) ?: d.stabilization,
            livePhoto = map["livePhoto"]?.toBooleanStrictOrNull() ?: d.livePhoto,
            superResZoomMode = map["superResZoomMode"]?.let(::decodeSuperResZoomMode) ?: d.superResZoomMode,
            force100xZoom = map["force100xZoom"]?.toBooleanStrictOrNull() ?: d.force100xZoom,
            videoResolution = map["videoResolution"]?.let(::decodeResolution) ?: d.videoResolution,
            videoFps = map["videoFps"]?.toIntOrNull()?.coerceIn(24, 120) ?: d.videoFps,
            shutterSound = map["shutterSound"]?.toBooleanStrictOrNull() ?: d.shutterSound,
            shutterSoundStyle = map["shutterSoundStyle"]?.let(::decodeShutterStyle) ?: d.shutterSoundStyle,
            shutterVolume = map["shutterVolume"]?.toFloatOrNull()?.coerceIn(0.10f, 1.0f) ?: d.shutterVolume,
            haptics = map["haptics"]?.toBooleanStrictOrNull() ?: d.haptics,
            themeMode = map["themeMode"]?.let(::decodeTheme) ?: d.themeMode,
            showPerformanceHud = map["showPerformanceHud"]?.toBooleanStrictOrNull() ?: d.showPerformanceHud,
            preferCamera2 = map["preferCamera2"]?.toBooleanStrictOrNull() ?: d.preferCamera2,
            jpegQuality = map["jpegQuality"]?.toIntOrNull()?.coerceIn(50, 100) ?: d.jpegQuality,
            aspectRatio = map["aspectRatio"]?.let(::decodeAspect) ?: d.aspectRatio,
            lastFilterId = map["lastFilterId"]?.takeIf { it.isNotBlank() } ?: d.lastFilterId,
            volumeKeyShutter = map["volumeKeyShutter"]?.toBooleanStrictOrNull() ?: d.volumeKeyShutter,
            mirrorFrontPhotos = map["mirrorFrontPhotos"]?.toBooleanStrictOrNull() ?: d.mirrorFrontPhotos,
            glassReflectivity = map["glassReflectivity"]?.toFloatOrNull()?.coerceIn(0.15f, 0.85f) ?: d.glassReflectivity,
            lastCaptureMode = map["lastCaptureMode"]?.let(::decodeCaptureMode) ?: d.lastCaptureMode,
            flashMode = map["flashMode"]?.let(::decodeFlash) ?: d.flashMode,
            timerMode = map["timerMode"]?.let(::decodeTimer) ?: d.timerMode,
            hdrEnabled = map["hdrEnabled"]?.toBooleanStrictOrNull() ?: d.hdrEnabled,
            focusPeaking = map["focusPeaking"]?.toBooleanStrictOrNull() ?: d.focusPeaking,
            zebraStripes = map["zebraStripes"]?.toBooleanStrictOrNull() ?: d.zebraStripes,
            histogramEnabled = map["histogramEnabled"]?.toBooleanStrictOrNull() ?: d.histogramEnabled,
            filterIntensity = map["filterIntensity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: d.filterIntensity,
            portraitStrength = map["portraitStrength"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: d.portraitStrength,
            lookAdjustments = map["lookAdjustments"]?.let(::decodeAdjustments) ?: d.lookAdjustments,
            toneCurve = map["toneCurve"]?.let(::decodeToneCurve) ?: d.toneCurve,
            eraserAutoDetect = map["eraserAutoDetect"]?.toBooleanStrictOrNull() ?: d.eraserAutoDetect,
            cleanShotDuration = map["cleanShotDuration"]?.let(::decodeCleanShotDuration) ?: d.cleanShotDuration,
            processingQuality = map["processingQuality"]?.let(::decodeProcessingQuality) ?: d.processingQuality,
            eraserSaveOriginal = map["eraserSaveOriginal"]?.toBooleanStrictOrNull() ?: d.eraserSaveOriginal,
            showAiFilledOverlay = map["showAiFilledOverlay"]?.toBooleanStrictOrNull() ?: d.showAiFilledOverlay,
            lensDirtWarning = map["lensDirtWarning"]?.toBooleanStrictOrNull() ?: d.lensDirtWarning,
            cloudEnhancementEnabled = map["cloudEnhancementEnabled"]?.toBooleanStrictOrNull() ?: d.cloudEnhancementEnabled,
            cloudConsentAccepted = map["cloudConsentAccepted"]?.toBooleanStrictOrNull() ?: d.cloudConsentAccepted,
            ltvDefaultDurationSec = map["ltvDefaultDurationSec"]?.toFloatOrNull()?.coerceIn(1f, 300f) ?: d.ltvDefaultDurationSec,
            ltvDefaultStrategy = map["ltvDefaultStrategy"]?.takeIf { it.isNotBlank() } ?: d.ltvDefaultStrategy,
            ltvDefaultQuality = map["ltvDefaultQuality"]?.takeIf { it.isNotBlank() } ?: d.ltvDefaultQuality,
            ltvDefaultCodec = map["ltvDefaultCodec"]?.takeIf { it.isNotBlank() } ?: d.ltvDefaultCodec,
            ltvDefaultFps = map["ltvDefaultFps"]?.toIntOrNull()?.coerceIn(0, 60) ?: d.ltvDefaultFps,
            ltvDefaultAspect = map["ltvDefaultAspect"]?.takeIf { it.isNotBlank() } ?: d.ltvDefaultAspect,
            ltvAllowSlowMotion = map["ltvAllowSlowMotion"]?.toBooleanStrictOrNull() ?: d.ltvAllowSlowMotion,
            ltvAllowStillHold = map["ltvAllowStillHold"]?.toBooleanStrictOrNull() ?: d.ltvAllowStillHold,
            ltvAllowBounce = map["ltvAllowBounce"]?.toBooleanStrictOrNull() ?: d.ltvAllowBounce,
            ltvAllowLoop = map["ltvAllowLoop"]?.toBooleanStrictOrNull() ?: d.ltvAllowLoop,
            ltvInterpolation = map["ltvInterpolation"]?.takeIf { it.isNotBlank() } ?: d.ltvInterpolation,
            ltvBackgroundExport = map["ltvBackgroundExport"]?.toBooleanStrictOrNull() ?: d.ltvBackgroundExport,
            ltvKeepScreenOn = map["ltvKeepScreenOn"]?.toBooleanStrictOrNull() ?: d.ltvKeepScreenOn,
            ltvSaveProject = map["ltvSaveProject"]?.toBooleanStrictOrNull() ?: d.ltvSaveProject,
            lutDefaultIntensity = map["lutDefaultIntensity"]?.toFloatOrNull()?.coerceIn(0f, 1f) ?: d.lutDefaultIntensity,
            lutInterpolationMode = map["lutInterpolationMode"]?.takeIf { it.isNotBlank() } ?: d.lutInterpolationMode,
            lutPrecisionMode = map["lutPrecisionMode"]?.takeIf { it.isNotBlank() } ?: d.lutPrecisionMode,
            lutHdrMode = map["lutHdrMode"]?.takeIf { it.isNotBlank() } ?: d.lutHdrMode,
            lutWatchFolderEnabled = map["lutWatchFolderEnabled"]?.toBooleanStrictOrNull() ?: d.lutWatchFolderEnabled,
            lutMostUsedEnabled = map["lutMostUsedEnabled"]?.toBooleanStrictOrNull() ?: d.lutMostUsedEnabled,
            lutMostUsedShelfSize = map["lutMostUsedShelfSize"]?.toIntOrNull()?.coerceIn(4, 8) ?: d.lutMostUsedShelfSize,
            lutSmartSuggestions = map["lutSmartSuggestions"]?.toBooleanStrictOrNull() ?: d.lutSmartSuggestions,
            lutCommunityEnabled = map["lutCommunityEnabled"]?.toBooleanStrictOrNull() ?: d.lutCommunityEnabled,
            lutCommunityWifiOnly = map["lutCommunityWifiOnly"]?.toBooleanStrictOrNull() ?: d.lutCommunityWifiOnly,
            lutCommunityRefreshDays = map["lutCommunityRefreshDays"]?.toIntOrNull()?.coerceIn(0, 30) ?: d.lutCommunityRefreshDays,
            lutCommunityCacheLimitMb = map["lutCommunityCacheLimitMb"]?.toIntOrNull()?.coerceIn(20, 500) ?: d.lutCommunityCacheLimitMb,
            lutDefaultExportFormat = map["lutDefaultExportFormat"]?.takeIf { it.isNotBlank() } ?: d.lutDefaultExportFormat,
            lutDefaultExportCubeSize = map["lutDefaultExportCubeSize"]?.toIntOrNull()?.takeIf { it in listOf(17, 33, 65) } ?: d.lutDefaultExportCubeSize,
            lutWriteExifTag = map["lutWriteExifTag"]?.toBooleanStrictOrNull() ?: d.lutWriteExifTag,
            lutBakeIntoVideo = map["lutBakeIntoVideo"]?.toBooleanStrictOrNull() ?: d.lutBakeIntoVideo,
            activeLutStudioTemplateId = map["activeLutStudioTemplateId"] ?: d.activeLutStudioTemplateId,
            activeLutStudioName = map["activeLutStudioName"] ?: d.activeLutStudioName,
        )
    }

    // ---- Explicit R8-proof stable enum tokens ----

    fun encodeTier(v: DeviceTier): String = when (v) {
        DeviceTier.LOW -> "LOW"
        DeviceTier.MID -> "MID"
        DeviceTier.HIGH -> "HIGH"
    }
    fun decodeTier(s: String): DeviceTier? = when (s.uppercase(Locale.US)) {
        "LOW" -> DeviceTier.LOW
        "MID" -> DeviceTier.MID
        "HIGH" -> DeviceTier.HIGH
        else -> null
    }

    fun encodeStabilization(v: StabilizationMode): String = when (v) {
        StabilizationMode.OFF -> "OFF"
        StabilizationMode.STANDARD -> "STANDARD"
        StabilizationMode.GYRO_EIS -> "GYRO_EIS"
    }
    fun decodeStabilization(s: String): StabilizationMode? = when (s.uppercase(Locale.US)) {
        "OFF" -> StabilizationMode.OFF
        "STANDARD" -> StabilizationMode.STANDARD
        "GYRO_EIS" -> StabilizationMode.GYRO_EIS
        else -> null
    }

    fun encodeResolution(v: VideoResolution): String = when (v) {
        VideoResolution.HD -> "HD"
        VideoResolution.FHD -> "FHD"
        VideoResolution.UHD -> "UHD"
    }
    fun decodeResolution(s: String): VideoResolution? = when (s.uppercase(Locale.US)) {
        "HD" -> VideoResolution.HD
        "FHD" -> VideoResolution.FHD
        "UHD" -> VideoResolution.UHD
        else -> null
    }

    fun encodeSuperResZoomMode(v: SuperResZoomMode): String = when (v) {
        SuperResZoomMode.AUTO -> "AUTO"
        SuperResZoomMode.ALWAYS -> "ALWAYS"
        SuperResZoomMode.OFF -> "OFF"
    }
    fun decodeSuperResZoomMode(s: String): SuperResZoomMode? = when (s.uppercase(Locale.US)) {
        "AUTO" -> SuperResZoomMode.AUTO
        "ALWAYS" -> SuperResZoomMode.ALWAYS
        "OFF" -> SuperResZoomMode.OFF
        else -> null
    }

    fun encodeShutterStyle(v: ShutterSoundStyle): String = when (v) {
        ShutterSoundStyle.CLASSIC -> "CLASSIC"
        ShutterSoundStyle.SOFT -> "SOFT"
        ShutterSoundStyle.CRISP -> "CRISP"
        ShutterSoundStyle.SYSTEM -> "SYSTEM"
    }
    fun decodeShutterStyle(s: String): ShutterSoundStyle? = when (s.uppercase(Locale.US)) {
        "CLASSIC" -> ShutterSoundStyle.CLASSIC
        "SOFT" -> ShutterSoundStyle.SOFT
        "CRISP" -> ShutterSoundStyle.CRISP
        "SYSTEM" -> ShutterSoundStyle.SYSTEM
        else -> null
    }

    fun encodeTheme(v: ThemeMode): String = when (v) {
        ThemeMode.SYSTEM -> "SYSTEM"
        ThemeMode.LIGHT -> "LIGHT"
        ThemeMode.DARK -> "DARK"
    }
    fun decodeTheme(s: String): ThemeMode? = when (s.uppercase(Locale.US)) {
        "SYSTEM" -> ThemeMode.SYSTEM
        "LIGHT" -> ThemeMode.LIGHT
        "DARK" -> ThemeMode.DARK
        else -> null
    }

    fun encodeAspect(v: AspectRatioMode): String = when (v) {
        AspectRatioMode.RATIO_4_3 -> "RATIO_4_3"
        AspectRatioMode.RATIO_16_9 -> "RATIO_16_9"
        AspectRatioMode.RATIO_1_1 -> "RATIO_1_1"
        AspectRatioMode.FULL -> "FULL"
    }
    fun decodeAspect(s: String): AspectRatioMode? = when (s.uppercase(Locale.US)) {
        "RATIO_4_3" -> AspectRatioMode.RATIO_4_3
        "RATIO_16_9" -> AspectRatioMode.RATIO_16_9
        "RATIO_1_1" -> AspectRatioMode.RATIO_1_1
        "FULL" -> AspectRatioMode.FULL
        else -> null
    }

    fun encodeCaptureMode(v: CaptureMode): String = when (v) {
        CaptureMode.NIGHT -> "NIGHT"
        CaptureMode.CLEAN_SHOT -> "CLEAN_SHOT"
        CaptureMode.PORTRAIT -> "PORTRAIT"
        CaptureMode.PHOTO -> "PHOTO"
        CaptureMode.VIDEO -> "VIDEO"
        CaptureMode.SLOW_MOTION -> "SLOW_MOTION"
        CaptureMode.TIME_LAPSE -> "TIME_LAPSE"
        CaptureMode.PRO -> "PRO"
    }
    fun decodeCaptureMode(s: String): CaptureMode? = when (s.uppercase(Locale.US)) {
        "NIGHT" -> CaptureMode.NIGHT
        "CLEAN_SHOT" -> CaptureMode.CLEAN_SHOT
        "PORTRAIT" -> CaptureMode.PORTRAIT
        "PHOTO" -> CaptureMode.PHOTO
        "VIDEO" -> CaptureMode.VIDEO
        "SLOW_MOTION" -> CaptureMode.SLOW_MOTION
        "TIME_LAPSE" -> CaptureMode.TIME_LAPSE
        "PRO" -> CaptureMode.PRO
        else -> null
    }

    fun encodeCleanShotDuration(v: CleanShotDuration): String = when (v) {
        CleanShotDuration.SMART -> "SMART"
        CleanShotDuration.SEC_3 -> "SEC_3"
        CleanShotDuration.SEC_5 -> "SEC_5"
        CleanShotDuration.SEC_8 -> "SEC_8"
        CleanShotDuration.SEC_15 -> "SEC_15"
        CleanShotDuration.SEC_30 -> "SEC_30"
    }
    fun decodeCleanShotDuration(s: String): CleanShotDuration? = when (s.uppercase(Locale.US)) {
        "SMART" -> CleanShotDuration.SMART
        "SEC_3" -> CleanShotDuration.SEC_3
        "SEC_5" -> CleanShotDuration.SEC_5
        "SEC_8" -> CleanShotDuration.SEC_8
        "SEC_15" -> CleanShotDuration.SEC_15
        "SEC_30" -> CleanShotDuration.SEC_30
        else -> null
    }

    fun encodeProcessingQuality(v: ProcessingQuality): String = when (v) {
        ProcessingQuality.AUTO -> "AUTO"
        ProcessingQuality.FAST -> "FAST"
        ProcessingQuality.BALANCED -> "BALANCED"
        ProcessingQuality.BEST -> "BEST"
    }
    fun decodeProcessingQuality(s: String): ProcessingQuality? = when (s.uppercase(Locale.US)) {
        "AUTO" -> ProcessingQuality.AUTO
        "FAST" -> ProcessingQuality.FAST
        "BALANCED" -> ProcessingQuality.BALANCED
        "BEST" -> ProcessingQuality.BEST
        else -> null
    }

    fun encodeFlash(v: FlashMode): String = when (v) {
        FlashMode.OFF -> "OFF"
        FlashMode.AUTO -> "AUTO"
        FlashMode.ON -> "ON"
        FlashMode.TORCH -> "TORCH"
    }
    fun decodeFlash(s: String): FlashMode? = when (s.uppercase(Locale.US)) {
        "OFF" -> FlashMode.OFF
        "AUTO" -> FlashMode.AUTO
        "ON" -> FlashMode.ON
        "TORCH" -> FlashMode.TORCH
        else -> null
    }

    fun encodeTimer(v: TimerMode): String = when (v) {
        TimerMode.OFF -> "OFF"
        TimerMode.THREE -> "THREE"
        TimerMode.TEN -> "TEN"
    }
    fun decodeTimer(s: String): TimerMode? = when (s.uppercase(Locale.US)) {
        "OFF" -> TimerMode.OFF
        "THREE" -> TimerMode.THREE
        "TEN" -> TimerMode.TEN
        else -> null
    }

    // ---- Compact lossless codecs for LookAdjustments & ToneCurve ----

    fun encodeAdjustments(a: LookAdjustments): String = listOf(
        a.exposure, a.highlights, a.shadows, a.contrast,
        a.vibrance, a.saturation, a.warmth, a.tint,
        a.styleTone, a.styleColor, a.shadowTint, a.highlightTint,
        a.fade, a.vignette, a.grain, a.sharpen,
    ).joinToString(",") { fmt(it) }

    fun decodeAdjustments(s: String): LookAdjustments? {
        if (s.isBlank()) return null
        val p = s.split(',').map { it.toFloatOrNull() ?: return null }
        if (p.size < 16) return null
        return LookAdjustments(
            exposure = p[0], highlights = p[1], shadows = p[2], contrast = p[3],
            vibrance = p[4], saturation = p[5], warmth = p[6], tint = p[7],
            styleTone = p[8], styleColor = p[9], shadowTint = p[10], highlightTint = p[11],
            fade = p[12], vignette = p[13], grain = p[14], sharpen = p[15],
        )
    }

    fun encodeToneCurve(c: ToneCurve): String = listOf(c.master, c.red, c.green, c.blue)
        .joinToString("|") { ch -> ch.joinToString(";") { "${fmt(it.x)}:${fmt(it.y)}" } }

    fun decodeToneCurve(s: String): ToneCurve? {
        if (s.isBlank()) return null
        val channels = s.split('|')
        if (channels.size != 4) return null
        fun parseCh(raw: String): List<CurvePoint>? {
            val pts = raw.split(';').mapNotNull { token ->
                val xy = token.split(':')
                if (xy.size != 2) return@mapNotNull null
                val x = xy[0].toFloatOrNull() ?: return@mapNotNull null
                val y = xy[1].toFloatOrNull() ?: return@mapNotNull null
                CurvePoint(x, y)
            }
            return if (pts.size >= 2) ToneCurve.normalize(pts) else null
        }
        return ToneCurve(
            master = parseCh(channels[0]) ?: ToneCurve.DEFAULT_POINTS,
            red = parseCh(channels[1]) ?: ToneCurve.DEFAULT_POINTS,
            green = parseCh(channels[2]) ?: ToneCurve.DEFAULT_POINTS,
            blue = parseCh(channels[3]) ?: ToneCurve.DEFAULT_POINTS,
        )
    }

    // ---- Minimal flat JSON helper ----

    private fun fmt(v: Float): String = String.format(Locale.US, "%.4f", v)

    private fun quote(s: String): String {
        val sb = StringBuilder(s.length + 2).append('"')
        for (ch in s) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }

    private fun quoteOrNull(s: String?): String = if (s == null) "null" else quote(s)

    private fun parseFlatJsonObject(src: String): Map<String, String?>? {
        val text = src.trim()
        if (!text.startsWith("{") || !text.endsWith("}")) return null
        val out = LinkedHashMap<String, String?>()
        var i = 1
        val n = text.length - 1
        fun skipWs() { while (i < n && text[i].isWhitespace()) i++ }
        fun readStr(): String? {
            if (i >= n || text[i] != '"') return null
            i++
            val sb = StringBuilder()
            while (i < n) {
                val c = text[i++]
                if (c == '"') return sb.toString()
                if (c == '\\' && i < n) {
                    val esc = text[i++]
                    sb.append(when (esc) { 'n' -> '\n'; 'r' -> '\r'; 't' -> '\t'; else -> esc })
                } else {
                    sb.append(c)
                }
            }
            return null
        }
        while (i < n) {
            skipWs()
            if (i >= n) break
            val key = readStr() ?: return null
            skipWs()
            if (i >= n || text[i] != ':') return null
            i++
            skipWs()
            if (i >= n) return null
            val value: String? = if (text[i] == '"') {
                readStr() ?: return null
            } else {
                val start = i
                while (i < n && text[i] != ',' && !text[i].isWhitespace()) i++
                val tok = text.substring(start, i)
                if (tok == "null") null else tok
            }
            out[key] = value
            skipWs()
            if (i < n && text[i] == ',') i++
        }
        return out
    }
}
