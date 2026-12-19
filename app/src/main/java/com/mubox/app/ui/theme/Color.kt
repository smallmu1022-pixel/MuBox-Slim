package com.mubox.app.ui.theme

import androidx.compose.ui.graphics.Color

// Deep-blue palette used by dark theme and semantic components.
val Neutral950 = Color(0xFF091726)
val Neutral900 = Color(0xFF102234)
val Neutral800 = Color(0xFF1A3046)
val Neutral700 = Color(0xFF29445D)
val Neutral600 = Color(0xFF47627B)
val Neutral500 = Color(0xFF8297AC)
val Neutral400 = Color(0xFFA9BACB)
val PureWhite = Color(0xFFFFFFFF)

// Blue-to-white light palette.
val LightBackground = Color(0xFFEDF6FF)
val LightSurface = Color(0xFFFFFFFF)
val LightSurfaceVariant = Color(0xFFF6FAFE)
val LightDivider = Color(0xFFD2DFEC)
val LightTextPrimary = Color(0xFF17334F)
val LightTextSecondary = Color(0xFF61788F)
val BrandBlue = Color(0xFF2D83CC)
val BrandBlueLight = Color(0xFF69B5F5)
val BrandBlueContainer = Color(0xFFE2F1FF)
val Red500 = Color(0xFFEF4444)

// Semantic colors retained for existing call sites.
val AppBackground = Neutral950
val SurfaceCard = Neutral900
val SurfaceCardAlt = Color(0xFF142A40)
val Destructive = Red500

// Background gradient stops, dual mode: dark and light palettes are kept
// side by side so a theme switch always swaps the whole gradient, never
// reuses the other mode's stops.
val DarkBackgroundGradientColors = listOf(
    Color(0xFF0C2037),
    Color(0xFF091827),
    Color(0xFF071522)
)
val LightBackgroundGradientColors = listOf(
    Color(0xFFE8F4FF),
    Color(0xFFF8FBFF),
    Color(0xFFEEF6FF)
)

fun backgroundGradientColors(isDark: Boolean): List<Color> =
    if (isDark) DarkBackgroundGradientColors else LightBackgroundGradientColors
