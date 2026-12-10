package com.littlekenzy.lumencam.designsystem.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

/**
 * Liquid Glass tokens calibrated to `bilalgursen/liquid-glass` v3.2 (`GlassCard` / `GlassLayer`, MIT).
 * The same palette feeds Compose glass (AGSL on API 33+, gradient fallback below) and the
 * GL ES 3.0 camera composite (`composite.frag`) so every screen shares one cohesive look.
 */
@Immutable
data class GlassStyle(
    val tint: Color,
    val tintAmount: Float,
    val rimTop: Color,
    val rimBottom: Color,
    val content: Color,
    val contentMuted: Color,
    val fill: Color,
    val isDark: Boolean,
)

/**
 * Dark glass matching `bilalgursen/liquid-glass` `GlassCard` DARK (`#282828` @ 62% tint,
 * crisp 45% white inner rim line, pure white legible foreground).
 */
val DarkGlass = GlassStyle(
    tint = Color(0xFF282828),
    tintAmount = 0.28f,
    rimTop = Color.White.copy(alpha = 0.45f),
    rimBottom = Color.White.copy(alpha = 0.18f),
    content = Color.White,
    contentMuted = Color.White.copy(alpha = 0.74f),
    fill = Color(0xFF282828).copy(alpha = 0.62f),
    isDark = true,
)

/**
 * Light glass matching `bilalgursen/liquid-glass` light surface (`#f9fafc` frosted translucent
 * glass with crisp white edge highlight and `#1d1d1f` foreground).
 */
val LightGlass = GlassStyle(
    tint = Color(0xFFF9FAFC),
    tintAmount = 0.36f,
    rimTop = Color.White.copy(alpha = 0.88f),
    rimBottom = Color(0xFF000000).copy(alpha = 0.08f),
    content = Color(0xFF1D1D1F),
    contentMuted = Color(0xFF6E6E75),
    fill = Color.White.copy(alpha = 0.78f),
    isDark = false,
)

val LocalGlassStyle = staticCompositionLocalOf { DarkGlass }

@Composable
fun LumenTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalGlassStyle provides if (darkTheme) DarkGlass else LightGlass) {
        MaterialTheme(
            colorScheme = if (darkTheme) LumenDarkScheme else LumenLightScheme,
            typography = LumenTypography,
            content = content,
        )
    }
}

/**
 * Dark glass chrome used on camera, media viewer and editor screens.
 * Also sets light system-bar icons while composed and restores the prior style on exit.
 */
@Composable
fun CameraGlassTheme(content: @Composable () -> Unit) {
    val view = LocalView.current
    DisposableEffect(view) {
        val window = view.context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        val prevStatus = controller?.isAppearanceLightStatusBars
        val prevNav = controller?.isAppearanceLightNavigationBars
        controller?.isAppearanceLightStatusBars = false
        controller?.isAppearanceLightNavigationBars = false
        onDispose {
            if (prevStatus != null) controller.isAppearanceLightStatusBars = prevStatus
            if (prevNav != null) controller.isAppearanceLightNavigationBars = prevNav
        }
    }
    CompositionLocalProvider(LocalGlassStyle provides DarkGlass, content = content)
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
