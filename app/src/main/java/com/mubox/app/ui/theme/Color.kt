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

// Static frosted-glass backdrop: one aurora wash under translucent
// surfaces. Static brush only - no continuous blur or animation,
// so no extra wakeups or battery cost.
fun backgroundGradientColors(theme: AppGradientTheme, isDark: Boolean): List<Color> =
    if (isDark) DarkBackgroundGradientColors else LightBackgroundGradientColors

fun backgroundGradientColors(isDark: Boolean): List<Color> =
    backgroundGradientColors(AppGradientTheme.GLASS, isDark)

// Surface palette per gradient theme and mode. Cards, the drawer and
// settings pages all read MaterialTheme.colorScheme, so tinting these
// roles makes the whole UI follow the chosen gradient instead of
// staying deep blue. Surfaces and containers are strongly translucent
// (dark surface 0.45, light surface 0.55) so the multi-colour
// background gradient visibly shows through home cards, drawer rows
// and settings cards in both system modes,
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
    AppGradientTheme.GLASS to (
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
        )
)

private fun rawGradientSurfacePalette(
    theme: AppGradientTheme,
    isDark: Boolean
): GradientSurfacePalette {
    val (dark, light) = GradientSurfaces[theme] ?: GradientSurfaces.getValue(AppGradientTheme.GLASS)
    return if (isDark) dark else light
}

// --- Text contrast enforcement (glass theme dark/light) ---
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
    AppGradientTheme.GLASS to (BrandBlueLight to BrandBlue)
)

fun gradientAccentColor(theme: AppGradientTheme, isDark: Boolean): Color {
    val (dark, light) = GradientAccents[theme] ?: GradientAccents.getValue(AppGradientTheme.GLASS)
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
