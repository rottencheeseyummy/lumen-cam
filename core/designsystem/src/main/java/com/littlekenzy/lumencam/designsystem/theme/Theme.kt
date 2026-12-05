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
 * Liquid Glass tokens. The same values feed the Compose glass (AGSL sheen on API 33+,
 * gradient fallback below) and – via [GlassStyle.tint] – the GL glass composite over the
 * camera preview, so both renderers agree on the look.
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

val DarkGlass = GlassStyle(
    tint = Color(0xFF0E1118),
    tintAmount = 0.18f,
    rimTop = Color.White.copy(alpha = 0.82f),
    rimBottom = Color.White.copy(alpha = 0.22f),
    content = Color.White,
    contentMuted = Color.White.copy(alpha = 0.76f),
    fill = Color(0xFF141822).copy(alpha = 0.48f),
    isDark = true,
)

val LightGlass = GlassStyle(
    tint = Color(0xFFF6F9FF),
    tintAmount = 0.28f,
    rimTop = Color.White.copy(alpha = 0.96f),
    rimBottom = Color(0xFF8BB8E8).copy(alpha = 0.32f),
    content = Color(0xFF101114),
    contentMuted = Color(0xFF101114).copy(alpha = 0.68f),
    fill = Color.White.copy(alpha = 0.44f),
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
