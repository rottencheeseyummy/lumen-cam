package com.littlekenzy.lumencam.ui.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.view.Choreographer
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.LockOpen
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.WbSunny
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import com.littlekenzy.lumencam.feature.superres.domain.SuperResPhase
import com.littlekenzy.lumencam.feature.superres.domain.SuperResProgress
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.littlekenzy.lumencam.designsystem.glass.glassRegion
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidGlassGlow
import com.littlekenzy.lumencam.designsystem.glass.liquidJellySpring
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.designsystem.glass.rememberReduceMotion
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.model.CameraCapabilities
import com.littlekenzy.lumencam.rendering.RenderStats
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/** Rule-of-thirds grid. */
@Composable
fun GridOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val c = Color.White.copy(alpha = 0.28f)
        val s = 1.dp.toPx()
        for (i in 1..2) {
            drawLine(c, Offset(size.width * i / 3f, 0f), Offset(size.width * i / 3f, size.height), s)
            drawLine(c, Offset(0f, size.height * i / 3f), Offset(size.width, size.height * i / 3f), s)
        }
    }
}

/** Device roll angle in degrees from the gravity sensor (low-pass filtered, draw-phase readable). */
@Composable
fun rememberRollDegreesState(enabled: Boolean): androidx.compose.runtime.FloatState {
    val context = LocalContext.current
    val roll = remember { mutableFloatStateOf(0f) }
    DisposableEffect(enabled) {
        if (!enabled) return@DisposableEffect onDispose { }
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sm.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) {
                val x = e.values[0]
                val y = e.values[1]
                if (abs(x) + abs(y) < 3f) return // lying flat: roll is meaningless
                val r = Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat()
                roll.floatValue += (r - roll.floatValue) * 0.15f
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        sensor?.let { sm.registerListener(listener, it, SensorManager.SENSOR_DELAY_UI) }
        onDispose { sm.unregisterListener(listener) }
    }
    return roll
}

/** Device roll angle in degrees from the gravity sensor (low-pass filtered). */
@Composable
fun rememberRollDegrees(enabled: Boolean): Float = rememberRollDegreesState(enabled).floatValue

/** Horizon level: pure draw-phase Canvas (0 recompositions per gravity tick), turns gold within 1°. */
@Composable
fun LevelIndicator(modifier: Modifier = Modifier) {
    val rollState = rememberRollDegreesState(true)
    Canvas(modifier.semantics { contentDescription = "Horizon level indicator" }) {
        val roll = rollState.floatValue
        val target = when {
            abs(roll) <= 45f -> 0f
            abs(roll - 90f) <= 45f -> 90f
            abs(roll + 90f) <= 45f -> -90f
            roll > 0f -> 180f
            else -> -180f
        }
        val delta = roll - target
        if (abs(delta) > 25f) return@Canvas
        val level = abs(delta) < 1f
        val cx = size.width / 2f
        val cy = size.height / 2f
        val len = size.width * 0.18f
        val color = if (level) LumenColors.Gold else Color.White.copy(alpha = 0.8f)
        drawLine(Color.White.copy(alpha = 0.5f), Offset(cx - len - 24.dp.toPx(), cy), Offset(cx - len, cy), 1.5.dp.toPx())
        drawLine(Color.White.copy(alpha = 0.5f), Offset(cx + len, cy), Offset(cx + len + 24.dp.toPx(), cy), 1.5.dp.toPx())
        rotate(-delta, Offset(cx, cy)) {
            drawLine(color, Offset(cx - len, cy), Offset(cx + len, cy), 2.dp.toPx())
        }
    }
}

/**
 * Focus ring with an iOS-style exposure "sun" slider + direct AE/AF Lock toggle button:
 *  - Tap a bright light -> meters cleanly, then tap the Lock pill right below the ring to freeze
 *    exposure & focus so it never drifts back to overexposed auto-metering.
 *  - Long-press anywhere on the viewfinder also locks immediately.
 */
@Composable
fun FocusRing(
    point: Pair<Float, Float>?,
    tick: Int,
    caps: CameraCapabilities?,
    evIndex: Int,
    onEv: (Int) -> Unit,
    locked: Boolean,
    onToggleLock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (point == null) return
    val reduceMotion = rememberReduceMotion()
    val scale = remember { Animatable(1.38f) }
    val alpha = remember { Animatable(0f) }
    var interacting by remember { mutableStateOf(false) }
    val ev by rememberUpdatedState(evIndex)

    LaunchedEffect(tick, locked, reduceMotion) {
        alpha.snapTo(1f)
        if (reduceMotion) {
            scale.snapTo(1f)
        } else {
            scale.snapTo(if (locked) 1.24f else 1.38f)
            scale.animateTo(1f, liquidJellySpring())
            if (locked) {
                scale.animateTo(1.10f, tween(95))
                scale.animateTo(1f, liquidJellySpring())
            }
        }
        if (locked) {
            delay(2200)
            while (interacting) delay(300)
            alpha.animateTo(0.76f, tween(450))
        } else {
            delay(5400)
            while (interacting) delay(300)
            alpha.animateTo(0.28f, tween(600))
        }
    }

    androidx.compose.foundation.layout.BoxWithConstraints(modifier.fillMaxSize()) {
        val ringSize = 72.dp
        val showEv = caps?.supportsExposureCompensation == true
        val totalW = if (showEv) ringSize + 36.dp else ringSize
        val totalH = ringSize + 40.dp
        val x = (maxWidth * point.first - ringSize / 2).coerceIn(8.dp, (maxWidth - totalW - 8.dp).coerceAtLeast(8.dp))
        val y = (maxHeight * point.second - ringSize / 2).coerceIn(8.dp, (maxHeight - totalH - 8.dp).coerceAtLeast(8.dp))

        Column(
            modifier = Modifier
                .offset(x, y)
                .alpha(alpha.value),
            horizontalAlignment = Alignment.Start,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(ringSize).scale(scale.value)) {
                    drawRoundRect(
                        color = LumenColors.Gold,
                        style = Stroke((if (locked) 2.2.dp else 1.5.dp).toPx()),
                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(10.dp.toPx()),
                    )
                    if (locked) {
                        val inset = 5.dp.toPx()
                        drawRoundRect(
                            color = LumenColors.Gold.copy(alpha = 0.55f),
                            topLeft = Offset(inset, inset),
                            size = androidx.compose.ui.geometry.Size(size.width - inset * 2f, size.height - inset * 2f),
                            style = Stroke(1.dp.toPx()),
                            cornerRadius = androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()),
                        )
                    }
                }
                if (showEv && caps != null) {
                    val range = caps.evRange
                    val fraction = (ev - range.lower).toFloat() / (range.upper - range.lower).coerceAtLeast(1)
                    Box(
                        Modifier
                            .padding(start = 6.dp)
                            .size(width = 28.dp, height = 112.dp)
                            .semantics { contentDescription = "Exposure compensation, drag up or down" }
                            .pointerInput(range) {
                                var acc = 0f
                                detectVerticalDragGestures(
                                    onDragStart = { interacting = true; acc = 0f },
                                    onDragEnd = { interacting = false },
                                    onDragCancel = { interacting = false },
                                ) { change, dy ->
                                    change.consume()
                                    acc += -dy
                                    val stepPx = 112.dp.toPx() / (range.upper - range.lower).coerceAtLeast(1)
                                    if (abs(acc) >= stepPx) {
                                        val steps = (acc / stepPx).toInt()
                                        acc -= steps * stepPx
                                        onEv(range.clamp(ev + steps))
                                    }
                                }
                            },
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Canvas(Modifier.fillMaxSize()) {
                            drawLine(LumenColors.Gold.copy(alpha = 0.6f), Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx())
                        }
                        Icon(
                            Icons.Rounded.WbSunny, null, tint = LumenColors.Gold,
                            modifier = Modifier
                                .offset(y = 112.dp * (1f - fraction) - 10.dp)
                                .size(20.dp),
                        )
                    }
                }
            }

            // Direct one-tap Crystal Liquid Glass AE/AF Lock toggle right beneath the focus ring
            Row(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .liquidTouchStretch(maxTranslateDp = 3.dp, maxScaleDelta = 0.06f)
                    .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.1.dp)
                    .background(
                        if (locked) LumenColors.Gold.copy(alpha = 0.92f) else Color.Black.copy(alpha = 0.48f),
                        CircleShape,
                    )
                    .clickable(
                        role = Role.Button,
                        onClickLabel = if (locked) "Unlock exposure and focus" else "Lock exposure and focus",
                        onClick = onToggleLock,
                    )
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    imageVector = if (locked) Icons.Rounded.Lock else Icons.Rounded.LockOpen,
                    contentDescription = null,
                    tint = if (locked) Color.Black else LumenColors.Gold,
                    modifier = Modifier.size(13.dp),
                )
                Text(
                    text = if (locked) "LOCKED" else "LOCK",
                    color = if (locked) Color.Black else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                )
            }
        }
    }
}

/** Floating top Crystal Liquid Glass AE/AF LOCK badge; tap anywhere on it to unlock. */
@Composable
fun AeAfLockBanner(
    locked: Boolean,
    onUnlock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = locked,
        modifier = modifier,
        enter = if (reduceMotion) fadeIn(tween(140)) else fadeIn(tween(150)) + scaleIn(liquidJellySpring(), initialScale = 0.82f),
        exit = if (reduceMotion) fadeOut(tween(120)) else fadeOut(tween(130)) + scaleOut(targetScale = 0.88f),
    ) {
        Row(
            modifier = Modifier
                .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.05f)
                .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.25.dp)
                .background(LumenColors.Gold.copy(alpha = 0.90f), CircleShape)
                .clickable(role = Role.Button, onClickLabel = "Unlock AE/AF lock", onClick = onUnlock)
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .semantics { contentDescription = "Exposure and focus locked. Tap to unlock." },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(
                imageVector = Icons.Rounded.Lock,
                contentDescription = null,
                tint = Color.Black,
                modifier = Modifier.size(14.dp),
            )
            Text(
                text = "AE/AF LOCK",
                color = Color.Black,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 0.8.sp,
            )
        }
    }
}

/** Floating golden Crystal Liquid Glass LIVE badge shown while Live Photo post-roll finishes. */
@Composable
fun LiveCaptureBanner(
    active: Boolean,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = active,
        modifier = modifier,
        enter = if (reduceMotion) fadeIn(tween(120)) else fadeIn(tween(140)) + scaleIn(liquidJellySpring(), initialScale = 0.84f),
        exit = if (reduceMotion) fadeOut(tween(120)) else fadeOut(tween(140)) + scaleOut(targetScale = 0.88f),
    ) {
        Row(
            modifier = Modifier
                .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.2.dp)
                .background(LumenColors.Gold.copy(alpha = 0.90f), CircleShape)
                .padding(horizontal = 12.dp, vertical = 5.dp)
                .semantics { contentDescription = "Capturing Live Photo" },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(Modifier.size(7.dp).background(Color.Black, CircleShape))
            Text(
                text = "LIVE",
                color = Color.Black,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.0.sp,
            )
        }
    }
}

/** Floating Crystal Liquid Glass pill showing handheld Super-Resolution Zoom burst & fusion progress. */
@Composable
fun SuperResCaptureBanner(
    progress: SuperResProgress,
    modifier: Modifier = Modifier,
) {
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = progress.active,
        modifier = modifier,
        enter = if (reduceMotion) fadeIn(tween(120)) else fadeIn(tween(140)) + scaleIn(liquidJellySpring(), initialScale = 0.84f),
        exit = if (reduceMotion) fadeOut(tween(120)) else fadeOut(tween(140)) + scaleOut(targetScale = 0.88f),
    ) {
        val label = when (progress.phase) {
            SuperResPhase.CAPTURING -> "SUPER-RES ${progress.capturedFrames}/${progress.targetFrames}"
            SuperResPhase.ALIGNING -> "ALIGNING ${progress.capturedFrames} FRAMES"
            SuperResPhase.FUSING -> "FUSING ${progress.capturedFrames} FRAMES · ${progress.upscaleFactor}× SR"
            SuperResPhase.SAVING -> progress.statusText.uppercase()
            SuperResPhase.IDLE -> ""
        }
        val fraction = if (progress.targetFrames > 0) {
            (progress.capturedFrames.toFloat() / progress.targetFrames.toFloat()).coerceIn(0f, 1f)
        } else 0f
        Column(
            modifier = Modifier
                .liquidGlass(RoundedCornerShape(18.dp), overGpuGlass = false, rimWidth = 1.2.dp)
                .background(LumenColors.Gold.copy(alpha = 0.92f), RoundedCornerShape(18.dp))
                .padding(horizontal = 14.dp, vertical = 6.dp)
                .semantics { contentDescription = progress.statusText.ifBlank { "Super-Resolution Zoom processing" } },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.size(7.dp).background(Color.Black, CircleShape))
                Text(
                    text = label,
                    color = Color.Black,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                )
            }
            LinearProgressIndicator(
                progress = { if (progress.phase == SuperResPhase.CAPTURING) fraction else 1f },
                modifier = Modifier.width(128.dp).height(2.5.dp).clip(CircleShape),
                color = Color.Black,
                trackColor = Color.Black.copy(alpha = 0.22f),
            )
        }
    }
}

/**
 * Subtle center aiming reticle & hybrid-zoom telemetry overlay shown when Force 100× Zoom pushes
 * past the hardware lens ceiling (`extraDigitalZoom > 1.05f`), helping steady high-magnification shots.
 */
@Composable
fun ZoomAimOverlay(
    displayZoom: Float,
    hardwareZoom: Float,
    extraDigitalZoom: Float,
    modifier: Modifier = Modifier,
) {
    val active = extraDigitalZoom > 1.05f
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = active,
        modifier = modifier,
        enter = if (reduceMotion) fadeIn(tween(120)) else fadeIn(tween(160)),
        exit = if (reduceMotion) fadeOut(tween(120)) else fadeOut(tween(160)),
    ) {
        Box(Modifier.fillMaxSize()) {
            // Subtle center telephoto aiming brackets (unobtrusive hairline guide).
            Canvas(Modifier.fillMaxSize()) {
                val cx = size.width * 0.5f
                val cy = size.height * 0.5f
                val boxHalf = 22.dp.toPx()
                val arm = 8.dp.toPx()
                val stroke = 1.3.dp.toPx()
                val c = LumenColors.Gold.copy(alpha = 0.72f)
                // Four corner brackets
                drawLine(c, Offset(cx - boxHalf, cy - boxHalf), Offset(cx - boxHalf + arm, cy - boxHalf), stroke)
                drawLine(c, Offset(cx - boxHalf, cy - boxHalf), Offset(cx - boxHalf, cy - boxHalf + arm), stroke)
                drawLine(c, Offset(cx + boxHalf, cy - boxHalf), Offset(cx + boxHalf - arm, cy - boxHalf), stroke)
                drawLine(c, Offset(cx + boxHalf, cy - boxHalf), Offset(cx + boxHalf, cy - boxHalf + arm), stroke)
                drawLine(c, Offset(cx - boxHalf, cy + boxHalf), Offset(cx - boxHalf + arm, cy + boxHalf), stroke)
                drawLine(c, Offset(cx - boxHalf, cy + boxHalf), Offset(cx - boxHalf, cy + boxHalf - arm), stroke)
                drawLine(c, Offset(cx + boxHalf, cy + boxHalf), Offset(cx + boxHalf - arm, cy + boxHalf), stroke)
                drawLine(c, Offset(cx + boxHalf, cy + boxHalf), Offset(cx + boxHalf, cy + boxHalf - arm), stroke)
                // Center micro dot
                drawCircle(c, radius = 1.8.dp.toPx(), center = Offset(cx, cy))
            }

            // Compact Liquid Glass telemetry badge at top-end of preview.
            val dispStr = if (displayZoom >= 9.95f) "${displayZoom.toInt()}×" else String.format(java.util.Locale.US, "%.1f×", displayZoom)
            val hwStr = if (hardwareZoom >= 9.95f) "${hardwareZoom.toInt()}×" else String.format(java.util.Locale.US, "%.1f×", hardwareZoom)
            val hybStr = String.format(java.util.Locale.US, "%.1f×", extraDigitalZoom)
            Row(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.dp)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Box(Modifier.size(6.dp).background(LumenColors.Gold, CircleShape))
                Text(
                    text = "$dispStr · HW $hwStr × $hybStr",
                    color = Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}

@Composable
fun CountdownOverlay(seconds: Int?, modifier: Modifier = Modifier) {
    AnimatedVisibility(seconds != null, modifier = modifier, enter = fadeIn() + scaleIn(), exit = fadeOut() + scaleOut()) {
        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxSize()) {
            Text(
                "${seconds ?: ""}",
                color = Color.White,
                fontSize = 96.sp,
                fontWeight = FontWeight.Light,
                modifier = Modifier.semantics { contentDescription = "Timer $seconds seconds" },
            )
        }
    }
}

/** Measures UI (Compose/Choreographer) frame rate – shown next to the GL renderer stats. */
@Composable
fun rememberUiFps(enabled: Boolean): Float {
    var fps by remember { mutableFloatStateOf(0f) }
    DisposableEffect(enabled) {
        if (!enabled) return@DisposableEffect onDispose { }
        val choreographer = Choreographer.getInstance()
        var frames = 0
        var start = 0L
        var running = true
        val cb = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (!running) return
                if (start == 0L) start = frameTimeNanos
                frames++
                val elapsed = frameTimeNanos - start
                if (elapsed >= 1_000_000_000L) {
                    fps = frames * 1e9f / elapsed
                    frames = 0
                    start = frameTimeNanos
                }
                choreographer.postFrameCallback(this)
            }
        }
        choreographer.postFrameCallback(cb)
        onDispose {
            running = false
            choreographer.removeFrameCallback(cb)
        }
    }
    return fps
}

@Composable
fun PerformanceHud(stats: RenderStats, uiFps: Float, eis: Boolean, backend: String, modifier: Modifier = Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 8.dp, vertical = 6.dp),
    ) {
        val mono = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
        val gpuColor = if (stats.fps >= 50f) Color(0xFF6CFF8E) else if (stats.fps >= 28f) LumenColors.Gold else LumenColors.Record
        Text("GL  ${"%.1f".format(stats.fps)} fps  ${"%.2f".format(stats.frameCpuMs)} ms", style = mono, color = gpuColor)
        Text("UI  ${"%.1f".format(uiFps)} fps", style = mono, color = Color.White)
        Text("cam ${stats.cameraWidth}×${stats.cameraHeight}  scene ${stats.sceneWidth}×${stats.sceneHeight}", style = mono, color = Color.White)
        Text("tier ${stats.tierLabel}  $backend${if (eis) "  EIS" else ""}", style = mono, color = Color.White)
    }
}

@Composable
fun MessageBanner(message: String?, modifier: Modifier = Modifier) {
    val reduceMotion = rememberReduceMotion()
    AnimatedVisibility(
        visible = message != null,
        modifier = modifier,
        enter = if (reduceMotion) fadeIn(tween(140)) else fadeIn(tween(160)) + scaleIn(liquidJellySpring(), initialScale = 0.84f),
        exit = if (reduceMotion) fadeOut(tween(120)) else fadeOut(tween(140)) + scaleOut(targetScale = 0.90f),
    ) {
        Box(
            Modifier
                .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.04f)
                .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.2.dp)
                .background(Color.Black.copy(alpha = 0.28f), CircleShape)
                .padding(horizontal = 18.dp, vertical = 10.dp),
        ) {
            Text(message.orEmpty(), color = Color.White, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/**
 * Liquid Glass Recording Capsule — directly modeled on the thick refractive glass voice-recorder
 * reference:
 *  - Grows out with a jelly spring (response 0.45, damping 0.55; fade fallback under Reduce Motion)
 *  - Thick crystal glass capsule registered with GPU refraction + opposing diagonal white specular rims
 *  - Breathing pink / violet / coral-orange internal glow while actively recording
 *  - Mic/REC indicator on the left, rolling per-digit tabular timer in the center, and an embedded
 *    round crystal glass stop button holding a crisp white rounded square on the right
 *  - Tapping or dragging stretches the glass organically toward the finger and settles back like liquid
 */
@Composable
fun RecordingPill(
    elapsedMs: Long,
    paused: Boolean,
    modifier: Modifier = Modifier,
    onStop: (() -> Unit)? = null,
    onTogglePause: (() -> Unit)? = null,
) {
    val reduceMotion = rememberReduceMotion()
    val expandX = remember { Animatable(if (reduceMotion) 1f else 0.44f) }
    val expandY = remember { Animatable(if (reduceMotion) 1f else 0.78f) }
    val appearAlpha = remember { Animatable(0f) }

    LaunchedEffect(Unit) {
        coroutineScope {
            if (reduceMotion) {
                expandX.snapTo(1f)
                expandY.snapTo(1f)
                launch { appearAlpha.animateTo(1f, tween(160)) }
            } else {
                launch { expandX.animateTo(1f, liquidJellySpring()) }
                launch { expandY.animateTo(1f, liquidJellySpring()) }
                launch { appearAlpha.animateTo(1f, tween(180)) }
            }
        }
    }

    val blink = remember { Animatable(1f) }
    LaunchedEffect(paused, reduceMotion) {
        if (paused || reduceMotion) {
            blink.snapTo(1f)
        } else {
            while (true) {
                blink.animateTo(0.35f, tween(520))
                blink.animateTo(1f, tween(520))
            }
        }
    }

    val s = (elapsedMs / 1000L).coerceAtLeast(0L)
    val timeText = if (s >= 3600L) {
        String.format("%02d:%02d:%02d", s / 3600L, (s / 60L) % 60L, s % 60L)
    } else {
        String.format("%02d:%02d", (s / 60L) % 60L, s % 60L)
    }

    Row(
        modifier = modifier
            .graphicsLayer {
                scaleX = expandX.value
                scaleY = expandY.value
                alpha = appearAlpha.value
            }
            .widthIn(min = 246.dp)
            .height(58.dp)
            .glassRegion("topbar", 29.dp, order = 0)
            .liquidTouchStretch(maxTranslateDp = 7.dp, maxScaleDelta = 0.065f)
            .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.35.dp)
            .liquidGlassGlow(CircleShape, active = !paused, intensity = 0.92f)
            .padding(start = 16.dp, end = 8.dp)
            .semantics { contentDescription = "Recording ${s / 60} minutes ${s % 60} seconds" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        // Left: glowing mic / pause indicator
        Row(
            modifier = Modifier
                .clip(CircleShape)
                .then(
                    if (onTogglePause != null) {
                        Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = if (paused) "Resume recording" else "Pause recording",
                            onClick = onTogglePause,
                        )
                    } else {
                        Modifier
                    },
                )
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .alpha(blink.value)
                    .background(if (paused) Color.White.copy(alpha = 0.55f) else Color(0xFFFF4D6D), CircleShape),
            )
            Spacer(Modifier.width(6.dp))
            Icon(
                imageVector = if (paused) Icons.Rounded.Pause else Icons.Rounded.Mic,
                contentDescription = null,
                tint = Color.White.copy(alpha = if (paused) 0.72f else 0.96f),
                modifier = Modifier.size(20.dp),
            )
        }

        // Center: crisp white rolling numeric timer (matching SwiftUI .contentTransition(.numericText()))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 12.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                timeText.forEachIndexed { idx, ch ->
                    RollingTimerChar(
                        char = ch,
                        reduceMotion = reduceMotion,
                        label = "recDigit$idx",
                    )
                }
            }
            if (paused) {
                Text(
                    text = "PAUSED",
                    color = Color.White.copy(alpha = 0.78f),
                    fontSize = 9.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 1.2.sp,
                )
            }
        }

        // Right: embedded round crystal glass stop button holding a white rounded square
        Box(
            modifier = Modifier
                .size(42.dp)
                .liquidTouchStretch(enabled = onStop != null, maxTranslateDp = 4.dp, maxScaleDelta = 0.08f)
                .liquidGlass(CircleShape, overGpuGlass = false, rimWidth = 1.25.dp)
                .background(Color.White.copy(alpha = 0.10f), CircleShape)
                .then(
                    if (onStop != null) {
                        Modifier.clickable(role = Role.Button, onClickLabel = "Stop recording", onClick = onStop)
                    } else {
                        Modifier
                    },
                )
                .semantics { contentDescription = "Stop recording" },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .size(15.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(Color.White),
            )
        }
    }
}

@Composable
private fun RollingTimerChar(
    char: Char,
    reduceMotion: Boolean,
    label: String,
) {
    AnimatedContent(
        targetState = char,
        transitionSpec = {
            if (reduceMotion) {
                ContentTransform(fadeIn(tween(100)), fadeOut(tween(100)))
            } else {
                (slideInVertically(tween(210)) { it / 2 } + fadeIn(tween(180)))
                    .togetherWith(slideOutVertically(tween(190)) { -it / 2 } + fadeOut(tween(150)))
            }
        },
        label = label,
    ) { target ->
        Text(
            text = target.toString(),
            color = Color.White,
            style = MaterialTheme.typography.headlineSmall.copy(
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                fontFamily = FontFamily.SansSerif,
                fontFeatureSettings = "tnum",
            ),
        )
    }
}
