package com.mubox.app.service.manager

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupManagerPortWaitTest {

    @Test
    fun portAlreadyFreeReturnsImmediately() = runBlocking {
        var delays = 0
        val available = StartupManager.awaitPortAvailable(
            port = 2080,
            isAvailable = { true },
            delayFn = { delays++ }
        )

        assertTrue(available)
        assertEquals(0, delays)
    }

    @Test
    fun occupiedThenReleasedSucceeds() = runBlocking {
        var checks = 0
        var waitedMs = 0L
        val available = StartupManager.awaitPortAvailable(
            port = 2080,
            timeoutMs = 5_000L,
            pollMs = 200L,
            isAvailable = { ++checks > 3 },
            delayFn = { waitedMs += it }
        )

        assertTrue(available)
        assertEquals(600L, waitedMs)
    }

    @Test
    fun persistentlyOccupiedTimesOut() = runBlocking {
        var waitedMs = 0L
        val available = StartupManager.awaitPortAvailable(
            port = 2080,
            timeoutMs = 5_000L,
            pollMs = 200L,
            isAvailable = { false },
            delayFn = { waitedMs += it }
        )

        assertFalse(available)
        assertEquals(5_000L, waitedMs)
    }

    @Test
    fun nonPositivePortIsAlwaysAvailable() = runBlocking {
        assertTrue(
            StartupManager.awaitPortAvailable(port = 0, isAvailable = { false })
        )
    }
}
