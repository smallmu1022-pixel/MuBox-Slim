@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "LongMethod", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.viewmodel

import com.mubox.app.R
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.VpnService
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mubox.app.model.ConnectionState
import com.mubox.app.model.ConnectionStats
import com.mubox.app.model.AppSettings
import com.mubox.app.model.TrafficCaptureMode
import com.mubox.app.model.NodeUi
import com.mubox.app.model.ProfileUi
import com.mubox.app.manager.VpnServiceManager
import com.mubox.app.repository.SettingsRepository
import com.mubox.app.ipc.SingBoxRemote
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.lifecycle.AppLifecycleObserver
import com.mubox.app.service.ExitIpFetchGate
import com.mubox.app.service.ForegroundRecoveryPolicy
import com.mubox.app.service.SingBoxService
import com.mubox.app.service.ServiceState
import com.mubox.app.service.ProxyOnlyService
import com.mubox.app.service.VpnTileService
import com.mubox.app.service.manager.VpnStopInitiator
import com.mubox.app.core.SingBoxCore
import com.mubox.app.utils.perf.PerfTracer
import com.mubox.app.utils.ExitIpFetcher
import com.mubox.app.repository.*
import com.mubox.app.viewmodel.shared.NodeDisplaySettings
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalCoroutinesApi::class)
class DashboardViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        internal const val TAG = "DashboardViewModel"
        internal const val START_STOPPED_CONFIRM_MS = 5_000L
        internal const val START_MONITOR_TIMEOUT_MS = 60_000L
        internal const val CONNECTING_DEBOUNCE_MS = 2_000L
        private const val START_REBIND_INTERVAL_MS = 2_000L
        /** 首页今日代理流量在首页可见时的刷新间隔（和流量统计页的 30 秒落盘防抖同数量级）。 */
        internal const val TODAY_PROXY_REFRESH_INTERVAL_MS = 30_000L
        internal const val FOREGROUND_STAGGER_MS = 600L
        internal const val FOREGROUND_EXIT_IP_STAGGER_MS = 1_200L

        internal fun shouldReportStartError(currentError: String?): Boolean {
            return !currentError.isNullOrBlank()
        }

        internal fun shouldPresentServiceError(connectionState: ConnectionState, error: String?): Boolean {
            return !error.isNullOrBlank() && connectionState != ConnectionState.Connecting
        }

        internal fun shouldFinishStartAsStopped(
            serviceState: ServiceState,
            ipcBound: Boolean,
            observedActiveState: Boolean,
            elapsedMs: Long
        ): Boolean {
            return ipcBound &&
                serviceState == ServiceState.STOPPED &&
                (observedActiveState || elapsedMs >= START_STOPPED_CONFIRM_MS)
        }

        internal fun shouldApplyConnectionState(newState: ConnectionState, stopRequested: Boolean): Boolean =
            !stopRequested || newState !in setOf(ConnectionState.Connecting, ConnectionState.Connected)

        internal fun hasStartMonitorTimedOut(elapsedMs: Long): Boolean {
            return elapsedMs >= START_MONITOR_TIMEOUT_MS
        }

        internal fun requiresFullRestart(
            perAppSettingsChanged: Boolean,
            tunSettingsChanged: Boolean,
            routingModeChanged: Boolean
        ): Boolean {
            return perAppSettingsChanged || tunSettingsChanged || routingModeChanged
        }

        internal fun shouldStopOppositeService(
            desiredMode: VpnStateStore.CoreMode,
            activeMode: VpnStateStore.CoreMode
        ): Boolean = activeMode != VpnStateStore.CoreMode.NONE && activeMode != desiredMode

        /**
         * 首页速度采样门（item 6/6）：屏幕亮着且 App 在前台才采样；任一
         * 不满足就停采样（不是放慢——停掉 1 秒轮询）。未知按允许处理，
         * 不静默丢数据：屏幕初始值取 PowerManager.isInteractive、取不到
         * 按亮屏处理；前台初始值取 AppLifecycleObserver（初始 true）。
         */
        internal fun isSamplingAllowed(screenOn: Boolean, appInForeground: Boolean): Boolean =
            screenOn && appInForeground

        /** 四条件真值表：任一为假都不采样，全真才采样（电平触发判定）。 */
        internal fun isTrafficSamplingAllowed(
            screenOn: Boolean,
            appInForeground: Boolean,
            statsUiActive: Boolean,
            connected: Boolean
        ): Boolean = screenOn && appInForeground && statsUiActive && connected

        /**
         * 出口 IP 结果是否可写回：必须是最新一次拉取（代次未被更新的拉取/
         * 断开作废）且仍处于已连接。旧拉取迟到时一律丢弃，不拿旧节点
         * 出口冒充新节点。
         */
        internal fun shouldApplyExitIpResult(
            fetchGeneration: Long,
            currentGeneration: Long,
            connected: Boolean
        ): Boolean = fetchGeneration == currentGeneration && connected
    }

    internal val configRepository = ConfigRepository.getInstance(application)
    private val settingsRepository = SettingsRepository.getInstance(application)
    private val singBoxCore = SingBoxCore.getInstance(application)

    // 使用共享的设置状态，和 NodesViewModel 共享同一份数据
    private val displaySettings = NodeDisplaySettings.getInstance(application)

    // Connection state
    internal val _connectionState = MutableStateFlow(
        if (runCatching { VpnStateStore.getActive() }.getOrDefault(false)) {
            ConnectionState.Connecting
        } else {
            ConnectionState.Idle
        }
    )
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()
    val dataPlaneReadiness: StateFlow<com.mubox.app.ipc.DataPlaneReadinessSnapshot> = SingBoxRemote.readiness

    // Stats
    internal val _statsBase = MutableStateFlow(ConnectionStats(0, 0, 0, 0, 0))
    internal val _connectedAtElapsedMs = MutableStateFlow<Long?>(null)

    // 出口 IP 状态：未连接时 Unavailable（显示“—”）；获取失败时 Failed；
    // 成功时 Available(ip)。获取中保持旧值，不闪烁。
    private val _exitIpState = MutableStateFlow<ExitIpState>(ExitIpState.Unavailable)
    val exitIpState: StateFlow<ExitIpState> = _exitIpState.asStateFlow()
    private var exitIpFetchJob: Job? = null
    private var lastExitIpFetchKey: Pair<Long, String?>? = null

    // 出口 IP 单飞门：同节点同锚点的并发触发（初始拉取+回前台
    // 补拉+手动）合并为一次在飞请求，后到者共用结果不取消重发；
    // 换节点/断开作废旧代次，旧结果迟到丢弃（见 ExitIpFetchGate）。
    // debug-613 日志回前台三份 api.ip.sb 并发即旧实现逐触发
    // cancel 重拨 + :bg 探针各拨一份所致。
    private val exitIpFetchGate = ExitIpFetchGate()

    // 回前台校准耗时埋点（INFO [Foreground] 行）：ViewModel 创建
    // 起算，bound_ms=IPC 绑定耗时，connected_ms=首次翻 Connected
    // 耗时。-1 = 本轮还没发生。真断开时重置，下一轮重新计。
    private val calibrationStartElapsedMs = SystemClock.elapsedRealtime()
    @Volatile private var ipcBoundMs: Long = -1L
    @Volatile private var connectedCalibrationMs: Long = -1L
    // 裸 Boolean 有竞态且无边沿通知：改 StateFlow 参与四输入 combine，
    // 任一条件后到都能电平触发补启动，不依赖谁先谁后。
    internal val _statsUiActive = MutableStateFlow(false)
    internal val statsUiActive: StateFlow<Boolean> = _statsUiActive.asStateFlow()

    // 速度采样是否已暂停（灭屏/切后台）：暂停时首页速度显示 "-/s"，不把
    // 暂停前的旧速度当成实时值；恢复采样后第一条新样本到达时清掉。
    internal val _isSpeedStale = MutableStateFlow(false)
    val isSpeedStale: StateFlow<Boolean> = _isSpeedStale.asStateFlow()

    // 屏幕亮灭：灭屏时 Activity 会停掉，但 WhileSubscribed 有 5 秒宽限，
    // 采样还会多跑 5 秒；这里直接监听亮灭，灭屏立刻停采样、亮屏立刻恢复。
    // 初始值取 PowerManager，取不到按亮屏处理（未知按允许，不丢数据）。
    private val _screenOn = MutableStateFlow(
        (getApplication<Application>().getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isInteractive ?: true
    )
    private var screenStateReceiver: BroadcastReceiver? = null

    internal val trafficMonitor = DashboardTrafficMonitor(viewModelScope) { snapshot ->
        _isSpeedStale.value = false
        _statsBase.update { current ->
            current.copy(
                uploadSpeed = snapshot.uploadSpeed,
                downloadSpeed = snapshot.downloadSpeed,
                uploadTotal = snapshot.uploadTotal,
                downloadTotal = snapshot.downloadTotal
            )
        }
    }

    private val durationMsFlow: Flow<Long> = connectionState.flatMapLatest { state ->
        if (state == ConnectionState.Connected) {
            flow {
                while (true) {
                    val start = _connectedAtElapsedMs.value
                    emit(if (start != null) SystemClock.elapsedRealtime() - start else 0L)
                    delay(1000)
                }
            }
        } else {
            flowOf(0L)
        }
    }

    fun setActiveProfile(profileId: String) {
        viewModelScope.launch {
            val result = configRepository.setActiveProfileWithResult(profileId)
            val name = profiles.value.find { it.id == profileId }?.name
            if (!name.isNullOrBlank()) {
                val message = if (result is ConfigRepository.NodeSwitchResult.Failed) {
                    result.reason
                } else {
                    getApplication<Application>().getString(R.string.node_switch_success, name)
                }
                emitToast(message)
            }
        }
    }

    fun setActiveNode(nodeId: String) {
        viewModelScope.launch {
            val node = nodes.value.find { it.id == nodeId }
            val result = configRepository.setActiveNodeWithResult(nodeId)

            if (SingBoxRemote.isRunning.value && node != null) {
                val msg = when (result) {
                    is ConfigRepository.NodeSwitchResult.Success,
                    is ConfigRepository.NodeSwitchResult.NotRunning -> getApplication<Application>().getString(R.string.node_switch_success, node.name)

                    is ConfigRepository.NodeSwitchResult.Failed -> result.reason
                }
                emitToast(msg)
            }
        }
    }

    fun enableAutoSelection() {
        val profileId = activeProfileId.value ?: return
        viewModelScope.launch {
            val result = configRepository.enableAutoSelectionWithResult(profileId)
            emitToast(
                getApplication<Application>().getString(
                    if (result is ConfigRepository.NodeSwitchResult.Failed) {
                        R.string.nodes_auto_selection_failed
                    } else {
                        R.string.nodes_auto_selection_enabled
                    }
                )
            )
        }
    }

    val stats: StateFlow<ConnectionStats> = combine(_statsBase, durationMsFlow) { base, duration ->
        base.copy(duration = duration)
    }.onStart {
        _statsUiActive.value = true
    }.onCompletion {
        _statsUiActive.value = false
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ConnectionStats(0, 0, 0, 0, 0)
    )

    /**
     * 首页今日代理流量（今日走代理的上传 + 下载；和流量统计页“代理流量”行同一个数）。
     * 只在首页可见时刷新，和 stats 同一套 WhileSubscribed 机制：每次回到首页重新订阅
     * 就立即刷新一次；订阅期间每 30 秒刷新一次；离开首页 5 秒后停止，不后台轮询。
     * 每次刷新先从磁盘重读快照再读汇总（主进程的单例只在创建时加载过一次，
     * 不 reload 就不新鲜；和 TrafficStatsViewModel.loadTrafficData 同一做法）。
     */
    val todayProxyTotal: StateFlow<Long> = flow {
        // 回前台/冷启动首帧先让 UI 和输入恢复，再读磁盘流量快照；
        // 这是非关键展示数据，错峰 600ms 不影响正确性，避免与
        // 配置加载、IPC 绑定、出口 IP 拉取同一瞬间抢 IO/CPU。
        delay(FOREGROUND_STAGGER_MS)
        while (true) {
            emit(loadTodayProxyTotal())
            delay(TODAY_PROXY_REFRESH_INTERVAL_MS)
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = 0L
    )

    private suspend fun loadTodayProxyTotal(): Long {
        val context = getApplication<Application>().applicationContext
        return withContext(Dispatchers.IO) {
            val repository = TrafficRepository.getInstance(context)
            repository.reloadFromDisk()
            val summary = repository.getTrafficSummary(TrafficPeriod.TODAY)
            summary.proxyUpload + summary.proxyDownload
        }
    }

    // Ping 测试状态：true = 正在测试中
    internal val _isPingTesting = MutableStateFlow(false)
    val isPingTesting: StateFlow<Boolean> = _isPingTesting.asStateFlow()

    internal var pingTestJob: Job? = null
    internal var startMonitorJob: Job? = null

    // Active profile and node from ConfigRepository
    val activeProfileId: StateFlow<String?> = configRepository.activeProfileId
    val activeNodeId: StateFlow<String?> = configRepository.activeNodeId
    val isAutoSelectionEnabled: StateFlow<Boolean> = combine(
        activeProfileId,
        configRepository.profileAutoSelections
    ) { profileId, selections ->
        profileId != null && selections[profileId] == true
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = configRepository.isProfileAutoSelectionEnabled(activeProfileId.value)
    )

    val activeNodeLatency = kotlinx.coroutines.flow.combine(configRepository.nodes, activeNodeId) { nodes, id ->
        nodes.find { it.id == id }?.latencyMs
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = null
    )

    val profiles: StateFlow<List<ProfileUi>> = configRepository.profiles
    val profilesReady: StateFlow<Boolean> = configRepository.profilesReady

    val nodes: StateFlow<List<NodeUi>> = combine(
        configRepository.nodes,
        displaySettings.nodeFilter,
        displaySettings.sortType,
        displaySettings.customOrder
    ) { nodes, filter, sortType, customOrder ->
        buildDashboardNodes(nodes, filter, sortType, customOrder)
    }.flowOn(Dispatchers.Default).stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = emptyList()
    )

    private val _toastEvents = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastEvents: SharedFlow<String> = _toastEvents.asSharedFlow()

    internal fun emitToast(message: String) {
        _toastEvents.tryEmit(message)
    }

    // VPN 权限请求结果
    internal val _vpnPermissionNeeded = MutableStateFlow(false)
    val vpnPermissionNeeded: StateFlow<Boolean> = _vpnPermissionNeeded.asStateFlow()

    // 2025-fix-v12: 用于确保状态监听器只启动一次
    @Volatile private var stateCollectorStarted = false

    // 2025-fix: 标记是否在启动时检测到了系统 VPN
    // 用于过滤 IPC 连接初期的虚假 STOPPED 状态
    private var systemVpnDetectedOnBoot = false

    // 连接状态变更防抖 Job 等：声明必须在 init 之前——状态收集器
    // 已改为 init 开头先行启动，Main.immediate 下首个状态回调可能
    // 在构造期间同步到达，字段未初始化会被后续初始化器覆盖丢引用。
    private var pendingIdleJob: Job? = null
    private var pendingConnectingJob: Job? = null
    internal var startGraceUntilElapsedMs: Long? = null
    private var refreshStateJob: Job? = null
    internal var startCoreJob: Job? = null
    internal var startServiceDispatched = false
    internal var stopRequestedByUser = false


    // 2025-fix: 使用更健壮的 IPC 绑定逻辑
    // 原因: 原来的等待只有 1000ms，在系统负载高时可能不够
    // 改进: 增加重试次数 + 每次重试前先尝试 ensureBound
    init {
        // 状态收集器先启动再绑定：旧实现排在绑定循环之后，绑定慢时
        // 状态推送到了也没人收，界面多等一轮。收集器幂等，先行无害。
        startStateCollector()
        viewModelScope.launch {
            // 第一阶段：确保 IPC 绑定（带重试）。每轮最多等 300ms
            // 但 50ms 轮询一次，绑定一完成立刻继续，不再固定睡满
            // 300ms（旧实现每次无条件 delay(300)，最快也要等 300ms
            // 才翻状态）。总预算仍 5 轮共 1500ms 不变。
            for (attempt in 1..5) {
                runCatching { SingBoxRemote.ensureBound(getApplication()) }
                var waitedMs = 0L
                while (!SingBoxRemote.isBound() && waitedMs < 300L) {
                    delay(50)
                    waitedMs += 50L
                }
                if (SingBoxRemote.isBound()) {
                    if (ipcBoundMs < 0L) {
                        ipcBoundMs = SystemClock.elapsedRealtime() - calibrationStartElapsedMs
                    }
                    Log.i(TAG, "IPC bound successfully on attempt $attempt")
                    break
                }
                Log.w(TAG, "IPC not bound, attempt $attempt/5")
            }

            // 第二阶段：同步初始状态（从 MMKV 兜底）
            runCatching {
                val context = getApplication<Application>()
                val cm = context.getSystemService(ConnectivityManager::class.java)
                @Suppress("DEPRECATION")
                val hasSystemVpn = cm?.allNetworks?.any { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@any false
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                } == true

                if (hasSystemVpn) {
                    systemVpnDetectedOnBoot = true
                }

                val persisted = VpnStateStore.getActive()

                // 收紧：仅当 IPC 已确认 STOPPED 才清运行态；IPC 未可信时不写，避免"假停"窗口
                if (shouldClearPersistedActiveOnBoot(
                        hasSystemVpn = hasSystemVpn,
                        persistedActive = persisted,
                        mode = VpnStateStore.getMode(),
                        ipcBound = SingBoxRemote.isBound(),
                        serviceState = SingBoxRemote.state.value
                    )
                ) {
                    VpnTileService.persistVpnState(false)
                    // IPC 已确认服务停了，MMKV 里的旧锚点一并清掉，避免下次接通误认领
                    VpnStateStore.clearConnectedSinceElapsedMs()
                }

                val trustedInitialState = resolveTrustedDashboardConnectionState(
                    serviceState = SingBoxRemote.state.value,
                    ipcBound = SingBoxRemote.isBound(),
                    readiness = SingBoxRemote.readiness.value,
                    mode = VpnStateStore.getMode(),
                    apiLevel = Build.VERSION.SDK_INT,
                    nowElapsedMs = SystemClock.elapsedRealtime(),
                    persistedActive = VpnStateStore.getActive()
                )
                setConnectionState(trustedInitialState)
            }

            // 第三阶段：收集器已在 init 开头启动，这里幂等兜底。
            startStateCollector()
        }

        // Surface service-level startup errors on UI
        viewModelScope.launch {
            SingBoxRemote.lastError.collect { err ->
                if (DashboardViewModel.shouldPresentServiceError(_connectionState.value, err)) {
                    emitToast(err.orEmpty())
                }
            }
        }

        // 节点变化时清理首页缓存延迟，避免旧值长期覆盖节点列表中的最新延迟
        viewModelScope.launch {
            activeNodeId
                .drop(1)
                .distinctUntilChanged()
                .collect {
                    stopPingTest()
                }
        }

        // 出口 IP：仅在首次连接成功、切换节点后获取一次，不轮询。
        // 触发键 =（连接锚点，节点 Id）：锚点变 = 新一次接通；节点变 = 运行中换节点。
        viewModelScope.launch {
            combine(connectionState, activeNodeId, _connectedAtElapsedMs) { state, nodeId, connectedAt ->
                Triple(state, nodeId, connectedAt)
            }.distinctUntilChanged().collect { (state, nodeId, connectedAt) ->
                if (state != ConnectionState.Connected || connectedAt == null) {
                    exitIpFetchGate.invalidate()
                    exitIpFetchJob?.cancel()
                    exitIpFetchJob = null
                    if (connectedAt == null) {
                        // 真断开（连接锚点已清零）：清掉已取的 IP 与
                        // 持久缓存，下次接通重新拉，旧出口不残留。
                        VpnStateStore.clearExitIpCache()
                        lastExitIpFetchKey = null
                        if (_exitIpState.value != ExitIpState.Unavailable) {
                            _exitIpState.value = ExitIpState.Unavailable
                        }
                    } else if (_exitIpState.value !is ExitIpState.Available) {
                        // 瞬时抖动且还没拿到 IP：只清键，回来后重新拉
                        lastExitIpFetchKey = null
                    }
                    // 瞬时抖动且已有 IP：键和显示都保留，回来后不再重复拉取
                    return@collect
                }
                val key = connectedAt to nodeId
                if (key == lastExitIpFetchKey) {
                    // 键不变但 IP 缺失：回前台时前台重试可能因连接态还没恢复
                    // 而被跳过（单次发射），连接恢复到 Connected 本身就是
                    // 一次补拉机会，在前台时拉一次。已有 IP 时不动。
                    if (_exitIpState.value !is ExitIpState.Available &&
                        AppLifecycleObserver.isAppInForeground.value
                    ) {
                        refreshExitIp(autoRetry = true)
                    }
                    return@collect
                }
                lastExitIpFetchKey = key
                // 出口 IP 缓存：同节点同锚点（主进程被杀重建、VPN
                // 还连着）立即显示缓存值，后台重拉核对、不同则
                // 替换；换节点/新锚点缓存不可用，清掉显示“—”，
                // 不拿旧节点出口冒充新节点。
                val nodeKey = nodeId?.takeIf { it.isNotBlank() }
                    ?: VpnStateStore.getSelectedNodeId()
                val cached = VpnStateStore.getExitIpCache()
                val cacheUsable = cached != null &&
                    ForegroundRecoveryPolicy.isExitIpCacheUsable(
                        cachedIp = cached.ip,
                        cachedNodeKey = cached.nodeKey,
                        cachedAnchorMs = cached.anchorMs,
                        currentNodeKey = nodeKey,
                        currentAnchorMs = connectedAt
                    )
                if (cacheUsable) {
                    _exitIpState.value = ExitIpState.Available(cached!!.ip)
                } else {
                    if (cached != null) VpnStateStore.clearExitIpCache()
                    _exitIpState.value = ExitIpState.Unavailable
                }
                refreshExitIp(
                    autoRetry = true,
                    foregroundReturn = true,
                    keepCurrentOnFailure = cacheUsable
                )
            }
        }

        // 回到前台时重拉一次出口 IP：后台回来后连接可能刚热身完，
        // 之前失败的自动拉取不会自己重跑，这里补一次（仍走自动重试逻辑）。
        // 没拿到 IP 时都补拉（Failed 或 Unavailable），已拿到 IP 或未连接时不动。
        viewModelScope.launch {
            AppLifecycleObserver.isAppInForeground.collect { foreground ->
                if (!foreground) return@collect
                if (_connectionState.value != ConnectionState.Connected) return@collect
                if (_exitIpState.value is ExitIpState.Available) return@collect
                // 错峰：短暂切后台回来仍延后 1.2s，避免与 IPC
                // 校准/采样恢复叠峰值；长后台返回（或主进程冷
                // 启动、离开时长未知）补拉本身就是链路热身，
                // 跳过错峰立即发。延后期间若又切后台则放弃本次
                // 补拉，下次回前台再补。
                val skipStagger = ForegroundRecoveryPolicy.shouldSkipExitIpStagger(
                    awayDurationMs = AppLifecycleObserver.lastForegroundReturnAwayMs,
                    powerSavingThresholdMs =
                        settingsRepository.settings.value.backgroundPowerSavingDelay.delayMs
                )
                if (!skipStagger) {
                    delay(FOREGROUND_EXIT_IP_STAGGER_MS)
                }
                if (!AppLifecycleObserver.isAppInForeground.value) return@collect
                if (_connectionState.value != ConnectionState.Connected) return@collect
                if (_exitIpState.value is ExitIpState.Available) return@collect
                refreshExitIp(autoRetry = true, foregroundReturn = true)
            }
        }

        // 采样门：屏幕亮灭 + App 前后台变化时立刻停/恢复 1 秒速度采样，
        // 不等 WhileSubscribed 的 5 秒宽限；恢复后第一条新样本到达前，
        // 首页速度显示 "-/s"，不把暂停前的旧速度当成实时值。
        registerScreenStateReceiver()
        // 电平触发：四条件任一变化都重算，乱序到达也能补启动；
        // 旧实现只有三条边沿，错过一条就静默不采样且无重试。
        viewModelScope.launch {
            combine(
                _screenOn,
                AppLifecycleObserver.isAppInForeground,
                _statsUiActive,
                connectionState
            ) { screenOn, foreground, uiActive, state ->
                isTrafficSamplingAllowed(
                    screenOn = screenOn,
                    appInForeground = foreground,
                    statsUiActive = uiActive,
                    connected = state == ConnectionState.Connected
                )
            }.distinctUntilChanged().collect { allowed ->
                applyTrafficSamplingGate(allowed)
            }
        }
        // 回前台重读 PowerManager：亮灭广播在后台/进程重建时可能漏收，
        // _screenOn 不能只靠广播维护。
        viewModelScope.launch {
            AppLifecycleObserver.isAppInForeground.collect { foreground ->
                if (foreground) {
                    refreshScreenOnFromPowerManager()
                    startTrafficMonitor()
                }
            }
        }
    }
    /**
     * 2025-fix-v12: 启动状态监听器
     * 确保只在 IPC 绑定完成后调用一次
     * 注意: 现在允许重复调用（幂等），内部会检查是否已启动
     */
    /**
     * 启动状态收集器（幂等方法）
     * 2025-fix-v12: 确保只启动一次，但保证在 init 和 refreshState 中都会被调用
     * 关键修复: 使用 synchronized 确保线程安全，同时允许在必要时重新启动
     */
    private fun startStateCollector() {
        // 使用 synchronized 确保只启动一次
        if (stateCollectorStarted) {
            Log.d(TAG, "startStateCollector: already started, skipping")
            return
        }
        synchronized(this) {
            if (stateCollectorStarted) return
            stateCollectorStarted = true
        }
        // 收集器: 监听 SingBoxService 状态变化
        val stateFlow = SingBoxRemote.state
        viewModelScope.launch {
            stateFlow.collect { state ->
                when (resolveDashboardConnectionState(state)) {
                    ConnectionState.Connected -> {
                        systemVpnDetectedOnBoot = false
                        setConnectionState(ConnectionState.Connected)
                    }
                    ConnectionState.Connecting -> {
                        systemVpnDetectedOnBoot = false
                        setConnectionState(ConnectionState.Connecting)
                    }
                    ConnectionState.Disconnecting -> {
                        systemVpnDetectedOnBoot = false
                        setConnectionState(ConnectionState.Disconnecting)
                    }
                    ConnectionState.Idle -> {
                        setConnectionState(ConnectionState.Idle)
                    }
                    ConnectionState.Error -> setConnectionState(ConnectionState.Error)
                }
            }
        }
        viewModelScope.launch {
            SingBoxRemote.readiness.collect {
                val state = SingBoxRemote.state.value
                setConnectionState(resolveDashboardConnectionState(state))
            }
        }

        // 运行态 activeLabel 只用于展示，不写回用户手选节点（auto-failover 不得持久化选择）

        Log.i(TAG, "startStateCollector: collectors launched")
    }

    private fun resolveDashboardConnectionState(state: ServiceState): ConnectionState {
        return resolveTrustedDashboardConnectionState(
            serviceState = state,
            ipcBound = SingBoxRemote.isBound(),
            readiness = SingBoxRemote.readiness.value,
            mode = VpnStateStore.getMode(),
            apiLevel = Build.VERSION.SDK_INT,
            nowElapsedMs = SystemClock.elapsedRealtime(),
            persistedActive = VpnStateStore.getActive()
        )
    }

    internal fun setConnectionState(newState: ConnectionState) {
        // 所有服务同步入口（含 refreshState 和冷启动）都必须尊重用户的停止请求。
        if (!shouldApplyConnectionState(newState, stopRequestedByUser)) return
        if (_connectionState.value != newState) {
            LogRepository.getInstance().addAlwaysLog(
                "INFO [Dashboard] state=${_connectionState.value} requested=$newState " +
                    "service=${SingBoxRemote.state.value} readiness=${SingBoxRemote.readiness.value.status} " +
                    "reason=${SingBoxRemote.readiness.value.lastReadinessReason} stopRequested=$stopRequestedByUser"
            )
        }
        when (newState) {
            ConnectionState.Connected -> {
                // 如果有挂起的"变更为Idle"的任务，立即取消，说明是虚惊一场
                pendingIdleJob?.cancel()
                pendingIdleJob = null
                // 瞬时 Connecting 抖动也在宽限期内恢复了，同样算虚惊一场
                pendingConnectingJob?.cancel()
                pendingConnectingJob = null
                startGraceUntilElapsedMs = null

                if (_connectionState.value != ConnectionState.Connected) {
                    _connectionState.value = ConnectionState.Connected
                    // 计时锚点：认领 MMKV 里已有的（主进程被杀重建、VPN 还连着时继续旧计时），
                    // 没有才按当前时刻打点并持久化；只有真断开才清零重打。
                    val nowElapsedMs = SystemClock.elapsedRealtime()
                    val persistedAnchor = VpnStateStore.getConnectedSinceElapsedMs()
                    val anchor = if (persistedAnchor > 0L && persistedAnchor <= nowElapsedMs) {
                        persistedAnchor
                    } else {
                        VpnStateStore.setConnectedSinceElapsedMs(nowElapsedMs)
                        nowElapsedMs
                    }
                    _connectedAtElapsedMs.value = anchor
                    if (connectedCalibrationMs < 0L) {
                        connectedCalibrationMs =
                            SystemClock.elapsedRealtime() - calibrationStartElapsedMs
                    }
                    startTrafficMonitor()
                } else {
                    // 已是 Connected 也幂等补启动：连接态错位时值不变
                    // 不重发，采样门可能从未被触发过。
                    startTrafficMonitor()
                }
            }
            ConnectionState.Idle -> {
                pendingConnectingJob?.cancel()
                pendingConnectingJob = null
                // 如果当前是已连接，不要立即断开，而是延迟执行
                if (_connectionState.value == ConnectionState.Connected) {
                    // 如果已经在等待断开，不要重复创建
                    if (pendingIdleJob?.isActive == true) return

                    pendingIdleJob = viewModelScope.launch {
                        // 2025-fix-v7: 如果 MMKV 记录 VPN 正在运行，给更长宽限期等 IPC 恢复
                        // 避免 IPC 还在绑定中时误触发断连（从 300ms 延长到 3000ms）
                        val delayTime = when {
                            VpnStateStore.getActive() -> 3000L
                            systemVpnDetectedOnBoot -> 1000L
                            else -> 300L
                        }
                        delay(delayTime)

                        // 宽限期过，再次检查 SingBoxRemote 状态
                        // 只有当服务端依然坚持是 STOPPED 时，才真正断开 UI
                        if (SingBoxRemote.state.value == ServiceState.STOPPED) {
                            performDisconnect()
                        }
                        // 宽限期结束，标记失效
                        systemVpnDetectedOnBoot = false
                        pendingIdleJob = null
                    }
                } else if (_connectionState.value == ConnectionState.Connecting) {
                    val graceUntil = startGraceUntilElapsedMs
                    if (graceUntil != null) {
                        val now = SystemClock.elapsedRealtime()
                        val remaining = graceUntil - now
                        if (remaining > 0) {
                            if (pendingIdleJob?.isActive == true) return
                            pendingIdleJob = viewModelScope.launch {
                                delay(remaining)
                                if (SingBoxRemote.state.value == ServiceState.STOPPED) {
                                    performDisconnect()
                                }
                                pendingIdleJob = null
                            }
                            return
                        }
                    }
                    performDisconnect()
                } else {
                    // 当前不是连接状态，直接更新
                    performDisconnect()
                }
            }
            ConnectionState.Connecting -> {
                // 已连接时短暂的 Connecting 抖动先等一等（控制通道重建等瞬时波动），
                // 2 秒内恢复就当没发生过，避免首页来回闪、出口 IP 重复拉取。
                if (_connectionState.value == ConnectionState.Connected) {
                    if (pendingConnectingJob?.isActive == true) return
                    pendingConnectingJob = viewModelScope.launch {
                        delay(CONNECTING_DEBOUNCE_MS)
                        pendingConnectingJob = null
                        // 宽限期结束仍未恢复，才真正翻成 Connecting
                        if (_connectionState.value == ConnectionState.Connected &&
                            resolveDashboardConnectionState(SingBoxRemote.state.value) != ConnectionState.Connected
                        ) {
                            _connectionState.value = ConnectionState.Connecting
                            startGraceUntilElapsedMs = SystemClock.elapsedRealtime() + START_MONITOR_TIMEOUT_MS
                        }
                    }
                    return
                }
                pendingIdleJob?.cancel()
                if (_connectionState.value != ConnectionState.Connecting) {
                    startGraceUntilElapsedMs = SystemClock.elapsedRealtime() + START_MONITOR_TIMEOUT_MS
                }
                if (_connectionState.value != newState) {
                    _connectionState.value = newState
                }
            }
            else -> {
                // 其他状态（Disconnecting/Error）直接更新
                pendingIdleJob?.cancel()
                pendingConnectingJob?.cancel()
                pendingConnectingJob = null
                startGraceUntilElapsedMs = null
                if (_connectionState.value != newState) {
                    _connectionState.value = newState
                }
            }
        }
    }
    internal fun performDisconnect() {
        stopRequestedByUser = false
        if (_connectionState.value != ConnectionState.Idle) {
            _connectionState.value = ConnectionState.Idle
            _connectedAtElapsedMs.value = null
            connectedCalibrationMs = -1L
            VpnStateStore.clearConnectedSinceElapsedMs()
            VpnStateStore.clearExitIpCache()
            exitIpFetchGate.invalidate()
            exitIpFetchJob?.cancel()
            exitIpFetchJob = null
            stopTrafficMonitor()
            trafficMonitor.resetSession()
            stopPingTest()
            _isSpeedStale.value = false
            _statsBase.value = ConnectionStats(0, 0, 0, 0, 0)
        }
    }
    /**
     * 刷新 VPN 状态。
     *
     * 首页只展示 IPC 返回的实时服务态。MMKV 里的 active/pending 只能作为服务恢复线索，
     * 不能直接驱动首页开关，否则清后台后残留的 starting/running 会让耿鬼先醒再睡。
     */
    fun refreshState() {
        refreshStateJob?.cancel()
        refreshStateJob = viewModelScope.launch {
            val context = getApplication<Application>()

            SingBoxRemote.ensureBound(context)

            // 统一前台恢复入口：由 AppLifecycleObserver -> IPC -> :bg 网关处理
            // 注意：这里不再主动调用 SingBoxRemote.notifyAppLifecycle(true)
            // 因为 AppLifecycleObserver.onStart 已经负责了生命周期的同步，
            // 避免产生重复的前台通知导致网络恢复抖动

            // 只信任已绑定 IPC 的实时状态，避免清后台后的过期 MMKV active/pending 造成假启动态
            val phase1State = resolveDashboardConnectionState(SingBoxRemote.state.value)
            setConnectionState(phase1State)

            startStateCollector()

            var retries = 0
            val maxRetries = 80 // 80 * 100ms = 8 秒
            while (!SingBoxRemote.isBound() && retries < maxRetries) {
                delay(100)
                retries++
            }

            if (SingBoxRemote.isBound()) {
                val state = SingBoxRemote.state.value
                Log.i(TAG, "refreshState Phase 2: state=$state, bound=true, retries=$retries")
                setConnectionState(resolveDashboardConnectionState(state))
            } else {
                Log.w(TAG, "refreshState Phase 2: IPC not bound, calibrating from persisted state")
                // 未绑定不等于已停止：persisted active 时保持 Connecting
                // 等 collector 同步，绝不翻假 Idle。
                setConnectionState(
                    resolveDashboardConnectionState(SingBoxRemote.state.value)
                )
            }
        }
    }

    fun toggleConnection() {
        viewModelScope.launch {
            when (_connectionState.value) {
                ConnectionState.Idle -> {
                    // P0 Optimization: Optimistic UI
                    startGraceUntilElapsedMs = SystemClock.elapsedRealtime() + START_MONITOR_TIMEOUT_MS
                    _connectionState.value = ConnectionState.Connecting
                    startCore()
                }
                ConnectionState.Error -> {
                    if (SingBoxRemote.state.value == ServiceState.STOPPING) {
                        startGraceUntilElapsedMs = null
                        _connectionState.value = ConnectionState.Disconnecting
                        stopVpn()
                    } else {
                        // P0 Optimization: Optimistic UI
                        startGraceUntilElapsedMs = SystemClock.elapsedRealtime() + START_MONITOR_TIMEOUT_MS
                        _connectionState.value = ConnectionState.Connecting
                        startCore()
                    }
                }
                ConnectionState.Connecting -> {
                    // P0 Optimization: Optimistic UI
                    startGraceUntilElapsedMs = null
                    _connectionState.value = ConnectionState.Disconnecting
                    stopVpn()
                }
                ConnectionState.Connected -> {
                    // P0 Optimization: Optimistic UI
                    startGraceUntilElapsedMs = null
                    _connectionState.value = ConnectionState.Disconnecting
                    stopVpn()
                }
                ConnectionState.Disconnecting -> Unit
            }
        }
    }

    @Suppress("LongMethod", "CognitiveComplexMethod")
    fun restartVpn() {
        viewModelScope.launch {
            val context = getApplication<Application>()

            val settings = SettingsRepository.getInstance(context).settings.first()
            val captureMode = settings.resolvedTrafficCaptureMode()
            if (captureMode == TrafficCaptureMode.VPN) {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    _vpnPermissionNeeded.value = true
                    return@launch
                }
            }

            val configResult = withContext(Dispatchers.IO) {
                val settingsRepository = SettingsRepository.getInstance(context)
                settingsRepository.checkAndMigrateRuleSets()
                configRepository.generateConfigFile(
                    candidateRequestId = VpnServiceManager.newCandidateRequestId(captureMode).orEmpty()
                )
            }

            if (configResult == null) {
                emitToast(
                    configRepository.getLastConfigGenerationError()
                        ?: getApplication<Application>().getString(R.string.dashboard_config_generation_failed)
                )
                return@launch
            }

            val useTun = captureMode == TrafficCaptureMode.VPN
            val perAppSettingsChanged = VpnStateStore.hasPerAppVpnSettingsChanged(
                appMode = settings.vpnAppMode.name,
                allowlist = settings.vpnAllowlist,
                blocklist = settings.vpnBlocklist
            )

            logRestartDebugInfo(settings)

            val tunSettingsChanged = VpnStateStore.hasTunSettingsChanged(
                tunMtu = settings.tunMtu,
                autoRoute = settings.autoRoute,
                strictRoute = settings.strictRoute,
                proxyPort = settings.proxyPort
            )

            val routingModeChanged = VpnStateStore.hasRoutingModeChanged(settings.routingMode.name)
            val requiresFullRestart = DashboardViewModel.requiresFullRestart(
                perAppSettingsChanged = perAppSettingsChanged,
                tunSettingsChanged = tunSettingsChanged,
                routingModeChanged = routingModeChanged
            )

            if (useTun && SingBoxRemote.isRunning.value && !requiresFullRestart) {
                Log.i(TAG, "Settings are hot-reloadable, attempting kernel hot reload")
                if (tryHotReload(configResult.path)) {
                    Log.i(TAG, "Hot reload succeeded, settings applied without VPN reconnection")
                    return@launch
                }
                Log.w(TAG, "Hot reload failed, falling back to full restart")
            } else {
                if (requiresFullRestart) {
                    Log.i(
                        TAG,
                        "Full restart required: perAppChanged=$perAppSettingsChanged, " +
                            "tunChanged=$tunSettingsChanged, routingModeChanged=$routingModeChanged"
                    )
                }
            }

            performRestart(
                context,
                configResult.path,
                configResult.requestId,
                captureMode,
                requiresFullRestart
            )
        }
    }

    private fun logRestartDebugInfo(settings: AppSettings) {
        Log.d(
            TAG,
            "restartVpn: mode=${settings.resolvedTrafficCaptureMode()}, isRunning=${SingBoxRemote.isRunning.value}"
        )
        Log.d(
            TAG,
            "restartVpn: currentMode=${settings.vpnAppMode.name}, " +
                "allowlist=${settings.vpnAllowlist.take(100)}, blocklist=${settings.vpnBlocklist.take(100)}"
        )
    }

    private suspend fun tryHotReload(configPath: String): Boolean {
        val configContent = withContext(Dispatchers.IO) {
            runCatching { java.io.File(configPath).readText() }.getOrNull()
        }

        if (!configContent.isNullOrEmpty()) {
            Log.i(TAG, "Attempting kernel hot reload via IPC...")

            val result = withContext(Dispatchers.IO) {
                SingBoxRemote.hotReloadConfig(configContent)
            }

            when (result) {
                SingBoxRemote.HotReloadResult.SUCCESS -> {
                    Log.i(TAG, "Hot reload succeeded via IPC")
                    return true
                }
                SingBoxRemote.HotReloadResult.IPC_ERROR -> {
                    Log.w(TAG, "Hot reload IPC failed, falling back to traditional restart")
                }
                else -> {
                    Log.w(TAG, "Hot reload failed (code=$result), falling back to traditional restart")
                }
            }
        }
        return false
    }

    private suspend fun performRestart(
        context: Context,
        configPath: String,
        requestId: String,
        captureMode: TrafficCaptureMode,
        requiresFullRestart: Boolean
    ) {
        val useTun = captureMode == TrafficCaptureMode.VPN
        if (captureMode == TrafficCaptureMode.ROOT_TRANSPARENT) {
            startServiceCompat(
                context,
                Intent(context, com.mubox.app.service.root.RootTransparentForegroundService::class.java).apply {
                    action = com.mubox.app.service.root.RootTransparentForegroundService.ACTION_RESTART
                    putExtra(
                        com.mubox.app.service.root.RootTransparentForegroundService.EXTRA_CONFIG_PATH,
                        configPath
                    )
                    putExtra(
                        com.mubox.app.service.root.RootTransparentForegroundService.EXTRA_APP_ROUTE_REQUEST_ID,
                        requestId
                    )
                }
            )
            return
        }
        if (requiresFullRestart && useTun && SingBoxRemote.isRunning.value) {
            Log.i(TAG, "Runtime settings changed, using full restart to rebuild core")
            val intent = Intent(context, SingBoxService::class.java).apply {
                action = SingBoxService.ACTION_FULL_RESTART
                putExtra(SingBoxService.EXTRA_CONFIG_PATH, configPath)
            }
            startServiceCompat(context, intent)
            return
        }

        PerfTracer.recordEvent(PerfTracer.Phases.FULL_RESTART, "service_restart")

        runCatching {
            if (!com.mubox.app.ipc.VpnStateStore.shouldTriggerPrepareRestart(1500L)) {
                Log.d(TAG, "PREPARE_RESTART suppressed (sender throttle)")
            } else {
                context.startService(Intent(context, SingBoxService::class.java).apply {
                    action = SingBoxService.ACTION_PREPARE_RESTART
                    putExtra(
                        SingBoxService.EXTRA_PREPARE_RESTART_REASON,
                        "DashboardViewModel:restartVpn"
                    )
                })
            }
        }

        delay(150)

        val intent = if (useTun) {
            Intent(context, SingBoxService::class.java).apply {
                action = SingBoxService.ACTION_START
                putExtra(SingBoxService.EXTRA_CONFIG_PATH, configPath)
                putExtra(SingBoxService.EXTRA_CLEAN_CACHE, true)
            }
        } else {
            Intent(context, ProxyOnlyService::class.java).apply {
                action = ProxyOnlyService.ACTION_START
                putExtra(ProxyOnlyService.EXTRA_CONFIG_PATH, configPath)
                putExtra(SingBoxService.EXTRA_CLEAN_CACHE, true)
            }
        }

        startServiceCompat(context, intent)
    }

    private fun startServiceCompat(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
    private fun startCore() {
        startCoreJob?.cancel()
        startCoreJob = viewModelScope.launch {
            com.mubox.app.repository.LogRepository.getInstance().addAlwaysLog(
                "INFO [Startup] ui_start_request"
            )
            startServiceDispatched = false
            stopRequestedByUser = false
            val context = getApplication<Application>()

            val settings = runCatching {
                SettingsRepository.getInstance(context).settings.first()
            }.getOrNull()

            val captureMode = settings?.resolvedTrafficCaptureMode() ?: TrafficCaptureMode.VPN
            val desiredMode = when (captureMode) {
                TrafficCaptureMode.VPN -> VpnStateStore.CoreMode.VPN
                TrafficCaptureMode.ROOT_TRANSPARENT -> VpnStateStore.CoreMode.ROOT
                TrafficCaptureMode.PROXY_ONLY -> VpnStateStore.CoreMode.PROXY
            }

            if (captureMode == TrafficCaptureMode.VPN) {
                val prepareIntent = VpnService.prepare(context)
                if (prepareIntent != null) {
                    _vpnPermissionNeeded.value = true
                    return@launch
                }
            }

            SingBoxRemote.clearLastErrorForNewStart()
            withContext(Dispatchers.IO) { VpnStateStore.setLastError("") }
            _connectionState.value = ConnectionState.Connecting

            // Only stop an actually active opposite core. Starting an idle service just to stop it
            // creates unnecessary service lifecycle churn and can race the requested startup.
            val activeMode = VpnStateStore.getMode()
            val needToStopOpposite = DashboardViewModel.shouldStopOppositeService(desiredMode, activeMode)
            if (needToStopOpposite) {
                VpnServiceManager.stopVpn(context, VpnStopInitiator.MODE_SWITCH)
            }

            // 如果需要停止对立服务，等待服务自身完成异步清理；IPC 的 STOPPED 可能提前发布。
            if (needToStopOpposite) {
                val stopped = VpnServiceManager.awaitModeStopped(activeMode, 8_000L)
                if (!stopped) {
                    Log.e(TAG, "Timeout waiting for opposite service cleanup: mode=$activeMode")
                    _connectionState.value = ConnectionState.Error
                    emitToast(
                        getApplication<Application>().getString(
                            R.string.node_start_failed,
                            getApplication<Application>().getString(R.string.common_timeout)
                        )
                    )
                    return@launch
                }
                // BoxService.close() 后端口释放可能有延迟。
                delay(500)
            }

            // 生成配置文件并启动 VPN 服务
            try {
                // 在生成配置前先执行强制迁移，修复可能导致 404 的旧配置
                val configResult = withContext(Dispatchers.IO) {
                    val settingsRepository = com.mubox.app.repository.SettingsRepository.getInstance(context)
                    settingsRepository.checkAndMigrateRuleSets()
                    configRepository.generateConfigFile(
                        candidateRequestId = VpnServiceManager.newCandidateRequestId(captureMode).orEmpty()
                    )
                }
                if (configResult == null) {
                    _connectionState.value = ConnectionState.Error
                    emitToast(
                        configRepository.getLastConfigGenerationError()
                            ?: getApplication<Application>().getString(R.string.dashboard_config_generation_failed)
                    )
                    return@launch
                }

                VpnServiceManager.startVpn(
                    context = context,
                    mode = captureMode,
                    configPath = configResult.path,
                    requestId = configResult.requestId,
                    cleanCache = true
                ).getOrThrow()
                startServiceDispatched = true

                // 2) 后续只在服务端明确失败（lastErrorFlow）或服务异常退出时才置 Error
                startMonitorJob?.cancel()
                startMonitorJob = viewModelScope.launch {
                    val startTime = SystemClock.elapsedRealtime()
                    val quickFeedbackMs = 1000L
                    var showedStartingHint = false
                    var observedActiveState = false
                    var lastRebindAttemptMs = -START_REBIND_INTERVAL_MS

                    while (!DashboardViewModel.hasStartMonitorTimedOut(SystemClock.elapsedRealtime() - startTime)) {
                        val elapsed = SystemClock.elapsedRealtime() - startTime
                        val serviceState = SingBoxRemote.state.value
                        val ipcBound = SingBoxRemote.isBound()
                        if (serviceState == ServiceState.STARTING || serviceState == ServiceState.RUNNING) {
                            observedActiveState = true
                        }

                        if (SingBoxRemote.readiness.value.isReady(
                                serviceState = serviceState,
                                mode = VpnStateStore.getMode(),
                                ipcBound = ipcBound,
                                apiLevel = Build.VERSION.SDK_INT,
                                nowElapsedMs = SystemClock.elapsedRealtime()
                            )
                        ) {
                            com.mubox.app.repository.LogRepository.getInstance().addAlwaysLog(
                                "INFO [Startup] ui_ready service_wait_ms=$elapsed"
                            )
                            setConnectionState(ConnectionState.Connected)
                            return@launch
                        }

                        val err = SingBoxRemote.lastError.value
                            .takeIf { it.isNotBlank() }
                            ?: VpnStateStore.getLastError().takeIf { it.isNotBlank() }
                        if (DashboardViewModel.shouldReportStartError(err)) {
                            _connectionState.value = ConnectionState.Error
                            emitToast(err.orEmpty())
                            return@launch
                        }

                        if (DashboardViewModel.shouldFinishStartAsStopped(
                                serviceState = serviceState,
                                ipcBound = ipcBound,
                                observedActiveState = observedActiveState,
                                elapsedMs = elapsed
                            )
                        ) {
                            performDisconnect()
                            return@launch
                        }

                        if (!ipcBound && elapsed - lastRebindAttemptMs >= START_REBIND_INTERVAL_MS) {
                            lastRebindAttemptMs = elapsed
                            SingBoxRemote.ensureBound(context)
                        }

                        if (!showedStartingHint && elapsed >= quickFeedbackMs) {
                            showedStartingHint = true
                            emitToast(getApplication<Application>().getString(R.string.connection_connecting))
                        }

                        val intervalMs = when {
                            elapsed < 10_000L -> 200L
                            else -> 1000L
                        }
                        delay(intervalMs)
                    }

                    VpnTileService.persistVpnPending("")
                    VpnServiceManager.stopVpn(context, VpnStopInitiator.START_TIMEOUT).onFailure { error ->
                        Log.e(TAG, "Failed to stop timed-out VPN start", error)
                    }
                    _connectionState.value = ConnectionState.Error
                    emitToast(
                        getApplication<Application>().getString(
                            R.string.node_start_failed,
                            getApplication<Application>().getString(R.string.common_timeout)
                        )
                    )
                }
            } catch (_: CancellationException) {
                return@launch
            } catch (e: Exception) {
                _connectionState.value = ConnectionState.Error
                emitToast(getApplication<Application>().getString(R.string.node_start_failed, e.message ?: ""))
            }
        }
    }
    private suspend fun stopVpn() = stopVpnRuntime()

    private fun startPingTest() = startPingTestRuntime()

    private fun stopPingTest() = stopPingTestRuntime()

    fun retestCurrentNodePing() {
        startPingTest()
    }

    fun onVpnPermissionResult(granted: Boolean) = onVpnPermissionResultRuntime(granted) { startCore() }

    fun updateAllSubscriptions() = updateAllSubscriptionsRuntime()

    fun testAllNodesLatency(
        methodOverride: com.mubox.app.model.LatencyTestMethod? = null
    ) =
        testAllNodesLatencyRuntime(methodOverride)

    private fun refreshScreenOnFromPowerManager() {
        val interactive = (getApplication<Application>()
            .getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive
        if (interactive != null && _screenOn.value != interactive) {
            Log.i(TAG, "screenOn recalibrated from PowerManager: ${_screenOn.value} -> $interactive")
            _screenOn.value = interactive
        }
    }

    private fun startTrafficMonitor() {
        val screenOn = _screenOn.value
        val foreground = AppLifecycleObserver.isAppInForeground.value
        val uiActive = _statsUiActive.value
        val connected = _connectionState.value == ConnectionState.Connected
        if (!isTrafficSamplingAllowed(screenOn, foreground, uiActive, connected)) {
            // 不静默 return：四条件打全，日志能直接看出卡在哪一门。
            Log.d(
                TAG,
                "startTrafficMonitor rejected: screenOn=$screenOn foreground=$foreground " +
                    "statsUiActive=$uiActive connected=$connected"
            )
            return
        }
        trafficMonitor.start()
    }

    private fun stopTrafficMonitor() {
        trafficMonitor.stop()
    }

    /**
     * 采样门执行：允许时（亮屏且前台）按现有条件续采样；不允许时立刻停采样，
     * 并把首页速度清零、标记 stale——恢复前首页显示 "-/s" 而不是旧速度。
     * 速度值只清零、不清总量：总量锚点保留在 DashboardTrafficMonitor 的
     * 会话锚点里，恢复采样后继续累加不断层。
     */
    private fun applyTrafficSamplingGate(allowed: Boolean) {
        if (allowed) {
            startTrafficMonitor()
            return
        }
        trafficMonitor.stop()
        _isSpeedStale.value = true
        _statsBase.update { it.copy(uploadSpeed = 0L, downloadSpeed = 0L) }
    }

    private fun registerScreenStateReceiver() {
        if (screenStateReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_ON -> _screenOn.value = true
                    Intent.ACTION_SCREEN_OFF -> _screenOn.value = false
                }
            }
        }
        screenStateReceiver = receiver
        runCatching {
            getApplication<Application>().registerReceiver(
                receiver,
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            )
        }.onFailure { Log.w(TAG, "Failed to register screen state receiver", it) }
    }

    private fun unregisterScreenStateReceiver() {
        val receiver = screenStateReceiver ?: return
        screenStateReceiver = null
        runCatching {
            getApplication<Application>().unregisterReceiver(receiver)
        }.onFailure { Log.w(TAG, "Failed to unregister screen state receiver", it) }
    }

    /**
     * 拉一次出口 IP（走本地代理，见 ExitIpFetcher）。失败不抛，由 UI 显示“获取失败”。
     * 若中途已断开，直接丢弃结果，不写回旧值。
     *
     * 自动触发（首次接通 / 换节点 / 回前台）时 autoRetry=true：拉不到按
     * 0.8 秒、2 秒阶梯重试（共 3 次尝试，超时预算逐次放宽）——刚接通时
     * 核心/代理可能还没热起来（XHTTP 首拨、链式两跳拨号尤其慢），一次
     * 失败不等于真没网。手动点 IP 同样走重试阶梯：链式场景下单次 6 秒
     * 必然超时，手动刷新不重试只会每次都显示“获取失败”。
     */
    /** 当前出口 IP 拉取键：连接锚点 + 节点键，换任一即新一发。 */
    private fun currentExitIpFetchKey(): ExitIpFetchGate.Key =
        ExitIpFetchGate.Key(
            anchorMs = _connectedAtElapsedMs.value ?: 0L,
            nodeKey = activeNodeId.value?.takeIf { it.isNotBlank() }
                ?: VpnStateStore.getSelectedNodeId()
        )

    /** 同键且 15s 内刚拉到的缓存 IP（探针/上次拉取共享），无则 null。 */
    private fun freshSharedExitIp(key: ExitIpFetchGate.Key): String? {
        val cached = VpnStateStore.getExitIpCache() ?: return null
        val usable = ForegroundRecoveryPolicy.isExitIpCacheUsable(
            cachedIp = cached.ip,
            cachedNodeKey = cached.nodeKey,
            cachedAnchorMs = cached.anchorMs,
            currentNodeKey = key.nodeKey,
            currentAnchorMs = key.anchorMs
        )
        if (!usable) return null
        val fresh = ForegroundRecoveryPolicy.isExitIpCacheFresh(
            fetchedAtMs = cached.fetchedAtMs,
            nowMs = SystemClock.elapsedRealtime()
        )
        return if (fresh) cached.ip else null
    }

    /**
     * 有界等待 :bg 回前台探针的共享结果：同节点同锚点探针在飞时
     * 等其缓存落盘（上限 EXIT_IP_PROBE_SHARE_WAIT_MS，只在这一次
     * 回前台拉取里等，不是后台轮询）。探针失败清标记后立即返回
     * null 转自己的重试阶梯；无探针/键不一致/标记过期不等。
     */
    private suspend fun awaitProbeSharedExitIp(
        key: ExitIpFetchGate.Key
    ): String? {
        val marker = VpnStateStore.getExitIpProbeMarker() ?: return null
        val wait = ForegroundRecoveryPolicy.shouldWaitForExitIpProbeShare(
            probeStartedAtMs = marker.startedAtMs,
            probeNodeKey = marker.nodeKey,
            probeAnchorMs = marker.anchorMs,
            currentNodeKey = key.nodeKey,
            currentAnchorMs = key.anchorMs,
            nowMs = SystemClock.elapsedRealtime()
        )
        if (!wait) return null
        val deadlineMs = marker.startedAtMs +
            ForegroundRecoveryPolicy.EXIT_IP_PROBE_SHARE_WAIT_MS
        while (SystemClock.elapsedRealtime() < deadlineMs) {
            delay(100L)
            val cached = VpnStateStore.getExitIpCache()
            if (cached != null &&
                ForegroundRecoveryPolicy.isExitIpProbeShareReady(
                    cacheFetchedAtMs = cached.fetchedAtMs,
                    probeStartedAtMs = marker.startedAtMs
                )
            ) {
                // 探针已落盘：新鲜共用判定统一走 freshSharedExitIp
                // （含同节点同锚点校验），不直接信标记。
                return freshSharedExitIp(key)
            }
            // 标记已清且无共享缓存 = 探针那发失败，转自己拉。
            val current = VpnStateStore.getExitIpProbeMarker()
            if (current == null || current.startedAtMs != marker.startedAtMs) {
                return freshSharedExitIp(key)
            }
        }
        return freshSharedExitIp(key)
    }

    private fun refreshExitIp(
        autoRetry: Boolean = false,
        foregroundReturn: Boolean = false,
        keepCurrentOnFailure: Boolean = false,
        forceFetch: Boolean = false
    ) {
        val key = currentExitIpFetchKey()
        val request = exitIpFetchGate.request(
            key = key,
            autoRetry = autoRetry,
            keepCurrentOnFailure = keepCurrentOnFailure,
            foregroundReturn = foregroundReturn
        )
        if (request.decision == ExitIpFetchGate.Decision.COALESCE) {
            // 同键已有在飞拉取：共用其结果，不取消、不重拨。
            LogRepository.getInstance().addAlwaysLog(
                "INFO [Foreground] bound_ms=$ipcBoundMs " +
                    "connected_ms=$connectedCalibrationMs probe_ms=-1 " +
                    "probe_ok=pending exit_ip_ms=0 attempt=0 " +
                    "exit_ip_ok=pending exit_ip_source=single_flight " +
                    "deduped=true"
            )
            return
        }
        if (request.decision == ExitIpFetchGate.Decision.RESTART) {
            // 换节点/换锚点：旧一发已作废，取消其 Job 断连。
            exitIpFetchJob?.cancel()
        }
        val generation = request.generation
        exitIpFetchJob = viewModelScope.launch(Dispatchers.IO) {
            val fetchStartMs = SystemClock.elapsedRealtime()
            var attempts = 0
            var source = "fetch"
            var ip: String? = null
            try {
                if (!forceFetch) {
                    // 先共用新鲜缓存（探针刚拉到/上次刚拉到），
                    // 再等在飞探针的共享结果，都没有才自己拨号。
                    ip = freshSharedExitIp(key)
                    if (ip != null) {
                        source = "cache_fresh"
                    } else {
                        ip = awaitProbeSharedExitIp(key)
                        if (ip != null) source = "probe_cache"
                    }
                }
                if (ip.isNullOrBlank()) {
                    // 拨号前落跨进程标记：:bg 探针后到时等本发
                    // 共享缓存，不第二份拨号。落标记后再复查探针
                    // 标记定序——探针不晚于本发则撤标记等探针，
                    // 本发先启动则自己拨、探针让行，防互等双拨。
                    val mainStartedAtMs = SystemClock.elapsedRealtime()
                    VpnStateStore.markExitIpMainFetchStarted(
                        nodeKey = key.nodeKey,
                        anchorMs = key.anchorMs,
                        startedAtMs = mainStartedAtMs
                    )
                    try {
                    if (!forceFetch) {
                        val probeMarker = VpnStateStore.getExitIpProbeMarker()
                        val yieldToProbe = probeMarker != null &&
                            ForegroundRecoveryPolicy
                                .shouldWaitForExitIpProbeShare(
                                    probeStartedAtMs = probeMarker.startedAtMs,
                                    probeNodeKey = probeMarker.nodeKey,
                                    probeAnchorMs = probeMarker.anchorMs,
                                    currentNodeKey = key.nodeKey,
                                    currentAnchorMs = key.anchorMs,
                                    nowMs = SystemClock.elapsedRealtime()
                                ) &&
                            ForegroundRecoveryPolicy
                                .shouldYieldToOtherExitIpFetch(
                                    otherStartedAtMs = probeMarker.startedAtMs,
                                    myStartedAtMs = mainStartedAtMs,
                                    otherIsProbe = true
                                )
                        if (yieldToProbe) {
                            VpnStateStore.clearExitIpMainFetchMarker(
                                mainStartedAtMs
                            )
                            ip = awaitProbeSharedExitIp(key)
                            if (ip != null) source = "probe_cache"
                        }
                    }
                    if (ip.isNullOrBlank()) {
                    source = "fetch"
                    attempts = 1
                    val proxyPort = settingsRepository.settings.value.proxyPort
                    // 不用 runCatching 包：那会吞 CancellationException，
                    // 让已取消的拉取继续重试/写回。普通失败返回 null。
                    ip = ExitIpFetcher.fetchExitIp(proxyPort, attemptIndex = 0)
                    // autoRetry 读合并后语义：后到触发要求重试时，
                    // 先到那一发也要走阶梯，不被单飞吞掉。
                    if (exitIpFetchGate.mergedFlags(generation).autoRetry) {
                        for ((index, retryDelayMs) in
                            ExitIpFetcher.retryDelaysMs().withIndex()) {
                            if (!ip.isNullOrBlank()) break
                            delay(retryDelayMs)
                            if (!isActive ||
                                !exitIpFetchGate.isCurrent(generation, key)
                            ) {
                                return@launch
                            }
                            if (_connectionState.value !=
                                ConnectionState.Connected
                            ) {
                                return@launch
                            }
                            attempts = index + 2
                            ip = ExitIpFetcher.fetchExitIp(
                                proxyPort,
                                attemptIndex = index + 1
                            )
                        }
                    }
                    if (!ip.isNullOrBlank() && source == "fetch" &&
                        exitIpFetchGate.isCurrent(generation, key)
                    ) {
                        // 先落共享缓存再清标记：等共享的探针醒来
                        // 必读到本发结果，不会因标记先清而误拨。
                        // 代次已作废（换节点）不写，防旧出口落盘。
                        VpnStateStore.setExitIpCache(
                            ip, key.nodeKey, key.anchorMs
                        )
                    }
                    }
                    } finally {
                        VpnStateStore.clearExitIpMainFetchMarker(
                            mainStartedAtMs
                        )
                    }
                }
                if (!isActive) return@launch
                val flags = exitIpFetchGate.mergedFlags(generation)
                // 写回三重校验：代次仍当前 + 仍已连接 + 键仍是当前
                // 节点/锚点。任一不符丢弃，不拿旧出口冒充新节点。
                if (!flags.current ||
                    _connectionState.value != ConnectionState.Connected ||
                    currentExitIpFetchKey() != key
                ) {
                    return@launch
                }
                if (!ip.isNullOrBlank()) {
                    if (source == "fetch") {
                        // 自己拉到的才回写持久缓存（节点键+锚点+
                        // 拉取时刻绑定）；共用缓存不刷新时刻，
                        // 新鲜窗口不被反复续命。
                        VpnStateStore.setExitIpCache(ip, key.nodeKey, key.anchorMs)
                    }
                    _exitIpState.value = ExitIpState.Available(ip)
                } else if (!flags.keepCurrentOnFailure ||
                    _exitIpState.value !is ExitIpState.Available
                ) {
                    _exitIpState.value = ExitIpState.Failed
                }
                // keepCurrentOnFailure 且已有缓存显示：失败保留
                // 缓存值（同节点同锚点），不闪成“获取失败”，
                // 也不清持久缓存，下次触发可重试。
                if (flags.foregroundReturn) {
                    LogRepository.getInstance().addAlwaysLog(
                        "INFO [Foreground] bound_ms=$ipcBoundMs " +
                            "connected_ms=$connectedCalibrationMs " +
                            "probe_ms=-1 probe_ok=pending " +
                            "exit_ip_ms=" +
                            "${SystemClock.elapsedRealtime() - fetchStartMs} " +
                            "attempt=$attempts " +
                            "exit_ip_ok=${!ip.isNullOrBlank()} " +
                            "exit_ip_source=$source " +
                            "deduped=${source != "fetch"}"
                    )
                }
            } finally {
                // 成功/失败/取消都结束本代次：在飞状态清掉，
                // 下一次触发可重新发起；旧代次 finish 不误清新发。
                exitIpFetchGate.finish(generation)
            }
        }
    }

    /**
     * 手动重新拉取出口 IP（点 IP 触发）。仅已连接时有效；
     * 失败显示“获取失败”，可再点。拉取中保持旧值，不闪烁。
     */
    fun refreshExitIpManually() {
        if (_connectionState.value != ConnectionState.Connected) return
        // 手动点击强制真拉（不共用新鲜缓存）；同键已有在飞拉取时
        // 仍单飞共用那一发结果，不并发第二份拨号。
        refreshExitIp(autoRetry = true, forceFetch = true)
    }

    fun getActiveNodeName(): String? = getActiveNodeNameRuntime()

    override fun onCleared() {
        unregisterScreenStateReceiver()
        startMonitorJob?.cancel()
        startMonitorJob = null
        stopTrafficMonitor()
        stopPingTest()
    }
}

/** 主界面出口 IP 的三种显示态：未连接（显示“—”）、获取失败、已拿到 IP。 */
sealed interface ExitIpState {
    data object Unavailable : ExitIpState
    data object Failed : ExitIpState
    data class Available(val ip: String) : ExitIpState
}

/** 已连接时长格式化为 HH:MM:SS（超过 99 小时继续进位，不截断）。 */
internal fun formatConnectedDurationHms(durationMs: Long): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) / 1000)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
}
