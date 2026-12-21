package com.mubox.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import com.mubox.app.model.AppGradientTheme
import com.mubox.app.model.AppSettings
import com.mubox.app.model.AppThemeMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主题背景渐变双模式：深/浅各一套色标，切换整套替换不混用。 */
class ThemeGradientDualModeTest {

    @Test
    fun darkModeUsesDarkGradientStops() {
        val colors = backgroundGradientColors(isDark = true)
        assertEquals(DarkBackgroundGradientColors, colors)
        assertEquals(4, colors.size)
        assertTrue(colors.all { it.luminance() < 0.5f })
    }

    @Test
    fun lightModeUsesLightGradientStops() {
        val colors = backgroundGradientColors(isDark = false)
        assertEquals(LightBackgroundGradientColors, colors)
        assertEquals(4, colors.size)
        assertTrue(colors.all { it.luminance() > 0.5f })
    }

    @Test
    fun followSystemSwitchOffKeepsLightOnKeepsSystem() {
        // 跟随系统开关：开 = SYSTEM（默认，升级不改变外观），
        // 关 = LIGHT 默认亮色且必须穿过 normalized() 保留下来，
        // 否则关掉开关重启又变回跟随。旧备份 DARK 无手动暗色，
        // 归一化为 SYSTEM。
        assertEquals(AppThemeMode.SYSTEM, AppSettings().appTheme)
        assertEquals(
            AppThemeMode.SYSTEM,
            AppSettings(appTheme = AppThemeMode.SYSTEM).normalized().appTheme
        )
        assertEquals(
            AppThemeMode.LIGHT,
            AppSettings(appTheme = AppThemeMode.LIGHT).normalized().appTheme
        )
        assertEquals(
            AppThemeMode.SYSTEM,
            AppSettings(appTheme = AppThemeMode.DARK).normalized().appTheme
        )
    }

    @Test
    fun everyGradientThemeHasDualModePalettes() {
        // Each selectable gradient must render in both system modes:
        // dark stops stay dark, light stops stay light, and no theme
        // falls back to another theme's palette.
        val darkPalettes = mutableSetOf<List<androidx.compose.ui.graphics.Color>>()
        val lightPalettes = mutableSetOf<List<androidx.compose.ui.graphics.Color>>()
        for (theme in AppGradientTheme.entries) {
            val dark = backgroundGradientColors(theme, isDark = true)
            val light = backgroundGradientColors(theme, isDark = false)
            assertEquals(4, dark.size)
            assertEquals(4, light.size)
            assertTrue("$theme dark stops", dark.all { it.luminance() < 0.5f })
            assertTrue("$theme light stops", light.all { it.luminance() > 0.5f })
            assertTrue("$theme palettes overlap", dark.intersect(light.toSet()).isEmpty())
            darkPalettes.add(dark)
            lightPalettes.add(light)
        }
        assertEquals(AppGradientTheme.entries.size, darkPalettes.size)
        assertEquals(AppGradientTheme.entries.size, lightPalettes.size)
    }

    @Test
    fun gradientChoiceSurvivesNormalization() {
        // The drawer choice is a real persisted setting: normalized()
        // (load/import path) must keep it.
        for (theme in AppGradientTheme.entries) {
            assertEquals(
                theme,
                AppSettings(appGradientTheme = theme).normalized().appGradientTheme
            )
        }
        assertEquals(AppGradientTheme.OCEAN, AppSettings().appGradientTheme)
        assertEquals(20, AppGradientTheme.entries.size)
        // 旧存量选择不丢不错位：原 8 种顺序不变，新预设只追加。
        assertEquals(AppGradientTheme.INDIGO, AppGradientTheme.entries[6])
        assertEquals(AppGradientTheme.AMBER, AppGradientTheme.entries[7])
        assertEquals(AppGradientTheme.OCEAN, AppGradientTheme.entries.first())
    }

    @Test
    fun dualModePalettesDoNotOverlap() {
        val dark = backgroundGradientColors(isDark = true).toSet()
        val light = backgroundGradientColors(isDark = false).toSet()
        assertTrue(dark.intersect(light).isEmpty())
    }

    @Test
    fun gradientStopsMixMultipleHues() {
        // Real multi-colour gradient: stops must not be one hue
        // lightened/darkened. Channel dominance must change across
        // the stop list for every theme and mode.
        for (theme in AppGradientTheme.entries) {
            for (isDark in listOf(true, false)) {
                val colors = backgroundGradientColors(theme, isDark)
                assertEquals("$theme stops distinct", colors.size, colors.toSet().size)
                val dominants = colors.map { c ->
                    when (maxOf(c.red, c.green, c.blue)) {
                        c.red -> "r"; c.green -> "g"; else -> "b"
                    }
                }.toSet()
                assertTrue("$theme dark=$isDark single hue $dominants", dominants.size >= 2)
            }
        }
    }

    @Test
    fun surfacePaletteFollowsGradientTheme() {
        // Cards/drawer/settings read colorScheme surfaces: each
        // gradient must give a different surface, dark surfaces stay
        // dark and light surfaces stay light.
        val darkSurfaces = mutableSetOf<androidx.compose.ui.graphics.Color>()
        val lightSurfaces = mutableSetOf<androidx.compose.ui.graphics.Color>()
        for (theme in AppGradientTheme.entries) {
            val dark = gradientSurfacePalette(theme, isDark = true)
            val light = gradientSurfacePalette(theme, isDark = false)
            assertTrue("$theme dark surface", dark.surface.luminance() < 0.5f)
            assertTrue("$theme light surface", light.surface.luminance() > 0.5f)
            assertTrue("$theme dark variant", dark.surfaceVariant.luminance() < 0.5f)
            assertTrue("$theme light variant", light.surfaceVariant.luminance() > 0.5f)
            darkSurfaces.add(dark.surface)
            lightSurfaces.add(light.surface)
        }
        assertEquals(AppGradientTheme.entries.size, darkSurfaces.size)
        assertEquals(AppGradientTheme.entries.size, lightSurfaces.size)
    }

    @Test
    fun surfacesAreTranslucentSoGradientShowsThrough() {
        // Home cards, drawer rows and settings cards must let the
        // multi-colour background gradient show through in every
        // theme and both modes; near-opaque surfaces read as a
        // mismatched slab on top of the gradient. Thresholds carry
        // +0.01 slack: Compose Color quantizes alpha to 8 bits, so
        // 0.65f reads back as 166/255 = 0.65098 and 0.70f as
        // 179/255 = 0.70196; exact thresholds fail on read-back.
        for (theme in AppGradientTheme.entries) {
            for (isDark in listOf(true, false)) {
                val palette = gradientSurfacePalette(theme, isDark)
                assertTrue(
                    "$theme dark=$isDark surface alpha ${palette.surface.alpha}",
                    palette.surface.alpha <= 0.55f
                )
                assertTrue(
                    "$theme dark=$isDark variant alpha ${palette.surfaceVariant.alpha}",
                    palette.surfaceVariant.alpha <= 0.66f
                )
                assertTrue(
                    "$theme dark=$isDark primaryContainer alpha",
                    palette.primaryContainer.alpha <= 0.71f
                )
                assertTrue(
                    "$theme dark=$isDark secondaryContainer alpha",
                    palette.secondaryContainer.alpha <= 0.71f
                )
            }
        }
    }

    @Test
    fun textRolesClearContrastTargetInEveryThemeAndMode() {
        // Regression guard for the dark-gradient unreadable-text
        // report: secondary text, container text and the primary
        // accent must clear WCAG 4.5:1 against the worst gradient
        // stop and the translucent surfaces composited over it, in
        // all 20 themes and both modes. (Popup-gradient and
        // default-content-colour coverage is enforced in Color.kt /
        // Theme.kt; this checks the public palette surface.)
        fun ratio(foreground: Color, background: Color): Float {
            val fg = foreground.luminance()
            val bg = background.luminance()
            return (maxOf(fg, bg) + 0.05f) / (minOf(fg, bg) + 0.05f)
        }
        fun over(color: Color, stops: List<Color>): List<Color> =
            stops.map { lerp(it, color.copy(alpha = 1f), color.alpha) }

        for (theme in AppGradientTheme.entries) {
            for (isDark in listOf(true, false)) {
                val palette = gradientSurfacePalette(theme, isDark)
                val stops = backgroundGradientColors(theme, isDark)
                val cases = listOf(
                    "onSurfaceVariant" to (palette.onSurfaceVariant to
                        (stops + over(palette.surface, stops) + over(palette.surfaceVariant, stops))),
                    "onPrimaryContainer" to (palette.onPrimaryContainer to
                        over(palette.primaryContainer, stops)),
                    "onSecondaryContainer" to (palette.onSecondaryContainer to
                        over(palette.secondaryContainer, stops)),
                    "secondary" to (palette.secondary to (stops + over(palette.surface, stops))),
                    "primary" to (gradientAccentColor(theme, isDark) to
                        (stops + over(palette.surface, stops)))
                )
                for ((role, pair) in cases) {
                    val (foreground, backgrounds) = pair
                    val worst = backgrounds.minOf { ratio(foreground, it) }
                    assertTrue(
                        "$theme dark=$isDark $role contrast $worst",
                        worst >= 4.5f
                    )
                }
            }
        }
    }
}
