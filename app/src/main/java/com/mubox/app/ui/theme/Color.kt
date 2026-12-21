package com.mubox.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import com.mubox.app.model.AppGradientTheme
import kotlin.math.max
import kotlin.math.min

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
        ),
    AppGradientTheme.AURORA to (
        listOf(Color(0xFF064E3B), Color(0xFF155E75), Color(0xFF4C1D95), Color(0xFF2C336D)) to
            listOf(Color(0xFFA7F3D0), Color(0xFF67E8F9), Color(0xFFCBBEFD), Color(0xFFBBD6E9))
        ),
    AppGradientTheme.SUNSET_GLOW to (
        listOf(Color(0xFF7C2D12), Color(0xFF831843), Color(0xFF3B0764), Color(0xFF58183F)) to
            listOf(Color(0xFFFED7AA), Color(0xFFFBCFE8), Color(0xFFDDD6FE), Color(0xFFECD6D8))
        ),
    AppGradientTheme.ISLAND to (
        listOf(Color(0xFF134E4A), Color(0xFF0C4A6E), Color(0xFF713F12), Color(0xFF47462B)) to
            listOf(Color(0xFF99F6E4), Color(0xFFBAE6FD), Color(0xFFFDE68A), Color(0xFFD0EDB2))
        ),
    AppGradientTheme.CANDY to (
        listOf(Color(0xFF831843), Color(0xFF581C87), Color(0xFF1E3A8A), Color(0xFF4B2B6A)) to
            listOf(Color(0xFFFBCFE8), Color(0xFFE9D5FF), Color(0xFFBFDBFE), Color(0xFFDAD6F4))
        ),
    AppGradientTheme.NEON_NIGHT to (
        listOf(Color(0xFF1E1B4B), Color(0xFF701A75), Color(0xFF881337), Color(0xFF581740)) to
            listOf(Color(0xFFC7D2FE), Color(0xFFF5D0FE), Color(0xFFFECDD3), Color(0xFFE5CFE6))
        ),
    AppGradientTheme.MIST_FOREST to (
        listOf(Color(0xFF14532D), Color(0xFF134E4A), Color(0xFF44403C), Color(0xFF2E4935)) to
            listOf(Color(0xFFBBF7D0), Color(0xFFCCFBF1), Color(0xFFFEF3C7), Color(0xFFE0F5CB))
        ),
    AppGradientTheme.SUNRISE to (
        listOf(Color(0xFF7F1D1D), Color(0xFF9A3412), Color(0xFF713F12), Color(0xFF134E4A)) to
            listOf(Color(0xFFFECACA), Color(0xFFFED7AA), Color(0xFFFEF9C3), Color(0xFFCCFBF1))
        ),
    AppGradientTheme.GLACIER to (
        listOf(Color(0xFF164E63), Color(0xFF1E3A8A), Color(0xFF4C1D95), Color(0xFF064E3B)) to
            listOf(Color(0xFFA5F3FC), Color(0xFFBFDBFE), Color(0xFFDDD6FE), Color(0xFFA7F3D0))
        ),
    AppGradientTheme.PEACH_SODA to (
        listOf(Color(0xFF78350F), Color(0xFF9F1239), Color(0xFF831843), Color(0xFF4C1D95)) to
            listOf(Color(0xFFFDE68A), Color(0xFFFDB9B9), Color(0xFFFAB2D9), Color(0xFFDDD6FE))
        ),
    AppGradientTheme.LIME_MINT to (
        listOf(Color(0xFF365314), Color(0xFF065F46), Color(0xFF155E75), Color(0xFF245949)) to
            listOf(Color(0xFFD9F99D), Color(0xFFA7F3D0), Color(0xFFA5F3FC), Color(0xFFBCF6D1))
        ),
    AppGradientTheme.DESERT_GOLD to (
        listOf(Color(0xFF292524), Color(0xFF713F12), Color(0xFF1C1917), Color(0xFF365314)) to
            listOf(Color(0xFFE7E5E4), Color(0xFFFDE68A), Color(0xFFD6D3D1), Color(0xFFD9F99D))
        ),
    AppGradientTheme.RAINBOW_CANDY to (
        listOf(Color(0xFF4C1D95), Color(0xFF831843), Color(0xFF064E3B), Color(0xFF263864)) to
            listOf(Color(0xFFDDD6FE), Color(0xFFFBCFE8), Color(0xFFA7F3D0), Color(0xFFBFE6E5))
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
// and settings cards in all 20 themes and both system modes,
// instead of sitting on top as a near-opaque mismatched slab.
// Primary text (onSurface/onBackground) clears 6.4:1 on every
// gradient stop by construction; the secondary/container text
// roles below are additionally contrast-enforced in
// gradientSurfacePalette, because hue-picked values alone fell
// under 4.5:1 in most theme/mode combinations.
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
        ),
    AppGradientTheme.AURORA to (
        darkSurfaces(
            Color(0xFF043326), Color(0xFF0D5555), Color(0xFF2B4482),
            Color(0xFF3F7B8E), Color(0xFFD5E2E6),
            Color(0xFFAE99CF), Color(0xFF441A86), Color(0xFFE4DDEF),
            Color(0xFFAFC6C0), Color(0xFF6796A5), Color(0xFF488193)
        ) to lightSurfaces(
            Color(0xFFD7FAEA), Color(0xFFDEFAFE), Color(0xFFEBE6FE),
            Color(0xFF9CF0FB), Color(0xFF008EA0),
            Color(0xFF40CEE0), Color(0xFFE2DBFE), Color(0xFF007B8B),
            Color(0xFF398089), Color(0xFF54BECC), Color(0xFFBBAFE9)
        )
        ),
    AppGradientTheme.SUNSET_GLOW to (
        darkSurfaces(
            Color(0xFF511D0C), Color(0xFF7F2428), Color(0xFF661150),
            Color(0xFF994265), Color(0xFFE9D5DD),
            Color(0xFFA78FB9), Color(0xFF35065A), Color(0xFFE2DAE8),
            Color(0xFFD5BCB3), Color(0xFFAE6985), Color(0xFF9E4B6C)
        ) to lightSurfaces(
            Color(0xFFFFEDD9), Color(0xFFFEF4FA), Color(0xFFF2EFFF),
            Color(0xFFFCE0F0), Color(0xFFA0005C),
            Color(0xFFE0409B), Color(0xFFECE8FE), Color(0xFF8B004F),
            Color(0xFF8A7280), Color(0xFFCEAABE), Color(0xFFCBC5EA)
        )
        ),
    AppGradientTheme.ISLAND to (
        darkSurfaces(
            Color(0xFF0C3330), Color(0xFF104C5A), Color(0xFF344649),
            Color(0xFF386B88), Color(0xFFD3DEE5),
            Color(0xFFBFA994), Color(0xFF663910), Color(0xFFEAE2DB),
            Color(0xFFB3C6C5), Color(0xFF6189A1), Color(0xFF41728E)
        ) to lightSurfaces(
            Color(0xFFD1FBF3), Color(0xFFF0FAFF), Color(0xFFFEF6D3),
            Color(0xFFD2EFFE), Color(0xFF006AA0),
            Color(0xFF40AAE0), Color(0xFFFEF1BF), Color(0xFF005C8B),
            Color(0xFF667E8B), Color(0xFF99BDCF), Color(0xFFE9D47F)
        )
        ),
    AppGradientTheme.CANDY to (
        darkSurfaces(
            Color(0xFF55102C), Color(0xFF701A62), Color(0xFF412888),
            Color(0xFF76459D), Color(0xFFE1D6E9),
            Color(0xFF9AA6CA), Color(0xFF1B347C), Color(0xFFDDE1ED),
            Color(0xFFD7B5C3), Color(0xFF926BB1), Color(0xFF7D4EA1)
        ) to lightSurfaces(
            Color(0xFFFDE9F5), Color(0xFFFAF6FF), Color(0xFFE7F1FF),
            Color(0xFFF1E4FF), Color(0xFF4D00A0),
            Color(0xFF8C40E0), Color(0xFFDCEBFE), Color(0xFF42008B),
            Color(0xFF80758C), Color(0xFFBFAFD1), Color(0xFFB0C9EA)
        )
        ),
    AppGradientTheme.NEON_NIGHT to (
        darkSurfaces(
            Color(0xFF141231), Color(0xFF431B5E), Color(0xFF7A175C),
            Color(0xFF8A438E), Color(0xFFE5D6E6),
            Color(0xFFC995A5), Color(0xFF7A1132), Color(0xFFEDDCE1),
            Color(0xFFB7B6C5), Color(0xFFA26AA5), Color(0xFF8F4C93)
        ) to lightSurfaces(
            Color(0xFFE6EBFF), Color(0xFFFDF5FF), Color(0xFFFFECEE),
            Color(0xFFF8E0FE), Color(0xFF8100A0),
            Color(0xFFC140E0), Color(0xFFFEE4E7), Color(0xFF70008B),
            Color(0xFF87728C), Color(0xFFC9ABD0), Color(0xFFEABDC2)
        )
        ),
    AppGradientTheme.MIST_FOREST to (
        darkSurfaces(
            Color(0xFF0D361D), Color(0xFF14513A), Color(0xFF274844),
            Color(0xFF3D6E6B), Color(0xFFD5DFDE),
            Color(0xFFABA9A7), Color(0xFF3D3A36), Color(0xFFE3E2E2),
            Color(0xFFB4C8BC), Color(0xFF668C89), Color(0xFF477572)
        ) to lightSurfaces(
            Color(0xFFE0FBEA), Color(0xFFF4FEFC), Color(0xFFFFFAEA),
            Color(0xFFDEFCF6), Color(0xFF00A07F),
            Color(0xFF40E0BE), Color(0xFFFEF8E0), Color(0xFF008B6E),
            Color(0xFF708A85), Color(0xFFA7CEC6), Color(0xFFEAE0B7)
        )
        ),
    AppGradientTheme.SUNRISE to (
        darkSurfaces(
            Color(0xFF531313), Color(0xFF8B2718), Color(0xFF8A3812),
            Color(0xFFAC593D), Color(0xFFEDDAD4),
            Color(0xFFBFA994), Color(0xFF663910), Color(0xFFEAE2DB),
            Color(0xFFD6B7B7), Color(0xFFBD7B65), Color(0xFFB06146)
        ) to lightSurfaces(
            Color(0xFFFFE7E7), Color(0xFFFFF6EC), Color(0xFFFFFDE8),
            Color(0xFFFEE5C8), Color(0xFFA05600),
            Color(0xFFE09640), Color(0xFFFEFCDE), Color(0xFF8B4B00),
            Color(0xFF8C765E), Color(0xFFD0B08B), Color(0xFFEAE5B3)
        )
        ),
    AppGradientTheme.GLACIER to (
        darkSurfaces(
            Color(0xFF0E3340), Color(0xFF1A4575), Color(0xFF302E8E),
            Color(0xFF465D9F), Color(0xFFD6DCEA),
            Color(0xFFAE99CF), Color(0xFF441A86), Color(0xFFE4DDEF),
            Color(0xFFB4C6CD), Color(0xFF6D7FB3), Color(0xFF5065A4)
        ) to lightSurfaces(
            Color(0xFFD6FAFE), Color(0xFFF1F7FF), Color(0xFFF2EFFF),
            Color(0xFFD5E8FE), Color(0xFF0047A0),
            Color(0xFF4087E0), Color(0xFFECE8FE), Color(0xFF003E8B),
            Color(0xFF69788C), Color(0xFF9DB4D0), Color(0xFFCBC5EA)
        )
        ),
    AppGradientTheme.PEACH_SODA to (
        darkSurfaces(
            Color(0xFF4E220A), Color(0xFF8A2522), Color(0xFF94143D),
            Color(0xFFB03D5D), Color(0xFFEED4DB),
            Color(0xFFC797AA), Color(0xFF76163C), Color(0xFFECDCE3),
            Color(0xFFD4BEB2), Color(0xFFC1657E), Color(0xFFB44665)
        ) to lightSurfaces(
            Color(0xFFFEF4CA), Color(0xFFFFF0F0), Color(0xFFFDE2F1),
            Color(0xFFFED2D2), Color(0xFFA00000),
            Color(0xFFE04040), Color(0xFFFCD5EA), Color(0xFF8B0000),
            Color(0xFF8B6666), Color(0xFFCF9898), Color(0xFFE6A4C8)
        )
        ),
    AppGradientTheme.LIME_MINT to (
        darkSurfaces(
            Color(0xFF23360D), Color(0xFF20582B), Color(0xFF0C5F59),
            Color(0xFF337C67), Color(0xFFD2E2DE),
            Color(0xFF96B7C1), Color(0xFF135569), Color(0xFFDCE7EA),
            Color(0xFFBFC8B4), Color(0xFF5D9787), Color(0xFF3D826F)
        ) to lightSurfaces(
            Color(0xFFEEFCD3), Color(0xFFECFCF5), Color(0xFFDDFAFE),
            Color(0xFFC6F7E0), Color(0xFF01A056),
            Color(0xFF40E096), Color(0xFFCEF8FD), Color(0xFF018A4B),
            Color(0xFF5C8672), Color(0xFF89C7AB), Color(0xFF98E0E8)
        )
        ),
    AppGradientTheme.DESERT_GOLD to (
        darkSurfaces(
            Color(0xFF1B1817), Color(0xFF49311C), Color(0xFF4F3014),
            Color(0xFF8B623D), Color(0xFFE5DCD4),
            Color(0xFF999897), Color(0xFF191615), Color(0xFFDDDCDC),
            Color(0xFFBBB9B9), Color(0xFFA38265), Color(0xFF906946)
        ) to lightSurfaces(
            Color(0xFFF4F3F3), Color(0xFFFFFAE5), Color(0xFFEFEEEE),
            Color(0xFFFEEFB3), Color(0xFFA08000),
            Color(0xFFE0C040), Color(0xFFE8E7E6), Color(0xFF8B6F00),
            Color(0xFF8B7E4C), Color(0xFFCFBD71), Color(0xFFC5C2C0)
        )
        ),
    AppGradientTheme.RAINBOW_CANDY to (
        darkSurfaces(
            Color(0xFF311361), Color(0xFF651B70), Color(0xFF512E40),
            Color(0xFF994265), Color(0xFFE9D5DD),
            Color(0xFF8FAFA7), Color(0xFF054635), Color(0xFFDAE4E2),
            Color(0xFFC6B7DD), Color(0xFFAE6985), Color(0xFF9E4B6C)
        ) to lightSurfaces(
            Color(0xFFF0EDFF), Color(0xFFFDF0FB), Color(0xFFDEFAED),
            Color(0xFFFCE0F0), Color(0xFFA0005C),
            Color(0xFFE0409B), Color(0xFFCFF8E5), Color(0xFF8B004F),
            Color(0xFF8A7280), Color(0xFFCEAABE), Color(0xFF9AE0BF)
        )
        )
)

private fun rawGradientSurfacePalette(
    theme: AppGradientTheme,
    isDark: Boolean
): GradientSurfacePalette {
    val (dark, light) = GradientSurfaces[theme] ?: GradientSurfaces.getValue(AppGradientTheme.OCEAN)
    return if (isDark) dark else light
}

// --- Text contrast enforcement (all 20 gradient themes x dark/light) ---
//
// The palettes above were picked for hue, not legibility: measured
// against the worst gradient stop (and the translucent surfaces /
// rich popup gradient composited over it), secondary text
// (onSurfaceVariant) fell below WCAG 4.5:1 in 24 of 40 theme/mode
// combinations, primary-as-text in 31 of 40, and the fixed error red
// in all 40. On device that read as dark, washed-out app names and
// group titles on the gradient. Instead of hand-tuning 40 palettes,
// every text-bearing role is pushed toward white (dark mode) or
// black (light mode) by the smallest amount that reaches the target
// against every background it can sit on. Hue is preserved, roles
// that already pass are returned untouched, and the target carries
// a small margin over 4.5 so 8-bit rendering quantization cannot
// drop a borderline colour back under it. Static computation only:
// no animation, no extra wakeups.
internal const val TEXT_CONTRAST_TARGET = 4.6f

internal fun contrastRatio(foreground: Color, background: Color): Float {
    val fg = foreground.luminance()
    val bg = background.luminance()
    return (max(fg, bg) + 0.05f) / (min(fg, bg) + 0.05f)
}

/** This colour (with its alpha) composited over an opaque [background]. */
internal fun Color.compositedOver(background: Color): Color =
    lerp(background, copy(alpha = 1f), alpha)

/**
 * Smallest step toward white ([lighten] = true, dark backgrounds) or
 * black (light backgrounds) that makes [color] reach [target]
 * contrast against every colour in [backgrounds].
 */
internal fun ensureTextContrast(
    color: Color,
    backgrounds: List<Color>,
    lighten: Boolean,
    target: Float = TEXT_CONTRAST_TARGET
): Color {
    if (backgrounds.isEmpty()) return color
    fun worst(candidate: Color): Float = backgrounds.minOf { contrastRatio(candidate, it) }
    if (worst(color) >= target) return color
    val end = if (lighten) Color.White else Color.Black
    var low = 0f
    var high = 1f
    repeat(24) {
        val mid = (low + high) / 2f
        if (worst(lerp(color, end, mid)) >= target) high = mid else low = mid
    }
    return lerp(color, end, high)
}

/**
 * Rich popup gradient stop, shared by the popup brush and the
 * contrast backgrounds below so text roles are checked against the
 * exact surface menus/dialogs draw. See popupSurfaceBrush for the
 * saturation/lightness rationale.
 */
internal fun richPopupStopColor(stop: Color, isDark: Boolean, accent: Color): Color {
    val r = stop.red
    val g = stop.green
    val b = stop.blue
    val maxC = maxOf(r, g, b)
    val minC = minOf(r, g, b)
    val lightness = (maxC + minC) / 2f
    val delta = maxC - minC
    val saturation = when {
        delta == 0f -> 0f
        lightness > 0.5f -> delta / (2f - maxC - minC)
        else -> delta / (maxC + minC)
    }
    val hue = when {
        delta == 0f -> 0f
        maxC == r -> 60f * (((g - b) / delta) % 6f)
        maxC == g -> 60f * ((b - r) / delta + 2f)
        else -> 60f * ((r - g) / delta + 4f)
    }.let { if (it < 0f) it + 360f else it }
    val boosted = if (isDark) {
        Color.hsl(
            hue = hue,
            saturation = (saturation * 1.8f).coerceAtMost(0.95f),
            lightness = (lightness + 0.02f).coerceAtMost(0.9f)
        )
    } else {
        Color.hsl(
            hue = hue,
            saturation = (saturation * 1.6f).coerceAtMost(0.95f),
            lightness = (lightness - 0.04f).coerceAtLeast(0.05f)
        )
    }
    val rich = if (isDark) boosted else lerp(boosted, accent, 0.05f)
    return rich.copy(alpha = if (isDark) 0.96f else 0.95f)
}

/** Popup gradient stops composited over the page gradient stops. */
internal fun popupBackgroundColors(theme: AppGradientTheme, isDark: Boolean): List<Color> {
    val accent = gradientAccentColor(theme, isDark)
    return backgroundGradientColors(theme, isDark).map { stop ->
        richPopupStopColor(stop, isDark, accent).compositedOver(stop)
    }
}

/**
 * Every background a piece of body/secondary text can land on in
 * this theme/mode: the page gradient itself, the translucent card
 * surface over it, and the rich popup gradient over it.
 */
internal fun themeTextBackgrounds(
    theme: AppGradientTheme,
    isDark: Boolean,
    surface: Color
): List<Color> {
    val stops = backgroundGradientColors(theme, isDark)
    return stops +
        stops.map { surface.compositedOver(it) } +
        popupBackgroundColors(theme, isDark)
}

fun gradientSurfacePalette(theme: AppGradientTheme, isDark: Boolean): GradientSurfacePalette {
    val raw = rawGradientSurfacePalette(theme, isDark)
    val stops = backgroundGradientColors(theme, isDark)
    fun overGradient(color: Color): List<Color> = stops.map { color.compositedOver(it) }
    val surfaceBackgrounds = overGradient(raw.surface)
    return raw.copy(
        // Secondary text sits directly on the gradient (group
        // titles), on cards, on surfaceVariant rows and inside
        // popup menus/dialogs, so it must clear the target on all.
        onSurfaceVariant = ensureTextContrast(
            raw.onSurfaceVariant,
            stops + surfaceBackgrounds + overGradient(raw.surfaceVariant) +
                popupBackgroundColors(theme, isDark),
            lighten = isDark
        ),
        onPrimaryContainer = ensureTextContrast(
            raw.onPrimaryContainer,
            overGradient(raw.primaryContainer),
            lighten = isDark
        ),
        onSecondaryContainer = ensureTextContrast(
            raw.onSecondaryContainer,
            overGradient(raw.secondaryContainer),
            lighten = isDark
        ),
        // Secondary is also used as a text/icon colour and as a
        // container under onSecondary; clearing the gradient/card
        // backgrounds keeps both pairings readable.
        secondary = ensureTextContrast(
            raw.secondary,
            stops + surfaceBackgrounds,
            lighten = isDark
        )
    )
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
    AppGradientTheme.AMBER to (Color(0xFFFFCC66) to Color(0xFFD97706)),
    AppGradientTheme.AURORA to (Color(0xFF96B7C1) to Color(0xFF00BDD6)),
    AppGradientTheme.SUNSET_GLOW to (Color(0xFFC797AA) to Color(0xFFD6007A)),
    AppGradientTheme.ISLAND to (Color(0xFF92AEBE) to Color(0xFF008DD6)),
    AppGradientTheme.CANDY to (Color(0xFFB499C9) to Color(0xFF6600D6)),
    AppGradientTheme.NEON_NIGHT to (Color(0xFFBF98C1) to Color(0xFFAC00D6)),
    AppGradientTheme.MIST_FOREST to (Color(0xFF95AFAE) to Color(0xFF00D6A9)),
    AppGradientTheme.SUNRISE to (Color(0xFFD2A494) to Color(0xFFD67300)),
    AppGradientTheme.GLACIER to (Color(0xFF9AA6CA) to Color(0xFF005FD6)),
    AppGradientTheme.PEACH_SODA to (Color(0xFFD494A6) to Color(0xFFD60000)),
    AppGradientTheme.LIME_MINT to (Color(0xFF8FB7AC) to Color(0xFF01D573)),
    AppGradientTheme.DESERT_GOLD to (Color(0xFFBFA994) to Color(0xFFD6AB00)),
    AppGradientTheme.RAINBOW_CANDY to (Color(0xFFC797AA) to Color(0xFFD6007A))
)

fun gradientAccentColor(theme: AppGradientTheme, isDark: Boolean): Color {
    val (dark, light) = GradientAccents[theme] ?: GradientAccents.getValue(AppGradientTheme.OCEAN)
    val raw = if (isDark) dark else light
    // Primary doubles as button container and as text/icon colour
    // (text buttons, selected tabs/chips, links) directly on the
    // gradient and on cards. Several light accents were near-neon
    // (white button text at 1.9:1) and several dark accents were
    // muted grey; push the accent itself to the text target so
    // both pairings pass without changing its hue.
    val stops = backgroundGradientColors(theme, isDark)
    val surface = rawGradientSurfacePalette(theme, isDark).surface
    return ensureTextContrast(
        raw,
        stops + stops.map { surface.compositedOver(it) },
        lighten = isDark
    )
}
