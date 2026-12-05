package com.littlekenzy.lumencam.designsystem.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

/** Lumen palette: deep graphite surfaces, a warm "lumen" gold accent and an ice-blue secondary. */
object LumenColors {
    val Gold = Color(0xFFFFD34E)
    val GoldDeep = Color(0xFFE0A800)
    val Ice = Color(0xFF7FD8FF)
    val Record = Color(0xFFFF3B30)
    val Graphite = Color(0xFF0B0C0F)
    val GraphiteRaised = Color(0xFF16181D)
    val GraphiteHigh = Color(0xFF22252C)
    val Mist = Color(0xFFF4F5F8)
    val MistRaised = Color(0xFFFFFFFF)
    val Ink = Color(0xFF101114)
    val Peaking = Color(0xFFFF2E8C)
}

val LumenDarkScheme: ColorScheme = darkColorScheme(
    primary = LumenColors.Gold,
    onPrimary = Color(0xFF241A00),
    primaryContainer = Color(0xFF3B2F00),
    onPrimaryContainer = LumenColors.Gold,
    secondary = LumenColors.Ice,
    onSecondary = Color(0xFF00222F),
    tertiary = Color(0xFFB7A6FF),
    background = LumenColors.Graphite,
    onBackground = Color(0xFFECEDEF),
    surface = LumenColors.Graphite,
    onSurface = Color(0xFFECEDEF),
    surfaceVariant = LumenColors.GraphiteHigh,
    onSurfaceVariant = Color(0xFFB9BCC4),
    surfaceContainer = LumenColors.GraphiteRaised,
    surfaceContainerHigh = LumenColors.GraphiteHigh,
    outline = Color(0xFF41454E),
    error = Color(0xFFFF6B5E),
)

val LumenLightScheme: ColorScheme = lightColorScheme(
    primary = LumenColors.GoldDeep,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFFFE9A6),
    onPrimaryContainer = Color(0xFF261A00),
    secondary = Color(0xFF00658A),
    onSecondary = Color.White,
    tertiary = Color(0xFF5B4DB3),
    background = LumenColors.Mist,
    onBackground = LumenColors.Ink,
    surface = LumenColors.Mist,
    onSurface = LumenColors.Ink,
    surfaceVariant = Color(0xFFE4E6EC),
    onSurfaceVariant = Color(0xFF4A4E57),
    surfaceContainer = LumenColors.MistRaised,
    surfaceContainerHigh = Color(0xFFECEEF3),
    outline = Color(0xFFC3C6CF),
    error = Color(0xFFD32F2F),
)

val LumenTypography = Typography(
    displaySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 34.sp, letterSpacing = (-0.5).sp),
    headlineSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 24.sp, letterSpacing = (-0.2).sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 20.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 16.sp),
    titleSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 14.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal, fontSize = 16.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal, fontSize = 14.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Normal, fontSize = 12.sp),
    labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, letterSpacing = 0.2.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, letterSpacing = 0.4.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, letterSpacing = 0.6.sp),
)
