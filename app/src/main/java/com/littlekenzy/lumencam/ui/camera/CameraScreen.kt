package com.littlekenzy.lumencam.ui.camera

import android.content.Context
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.OrientationEventListener
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Cameraswitch
import androidx.compose.material.icons.rounded.FlashAuto
import androidx.compose.material.icons.rounded.FlashOff
import androidx.compose.material.icons.rounded.FlashOn
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.MotionPhotosOff
import androidx.compose.material.icons.rounded.MotionPhotosOn
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.automirrored.rounded.ShowChart
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material.icons.rounded.Timer10
import androidx.compose.material.icons.rounded.Timer3
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.littlekenzy.lumencam.designsystem.components.Badge
import com.littlekenzy.lumencam.designsystem.components.GlassChip
import com.littlekenzy.lumencam.designsystem.components.GlassIconButton
import com.littlekenzy.lumencam.designsystem.components.GlassPanel
import com.littlekenzy.lumencam.designsystem.components.ShutterButton
import com.littlekenzy.lumencam.designsystem.components.ShutterVisual
import com.littlekenzy.lumencam.designsystem.glass.GlassRegistry
import com.littlekenzy.lumencam.designsystem.glass.GlassSlider
import com.littlekenzy.lumencam.designsystem.glass.LiquidPicker
import com.littlekenzy.lumencam.designsystem.glass.LocalGlassRegistry
import com.littlekenzy.lumencam.designsystem.glass.glassRegion
import com.littlekenzy.lumencam.designsystem.glass.liquidGlass
import com.littlekenzy.lumencam.designsystem.glass.liquidJellySpring
import com.littlekenzy.lumencam.designsystem.glass.liquidTouchStretch
import com.littlekenzy.lumencam.designsystem.glass.rememberReduceMotion
import com.littlekenzy.lumencam.designsystem.theme.CameraGlassTheme
import com.littlekenzy.lumencam.designsystem.theme.LumenColors
import com.littlekenzy.lumencam.domain.camera.CameraSessionState
import com.littlekenzy.lumencam.domain.camera.RecordingState
import com.littlekenzy.lumencam.domain.model.AspectRatioMode
import com.littlekenzy.lumencam.domain.model.CameraBackend
import com.littlekenzy.lumencam.domain.model.CaptureMode
import com.littlekenzy.lumencam.domain.model.FlashMode
import com.littlekenzy.lumencam.domain.model.SuperResZoomMode
import com.littlekenzy.lumencam.domain.model.TimerMode
import com.littlekenzy.lumencam.domain.model.ZoomMath
import com.littlekenzy.lumencam.feature.cleanshot.ui.CleanShotCaptureOverlay
import com.littlekenzy.lumencam.rendering.GlassRegion
import com.littlekenzy.lumencam.rendering.GlassTint
import com.littlekenzy.lumencam.rendering.PreviewRect
import com.littlekenzy.lumencam.ui.permissions.CameraPermissionGate
import com.littlekenzy.lumencam.ui.permissions.Permissions
import com.littlekenzy.lumencam.util.ShutterSoundEngine
import com.littlekenzy.lumencam.ui.permissions.findActivity
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun CameraRoute(
    onOpenGallery: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMagicEraser: (String) -> Unit = {},
    onOpenCleanShotReview: () -> Unit = {},
    onOpenLutStudio: () -> Unit = {},
    viewModel: CameraViewModel = hiltViewModel(),
) {
    CameraPermissionGate {
        CameraGlassTheme {
            CameraScreen(viewModel, onOpenGallery, onOpenSettings, onOpenMagicEraser, onOpenCleanShotReview, onOpenLutStudio)
        }
    }
}

@Composable
private fun CameraScreen(
    vm: CameraViewModel,
    onOpenGallery: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenMagicEraser: (String) -> Unit,
    onOpenCleanShotReview: () -> Unit,
    onOpenLutStudio: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val stats by vm.renderStats.collectAsStateWithLifecycle()
    val histogram by vm.histogram.collectAsStateWithLifecycle()
    val exposure by vm.exposure.collectAsStateWithLifecycle()
    val rendererError by vm.rendererError.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val view = LocalView.current
    val density = LocalDensity.current
    val configuration = LocalConfiguration.current
    val lifecycleOwner = LocalLifecycleOwner.current

    // ---- lifecycle: camera open only while the screen is STARTED -------------------------
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> vm.onStart()
                Lifecycle.Event.ON_STOP -> vm.onStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) vm.onStart()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(obs)
            vm.onStop()
        }
    }
    DisposableEffect(view) {
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = false }
    }
    LaunchedEffect(configuration) {
        vm.onDisplayRotation(view.display?.rotation ?: Surface.ROTATION_0)
    }
    DisposableEffect(Unit) {
        val listener = object : OrientationEventListener(context) {
            override fun onOrientationChanged(orientation: Int) {
                if (orientation == ORIENTATION_UNKNOWN) return
                vm.onDeviceOrientation(((orientation + 45) / 90 * 90) % 360)
            }
        }
        if (listener.canDetectOrientation()) listener.enable()
        onDispose { listener.disable() }
    }

    // ---- feedback: customizable shutter sound + haptics ---------------------------------
    val sound = remember { ShutterSoundEngine(context) }
    DisposableEffect(Unit) { onDispose { sound.release() } }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val settingsState by rememberUpdatedState(state.settings)
    LaunchedEffect(Unit) {
        vm.events.collect { e ->
            val s = settingsState
            when (e) {
                CameraEvent.ShutterFeedback -> {
                    if (s.shutterSound) sound.playShutter(s.shutterSoundStyle, s.shutterVolume)
                    if (s.haptics) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                CameraEvent.RecordStartFeedback -> if (s.shutterSound) sound.playRecordStart(s.shutterSoundStyle, s.shutterVolume)
                CameraEvent.RecordStopFeedback -> if (s.shutterSound) sound.playRecordStop(s.shutterSoundStyle, s.shutterVolume)
                CameraEvent.RequestMicPermission -> if (!Permissions.granted(context, Permissions.MIC)) micLauncher.launch(Permissions.MIC)
                CameraEvent.OpenCleanShotReview -> onOpenCleanShotReview()
                is CameraEvent.LightHaptic -> if (s.haptics) view.performHapticFeedback(
                    if (e.strong) HapticFeedbackConstants.LONG_PRESS else HapticFeedbackConstants.CLOCK_TICK,
                )
            }
        }
    }

    // ---- liquid glass registry -> GL composite ------------------------------------------
    val registry = remember { GlassRegistry() }
    LaunchedEffect(registry) {
        vm.renderer.setGlassTint(GlassTint.DARK)
        snapshotFlow {
            registry.regions.values.sortedBy { it.order }.take(10).map {
                GlassRegion(it.bounds.left, it.bounds.top, it.bounds.width, it.bounds.height, it.cornerRadiusPx)
            }
        }.collect { vm.onGlassRegions(it) }
    }

    val iconRotation by animateFloatAsState(
        ((state.iconRotation + 540f) % 360f) - 180f,
        spring(0.7f, Spring.StiffnessLow), label = "iconRotation",
    )

    CompositionLocalProvider(LocalGlassRegistry provides registry) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .background(Color.Black),
        ) {
            val insets = WindowInsets.safeDrawing.asPaddingValues()
            val layoutDir = LocalLayoutDirection.current
            val topInset = insets.calculateTopPadding()
            val bottomInset = insets.calculateBottomPadding()
            val landscape = maxWidth > maxHeight
            val preview = computePreviewRect(maxWidth, maxHeight, topInset, state.aspect, landscape)

            LaunchedEffect(preview, density) {
                with(density) {
                    vm.onPreviewLayout(PreviewRect(preview.x.toPx(), preview.y.toPx(), preview.w.toPx(), preview.h.toPx()))
                }
            }

            CameraSurface(vm.renderer, Modifier.fillMaxSize())

            // Gesture + overlay layer aligned with the viewfinder.
            Box(
                Modifier
                    .offset(preview.x, preview.y)
                    .size(preview.w, preview.h)
                    .viewfinderGestures(
                        onTap = { x, y -> vm.onTapToFocus(x, y) },
                        onLongPress = { x, y -> vm.onLongPressLock(x, y) },
                        onZoom = vm::onZoomBy,
                        onSwipe = { dir ->
                            val idx = state.modes.indexOf(state.mode)
                            state.modes.getOrNull(idx + dir)?.let(vm::onModeSelected)
                        },
                    )
                    .semantics { contentDescription = "Viewfinder. Tap to focus, press and hold to lock exposure, pinch to zoom, swipe to change mode." },
            ) {
                if (state.settings.showGrid) GridOverlay(Modifier.fillMaxSize())
                if (state.settings.showLevel) LevelIndicator(Modifier.fillMaxSize())
                FocusRing(
                    point = state.focusPoint,
                    tick = state.focusTick,
                    caps = state.caps,
                    evIndex = state.manual.evIndex,
                    onEv = vm::onExposureCompensation,
                    locked = state.aeAfLocked,
                    onToggleLock = vm::onToggleAeAfLock,
                )
                ZoomAimOverlay(
                    displayZoom = state.zoom,
                    hardwareZoom = state.hardwareZoom,
                    extraDigitalZoom = state.extraDigitalZoom,
                    modifier = Modifier.fillMaxSize(),
                )
                CountdownOverlay(state.countdown, Modifier.fillMaxSize())
                ModeHint(state, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
                if (state.burstCount > 0) {
                    Text(
                        "${state.burstCount}",
                        style = MaterialTheme.typography.displaySmall,
                        color = Color.White,
                        modifier = Modifier.align(Alignment.Center),
                    )
                }
                CleanShotCaptureOverlay(
                    progress = state.cleanShotProgress,
                    onStopEarly = vm::onStopCleanShotEarly,
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (state.settings.showPerformanceHud) {
                val uiFps = rememberUiFps(true)
                PerformanceHud(
                    stats, uiFps, state.eisActive, state.backend.name,
                    Modifier.padding(start = 12.dp, top = topInset + 104.dp),
                )
            }

            TopBar(
                state = state,
                iconRotation = iconRotation,
                onFlash = vm::onCycleFlash,
                onHdr = vm::onToggleHdr,
                onLive = vm::onToggleLivePhoto,
                onVideoFps = vm::onToggleVideoFps,
                onToggleBakeLut = vm::onToggleBakeLutIntoVideo,
                onTimer = vm::onCycleTimer,
                onAspect = vm::onCycleAspect,
                onSettings = onOpenSettings,
                onStopRecording = vm::onShutter,
                onTogglePauseRecording = vm::onPauseResumeRecording,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topInset + 8.dp, start = 12.dp, end = 12.dp),
            )

            AeAfLockBanner(
                locked = state.aeAfLocked,
                onUnlock = vm::onToggleAeAfLock,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topInset + 72.dp),
            )

            SuperResCaptureBanner(
                progress = state.superResProgress,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = topInset + if (state.aeAfLocked) 110.dp else 72.dp),
            )

            LiveCaptureBanner(
                active = state.liveCapturing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        top = topInset + when {
                            state.aeAfLocked && state.superResProgress.active -> 162.dp
                            state.aeAfLocked || state.superResProgress.active -> 120.dp
                            else -> 72.dp
                        },
                    ),
            )

            MessageBanner(
                state.message,
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        top = topInset + when {
                            state.aeAfLocked && state.superResProgress.active -> 166.dp
                            state.aeAfLocked || state.liveCapturing || state.superResProgress.active -> 124.dp
                            else -> 70.dp
                        },
                    ),
            )

            state.lensDirtBanner?.let { dirtMsg ->
                GlassChip(
                    text = dirtMsg,
                    selected = false,
                    onClick = vm::dismissLensDirtBanner,
                    overGpuGlass = false,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = topInset + 116.dp, start = 16.dp, end = 16.dp),
                )
            }

            state.quickEraseUri?.let { recentUri ->
                if (!state.isRecording && !state.cleanShotProgress.active) {
                    GlassChip(
                        text = "✨ Erase",
                        selected = true,
                        onClick = {
                            vm.dismissQuickErase()
                            onOpenMagicEraser(recentUri)
                        },
                        overGpuGlass = false,
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(start = 24.dp, bottom = bottomInset + 104.dp),
                    )
                }
            }

            val bottomModifier = Modifier
                .align(if (landscape) Alignment.CenterEnd else Alignment.BottomCenter)
                .padding(
                    bottom = bottomInset + 12.dp,
                    end = if (landscape) insets.calculateEndPadding(layoutDir) + 12.dp else 0.dp,
                )
            BottomControls(
                vm = vm,
                state = state,
                histogram = histogram,
                exposure = exposure,
                iconRotation = iconRotation,
                landscape = landscape,
                maxPanelHeight = maxHeight * 0.42f,
                onOpenGallery = onOpenGallery,
                onOpenLutStudio = onOpenLutStudio,
                modifier = bottomModifier,
            )

            val session = state.session
            if (rendererError != null || (session is CameraSessionState.Error && !session.recoverable) ||
                (state.profile != null && state.profile?.lenses.isNullOrEmpty())
            ) {
                FatalState(
                    message = rendererError ?: (session as? CameraSessionState.Error)?.message ?: "No camera available",
                    onRetry = { vm.onStop(); vm.onStart() },
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}

private data class PreviewBox(val x: Dp, val y: Dp, val w: Dp, val h: Dp)

/** Places the viewfinder: below the top bar for 4:3 / 1:1, centred for 16:9, full-bleed for FULL. */
private fun computePreviewRect(maxW: Dp, maxH: Dp, topInset: Dp, aspect: AspectRatioMode, landscape: Boolean): PreviewBox {
    if (aspect == AspectRatioMode.FULL) return PreviewBox(0.dp, 0.dp, maxW, maxH)
    val wOverH = if (landscape) 1f / aspect.widthOverHeight else aspect.widthOverHeight
    var w = maxW
    var h = w / wOverH
    if (h > maxH) {
        h = maxH
        w = h * wOverH
    }
    if (landscape) return PreviewBox((maxW - w) / 2, (maxH - h) / 2, w, h)
    val belowBar = topInset + 60.dp
    val y = when {
        aspect == AspectRatioMode.RATIO_16_9 -> ((maxH - h) / 2).coerceAtLeast(0.dp)
        belowBar + h <= maxH -> belowBar
        else -> ((maxH - h) / 2).coerceAtLeast(0.dp)
    }
    return PreviewBox((maxW - w) / 2, y, w, h)
}

/**
 * One gesture detector for the viewfinder:
 *  - tap = focus & meter (shows EV slider + Lock button),
 *  - press-and-hold (450 ms) = immediate AE/AF Lock on that spot,
 *  - two fingers = pinch zoom,
 *  - horizontal fling = change mode.
 * Respects child consumption so tapping the Lock button or dragging the EV slider never re-triggers focus.
 */
private fun Modifier.viewfinderGestures(
    onTap: (Float, Float) -> Unit,
    onLongPress: (Float, Float) -> Unit,
    onZoom: (Float) -> Unit,
    onSwipe: (Int) -> Unit,
): Modifier = pointerInput(Unit) {
    val swipeThreshold = 72.dp.toPx()
    val tapSlop = 12.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true)
        val downPos = down.position
        val downTime = SystemClock.uptimeMillis()
        var dx = 0f
        var dy = 0f
        var multi = false
        var consumedByChild = false
        var longPressFired = false
        while (true) {
            val remaining = if (!longPressFired && !multi && !consumedByChild && abs(dx) < tapSlop && abs(dy) < tapSlop) {
                (450L - (SystemClock.uptimeMillis() - downTime)).coerceAtLeast(1L)
            } else {
                null
            }
            val event = if (remaining != null) {
                withTimeoutOrNull(remaining) { awaitPointerEvent() }
            } else {
                awaitPointerEvent()
            }
            if (event == null) {
                longPressFired = true
                onLongPress(downPos.x / size.width, downPos.y / size.height)
                continue
            }
            if (event.changes.any { it.isConsumed }) {
                consumedByChild = true
            }
            if (event.changes.size >= 2) {
                multi = true
                val z = event.calculateZoom()
                if (z != 1f) onZoom(z)
                event.changes.forEach { it.consume() }
            } else if (!multi) {
                val c = event.changes.first()
                val d: Offset = c.positionChange()
                dx += d.x
                dy += d.y
            }
            if (event.changes.none { it.pressed }) break
        }
        if (!multi && !consumedByChild && !longPressFired) {
            if (abs(dx) > swipeThreshold && abs(dx) > abs(dy) * 1.5f) {
                onSwipe(if (dx < 0) 1 else -1)
            } else if (abs(dx) < tapSlop && abs(dy) < tapSlop) {
                onTap(downPos.x / size.width, downPos.y / size.height)
            }
        }
    }
}

@Composable
private fun ModeHint(state: CameraUiState, modifier: Modifier = Modifier) {
    val zoomRound = (state.zoom * 10f).roundToInt() / 10f
    val zoomLabel = if (zoomRound == zoomRound.toInt().toFloat()) "${zoomRound.toInt()}×" else "$zoomRound×"
    val text = when (state.mode) {
        CaptureMode.PHOTO -> when {
            state.extraDigitalZoom > 1.05f && !state.superResProgress.active ->
                if (state.superResZoomArmed) "Ultra Zoom $zoomLabel · Super-Res" else "Ultra Zoom $zoomLabel"
            state.superResZoomArmed && !state.superResProgress.active ->
                "Super-Res Zoom · $zoomLabel"
            else -> null
        }
        CaptureMode.NIGHT -> if (state.activeExtension == "NIGHT") "Night · device processing" else "Night · hold steady"
        CaptureMode.CLEAN_SHOT -> "Hold steady. Moving people will be removed."
        CaptureMode.PORTRAIT -> when {
            state.activeExtension == "BOKEH" -> "Portrait · device bokeh"
            state.quality.portraitBlur -> "Portrait · tap your subject"
            else -> "Portrait blur off on this quality tier"
        }
        CaptureMode.SLOW_MOTION -> "Slow motion"
        CaptureMode.TIME_LAPSE -> "Time-lapse 15×"
        else -> null
    } ?: return
    Badge(text, modifier, color = Color.Black.copy(alpha = 0.45f))
}

@Composable
private fun TopBar(
    state: CameraUiState,
    iconRotation: Float,
    onFlash: () -> Unit,
    onHdr: () -> Unit,
    onLive: () -> Unit,
    onVideoFps: () -> Unit,
    onToggleBakeLut: () -> Unit,
    onTimer: () -> Unit,
    onAspect: () -> Unit,
    onSettings: () -> Unit,
    onStopRecording: () -> Unit,
    onTogglePauseRecording: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val rec = state.recording
    if (rec is RecordingState.Recording) {
        RecordingPill(
            elapsedMs = rec.elapsedMs,
            paused = rec.paused,
            onStop = onStopRecording,
            onTogglePause = onTogglePauseRecording,
            modifier = modifier.padding(top = 4.dp),
        )
        return
    }
    Row(
        modifier
            .glassRegion("topbar", 26.dp, order = 0)
            .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.03f)
            .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.25.dp)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.caps?.hasFlash == true) {
            val (icon, label) = when (state.flash) {
                FlashMode.OFF -> Icons.Rounded.FlashOff to "Flash off"
                FlashMode.AUTO -> Icons.Rounded.FlashAuto to "Flash auto"
                FlashMode.ON -> Icons.Rounded.FlashOn to "Flash on"
                FlashMode.TORCH -> Icons.Rounded.FlashlightOn to "Torch on"
            }
            GlassIconButton(icon, label, onFlash, size = 40.dp, iconRotation = iconRotation, active = state.flash != FlashMode.OFF)
        }
        if (state.mode == CaptureMode.PHOTO && state.caps?.supportsHdrExtension == true) {
            GlassChip("HDR", state.hdr, onHdr, contentDescription = if (state.hdr) "HDR on" else "HDR off", textRotation = iconRotation)
        }
        if (state.mode == CaptureMode.PHOTO && state.quality.livePhoto) {
            GlassIconButton(
                if (state.settings.livePhoto) Icons.Rounded.MotionPhotosOn else Icons.Rounded.MotionPhotosOff,
                if (state.settings.livePhoto) "Live Photo on" else "Live Photo off",
                onLive, size = 40.dp, iconRotation = iconRotation, active = state.liveArmed,
            )
        }
        if (state.mode == CaptureMode.VIDEO) {
            val fps = if (state.settings.videoFps >= 60) 60 else 30
            GlassChip(
                text = "$fps fps",
                selected = fps >= 60,
                onClick = onVideoFps,
                contentDescription = "Video frame rate $fps fps",
                textRotation = iconRotation,
            )
            if (state.activeCustomLutName != null || !state.settings.lutBakeIntoVideo) {
                GlassChip(
                    text = if (state.settings.lutBakeIntoVideo) "LUT Baked" else "Preview Only",
                    selected = !state.settings.lutBakeIntoVideo,
                    onClick = onToggleBakeLut,
                    contentDescription = if (state.settings.lutBakeIntoVideo) "LUT baked in" else "Preview only keep flat log",
                    textRotation = iconRotation,
                )
            }
        }
        if (!state.mode.isVideo) {
            GlassIconButton(
                when (state.timer) { TimerMode.OFF -> Icons.Rounded.Timer; TimerMode.THREE -> Icons.Rounded.Timer3; TimerMode.TEN -> Icons.Rounded.Timer10 },
                "Timer ${if (state.timer == TimerMode.OFF) "off" else "${state.timer.seconds} seconds"}",
                onTimer, size = 40.dp, iconRotation = iconRotation, active = state.timer != TimerMode.OFF,
            )
        }
        GlassChip(state.aspect.label, false, onAspect, contentDescription = "Aspect ratio ${state.aspect.label}", textRotation = iconRotation)
        GlassIconButton(Icons.Rounded.Settings, "Settings", onSettings, size = 40.dp, iconRotation = iconRotation)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BottomControls(
    vm: CameraViewModel,
    state: CameraUiState,
    histogram: IntArray?,
    exposure: com.littlekenzy.lumencam.domain.camera.ExposureInfo?,
    iconRotation: Float,
    landscape: Boolean,
    maxPanelHeight: Dp,
    onOpenGallery: () -> Unit,
    onOpenLutStudio: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.widthIn(max = if (landscape) 420.dp else 640.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Panels (filters / adjust / curves / pro)
        val reduceMotion = rememberReduceMotion()
        val panelModifier = Modifier
            .padding(horizontal = 12.dp)
            .fillMaxWidth()
            .heightIn(max = maxPanelHeight)
        AnimatedVisibility(
            visible = state.panel != CameraPanel.NONE,
            enter = if (reduceMotion) {
                fadeIn(tween(150))
            } else {
                slideInVertically(liquidJellySpring()) { it / 3 } + scaleIn(liquidJellySpring(), initialScale = 0.92f) + fadeIn(tween(180))
            },
            exit = if (reduceMotion) {
                fadeOut(tween(120))
            } else {
                slideOutVertically { it / 3 } + scaleOut(targetScale = 0.94f) + fadeOut(tween(150))
            },
        ) {
            when (state.panel) {
                CameraPanel.FILTERS -> FilterPanel(
                    look = state.look,
                    onFilter = vm::onFilterSelected,
                    onIntensity = vm::onFilterIntensity,
                    onStylePad = { tone, color ->
                        vm.onAdjustments(state.look.adjustments.copy(styleTone = tone, styleColor = color))
                    },
                    mostUsedTemplates = state.mostUsedTemplates,
                    studioTemplates = state.studioTemplates,
                    importedLuts = state.importedLuts,
                    smartSuggestions = state.smartSuggestions,
                    activeCustomLutName = state.activeCustomLutName,
                    onApplyTemplate = vm::onApplyStudioTemplate,
                    onApplyLut = vm::onApplyImportedLut,
                    onOpenLutStudio = onOpenLutStudio,
                    modifier = panelModifier,
                )
                CameraPanel.ADJUST -> AdjustPanel(
                    state.look, state.quality.heavyShaders, vm::onAdjustments, vm::onResetLook,
                    portraitStrength = if (state.effectiveLook().portrait.enabled) state.look.portrait.strength else null,
                    onPortraitStrength = vm::onPortraitStrength,
                    modifier = panelModifier,
                )
                CameraPanel.CURVES -> CurvesPanel(state.look.curve, vm::onCurve, panelModifier)
                CameraPanel.PRO -> ProPanel(
                    caps = state.caps,
                    manual = state.manual,
                    exposure = exposure,
                    histogram = histogram,
                    peaking = state.peaking,
                    zebra = state.zebra,
                    histogramOn = state.histogram,
                    rawEnabled = state.settings.saveRawWithJpeg,
                    rawAvailable = state.caps?.supportsRaw == true,
                    backendLabel = if (state.backend == CameraBackend.CAMERA2) "Camera2 engine" else "CameraX engine",
                    onManual = vm::onManualSettings,
                    onAssist = { p, z, h -> vm.onToggleAssist(p, z, h) },
                    onToggleRaw = vm::onToggleRaw,
                    modifier = panelModifier,
                )
                else -> Spacer(Modifier.height(1.dp))
            }
        }

        // Quick-switch Liquid Glass wheel for Most Used templates (triggered by long-pressing Filters button)
        if (state.showQuickSwitchWheel && state.mostUsedTemplates.isNotEmpty()) {
            GlassPanel(
                modifier = Modifier.padding(horizontal = 12.dp).fillMaxWidth(),
                glassKey = "quickwheel",
                contentPadding = androidx.compose.foundation.layout.PaddingValues(10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text("Quick Switch · Most Used", style = MaterialTheme.typography.labelMedium, color = Color.White)
                        GlassChip("LUT Studio", false, { vm.onShowQuickSwitchWheel(false); onOpenLutStudio() })
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        state.mostUsedTemplates.forEach { tpl ->
                            GlassChip(
                                text = tpl.name,
                                selected = state.activeCustomLutName == tpl.name,
                                onClick = { vm.onApplyStudioTemplate(tpl) },
                            )
                        }
                    }
                }
            }
        }

        // Look toolbar (long-press Filters opens Quick-Switch Wheel)
        Row(
            Modifier
                .glassRegion("toolbar", 24.dp, order = 4)
                .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.03f)
                .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.2.dp)
                .padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(if (state.panel == CameraPanel.FILTERS || state.showQuickSwitchWheel) LumenColors.Gold.copy(alpha = 0.28f) else Color.Transparent)
                    .combinedClickable(
                        onClick = {
                            if (state.showQuickSwitchWheel) vm.onShowQuickSwitchWheel(false)
                            else vm.onTogglePanel(CameraPanel.FILTERS)
                        },
                        onLongClick = { vm.onShowQuickSwitchWheel(!state.showQuickSwitchWheel) },
                    )
                    .semantics { contentDescription = "Filters. Long press for Most Used quick switch." },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Rounded.AutoAwesome,
                    contentDescription = null,
                    tint = if (state.panel == CameraPanel.FILTERS || state.activeCustomLutName != null) LumenColors.Gold else Color.White,
                    modifier = Modifier.size(20.dp).rotate(iconRotation),
                )
            }
            GlassIconButton(Icons.Rounded.Tune, "Adjustments", { vm.onTogglePanel(CameraPanel.ADJUST) }, size = 38.dp,
                active = state.panel == CameraPanel.ADJUST, iconRotation = iconRotation)
            GlassIconButton(Icons.AutoMirrored.Rounded.ShowChart, "Tone curve", { vm.onTogglePanel(CameraPanel.CURVES) }, size = 38.dp,
                active = state.panel == CameraPanel.CURVES, iconRotation = iconRotation)
            GlassChip("LUT", state.activeCustomLutName != null, onOpenLutStudio, contentDescription = "Open LUT Studio")
            if (state.mode == CaptureMode.PRO) {
                GlassChip("PRO", state.panel == CameraPanel.PRO, { vm.onTogglePanel(CameraPanel.PRO) }, contentDescription = "Pro controls")
            }
        }

        // Expandable Liquid Glass 100× Logarithmic Zoom Slider (opens when tapping active zoom chip).
        val minZoom = state.minZoom
        val maxZoom = state.maxZoom
        AnimatedVisibility(
            visible = state.showZoomSlider && maxZoom > minZoom + 0.05f,
            enter = if (reduceMotion) fadeIn(tween(120)) else slideInVertically(liquidJellySpring()) { it / 2 } + fadeIn(tween(150)),
            exit = if (reduceMotion) fadeOut(tween(100)) else slideOutVertically { it / 2 } + fadeOut(tween(120)),
        ) {
            GlassPanel(
                modifier = Modifier
                    .padding(horizontal = 16.dp)
                    .fillMaxWidth(),
                cornerRadius = 22.dp,
                overGpuGlass = true,
                contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (state.extraDigitalZoom > 1.05f) {
                                "Force Zoom · ${vm.formatZoom(state.zoom)} (HW ${vm.formatZoom(state.hardwareZoom)})"
                            } else {
                                "Zoom · ${vm.formatZoom(state.zoom)}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = Color.White,
                        )
                        GlassChip(
                            text = "Done",
                            selected = false,
                            onClick = { vm.onToggleZoomSlider(false) },
                            overGpuGlass = false,
                            minWidth = 36.dp,
                        )
                    }
                    GlassSlider(
                        value = ZoomMath.zoomToLogFraction(state.zoom, minZoom, maxZoom),
                        onValueChange = vm::onZoomLogFraction,
                        valueRange = 0f..1f,
                        activeTrackColor = LumenColors.Gold,
                        inactiveTrackColor = Color.White.copy(alpha = 0.24f),
                        modifier = Modifier.semantics { contentDescription = "Zoom slider up to ${vm.formatZoom(maxZoom)}" },
                    )
                    val quickStops = remember(minZoom, maxZoom) {
                        buildList {
                            if (minZoom < 0.85f) add(minZoom)
                            listOf(1f, 2f, 5f, 10f, 30f, 50f, 100f).forEach { stop ->
                                if (stop in minZoom..maxZoom) add(stop)
                            }
                            if (lastOrNull()?.let { abs(it - maxZoom) > 0.5f } == true) add(maxZoom)
                        }
                    }
                    Row(
                        Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        quickStops.forEach { stop ->
                            val isNear = abs(state.zoom - stop) / stop.coerceAtLeast(1f) < 0.08f
                            GlassChip(
                                text = vm.formatZoom(stop),
                                selected = isNear,
                                onClick = { vm.onZoomTo(stop) },
                                overGpuGlass = false,
                                minWidth = 36.dp,
                            )
                        }
                    }
                }
            }
        }

        // Dynamic lens switcher: physical lenses + 100× Force Zoom presets + SR toggle.
        val lenses = state.lensesForFacing
        if (lenses.size > 1 || maxZoom > 1.05f) {
            Row(
                Modifier
                    .glassRegion("lenses", 22.dp, order = 3)
                    .liquidTouchStretch(maxTranslateDp = 4.dp, maxScaleDelta = 0.03f)
                    .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.2.dp)
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val activeLens = state.lens
                val force100x = state.settings.force100xZoom && maxZoom >= 10f
                if (lenses.size > 1) {
                    val onForcePreset = force100x && state.zoom >= 9.5f
                    lenses.forEach { lens ->
                        val selected = !onForcePreset && lens.key == activeLens?.key
                        val label = if (selected && lens.cameraId == activeLens.cameraId && abs(state.zoom - lens.zoomRatio) > 0.05f) {
                            vm.formatZoom(state.zoom)
                        } else if (lens.kind == com.littlekenzy.lumencam.domain.model.LensKind.FRONT) "1×" else "${lens.label}×"
                        GlassChip(
                            text = label,
                            selected = selected,
                            onClick = {
                                if (selected) vm.onToggleZoomSlider()
                                else vm.onLensSelected(lens)
                            },
                            contentDescription = "${lens.kind.name.lowercase().replace('_', ' ')} lens",
                            textRotation = iconRotation,
                        )
                    }
                    if (force100x) {
                        val highStops = listOf(10f, 30f, 100f).filter { it <= maxZoom + 0.1f }
                        val activeHighIdx = if (onForcePreset) {
                            highStops.indices.minByOrNull { abs(highStops[it] - state.zoom) }
                        } else null
                        highStops.forEachIndexed { idx, stop ->
                            val selected = idx == activeHighIdx
                            val label = if (selected && abs(state.zoom - stop) > 0.5f) vm.formatZoom(state.zoom) else vm.formatZoom(stop)
                            GlassChip(
                                text = label,
                                selected = selected,
                                onClick = {
                                    if (selected) vm.onToggleZoomSlider()
                                    else vm.onZoomTo(stop)
                                },
                                contentDescription = "Force zoom ${vm.formatZoom(stop)}",
                                textRotation = iconRotation,
                            )
                        }
                    }
                } else {
                    val presets = buildList {
                        add(1f)
                        if (maxZoom >= 1.9f) add(2f) else if (maxZoom >= 1.2f) add(((maxZoom * 10f).toInt() / 10f))
                        if (force100x) {
                            add(5f)
                            add(10f)
                            add(30f)
                            add(100f)
                        } else {
                            if (maxZoom >= 3.9f) add(4f)
                            if (maxZoom >= 7.9f) add(8f)
                        }
                    }
                    val closestIdx = presets.indices.minByOrNull { abs(presets[it] - state.zoom) } ?: 0
                    presets.forEachIndexed { idx, preset ->
                        val selected = idx == closestIdx
                        val label = if (selected && abs(state.zoom - preset) > 0.08f) vm.formatZoom(state.zoom) else vm.formatZoom(preset)
                        GlassChip(
                            text = label,
                            selected = selected,
                            onClick = {
                                if (selected && abs(state.zoom - preset) <= 0.15f) vm.onToggleZoomSlider()
                                else vm.onZoomTo(preset)
                            },
                            contentDescription = "Zoom ${vm.formatZoom(preset)}",
                            textRotation = iconRotation,
                        )
                    }
                }
                if ((state.mode == CaptureMode.PHOTO || state.mode == CaptureMode.PRO) &&
                    (state.effectiveDigitalZoom >= 1.5f || state.settings.superResZoomMode == SuperResZoomMode.ALWAYS)
                ) {
                    val srOn = state.settings.superResZoomMode != SuperResZoomMode.OFF
                    GlassChip(
                        text = "SR",
                        selected = srOn,
                        onClick = vm::onToggleSuperResZoom,
                        contentDescription = if (srOn) "Super-Resolution Zoom on" else "Super-Resolution Zoom off",
                        textRotation = iconRotation,
                    )
                }
            }
        }

        // Mode switcher (metaball liquid picker with floating magnifying zoom-glass lens)
        // Background track is a sibling so its CircleShape clip never cuts off the inflated zoom lens.
        if (!state.isRecording) {
            Box(
                modifier = Modifier
                    .padding(horizontal = 24.dp)
                    .height(44.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .matchParentSize()
                        .glassRegion("modes", 22.dp, order = 2)
                        .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.25.dp),
                )
                LiquidPicker(
                    items = state.modes.map { it.label },
                    selectedIndex = state.modes.indexOf(state.mode).coerceAtLeast(0),
                    onSelect = { vm.onModeSelected(state.modes[it]) },
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        // Gallery · shutter · flip
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 28.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            if (state.isRecording) {
                val paused = (state.recording as? RecordingState.Recording)?.paused == true
                GlassIconButton(
                    if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                    if (paused) "Resume recording" else "Pause recording",
                    vm::onPauseResumeRecording, size = 52.dp, glassKey = "gallery",
                )
            } else {
                GalleryThumb(state.lastMedia?.uri, iconRotation, onOpenGallery)
            }
            ShutterButton(
                visual = when {
                    state.isRecording -> ShutterVisual.RECORDING
                    state.mode.isVideo -> ShutterVisual.VIDEO
                    state.capturing && state.burstCount == 0 -> ShutterVisual.BUSY
                    else -> ShutterVisual.PHOTO
                },
                onClick = vm::onShutter,
                enabled = state.ready,
                onLongPressStart = if (state.mode.isVideo) null else vm::onBurstStart,
                onLongPressEnd = if (state.mode.isVideo) null else vm::onBurstEnd,
                contentDescription = when {
                    state.isRecording -> "Stop recording"
                    state.mode.isVideo -> "Start recording"
                    else -> "Take photo. Hold for burst."
                },
            )
            GlassIconButton(
                Icons.Rounded.Cameraswitch, "Switch camera", vm::onFlip, size = 52.dp,
                iconRotation = iconRotation, glassKey = "flip", enabled = state.canFlip && !state.isRecording,
            )
        }
    }
}

@Composable
private fun GalleryThumb(uri: String?, rotation: Float, onClick: () -> Unit) {
    Box(
        Modifier
            .size(52.dp)
            .glassRegion("gallery", 26.dp, order = 5)
            .liquidTouchStretch(maxTranslateDp = 4.5.dp, maxScaleDelta = 0.055f)
            .liquidGlass(CircleShape, overGpuGlass = true, rimWidth = 1.25.dp)
            .clip(CircleShape)
            .clickable(onClickLabel = "Open gallery", onClick = onClick)
            .semantics { contentDescription = "Gallery" },
        contentAlignment = Alignment.Center,
    ) {
        if (uri != null) {
            AsyncImage(
                model = uri,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .rotate(rotation),
            )
        } else {
            Icon(Icons.Rounded.PhotoLibrary, null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun FatalState(message: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    GlassPanel(modifier = modifier.padding(24.dp), overGpuGlass = false) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Camera unavailable", style = MaterialTheme.typography.titleLarge, color = Color.White)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = Color.White.copy(alpha = 0.8f))
            Button(onClick = onRetry) { Text("Try again") }
        }
    }
}
