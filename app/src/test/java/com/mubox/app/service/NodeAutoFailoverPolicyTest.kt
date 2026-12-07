package com.mubox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NodeAutoFailoverPolicyTest {

    private fun validTriggerContext(): NodeAutoFailoverPolicy.TriggerContext {
        return NodeAutoFailoverPolicy.TriggerContext(
            isVpnRunning = true,
            isManuallyStopped = false,
            isAutoFailoverInFlight = false,
            inStartupGracePeriod = false,
            inNetworkChangeGracePeriod = false,
            isProxyIdle = false,
            lastMeaningfulTrafficAtMs = 99_500L,
            nowAtMs = 100_000L,
            lastAutoFailoverAtMs = 0L,
            budgetWindowStartAtMs = 0L,
            budgetCount = 0,
            isAutoSelectionEnabled = true
        )
    }

    @Test
    fun shouldNotStartProbeWithoutRecentTraffic() {
        val context = NodeAutoFailoverPolicy.TriggerContext(
            isVpnRunning = true,
            isManuallyStopped = false,
            isAutoFailoverInFlight = false,
            inStartupGracePeriod = false,
            inNetworkChangeGracePeriod = false,
            isProxyIdle = false,
            lastMeaningfulTrafficAtMs = 10_000L,
            nowAtMs = 60_001L,
            lastAutoFailoverAtMs = 0L,
            budgetWindowStartAtMs = 0L,
            budgetCount = 0,
            isAutoSelectionEnabled = true
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context))
    }

    @Test
    fun shouldNotStartProbeDuringCooldown() {
        val context = NodeAutoFailoverPolicy.TriggerContext(
            isVpnRunning = true,
            isManuallyStopped = false,
            isAutoFailoverInFlight = false,
            inStartupGracePeriod = false,
            inNetworkChangeGracePeriod = false,
            isProxyIdle = false,
            lastMeaningfulTrafficAtMs = 95_000L,
            nowAtMs = 100_000L,
            lastAutoFailoverAtMs = 50_001L,
            budgetWindowStartAtMs = 0L,
            budgetCount = 0,
            isAutoSelectionEnabled = true
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context))
    }

    @Test
    fun shouldNotStartProbeWhenBudgetIsExhausted() {
        val context = NodeAutoFailoverPolicy.TriggerContext(
            isVpnRunning = true,
            isManuallyStopped = false,
            isAutoFailoverInFlight = false,
            inStartupGracePeriod = false,
            inNetworkChangeGracePeriod = false,
            isProxyIdle = false,
            lastMeaningfulTrafficAtMs = 99_000L,
            nowAtMs = 100_000L,
            lastAutoFailoverAtMs = 0L,
            budgetWindowStartAtMs = 95_000L,
            budgetCount = NodeAutoFailoverPolicy.AUTO_FAILOVER_BUDGET_MAX_COUNT,
            isAutoSelectionEnabled = true
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context))
    }

    @Test
    fun shouldStartProbeWhenAllGuardsPass() {
        val context = NodeAutoFailoverPolicy.TriggerContext(
            isVpnRunning = true,
            isManuallyStopped = false,
            isAutoFailoverInFlight = false,
            inStartupGracePeriod = false,
            inNetworkChangeGracePeriod = false,
            isProxyIdle = false,
            lastMeaningfulTrafficAtMs = 99_500L,
            nowAtMs = 100_000L,
            lastAutoFailoverAtMs = 0L,
            budgetWindowStartAtMs = 0L,
            budgetCount = 0,
            isAutoSelectionEnabled = true
        )

        assertTrue(NodeAutoFailoverPolicy.shouldStartProbe(context))
    }

    @Test
    fun shouldNotStartProbeWhenAutoSelectionIsDisabled() {
        val context = validTriggerContext().copy(isAutoSelectionEnabled = false)

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "dns_remote_timeout"))
    }

    @Test
    fun shouldNotStartProbeDuringResourceFailure() {
        val context = validTriggerContext().copy(hasResourceFailure = true)

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context))
    }

    @Test
    fun evaluateProbeMarksCurrentNodeHealthyWhenDelayExists() {
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 120, "node-b" to 90)
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_HEALTHY, evaluation.outcome)
        assertEquals("node-a", evaluation.currentTag)
        assertEquals(120, evaluation.currentDelayMs)
        assertNull(evaluation.alternativeTag)
    }

    @Test
    fun evaluateProbeIgnoresOfflineDelayWhenCurrentMarkedFailedByLiveSignal() {
        // 远程 DNS 已超时：即使离线测速仍有 60ms，也必须切走
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 60, "node-b" to 95, "node-c" to 140),
            treatCurrentAsFailed = true
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
        assertEquals("node-b", evaluation.alternativeTag)
        assertEquals(95, evaluation.alternativeDelayMs)
        assertEquals(60, evaluation.currentDelayMs)
    }

    @Test
    fun evaluateProbePicksBestHealthyAlternativeWhenCurrentNodeFails() {
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 95, "node-c" to 140)
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
        assertEquals("node-b", evaluation.alternativeTag)
        assertEquals(95, evaluation.alternativeDelayMs)
    }

    @Test
    fun evaluateProbeTreatsAllFailingCandidatesAsNetworkFailure() {
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 0)
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.NETWORK_FAILURE, evaluation.outcome)
        assertNull(evaluation.alternativeTag)
    }

    @Test
    fun evaluateProbeSkipsQuarantinedAlternative() {
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 80, "node-c" to 95),
            quarantinedTags = setOf("node-b")
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
        assertEquals("node-c", evaluation.alternativeTag)
    }

    @Test
    fun registerFailoverAttemptResetsExpiredBudgetWindow() {
        val state = NodeAutoFailoverPolicy.registerFailoverAttempt(
            windowStartAtMs = 1_000L,
            count = 3,
            nowAtMs = 700_001L,
            budgetWindowMs = 60_000L
        )

        assertEquals(700_001L, state.windowStartAtMs)
        assertEquals(1, state.count)
    }

    @Test
    fun quarantineCodecRoundTripsAndDropsInvalidEntries() {
        val encoded = NodeAutoFailoverPolicy.encodeQuarantine(
            listOf(
                NodeAutoFailoverPolicy.QuarantinedNode("node-a", 123L),
                NodeAutoFailoverPolicy.QuarantinedNode("node-b", 456L)
            )
        )

        val decoded = NodeAutoFailoverPolicy.decodeQuarantine("$encoded;broken-entry;node-c|bad")

        assertEquals(2, decoded.size)
        assertEquals("node-a", decoded[0].tag)
        assertEquals(123L, decoded[0].expiresAtMs)
        assertEquals("node-b", decoded[1].tag)
        assertEquals(456L, decoded[1].expiresAtMs)
    }

    @Test
    fun cleanupExpiredQuarantineRemovesExpiredAndDuplicateNormalizedTags() {
        val cleaned = NodeAutoFailoverPolicy.cleanupExpiredQuarantine(
            records = listOf(
                NodeAutoFailoverPolicy.QuarantinedNode(" node-a ", 200L),
                NodeAutoFailoverPolicy.QuarantinedNode("node-a", 300L),
                NodeAutoFailoverPolicy.QuarantinedNode("node-b", 50L)
            ),
            nowAtMs = 100L
        )

        assertEquals(1, cleaned.size)
        assertEquals("node-a", cleaned.first().tag)
        assertEquals(300L, cleaned.first().expiresAtMs)
    }

    @Test
    fun dnsFastFailoverRespectsShortCooldownButHonorsBudget() {
        // 上次切换 20s 前：已过 15s 快路径冷却，可以探测；预算未满
        val context = validTriggerContext().copy(
            lastAutoFailoverAtMs = 80_000L,
            nowAtMs = 100_000L,
            budgetWindowStartAtMs = 90_000L,
            budgetCount = 1
        )

        assertTrue(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "dns_remote_timeout"))
    }

    @Test
    fun dnsFastFailoverBlockedWithinShortCooldown() {
        // 上次切换 10s 前：仍在 15s 快路径冷却内，两种快路径触发都不得探测
        val context = validTriggerContext().copy(
            lastAutoFailoverAtMs = 90_000L,
            nowAtMs = 100_000L,
            budgetWindowStartAtMs = 90_000L,
            budgetCount = 1
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "dns_remote_timeout"))
        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "active_probe_failed:node-a"))
    }

    @Test
    fun fastPathAllowedAfterShortCooldown() {
        // 上次切换 16s 前：已过 15s 快路径冷却，可以探测
        val context = validTriggerContext().copy(
            lastAutoFailoverAtMs = 84_000L,
            nowAtMs = 100_000L
        )

        assertTrue(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "dns_remote_timeout"))
    }

    @Test
    fun nonFastPathStillUsesFullSixtySecondCooldown() {
        // 上次切换 20s 前：普通触发仍在完整 60s 冷却内
        val context = validTriggerContext().copy(
            lastAutoFailoverAtMs = 80_000L,
            nowAtMs = 100_000L
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context))
        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "traffic_stall:3"))
    }

    @Test
    fun singleFailureScoresButDoesNotSwitch() {
        val score = NodeAutoFailoverPolicy.recordFailure(
            NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a"),
            nowMs = 1_000L
        )

        assertEquals(1, score.consecutiveFailures)
        assertTrue(NodeAutoFailoverPolicy.isTransientJitter(score))
        assertFalse(NodeAutoFailoverPolicy.isNodeUnavailable(score))

        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 95),
            currentScore = score
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.PREFER_RECONNECT_CURRENT, evaluation.outcome)
        assertEquals("node-b", evaluation.alternativeTag)
        assertEquals(95, evaluation.alternativeDelayMs)
    }

    @Test
    fun twoConsecutiveFailuresStillPreferReconnect() {
        var score = NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a")
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 1_000L)
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 2_000L)

        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 95),
            currentScore = score
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.PREFER_RECONNECT_CURRENT, evaluation.outcome)
    }

    @Test
    fun threeConsecutiveFailuresMarkNodeUnavailableAndSwitch() {
        var score = NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a")
        repeat(3) { score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 1_000L + it) }

        assertTrue(NodeAutoFailoverPolicy.isNodeUnavailable(score))
        assertFalse(NodeAutoFailoverPolicy.isTransientJitter(score))

        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 95),
            currentScore = score
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
        assertEquals("node-b", evaluation.alternativeTag)
    }

    @Test
    fun transientFailureStaysWhenAlternativeGainWithinHysteresisMargin() {
        var score = NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a")
        score = NodeAutoFailoverPolicy.recordSuccess(score, nowMs = 1_000L, latencyMs = 120)
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 2_000L)

        assertEquals(120, score.lastLatencyMs)

        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 90),
            currentScore = score
        )

        // 备用只快 30ms，没超过 50ms 迟滞：留当前节点
        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.PREFER_RECONNECT_CURRENT, evaluation.outcome)
    }

    @Test
    fun transientFailureSwitchesWhenAlternativeDecisivelyBetter() {
        var score = NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a")
        score = NodeAutoFailoverPolicy.recordSuccess(score, nowMs = 1_000L, latencyMs = 120)
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 2_000L)

        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 60),
            currentScore = score
        )

        // 备用快 60ms，超过 50ms 迟滞：值得切
        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
        assertEquals("node-b", evaluation.alternativeTag)
    }

    @Test
    fun successfulProbeResetsConsecutiveFailuresAndTracksJitter() {
        var score = NodeAutoFailoverPolicy.NodeFailureScore(tag = "node-a")
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 1_000L)
        score = NodeAutoFailoverPolicy.recordFailure(score, nowMs = 2_000L)
        assertEquals(2, score.consecutiveFailures)

        score = NodeAutoFailoverPolicy.recordSuccess(score, nowMs = 3_000L, latencyMs = 100)
        assertEquals(0, score.consecutiveFailures)
        assertEquals(100, score.lastLatencyMs)
        assertNull(score.lastJitterMs)

        score = NodeAutoFailoverPolicy.recordSuccess(score, nowMs = 4_000L, latencyMs = 130)
        assertEquals(0, score.consecutiveFailures)
        assertEquals(130, score.lastLatencyMs)
        assertEquals(30, score.lastJitterMs)
    }

    @Test
    fun isSwitchWorthwhileRespectsHysteresisMargin() {
        // 快 50ms 整：没超过迟滞，不值得切
        assertFalse(NodeAutoFailoverPolicy.isSwitchWorthwhile(currentDelayMs = 100, alternativeDelayMs = 50))
        // 快 51ms：超过迟滞，值得切
        assertTrue(NodeAutoFailoverPolicy.isSwitchWorthwhile(currentDelayMs = 100, alternativeDelayMs = 49))
        // 当前测不到：无法比较，不拦切换
        assertTrue(NodeAutoFailoverPolicy.isSwitchWorthwhile(currentDelayMs = null, alternativeDelayMs = 50))
    }

    @Test
    fun nodeFailureScorerKeepsPerNodeScoresAndClears() {
        val scorer = NodeAutoFailoverPolicy.NodeFailureScorer()

        assertNull(scorer.scoreFor("node-a"))
        scorer.recordFailure("node-a", nowMs = 1_000L)
        scorer.recordFailure("node-a", nowMs = 2_000L)
        assertEquals(2, scorer.scoreFor("node-a")?.consecutiveFailures)
        assertEquals(2, scorer.scoreFor(" NODE-A ")?.consecutiveFailures)
        assertNull(scorer.scoreFor("node-b"))

        scorer.clear()
        assertNull(scorer.scoreFor("node-a"))
    }

    @Test
    fun noScoreKeepsExistingSwitchBehavior() {
        val evaluation = NodeAutoFailoverPolicy.evaluateProbe(
            currentTag = "node-a",
            urlTestResults = mapOf("node-a" to 0, "node-b" to 95),
            currentScore = null
        )

        assertEquals(NodeAutoFailoverPolicy.ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE, evaluation.outcome)
    }

    @Test
    fun dnsFastFailoverStillHonorsBudget() {
        val context = validTriggerContext().copy(
            budgetWindowStartAtMs = 90_000L,
            budgetCount = NodeAutoFailoverPolicy.AUTO_FAILOVER_BUDGET_MAX_COUNT
        )

        assertFalse(NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = "dns_remote_timeout"))
    }
}
