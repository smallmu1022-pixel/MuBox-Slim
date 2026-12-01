package com.mubox.app.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiquidGlassRefractionStructureTest {

    @Test
    fun tabTransitionsSlideWithoutPageOverlap() {
        val navigation = source("ui/navigation/AppNavigation.kt")
        val appNavigation = navigation.extractFunctionBody("AppNavigation")

        assertTrue(navigation.contains("const val NAV_ANIMATION_DURATION = 280"))
        assertFalse(navigation.contains("TAB_NAV_ANIMATION_DURATION"))
        assertFalse(navigation.contains("TAB_NAV_SLIDE_DISTANCE_DIVISOR"))
        assertFalse(appNavigation.contains("tabSlideSpec"))
        assertTrue(appNavigation.contains("animationSpec = slideSpec"))
        assertTrue(appNavigation.contains("initialOffsetX = { it / 8 }"))
        assertTrue(appNavigation.contains("initialOffsetX = { -it / 8 }"))
        assertTrue(appNavigation.contains("targetOffsetX = { -it / 8 }"))
        assertTrue(appNavigation.contains("targetOffsetX = { it / 8 }"))
        assertTrue(appNavigation.contains(") + fadeIn(animationSpec = fadeSpec)"))
        assertTrue(appNavigation.contains(") + fadeOut(animationSpec = fadeSpec)"))
        assertFalse(appNavigation.contains("EnterTransition.None"))
        assertFalse(appNavigation.contains("ExitTransition.None"))
    }

    private fun String.extractFunctionBody(functionName: String): String {
        val start = listOf(
            "fun Modifier.$functionName",
            "fun BoxScope.$functionName",
            "fun BackdropEffectScope.$functionName",
            "fun $functionName"
        ).map(::indexOf).firstOrNull { it >= 0 } ?: -1
        assertTrue("Missing function $functionName", start >= 0)
        val bodyStart = indexOf('{', start)
        assertTrue("Missing body for $functionName", bodyStart >= 0)

        var depth = 0
        for (index in bodyStart until length) {
            when (this[index]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return substring(start, index + 1)
                }
            }
        }
        throw AssertionError("Unclosed body for $functionName")
    }

    private fun source(path: String): String {
        return File("src/main/java/com/mubox/app/$path")
            .readText()
            .replace("\r\n", "\n")
    }
}
