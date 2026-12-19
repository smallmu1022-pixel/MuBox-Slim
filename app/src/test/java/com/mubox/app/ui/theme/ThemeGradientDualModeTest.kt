package com.mubox.app.ui.theme

import androidx.compose.ui.graphics.luminance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 主题背景渐变双模式：深/浅各一套色标，切换整套替换不混用。 */
class ThemeGradientDualModeTest {

    @Test
    fun darkModeUsesDarkGradientStops() {
        val colors = backgroundGradientColors(isDark = true)
        assertEquals(DarkBackgroundGradientColors, colors)
        assertEquals(3, colors.size)
        assertTrue(colors.all { it.luminance() < 0.5f })
    }

    @Test
    fun lightModeUsesLightGradientStops() {
        val colors = backgroundGradientColors(isDark = false)
        assertEquals(LightBackgroundGradientColors, colors)
        assertEquals(3, colors.size)
        assertTrue(colors.all { it.luminance() > 0.5f })
    }

    @Test
    fun dualModePalettesDoNotOverlap() {
        val dark = backgroundGradientColors(isDark = true).toSet()
        val light = backgroundGradientColors(isDark = false).toSet()
        assertTrue(dark.intersect(light).isEmpty())
    }
}
