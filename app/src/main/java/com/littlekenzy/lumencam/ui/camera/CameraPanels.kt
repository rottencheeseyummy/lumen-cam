package com.littlekenzy.lumencam.ui.camera

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.components.Histogram
import com.littlekenzy.lumencam.designsystem.components.LabeledSlider
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import com.littlekenzy.lumencam.domain.camera.ExposureInfo
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.domain.model.FilterPreset
import com.littlekenzy.lumencam.domain.model.LookAdjustments
import com.littlekenzy.lumencam.domain.model.LookState
import com.littlekenzy.lumencam.domain.model.ManualSettings
import com.littlekenzy.lumencam.domain.model.ToneCurve
import com.littlekenzy.lumencam.ui.components.ToneCurveEditor
import java.util.Locale
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/** Horizontal LUT filter strip + intensity. */
@Composable
fun FilterPanel(
    look: LookState,
    onFilter: (FilterPreset) -> Unit,
    onIntensity: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterPreset.BUILT_IN.forEach { f ->
                    GlassChip(
                        text = f.displayName,
                        selected = f.id == look.filter.id,
                        onClick = { onFilter(f) },
                        contentDescription = "Filter ${f.displayName}",
                    )
                }
            }
            if (look.filter.lutAsset != null) {
                LabeledSlider(
                    label = "Intensity",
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

/** Global look adjustments evaluated in grade.frag. */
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
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Adjust", style = MaterialTheme.typography.titleSmall, color = LocalGlassStyle.current.content)
                Spacer(Modifier.weight(1f))
                TextButton(onClick = onReset) { Text("Reset") }
            }
            if (portraitStrength != null) {
                LabeledSlider("Background blur", portraitStrength, onPortraitStrength, "${(portraitStrength * 100).roundToInt()}%", range = 0f..1f)
            }
            LabeledSlider("Exposure", a.exposure, { onAdjust(a.copy(exposure = it)) }, signed(a.exposure, " EV"), range = -2f..2f, onReset = { onAdjust(a.copy(exposure = 0f)) })
            LabeledSlider("Contrast", a.contrast, { onAdjust(a.copy(contrast = it)) }, pct(a.contrast), onReset = { onAdjust(a.copy(contrast = 0f)) })
            LabeledSlider("Saturation", a.saturation, { onAdjust(a.copy(saturation = it)) }, pct(a.saturation), onReset = { onAdjust(a.copy(saturation = 0f)) })
            LabeledSlider("Warmth", a.warmth, { onAdjust(a.copy(warmth = it)) }, pct(a.warmth), onReset = { onAdjust(a.copy(warmth = 0f)) })
            LabeledSlider("Tint", a.tint, { onAdjust(a.copy(tint = it)) }, pct(a.tint), onReset = { onAdjust(a.copy(tint = 0f)) })
            LabeledSlider("Vignette", a.vignette, { onAdjust(a.copy(vignette = it)) }, pct(a.vignette), range = 0f..1f)
            if (heavyAvailable) {
                LabeledSlider("Grain", a.grain, { onAdjust(a.copy(grain = it)) }, pct(a.grain), range = 0f..1f)
                LabeledSlider("Sharpen", a.sharpen, { onAdjust(a.copy(sharpen = it)) }, pct(a.sharpen), range = 0f..1f)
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
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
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
    GlassPanel(modifier = modifier, glassKey = "panel", contentPadding = androidx.compose.foundation.layout.PaddingValues(14.dp)) {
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
