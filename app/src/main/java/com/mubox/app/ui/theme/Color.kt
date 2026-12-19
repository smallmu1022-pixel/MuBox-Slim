package com.mubox.app.ui.theme

import androidx.compose.ui.graphics.Color
import com.mubox.app.model.AppGradientTheme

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

// Background gradient stops per gradient theme, dual mode: every
// theme carries a dark and a light palette side by side, and the
// system light/dark mode picks which one renders. Switching the
// gradient or the system mode always swaps the whole stop list,
// never reuses the other mode's stops. The gradient is a static
// brush: no animation, no extra wakeups, no battery cost.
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

private val GradientPalettes: Map<AppGradientTheme, Pair<List<Color>, List<Color>>> = mapOf(
    AppGradientTheme.OCEAN to (DarkBackgroundGradientColors to LightBackgroundGradientColors),
    AppGradientTheme.VIOLET to (
        listOf(Color(0xFF2A1650), Color(0xFF1B0F38), Color(0xFF120A28)) to
            listOf(Color(0xFFEEE6FF), Color(0xFFFAF7FF), Color(0xFFF1EAFE))
        ),
    AppGradientTheme.TEAL to (
        listOf(Color(0xFF0C332C), Color(0xFF082420), Color(0xFF051916)) to
            listOf(Color(0xFFDFF5EE), Color(0xFFF5FCF9), Color(0xFFE4F4EF))
        ),
    AppGradientTheme.ROSE to (
        listOf(Color(0xFF3A1830), Color(0xFF281020), Color(0xFF1C0B18)) to
            listOf(Color(0xFFFFE7F0), Color(0xFFFFF7FA), Color(0xFFFFECF3))
        ),
    AppGradientTheme.SUNSET to (
        listOf(Color(0xFF40200F), Color(0xFF2C150A), Color(0xFF1E0E06)) to
            listOf(Color(0xFFFFEBD9), Color(0xFFFFF8F0), Color(0xFFFFEFE0))
        )
)

fun backgroundGradientColors(theme: AppGradientTheme, isDark: Boolean): List<Color> {
    val (dark, light) = GradientPalettes[theme] ?: GradientPalettes.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}

fun backgroundGradientColors(isDark: Boolean): List<Color> =
    backgroundGradientColors(AppGradientTheme.OCEAN, isDark)

// Accent (primary) colour per gradient theme and mode, so picking a
// gradient is visible on buttons/switches as well as the background,
// not only in the page margins. Dark accents are the lighter shade,
// light-mode accents the saturated shade, keeping onPrimary contrast.
private val GradientAccents: Map<AppGradientTheme, Pair<Color, Color>> = mapOf(
    AppGradientTheme.OCEAN to (BrandBlueLight to BrandBlue),
    AppGradientTheme.VIOLET to (Color(0xFFB79CFF) to Color(0xFF7C4DDB)),
    AppGradientTheme.TEAL to (Color(0xFF5FD4BC) to Color(0xFF0E8C74)),
    AppGradientTheme.ROSE to (Color(0xFFFF9EC2) to Color(0xFFD64F83)),
    AppGradientTheme.SUNSET to (Color(0xFFFFB26B) to Color(0xFFE07B24))
)

fun gradientAccentColor(theme: AppGradientTheme, isDark: Boolean): Color {
    val (dark, light) = GradientAccents[theme] ?: GradientAccents.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}
