package com.littlekenzy.lumencam.designsystem.glass

import android.graphics.RuntimeShader
import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.coroutineScope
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
 * Computes optical magnification scale factor (`1.0f .. 1.24f`) for a tab label sitting under
 * the floating crystal zoom-glass lens.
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
 * Interactive Liquid-Glass segmented picker (the camera mode switcher):
 *
 * - **Idle**: active tab carries the golden/yellow liquid metaball highlight pill.
 * - **Press active highlight**: immediately inflates with a jelly spring into an elevated
 *   **crystal magnifying zoom-glass lens** that pops out beyond the bar, magnifies the text
 *   underneath, and registers live GPU background refraction.
 * - **Drag across tabs**: lens tracks the finger like liquid (with velocity stretch, edge
 *   auto-scroll, and light haptic ticks on each tab crossing) without thrashing camera sessions.
 * - **Release**: switches to the hovered tab and shrinks smoothly with a jelly spring back into
 *   the normal yellow highlight pill.
 * - **Quick tap another tab**: glides the yellow metaball capsule directly with elastic droplet tail.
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
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val reduceMotion = rememberReduceMotion()
    val glassRegistry = LocalGlassRegistry.current

    val positions = remember { mutableStateMapOf<Int, Pair<Float, Float>>() } // index -> (left, width) in content px
    val left = remember { Animatable(0f) }
    val right = remember { Animatable(0f) }
    val lag = remember { Animatable(0f) }
    val lensProgress = remember { Animatable(0f) } // 0 = normal yellow pill, 1 = inflated crystal zoom-glass lens
    val velocityStretch = remember { Animatable(0f) } // horizontal velocity-driven liquid elongation (px)

    val scroll = rememberScrollState()
    val initialised = remember { booleanArrayOf(false) }

    var scrubbing by remember { mutableStateOf(false) }
    var hoveredIndex by remember { mutableIntStateOf(selectedIndex) }
    var containerRootBounds by remember { mutableStateOf<Rect?>(null) }

    val latestSelected by rememberUpdatedState(selectedIndex)
    val latestOnSelect by rememberUpdatedState(onSelect)
    val latestItemsCount by rememberUpdatedState(items.size)

    // Keep hoveredIndex synced when idle
    LaunchedEffect(selectedIndex, scrubbing) {
        if (!scrubbing) hoveredIndex = selectedIndex
    }

    // Cleanup temporary GPU refraction region for the floating zoom lens on dispose
    DisposableEffect(glassRegistry) {
        onDispose { glassRegistry?.regions?.remove("modes_lens") }
    }

    val target = positions[selectedIndex]
    LaunchedEffect(target, selectedIndex, reduceMotion, scrubbing) {
        if (scrubbing) return@LaunchedEffect
        val t = target ?: return@LaunchedEffect
        val tl = t.first
        val tr = t.first + t.second
        if (!initialised[0] || reduceMotion) {
            left.snapTo(tl); right.snapTo(tr); lag.snapTo((tl + tr) / 2f)
            initialised[0] = true
            val viewport = scroll.viewportSize
            if (viewport > 0) {
                scroll.scrollTo((((tl + tr) / 2f) - viewport / 2f).toInt().coerceIn(0, scroll.maxValue))
            }
            return@LaunchedEffect
        }
        val movingRight = tr > right.value
        val stiff = spring<Float>(dampingRatio = 0.55f, stiffness = 310f)
        val soft = spring<Float>(dampingRatio = 0.48f, stiffness = 210f)
        val lagSpec = spring<Float>(dampingRatio = 0.46f, stiffness = 155f)
        coroutineScope {
            launch { left.animateTo(tl, if (movingRight) soft else stiff) }
            launch { right.animateTo(tr, if (movingRight) stiff else soft) }
            launch { lag.animateTo((tl + tr) / 2f, lagSpec) }
            launch {
                val viewport = scroll.viewportSize
                if (viewport > 0) {
                    scroll.animateScrollTo((((tl + tr) / 2f) - viewport / 2f).toInt().coerceIn(0, scroll.maxValue))
                }
            }
        }
    }

    val metaballBrush = rememberMetaballBrush()
    val zoomLensBrush = rememberZoomLensBrush()

    val lp = lensProgress.value
    val vStretch = velocityStretch.value

    // Register elevated magnifying zoom-glass lens into the live GPU refraction pass while active
    LaunchedEffect(lp, left.value, right.value, scroll.value, containerRootBounds, vStretch) {
        val reg = glassRegistry ?: return@LaunchedEffect
        val root = containerRootBounds
        if (lp <= 0.05f || root == null) {
            reg.regions.remove("modes_lens")
            return@LaunchedEffect
        }
        with(density) {
            val inflateX = 8.dp.toPx() * lp + abs(vStretch) * 0.55f
            val inflateY = 9.dp.toPx() * lp - abs(vStretch) * 0.14f
            val padY = 4.dp.toPx()
            val vl = (left.value - scroll.value) - inflateX
            val vr = (right.value - scroll.value) + inflateX
            val vt = padY - inflateY
            val vb = root.height - padY + inflateY
            val lensW = (vr - vl).coerceAtLeast(1f)
            val lensH = (vb - vt).coerceAtLeast(1f)
            val screenRect = Rect(
                left = root.left + vl,
                top = root.top + vt,
                right = root.left + vl + lensW,
                bottom = root.top + vt + lensH,
            )
            reg.regions["modes_lens"] = GlassRect(screenRect, lensH * 0.5f, order = 1)
        }
    }

    Box(
        modifier = modifier
            .onGloballyPositioned { coords ->
                val b = coords.boundsInRoot()
                if (b.width > 0f && b.height > 0f) containerRootBounds = b
            }
            .pointerInput(items.size, reduceMotion) {
                val grabSlopPx = 12.dp.toPx()
                val edgeZonePx = 34.dp.toPx()
                val maxAutoScrollStepPx = 14.dp.toPx()
                val maxStretchPx = 10.dp.toPx()

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val downContentX = down.position.x + scroll.value

                    // Check whether the user pressed on (or right beside) the active highlight pill
                    val activeBounds = positions[latestSelected]
                    val pillL = if (activeBounds != null) minOf(left.value, activeBounds.first) else left.value
                    val pillR = if (activeBounds != null) maxOf(right.value, activeBounds.first + activeBounds.second) else right.value
                    val hitActiveHighlight = positions.isNotEmpty() &&
                        downContentX >= (pillL - grabSlopPx) &&
                        downContentX <= (pillR + grabSlopPx)

                    if (!hitActiveHighlight) return@awaitEachGesture

                    // Press on active highlight: inflate immediately into crystal zoom-glass lens!
                    scrubbing = true
                    hoveredIndex = latestSelected
                    view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)

                    val expandSpec = if (reduceMotion) tween<Float>(90) else liquidJellySpring()
                    scope.launch { lensProgress.animateTo(1f, expandSpec) }

                    val orderedBounds = (0 until latestItemsCount).mapNotNull { positions[it] }
                    val minCenter = orderedBounds.firstOrNull()?.let { it.first + it.second * 0.5f } ?: downContentX
                    val maxCenter = orderedBounds.lastOrNull()?.let { it.first + it.second * 0.5f } ?: downContentX

                    var lastX = down.position.x
                    var dragged = false
                    var cancelled = false

                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull { it.id == down.id } ?: event.changes.firstOrNull()
                        if (change == null || !change.pressed) {
                            if (change == null) cancelled = true
                            else if (dragged) change.consume()
                            break
                        }

                        val curX = change.position.x
                        val dx = curX - lastX
                        lastX = curX

                        if (!dragged && abs(curX - down.position.x) > 3.dp.toPx()) {
                            dragged = true
                        }
                        if (dragged) {
                            // Consume so horizontalScroll & tab click don't fight the lens scrub
                            change.consume()

                            // Auto-scroll smoothly when dragging close to viewport edges
                            if (scroll.maxValue > 0) {
                                val viewportW = size.width.toFloat()
                                val deltaScroll = when {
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
                                if (deltaScroll != 0f) {
                                    scope.launch { scroll.scrollBy(deltaScroll) }
                                }
                            }
                        }

                        val fingerContentX = (curX + scroll.value).coerceIn(minCenter, maxCenter)
                        val currentBounds = (0 until latestItemsCount).mapNotNull { positions[it] }
                        val idx = resolveScrubTabIndex(fingerContentX, currentBounds)
                        if (idx != hoveredIndex) {
                            hoveredIndex = idx
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        }

                        val tabW = positions[idx]?.second ?: (pillR - pillL).coerceAtLeast(48.dp.toPx())
                        val targetL = if (dragged) {
                            fingerContentX - tabW * 0.5f
                        } else {
                            // Subtle liquid lean toward finger even before moving past drag slop
                            val base = positions[latestSelected]
                            val baseL = base?.first ?: pillL
                            val pull = ((fingerContentX - (baseL + tabW * 0.5f)) * 0.22f).coerceIn(-6.dp.toPx(), 6.dp.toPx())
                            baseL + pull
                        }
                        val targetR = targetL + tabW

                        val targetStretch = if (reduceMotion || !dragged) 0f else (dx * 0.55f).coerceIn(-maxStretchPx, maxStretchPx)
                        scope.launch {
                            left.snapTo(left.value + (targetL - left.value) * 0.52f)
                            right.snapTo(right.value + (targetR - right.value) * 0.52f)
                            lag.snapTo(lag.value + (((targetL + targetR) * 0.5f) - lag.value) * 0.26f)
                            velocityStretch.snapTo(velocityStretch.value + (targetStretch - velocityStretch.value) * 0.40f)
                        }
                    }

                    // Finger lifted: commit hovered tab & shrink zoom-glass back into normal yellow highlight!
                    val finalIdx = if (cancelled) latestSelected else hoveredIndex.coerceIn(0, (latestItemsCount - 1).coerceAtLeast(0))
                    val dest = positions[finalIdx]
                    scrubbing = false

                    val settleSpec = if (reduceMotion) tween<Float>(90) else liquidJellySpring()
                    scope.launch { velocityStretch.animateTo(0f, settleSpec) }
                    scope.launch { lensProgress.animateTo(0f, settleSpec) }

                    if (dest != null) {
                        val tl = dest.first
                        val tr = dest.first + dest.second
                        scope.launch { left.animateTo(tl, settleSpec) }
                        scope.launch { right.animateTo(tr, settleSpec) }
                        scope.launch { lag.animateTo((tl + tr) * 0.5f, settleSpec) }
                        scope.launch {
                            val viewport = scroll.viewportSize
                            if (viewport > 0) {
                                scroll.animateScrollTo((((tl + tr) * 0.5f) - viewport * 0.5f).toInt().coerceIn(0, scroll.maxValue))
                            }
                        }
                    }

                    if (finalIdx != latestSelected) {
                        latestOnSelect(finalIdx)
                    }
                }
            },
    ) {
        // Layer 1 (clipped inside bar): Normal yellow/gold metaball highlight pill (fades to subtle aura as zoom lens inflates)
        Box(
            modifier = Modifier
                .matchParentSize()
                .clipToBounds(),
        ) {
            Canvas(Modifier.matchParentSize()) {
                if (positions.isEmpty()) return@Canvas
                val pad = with(density) { 4.dp.toPx() }
                val top = pad
                val bottom = size.height - pad
                val h = bottom - top
                val vl = left.value - scroll.value
                val vr = right.value - scroll.value
                val vlag = lag.value - scroll.value
                val center = (vl + vr) * 0.5f
                val stretch = abs(vlag - center)
                val dropR = (h * 0.42f * (stretch / (h * 1.2f)).coerceIn(0f, 1f)) * (1f - lp * 0.85f)
                val pillAlpha = (indicatorColor.alpha * (1f - lp * 0.84f)).coerceIn(0f, 1f)
                if (pillAlpha <= 0.01f) return@Canvas
                val activeColor = indicatorColor.copy(alpha = pillAlpha)

                if (metaballBrush != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    metaballBrush.update(size.width, size.height, vl, top, vr, bottom, vlag, size.height * 0.5f, dropR, activeColor)
                    drawRect(metaballBrush.brush)
                } else {
                    drawRoundRect(activeColor, topLeft = Offset(vl, top), size = Size((vr - vl).coerceAtLeast(1f), h), cornerRadius = CornerRadius(h * 0.5f))
                    if (dropR > 1f) drawCircle(activeColor, dropR, Offset(vlag, size.height * 0.5f))
                }
            }
        }

        // Layer 2 (horizontally scrollable): Mode text labels with live optical magnification under the zoom lens
        val lensCenterX = (left.value + right.value) * 0.5f
        val lensHalfW = ((right.value - left.value) * 0.5f).coerceAtLeast(1f)

        Box(
            modifier = Modifier
                .fillMaxHeight()
                .horizontalScroll(scroll, enabled = !scrubbing)
                .selectableGroup(),
        ) {
            Row(Modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
                items.forEachIndexed { index, label ->
                    val isSelected = index == selectedIndex
                    val isHovered = scrubbing && index == hoveredIndex
                    val bounds = positions[index]
                    val itemCenterX = if (bounds != null) bounds.first + bounds.second * 0.5f else lensCenterX
                    val magScale = if (reduceMotion) {
                        1f + 0.06f * lp * if (isHovered || isSelected) 1f else 0f
                    } else {
                        computeLensMagnification(itemCenterX, lensCenterX, lensHalfW, lp)
                    }
                    val prox = ((magScale - 1f) / 0.24f).coerceIn(0f, 1f)

                    // Smooth color transition:
                    // Idle selected -> black on yellow pill
                    // Under inflated crystal zoom lens -> crisp bright white (high contrast over glass)
                    val idleColor = if (isSelected) selectedTextColor else textColor
                    val lensColor = lerp(textColor, Color.White, prox)
                    val resolvedColor = lerp(idleColor, lensColor, lp)

                    Box(
                        modifier = Modifier
                            .onGloballyPositioned { c ->
                                val p = c.positionInParent().x
                                val w = c.size.width.toFloat()
                                if (positions[index] != p to w) positions[index] = p to w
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
                        Text(
                            text = label.uppercase(),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected || isHovered) FontWeight.Bold else FontWeight.SemiBold,
                            color = resolvedColor,
                            modifier = Modifier.graphicsLayer {
                                scaleX = magScale
                                scaleY = magScale
                            },
                        )
                    }
                }
            }
        }

        // Layer 3 (UNCLIPPED floating overlay): Crystal Magnifying Zoom-Glass Lens Dome
        if (lp > 0.005f && positions.isNotEmpty()) {
            Canvas(Modifier.matchParentSize()) {
                val pad = with(density) { 4.dp.toPx() }
                val inflateX = with(density) { 8.dp.toPx() } * lp + abs(vStretch) * 0.55f
                val inflateY = with(density) { 9.dp.toPx() } * lp - abs(vStretch) * 0.14f
                val vl = (left.value - scroll.value) - inflateX
                val vr = (right.value - scroll.value) + inflateX
                val vt = pad - inflateY
                val vb = size.height - pad + inflateY
                val lensW = (vr - vl).coerceAtLeast(1f)
                val lensH = (vb - vt).coerceAtLeast(1f)

                if (zoomLensBrush != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val bleedX = with(density) { 28.dp.toPx() }
                    val bleedY = with(density) { 24.dp.toPx() }
                    zoomLensBrush.update(vl, vt, vr, vb, indicatorColor, lp)
                    drawRect(
                        brush = zoomLensBrush.brush,
                        topLeft = Offset(-bleedX, -bleedY),
                        size = Size(size.width + bleedX * 2f, size.height + bleedY * 2f),
                    )
                } else {
                    val radius = CornerRadius(lensH * 0.5f)
                    // Subtle floating crystal sheen + bright opposing specular rim fallback (API < 33)
                    drawRoundRect(
                        brush = Brush.verticalGradient(
                            0f to Color.White.copy(alpha = 0.24f * lp),
                            0.35f to indicatorColor.copy(alpha = 0.12f * lp),
                            1f to Color(0xFFA8E6FF).copy(alpha = 0.18f * lp),
                            startY = vt,
                            endY = vb,
                        ),
                        topLeft = Offset(vl, vt),
                        size = Size(lensW, lensH),
                        cornerRadius = radius,
                    )
                    drawRoundRect(
                        brush = Brush.linearGradient(
                            0f to Color.White.copy(alpha = 0.94f * lp),
                            0.45f to Color(0xAAACE4FF).copy(alpha = 0.55f * lp),
                            1f to Color.White.copy(alpha = 0.88f * lp),
                            start = Offset(vl, vt),
                            end = Offset(vr, vb),
                        ),
                        topLeft = Offset(vl, vt),
                        size = Size(lensW, lensH),
                        cornerRadius = radius,
                        style = Stroke(width = with(density) { 1.6.dp.toPx() }),
                    )
                }
            }
        }
    }
}

private class MetaballBrush(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(w: Float, h: Float, l: Float, t: Float, r: Float, b: Float, dx: Float, dy: Float, dr: Float, color: Color) {
        val s = shader as RuntimeShader
        s.setFloatUniform("size", w, h)
        s.setFloatUniform("capsule", l, t, r, b)
        s.setFloatUniform("drop", dx, dy, dr)
        s.setFloatUniform("color", color.red, color.green, color.blue, color.alpha)
    }
}

private class ZoomLensBrush(val shader: Any, val brush: ShaderBrush) {
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun update(l: Float, t: Float, r: Float, b: Float, accent: Color, progress: Float) {
        val s = shader as RuntimeShader
        s.setFloatUniform("capsule", l, t, r, b)
        s.setFloatUniform("accent", accent.red, accent.green, accent.blue, accent.alpha)
        s.setFloatUniform("progress", progress)
    }
}

@Composable
private fun rememberMetaballBrush(): MetaballBrush? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember { createMetaball() }
}

@Composable
private fun rememberZoomLensBrush(): ZoomLensBrush? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    return remember { createZoomLens() }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createMetaball(): MetaballBrush {
    val s = RuntimeShader(METABALL_AGSL)
    return MetaballBrush(s, ShaderBrush(s))
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun createZoomLens(): ZoomLensBrush {
    val s = RuntimeShader(ZOOM_LENS_AGSL)
    return ZoomLensBrush(s, ShaderBrush(s))
}

/**
 * Capsule SDF ∪ droplet SDF via polynomial smooth-min (k = 16 px) → liquid crystal bead.
 * Adds 3D dome clearcoat specular + crisp outer rim + TIR inner accent + prismatic Fresnel.
 */
private const val METABALL_AGSL = """
uniform float2 size;
uniform float4 capsule;
uniform float3 drop;
uniform float4 color;

float sdCapsule(float2 p, float4 b) {
    float2 c = (b.xy + b.zw) * 0.5;
    float2 h = max((b.zw - b.xy) * 0.5, float2(0.5));
    float r = h.y;
    float2 q = abs(p - c) - h + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float smin(float a, float b, float k) {
    float h = clamp(0.5 + 0.5 * (b - a) / k, 0.0, 1.0);
    return mix(b, a, h) - k * h * (1.0 - h);
}

half4 main(float2 p) {
    float d = sdCapsule(p, capsule);
    if (drop.z > 0.5) {
        d = smin(d, length(p - drop.xy) - drop.z, 16.0);
    }
    float a = clamp(0.5 - d, 0.0, 1.0);
    float h = max(capsule.w - capsule.y, 1.0);
    float edgeT = clamp(1.0 + d / max(h * 0.42, 4.0), 0.0, 1.0);
    float fresnel = pow(edgeT, 2.8);
    float hy = clamp((p.y - capsule.y) / h, 0.0, 1.0);
    float clearcoatTop = smoothstep(0.46, 0.0, hy) * 0.36;
    float clearcoatBot = smoothstep(0.62, 1.0, hy) * 0.18;
    float specRim = smoothstep(-2.4, -0.3, d) * 0.48;
    float tirDark = smoothstep(2.2, 0.0, abs(d + 3.2)) * 0.14;
    float3 irid = 0.5 + 0.5 * cos(float3(0.0, 2.0, 4.0) + (p.x * 0.035 + edgeT * 3.2));
    float3 c = color.rgb + float3(clearcoatTop + clearcoatBot + specRim)
             + mix(float3(1.0), irid, 0.42) * fresnel * 0.28 - float3(tirDark);
    half alpha = half(a * color.a);
    return half4(half3(clamp(c, 0.0, 1.0)) * alpha, alpha);
}
"""

/**
 * Elevated Crystal Magnifying Zoom-Glass Dome (AGSL, premultiplied output):
 *  - Soft floating drop shadow outside the lens
 *  - Ultra-clear center so magnified text reads razor-sharp through the lens
 *  - Thick curved optical bevel with dark Total-Internal-Reflection (TIR) inner ring
 *  - Razor-bright pure-white opposing diagonal specular outer rims (top-left & bottom-right)
 *  - Subtle prismatic dispersion + warm golden accent glow along the grazing lens edge
 */
private const val ZOOM_LENS_AGSL = """
uniform float4 capsule;
uniform float4 accent;
uniform float progress;

float sdCapsule(float2 p, float4 b) {
    float2 c = (b.xy + b.zw) * 0.5;
    float2 h = max((b.zw - b.xy) * 0.5, float2(0.5));
    float r = h.y;
    float2 q = abs(p - c) - h + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

half4 main(float2 p) {
    float d = sdCapsule(p, capsule);
    float2 c = (capsule.xy + capsule.zw) * 0.5;
    float2 sz = max(capsule.zw - capsule.xy, float2(1.0));
    float2 uv = (p - capsule.xy) / sz;

    // Soft floating drop shadow outside the lens
    float dShadow = sdCapsule(p - float2(0.0, 5.0), capsule);
    float shadow = smoothstep(14.0, 0.0, max(dShadow, 0.0)) * (1.0 - clamp(0.5 - d, 0.0, 1.0)) * 0.26 * progress;

    // Interior mask
    float inside = clamp(0.5 - d, 0.0, 1.0);
    if (inside <= 0.001) {
        return half4(half3(0.0), half(shadow));
    }

    float bevelW = min(sz.y * 0.34, 20.0);
    float edgeT = clamp(1.0 + d / max(bevelW, 4.0), 0.0, 1.0);
    float bevelCurve = edgeT * edgeT;
    float fresnel = pow(edgeT, 2.7);

    // Opposing diagonal specular arcs (top-left key light + bottom-right counter-bounce)
    float topLeft = smoothstep(0.58, 0.0, uv.y) * smoothstep(1.05, 0.0, uv.x);
    float botRight = smoothstep(0.45, 1.0, uv.y) * smoothstep(-0.05, 1.0, uv.x);
    float diagBias = 0.42 + 0.58 * max(topLeft, botRight);

    // Razor-bright outer specular lip + secondary inner clearcoat lip
    float outerRim = smoothstep(-2.8, -0.2, d) * diagBias;
    float innerLip = smoothstep(2.2, 0.0, abs(d + 3.4)) * 0.34 * diagBias;
    // Signature dark TIR refraction band immediately inside the outer specular ring
    float tirDark = smoothstep(3.2, 0.0, abs(d + 6.4)) * 0.22;

    // Top magnifying dome caustic highlight
    float domeSheen = smoothstep(0.42, 0.0, uv.y) * (1.0 - bevelCurve * 0.35) * 0.24;
    // Prismatic chromatic edge iridescence (pink / cyan / gold)
    float3 prism = 0.5 + 0.5 * cos(float3(0.0, 2.1, 4.2) + (uv.x * 4.5 + edgeT * 3.8));
    float3 rimTint = mix(prism, accent.rgb, 0.38);

    float3 lightCol = float3(1.0) * (outerRim * 0.92 + innerLip + domeSheen)
                    + rimTint * (fresnel * 0.38)
                    + accent.rgb * (0.08 * (1.0 - edgeT));

    float alpha = clamp((outerRim * 0.88 + innerLip + domeSheen + fresnel * 0.30 + tirDark + 0.05) * progress, 0.0, 0.92);
    float3 finalCol = clamp(lightCol - float3(tirDark * 0.85), 0.0, 1.0);

    half a = half(alpha * inside);
    return half4(half3(finalCol) * a, a);
}
"""
