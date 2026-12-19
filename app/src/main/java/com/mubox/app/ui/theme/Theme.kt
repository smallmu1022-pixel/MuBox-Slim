package com.mubox.app.ui.theme

import android.app.Activity
import android.graphics.Color as AndroidColor
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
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

/** Gradient theme chosen in the drawer; light/dark per follow-system switch. */
val LocalAppGradientTheme = staticCompositionLocalOf { AppGradientTheme.OCEAN }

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
    error = Destructive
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
    error = Destructive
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
    gradientTheme: AppGradientTheme = AppGradientTheme.OCEAN,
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
    val colorScheme = baseScheme.copy(
        primary = gradientAccentColor(gradientTheme, useDarkTheme),
        tertiary = gradientAccentColor(gradientTheme, useDarkTheme),
        background = surfaces.background,
        surface = surfaces.surface,
        surfaceVariant = surfaces.surfaceVariant,
        surfaceContainerLowest = surfaces.surface,
        surfaceContainerLow = surfaces.surface,
        surfaceContainer = surfaces.surfaceVariant,
        surfaceContainerHigh = surfaces.surfaceVariant,
        surfaceContainerHighest = surfaces.surfaceVariant,
        primaryContainer = surfaces.primaryContainer,
        onPrimaryContainer = surfaces.onPrimaryContainer,
        secondary = surfaces.secondary,
        secondaryContainer = surfaces.secondaryContainer,
        onSecondaryContainer = surfaces.onSecondaryContainer,
        onSurfaceVariant = surfaces.onSurfaceVariant,
        outline = surfaces.outline,
        outlineVariant = surfaces.outlineVariant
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
        LocalRippleConfiguration provides RippleConfiguration()
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = Typography,
            content = content
        )
    }
}
