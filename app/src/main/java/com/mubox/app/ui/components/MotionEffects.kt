package com.mubox.app.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit

/** Spring spec for card expand / selection rebound. Short, low overshoot, no idle cost. */
fun <T> motionSpring() = spring<T>(
    dampingRatio = Spring.DampingRatioMediumBouncy,
    stiffness = Spring.StiffnessMediumLow
)

/** Direction for rolling numbers: 1 = value grew (roll up), -1 = shrank, 0 = same. */
fun rollingDirection(previous: Long, current: Long): Int = when {
    current > previous -> 1
    current < previous -> -1
    else -> 0
}

/**
 * NumberFlow-style rolling text: when [value] changes the text slides
 * vertically (up when growing, down when shrinking) with a fade.
 * Only animates on change, so idle power cost is zero.
 */
@Composable
fun RollingNumberText(
    text: String,
    value: Long,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    color: Color = Color.Unspecified
) {
    AnimatedContent(
        targetState = text to value,
        transitionSpec = {
            val direction = rollingDirection(initialState.second, targetState.second)
            if (direction == 0) {
                fadeIn(tween(120)) togetherWith fadeOut(tween(120))
            } else {
                (slideInVertically(motionSpring()) { height -> direction * height } +
                    fadeIn(tween(150))) togetherWith
                    (slideOutVertically(motionSpring()) { height -> -direction * height } +
                        fadeOut(tween(150)))
            }
        },
        label = "rolling_number",
        modifier = modifier
    ) { (display, _) ->
        Text(text = display, fontSize = fontSize, fontWeight = fontWeight, color = color)
    }
}

/**
 * Press feedback: scale to 0.92 while pressed, spring back on release.
 * Attach the returned interaction source to the clickable/switch so the
 * press state is shared.
 */
@Composable
fun Modifier.pressScaleFeedback(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.92f
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = motionSpring(),
        label = "press_scale"
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

@Composable
fun rememberPressInteractionSource(): MutableInteractionSource =
    remember { MutableInteractionSource() }
