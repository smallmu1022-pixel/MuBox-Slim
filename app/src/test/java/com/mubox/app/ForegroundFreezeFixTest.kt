package com.mubox.app

import com.mubox.app.service.manager.BackgroundPowerManager
import com.mubox.app.service.manager.CommandManager
import com.mubox.app.viewmodel.DashboardViewModel
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 长后台切前台假死修复（方案 1-5）模拟断言：
 * 四条件真值表、边沿乱序、标志错位退出省电、powerManager 回放、
 * 热替换连败最终 applied == flag。真实时序仍需上机日志链验证。
 */
class ForegroundFreezeFixTest {

    @Test
    fun trafficSamplingTruthTableRequiresAllFour() {
        for (screenOn in listOf(false, true)) {
            for (foreground in listOf(false, true)) {
                for (uiActive in listOf(false, true)) {
                    for (connected in listOf(false, true)) {
                        assertEquals(
                            screenOn && foreground && uiActive && connected,
                            DashboardViewModel.isTrafficSamplingAllowed(
                                screenOn = screenOn,
                                appInForeground = foreground,
                                statsUiActive = uiActive,
                                connected = connected
                            )
                        )
                    }
                }
            }
        }
    }

    @Test
    fun trafficSamplingLevelTriggerSurvivesAnyArrivalOrder() {
        // 四条件以任意顺序后到：电平重算在最后一个到达时必然允许，
        // 不依赖某条边沿恰好最后触发。
        val conditions = listOf("screenOn", "foreground", "uiActive", "connected")
        fun permutations(items: List<String>): List<List<String>> =
            if (items.size <= 1) {
                listOf(items)
            } else {
                items.flatMap { head ->
                    permutations(items - head).map { tail -> listOf(head) + tail }
                }
            }
        for (order in permutations(conditions)) {
            val state = mutableMapOf(
                "screenOn" to false,
                "foreground" to false,
                "uiActive" to false,
                "connected" to false
            )
            var allowed = false
            for (condition in order) {
                state[condition] = true
                allowed = DashboardViewModel.isTrafficSamplingAllowed(
                    screenOn = state.getValue("screenOn"),
                    appInForeground = state.getValue("foreground"),
                    statsUiActive = state.getValue("uiActive"),
                    connected = state.getValue("connected")
                )
            }
            assertTrue("order=$order", allowed)
        }
    }

    @Test
    fun foregroundRecalibrationExitsPowerSavingDespiteFlagMismatch() {
        val callbacks = RecordingCallbacks()
        val manager = BackgroundPowerManager(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        manager.init(callbacks, thresholdMs = Long.MAX_VALUE)
        // 标志错位：isAppInBackground 已清，但 isScreenOff 残留，
        // 且已在省电模式。旧实现 onAppForeground 直接 return 永不退出。
        manager.initializeDeviceState(screenOn = false, appInForeground = true)
        manager.forceEnterPowerSaving()
        assertTrue(manager.isPowerSaving)

        manager.onAppForeground()

        assertFalse(manager.isPowerSaving)
        assertEquals(1, callbacks.resumeCalls)
        assertEquals(false, manager.getStats()["isUserAway"])
        manager.cleanup()
    }

    @Test
    fun cleanupResumesBeforeClearingCallbacks() {
        val callbacks = RecordingCallbacks()
        val manager = BackgroundPowerManager(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        manager.init(callbacks, thresholdMs = Long.MAX_VALUE)
        manager.forceEnterPowerSaving()
        assertTrue(manager.isPowerSaving)

        manager.cleanup()

        assertFalse(manager.isPowerSaving)
        assertEquals(1, callbacks.resumeCalls)
    }

    @Test
    fun initializeWithUnknownForegroundKeepsKnownLevel() {
        val manager = BackgroundPowerManager(
            CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        )
        manager.init(RecordingCallbacks(), thresholdMs = Long.MAX_VALUE)
        manager.onAppBackground()
        assertEquals(true, manager.getStats()["isAppInBackground"])

        // 未知前台（null）不能覆盖 IPC 已知后台电平。
        manager.initializeDeviceState(screenOn = true, appInForeground = null)

        assertEquals(true, manager.getStats()["isAppInBackground"])
        manager.cleanup()
    }

    @Test
    fun powerSavingRebuildSchedulesWhenAppliedDiffersEvenIfFlagUnchanged() {
        // 同标志补调度：applied != flag 必须调度，applied == flag 不调度。
        assertTrue(
            CommandManager.shouldSchedulePowerSavingRebuild(
                appliedMode = true,
                targetMode = false,
                sessionActive = true,
                controlRecoveryStopped = false,
                hasFdProvider = false
            )
        )
        assertFalse(
            CommandManager.shouldSchedulePowerSavingRebuild(
                appliedMode = false,
                targetMode = false,
                sessionActive = true,
                controlRecoveryStopped = false,
                hasFdProvider = false
            )
        )
        assertFalse(
            CommandManager.shouldSchedulePowerSavingRebuild(
                appliedMode = null,
                targetMode = false,
                sessionActive = false,
                controlRecoveryStopped = false,
                hasFdProvider = false
            )
        )
        assertFalse(
            CommandManager.shouldSchedulePowerSavingRebuild(
                appliedMode = true,
                targetMode = false,
                sessionActive = true,
                controlRecoveryStopped = false,
                hasFdProvider = true
            )
        )
    }

    @Test
    fun powerSavingRebuildRetriesUntilAppliedEqualsFlag() {
        // 模拟连败 5 次后成功：重试不放弃、退避封顶，最终 applied == flag。
        var applied: Boolean? = true
        val flag = false
        var attempt = 0
        while (applied != flag) {
            attempt++
            if (attempt <= 5) {
                val delayMs = CommandManager.powerSavingRebuildRetryDelayMs(attempt)
                assertTrue(delayMs in 500L..CommandManager.POWER_SAVING_REBUILD_RETRY_MAX_DELAY_MS)
            } else {
                applied = flag
            }
            assertTrue(attempt <= 6)
        }
        assertEquals(flag, applied)
        assertEquals(
            CommandManager.POWER_SAVING_REBUILD_RETRY_MAX_DELAY_MS,
            CommandManager.powerSavingRebuildRetryDelayMs(100)
        )
    }

    @Test
    fun aidlRegisterUnregisterAreOneway() {
        val aidl = File(
            "src/main/aidl/com/mubox/app/aidl/ISingBoxService.aidl"
        ).readText()
        assertTrue(aidl.contains("oneway void registerCallback"))
        assertTrue(aidl.contains("oneway void unregisterCallback"))
        assertTrue(aidl.contains("oneway void notifyAppLifecycle"))
    }

    @Test
    fun ipcHubReplaysLifecycleAndKeepsMmkvOutOfStateLock() {
        val source = File("src/main/java/com/mubox/app/ipc/SingBoxIpcHub.kt").readText()
        val setter = source.substringAfter("fun setPowerManager(")
            .substringBefore("fun registerService(")
        assertTrue(setter.contains("lastKnownAppForeground"))
        assertTrue(setter.contains("manager.onAppForeground()"))
        assertTrue(setter.contains("manager.onAppBackground()"))

        val snapshot = source.substringAfter("private fun currentStateSnapshot()")
            .substringBefore("fun isAppForeground()")
        val liveIndex = snapshot.indexOf("val liveCoreState = currentLiveCoreState()")
        val lockIndex = snapshot.indexOf("synchronized(stateLock)")
        assertTrue(liveIndex in 0 until lockIndex)
    }

    @Test
    fun settingsStoreExposesReadyAndAvoidsMainThreadRunBlocking() {
        val source = File(
            "src/main/java/com/mubox/app/repository/store/SettingsStore.kt"
        ).readText()
        assertTrue(source.contains("val ready: StateFlow<Boolean>"))
        assertTrue(source.contains("suspend fun awaitReady()"))
        assertTrue(source.contains("Looper.myLooper() == Looper.getMainLooper()"))
    }

    @Test
    fun singBoxRemoteSyncIsCoalescedAndOffMainThread() {
        val source = File("src/main/java/com/mubox/app/ipc/SingBoxRemote.kt").readText()
        assertTrue(source.contains("SingBoxRemote-IPC"))
        assertTrue(source.contains("SingBoxRemote-Lifecycle"))
        assertTrue(source.contains("private fun requestStateSync("))
        assertTrue(source.contains("syncPending"))
        assertTrue(source.contains("bindGeneration"))
        // 同步快照只剩 Blocking 一处，且回调直接用参数更新。
        assertEquals(1, source.split("s.stateSnapshot").size - 1)
        assertTrue(source.contains("stateGenerationGate.tryCommit(generation)"))
        assertFalse(source.contains("mainHandler.post {\n                if (!syncStateFromService"))
    }

    private class RecordingCallbacks : BackgroundPowerManager.Callbacks {
        var suspendCalls: Int = 0
        var resumeCalls: Int = 0

        override fun suspendNonEssentialProcesses() {
            suspendCalls++
        }

        override fun resumeNonEssentialProcesses() {
            resumeCalls++
        }
    }
}
