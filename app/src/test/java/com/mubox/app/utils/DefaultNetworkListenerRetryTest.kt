package com.mubox.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DefaultNetworkListenerRetryTest {

    @Test
    fun retryDelaysBackOffThenExhaust() {
        assertEquals(1_000L, networkListenerRetryDelayMs(0))
        assertEquals(2_000L, networkListenerRetryDelayMs(1))
        assertEquals(30_000L, networkListenerRetryDelayMs(5))
        assertNull(networkListenerRetryDelayMs(6))
        assertNull(networkListenerRetryDelayMs(-1))
    }
}
