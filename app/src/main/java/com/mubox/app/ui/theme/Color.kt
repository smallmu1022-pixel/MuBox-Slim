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

// Multi-colour gradient stops per gradient theme, dual mode: every
// theme carries a dark and a light palette side by side, and the
// system light/dark mode picks which one renders. Each palette mixes
// several hues (not one colour lightened/darkened), so the background,
// cards and drawer show a real multi-colour gradient. The gradient is
// a static brush: no animation, no extra wakeups, no battery cost.
val DarkBackgroundGradientColors = listOf(
    Color(0xFF04263F), Color(0xFF07456B), Color(0xFF0A6E5E), Color(0xFF1B2A6B)
)
val LightBackgroundGradientColors = listOf(
    Color(0xFFD6EEFF), Color(0xFFD9F6EC), Color(0xFFE3E7FF), Color(0xFFFFE9F4)
)

private val GradientPalettes: Map<AppGradientTheme, Pair<List<Color>, List<Color>>> = mapOf(
    AppGradientTheme.OCEAN to (DarkBackgroundGradientColors to LightBackgroundGradientColors),
    AppGradientTheme.VIOLET to (
        listOf(Color(0xFF2A0A4A), Color(0xFF7A145E), Color(0xFF1E1B6B), Color(0xFF0B2A5B)) to
            listOf(Color(0xFFE9DEFF), Color(0xFFFFDFF2), Color(0xFFDDE8FF), Color(0xFFD9F7EE))
        ),
    AppGradientTheme.TEAL to (
        listOf(Color(0xFF03302B), Color(0xFF065A4A), Color(0xFF0A4A6B), Color(0xFF123B7A)) to
            listOf(Color(0xFFD8F5EA), Color(0xFFD3F2F7), Color(0xFFE2E6FF), Color(0xFFFFEEDD))
        ),
    AppGradientTheme.ROSE to (
        listOf(Color(0xFF3D0A2E), Color(0xFF6B1140), Color(0xFF4A145E), Color(0xFF1E1B5E)) to
            listOf(Color(0xFFFFE0EE), Color(0xFFFFD9E8), Color(0xFFE7DEFF), Color(0xFFD9EEFF))
        ),
    AppGradientTheme.SUNSET to (
        listOf(Color(0xFF3D1503), Color(0xFF6B2408), Color(0xFF5E1040), Color(0xFF24104E)) to
            listOf(Color(0xFFFFE7CF), Color(0xFFFFDDE3), Color(0xFFE9DEFF), Color(0xFFDFF5EA))
        ),
    AppGradientTheme.FOREST to (
        listOf(Color(0xFF06301B), Color(0xFF0A5C3A), Color(0xFF0B4A5E), Color(0xFF3D2A6B)) to
            listOf(Color(0xFFDFF5E3), Color(0xFFD6F0E8), Color(0xFFE6E9FF), Color(0xFFFFF3D6))
        ),
    AppGradientTheme.INDIGO to (
        listOf(Color(0xFF0A1440), Color(0xFF1E2A7A), Color(0xFF3D1470), Color(0xFF5E1040)) to
            listOf(Color(0xFFE0E6FF), Color(0xFFE7DEFF), Color(0xFFFFE0F2), Color(0xFFD9F2FF))
        ),
    AppGradientTheme.AMBER to (
        listOf(Color(0xFF3D2A03), Color(0xFF6B4A08), Color(0xFF5E2A10), Color(0xFF2A3D10)) to
            listOf(Color(0xFFFFF0D0), Color(0xFFFFE3C2), Color(0xFFEAF5D6), Color(0xFFDFF2FF))
        )
)

fun backgroundGradientColors(theme: AppGradientTheme, isDark: Boolean): List<Color> {
    val (dark, light) = GradientPalettes[theme] ?: GradientPalettes.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}

fun backgroundGradientColors(isDark: Boolean): List<Color> =
    backgroundGradientColors(AppGradientTheme.OCEAN, isDark)

// Surface palette per gradient theme and mode. Cards, the drawer and
// settings pages all read MaterialTheme.colorScheme, so tinting these
// roles makes the whole UI follow the chosen gradient instead of
// staying deep blue. Surfaces and containers are strongly translucent
// (dark surface 0.45, light surface 0.55) so the multi-colour
// background gradient visibly shows through home cards, drawer rows
// and settings cards in all eight themes and both system modes,
// instead of sitting on top as a near-opaque mismatched slab. Text
// stays readable because every dark gradient stop is dark (white
// onSurface) and every light stop is pale (dark onSurface).
data class GradientSurfacePalette(
    val background: Color,
    val surface: Color,
    val surfaceVariant: Color,
    val primaryContainer: Color,
    val onPrimaryContainer: Color,
    val secondary: Color,
    val secondaryContainer: Color,
    val onSecondaryContainer: Color,
    val onSurfaceVariant: Color,
    val outline: Color,
    val outlineVariant: Color
)

private fun darkSurfaces(
    background: Color, surface: Color, surfaceVariant: Color,
    primaryContainer: Color, onPrimaryContainer: Color,
    secondary: Color, secondaryContainer: Color, onSecondaryContainer: Color,
    onSurfaceVariant: Color, outline: Color, outlineVariant: Color
) = GradientSurfacePalette(
    background, surface.copy(alpha = 0.45f), surfaceVariant.copy(alpha = 0.55f),
    primaryContainer.copy(alpha = 0.65f), onPrimaryContainer, secondary,
    secondaryContainer.copy(alpha = 0.65f),
    onSecondaryContainer, onSurfaceVariant, outline, outlineVariant
)

private fun lightSurfaces(
    background: Color, surface: Color, surfaceVariant: Color,
    primaryContainer: Color, onPrimaryContainer: Color,
    secondary: Color, secondaryContainer: Color, onSecondaryContainer: Color,
    onSurfaceVariant: Color, outline: Color, outlineVariant: Color
) = GradientSurfacePalette(
    background, surface.copy(alpha = 0.55f), surfaceVariant.copy(alpha = 0.65f),
    primaryContainer.copy(alpha = 0.70f), onPrimaryContainer, secondary,
    secondaryContainer.copy(alpha = 0.70f),
    onSecondaryContainer, onSurfaceVariant, outline, outlineVariant
)

private val GradientSurfaces: Map<AppGradientTheme, Pair<GradientSurfacePalette, GradientSurfacePalette>> = mapOf(
    AppGradientTheme.OCEAN to (
        darkSurfaces(
            Color(0xFF071522), Color(0xFF102A44), Color(0xFF14344F),
            Color(0xFF173D60), Color(0xFFC8E4FF),
            Color(0xFF9FC6D9), Color(0xFF1E3D4F), Color(0xFFD3EDF4),
            Color(0xFFA9C4CB), Color(0xFF2D5A6E), Color(0xFF24455E)
        ) to lightSurfaces(
            Color(0xFFEDF6FF), Color(0xFFF4FAFF), Color(0xFFEAF6F2),
            Color(0xFFD6ECFF), Color(0xFF155B95),
            Color(0xFF4E7D8C), Color(0xFFDDF2EC), Color(0xFF234B57),
            Color(0xFF5B7A8C), Color(0xFFBCD8E4), Color(0xFFD8E9F0)
        )
        ),
    AppGradientTheme.VIOLET to (
        darkSurfaces(
            Color(0xFF160A2E), Color(0xFF2A1747), Color(0xFF341C52),
            Color(0xFF45206B), Color(0xFFE6D9FF),
            Color(0xFFC4A9E0), Color(0xFF2C205E), Color(0xFFE0D9FF),
            Color(0xFFC2B3D9), Color(0xFF5A3D7A), Color(0xFF46305E)
        ) to lightSurfaces(
            Color(0xFFF3EEFF), Color(0xFFFBF7FF), Color(0xFFF3EAFB),
            Color(0xFFE4D4FF), Color(0xFF4A2A8C),
            Color(0xFF8C5B7D), Color(0xFFFFDFF0), Color(0xFF5E2A4A),
            Color(0xFF7A6B8C), Color(0xFFD8C6EC), Color(0xFFE6DAF2)
        )
        ),
    AppGradientTheme.TEAL to (
        darkSurfaces(
            Color(0xFF04201C), Color(0xFF0B332C), Color(0xFF0F3D3A),
            Color(0xFF0E4A3E), Color(0xFFC9F2E4),
            Color(0xFF9FD0C9), Color(0xFF143D52), Color(0xFFD3ECF7),
            Color(0xFFA9CBC2), Color(0xFF2D6B5E), Color(0xFF24524A)
        ) to lightSurfaces(
            Color(0xFFEAF7F1), Color(0xFFF5FCF9), Color(0xFFE8F4F7),
            Color(0xFFC9EFE0), Color(0xFF0B5C4A),
            Color(0xFF4E7D94), Color(0xFFD9EEF7), Color(0xFF234B5E),
            Color(0xFF5B7D74), Color(0xFFBCDCD2), Color(0xFFD8ECE4)
        )
        ),
    AppGradientTheme.ROSE to (
        darkSurfaces(
            Color(0xFF22081C), Color(0xFF381631), Color(0xFF421C3D),
            Color(0xFF5E1F4A), Color(0xFFFFD9E8),
            Color(0xFFD9A9C9), Color(0xFF3D205E), Color(0xFFE6D9FF),
            Color(0xFFD9B3C9), Color(0xFF7A3D63), Color(0xFF5E3052)
        ) to lightSurfaces(
            Color(0xFFFFF0F5), Color(0xFFFFF7FA), Color(0xFFF7ECFB),
            Color(0xFFFFD3E6), Color(0xFF8C2A57),
            Color(0xFF7D5B94), Color(0xFFE7DEFF), Color(0xFF452A6B),
            Color(0xFF8C6B7D), Color(0xFFEDC6D8), Color(0xFFF2DAE6)
        )
        ),
    AppGradientTheme.SUNSET to (
        darkSurfaces(
            Color(0xFF241003), Color(0xFF3D2010), Color(0xFF472614),
            Color(0xFF6B3410), Color(0xFFFFE3C9),
            Color(0xFFD9B39F), Color(0xFF4A1C47), Color(0xFFF2D9EC),
            Color(0xFFD9BFA9), Color(0xFF7A5230), Color(0xFF5E4024)
        ) to lightSurfaces(
            Color(0xFFFFF3E6), Color(0xFFFFFAF2), Color(0xFFFBF0EC),
            Color(0xFFFFDFC2), Color(0xFF8C4A14),
            Color(0xFF945B7D), Color(0xFFFFDDEB), Color(0xFF5E2A47),
            Color(0xFF8C7460), Color(0xFFF0D4BC), Color(0xFFF5E3D2)
        )
        ),
    AppGradientTheme.FOREST to (
        darkSurfaces(
            Color(0xFF081F14), Color(0xFF123524), Color(0xFF173F2E),
            Color(0xFF1B5238), Color(0xFFC9F2D9),
            Color(0xFFA9D0B3), Color(0xFF143D3A), Color(0xFFD3F2EC),
            Color(0xFFA9CBB3), Color(0xFF2D6B47), Color(0xFF24523A)
        ) to lightSurfaces(
            Color(0xFFEFF7EE), Color(0xFFF7FCF5), Color(0xFFEAF4E2),
            Color(0xFFCDEED3), Color(0xFF14532B),
            Color(0xFF5B7D4E), Color(0xFFE3F0D6), Color(0xFF2F4A23),
            Color(0xFF5F7D63), Color(0xFFBCD8BE), Color(0xFFD8ECD8)
        )
        ),
    AppGradientTheme.INDIGO to (
        darkSurfaces(
            Color(0xFF0A0F2E), Color(0xFF171F47), Color(0xFF1E2752),
            Color(0xFF27306B), Color(0xFFD9DEFF),
            Color(0xFFA9B3E0), Color(0xFF2C205E), Color(0xFFE0D9FF),
            Color(0xFFB3BAD9), Color(0xFF3D4A7A), Color(0xFF303A5E)
        ) to lightSurfaces(
            Color(0xFFEEF0FF), Color(0xFFF7F8FF), Color(0xFFEDEAFF),
            Color(0xFFD3DAFF), Color(0xFF27306B),
            Color(0xFF6B5B94), Color(0xFFE7DEFF), Color(0xFF3D2A6B),
            Color(0xFF6B7294), Color(0xFFC6CCEC), Color(0xFFDADEF2)
        )
        ),
    AppGradientTheme.AMBER to (
        darkSurfaces(
            Color(0xFF241A03), Color(0xFF3D3010), Color(0xFF473A14),
            Color(0xFF6B5210), Color(0xFFFFEFC9),
            Color(0xFFD9C79F), Color(0xFF3D471C), Color(0xFFECF2D9),
            Color(0xFFD9CCA9), Color(0xFF7A652D), Color(0xFF5E4F24)
        ) to lightSurfaces(
            Color(0xFFFFF8E6), Color(0xFFFFFCF2), Color(0xFFFBF3DC),
            Color(0xFFFFEBB8), Color(0xFF6B4E08),
            Color(0xFF7D8C4E), Color(0xFFEDF2D6), Color(0xFF455E23),
            Color(0xFF8C7D60), Color(0xFFF0DFBC), Color(0xFFF5EAD2)
        )
        )
)

fun gradientSurfacePalette(theme: AppGradientTheme, isDark: Boolean): GradientSurfacePalette {
    val (dark, light) = GradientSurfaces[theme] ?: GradientSurfaces.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}

// Accent (primary) colour per gradient theme and mode, so picking a
// gradient is visible on buttons/switches as well as the background,
// not only in the page margins. Dark accents are the lighter shade,
// light-mode accents the saturated shade, keeping onPrimary contrast.
private val GradientAccents: Map<AppGradientTheme, Pair<Color, Color>> = mapOf(
    AppGradientTheme.OCEAN to (BrandBlueLight to BrandBlue),
    AppGradientTheme.VIOLET to (Color(0xFFB79CFF) to Color(0xFF7C4DDB)),
    AppGradientTheme.TEAL to (Color(0xFF5FD4BC) to Color(0xFF0E8C74)),
    AppGradientTheme.ROSE to (Color(0xFFFF9EC2) to Color(0xFFD64F83)),
    AppGradientTheme.SUNSET to (Color(0xFFFFB26B) to Color(0xFFE07B24)),
    AppGradientTheme.FOREST to (Color(0xFF6FD68F) to Color(0xFF1E8C4A)),
    AppGradientTheme.INDIGO to (Color(0xFF93A5FF) to Color(0xFF3D4EDB)),
    AppGradientTheme.AMBER to (Color(0xFFFFCC66) to Color(0xFFD97706))
)

fun gradientAccentColor(theme: AppGradientTheme, isDark: Boolean): Color {
    val (dark, light) = GradientAccents[theme] ?: GradientAccents.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}
