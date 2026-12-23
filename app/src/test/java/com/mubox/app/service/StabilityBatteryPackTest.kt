package com.mubox.app.service

import com.mubox.app.lifecycle.AppLifecycleObserver
import com.mubox.app.model.Outbound
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.DETOUR_AUTO_TEST_INTERVAL
import com.mubox.app.service.manager.BackgroundPowerManager
import com.mubox.app.service.manager.CommandManager
import com.mubox.app.service.network.ProxyTrafficSpeedTracker
import com.mubox.app.utils.perf.FD_FULL_SAMPLE_INTERVAL_MS
import com.mubox.app.utils.perf.FdPressureLevel
import com.mubox.app.utils.perf.shouldPersistFdFullSample
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** stability-battery-pack 五项判别逻辑单测。 */
class StabilityBatteryPackTest {

    // 1. 通知流量只算代理
    @Test
    fun proxySpeedIgnoresDirectOnlyTrafficAndDecaysToZero() {
        val tracker = ProxyTrafficSpeedTracker()
        // DIRECT/UNKNOWN delta 不进 tracker（调用方按 route 过滤）：速率恒 0。
        assertEquals(0L, tracker.snapshot(1_000L).downloadSpeed)
        assertEquals(0L, tracker.snapshot(2_000L).downloadSpeed)
        // PROXY delta 3000B / 1s。
        tracker.addProxyDelta(uploadDelta = 1_000L, downloadDelta = 3_000L)
        val active = tracker.snapshot(3_000L)
        assertEquals(1_000L, active.uploadSpeed)
        assertEquals(3_000L, active.downloadSpeed)
        // 无新事件：按实际 elapsed 差分衰减到 0。
        val idle = tracker.snapshot(4_000L)
        assertEquals(0L, idle.uploadSpeed)
        assertEquals(0L, idle.downloadSpeed)
        // reset 清零累计与基线。
        tracker.addProxyDelta(5_000L, 5_000L)
        tracker.reset()
        assertEquals(0L, tracker.snapshot(5_000L).downloadSpeed)
        assertEquals(0L, tracker.snapshot(6_000L).downloadSpeed)
    }

    @Test
    fun notificationSpeedWiringUsesProxyCallbackNotTotal() {
        val vpn = File(
            "src/main/java/com/mubox/app/service/vpn/SingBoxCommandRuntime.kt"
        ).readText()
        val totalBody = vpn.substringAfter("override fun onTrafficUpdate")
            .substringBefore("override fun onProxyTrafficUpdate")
        assertFalse(totalBody.contains("currentUploadSpeed ="))
        assertTrue(totalBody.contains("handleTrafficUpdateForAutoFailover"))
        val proxyBody = vpn.substringAfter("override fun onProxyTrafficUpdate")
            .substringBefore("override fun onControlChannelHealth")
        assertTrue(proxyBody.contains("currentUploadSpeed = snapshot.uploadSpeed"))

        val root = File(
            "src/main/java/com/mubox/app/service/root/RootTransparentForegroundService.kt"
        ).readText()
        assertTrue(root.contains("override fun onProxyTrafficUpdate"))
        assertFalse(root.contains("override fun onTrafficUpdate"))

        val proxyOnly = File(
            "src/main/java/com/mubox/app/service/proxy/ProxyHealthRuntime.kt"
        ).readText()
        assertTrue(proxyOnly.contains("proxyTrafficSpeedTracker.snapshot(nowMs)"))
        assertTrue(proxyOnly.contains("AppTrafficRoute.PROXY"))
    }

    // 2. detour 失败切换
    private fun chainConfig(detour: String): SingBoxConfig = SingBoxConfig(
        outbounds = listOf(
            Outbound(type = "selector", tag = "PROXY", outbounds = listOf("exit")),
            Outbound(type = "socks", tag = "exit", detour = detour),
            Outbound(
                type = "urltest",
                tag = "detour-auto-exit",
                outbounds = listOf("front-a", "front-b")
            ),
            Outbound(type = "vless", tag = "front-a"),
            Outbound(type = "vless", tag = "front-b"),
            Outbound(type = "vless", tag = "other-node")
        )
    )

    @Test
    fun detourFrontFailureIsMainPathWithSwitchPlan() {
        val config = chainConfig("detour-auto-exit")
        assertTrue(
            SingBoxService.shouldRecoverMainOutboundFailure("front-a", "exit", config)
        )
        assertTrue(
            SingBoxService.shouldRecoverMainOutboundFailure("detour-auto-exit", "exit", config)
        )
        assertFalse(
            SingBoxService.shouldRecoverMainOutboundFailure("other-node", "exit", config)
        )
        val plan = SingBoxService.resolveDetourSwitchPlan("front-a", "exit", config)
        assertEquals("detour-auto-exit", plan?.groupTag)
        assertEquals("exit", plan?.exitTag)
        assertEquals("front-b", plan?.targetTag())
        assertNull(SingBoxService.resolveDetourSwitchPlan("other-node", "exit", config))
        assertEquals("10m", DETOUR_AUTO_TEST_INTERVAL)
        // 组本身失败（前置域名解析超时）：当前前置是故障前置，
        // 目标必须排除当前成员真切换，不能选回自己。
        val groupPlan =
            SingBoxService.resolveDetourSwitchPlan("detour-auto-exit", "exit", config)
        assertTrue(groupPlan!!.isGroupFailure())
        assertEquals("front-b", groupPlan.targetTag(currentTag = "front-a"))
        assertEquals("front-a", groupPlan.targetTag(currentTag = "front-b"))
        assertFalse(plan!!.isGroupFailure())
    }

    @Test
    fun detourPlanFallsBackToConfigWhenCurrentSelectionStaleOrMissing() {
        val config = chainConfig("detour-auto-exit")
        // debug-588: GROUP 滞后/心跳重连清表后 current 为空或旧节点，
        // 组失败仍须从配置推出计划并真切换（排除当前前置）。
        val noCurrent = SingBoxService.resolveDetourSwitchPlan("detour-auto-exit", null, config)
        assertEquals("detour-auto-exit", noCurrent?.groupTag)
        assertEquals("front-b", noCurrent?.targetTag(currentTag = "front-a"))
        val stale = SingBoxService.resolveDetourSwitchPlan("detour-auto-exit", "other-node", config)
        assertEquals("exit", stale?.exitTag)
        val member = SingBoxService.resolveDetourSwitchPlan("front-a", null, config)
        assertEquals("front-b", member?.targetTag())
        assertNull(SingBoxService.resolveDetourSwitchPlan("other-node", null, config))
    }

    @Test
    fun nestedSelectorPlanSwitchesSelectorNotUrltest() {
        val base = chainConfig("detour-sel-exit")
        val config = base.copy(outbounds = base.outbounds.orEmpty() + Outbound(
            type = "selector", tag = "detour-sel-exit",
            outbounds = listOf("detour-auto-exit", "front-a", "front-b"),
            default = "detour-auto-exit"
        ))
        val plan = SingBoxService.resolveDetourSwitchPlan("detour-auto-exit", "exit", config)
        assertEquals("detour-sel-exit", plan?.groupTag)
        assertEquals("detour-auto-exit", plan?.autoTag)
        assertEquals("front-b", plan?.targetTag(currentTag = "front-a"))
        // 出口自身失败信号也须映射到前置计划（v1.4.2 双记形态）。
        val exitPlan = SingBoxService.resolveDetourSwitchPlan("exit", "exit", config)
        assertEquals("detour-sel-exit", exitPlan?.groupTag)
        assertTrue(exitPlan!!.isGroupFailure())
        assertEquals("front-b", exitPlan.targetTag(currentTag = "front-a"))
    }

    @Test
    fun singleDetourFailureIsMainPathWithoutSwitchPlan() {
        val config = chainConfig("front-a")
        assertTrue(
            SingBoxService.shouldRecoverMainOutboundFailure("front-a", "exit", config)
        )
        assertNull(SingBoxService.resolveDetourSwitchPlan("front-a", "exit", config))
    }

    @Test
    fun detourSwitchCooldownAccountingAndFailureRollback() {
        assertEquals(6_500L, SingBoxService.DETOUR_FRONT_SWITCH_CONFIRMATION_TIMEOUT_MS)
        assertEquals(0L, SingBoxService.detourSwitchCooldownRemainingMs(null, 1_000L))
        val reserved = SingBoxService.detourSwitchAttemptNextAllowedAtMs(1_000L)
        assertEquals(61_000L, reserved)
        assertEquals(
            30_000L,
            SingBoxService.detourSwitchCooldownRemainingMs(reserved, 31_000L)
        )
        assertEquals(0L, SingBoxService.detourSwitchCooldownRemainingMs(reserved, 61_000L))
        // 失败回滚：10s 后可重试，不等 60s 冷却/10m urltest。
        val rolledBack = SingBoxService.detourSwitchFailureNextAllowedAtMs(5_000L)
        assertEquals(15_000L, rolledBack)
        assertEquals(
            10_000L,
            SingBoxService.detourSwitchCooldownRemainingMs(rolledBack, 5_000L)
        )
        assertEquals(0L, SingBoxService.detourSwitchCooldownRemainingMs(rolledBack, 15_000L))
    }

    @Test
    fun detourSwitchUsesIndependentAccountingAndSplitSkipReasons() {
        val startup = File(
            "src/main/java/com/mubox/app/service/vpn/SingBoxStartupRuntime.kt"
        ).readText()
        val attempt = startup.substringAfter("internal fun SingBoxService.attemptDetourFrontSwitch(")
            .substringBefore("internal fun SingBoxService.handleResourceExhaustionSignal")
        assertTrue(attempt.contains("detourFrontSwitchNextAllowedAtMs"))
        assertFalse(attempt.contains("singleNodeRouteFailureNotificationTimes"))
        assertTrue(attempt.contains("reason=no_target"))
        assertTrue(attempt.contains("reason=cooldown remaining_ms="))
        assertTrue(attempt.contains("DETOUR_FRONT_SWITCH_CONFIRMATION_TIMEOUT_MS"))
        assertTrue(attempt.contains("error=\$errorField"))
        assertTrue(attempt.contains("plan.exitTag.ifBlank { plan.failedTag }"))
    }

    // 3. 省电进入兜底
    @Test
    fun powerSavingLevelCheckAndKillAlarmTrigger() {
        val minute = 60_000L
        assertFalse(
            BackgroundPowerManager.shouldEnterPowerSavingNow(15 * minute, minute, 10 * minute)
        )
        assertTrue(
            BackgroundPowerManager.shouldEnterPowerSavingNow(15 * minute, minute, 16 * minute)
        )
        assertFalse(
            BackgroundPowerManager.shouldEnterPowerSavingNow(Long.MAX_VALUE, minute, 999 * minute)
        )
        // 改阈值重排不重新计时：触发 = 后台起点 + 新阈值。
        assertEquals(31 * minute, AppLifecycleObserver.killAlarmTriggerAtMs(minute, 30 * minute))
    }

    @Test
    fun powerSavingAlarmArmedOnAwayAndCancelledOnCleanup() {
        val scheduled = mutableListOf<Pair<Long?, Long>>()
        val manager = BackgroundPowerManager(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        ) { triggerAt, generation -> scheduled.add(triggerAt to generation) }
        manager.init(
            object : BackgroundPowerManager.Callbacks {
                override fun suspendNonEssentialProcesses() = Unit
                override fun resumeNonEssentialProcesses() = Unit
            },
            thresholdMs = 5 * 60_000L
        )
        manager.initializeDeviceState(screenOn = false, appInForeground = false)
        assertTrue(scheduled.any { it.first != null })
        // 过期代次 alarm 不触发进入。
        manager.onPowerSavingAlarm(generation = -999L)
        assertFalse(manager.isPowerSaving)
        manager.cleanup()
        assertEquals(null, scheduled.last().first)
    }

    // 4. FD guard 降频
    @Test
    fun fdFullSampleSlowedAndPowerSavingStopsNormalCsvWrites() {
        assertEquals(5 * 60_000L, FD_FULL_SAMPLE_INTERVAL_MS)
        assertFalse(shouldPersistFdFullSample(FdPressureLevel.NORMAL, true, false))
        assertTrue(shouldPersistFdFullSample(FdPressureLevel.NORMAL, false, false))
        assertTrue(shouldPersistFdFullSample(FdPressureLevel.OBSERVE, true, false))
        assertTrue(shouldPersistFdFullSample(FdPressureLevel.NORMAL, true, true))
    }

    // 5. hot-swap 降频
    @Test
    fun hotSwapRetryBacksOffToFiveMinutesWithoutGivingUp() {
        assertEquals(500L, CommandManager.powerSavingRebuildRetryDelayMs(1))
        assertEquals(1_000L, CommandManager.powerSavingRebuildRetryDelayMs(2))
        assertEquals(5 * 60_000L, CommandManager.POWER_SAVING_REBUILD_RETRY_MAX_DELAY_MS)
        assertEquals(
            5 * 60_000L,
            CommandManager.powerSavingRebuildRetryDelayMs(100)
        )
        var previous = 0L
        for (attempt in 1..12) {
            val delay = CommandManager.powerSavingRebuildRetryDelayMs(attempt)
            assertTrue(delay >= previous)
            previous = delay
        }
    }
}
