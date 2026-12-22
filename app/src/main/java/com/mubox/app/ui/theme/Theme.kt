package com.mubox.app.ui.theme

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.os.Build
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import com.mubox.app.model.AppGradientTheme
import com.mubox.app.model.AppThemeStyle

/** Default glass theme; light/dark per follow-system switch. */
val LocalAppGradientTheme = staticCompositionLocalOf { AppGradientTheme.GLASS }

private val DarkColorScheme = darkColorScheme(
    primary = BrandBlueLight,
    onPrimary = Color(0xFF08223A),
    primaryContainer = Color(0xFF173D60),
    onPrimaryContainer = Color(0xFFC8E4FF),
    secondary = Color(0xFF9FB4C9),
    onSecondary = Color(0xFF172B3E),
    secondaryContainer = Color(0xFF263D53),
    onSecondaryContainer = Color(0xFFD9E7F4),
    tertiary = Color(0xFF70B9F5),
    background = AppBackground,
    onBackground = Color(0xFFEAF3FC),
    surface = SurfaceCard,
    onSurface = Color(0xFFEAF3FC),
    surfaceVariant = SurfaceCardAlt,
    onSurfaceVariant = Color(0xFFA9BACB),
    outline = Color(0xFF2D465E),
    outlineVariant = Color(0xFF243B52),
    // Error text must read on the dark gradient: the old fixed
    // #EF4444 measured as low as 1.9:1 there. A pale red (the Material
    // dark-error treatment) clears 4.6:1 on every theme's stops
    // and cards, with dark text on top when it is a container.
    error = Color(0xFFFABFBF),
    onError = Color(0xFF2A0A0A),
    errorContainer = Color(0xFF93000A),
    onErrorContainer = Color(0xFFFFDAD6)
)

private val LightColorScheme = lightColorScheme(
    primary = BrandBlue,
    onPrimary = PureWhite,
    primaryContainer = BrandBlueContainer,
    onPrimaryContainer = Color(0xFF155B95),
    secondary = LightTextSecondary,
    onSecondary = PureWhite,
    secondaryContainer = Color(0xFFE7F0F8),
    onSecondaryContainer = Color(0xFF344B61),
    tertiary = Color(0xFF4AA6E8),
    background = LightBackground,
    onBackground = LightTextPrimary,
    surface = LightSurface,
    onSurface = LightTextPrimary,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightTextSecondary,
    outline = LightDivider,
    outlineVariant = Color(0xFFE0E9F2),
    // Same fixed red measured as low as 2.5:1 on the pale light
    // gradients; this darker red clears 4.6:1 on every theme's
    // stops and cards and keeps white container text readable.
    error = Color(0xFFA62F2F),
    onError = PureWhite,
    errorContainer = Color(0xFFF9DEDC),
    onErrorContainer = Color(0xFF410E0B)
)

@Composable
fun appBackgroundBrush(): Brush {
    // Dual-mode gradient: pick the dark or light stop list from the active
    // color scheme itself (same luminance criterion as the liquid-glass
    // panel brush), so following the system always lands on the matching
    // palette even if the scheme background color changes later.
    val isDark = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val gradientTheme = LocalAppGradientTheme.current
    return remember(isDark, gradientTheme) {
        Brush.linearGradient(colors = backgroundGradientColors(gradientTheme, isDark))
    }
}

@Suppress("FunctionNaming")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SingBoxTheme(
    gradientTheme: AppGradientTheme = AppGradientTheme.GLASS,
    // 主题“跟随系统”开关：开 = 深/浅随系统；关 = 默认亮色，
    // 系统切暗色也不变。无手动暗色选项。
    followSystemTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    // The gradient theme only picks the colour palette, and each
    // palette has a light and a dark variant, so a mode switch
    // swaps the whole palette automatically.
    val useDarkTheme = followSystemTheme && isSystemInDarkTheme()
    val baseScheme = if (useDarkTheme) DarkColorScheme else LightColorScheme
    // Whole-UI gradient: every surface role follows the chosen
    // gradient, so home cards, the drawer and settings pages change
    // together with the background instead of staying deep blue.
    val surfaces = gradientSurfacePalette(gradientTheme, useDarkTheme)
    val accent = gradientAccentColor(gradientTheme, useDarkTheme)
    // Every container role that follows the gradient gets its
    // matching on-colour from the same palette. Previously
    // tertiary was overwritten with the accent while
    // onTertiary/tertiaryContainer kept the stock purple defaults,
    // and onPrimary/onSecondary were left to chance against the
    // per-theme accent/secondary; the accent and secondary are
    // contrast-enforced in Color.kt, so the fixed on-colours from
    // the base schemes now clear 4.5:1 in all 20 themes x modes.
    val colorScheme = baseScheme.copy(
        primary = accent,
        onPrimary = baseScheme.onPrimary,
        tertiary = accent,
        onTertiary = baseScheme.onPrimary,
        tertiaryContainer = surfaces.primaryContainer,
        onTertiaryContainer = surfaces.onPrimaryContainer,
        background = surfaces.background,
        onBackground = baseScheme.onBackground,
        surface = surfaces.surface,
        onSurface = baseScheme.onSurface,
        surfaceVariant = surfaces.surfaceVariant,
        surfaceContainerLowest = surfaces.surface,
        surfaceContainerLow = surfaces.surface,
        surfaceContainer = surfaces.surfaceVariant,
        surfaceContainerHigh = surfaces.surfaceVariant,
        surfaceContainerHighest = surfaces.surfaceVariant,
        primaryContainer = surfaces.primaryContainer,
        onPrimaryContainer = surfaces.onPrimaryContainer,
        secondary = surfaces.secondary,
        onSecondary = baseScheme.onSecondary,
        secondaryContainer = surfaces.secondaryContainer,
        onSecondaryContainer = surfaces.onSecondaryContainer,
        onSurfaceVariant = surfaces.onSurfaceVariant,
        outline = surfaces.outline,
        outlineVariant = surfaces.outlineVariant
    )
    // Smooth one-shot 250ms colour transition on light/dark switch.
    // Static frosted surfaces, no continuous blur animation: the
    // animation runs once per switch and then stops (power saving).
    val glassSpec = tween<Color>(durationMillis = 250)
    val animatedPrimary by animateColorAsState(colorScheme.primary, glassSpec, label = "glassPrimary")
    val animatedBackground by animateColorAsState(colorScheme.background, glassSpec, label = "glassBackground")
    val animatedSurface by animateColorAsState(colorScheme.surface, glassSpec, label = "glassSurface")
    val animatedColorScheme = colorScheme.copy(
        primary = animatedPrimary,
        tertiary = animatedPrimary,
        background = animatedBackground,
        surface = animatedSurface,
        surfaceContainerLowest = animatedSurface,
        surfaceContainerLow = animatedSurface
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            window.statusBarColor = AndroidColor.TRANSPARENT
            window.navigationBarColor = AndroidColor.TRANSPARENT
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                window.isNavigationBarContrastEnforced = false
            }
            WindowCompat.setDecorFitsSystemWindows(window, false)
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !useDarkTheme
            insetsController.isAppearanceLightNavigationBars = !useDarkTheme
        }
    }
    CompositionLocalProvider(
        LocalAppGradientTheme provides gradientTheme,
        LocalAppThemeStyle provides AppThemeStyle.DEFAULT,
        LocalRippleConfiguration provides RippleConfiguration(),
        // MaterialTheme does not seed LocalContentColor, and the
        // root Scaffold/Surface are transparent over the gradient,
        // so any Text/Icon without an explicit colour (app names
        // in the merged app list, dialog titles, menu labels...)
        // fell back to the Compose default: black. On every dark
        // gradient that is 1.2-1.9:1, i.e. unreadable, in all 20
        // themes. Seed the default content colour from the scheme
        // so unspecified text is near-white on dark gradients;
        // light mode keeps black, which already measured
        // 14-19:1 on the pale gradients, so no theme/mode ends up
        // below its previous contrast. Components that set their
        // own content colour still override this default.
        LocalContentColor provides if (useDarkTheme) {
            colorScheme.onBackground
        } else {
            Color.Black
        }
    ) {
        MaterialTheme(
            colorScheme = animatedColorScheme,
            typography = Typography,
            content = content
        )
    }
}
