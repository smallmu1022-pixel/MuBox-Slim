package com.mubox.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PopupSurfaceUnifyTest {

    @Test
    fun popupSurfaceUsesOneOpacityStandard() {
        val theme = source("ui/theme/LiquidGlassTheme.kt")
        assertTrue(theme.contains("fun popupSurfaceBrush()"))
        assertTrue(theme.contains("backgroundGradientColors(theme, isDark)"))
        assertTrue(theme.contains("richPopupStop(stop, isDark, accent)"))
        // The rich-stop math moved into the shared richPopupStopColor
        // in Color.kt so contrast enforcement measures the exact
        // surface menus/dialogs draw; the theme must delegate to it
        // and must not carry a second copy of the opacity standard.
        assertTrue(theme.contains("richPopupStopColor(stop, isDark, accent)"))
        assertFalse(theme.contains("rich.copy(alpha"))
        assertFalse(theme.contains("saturation * 1.6f"))
        assertFalse(theme.contains("saturation * 1.8f"))

        val color = source("ui/theme/Color.kt")
        assertTrue(
            color.contains(
                "internal fun richPopupStopColor(stop: Color, isDark: Boolean, accent: Color): Color {"
            )
        )
        // Neutral frosted standard: no hue/saturation boost (the
        // old rainbow menu gradient), 96% dark / 95% light opacity.
        assertFalse(color.contains("saturation * 1.8f"))
        assertFalse(color.contains("saturation * 1.6f"))
        assertTrue(color.contains("Neutral frosted glass"))
        assertTrue(color.contains("rich.copy(alpha = if (isDark) 0.96f else 0.95f)"))
        // Exactly one definition of the standard across both files:
        // a second copy anywhere breaks the single-standard rule.
        assertEquals(
            1,
            occurrences(theme + color, "rich.copy(alpha = if (isDark) 0.96f else 0.95f)")
        )
        assertEquals(0, occurrences(theme + color, "saturation * 1.6f"))
        assertEquals(0, occurrences(theme + color, "saturation * 1.8f"))
        // Contrast backgrounds must read the same shared stop, not a
        // re-derived approximation of the popup surface.
        assertTrue(color.contains("richPopupStopColor(stop, isDark, accent).compositedOver(stop)"))
        // AlertDialog containers stay transparent; the brush comes
        // from liquidGlassDialogPanel so there is no second layer.
        assertTrue(
            theme.contains(
                "fun liquidGlassDialogContainerColor(): Color {\n    return Color.Transparent"
            )
        )
        assertTrue(theme.contains(".popupSurfaceBackground(shape)"))
    }

    @Test
    fun menusAndDialogPanelsReferenceUnifiedSurface() {
        val menu = source("ui/theme/LiquidGlassMenuControls.kt")
        assertTrue(menu.contains(".popupSurfaceBackground(menuShape)"))
        assertTrue(menu.contains("containerColor = Color.Transparent"))
        assertFalse(menu.contains("containerColor = popupSurfaceColor()"))

        val common = source("ui/components/CommonDialogs.kt")
        assertTrue(common.contains("liquidGlassDialogPanel(shape = shape"))
        assertFalse(common.contains("background(popupSurfaceColor(), shape)"))
        assertFalse(common.contains("background(MaterialTheme.colorScheme.surface, shape)"))
    }

    private fun occurrences(text: String, needle: String): Int =
        text.split(needle).size - 1

    private fun source(path: String): String {
        return File("src/main/java/com/mubox/app/$path").readText()
    }
}
