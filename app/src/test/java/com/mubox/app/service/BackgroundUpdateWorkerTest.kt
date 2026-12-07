package com.mubox.app.service

import com.mubox.app.service.BackgroundUpdatePolicy.RuleSetPhaseDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * item 4/6：后台任务合并 + 熄屏降频。
 * 纯决策函数直接断言；WorkManager 接线用源码断言（与同目录旧测试一致的风格）。
 */
class BackgroundUpdateWorkerTest {

    private val workerSource: String
        get() = File("src/main/java/com/mubox/app/service/BackgroundUpdateWorker.kt")
            .readText(Charsets.UTF_8)

    private fun decide(
        nowMs: Long,
        lastRunMs: Long,
        intervalMinutes: Int,
        screenOff: Boolean,
        largeDownloadAllowed: Boolean
    ): RuleSetPhaseDecision {
        return BackgroundUpdatePolicy.decideRuleSetPhase(
            nowMs = nowMs,
            lastRunMs = lastRunMs,
            intervalMinutes = intervalMinutes,
            screenOff = screenOff,
            largeDownloadAllowed = largeDownloadAllowed
        )
    }

    @Test
    fun normalizeIntervalMinutesKeepsDisabledValue() {
        assertEquals(0, BackgroundUpdatePolicy.normalizeIntervalMinutes(0))
        assertEquals(0, BackgroundUpdatePolicy.normalizeIntervalMinutes(-1))
    }

    @Test
    fun normalizeIntervalMinutesRaisesPositiveValuesBelowWorkManagerMinimum() {
        assertEquals(15, BackgroundUpdatePolicy.normalizeIntervalMinutes(1))
        assertEquals(15, BackgroundUpdatePolicy.normalizeIntervalMinutes(14))
    }

    @Test
    fun normalizeIntervalMinutesKeepsLegalValues() {
        assertEquals(15, BackgroundUpdatePolicy.normalizeIntervalMinutes(15))
        assertEquals(60, BackgroundUpdatePolicy.normalizeIntervalMinutes(60))
    }

    @Test
    fun mergedIntervalMinutesReturnsZeroWhenNothingEnabled() {
        assertEquals(0, BackgroundUpdatePolicy.mergedIntervalMinutes(emptyList(), 1440, false))
        assertEquals(0, BackgroundUpdatePolicy.mergedIntervalMinutes(emptyList(), 0, true))
        assertEquals(0, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(0), 0, false))
    }

    @Test
    fun mergedIntervalMinutesTakesStricterOfTwoSchedules() {
        // 订阅 60 分钟 + 规则集 1440 分钟 -> 合并窗口 60 分钟。
        assertEquals(60, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(60), 1440, true))
        assertEquals(1440, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(1440), 1440, true))
        assertEquals(30, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(30, 60), 1440, true))
        assertEquals(60, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(60), 1440, false))
        assertEquals(1440, BackgroundUpdatePolicy.mergedIntervalMinutes(emptyList(), 1440, true))
    }

    @Test
    fun mergedIntervalMinutesClampsBelowWorkManagerMinimum() {
        assertEquals(15, BackgroundUpdatePolicy.mergedIntervalMinutes(listOf(5), 10, true))
    }

    @Test
    fun subscriptionProfileDueReturnsFalseWhenIntervalDisabled() {
        assertFalse(BackgroundUpdatePolicy.isSubscriptionProfileDue(1_000_000L, 0L, 0))
        assertFalse(BackgroundUpdatePolicy.isSubscriptionProfileDue(1_000_000L, 999_000L, -5))
    }

    @Test
    fun subscriptionProfileDueWhenLastUpdatedUnknown() {
        // 未知按“包含”处理：不静默跳过更新。
        assertTrue(BackgroundUpdatePolicy.isSubscriptionProfileDue(1_000_000L, 0L, 60))
        assertTrue(BackgroundUpdatePolicy.isSubscriptionProfileDue(1_000_000L, -1L, 60))
    }

    @Test
    fun subscriptionProfileDueWhenClockMovedBackwards() {
        assertTrue(BackgroundUpdatePolicy.isSubscriptionProfileDue(1_000_000L, 2_000_000L, 60))
    }

    @Test
    fun subscriptionProfileDueOnlyAfterInterval() {
        val now = 10_000_000L
        assertFalse(
            BackgroundUpdatePolicy.isSubscriptionProfileDue(now, now - 59 * 60_000L, 60)
        )
        assertTrue(
            BackgroundUpdatePolicy.isSubscriptionProfileDue(now, now - 60 * 60_000L, 60)
        )
        assertTrue(
            BackgroundUpdatePolicy.isSubscriptionProfileDue(now, now - 61 * 60_000L, 60)
        )
    }

    @Test
    fun ruleSetPhaseSkipsWhenDisabledOrNotDue() {
        // now 须足够大：测试里要减去最多 2880 分钟，太小会变成负数时间戳。
        val now = 1_700_000_000_000L
        assertEquals(
            RuleSetPhaseDecision.SKIP,
            decide(now, now - 60_000L, 0, false, true)
        )
        assertEquals(
            RuleSetPhaseDecision.SKIP,
            decide(now, now - 60 * 60_000L, 1440, false, true)
        )
        assertEquals(
            RuleSetPhaseDecision.SKIP,
            decide(now, now - 1439 * 60_000L, 1440, false, true)
        )
    }

    @Test
    fun ruleSetPhaseFullRefreshWhenDueAndConditionsGood() {
        val now = 1_700_000_000_000L
        assertEquals(
            RuleSetPhaseDecision.FULL_REFRESH,
            decide(now, now - 1440 * 60_000L, 1440, false, true)
        )
    }

    @Test
    fun ruleSetPhaseCheapCheckWhenScreenOffOrMetered() {
        val now = 1_700_000_000_000L
        // 到期但熄屏：只做廉价检查。
        assertEquals(
            RuleSetPhaseDecision.CHEAP_CHECK,
            decide(now, now - 1440 * 60_000L, 1440, true, true)
        )
        // 到期但计量网络且未充电：只做廉价检查。
        assertEquals(
            RuleSetPhaseDecision.CHEAP_CHECK,
            decide(now, now - 1440 * 60_000L, 1440, false, false)
        )
    }

    @Test
    fun ruleSetPhaseFullRefreshWhenOverdueEvenIfScreenOffAndMetered() {
        val now = 1_700_000_000_000L
        // 超过 2 倍间隔：兜底全量，不让规则集无限期过期。
        assertEquals(
            RuleSetPhaseDecision.FULL_REFRESH,
            decide(now, now - 2880 * 60_000L, 1440, true, false)
        )
        // 未到 2 倍：仍按条件走廉价检查。
        assertEquals(
            RuleSetPhaseDecision.CHEAP_CHECK,
            decide(now, now - 2879 * 60_000L, 1440, true, false)
        )
    }

    @Test
    fun ruleSetPhaseTreatsUnknownLastRunAsDue() {
        val now = 10_000_000L
        assertEquals(
            RuleSetPhaseDecision.FULL_REFRESH,
            decide(now, 0L, 1440, false, true)
        )
        assertEquals(
            RuleSetPhaseDecision.CHEAP_CHECK,
            decide(now, 0L, 1440, true, true)
        )
    }

    @Test
    fun ruleSetPhaseTreatsClockSkewAsDue() {
        val now = 10_000_000L
        assertEquals(
            RuleSetPhaseDecision.FULL_REFRESH,
            decide(now, now + 60_000L, 1440, false, true)
        )
    }

    @Test
    fun jitteredBackoffDelayStaysWithinRange() {
        for (salt in -10..20) {
            val delay = BackgroundUpdatePolicy.jitteredBackoffDelayMinutes(10, salt)
            assertTrue(delay in 10..14)
        }
    }

    @Test
    fun jitteredBackoffDelayIsDeterministicForSameSalt() {
        assertEquals(
            BackgroundUpdatePolicy.jitteredBackoffDelayMinutes(10, 7),
            BackgroundUpdatePolicy.jitteredBackoffDelayMinutes(10, 7)
        )
    }

    @Test
    fun jitteredBackoffDelayVariesAcrossSalts() {
        // 不同 salt 错开退避，避免多个任务重试对齐唤醒。
        val delays = (0..4).map { BackgroundUpdatePolicy.jitteredBackoffDelayMinutes(10, it) }.toSet()
        assertEquals(setOf(10, 11, 12, 13, 14), delays)
    }

    @Test
    fun mergedWorkerCancelsLegacyWorksOnReschedule() {
        assertTrue(workerSource.contains("cancelLegacyWorks"))
        assertTrue(workerSource.contains("cancelUniqueWork(LEGACY_RULESET_WORK_NAME)"))
        assertTrue(workerSource.contains("cancelAllWorkByTag(LEGACY_SUBSCRIPTION_WORK_TAG)"))
        assertTrue(workerSource.contains("\"ruleset_global_auto_update\""))
        assertTrue(workerSource.contains("\"SubscriptionAutoUpdate\""))
    }

    @Test
    fun mergedWorkerRunsSubscriptionBeforeRuleSet() {
        val subscriptionPhase = workerSource.indexOf("Phase 1: subscription updates")
        val ruleSetPhase = workerSource.indexOf("Phase 2: rule set updates")
        assertTrue(subscriptionPhase >= 0)
        assertTrue(ruleSetPhase >= 0)
        assertTrue(subscriptionPhase < ruleSetPhase)
    }

    @Test
    fun mergedWorkerGatesLargeDownloadsOnWifiOrCharging() {
        assertTrue(workerSource.contains("NET_CAPABILITY_NOT_METERED"))
        assertTrue(workerSource.contains("isCharging"))
        assertTrue(workerSource.contains("isLargeDownloadAllowed"))
    }

    @Test
    fun mergedWorkerUsesJitteredBackoff() {
        assertTrue(workerSource.contains("setBackoffCriteria"))
        assertTrue(workerSource.contains("BackoffPolicy.LINEAR"))
        assertTrue(workerSource.contains("jitteredBackoffDelayMinutes"))
    }

    @Test
    fun mergedWorkerRequiresConnectedNetwork() {
        assertTrue(workerSource.contains("val constraints = Constraints.Builder()"))
        assertTrue(workerSource.contains(".setRequiredNetworkType(NetworkType.CONNECTED)"))
        assertTrue(workerSource.contains(".setConstraints(constraints)"))
    }

    @Test
    fun mergedWorkerStaysQuietWhenScreenOff() {
        assertTrue(workerSource.contains("isScreenOff"))
        assertTrue(workerSource.contains("if (!screenOff)"))
        assertTrue(workerSource.contains("Background update finished: screenOff="))
    }

    @Test
    fun mergedWorkerRecordsRuleSetUpdateTimestamp() {
        assertTrue(workerSource.contains("setLastBackgroundRuleSetUpdateMs"))
    }

    @Test
    fun legacyWorkersDelegateToMergedWorker() {
        val subscriptionSource =
            File("src/main/java/com/mubox/app/service/SubscriptionAutoUpdateWorker.kt")
                .readText(Charsets.UTF_8)
        val ruleSetSource =
            File("src/main/java/com/mubox/app/service/RuleSetAutoUpdateWorker.kt")
                .readText(Charsets.UTF_8)
        assertTrue(subscriptionSource.contains("BackgroundUpdateWorker.requestReschedule"))
        assertTrue(ruleSetSource.contains("BackgroundUpdateWorker.requestReschedule"))
        // 旧 Worker 不再自己入队周期任务。
        assertFalse(subscriptionSource.contains("enqueueUniquePeriodicWork"))
        assertFalse(ruleSetSource.contains("enqueueUniquePeriodicWork"))
    }

    @Test
    fun applicationReschedulesMergedWorkerOnStart() {
        val appSource = File("src/main/java/com/mubox/app/SingBoxApplication.kt")
            .readText(Charsets.UTF_8)
        assertTrue(appSource.contains("BackgroundUpdateWorker.rescheduleAll"))
        assertFalse(appSource.contains("SubscriptionAutoUpdateWorker.rescheduleAll"))
        assertFalse(appSource.contains("RuleSetAutoUpdateWorker.rescheduleAll"))
    }
}
