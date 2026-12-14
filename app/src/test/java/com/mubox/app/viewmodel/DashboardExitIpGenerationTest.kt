package com.mubox.app.viewmodel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardExitIpGenerationTest {

    @Test
    fun latestFetchWhileConnectedApplies() {
        assertTrue(
            DashboardViewModel.shouldApplyExitIpResult(
                fetchGeneration = 3L,
                currentGeneration = 3L,
                connected = true
            )
        )
    }

    @Test
    fun staleFetchFromPreviousNodeIsDropped() {
        // 换节点后新拉取递增代次，旧节点拉取迟到完成不得写回。
        assertFalse(
            DashboardViewModel.shouldApplyExitIpResult(
                fetchGeneration = 2L,
                currentGeneration = 3L,
                connected = true
            )
        )
    }

    @Test
    fun resultAfterDisconnectIsDropped() {
        assertFalse(
            DashboardViewModel.shouldApplyExitIpResult(
                fetchGeneration = 3L,
                currentGeneration = 3L,
                connected = false
            )
        )
    }
}
