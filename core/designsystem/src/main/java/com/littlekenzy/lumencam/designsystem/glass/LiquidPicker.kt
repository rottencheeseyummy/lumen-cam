package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.annotation.RequiresApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Resolves which tab index a scrubbing finger position (`fingerContentX`) corresponds to.
 * Prefers direct containment inside `[left, left + width]` and falls back to nearest tab center.
 */
internal fun resolveScrubTabIndex(fingerContentX: Float, tabBounds: List<Pair<Float, Float>>): Int {
    if (tabBounds.isEmpty()) return 0
    for (i in tabBounds.indices) {
        val (l, w) = tabBounds[i]
        if (fingerContentX >= l && fingerContentX <= l + w) return i
    }
    var bestIdx = 0
    var bestDist = Float.MAX_VALUE
    for (i in tabBounds.indices) {
        val (l, w) = tabBounds[i]
        val center = l + w * 0.5f
        val d = abs(fingerContentX - center)
        if (d < bestDist) {
            bestDist = d
            bestIdx = i
        }
    }
    return bestIdx
}

/**
 * Allocation-free overload used on hot 120–240 Hz pointer & VSYNC paths.
 */
internal fun resolveScrubTabIndex(
    fingerContentX: Float,
    lefts: FloatArray,
    widths: FloatArray,
    count: Int,
): Int {
    if (count <= 0) return 0
    for (i in 0 until count) {
        val l = lefts[i]
        val w = widths[i]
        if (w > 0f && fingerContentX >= l && fingerContentX <= l + w) return i
    }
    var bestIdx = 0
    var bestDist = Float.MAX_VALUE
    for (i in 0 until count) {
        val w = widths[i]
        if (w <= 0f) continue
        val center = lefts[i] + w * 0.5f
        val d = abs(fingerContentX - center)
        if (d < bestDist) {
            bestDist = d
            bestIdx = i
        }
    }
    return bestIdx
}

/**
 * Computes optical magnification scale factor (`1.0f .. 1.0f + maxExtraScale`) for a tab label
 * sitting under the traveling/held clear glass lens.
 */
internal fun computeLensMagnification(
    itemCenterX: Float,
    lensCenterX: Float,
    lensHalfWidth: Float,
    lensProgress: Float,
    maxExtraScale: Float = 0.24f,
): Float {
    val lp = lensProgress.coerceIn(0f, 1f)
    if (lp <= 0.001f) return 1f
    val reach = (lensHalfWidth * 1.18f).coerceAtLeast(1f)
    val norm = (abs(itemCenterX - lensCenterX) / reach).coerceIn(0f, 1f)
    val falloff = (1f - norm * norm)
    return 1f + maxExtraScale * lp * falloff
}

/**
 * Zero-allocation layout geometry cache for mode tabs so pointer events & VSYNC physics never
 * allocate lists or read Compose SnapshotStateMaps during active dragging.
 */
private class TabLayoutCache {
    var lefts = FloatArray(16)
    var widths = FloatArray(16)
    var count = 0

    fun ensureCapacity(n: Int) {
        if (lefts.size < n) {
            lefts = lefts.copyOf(maxOf(n, lefts.size * 2))
            widths = widths.copyOf(maxOf(n, widths.size * 2))
        }
    }

    fun update(index: Int, left: Float, width: Float): Boolean {
        if (index < 0) return false
        ensureCapacity(index + 1)
        if (index >= count) count = index + 1
        if (abs(lefts[index] - left) < 0.25f && abs(widths[index] - width) < 0.25f) return false
        lefts[index] = left
        widths[index] = width
        return true
    }

    fun has(index: Int): Boolean = index in 0 until count && widths[index] > 0f
    fun left(index: Int): Float = if (has(index)) lefts[index] else 0f
    fun width(index: Int): Float = if (has(index)) widths[index] else 0f
    fun center(index: Int): Float = if (has(index)) lefts[index] + widths[index] * 0.5f else 0f

    fun minCenter(limit: Int): Float {
        val n = minOf(count, limit)
        for (i in 0 until n) {
            if (widths[i] > 0f) return lefts[i] + widths[i] * 0.5f
        }
        return 0f
    }

    fun maxCenter(limit: Int): Float {
        val n = minOf(count, limit)
        for (i in (n - 1) downTo 0) {
            if (widths[i] > 0f) return lefts[i] + widths[i] * 0.5f
        }
        return 0f
    }

    fun hasAny(limit: Int): Boolean {
        val n = minOf(count, limit)
        for (i in 0 until n) if (widths[i] > 0f) return true
        return false
    }
}

private class LensSimulation {
    val mx = GlassSpring()
    val mw = GlassSpring()
    val press = GlassSpring()
    val bud = GlassSpring(1f)
    val landGlow = GlassSpring()
    val velStretch = GlassSpring()
    val restingFade = GlassSpring(1f)

    var initialised = false
    var active = false
    var pressed = false
    var dragging = false
    var apart = false
    var leaving = false
    var wasTraveling = false
    var landHoldSec = 0f
    var dragContentX: Float? = null
    var targetX = 0f
    var targetW = 0f
    var rawStretchTarget = 0f
    var autoScrollStepPx = 0f

    fun placeAt(centerX: Float, width: Float) {
        mx.snap(centerX)
        mw.snap(width)
    }
}

/**
 * Liquid Glass v3.2 segmented control (`GlassTabs` + `GlassLens`), ported from
 * `bilalgursen/liquid-glass` (`glass-lens.tsx` & `engine.ts`, MIT) and engineered for
 * **zero-recomposition 60/90/120 Hz draw-phase execution**:
 *
 * - **Resting**: crisp flat highlight pill behind the selected option (0% idle CPU).
 * - **Tap another option**: highlight leaves its option, swells (`+12% W`, `+35% H`) into clear
 *   refracting glass that glides on `GlassSprings.SLIDE`, magnifies labels under the lens, flashes
 *   a brief soft landing glow, and settles back into the flat highlight pill.
 * - **Press & drag on selected option**: lens opens briskly in place (`GlassSprings.LENS_PRESS`)
 *   and tracks the fingertip at 120 Hz via `Channel.CONFLATED` + `GlassSprings.LENS_DRAG` with
 *   zero coroutine restarts, zero per-frame recompositions, zero GC allocations, and tight-clipped
 *   AGSL lens shading (~73% fewer fragment invocations at full optical fidelity).
 */
@Composable
fun LiquidPicker(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    indicatorColor: Color = MaterialTheme.colorScheme.primary.copy(alpha = 0.92f),
    selectedTextColor: Color = Color.Black,
    textColor: Color = Color.White.copy(alpha = 0.86f),
    contentDescriptionPrefix: String = "Mode",
) {
    val density = LocalDensity.current
    val densityVal = density.density.coerceAtLeast(1f)
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()

    val layoutCache = remember { TabLayoutCache() }
    val layoutVersion = remember { mutableIntStateOf(0) }
    val scroll = rememberScrollState()
    val sim = remember { LensSimulation() }
    val wakeChannel = remember { Channel<Unit>(Channel.CONFLATED) }

    // Draw/layer-phase states ONLY — NEVER read in the @Composable body so dragging causes
    // 0 recompositions and 0 relayouts across the entire mode bar!
    val renderCenterX = remember { mutableFloatStateOf(0f) }
    val renderWidth = remember { mutableFloatStateOf(0f) }
    val renderPress = remember { mutableFloatStateOf(0f) }
    val renderBud = remember { mutableFloatStateOf(1f) }
    val renderLandGlow = remember { mutableFloatStateOf(0f) }
    val renderVelStretch = remember { mutableFloatStateOf(0f) }
    val renderRestingFade = remember { mutableFloatStateOf(1f) }
    val renderActive = remember { mutableStateOf(false) }
    val renderApart = remember { mutableStateOf(false) }
    val renderTraveling = remember { mutableStateOf(false) }

    var scrubbing by remember { mutableStateOf(false) }
    var hoveredIndex by remember { mutableIntStateOf(selectedIndex) }

    val latestSelected by rememberUpdatedState(selectedIndex)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestItemsCount by rememberUpdatedState(items.size)

    fun wake() {
        wakeChannel.trySend(Unit)
    }

    fun syncRenderOutputs() {
        renderCenterX.floatValue = sim.mx.x
        renderWidth.floatValue = sim.mw.x
        renderPress.floatValue = sim.press.x
        renderBud.floatValue = sim.bud.x
        renderLandGlow.floatValue = sim.landGlow.x
        renderVelStretch.floatValue = sim.velStretch.x
        renderRestingFade.floatValue = sim.restingFade.x
        if (renderActive.value != sim.active) renderActive.value = sim.active
        if (renderApart.value != sim.apart) renderApart.value = sim.apart
    }

    fun stopLens() {
        sim.active = false
        sim.pressed = false
        sim.dragging = false
        sim.apart = false
        sim.leaving = false
        sim.wasTraveling = false
        sim.dragContentX = null
        sim.rawStretchTarget = 0f
        sim.autoScrollStepPx = 0f
        sim.press.snap(0f)
        sim.bud.snap(1f)
        sim.landGlow.snap(0f)
        sim.landHoldSec = 0f
        sim.velStretch.snap(0f)
        sim.restingFade.snap(1f)
        if (sim.targetW > 0f) sim.placeAt(sim.targetX, sim.targetW)
        if (renderTraveling.value) renderTraveling.value = false
        syncRenderOutputs()
    }

    // Keep hoveredIndex synced when idle.
    LaunchedEffect(selectedIndex, scrubbing) {
        if (!scrubbing) hoveredIndex = selectedIndex
    }

    // Respond to selectedIndex / layout changes: travel as a clear glass lens (glass-lens.tsx sync()).
    LaunchedEffect(selectedIndex, layoutVersion.intValue, reduceMotion) {
        if (!layoutCache.has(selectedIndex)) return@LaunchedEffect
        val goalX = layoutCache.center(selectedIndex)
        val goalW = layoutCache.width(selectedIndex)

        if (!sim.initialised || reduceMotion) {
            sim.targetX = goalX
            sim.targetW = goalW
            sim.placeAt(goalX, goalW)
            sim.initialised = true
            stopLens()
            val viewport = scroll.viewportSize
            if (viewport > 0) {
                scroll.scrollTo((goalX - viewport * 0.5f).toInt().coerceIn(0, scroll.maxValue))
            }
            return@LaunchedEffect
        }

        val movedEnough = abs(goalX - sim.targetX) > 0.5f || abs(goalW - sim.targetW) > 0.5f
        sim.targetX = goalX
        sim.targetW = goalW

        if (sim.apart) {
            sim.apart = false
            sim.leaving = false
            sim.restingFade.snap(0f)
        }

        if (movedEnough && !sim.dragging) {
            if (!sim.active) {
                sim.active = true
                renderActive.value = true
            }
            wake()
            val viewport = scroll.viewportSize
            if (viewport > 0) {
                launch {
                    scroll.animateScrollTo((goalX - viewport * 0.5f).toInt().coerceIn(0, scroll.maxValue))
                }
            }
        }
    }

    // Single persistent VSYNC-synced analytical spring loop: sleeps on wakeChannel at 0% CPU when
    // idle and NEVER cancels/restarts mid-drag during 120–240 Hz touch streams!
    LaunchedEffect(reduceMotion) {
        if (reduceMotion) {
            stopLens()
            return@LaunchedEffect
        }
        while (true) {
            wakeChannel.receive()
            if (!sim.active) continue
            var lastNs = 0L
            while (true) {
                val keepRunning = withFrameNanos { now ->
                    if (!sim.active) return@withFrameNanos false
                    val dt = if (lastNs == 0L) 1f / 60f else ((now - lastNs) * 1e-9f).coerceIn(1e-4f, 0.05f)
                    lastNs = now

                    // Synchronous zero-allocation edge auto-scroll during drag.
                    val scrollStep = sim.autoScrollStepPx
                    if (sim.dragging && scrollStep != 0f && scroll.maxValue > 0) {
                        val consumed = scroll.dispatchRawDelta(scrollStep)
                        val dcxNow = sim.dragContentX
                        if (consumed != 0f && dcxNow != null) {
                            sim.dragContentX = dcxNow + consumed
                        }
                    }

                    // Resolve spring goal without allocations.
                    var goalX = sim.targetX
                    var goalW = sim.targetW
                    val dcx = sim.dragContentX
                    val itemCount = latestItemsCount
                    if (sim.dragging && dcx != null && layoutCache.hasAny(itemCount)) {
                        val minC = layoutCache.minCenter(itemCount)
                        val maxC = layoutCache.maxCenter(itemCount)
                        val clampedX = dcx.coerceIn(minC, maxC)
                        val nearIdx = resolveScrubTabIndex(
                            fingerContentX = clampedX,
                            lefts = layoutCache.lefts,
                            widths = layoutCache.widths,
                            count = minOf(layoutCache.count, itemCount),
                        )
                        goalX = clampedX
                        goalW = layoutCache.width(nearIdx).takeIf { it > 0f } ?: sim.targetW
                    } else if (sim.apart) {
                        goalX = sim.mx.x
                        goalW = sim.mw.x
                    }

                    val xSpec = if (sim.dragging) GlassSprings.LENS_DRAG else GlassSprings.SLIDE
                    val wSpec = if (sim.dragging) GlassSprings.LENS_WIDTH else GlassSprings.SLIDE
                    val movingX = stepSpring(sim.mx, goalX, xSpec, dt)
                    val movingW = stepSpring(sim.mw, goalW, wSpec, dt)

                    // Lens stays clear until within 6% of target option width.
                    val traveling = !sim.dragging && abs(sim.mx.x - goalX) > sim.targetW.coerceAtLeast(1f) * GlassLensConstants.ARRIVAL_THRESHOLD_RATIO
                    if (sim.wasTraveling && !traveling && !sim.pressed && !sim.apart && !sim.leaving) {
                        sim.landHoldSec = GlassLensConstants.BRIEF_HOLD_SEC
                    }
                    sim.wasTraveling = traveling

                    val open = sim.pressed || traveling || sim.apart
                    val nextTraveling = open && !sim.leaving
                    if (renderTraveling.value != nextTraveling) renderTraveling.value = nextTraveling

                    val movingPress = stepSpring(sim.press, if (open) 1f else 0f, GlassSprings.LENS_PRESS, dt)
                    val movingBud = stepSpring(sim.bud, if (sim.leaving) 0f else 1f, GlassSprings.LENS_PRESS, dt)

                    // Resting pill fade while apart glass buds.
                    val fadeTarget = if (sim.apart && !sim.leaving) 0f else if (sim.leaving) 1f else 0f
                    val movingFade = if (sim.apart || sim.leaving) {
                        stepSpring(sim.restingFade, fadeTarget, 24f, 1f, dt)
                    } else {
                        false
                    }

                    // Velocity stretch decays smoothly to 0 on release.
                    val stretchTarget = if (sim.dragging) sim.rawStretchTarget else 0f
                    val movingStretch = stepSpring(sim.velStretch, stretchTarget, GlassSprings.LENS_PRESS, dt)
                    sim.rawStretchTarget *= 0.80f

                    // Landing glow spring (GLOW_BRIEF).
                    val holdingGlow = sim.landHoldSec > 0f
                    if (holdingGlow) sim.landHoldSec = (sim.landHoldSec - dt).coerceAtLeast(0f)
                    val glowTarget = if (holdingGlow) 1f else 0f
                    val glowSpec = if (holdingGlow) GlassSprings.GLOW_BRIEF_RISE else GlassSprings.GLOW_BRIEF_FADE
                    val movingGlow = stepSpring(sim.landGlow, glowTarget, glowSpec, dt)

                    if (sim.leaving && sim.bud.x < 0.02f) {
                        stopLens()
                        return@withFrameNanos false
                    }

                    syncRenderOutputs()

                    val anyMoving = movingX || movingW || movingPress || movingBud || movingFade || movingStretch || holdingGlow || movingGlow
                    if (!anyMoving && !sim.pressed && !sim.apart) {
                        stopLens()
                        return@withFrameNanos false
                    }
                    true
                }
                if (!keepRunning) break
            }
        }
    }

    val lensBrush = rememberGlassLensBrush()
    val baseLabelStyle = MaterialTheme.typography.labelMedium
    val padPx = with(density) { 4.dp.toPx() }
    val strokePx = with(density) { 1.35.dp.toPx() }

    Box(
        modifier = modifier
            .pointerInput(items.size, reduceMotion) {
                if (reduceMotion) return@pointerInput
                val grabSlopPx = 10.dp.toPx()
                val selectedDragThresholdPx = 2.dp.toPx()
                val otherDragThresholdPx = 4.dp.toPx()
                val edgeZonePx = 34.dp.toPx()
                val maxAutoScrollStepPx = 12.dp.toPx()
                val maxStretchPx = 7.dp.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val itemCount = latestItemsCount
                    if (!layoutCache.hasAny(itemCount)) return@awaitEachGesture

                    val downContentX = down.position.x + scroll.value
                    val selIdx = latestSelected
                    val hasActive = layoutCache.has(selIdx)
                    val pillL = if (hasActive) layoutCache.left(selIdx) else (sim.mx.x - sim.mw.x * 0.5f)
                    val pillR = if (hasActive) (pillL + layoutCache.width(selIdx)) else (sim.mx.x + sim.mw.x * 0.5f)
                    val onSelected = downContentX >= (pillL - grabSlopPx) && downContentX <= (pillR + grabSlopPx)
                    val dragThresholdPx = if (onSelected) selectedDragThresholdPx else otherDragThresholdPx

                    // Cancel any outgoing apart lens on fresh press.
                    if (sim.leaving) stopLens()

                    var holdJob: Job? = null
                    var lastX = down.position.x
                    var dragged = false
                    var cancelled = false

                    fun appearApartAt(contentX: Float) {
                        if (sim.active) return
                        val n = minOf(layoutCache.count, latestItemsCount)
                        val idx = resolveScrubTabIndex(contentX, layoutCache.lefts, layoutCache.widths, n)
                        if (!layoutCache.has(idx)) return
                        sim.placeAt(layoutCache.center(idx), layoutCache.width(idx))
                        sim.bud.snap(0f)
                        sim.press.snap(1f)
                        sim.restingFade.snap(1f)
                        sim.apart = true
                        sim.leaving = false
                        sim.active = true
                        sim.pressed = true
                        sim.dragging = true
                        sim.dragContentX = contentX
                        scrubbing = true
                        hoveredIndex = idx
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        wake()
                    }

                    if (onSelected) {
                        // Press on selected yellow pill: open clear glass lens immediately in place.
                        if (!sim.active && hasActive) {
                            sim.placeAt(layoutCache.center(selIdx), layoutCache.width(selIdx))
                        }
                        sim.active = true
                        sim.pressed = true
                        sim.apart = false
                        sim.leaving = false
                        sim.dragContentX = downContentX
                        scrubbing = true
                        hoveredIndex = selIdx
                        view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        wake()
                    } else {
                        // Press on another option: quick tap sends lens traveling; holding >= 100ms
                        // (or dragging >= 4dp) buds clear glass right out of the press.
                        sim.pressed = true
                        holdJob = scope.launch {
                            delay(GlassLensConstants.HOLD_MS)
                            if (sim.pressed && !sim.active) {
                                appearApartAt(lastX + scroll.value)
                            }
                        }
                    }

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            if (change == null) cancelled = true
                            else if (dragged || sim.apart) change.consume()
                            break
                        }

                        val curX = change.position.x
                        val dx = curX - lastX
                        lastX = curX

                        if (!dragged && abs(curX - down.position.x) >= dragThresholdPx) {
                            dragged = true
                            holdJob?.cancel()
                            holdJob = null
                            if (!onSelected && !sim.active) {
                                appearApartAt(curX + scroll.value)
                            } else if (onSelected) {
                                sim.dragging = true
                                wake()
                            }
                        }

                        if (dragged || sim.apart) {
                            if (dragged) change.consume()

                            // Edge auto-scroll for scrollable tab rows.
                            if (dragged && scroll.maxValue > 0) {
                                val viewportW = size.width.toFloat()
                                sim.autoScrollStepPx = when {
                                    curX > viewportW - edgeZonePx -> {
                                        val t = ((curX - (viewportW - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                                        t * maxAutoScrollStepPx
                                    }
                                    curX < edgeZonePx -> {
                                        val t = ((edgeZonePx - curX) / edgeZonePx).coerceIn(0f, 1f)
                                        -t * maxAutoScrollStepPx
                                    }
                                    else -> 0f
                                }
                            } else {
                                sim.autoScrollStepPx = 0f
                            }

                            val fingerContentX = curX + scroll.value
                            sim.dragContentX = fingerContentX
                            val n = minOf(layoutCache.count, latestItemsCount)
                            val idx = resolveScrubTabIndex(fingerContentX, layoutCache.lefts, layoutCache.widths, n)
                            if (idx != hoveredIndex) {
                                hoveredIndex = idx
                                view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            }
                            if (dragged) {
                                sim.rawStretchTarget = (dx * 0.42f).coerceIn(-maxStretchPx, maxStretchPx)
                            }
                            // Signal wake channel (lock-free, no coroutine restart or recomposition).
                            if (!sim.active) {
                                sim.active = true
                                wake()
                            }
                        }
                    }

                    holdJob?.cancel()
                    holdJob = null
                    sim.pressed = false
                    sim.dragging = false
                    sim.dragContentX = null
                    sim.autoScrollStepPx = 0f
                    sim.rawStretchTarget = 0f

                    val wasInteractive = scrubbing || sim.apart || dragged
                    scrubbing = false

                    if (wasInteractive) {
                        val finalIdx = if (cancelled) {
                            latestSelected
                        } else {
                            hoveredIndex.coerceIn(0, (latestItemsCount - 1).coerceAtLeast(0))
                        }

                        if (cancelled && sim.apart) {
                            sim.leaving = true
                            wake()
                        } else {
                            sim.apart = false
                            sim.leaving = false
                            if (layoutCache.has(finalIdx)) {
                                sim.targetX = layoutCache.center(finalIdx)
                                sim.targetW = layoutCache.width(finalIdx)
                                val viewport = scroll.viewportSize
                                if (viewport > 0) {
                                    scope.launch {
                                        scroll.animateScrollTo((sim.targetX - viewport * 0.5f).toInt().coerceIn(0, scroll.maxValue))
                                    }
                                }
                            }
                            wake()
                            if (finalIdx != latestSelected) {
                                latestOnSelect(finalIdx)
                            }
                        }
                    }
                }
            },
    ) {
        // Layer 1 (clipped inside bar, BEHIND labels): Flat highlight pill — pure draw-phase reads.
        Box(
            modifier = Modifier
                .matchParentSize()
                .clipToBounds(),
        ) {
            Canvas(Modifier.matchParentSize()) {
                // Subscribe to layout updates so initial pill draws as soon as tabs measure.
                layoutVersion.intValue
                val selIdx = selectedIndex
                if (!layoutCache.has(selIdx)) return@Canvas
                val selLeft = layoutCache.left(selIdx)
                val selWidth = layoutCache.width(selIdx)
                val scrollX = scroll.value.toFloat()

                val top = padPx
                val h = (size.height - padPx * 2f).coerceAtLeast(1f)
                val active = renderActive.value
                if (!active) {
                    val vl = selLeft - scrollX
                    drawRoundRect(
                        color = indicatorColor,
                        topLeft = Offset(vl, top),
                        size = Size(selWidth.coerceAtLeast(1f), h),
                        cornerRadius = CornerRadius(h * 0.5f),
                    )
                } else if (renderApart.value) {
                    val alpha = indicatorColor.alpha * renderRestingFade.floatValue.coerceIn(0f, 1f)
                    if (alpha > 0.01f) {
                        val vl = selLeft - scrollX
                        drawRoundRect(
                            color = indicatorColor.copy(alpha = alpha),
                            topLeft = Offset(vl, top),
                            size = Size(selWidth.coerceAtLeast(1f), h),
                            cornerRadius = CornerRadius(h * 0.5f),
                        )
                    }
                } else {
                    val pVal = renderPress.floatValue
                    val pc = pVal.coerceIn(0f, 1f)
                    val sVal = renderBud.floatValue.coerceIn(0f, 1f)
                    val wVal = renderWidth.floatValue
                    val cxVal = renderCenterX.floatValue
                    val landGlowVal = renderLandGlow.floatValue.coerceIn(0f, 1f)

                    val frost = (1f - pc).coerceIn(0f, 1f)
                    val alpha = indicatorColor.alpha * frost * sVal
                    if (alpha > 0.01f && wVal > 1f) {
                        val pClamped = pVal.coerceIn(-0.12f, 1.15f)
                        val pillW = wVal * (1f + GlassLensConstants.TRAVEL_W * pClamped * 0.5f)
                        val vl = (cxVal - scrollX) - pillW * 0.5f
                        val glowLift = landGlowVal * 0.28f
                        val pillCol = lerp(indicatorColor, Color.White, glowLift).copy(alpha = alpha)
                        drawRoundRect(
                            color = pillCol,
                            topLeft = Offset(vl, top),
                            size = Size(pillW.coerceAtLeast(1f), h),
                            cornerRadius = CornerRadius(h * 0.5f),
                        )
                    }
                }
            }
        }

        // Layer 2 (horizontally scrollable): Option labels with draw/layer-phase optical magnification
        // and draw-phase color morph — ZERO recompositions during the entire drag gesture!
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .horizontalScroll(scroll, enabled = !scrubbing)
                .selectableGroup(),
        ) {
            Row(Modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                items.forEachIndexed { index, label ->
                    val isSelected = index == selectedIndex
                    val labelStyle = remember(baseLabelStyle, isSelected) {
                        baseLabelStyle.copy(
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.SemiBold,
                        )
                    }

                    Box(
                        modifier = Modifier
                            .onGloballyPositioned { c ->
                                val p = c.positionInParent().x
                                val w = c.size.width.toFloat()
                                if (layoutCache.update(index, p, w)) {
                                    layoutVersion.intValue++
                                }
                            }
                            .selectable(
                                selected = isSelected,
                                role = Role.Tab,
                                onClick = {
                                    if (!scrubbing) onSelect(index)
                                },
                            )
                            .semantics { contentDescription = "$contentDescriptionPrefix $label" }
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            text = label.uppercase(),
                            style = labelStyle,
                            maxLines = 1,
                            softWrap = false,
                            color = {
                                val active = renderActive.value
                                if (!active) {
                                    if (isSelected) selectedTextColor else textColor
                                } else {
                                    val pc = renderPress.floatValue.coerceIn(0f, 1f)
                                    val sVal = renderBud.floatValue.coerceIn(0f, 1f)
                                    val activeClear = pc * sVal
                                    val lensCx = renderCenterX.floatValue
                                    val lensHalfW = (renderWidth.floatValue * 0.5f).coerceAtLeast(1f)
                                    val itemCx = if (layoutCache.has(index)) layoutCache.center(index) else lensCx
                                    val reach = (lensHalfW * 1.05f).coerceAtLeast(1f)
                                    val underLens = 1f - (abs(itemCx - lensCx) / reach).coerceIn(0f, 1f)

                                    val idleColor = if (isSelected && !renderTraveling.value) selectedTextColor else textColor
                                    val lensColor = lerp(textColor, Color.White, underLens)
                                    lerp(idleColor, lensColor, activeClear)
                                }
                            },
                            modifier = Modifier.graphicsLayer {
                                if (reduceMotion || !renderActive.value) {
                                    scaleX = 1f
                                    scaleY = 1f
                                } else {
                                    val pc = renderPress.floatValue.coerceIn(0f, 1f)
                                    val sVal = renderBud.floatValue.coerceIn(0f, 1f)
                                    val activeClear = pc * sVal
                                    val lensCx = renderCenterX.floatValue
                                    val lensHalfW = (renderWidth.floatValue * 0.5f).coerceAtLeast(1f)
                                    val itemCx = if (layoutCache.has(index)) layoutCache.center(index) else lensCx
                                    val mag = computeLensMagnification(
                                        itemCenterX = itemCx,
                                        lensCenterX = lensCx,
                                        lensHalfWidth = lensHalfW,
                                        lensProgress = activeClear,
                                        maxExtraScale = 0.16f,
                                    )
                                    scaleX = mag
                                    scaleY = mag
                                }
                            },
                        )
                    }
                }
            }
        }

        // Layer 3 (UNCLIPPED floating overlay ABOVE labels): Crystal-clear Liquid Glass v3.2 lens optics.
        // Reads animation state strictly in draw phase AND tight-clips AGSL drawRect to the lens + shadow
        // bounding box (~73% fewer fragment shader invocations at 100% identical visual quality).
        Canvas(Modifier.matchParentSize()) {
            if (!renderActive.value) return@Canvas
            val pVal = renderPress.floatValue
            val pc = pVal.coerceIn(0f, 1f)
            val sVal = renderBud.floatValue.coerceIn(0f, 1.15f)
            val wVal = renderWidth.floatValue
            val landGlowVal = renderLandGlow.floatValue.coerceIn(0f, 1f)
            if ((pc <= 0.01f && landGlowVal <= 0.01f) || sVal <= 0.02f || wVal <= 1f) return@Canvas

            val cxVal = renderCenterX.floatValue
            val vStretch = renderVelStretch.floatValue
            val baseH = (size.height - padPx * 2f).coerceAtLeast(12f)
            val pClamped = pVal.coerceIn(-0.12f, 1.15f)
            val lensW = (wVal * (1f + GlassLensConstants.TRAVEL_W * pClamped) + abs(vStretch) * 0.55f) * sVal
            val lensH = (baseH * (1f + GlassLensConstants.TRAVEL_H * pClamped) - abs(vStretch) * 0.14f) * sVal
            val vCx = cxVal - scroll.value
            val vCy = size.height * 0.5f
            val vl = vCx - lensW * 0.5f
            val vr = vCx + lensW * 0.5f
            val vt = vCy - lensH * 0.5f
            val vb = vCy + lensH * 0.5f

            if (lensBrush != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                // Tight optical bounding rect covering the lens + its full downward floating drop shadow.
                val unitPx = (lensH / 120f).coerceAtLeast(0.15f)
                val padX = (52f * unitPx).coerceAtLeast(14f * densityVal)
                val padTop = (20f * unitPx).coerceAtLeast(6f * densityVal)
                val padBottom = (84f * unitPx).coerceAtLeast(24f * densityVal)

                lensBrush.update(
                    l = vl,
                    t = vt,
                    r = vr,
                    b = vb,
                    pillColor = indicatorColor,
                    clear = pc,
                    density = densityVal,
                    landGlow = landGlowVal,
                )
                drawRect(
                    brush = lensBrush.brush,
                    topLeft = Offset(vl - padX, vt - padTop),
                    size = Size(lensW + padX * 2f, lensH + padTop + padBottom),
                )
            } else if (pc > 0.01f) {
                val radius = CornerRadius(lensH * 0.5f)
                drawRoundRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.White.copy(alpha = 0.22f * pc),
                        0.45f to Color.White.copy(alpha = 0.04f * pc),
                        1.0f to Color(0xFFFFEBD9).copy(alpha = 0.13f * pc),
                        startY = vt,
                        endY = vb,
                    ),
                    topLeft = Offset(vl, vt),
                    size = Size(lensW, lensH),
                    cornerRadius = radius,
                )
                drawRoundRect(
                    brush = Brush.linearGradient(
                        0.0f to Color.White.copy(alpha = (0.82f + 0.16f * landGlowVal) * pc),
                        0.45f to Color.White.copy(alpha = 0.18f * pc),
                        1.0f to Color.White.copy(alpha = (0.70f + 0.18f * landGlowVal) * pc),
                        start = Offset(vl, vt),
                        end = Offset(vr, vb),
                    ),
                    topLeft = Offset(vl, vt),
                    size = Size(lensW, lensH),
                    cornerRadius = radius,
                    style = Stroke(width = strokePx),
                )
            }
        }
    }
}

private class GlassLensBrush(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        pillColor: Color,
        clear: Float,
        density: Float,
        landGlow: Float,
    ) {
        val s = shader as RuntimeShader
        s.setFloatUniform("capsule", l, t, r, b)
        s.setFloatUniform("pillColor", pillColor.red, pillColor.green, pillColor.blue, pillColor.alpha)
        s.setFloatUniform("params", clear, density, landGlow, 0f)
    }
}

@Composable
private fun rememberGlassLensBrush(): GlassLensBrush? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember { createGlassLensBrush() }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createGlassLensBrush(): GlassLensBrush {
    val s = RuntimeShader(GLASS_LENS_AGSL)
    return GlassLensBrush(s, ShaderBrush(s))
}

/**
 * AGSL Liquid Glass v3.2 Traveling Lens (`GlassLens`), ported from
 * `bilalgursen/liquid-glass` (`engine.ts` `FRAGMENT` & `glass-lens.tsx`, MIT):
 *  - Seamless morph from resting flat highlight pill (`clear = 0`) to clear refracting glass (`clear = 1`)
 *  - Two-layer tight + ambient floating drop shadow (scaled by `clear`)
 *  - Quarter-circle bevel height field (`bevel = mix(33.6, 55.8, clear)` in `DESIGN_HEIGHT = 120` units)
 *  - Soft top reflection, subtle multi-band inner wall shading, directional studio rim + Fresnel
 *  - Glisse / iOS `1.22dp` diagonal specular rim shine + warm bottom caustic
 *  - Brief landing illumination (`GLOW_BRIEF`)
 *  - Strictly valid Skia premultiplied alpha output (`premul <= alpha`)
 */
private const val GLASS_LENS_AGSL = """
uniform float4 capsule;
uniform float4 pillColor;
uniform float4 params; // x = clear (0..1), y = density, z = landGlow (0..1)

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
    float landGlow = clamp(params.z, 0.0, 1.0);

    float2 c = (capsule.xy + capsule.zw) * 0.5;
    float2 sz = max(capsule.zw - capsule.xy, float2(1.0));
    float unitPx = max(sz.y / 120.0, 0.15);

    float d = sdCapsule(p, capsule);
    float dUnits = d / unitPx;
    float inside = clamp(0.5 - d, 0.0, 1.0);

    // Two-layer soft drop shadow outside clear glass (engine.ts lines 1255-1262).
    if (inside <= 0.001) {
        if (clear <= 0.01) return half4(0.0);
        float shOff = 22.0 * 0.9 * mix(0.5, 1.0, clear) * unitPx;
        float shSoft = 34.0 * 0.9 * mix(0.6, 1.0, clear);
        float dNear = sdCapsule(p - float2(0.0, shOff), capsule) / unitPx;
        float dFar  = sdCapsule(p - float2(0.0, shOff * 1.6), capsule) / unitPx;
        float ny = clamp((p.y - c.y) / max(sz.y * 0.5, 1.0), -1.0, 1.0);
        float vFade = smoothstep(-0.1, 0.9, ny) * 0.92 + 0.08;
        float outside = smoothstep(-4.0, 14.0, dUnits);
        float sh = clamp(((1.0 - smoothstep(-6.0, shSoft, dNear)) + (1.0 - smoothstep(-10.0, shSoft * 1.5, dFar))) * 0.12 * clear * vFade * outside, 0.0, 0.42);
        return half4(half3(0.0), half(sh));
    }

    // Quarter-circle bevel normal & outward edge direction (exact glass-lens.tsx bevel = lerp(33.6, 55.8, clear)).
    float bevelUnits = mix(33.6, 55.8, clear);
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

    // Directional studio rim line + pow(1 - normal.z, 6) Fresnel.
    float fresnel = pow(clamp(1.0 - normal.z, 0.0, 1.0), 6.0);
    float deviceUnit = 1.0 / max(unitPx, 0.05);
    float rimW = max(deviceUnit * 1.1, 1.0);
    float rimLine = 1.0 - smoothstep(0.0, rimW * 1.6, abs(dUnits + rimW * 1.8));
    float fall = exp(-(lyUnits / 30.0) * (lyUnits / 30.0));
    float studio = right * right * fall * 0.9 + down * down * 0.2 + left * left * 0.55;

    // Glisse / iOS 1.22dp diagonal bezel rim shine.
    float toLight = abs(dir.x + dir.y);
    float along = max(-d, 0.0) / (1.22 * dens * sqrt(max(1.0, toLight)));
    float bezelShine = along < 1.0
        ? (0.74 * pow(min(1.0, toLight), 1.5) * (1.0 - pow(max(along, 1e-4), 1.5)))
        : 0.0;

    // Subtle upper clearcoat + warm bottom caustic + brief landing glow.
    float topSheen = (1.0 - smoothstep(-0.05, 0.72, ny)) * 0.18;
    float caustic = smoothstep(0.72, 0.98, depth) * down * 0.15;
    float innerBand = smoothstep(bevelUnits * -0.20, bevelUnits * -0.025, dUnits) * (up + left * 0.5 + right * 0.25) * 0.14;
    float glowBoost = landGlow * 0.22;

    // Clear-glass specular/caustic/body overlay (keeps center crystal-clear so magnified text stays sharp).
    float clearWhite = (rimLine * studio * 0.64 + fresnel * right * 0.12 + bezelShine + topSheen) * clear + glowBoost * 0.65;
    float clearCaustic = caustic * clear;
    float clearBodyTint = 0.05 * clear;
    float clearDark = innerBand * clear;

    float totalA = clamp(clearWhite + clearCaustic + clearBodyTint + clearDark, 0.0, 0.88) * inside;
    float3 totalPremul = (float3(1.0) * clearWhite
                        + float3(1.0, 0.92, 0.86) * clearCaustic
                        + pillColor.rgb * clearBodyTint) * inside;
    totalPremul = clamp(totalPremul, float3(0.0), float3(totalA));
    return half4(half3(totalPremul), half(totalA));
}
"""
