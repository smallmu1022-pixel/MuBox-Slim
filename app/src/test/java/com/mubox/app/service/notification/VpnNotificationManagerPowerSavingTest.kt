package com.mubox.app.service.notification

import org.junit.Assert.assertEquals
import org.junit.Test

class VpnNotificationManagerPowerSavingTest {

    @Test
    fun notificationDebounceIs3sWhenScreenOnAnd10sWhenScreenOff() {
        assertEquals(3000L, VpnNotificationManager.updateDebounceMs(true))
        assertEquals(10_000L, VpnNotificationManager.updateDebounceMs(false))
    }
}
