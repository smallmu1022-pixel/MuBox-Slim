package com.mubox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundRecoveryPolicyTest {

    private val threshold = 15 * 60 * 1000L
    private val now = 10_000_000L

    @Test
    fun probeRunsAfterLongBackground() {
        assertTrue(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = false,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeRunsWhenJustExitedPowerSavingEvenIfAwayShorter() {
        assertTrue(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = 60_000L,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = true,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeSkipsShortBackground() {
        assertFalse(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold - 1,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = false,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeSkipsUnknownAwayUnlessWasPowerSaving() {
        assertFalse(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = 0L,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = false,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeDebouncesSixtySeconds() {
        assertFalse(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold * 2,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = true,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = now - 59_999L,
                nowMs = now
            )
        )
        assertTrue(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold * 2,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = true,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = now - 60_000L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeSkipsWhenServiceNotRunningOrStarting() {
        assertFalse(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold * 2,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = true,
                serviceRunning = false,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = threshold * 2,
                powerSavingThresholdMs = threshold,
                wasPowerSaving = true,
                serviceRunning = true,
                serviceStarting = true,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun neverThresholdFallsBackToDefaultLongBackground() {
        assertEquals(
            ForegroundRecoveryPolicy.DEFAULT_LONG_BACKGROUND_MS,
            ForegroundRecoveryPolicy.effectiveLongBackgroundThresholdMs(Long.MAX_VALUE)
        )
        assertTrue(
            ForegroundRecoveryPolicy.shouldRunForegroundProbe(
                awayDurationMs = ForegroundRecoveryPolicy.DEFAULT_LONG_BACKGROUND_MS,
                powerSavingThresholdMs = Long.MAX_VALUE,
                wasPowerSaving = false,
                serviceRunning = true,
                serviceStarting = false,
                lastProbeAtMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun cooldownBypassOnlyForForegroundProbeFailure() {
        assertTrue(
            ForegroundRecoveryPolicy.shouldBypassDetourCooldown(
                foregroundRecovery = true,
                probeFailed = true
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldBypassDetourCooldown(
                foregroundRecovery = false,
                probeFailed = true
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldBypassDetourCooldown(
                foregroundRecovery = true,
                probeFailed = false
            )
        )
    }

    @Test
    fun staleCloseOnlyForForegroundProbeFailureWithSnapshot() {
        assertTrue(
            ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = true,
                probeFailed = true,
                staleConnectionCount = 3
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = false,
                probeFailed = true,
                staleConnectionCount = 3
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = true,
                probeFailed = false,
                staleConnectionCount = 3
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = true,
                probeFailed = true,
                staleConnectionCount = 0
            )
        )
    }

    @Test
    fun exitIpCacheUsableOnlySameNodeSameAnchor() {
        assertTrue(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = "86.53.180.55",
                cachedNodeKey = "node-1",
                cachedAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L
            )
        )
        // 换节点：旧出口不冒充
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = "86.53.180.55",
                cachedNodeKey = "node-1",
                cachedAnchorMs = 12345L,
                currentNodeKey = "node-2",
                currentAnchorMs = 12345L
            )
        )
        // 真断开重连锚点变：不用
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = "86.53.180.55",
                cachedNodeKey = "node-1",
                cachedAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 99999L
            )
        )
        // 未知键/锚点：不用
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = "86.53.180.55",
                cachedNodeKey = "",
                cachedAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = null,
                cachedNodeKey = "node-1",
                cachedAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = "86.53.180.55",
                cachedNodeKey = "node-1",
                cachedAnchorMs = 0L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L
            )
        )
    }

    @Test
    fun exitIpStaggerSkippedOnlyLongBackgroundOrColdStart() {
        assertTrue(ForegroundRecoveryPolicy.shouldSkipExitIpStagger(null, threshold))
        assertTrue(ForegroundRecoveryPolicy.shouldSkipExitIpStagger(threshold, threshold))
        assertFalse(ForegroundRecoveryPolicy.shouldSkipExitIpStagger(threshold - 1, threshold))
        assertFalse(ForegroundRecoveryPolicy.shouldSkipExitIpStagger(5_000L, threshold))
    }
}
