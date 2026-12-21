package com.mubox.app.service

import com.mubox.app.ipc.VpnStateStore
import org.junit.Assert.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ProxyOnlyServiceStateTest {

    @Test
    fun runningCoreReloadsExplicitUserConfigButIgnoresRecoveryDuplicate() {
        assertTrue(
            ProxyOnlyService.shouldReloadRuntimeConfig(
                isRecoveryStart = false,
                isRunning = true,
                isStarting = false,
                configPath = "/data/user/0/app/files/running_config.json"
            )
        )
        assertFalse(
            ProxyOnlyService.shouldReloadRuntimeConfig(
                isRecoveryStart = true,
                isRunning = true,
                isStarting = false,
                configPath = "/data/user/0/app/files/running_config.json"
            )
        )
    }

    @Test
    fun explicitStopUsesItsInitiatorForProxyManualStopSemantics() {
        val source = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt")
            .readText(Charsets.UTF_8)
        val stopBranch = source
            .substringAfter("ACTION_STOP ->")
            .substringBefore("ACTION_SWITCH_NODE ->")

        assertTrue(stopBranch.contains("VpnStopInitiator.fromWireValue"))
        assertTrue(stopBranch.contains("VpnStateStore.setManuallyStopped(stopInitiator.isManualStop)"))
        assertTrue(stopBranch.contains("lastStopInitiator = stopInitiator"))
        assertTrue(stopBranch.contains("notifyRemoteState(state = ServiceState.STOPPING)"))
        assertTrue(stopBranch.contains("stopCore(stopService = true, recoveryIntentLease = recoveryIntentLease)"))
    }

    @Test
    fun duplicateStopActionIsIgnoredBeforeReplacingRecoveryLease() {
        val source = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt")
            .readText(Charsets.UTF_8)
        val stopBranch = source
            .substringAfter("ACTION_STOP ->")
            .substringBefore("ACTION_FORCE_STOP ->")

        val guardIndex = stopBranch.indexOf("shouldIgnoreDuplicateHardStop")
        val leaseIndex = stopBranch.indexOf("setNonResourceRecoveryIntent(false)")
        assertTrue(guardIndex >= 0)
        assertTrue(leaseIndex > guardIndex)
    }

    @Test
    fun successfulProxyStartClearsManualStopMarker() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val startBody = source
            .substringAfter("internal fun ProxyOnlyService.startCore(")
            .substringBefore("internal fun ProxyOnlyService.restrictLocalNetworkListenIfNeeded")

        assertTrue(startBody.contains("VpnStateStore.setManuallyStopped(false)"))
    }

    @Test
    fun `destroy keeps recovery markers when proxy mode is still active`() {
        // 意外销毁不得清 mode：shouldClear=false，onDestroy 走保留意图分支
        assertFalse(
            ProxyOnlyService.shouldClearRuntimeStateOnDestroy(
                isRunning = false,
                isStarting = false,
                isStopping = false,
                pending = "",
                mode = VpnStateStore.CoreMode.PROXY
            )
        )
        assertFalse(
            ProxyOnlyService.shouldClearRuntimeStateOnDestroy(
                isRunning = true,
                isStarting = false,
                isStopping = false,
                pending = "",
                mode = VpnStateStore.CoreMode.PROXY
            )
        )
    }

    @Test
    fun unexpectedDestroySourcePreservesModeIntent() {
        val source = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("preserveRecoveryIntentOnUnexpectedDestroy"))
        assertTrue(source.contains("mode == VpnStateStore.CoreMode.PROXY"))
        // 意外路径不得 setMode(NONE)
        val preserveBody = source
            .substringAfter("internal fun preserveRecoveryIntentOnUnexpectedDestroy()")
            .substringBefore("override fun onTaskRemoved")
        assertFalse(preserveBody.contains("setMode(VpnStateStore.CoreMode.NONE)"))
        assertFalse(preserveBody.contains("clearRuntimeState()"))
    }

    @Test
    fun `destroy clears runtime markers during final stop`() {
        assertTrue(
            ProxyOnlyService.shouldClearRuntimeStateOnDestroy(
                isRunning = false,
                isStarting = false,
                isStopping = true,
                pending = "stopping",
                mode = VpnStateStore.CoreMode.PROXY
            )
        )
    }

    @Test
    fun `non final stop keeps recovery markers for switch node`() {
        assertFalse(ProxyOnlyService.shouldClearRuntimeStateAfterStop(stopService = false))
        assertTrue(ProxyOnlyService.shouldClearRuntimeStateAfterStop(stopService = true))
    }

    @Test
    fun `destroy clears pending starting even before core runs`() {
        assertTrue(
            ProxyOnlyService.shouldClearRuntimeStateOnDestroy(
                isRunning = false,
                isStarting = false,
                isStopping = false,
                pending = "starting",
                mode = VpnStateStore.CoreMode.NONE
            )
        )
    }

    @Test
    fun `destroy skips cleanup when no runtime marker remains`() {
        assertFalse(
            ProxyOnlyService.shouldClearRuntimeStateOnDestroy(
                isRunning = false,
                isStarting = false,
                isStopping = false,
                pending = "",
                mode = VpnStateStore.CoreMode.NONE
            )
        )
    }

    @Test
    fun `core start continues only after foreground start succeeds`() {
        assertTrue(ProxyOnlyService.shouldContinueCoreStartAfterForegroundResult(true))
        assertFalse(ProxyOnlyService.shouldContinueCoreStartAfterForegroundResult(false))
    }

    @Test
    fun `start without config path must enter foreground before generation`() {
        assertTrue(
            ProxyOnlyService.shouldStartForegroundBeforeConfigGeneration(
                action = ProxyOnlyService.ACTION_START,
                configPath = null
            )
        )
        assertFalse(
            ProxyOnlyService.shouldStartForegroundBeforeConfigGeneration(
                action = ProxyOnlyService.ACTION_STOP,
                configPath = null
            )
        )
        assertFalse(
            ProxyOnlyService.shouldStartForegroundBeforeConfigGeneration(
                action = ProxyOnlyService.ACTION_START,
                configPath = "/data/user/0/com.mubox.app/files/config.json"
            )
        )
    }

    @Test
    fun `proxy only service does not kill process when port remains unavailable`() {
        val coreSource = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt").readText()
        val serviceSource = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt").readText()
        val stopCore = coreSource.substringAfter("internal fun ProxyOnlyService.stopCore(")

        assertFalse(stopCore.contains("killProcess("))
        assertTrue(serviceSource.contains("internal fun forceStopProcess(reason: String)"))
    }

    @Test
    fun `proxy only service blocks local network settings before core start`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)

        assertTrue(source.contains("if (!LocalNetworkPermission.canApplySettings(this@startCore, settings))"))
        assertTrue(source.contains("val reason = LocalNetworkPermission.MISSING_PERMISSION_ERROR"))
        assertTrue(source.contains("setLastErrorIfCurrent(recoveryIntentLease, reason)"))
        assertTrue(source.contains("return@launch"))
    }

    @Test
    fun `proxy only service restricts wildcard listeners when local network permission is missing`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)

        assertTrue(
            source.contains(
                "internal fun ProxyOnlyService.restrictLocalNetworkListenIfNeeded(configContent: String): String"
            )
        )
        assertTrue(source.contains("if (!LocalNetworkPermission.shouldRestrictLanListen(this)) return configContent"))
        assertTrue(source.contains("LocalNetworkPermission.restrictInboundListen(inbound)"))
    }

    @Test
    fun `proxy only foreground service uses special use runtime type`() {
        val source = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt").readText(Charsets.UTF_8)

        assertTrue(source.contains("ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE"))
        assertTrue(
            source.contains(
                "startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)"
            )
        )
    }

    @Test
    fun `proxy only notification uses core status speed and shared setting`() {
        val serviceSource = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt")
            .readText(Charsets.UTF_8)
        val healthSource = File("src/main/java/com/mubox/app/service/proxy/ProxyHealthRuntime.kt")
            .readText(Charsets.UTF_8)
        val notificationSource = File("src/main/java/com/mubox/app/service/ProxyOnlyNotification.kt")
            .readText(Charsets.UTF_8)

        // sing-ffi: status stream is subscribed in the combined immutable
        // options list; exact list fails if CommandStatus is dropped.
        assertTrue(
            healthSource.contains(
                "commands = listOf(CommandStatus, CommandGroup, CommandConnections, CommandLog)"
            )
        )
        assertTrue(healthSource.contains("trafficMonitor.updateTotals("))
        assertTrue(serviceSource.contains("it.showNotificationSpeed"))
        assertTrue(notificationSource.contains("R.string.notification_speed_format"))
    }

    @Test
    fun `lazy start job is registered before execution`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val startBody = source.substringAfter("internal fun ProxyOnlyService.startCore(")
            .substringBefore("internal fun ProxyOnlyService.restrictLocalNetworkListenIfNeeded")
        val declaration = startBody.indexOf("serviceScope.launch(start = CoroutineStart.LAZY)")
        val registration = startBody.indexOf("startJob = nextStartJob")
        val execution = startBody.indexOf("nextStartJob.start()")

        assertTrue(declaration >= 0)
        assertTrue(registration > declaration)
        assertTrue(execution > registration)
    }

    @Test
    fun `command server and running state share exact lease gates`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val startBody = source.substringAfter("internal fun ProxyOnlyService.startCore(")
            .substringBefore("internal fun ProxyOnlyService.restrictLocalNetworkListenIfNeeded")
        val serverGate = startBody.indexOf("val server = synchronized(this@startCore)")
        val serverCreation = startBody.indexOf("newCommandServer", serverGate)
        val serverStart = startBody.indexOf("server.start()", serverCreation)
        val serviceStart = startBody.indexOf("server.startOrReloadService", serverStart)
        val runningGate = startBody.indexOf("val baselineLease = synchronized(this@startCore)")
        val runningPublish = startBody.indexOf("isRunning = true", runningGate)

        assertTrue(serverGate >= 0)
        assertTrue(serverCreation > serverGate)
        assertTrue(serverStart > serverCreation)
        assertTrue(serviceStart > serverStart)
        assertTrue(runningGate > serviceStart)
        assertTrue(runningPublish > runningGate)
        assertTrue(startBody.contains("activeStartRecoveryIntentLease !== recoveryIntentLease"))
        assertTrue(startBody.contains("commandServer !== server"))
    }

    @Test
    fun `hard stop consumes its queued exact lease after startup exits`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val stopBody = source.substringAfter("internal fun ProxyOnlyService.stopCore(")
        val hardStopBody = stopBody.substringAfter("hardStopLease != null ->")
            .substringBefore("ServiceStateHolder.isRecoveryIntentCurrent(recoveryIntentLease) ->")
        val release = stopBody.indexOf("BoxWrapperManager.release()")
        val close = stopBody.indexOf("serverToClose.closeService()")

        assertTrue(stopBody.contains("pendingStopRecoveryIntentLease = recoveryIntentLease"))
        assertTrue(stopBody.contains("val exactHardStopLease = pendingStopRecoveryIntentLease?.takeIf"))
        assertTrue(hardStopBody.contains("consumeRecoveryIntentOnFailure("))
        assertTrue(hardStopBody.contains("hardStopLease"))
        assertFalse(hardStopBody.contains("consumeRecoveryIntentOnFailure(recoveryIntentLease)"))
        assertFalse(stopBody.contains("jobToJoin?.join()"))
        assertTrue(release >= 0)
        assertTrue(close > release)
    }

    @Test
    fun `proxy native start does not hold service monitor against stop`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val creation = source.substringAfter("val server = synchronized(this@startCore)")
            .substringBefore("val baselineLease")

        assertFalse(creation.substringBefore("if (server == null)").contains("startOrReloadService"))
        assertTrue(creation.contains("currentCoroutineContext().ensureActive()"))
        assertTrue(creation.contains("server.startOrReloadService(configContent, overrideOptions)"))
    }

    @Test
    fun `destroy invalidates startup before closing native resources`() {
        val source = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt").readText(Charsets.UTF_8)
        val cleanupSource = File("src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt")
            .readText(Charsets.UTF_8)
        val destroyBody = source.substringAfter("override fun onDestroy()")
        val invalidation = destroyBody.indexOf("activeStartRecoveryIntentLease = null")
        val cancellation = destroyBody.indexOf("startJobToCancel?.cancel()")
        val close = destroyBody.indexOf("serverToClose?.closeService()")
        val release = destroyBody.indexOf("BoxWrapperManager.release()")

        assertTrue(invalidation >= 0)
        assertTrue(cancellation > invalidation)
        assertTrue(close > cancellation)
        assertTrue(release > close)
        assertTrue(cleanupSource.contains("if (!cleanupSupervisorJob.isActive)"))
        assertTrue(cleanupSource.contains("cleanupScope.launch(start = CoroutineStart.ATOMIC)"))
        assertTrue(cleanupSource.contains("withContext(NonCancellable)"))
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Test
    fun `atomic cleanup enters non cancellable section after parent cancellation`() = runBlocking {
        val parent = SupervisorJob().apply { cancel() }
        var cleanupRan = false

        CoroutineScope(Dispatchers.Default + parent).launch(start = CoroutineStart.ATOMIC) {
            withContext(NonCancellable) {
                cleanupRan = true
            }
        }.join()

        assertTrue(cleanupRan)
    }

    @Test
    fun `runtime command client is owned before connect can fail`() {
        val source = File("src/main/java/com/mubox/app/service/proxy/ProxyHealthRuntime.kt")
            .readText(Charsets.UTF_8)
        val clientBody = source.substringAfter("internal fun ProxyOnlyService.startRuntimeCommandClient()")
            .substringBefore("internal fun ProxyOnlyService.createRuntimeCommandOptions")
        val creation = clientBody.indexOf("newCommandClient")
        val ownership = clientBody.indexOf("runtimeCommandClient = client")
        val connect = clientBody.indexOf("client.connect()")

        assertTrue(creation >= 0)
        assertTrue(ownership > creation)
        assertTrue(connect > ownership)
    }

    @Test
    fun `proxy notification slows down when background or screen off`() {
        assertEquals(900L, ProxyOnlyService.proxyNotificationDebounceMs(screenOn = true, appInForeground = true))
        assertEquals(10_000L, ProxyOnlyService.proxyNotificationDebounceMs(screenOn = false, appInForeground = true))
        assertEquals(30_000L, ProxyOnlyService.proxyNotificationDebounceMs(screenOn = true, appInForeground = false))
        assertEquals(30_000L, ProxyOnlyService.proxyNotificationDebounceMs(screenOn = false, appInForeground = false))
    }

    @Test
    fun `proxy notification skips repeated refresh when idle`() {
        val serviceSource = File("src/main/java/com/mubox/app/service/ProxyOnlyService.kt")
            .readText(Charsets.UTF_8)
        val body = serviceSource.substringAfter("internal fun requestNotificationUpdate(")
            .substringBefore("internal fun clearRuntimeStateOnDestroy()")
        // 无流量 + 上次发的也是无流量 + 开关没变：直接跳过，不排防抖任务
        assertTrue(body.contains("!hasTraffic && !lastPostedProxyHadTraffic"))
        assertTrue(body.contains("showNotificationSpeed == lastPostedProxyShowSpeed"))
        // 后台/灭屏走更长的防抖，而不是固定 900ms
        assertTrue(body.contains("proxyNotificationDebounceMs(isScreenOn(), isAppInForeground())"))
    }

    @Test
    fun `idle runtime groups do not refresh node status when unchanged`() {
        // 首次回调（lastApplied 为空）一定刷；tag/label 任一变了也刷
        assertTrue(shouldApplyRuntimeNodeStatus(null, null, "node-a", "UK"))
        assertTrue(shouldApplyRuntimeNodeStatus("node-a", "UK", "node-b", "UK"))
        assertTrue(shouldApplyRuntimeNodeStatus("node-a", "UK", "node-a", "HK"))
        // tag 和显示名都没变：跳过 label/远程状态/通知的三连刷新
        assertFalse(shouldApplyRuntimeNodeStatus("node-a", "UK", "node-a", "UK"))
        assertFalse(shouldApplyRuntimeNodeStatus("node-a", null, "node-a", null))

        val healthSource = File("src/main/java/com/mubox/app/service/proxy/ProxyHealthRuntime.kt")
            .readText(Charsets.UTF_8)
        val groupsBody = healthSource.substringAfter("internal fun ProxyOnlyService.handleRuntimeGroups(")
            .substringBefore("internal fun ProxyOnlyService.handleRuntimeConnectionEvents(")
        assertTrue(groupsBody.contains("shouldApplyRuntimeNodeStatus(lastAppliedRuntimeNodeTag"))
        assertTrue(groupsBody.contains("lastAppliedRuntimeNodeTag = concreteTag"))
        assertTrue(groupsBody.contains("lastAppliedRuntimeNodeLabel = label"))
    }
}
