package com.mubox.app.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PopupSurfaceUnifyTest {

    @Test
    fun popupSurfaceUsesOneOpacityStandard() {
        val theme = source("ui/theme/LiquidGlassTheme.kt")
        assertTrue(theme.contains("fun popupSurfaceColor()"))
        assertTrue(theme.contains("alpha = if (isDark) 0.94f else 0.92f"))
        assertTrue(theme.contains("fun liquidGlassDialogContainerColor(): Color {\n    return popupSurfaceColor()"))
    }

    @Test
    fun menusAndDialogPanelsReferenceUnifiedSurface() {
        val menu = source("ui/theme/LiquidGlassMenuControls.kt")
        assertTrue(menu.contains("containerColor = popupSurfaceColor()"))
        assertFalse(menu.contains("containerColor = Color.Transparent"))

        val common = source("ui/components/CommonDialogs.kt")
        assertTrue(common.contains("background(popupSurfaceColor(), shape)"))
        assertFalse(common.contains("background(MaterialTheme.colorScheme.surface, shape)"))
    }

    private fun source(path: String): String {
        return File("src/main/java/com/mubox/app/$path").readText()
    }
}
