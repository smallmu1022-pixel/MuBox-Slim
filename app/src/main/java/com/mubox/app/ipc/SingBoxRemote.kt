package com.mubox.app.ipc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.google.gson.Gson
import com.mubox.app.aidl.ISingBoxService
import com.mubox.app.aidl.ISingBoxServiceCallback
import com.mubox.app.model.DnsConfig
import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.model.Outbound
import com.mubox.app.service.ServiceState
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

@Suppress("LargeClass", "TooManyFunctions")
object SingBoxRemote {
    private const val TAG = "SingBoxRemote"

    private const val RECONNECT_DELAY_MS = 100L
    private const val MAX_RECONNECT_ATTEMPTS = 10
    private const val RECONNECT_BACKOFF_MAX = 60000L

    private const val CALLBACK_TIMEOUT_MS = 8_000L
    // 与正常心跳 5s 对齐即可：1s 轮询只是重复检查同一份快照，
    // 主进程留后台时整夜 3600 次/小时空转。省电心跳 30s 由
    // MAX_READINESS_AGE_MS=65s 覆盖，看门狗粒度 5s 不影响判定。
    private const val READINESS_WATCHDOG_INTERVAL_MS = 5_000L

    private val _state = MutableStateFlow(ServiceState.STOPPED)
    val state: StateFlow<ServiceState> = _state.asStateFlow()

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isStarting = MutableStateFlow(false)
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()

    private val _activeLabel = MutableStateFlow("")
    val activeLabel: StateFlow<String> = _activeLabel.asStateFlow()

    /** 链式代理当前前置节点显示名；非链式/未连接时为空串，主界面据此决定是否显示。 */
    private val _chainLabel = MutableStateFlow("")
    val chainLabel: StateFlow<String> = _chainLabel.asStateFlow()

    private val _lastError = MutableStateFlow("")
    val lastError: StateFlow<String> = _lastError.asStateFlow()

    private val _manuallyStopped = MutableStateFlow(false)
    val manuallyStopped: StateFlow<Boolean> = _manuallyStopped.asStateFlow()

    private val _readiness = MutableStateFlow(DataPlaneReadinessSnapshot.stopped())
    val readiness: StateFlow<DataPlaneReadinessSnapshot> = _readiness.asStateFlow()

    @Volatile
    private var service: ISingBoxService? = null

    @Volatile
    private var connectionActive = false

    @Volatile
    private var bound = false

    @Volatile
    private var bindingInProgress = false

    @Volatile
    private var callbackRegistered = false

    @Volatile
    private var binder: IBinder? = null

    @Volatile
    private var contextRef: WeakReference<Context>? = null

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var lastSyncTimeMs = 0L

    @Volatile
    private var lastCallbackReceivedAtMs = 0L

    @Volatile
    private var pendingAppLifecycle: Boolean? = null

    @Volatile
    private var pendingLifecycleVersion: Long = 0L

    @Volatile
    private var sentLifecycleVersion: Long = 0L

    @Volatile
    private var pendingLifecycleRetry: Runnable? = null

    @Volatile
    private var pendingLifecycleRetryAttempts: Int = 0

    @Volatile
    private var pendingLifecycleRetryVersion: Long = -1L

    @Volatile
    private var pendingReconnect: Runnable? = null

    @Volatile
    private var readinessFreshnessWatchdog: Runnable? = null

    private val pendingRecoveryCallbacks = ConcurrentLinkedQueue<(RecoveryResult) -> Unit>()

    private val urlTestRequestId = AtomicLong(0L)
    private val pendingUrlTestRequests = ConcurrentHashMap<Long, CompletableDeferred<Int?>>()

    // 批量测速的单批最长执行时间远超单节点 urltest，放宽到 15 分钟；
    // 服务进程消亡时由断连清理直接置 false，不会真的等满。
    private const val LATENCY_TEST_REMOTE_TIMEOUT_MS = 15 * 60 * 1000L

    private class PendingLatencyTest(
        val onResult: (tag: String, latency: Long) -> Unit
    ) {
        val finished = CompletableDeferred<Boolean>()

        @Volatile
        var deliveredAny: Boolean = false
    }

    private val latencyTestGson = Gson()
    private val latencyTestRequestId = AtomicLong(0L)
    private val pendingLatencyTests = ConcurrentHashMap<Long, PendingLatencyTest>()
    private val stateGenerationGate = StateGenerationGate()

    @Volatile
    private var acceptedServiceInstanceId: String = ""

    private val mainHandler = Handler(Looper.getMainLooper())

    // 同步 Binder（getStateSnapshot/hotReload 之外的探活与同步）一律离主线程：
    // :bg 卡住时主线程不再被无超时 Binder 拖死。单线程保证快照顺序；
    // 在途合并避免回前台时广播洪泛排队重复拉同一份快照。
    private val ipcExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingBoxRemote-IPC").apply { isDaemon = true }
    }

    // oneway 生命周期通知单独一条线程：不能排在可能挂住的同步快照后面，
    // 否则回前台通知到不了 :bg，省电退出被同步 IPC 堵住。
    private val lifecycleExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "SingBoxRemote-Lifecycle").apply { isDaemon = true }
    }

    // ServiceConnection 回调走后台 Handler，不占主线程。
    // bindService 无 Handler 重载，用 Executor 重载（API 29+，minSdk 36）转发到该 Handler。
    private val bindHandler: Handler by lazy {
        val thread = HandlerThread("SingBoxRemote-Bind").apply { start() }
        Handler(thread.looper)
    }
    private val bindExecutor = Executor { runnable -> bindHandler.post(runnable) }

    private val syncInFlight = AtomicBoolean(false)
    private val syncPending = AtomicBoolean(false)
    private val pendingSyncCallbacks = ConcurrentLinkedQueue<(Boolean) -> Unit>()

    // 绑定代际：每次 connect/disconnect/connected 递增，旧绑定在途的
    // 快照结果回来时按代际丢弃，不覆盖新绑定的状态、不误触发 rebind。
    private val bindGeneration = AtomicLong(0L)

    internal data class DisconnectedStopState(
        val preserveLastError: Boolean,
        val lastError: String,
        val manuallyStopped: Boolean
    )

    internal fun resolveDisconnectedStopState(
        storedLastError: String,
        storedManuallyStopped: Boolean
    ): DisconnectedStopState {
        return DisconnectedStopState(
            preserveLastError = storedManuallyStopped,
            lastError = if (storedManuallyStopped) storedLastError else "",
            manuallyStopped = storedManuallyStopped
        )
    }

    internal fun shouldReconnectAfterServiceLoss(
        systemVpn: Boolean,
        storedManuallyStopped: Boolean,
        storedMode: VpnStateStore.CoreMode
    ): Boolean {
        return !storedManuallyStopped && (
            systemVpn ||
                storedMode == VpnStateStore.CoreMode.PROXY ||
                storedMode == VpnStateStore.CoreMode.ROOT
            )
    }

    private val callback = object : ISingBoxServiceCallback.Stub() {
        override fun onStateChanged(
            state: Int,
            activeLabel: String?,
            lastError: String?,
            manuallyStopped: Boolean,
            generation: Long
        ) {
            lastCallbackReceivedAtMs = SystemClock.elapsedRealtime()
            // 直接用回调参数更新 UI 状态，不再回主线程同步拉快照；
            // readiness/chainLabel 不在参数里，由合并后的异步快照补齐。
            val applied = stateGenerationGate.tryCommit(generation) {
                updateState(
                    ServiceState.values().getOrNull(state) ?: ServiceState.STOPPED,
                    activeLabel.orEmpty(),
                    lastError.orEmpty(),
                    manuallyStopped
                )
            }
            if (!applied) {
                Log.d(TAG, "onStateChanged: stale generation=$generation, snapshot sync will reconcile")
            }
            requestStateSync("callback") { synced ->
                if (!synced) {
                    markReadinessRecovering("callback_snapshot_failed")
                    contextRef?.get()?.let(::rebind)
                }
            }
        }

        override fun onUrlTestNodeDelayResult(requestId: Long, delay: Int) {
            pendingUrlTestRequests.remove(requestId)?.complete(delay.takeIf { it > 0 })
        }

        override fun onLatencyTestResult(requestId: Long, tag: String?, latency: Long) {
            val pending = pendingLatencyTests[requestId] ?: return
            if (tag != null) {
                pending.deliveredAny = true
                runCatching { pending.onResult(tag, latency) }
            }
        }

        override fun onLatencyTestFinished(requestId: Long) {
            pendingLatencyTests.remove(requestId)?.finished?.complete(true)
        }
    }

    private fun startPendingRecovery(
        callback: ((RecoveryResult) -> Unit)?,
        startTime: Long
    ): RecoveryResult.Recovering {
        callback?.let(pendingRecoveryCallbacks::add)
        return RecoveryResult.Recovering(
            startTime = startTime,
        )
    }

    private fun completePendingRecovery(result: RecoveryResult) {
        while (true) {
            val callback = pendingRecoveryCallbacks.poll() ?: return
            runCatching { callback.invoke(result) }
                .onFailure { Log.e(TAG, "Recovery callback failed", it) }
        }
    }

    private fun failPendingRecovery(reason: String, throwable: Throwable? = null) {
        completePendingRecovery(RecoveryResult.Failed(reason, throwable))
    }

    private fun clearPendingUrlTestRequests() {
        pendingUrlTestRequests.values.forEach { it.complete(null) }
        pendingUrlTestRequests.clear()
    }

    private fun clearPendingLatencyTests() {
        pendingLatencyTests.values.forEach { it.finished.complete(false) }
        pendingLatencyTests.clear()
    }

    private fun updateState(
        st: ServiceState,
        activeLabel: String? = null,
        lastError: String? = null,
        manuallyStopped: Boolean? = null,
        chainLabel: String? = null
    ) {
        _state.value = st
        _isRunning.value = st == ServiceState.RUNNING
        _isStarting.value = st == ServiceState.STARTING
        activeLabel?.let { _activeLabel.value = it }
        lastError?.let { _lastError.value = it }
        manuallyStopped?.let { _manuallyStopped.value = it }
        chainLabel?.let { _chainLabel.value = it }
        if (st == ServiceState.STOPPED) {
            _chainLabel.value = ""
        }
        lastSyncTimeMs = System.currentTimeMillis()
    }

    private fun applyStateSnapshot(
        snapshot: VpnStateStore.RuntimeStateSnapshot,
        fromBoundService: Boolean = false
    ): Boolean {
        val incomingInstanceId = snapshot.readiness.serviceInstanceId
        if (fromBoundService && incomingInstanceId.isNotBlank() && incomingInstanceId != acceptedServiceInstanceId) {
            acceptedServiceInstanceId = incomingInstanceId
            stateGenerationGate.reset()
        } else if (acceptedServiceInstanceId.isNotBlank() && incomingInstanceId != acceptedServiceInstanceId) {
            return false
        }
        return stateGenerationGate.tryCommit(snapshot.generation) {
            val state = ServiceState.values().getOrNull(snapshot.stateOrdinal)
                ?: ServiceState.STOPPED
            updateState(
                state,
                snapshot.activeLabel,
                snapshot.lastError,
                snapshot.manuallyStopped,
                chainLabel = snapshot.chainLabel
            )
            _readiness.value = snapshot.readiness
        }
    }

    private fun markReadinessUnavailable(reason: String) {
        _readiness.value = _readiness.value.copy(
            status = DataPlaneStatus.FAILED_UNPROTECTED,
            coreReady = false,
            selectorReady = false,
            recoveryActive = false,
            lastReadinessReason = reason,
            updatedAtElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    private fun markReadinessStopped(reason: String) {
        _readiness.value = DataPlaneReadinessSnapshot.stopped(
            serviceInstanceId = _readiness.value.serviceInstanceId
        ).copy(
            lastReadinessReason = reason,
            updatedAtElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    private fun markReadinessRecovering(reason: String) {
        _readiness.value = _readiness.value.copy(
            status = DataPlaneStatus.RECOVERING,
            recoveryActive = true,
            lastReadinessReason = reason,
            updatedAtElapsedMs = SystemClock.elapsedRealtime()
        )
    }

    private fun startReadinessFreshnessWatchdog() {
        stopReadinessFreshnessWatchdog()
        val task = object : Runnable {
            override fun run() {
                if (!bound || service == null) return
                val snapshot = _readiness.value
                if (snapshot.status != DataPlaneStatus.STOPPED &&
                    !snapshot.isFresh(SystemClock.elapsedRealtime())
                ) {
                    requestStateSync("readiness_watchdog") { synced ->
                        if (!synced) {
                            markReadinessRecovering("readiness_heartbeat_stale")
                            contextRef?.get()?.let(::rebind)
                        }
                    }
                }
                mainHandler.postDelayed(this, READINESS_WATCHDOG_INTERVAL_MS)
            }
        }
        readinessFreshnessWatchdog = task
        mainHandler.postDelayed(task, READINESS_WATCHDOG_INTERVAL_MS)
    }

    private fun stopReadinessFreshnessWatchdog() {
        readinessFreshnessWatchdog?.let(mainHandler::removeCallbacks)
        readinessFreshnessWatchdog = null
    }

    internal fun shouldAcceptStateGeneration(incoming: Long, accepted: Long): Boolean {
        return if (incoming <= 0L) accepted <= 0L else accepted <= 0L || incoming >= accepted
    }

    fun clearLastErrorForNewStart() {
        _activeLabel.value = ""
        _chainLabel.value = ""
        _lastError.value = ""
        _readiness.value = DataPlaneReadinessSnapshot(
            status = DataPlaneStatus.STARTING,
            serviceInstanceId = _readiness.value.serviceInstanceId,
            lastReadinessReason = "new_start"
        )
    }

    private fun syncStateFromStoreBlocking() {
        // 有 context 就查真实 VPN transport，避免把运行中的 VPN 误判成 STOPPED
        val hasVpnTransport = contextRef?.get()?.let { hasSystemVpn(it) } ?: false
        val state = resolvePersistedState(hasVpnTransport = hasVpnTransport)
        val snapshot = resolveLocalStateSnapshot(VpnStateStore.getRuntimeStateSnapshot(), state)

        Log.i(TAG, "syncStateFromStore: state=$state, generation=${snapshot.generation}")
        applyStateSnapshot(snapshot)
    }

    /** 冷启动首帧快照：MMKV/Gson 在 IPC 线程读，状态流随后更新，不卡首帧。 */
    private fun syncStateFromStoreAsync() {
        ipcExecutor.execute { runCatching { syncStateFromStoreBlocking() } }
    }

    /**
     * 合并式异步快照同步：在途时只记 pending 并排队回调，当前轮结束
     * 若有 pending 再补一轮。回前台广播洪泛不会排成 N 次同步 Binder。
     * 回调在 IPC 线程执行，调用方只做状态流更新/rebind 等线程安全动作。
     */
    private fun requestStateSync(reason: String, onResult: ((Boolean) -> Unit)? = null) {
        onResult?.let { pendingSyncCallbacks.add(it) }
        if (!syncInFlight.compareAndSet(false, true)) {
            syncPending.set(true)
            return
        }
        ipcExecutor.execute {
            var currentReason = reason
            while (true) {
                // 本轮只兑现轮次开始前排队的回调；拉取期间新到的请求
                // 必须等下一轮快照，不能拿本轮旧结果冒充已同步。
                val callbacksThisRound = mutableListOf<(Boolean) -> Unit>()
                while (true) {
                    callbacksThisRound.add(pendingSyncCallbacks.poll() ?: break)
                }
                val startedAtMs = SystemClock.elapsedRealtime()
                val synced = syncStateFromServiceBlocking(service)
                Log.i(
                    TAG,
                    "IPC returned: reason=$currentReason synced=$synced " +
                        "elapsedMs=${SystemClock.elapsedRealtime() - startedAtMs}"
                )
                callbacksThisRound.forEach { cb ->
                    runCatching { cb(synced) }
                        .onFailure { Log.e(TAG, "State sync callback failed", it) }
                }
                if (!syncPending.getAndSet(false) && pendingSyncCallbacks.isEmpty()) break
                currentReason = "coalesced"
            }
            syncInFlight.set(false)
            // 释放与 pending 置位竞态：释放后若已有 pending 且无人接手，补一轮。
            if (syncPending.getAndSet(false)) {
                requestStateSync("coalesced-after-release")
            }
        }
    }

    private fun syncStoppedStateAfterDisconnect() {
        val stopState = resolveDisconnectedStopState(
            storedLastError = VpnStateStore.getLastError(),
            storedManuallyStopped = VpnStateStore.isManuallyStopped()
        )
        updateState(
            st = ServiceState.STOPPED,
            activeLabel = "",
            lastError = stopState.lastError,
            manuallyStopped = stopState.manuallyStopped,
            chainLabel = ""
        )
        markReadinessStopped("service_disconnected_stopped")
    }

    internal fun resolveLocalStateSnapshot(
        persisted: VpnStateStore.RuntimeStateSnapshot,
        state: ServiceState,
        clearTransientState: Boolean = false
    ): VpnStateStore.RuntimeStateSnapshot {
        val resolved = persisted.copy(
            stateOrdinal = state.ordinal,
            activeLabel = if (clearTransientState) "" else persisted.activeLabel,
            chainLabel = if (clearTransientState) "" else persisted.chainLabel,
            lastError = if (clearTransientState) "" else persisted.lastError
        )
        return if (resolved == persisted) persisted else resolved.copy(generation = 0L)
    }

    private val deathRecipient = object : IBinder.DeathRecipient {
        override fun binderDied() {
            Log.w(TAG, "Binder died, delegating to backoff reconnect")
            service = null
            callbackRegistered = false
            bound = false
            stopReadinessFreshnessWatchdog()

            bindGeneration.incrementAndGet()
            // MMKV 读取离主线程：binderDied 本就在 binder 线程，
            // 不再 post 回主线程做同步存储读取。
            ipcExecutor.execute {
                val ctx = contextRef?.get()
                if (ctx != null && !SagerConnection_restartingApp) {
                    val systemVpn = hasSystemVpn(ctx)
                    val storedManuallyStopped = VpnStateStore.isManuallyStopped()
                    val storedMode = VpnStateStore.getMode()
                    if (!shouldReconnectAfterServiceLoss(systemVpn, storedManuallyStopped, storedMode)) {
                        syncStoppedStateAfterDisconnect()
                    } else {
                        markReadinessRecovering("binder_died_reconnecting")
                        // 统一走指数退避重连逻辑，避免极端情况下的重连风暴
                        scheduleReconnect()
                    }
                } else {
                    markReadinessUnavailable("binder_died")
                }
            }
        }
    }

    @Volatile
    private var SagerConnection_restartingApp = false

    private fun clearPendingLifecycleRetry() {
        pendingLifecycleRetry?.let { mainHandler.removeCallbacks(it) }
        pendingLifecycleRetry = null
    }

    private fun resetPendingLifecycleRetryState() {
        clearPendingLifecycleRetry()
        pendingLifecycleRetryAttempts = 0
        pendingLifecycleRetryVersion = -1L
    }

    private fun clearPendingReconnect() {
        pendingReconnect?.let { mainHandler.removeCallbacks(it) }
        pendingReconnect = null
    }

    private fun resolvePersistedState(hasVpnTransport: Boolean): ServiceState {
        return resolvePersistedStateFromValues(
            pending = VpnStateStore.getPending(),
            isActive = VpnStateStore.getActive(),
            mode = VpnStateStore.getMode(),
            hasVpnTransport = hasVpnTransport
        )
    }

    @JvmStatic
    internal fun resolvePersistedStateFromValues(
        pending: String,
        isActive: Boolean,
        mode: VpnStateStore.CoreMode,
        hasVpnTransport: Boolean
    ): ServiceState {
        return when {
            pending == "starting" -> ServiceState.STARTING
            pending == "stopping" -> ServiceState.STOPPING
            isActive && hasVpnTransport -> ServiceState.RUNNING
            mode == VpnStateStore.CoreMode.PROXY -> ServiceState.RUNNING
            mode == VpnStateStore.CoreMode.ROOT && isActive -> ServiceState.RUNNING
            else -> ServiceState.STOPPED
        }
    }

    private fun tryNotifyLifecycle(version: Long, pending: Boolean): Boolean {
        val s = service ?: return false
        if (!connectionActive || !bound) return false

        runCatching {
            s.notifyAppLifecycle(pending)
            sentLifecycleVersion = version
            pendingAppLifecycle = null
            resetPendingLifecycleRetryState()
            Log.w(TAG, "notifyAppLifecycle retried: isForeground=$pending")
        }.onFailure {
            Log.w(TAG, "notifyAppLifecycle retry failed", it)
            schedulePendingLifecycleRetry(version)
        }
        return true
    }

    private fun ensureBindIfNeeded() {
        val ctx = contextRef?.get() ?: return
        val needsBind = !connectionActive || !bound || service == null
        if (needsBind) {
            ensureBound(ctx)
        }
    }

    private fun schedulePendingLifecycleRetry(version: Long) {
        clearPendingLifecycleRetry()
        if (pendingLifecycleRetryVersion != version) {
            pendingLifecycleRetryVersion = version
            pendingLifecycleRetryAttempts = 0
        }
        // 电平语义：未送达的前台/后台状态不放弃重试（旧实现约 102s 后
        // 放弃，:bg 永远等不到回前台通知）。退避封顶后低频续重试，
        // 直到送达或被更新版本取代。
        val attempt = pendingLifecycleRetryAttempts
        pendingLifecycleRetryAttempts++
        val delayMs = minOf(RECONNECT_DELAY_MS * (1L shl minOf(attempt, 6)), RECONNECT_BACKOFF_MAX)
        val retryTask = Runnable {
            if (pendingLifecycleVersion != version) return@Runnable
            val pending = pendingAppLifecycle ?: return@Runnable
            lifecycleExecutor.execute {
                if (pendingLifecycleVersion != version) return@execute
                if (tryNotifyLifecycle(version, pending)) return@execute
                ensureBindIfNeeded()
                schedulePendingLifecycleRetry(version)
            }
        }
        pendingLifecycleRetry = retryTask
        mainHandler.postDelayed(retryTask, delayMs)
    }

    private fun rebindAndNotifyLifecycle(context: Context, isForeground: Boolean, version: Long) {
        pendingAppLifecycle = isForeground
        pendingLifecycleVersion = (version) and Long.MAX_VALUE
        sentLifecycleVersion = minOf(sentLifecycleVersion, version - 1)
        if (!connectionActive) {
            rebind(context)
        }
    }

    private fun flushPendingAppLifecycle(tag: String = "pending") {
        // oneway 调用也离主线程，且与同步快照分线程互不阻塞。
        lifecycleExecutor.execute { flushPendingAppLifecycleBlocking(tag) }
    }

    private fun flushPendingAppLifecycleBlocking(tag: String = "pending") {
        val pending = pendingAppLifecycle ?: return
        val version = pendingLifecycleVersion
        if (version <= sentLifecycleVersion) {
            pendingAppLifecycle = null
            return
        }
        val s = service
        if (s == null || !connectionActive || !bound) {
            val ctx = contextRef?.get()
            if (ctx != null) {
                rebindAndNotifyLifecycle(ctx, pending, version)
            }
            schedulePendingLifecycleRetry(version)
            return
        }

        runCatching {
            s.notifyAppLifecycle(pending)
            sentLifecycleVersion = version
            pendingAppLifecycle = null
            resetPendingLifecycleRetryState()
            Log.d(TAG, "notifyAppLifecycle ($tag): isForeground=$pending")
        }.onFailure {
            Log.w(TAG, "Failed to notify $tag app lifecycle", it)
            val ctx = contextRef?.get()
            if (ctx != null) {
                rebindAndNotifyLifecycle(ctx, pending, version)
            }
            schedulePendingLifecycleRetry(version)
        }
    }

    // 显式类型：onServiceConnected 内自引用 conn 解绑，无标注会 recursive type 推断失败。
    private val conn: ServiceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            Log.i(TAG, "Service connected")
            if (!connectionActive) {
                // disconnect 后迟到的绑定回调：立即解绑，不复活旧连接。
                Log.w(TAG, "Service connected after disconnect, unbinding stale connection")
                contextRef?.get()?.let { ctx ->
                    runCatching { ctx.applicationContext.unbindService(conn) }
                }
                return
            }
            bindGeneration.incrementAndGet()
            this@SingBoxRemote.binder = binder
            reconnectAttempts = 0
            clearPendingReconnect()

            runCatching { binder?.linkToDeath(deathRecipient, 0) }

            val s = ISingBoxService.Stub.asInterface(binder)
            service = s
            bound = true
            bindingInProgress = false

            if (s != null && !callbackRegistered) {
                callbackRegistered = true
                lifecycleExecutor.execute {
                    runCatching { s.registerCallback(callback) }
                        .onFailure {
                            callbackRegistered = false
                            Log.w(TAG, "registerCallback failed", it)
                        }
                }
            }

            // 先 flush 生命周期（回前台通知不能等快照），再异步拉快照；
            // 快照失败才 rebind。看门狗不等快照结果先启动。
            flushPendingAppLifecycle()
            startReadinessFreshnessWatchdog()
            requestStateSync("service_connected") { synced ->
                if (!synced) {
                    Log.w(TAG, "Initial service state sync failed, rebinding")
                    contextRef?.get()?.let { rebind(it) }
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Service disconnected")
            unregisterCallback()
            service = null
            bound = false
            bindingInProgress = false
            stopReadinessFreshnessWatchdog()
            clearPendingUrlTestRequests()
            clearPendingLatencyTests()

            val ctx = contextRef?.get()
            val systemVpn = ctx != null && hasSystemVpn(ctx)
            val storedManuallyStopped = VpnStateStore.isManuallyStopped()
            val storedMode = VpnStateStore.getMode()
            if (shouldReconnectAfterServiceLoss(systemVpn, storedManuallyStopped, storedMode)) {
                markReadinessRecovering("service_disconnected_reconnecting")
                Log.i(
                    TAG,
                    "Service disconnected but runtime marker is active, keeping state and reconnecting"
                )
                scheduleReconnect()
            } else {
                syncStoppedStateAfterDisconnect()
            }
        }
    }

    private fun unregisterCallback() {
        val s = service
        val wasRegistered = callbackRegistered
        callbackRegistered = false
        if (s != null && wasRegistered) {
            lifecycleExecutor.execute {
                runCatching { s.unregisterCallback(callback) }
            }
        }
    }

    /** 同步 Binder 快照：只允许在 ipcExecutor 上调用，禁止主线程直调。 */
    private fun syncStateFromServiceBlocking(s: ISingBoxService?): Boolean {
        if (s == null) return false
        val capturedBindGeneration = bindGeneration.get()
        return runCatching {
            val snapshot = s.stateSnapshot.toRuntimeStateSnapshot()
            if (bindGeneration.get() != capturedBindGeneration || service !== s) {
                // 绑定已换代：旧结果丢弃且不算失败，避免误 rebind 新绑定。
                Log.w(TAG, "Discarded snapshot from stale bind generation=$capturedBindGeneration")
                return@runCatching
            }
            val st = ServiceState.values().getOrNull(snapshot.stateOrdinal)
                ?: ServiceState.STOPPED
            if (!applyStateSnapshot(snapshot, fromBoundService = true)) {
                Log.w(TAG, "Ignored stale service snapshot generation=${snapshot.generation}")
                return@runCatching
            }
            Log.i(
                TAG,
                "State synced: $st, generation=${snapshot.generation}, running=${_isRunning.value}"
            )

            when {
                snapshot.readiness.isReady(
                    serviceState = st,
                    mode = VpnStateStore.getMode(),
                    ipcBound = bound,
                    apiLevel = Build.VERSION.SDK_INT,
                    nowElapsedMs = SystemClock.elapsedRealtime()
                ) -> completePendingRecovery(RecoveryResult.AlreadyConnected)
                st == ServiceState.STOPPED -> {
                    if (connectionActive) {
                        failPendingRecovery("Recovery synced STOPPED state from service")
                    }
                }
            }
        }.onFailure {
            Log.e(TAG, "Failed to sync state from service", it)
        }.isSuccess
    }

    @Suppress("DEPRECATION")
    private fun hasSystemVpn(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            cm?.allNetworks?.any { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@any false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            } == true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to check system VPN", e)
            false
        }
    }

    private fun scheduleReconnect() {
        val ctx = contextRef?.get() ?: return

        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            val backoffAttempts = reconnectAttempts - MAX_RECONNECT_ATTEMPTS
            val backoffDelay = minOf(
                RECONNECT_DELAY_MS * (1L shl minOf(backoffAttempts, 6)),
                RECONNECT_BACKOFF_MAX
            )
            Log.w(TAG, "Max reconnect attempts reached, scheduling retry #$reconnectAttempts in ${backoffDelay}ms")
            reconnectAttempts++
            clearPendingReconnect()

            val reconnectTask = Runnable {
                if (canAttemptReconnect()) {
                    Log.i(TAG, "Reconnect backoff attempt #$reconnectAttempts")
                    doBindService(ctx)
                }
            }
            pendingReconnect = reconnectTask
            mainHandler.postDelayed(reconnectTask, backoffDelay)
            return
        }

        reconnectAttempts++
        val delay = RECONNECT_DELAY_MS * reconnectAttempts
        clearPendingReconnect()

        val reconnectTask = Runnable {
            if (canAttemptReconnect()) {
                Log.i(TAG, "Reconnect attempt #$reconnectAttempts")
                doBindService(ctx)
            }
        }
        pendingReconnect = reconnectTask
        mainHandler.postDelayed(reconnectTask, delay)
    }

    private fun canAttemptReconnect(): Boolean {
        if (!connectionActive) return false
        if (bound) return false
        if (bindingInProgress) return false
        return contextRef?.get() != null
    }

    private fun doBindService(context: Context) {
        // bindService 本身离主线程，回调 Handler 也是后台线程；
        // 代际守卫防止 disconnect 后排队的 bind 复活旧连接。
        val capturedBindGeneration = bindGeneration.get()
        bindingInProgress = true
        ipcExecutor.execute {
            if (!connectionActive || bindGeneration.get() != capturedBindGeneration) {
                if (!connectionActive) bindingInProgress = false
                return@execute
            }
            doBindServiceBlocking(context)
        }
    }

    private fun doBindServiceBlocking(context: Context) {
        val intent = Intent(context, SingBoxIpcService::class.java)
        runCatching {
            context.applicationContext.bindService(
                intent,
                Context.BIND_AUTO_CREATE,
                bindExecutor,
                conn
            )
        }.onSuccess { boundSuccessfully ->
            if (!boundSuccessfully) {
                Log.w(TAG, "bindService returned false, scheduling reconnect")
                bindingInProgress = false
                bound = false
                service = null
                binder = null
                failPendingRecovery("bindService returned false")
                scheduleReconnect()
            } else {
                bindingInProgress = true
            }
        }.onFailure {
            Log.e(TAG, "Failed to bind service", it)
            bindingInProgress = false
            bound = false
            service = null
            binder = null
            failPendingRecovery("Failed to bind service", it)
            scheduleReconnect()
        }
    }

    fun connect(context: Context) {
        if (connectionActive) {
            Log.d(TAG, "connect: already active, skip")
            return
        }
        connectionActive = true
        contextRef = WeakReference(context.applicationContext)
        reconnectAttempts = 0
        clearPendingReconnect()
        doBindService(context)
    }

    fun disconnect(context: Context) {
        bindGeneration.incrementAndGet()
        unregisterCallback()
        resetPendingLifecycleRetryState()
        clearPendingReconnect()
        if (connectionActive) {
            runCatching { context.applicationContext.unbindService(conn) }
        }
        connectionActive = false
        runCatching { binder?.unlinkToDeath(deathRecipient, 0) }
        binder = null
        service = null
        bound = false
        bindingInProgress = false
    }

    fun ensureBound(context: Context) {
        contextRef = WeakReference(context.applicationContext)

        val currentService = service
        val servicePresent = currentService != null
        // 不在调用线程探活：已绑定先按存活处理，异步快照失败再 rebind。
        // 旧实现已绑定时连做两次同步快照（探活+同步），主线程全程阻塞。
        val serviceAlive = connectionActive && bound && servicePresent

        when (resolveSingBoxEnsureBoundAction(
            connectionActive = connectionActive,
            bound = bound,
            servicePresent = servicePresent,
            serviceAlive = serviceAlive,
            bindingInProgress = bindingInProgress
        )) {
            EnsureBoundAction.NONE -> {
                requestStateSync("ensure_bound") { synced ->
                    if (!synced) {
                        Log.w(TAG, "ensureBound: live service state sync failed, rebinding")
                        rebind(context)
                    }
                }
                return
            }
            EnsureBoundAction.CONNECT -> connect(context)
            EnsureBoundAction.WAIT_FOR_BIND -> Log.d(TAG, "ensureBound: binding already in progress")
            EnsureBoundAction.REBIND -> {
                disconnect(context)
                connect(context)
            }
        }
    }

    /**
     * 异步版：立即返回是否已绑定/连接中，快照在 IPC 线程同步。
     * 需要等同步结果再决策的调用方用 [queryAndSyncStateAwait]。
     */
    fun queryAndSyncState(context: Context): Boolean {
        contextRef = WeakReference(context.applicationContext)
        reconnectAttempts = 0
        if (connectionActive && bound && service != null) {
            requestStateSync("query_and_sync") { synced ->
                if (!synced) {
                    Log.w(TAG, "queryAndSyncState: sync failed, rebinding")
                    rebind(context)
                }
            }
            return true
        }
        ipcExecutor.execute { queryPersistedStateAndConnect(context) }
        return connectionActive
    }

    /** 等异步快照真正回来（超时按未同步处理），供自动连接等决策点使用。 */
    suspend fun queryAndSyncStateAwait(context: Context, timeoutMs: Long = 3_000L): Boolean {
        contextRef = WeakReference(context.applicationContext)
        reconnectAttempts = 0
        if (connectionActive && bound && service != null) {
            val deferred = CompletableDeferred<Boolean>()
            requestStateSync("query_and_sync_await") { synced ->
                if (!synced) rebind(context)
                deferred.complete(synced)
            }
            return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
        }
        val deferred = CompletableDeferred<Boolean>()
        ipcExecutor.execute {
            deferred.complete(runCatching { queryPersistedStateAndConnect(context) }.getOrDefault(false))
        }
        return withTimeoutOrNull(timeoutMs) { deferred.await() } ?: false
    }

    /** MMKV 持久态读取 + 连接决策，只在 IPC 线程跑。 */
    private fun queryPersistedStateAndConnect(context: Context): Boolean {
        val ctx = contextRef?.get() ?: context.applicationContext
        val hasVpn = hasSystemVpn(ctx)
        val persistedState = resolvePersistedState(hasVpn)

        if (persistedState != ServiceState.STOPPED && !connectionActive) {
            Log.i(TAG, "queryAndSyncState: persisted state=$persistedState, connecting")
            connect(ctx)
            if (_state.value != persistedState) {
                applyStateSnapshot(
                    resolveLocalStateSnapshot(VpnStateStore.getRuntimeStateSnapshot(), persistedState)
                )
            }
            return true
        }

        if (persistedState == ServiceState.STOPPED && _state.value != ServiceState.STOPPED) {
            Log.i(TAG, "queryAndSyncState: persisted state is STOPPED, correcting")
            applyStateSnapshot(
                resolveLocalStateSnapshot(
                    persisted = VpnStateStore.getRuntimeStateSnapshot(),
                    state = ServiceState.STOPPED,
                    clearTransientState = true
                )
            )
        }

        if (!connectionActive) {
            connect(ctx)
        }
        return connectionActive
    }

    fun rebind(context: Context) {
        Log.i(TAG, "rebind: forcing disconnect -> connect cycle")
        contextRef = WeakReference(context.applicationContext)
        reconnectAttempts = 0

        disconnect(context)
        connect(context)

        syncStateFromStoreAsync()
    }

    fun instantRecovery(
        context: Context,
        callback: ((RecoveryResult) -> Unit)?
    ): RecoveryResult {
        syncStateFromStoreAsync()
        Log.i(TAG, "instantRecovery: Phase 1 queued, state=${_state.value}")

        contextRef = WeakReference(context.applicationContext)

        if (!connectionActive) {
            val recovering = startPendingRecovery(callback, System.currentTimeMillis())
            callback?.invoke(recovering)
            Log.i(TAG, "instantRecovery: IPC not active, connecting (not rebinding)")
            connect(context)
            return recovering
        }

        if (!bound || service == null) {
            val recovering = startPendingRecovery(callback, System.currentTimeMillis())
            callback?.invoke(recovering)
            Log.i(TAG, "instantRecovery: connection in progress, skip rebind")
            return recovering
        }

        val recovering = startPendingRecovery(callback, System.currentTimeMillis())
        callback?.invoke(recovering)
        requestStateSync("instant_recovery") { ok ->
            if (ok) {
                Log.i(TAG, "instantRecovery: Phase 2 AIDL verify ok")
            } else {
                Log.w(TAG, "instantRecovery: AIDL verify failed, rebinding")
                rebind(context)
            }
        }

        return recovering
    }

    fun isBound(): Boolean = connectionActive && bound && service != null

    fun unbind(context: Context) {
        disconnect(context)
    }

    fun notifyAppLifecycle(isForeground: Boolean) {
        val version = pendingLifecycleVersion + 1
        pendingLifecycleVersion = (version) and Long.MAX_VALUE
        pendingAppLifecycle = isForeground
        resetPendingLifecycleRetryState()

        val s = service
        if (s != null && connectionActive && bound) {
            flushPendingAppLifecycle(tag = "immediate")
            return
        }

        val ctx = contextRef?.get()
        if (ctx != null) {
            rebindAndNotifyLifecycle(ctx, isForeground, version)
        }
        schedulePendingLifecycleRetry(version)
        Log.d(TAG, "notifyAppLifecycle: queued version=$version isForeground=$isForeground")
    }

    object HotReloadResult {
        const val SUCCESS = 0
        const val VPN_NOT_RUNNING = 1
        const val KERNEL_ERROR = 2
        const val UNKNOWN_ERROR = 3
        const val IPC_ERROR = 4
    }

    /**
     * 把批量临时实例测速委托给 :bg 进程执行，结果经 [onResult] 逐个回传。
     *
     * @return true 表示服务进程已执行且至少回传一条结果（中途断连/回执超时但已有
     *   部分结果时同样算已执行，避免本地重复整批测速）；false 表示未真正执行——
     *   未绑定/发送失败，或 finished 回执到达但零结果（服务进程未执行）、回执超时
     *   且零结果、断连且零结果——调用方应回退本地执行。
     */
    suspend fun testOutboundsLatencyInService(
        outbounds: List<Outbound>,
        allOutbounds: List<Outbound>,
        dnsConfig: DnsConfig?,
        methodOverride: LatencyTestMethod?,
        onResult: (tag: String, latency: Long) -> Unit
    ): Boolean {
        return runLatencyTestInService(
            LatencyTestRequest(
                single = false,
                outbounds = outbounds,
                allOutbounds = allOutbounds,
                dnsConfig = dnsConfig,
                methodOverride = methodOverride?.name
            ),
            onResult
        )
    }

    /**
     * 单节点版的服务进程测速委托。
     *
     * @return 节点延迟；null 表示未送达/未真正执行，调用方应回退本地执行。
     */
    suspend fun testOutboundLatencyInService(
        outbound: Outbound,
        allOutbounds: List<Outbound>,
        dnsConfig: DnsConfig?,
        methodOverride: LatencyTestMethod? = null
    ): Long? {
        var result: Long? = null
        val handled = runLatencyTestInService(
            LatencyTestRequest(
                single = true,
                outbounds = listOf(outbound),
                allOutbounds = allOutbounds,
                dnsConfig = dnsConfig,
                methodOverride = methodOverride?.name
            )
        ) { _, latency -> result = latency }
        return if (handled) result ?: -1L else null
    }

    private suspend fun runLatencyTestInService(
        request: LatencyTestRequest,
        onResult: (tag: String, latency: Long) -> Unit
    ): Boolean {
        val s = service ?: return false
        if (!connectionActive || !bound) return false

        val requestId = latencyTestRequestId.incrementAndGet()
        val pending = PendingLatencyTest(onResult)
        pendingLatencyTests[requestId] = pending

        try {
            s.requestLatencyTest(requestId, latencyTestGson.toJson(request))
        } catch (e: Exception) {
            // 含载荷过大（TransactionTooLargeException）等发送失败：未送达，回退本地。
            Log.w(TAG, "latency test IPC dispatch failed: requestId=$requestId", e)
            pendingLatencyTests.remove(requestId)
            return false
        }

        // 已送达：等完成回执。只有真正收到至少一条结果才算已执行：finished 到达
        // 但零结果（服务进程未真正执行，vc37 空单缺陷）、回执超时且零结果、断连且
        // 零结果，一律按未送达返回，让调用方回退本地执行；断连/超时但已有部分
        // 结果时保留已执行语义，避免本地重复整批测速。
        val completed = withTimeoutOrNull(LATENCY_TEST_REMOTE_TIMEOUT_MS) {
            pending.finished.await()
        }
        return when {
            completed == null -> {
                Log.w(
                    TAG,
                    "latency test IPC timed out: requestId=$requestId, " +
                        "deliveredAny=${pending.deliveredAny}"
                )
                pendingLatencyTests.remove(requestId)
                pending.deliveredAny
            }
            completed == false -> {
                if (!pending.deliveredAny) {
                    Log.w(TAG, "latency test IPC disconnected with no results: requestId=$requestId")
                }
                pending.deliveredAny
            }
            pending.deliveredAny -> true
            else -> {
                Log.w(
                    TAG,
                    "latency test IPC finished with zero results, treating as not delivered: " +
                        "requestId=$requestId"
                )
                false
            }
        }
    }

    fun hotReloadConfig(configContent: String): Int {
        // 同步 Binder 且有返回值，无法异步化：调用方必须在 IO 线程
        // （DashboardViewModel 已 withContext(IO)）。主线程调用只记警告。
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Log.w(TAG, "hotReloadConfig called on main thread; caller must use IO dispatcher")
        }
        val s = service
        if (s == null || !connectionActive || !bound) {
            Log.w(TAG, "hotReloadConfig: service not connected")
            return HotReloadResult.IPC_ERROR
        }

        return runCatching {
            val result = s.hotReloadConfig(configContent)
            Log.i(TAG, "hotReloadConfig: result=$result")
            result
        }.getOrElse { e ->
            Log.e(TAG, "hotReloadConfig: IPC failed", e)
            HotReloadResult.IPC_ERROR
        }
    }
}
