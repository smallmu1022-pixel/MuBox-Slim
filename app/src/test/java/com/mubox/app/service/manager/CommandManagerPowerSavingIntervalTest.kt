package com.mubox.app.service.manager

import org.junit.Assert.assertEquals
import org.junit.Test

class CommandManagerPowerSavingIntervalTest {

    @Test
    fun statusIntervalIs3sNormallyAnd10sWhenPowerSaving() {
        assertEquals(3_000_000_000L, CommandManager.statusIntervalNs(false))
        assertEquals(10_000_000_000L, CommandManager.statusIntervalNs(true))
    }

    @Test
    fun groupIntervalIs500msNormallyAnd5sWhenPowerSaving() {
        assertEquals(500_000_000L, CommandManager.groupStatusIntervalNs(false))
        assertEquals(5_000_000_000L, CommandManager.groupStatusIntervalNs(true))
    }

    @Test
    fun connectionsIntervalIs1sNormallyAnd10sWhenPowerSaving() {
        assertEquals(1_000_000_000L, CommandManager.connectionsIntervalNs(false))
        assertEquals(10_000_000_000L, CommandManager.connectionsIntervalNs(true))
    }
}
