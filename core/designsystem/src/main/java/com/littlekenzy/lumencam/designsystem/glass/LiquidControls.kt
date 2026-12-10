package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import kotlinx.coroutines.channels.Channel
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.littlekenzy.lumencam.designsystem.theme.LocalGlassStyle
import kotlin.math.abs

private class SliderSim(initialFraction: Float) {
    val value = GlassSpring(initialFraction, 0f)
    val press = GlassSpring(0f, 0f)
    var stretch = 0f
    @Volatile var pressed = false
    @Volatile var targetFraction = initialFraction
}

/**
 * Liquid Glass v3.2 range slider, ported directly from `RangeSlider.tsx` in
 * `bilalgursen/liquid-glass` (MIT):
 *
 * - At rest: crisp white capsule thumb (`30×18 dp`) sitting cleanly on a rounded track.
 * - Held / dragged: opens with `SPRINGS.press (omega=16, zeta=0.6)` into a wide crystal-clear
 *   refracting glass lens (`52×29 dp`) with velocity-driven squash & stretch (`motionSmoothing=30`)
 *   that visibly bends/magnifies the colored track underneath, then settles back cleanly on release.
 * - Scroll-safe touch handling: distinguishes horizontal drags from vertical scroll gestures so
 *   scrolling a panel or Settings page never moves sliders accidentally.
 */
@Composable
fun GlassSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    steps: Int = 0,
    enabled: Boolean = true,
    activeTrackColor: Color = MaterialTheme.colorScheme.primary,
    inactiveTrackColor: Color = LocalGlassStyle.current.content.copy(alpha = 0.22f),
) {
    val density = LocalDensity.current
    val densityVal = density.density.coerceAtLeast(1f)
    val view = LocalView.current
    val reduceMotion = rememberReduceMotion()

    val span = (valueRange.endInclusive - valueRange.start).takeIf { it > 1e-6f } ?: 1f
    val rawFraction = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    val latestOnChange by rememberUpdatedState(onValueChange)
    val latestRange by rememberUpdatedState(valueRange)
    val latestSteps by rememberUpdatedState(steps)

    val sim = remember { SliderSim(rawFraction) }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    val renderFraction = remember { mutableFloatStateOf(rawFraction) }
    val renderPress = remember { mutableFloatStateOf(0f) }
    val renderStretch = remember { mutableFloatStateOf(0f) }
    val lensPath = remember { Path() }

    LaunchedEffect(rawFraction, reduceMotion) {
        sim.targetFraction = rawFraction
        if (reduceMotion) {
            sim.value.snap(rawFraction)
            sim.stretch = 0f
            renderFraction.floatValue = rawFraction
            renderStretch.floatValue = 0f
        } else if (abs(sim.value.x - rawFraction) > 5e-4f || abs(sim.value.v) > 5e-3f) {
            wakeChannel.trySend(Unit)
        }
    }

    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            sim.value.snap(sim.targetFraction)
            sim.press.snap(if (sim.pressed) 1f else 0f)
            sim.stretch = 0f
            renderFraction.floatValue = sim.value.x
            renderPress.floatValue = sim.press.x
            renderStretch.floatValue = 0f
            return@LaunchedEffect
        }
        while (true) {
            wakeChannel.receive()
            var lastNs = 0L
            while (true) {
                val keepRunning = withFrameNanos { now ->
                    val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) * 1e-9f).coerceIn(1e-4f, 0.05f)
                    lastNs = now
                    val movingVal = stepSpring(sim.value, sim.targetFraction, GlassSprings.SLIDER_VALUE, dt)
                    val targetStretch = (sim.value.v * 0.032f).coerceIn(-0.045f, 0.045f)
                    sim.stretch += (targetStretch - sim.stretch) * (dt * 18f).coerceAtMost(1f)
                    if (abs(sim.stretch) < 1e-4f && !movingVal) sim.stretch = 0f
                    val movingPress = stepSpring(sim.press, if (sim.pressed) 1f else 0f, GlassSprings.PRESS, dt)

                    renderFraction.floatValue = sim.value.x
                    renderPress.floatValue = sim.press.x
                    renderStretch.floatValue = sim.stretch

                    movingVal || movingPress || sim.pressed || abs(sim.stretch) > 1e-4f
                }
                if (!keepRunning) break
            }
        }
    }

    val thumbBrush = rememberGlassThumbBrush()

    fun emitFraction(f: Float) {
        val snapped = snapSliderFraction(f, latestSteps)
        val r = latestRange
        val out = (r.start + snapped * (r.endInclusive - r.start)).coerceIn(r.start, r.endInclusive)
        sim.targetFraction = snapped
        latestOnChange(out)
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .pointerInput(enabled, steps) {
                if (!enabled) return@pointerInput
                val touchSlopPx = viewConfiguration.touchSlop
                val thumbHalfRestPx = 18.dp.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val trackW = size.width.coerceAtLeast(1).toFloat()
                    val padX = 14.dp.toPx()
                    val usableW = (trackW - padX * 2f).coerceAtLeast(1f)
                    val downFrac = ((down.position.x - padX) / usableW).coerceIn(0f, 1f)
                    val currentThumbX = padX + sim.value.x * usableW
                    val startedOnThumb = abs(down.position.x - currentThumbX) <= thumbHalfRestPx * 1.4f

                    sim.pressed = true
                    wakeChannel.trySend(Unit)

                    var decided = false
                    var isHorizontal = false
                    var lastSnapped = snapSliderFraction(sim.targetFraction, latestSteps)

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            if (change != null && !decided) {
                                // Clean tap on track -> jump to tapped value.
                                change.consume()
                                emitFraction(downFrac)
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            break
                        }

                        val dx = change.position.x - down.position.x
                        val dy = change.position.y - down.position.y

                        if (!decided) {
                            if (abs(dx) > touchSlopPx * 0.55f || (startedOnThumb && abs(dx) > 3.dp.toPx())) {
                                decided = true
                                isHorizontal = true
                            } else if (!startedOnThumb && abs(dy) > touchSlopPx) {
                                // Vertical scroll gesture -> yield cleanly to parent Scrollable.
                                decided = true
                                isHorizontal = false
                                break
                            }
                        }

                        if (isHorizontal) {
                            change.consume()
                            val f = ((change.position.x - padX) / usableW).coerceIn(0f, 1f)
                            val snapped = snapSliderFraction(f, latestSteps)
                            if (latestSteps > 0 && abs(snapped - lastSnapped) > 1e-4f) {
                                lastSnapped = snapped
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            emitFraction(f)
                            wakeChannel.trySend(Unit)
                        }
                    }

                    sim.pressed = false
                    wakeChannel.trySend(Unit)
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val alphaMul = if (enabled) 1f else 0.42f
            val padX = 14.dp.toPx()
            val trackH = 7.dp.toPx()
            val cy = size.height * 0.5f
            val trackL = padX
            val trackR = (size.width - padX).coerceAtLeast(trackL + 1f)
            val usableW = (trackR - trackL).coerceAtLeast(1f)

            val frac = renderFraction.floatValue.coerceIn(0f, 1f)
            val pVal = renderPress.floatValue
            val stretch = renderStretch.floatValue

            val restW = 30.dp.toPx()
            val restH = 18.dp.toPx()
            val lensW = 52.dp.toPx()
            val lensH = 29.dp.toPx()
            val lens = computePressedLens(pVal, restW, restH, lensW, lensH, frostAtRest = 1f)

            val sx = 1f + abs(stretch)
            val sy = 1f - abs(stretch) * 0.45f
            val hw = lens.halfW * sx
            val hh = lens.halfH * sy
            val thumbCx = (trackL + frac * usableW).coerceIn(trackL, trackR)
            val fillEnd = (thumbCx).coerceIn(trackL, trackR)

            // 1. Flat rounded track (inactive + active accent fill).
            drawRoundRect(
                color = inactiveTrackColor.copy(alpha = inactiveTrackColor.alpha * alphaMul),
                topLeft = Offset(trackL, cy - trackH * 0.5f),
                size = Size(usableW, trackH),
                cornerRadius = CornerRadius(trackH * 0.5f),
            )
            val fillW = (fillEnd - trackL).coerceAtLeast(0f)
            if (fillW > 0.5f) {
                drawRoundRect(
                    color = activeTrackColor.copy(alpha = activeTrackColor.alpha * alphaMul),
                    topLeft = Offset(trackL, cy - trackH * 0.5f),
                    size = Size(maxOf(fillW, trackH), trackH),
                    cornerRadius = CornerRadius(trackH * 0.5f),
                )
            }

            // 2. Optical track refraction inside the clear glass lens (magnifies & bends track bar!).
            if (lens.clear > 0.03f) {
                lensPath.rewind()
                lensPath.addRoundRect(
                    RoundRect(
                        left = thumbCx - hw,
                        top = cy - hh,
                        right = thumbCx + hw,
                        bottom = cy + hh,
                        cornerRadius = CornerRadius(hh),
                    ),
                )
                clipPath(lensPath) {
                    val magTrackH = trackH * (1f + 0.45f * lens.clear)
                    drawRoundRect(
                        color = inactiveTrackColor.copy(alpha = (inactiveTrackColor.alpha * 1.35f).coerceAtMost(0.5f) * lens.clear * alphaMul),
                        topLeft = Offset(trackL - 4.dp.toPx(), cy - magTrackH * 0.5f),
                        size = Size(usableW + 8.dp.toPx(), magTrackH),
                        cornerRadius = CornerRadius(magTrackH * 0.5f),
                    )
                    if (fillW > 0.5f) {
                        // Subtle edge dispersion fringe on the refracted fill boundary.
                        val dispPx = 1.6.dp.toPx() * lens.clear
                        drawRoundRect(
                            color = activeTrackColor.copy(alpha = 0.85f * lens.clear * alphaMul),
                            topLeft = Offset(trackL - 4.dp.toPx(), cy - magTrackH * 0.5f),
                            size = Size(maxOf(fillW + 4.dp.toPx() + dispPx, magTrackH), magTrackH),
                            cornerRadius = CornerRadius(magTrackH * 0.5f),
                        )
                    }
                }
            }

            // 3. Thumb pill morphing smoothly into a crystal-clear Liquid Glass v3.2 lens dome.
            drawLiquidGlassThumb(
                cx = thumbCx,
                cy = cy,
                hw = hw,
                hh = hh,
                clear = lens.clear,
                alphaMul = alphaMul,
                densityVal = densityVal,
                thumbBrush = thumbBrush,
            )
        }
    }
}

private class SwitchSim(initialOn: Boolean) {
    val pos = GlassSpring(if (initialOn) 1f else 0f, 0f)
    val press = GlassSpring(0f, 0f)
    @Volatile var pressed = false
    @Volatile var dragPos: Float? = null
    @Volatile var checked = initialOn
}

/**
 * Liquid Glass v3.2 toggle switch, ported directly from `Switch.tsx` in
 * `bilalgursen/liquid-glass` (MIT):
 *
 * - Exact iOS / Liquid Glass proportions (`54×28 dp` track, `32×22 dp` resting pill knob).
 * - Tap, drag, or flick (`0.11 dp/ms` velocity threshold): knob **swells (`1.45×`) into a
 *   crystal-clear refracting glass lens while held or crossing the track**, bending the colored
 *   track underneath, and settles cleanly back into a flat white pill on landing.
 */
@Composable
fun GlassSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    activeColor: Color = MaterialTheme.colorScheme.primary,
    inactiveTrackColor: Color = LocalGlassStyle.current.content.copy(alpha = 0.24f),
) {
    val density = LocalDensity.current
    val densityVal = density.density.coerceAtLeast(1f)
    val view = LocalView.current
    val reduceMotion = rememberReduceMotion()
    val latestChecked by rememberUpdatedState(checked)
    val latestOnChange by rememberUpdatedState(onCheckedChange)

    val sim = remember { SwitchSim(checked) }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }
    val renderPos = remember { mutableFloatStateOf(if (checked) 1f else 0f) }
    val renderPress = remember { mutableFloatStateOf(0f) }
    val lensPath = remember { Path() }

    LaunchedEffect(checked, reduceMotion) {
        sim.checked = checked
        if (reduceMotion) {
            sim.pos.snap(if (checked) 1f else 0f)
            sim.press.snap(0f)
            renderPos.floatValue = sim.pos.x
            renderPress.floatValue = 0f
        } else {
            val goal = if (checked) 1f else 0f
            if (abs(sim.pos.x - goal) > 5e-4f || abs(sim.pos.v) > 5e-3f) {
                wakeChannel.trySend(Unit)
            }
        }
    }

    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            sim.pos.snap(sim.dragPos ?: if (sim.checked) 1f else 0f)
            sim.press.snap(if (sim.pressed) 1f else 0f)
            renderPos.floatValue = sim.pos.x
            renderPress.floatValue = sim.press.x
            return@LaunchedEffect
        }
        while (true) {
            wakeChannel.receive()
            var lastNs = 0L
            while (true) {
                val keepRunning = withFrameNanos { now ->
                    val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) * 1e-9f).coerceIn(1e-4f, 0.05f)
                    lastNs = now
                    val dp = sim.dragPos
                    val target = dp ?: if (sim.checked) 1f else 0f
                    val travelling = dp == null && abs(sim.pos.x - target) > 0.08f
                    val movingPos = if (dp != null) {
                        stepSpring(sim.pos, target, 90f, 1f, dt)
                    } else {
                        stepSpring(sim.pos, target, GlassSprings.SWITCH_TRAVEL, dt)
                    }
                    val movingPress = stepSpring(sim.press, if (sim.pressed || travelling) 1f else 0f, GlassSprings.LENS_PRESS, dt)

                    renderPos.floatValue = sim.pos.x
                    renderPress.floatValue = sim.press.x

                    movingPos || movingPress || sim.pressed || dp != null
                }
                if (!keepRunning) break
            }
        }
    }

    val thumbBrush = rememberGlassThumbBrush()

    Box(
        modifier = modifier
            .size(width = 54.dp, height = 28.dp)
            .semantics {
                role = Role.Switch
                stateDescription = if (checked) "On" else "Off"
            }
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                val trackW = 54.dp.toPx()
                val knobW = 32.dp.toPx()
                val pad = 3.dp.toPx()
                val travelPx = (trackW - knobW - pad * 2f).coerceAtLeast(1f)
                val flickSpeedPxPerMs = 0.11f * densityVal

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val startX = down.position.x
                    val startPos = if (latestChecked) 1f else 0f
                    var moved = false
                    var cancelled = false
                    val trail = ArrayDeque<Pair<Float, Long>>(8)
                    trail.addLast(startX to down.uptimeMillis)

                    sim.pressed = true
                    wakeChannel.trySend(Unit)

                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            if (change == null) cancelled = true
                            else change.consume()
                            break
                        }

                        val curX = change.position.x
                        val t = change.uptimeMillis
                        trail.addLast(curX to t)
                        while (trail.size > 2 && t - trail.first().second > 80L) trail.removeFirst()

                        val dx = curX - startX
                        if (!moved && abs(dx) >= 3.dp.toPx()) moved = true
                        if (moved) {
                            change.consume()
                            sim.dragPos = (startPos + dx / travelPx).coerceIn(0f, 1f)
                            wakeChannel.trySend(Unit)
                        }
                    }

                    sim.pressed = false
                    val finalDrag = sim.dragPos
                    sim.dragPos = null
                    wakeChannel.trySend(Unit)

                    if (!cancelled) {
                        val first = trail.first()
                        val last = trail.last()
                        val spanMs = last.second - first.second
                        val speed = if (spanMs in 1L..160L) (last.first - first.first) / spanMs.toFloat() else 0f
                        val next = when {
                            !moved -> !latestChecked
                            abs(speed) >= flickSpeedPxPerMs -> speed > 0f
                            else -> (finalDrag ?: startPos) > 0.5f
                        }
                        if (next != latestChecked) {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            sim.checked = next
                            latestOnChange(next)
                        }
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val alphaMul = if (enabled) 1f else 0.42f
            val w = size.width
            val h = size.height
            val pad = 3.dp.toPx()
            val restW = 32.dp.toPx()
            val restH = (h - pad * 2f).coerceAtLeast(12f)
            val lensScale = 1.45f

            val pos = renderPos.floatValue.coerceIn(-0.08f, 1.08f)
            val posClamped = pos.coerceIn(0f, 1f)
            val pVal = renderPress.floatValue
            val lens = computePressedLens(pVal, restW, restH, restW * lensScale, restH * lensScale, frostAtRest = 1f)

            val trackColor = lerp(inactiveTrackColor, activeColor, posClamped).copy(
                alpha = lerp(inactiveTrackColor, activeColor, posClamped).alpha * alphaMul,
            )

            // 1. Track pill.
            drawRoundRect(
                color = trackColor,
                topLeft = Offset.Zero,
                size = Size(w, h),
                cornerRadius = CornerRadius(h * 0.5f),
            )

            val travel = (w - restW - pad * 2f).coerceAtLeast(1f)
            val knobCx = pad + restW * 0.5f + pos * travel
            val knobCy = h * 0.5f

            // 2. Optical magnified track shine seen inside the clear glass lens while crossing.
            if (lens.clear > 0.03f) {
                lensPath.rewind()
                lensPath.addRoundRect(
                    RoundRect(
                        left = knobCx - lens.halfW,
                        top = knobCy - lens.halfH,
                        right = knobCx + lens.halfW,
                        bottom = knobCy + lens.halfH,
                        cornerRadius = CornerRadius(lens.halfH),
                    ),
                )
                clipPath(lensPath) {
                    val magH = h * (1f + 0.16f * lens.clear)
                    drawRoundRect(
                        color = lerp(trackColor, Color.White, 0.16f * lens.clear),
                        topLeft = Offset(-2.dp.toPx(), knobCy - magH * 0.5f),
                        size = Size(w + 4.dp.toPx(), magH),
                        cornerRadius = CornerRadius(magH * 0.5f),
                    )
                }
            }

            // 3. Knob pill morphing into clear refracting glass lens.
            drawLiquidGlassThumb(
                cx = knobCx,
                cy = knobCy,
                hw = lens.halfW,
                hh = lens.halfH,
                clear = lens.clear,
                alphaMul = alphaMul,
                densityVal = densityVal,
                thumbBrush = thumbBrush,
            )
        }
    }
}

private fun DrawScope.drawLiquidGlassThumb(
    cx: Float,
    cy: Float,
    hw: Float,
    hh: Float,
    clear: Float,
    alphaMul: Float,
    densityVal: Float,
    thumbBrush: GlassThumbBrush?,
) {
    val vl = cx - hw
    val vt = cy - hh
    val vr = cx + hw
    val vb = cy + hh
    val w = (vr - vl).coerceAtLeast(1f)
    val h = (vb - vt).coerceAtLeast(1f)

    if (thumbBrush != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        val bleed = 22.dp.toPx()
        thumbBrush.update(vl, vt, vr, vb, clear, densityVal, alphaMul)
        drawRect(
            brush = thumbBrush.brush,
            topLeft = Offset(vl - bleed, vt - bleed),
            size = Size(w + bleed * 2f, h + bleed * 2f),
        )
    } else {
        val radius = CornerRadius(hh)
        val frost = (1f - clear).coerceIn(0f, 1f)
        // Soft drop shadow.
        drawRoundRect(
            color = Color.Black.copy(alpha = (0.18f + 0.08f * clear) * alphaMul),
            topLeft = Offset(vl, vt + 2.dp.toPx()),
            size = Size(w, h),
            cornerRadius = radius,
        )
        // Resting crisp white pill (`#ffffff` -> `#e9ebef` verbatim from RangeSlider.tsx / Switch.tsx).
        if (frost > 0.01f) {
            drawRoundRect(
                brush = Brush.verticalGradient(
                    0f to Color.White.copy(alpha = frost * alphaMul),
                    1f to Color(0xFFE9EBEF).copy(alpha = frost * alphaMul),
                    startY = vt,
                    endY = vb,
                ),
                topLeft = Offset(vl, vt),
                size = Size(w, h),
                cornerRadius = radius,
            )
        }
        // Clear glass rim & dome specular.
        if (clear > 0.01f) {
            drawRoundRect(
                brush = Brush.verticalGradient(
                    0f to Color.White.copy(alpha = 0.24f * clear * alphaMul),
                    0.5f to Color.White.copy(alpha = 0.05f * clear * alphaMul),
                    1f to Color(0xFFFFEBD9).copy(alpha = 0.14f * clear * alphaMul),
                    startY = vt,
                    endY = vb,
                ),
                topLeft = Offset(vl, vt),
                size = Size(w, h),
                cornerRadius = radius,
            )
            drawRoundRect(
                brush = Brush.linearGradient(
                    0f to Color.White.copy(alpha = 0.88f * clear * alphaMul),
                    0.5f to Color.White.copy(alpha = 0.22f * clear * alphaMul),
                    1f to Color.White.copy(alpha = 0.76f * clear * alphaMul),
                    start = Offset(vl, vt),
                    end = Offset(vr, vb),
                ),
                topLeft = Offset(vl, vt),
                size = Size(w, h),
                cornerRadius = radius,
                style = Stroke(width = 1.3.dp.toPx()),
            )
        }
    }
}

private class GlassThumbBrush(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(l: Float, t: Float, r: Float, b: Float, clear: Float, density: Float, alphaMul: Float) {
        val s = shader as RuntimeShader
        s.setFloatUniform("capsule", l, t, r, b)
        s.setFloatUniform("params", clear, density, alphaMul, 0f)
    }
}

@Composable
private fun rememberGlassThumbBrush(): GlassThumbBrush? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember { createGlassThumbBrush() }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createGlassThumbBrush(): GlassThumbBrush {
    val s = RuntimeShader(GLASS_THUMB_AGSL)
    return GlassThumbBrush(s, ShaderBrush(s))
}

/**
 * AGSL Liquid Glass v3.2 Thumb Lens (shared by `GlassSlider` & `GlassSwitch`), ported from
 * `bilalgursen/liquid-glass` (`engine.ts` + `RangeSlider.tsx` + `Switch.tsx`, MIT):
 *  - Resting state (`clear = 0`): smooth white pill (`#ffffff` -> `#e9ebef`) with soft elevation shadow.
 *  - Active / traveling state (`clear = 1`): crystal-clear dome with quarter-circle bevel,
 *    subtle inner wall depth, directional studio rim + Fresnel, Glisse 1.22dp diagonal rim shine,
 *    and warm bottom caustic (`#ffeadb`), keeping the center clear so the track shines through.
 */
private const val GLASS_THUMB_AGSL = """
uniform float4 capsule;
uniform float4 params; // x = clear (0..1), y = density, z = alphaMul (0..1)

float sdCapsule(float2 p, float4 b) {
    float2 c = (b.xy + b.zw) * 0.5;
    float2 h = max((b.zw - b.xy) * 0.5, float2(0.5));
    float r = min(h.x, h.y);
    float2 q = abs(p - c) - h + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float bevelHeight(float dUnits, float bevelUnits) {
    float u = clamp(-dUnits / max(bevelUnits, 2.0), 0.0, 1.0);
    float t = pow(max(u, 1e-4), 1.0 / 1.4);
    return sqrt(max(1.0 - (1.0 - t) * (1.0 - t), 0.0));
}

half4 main(float2 p) {
    float clear = clamp(params.x, 0.0, 1.0);
    float dens = max(params.y, 1.0);
    float alphaMul = clamp(params.z, 0.0, 1.0);
    float frost = 1.0 - clear;

    float2 c = (capsule.xy + capsule.zw) * 0.5;
    float2 sz = max(capsule.zw - capsule.xy, float2(1.0));
    float unitPx = max(sz.y / 120.0, 0.12);

    float d = sdCapsule(p, capsule);
    float dUnits = d / unitPx;
    float inside = clamp(0.5 - d, 0.0, 1.0);

    // Two-layer soft drop shadow outside thumb (subtle at rest, deeper floating shadow as clear lens).
    if (inside <= 0.001) {
        float shOff = mix(10.0, 22.0, clear) * unitPx;
        float shSoft = mix(20.0, 34.0, clear);
        float dNear = sdCapsule(p - float2(0.0, shOff), capsule) / unitPx;
        float dFar  = sdCapsule(p - float2(0.0, shOff * 1.6), capsule) / unitPx;
        float ny = clamp((p.y - c.y) / max(sz.y * 0.5, 1.0), -1.0, 1.0);
        float vFade = smoothstep(-0.1, 0.9, ny) * 0.92 + 0.08;
        float outside = smoothstep(-4.0, 12.0, dUnits);
        float sh = clamp(((1.0 - smoothstep(-6.0, shSoft, dNear)) + (1.0 - smoothstep(-10.0, shSoft * 1.5, dFar))) * mix(0.11, 0.14, clear) * vFade * outside, 0.0, 0.40) * alphaMul;
        return half4(half3(0.0), half(sh));
    }

    float bevelUnits = mix(36.0, 62.0, clear);
    float ePx = 1.25 * unitPx;
    float dX = sdCapsule(p + float2(ePx, 0.0), capsule) / unitPx;
    float dY = sdCapsule(p + float2(0.0, ePx), capsule) / unitPx;
    float2 g = float2(dX - dUnits, dY - dUnits);
    float2 dir = g / max(length(g), 1e-4);

    float h = bevelHeight(dUnits, bevelUnits);
    float hX = bevelHeight(dX, bevelUnits);
    float hY = bevelHeight(dY, bevelUnits);
    float2 hGrad = float2(hX - h, hY - h) / 1.25;
    float3 normal = normalize(float3(-hGrad * 42.0, 1.0));
    float depth = clamp(1.0 - h, 0.0, 1.0);

    float ny = clamp((p.y - c.y) / max(sz.y * 0.5, 1.0), -1.0, 1.0);
    float lyUnits = (p.y - c.y) / unitPx;

    float up = clamp(-dir.y, 0.0, 1.0);
    float right = clamp(dir.x, 0.0, 1.0);
    float left = clamp(-dir.x, 0.0, 1.0);
    float down = clamp(dir.y, 0.0, 1.0);

    // Resting frosted white pill (`#ffffff` center -> `#e9ebef` edge, verbatim RangeSlider/Switch).
    float3 restCol = mix(float3(1.0), float3(0.914, 0.922, 0.937), clamp(depth * 0.85 + max(ny, 0.0) * 0.25, 0.0, 1.0));
    float restA = frost;

    // Clear glass optics (studio rim + Fresnel + Glisse diagonal bezel shine + warm caustic).
    float fresnel = pow(clamp(1.0 - normal.z, 0.0, 1.0), 6.0);
    float deviceUnit = 1.0 / max(unitPx, 0.05);
    float rimW = max(deviceUnit * 1.1, 1.0);
    float rimLine = 1.0 - smoothstep(0.0, rimW * 1.6, abs(dUnits + rimW * 1.8));
    float fall = exp(-(lyUnits / 30.0) * (lyUnits / 30.0));
    float studio = right * right * fall * 0.9 + down * down * 0.2 + left * left * 0.55;

    float toLight = abs(dir.x + dir.y);
    float along = max(-d, 0.0) / (1.22 * dens * sqrt(max(1.0, toLight)));
    float bezelShine = along < 1.0
        ? (0.78 * pow(min(1.0, toLight), 1.5) * (1.0 - pow(max(along, 1e-4), 1.5)))
        : 0.0;

    float topSheen = (1.0 - smoothstep(-0.05, 0.72, ny)) * 0.20;
    float caustic = smoothstep(0.70, 0.98, depth) * down * 0.16;
    float innerBand = smoothstep(bevelUnits * -0.20, bevelUnits * -0.025, dUnits) * (up + left * 0.5 + right * 0.25) * 0.14;

    float clearWhite = (rimLine * studio * 0.65 + fresnel * right * 0.12 + bezelShine + topSheen) * clear;
    float clearCaustic = caustic * clear;
    float clearDark = innerBand * clear;

    float glassA = clamp(clearWhite + clearCaustic + clearDark + 0.06 * clear, 0.0, 0.88);
    float3 glassPremul = float3(1.0) * (clearWhite + 0.05 * clear) + float3(1.0, 0.92, 0.86) * clearCaustic;
    glassPremul = min(glassPremul, float3(glassA));

    float totalA = clamp(restA + glassA * (1.0 - restA), 0.0, 1.0) * inside * alphaMul;
    float3 totalPremul = (restCol * restA + glassPremul * (1.0 - restA)) * inside * alphaMul;
    totalPremul = clamp(totalPremul, float3(0.0), float3(totalA));
    return half4(half3(totalPremul), half(totalA));
}
"""
