package com.mubox.app.service.manager

import android.app.NotificationManager
import android.content.Context
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import com.mubox.app.core.BoxWrapperManager
import com.mubox.app.core.SelectorManager
import com.mubox.app.ipc.SingBoxIpcHub
import com.mubox.app.repository.LogRepository
import com.mubox.app.service.notification.VpnNotificationManager
import com.mubox.app.service.network.ProxyTrafficSpeedTracker
import com.mubox.app.service.network.TrafficMonitor
import io.nekohasekai.libbox.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal class TrafficStatusGate {
    internal val lock = Any()
    internal var accepting = false

    fun start() = synchronized(lock) {
        accepting = true
    }

    fun stopAndWait() = synchronized(lock) {
        accepting = false
    }

    fun runIfActive(block: () -> Unit) = synchronized(lock) {
        if (accepting) block()
    }
}

@Suppress("LargeClass", "TooManyFunctions")
class CommandManager(
    internal val context: Context,
    internal val serviceScope: CoroutineScope
) {
    companion object {
        internal const val TAG = "CommandManager"
        internal const val MAX_LOG_LINES = 300
        internal const val PORT_RELEASE_TIMEOUT_MS = 10000L
        internal const val PORT_CHECK_INTERVAL_MS = 50L
        internal const val MAX_GROUP_SELECTION_DEPTH = 4
        internal const val BASE_COMMAND_CLIENT_COUNT = 3
        internal const val TELEGRAM_PACKAGE = "org.telegram.messenger"
        internal const val GROUP_STATUS_INTERVAL_MS = 500L
        internal const val STATUS_INTERVAL_MS = 3000L
        internal const val CONNECTIONS_INTERVAL_MS = 1000L
        internal const val POWER_SAVING_STATUS_INTERVAL_MS = 10_000L
        internal const val POWER_SAVING_GROUP_INTERVAL_MS = 5_000L
        internal const val POWER_SAVING_CONNECTIONS_INTERVAL_MS = 10_000L

        internal fun statusIntervalNs(powerSaving: Boolean): Long =
            (if (powerSaving) POWER_SAVING_STATUS_INTERVAL_MS else STATUS_INTERVAL_MS) * 1_000_000L

        internal fun groupStatusIntervalNs(powerSaving: Boolean): Long =
            (if (powerSaving) POWER_SAVING_GROUP_INTERVAL_MS else GROUP_STATUS_INTERVAL_MS) * 1_000_000L

        internal fun connectionsIntervalNs(powerSaving: Boolean): Long =
            (if (powerSaving) POWER_SAVING_CONNECTIONS_INTERVAL_MS else CONNECTIONS_INTERVAL_MS) * 1_000_000L
        internal const val COMMAND_LOG_READY_TIMEOUT_MS = 5_000L
        internal const val COMMAND_LOG_HEARTBEAT_TIMEOUT_MS = 15_000L
        internal const val COMMAND_LOG_STABLE_WINDOW_MS = 30_000L
        internal const val BASE_COMMAND_HEARTBEAT_TIMEOUT_MS = 15_000L
        // 省电 STATUS 推送间隔 10s，心跳超时须留足余量，否则夜间抖动会误判
        // 通道丢失并触发全量恢复重建，把省电收益吃回去。
        internal const val POWER_SAVING_BASE_COMMAND_HEARTBEAT_TIMEOUT_MS = 25_000L
        // 热替换失败不设放弃上限：退避封顶后持续重试，直到
        // applied == isPowerSavingMode 或会话结束。旧实现 3 次失败
        // 放弃且同标志早退，间隔永远停在错误档位。
        internal const val POWER_SAVING_REBUILD_RETRY_MAX_DELAY_MS = 5 * 60_000L

        internal fun shouldSchedulePowerSavingRebuild(
            appliedMode: Boolean?,
            targetMode: Boolean,
            sessionActive: Boolean,
            controlRecoveryStopped: Boolean,
            hasFdProvider: Boolean
        ): Boolean = sessionActive && !controlRecoveryStopped && !hasFdProvider &&
            appliedMode != targetMode

        // 连续失败指数退避 500ms→…→封顶 5 分钟一试，不放弃（applied==最新
        // 标志或会话结束才停）；成功/标志翻转时 attempt 清零恢复快重试，
        // 退出省电不被长退避拖住。
        internal fun powerSavingRebuildRetryDelayMs(attempt: Int): Long {
            val shift = (attempt - 1).coerceIn(0, 10)
            return minOf(500L * (1L shl shift), POWER_SAVING_REBUILD_RETRY_MAX_DELAY_MS)
        }

        internal fun baseCommandHeartbeatTimeoutMs(powerSaving: Boolean): Long =
            if (powerSaving) {
                POWER_SAVING_BASE_COMMAND_HEARTBEAT_TIMEOUT_MS
            } else {
                BASE_COMMAND_HEARTBEAT_TIMEOUT_MS
            }

        /**
         * 三路 base client 热替换时的回调 fencing：activeToken 为当前已安装
         * client 的 token（0 = 启动期 client，未发生过热替换）；旧 client 在
         * 被 disconnect 后迟到的 disconnected/推送回调 token 对不上，直接丢弃，
         * 避免误报通道断开触发全量恢复、或连接事件被新旧两路重复处理。
         * 新 client 在正式安装（swap）前推送的回调同样对不上，也会被丢弃，
         * 此时旧 client 仍在工作，不丢数据。
         */
        internal fun acceptsBaseClientCallback(activeToken: Long, callbackToken: Long): Boolean =
            activeToken == callbackToken

        internal val COMMAND_LOG_RECONNECT_DELAYS_MS = longArrayOf(500L, 1_000L, 2_000L, 4_000L, 8_000L)
        internal val TARGETED_CLOSE_DISPATCHER = Dispatchers.IO.limitedParallelism(8)

        internal fun commandLogReconnectDelay(failureCount: Int): Long {
            require(failureCount > 0)
            return COMMAND_LOG_RECONNECT_DELAYS_MS[
                (failureCount - 1).coerceAtMost(COMMAND_LOG_RECONNECT_DELAYS_MS.lastIndex)
            ]
        }

        internal fun acceptsCommandLogCallback(
            sessionGeneration: Long,
            activeSessionGeneration: Long,
            clientToken: Long,
            activeClientToken: Long,
            pendingClientToken: Long
        ): Boolean = sessionGeneration > 0L &&
            sessionGeneration == activeSessionGeneration &&
            clientToken > 0L &&
            (clientToken == activeClientToken || clientToken == pendingClientToken)

        internal fun shouldNotifyCommandLogObserver(replayed: Boolean): Boolean = !replayed

        internal fun nextCommandLogFailureCount(previous: Int, stable: Boolean): Int =
            if (stable) 1 else previous + 1

        internal fun isCommandHeartbeatStale(
            lastHeartbeatMs: Long?,
            nowMs: Long,
            timeoutMs: Long = BASE_COMMAND_HEARTBEAT_TIMEOUT_MS
        ): Boolean = lastHeartbeatMs == null || nowMs < lastHeartbeatMs || nowMs - lastHeartbeatMs > timeoutMs

        internal fun isBaseCommandChannelStale(
            lastHeartbeatMs: Long?,
            sessionStartedAtMs: Long,
            nowMs: Long,
            timeoutMs: Long = BASE_COMMAND_HEARTBEAT_TIMEOUT_MS
        ): Boolean = isCommandHeartbeatStale(lastHeartbeatMs ?: sessionStartedAtMs, nowMs, timeoutMs)

        internal fun dispatchKernelLog(
            message: String,
            uiLogsEnabled: Boolean,
            observer: ((String) -> Unit)?,
            addToRepository: (String) -> Unit
        ) {
            observer?.invoke(message)
            if (uiLogsEnabled) {
                addToRepository(message)
            }
        }

        internal fun resolveConcreteGroupSelection(
            rootTag: String,
            selections: Map<String, String>,
            maxDepth: Int = MAX_GROUP_SELECTION_DEPTH
        ): String? {
            var current = rootTag
            val visited = mutableSetOf<String>()
            var concreteTag: String? = null
            run resolution@{
                repeat(maxDepth) {
                    if (!visited.add(current)) return@resolution
                    val selected = selections[current]?.trim()?.takeIf { it.isNotBlank() }
                        ?: return@resolution
                    if (selected !in selections) {
                        concreteTag = selected.takeUnless { it.endsWith("#AUTO", ignoreCase = true) }
                        return@resolution
                    }
                    current = selected
                }
            }
            return concreteTag
        }

        /**
         * 链式代理前置显示名解析（纯函数，便于单测四分支）。
         * exitTag 为 PROXY 递归解析出的实际出口 tag；detourByExitTag / groupTags
         * 来自 running_config.json 缓存；groupSelections 为内核 GROUP 推送的
         * 组当前选中（多选前置的 detour-auto urltest 组在此查当前前置）。
         * 无 detour（非链式）或 detour 组尚未推送选中时返回空串，主界面不显示。
         */
        internal fun resolveChainLabel(
            exitTag: String?,
            detourByExitTag: Map<String, String>,
            groupTags: Set<String>,
            groupSelections: Map<String, String>,
            resolveDisplayName: (String) -> String?
        ): String {
            val exit = exitTag?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
            val detourTag = detourByExitTag[exit]?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
            val frontTag = if (detourTag in groupTags) {
                resolveConcreteGroupSelection(detourTag, groupSelections)
                    ?: groupSelections[detourTag]?.trim()?.takeIf {
                        it.isNotEmpty() && it !in groupTags &&
                            !it.endsWith("#AUTO", ignoreCase = true)
                    }
                    ?: return ""
            } else {
                detourTag
            }
            return resolveDisplayName(frontTag)?.trim()?.takeIf { it.isNotEmpty() }
                ?: stripRuntimeTagSuffix(frontTag)
        }

        /**
         * runtime tag 仅在同名冲突时带 "#<profileId 前 8 位>[-序号]" 后缀
         * （allocateRuntimeTag），显示名解析不到时剥后缀兜底，避免把后缀露给用户。
         */
        internal fun stripRuntimeTagSuffix(tag: String): String {
            val hashIndex = tag.lastIndexOf('#')
            if (hashIndex <= 0) return tag
            val suffix = tag.substring(hashIndex + 1)
            val isCollisionSuffix = suffix.isNotEmpty() && suffix.length <= 12 &&
                suffix.all { it.isLetterOrDigit() || it == '-' || it == '_' }
            return if (isCollisionSuffix) tag.substring(0, hashIndex) else tag
        }
    }

    fun interface KernelLogObserver {
        fun onKernelLog(message: String)
    }

    // Command Server/Client
    internal var commandServer: CommandServer? = null

    @Volatile
    var isPowerSavingMode: Boolean = false
        private set

    /**
     * 省电降频开关。命令通道的推送间隔是建 client 时的
     * CommandClientOptions（创建后不可改），所以标志位变化时热替换三路
     * base client（STATUS/GROUP/CONNECTIONS）使新间隔立即生效，而不是
     * 等下次启动/重连——整夜不重连时旧实现等于从不降频。
     * 热替换只换三路 base client：日志通道、session generation、流量与
     * 分组状态都不动，用户回前台退出省电时也不会闪 readiness。
     */
    fun setPowerSavingMode(enabled: Boolean) {
        val changed = isPowerSavingMode != enabled
        isPowerSavingMode = enabled
        if (changed) {
            Log.i(TAG, "Power saving mode changed: powerSaving=$enabled")
        }
        // 同标志也调度：applied 与标志不一致时（热替换曾失败）必须补换，
        // 不能因标志未变早退。applied == 标志时 schedule 内部会跳过。
        scheduleBaseClientRebuildForPowerSaving()
    }

    private fun scheduleBaseClientRebuildForPowerSaving() {
        val shouldSchedule = synchronized(runtimeAccess) {
            shouldSchedulePowerSavingRebuild(
                appliedMode = appliedBaseClientPowerSavingMode,
                targetMode = isPowerSavingMode,
                sessionActive = activeCommandSessionGeneration > 0L && runtimeHandle != null,
                controlRecoveryStopped = controlRecoveryStopped,
                hasFdProvider = commandFdProvider != null
            )
        }
        // commandFdProvider != null 是 Root 模式：其通道走 FD 并行建连未经
        // 验证，且 Root 侧目前不接省电回调；保持旧行为（下次重连生效），
        // 不在这里冒险。VPN 本地通道 commandFdProvider 恒为 null；
        // ProxyOnly 不用 CommandManager，不在此路径内。
        if (!shouldSchedule) return
        serviceScope.launch(Dispatchers.IO) { rebuildBaseClientsForPowerSaving() }
    }

    /**
     * make-before-break 热替换：先按目标间隔建好三路新 client，校验
     * generation/标志位未变后一次性 swap 引用，再 disconnect 旧 client。
     * 任一步失败都保留旧 client 继续工作（降频没生效但不断通道），
     * 有限次退避重试；通道真死时仍有既有恢复路径兜底，且恢复重建会
     * 直接按当前 isPowerSavingMode 建 client。
     */
    @Suppress("LongMethod", "CognitiveComplexMethod")
    internal suspend fun rebuildBaseClientsForPowerSaving() {
        baseClientRebuildMutex.withLock {
            var attempt = 0
            var attemptTarget: Boolean? = null
            while (true) {
                val plan = synchronized(runtimeAccess) {
                    val generation = activeCommandSessionGeneration
                    if (generation <= 0L || runtimeHandle == null ||
                        controlRecoveryStopped || commandFdProvider != null
                    ) {
                        return@synchronized null
                    }
                    val target = isPowerSavingMode
                    if (appliedBaseClientPowerSavingMode == target) return@synchronized null
                    generation to target
                } ?: return
                val (generation, target) = plan
                // 标志翻转（尤其退出省电）恢复快重试，不继承旧目标的长退避。
                if (attemptTarget != target) {
                    attempt = 0
                    attemptTarget = target
                }
                attempt += 1
                val createdClients = mutableListOf<CommandClient>()
                try {
                    val statusToken = baseClientTokenSequence.incrementAndGet()
                    val groupToken = baseClientTokenSequence.incrementAndGet()
                    val connectionsToken = baseClientTokenSequence.incrementAndGet()
                    val statusClient = createConnectedCommandClient(
                        createClientHandler(generation, BaseCommandChannel.STATUS, statusToken),
                        fdProvider = null
                    ) { CommandClientOptions(commands = listOf(CommandStatus), statusInterval = statusIntervalNs(target)) }
                    createdClients += statusClient
                    val groupClient = createConnectedCommandClient(
                        createClientHandler(generation, BaseCommandChannel.GROUP, groupToken),
                        fdProvider = null
                    ) { CommandClientOptions(commands = listOf(CommandGroup), statusInterval = groupStatusIntervalNs(target)) }
                    createdClients += groupClient
                    val connectionsClient = createConnectedCommandClient(
                        createClientHandler(generation, BaseCommandChannel.CONNECTIONS, connectionsToken),
                        fdProvider = null
                    ) { CommandClientOptions(commands = listOf(CommandConnections), statusInterval = connectionsIntervalNs(target)) }
                    createdClients += connectionsClient
                    val oldClients = synchronized(runtimeAccess) {
                        val handle = runtimeHandle
                        if (generation != activeCommandSessionGeneration || handle == null ||
                            controlRecoveryStopped || isPowerSavingMode != target
                        ) {
                            null
                        } else {
                            val old = listOfNotNull(
                                handle.statusClient,
                                handle.groupClient,
                                handle.connectionsClient
                            )
                            commandClient = statusClient
                            commandClientGroup = groupClient
                            commandClientConnections = connectionsClient
                            runtimeHandle = handle.copy(
                                statusClient = statusClient,
                                groupClient = groupClient,
                                connectionsClient = connectionsClient
                            )
                            activeBaseClientTokens[BaseCommandChannel.STATUS] = statusToken
                            activeBaseClientTokens[BaseCommandChannel.GROUP] = groupToken
                            activeBaseClientTokens[BaseCommandChannel.CONNECTIONS] = connectionsToken
                            appliedBaseClientPowerSavingMode = target
                            // 与引用 swap 同一临界区绑定热切换 client，
                            // 不留 commandClient 已换、SelectorManager
                            // 仍指旧 client 的窗口。
                            SelectorManager.updateCommandClient(statusClient, this)
                            // 给新 STATUS client 一个完整心跳窗口：旧心跳可能已
                            // 接近超时，而省电间隔下首推最长 10s 后才到。
                            baseCommandHeartbeatAtMs[BaseCommandChannel.STATUS] =
                                SystemClock.uptimeMillis()
                            old
                        }
                    }
                    if (oldClients == null) {
                        createdClients.forEach { client -> runCatching { client.disconnect() } }
                        Log.i(TAG, "Discarded stale base client rebuild generation=$generation")
                        attempt = 0
                        attemptTarget = null
                        continue
                    }
                    oldClients.forEach { client ->
                        runCatching { client.disconnect() }
                            .onFailure { Log.w(TAG, "Failed to disconnect replaced base client", it) }
                    }
                    Log.i(
                        TAG,
                        "Base command clients rebuilt for powerSaving=$target " +
                            "(status=${statusIntervalNs(target) / 1_000_000L}ms, " +
                            "group=${groupStatusIntervalNs(target) / 1_000_000L}ms, " +
                            "connections=${connectionsIntervalNs(target) / 1_000_000L}ms)"
                    )
                    attempt = 0
                    attemptTarget = null
                    // 循环复查：重建期间标志位又翻转时按最新目标再换一轮。
                } catch (error: CancellationException) {
                    createdClients.forEach { client -> runCatching { client.disconnect() } }
                    throw error
                } catch (error: Exception) {
                    createdClients.forEach { client -> runCatching { client.disconnect() } }
                    Log.w(
                        TAG,
                        "Base client rebuild for powerSaving=$target failed attempt=$attempt, " +
                            "keeping existing clients",
                        error
                    )
                    // 不放弃：退避封顶持续重试，直到 applied == 目标
                    // 或会话结束（plan 为 null 时循环自然退出）。退避分片
                    // 等待：标志翻转（尤其退出省电）1 秒内打断长退避，
                    // 回循环头按新目标快重试，不被封顶 5 分钟拖住。
                    var remainingMs = powerSavingRebuildRetryDelayMs(attempt)
                    while (remainingMs > 0L) {
                        val sliceMs = minOf(remainingMs, 1_000L)
                        delay(sliceMs)
                        remainingMs -= sliceMs
                        val flipped = synchronized(runtimeAccess) {
                            isPowerSavingMode != target
                        }
                        if (flipped) break
                    }
                }
            }
        }
    }

    // 当前已安装三路 base client 的间隔模式；null = 尚未安装/已拆除。
    // 与 isPowerSavingMode 不一致即需要热替换（见 setPowerSavingMode）。
    internal var appliedBaseClientPowerSavingMode: Boolean? = null
    internal val activeBaseClientTokens = mutableMapOf<BaseCommandChannel, Long>()
    internal val baseClientTokenSequence = AtomicLong(0L)
    internal val baseClientRebuildMutex = Mutex()
    internal var commandClient: CommandClient? = null
    internal var commandClientGroup: CommandClient? = null
    internal var commandClientLogs: CommandClient? = null
    internal var commandClientConnections: CommandClient? = null
    internal val runtimeAccess = Any()
    internal val runtimeGeneration = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile internal var runtimeHandle: CommandRuntimeHandle? = null

    internal data class CommandRuntimeHandle(
        val generation: Long,
        val server: CommandServer?,
        val statusClient: CommandClient?,
        val groupClient: CommandClient?,
        val logClient: CommandClient?,
        val connectionsClient: CommandClient?
    )

    internal data class DetachedCommandRuntime(
        val handle: CommandRuntimeHandle?,
        val logSupervisor: Job?,
        val logReady: CompletableDeferred<Unit>?
    )

    internal data class CommandLogAttemptSignals(
        val ready: CompletableDeferred<Unit> = CompletableDeferred(),
        val disconnected: CompletableDeferred<String?> = CompletableDeferred(),
        val heartbeat: Channel<Unit> = Channel(Channel.CONFLATED)
    )

    internal enum class BaseCommandChannel {
        STATUS,
        GROUP,
        CONNECTIONS
    }

    @Volatile
    internal var kernelLogObserver: KernelLogObserver? = null

    internal var commandFdProvider: (() -> ParcelFileDescriptor?)? = null

    internal var commandLogReconnectEnabled = false

    internal var commandLogReconnectJob: Job? = null
    internal var localControlRecoveryJob: Job? = null
    internal var controlRecoveryStopped = false

    internal var activeCommandSessionGeneration = 0L
    internal var commandSessionStartedAtMs = 0L
    internal var activeCommandLogClientToken = 0L
    internal var pendingCommandLogClientToken = 0L
    internal val commandLogClientTokenSequence = AtomicLong(0L)
    internal var commandLogSessionReady: CompletableDeferred<Unit>? = null
    internal val readyBaseCommandChannels = mutableSetOf<BaseCommandChannel>()
    internal val baseCommandHeartbeatAtMs = mutableMapOf<BaseCommandChannel, Long>()
    internal var commandBaseHealthy = false
    internal var commandLogHealthy = false
    internal var commandLogHeartbeatAtMs = 0L
    internal var lastPublishedControlHealth: Boolean? = null

    internal val trafficStatusGate = TrafficStatusGate()
    internal var connectionsSnapshot: Connections? = null

    internal val groupSelectedOutbounds = ConcurrentHashMap<String, String>()
    @Volatile var realTimeNodeName: String? = null
        internal set

    /** 链式代理当前前置节点显示名；非链式/未解析时为空串。 */
    @Volatile var chainLabel: String = ""
        internal set

    // running_config.json 的 detour 映射缓存：GROUP 推送 500ms 一次，
    // 不能每次读文件；配置应用后靠文件指纹（路径+mtime+长度）变化刷新。
    internal var chainDetourByExitTag: Map<String, String> = emptyMap()
    internal var chainGroupTags: Set<String> = emptySet()
    internal var chainOutboundTags: Set<String> = emptySet()
    internal var chainConfigCacheKey: String = ""
    internal var chainConfigCheckedAtMs: Long = 0L

    @Volatile var activeConnectionNode: String? = null
        internal set
    @Volatile var activeConnectionLabel: String? = null
        internal set
    var recentConnectionIds: List<String> = emptyList()
        internal set

    internal val trafficMonitor = TrafficMonitor()
    internal val proxyTrafficSpeedTracker = ProxyTrafficSpeedTracker()
    internal val connectionTrafficAttributor = ConnectionTrafficAttributor()
    internal val connectionStormGuard = ConnectionStormGuard()
    internal val connectionIncidentHistory = ConnectionIncidentHistory(context)
    internal val directConnectionIncidentHistory = DirectConnectionIncidentHistory(
        context,
        SingBoxIpcHub.serviceInstanceId()
    )
    internal val applicationRouteTraceSignatures = mutableMapOf<String, String>()
    internal val telegramUid: Int? = runCatching {
        context.packageManager.getApplicationInfo(TELEGRAM_PACKAGE, 0).uid
    }.getOrNull()
    internal var lastConnectionsLabelLogged: String? = null

    interface Callbacks {
        fun requestNotificationUpdate(force: Boolean)
        fun resolveEgressNodeName(tagOrSelector: String?): String?
        fun onGroupSelectionChanged(groupTag: String, selectedTag: String) {}
        fun onRuntimeNodeChanged(nodeName: String) {}
        fun onChainLabelChanged(label: String) {}
        /** CommandStatus 全连接总量（含 direct）：只给自动切换隔离用，不写通知速率。 */
        fun onTrafficUpdate(snapshot: TrafficMonitor.TrafficSnapshot) {}
        /** route==PROXY delta 聚合的代理速率：通知 currentUpload/DownloadSpeed 只写这个。 */
        fun onProxyTrafficUpdate(snapshot: TrafficMonitor.TrafficSnapshot) {}
        fun onControlChannelHealth(ready: Boolean) {}
        fun onControlChannelRecoveryRequired(reason: String) {}
        fun onServiceStop(): Unit
        fun onServiceReload(): Unit
    }

    internal var callbacks: Callbacks? = null

    fun init(callbacks: Callbacks) {
        this.callbacks = callbacks
    }

    fun setKernelLogObserver(observer: KernelLogObserver?) {
        kernelLogObserver = observer
    }

    fun handleOutboundFailureBurst(outboundTag: String, failureCount: Int, nowMs: Long): Boolean {
        val decision = connectionStormGuard.observeOutboundFailureBurst(outboundTag, failureCount, nowMs)
        enforceConnectionStormGuard(decision)
        return decision != null
    }

    internal fun connectionAttributionSnapshot(): ConnectionAttributionSnapshot {
        return connectionStormGuard.snapshot()
    }

    @Suppress("UNUSED_PARAMETER")
    fun createServer(platformInterface: PlatformInterface): Result<CommandServer> = runCatching {
        val serverHandler = object : CommandServerHandler {
            override fun serviceStop() {
                Log.i(TAG, "serviceStop requested")
                callbacks?.onServiceStop()
            }

            override fun serviceReload() {
                Log.i(TAG, "serviceReload requested")
                callbacks?.onServiceReload()
            }

            override fun getSystemProxyStatus(): SystemProxyStatus = SystemProxyStatus(available = false, enabled = false)

            override fun setSystemProxyEnabled(enabled: Boolean) {}

            override fun triggerNativeCrash() = Unit

            override fun connectSSHAgent(): Int = -1

            override fun writeDebugMessage(message: String) {
                if (message.isNotBlank()) {
                    Log.d(TAG, message)
                }
            }
        }

        val server = checkNotNull(newCommandServer(serverHandler, platformInterface))
        Log.i(TAG, "CommandServer created")
        server
    }

    fun startServer(server: CommandServer): Result<Unit> = runCatching {
        server.start()
        Log.i(TAG, "CommandServer started")

        // BoxWrapperManager.init 延迟到 libbox 启动后调用
        // 避免 hasSelector() 在 box 未运行时超时阻塞 ~1.5s
    }

    fun clearStaleServerForStartup(): Result<Boolean> = runCatching {
        val staleServer = synchronized(runtimeAccess) {
            if (runtimeHandle != null) return@runCatching false
            commandServer.also { commandServer = null }
        } ?: return@runCatching false

        runCatching { staleServer.closeService() }
            .onFailure { Log.d(TAG, "Stale CommandServer service was already closed: ${it.message}") }
        staleServer.close()
        Log.w(TAG, "Cleared stale CommandServer before startup")
        true
    }

    fun hasActiveRuntime(): Boolean = synchronized(runtimeAccess) { runtimeHandle != null }

    fun adoptServer(server: CommandServer) {
        val staleServer = synchronized(runtimeAccess) {
            if (commandServer == null || commandServer === server) {
                commandServer = server
                return@synchronized null
            }
            check(runtimeHandle == null) { "Active CommandServer cannot be replaced" }
            commandServer.also { commandServer = server }
        }
        if (staleServer != null) {
            runCatching { staleServer.closeService() }
            runCatching { staleServer.close() }
            Log.w(TAG, "Replaced stale CommandServer during adoption")
        }
    }

    fun startService(configContent: String, platformInterface: PlatformInterface): Result<Unit> = runCatching {
        val overrideOptions = OverrideOptions(autoRedirect = false, includePackage = emptyList(), excludePackage = emptyList())
        commandServer?.startOrReloadService(configContent, overrideOptions)
            ?: throw IllegalStateException("CommandServer not created")
        Log.i(TAG, "CommandServer service started")
    }

    fun closeService(): Result<Unit> = runCatching {
        commandServer?.closeService()
            ?: throw IllegalStateException("CommandServer not created")
        Log.i(TAG, "CommandServer service closed")
    }

    fun startClients(): Result<Unit> = startClients(null)

    suspend fun startClientsWithFd(
        fdProvider: () -> ParcelFileDescriptor?,
        preserveServerOnFailure: Boolean = false
    ): Result<Unit> {
        val started = startClients(fdProvider, preserveServerOnFailure)
        if (started.isFailure) return started
        val generation = currentRuntimeGeneration()
        return runCatching { awaitCommandLogReady(generation) }.onFailure {
            stop(closeServer = !preserveServerOnFailure, expectedRuntimeGeneration = generation)
        }
    }

    internal fun startClients(
        fdProvider: (() -> ParcelFileDescriptor?)?,
        preserveServerOnFailure: Boolean = false
    ): Result<Unit> =
        runCatching { beginCommandRuntime(fdProvider) }.fold(
            onSuccess = { generation ->
                startCommandClients(generation, fdProvider, preserveServerOnFailure)
            },
            onFailure = Result.Companion::failure
        )

    suspend fun reconnectControlClientsWithFd(
        fdProvider: () -> ParcelFileDescriptor?
    ): Result<Unit> = withContext(Dispatchers.IO) { reconnectControlClients(fdProvider) }

    internal suspend fun reconnectControlClients(
        fdProvider: (() -> ParcelFileDescriptor?)? = null,
        expectedGeneration: Long? = null
    ): Result<Unit> = runCatching {
        val (detached, generation) = synchronized(runtimeAccess) {
            check(!controlRecoveryStopped) { "Control recovery stopped" }
            check(expectedGeneration == null || expectedGeneration == currentRuntimeGeneration()) {
                "Control runtime changed before recovery"
            }
            check(fdProvider != null || commandServer != null) { "Command server is unavailable" }
            val previous = requireNotNull(detachCommandRuntime(preserveServer = true))
            previous to beginCommandRuntime(fdProvider)
        }
        detached.logSupervisor?.cancel()
        detached.logReady?.cancel()
        stopTrafficUpdatesAndWait()
        val handle = detached.handle
        listOfNotNull(handle?.statusClient, handle?.groupClient, handle?.logClient, handle?.connectionsClient)
            .forEach { client ->
                runCatching { client.disconnect() }
                    .onFailure { Log.w(TAG, "Failed to disconnect stale control client", it) }
            }
        connectionsSnapshot = null
        try {
            currentCoroutineContext().ensureActive()
            startCommandClients(generation, fdProvider, preserveServerOnFailure = true).getOrThrow()
            awaitCommandLogReady(generation)
        } catch (error: Exception) {
            stop(closeServer = false, expectedRuntimeGeneration = generation)
            throw error
        }
        synchronized(runtimeAccess) {
            check(generation == activeCommandSessionGeneration) { "Control runtime changed after recovery" }
            SelectorManager.updateCommandClient(commandClient, this)
        }
        Log.i(TAG, "Control clients reconnected without restarting CommandServer")
        Unit
    }.onFailure { error ->
        if (error is CancellationException) throw error
    }

    @Suppress("LongMethod")
    internal fun startCommandClients(
        generation: Long,
        fdProvider: (() -> ParcelFileDescriptor?)?,
        preserveServerOnFailure: Boolean = false
    ): Result<Unit> = runCatching {
        check(isCommandSessionActive(generation)) { "Command runtime changed before client startup" }
        trafficMonitor.reset()
        proxyTrafficSpeedTracker.reset()
        connectionStormGuard.clear()
        trafficStatusGate.start()
        val statusHandler = createClientHandler(generation, BaseCommandChannel.STATUS)
        val groupHandler = createClientHandler(generation, BaseCommandChannel.GROUP)
        val connectionsHandler = createClientHandler(generation, BaseCommandChannel.CONNECTIONS)
        val logHandler = createClientHandler(generation, channel = null)
        val createdClients = mutableListOf<CommandClient>()
        // 一次捕获，避免建连期间省电标志翻转造成三路间隔不一致；
        // 翻转后的差额由热替换在安装完成后补齐。
        val powerSaving = isPowerSavingMode
        try {
            val statusClient = createConnectedCommandClient(statusHandler, fdProvider) { CommandClientOptions(commands = listOf(CommandStatus), statusInterval = statusIntervalNs(powerSaving)) }
            createdClients += statusClient
            Log.i(TAG, "CommandClient connected (Status, interval=${statusIntervalNs(powerSaving) / 1_000_000L}ms, powerSaving=$powerSaving)")

            val groupClient = createConnectedCommandClient(groupHandler, fdProvider) { CommandClientOptions(commands = listOf(CommandGroup), statusInterval = groupStatusIntervalNs(powerSaving)) }
            createdClients += groupClient
            Log.i(TAG, "CommandClient connected (Group, interval=${groupStatusIntervalNs(powerSaving) / 1_000_000L}ms, powerSaving=$powerSaving)")

            val connectionsClient = createConnectedCommandClient(connectionsHandler, fdProvider) { CommandClientOptions(commands = listOf(CommandConnections), statusInterval = connectionsIntervalNs(powerSaving)) }
            createdClients += connectionsClient
            Log.i(TAG, "CommandClient connected (Connections, interval=${connectionsIntervalNs(powerSaving) / 1_000_000L}ms, powerSaving=$powerSaving)")
            synchronized(runtimeAccess) {
                check(generation == activeCommandSessionGeneration) { "Command runtime changed during startup" }
                commandClient = statusClient
                commandClientGroup = groupClient
                commandClientConnections = connectionsClient
                runtimeHandle = CommandRuntimeHandle(
                    generation = generation,
                    server = commandServer,
                    statusClient = statusClient,
                    groupClient = groupClient,
                    logClient = null,
                    connectionsClient = connectionsClient
                )
                appliedBaseClientPowerSavingMode = powerSaving
                activeBaseClientTokens.clear()
                // 初始路径此前从未绑定，热切换（含 detour 前置自动
                // 切换）恒 command_client_missing；与三路 client 安装
                // 同一临界区绑定，owner=this 供 detach 精确解绑。
                SelectorManager.updateCommandClient(statusClient, this)
            }
            // 建连期间省电标志若已翻转，安装的间隔与目标不一致，补一轮热替换。
            if (isPowerSavingMode != powerSaving) scheduleBaseClientRebuildForPowerSaving()
        } catch (error: Exception) {
            createdClients.forEach { client -> runCatching { client.disconnect() } }
            throw error
        }
        startCommandLogSupervisor(generation, logHandler, fdProvider)

        serviceScope.launch {
            delay(3500)
            if (!isCommandSessionActive(generation)) return@launch
            val groupsSize = groupSelectedOutbounds.size
            val label = activeConnectionLabel
            if (groupsSize == 0 && label.isNullOrBlank()) {
                Log.w(TAG, "Command callbacks not observed yet")
            } else {
                Log.i(TAG, "Command callbacks OK (groups=$groupsSize)")
            }
        }
        Unit
    }.onFailure {
        stop(closeServer = !preserveServerOnFailure, expectedRuntimeGeneration = generation)
    }

    @Suppress("CognitiveComplexMethod", "CyclomaticComplexMethod", "LongMethod")
    suspend fun stopAndWaitPortRelease(
        proxyPort: Int,
        waitTimeoutMs: Long = PORT_RELEASE_TIMEOUT_MS,
        forceKillOnTimeout: Boolean = true,
        enforceReleaseOnTimeout: Boolean = false,
        preserveNotifications: Boolean = false,
        expectedRuntimeGeneration: Long = currentRuntimeGeneration()
    ): Result<Unit> = runCatching {
        Log.i(TAG, "stopAndWaitPortRelease: port=$proxyPort, timeout=${waitTimeoutMs}ms, forceKill=$forceKillOnTimeout")
        val detached = detachCommandRuntime(expectedRuntimeGeneration) ?: return@runCatching
        val capturedHandle = detached.handle
        detached.logSupervisor?.cancel()
        detached.logReady?.cancel()
        stopTrafficUpdatesAndWait()

        capturedHandle?.statusClient?.disconnect()
        capturedHandle?.groupClient?.disconnect()
        capturedHandle?.logClient?.disconnect()
        capturedHandle?.connectionsClient?.disconnect()
        BoxWrapperManager.release()
        connectionsSnapshot = null
        connectionTrafficAttributor.clear()
        connectionStormGuard.clear()

        val closeStart = SystemClock.elapsedRealtime()
        runCatching {
            capturedHandle?.server?.closeService()
        }.onFailure { e ->
            // closeService 在服务已关闭时返回 invalid argument，属于正常情况
            Log.d(TAG, "CommandServer.closeService: ${e.message} (expected if already closed)")
        }
        Log.i(TAG, "CommandServer service closed in ${SystemClock.elapsedRealtime() - closeStart}ms")

        capturedHandle?.server?.close()

        if (!preserveNotifications) {
            runCatching {
                val nm = context.getSystemService(NotificationManager::class.java)
                nm?.cancel(VpnNotificationManager.NOTIFICATION_ID)
                nm?.cancel(11) // ProxyOnlyService NOTIFICATION_ID
            }
        }

        if (proxyPort > 0) {
            Log.i(TAG, "Waiting for port $proxyPort to be released (timeout=${waitTimeoutMs}ms)...")
            val portReleased = waitForPortRelease(proxyPort, waitTimeoutMs)
            val elapsed = SystemClock.elapsedRealtime() - closeStart
            if (portReleased) {
                Log.i(TAG, "Port $proxyPort released in ${elapsed}ms")
            } else {
                if (forceKillOnTimeout) {

                    Log.e(TAG, "Port $proxyPort NOT released after ${elapsed}ms, killing process to force release")
                    android.os.Process.killProcess(android.os.Process.myPid())
                } else {
                    if (enforceReleaseOnTimeout) {
                        throw IllegalStateException(
                            "Port $proxyPort NOT released after ${elapsed}ms in strict-stop mode"
                        )
                    }
                    Log.w(TAG, "Port $proxyPort NOT released after ${elapsed}ms, " +
                        "skip force kill (forceKillOnTimeout=false)")
                    throw IllegalStateException(
                        "Port $proxyPort NOT released after ${elapsed}ms"
                    )
                }
            }
        } else {
            Log.i(TAG, "Command Server/Client stopped (no port to wait)")
        }
    }

    fun stop(
        closeServer: Boolean = true,
        expectedRuntimeGeneration: Long = 0L
    ): Result<Unit> = runCatching {
        val detached = detachCommandRuntime(expectedRuntimeGeneration, preserveServer = !closeServer)
            ?: return@runCatching
        val capturedHandle = detached.handle
        detached.logSupervisor?.cancel()
        detached.logReady?.cancel()
        stopTrafficUpdatesAndWait()
        capturedHandle?.statusClient?.disconnect()
        capturedHandle?.groupClient?.disconnect()
        capturedHandle?.logClient?.disconnect()
        capturedHandle?.connectionsClient?.disconnect()

        if (closeServer) BoxWrapperManager.release()
        connectionsSnapshot = null
        connectionTrafficAttributor.clear()
        connectionStormGuard.clear()

        if (closeServer) {
            runCatching { capturedHandle?.server?.closeService() }
                .onFailure { Log.w(TAG, "CommandServer.closeService failed: ${it.message}") }
        capturedHandle?.server?.close()
        }
        Log.i(TAG, "Command Server/Client stopped")
    }

    internal fun prepareControlRecoveryStop(): Job? = synchronized(runtimeAccess) {
        controlRecoveryStopped = true
        localControlRecoveryJob?.also { it.cancel() }
    }

    fun stopTrafficUpdatesAndWait() {
        trafficStatusGate.stopAndWait()
        trafficMonitor.reset()
        proxyTrafficSpeedTracker.reset()
    }

    internal suspend fun waitForPortRelease(port: Int, timeoutMs: Long): Boolean {
        val startTime = SystemClock.elapsedRealtime()
        while (SystemClock.elapsedRealtime() - startTime < timeoutMs) {
            if (isPortAvailable(port)) {
                return true
            }
            delay(PORT_CHECK_INTERVAL_MS)
        }
        return false
    }

    internal fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket().use { socket ->
                socket.reuseAddress = true
                socket.bind(InetSocketAddress("127.0.0.1", port))
                true
            }
        } catch (@Suppress("SwallowedException") e: Exception) {
            false
        }
    }

    fun getCommandServer(): CommandServer? = synchronized(runtimeAccess) { commandServer }

    fun getCommandClient(): CommandClient? = synchronized(runtimeAccess) { commandClient }
    fun getConnectionsClient(): CommandClient? = synchronized(runtimeAccess) { commandClientConnections }

    fun getSelectedOutbound(groupTag: String): String? = groupSelectedOutbounds[groupTag]

    fun getResolvedSelectedOutbound(groupTag: String): String? {
        return resolveConcreteGroupSelection(groupTag, groupSelectedOutbounds)
    }

    fun getGroupsCount(): Int = groupSelectedOutbounds.size

    internal fun currentRuntimeGeneration(): Long = synchronized(runtimeAccess) {
        runtimeHandle?.generation ?: activeCommandSessionGeneration
    }

    fun closeConnections(): Boolean {
        val clients = synchronized(runtimeAccess) {
            listOfNotNull(commandClientConnections, commandClient)
        }
        for (client in clients) {
            try {
                client.closeConnections()
                Log.i(TAG, "Connections closed via CommandClient")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "closeConnections failed: ${e.message}")
            }
        }
        return false
    }

    fun closeConnection(connId: String): Boolean {
        val client = synchronized(runtimeAccess) {
            commandClientConnections ?: commandClient
        } ?: return false
        return try {
            client.closeConnection(connId)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun connectionIdsForOutboundTag(outboundTag: String): Set<String> {
        return connectionStormGuard.activeConnectionIdsForOutbound(outboundTag)
    }

    suspend fun closeConnectionsById(connectionIds: Collection<String>): Set<String> {
        val ids = connectionIds.map(String::trim).filter(String::isNotBlank).distinct()
        if (ids.isEmpty()) return emptySet()
        val client = synchronized(runtimeAccess) {
            commandClientConnections ?: commandClient
        } ?: return emptySet()
        val closed = coroutineScope {
            ids.map { id ->
                async(TARGETED_CLOSE_DISPATCHER) {
                    try {
                        client.closeConnection(id)
                        id
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        Log.w(TAG, "closeConnection failed id=$id: ${error.message}")
                        null
                    }
                }
            }.awaitAll().filterNotNull().toSet()
        }
        connectionStormGuard.acknowledgeClosedConnectionIds(closed)
        return closed
    }

    internal fun beginCommandRuntime(fdProvider: (() -> ParcelFileDescriptor?)?): Long =
        synchronized(runtimeAccess) {
            check(runtimeHandle == null && activeCommandSessionGeneration == 0L) {
                "Command runtime is already active"
            }
            commandLogReconnectJob?.cancel()
            val generation = runtimeGeneration.incrementAndGet()
            activeCommandSessionGeneration = generation
            controlRecoveryStopped = false
            commandSessionStartedAtMs = SystemClock.uptimeMillis()
            commandFdProvider = fdProvider
            commandLogReconnectEnabled = true
            commandLogReconnectJob = null
            activeCommandLogClientToken = 0L
            pendingCommandLogClientToken = 0L
            commandLogSessionReady = CompletableDeferred()
            readyBaseCommandChannels.clear()
            baseCommandHeartbeatAtMs.clear()
            commandBaseHealthy = false
            commandLogHealthy = false
            commandLogHeartbeatAtMs = 0L
            lastPublishedControlHealth = null
            commandClientLogs = null
            appliedBaseClientPowerSavingMode = null
            activeBaseClientTokens.clear()
            groupSelectedOutbounds.clear()
            chainLabel = ""
            chainConfigCheckedAtMs = 0L
            generation
        }

    @Suppress("ComplexCondition")
    internal fun detachCommandRuntime(
        expectedGeneration: Long = 0L,
        preserveServer: Boolean = false
    ): DetachedCommandRuntime? =
        synchronized(runtimeAccess) {
            val observedGeneration = runtimeHandle?.generation ?: activeCommandSessionGeneration
            if (expectedGeneration > 0L && observedGeneration != expectedGeneration) {
                Log.w(TAG, "Skip stale command cleanup expected=$expectedGeneration current=$observedGeneration")
                return@synchronized null
            }
            val handle = runtimeHandle ?: if (
                commandServer != null || commandClient != null || commandClientGroup != null ||
                commandClientLogs != null || commandClientConnections != null
            ) {
                CommandRuntimeHandle(
                    generation = observedGeneration,
                    server = commandServer,
                    statusClient = commandClient,
                    groupClient = commandClientGroup,
                    logClient = commandClientLogs,
                    connectionsClient = commandClientConnections
                )
            } else {
                null
            }
            val supervisor = commandLogReconnectJob
            val logReady = commandLogSessionReady
            if (!preserveServer) {
                controlRecoveryStopped = true
                localControlRecoveryJob?.cancel()
                localControlRecoveryJob = null
            }
            activeCommandSessionGeneration = 0L
            commandLogReconnectEnabled = false
            commandLogReconnectJob = null
            activeCommandLogClientToken = 0L
            pendingCommandLogClientToken = 0L
            commandLogSessionReady = null
            readyBaseCommandChannels.clear()
            baseCommandHeartbeatAtMs.clear()
            commandBaseHealthy = false
            commandLogHealthy = false
            commandLogHeartbeatAtMs = 0L
            lastPublishedControlHealth = null
            commandFdProvider = null
            runtimeHandle = null
            commandServer = handle?.server.takeIf { preserveServer }
            commandClient = null
            commandClientGroup = null
            commandClientLogs = null
            commandClientConnections = null
            appliedBaseClientPowerSavingMode = null
            activeBaseClientTokens.clear()
            groupSelectedOutbounds.clear()
            chainLabel = ""
            // 只解绑本 manager 绑定的 client；新 runtime 已重绑时
            // owner 对不上，不误清。stale generation 上面已早退，
            // 不会走到这里。
            SelectorManager.clearCommandClient(this)
            DetachedCommandRuntime(handle, supervisor, logReady)
        }

    internal suspend fun awaitCommandLogReady(generation: Long) {
        val ready = synchronized(runtimeAccess) {
            check(generation > 0L && generation == activeCommandSessionGeneration) {
                "Command runtime changed before log readiness"
            }
            commandLogSessionReady ?: error("Command log readiness is unavailable")
        }
        check(withTimeoutOrNull(COMMAND_LOG_READY_TIMEOUT_MS) {
            ready.await()
            true
        } == true) {
            "Command control readiness timeout"
        }
        check(synchronized(runtimeAccess) {
            generation == activeCommandSessionGeneration && commandBaseHealthy && commandLogHealthy
        }) { "Command control channels are not ready" }
    }

    fun isControlChannelReady(): Boolean = synchronized(runtimeAccess) {
        activeCommandSessionGeneration > 0L && commandBaseHealthy && commandLogHealthy
    }

    internal fun startCommandLogSupervisor(
        generation: Long,
        handler: CommandClientHandler,
        fdProvider: (() -> ParcelFileDescriptor?)?
    ) {
        val supervisor = serviceScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            superviseCommandLog(generation, handler, fdProvider)
        }
        val accepted = synchronized(runtimeAccess) {
            if (isCommandLogSessionActiveLocked(generation) && commandLogReconnectJob == null) {
                commandLogReconnectJob = supervisor
                true
            } else {
                false
            }
        }
        if (accepted) {
            supervisor.invokeOnCompletion {
                synchronized(runtimeAccess) {
                    if (commandLogReconnectJob === supervisor) commandLogReconnectJob = null
                }
            }
            supervisor.start()
        } else {
            supervisor.cancel()
        }
    }

    internal suspend fun superviseCommandLog(
        generation: Long,
        handler: CommandClientHandler,
        fdProvider: (() -> ParcelFileDescriptor?)?
    ) {
        var failureCount = 0
        while (isCommandLogSessionActive(generation)) {
            if (failureCount > 0) delay(commandLogReconnectDelay(failureCount))
            val retryCount = failureCount
            var readyAtMs = 0L
            try {
                val reason = runCommandLogAttempt(generation, handler, fdProvider) {
                    readyAtMs = SystemClock.uptimeMillis()
                    markCommandLogHealth(generation, ready = true)
                    if (retryCount > 0) {
                        LogRepository.getInstance().addAlwaysLog(
                            "INFO [COMMAND_LOG] reconnected attempt=$retryCount"
                        )
                    }
                }
                markCommandLogHealth(generation, ready = false)
                LogRepository.getInstance().addAlwaysLog(
                    "WARN [COMMAND_LOG] disconnected reconnect=true reason=${reason.orEmpty()}"
                )
                val stable = readyAtMs > 0L &&
                    SystemClock.uptimeMillis() - readyAtMs >= COMMAND_LOG_STABLE_WINDOW_MS
                failureCount = nextCommandLogFailureCount(failureCount, stable)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                val stable = readyAtMs > 0L &&
                    SystemClock.uptimeMillis() - readyAtMs >= COMMAND_LOG_STABLE_WINDOW_MS
                failureCount = nextCommandLogFailureCount(failureCount, stable)
                markCommandLogHealth(generation, ready = false)
                LogRepository.getInstance().addAlwaysLog(
                    "WARN [COMMAND_LOG] reconnect_failed attempt=$failureCount " +
                        "reason=${error.message.orEmpty()}"
                )
            }
        }
    }

    @Suppress("CognitiveComplexMethod", "LongMethod")
    internal suspend fun runCommandLogAttempt(
        generation: Long,
        delegate: CommandClientHandler,
        fdProvider: (() -> ParcelFileDescriptor?)?,
        onReady: () -> Unit
    ): String? {
        val token = commandLogClientTokenSequence.incrementAndGet()
        val signals = CommandLogAttemptSignals()
        val options = CommandClientOptions(commands = listOf(CommandLog), statusInterval = 1500L * 1000L * 1000L)
        val client = requireNotNull(
            newCommandClient(
                createLogClientHandler(delegate, generation, token, signals),
                options
            )
        ) { "Command log client creation failed" }
        val registered = synchronized(runtimeAccess) {
            if (isCommandLogSessionActiveLocked(generation) && pendingCommandLogClientToken == 0L) {
                pendingCommandLogClientToken = token
                true
            } else {
                false
            }
        }
        if (!registered) {
            runCatching { client.disconnect() }
            throw CancellationException("Command log session is inactive")
        }
        try {
            connectClient(client, fdProvider)
            currentCoroutineContext().ensureActive()
            awaitCommandLogAttemptReady(signals)
            currentCoroutineContext().ensureActive()
            synchronized(runtimeAccess) {
                check(isCommandLogSessionActiveLocked(generation) && pendingCommandLogClientToken == token) {
                    "Command log session changed before ready"
                }
                pendingCommandLogClientToken = 0L
                activeCommandLogClientToken = token
                commandClientLogs = client
                runtimeHandle?.takeIf { it.generation == generation }?.let { handle ->
                    runtimeHandle = handle.copy(logClient = client)
                }
            }
            onReady()
            return awaitCommandLogStream(generation, signals.heartbeat, signals.disconnected)
        } finally {
            synchronized(runtimeAccess) {
                if (pendingCommandLogClientToken == token) pendingCommandLogClientToken = 0L
                if (activeCommandLogClientToken == token) activeCommandLogClientToken = 0L
                if (commandClientLogs === client) commandClientLogs = null
                runtimeHandle?.takeIf { it.generation == generation }?.let { handle ->
                    if (handle.logClient === client) runtimeHandle = handle.copy(logClient = null)
                }
            }
            runCatching { client.disconnect() }
        }
    }
}
