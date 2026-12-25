@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons")

package com.mubox.app.service

import android.content.Intent
import android.net.Network
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.mubox.app.R
import com.mubox.app.core.BoxWrapperManager
import com.mubox.app.core.SelectorManager
import com.mubox.app.ipc.SingBoxIpcHub
import com.mubox.app.ipc.VpnNetworkOwnership
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.BackgroundPowerSavingDelay
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.*
import com.mubox.app.repository.LogRepository
import com.mubox.app.repository.NodeProtectionStore
import com.mubox.app.repository.SettingsRepository
import com.mubox.app.service.manager.BackgroundPowerManager
import com.mubox.app.service.manager.CommandManager
import com.mubox.app.service.manager.ForeignVpnMonitor
import com.mubox.app.service.manager.NodeSwitchManager
import com.mubox.app.service.manager.RecoveryIntentLease
import com.mubox.app.service.manager.ScreenStateManager
import com.mubox.app.service.manager.ServiceStateHolder
import com.mubox.app.service.network.TrafficMonitor
import io.nekohasekai.libbox.*
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal fun SingBoxService.isCommandServerStartupCurrent(
    startToken: Long,
    recoveryIntentLease: RecoveryIntentLease
): Boolean = synchronized(this) {
    isCommandServerStartupCurrentLocked(startToken, recoveryIntentLease)
}

internal fun SingBoxService.prepareCommandServerStartup(
    startToken: Long,
    recoveryIntentLease: RecoveryIntentLease
): Boolean {
    if (!isCommandServerStartupCurrent(startToken, recoveryIntentLease)) return false
    if (commandManager.hasActiveRuntime()) return false
    val staleCleared = commandManager.clearStaleServerForStartup().getOrThrow()
    if (staleCleared) coreManager.setCommandServer(null)
    return isCommandServerStartupCurrent(startToken, recoveryIntentLease)
}

internal fun SingBoxService.adoptCommandServerIfCurrent(
    server: CommandServer,
    startToken: Long,
    recoveryIntentLease: RecoveryIntentLease
): Boolean = synchronized(this) {
    if (!isCommandServerStartupCurrentLocked(startToken, recoveryIntentLease)) return@synchronized false
    commandManager.adoptServer(server)
    coreManager.setCommandServer(server)
    true
}

internal fun SingBoxService.isCommandServerStartupCurrentLocked(
    startToken: Long,
    recoveryIntentLease: RecoveryIntentLease
): Boolean {
    return !isStopping &&
        coreManager.isStartTokenCurrent(startToken) &&
        pendingRecoveryIntentLease === recoveryIntentLease &&
        ServiceStateHolder.isRecoveryIntentCurrent(recoveryIntentLease)
}

internal fun SingBoxService.tryRegisterRunningServiceForLibbox() {
    // No longer needed with new CommandServer API
}

internal fun SingBoxService.tryClearRunningServiceForLibbox() {
    // No longer needed with new CommandServer API
}

/**
 * 初始化新架构 Managers (7个核心模块)
 */
@Suppress("CognitiveComplexMethod")
internal fun SingBoxService.initManagers() {
    // 1. 初始化核心管理器
    coreManager.init(platformInterfaceImpl)
    Log.i(SingBoxService.TAG, "CoreManager initialized")

    initCommandManager()
    initSecondaryManagers()

    Log.i(SingBoxService.TAG, "All managers initialized")
}

@Suppress("CognitiveComplexMethod")
internal fun SingBoxService.initCommandManager() {
    // 4. 初始化 Command 管理器
    commandManager.init(object : CommandManager.Callbacks {
        override fun requestNotificationUpdate(force: Boolean) {
            this@initCommandManager.requestNotificationUpdate(force)
        }
        override fun resolveEgressNodeName(tagOrSelector: String?): String? {
            return this@initCommandManager.resolveEgressNodeName(
                ConfigRepository.getInstance(this@initCommandManager),
                tagOrSelector
            )
        }
        override fun onGroupSelectionChanged(groupTag: String, selectedTag: String) {
            this@initCommandManager.handleAutoGroupSelectionChanged(groupTag, selectedTag)
            if (groupTag.equals("PROXY", ignoreCase = true) && selectedTag.isNotBlank()) {
                publishSelectorReady("selector_callback")
            }
        }
        override fun onRuntimeNodeChanged(nodeName: String) {
            realTimeNodeName = nodeName
            if (nodeName == pendingNodeName) {
                pendingNodeName = null
            }
            requestRemoteStateUpdate(force = false)
        }
        override fun onChainLabelChanged(label: String) {
            // label 已存 commandManager.chainLabel，notifyRemoteStateNow 统一带出；
            // 断开时 detach 清零 chainLabel，STOPPED 快照亦强制清零，不残留。
            requestRemoteStateUpdate(force = false)
        }
        override fun onTrafficUpdate(snapshot: TrafficMonitor.TrafficSnapshot) {
            // 全连接总量（含 direct）只供自动切换隔离，不写通知速率。
            handleTrafficUpdateForAutoFailover(snapshot)
        }
        override fun onProxyTrafficUpdate(snapshot: TrafficMonitor.TrafficSnapshot) {
            currentUploadSpeed = snapshot.uploadSpeed
            currentDownloadSpeed = snapshot.downloadSpeed
            if (showNotificationSpeed) {
                requestNotificationUpdate(force = false)
            }
        }
        override fun onControlChannelHealth(ready: Boolean) {
            SingBoxIpcHub.updateReadiness { readiness ->
                val coreReady = ready && SingBoxService.isRunning
                val canBeReady = coreReady && readiness.selectorReady &&
                    readiness.tunEstablished && readiness.systemVpnTransport &&
                    isVpnIdentityReady(readiness)
                val updated = readiness.copy(
                    coreReady = coreReady,
                    lastReadinessReason = if (ready) "command_channel_ready" else "command_channel_lost"
                )
                updated.copy(status = updated.resolveVpnStatus(canBeReady))
            }
        }
        override fun onServiceStop() {
            Log.i(SingBoxService.TAG, "CommandManager: onServiceStop requested")
            serviceScope.launch {
                val recoveryLease = setNonResourceRecoveryIntent(false)
                stopVpn(stopService = true, recoveryIntentLease = recoveryLease)
            }
        }
        override fun onServiceReload() {
            Log.i(SingBoxService.TAG, "CommandManager: onServiceReload requested")
        }
    })
    commandManager.setKernelLogObserver { message ->
        serviceScope.launch(Dispatchers.IO) {
            handleKernelLogForHealthSignal(message)
        }
    }
    Log.i(SingBoxService.TAG, "CommandManager initialized")
}

internal fun SingBoxService.publishSelectorReady(reason: String) {
    SingBoxIpcHub.updateReadiness { readiness ->
        val canBeReady = readiness.coreReady && readiness.tunEstablished && readiness.systemVpnTransport &&
            isVpnIdentityReady(readiness)
        val updated = readiness.copy(
            selectorReady = true,
            lastReadinessReason = reason
        )
        updated.copy(status = updated.resolveVpnStatus(canBeReady))
    }
}

internal fun SingBoxService.isVpnIdentityReady(readiness: com.mubox.app.ipc.DataPlaneReadinessSnapshot): Boolean {
    if (readiness.foreignVpnDetected || readiness.ownedVpnNetworkLost) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        readiness.systemVpnOwnerStatus == com.mubox.app.ipc.VpnOwnerStatus.MATCH
    } else {
        readiness.ownedVpnNetworkHandle > 0L &&
            readiness.observedVpnNetworkHandle == readiness.ownedVpnNetworkHandle
    }
}

@Suppress("CognitiveComplexMethod")
internal fun SingBoxService.initSecondaryManagers() {
    // 初始化屏幕状态管理器
    screenStateManager.init(object : ScreenStateManager.Callbacks {
        override val isRunning: Boolean
            get() = SingBoxService.isRunning

        override fun notifyRemoteStateUpdate(force: Boolean) {
            this@initSecondaryManagers.requestRemoteStateUpdate(force)
        }

        override fun onWake(reason: String) {
            this@initSecondaryManagers.scheduleFrontDomainWarmup(reason)
        }
    })
    Log.i(SingBoxService.TAG, "ScreenStateManager initialized")

    // 9. 初始化外部 VPN 监控器
    foreignVpnMonitor.init(object : ForeignVpnMonitor.Callbacks {
        override val isStarting: Boolean
            get() = SingBoxService.isStarting
        override val isRunning: Boolean
            get() = SingBoxService.isRunning
        override val isConnectingTun: Boolean
            get() = this@initSecondaryManagers.isConnectingTun.get()

        override fun onVpnNetworkObserved(
            network: Network,
            ownership: VpnNetworkOwnership,
            sessionId: Long
        ) {
            if (sessionId != activeVpnSessionId || !foreignVpnMonitor.isSessionCurrent(sessionId)) {
                Log.d(
                    SingBoxService.TAG,
                    "Ignoring stale VPN observation session=$sessionId active=$activeVpnSessionId network=$network"
                )
                return
            }
            Log.i(
                SingBoxService.TAG,
                "VPN ownership=$ownership session=$sessionId networkHandle=${network.networkHandle}"
            )
            SingBoxIpcHub.updateReadiness { readiness ->
                if (readiness.vpnSessionId != sessionId) return@updateReadiness readiness
                readiness.observeVpnNetwork(ownership, network.networkHandle, serviceState)
            }
        }

        override fun onVpnNetworkLost(network: Network, owned: Boolean, sessionId: Long) {
            if (!owned) return
            if (sessionId != activeVpnSessionId || !foreignVpnMonitor.isSessionCurrent(sessionId)) {
                Log.d(
                    SingBoxService.TAG,
                    "Ignoring stale VPN loss session=$sessionId active=$activeVpnSessionId network=$network"
                )
                return
            }
            Log.w(
                SingBoxService.TAG,
                "Owned VPN network lost session=$sessionId networkHandle=${network.networkHandle}"
            )
            SingBoxIpcHub.updateReadiness { readiness ->
                if (readiness.vpnSessionId != sessionId) return@updateReadiness readiness
                readiness.observeOwnedVpnNetworkLost(network.networkHandle, serviceState)
            }
        }
    })
    Log.i(SingBoxService.TAG, "ForeignVpnMonitor initialized")

    nodeSwitchManager.init(object : NodeSwitchManager.Callbacks {
        override val isRunning: Boolean
            get() = SingBoxService.isRunning
        override suspend fun hotSwitchNode(nodeTag: String): Boolean = this@initSecondaryManagers.hotSwitchNode(nodeTag)
        override fun getConfigPath(): String = pendingHotSwitchFallbackConfigPath
            ?: File(filesDir, "running_config.json").absolutePath
        override fun setRealTimeNodeName(name: String?) {
            realTimeNodeName = name
            if (!name.isNullOrBlank() && name == pendingNodeName) {
                pendingNodeName = null
            }
        }
        override fun requestNotificationUpdate(force: Boolean) {
            this@initSecondaryManagers.requestNotificationUpdate(force)
        }
        override fun notifyRemoteStateUpdate(force: Boolean) {
            this@initSecondaryManagers.requestRemoteStateUpdate(force)
        }
        override fun startServiceIntent(intent: Intent) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }
    })
    Log.i(SingBoxService.TAG, "NodeSwitchManager initialized")

    initBackgroundPowerManager()
    Log.i(SingBoxService.TAG, "BackgroundPowerManager initialized")

    Log.i(SingBoxService.TAG, "MuBox VPN started successfully")
    notificationManager.setSuppressUpdates(false)
}

internal fun SingBoxService.initBackgroundPowerManager() {
    val initialThresholdMs = backgroundPowerSavingThresholdMs

    backgroundPowerManager.init(
        callbacks = object : BackgroundPowerManager.Callbacks {
            override fun suspendNonEssentialProcesses() {
                coreManager.enterPowerSavingMode().onFailure { e ->
                    Log.w(SingBoxService.TAG, "[PowerSaving] Failed to release locks", e)
                }
                commandManager.setPowerSavingMode(true)
            }

            override fun resumeNonEssentialProcesses() {
                coreManager.exitPowerSavingMode().onFailure { e ->
                    Log.w(SingBoxService.TAG, "[PowerSaving] Failed to restore locks", e)
                }
                commandManager.setPowerSavingMode(false)
            }

            override fun onUserReturned(
                awayDurationMs: Long,
                powerSavingThresholdMs: Long,
                wasPowerSaving: Boolean
            ) {
                // 长后台回前台：一次真实探针热链路，失败立即切前置
                // 并关存量死连接（见 scheduleForegroundRecoveryProbe）。
                // 只在返回事件触发，无后台轮询。
                scheduleForegroundRecoveryProbe(
                    awayDurationMs = awayDurationMs,
                    powerSavingThresholdMs = powerSavingThresholdMs,
                    wasPowerSaving = wasPowerSaving
                )
            }
        },
        thresholdMs = initialThresholdMs
    )

    // Load user setting asynchronously to avoid blocking service initialization.
    serviceScope.launch {
        val settings = runCatching {
            val repository = SettingsRepository.getInstance(this@initBackgroundPowerManager)
            repository.awaitSettingsReady()
            repository.settings.first()
        }.getOrElse { e ->
            Log.w(SingBoxService.TAG, "Failed to read power saving delay setting, using default", e)
            null
        }
        val thresholdMs = settings?.backgroundPowerSavingDelay?.delayMs
            ?: BackgroundPowerSavingDelay.MINUTES_15.delayMs
        // A runtime ACTION_UPDATE_SETTING push may have landed while this
        // read was in flight; that newer value wins over the stale snapshot.
        if (backgroundPowerSavingThresholdMs == initialThresholdMs) {
            backgroundPowerSavingThresholdMs = thresholdMs
            backgroundPowerManager.setThreshold(thresholdMs)
        } else {
            Log.i(
                SingBoxService.TAG,
                "[PowerSaving] Keeping runtime-pushed threshold " +
                    "${backgroundPowerSavingThresholdMs}ms over init snapshot ${thresholdMs}ms"
            )
        }
        if (settings != null) {
            coreManager.setWakeLockEnabled(settings.acquireWakeLock)
        }
    }

    // 设置 IPC Hub 的 PowerManager 引用，用于接收主进程的生命周期通知
    SingBoxIpcHub.setPowerManager(backgroundPowerManager)
    // 设置 ScreenStateManager 的 PowerManager 引用，用于接收屏幕状态通知
    screenStateManager.setPowerManager(backgroundPowerManager)
}

/**
 * StartupManager 回调实现
 */

internal fun SingBoxService.initSelectorManager(configContent: String): String? {
    return try {
        val config = gson.fromJson(configContent, SingBoxConfig::class.java) ?: return null
        val proxySelector = config.outbounds?.find {
            it.type == "selector" && it.tag.equals("PROXY", ignoreCase = true)
        }

        if (proxySelector == null) {
            Log.w(SingBoxService.TAG, "No PROXY selector found in config")
            return null
        }

        val outboundTags = proxySelector.outbounds?.filter { it.isNotBlank() } ?: emptyList()
        val preferredTag = resolvePreferredProxyTag(outboundTags, proxySelector.default)

        SelectorManager.recordSelectorSignature(outboundTags)
        Log.i(
            SingBoxService.TAG,
            "SelectorManager initialized: ${outboundTags.size} outbounds, selected=$preferredTag"
        )
        preferredTag
    } catch (e: Exception) {
        Log.e(SingBoxService.TAG, "Failed to init SelectorManager", e)
        null
    }
}

/**
 * 启动后强制 PROXY 到手选节点。
 * 优先使用 intent 指定节点，其次使用主进程生成配置时写入的 default。
 */
internal fun SingBoxService.resolvePreferredProxyTag(
    outboundTags: List<String>,
    configDefault: String?
): String? {
    fun pick(name: String?): String? {
        if (name.isNullOrBlank()) return null
        if (name in outboundTags) return name
        return outboundTags.firstOrNull { it.equals(name, ignoreCase = true) }
    }

    return pick(pendingNodeName) ?: pick(configDefault) ?: outboundTags.firstOrNull()
}

internal suspend fun SingBoxService.applyPreferredProxySelection(preferredTag: String?) {
    if (preferredTag.isNullOrBlank()) {
        publishSelectorReady("no_proxy_selector")
        return
    }

    val currentSelectedTag = withTimeoutOrNull<String>(SelectorManager.SELECTION_CONFIRMATION_TIMEOUT_MS) {
        var selectedTag: String? = null
        while (selectedTag.isNullOrBlank()) {
            selectedTag = commandManager.getSelectedOutbound("PROXY")
            if (selectedTag.isNullOrBlank()) delay(50L)
        }
        selectedTag.orEmpty()
    }
    if (currentSelectedTag.isNullOrBlank()) {
        Log.w(
            SingBoxService.TAG,
            "Initial PROXY selection callback not observed; attempting preferred selection: $preferredTag"
        )
    }
    val result = if (currentSelectedTag?.equals(preferredTag, ignoreCase = true) == true) {
        SelectorManager.SwitchResult.Success("AlreadySelected")
    } else {
        SelectorManager.switchNode(preferredTag)
    }
    when (result) {
        is SelectorManager.SwitchResult.Success -> {
            val concreteTag = resolveConfirmedProxyRuntimeLabel(
                kernelResolvedTag = commandManager.getResolvedSelectedOutbound("PROXY"),
                preferredTag = preferredTag,
                currentRuntimeTag = commandManager.realTimeNodeName ?: realTimeNodeName
            )
            if (concreteTag != null) {
                val displayName = resolveRuntimeNodeLabel(
                    concreteTag,
                    NodeProtectionStore.runtimeMappings()
                ) ?: concreteTag
                realTimeNodeName = displayName
                commandManager.realTimeNodeName = displayName
                VpnStateStore.setActiveLabel(displayName)
            } else {
                Log.w(
                    SingBoxService.TAG,
                    "Kernel confirmed automatic group but concrete node is not available yet: $preferredTag"
                )
            }
            if (pendingNodeName == preferredTag) {
                pendingNodeName = null
            }
            requestNotificationUpdate(force = true)
            requestRemoteStateUpdate(force = true)
            publishSelectorReady("selector_readback")
            Log.i(SingBoxService.TAG, "Applied preferred PROXY selection: $preferredTag")
        }
        is SelectorManager.SwitchResult.NeedRestart -> Log.w(
            SingBoxService.TAG,
            "Preferred PROXY selection not applied: ${result.reason}, tag=$preferredTag"
        )
    }
}

internal fun SingBoxService.launchPostStartTasks(configContent: String) {
    val generation = postStartGeneration.incrementAndGet()
    val previousJob = postStartJob
    previousJob?.cancel()
    postStartJob = serviceScope.launch {
        try {
            previousJob?.join()
            if (!isPostStartTaskActive(generation)) return@launch

            commandManager.getCommandServer()?.let { server ->
                BoxWrapperManager.init(server)
            }
            Log.i(SingBoxService.TAG, "BoxWrapperManager initialized")

            commandManager.startClients().onFailure { error ->
                Log.e(SingBoxService.TAG, "Failed to start Command Clients", error)
            }
            if (!isPostStartTaskActive(generation)) return@launch

            SelectorManager.updateCommandClient(commandManager.getCommandClient())
            applyPreferredProxySelection(initSelectorManager(configContent))
            if (!isPostStartTaskActive(generation)) return@launch

            scheduleAsyncRuleSetUpdate()

            Log.i(SingBoxService.TAG, "VPN post-start tasks completed")
        } finally {
            if (postStartGeneration.get() == generation) {
                postStartJob = null
            }
        }
    }
}

internal fun SingBoxService.isPostStartTaskActive(generation: Long): Boolean {
    return postStartGeneration.get() == generation && SingBoxService.isRunning && !isStopping
}

/**
 * 使用统一离线临时服务测速路径并返回结果
 *
 * @param groupTag 要测试的 group 标签 (如 "PROXY")
 * @param timeoutMs 等待结果的超时时间
 * @return 节点延迟映射 (tag -> delay ms)，失败返回空 Map
 */
@Suppress("UNUSED_PARAMETER")
internal suspend fun SingBoxService.urlTestGroup(groupTag: String, timeoutMs: Long): Map<String, Int> {
    return testGroupCandidatesLatency(groupTag)
}

@Suppress("UNUSED_PARAMETER")
internal suspend fun SingBoxService.urlTestGroup(
    groupTag: String,
    timeoutMs: Long,
    expectedTags: Set<String>,
    onProgress: ((Map<String, Int>) -> Unit)?): Map<String, Int> {
    val results = testGroupCandidatesLatency(groupTag)
        .filterKeys { expectedTags.isEmpty() || it in expectedTags }
    onProgress?.invoke(results)
    return results
}

internal fun SingBoxService.resolveEgressNodeName(repo: ConfigRepository, tagOrSelector: String?): String? {
    if (tagOrSelector.isNullOrBlank()) return null

    // 1) Direct outbound tag -> node name
    repo.resolveNodeNameFromOutboundTag(tagOrSelector)?.let { return it }

    // 2) Selector/group tag -> selected outbound -> resolve again (depth-limited)
    var current: String? = tagOrSelector
    repeat(4) {
        val next = current?.let { commandManager.getSelectedOutbound(it) }
        if (next.isNullOrBlank() || next == current) return@repeat
        repo.resolveNodeNameFromOutboundTag(next)?.let { return it }
        current = next
    }

    return null
}

internal fun SingBoxService.notifyRemoteStateNow() {
    val activeLabel = runCatching {
        val repo = ConfigRepository.getInstance(applicationContext)
        val activeNodeId = repo.activeNodeId.value
        val nodeName = resolveNotificationNodeLabel(
            selectedNodeName = repo.nodes.value.find { it.id == activeNodeId }?.name,
            selectedNodeStoreLabel = VpnStateStore.getSelectedNodeLabel(),
            runtimeNodeName = realTimeNodeName ?: VpnStateStore.getActiveLabel()
        )
        nodeName.orEmpty()
    }.getOrDefault("")

    SingBoxIpcHub.update(
        state = serviceState,
        activeLabel = activeLabel,
        lastError = SingBoxService.lastErrorFlow.value.orEmpty(),
        manuallyStopped = SingBoxService.isManuallyStopped,
        chainLabel = commandManager.chainLabel
    )
}

internal fun SingBoxService.publishEstablishedTunReadiness() {
    val ownedVpnNetwork = foreignVpnMonitor.findOwnedVpnNetwork(applicationInfo.uid)
    foreignVpnMonitor.setOwnedVpnNetwork(ownedVpnNetwork)
    val ownedHandle = ownedVpnNetwork?.networkHandle ?: 0L
    val plan = coreManager.appliedPerAppVpnPlan()
    val (alwaysOnPackage, lockdown) = coreManager.alwaysOnVpnStatus()
    SingBoxIpcHub.updateReadiness { readiness ->
        val updated = readiness.copy(
            tunEstablished = coreManager.isVpnInterfaceValid(),
            routingScope = "${plan.mode}:allowed=${plan.appliedAllowedPackages.size}:" +
                "excluded=${plan.appliedDisallowedPackages.size}:skipped=${plan.skippedPackages.size}:" +
                "browser=${plan.browserCoverage}",
            lockdownStatus = when {
                lockdown && alwaysOnPackage == packageName -> com.mubox.app.ipc.VpnLockdownStatus.ENABLED
                alwaysOnPackage == packageName -> com.mubox.app.ipc.VpnLockdownStatus.DISABLED
                else -> com.mubox.app.ipc.VpnLockdownStatus.UNKNOWN
            },
            lastReadinessReason = if (ownedVpnNetwork == null) {
                "tun_established_owner_pending"
            } else {
                "tun_established"
            }
        )
        if (ownedVpnNetwork != null) {
            updated.observeVpnNetwork(
                ownership = VpnNetworkOwnership.OWNED,
                networkHandle = ownedHandle,
                serviceState = serviceState
            )
        } else {
            updated.copy(status = updated.resolveVpnStatus(canBeReady = false))
        }
    }
}

internal fun SingBoxService.requestRemoteStateUpdate(force: Boolean) {
    val now = SystemClock.elapsedRealtime()
    val last = lastRemoteStateUpdateAtMs.get()

    if (force) {
        lastRemoteStateUpdateAtMs.set(now)
        remoteStateUpdateJob?.cancel()
        remoteStateUpdateJob = null
        notifyRemoteStateNow()
        return
    }

    val delayMs = (remoteStateUpdateDebounceMs - (now - last)).coerceAtLeast(0L)
    if (delayMs <= 0L) {
        lastRemoteStateUpdateAtMs.set(now)
        remoteStateUpdateJob?.cancel()
        remoteStateUpdateJob = null
        notifyRemoteStateNow()
        return
    }

    if (remoteStateUpdateJob?.isActive == true) return
    remoteStateUpdateJob = serviceScope.launch {
        delay(delayMs)
        lastRemoteStateUpdateAtMs.set(SystemClock.elapsedRealtime())
        notifyRemoteStateNow()
    }
}
