package com.mubox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class BackgroundProbePolicyTest {

    private val now = 10_000_000L
    private val interval = BackgroundProbePolicy.PROBE_INTERVAL_MS

    private fun shouldRun(
        serviceRunning: Boolean = true,
        serviceStarting: Boolean = false,
        stopping: Boolean = false,
        manuallyStopped: Boolean = false,
        powerSaving: Boolean = false,
        appInForeground: Boolean = false,
        lastProbeAtMs: Long = now - interval,
        nowMs: Long = now
    ): Boolean = BackgroundProbePolicy.shouldRunBackgroundProbe(
        serviceRunning = serviceRunning,
        serviceStarting = serviceStarting,
        stopping = stopping,
        manuallyStopped = manuallyStopped,
        powerSaving = powerSaving,
        appInForeground = appInForeground,
        lastProbeAtMs = lastProbeAtMs,
        nowMs = nowMs
    )

    @Test
    fun intervalIsSixtySecondsNormalAnd120PowerSaving() {
        // 硬目标：打开别的软件立马能上网，5 分钟间隔太慢。
        assertEquals(60_000L, interval)
        assertEquals(120_000L, BackgroundProbePolicy.POWER_SAVING_PROBE_INTERVAL_MS)
        assertEquals(60_000L, BackgroundProbePolicy.probeIntervalMs(false))
        assertEquals(120_000L, BackgroundProbePolicy.probeIntervalMs(true))
    }

    @Test
    fun probeRunsWhenIntervalElapsedInBackground() {
        assertTrue(shouldRun())
    }

    @Test
    fun powerSavingDoesNotPauseProbe() {
        // 刘日志场景：was_power_saving=true 时探活必须照跑。
        assertTrue(shouldRun(powerSaving = true, appInForeground = false))
    }

    @Test
    fun foregroundStateDoesNotGateProbe() {
        assertTrue(shouldRun(appInForeground = true))
        assertTrue(shouldRun(appInForeground = false))
    }

    @Test
    fun probeWaitsForInterval() {
        assertFalse(shouldRun(lastProbeAtMs = now - interval + 1))
        assertTrue(shouldRun(lastProbeAtMs = now - interval))
    }

    @Test
    fun probeSkipsWhenServiceNotRunnable() {
        assertFalse(shouldRun(serviceRunning = false))
        assertFalse(shouldRun(serviceStarting = true))
        assertFalse(shouldRun(stopping = true))
        assertFalse(shouldRun(manuallyStopped = true))
    }

    @Test
    fun unknownLastProbeCountsAsDue() {
        assertTrue(shouldRun(lastProbeAtMs = 0L))
    }

    @Test
    fun nextProbeDelayCountsDownToZero() {
        assertEquals(
            interval - 20_000L,
            BackgroundProbePolicy.nextProbeDelayMs(now - 20_000L, now)
        )
        assertEquals(0L, BackgroundProbePolicy.nextProbeDelayMs(now - interval, now))
        assertEquals(0L, BackgroundProbePolicy.nextProbeDelayMs(0L, now))
    }

    @Test
    fun alarmProbeDueWithinEarlyTolerance() {
        assertTrue(
            BackgroundProbePolicy.isAlarmProbeDue(
                lastProbeAtMs = now - interval +
                    BackgroundProbePolicy.ALARM_EARLY_TOLERANCE_MS,
                nowMs = now
            )
        )
        // 边界前 1ms 未到期：已过 interval - tolerance - 1。
        assertFalse(
            BackgroundProbePolicy.isAlarmProbeDue(
                lastProbeAtMs = now - interval +
                    BackgroundProbePolicy.ALARM_EARLY_TOLERANCE_MS + 1,
                nowMs = now
            )
        )
    }

    private fun trafficTrigger(
        hasTrafficDelta: Boolean = true,
        serviceRunning: Boolean = true,
        lastMeaningfulTrafficAtMs: Long = now - 120_000L,
        lastProbeAtMs: Long = now - 45_000L,
        nowMs: Long = now
    ): Boolean = BackgroundProbePolicy.shouldTriggerTrafficProbe(
        hasTrafficDelta = hasTrafficDelta,
        serviceRunning = serviceRunning,
        serviceStarting = false,
        stopping = false,
        manuallyStopped = false,
        lastMeaningfulTrafficAtMs = lastMeaningfulTrafficAtMs,
        lastProbeAtMs = lastProbeAtMs,
        nowMs = nowMs
    )

    @Test
    fun trafficAfterLongIdleTriggersImmediateProbe() {
        // 深睡醒来打开别的软件：空闲 2 分钟后流量再现，立即探。
        assertTrue(trafficTrigger())
        // 连接后一直没流量（未知上次有意义流量）同样触发。
        assertTrue(trafficTrigger(lastMeaningfulTrafficAtMs = 0L))
    }

    @Test
    fun continuousTrafficDoesNotTriggerProbe() {
        // 正在刷流量时链路被真实流量验证，不白探耗电。
        assertFalse(trafficTrigger(lastMeaningfulTrafficAtMs = now - 10_000L))
        assertFalse(
            trafficTrigger(
                lastMeaningfulTrafficAtMs =
                    now - BackgroundProbePolicy.TRAFFIC_PROBE_MIN_IDLE_MS + 1
            )
        )
        assertTrue(
            trafficTrigger(
                lastMeaningfulTrafficAtMs =
                    now - BackgroundProbePolicy.TRAFFIC_PROBE_MIN_IDLE_MS
            )
        )
    }

    @Test
    fun trafficProbeDebouncedByProbeAge() {
        assertFalse(trafficTrigger(lastProbeAtMs = now - 10_000L))
        assertTrue(
            trafficTrigger(
                lastProbeAtMs =
                    now - BackgroundProbePolicy.TRAFFIC_PROBE_MIN_PROBE_AGE_MS
            )
        )
        assertFalse(trafficTrigger(lastProbeAtMs = 0L))
        assertFalse(trafficTrigger(hasTrafficDelta = false))
        assertFalse(trafficTrigger(serviceRunning = false))
    }

    private fun bypass(
        foregroundRecovery: Boolean = false,
        backgroundProbeRecovery: Boolean = false,
        probeFailed: Boolean = true,
        failureCount: Int = 1,
        lastBypassAtMs: Long = 0L,
        nowMs: Long = now
    ): BackgroundProbePolicy.CooldownBypass =
        BackgroundProbePolicy.detourCooldownBypass(
            foregroundRecovery = foregroundRecovery,
            backgroundProbeRecovery = backgroundProbeRecovery,
            probeFailed = probeFailed,
            failureCount = failureCount,
            lastBypassAtMs = lastBypassAtMs,
            nowMs = nowMs
        )

    @Test
    fun foregroundProbeFailureStillBypassesUnconditionally() {
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.FOREGROUND_PROBE_FAILED,
            bypass(
                foregroundRecovery = true,
                lastBypassAtMs = now - 1_000L
            )
        )
    }

    @Test
    fun backgroundProbeFailureBypassesWithinBudget() {
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.BACKGROUND_PROBE_FAILED,
            bypass(backgroundProbeRecovery = true)
        )
    }

    @Test
    fun repeatedFailuresBypassAtThreshold() {
        // 刘日志：active_probe_failed failures>=3 被 remaining 54s 挡住。
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.REPEATED_FAILURES,
            bypass(failureCount = 3)
        )
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.REPEATED_FAILURES,
            bypass(probeFailed = false, failureCount = 5)
        )
    }

    @Test
    fun singleSporadicFailureKeepsCooldown() {
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.NONE,
            bypass(failureCount = 1)
        )
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.NONE,
            bypass(failureCount = 2)
        )
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.NONE,
            bypass(probeFailed = false, failureCount = 0)
        )
    }

    @Test
    fun bypassBudgetBlocksSecondBypassWithinFiveMinutes() {
        val budget = BackgroundProbePolicy.COOLDOWN_BYPASS_MIN_INTERVAL_MS
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.NONE,
            bypass(
                backgroundProbeRecovery = true,
                lastBypassAtMs = now - budget + 1
            )
        )
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.NONE,
            bypass(failureCount = 9, lastBypassAtMs = now - 60_000L)
        )
        assertEquals(
            BackgroundProbePolicy.CooldownBypass.BACKGROUND_PROBE_FAILED,
            bypass(
                backgroundProbeRecovery = true,
                lastBypassAtMs = now - budget
            )
        )
    }

    @Test
    fun bypassReasonsAreDistinctInLog() {
        assertEquals(
            "foreground_probe_failed",
            BackgroundProbePolicy.bypassReasonLogValue(
                BackgroundProbePolicy.CooldownBypass.FOREGROUND_PROBE_FAILED
            )
        )
        assertEquals(
            "background_probe_failed",
            BackgroundProbePolicy.bypassReasonLogValue(
                BackgroundProbePolicy.CooldownBypass.BACKGROUND_PROBE_FAILED
            )
        )
        assertEquals(
            "repeated_failures_bypass",
            BackgroundProbePolicy.bypassReasonLogValue(
                BackgroundProbePolicy.CooldownBypass.REPEATED_FAILURES
            )
        )
    }

    @Test
    fun probeHardTimeoutIsFiveSecondsWithBoundary() {
        // 刘日志：alarm 探活 probe_ms=191371，深睡冻结让
        // socket 3s 超时挂了 3 分钟；整发硬超时 5s 判失败。
        assertEquals(5_000L, BackgroundProbePolicy.PROBE_HARD_TIMEOUT_MS)
        assertFalse(
            BackgroundProbePolicy.isProbeHardTimedOut(
                probeStartMs = now - 4_999L,
                nowMs = now
            )
        )
        assertTrue(
            BackgroundProbePolicy.isProbeHardTimedOut(
                probeStartMs = now - 5_000L,
                nowMs = now
            )
        )
        assertTrue(
            BackgroundProbePolicy.isProbeHardTimedOut(
                probeStartMs = now - 191_371L,
                nowMs = now
            )
        )
        // 未知起始时刻不误判超时。
        assertFalse(
            BackgroundProbePolicy.isProbeHardTimedOut(
                probeStartMs = 0L,
                nowMs = now
            )
        )
    }

    @Test
    fun backgroundProbeWiredIntoRuntimeLogAndManifest() {
        // 接线核验：策略再对，没挂到 RUNNING/日志保留/manifest
        // 都是假生效（探活不跑、日志被淘汰、深睡 alarm 无 receiver）。
        val runtime = File(
            "src/main/java/com/mubox/app/service/vpn/SingBoxStartupRuntime.kt"
        ).readText()
        assertTrue(runtime.contains("startBackgroundProbeLoop()"))
        assertTrue(runtime.contains("cancelBackgroundProbeLoop()"))
        assertTrue(runtime.contains("INFO [BackgroundProbe] probe_ok="))
        assertTrue(runtime.contains("backgroundProbeRecovery = true"))
        assertTrue(runtime.contains("runBackgroundProbeOnce(source = \"traffic\")"))
        assertTrue(runtime.contains("shouldTriggerTrafficProbe"))
        assertTrue(runtime.contains("class BackgroundProbeAlarmReceiver"))
        // 硬超时接线：整发探活必须真套 5s 上限并落日志字段，
        // 否则深睡挂起又要等 socket 自己返回（probe_ms=191371）。
        assertTrue(runtime.contains("PROBE_HARD_TIMEOUT_MS"))
        assertTrue(runtime.contains("withTimeoutOrNull("))
        assertTrue(runtime.contains("hard_timeout="))
        val logRepository = File(
            "src/main/java/com/mubox/app/repository/LogRepository.kt"
        ).readText()
        assertTrue(logRepository.contains("line.contains(\"[BackgroundProbe]\")"))
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains(".service.BackgroundProbeAlarmReceiver"))
    }
}
