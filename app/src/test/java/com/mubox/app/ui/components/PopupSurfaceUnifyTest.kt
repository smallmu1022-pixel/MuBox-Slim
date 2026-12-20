package com.mubox.app.ui.components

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
        assertTrue(theme.contains("saturation * 1.6f"))
        assertTrue(theme.contains("rich.copy(alpha = if (isDark) 0.96f else 0.95f)"))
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

    private fun source(path: String): String {
        return File("src/main/java/com/mubox/app/$path").readText()
    }
}
