package com.littlekenzy.lumencam.ui.camera

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.components.Histogram
import com.littlekenzy.lumencam.designsystem.components.LabeledSlider
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.camera.ExposureInfo
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.FilterCategory
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.feature.lutstudio.domain.LookTemplate
import com.littlekenzy.lumencam.feature.lutstudio.domain.StoredLutItem
import com.littlekenzy.lumencam.ui.components.PhotographicStylePad
import com.littlekenzy.lumencam.ui.components.ToneCurveEditor
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * iPhone 16/17 Pro-style Photographic Styles & Color Grade panel (shared by Photo & Video):
 *  - Category toggle (Pro Styles / Film & Creative)
 *  - Colour-swatched LUT strip (Amber, Rose Gold, Vibrant, Luminous, Dramatic, Pro Cine, ...)
 *  - Interactive 2D Tone × Color Control Pad
 *  - Palette intensity slider
 */
@Composable
fun FilterPanel(
    look: LookState,
    onFilter: (FilterPreset) -> Unit,
    onIntensity: (Float) -> Unit,
    onStylePad: (tone: Float, color: Float) -> Unit,
    mostUsedTemplates: List<LookTemplate> = emptyList(),
    studioTemplates: List<LookTemplate> = emptyList(),
    importedLuts: List<StoredLutItem> = emptyList(),
    smartSuggestions: List<LookTemplate> = emptyList(),
    activeCustomLutName: String? = null,
    onApplyTemplate: (LookTemplate) -> Unit = {},
    onApplyLut: (StoredLutItem) -> Unit = {},
    onOpenLutStudio: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var selectedTab by remember { mutableStateOf("PRO_STYLE") } // PRO_STYLE, CREATIVE, MOST_USED, TEMPLATES, LUTS
    val presets = remember(selectedTab) {
        when (selectedTab) {
            "CREATIVE" -> FilterPreset.byCategory(FilterCategory.CREATIVE)
            else -> FilterPreset.byCategory(FilterCategory.PRO_STYLE)
        }
    }

    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = PaddingValues(12.dp)) {
        Column(
            Modifier.verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Smart scene suggestions strip (Section 7)
            if (smartSuggestions.isNotEmpty()) {
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Suggested:", style = MaterialTheme.typography.labelSmall, color = LumenColors.Gold)
                    smartSuggestions.forEach { tpl ->
                        GlassChip(
                            text = tpl.name,
                            selected = false,
                            onClick = { onApplyTemplate(tpl) },
                            contentDescription = "Suggested template ${tpl.name}",
                        )
                    }
                }
            }

            // Filter & LUT Studio group tabs
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                GlassChip("Pro Styles", selectedTab == "PRO_STYLE", { selectedTab = "PRO_STYLE" })
                GlassChip("Film", selectedTab == "CREATIVE", { selectedTab = "CREATIVE" })
                GlassChip("Most Used", selectedTab == "MOST_USED", { selectedTab = "MOST_USED" })
                GlassChip("Templates", selectedTab == "TEMPLATES", { selectedTab = "TEMPLATES" })
                GlassChip("LUTs (${importedLuts.size})", selectedTab == "LUTS", { selectedTab = "LUTS" })
                GlassChip("LUT Studio", false, onOpenLutStudio, contentDescription = "Open LUT Studio")
            }

            when (selectedTab) {
                "MOST_USED" -> {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        mostUsedTemplates.forEach { tpl ->
                            GlassChip(
                                text = tpl.name,
                                selected = activeCustomLutName == tpl.name,
                                onClick = { onApplyTemplate(tpl) },
                                contentDescription = "Most used ${tpl.name}",
                            )
                        }
                    }
                }
                "TEMPLATES" -> {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        studioTemplates.forEach { tpl ->
                            GlassChip(
                                text = tpl.name,
                                selected = activeCustomLutName == tpl.name,
                                onClick = { onApplyTemplate(tpl) },
                                contentDescription = "Template ${tpl.name}",
                            )
                        }
                    }
                }
                "LUTS" -> {
                    if (importedLuts.isEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("No imported LUTs yet.", style = MaterialTheme.typography.bodySmall, color = LocalGlassStyle.current.contentMuted)
                            GlassChip("Import / Community", true, onOpenLutStudio)
                        }
                    } else {
                        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            importedLuts.forEach { lut ->
                                GlassChip(
                                    text = lut.title,
                                    selected = activeCustomLutName == lut.title,
                                    onClick = { onApplyLut(lut) },
                                    contentDescription = "LUT ${lut.title}",
                                )
                            }
                        }
                    }
                }
                else -> {
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        presets.forEach { f ->
                            StyleSwatchChip(
                                preset = f,
                                selected = f.id == look.filter.id && activeCustomLutName == null,
                                onClick = { onFilter(f) },
                            )
                        }
                    }
                }
            }
            PhotographicStylePad(
                tone = look.adjustments.styleTone,
                color = look.adjustments.styleColor,
                accentColor = Color(look.filter.swatchArgb),
                onChange = onStylePad,
            )
            if (look.filter.lutAsset != null || activeCustomLutName != null) {
                LabeledSlider(
                    label = activeCustomLutName ?: "Palette",
                    value = look.filterIntensity,
                    onValueChange = onIntensity,
                    valueText = "${(look.filterIntensity * 100).roundToInt()}%",
                    range = 0f..1f,
                    onReset = { onIntensity(1f) },
                )
            }
        }
    }
}

@Composable
fun StyleSwatchChip(
    preset: FilterPreset,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = LocalGlassStyle.current
    val shape = RoundedCornerShape(18.dp)
    Row(
        modifier
            .clip(shape)
            .background(if (selected) LumenColors.Gold.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f))
            .border(
                width = if (selected) 1.2.dp else 0.8.dp,
                color = if (selected) LumenColors.Gold else Color.White.copy(alpha = 0.18f),
                shape = shape,
            )
            .semantics {
                contentDescription = "Style ${preset.displayName}"
                this.selected = selected
            }
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(Color(preset.swatchArgb))
                .border(0.8.dp, Color.White.copy(alpha = 0.6f), CircleShape),
        )
        Text(
            text = preset.displayName,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) LumenColors.Gold else style.content,
        )
    }
}

/** Pro colour-grading adjustments evaluated on the GPU for both Photo & Video. */
@Composable
fun AdjustPanel(
    look: LookState,
    heavyAvailable: Boolean,
    onAdjust: (LookAdjustments) -> Unit,
    onReset: () -> Unit,
    portraitStrength: Float?,
    onPortraitStrength: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val a = look.adjustments
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = PaddingValues(14.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Color Grade", style = MaterialTheme.typography.titleSmall, color = LocalGlassStyle.current.content)
                Spacer(Modifier.weight(1f))
                GlassChip("iPhone Pro", false, { onAdjust(LookAdjustments.IPHONE_PRO) }, contentDescription = "Apply iPhone Pro color preset")
                GlassChip("Pro Video", false, { onAdjust(LookAdjustments.PRO_VIDEO) }, contentDescription = "Apply Pro Video cinema preset")
                TextButton(onClick = onReset) { Text("Reset") }
            }
            if (portraitStrength != null) {
                LabeledSlider("Background blur", portraitStrength, onPortraitStrength, "${(portraitStrength * 100).roundToInt()}%", range = 0f..1f)
            }
            LabeledSlider("Exposure", a.exposure, { onAdjust(a.copy(exposure = it)) }, signed(a.exposure, " EV"), range = -2f..2f, onReset = { onAdjust(a.copy(exposure = 0f)) })
            LabeledSlider("Highlights", a.highlights, { onAdjust(a.copy(highlights = it)) }, pct(a.highlights), onReset = { onAdjust(a.copy(highlights = 0f)) })
            LabeledSlider("Shadows", a.shadows, { onAdjust(a.copy(shadows = it)) }, pct(a.shadows), onReset = { onAdjust(a.copy(shadows = 0f)) })
            LabeledSlider("Contrast", a.contrast, { onAdjust(a.copy(contrast = it)) }, pct(a.contrast), onReset = { onAdjust(a.copy(contrast = 0f)) })
            LabeledSlider("Vibrance", a.vibrance, { onAdjust(a.copy(vibrance = it)) }, pct(a.vibrance), onReset = { onAdjust(a.copy(vibrance = 0f)) })
            LabeledSlider("Saturation", a.saturation, { onAdjust(a.copy(saturation = it)) }, pct(a.saturation), onReset = { onAdjust(a.copy(saturation = 0f)) })
            LabeledSlider("Warmth", a.warmth, { onAdjust(a.copy(warmth = it)) }, pct(a.warmth), onReset = { onAdjust(a.copy(warmth = 0f)) })
            LabeledSlider("Tint", a.tint, { onAdjust(a.copy(tint = it)) }, pct(a.tint), onReset = { onAdjust(a.copy(tint = 0f)) })
            LabeledSlider("Shadow tint", a.shadowTint, { onAdjust(a.copy(shadowTint = it)) }, tintLabel(a.shadowTint, "Teal", "Amber"), onReset = { onAdjust(a.copy(shadowTint = 0f)) })
            LabeledSlider("Highlight tint", a.highlightTint, { onAdjust(a.copy(highlightTint = it)) }, tintLabel(a.highlightTint, "Cool", "Gold"), onReset = { onAdjust(a.copy(highlightTint = 0f)) })
            LabeledSlider("Fade", a.fade, { onAdjust(a.copy(fade = it)) }, pct(a.fade), range = 0f..1f, onReset = { onAdjust(a.copy(fade = 0f)) })
            LabeledSlider("Vignette", a.vignette, { onAdjust(a.copy(vignette = it)) }, pct(a.vignette), range = 0f..1f, onReset = { onAdjust(a.copy(vignette = 0f)) })
            if (heavyAvailable) {
                LabeledSlider("Grain", a.grain, { onAdjust(a.copy(grain = it)) }, pct(a.grain), range = 0f..1f, onReset = { onAdjust(a.copy(grain = 0f)) })
                LabeledSlider("Sharpen", a.sharpen, { onAdjust(a.copy(sharpen = it)) }, pct(a.sharpen), range = 0f..1f, onReset = { onAdjust(a.copy(sharpen = 0f)) })
            } else {
                Text(
                    "Grain & sharpen are disabled on this quality tier to keep the preview smooth.",
                    style = MaterialTheme.typography.bodySmall,
                    color = LocalGlassStyle.current.contentMuted,
                )
            }
        }
    }
}

@Composable
fun CurvesPanel(curve: ToneCurve, onCurve: (ToneCurve) -> Unit, modifier: Modifier = Modifier) {
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = PaddingValues(14.dp)) {
        Column {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Tone curve", style = MaterialTheme.typography.titleSmall, color = LocalGlassStyle.current.content)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { onCurve(ToneCurve.FILMIC) }) { Text("Filmic") }
                TextButton(onClick = { onCurve(ToneCurve.IDENTITY) }) { Text("Linear") }
            }
            ToneCurveEditor(curve, onCurve)
        }
    }
}

/**
 * Pro (manual) controls. Each control is shown only if the active camera supports it;
 * "Auto" chips return a parameter to automatic.
 */
@Composable
fun ProPanel(
    caps: CameraCapabilities?,
    manual: ManualSettings,
    exposure: ExposureInfo?,
    histogram: IntArray?,
    peaking: Boolean,
    zebra: Boolean,
    histogramOn: Boolean,
    rawEnabled: Boolean,
    rawAvailable: Boolean,
    backendLabel: String,
    onManual: (ManualSettings) -> Unit,
    onAssist: (peaking: Boolean?, zebra: Boolean?, histogram: Boolean?) -> Unit,
    onToggleRaw: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val style = LocalGlassStyle.current
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = PaddingValues(14.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                val iso = exposure?.iso?.let { "ISO $it" } ?: "ISO –"
                val sh = exposure?.exposureTimeNs?.let { ManualSettings.formatShutter(it) } ?: "–"
                Text("$iso · $sh", style = MaterialTheme.typography.labelMedium, color = style.content)
                Spacer(Modifier.weight(1f))
                Text(backendLabel, style = MaterialTheme.typography.labelSmall, color = style.contentMuted)
            }
            if (histogramOn && histogram != null) {
                Histogram(histogram, Modifier.fillMaxWidth().height(44.dp).padding(vertical = 4.dp))
            }
            if (caps == null) return@Column

            if (caps.supportsManualExposure) {
                val isoRange = caps.isoRange!!
                val isoValue = manual.iso ?: exposure?.iso ?: isoRange.lower
                // logarithmic ISO slider: equal travel per stop
                val t = (ln(isoValue.toFloat() / isoRange.lower) / ln(isoRange.upper.toFloat() / isoRange.lower)).coerceIn(0f, 1f)
                AutoRow("ISO", manual.iso == null, onAuto = { onManual(manual.copy(iso = null)) }) {
                    LabeledSlider(
                        "ISO", t,
                        { v -> onManual(manual.copy(iso = (isoRange.lower * (isoRange.upper.toFloat() / isoRange.lower).pow(v)).roundToInt())) },
                        if (manual.iso == null) "Auto" else isoValue.toString(), range = 0f..1f,
                    )
                }
                val stops = ManualSettings.SHUTTER_STOPS_NS.filter { it in caps.exposureTimeRangeNs!!.lower..caps.exposureTimeRangeNs!!.upper }
                if (stops.size >= 2) {
                    val current = manual.exposureTimeNs ?: exposure?.exposureTimeNs ?: stops[stops.size / 2]
                    val idx = stops.indices.minByOrNull { kotlin.math.abs(stops[it] - current) } ?: 0
                    AutoRow("Shutter", manual.exposureTimeNs == null, onAuto = { onManual(manual.copy(exposureTimeNs = null)) }) {
                        LabeledSlider(
                            "Shutter", idx.toFloat(),
                            { v -> onManual(manual.copy(exposureTimeNs = stops[v.roundToInt().coerceIn(0, stops.lastIndex)])) },
                            if (manual.exposureTimeNs == null) "Auto" else ManualSettings.formatShutter(stops[idx]),
                            range = 0f..stops.lastIndex.toFloat(), steps = (stops.size - 2).coerceAtLeast(0),
                        )
                    }
                }
            }
            if (caps.supportsManualFocus) {
                val f = manual.focusDiopters ?: exposure?.focusDistanceDiopters ?: 0f
                AutoRow("Focus", manual.focusDiopters == null, onAuto = { onManual(manual.copy(focusDiopters = null)) }) {
                    LabeledSlider(
                        "Focus", f, { onManual(manual.copy(focusDiopters = it)) },
                        when {
                            manual.focusDiopters == null -> "AF"
                            f < 0.05f -> "∞"
                            else -> String.format(Locale.US, "%.2f m", 1f / f)
                        },
                        range = 0f..caps.minFocusDistanceDiopters,
                    )
                }
            }
            if (caps.supportsManualWhiteBalance) {
                val k = manual.whiteBalanceKelvin ?: 5500
                AutoRow("WB", manual.whiteBalanceKelvin == null, onAuto = { onManual(manual.copy(whiteBalanceKelvin = null)) }) {
                    LabeledSlider(
                        "White balance", k.toFloat(), { onManual(manual.copy(whiteBalanceKelvin = (it / 100).roundToInt() * 100)) },
                        if (manual.whiteBalanceKelvin == null) "AWB" else "${k}K", range = 2000f..10000f,
                    )
                }
            }
            if (caps.supportsExposureCompensation && (manual.iso == null && manual.exposureTimeNs == null)) {
                LabeledSlider(
                    "Exposure comp.", manual.evIndex.toFloat(), { onManual(manual.copy(evIndex = it.roundToInt())) },
                    signed(manual.evIndex * caps.evStep, " EV"),
                    range = caps.evRange.lower.toFloat()..caps.evRange.upper.toFloat(),
                    steps = (caps.evRange.upper - caps.evRange.lower - 1).coerceAtLeast(0),
                    onReset = { onManual(manual.copy(evIndex = 0)) },
                )
            }
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassChip("Peaking", peaking, { onAssist(!peaking, null, null) }, contentDescription = "Focus peaking")
                GlassChip("Zebra", zebra, { onAssist(null, !zebra, null) }, contentDescription = "Zebra stripes")
                GlassChip("Histogram", histogramOn, { onAssist(null, null, !histogramOn) }, contentDescription = "Histogram")
                if (rawAvailable) GlassChip("RAW+JPEG", rawEnabled, onToggleRaw, contentDescription = "Save RAW DNG with JPEG")
            }
            if (!caps.supportsManualExposure && !caps.supportsManualFocus) {
                Text(
                    "This camera doesn't expose manual sensor control – only exposure compensation is available.",
                    style = MaterialTheme.typography.bodySmall, color = style.contentMuted,
                )
            }
        }
    }
}

@Composable
private fun AutoRow(label: String, isAuto: Boolean, onAuto: () -> Unit, content: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { content() }
        Spacer(Modifier.padding(start = 8.dp))
        GlassChip("A", isAuto, onAuto, contentDescription = "$label automatic", minWidth = 28.dp)
    }
}

private fun pct(v: Float) = "${if (v > 0) "+" else ""}${(v * 100).roundToInt()}"
private fun signed(v: Float, unit: String) = String.format(Locale.US, "%+.1f%s", v, unit)
private fun tintLabel(v: Float, neg: String, pos: String): String {
    val n = (v * 100).roundToInt()
    return when {
        n < 0 -> "$neg ${-n}"
        n > 0 -> "$pos $n"
        else -> "0"
    }
}
