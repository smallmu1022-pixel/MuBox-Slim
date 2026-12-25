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
    @Test
    fun exitIpCacheFreshOnlyWithinWindow() {
        val fetched = now
        assertTrue(ForegroundRecoveryPolicy.isExitIpCacheFresh(fetched, fetched))
        assertTrue(
            ForegroundRecoveryPolicy.isExitIpCacheFresh(
                fetched,
                fetched + ForegroundRecoveryPolicy.EXIT_IP_CACHE_FRESH_MS
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpCacheFresh(
                fetched,
                fetched + ForegroundRecoveryPolicy.EXIT_IP_CACHE_FRESH_MS + 1
            )
        )
        // 旧缓存无时刻 / 时刻来自未来：不算新鲜，必须真拉核对
        assertFalse(ForegroundRecoveryPolicy.isExitIpCacheFresh(0L, now))
        assertFalse(ForegroundRecoveryPolicy.isExitIpCacheFresh(now + 1, now))
    }

    @Test
    fun probeShareWaitOnlySameKeyAndRecent() {
        assertTrue(
            ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                probeStartedAtMs = now,
                probeNodeKey = "node-1",
                probeAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L,
                nowMs = now + 1_000L
            )
        )
        // 换节点：不等旧探针
        assertFalse(
            ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                probeStartedAtMs = now,
                probeNodeKey = "node-1",
                probeAnchorMs = 12345L,
                currentNodeKey = "node-2",
                currentAnchorMs = 12345L,
                nowMs = now + 1_000L
            )
        )
        // 重连锚点变：不等
        assertFalse(
            ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                probeStartedAtMs = now,
                probeNodeKey = "node-1",
                probeAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 99999L,
                nowMs = now + 1_000L
            )
        )
        // 标记过期（探针进程死了没清）：不等
        assertFalse(
            ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                probeStartedAtMs = now,
                probeNodeKey = "node-1",
                probeAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L,
                nowMs = now +
                    ForegroundRecoveryPolicy.EXIT_IP_PROBE_SHARE_WAIT_MS + 1
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                probeStartedAtMs = 0L,
                probeNodeKey = "node-1",
                probeAnchorMs = 12345L,
                currentNodeKey = "node-1",
                currentAnchorMs = 12345L,
                nowMs = now
            )
        )
    }

    @Test
    fun probeShareReadyOnlyCacheWrittenAfterProbeStart() {
        assertTrue(
            ForegroundRecoveryPolicy.isExitIpProbeShareReady(now + 500L, now)
        )
        assertFalse(
            ForegroundRecoveryPolicy.isExitIpProbeShareReady(now - 1, now)
        )
        assertFalse(ForegroundRecoveryPolicy.isExitIpProbeShareReady(now, 0L))
    }

    @Test
    fun exitIpFetchGateCoalescesSameKeyConcurrentTriggers() {
        val gate = ExitIpFetchGate()
        val key = ExitIpFetchGate.Key(anchorMs = 12345L, nodeKey = "node-1")
        val first = gate.request(
            key, autoRetry = false,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        assertEquals(ExitIpFetchGate.Decision.START, first.decision)
        // 回前台补拉同键并发：合并共用，不取消重发
        val second = gate.request(
            key, autoRetry = true,
            keepCurrentOnFailure = true, foregroundReturn = true
        )
        assertEquals(ExitIpFetchGate.Decision.COALESCE, second.decision)
        assertEquals(first.generation, second.generation)
        // 合并语义取或：后到触发的重试/保留/前台标记不被吞
        val flags = gate.mergedFlags(first.generation)
        assertTrue(flags.current)
        assertTrue(flags.autoRetry)
        assertTrue(flags.keepCurrentOnFailure)
        assertTrue(flags.foregroundReturn)
        assertTrue(gate.finish(first.generation).current)
        assertFalse(gate.isInFlight(key))
    }

    @Test
    fun exitIpFetchGateNodeChangeDiscardsStaleResult() {
        val gate = ExitIpFetchGate()
        val oldKey = ExitIpFetchGate.Key(anchorMs = 12345L, nodeKey = "node-1")
        val newKey = ExitIpFetchGate.Key(anchorMs = 12345L, nodeKey = "node-2")
        val old = gate.request(
            oldKey, autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = true
        )
        val restarted = gate.request(
            newKey, autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = true
        )
        assertEquals(ExitIpFetchGate.Decision.RESTART, restarted.decision)
        assertTrue(restarted.generation > old.generation)
        // 旧节点结果迟到：丢弃，且不清新请求的在飞状态
        assertFalse(gate.finish(old.generation).current)
        assertFalse(gate.isCurrent(old.generation, oldKey))
        assertTrue(gate.isCurrent(restarted.generation, newKey))
        assertTrue(gate.finish(restarted.generation).current)
    }

    @Test
    fun exitIpFetchGateAnchorChangeAndInvalidateDiscard() {
        val gate = ExitIpFetchGate()
        val key = ExitIpFetchGate.Key(anchorMs = 12345L, nodeKey = "node-1")
        val first = gate.request(
            key, autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        // 真断开作废：迟到结果不写回
        gate.invalidate()
        assertFalse(gate.finish(first.generation).current)
        // 重连新锚点同节点：新一发，不与旧锚点合并
        val reconnected = gate.request(
            ExitIpFetchGate.Key(anchorMs = 99999L, nodeKey = "node-1"),
            autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        assertEquals(ExitIpFetchGate.Decision.START, reconnected.decision)
        assertTrue(gate.finish(reconnected.generation).current)
    }

    @Test
    fun exitIpFetchGateFailureAllowsRetryAndDoesNotPoison() {
        val gate = ExitIpFetchGate()
        val key = ExitIpFetchGate.Key(anchorMs = 12345L, nodeKey = "node-1")
        val failed = gate.request(
            key, autoRetry = true,
            keepCurrentOnFailure = true, foregroundReturn = true
        )
        // 失败结束同样清在飞：下一次同键触发重新发起而非永久合并
        assertTrue(gate.finish(failed.generation).current)
        val retry = gate.request(
            key, autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = true
        )
        assertEquals(ExitIpFetchGate.Decision.START, retry.decision)
        assertTrue(retry.generation > failed.generation)
        assertTrue(gate.finish(retry.generation).current)
        // 成功后手动再拉同样可发起
        val manual = gate.request(
            key, autoRetry = true,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        assertEquals(ExitIpFetchGate.Decision.START, manual.decision)
    }

    @Test
    fun exitIpFetchGateUnknownKeyNeverCoalesces() {
        val gate = ExitIpFetchGate()
        val unknown = ExitIpFetchGate.Key(anchorMs = 0L, nodeKey = "")
        val first = gate.request(
            unknown, autoRetry = false,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        val second = gate.request(
            unknown, autoRetry = false,
            keepCurrentOnFailure = false, foregroundReturn = false
        )
        // 键未知时不猜同键合并，宁可重发也不共用不明来源结果
        assertEquals(ExitIpFetchGate.Decision.RESTART, second.decision)
        assertFalse(gate.finish(first.generation).current)
    }
    @Test
    fun exitIpFetchYieldEarlierStarterDials() {
        // 主界面先拨、探针后到：探针让行等共享
        assertTrue(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = now,
                myStartedAtMs = now + 442L,
                otherIsProbe = false
            )
        )
        // 探针先拨、主界面后到：主界面让行
        assertTrue(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = now,
                myStartedAtMs = now + 442L,
                otherIsProbe = true
            )
        )
        // 同一毫秒：探针优先，主界面让行、探针不让，防互等
        assertTrue(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = now,
                myStartedAtMs = now,
                otherIsProbe = true
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = now,
                myStartedAtMs = now,
                otherIsProbe = false
            )
        )
        // 对方后启动：不让行，自己先拨对方等
        assertFalse(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = now + 442L,
                myStartedAtMs = now,
                otherIsProbe = true
            )
        )
        assertFalse(
            ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                otherStartedAtMs = 0L,
                myStartedAtMs = now,
                otherIsProbe = true
            )
        )
    }
}
