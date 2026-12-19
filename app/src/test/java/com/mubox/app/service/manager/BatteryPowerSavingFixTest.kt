package com.mubox.app.service.manager

import com.mubox.app.ipc.DataPlaneReadinessSnapshot
import com.mubox.app.ipc.DataPlaneStatus
import com.mubox.app.ipc.VpnOwnerStatus
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.ipc.persistenceKey
import com.mubox.app.ipc.readinessHeartbeatIntervalMs
import com.mubox.app.service.ServiceState
import com.mubox.app.utils.perf.FD_FULL_SAMPLE_INTERVAL_MS
import com.mubox.app.utils.perf.FdPressureLevel
import com.mubox.app.utils.perf.shouldPersistFdFullSample
import com.mubox.app.utils.perf.evaluateFdPressure
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 耗电四项模拟测试（battery-audit-130 #1/#4/#5/#6）。
 * 纯函数断言 + 源码断言（沿用本仓 CommandManagerControlRecoveryTest 的
 * 源码检查模式）；真实通道热替换/心跳时序需预览版上机验证。
 */
class BatteryPowerSavingFixTest {

    // ---------- #1 命令通道省电降频生效 ----------

    @Test
    fun powerSavingIntervalsCutHourlyWakeupsByAnOrderOfMagnitude() {
        fun perHour(intervalNs: Long): Long = 3_600_000_000_000L / intervalNs
        // 正常：STATUS 3s / GROUP 500ms / CONNECTIONS 1s
        assertEquals(1_200L, perHour(CommandManager.statusIntervalNs(false)))
        assertEquals(7_200L, perHour(CommandManager.groupStatusIntervalNs(false)))
        assertEquals(3_600L, perHour(CommandManager.connectionsIntervalNs(false)))
        // 省电：STATUS 10s / GROUP 5s / CONNECTIONS 10s
        assertEquals(360L, perHour(CommandManager.statusIntervalNs(true)))
        assertEquals(720L, perHour(CommandManager.groupStatusIntervalNs(true)))
        assertEquals(360L, perHour(CommandManager.connectionsIntervalNs(true)))
    }

    @Test
    fun baseClientCallbackFencingRejectsReplacedAndUninstalledClients() {
        // 启动期：active=0，启动 client token=0，接受。
        assertTrue(CommandManager.acceptsBaseClientCallback(activeToken = 0L, callbackToken = 0L))
        // 热替换安装后：新 client 接受，旧 client 迟到回调拒绝。
        assertTrue(CommandManager.acceptsBaseClientCallback(activeToken = 7L, callbackToken = 7L))
        assertFalse(CommandManager.acceptsBaseClientCallback(activeToken = 7L, callbackToken = 0L))
        assertFalse(CommandManager.acceptsBaseClientCallback(activeToken = 7L, callbackToken = 5L))
        // 新 client 安装前（make-before-break 期间）推送拒绝，旧 client 继续工作。
        assertFalse(CommandManager.acceptsBaseClientCallback(activeToken = 0L, callbackToken = 7L))
    }

    @Test
    fun baseHeartbeatTimeoutAlwaysExceedsStatusPushInterval() {
        val normalStatusMs = CommandManager.statusIntervalNs(false) / 1_000_000L
        val powerStatusMs = CommandManager.statusIntervalNs(true) / 1_000_000L
        assertTrue(CommandManager.baseCommandHeartbeatTimeoutMs(false) > normalStatusMs)
        // 省电 10s 推送对 25s 超时：漏一推仍不误判通道丢失。
        assertTrue(CommandManager.baseCommandHeartbeatTimeoutMs(true) > powerStatusMs * 2)
    }

    @Test
    fun setPowerSavingModeTriggersHotSwapInsteadOfOnlyFlippingFlag() {
        val source = managerSource()
        val setter = source.substringAfter("fun setPowerSavingMode(enabled: Boolean) {")
            .substringBefore("private fun scheduleBaseClientRebuildForPowerSaving()")
        assertTrue(setter.contains("scheduleBaseClientRebuildForPowerSaving()"))

        val rebuild = source.substringAfter("internal suspend fun rebuildBaseClientsForPowerSaving()")
            .substringBefore("internal var appliedBaseClientPowerSavingMode")
        // make-before-break：先建新 client，swap 后才 disconnect 旧 client。
        val createIndex = rebuild.indexOf("createConnectedCommandClient(")
        val swapIndex = rebuild.indexOf("appliedBaseClientPowerSavingMode = target")
        val disconnectOldIndex = rebuild.indexOf("oldClients.forEach")
        assertTrue(createIndex in 0 until swapIndex)
        assertTrue(swapIndex in 0 until disconnectOldIndex)
        // generation/标志位复查与有限重试、Root FD 通道不冒险。
        assertTrue(rebuild.contains("generation != activeCommandSessionGeneration"))
        assertTrue(rebuild.contains("isPowerSavingMode != target"))
        // 失败不放弃：退避重试直到 applied == 目标，不再 3 次放弃。
        assertTrue(rebuild.contains("powerSavingRebuildRetryDelayMs(attempt)"))
        assertFalse(rebuild.contains("POWER_SAVING_REBUILD_MAX_ATTEMPTS"))
        assertTrue(source.contains("commandFdProvider != null"))
    }

    // ---------- #4 FD 守卫采样分级 ----------

    @Test
    fun fdGuardSamplesSlowlyAtNormalAndFastFromObserveUp() {
        val normal = evaluateFdPressure(150, 32_768L, 0, 0)
        assertEquals(FdPressureLevel.NORMAL, normal.level)
        assertEquals(30_000L, normal.sampleIntervalMs)
        assertFalse(normal.shouldRecover)

        val observe = evaluateFdPressure(16_500, 32_768L, 0, 0)
        assertEquals(FdPressureLevel.OBSERVE, observe.level)
        assertEquals(1_000L, observe.sampleIntervalMs)

        val warning = evaluateFdPressure(23_500, 32_768L, 0, 0)
        assertEquals(FdPressureLevel.WARNING, warning.level)
        assertEquals(1_000L, warning.sampleIntervalMs)

        val recovery = evaluateFdPressure(28_000, 32_768L, 0, 2)
        assertEquals(FdPressureLevel.RECOVERY, recovery.level)
        assertEquals(1_000L, recovery.sampleIntervalMs)
        assertTrue(recovery.shouldRecover)

        val emergency = evaluateFdPressure(31_500, 32_768L, 0, 1)
        assertEquals(FdPressureLevel.EMERGENCY, emergency.level)
        assertEquals(1_000L, emergency.sampleIntervalMs)
        assertTrue(emergency.shouldRecover)
    }

    @Test
    fun fdFullSampleCsvSlowedToFiveMinutesAndStopsInPowerSavingNormal() {
        // 全量采样写 CSV 60s -> 5min；OBSERVE 以上 1s 压力采样不变（上测）。
        assertEquals(5 * 60_000L, FD_FULL_SAMPLE_INTERVAL_MS)
        assertFalse(shouldPersistFdFullSample(FdPressureLevel.NORMAL, true, false))
        assertTrue(shouldPersistFdFullSample(FdPressureLevel.WARNING, true, false))
    }

    @Test
    fun fdGuardGrowthAndRapidPathsStillEscalateToOneSecondSampling() {
        // NORMAL 期间积累的 5 分钟增长在下一次采样直接升 WARNING + 1s。
        val growth = evaluateFdPressure(2_000, 32_768L, 1_024, 0)
        assertEquals(FdPressureLevel.WARNING, growth.level)
        assertEquals(1_000L, growth.sampleIntervalMs)

        // 快速增长（持续）直接 RECOVERY + 1s，不受 NORMAL 降频影响。
        val rapid = evaluateFdPressure(20_000, 32_768L, 0, 0, rapidGrowth = true)
        assertEquals(FdPressureLevel.RECOVERY, rapid.level)
        assertEquals(1_000L, rapid.sampleIntervalMs)
        assertTrue(rapid.shouldRecover)

        // 未知软上限的绝对兜底不变。
        val fallback = evaluateFdPressure(16_384, null, 0, 0)
        assertEquals(FdPressureLevel.RECOVERY, fallback.level)
        assertEquals(1_000L, fallback.sampleIntervalMs)
    }

    // ---------- #5 IPC 心跳/落盘降频 ----------

    @Test
    fun readinessHeartbeatSlowsOnlyInPowerSavingAndFreshnessCoversIt() {
        assertEquals(5_000L, readinessHeartbeatIntervalMs(powerSaving = false))
        assertEquals(30_000L, readinessHeartbeatIntervalMs(powerSaving = true))
        // 新鲜度窗口覆盖两个省电周期 + 余量，省电期不误判过期。
        assertTrue(
            DataPlaneReadinessSnapshot.MAX_READINESS_AGE_MS >
                DataPlaneReadinessSnapshot.POWER_SAVING_HEARTBEAT_INTERVAL_MS * 2
        )
        // 心跳落盘 5 分钟：12 次/小时（原 30s 一次 = 120 次/小时）。
        assertEquals(300_000L, DataPlaneReadinessSnapshot.PERSIST_HEARTBEAT_INTERVAL_MS)
    }

    @Test
    fun persistenceKeyCoversSafetyFieldsButNotHeartbeatNoise() {
        val base = VpnStateStore.RuntimeStateSnapshot(
            generation = 10L,
            stateOrdinal = ServiceState.RUNNING.ordinal,
            activeLabel = "node-a",
            readiness = DataPlaneReadinessSnapshot(
                status = DataPlaneStatus.READY,
                tunEstablished = true,
                systemVpnTransport = true,
                systemVpnOwnerStatus = VpnOwnerStatus.MATCH,
                coreReady = true,
                selectorReady = true,
                updatedAtElapsedMs = 1_000L
            )
        )
        // 心跳噪声不触发落盘。
        assertEquals(
            base.persistenceKey(),
            base.copy(
                generation = 11L,
                readiness = base.readiness.copy(updatedAtElapsedMs = 31_000L, rootFdCount = 999)
            ).persistenceKey()
        )
        // 安全字段任一变化立即落盘。
        assertFalse(
            base.persistenceKey() ==
                base.copy(readiness = base.readiness.copy(coreReady = false)).persistenceKey()
        )
        assertFalse(
            base.persistenceKey() ==
                base.copy(readiness = base.readiness.copy(tunEstablished = false)).persistenceKey()
        )
        assertFalse(
            base.persistenceKey() == base.copy(
                readiness = base.readiness.copy(systemVpnOwnerStatus = VpnOwnerStatus.MISMATCH)
            ).persistenceKey()
        )
        assertFalse(
            base.persistenceKey() ==
                base.copy(readiness = base.readiness.copy(recoveryActive = true)).persistenceKey()
        )
        assertFalse(base.persistenceKey() == base.copy(activeLabel = "node-b").persistenceKey())
    }

    @Test
    fun heartbeatSchedulerReschedulesWithPowerAwareInterval() {
        val source = File("src/main/java/com/mubox/app/ipc/SingBoxIpcHub.kt").readText()
        assertFalse(source.contains(".scheduleWithFixedDelay("))
        assertTrue(source.contains("readinessHeartbeatIntervalMs(powerManager?.isPowerSaving == true)"))
        assertTrue(source.contains("scheduleNextReadinessHeartbeat()"))
    }

    // ---------- #6 看门狗降频 ----------

    @Test
    fun readinessWatchdogPollsEveryFiveSeconds() {
        val source = File("src/main/java/com/mubox/app/ipc/SingBoxRemote.kt").readText()
        assertTrue(source.contains("READINESS_WATCHDOG_INTERVAL_MS = 5_000L"))
        assertFalse(source.contains("READINESS_WATCHDOG_INTERVAL_MS = 1_000L"))
    }

    private fun managerSource(): String =
        File("src/main/java/com/mubox/app/service/manager/CommandManager.kt").readText()
}
