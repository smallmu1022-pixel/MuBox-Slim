package com.mubox.app.ui.components

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LiquidGlassReactBitsSurfaceTest {

    @Test
    fun liquidGlassUsesNeutralCrystalOptics() {
        val themeSource = liquidGlassThemeSource()

        val crystalBody = themeSource.extractFunctionBody("liquidGlassCrystalSurface")
        assertTrue(themeSource.contains(".liquidGlassCrystalSurface("))
        assertTrue(crystalBody.contains("BlendMode.Screen"))
        assertTrue(crystalBody.contains("causticBrush"))
        assertTrue(crystalBody.contains("innerRimBrush"))
        assertFalse(crystalBody.contains("coolRefraction"))
        assertFalse(crystalBody.contains("warmRefraction"))
        assertFalse(crystalBody.contains("0xFF66D9FF"))
        assertFalse(crystalBody.contains("0xFFFF8BCB"))
        assertFalse(themeSource.contains("Primary.copy("))
    }

    @Test
    fun liquidGlassPanelDoesNotUseApi33OnlyShaders() {
        val source = liquidGlassThemeSource()

        listOf(
            "RuntimeShader(",
            "ShaderBrush(",
            "REACT_BITS_GLASS_SURFACE_SHADER",
            "ReactBitsGlassSurfaceSpec",
            "reactBitsGlassSurface",
            "drawReactBits"
        ).forEach { token ->
            assertFalse(source.contains(token))
        }
    }

    @Test
    fun selectedNeutralTintDoesNotUseSeparateInteriorOverlay() {
        val source = liquidGlassThemeSource()
        val panelBody = source.extractFunctionBody("liquidGlassPanel")

        assertFalse(panelBody.contains(".liquidGlassSelectedSyncTint("))
        assertFalse(source.contains("private fun Modifier.liquidGlassSelectedSyncTint("))
        assertFalse(source.contains("liquidGlassSelectedSyncTintBrush("))
    }

    @Test
    fun liquidGlassPanelBrushDoesNotKeepDeletedShaderVersionBranches() {
        val source = liquidGlassThemeSource()
        val brushBody = source.extractFunctionBody("liquidGlassPanelBrush")

        assertFalse(brushBody.contains("useShaderSurface"))
        assertFalse(brushBody.contains("Build.VERSION_CODES.TIRAMISU"))
    }

    @Test
    fun liquidGlassPanelDoesNotDrawReloadVisibleInteriorShadow() {
        val source = liquidGlassThemeSource()

        listOf(
            "bottomShadeAlpha",
            "drawReactBitsBottomShade",
            "Color.Black.copy(alpha = bottomShadeAlpha)",
            "lowerStart = size.height * 0.56f"
        ).forEach { token ->
            assertFalse(source.contains(token))
        }
    }

    @Test
    fun mainActivityCollectsSettingsWithoutReadingStateFlowValueInComposition() {
        val source = File("src/main/java/com/mubox/app/MainActivity.kt")
            .readText()
            .replace("\r\n", "\n")

        assertTrue(source.contains("settings.collectAsStateWithLifecycle()"))
        assertFalse(source.contains("initialValue = settingsRepository.settings.value"))
    }

    private fun String.extractFunctionBody(functionName: String): String {
        val start = listOf(
            "fun Modifier.$functionName",
            "fun BoxScope.$functionName",
            "fun $functionName"
        )
            .map(::indexOf)
            .firstOrNull { it >= 0 } ?: -1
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

    private fun liquidGlassThemeSource(): String {
        return File("src/main/java/com/mubox/app/ui/theme/LiquidGlassTheme.kt")
            .readText()
            .replace("\r\n", "\n")
    }
}
