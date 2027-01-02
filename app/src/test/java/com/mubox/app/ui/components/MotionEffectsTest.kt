package com.mubox.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MotionEffectsTest {

    @Test
    fun rollingDirectionGrowsShrinksSame() {
        assertEquals(1, rollingDirection(100, 200))
        assertEquals(-1, rollingDirection(200, 100))
        assertEquals(0, rollingDirection(100, 100))
    }

    @Test
    fun motionWiringPresent() {
        val root = File("src/main/java/com/mubox/app/ui")
        val motion = File(root, "components/MotionEffects.kt").readText()
        assertTrue(motion.contains("DampingRatioMediumBouncy"))
        assertTrue(motion.contains("RollingNumberText"))
        assertTrue(motion.contains("pressScaleFeedback"))
        assertTrue(
            File(root, "components/NodeCard.kt").readText().contains("motionSpring()")
        )
        assertTrue(
            File(root, "screens/ConnectionInfoComponents.kt").readText()
                .contains("RollingNumberText(")
        )
        assertTrue(
            File(root, "components/SettingItem.kt").readText()
                .contains("pressScaleFeedback(switchInteraction)")
        )
    }
}
