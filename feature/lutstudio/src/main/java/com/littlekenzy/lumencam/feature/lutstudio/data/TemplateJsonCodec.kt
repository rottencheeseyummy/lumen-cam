package com.littlekenzy.lumencam.feature.lutstudio.data

import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.ColorSpaceProfile
import com.littlekenzy.lumencam.domain.model.HdrLutMode
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.SettingsJsonCodec
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.domain.model.VideoResolution
import com.littlekenzy.lumencam.feature.lutstudio.domain.FilmGrainSize
import com.littlekenzy.lumencam.feature.lutstudio.domain.LetterboxPreset
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.LutStackEntry
import com.littlekenzy.lumencam.feature.lutstudio.domain.SceneHint
import com.littlekenzy.lumencam.feature.lutstudio.domain.TemplateApplyScope
import org.json.JSONArray
import org.json.JSONObject

/**
 * Lossless, R8-proof JSON serializer for [LookTemplate] using Android's `org.json`
 * (used inside Room `TemplateEntity`, `.lmlut` `look.json`, and template backup bundles).
 */
object TemplateJsonCodec {

    fun encode(t: LookTemplate): String {
        val o = JSONObject()
        o.put("id", t.id)
        o.put("name", t.name)
        o.put("category", t.category)
        o.put("description", t.description)
        o.put("author", t.author)
        o.put("licence", t.licence)
        o.put("isBuiltIn", t.isBuiltIn)
        o.put("tags", JSONArray(t.tags))
        o.put("colourLabelHex", t.colourLabelHex)
        o.put("applyScope", t.applyScope.name)
        o.put("applyOnLaunch", t.applyOnLaunch)
        o.put("isFavourite", t.isFavourite)
        o.put("isPinned", t.isPinned)
        o.put("pinnedOrder", t.pinnedOrder)
        o.put("coverSwatchStart", t.coverSwatchStart)
        o.put("coverSwatchEnd", t.coverSwatchEnd)
        o.put("thumbnailPath", t.thumbnailPath ?: "")
        // Colour
        o.put("builtInFilterId", t.builtInFilterId)
        val stackArr = JSONArray()
        t.lutStack.forEach { layer ->
            stackArr.put(
                JSONObject().apply {
                    put("lutId", layer.lutId)
                    put("title", layer.title)
                    put("intensity", layer.intensity.toDouble())
                    put("inputSpace", layer.inputSpace.name)
                    put("enabled", layer.enabled)
                },
            )
        }
        o.put("lutStack", stackArr)
        o.put("lutIntensity", t.lutIntensity.toDouble())
        o.put("inputSpace", t.inputSpace.name)
        o.put("adjustments", SettingsJsonCodec.encodeAdjustments(t.adjustments))
        o.put("toneCurve", SettingsJsonCodec.encodeToneCurve(t.toneCurve))
        o.put("hueSatWeights", JSONArray(t.hueSatWeights.map { it.toDouble() }))
        o.put("skinToneProtect", t.skinToneProtect.toDouble())
        // Quality
        o.put("photoFormat", t.photoFormat)
        o.put("photoQuality", t.photoQuality)
        o.put("photoResolution", t.photoResolution)
        o.put("videoResolution", SettingsJsonCodec.encodeResolution(t.videoResolution))
        o.put("videoFps", t.videoFps)
        o.put("videoCodec", t.videoCodec)
        o.put("bitDepth", t.bitDepth)
        o.put("videoBitratePreset", t.videoBitratePreset)
        o.put("stabilization", t.stabilization)
        o.put("aspectRatio", SettingsJsonCodec.encodeAspect(t.aspectRatio))
        o.put("livePhoto", t.livePhoto)
        o.put("noiseReduction", t.noiseReduction)
        o.put("sharpness", t.sharpness.toDouble())
        // HDR
        o.put("hdrMode", t.hdrMode)
        o.put("ultraHdrGainMap", t.ultraHdrGainMap)
        o.put("videoHdrFormat", t.videoHdrFormat)
        o.put("hdrLutMode", t.hdrLutMode.name)
        o.put("highlightProtection", t.highlightProtection.toDouble())
        o.put("shadowLift", t.shadowLift.toDouble())
        o.put("toneMappingStrength", t.toneMappingStrength.toDouble())
        // Cinematic
        o.put("shutterAngleLock180", t.shutterAngleLock180)
        o.put("cineProfile", t.cineProfile)
        o.put("bakeLutIntoVideo", t.bakeLutIntoVideo)
        o.put("letterbox", t.letterbox.name)
        o.put("filmGrain", t.filmGrain.toDouble())
        o.put("filmGrainSize", t.filmGrainSize.name)
        o.put("halation", t.halation.toDouble())
        o.put("bloom", t.bloom.toDouble())
        o.put("gateWeave", t.gateWeave.toDouble())
        o.put("vignette", t.vignette.toDouble())
        o.put("chromaticAberration", t.chromaticAberration.toDouble())
        o.put("edgeSoftness", t.edgeSoftness.toDouble())
        o.put("portraitBlur", t.portraitBlur.toDouble())
        o.put("sceneHints", JSONArray(t.sceneHints.map { it.name }))
        return o.toString()
    }

    fun decode(json: String): LookTemplate? = runCatching {
        val o = JSONObject(json)
        val tags = buildList {
            val arr = o.optJSONArray("tags")
            if (arr != null) for (i in 0 until arr.length()) add(arr.optString(i))
        }
        val stack = buildList {
            val arr = o.optJSONArray("lutStack")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    add(
                        LutStackEntry(
                            lutId = item.optString("lutId"),
                            title = item.optString("title"),
                            intensity = item.optDouble("intensity", 1.0).toFloat(),
                            inputSpace = ColorSpaceProfile.fromToken(item.optString("inputSpace")),
                            enabled = item.optBoolean("enabled", true),
                        ),
                    )
                }
            }
        }
        val hueSat = buildList {
            val arr = o.optJSONArray("hueSatWeights")
            if (arr != null && arr.length() == 8) {
                for (i in 0 until 8) add(arr.optDouble(i, 0.0).toFloat())
            } else {
                repeat(8) { add(0f) }
            }
        }
        val hints = buildList {
            val arr = o.optJSONArray("sceneHints")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    runCatching { SceneHint.valueOf(arr.optString(i)) }.getOrNull()?.let(::add)
                }
            }
        }
        LookTemplate(
            id = o.optString("id").ifBlank { "tpl_${System.currentTimeMillis()}" },
            name = o.optString("name", "Custom Look"),
            category = o.optString("category", "Custom"),
            description = o.optString("description", ""),
            author = o.optString("author", "User"),
            licence = o.optString("licence", "MIT"),
            isBuiltIn = o.optBoolean("isBuiltIn", false),
            tags = tags,
            colourLabelHex = o.optLong("colourLabelHex", 0xFF5AC8FA),
            applyScope = TemplateApplyScope.fromToken(o.optString("applyScope")),
            applyOnLaunch = o.optBoolean("applyOnLaunch", false),
            isFavourite = o.optBoolean("isFavourite", false),
            isPinned = o.optBoolean("isPinned", false),
            pinnedOrder = o.optInt("pinnedOrder", 0),
            coverSwatchStart = o.optLong("coverSwatchStart", 0xFF1D3557),
            coverSwatchEnd = o.optLong("coverSwatchEnd", 0xFFE76F51),
            thumbnailPath = o.optString("thumbnailPath").ifBlank { null },
            builtInFilterId = o.optString("builtInFilterId", "original"),
            lutStack = stack,
            lutIntensity = o.optDouble("lutIntensity", 1.0).toFloat(),
            inputSpace = ColorSpaceProfile.fromToken(o.optString("inputSpace")),
            adjustments = SettingsJsonCodec.decodeAdjustments(o.optString("adjustments")) ?: LookAdjustments(),
            toneCurve = SettingsJsonCodec.decodeToneCurve(o.optString("toneCurve")) ?: ToneCurve.IDENTITY,
            hueSatWeights = hueSat,
            skinToneProtect = o.optDouble("skinToneProtect", 0.25).toFloat(),
            photoFormat = o.optString("photoFormat", "JPEG"),
            photoQuality = o.optInt("photoQuality", 95),
            photoResolution = o.optString("photoResolution", "FULL"),
            videoResolution = SettingsJsonCodec.decodeResolution(o.optString("videoResolution")) ?: VideoResolution.FHD,
            videoFps = o.optInt("videoFps", 30),
            videoCodec = o.optString("videoCodec", "H264"),
            bitDepth = o.optInt("bitDepth", 8),
            videoBitratePreset = o.optString("videoBitratePreset", "STANDARD"),
            stabilization = o.optString("stabilization", "STANDARD"),
            aspectRatio = SettingsJsonCodec.decodeAspect(o.optString("aspectRatio")) ?: AspectRatioMode.RATIO_4_3,
            livePhoto = o.optBoolean("livePhoto", false),
            noiseReduction = o.optString("noiseReduction", "BALANCED"),
            sharpness = o.optDouble("sharpness", 0.0).toFloat(),
            hdrMode = o.optString("hdrMode", "AUTO"),
            ultraHdrGainMap = o.optBoolean("ultraHdrGainMap", true),
            videoHdrFormat = o.optString("videoHdrFormat", "SDR"),
            hdrLutMode = HdrLutMode.fromToken(o.optString("hdrLutMode")),
            highlightProtection = o.optDouble("highlightProtection", 0.25).toFloat(),
            shadowLift = o.optDouble("shadowLift", 0.1).toFloat(),
            toneMappingStrength = o.optDouble("toneMappingStrength", 0.5).toFloat(),
            shutterAngleLock180 = o.optBoolean("shutterAngleLock180", false),
            cineProfile = o.optString("cineProfile", "REC709"),
            bakeLutIntoVideo = o.optBoolean("bakeLutIntoVideo", true),
            letterbox = runCatching { LetterboxPreset.valueOf(o.optString("letterbox", "OFF")) }.getOrDefault(LetterboxPreset.OFF),
            filmGrain = o.optDouble("filmGrain", 0.0).toFloat(),
            filmGrainSize = runCatching { FilmGrainSize.valueOf(o.optString("filmGrainSize", "FINE")) }.getOrDefault(FilmGrainSize.FINE),
            halation = o.optDouble("halation", 0.0).toFloat(),
            bloom = o.optDouble("bloom", 0.0).toFloat(),
            gateWeave = o.optDouble("gateWeave", 0.0).toFloat(),
            vignette = o.optDouble("vignette", 0.0).toFloat(),
            chromaticAberration = o.optDouble("chromaticAberration", 0.0).toFloat(),
            edgeSoftness = o.optDouble("edgeSoftness", 0.0).toFloat(),
            portraitBlur = o.optDouble("portraitBlur", 0.0).toFloat(),
            sceneHints = hints,
        )
    }.getOrNull()
}
