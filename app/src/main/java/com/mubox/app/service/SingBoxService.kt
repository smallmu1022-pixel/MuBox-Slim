@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "LongMethod", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.service

import android.app.AlarmManager
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.gson.Gson
import com.mubox.app.ipc.SingBoxIpcHub
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.BackgroundPowerSavingDelay
import com.mubox.app.model.Outbound
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.*
import com.mubox.app.service.manager.BackgroundPowerManager
import com.mubox.app.service.manager.PowerSavingAlarmReceiver
import com.mubox.app.service.manager.CommandManager
import com.mubox.app.service.manager.CoreManager
import com.mubox.app.service.manager.ForeignVpnMonitor
import com.mubox.app.service.manager.LayeredNetworkHealthSampler
import com.mubox.app.service.manager.NetworkHelper
import com.mubox.app.service.manager.NodeSwitchManager
import com.mubox.app.service.manager.PlatformInterfaceImpl
import com.mubox.app.service.manager.RecoveryIntentLease
import com.mubox.app.service.manager.ScreenStateManager
import com.mubox.app.service.manager.SameNodeRecoveryGate
import com.mubox.app.service.manager.ServiceStateHolder
import com.mubox.app.service.manager.ShutdownManager
import com.mubox.app.service.manager.UrlTestTagMatcher
import com.mubox.app.service.manager.VpnStopInitiator
import com.mubox.app.service.notification.VpnNotificationManager
import com.mubox.app.utils.LocaleHelper
import com.mubox.app.utils.NetworkClient
import com.mubox.app.utils.perf.ResourceGuardRegistration
import io.nekohasekai.libbox.*
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*

internal data class UidPackageCacheEntry(
    val packageName: String,
    val cachedAtMs: Long
)

@Suppress("TooManyFunctions", "LargeClass", "ProtectedMemberInFinalClass")
class SingBoxService : VpnService() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrapFromCache(newBase))
    }

    internal val gson = Gson()
    internal val defaultNetworkListenerKey = Any()

    // ===== 新架构 Managers =====
    // 核心管理器 (VPN 启动/停止)

    internal val coreManager: CoreManager by lazy {
        CoreManager(this, this, serviceScope)
    }

    // Command 管理器 (Server/Client 交互)

    internal val commandManager: CommandManager by lazy {
        CommandManager(this, serviceScope)
    }

    // Platform Interface 实现 (提取自原内联实现)

    internal val platformInterfaceImpl: PlatformInterfaceImpl by lazy {
        PlatformInterfaceImpl(
            context = this,
            serviceScope = serviceScope,
            mainHandler = mainHandler,
            callbacks = platformCallbacks
        )
    }

    // 网络辅助工具

    internal val networkHelper: NetworkHelper by lazy {
        NetworkHelper(this)
    }

    // 启动管理器

    internal val startupManager: com.mubox.app.service.manager.StartupManager by lazy {
        com.mubox.app.service.manager.StartupManager(this, this, serviceScope)
    }

    // 关闭管理器

    internal val shutdownManager: com.mubox.app.service.manager.ShutdownManager by lazy {
        com.mubox.app.service.manager.ShutdownManager(this, cleanupScope)
    }

    // 屏幕状态管理器

    internal val screenStateManager: ScreenStateManager by lazy {
        ScreenStateManager(this, serviceScope)
    }

    // 外部 VPN 监控器

    internal val foreignVpnMonitor: ForeignVpnMonitor by lazy {
        ForeignVpnMonitor(this)
    }

    internal val nodeSwitchManager: NodeSwitchManager by lazy {
        NodeSwitchManager(this, serviceScope)
    }

    internal val backgroundPowerManager: BackgroundPowerManager by lazy {
        BackgroundPowerManager(serviceScope) { triggerAtElapsedMs, generation ->
            schedulePowerSavingAlarm(triggerAtElapsedMs, generation)
        }
    }

    // 省电进入 alarm 兜底（:bg 进程 receiver，与主进程 kill alarm
    // requestCode 19527 分离；setAndAllowWhileIdle 非精确唤醒补判）。
    private fun schedulePowerSavingAlarm(triggerAtElapsedMs: Long?, generation: Long) {
        runCatching {
            val alarmManager = getSystemService(Context.ALARM_SERVICE) as? AlarmManager
                ?: return
            val intent = Intent(this, PowerSavingAlarmReceiver::class.java).apply {
                action = BackgroundPowerManager.ACTION_POWER_SAVING_CHECK
                putExtra(BackgroundPowerManager.EXTRA_ALARM_GENERATION, generation)
            }
            val pendingIntent = PendingIntent.getBroadcast(
                this,
                POWER_SAVING_ALARM_REQUEST_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (triggerAtElapsedMs == null) {
                alarmManager.cancel(pendingIntent)
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    triggerAtElapsedMs,
                    pendingIntent
                )
            }
        }.onFailure { e ->
            Log.w(TAG, "[PowerSaving] alarm schedule failed: ${e.message}")
        }
    }

    @Volatile
    internal var backgroundPowerSavingThresholdMs: Long = BackgroundPowerSavingDelay.MINUTES_15.delayMs

    // PlatformInterfaceImpl 回调实现

    internal val platformCallbacks: PlatformInterfaceImpl.Callbacks = createPlatformCallbacks()

    internal val notificationManager: VpnNotificationManager by lazy {
        VpnNotificationManager(
            this,
            serviceScope,
            isScreenOn = { screenStateManager.isScreenOn },
            isAppInForeground = { screenStateManager.isAppInForeground }
        )
    }
    internal val remoteStateUpdateDebounceMs: Long = 250L
    internal val lastRemoteStateUpdateAtMs = AtomicLong(0L)
    @Volatile internal var remoteStateUpdateJob: Job? = null

    internal val startupCallbacks = object : com.mubox.app.service.manager.StartupManager.Callbacks {
        // 状态回调
        override fun onStarting(recoveryIntentLease: RecoveryIntentLease): Boolean =
            synchronized(this@SingBoxService) {
                if (!ServiceStateHolder.isRecoveryIntentCurrent(recoveryIntentLease)) {
                    return@synchronized false
                }
                updateServiceState(ServiceState.STARTING)
                true
            }

        override fun clearIsStartingIfCurrent(recoveryIntentLease: RecoveryIntentLease) {
            synchronized(this@SingBoxService) {
                if (ServiceStateHolder.isRecoveryIntentCurrent(recoveryIntentLease)) {
                    SingBoxService.isStarting = false
                }
            }
        }

        override fun onStarted(configContent: String) {
            Log.i(SingBoxService.TAG, "MuBox VPN started successfully")
            notificationManager.setSuppressUpdates(false)
            autoFailoverServiceStartedAtMs = System.currentTimeMillis()
        }

        override fun onFailed(error: String) {
            Log.e(SingBoxService.TAG, error)
            setLastError(error)
            VpnStateStore.setLastError(error)
            notificationManager.setSuppressUpdates(true)
            notificationManager.cancelNotification()
        }

        override fun onCancelled(recoveryIntentLease: RecoveryIntentLease) {
            synchronized(this@SingBoxService) {
                if (!ServiceStateHolder.isRecoveryIntentCurrent(recoveryIntentLease)) return
                Log.i(SingBoxService.TAG, "startVpn cancelled")
                if (!isStopping) {
                    Log.w(SingBoxService.TAG, "startVpn cancelled but not by stopVpn, resetting state to STOPPED")
                    SingBoxService.isRunning = false
                    updateServiceState(ServiceState.STOPPED)
                }
            }
        }

        // 通知管理
        override fun createNotification(): Notification = this@SingBoxService.createNotification()
        override fun markForegroundStarted() { notificationManager.markForegroundStarted() }

        // 生命周期管理
        override fun registerScreenStateReceiver() { screenStateManager.registerScreenStateReceiver() }
        override fun startForeignVpnMonitor() { foreignVpnMonitor.start(activeVpnSessionId) }
        override fun stopForeignVpnMonitor() { foreignVpnMonitor.stop() }
        override fun detectExistingVpns(): Boolean = foreignVpnMonitor.hasExistingVpn()

        override fun createAndStartCommandServer(
            startToken: Long,
            recoveryIntentLease: RecoveryIntentLease
        ): Result<Boolean> {
            return runCatching {
                var server: CommandServer? = null
                var adopted = false
                try {
                    if (!prepareCommandServerStartup(startToken, recoveryIntentLease)) return@runCatching false
                    val createdServer = commandManager.createServer(platformInterfaceImpl).getOrThrow()
                    server = createdServer
                    if (!isCommandServerStartupCurrent(startToken, recoveryIntentLease)) {
                        return@runCatching false
                    }
                    commandManager.startServer(createdServer).getOrThrow()
                    adopted = adoptCommandServerIfCurrent(createdServer, startToken, recoveryIntentLease)
                    if (adopted) {
                        Log.i(SingBoxService.TAG, "CommandServer created and started")
                    }
                    adopted
                } finally {
                    if (!adopted) {
                        runCatching { server?.close() }
                            .onFailure { Log.w(SingBoxService.TAG, "Failed to close unowned CommandServer", it) }
                    }
                }
            }
        }

        override fun launchPostStartTasks(configContent: String) {
            this@SingBoxService.launchPostStartTasks(configContent)
        }

        // 状态管理
        override fun updateTileState() { this@SingBoxService.updateTileState() }
        override fun setIsRunning(running: Boolean) { SingBoxService.isRunning = running; NetworkClient.onVpnStateChanged(running) }
        override fun setLastError(error: String?) { SingBoxService.setLastError(error) }
        override fun completeRecoveryIntentOnSuccess(
            lease: RecoveryIntentLease,
            configContent: String
        ): Boolean = synchronized(this@SingBoxService) {
            if (!this@SingBoxService.completeRecoveryIntentOnSuccess(lease)) return@synchronized false

            SingBoxService.isRunning = true
            SingBoxService.isStarting = false
            NetworkClient.onVpnStateChanged(true)
            SingBoxService.setLastError(null)
            VpnStateStore.setLastError(null)
            VpnTileService.persistVpnState(true)
            VpnStateStore.setStopOwnerMode(VpnStateStore.CoreMode.VPN)
            VpnStateStore.setMode(VpnStateStore.CoreMode.VPN)
            VpnStateStore.clearRecoveryClaim()
            VpnTileService.persistVpnPending("")
            pendingNodeName = null
            updateServiceState(ServiceState.RUNNING)
            SingBoxIpcHub.updateReadiness { readiness ->
                val updated = readiness.copy(
                    coreReady = true,
                    selectorReady = false,
                    recoveryActive = false,
                    lastReadinessReason = "selector_pending"
                )
                updated.copy(status = updated.resolveVpnStatus(canBeReady = false))
            }
            notificationManager.setSuppressUpdates(false)
            autoFailoverServiceStartedAtMs = System.currentTimeMillis()
            tryRegisterRunningServiceForLibbox()
            updateTileState()
            launchPostStartTasks(configContent)
            Log.i(SingBoxService.TAG, "MuBox VPN started successfully")
            true
        }
        override fun persistVpnState(isRunning: Boolean) {
            VpnTileService.persistVpnState(isRunning)
            if (isRunning) {
                VpnStateStore.setStopOwnerMode(VpnStateStore.CoreMode.VPN)
                VpnStateStore.setMode(VpnStateStore.CoreMode.VPN)
            }
        }
        override fun persistVpnPending(pending: String) {
            VpnTileService.persistVpnPending(pending)
        }

        // 网络管理
        override suspend fun waitForUsablePhysicalNetwork(timeoutMs: Long): Network? {
            return this@SingBoxService.waitForUsablePhysicalNetwork(timeoutMs)
        }

        override suspend fun ensureNetworkCallbackReady(timeoutMs: Long) {
            this@SingBoxService.ensureNetworkCallbackReadyWithTimeout(timeoutMs)
        }

        override fun setLastKnownNetwork(network: Network?) { lastKnownNetwork = network }
        override fun setNetworkCallbackReady(ready: Boolean) { networkCallbackReady = ready }

        override fun restoreUnderlyingNetwork(network: Network) {
            setUnderlyingNetworks(arrayOf(network))
            Log.i(SingBoxService.TAG, "Underlying network restored before libbox start: $network")
        }

        // 清理
        override suspend fun waitForCleanupJob() {
            val cleanup = cleanupJob
            if (cleanup != null && cleanup.isActive) {
                Log.i(SingBoxService.TAG, "Waiting for previous service cleanup...")
                cleanup.join()
                Log.i(SingBoxService.TAG, "Previous cleanup finished")
            }
        }

        override fun stopSelf() { this@SingBoxService.stopSelf() }
    }

    // ShutdownManager 回调实现

    internal val shutdownCallbacks: ShutdownManager.Callbacks = createShutdownCallbacks()

    internal var vpnInterface: ParcelFileDescriptor? = null

    internal val serviceSupervisorJob = SupervisorJob()

    internal val serviceScope = CoroutineScope(Dispatchers.IO + serviceSupervisorJob)

    internal val cleanupSupervisorJob = SupervisorJob()

    internal val cleanupScope = CoroutineScope(Dispatchers.IO + cleanupSupervisorJob)

    internal val autoFailoverSupervisorJob = SupervisorJob()

    internal val autoFailoverScope = CoroutineScope(
        Dispatchers.IO.limitedParallelism(1) + autoFailoverSupervisorJob
    )
    @Volatile internal var isStopping: Boolean = false
    @Volatile internal var stopSelfRequested: Boolean = false
    @Volatile internal var lastStopInitiator: VpnStopInitiator = VpnStopInitiator.UNKNOWN
    @Volatile internal var hardStopRecoveryIntentLease: RecoveryIntentLease? = null
    @Volatile internal var preserveRuntimeStateOnDestroy: Boolean = false
    @Volatile internal var cleanupJob: Job? = null
    @Volatile internal var autoFailoverJob: Job? = null
    @Volatile internal var pendingStartConfigPath: String? = null
    @Volatile internal var pendingStartRecoveryIntentLease: RecoveryIntentLease? = null
    @Volatile internal var pendingPerAppPolicyRevision: Long = 0L
    @Volatile internal var pendingAppRouteRequestId: String = ""
    @Volatile internal var pendingConfigDigest: String = ""
    @Volatile internal var pendingAppRoutingDigest: String = ""

    @Volatile internal var pendingHotSwitchFallbackConfigPath: String? = null
    @Volatile internal var pendingNodeName: String? = null
    @Volatile internal var pendingCleanCache: Boolean = false

    @Volatile internal var startVpnJob: Job? = null
    @Volatile internal var postStartJob: Job? = null
    @Volatile internal var hotReloadJob: Job? = null
    internal val postStartGeneration = AtomicLong(0L)
    internal val resourceGuardGeneration = AtomicLong(0L)
    internal val resourceGuardOwnerId = Any()
    @Volatile internal var resourceGuardRegistration: ResourceGuardRegistration? = null
    @Volatile internal var pendingRecoveryIntentLease: RecoveryIntentLease? = null
    @Volatile internal var realTimeNodeName: String? = null
    // @Volatile protected var nodePollingJob: Job? = null // Removed in favor of CommandClient

    internal val isConnectingTun = AtomicBoolean(false)
    internal val vpnSessionGeneration = AtomicLong(0L)
    @Volatile internal var activeVpnSessionId = 0L

    // Command 相关变量已移至 CommandManager
    // 保留这些作为兼容性别名 (委托到 commandManager)

    internal val activeConnectionNode: String? get() = commandManager.activeConnectionNode

    internal val activeConnectionLabel: String? get() = commandManager.activeConnectionLabel

    internal val recentConnectionIds: List<String> get() = commandManager.recentConnectionIds

    // 通知速率只算代理：route==PROXY 连接 delta 聚合差分（CommandStatus 总量含 direct，只供自动切换隔离）
    @Volatile internal var showNotificationSpeed: Boolean = true

    internal var currentUploadSpeed: Long = 0L

    internal var currentDownloadSpeed: Long = 0L

    internal val healthSignalAggregator = HealthSignalAggregator()
    internal val sameNodeRecoveryGate = SameNodeRecoveryGate()
    internal val layeredNetworkHealthSampler = LayeredNetworkHealthSampler()
    internal val sameNodeRecoveryInFlight = AtomicBoolean(false)
    internal val autoFailoverCandidateCache = AutoFailoverCandidateCache()
    internal val nodeFailureScorer = NodeAutoFailoverPolicy.NodeFailureScorer()
    internal val autoGroupRestoreInFlight = AtomicBoolean(false)
    @Volatile internal var autoFailoverOverrideActive = false
    @Volatile internal var activeAutoGroupTag: String? = null
    @Volatile internal var lastMeaningfulTrafficAtMs: Long = 0L
    @Volatile internal var autoFailoverServiceStartedAtMs: Long = 0L
    @Volatile internal var lastAutoFailoverNetworkEventAtMs: Long = 0L
    internal val singleNodeRouteFailureNotificationTimes = ConcurrentHashMap<String, Long>()

    // detour 前置自动切换独立记账（key=groupTag，value=下次允许
    // 尝试的 elapsedRealtime）：不与通知去抖共用一张表，通知发过
    // 不再连带把切换冷却一起吃掉。失败时回滚到 10s 后可重试。
    internal val detourFrontSwitchNextAllowedAtMs = ConcurrentHashMap<String, Long>()

    @Volatile internal var lastRuleSetCheckMs: Long = 0L

    internal val ruleSetCheckIntervalMs: Long = 6 * 60 * 60 * 1000L

    internal val uidToPackageCache = ConcurrentHashMap<Int, UidPackageCacheEntry>()

    internal val maxUidToPackageCacheSize: Int = 512

    internal val isScreenOn: Boolean get() = screenStateManager.isScreenOn

    internal val isAppInForeground: Boolean get() = screenStateManager.isAppInForeground

    // Auto reconnect

    internal var connectivityManager: ConnectivityManager? = null

    internal val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    internal var lastKnownNetwork: Network? = null

    // 网络就绪标志：确保 Libbox 启动前网络回调已完成初始采样
    @Volatile internal var networkCallbackReady: Boolean = false
    // ACTION_PREPARE_RESTART 防抖：避免短时间内重复触发导致网络反复震荡

    internal val lastPrepareRestartAtMs = AtomicLong(0L)

    internal val prepareRestartDebounceMs: Long = 1500L

    @Volatile internal var serviceState: ServiceState = ServiceState.STOPPED

    override fun onCreate() {
        super.onCreate()
        onCreateRuntime()
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        onTrimMemoryRuntime(level)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int =
        onStartCommandRuntime(intent, flags, startId)

    override fun onDestroy() {
        onDestroyRuntime()
        super.onDestroy()
    }

    override fun onRevoke() {
        onRevokeRuntime()
        super.onRevoke()
    }

    internal fun currentServiceState(): ServiceState = currentServiceStateRuntime()

    fun performHotReloadSync(configContent: String): Boolean = performHotReloadSyncRuntime(configContent)

    companion object {
        internal const val RECOVERY_CLAIM_WINDOW_MS = 12_000L

        internal fun formatRestartFailure(error: Exception): String {
            val detail = error.message?.takeIf { it.isNotBlank() }
            return buildString {
                append("Failed to restart VPN: ")
                append(error.javaClass.simpleName)
                if (detail != null) {
                    append(": ")
                    append(detail)
                }
            }
        }

        internal val TAG = "SingBoxService"

        val ACTION_START = ServiceStateHolder.ACTION_START

        val ACTION_STOP = ServiceStateHolder.ACTION_STOP

        const val ACTION_FORCE_STOP = ServiceStateHolder.ACTION_FORCE_STOP

        val ACTION_SWITCH_NODE = ServiceStateHolder.ACTION_SWITCH_NODE

        val ACTION_SERVICE = ServiceStateHolder.ACTION_SERVICE

        val ACTION_UPDATE_SETTING = ServiceStateHolder.ACTION_UPDATE_SETTING

        val ACTION_RESET_CONNECTIONS = ServiceStateHolder.ACTION_RESET_CONNECTIONS

        val ACTION_PREPARE_RESTART = ServiceStateHolder.ACTION_PREPARE_RESTART

        val ACTION_HOT_RELOAD = ServiceStateHolder.ACTION_HOT_RELOAD

        val ACTION_FULL_RESTART = ServiceStateHolder.ACTION_FULL_RESTART
        const val POWER_SAVING_ALARM_REQUEST_CODE = 19528

        val EXTRA_CONFIG_PATH = ServiceStateHolder.EXTRA_CONFIG_PATH

        val EXTRA_PENDING_NODE_NAME = "pending_node_name"

        val EXTRA_CONFIG_CONTENT = ServiceStateHolder.EXTRA_CONFIG_CONTENT

        val EXTRA_CLEAN_CACHE = ServiceStateHolder.EXTRA_CLEAN_CACHE

        val EXTRA_PER_APP_RULE_RESTART = ServiceStateHolder.EXTRA_PER_APP_RULE_RESTART
        val EXTRA_PER_APP_POLICY_REVISION = ServiceStateHolder.EXTRA_PER_APP_POLICY_REVISION
        val EXTRA_APP_ROUTE_REQUEST_ID = ServiceStateHolder.EXTRA_APP_ROUTE_REQUEST_ID
        val EXTRA_CONFIG_DIGEST = ServiceStateHolder.EXTRA_CONFIG_DIGEST
        val EXTRA_APP_ROUTING_DIGEST = ServiceStateHolder.EXTRA_APP_ROUTING_DIGEST

        val EXTRA_SETTING_KEY = ServiceStateHolder.EXTRA_SETTING_KEY

        val EXTRA_SETTING_VALUE_BOOL = ServiceStateHolder.EXTRA_SETTING_VALUE_BOOL

        val EXTRA_SETTING_VALUE_LONG = ServiceStateHolder.EXTRA_SETTING_VALUE_LONG

        val EXTRA_STOP_INITIATOR = ServiceStateHolder.EXTRA_STOP_INITIATOR

        val EXTRA_PREPARE_RESTART_REASON = ServiceStateHolder.EXTRA_PREPARE_RESTART_REASON

        val EXTRA_RECOVERY = ServiceStateHolder.EXTRA_RECOVERY

        internal val AUTO_FAILOVER_MEANINGFUL_TRAFFIC_BPS = 1024L

        internal val AUTO_FAILOVER_STARTUP_GRACE_MS = 30_000L

        internal val AUTO_FAILOVER_NETWORK_GRACE_MS = 4_000L

        internal val AUTO_FAILOVER_PROBE_RETRY_DELAY_MS = 2_500L

        internal const val DNS_FAILOVER_PROBE_RETRY_DELAY_MS = 1_000L

        internal const val HEALTH_FAST_FAILOVER_TOTAL_TIMEOUT_MS = 9_000L

        internal const val HEALTH_FAST_FAILOVER_CANDIDATE_TIMEOUT_MS = 1_200

        internal const val HEALTH_FAST_FAILOVER_PORT_READY_TIMEOUT_MS = 600L

        internal const val HEALTH_FAST_FAILOVER_CANDIDATE_CONCURRENCY = 3

        /** 切换后 live 观察窗：等内核日志暴露远程 DNS 超时。 */
        internal const val AUTO_FAILOVER_LIVE_OBSERVE_MS = 2_000L

        internal const val SAME_NODE_RECOVERY_SETTLE_MS = 350L

        internal const val SAME_NODE_RECOVERY_DNS_OBSERVE_MS = 5_000L

        internal const val SAME_NODE_DNS_PROBE_TIMEOUT_MS = 1_000L

        internal const val SINGLE_NODE_ROUTE_FAILURE_NOTIFICATION_DEBOUNCE_MS = 60_000L

        // detour 前置切换尝试冷却（成功/尝试后）；失败回滚为短冷却，
        // 不必等内核 10m urltest 才有下一次机会。
        internal const val DETOUR_FRONT_SWITCH_COOLDOWN_MS = 60_000L
        internal const val DETOUR_FRONT_SWITCH_FAILURE_RETRY_MS = 10_000L

        // 省电 GROUP 推送间隔 5s：确认窗须盖住一个完整推送周期
        // 加余量（默认 2.5s+0.5s 复查在省电下恒等不到 ack，
        // 切换实际生效也会被判超时）。6.5s + 0.5s 复查 = 最长 7s。
        internal const val DETOUR_FRONT_SWITCH_CONFIRMATION_TIMEOUT_MS = 6_500L

        /** 切换冷却剩余毫秒；无记录或已到期为 0。 */
        internal fun detourSwitchCooldownRemainingMs(
            nextAllowedAtMs: Long?,
            nowMs: Long
        ): Long = if (nextAllowedAtMs == null) {
            0L
        } else {
            (nextAllowedAtMs - nowMs).coerceAtLeast(0L)
        }

        /** 尝试预留：下次允许时刻 = 现在 + 完整冷却。 */
        internal fun detourSwitchAttemptNextAllowedAtMs(nowMs: Long): Long =
            nowMs + DETOUR_FRONT_SWITCH_COOLDOWN_MS

        /** 失败回滚：下次允许时刻 = 失败时刻 + 短重试冷却。 */
        internal fun detourSwitchFailureNextAllowedAtMs(failedAtMs: Long): Long =
            failedAtMs + DETOUR_FRONT_SWITCH_FAILURE_RETRY_MS

        internal val LATENCY_SKIPPED_OUTBOUND_TYPES = setOf(
            "direct",
            "block",
            "dns",
            "selector",
            "urltest",
            "url-test"
        )

        var instance: SingBoxService?
            get() = ServiceStateHolder.instance
            internal set(value) { ServiceStateHolder.instance = value }

        var isRunning: Boolean
            get() = ServiceStateHolder.isRunning
            internal set(value) { ServiceStateHolder.isRunning = value }

        val isRunningFlow get() = ServiceStateHolder.isRunningFlow

        var isStarting: Boolean
            get() = ServiceStateHolder.isStarting
            internal set(value) { ServiceStateHolder.isStarting = value }

        val isStartingFlow get() = ServiceStateHolder.isStartingFlow

        val lastErrorFlow get() = ServiceStateHolder.lastErrorFlow

        var isManuallyStopped: Boolean
            get() = ServiceStateHolder.isManuallyStopped
            internal set(value) { ServiceStateHolder.isManuallyStopped = value }

        internal var lastConfigPath: String?
            get() = ServiceStateHolder.lastConfigPath
            set(value) { ServiceStateHolder.lastConfigPath = value }

        internal fun setLastError(message: String?) = ServiceStateHolder.setLastError(message)

        fun getConnectionOwnerStatsSnapshot() = ServiceStateHolder.getConnectionOwnerStatsSnapshot()

        fun resetConnectionOwnerStats() = ServiceStateHolder.resetConnectionOwnerStats()

        internal fun shouldContinueCoreStartAfterForegroundResult(foregroundStarted: Boolean): Boolean {
            return foregroundStarted
        }

        internal fun isRunningConfigUsable(file: File): Boolean {
            return file.exists() && file.isFile && file.canRead() && file.length() > 0L
        }

        internal fun isHealthFastPathTrigger(trigger: String): Boolean {
            return NodeAutoFailoverPolicy.isHealthFastPathTrigger(trigger)
        }

        internal fun resolveAutoFailoverRetryDelayMs(trigger: String): Long {
            return if (isHealthFastPathTrigger(trigger)) {
                DNS_FAILOVER_PROBE_RETRY_DELAY_MS
            } else {
                AUTO_FAILOVER_PROBE_RETRY_DELAY_MS
            }
        }

        internal fun resolveAutoFailoverCandidateTimeoutMs(trigger: String, userTimeoutMs: Int): Int {
            val safeUserTimeout = userTimeoutMs.coerceAtLeast(1)
            return if (isHealthFastPathTrigger(trigger)) {
                safeUserTimeout.coerceAtMost(HEALTH_FAST_FAILOVER_CANDIDATE_TIMEOUT_MS)
            } else {
                safeUserTimeout
            }
        }

        internal fun resolveAutoFailoverPortReadyTimeoutMs(trigger: String): Long {
            return if (isHealthFastPathTrigger(trigger)) {
                HEALTH_FAST_FAILOVER_PORT_READY_TIMEOUT_MS
            } else {
                3_000L
            }
        }

        internal fun resolveAutoFailoverCandidateConcurrency(
            trigger: String,
            userConcurrency: Int,
            candidateCount: Int
        ): Int {
            val safeCandidateCount = candidateCount.coerceAtLeast(1)
            val desired = if (isHealthFastPathTrigger(trigger)) {
                HEALTH_FAST_FAILOVER_CANDIDATE_CONCURRENCY
            } else {
                userConcurrency.coerceIn(1, 20)
            }
            return desired.coerceAtMost(safeCandidateCount)
        }

        internal fun resolveAutoFailoverCandidateProbeWaves(
            trigger: String,
            userConcurrency: Int,
            candidateCount: Int
        ): Int {
            if (candidateCount <= 0) {
                return 0
            }
            if (isHealthFastPathTrigger(trigger)) {
                return 1
            }
            val concurrency = resolveAutoFailoverCandidateConcurrency(
                trigger = trigger,
                userConcurrency = userConcurrency,
                candidateCount = candidateCount
            )
            return (candidateCount + concurrency - 1) / concurrency
        }

        internal fun resolveSingleNodeRouteFailureTag(
            dnsServerTag: String?,
            currentProxyTag: String?,
            config: SingBoxConfig
        ): String? {
            val currentTag = currentProxyTag?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val mainConcreteTags = resolveMainConcreteOutboundTags(currentTag, config)
            val detourTag = resolveDnsSignalDetourTag(dnsServerTag, config)
            val outbound = detourTag?.let { tag ->
                config.outbounds.orEmpty().firstOrNull { it.tag == tag }
            }
            val outboundType = outbound?.type?.trim()?.lowercase().orEmpty()
            val isCurrentProxyTag = detourTag?.let { tag ->
                mainConcreteTags.any { mainTag ->
                    UrlTestTagMatcher.normalizeTag(tag) == UrlTestTagMatcher.normalizeTag(mainTag)
                }
            } == true || detourTag?.let { tag ->
                // 主出口 detour 链（前置成员/组）失败是主路径失败，
                // 不是单节点分流失败，不走单节点异常通知。
                resolveMainPathTags(currentTag, config).any { mainTag ->
                    UrlTestTagMatcher.normalizeTag(tag) == UrlTestTagMatcher.normalizeTag(mainTag)
                }
            } == true

            return when {
                detourTag.isNullOrBlank() -> null
                isCurrentProxyTag -> null
                outbound == null -> null
                outboundType.isBlank() || outboundType in LATENCY_SKIPPED_OUTBOUND_TYPES -> null
                else -> detourTag
            }
        }

        internal fun isDirectOutboundFailure(failureTag: String, config: SingBoxConfig): Boolean {
            val normalizedFailureTag = UrlTestTagMatcher.normalizeTag(failureTag.trim())
            if (normalizedFailureTag.isBlank()) return false
            return config.outbounds.orEmpty().any { outbound ->
                UrlTestTagMatcher.normalizeTag(outbound.tag) == normalizedFailureTag &&
                    outbound.type.trim().equals("direct", ignoreCase = true)
            }
        }

        internal fun shouldSubmitMainAutoFailoverForDnsSignal(
            dnsServerTag: String?,
            currentProxyTag: String?,
            config: SingBoxConfig
        ): Boolean {
            val detourTag = resolveDnsSignalDetourTag(dnsServerTag, config) ?: return true
            if (detourTag.equals("PROXY", ignoreCase = true)) return true

            val outbound = config.outbounds.orEmpty().firstOrNull { it.tag == detourTag } ?: return true
            val outboundType = outbound.type.trim().lowercase()
            if (outboundType == "selector" || outboundType == "urltest" || outboundType == "url-test") {
                // detour-auto 组本身在主出口 detour 链上时是主路径失败；
                // 其它组（如路由组）仍不算主出口失败。
                val current = currentProxyTag?.trim()?.takeIf { it.isNotBlank() } ?: return false
                return resolveMainPathTags(current, config).any { tag ->
                    UrlTestTagMatcher.normalizeTag(tag) == UrlTestTagMatcher.normalizeTag(detourTag)
                }
            }
            val currentTag = currentProxyTag?.trim()?.takeIf { it.isNotBlank() } ?: return true
            val mainConcreteTags = resolveMainConcreteOutboundTags(currentTag, config)
            val normalizedDetour = UrlTestTagMatcher.normalizeTag(detourTag)
            return mainConcreteTags.any { tag ->
                UrlTestTagMatcher.normalizeTag(tag) == normalizedDetour
            }
        }

        internal fun shouldRecoverMainOutboundFailure(
            failureTag: String,
            currentProxyTag: String?,
            config: SingBoxConfig
        ): Boolean {
            val normalizedFailure = UrlTestTagMatcher.normalizeTag(failureTag.trim())
            if (normalizedFailure == "proxy") return true
            if (normalizedFailure.isBlank() || currentProxyTag.isNullOrBlank()) return true
            // 主路径 = 出口 concrete + 其 detour 链（单选前置 / detour-auto
            // 组及其成员，递归成员 detour）。旧实现只认出口，前置失败落到
            // app_route_failure 被 storm guard 关连接 + 单节点通知循环。
            return resolveMainPathTags(currentProxyTag, config).any { tag ->
                UrlTestTagMatcher.normalizeTag(tag) == normalizedFailure
            }
        }

        internal data class DetourSwitchPlan(
            val groupTag: String,
            val memberTags: List<String>,
            val failedTag: String,
            // 主出口 concrete tag：失败通知统一以出口为 key
            // （main:<exitTag>），出口失败与 detour-auto 组失败
            // 同一故障只通知一次，不再 failed=group/出口双通知。
            val exitTag: String = "",
            val autoTag: String = ""
        ) {
            /**
             * 下一个可尝试前置：第一个既非失败成员、也非当前成员者。
             * 失败 tag 是 detour-auto 组本身时（前置域名解析失败的日志
             * 形态 outbound/urltest[detour-auto-...]），failedTag 不是
             * 成员，只排除它会选回当前前置造成假切换；必须同时排除
             * currentTag 才是真切换。无则 null。
             */
            fun targetTag(currentTag: String? = null): String? =
                memberTags.firstOrNull { member ->
                    val normalized = UrlTestTagMatcher.normalizeTag(member)
                    normalized != UrlTestTagMatcher.normalizeTag(failedTag) &&
                        (currentTag.isNullOrBlank() ||
                            normalized != UrlTestTagMatcher.normalizeTag(currentTag))
                }

            /** 失败 tag 是否为组本身（而非某个成员）。 */
            fun isGroupFailure(): Boolean = memberTags.none { member ->
                UrlTestTagMatcher.normalizeTag(member) ==
                    UrlTestTagMatcher.normalizeTag(failedTag)
            }
        }

        /**
         * 失败 tag 落在主出口 detour-auto 组成员（或组本身）上时给出切换
         * 计划；单选前置无组可切返回 null（走主节点失败处置，不关连接）。
         */
        internal fun resolveDetourSwitchPlan(
            failureTag: String,
            currentProxyTag: String?,
            config: SingBoxConfig
        ): DetourSwitchPlan? {
            val failed = failureTag.trim().takeIf { it.isNotBlank() } ?: return null
            val normalizedFailed = UrlTestTagMatcher.normalizeTag(failed)
            fun planFor(exitTag: String, detourTag: String): DetourSwitchPlan? {
                val group = config.outbounds.orEmpty().firstOrNull {
                    UrlTestTagMatcher.normalizeTag(it.tag) ==
                        UrlTestTagMatcher.normalizeTag(detourTag)
                } ?: return null
                val groupType = group.type.trim().lowercase()
                // 新结构 selector(detour-auto urltest + members)：切
                // selector；旧结构 urltest 直连仅兼容识别成员。
                val autoGroup = if (groupType == "selector") {
                    group.outbounds.orEmpty().firstNotNullOfOrNull { ref ->
                        config.outbounds.orEmpty().firstOrNull {
                            UrlTestTagMatcher.normalizeTag(it.tag) ==
                                UrlTestTagMatcher.normalizeTag(ref) &&
                                it.type.trim().lowercase() in setOf("urltest", "url-test")
                        }
                    } ?: return null
                } else if (groupType in setOf("urltest", "url-test")) group else return null
                val members = autoGroup.outbounds.orEmpty()
                    .map { it.trim() }.filter { it.isNotBlank() }.distinct()
                if (members.size < 2) return null
                val failedMember = members.firstOrNull { member ->
                    UrlTestTagMatcher.normalizeTag(member) == normalizedFailed
                }
                return when {
                    failedMember != null ->
                        DetourSwitchPlan(group.tag, members, failedMember, exitTag, autoGroup.tag)
                    UrlTestTagMatcher.normalizeTag(group.tag) == normalizedFailed ||
                        UrlTestTagMatcher.normalizeTag(autoGroup.tag) == normalizedFailed ||
                        // v1.4.2 实测：同一故障一半信号记出口 tag、一半记
                        // detour-auto 组 tag。出口自身失败若不映射到其前置
                        // 计划，plan=null 静默不切。按组失败处理（排除当前前置）。
                        UrlTestTagMatcher.normalizeTag(exitTag) == normalizedFailed ->
                        DetourSwitchPlan(group.tag, members, autoGroup.tag, exitTag, autoGroup.tag)
                    else -> null
                }
            }
            // 主路径：当前选中出口的 detour 组。
            val current = currentProxyTag?.trim()?.takeIf { it.isNotBlank() }
            if (current != null) {
                val exitTag = resolveConcreteOutboundTag(current, config)
                val detourTag = config.outbounds.orEmpty().firstOrNull {
                    UrlTestTagMatcher.normalizeTag(it.tag) ==
                        UrlTestTagMatcher.normalizeTag(exitTag.orEmpty())
                }?.detour?.trim()?.takeIf { it.isNotBlank() }
                if (exitTag != null && detourTag != null) {
                    planFor(exitTag, detourTag)?.let { return it }
                }
            }
            // 兜底（debug-588 实测）：GROUP 推送滞后/心跳重连清表后
            // currentProxyTag 为空或仍是旧出口，旧实现直接 return null
            // 且无日志，active_probe_failed 后从不切前置。失败 tag 本身
            // 已能定位配置：组失败找 detour 指向该组的出口；成员失败只在
            // 唯一 detour-auto 组包含它时采用，避免误切其它链。
            val candidates = config.outbounds.orEmpty().mapNotNull { outbound ->
                val detour = outbound.detour?.trim()?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                planFor(outbound.tag, detour)
            }.distinctBy { UrlTestTagMatcher.normalizeTag(it.groupTag) }
            val groupFailure = candidates.firstOrNull { it.isGroupFailure() }
            if (groupFailure != null) return groupFailure
            return candidates.singleOrNull()
        }

        /** 主路径全部 tag：出口 concrete + detour 链递归（组展开成员）。 */
        internal fun resolveMainPathTags(
            currentProxyTag: String?,
            config: SingBoxConfig
        ): List<String> {
            val byTag = config.outbounds.orEmpty().associateBy { it.tag }
            val result = mutableListOf<String>()
            val visited = mutableSetOf<String>()
            fun add(tag: String?) {
                val value = tag?.trim()?.takeIf { it.isNotBlank() } ?: return
                if (!visited.add(UrlTestTagMatcher.normalizeTag(value))) return
                result.add(value)
                val outbound = byTag[value] ?: return
                // 组：成员都在主路径上，成员 detour 继续递归。
                outbound.outbounds.orEmpty().forEach(::add)
                add(outbound.detour)
            }
            add(resolveConcreteOutboundTag(currentProxyTag, config))
            add(resolveConcreteOutboundTag("PROXY", config))
            return result
        }

        private fun resolveDnsSignalDetourTag(dnsServerTag: String?, config: SingBoxConfig): String? {
            val dnsTag = dnsServerTag?.trim().orEmpty()
            if (dnsTag.isBlank()) return null
            return config.dns
                ?.servers
                .orEmpty()
                .firstOrNull { it.tag?.trim() == dnsTag }
                ?.detour
                ?.trim()
                ?.takeIf { it.isNotBlank() }
        }

        private fun resolveMainConcreteOutboundTags(currentProxyTag: String?, config: SingBoxConfig): List<String> {
            val tags = mutableListOf<String>()
            fun add(tag: String?) {
                val value = tag?.trim()?.takeIf { it.isNotBlank() } ?: return
                val normalized = UrlTestTagMatcher.normalizeTag(value)
                if (tags.none { UrlTestTagMatcher.normalizeTag(it) == normalized }) {
                    tags.add(value)
                }
            }

            add(resolveConcreteOutboundTag(currentProxyTag, config))
            add(resolveConcreteOutboundTag("PROXY", config))
            return tags
        }

        private fun resolveConcreteOutboundTag(tag: String?, config: SingBoxConfig): String? {
            var current = tag?.trim()?.takeIf { it.isNotBlank() } ?: return null
            val outboundsByTag = config.outbounds.orEmpty().associateBy { it.tag }
            var remainingDepth = 4
            var resolved = false
            while (!resolved && !current.isNullOrBlank() && remainingDepth > 0) {
                val activeTag = current.orEmpty()
                val outbound = outboundsByTag[activeTag]
                val next = when (outbound?.type?.trim()?.lowercase()) {
                    "selector" -> outbound.default?.trim()?.takeIf { it.isNotBlank() } ?: firstOutboundRef(outbound)
                    "urltest", "url-test" -> firstOutboundRef(outbound)
                    else -> {
                        resolved = true
                        null
                    }
                }
                if (next == null ||
                    UrlTestTagMatcher.normalizeTag(next) == UrlTestTagMatcher.normalizeTag(activeTag)
                ) {
                    resolved = true
                } else {
                    current = next
                    remainingDepth--
                }
            }
            return current
        }

        private fun firstOutboundRef(outbound: Outbound): String? {
            return outbound.outbounds
                .orEmpty()
                .firstNotNullOfOrNull { it.trim().takeIf(String::isNotBlank) }
        }

        internal fun shouldNotifySingleNodeRouteFailure(
            failureTag: String,
            lastNotifyAtMs: Long,
            nowAtMs: Long,
            debounceMs: Long = SINGLE_NODE_ROUTE_FAILURE_NOTIFICATION_DEBOUNCE_MS
        ): Boolean {
            if (failureTag.isBlank()) return false
            return lastNotifyAtMs <= 0L || nowAtMs - lastNotifyAtMs >= debounceMs
        }

        internal fun buildSingleNodeRouteFailureNotificationText(displayName: String): String {
            val safeName = displayName.trim().ifBlank { "未知节点" }
            return "单节点分流节点 $safeName 连接异常"
        }

        internal fun buildMainNodeFailureNotificationText(displayName: String): String {
            val safeName = displayName.trim().ifBlank { "未知节点" }
            return "主节点 $safeName 连接异常"
        }

        internal fun shouldRecordMeaningfulTrafficForAutoFailover(totalSpeed: Long): Boolean {
            return totalSpeed >= AUTO_FAILOVER_MEANINGFUL_TRAFFIC_BPS
        }

        internal fun resolveAutoFailoverTrafficSignalAtMs(
            trigger: String,
            isAppInForeground: Boolean,
            lastMeaningfulTrafficAtMs: Long,
            nowAtMs: Long
        ): Long {
            return if (isHealthFastPathTrigger(trigger) && isAppInForeground) {
                nowAtMs
            } else {
                lastMeaningfulTrafficAtMs
            }
        }

        internal fun selectAutoFailoverProbeCandidates(
            currentTag: String,
            cachedBackupTag: String?,
            candidateTags: List<String>,
            trigger: String,
            quarantinedTags: Set<String> = emptySet()
        ): List<String> {
            if (!isHealthFastPathTrigger(trigger)) {
                return candidateTags.distinct()
            }

            val selected = mutableListOf<String>()
            fun addCandidate(tag: String?) {
                val value = tag?.trim().orEmpty()
                if (value.isBlank()) return
                val normalized = UrlTestTagMatcher.normalizeTag(value)
                if (quarantinedTags.any { UrlTestTagMatcher.normalizeTag(it) == normalized }) return
                if (selected.none { UrlTestTagMatcher.normalizeTag(it) == normalized }) {
                    selected.add(value)
                }
            }

            addCandidate(currentTag)
            addCandidate(cachedBackupTag)
            for (tag in candidateTags) {
                if (selected.size >= 3) break
                addCandidate(tag)
            }
            return selected.take(3)
        }
    }
}

enum class ServiceState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING
}
