@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons")

package com.mubox.app.service

import android.content.Intent
import android.net.NetworkCapabilities
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.mubox.app.core.BoxWrapperManager
import com.mubox.app.core.physicalNetworkTransportLabel
import com.mubox.app.core.SelectorManager
import com.mubox.app.ipc.SingBoxIpcHub
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.AppSettings
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.*
import com.mubox.app.repository.LogRepository
import com.mubox.app.repository.MeteredNodeConfigGuard
import com.mubox.app.repository.SettingsRepository
import com.mubox.app.service.manager.PlatformInterfaceImpl
import com.mubox.app.service.manager.RecoveryIntentLease
import com.mubox.app.service.manager.SameNodeFailureLayer
import com.mubox.app.service.manager.SameNodeRecoveryCoordinator
import com.mubox.app.service.manager.SameNodeRecoveryOutcome
import com.mubox.app.service.manager.SameNodeRecoveryPermit
import com.mubox.app.service.manager.SameNodeRecoveryStage
import com.mubox.app.service.manager.SameNodeRecoveryVerification
import com.mubox.app.service.manager.ServiceStateHolder
import com.mubox.app.service.manager.TimedProbeResult
import com.mubox.app.service.manager.UrlTestTagMatcher
import com.mubox.app.service.manager.probePhysicalDns
import com.mubox.app.service.manager.toProbeDiagnosticFields
import com.mubox.app.service.network.TrafficMonitor
import com.mubox.app.service.notification.VpnNotificationManager
import com.mubox.app.utils.L
import com.mubox.app.utils.dns.DnsResolveStore
import com.mubox.app.utils.dns.DnsResolver
import com.mubox.app.utils.ExitIpFetcher
import com.mubox.app.utils.NetworkClient
import com.mubox.app.utils.perf.BackgroundResourceGuard
import com.mubox.app.utils.perf.ResourceGuardRegistration
import com.mubox.app.utils.perf.ResourceGuardOwner
import com.mubox.app.utils.perf.isResourceRecoveryBudgetError
import io.nekohasekai.libbox.*
import java.io.File
import kotlin.math.absoluteValue
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private const val STOP_FOREGROUND_REMOVE = android.app.Service.STOP_FOREGROUND_REMOVE

internal fun SingBoxService.initializeStartupNodeLabel(configPath: String, explicitTag: String? = pendingNodeName) {
    val startupTag = runCatching {
        resolveStartupProxyTag(configPath, gson, explicitTag)
    }.onFailure { e ->
        Log.w(SingBoxService.TAG, "Failed to resolve startup node label", e)
    }.getOrNull()
    realTimeNodeName = null
    VpnStateStore.setActiveLabel(null)
    Log.i(SingBoxService.TAG, "Startup selection pending kernel confirmation: ${startupTag ?: "(none)"}")
}

internal fun SingBoxService.updateServiceState(state: ServiceState) {
    if (state == ServiceState.STARTING) {
        SingBoxService.setLastError(null)
        VpnStateStore.setLastError(null)
    }
    if (serviceState == state) return
    serviceState = state
    when (state) {
        ServiceState.STARTING -> {
            activeVpnSessionId = vpnSessionGeneration.incrementAndGet()
            SingBoxIpcHub.updateReadiness { readiness ->
                readiness.beginVpnSession(
                    serviceInstanceId = SingBoxIpcHub.serviceInstanceId(),
                    sessionId = activeVpnSessionId
                )
            }
        }
        ServiceState.STOPPED -> SingBoxIpcHub.updateReadiness { readiness ->
            com.mubox.app.ipc.DataPlaneReadinessSnapshot.stopped(
                serviceInstanceId = readiness.serviceInstanceId
            ).copy(lastReadinessReason = "service_stopped")
        }
        else -> Unit
    }
    if (state == ServiceState.RUNNING) {
        startResourceGuard()
    }
    requestRemoteStateUpdate(force = true)
}

internal fun SingBoxService.currentServiceStateRuntime(): ServiceState = serviceState

internal fun SingBoxService.forceStopProcess(reason: String) {
    val manuallyStopped = VpnStateStore.isManuallyStopped()
    Log.e(SingBoxService.TAG, "Force stopping VPN process reason=$reason manuallyStopped=$manuallyStopped")
    runCatching {
        cancelResourceGuard()
        SingBoxService.isRunning = false
        SingBoxService.isStarting = false
        NetworkClient.onVpnStateChanged(false)
        VpnTileService.persistVpnState(false)
        VpnStateStore.clearRuntimeState(preserveLastError = manuallyStopped)
        if (manuallyStopped) {
            VpnStateStore.setMode(VpnStateStore.CoreMode.NONE)
            if (VpnStateStore.getStopOwnerMode() == VpnStateStore.CoreMode.VPN) {
                VpnStateStore.clearStopOwnerMode()
            }
            VpnStateStore.clearRecoveryClaim()
        }
        VpnTileService.persistVpnPending("")
        updateServiceState(ServiceState.STOPPED)
        updateTileState()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
    }.onFailure { error ->
        Log.e(SingBoxService.TAG, "Failed to persist force-stop state", error)
    }
    stopSelf()
    Process.killProcess(Process.myPid())
}

@Suppress("CognitiveComplexMethod")
internal fun SingBoxService.startResourceGuard() {
    val registration = ResourceGuardRegistration(
        ownerId = resourceGuardOwnerId,
        generation = resourceGuardGeneration.incrementAndGet()
    )
    resourceGuardRegistration = registration
    BackgroundResourceGuard.start(this, serviceScope, registration, object : ResourceGuardOwner {
        override fun isRecoveryAllowed(): Boolean {
            return !VpnStateStore.isManuallyStopped() &&
                VpnStateStore.getMode() == VpnStateStore.CoreMode.VPN &&
                isResourceRecoveryLeaseCurrent()
        }

        override fun connectionAttributionSnapshot() = commandManager.connectionAttributionSnapshot()

        override fun isPowerSaving(): Boolean = backgroundPowerManager.isPowerSaving

        override fun restartCore(reason: String, attemptId: Long): Boolean {
            if (!BackgroundResourceGuard.isRecoveryAttemptActive(resourceGuardOwnerId, attemptId)) return false
            val configPath = SingBoxService.lastConfigPath
                ?.takeIf { File(it).isFile }
                ?: File(filesDir, "running_config.json").takeIf(File::isFile)?.absolutePath
                ?: return false
            LogRepository.getInstance().addAlwaysLog("WARN recovery resource_exhausted restart=$reason")
            val recoveryIntentLease = claimResourceRecoveryIntent(attemptId) ?: return false
            if (!BackgroundResourceGuard.isRecoveryAttemptActive(resourceGuardOwnerId, attemptId)) {
                clearResourceRecoveryIntent(recoveryIntentLease)
                return false
            }
            return performFullRestart(configPath, recoveryIntentLease)
        }

        override fun recycleProcess(reason: String) {
            synchronized(this@startResourceGuard) {
                if (VpnStateStore.isManuallyStopped() ||
                    VpnStateStore.getMode() != VpnStateStore.CoreMode.VPN ||
                    !isResourceRecoveryLeaseCurrent()
                ) {
                    return
                }
                if (SingBoxIpcHub.currentReadiness().lockdownStatus !=
                    com.mubox.app.ipc.VpnLockdownStatus.ENABLED
                ) {
                    publishBudgetExhausted("process_reclaim_blocked_without_lockdown:$reason")
                    SingBoxIpcHub.updateReadiness { readiness ->
                        readiness.copy(
                            status = com.mubox.app.ipc.DataPlaneStatus.FAILED_BLOCKED,
                            coreReady = false,
                            selectorReady = false,
                            recoveryActive = false,
                            lastReadinessReason = "process_reclaim_requires_lockdown"
                        )
                    }
                    return
                }
                val configPath = SingBoxService.lastConfigPath
                    ?.takeIf { File(it).isFile }
                    ?: File(filesDir, "running_config.json").takeIf(File::isFile)?.absolutePath
                    ?: run {
                        publishBudgetExhausted("missing_config:$reason")
                        return
                    }
                LogRepository.getInstance()
                    .addAlwaysLog("ERROR recovery resource_exhausted recycle_process=$reason")
                recycleBackgroundProcess(
                    this@startResourceGuard,
                    Intent(this@startResourceGuard, SingBoxService::class.java).apply {
                        action = SingBoxService.ACTION_START
                        putExtra(SingBoxService.EXTRA_CONFIG_PATH, configPath)
                        putExtra(SingBoxService.EXTRA_RECOVERY, true)
                    }
                )
            }
        }

        override fun publishBudgetExhausted(reason: String) {
            synchronized(this@startResourceGuard) {
                if (VpnStateStore.isManuallyStopped() ||
                    VpnStateStore.getMode() != VpnStateStore.CoreMode.VPN ||
                    !isResourceRecoveryLeaseCurrent()
                ) {
                    return
                }
                val message = "Resource recovery budget exhausted: $reason"
                SingBoxService.setLastError(message)
                LogRepository.getInstance().addAlwaysLog("ERROR recovery resource_exhausted $message")
                requestNotificationUpdate(force = true)
                requestRemoteStateUpdate(force = true)
            }
        }

        override fun clearBudgetExhaustedError() {
            synchronized(this@startResourceGuard) {
                if (!isResourceRecoveryBudgetError(SingBoxService.lastErrorFlow.value)) return
                SingBoxService.setLastError(null)
                if (isResourceRecoveryBudgetError(VpnStateStore.getLastError())) {
                    VpnStateStore.setLastError(null)
                }
                requestNotificationUpdate(force = true)
                requestRemoteStateUpdate(force = true)
            }
        }
    })
}

internal fun SingBoxService.detachResourceGuard(attemptId: Long) {
    resourceGuardRegistration?.let { BackgroundResourceGuard.detach(it, attemptId) }
    resourceGuardRegistration = null
}

internal fun SingBoxService.cancelResourceGuard() {
    BackgroundResourceGuard.cancelOwner(resourceGuardOwnerId)
    resourceGuardRegistration = null
    clearResourceRecoveryIntent(synchronized(this) { pendingRecoveryIntentLease })
}

internal fun SingBoxService.isResourceRecoveryLeaseCurrent(): Boolean {
    val lease = pendingRecoveryIntentLease ?: return false
    return lease.allowsResourceClaim && ServiceStateHolder.isRecoveryIntentCurrent(lease)
}

internal fun SingBoxService.claimResourceRecoveryIntent(attemptId: Long): RecoveryIntentLease? {
    return synchronized(this) {
        if (VpnStateStore.isManuallyStopped() ||
            VpnStateStore.getMode() != VpnStateStore.CoreMode.VPN ||
            !isResourceRecoveryLeaseCurrent()
        ) {
            return@synchronized null
        }
        val lease = ServiceStateHolder.claimResourceRecoveryIntent(resourceGuardOwnerId, attemptId)
            ?: return@synchronized null
        pendingRecoveryIntentLease = lease
        lease
    }
}

internal fun SingBoxService.setNonResourceRecoveryIntent(preserve: Boolean): RecoveryIntentLease = synchronized(this) {
    ServiceStateHolder.setRecoveryIntentOnFailure(preserve).also { lease ->
        pendingRecoveryIntentLease = lease
    }
}

internal fun SingBoxService.clearResourceRecoveryIntent(lease: RecoveryIntentLease?) {
    lease ?: return
    synchronized(this) {
        if (pendingRecoveryIntentLease !== lease) return
        val ownedAttemptId = lease.attemptId ?: return
        if (ServiceStateHolder.clearResourceRecoveryIntent(resourceGuardOwnerId, ownedAttemptId, lease) &&
            pendingRecoveryIntentLease === lease
        ) {
            pendingRecoveryIntentLease = null
        }
    }
}

internal fun SingBoxService.completeRecoveryIntentOnSuccess(lease: RecoveryIntentLease): Boolean = synchronized(this) {
    val baseline = ServiceStateHolder.completeRecoveryIntentOnSuccess(lease) ?: return@synchronized false
    if (pendingRecoveryIntentLease === lease) pendingRecoveryIntentLease = baseline
    true
}

/**
 *
 * @return true if hot switch triggered successfully, false if restart is needed
 *
 * 核心原理:
 * PROXY selector 固定使用 interrupt_exist_connections=false。
 * 内核确认新选择后主动关闭旧连接，防止旧节点的 TCP、QUIC 和复用连接继续产生流量。
 */

internal suspend fun SingBoxService.hotSwitchNode(nodeTag: String): Boolean {
    if (!coreManager.isServiceRunning() || !SingBoxService.isRunning) return false

    try {
        L.connection("HotSwitch", "Starting switch to: $nodeTag")

        // Step 1: 唤醒核心
        coreManager.wakeService()
        L.step("HotSwitch", 1, 2, "Called wakeService()")

        L.step("HotSwitch", 2, 2, "Calling SelectorManager.switchNode...")

        when (val result = SelectorManager.switchNode(nodeTag)) {
            is SelectorManager.SwitchResult.Success -> {
                val connectionsClosed = commandManager.closeConnections()
                if (!connectionsClosed) {
                    L.warn("HotSwitch", "Kernel selected $nodeTag but old connections could not be closed")
                    return false
                }
                L.result("HotSwitch", true, "Switched to $nodeTag via ${result.method}")
                requestNotificationUpdate(force = true)
                return true
            }
            is SelectorManager.SwitchResult.NeedRestart -> {
                L.warn("HotSwitch", "Need restart: ${result.reason}")
                // 需要完整重启，返回 false 让调用者处理
                return false
            }
        }
    } catch (e: Exception) {
        L.error("HotSwitch", "Unexpected exception", e)
        return false
    }
}

internal fun SingBoxService.cacheUidToPackage(uid: Int, pkg: String) {
    if (uid <= 0 || pkg.isBlank()) return
    uidToPackageCache[uid] = UidPackageCacheEntry(
        packageName = pkg,
        cachedAtMs = SystemClock.elapsedRealtime()
    )
    if (uidToPackageCache.size > maxUidToPackageCacheSize) {
        uidToPackageCache.clear()
    }
}

internal fun SingBoxService.getCachedPackageForUid(uid: Int): String? {
    val entry = uidToPackageCache[uid] ?: return null
    if (!PlatformInterfaceImpl.isUidPackageCacheFresh(entry.cachedAtMs, SystemClock.elapsedRealtime())) {
        uidToPackageCache.remove(uid, entry)
        return null
    }
    return entry.packageName
}

internal fun SingBoxService.handleDefaultNetworkChanged() {
    val serviceUnavailable = !SingBoxService.isRunning || SingBoxService.isStarting
    val shutdownInProgress = isStopping || SingBoxService.isManuallyStopped
    if (serviceUnavailable || shutdownInProgress) {
        Log.d(SingBoxService.TAG, "Default network reset skipped because service is not runnable")
        return
    }

    lastAutoFailoverNetworkEventAtMs = System.currentTimeMillis()
    val reset = BoxWrapperManager.resetNetwork()
    Log.i(SingBoxService.TAG, "Default physical network changed, core reset=$reset")
}

internal fun SingBoxService.handleTrafficUpdateForAutoFailover(snapshot: TrafficMonitor.TrafficSnapshot) {
    val totalSpeed = snapshot.uploadSpeed + snapshot.downloadSpeed
    if (!SingBoxService.shouldRecordMeaningfulTrafficForAutoFailover(totalSpeed)) {
        return
    }
    lastMeaningfulTrafficAtMs = System.currentTimeMillis()
}

internal fun SingBoxService.handleKernelLogForHealthSignal(message: String) {
    val signal = healthSignalAggregator.observeKernelLog(
        line = message,
        nowMs = SystemClock.elapsedRealtime()
    ) ?: return

    LogRepository.getInstance().addAlwaysLog(HealthSignalAggregator.buildSummary(signal))
    when (signal.kind) {
        HealthSignalKind.RESOURCE_EXHAUSTED -> {
            handleResourceExhaustionSignal("kernel_emfile")
            return
        }
        HealthSignalKind.ACTIVE_PROBE_FAILED -> {
            handleActiveOutboundFailure(signal)
            return
        }
        HealthSignalKind.REMOTE_DNS_TIMEOUT -> {
            // L2: remote-DNS fallback owns this signal when it can act (or a
            // switch is already decided/in flight). Gate BEFORE the
            // notification / failover-escalation fall-through below.
            val settings = remoteDnsSettings()
            val nowWallMs = System.currentTimeMillis()
            val inGracePeriod = isAutoFailoverStartupGracePeriod(nowWallMs) ||
                isAutoFailoverNetworkGracePeriod(nowWallMs)
            // Mirrors NodeAutoFailoverPolicy.resolveAutoFailoverTrafficSignalAtMs:
            // a health fast-path signal while the app is in the foreground
            // counts as recent-traffic evidence (otherwise a dead network
            // would starve lastMeaningfulTrafficAtMs and block the switch
            // forever, since failing queries produce no successful traffic).
            val hasRecentTraffic =
                NodeAutoFailoverPolicy.hasRecentMeaningfulTraffic(lastMeaningfulTrafficAtMs, nowWallMs) ||
                    isAppInForeground
            if (
                RemoteDnsHealthMonitor.shouldPreferDnsFallback(
                    signal,
                    settings,
                    SystemClock.elapsedRealtime(),
                    inGracePeriod,
                    hasRecentTraffic
                )
            ) {
                RemoteDnsHealthMonitor.onRemoteDnsTimeout(
                    signal = signal,
                    settings = settings,
                    scope = serviceScope,
                    canSwitchNow = { remoteDnsCanSwitchNow() },
                    onSwitchRequested = { target -> executeRemoteDnsSwitch(target) }
                )
                return
            }
        }
    }

    val runningConfig = loadLastRunningConfig()
    val currentProxyTag = resolveCurrentProxyOutboundTag()
    if (runningConfig != null) {
        notifySingleNodeRouteFailureIfNeeded(signal, currentProxyTag, runningConfig)
    }
    val isMainProxyFailure = runningConfig == null ||
        SingBoxService.shouldSubmitMainAutoFailoverForDnsSignal(
            dnsServerTag = signal.dnsServerTag,
            currentProxyTag = currentProxyTag,
            config = runningConfig
        )
    if (isMainProxyFailure) {
        notifyMainNodeFailureIfNeeded(currentProxyTag)
    }
}

internal fun SingBoxService.handleActiveOutboundFailure(signal: HealthSignal) {
  try {
    val failureTag = signal.outboundTag?.trim().orEmpty()
    LogRepository.getInstance().addAlwaysLog(
        "INFO recovery detour_front_switch_entry failed=$failureTag failures=${signal.failureCount}"
    )
    val runningConfig = loadLastRunningConfig()
    val currentProxyTag = resolveCurrentProxyOutboundTag()
    val isDirectOutboundFailure = runningConfig?.let {
        SingBoxService.isDirectOutboundFailure(failureTag, it)
    } == true
    if (failureTag.isBlank() || runningConfig == null) {
        LogRepository.getInstance().addAlwaysLog(
            "WARN recovery detour_front_switch_skipped failed=$failureTag " +
                "selected=${currentProxyTag.orEmpty()} failures=${signal.failureCount} " +
                "reason=${if (failureTag.isBlank()) "blank_failure_tag" else "no_running_config"}"
        )
        notifyMainNodeFailureIfNeeded(currentProxyTag ?: failureTag)
        return
    }
    if (isDirectOutboundFailure) {
        LogRepository.getInstance().addAlwaysLog(
            "INFO recovery direct_outbound_failure outbound=$failureTag " +
                "selected=${currentProxyTag.orEmpty()} failures=${signal.failureCount} " +
                "notification=skipped guard=skipped reason=shared_direct_app_traffic"
        )
        return
    }
    // detour-auto 前置失败：先尝试切到另一前置成员，不关连接、不
    // quarantine、不发单节点异常通知。selectOutbound 对 urltest 组未必
    // 被内核接受，以 GROUP 选中变化 ack 为准（switchNode 内部确认）；
    // 切换失败/超时才落主节点失败通知（去抖），内核 10m urltest 兜底。
    val detourPlan = SingBoxService.resolveDetourSwitchPlan(
        failureTag, currentProxyTag, runningConfig
    )
    if (detourPlan != null) {
        attemptDetourFrontSwitch(detourPlan, signal.failureCount, signal.errorKinds)
        return
    }
    if (SingBoxService.shouldRecoverMainOutboundFailure(failureTag, currentProxyTag, runningConfig)) {
        LogRepository.getInstance().addAlwaysLog(
            "WARN recovery detour_front_switch_skipped failed=$failureTag " +
                "selected=${currentProxyTag.orEmpty()} failures=${signal.failureCount} " +
                "reason=no_detour_plan"
        )
        // 出口本身或单选前置（无组可切）失败：主路径处置，不关连接。
        notifyMainNodeFailureIfNeeded(currentProxyTag ?: failureTag)
        return
    }

    val guardTriggered = commandManager.handleOutboundFailureBurst(
        outboundTag = failureTag,
        failureCount = signal.failureCount,
        nowMs = SystemClock.elapsedRealtime()
    )
    notifySingleNodeRouteFailureIfNeeded(failureTag)
    LogRepository.getInstance().addAlwaysLog(
        "WARN recovery app_route_failure outbound=$failureTag selected=${currentProxyTag.orEmpty()} " +
            "guard=$guardTriggered scope=failed_outbound_only"
    )
  } catch (error: Exception) {
    // 入口异常绝不静默吞：日志是真机判定切换是否触发的唯一依据。
    LogRepository.getInstance().addAlwaysLog(
        "WARN recovery detour_front_switch_failed failed=${signal.outboundTag.orEmpty()} " +
            "reason=exception:${error.javaClass.simpleName}:${error.message.orEmpty().take(120)}"
    )
  }
}

internal fun SingBoxService.attemptDetourFrontSwitch(
    plan: SingBoxService.Companion.DetourSwitchPlan,
    failureCount: Int,
    errorKinds: Set<TransportErrorKind> = emptySet(),
    // 回前台恢复专用：探针刚实测链路坏，绕过后台冷却立即切；
    // staleConnectionIds 是回前台触发时刻的存量连接快照，切换
    // 成功后只关这些（钉在坏前置上的死连接），回前台后新建的
    // 连接不在快照内，正常下载不受影响。后台信号走默认参数，
    // 行为与改前完全一致（守冷却、不关连接）。
    foregroundRecovery: Boolean = false,
    staleConnectionIds: Set<String> = emptySet()
) {
    val errorField = HealthSignalAggregator.formatErrorKinds(errorKinds)
    val selectorSelected = commandManager.getSelectedOutbound(plan.groupTag)
    val currentFront = if (plan.autoTag.isNotBlank() &&
        UrlTestTagMatcher.normalizeTag(selectorSelected.orEmpty()) ==
        UrlTestTagMatcher.normalizeTag(plan.autoTag)
    ) commandManager.getSelectedOutbound(plan.autoTag) else selectorSelected
    // 组本身失败（前置域名解析超时）时当前前置正是故障前置，不能以
    // already_switched 跳过；只有失败的是具体成员且当前已是另一成员
    // 才说明内核 urltest 已真切换。
    if (!plan.isGroupFailure() && !currentFront.isNullOrBlank() &&
        UrlTestTagMatcher.normalizeTag(currentFront) !=
        UrlTestTagMatcher.normalizeTag(plan.failedTag) &&
        plan.memberTags.any { member ->
            UrlTestTagMatcher.normalizeTag(member) ==
                UrlTestTagMatcher.normalizeTag(currentFront)
        }
    ) {
        // 内核 urltest 已切到另一前置：不重复处置，等 GROUP 标签同步。
        LogRepository.getInstance().addAlwaysLog(
            "INFO recovery detour_front_already_switched group=${plan.groupTag} " +
                "failed=${plan.failedTag} current=$currentFront failures=$failureCount " +
                "error=$errorField"
        )
        // 回前台恢复时前置虽已切好，存量连接仍钉在旧前置上：
        // 只关触发时刻快照的存量，让浏览器在新前置上重试。
        if (ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = foregroundRecovery,
                probeFailed = true,
                staleConnectionCount = staleConnectionIds.size
            )
        ) {
            serviceScope.launch {
                val closed = commandManager.closeConnectionsById(staleConnectionIds)
                LogRepository.getInstance().addAlwaysLog(
                    "INFO recovery detour_front_stale_closed group=${plan.groupTag} " +
                        "stale=${staleConnectionIds.size} closed=${closed.size} " +
                        "reason=foreground_already_switched"
                )
            }
        }
        return
    }
    val target = plan.targetTag(currentFront)
    if (target == null) {
        LogRepository.getInstance().addAlwaysLog(
            "WARN recovery detour_front_switch_skipped group=${plan.groupTag} " +
                "failed=${plan.failedTag} target= failures=$failureCount " +
                "error=$errorField reason=no_target"
        )
        return
    }
    // 独立记账表（不借通知去抖表）：检查+预留在同一临界区，
    // 并发信号只放行一次尝试。预留完整冷却，失败再回滚短冷却。
    val now = SystemClock.elapsedRealtime()
    val remainingMs = synchronized(detourFrontSwitchNextAllowedAtMs) {
        val remaining = SingBoxService.detourSwitchCooldownRemainingMs(
            detourFrontSwitchNextAllowedAtMs[plan.groupTag],
            now
        )
        if (remaining == 0L) {
            detourFrontSwitchNextAllowedAtMs[plan.groupTag] =
                SingBoxService.detourSwitchAttemptNextAllowedAtMs(now)
        }
        remaining
    }
    if (remainingMs > 0L) {
        if (ForegroundRecoveryPolicy.shouldBypassDetourCooldown(
                foregroundRecovery = foregroundRecovery,
                probeFailed = true
            )
        ) {
            // 回前台探针刚实测失败：后台冷却不该挡住用户眼前的
            // 恢复。绕过并重记冷却（探针自身 60s 去抖，不会连环切），
            // 绕过原因落日志，不静默。
            synchronized(detourFrontSwitchNextAllowedAtMs) {
                detourFrontSwitchNextAllowedAtMs[plan.groupTag] =
                    SingBoxService.detourSwitchAttemptNextAllowedAtMs(now)
            }
            LogRepository.getInstance().addAlwaysLog(
                "INFO recovery detour_front_switch_cooldown_bypass group=${plan.groupTag} " +
                    "failed=${plan.failedTag} target=$target failures=$failureCount " +
                    "error=$errorField reason=foreground_probe_failed remaining_ms=$remainingMs"
            )
        } else {
            LogRepository.getInstance().addAlwaysLog(
                "WARN recovery detour_front_switch_skipped group=${plan.groupTag} " +
                    "failed=${plan.failedTag} target=$target failures=$failureCount " +
                    "error=$errorField reason=cooldown remaining_ms=$remainingMs"
            )
            return
        }
    }
    serviceScope.launch {
        try {
            val result = SelectorManager.switchNode(
                plan.groupTag,
                target,
                plan.memberTags,
                confirmationTimeoutMs =
                    SingBoxService.DETOUR_FRONT_SWITCH_CONFIRMATION_TIMEOUT_MS
            )
            when (result) {
                is SelectorManager.SwitchResult.Success -> {
                    // 回前台恢复：关掉触发时刻的存量连接（钉坏前置
                    // 等超时的死连接），新连接走新前置；后台切换
                    // 保持原样不关连接，避免打断正常使用中的下载。
                    val closeStale = ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                        foregroundRecovery = foregroundRecovery,
                        probeFailed = true,
                        staleConnectionCount = staleConnectionIds.size
                    )
                    val closedStale = if (closeStale) {
                        commandManager.closeConnectionsById(staleConnectionIds).size
                    } else {
                        0
                    }
                    LogRepository.getInstance().addAlwaysLog(
                        "INFO recovery detour_front_switched group=${plan.groupTag} " +
                            "failed=${plan.failedTag} target=$target failures=$failureCount " +
                            "error=$errorField " +
                            if (closeStale) {
                                "note=stale_connections_closed stale=${staleConnectionIds.size} " +
                                    "closed=$closedStale reason=foreground_probe_failed"
                            } else {
                                "note=existing_connections_keep_old_front"
                            }
                    )
                    // 钉住好前置 10m 后回 urltest auto 重新优选，
                    // 避免永久失去自动低延迟切换。
                    if (plan.autoTag.isNotBlank()) {
                        delay(10 * 60_000L)
                        val back = SelectorManager.switchNode(
                            plan.groupTag, plan.autoTag,
                            listOf(plan.autoTag) + plan.memberTags,
                            confirmationTimeoutMs =
                                SingBoxService.DETOUR_FRONT_SWITCH_CONFIRMATION_TIMEOUT_MS
                        )
                        LogRepository.getInstance().addAlwaysLog(
                            "INFO recovery detour_front_returned_auto group=${plan.groupTag} " +
                                "auto=${plan.autoTag} result=${back.javaClass.simpleName}"
                        )
                    }
                }
                is SelectorManager.SwitchResult.NeedRestart -> {
                    // 失败回滚冷却到 10s：下一次失败信号即可重试，
                    // 不等内核 10m urltest（仍作兜底）。
                    synchronized(detourFrontSwitchNextAllowedAtMs) {
                        detourFrontSwitchNextAllowedAtMs[plan.groupTag] =
                            SingBoxService.detourSwitchFailureNextAllowedAtMs(
                                SystemClock.elapsedRealtime()
                            )
                    }
                    LogRepository.getInstance().addAlwaysLog(
                        "WARN recovery detour_front_switch_failed group=${plan.groupTag} " +
                            "failed=${plan.failedTag} target=$target reason=${result.reason} " +
                            "error=$errorField " +
                            "retry_in_ms=${SingBoxService.DETOUR_FRONT_SWITCH_FAILURE_RETRY_MS} " +
                            "fallback=kernel_urltest_10m"
                    )
                    // 通知 key 统一出口：与出口自身失败同 key 去抖，
                    // 同一故障不双通知（无 exitTag 的预热路径退回
                    // failedTag）。
                    notifyMainNodeFailureIfNeeded(
                        plan.exitTag.ifBlank { plan.failedTag }
                    )
                }
            }
        } catch (error: CancellationException) {
            synchronized(detourFrontSwitchNextAllowedAtMs) {
                detourFrontSwitchNextAllowedAtMs[plan.groupTag] =
                    SingBoxService.detourSwitchFailureNextAllowedAtMs(
                        SystemClock.elapsedRealtime()
                    )
            }
            throw error
        }
    }
}

internal fun SingBoxService.handleResourceExhaustionSignal(reason: String) {
    autoFailoverJob?.cancel()
    autoFailoverJob = null
    autoFailoverCandidateCache.clear()
    nodeFailureScorer.clear()
    val registration = resourceGuardRegistration ?: run {
        startResourceGuard()
        resourceGuardRegistration
    }
    if (registration != null) {
        BackgroundResourceGuard.signalResourceExhaustion(registration, reason)
    } else {
        LogRepository.getInstance().addAlwaysLog(
            "ERROR recovery resource_exhausted stage=guard_registration_failed reason=$reason"
        )
    }
}

internal fun SingBoxService.notifySingleNodeRouteFailureIfNeeded(
    signal: HealthSignal,
    currentProxyTag: String?,
    runningConfig: SingBoxConfig
) {
    val failureTag = SingBoxService.resolveSingleNodeRouteFailureTag(
        dnsServerTag = signal.dnsServerTag,
        currentProxyTag = currentProxyTag,
        config = runningConfig
    ) ?: return

    notifySingleNodeRouteFailureIfNeeded(failureTag)
}

internal fun SingBoxService.notifySingleNodeRouteFailureIfNeeded(failureTag: String) {

    val now = SystemClock.elapsedRealtime()
    val lastNotifyAt = singleNodeRouteFailureNotificationTimes[failureTag] ?: 0L
    if (!SingBoxService.shouldNotifySingleNodeRouteFailure(failureTag, lastNotifyAt, now)) {
        return
    }
    singleNodeRouteFailureNotificationTimes[failureTag] = now

    val configRepository = ConfigRepository.getInstance(this@notifySingleNodeRouteFailureIfNeeded)
    val displayName = configRepository.resolveNodeNameFromOutboundTag(failureTag) ?: failureTag
    val message = SingBoxService.buildSingleNodeRouteFailureNotificationText(displayName)
    LogRepository.getInstance().addLog("WARN: $message")

    val notificationId = 2600 + (failureTag.hashCode().absoluteValue % 500)
    val notification = notificationManager.createStartingNotification(message)
    notificationManager.showTemporaryNotification(notificationId, notification)
    serviceScope.launch {
        delay(8000)
        notificationManager.cancelNotification(VpnNotificationManager.NOTIFICATION_ID + notificationId)
    }
}

internal fun SingBoxService.notifyMainNodeFailureIfNeeded(nodeTag: String?) {
    val safeTag = nodeTag?.trim()?.takeIf { it.isNotBlank() } ?: "PROXY"
    val notificationKey = "main:$safeTag"
    val now = SystemClock.elapsedRealtime()
    val lastNotifyAt = singleNodeRouteFailureNotificationTimes[notificationKey] ?: 0L
    if (!SingBoxService.shouldNotifySingleNodeRouteFailure(notificationKey, lastNotifyAt, now)) {
        return
    }
    singleNodeRouteFailureNotificationTimes[notificationKey] = now

    val configRepository = ConfigRepository.getInstance(this@notifyMainNodeFailureIfNeeded)
    val displayName = configRepository.resolveNodeNameFromOutboundTag(safeTag) ?: safeTag
    val message = SingBoxService.buildMainNodeFailureNotificationText(displayName)
    LogRepository.getInstance().addAlwaysLog("ERROR: $message")

    val notificationId = 3100 + (notificationKey.hashCode().absoluteValue % 500)
    val notification = notificationManager.createStartingNotification(message)
    notificationManager.showTemporaryNotification(notificationId, notification)
    serviceScope.launch {
        delay(8000)
        notificationManager.cancelNotification(VpnNotificationManager.NOTIFICATION_ID + notificationId)
    }
}

@Suppress("CognitiveComplexMethod", "ComplexCondition")
internal fun SingBoxService.submitSameNodeRecovery(layer: SameNodeFailureLayer, trigger: String) {
    if (!SingBoxService.isRunning || SingBoxService.isStarting || isStopping || SingBoxService.isManuallyStopped) {
        return
    }
    // L2: never let a dns_remote_timeout same-node recovery (or its
    // BUDGET_EXHAUSTED / Failed escalation to node failover) race a DNS
    // fallback switch that is pending or in flight. No current caller passes
    // a dns_remote_timeout trigger in VPN mode, so this is a defensive guard;
    // the DNS signal path is gated in handleKernelLogForHealthSignal above.
    if (trigger.startsWith("dns_remote_timeout") && RemoteDnsHealthStore.switchInFlight) {
        Log.d(SingBoxService.TAG, "[SameNodeRecovery] ignored dns_remote_timeout during DNS fallback switch")
        return
    }
    if (autoFailoverJob?.isActive == true || !sameNodeRecoveryInFlight.compareAndSet(false, true)) {
        Log.d(SingBoxService.TAG, "[SameNodeRecovery] ignored because recovery/failover is already running")
        return
    }

    when (sameNodeRecoveryGate.acquire(SystemClock.elapsedRealtime())) {
        SameNodeRecoveryPermit.COOLDOWN -> {
            sameNodeRecoveryInFlight.set(false)
            LogRepository.getInstance().addAlwaysLog(
                "INFO recovery same_node skipped=cooldown layer=$layer trigger=$trigger"
            )
        }
        SameNodeRecoveryPermit.BUDGET_EXHAUSTED -> {
            sameNodeRecoveryInFlight.set(false)
            LogRepository.getInstance().addAlwaysLog(
                "WARN recovery same_node budget_exhausted layer=$layer trigger=$trigger escalate=auto_failover"
            )
            submitAutoFailoverSuspicion(trigger)
        }
        SameNodeRecoveryPermit.ACQUIRED -> {
            val recoveryJob = autoFailoverScope.launch(start = CoroutineStart.LAZY) {
                var escalateToFailover = false
                try {
                    val outcome = createSameNodeRecoveryCoordinator(layer, trigger).recover(layer)
                    escalateToFailover = outcome == SameNodeRecoveryOutcome.Failed
                    LogRepository.getInstance().addAlwaysLog(
                        "INFO recovery same_node completed layer=$layer trigger=$trigger outcome=$outcome"
                    )
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    escalateToFailover = true
                    Log.e(SingBoxService.TAG, "[SameNodeRecovery] failed", error)
                    LogRepository.getInstance().addAlwaysLog(
                        "ERROR recovery same_node exception=${error.javaClass.simpleName} " +
                            "message=${error.message.orEmpty()} layer=$layer trigger=$trigger"
                    )
                } finally {
                    sameNodeRecoveryInFlight.set(false)
                    val currentJob = coroutineContext[Job]
                    if (autoFailoverJob === currentJob) {
                        autoFailoverJob = null
                    }
                }
                if (escalateToFailover) {
                    submitAutoFailoverSuspicion(trigger)
                }
            }
            autoFailoverJob = recoveryJob
            recoveryJob.start()
        }
    }
}

internal fun SingBoxService.createSameNodeRecoveryCoordinator(
    layer: SameNodeFailureLayer,
    trigger: String
): SameNodeRecoveryCoordinator {
    return SameNodeRecoveryCoordinator(object : SameNodeRecoveryCoordinator.Actions {
        override fun hasPhysicalNetwork(): Boolean = hasValidatedPhysicalNetwork()

        override fun currentNodeTag(): String? = resolveCurrentProxyOutboundTag()

        override suspend fun closeConnections(): Boolean {
            healthSignalAggregator.clearDnsFailures()
            return commandManager.closeConnections()
        }

        override suspend fun resetNetwork(): Boolean {
            healthSignalAggregator.clearDnsFailures()
            return BoxWrapperManager.resetNetwork()
        }

        override suspend fun reloadCurrentConfig(): Boolean {
            healthSignalAggregator.clearDnsFailures()
            return reloadCurrentConfigForSameNodeRecovery()
        }

        override fun restartCurrentConfig(): Boolean {
            return restartCurrentConfigForSameNodeRecovery()
        }

        override suspend fun verify(
            nodeTag: String,
            layer: SameNodeFailureLayer
        ): SameNodeRecoveryVerification {
            return verifySameNodeRecovery(nodeTag, layer)
        }

        override fun record(stage: SameNodeRecoveryStage, verification: SameNodeRecoveryVerification?) {
            recordSameNodeRecoveryStage(stage, layer, trigger, verification)
        }
    })
}

internal suspend fun SingBoxService.verifySameNodeRecovery(
    nodeTag: String,
    layer: SameNodeFailureLayer
): SameNodeRecoveryVerification {
    delay(SingBoxService.SAME_NODE_RECOVERY_SETTLE_MS)
    val selectedTag = resolveCurrentProxyOutboundTag()
    val selectorMatches = !selectedTag.isNullOrBlank() &&
        UrlTestTagMatcher.normalizeTag(selectedTag) == UrlTestTagMatcher.normalizeTag(nodeTag)
    val probeHost = resolveSameNodeProbeHost()
    val probes = layeredNetworkHealthSampler.sample(
        physicalProbe = {
            TimedProbeResult(succeeded = hasValidatedPhysicalNetwork())
        },
        dnsProbe = {
            probePhysicalDns(
                network = getCurrentPhysicalNetwork(),
                host = probeHost,
                timeoutMs = SingBoxService.SAME_NODE_DNS_PROBE_TIMEOUT_MS
            )
        },
        proxyProbe = {
            val latency = probeAutoFailoverTargetLatency(nodeTag)
            TimedProbeResult(succeeded = latency != null, latencyMs = latency)
        }
    )
    val physicalNetworkHealthy = probes.physical.hasMajoritySuccess
    val proxyHealthy = physicalNetworkHealthy && selectorMatches && probes.proxy.hasMajoritySuccess
    val dnsFailures = healthSignalAggregator.recentRemoteDnsFailureCount(
        nowMs = SystemClock.elapsedRealtime(),
        windowMs = SingBoxService.SAME_NODE_RECOVERY_DNS_OBSERVE_MS
    )
    return SameNodeRecoveryVerification(
        physicalNetworkHealthy = physicalNetworkHealthy,
        selectorMatches = selectorMatches,
        dnsHealthy = proxyHealthy && dnsFailures == 0,
        proxyHealthy = proxyHealthy,
        probeAttempts = probes.proxy.attempts,
        probeFailures = probes.proxy.failures,
        physicalProbe = probes.physical,
        dnsProbe = probes.dns,
        proxyProbe = probes.proxy,
        remoteDnsFailures = dnsFailures
    ).also { verification ->
        if (layer == SameNodeFailureLayer.DNS && dnsFailures > 0) {
            Log.w(SingBoxService.TAG, "[SameNodeRecovery] DNS still failing count=$dnsFailures")
        }
    }
}

internal suspend fun SingBoxService.resolveSameNodeProbeHost(): String? {
    return runCatching {
        val settings = SettingsRepository.getInstance(applicationContext).settings.first()
        AppSettings.latencyTestUri(settings.latencyTestUrl).host.takeIf(String::isNotBlank)
    }.onFailure { error ->
        Log.w(SingBoxService.TAG, "[SameNodeRecovery] failed to resolve probe host", error)
    }.getOrNull()
}

internal suspend fun SingBoxService.reloadCurrentConfigForSameNodeRecovery(): Boolean {
    if (!SingBoxService.isRunning || isStopping) return false
    val configFile = resolveCurrentRuntimeConfigFile() ?: return false
    return runCatching {
        val configContent = withContext(Dispatchers.IO) { configFile.readText(Charsets.UTF_8) }
        MeteredNodeConfigGuard.requireRuntimeConfigAuthorized(
            configContent = configContent,
            selectedNodeId = VpnStateStore.getSelectedNodeId()
        )
        val settingsRepository = SettingsRepository.getInstance(applicationContext)
        settingsRepository.reloadFromStorage()
        val settings = settingsRepository.settings.first()
        coreManager.setCurrentSettings(settings)
        val startToken = coreManager.captureStartToken() ?: return false
        val runtimeConfig = prepareRuntimeConfigForLocalNetwork(configContent, settings)
        val reloaded = coreManager.hotReloadConfig(runtimeConfig, startToken).getOrThrow()
        if (reloaded) {
            commandManager.getCommandServer()?.let(BoxWrapperManager::init)
        }
        reloaded
    }.onFailure { error ->
        Log.w(SingBoxService.TAG, "[SameNodeRecovery] hot reload failed", error)
    }.getOrDefault(false)
}

internal fun SingBoxService.restartCurrentConfigForSameNodeRecovery(): Boolean {
    val configFile = resolveCurrentRuntimeConfigFile() ?: return false
    return performFullRestart(
        configPath = configFile.absolutePath,
        recoveryIntentLease = setNonResourceRecoveryIntent(false)
    )
}

internal fun SingBoxService.resolveCurrentRuntimeConfigFile(): File? {
    return SingBoxService.lastConfigPath
        ?.let(::File)
        ?.takeIf(File::isFile)
        ?: File(filesDir, "running_config.json").takeIf(File::isFile)
}

internal fun SingBoxService.hasValidatedPhysicalNetwork(): Boolean {
    val network = getCurrentPhysicalNetwork() ?: return false
    val capabilities = connectivityManager?.getNetworkCapabilities(network) ?: return false
    return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
        capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
}

internal fun SingBoxService.recordSameNodeRecoveryStage(
    stage: SameNodeRecoveryStage,
    layer: SameNodeFailureLayer,
    trigger: String,
    verification: SameNodeRecoveryVerification?
) {
    val probeLossPercent = verification?.let { result ->
        if (result.probeAttempts <= 0) 0 else result.probeFailures * 100 / result.probeAttempts
    }
    LogRepository.getInstance().addAlwaysLog(
        buildString {
            append("INFO recovery same_node stage=$stage ")
            append("phase=${if (verification == null) "action" else "verify"} ")
            append("layer=$layer trigger=$trigger ")
            append("network=${physicalNetworkSummary()} ")
            append("selected=${resolveCurrentProxyOutboundTag() ?: "(none)"} ")
            append("connections=${recentConnectionIds.size} ")
            append("dns=${verification?.dnsHealthy ?: "unknown"} ")
            append("proxy=${verification?.proxyHealthy ?: "unknown"} ")
            append("selector=${verification?.selectorMatches ?: "unknown"} ")
            append("probe_attempts=${verification?.probeAttempts ?: 0} ")
            append("probe_loss_pct=${probeLossPercent ?: -1} ")
            append(verification?.toProbeDiagnosticFields() ?: "remote_dns_failures=-1")
        }
    )
}

internal fun SingBoxService.physicalNetworkSummary(): String {
    val network = getCurrentPhysicalNetwork() ?: return "missing"
    val capabilities = connectivityManager?.getNetworkCapabilities(network) ?: return "unknown"
    val transport = when {
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
        else -> "other"
    }
    return "$transport:validated=${capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)}"
}

internal fun SingBoxService.submitAutoFailoverSuspicion(trigger: String) {
    if (autoFailoverJob?.isActive == true) {
        Log.d(SingBoxService.TAG, "[AutoFailover] suspicion ignored, job already running: $trigger")
        return
    }

    val now = System.currentTimeMillis()
    val context = NodeAutoFailoverPolicy.TriggerContext(
        isVpnRunning = SingBoxService.isRunning,
        isManuallyStopped = SingBoxService.isManuallyStopped,
        isAutoFailoverInFlight = autoFailoverJob?.isActive == true,
        inStartupGracePeriod = isAutoFailoverStartupGracePeriod(now),
        inNetworkChangeGracePeriod = isAutoFailoverNetworkGracePeriod(now),
        isProxyIdle = false,
        lastMeaningfulTrafficAtMs = SingBoxService.resolveAutoFailoverTrafficSignalAtMs(
            trigger = trigger,
            isAppInForeground = isAppInForeground,
            lastMeaningfulTrafficAtMs = lastMeaningfulTrafficAtMs,
            nowAtMs = now
        ),
        nowAtMs = now,
        lastAutoFailoverAtMs = VpnStateStore.getLastAutoFailoverAtMs(),
        budgetWindowStartAtMs = VpnStateStore.getAutoFailoverWindowStartAtMs(),
        budgetCount = VpnStateStore.getAutoFailoverCountInWindow(),
        isAutoSelectionEnabled = ConfigRepository.getInstance(this@submitAutoFailoverSuspicion)
            .isProfileAutoSelectionEnabled(VpnStateStore.getSelectedProfileId()),
        hasResourceFailure = BackgroundResourceGuard.isRecovering(),
        hasPhysicalNetwork = getCurrentPhysicalNetwork() != null
    )

    if (!NodeAutoFailoverPolicy.shouldStartProbe(context, trigger = trigger)) {
        Log.d(SingBoxService.TAG, "[AutoFailover] suspicion ignored by policy: $trigger")
        return
    }

    autoFailoverJob = autoFailoverScope.launch {
        runAutoFailoverProbeSequence(trigger)
    }
}

internal fun SingBoxService.isAutoFailoverStartupGracePeriod(nowAtMs: Long): Boolean {
    val startedAtMs = autoFailoverServiceStartedAtMs
    if (startedAtMs <= 0L || nowAtMs < startedAtMs) {
        return false
    }
    return nowAtMs - startedAtMs < SingBoxService.AUTO_FAILOVER_STARTUP_GRACE_MS
}

internal fun SingBoxService.isAutoFailoverNetworkGracePeriod(nowAtMs: Long): Boolean {
    val eventAtMs = lastAutoFailoverNetworkEventAtMs
    if (eventAtMs <= 0L || nowAtMs < eventAtMs) {
        return false
    }
    return nowAtMs - eventAtMs < SingBoxService.AUTO_FAILOVER_NETWORK_GRACE_MS
}

/** L2: synchronous settings snapshot for the DNS-fallback gate. */
internal fun SingBoxService.remoteDnsSettings(): AppSettings {
    return SettingsRepository.getInstance(applicationContext).settings.value
}

/**
 * L2 switch guard, re-checked just before flipping the store: the VPN must be
 * running, outside the 30s startup grace and the 4s network-change grace, and
 * there must be recent meaningful traffic (or the app in the foreground — see
 * the gate in handleKernelLogForHealthSignal).
 */
internal fun SingBoxService.remoteDnsCanSwitchNow(): Boolean {
    if (!SingBoxService.isRunning || SingBoxService.isStarting || isStopping) return false
    val nowMs = System.currentTimeMillis()
    if (isAutoFailoverStartupGracePeriod(nowMs) || isAutoFailoverNetworkGracePeriod(nowMs)) return false
    return NodeAutoFailoverPolicy.hasRecentMeaningfulTraffic(lastMeaningfulTrafficAtMs, nowMs) ||
        isAppInForeground
}

/**
 * L2 switch execution (VPN): clear the aggregator's pre-switch failures,
 * regenerate the running config (which reads the flipped store), then perform
 * a full restart. Returns false when the switch could not be executed, so the
 * monitor rolls the store back. When the VPN is not running, the store flip
 * is the persistence — the next start picks it up — so return true without
 * restarting (performFullRestart would start the VPN directly, which is not
 * wanted here).
 */
internal suspend fun SingBoxService.executeRemoteDnsSwitch(target: DnsUpstream): Boolean {
    if (!SingBoxService.isRunning || SingBoxService.isStarting || isStopping) {
        Log.i(SingBoxService.TAG, "Remote DNS switch to $target: VPN not running, upstream persisted for next start")
        return true
    }
    healthSignalAggregator.clearDnsFailures()
    val generationResult = ConfigRepository.getInstance(applicationContext).generateConfigFile()
        ?: run {
            Log.e(SingBoxService.TAG, "Remote DNS switch to $target failed: config regeneration returned null")
            return false
        }
    // The 1-arg overload returns Unit; the 2-arg overload returns whether the
    // restart was started or queued. Same lease as the 1-arg overload builds
    // internally, so behavior is identical except the Boolean is surfaced —
    // executeRemoteDnsSwitch must return false here so the monitor rolls the
    // store back when the restart could not be executed.
    val restarted = performFullRestart(
        configPath = generationResult.path,
        recoveryIntentLease = setNonResourceRecoveryIntent(false)
    )
    Log.i(
        SingBoxService.TAG,
        "Remote DNS switch to $target: regenerated ${generationResult.path}, full restart=$restarted"
    )
    return restarted
}

/** L2: resume the switch-back probe loop after a (re)start while on fallback. */
internal fun SingBoxService.resumeRemoteDnsSwitchBackIfNeeded() {
    RemoteDnsHealthMonitor.resumeSwitchBackIfNeeded(
        settings = remoteDnsSettings(),
        scope = serviceScope,
        canSwitchNow = { remoteDnsCanSwitchNow() },
        onSwitchRequested = { target -> executeRemoteDnsSwitch(target) }
    )
}

private val lastFrontWarmupAtMs = java.util.concurrent.atomic.AtomicLong(0L)

/**
 * 亮屏/解锁/回前台/Doze 退出时预热前置域名：并行竞速解析（系统 DNS +
 * 阿里 DoH + Cloudflare DoH，先成功者胜，2.5s 上限），结果写入
 * DnsResolveStore 供下次配置生成直接用 IP；当前前置解析失败而其它
 * 成员成功时真切换到成功成员。60s 去抖、最多 8 个域名、只在唤醒
 * 事件触发，不常驻轮询，省电。任何异常只记日志，绝不崩溃/断连。
 */
internal fun SingBoxService.scheduleFrontDomainWarmup(reason: String) {
    if (!SingBoxService.isRunning || SingBoxService.isStarting) return
    val now = SystemClock.elapsedRealtime()
    val last = lastFrontWarmupAtMs.get()
    if (now - last < 60_000L) return
    if (!lastFrontWarmupAtMs.compareAndSet(last, now)) return
    serviceScope.launch {
        runCatching {
            val config = loadLastRunningConfig() ?: return@launch
            val outbounds = config.outbounds.orEmpty()
            val byTag = outbounds.associateBy { it.tag }
            // 主出口 detour 链上的组及其成员；无组时退化为全部带 detour
            // 的出口所指成员。未知/为空时不做任何事（不误切）。
            val groups = outbounds.filter {
                it.type.equals("urltest", ignoreCase = true) ||
                    it.type.equals("url-test", ignoreCase = true)
            }
            val memberTags = groups.flatMap { it.outbounds.orEmpty() }
                .map { it.trim() }.filter { it.isNotBlank() }.distinct()
            val domainsByTag = memberTags.mapNotNull { tag ->
                val server = byTag[tag]?.server?.trim().orEmpty()
                if (server.isBlank() || DnsResolver.isIpAddress(server)) null
                else tag to server
            }.take(8)
            if (domainsByTag.isEmpty()) return@launch
            val resolver = DnsResolver()
            val results = domainsByTag.map { (tag, domain) ->
                async { tag to (domain to resolver.resolveRace(domain)) }
            }.awaitAll()
            val profileId = VpnStateStore.getSelectedProfileId().ifBlank { "runtime" }
            DnsResolveStore.getInstance().saveBatch(
                profileId,
                results.associate { (_, pair) -> pair.first to pair.second }
            )
            val okTags = results.filter { it.second.second.isSuccess }.map { it.first }
            LogRepository.getInstance().addAlwaysLog(
                "INFO recovery front_warmup reason=$reason " +
                    "domains=${domainsByTag.size} ok=${okTags.size}"
            )
            // 当前前置解析失败、其它成员成功：真切换，不等连接逐个超时。
            for (group in groups) {
                val members = group.outbounds.orEmpty()
                    .map { it.trim() }.filter { it.isNotBlank() }
                if (members.size < 2) continue
                val current = commandManager.getSelectedOutbound(group.tag)
                    ?.takeIf { it.isNotBlank() } ?: continue
                val currentResult = results.firstOrNull { it.first == current }
                    ?.second?.second ?: continue
                if (currentResult.isSuccess) continue
                val target = members.firstOrNull { it != current && it in okTags }
                    ?: continue
                LogRepository.getInstance().addAlwaysLog(
                    "WARN recovery front_warmup_switch group=${group.tag} " +
                        "failed=$current target=$target reason=$reason"
                )
                val plan = SingBoxService.resolveDetourSwitchPlan(current, null, config)
                    ?: continue
                attemptDetourFrontSwitch(plan, failureCount = 1)
            }
        }.onFailure { e ->
            Log.w(SingBoxService.TAG, "front warmup failed reason=$reason", e)
        }
    }
}

private val lastForegroundProbeAtMs = java.util.concurrent.atomic.AtomicLong(0L)

/**
 * 长后台回前台主动探针（2026-12-25 日志实锤：前置反复超时、
 * 存量连接钉坏前置、切换被冷却挡住，用户回来后网页慢）。
 *
 * 触发：BackgroundPowerManager.onUserReturned（回前台/亮屏解锁），
 * 门控见 ForegroundRecoveryPolicy——离开达到省电阈值或刚退出
 * 省电才探，60s 去抖，只在返回事件跑一次，无后台轮询、不费电；
 * 前置 urltest 仍 10m 不变。
 *
 * 探针本体：经本地混合代理发一次真实出口 IP 请求（3s 预算，
 * 全新连接池），走的是运行内核的当前链（前置拨号+出口+远程
 * DNS+TLS 全程热身），不是临时测速服务。成功即链路通，并把
 * 出口 IP 写缓存供主界面立即显示（与主界面补拉合并热身，
 * 不双份冷拨号）。失败再用延迟测试 URL 确认一次，排除
 * api.ip.sb 单点故障误判；两次都失败才判链路坏：
 * 有 detour 组则立即切前置（绕后台冷却、关触发时刻存量
 * 连接），无组则只关存量连接强制新连接重拨。
 *
 * 存量快照在探针开始前按当前出口 tag 取：回前台后新建的
 * 连接不在快照内，正常下载永不误关。任何异常只记日志，
 * 绝不崩溃/断连。
 */
internal fun SingBoxService.scheduleForegroundRecoveryProbe(
    awayDurationMs: Long,
    powerSavingThresholdMs: Long,
    wasPowerSaving: Boolean
) {
    val now = SystemClock.elapsedRealtime()
    val lastProbeAtMs = lastForegroundProbeAtMs.get()
    if (!ForegroundRecoveryPolicy.shouldRunForegroundProbe(
            awayDurationMs = awayDurationMs,
            powerSavingThresholdMs = powerSavingThresholdMs,
            wasPowerSaving = wasPowerSaving,
            serviceRunning = SingBoxService.isRunning,
            serviceStarting = SingBoxService.isStarting,
            lastProbeAtMs = lastProbeAtMs,
            nowMs = now
        )
    ) {
        return
    }
    if (!lastForegroundProbeAtMs.compareAndSet(lastProbeAtMs, now)) return
    // 存量连接快照必须在探针/切换之前取：之后新建的连接不算存量。
    val currentProxyTag = resolveCurrentProxyOutboundTag()
    val staleConnectionIds = currentProxyTag
        ?.let { commandManager.connectionIdsForOutboundTag(it) }
        .orEmpty()
    serviceScope.launch {
        val probeStartMs = SystemClock.elapsedRealtime()
        var probeOk = false
        var exitIpMs = -1L
        var attempt = 0
        // 拨号前落跨进程标记：主界面回前台补拉看到同节点同锚点
        // 探针在飞时，有界等待下面写缓存的共享结果，不再与探针
        // 各拨一份 api.ip.sb（debug-613 三份并发的修复）。
        val probeNodeKey = VpnStateStore.getSelectedNodeId()
        val probeAnchorMs = VpnStateStore.getConnectedSinceElapsedMs()
        VpnStateStore.markExitIpProbeStarted(
            nodeKey = probeNodeKey,
            anchorMs = probeAnchorMs,
            startedAtMs = probeStartMs
        )
        var exitIpSource = "probe"
        try {
        // 先共用共享结果，不重复拨号：15s 内新鲜缓存（主界面刚
        // 拉到）直接判链路通；主界面同键先拨在飞则有界等其缓存
        // 落盘。debug-613 实测主界面先拨、探针后拨，只让主界面
        // 等探针治不了，必须双向定序（先启动者拨、后到者等）。
        fun sharedFreshIp(): String? {
            val cached = VpnStateStore.getExitIpCache() ?: return null
            val usable = ForegroundRecoveryPolicy.isExitIpCacheUsable(
                cachedIp = cached.ip,
                cachedNodeKey = cached.nodeKey,
                cachedAnchorMs = cached.anchorMs,
                currentNodeKey = probeNodeKey,
                currentAnchorMs = probeAnchorMs
            )
            if (!usable) return null
            val fresh = ForegroundRecoveryPolicy.isExitIpCacheFresh(
                fetchedAtMs = cached.fetchedAtMs,
                nowMs = SystemClock.elapsedRealtime()
            )
            return if (fresh) cached.ip else null
        }
        var sharedIp = sharedFreshIp()
        if (sharedIp != null) {
            exitIpSource = "cache_fresh"
        } else {
            val mainMarker = VpnStateStore.getExitIpMainFetchMarker()
            val waitMain = mainMarker != null &&
                ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
                    probeStartedAtMs = mainMarker.startedAtMs,
                    probeNodeKey = mainMarker.nodeKey,
                    probeAnchorMs = mainMarker.anchorMs,
                    currentNodeKey = probeNodeKey,
                    currentAnchorMs = probeAnchorMs,
                    nowMs = SystemClock.elapsedRealtime()
                ) &&
                ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch(
                    otherStartedAtMs = mainMarker.startedAtMs,
                    myStartedAtMs = probeStartMs,
                    otherIsProbe = false
                )
            if (waitMain && mainMarker != null) {
                val deadlineMs = mainMarker.startedAtMs +
                    ForegroundRecoveryPolicy.EXIT_IP_PROBE_SHARE_WAIT_MS
                while (SystemClock.elapsedRealtime() < deadlineMs) {
                    delay(100L)
                    val cached = VpnStateStore.getExitIpCache()
                    if (cached != null &&
                        ForegroundRecoveryPolicy.isExitIpProbeShareReady(
                            cacheFetchedAtMs = cached.fetchedAtMs,
                            probeStartedAtMs = mainMarker.startedAtMs
                        )
                    ) {
                        sharedIp = sharedFreshIp()
                        break
                    }
                    val current = VpnStateStore.getExitIpMainFetchMarker()
                    if (current == null ||
                        current.startedAtMs != mainMarker.startedAtMs
                    ) {
                        sharedIp = sharedFreshIp()
                        break
                    }
                }
                if (sharedIp != null) exitIpSource = "main_cache"
            }
        }
        if (sharedIp != null) {
            // 共享结果证明同一条链刚走通：探针判通，不拨号、
            // 不切换、不关存量。attempt=0 表示本发未拨 api.ip.sb。
            probeOk = true
            attempt = 0
            exitIpMs = SystemClock.elapsedRealtime() - probeStartMs
        } else {
        runCatching {
            val settings = SettingsRepository.getInstance(applicationContext).settings.value
            val proxyPort = settings.proxyPort
            attempt = 1
            val ip = ExitIpFetcher.fetchExitIp(
                proxyPort = proxyPort,
                attemptIndex = 0,
                timeoutSecondsOverride = ForegroundRecoveryPolicy.PROBE_TIMEOUT_SECONDS
            )
            exitIpMs = SystemClock.elapsedRealtime() - probeStartMs
            if (!ip.isNullOrBlank()) {
                probeOk = true
                // 探针顺手把出口 IP 写缓存（带拉取时刻）：主界面
                // 同节点同锚点、15s 新鲜窗口内直接共用显示，
                // 不再等自己冷拉一遍。
                VpnStateStore.setExitIpCache(
                    ip = ip,
                    nodeKey = VpnStateStore.getSelectedNodeId(),
                    anchorMs = VpnStateStore.getConnectedSinceElapsedMs()
                )
                // 缓存已落盘再清标记：等共享的主界面醒来必读到新缓存。
                VpnStateStore.clearExitIpProbeMarker(probeStartMs)
            } else {
                // api.ip.sb 这发已失败：先清标记放主界面走自己的
                // 重试阶梯，下面的延迟确认只判链路、不占共享等待。
                VpnStateStore.clearExitIpProbeMarker(probeStartMs)
                // 出口回显单点故障不能误判整条链：延迟测试 URL
                // 再确认一次，通了就不切换、不关连接。
                attempt = 2
                probeOk = ExitIpFetcher.probeUrlThroughProxy(
                    url = AppSettings.requireLatencyTestUrl(settings.latencyTestUrl),
                    proxyPort = proxyPort,
                    timeoutSeconds = ForegroundRecoveryPolicy.PROBE_TIMEOUT_SECONDS
                )
            }
        }.onFailure { e ->
            if (e is CancellationException) throw e
            Log.w(SingBoxService.TAG, "foreground recovery probe failed", e)
        }
        }
        } finally {
            // 成败都清自己那一发标记：成功时缓存已落盘供主界面
            // 共用，失败时主界面立刻转自己的重试阶梯，不空等。
            VpnStateStore.clearExitIpProbeMarker(probeStartMs)
        }
        val probeMs = SystemClock.elapsedRealtime() - probeStartMs
        LogRepository.getInstance().addAlwaysLog(
            "INFO [Foreground] bound_ms=-1 connected_ms=-1 probe_ms=$probeMs " +
                "probe_ok=$probeOk exit_ip_ms=$exitIpMs attempt=$attempt " +
                "exit_ip_source=$exitIpSource " +
                "deduped=${exitIpSource != "probe"} " +
                "away_ms=$awayDurationMs was_power_saving=$wasPowerSaving " +
                "network=${physicalNetworkTransportLabel(applicationContext)} " +
                "stale=${staleConnectionIds.size} selected=${currentProxyTag.orEmpty()}"
        )
        if (probeOk) return@launch
        // 两次都失败：链路实测坏，立即处置，不等网页逐个超时
        // 凑健康信号、也不被后台冷却挡住。
        val config = loadLastRunningConfig()
        val plan = if (config != null && !currentProxyTag.isNullOrBlank()) {
            SingBoxService.resolveDetourSwitchPlan(currentProxyTag, currentProxyTag, config)
        } else {
            null
        }
        if (plan != null) {
            attemptDetourFrontSwitch(
                plan = plan,
                failureCount = 1,
                errorKinds = setOf(TransportErrorKind.TIMEOUT),
                foregroundRecovery = true,
                staleConnectionIds = staleConnectionIds
            )
        } else if (ForegroundRecoveryPolicy.shouldCloseStaleConnections(
                foregroundRecovery = true,
                probeFailed = true,
                staleConnectionCount = staleConnectionIds.size
            )
        ) {
            // 无 detour 组可切（单节点/单选前置）：关存量死连接，
            // 让新请求重新拨号，不钉在长后台失效的 NAT 连接上。
            val closed = commandManager.closeConnectionsById(staleConnectionIds)
            LogRepository.getInstance().addAlwaysLog(
                "INFO recovery foreground_stale_closed selected=${currentProxyTag.orEmpty()} " +
                    "stale=${staleConnectionIds.size} closed=${closed.size} " +
                    "reason=foreground_probe_failed_no_detour_plan"
            )
        } else {
            LogRepository.getInstance().addAlwaysLog(
                "WARN recovery foreground_probe_failed selected=${currentProxyTag.orEmpty()} " +
                    "reason=no_detour_plan stale=${staleConnectionIds.size}"
            )
        }
    }
}
