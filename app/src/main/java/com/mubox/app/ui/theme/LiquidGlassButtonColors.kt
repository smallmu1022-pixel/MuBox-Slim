package com.mubox.app.ui.theme

import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

@Composable
fun liquidGlassButtonColors(
    defaultContainerColor: Color,
    defaultContentColor: Color,
    liquidContentColor: Color = MaterialTheme.colorScheme.primary
): ButtonColors {
    // Destructive confirm buttons pass the fixed Destructive red
    // with white text (3.8:1, and far worse as text on dark
    // gradients). Map that pair to the mode-aware error/onError
    // roles so the pairing passes in every theme and mode.
    val isDestructive = defaultContainerColor == Destructive || liquidContentColor == Destructive
    val containerColor = if (isDestructive) {
        MaterialTheme.colorScheme.error
    } else {
        defaultContainerColor
    }
    val contentColor = if (isDestructive) {
        MaterialTheme.colorScheme.onError
    } else {
        defaultContentColor
    }
    return if (isLiquidGlassTheme()) {
        ButtonDefaults.buttonColors(
            containerColor = Color.Transparent,
            contentColor = if (isDestructive) MaterialTheme.colorScheme.error else liquidContentColor,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.54f)
        )
    } else {
        ButtonDefaults.buttonColors(
            containerColor = containerColor,
            contentColor = contentColor
        )
    }
}

@Composable
fun liquidGlassOutlinedButtonColors(
    defaultContainerColor: Color,
    defaultContentColor: Color,
    liquidContentColor: Color = MaterialTheme.colorScheme.primary
): ButtonColors {
    // Outlined button text sits on the gradient/card/popup, so
    // hold it to the same text contrast target as body text.
    val contentColor = ensureTextContrast(
        (if (isLiquidGlassTheme()) liquidContentColor else defaultContentColor).copy(alpha = 1f),
        currentThemeTextBackgrounds(),
        lighten = currentThemeIsDark()
    )
    return if (isLiquidGlassTheme()) {
        ButtonDefaults.outlinedButtonColors(
            containerColor = Color.Transparent,
            contentColor = contentColor,
            disabledContainerColor = Color.Transparent,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.42f)
        )
    } else {
        ButtonDefaults.outlinedButtonColors(
            containerColor = defaultContainerColor,
            contentColor = contentColor
        )
    }
}
