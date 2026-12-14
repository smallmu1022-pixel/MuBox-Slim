package com.mubox.app.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class SelectAvailablePortTest {

    @Test
    fun firstFreePortInRangeWins() {
        val port = selectAvailablePort(
            startPort = 9090,
            isPortFree = { it == 9092 },
            ephemeralPort = { 40000 }
        )
        assertEquals(9092, port)
    }

    @Test
    fun allOccupiedFallsBackToEphemeralNotStartPort() {
        val port = selectAvailablePort(
            startPort = 9090,
            isPortFree = { false },
            ephemeralPort = { 40000 }
        )
        assertEquals(40000, port)
    }

    @Test
    fun invalidStartPortUsesEphemeral() {
        assertEquals(
            40000,
            selectAvailablePort(
                startPort = 70000,
                isPortFree = { true },
                ephemeralPort = { 40000 }
            )
        )
    }

    @Test
    fun noPortAtAllThrowsInsteadOfReturningOccupiedPort() {
        assertThrows(IllegalArgumentException::class.java) {
            selectAvailablePort(
                startPort = 9090,
                isPortFree = { false },
                ephemeralPort = { -1 }
            )
        }
    }
}
