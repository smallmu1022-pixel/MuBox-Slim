package com.mubox.app.ui.theme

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
    fun legacyManualThemeNormalizesToFollowSystem() {
        assertEquals(
            AppThemeMode.SYSTEM,
            AppSettings(appTheme = AppThemeMode.DARK).normalized().appTheme
        )
        assertEquals(
            AppThemeMode.SYSTEM,
            AppSettings(appTheme = AppThemeMode.LIGHT).normalized().appTheme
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
        // (load/import path) must keep it, unlike the legacy manual
        // light/dark mode which is forced back to SYSTEM.
        for (theme in AppGradientTheme.entries) {
            assertEquals(
                theme,
                AppSettings(appGradientTheme = theme).normalized().appGradientTheme
            )
        }
        assertEquals(AppGradientTheme.OCEAN, AppSettings().appGradientTheme)
        assertEquals(8, AppGradientTheme.entries.size)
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
        // mismatched slab on top of the gradient.
        for (theme in AppGradientTheme.entries) {
            for (isDark in listOf(true, false)) {
                val palette = gradientSurfacePalette(theme, isDark)
                assertTrue(
                    "$theme dark=$isDark surface alpha ${palette.surface.alpha}",
                    palette.surface.alpha <= 0.55f
                )
                assertTrue(
                    "$theme dark=$isDark variant alpha ${palette.surfaceVariant.alpha}",
                    palette.surfaceVariant.alpha <= 0.65f
                )
                assertTrue(
                    "$theme dark=$isDark primaryContainer alpha",
                    palette.primaryContainer.alpha <= 0.70f
                )
                assertTrue(
                    "$theme dark=$isDark secondaryContainer alpha",
                    palette.secondaryContainer.alpha <= 0.70f
                )
            }
        }
    }
}
