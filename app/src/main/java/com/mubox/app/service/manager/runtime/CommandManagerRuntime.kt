@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements")

package com.mubox.app.service.manager

import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.gson.Gson
import com.mubox.app.R
import com.mubox.app.core.SelectorManager
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.*
import com.mubox.app.repository.LogRepository
import com.mubox.app.repository.NodeProtectionStore
import com.mubox.app.repository.RuntimeNodeRef
import com.mubox.app.repository.TrafficRepository
import com.mubox.app.service.resolveRuntimeNodeLabel
import io.nekohasekai.libbox.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.WeakHashMap
import kotlinx.coroutines.selects.select

/** chainLabel 的 running_config 指纹检查节流：GROUP 推送 500ms 一次，不必每推都 stat。 */
private const val CHAIN_CONFIG_CHECK_INTERVAL_MS = 1_000L

/**
 * 快照差分器按 CommandManager 实例隔离（VPN / Root 各一份，互不串扰）；
 * CommandManager 本体不在本文件，弱引用表避免给它加字段。store 本体仍是
 * 实例字段 connectionsSnapshot，store 重建时差分器同步清基线。
 */
private val connectionSnapshotDiffers = WeakHashMap<CommandManager, ConnectionSnapshotDiffer>()

private fun CommandManager.connectionSnapshotDiffer(): ConnectionSnapshotDiffer =
    synchronized(connectionSnapshotDiffers) {
        connectionSnapshotDiffers.getOrPut(this) { ConnectionSnapshotDiffer() }
    }

internal suspend fun awaitCommandLogAttemptReady(
    signals: CommandManager.CommandLogAttemptSignals,
    timeoutMs: Long = CommandManager.COMMAND_LOG_READY_TIMEOUT_MS
) {
    val ready = withTimeoutOrNull(timeoutMs) {
        select<Boolean> {
            signals.ready.onAwait { true }
            signals.disconnected.onAwait { reason ->
                error("Command log disconnected before ready: ${reason.orEmpty()}")
            }
        }
    }
    check(ready == true) { "Command log readiness timeout" }
}

internal fun CommandManager.requestControlChannelRecovery(generation: Long, reason: String) {
    callbacks?.onControlChannelRecoveryRequired(reason)
    val recovery = synchronized(runtimeAccess) {
        if (controlRecoveryStopped || generation != activeCommandSessionGeneration || commandFdProvider != null) return
        if (localControlRecoveryJob != null || runtimeHandle == null) return
        val server = commandServer ?: return
        serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            recoverLocalControlChannels(generation, server, reason)
        }.also { localControlRecoveryJob = it }
    }
    recovery.invokeOnCompletion {
        synchronized(runtimeAccess) {
            if (localControlRecoveryJob === recovery) localControlRecoveryJob = null
        }
    }
    recovery.start()
}

internal suspend fun CommandManager.recoverLocalControlChannels(
    generation: Long,
    server: CommandServer,
    reason: String
) {
    var expectedGeneration = generation
    // 失败后旧 runtime 已拆除且不再有心跳触发恢复，故持续退避重试；停止时由 prepareControlRecoveryStop 取消。
    var attempt = 0
    do {
        attempt += 1
        delay(CommandManager.commandLogReconnectDelay(attempt))
        if (getCommandServer() !== server || currentRuntimeGeneration() != expectedGeneration) return
        val result = reconnectControlClients(expectedGeneration = expectedGeneration)
        currentCoroutineContext().ensureActive()
        expectedGeneration = currentRuntimeGeneration()
        if (result.isSuccess || attempt <= 3 || attempt % 30 == 0) {
            val outcome = if (result.isSuccess) "INFO [COMMAND_CONTROL] recovery=succeeded" else
                "WARN [COMMAND_CONTROL] recovery=failed"
            LogRepository.getInstance().addAlwaysLog(
                "$outcome attempt=$attempt reason=$reason error=${result.exceptionOrNull()?.message.orEmpty()}"
            )
        }
    } while (result.isFailure)
}

internal fun CommandManager.createLogClientHandler(
    delegate: CommandClientHandler,
    generation: Long,
    token: Long,
    signals: CommandManager.CommandLogAttemptSignals
): CommandClientHandler = object : CommandClientHandler by delegate {
    // beta.4 日志就绪信号：connected() 回调与首批 writeLogs 任一到达
    // 即就绪。beta.4 订阅后不保证回放缓存日志，只等首批 writeLogs
    // 会在无新日志时 5 秒超时，连接中跨订阅切换的 pending 重启因此
    // 回滚；connected 是连接建立的确定信号。首批 writeLogs 仍兼作
    // 回放批处理：不通知 observer（旧日志不能触发健康恢复），并先
    // 清 UI 日志仓再回填，避免重复行。
    private val firstBatchPending = AtomicBoolean(true)

    override fun connected() {
        if (acceptsCommandLogCallback(generation, token)) signals.ready.complete(Unit)
    }

    override fun disconnected(message: String) {
        Log.w(
            CommandManager.TAG,
            "[COMMAND_DIAG] channel=LOG event=disconnected generation=$generation token=$token " +
                "message=$message thread=${Thread.currentThread().name}"
        )
        if (acceptsCommandLogCallback(generation, token)) signals.disconnected.complete(message)
    }

    override fun writeLogs(messageList: List<LogEntry>) {
        if (!acceptsCommandLogCallback(generation, token)) return
        val firstBatch = firstBatchPending.getAndSet(false)
        if (firstBatch) {
            runCatching {
                LogRepository.getInstance().clearLogs(preserveRecoveryDiagnostics = true)
            }
            signals.ready.complete(Unit)
        }
        val heartbeatAt = SystemClock.uptimeMillis()
        synchronized(runtimeAccess) {
            if (generation == activeCommandSessionGeneration &&
                (token == activeCommandLogClientToken || token == pendingCommandLogClientToken)
            ) {
                commandLogHeartbeatAtMs = heartbeatAt
            }
        }
        signals.heartbeat.trySend(Unit)
        consumeCommandLogMessages(
            messageList,
            notifyObserver = CommandManager.shouldNotifyCommandLogObserver(firstBatch),
            acceptsCallbackLocked = {
                CommandManager.acceptsCommandLogCallback(
                    generation,
                    activeCommandSessionGeneration,
                    token,
                    activeCommandLogClientToken,
                    pendingCommandLogClientToken
                )
            }
        )
    }
}

internal fun CommandManager.acceptsCommandLogCallback(generation: Long, token: Long): Boolean =
    synchronized(runtimeAccess) {
        CommandManager.acceptsCommandLogCallback(
            sessionGeneration = generation,
            activeSessionGeneration = activeCommandSessionGeneration,
            clientToken = token,
            activeClientToken = activeCommandLogClientToken,
            pendingClientToken = pendingCommandLogClientToken
        )
    }

internal fun CommandManager.isCommandLogSessionActive(generation: Long): Boolean = synchronized(runtimeAccess) {
    isCommandLogSessionActiveLocked(generation)
}

internal fun CommandManager.isCommandLogSessionActiveLocked(generation: Long): Boolean =
    generation > 0L && generation == activeCommandSessionGeneration &&
        commandLogReconnectEnabled

internal fun CommandManager.isCommandSessionActive(generation: Long): Boolean = synchronized(runtimeAccess) {
    generation > 0L && generation == activeCommandSessionGeneration
}

internal suspend fun CommandManager.awaitCommandLogStream(
    generation: Long,
    heartbeat: Channel<Unit>,
    disconnected: CompletableDeferred<String?>
): String? {
    while (true) {
        val result = withTimeoutOrNull(CommandManager.COMMAND_LOG_HEARTBEAT_TIMEOUT_MS) {
            select<Pair<Boolean, String?>> {
                heartbeat.onReceive { false to null }
                disconnected.onAwait { true to it }
            }
        }
        // 日志通道是事件驱动推送（核心有日志行时才推 writeLogs），稳态下长
        // 时间无日志是正常的，不能按 15 秒静默判死刑——否则每次安静 15 秒
        // 就会抛错重连日志流、翻一次 readiness，首页跟着闪（预览版日志里
        // 每 15-30 秒一次日志心跳超时就是这么来的）。
        // 这里的 15 秒等待只保留作循环节拍：每次醒来执行下面的
        // requireBaseCommandHeartbeats（STATUS 心跳检查），不能改成无限等待。
        // 日志流真断开时仍有 disconnected() 回调走 return 触发重连，不依赖
        // 这条静默检查；commandLogHeartbeatAtMs 的打点保留，供诊断快照的
        // logAge 使用。
        if (result == null) {
            synchronized(runtimeAccess) {
                if (!isCommandLogSessionActiveLocked(generation)) {
                    throw CancellationException("Command runtime changed")
                }
            }
        }
        if (result?.first == true) return result.second
        requireBaseCommandHeartbeats(generation)
    }
}

internal fun CommandManager.requireBaseCommandHeartbeats(generation: Long) {
    val staleChannels = synchronized(runtimeAccess) {
        if (generation != activeCommandSessionGeneration) {
            throw CancellationException("Command runtime changed")
        }
        val now = SystemClock.uptimeMillis()
        // 只有 STATUS 是周期性推送的心跳通道（内核约每秒推一次流量状态）；
        // GROUP / CONNECTIONS 是事件驱动推送（分组变化、连接变化时才推），
        // 稳态下长时间无推送是正常的，不能按 15 秒静默判死刑——
        // 否则每次重建会话后 15 秒就会误判通道丢失、重建会话、无限循环，
        // 首页在“已连接/保护中”之间来回闪。
        // 通道真断开时仍有 disconnected() 回调走 markBaseCommandHealth(ready=false)
        // 触发恢复，不依赖这条静默检查。
        CommandManager.BaseCommandChannel.entries.filter { channel ->
            channel == CommandManager.BaseCommandChannel.STATUS &&
                CommandManager.isBaseCommandChannelStale(
                    baseCommandHeartbeatAtMs[channel],
                    commandSessionStartedAtMs,
                    now,
                    CommandManager.baseCommandHeartbeatTimeoutMs(isPowerSavingMode)
                )
        }.also { stale ->
            if (stale.isNotEmpty()) {
                readyBaseCommandChannels.removeAll(stale.toSet())
                stale.forEach(baseCommandHeartbeatAtMs::remove)
                commandBaseHealthy = false
                notifyCombinedCommandHealthLocked()
                requestControlChannelRecovery(
                    generation,
                    "heartbeat_timeout_${stale.joinToString("_") { it.name.lowercase() }}"
                )
            }
        }
    }
    if (staleChannels.isNotEmpty()) {
        val diagnostic = controlChannelDiagnosticSnapshot(generation)
        Log.e(
            CommandManager.TAG,
            "[COMMAND_DIAG] event=base_heartbeat_timeout stale=${staleChannels.joinToString()} $diagnostic"
        )
        LogRepository.getInstance().addAlwaysLog(
            "ERROR [COMMAND_DIAG] event=base_heartbeat_timeout " +
                "stale=${staleChannels.joinToString()} $diagnostic"
        )
    }
    check(staleChannels.isEmpty()) { "Base command heartbeat timeout: ${staleChannels.joinToString()}" }
}

internal fun CommandManager.controlChannelDiagnosticSnapshot(generation: Long): String = synchronized(runtimeAccess) {
    val now = SystemClock.uptimeMillis()
    val ages = CommandManager.BaseCommandChannel.entries.joinToString(",") { channel ->
        val heartbeat = baseCommandHeartbeatAtMs[channel]
        "${channel.name.lowercase()}=${heartbeat?.let { (now - it).coerceAtLeast(0L) } ?: "never"}ms"
    }
    val logAge = commandLogHeartbeatAtMs.takeIf { it > 0L }?.let { (now - it).coerceAtLeast(0L) } ?: "never"
    "generation=$generation activeGeneration=$activeCommandSessionGeneration " +
        "baseHealthy=$commandBaseHealthy logHealthy=$commandLogHealthy " +
        "baseAges={$ages} logAge=${logAge}ms thread=${Thread.currentThread().name}"
}

internal fun CommandManager.markCommandLogHealth(generation: Long, ready: Boolean) {
    synchronized(runtimeAccess) {
        if (!isCommandLogSessionActiveLocked(generation)) return
        commandLogHealthy = ready
        completeCommandControlReadyLocked()
        notifyCombinedCommandHealthLocked()
    }
}

internal fun CommandManager.completeCommandControlReadyLocked() {
    if (commandBaseHealthy && commandLogHealthy) commandLogSessionReady?.complete(Unit)
}

internal fun CommandManager.notifyCombinedCommandHealthLocked() {
    val ready = commandBaseHealthy && commandLogHealthy
    if (lastPublishedControlHealth == ready) return
    lastPublishedControlHealth = ready
    callbacks?.onControlChannelHealth(ready)
}

internal fun CommandManager.isBaseClientCallbackCurrent(
    generation: Long,
    channel: CommandManager.BaseCommandChannel?,
    clientToken: Long
): Boolean = synchronized(runtimeAccess) {
    generation > 0L && generation == activeCommandSessionGeneration &&
        (channel == null || CommandManager.acceptsBaseClientCallback(
            activeBaseClientTokens[channel] ?: 0L,
            clientToken
        ))
}

internal fun CommandManager.markBaseCommandHealth(
    generation: Long,
    channel: CommandManager.BaseCommandChannel,
    ready: Boolean,
    clientToken: Long = 0L
) {
    synchronized(runtimeAccess) {
        if (generation != activeCommandSessionGeneration) return
        // 省电热替换后旧 client 迟到的 disconnected 不能误报通道断开。
        if (!CommandManager.acceptsBaseClientCallback(
                activeBaseClientTokens[channel] ?: 0L,
                clientToken
            )
        ) return
        if ((channel in readyBaseCommandChannels) != ready) {
            LogRepository.getInstance().addAlwaysLog(
                "INFO [Startup] command_channel=$channel ready=$ready generation=$generation elapsed_ms=" +
                    (SystemClock.uptimeMillis() - commandSessionStartedAtMs)
            )
        }
        if (ready) readyBaseCommandChannels += channel else readyBaseCommandChannels -= channel
        if (ready) baseCommandHeartbeatAtMs[channel] = SystemClock.uptimeMillis()
        else baseCommandHeartbeatAtMs.remove(channel)
        commandBaseHealthy = readyBaseCommandChannels.size == CommandManager.BASE_COMMAND_CLIENT_COUNT
        completeCommandControlReadyLocked()
        notifyCombinedCommandHealthLocked()
        if (!ready) requestControlChannelRecovery(generation, "${channel.name.lowercase()}_disconnected")
    }
}

@Suppress("CognitiveComplexMethod")
internal fun CommandManager.consumeCommandLogMessages(
    messageList: List<LogEntry>,
    notifyObserver: Boolean,
    acceptsCallbackLocked: () -> Boolean
) {
    val repo = LogRepository.getInstance()
    runCatching {
        for (entry in messageList) {
            val message = entry.message
            if (!message.isNullOrBlank()) {
                synchronized(runtimeAccess) {
                    if (!acceptsCallbackLocked()) return@runCatching
                    val observer = if (notifyObserver) kernelLogObserver else null
                    CommandManager.dispatchKernelLog(
                        message = message,
                        uiLogsEnabled = repo.isEnabled(),
                        observer = observer?.let { logObserver ->
                            { line -> logObserver.onKernelLog(line) }
                        },
                        addToRepository = repo::addLog
                    )
                }
            }
        }
    }
}

@Suppress("CognitiveComplexMethod")
internal fun CommandManager.createClientHandler(
    generation: Long,
    channel: CommandManager.BaseCommandChannel?,
    clientToken: Long = 0L
): CommandClientHandler = object : CommandClientHandler {
    override fun disconnected(message: String) {
        Log.w(
            CommandManager.TAG,
            "[COMMAND_DIAG] channel=${channel?.name ?: "UNKNOWN"} event=disconnected " +
                "generation=$generation message=$message thread=${Thread.currentThread().name}"
        )
        channel?.let { markBaseCommandHealth(generation, it, ready = false, clientToken = clientToken) }
        Log.w(CommandManager.TAG, "CommandClient disconnected: $message")
    }

    override fun writeLogs(messageList: List<LogEntry>) {
        if (!isBaseClientCallbackCurrent(generation, channel, clientToken)) return
        consumeCommandLogMessages(
            messageList,
            notifyObserver = true,
            acceptsCallbackLocked = { generation == activeCommandSessionGeneration }
        )
    }

    @Suppress("LongMethod")
    override fun writeStatus(message: StatusMessage) {
        if (!isBaseClientCallbackCurrent(generation, channel, clientToken)) return
        channel?.let { markBaseCommandHealth(generation, it, ready = true, clientToken = clientToken) }
        trafficStatusGate.runIfActive {
            try {
                val nowMs = SystemClock.elapsedRealtime()
                val snapshot = trafficMonitor.updateTotals(
                    uploadTotal = message.uplinkTotal,
                    downloadTotal = message.downlinkTotal,
                    sampleTimeMs = nowMs
                )
                // 总量（含 direct）只给自动切换隔离；通知速率走代理聚合，
                // 无连接事件时也按 STATUS 节拍差分衰减到 0。
                callbacks?.onTrafficUpdate(snapshot)
                callbacks?.onProxyTrafficUpdate(proxyTrafficSpeedTracker.snapshot(nowMs))
            } catch (e: Exception) {
                Log.e(CommandManager.TAG, "writeStatus callback error", e)
            }
        }
    }

    override fun writeGroups(groups: List<OutboundGroup>) {
        if (!isBaseClientCallbackCurrent(generation, channel, clientToken)) return
        channel?.let { markBaseCommandHealth(generation, it, ready = true, clientToken = clientToken) }
        try {
            processGroups(groups)
        } catch (e: Exception) {
            Log.e(CommandManager.TAG, "Error processing groups update", e)
        }
    }

    override fun writeOutbounds(message: List<OutboundGroupItem>) = Unit

    // beta.4 新增回调：connected 仅为连接建立通知，健康状态已由
    // writeStatus/writeGroups/writeConnectionEvents 的 markBaseCommandHealth
    // 驱动，此处无额外状态要置；clearLogs 是内核要求清 UI 日志仓，
    // 真实执行（保留恢复诊断，与日志客户端首批回放一致）；
    // setDefaultLogLevel 是内核下发的默认级别，App 日志级别由用户设置
    // 独立控制，不被内核覆盖，故不改本地级别。
    override fun connected() = Unit
    override fun clearLogs() {
        runCatching {
            LogRepository.getInstance().clearLogs(preserveRecoveryDiagnostics = true)
        }
    }
    override fun setDefaultLogLevel(level: Int) = Unit

    override fun initializeClashMode(modeList: List<String>, currentMode: String) {}
    override fun updateClashMode(newMode: String) {}

    override fun writeConnectionEvents(events: ConnectionEvents?) {
        if (!isBaseClientCallbackCurrent(generation, channel, clientToken)) return
        events ?: return
        channel?.let { markBaseCommandHealth(generation, it, ready = true, clientToken = clientToken) }
        try {
            // ConnectionEvents 不透明：先 apply 进 store，再 query 全量快照
            // 差分成 NEW/UPDATE/CLOSED。apply+query+diff 在差分器锁内串行，
            // 下游处理在锁外；store 被清（停止/恢复重连）后重建即新基线。
            val differ = connectionSnapshotDiffer()
            val (diff, items) = synchronized(differ) {
                val store = connectionsSnapshot ?: checkNotNull(newConnections()).also {
                    connectionsSnapshot = it
                    differ.clear()
                }
                events.use { store.applyEvents(it) }
                val snapshotItems = store.query(
                    ConnectionStateAll.toInt(),
                    ConnectionSortByDate.toInt(),
                    "",
                    0
                ).items
                differ.diff(snapshotItems) to snapshotItems
            }
            val eventData = diff.events
            if (!diff.reset && eventData.isEmpty()) return
            val runtimeMappings = NodeProtectionStore.runtimeMappings()
            recordDirectIncidents(eventData)
            if (diff.reset) {
                connectionTrafficAttributor.clear()
                proxyTrafficSpeedTracker.reset()
            }
            recordApplicationRouteTrace(eventData, runtimeMappings)
            enforceConnectionStormGuard(
                connectionStormGuard.observe(
                    reset = diff.reset,
                    events = eventData,
                    nowMs = SystemClock.elapsedRealtime()
                )
            )
            enforceRuntimeMeteredProtection(eventData, runtimeMappings)
            recordAttributedTraffic(
                connectionTrafficAttributor.apply(
                    reset = false,
                    events = eventData,
                    runtimeMappings = runtimeMappings
                )
            )
            processConnections(items)
        } catch (e: Exception) {
            Log.e(CommandManager.TAG, "Error processing connection events", e)
        }
    }
}

internal fun CommandManager.processGroups(groups: List<OutboundGroup>) {
    var changed = false

    Log.d(CommandManager.TAG, "writeGroups called")

    for (group in groups) {
        val groupChanged = processGroup(group)
        if (groupChanged) changed = true
    }
    changed = updateResolvedProxySelection() || changed
    // 独立于 updateResolvedProxySelection 发布：出口不变、仅前置切换时
    // realTimeNodeName 不变，挂在它的早退之后前置切换永远发不出去。
    // 不并入 changed，避免为纯展示标签触发通知刷新；回调负责 IPC 发布。
    updateChainLabel()

    if (changed) {
        callbacks?.requestNotificationUpdate(false)
    }
}

internal fun CommandManager.processGroup(group: OutboundGroup): Boolean {
    val tag = group.tag
    val selected = group.selected
    var changed = false

    Log.d(CommandManager.TAG, "Processing group: $tag, selected=$selected")

    if (!tag.isNullOrBlank() && !selected.isNullOrBlank()) {
        SelectorManager.recordKernelSelection(tag, selected)
        val prev = groupSelectedOutbounds.put(tag, selected)
        if (prev != selected) {
            changed = true
            callbacks?.onGroupSelectionChanged(tag, selected)
        }
    }

    return changed
}

internal fun CommandManager.enforceRuntimeMeteredProtection(
    events: List<ConnectionTrafficEventData>,
    mappings: Map<String, RuntimeNodeRef>
) {
    val selectedNodeId = VpnStateStore.getSelectedNodeId()
    // 快照差分里首见已关闭的连接是 NEW+CLOSED 一对：连接已死，再关只会
    // 失败并触发 closeConnections 误关全部，同批已关闭的 id 不执法。
    val closedInBatch = events.asSequence()
        .filter { it.type == ConnectionTrafficAttributor.EVENT_CLOSED }
        .mapTo(mutableSetOf()) { it.id }
    events.asSequence()
        .filter { it.type != ConnectionTrafficAttributor.EVENT_CLOSED && it.id !in closedInBatch }
        .forEach { event ->
            val unauthorized = connectionTrafficAttributor.resolveTargets(event, mappings)
                .asSequence()
                .firstOrNull { ref ->
                    NodeProtectionStore.isProtected(ref.nodeId) &&
                        !NodeProtectionStore.isRuntimeRefAuthorized(ref, selectedNodeId)
                } ?: return@forEach
            val closed = closeConnection(event.id) || closeConnections()
            LogRepository.getInstance().addAlwaysLog(
                "ERROR [METERED_GUARD] closed=$closed connection=${event.id} " +
                    "node=${unauthorized.nodeName} node_id=${unauthorized.nodeId}"
            )
        }
}

internal fun CommandManager.enforceConnectionStormGuard(decision: ConnectionStormDecision?) {
    decision ?: return
    val closed = if (decision.closeAll) {
        closeConnections()
    } else {
        decision.connectionIds.fold(true) { success, id -> closeConnection(id) && success }
    }
    if (closed) connectionStormGuard.acknowledgeClosed(decision)
    persistConnectionIncident(decision, closed)
    LogRepository.getInstance().addAlwaysLog(
        "ERROR [CONNECTION_STORM] mode=vpn reason=${decision.reason} closed=$closed " +
            "active=${decision.activeConnections} created=${decision.newConnectionsInWindow} " +
            "rate=${String.format(java.util.Locale.US, "%.1f", decision.creationRatePerSecond)} " +
            "uid=${decision.offender?.uid ?: -1} " +
            "package=${decision.offender?.packageNames?.joinToString(",").orEmpty()} " +
            "inbound=${decision.offender?.inbound.orEmpty()} source=${decision.offender?.source.orEmpty()}"
    )
}

internal fun CommandManager.persistConnectionIncident(decision: ConnectionStormDecision, closed: Boolean) {
    val snapshot = decision.toIncidentSnapshot(
        mode = "vpn",
        closeReason = decision.incidentCloseReason(),
        closeSucceeded = closed,
        timestampEpochMs = System.currentTimeMillis(),
        elapsedRealtimeMs = SystemClock.elapsedRealtime()
    )
    serviceScope.launch(Dispatchers.IO) {
        runCatching { connectionIncidentHistory.append(snapshot) }
            .onFailure { error -> Log.e(CommandManager.TAG, "Failed to persist connection incident", error) }
    }
}

internal fun CommandManager.connectClient(
    client: CommandClient?,
    fdProvider: (() -> ParcelFileDescriptor?)?
) {
    requireNotNull(client) { "CommandClient creation failed" }
    if (fdProvider == null) {
        client.connect()
        return
    }
    val descriptor = requireNotNull(fdProvider()) { "Root command connection is unavailable" }
    descriptor.use {
        val fd = it.detachFd()
        // libbox 会在成功和失败路径消费并关闭该 FD，Kotlin 侧禁止再次 adopt/close。
        client.connectWithFD(fd)
    }
}

internal fun CommandManager.createConnectedCommandClient(
    handler: CommandClientHandler,
    fdProvider: (() -> ParcelFileDescriptor?)?,
    configure: () -> CommandClientOptions
): CommandClient {
    val client = requireNotNull(newCommandClient(handler, configure()))
    return try {
        connectClient(client, fdProvider)
        client
    } catch (error: Exception) {
        runCatching { client.disconnect() }
        throw error
    }
}

internal fun CommandManager.recordDirectIncidents(events: List<ConnectionTrafficEventData>) {
    serviceScope.launch(Dispatchers.IO) {
        runCatching { directConnectionIncidentHistory.recordNew(events) }
            .onSuccess { incidents ->
                incidents.filter { it.routeRuleSemantic == "unknown" }.forEach { incident ->
                    LogRepository.getInstance().addAlwaysLog(
                        "WARN [DIRECT_INCIDENT] connection=${incident.connectionId} " +
                            "uid=${incident.uid ?: -1} outbound=${incident.outbound.orEmpty()} " +
                            "chain=${incident.chain.joinToString(">")} semantic=unknown"
                    )
                }
            }
            .onFailure { error -> Log.e(CommandManager.TAG, "Failed to persist direct incidents", error) }
    }
}

internal fun CommandManager.recordApplicationRouteTrace(
    events: List<ConnectionTrafficEventData>,
    runtimeMappings: Map<String, RuntimeNodeRef>
) {
    events.forEach { event ->
        if (event.uid != telegramUid && CommandManager.TELEGRAM_PACKAGE !in event.packageNames) return@forEach
        val resolvedTargets = connectionTrafficAttributor.resolveTargets(event, runtimeMappings)
            .joinToString(",") { target -> "${target.nodeName}/${target.nodeId}" }
        val signature = listOf(
            event.type,
            event.uid,
            event.packageNames.joinToString("|"),
            event.inbound,
            event.routeRule,
            event.outbound,
            event.fromOutbound,
            event.chain.joinToString(">"),
            resolvedTargets,
            event.destination,
            event.domain,
            event.attributionStatus
        ).joinToString(";")
        if (applicationRouteTraceSignatures[event.id] == signature) return@forEach
        applicationRouteTraceSignatures[event.id] = signature
        val line = "[APP_ROUTE_TRACE] connection=${event.id} type=${event.type} " +
            "uid=${event.uid ?: -1} packages=${event.packageNames.joinToString("|")} " +
            "inbound=${event.inbound.orEmpty()} rule=${event.routeRule.orEmpty()} " +
            "outbound=${event.outbound.orEmpty()} from=${event.fromOutbound.orEmpty()} " +
            "chain=${event.chain.joinToString(">")} targets=$resolvedTargets " +
            "destination=${event.destination.orEmpty()} domain=${event.domain.orEmpty()} " +
            "attribution=${event.attributionStatus}"
        Log.i(CommandManager.TAG, line)
        LogRepository.getInstance().addAlwaysLog("INFO $line")
        if (event.type == ConnectionTrafficAttributor.EVENT_CLOSED) {
            applicationRouteTraceSignatures.remove(event.id)
        }
    }
}

internal fun CommandManager.recordAttributedTraffic(records: List<AttributedConnectionTraffic>) {
    val repository = TrafficRepository.getInstance(context)
    records.forEach { record ->
        // 应用自己发起的探测流量（测速、出口 IP 查询）不计入总数和分应用；
        // 包名拿不到（未归属）的记录照常记。
        if (record.packageName == context.packageName) return@forEach
        // 通知代理速率：只计 PROXY、只计一次（链式双 target 不重复），
        // DIRECT/UNKNOWN 不计，与 addRouteTraffic 今日代理流量同口径。
        if (record.route == AppTrafficRoute.PROXY) {
            proxyTrafficSpeedTracker.addProxyDelta(record.uploadDelta, record.downloadDelta)
        }
        val targets = record.targets.ifEmpty {
            setOf(
                RuntimeNodeRef(
                    nodeId = TrafficRepository.fallbackNodeId(record.route),
                    nodeName = context.getString(
                        if (record.route == AppTrafficRoute.DIRECT) {
                            R.string.traffic_direct
                        } else {
                            R.string.traffic_unattributed
                        }
                    )
                )
            )
        }
        targets.forEach { target ->
            repository.addTraffic(
                nodeId = target.nodeId,
                uploadDiff = record.uploadDelta,
                downloadDiff = record.downloadDelta,
                nodeName = target.nodeName
            )
        }
        // 同一笔连接事件再记一份分应用直连 / 代理（只记一次，不按 targets 重复记）。
        repository.addAppTraffic(
            packageName = record.packageName,
            uploadDiff = record.uploadDelta,
            downloadDiff = record.downloadDelta,
            route = record.route
        )
        // 同一笔连接事件再记一次出站分流（只记一次，不按 targets 重复记）。
        repository.addRouteTraffic(
            route = record.route,
            uploadDiff = record.uploadDelta,
            downloadDiff = record.downloadDelta
        )
    }
}

internal fun CommandManager.updateResolvedProxySelection(): Boolean {
    val selectedTag = CommandManager.resolveConcreteGroupSelection("PROXY", groupSelectedOutbounds) ?: return false
    if (SelectorManager.isSelectionPending()) {
        Log.d(CommandManager.TAG, "Deferring runtime node publication until explicit switch cleanup: $selectedTag")
        return false
    }
    val selected = resolveRuntimeNodeLabel(selectedTag, NodeProtectionStore.runtimeMappings()) ?: return false
    if (selected == realTimeNodeName) return false

// 只更新运行态展示，不写回用户手选节点。
// writeGroups 会在 urltest/自动切换时频繁回调，写回 activeNodeId 会造成节点乱飞。
    realTimeNodeName = selected
    VpnStateStore.setActiveLabel(selected)
    callbacks?.onRuntimeNodeChanged(selected)
    Log.i(CommandManager.TAG, "Real-time node update: tag=$selectedTag, display=$selected")
    return true
}

/**
 * 链式代理前置显示名计算/判变/发布。当前实际出口 tag（PROXY 递归解析结果）
 * 查缓存的 detour 映射：detour 是组 tag（多选 detour-auto）则查
 * groupSelectedOutbounds 得当前前置，普通 tag 即单选前置，无 detour 为空串。
 */
internal fun CommandManager.updateChainLabel(): Boolean {
    val exitTag = CommandManager.resolveConcreteGroupSelection("PROXY", groupSelectedOutbounds)
        ?: return false
    // 与出口节点发布同一口径：显式切换清理完成前不发布中间态，避免新前置配旧出口名。
    if (SelectorManager.isSelectionPending()) return false
    refreshChainConfigCacheIfNeeded(exitTag)
    val label = CommandManager.resolveChainLabel(
        exitTag = exitTag,
        detourByExitTag = chainDetourByExitTag,
        groupTags = chainGroupTags,
        groupSelections = groupSelectedOutbounds,
        resolveDisplayName = { frontTag -> resolveChainFrontDisplayName(frontTag) }
    )
    if (label == chainLabel) return false
    chainLabel = label
    callbacks?.onChainLabelChanged(label)
    Log.i(CommandManager.TAG, "Chain label update: exit=$exitTag, front=$label")
    return true
}

private fun CommandManager.resolveChainFrontDisplayName(frontTag: String): String? {
    // ConfigRepository.resolveNodeNameFromOutboundTag 是 repository 包的 internal 扩展，
    // 本文件已 wildcard import repository.*，服务侧可达（processConnections 同款用法）。
    // :bg 进程的 lastTagToNodeName 可能未填充，再以跨进程 runtimeMappings 兜底；
    // 两者都 miss 时纯函数剥 #后缀显示原 tag。
    return runCatching {
        ConfigRepository.getInstance(context).resolveNodeNameFromOutboundTag(frontTag)
    }.getOrNull()?.takeIf { it.isNotBlank() }
        ?: NodeProtectionStore.runtimeMappings()[frontTag]?.nodeName?.takeIf { it.isNotBlank() }
}

private fun CommandManager.refreshChainConfigCacheIfNeeded(exitTag: String) {
    val nowMs = SystemClock.elapsedRealtime()
    // 出口 tag 不在缓存的 outbound 集合里说明配置已换（热切换/重连），立即查指纹；
    // 否则按间隔节流 stat，GROUP 500ms 推送不每次碰文件系统。
    if (exitTag in chainOutboundTags &&
        nowMs - chainConfigCheckedAtMs < CHAIN_CONFIG_CHECK_INTERVAL_MS
    ) {
        return
    }
    chainConfigCheckedAtMs = nowMs
    val configFile = File(
        ServiceStateHolder.lastConfigPath
            ?: File(context.filesDir, "running_config.json").absolutePath
    )
    val cacheKey = "${configFile.absolutePath}:${configFile.lastModified()}:${configFile.length()}"
    if (cacheKey == chainConfigCacheKey) return
    // 先记指纹再解析：文件损坏/写一半时不每推重读，写完后 mtime/长度变化自然重刷。
    chainConfigCacheKey = cacheKey
    val outbounds = runCatching {
        Gson().fromJson(configFile.readText(), SingBoxConfig::class.java)?.outbounds.orEmpty()
    }.onFailure { error ->
        Log.w(CommandManager.TAG, "Failed to load running config for chain label: ${error.message}")
    }.getOrDefault(emptyList())
    if (outbounds.isEmpty()) return
    chainOutboundTags = outbounds.mapTo(mutableSetOf()) { it.tag }
    chainGroupTags = outbounds
        .filter {
            it.type.equals("selector", ignoreCase = true) ||
                it.type.equals("urltest", ignoreCase = true) ||
                it.type.equals("url-test", ignoreCase = true)
        }
        .mapTo(mutableSetOf()) { it.tag }
    chainDetourByExitTag = outbounds
        .mapNotNull { outbound ->
            outbound.detour?.trim()?.takeIf { it.isNotEmpty() }?.let { outbound.tag to it }
        }
        .toMap()
}

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod", "NestedBlockDepth")
internal fun CommandManager.processConnections(items: List<Connection>) {
    var newestConnection: Connection? = null
    val ids = ArrayList<String>(64)
    val egressCounts = LinkedHashMap<String, Int>()
    val configRepo = ConfigRepository.getInstance(context)

    for (connection in items) {
        if (connection.closedAt > 0) continue
        val outbound = connection.outbound

        if (newestConnection == null || connection.createdAt > newestConnection.createdAt) {
            newestConnection = connection
        }

        val id = connection.id
        if (!id.isNullOrBlank()) {
            ids.add(id)
        }

        var candidateTag: String? = outbound
        if (candidateTag.isNullOrBlank()) {
            candidateTag = null
        }

        if (!candidateTag.isNullOrBlank()) {
            val resolved = callbacks?.resolveEgressNodeName(candidateTag)
                ?: configRepo.resolveNodeNameFromOutboundTag(candidateTag)
                ?: candidateTag
            if (!resolved.isNullOrBlank()) {
                egressCounts[resolved] = (egressCounts[resolved] ?: 0) + 1
            }
        }
    }

    recentConnectionIds = ids

    val newLabel = when {
        egressCounts.isEmpty() -> null
        egressCounts.size == 1 -> egressCounts.keys.first()
        else -> {
            val sorted = egressCounts.entries.sortedByDescending { it.value }.map { it.key }
            val top = sorted.take(2)
            val more = sorted.size - top.size
            if (more > 0) "Mixed: ${top.joinToString(" + ")}(+$more)"
            else "Mixed: ${top.joinToString(" + ")}"
        }
    }

    val labelChanged = newLabel != activeConnectionLabel
    if (labelChanged) {
        activeConnectionLabel = newLabel
        if (newLabel != lastConnectionsLabelLogged) {
            lastConnectionsLabelLogged = newLabel
            Log.d(CommandManager.TAG, "Connections label updated: ${newLabel ?: "(null)"}")
        }
    }

    val newNode = newestConnection?.chain.orEmpty()
        .lastOrNull { it.isNotBlank() }

    if (newNode != activeConnectionNode || labelChanged) {
        activeConnectionNode = newNode
        callbacks?.requestNotificationUpdate(false)
    }
}

internal fun CommandManager.cleanup() {
    stop()
    groupSelectedOutbounds.clear()
    realTimeNodeName = null
    chainLabel = ""
    chainConfigCheckedAtMs = 0L
    activeConnectionNode = null
    activeConnectionLabel = null
    recentConnectionIds = emptyList()
    connectionsSnapshot = null
    synchronized(connectionSnapshotDiffers) { connectionSnapshotDiffers.remove(this) }
    applicationRouteTraceSignatures.clear()
    connectionTrafficAttributor.clear()
    connectionStormGuard.clear()
    callbacks = null
}
