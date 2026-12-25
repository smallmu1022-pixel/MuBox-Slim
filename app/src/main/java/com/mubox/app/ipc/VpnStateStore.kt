package com.mubox.app.ipc

import android.os.SystemClock
import android.system.ErrnoException
import android.system.OsConstants
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.mubox.app.service.ServiceState
import com.mubox.app.model.VpnAppMode
import com.tencent.mmkv.MMKV
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal class CrossProcessRuntimeStateLock(private val lockFile: File) {
    private val processLock = ReentrantLock()

    fun <T> withLock(block: () -> T): T {
        processLock.lock()
        try {
            return withFileLock(block)
        } finally {
            processLock.unlock()
        }
    }

    /**
     * 带超时的跨进程锁：超时返回 null 且不执行 block。
     * channel.lock() 无超时等待是长后台回前台假死的来源之一，
     * 调用方超时后应转异步落盘，不能在主/binder 线程死等。
     */
    fun <T> tryWithLock(timeoutMs: Long, block: () -> T): T? {
        val deadlineMs = SystemClock.elapsedRealtime() + timeoutMs
        if (!processLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return null
        try {
            lockFile.parentFile?.let { directory ->
                check(directory.exists() || directory.mkdirs()) {
                    "无法创建 VPN 状态锁目录: ${directory.absolutePath}"
                }
            }
            RandomAccessFile(lockFile, "rw").use { lockAccess ->
                while (true) {
                    val fileLock = try {
                        lockAccess.channel.tryLock()
                    } catch (e: OverlappingFileLockException) {
                        null
                    }
                    if (fileLock != null) {
                        return fileLock.use { block() }
                    }
                    if (SystemClock.elapsedRealtime() >= deadlineMs) return null
                    Thread.sleep(10L)
                }
            }
        } finally {
            processLock.unlock()
        }
    }

    private fun <T> withFileLock(block: () -> T): T {
        lockFile.parentFile?.let { directory ->
            check(directory.exists() || directory.mkdirs()) {
                "无法创建 VPN 状态锁目录: ${directory.absolutePath}"
            }
        }
        return RandomAccessFile(lockFile, "rw").use { lockAccess ->
            lockAccess.channel.lock().use { block() }
        }
    }
}

internal fun isFileDescriptorExhaustion(
    error: Throwable,
    errnoOf: (Throwable) -> Int? = { cause -> (cause as? ErrnoException)?.errno }
): Boolean {
    var cause: Throwable? = error
    repeat(MAX_RESOURCE_ERROR_CAUSE_DEPTH) {
        val current = cause ?: return false
        if (errnoOf(current) == OsConstants.EMFILE) return true
        cause = current.cause
    }
    return false
}

private const val MAX_RESOURCE_ERROR_CAUSE_DEPTH = 16

/**
 *
 * MMKV 浼樺娍:
 *
 */
@Suppress("TooManyFunctions", "LargeClass")
object VpnStateStore {
    private const val TAG = "VpnStateStore"
    private const val MMKV_ID = "vpn_state"

    private const val KEY_VPN_ACTIVE = "vpn_active"
    private const val KEY_VPN_PENDING = "vpn_pending"
    private const val KEY_VPN_ACTIVE_LABEL = "vpn_active_label"
    private const val KEY_SELECTED_NODE_LABEL = "selected_node_label"
    private const val KEY_SELECTED_PROFILE_ID = "selected_profile_id"
    private const val KEY_SELECTED_NODE_ID = "selected_node_id"
    private const val KEY_VPN_LAST_ERROR = "vpn_last_error"
    private const val KEY_VPN_MANUALLY_STOPPED = "vpn_manually_stopped"
    // VPN 接通时刻（SystemClock.elapsedRealtime()，自开机单调时钟）。
    // 存在 MMKV（多进程）中：主进程被杀、:bg 仍连着时，新进程可读回原锚点；
    // 仅 VPN 真断开才清零。<= 0 表示无有效锚点。
    private const val KEY_VPN_CONNECTED_SINCE_ELAPSED_MS = "vpn_connected_since_elapsed_ms"
    private const val KEY_RUNTIME_STATE_SNAPSHOT = "runtime_state_snapshot"
    private const val SNAPSHOT_JSON_GENERATION = "generation"
    private const val SNAPSHOT_JSON_STATE_ORDINAL = "stateOrdinal"
    private const val SNAPSHOT_JSON_ACTIVE_LABEL = "activeLabel"
    private const val SNAPSHOT_JSON_CHAIN_LABEL = "chainLabel"
    private const val SNAPSHOT_JSON_LAST_ERROR = "lastError"
    private const val SNAPSHOT_JSON_MANUALLY_STOPPED = "manuallyStopped"
    private const val SNAPSHOT_JSON_READINESS = "readiness"
    private const val KEY_CORE_MODE = "core_mode"
    private const val KEY_STOP_OWNER_MODE = "stop_owner_mode"
    private const val KEY_LAST_APP_MODE = "last_app_mode"
    private const val KEY_LAST_ALLOWLIST_HASH = "last_allowlist_hash"
    private const val KEY_LAST_BLOCKLIST_HASH = "last_blocklist_hash"
    private const val KEY_APPLIED_PER_APP_POLICY = "applied_per_app_policy"
    private const val KEY_LAST_TUN_SETTINGS_HASH = "last_tun_settings_hash"
    private const val KEY_LAST_ROUTING_MODE = "last_routing_mode"

    // Sender-side throttle for ACTION_PREPARE_RESTART to reduce repeated network oscillations.
    private const val KEY_LAST_PREPARE_RESTART_AT_MS = "last_prepare_restart_at_ms"

    // Cross-process mutex for recovery issuers (sticky / keepalive / cold-start recovery).
    private const val KEY_LAST_RECOVERY_ISSUED_AT_MS = "last_recovery_issued_at_ms"
    private const val KEY_LAST_RECOVERY_CLAIM_TOKEN = "last_recovery_claim_token"
    private val recoveryClaimLock = Any()
    private const val KEY_RESOURCE_RECOVERY_WINDOW_START_AT_MS = "resource_recovery_window_start_at_ms"
    private const val KEY_RESOURCE_CORE_RESTART_COUNT = "resource_core_restart_count"
    private const val KEY_RESOURCE_PROCESS_RECLAIM_COUNT = "resource_process_reclaim_count"
    internal const val RESOURCE_RECOVERY_WINDOW_MS = 60 * 60_000L
    internal const val RESOURCE_CORE_RESTART_LIMIT = 1
    internal const val RESOURCE_PROCESS_RECLAIM_LIMIT = 1
    private const val KEY_TRAFFIC_CLEAR_TIMESTAMP = "traffic_clear_timestamp"
    private const val KEY_LOG_CLEAR_GENERATION = "log_clear_generation"
    private const val KEY_LAST_MANUAL_STOP_AT_MS = "last_manual_stop_at_ms"
    private const val KEY_LAST_AUTO_FAILOVER_AT_MS = "last_auto_failover_at_ms"
    private const val KEY_AUTO_FAILOVER_WINDOW_START_AT_MS = "auto_failover_window_start_at_ms"
    private const val KEY_AUTO_FAILOVER_COUNT_IN_WINDOW = "auto_failover_count_in_window"
    private const val KEY_AUTO_FAILOVER_QUARANTINED_TAGS = "auto_failover_quarantined_tags"
    private const val KEY_LAST_AUTO_FAILOVER_NODE_TAG = "last_auto_failover_node_tag"
    // 出口 IP 显示缓存：ip + 节点键 + 连接锚点三者绑定存。
    // 主进程被杀重建时同节点同锚点可立即显示，后台重拉核对；
    // 换节点/真断开重连时键或锚点变化，缓存自动失效（判定见
    // ForegroundRecoveryPolicy.isExitIpCacheUsable），不冒充旧出口。
    private const val KEY_EXIT_IP_CACHE_IP = "exit_ip_cache_ip"
    private const val KEY_EXIT_IP_CACHE_NODE_KEY = "exit_ip_cache_node_key"
    private const val KEY_EXIT_IP_CACHE_ANCHOR_MS = "exit_ip_cache_anchor_ms"
    // 缓存拉取时刻（elapsedRealtime）：15s 新鲜窗口内主界面直接
    // 共用探针/上次拉取结果，不再重复冷拨号（debug-613 三份
    // 并发 api.ip.sb 的修复）。旧版本缓存无此键读回 0 = 不新鲜，
    // 只影响跳过拉取的判定，缓存显示本身仍按节点+锚点可用。
    private const val KEY_EXIT_IP_CACHE_FETCHED_AT_MS = "exit_ip_cache_fetched_at_ms"
    // :bg 回前台探针在飞标记（启动时刻+节点键+锚点）：主界面
    // 回前台补拉时若同键探针正在飞，有界等待其共享缓存落盘，
    // 不与探针各拨一份。探针结束（成败）即清；进程死了标记
    // 靠启动时刻过期（等待上限 4s）自愈，不会无限等。
    private const val KEY_EXIT_IP_PROBE_STARTED_AT_MS = "exit_ip_probe_started_at_ms"
    private const val KEY_EXIT_IP_PROBE_NODE_KEY = "exit_ip_probe_node_key"
    private const val KEY_EXIT_IP_PROBE_ANCHOR_MS = "exit_ip_probe_anchor_ms"
    // 主界面在飞标记（同上三元组）：主界面先拨时 :bg 探针等其
    // 共享缓存，不再第二份拨号。先后定序见
    // ForegroundRecoveryPolicy.shouldYieldToOtherExitIpFetch。
    private const val KEY_EXIT_IP_MAIN_STARTED_AT_MS = "exit_ip_main_started_at_ms"
    private const val KEY_EXIT_IP_MAIN_NODE_KEY = "exit_ip_main_node_key"
    private const val KEY_EXIT_IP_MAIN_ANCHOR_MS = "exit_ip_main_anchor_ms"
    enum class CoreMode {
        NONE,
        VPN,
        PROXY,
        ROOT
    }

    enum class ResourceRecoveryAction {
        CORE_RESTART,
        PROCESS_RECLAIM
    }

    internal data class ResourceRecoveryBudgetState(
        val windowStartAtMs: Long = 0L,
        val coreRestartCount: Int = 0,
        val processReclaimCount: Int = 0
    )

    internal data class ResourceRecoveryBudgetResult(
        val state: ResourceRecoveryBudgetState,
        val consumed: Boolean
    )

    data class AppliedPerAppPolicySnapshot(
        @field:SerializedName("revision")
        val revision: Long = 0L,
        @field:SerializedName("mode")
        val mode: String = "",
        @field:SerializedName("digest")
        val digest: String = "",
        @field:SerializedName("capturedCount")
        val capturedCount: Int = 0,
        @field:SerializedName("excludedCount")
        val excludedCount: Int = 0,
        @field:SerializedName("appliedAtElapsedMs")
        val appliedAtElapsedMs: Long = 0L,
        @field:SerializedName("serviceInstanceId")
        val serviceInstanceId: String = "",
        @field:SerializedName("runtimeGeneration")
        val runtimeGeneration: Long = 0L,
        @field:SerializedName("requestId")
        val requestId: String = "",
        @field:SerializedName("configDigest")
        val configDigest: String = "",
        @field:SerializedName("appRoutingDigest")
        val appRoutingDigest: String = "",
        @field:SerializedName("sidecarFileSha256")
        val sidecarFileSha256: String = "",
        @field:SerializedName("staticPlanSha256")
        val staticPlanSha256: String = "",
        @field:SerializedName("rootRoutingAppSha256")
        val rootRoutingAppSha256: String = "",
        @field:SerializedName("resolvedPlanSha256")
        val resolvedPlanSha256: String = "",
        @field:SerializedName("rootRuntimeSessionId")
        val rootRuntimeSessionId: String = ""
    )

    internal data class RuntimeStateSnapshot(
        @field:SerializedName(SNAPSHOT_JSON_GENERATION)
        val generation: Long = 0L,
        @field:SerializedName(SNAPSHOT_JSON_STATE_ORDINAL)
        val stateOrdinal: Int = ServiceState.STOPPED.ordinal,
        @field:SerializedName(SNAPSHOT_JSON_ACTIVE_LABEL)
        val activeLabel: String = "",
        @field:SerializedName(SNAPSHOT_JSON_LAST_ERROR)
        val lastError: String = "",
        @field:SerializedName(SNAPSHOT_JSON_MANUALLY_STOPPED)
        val manuallyStopped: Boolean = false,
        @field:SerializedName(SNAPSHOT_JSON_READINESS)
        val readiness: DataPlaneReadinessSnapshot = DataPlaneReadinessSnapshot.stopped(),
        @field:SerializedName(SNAPSHOT_JSON_CHAIN_LABEL)
        val chainLabel: String = ""
    )

    private val mmkv: MMKV by lazy {
        MMKV.mmkvWithID(MMKV_ID, MMKV.MULTI_PROCESS_MODE)
    }

    private val gson by lazy { Gson() }

    private val runtimeStateFileLock by lazy {
        CrossProcessRuntimeStateLock(
            File(MMKV.getRootDir(), "$MMKV_ID.runtime_state.lock")
        )
    }

    private const val RUNTIME_STATE_LOCK_TIMEOUT_MS = 300L

    // 快照解析缓存：raw 未变不重复 Gson 解析（主线程多次读状态时）。
    @Volatile
    private var cachedSnapshotRaw: String? = null

    @Volatile
    private var cachedSnapshot: RuntimeStateSnapshot? = null

    // 锁超时后的异步落盘线程：不在调用线程死等跨进程锁。
    private val persistExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "VpnStateStore-IO").apply { isDaemon = true }
    }

    private fun updateSnapshotCache(raw: String?, snapshot: RuntimeStateSnapshot) {
        cachedSnapshotRaw = raw
        cachedSnapshot = snapshot
    }

    private fun scheduleAsyncPersist(snapshot: RuntimeStateSnapshot) {
        persistExecutor.execute {
            runCatching {
                runtimeStateFileLock.withLock {
                    val current = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
                    if (current.generation <= snapshot.generation) {
                        persistRuntimeStateSnapshot(snapshot, previous = current)
                    }
                }
            }.onFailure { error ->
                Log.e(TAG, "Async persist runtime state failed generation=${snapshot.generation}", error)
            }
        }
    }

    fun getActive(): Boolean {
        val snapshot = readRuntimeStateSnapshot()
        return snapshot?.stateOrdinal == ServiceState.RUNNING.ordinal ||
            (snapshot == null && mmkv.decodeBool(KEY_VPN_ACTIVE, false))
    }

    fun setActive(active: Boolean) {
        updateRuntimeStateSnapshot(
            state = if (active) ServiceState.RUNNING else ServiceState.STOPPED
        )
    }

    /**
     * VPN 接通时刻锚点（elapsedRealtime）。主界面已连接时长 = now - 该值，
     * 每秒只渲染，不由 UI 持有：切后台、界面重组、主进程被杀重建都不会归零；
     * 进程被杀后若 VPN 还连着，新进程读回同一锚点继续计时。
     */
    fun getConnectedSinceElapsedMs(): Long =
        mmkv.decodeLong(KEY_VPN_CONNECTED_SINCE_ELAPSED_MS, 0L)

    fun setConnectedSinceElapsedMs(value: Long) {
        mmkv.encode(KEY_VPN_CONNECTED_SINCE_ELAPSED_MS, value)
    }

    fun clearConnectedSinceElapsedMs() {
        mmkv.encode(KEY_VPN_CONNECTED_SINCE_ELAPSED_MS, 0L)
    }

    data class ExitIpCache(
        val ip: String,
        val nodeKey: String,
        val anchorMs: Long,
        val fetchedAtMs: Long = 0L
    )

    fun getExitIpCache(): ExitIpCache? {
        val ip = mmkv.decodeString(KEY_EXIT_IP_CACHE_IP, "") ?: ""
        if (ip.isBlank()) return null
        return ExitIpCache(
            ip = ip,
            nodeKey = mmkv.decodeString(KEY_EXIT_IP_CACHE_NODE_KEY, "") ?: "",
            anchorMs = mmkv.decodeLong(KEY_EXIT_IP_CACHE_ANCHOR_MS, 0L),
            fetchedAtMs = mmkv.decodeLong(KEY_EXIT_IP_CACHE_FETCHED_AT_MS, 0L)
        )
    }

    fun setExitIpCache(
        ip: String,
        nodeKey: String,
        anchorMs: Long,
        fetchedAtMs: Long = SystemClock.elapsedRealtime()
    ) {
        if (ip.isBlank() || nodeKey.isBlank() || anchorMs <= 0L) return
        mmkv.encode(KEY_EXIT_IP_CACHE_IP, ip)
        mmkv.encode(KEY_EXIT_IP_CACHE_NODE_KEY, nodeKey)
        mmkv.encode(KEY_EXIT_IP_CACHE_ANCHOR_MS, anchorMs)
        mmkv.encode(KEY_EXIT_IP_CACHE_FETCHED_AT_MS, fetchedAtMs)
    }

    fun clearExitIpCache() {
        mmkv.encode(KEY_EXIT_IP_CACHE_IP, "")
        mmkv.encode(KEY_EXIT_IP_CACHE_NODE_KEY, "")
        mmkv.encode(KEY_EXIT_IP_CACHE_ANCHOR_MS, 0L)
        mmkv.encode(KEY_EXIT_IP_CACHE_FETCHED_AT_MS, 0L)
    }

    data class ExitIpProbeMarker(
        val startedAtMs: Long,
        val nodeKey: String,
        val anchorMs: Long
    )

    /** :bg 探针开始拨号前落标记，主界面据此等待共享结果。 */
    fun markExitIpProbeStarted(nodeKey: String, anchorMs: Long, startedAtMs: Long) {
        if (nodeKey.isBlank() || anchorMs <= 0L || startedAtMs <= 0L) return
        mmkv.encode(KEY_EXIT_IP_PROBE_NODE_KEY, nodeKey)
        mmkv.encode(KEY_EXIT_IP_PROBE_ANCHOR_MS, anchorMs)
        // 启动时刻最后写：主界面读到非零时刻时键已齐全。
        mmkv.encode(KEY_EXIT_IP_PROBE_STARTED_AT_MS, startedAtMs)
    }

    fun getExitIpProbeMarker(): ExitIpProbeMarker? {
        val startedAtMs = mmkv.decodeLong(KEY_EXIT_IP_PROBE_STARTED_AT_MS, 0L)
        if (startedAtMs <= 0L) return null
        return ExitIpProbeMarker(
            startedAtMs = startedAtMs,
            nodeKey = mmkv.decodeString(KEY_EXIT_IP_PROBE_NODE_KEY, "") ?: "",
            anchorMs = mmkv.decodeLong(KEY_EXIT_IP_PROBE_ANCHOR_MS, 0L)
        )
    }

    /** 只清自己那一发标记，不误删更新一发探针的标记。 */
    fun clearExitIpProbeMarker(startedAtMs: Long) {
        if (mmkv.decodeLong(KEY_EXIT_IP_PROBE_STARTED_AT_MS, 0L) != startedAtMs) return
        mmkv.encode(KEY_EXIT_IP_PROBE_STARTED_AT_MS, 0L)
        mmkv.encode(KEY_EXIT_IP_PROBE_NODE_KEY, "")
        mmkv.encode(KEY_EXIT_IP_PROBE_ANCHOR_MS, 0L)
    }

    /** 主界面开始拨号前落标记，:bg 探针据此等待共享结果。 */
    fun markExitIpMainFetchStarted(nodeKey: String, anchorMs: Long, startedAtMs: Long) {
        if (nodeKey.isBlank() || anchorMs <= 0L || startedAtMs <= 0L) return
        mmkv.encode(KEY_EXIT_IP_MAIN_NODE_KEY, nodeKey)
        mmkv.encode(KEY_EXIT_IP_MAIN_ANCHOR_MS, anchorMs)
        mmkv.encode(KEY_EXIT_IP_MAIN_STARTED_AT_MS, startedAtMs)
    }

    fun getExitIpMainFetchMarker(): ExitIpProbeMarker? {
        val startedAtMs = mmkv.decodeLong(KEY_EXIT_IP_MAIN_STARTED_AT_MS, 0L)
        if (startedAtMs <= 0L) return null
        return ExitIpProbeMarker(
            startedAtMs = startedAtMs,
            nodeKey = mmkv.decodeString(KEY_EXIT_IP_MAIN_NODE_KEY, "") ?: "",
            anchorMs = mmkv.decodeLong(KEY_EXIT_IP_MAIN_ANCHOR_MS, 0L)
        )
    }

    fun clearExitIpMainFetchMarker(startedAtMs: Long) {
        if (mmkv.decodeLong(KEY_EXIT_IP_MAIN_STARTED_AT_MS, 0L) != startedAtMs) return
        mmkv.encode(KEY_EXIT_IP_MAIN_STARTED_AT_MS, 0L)
        mmkv.encode(KEY_EXIT_IP_MAIN_NODE_KEY, "")
        mmkv.encode(KEY_EXIT_IP_MAIN_ANCHOR_MS, 0L)
    }

    fun getPending(): String = mmkv.decodeString(KEY_VPN_PENDING, "") ?: ""

    fun setPending(pending: String?) {
        mmkv.encode(KEY_VPN_PENDING, pending ?: "")
    }

    fun getActiveLabel(): String {
        return readRuntimeStateSnapshot()?.activeLabel
            ?: mmkv.decodeString(KEY_VPN_ACTIVE_LABEL, "").orEmpty()
    }

    fun setActiveLabel(label: String?) {
        updateRuntimeStateSnapshot(activeLabel = label.orEmpty())
    }

    fun getChainLabel(): String {
        return readRuntimeStateSnapshot()?.chainLabel.orEmpty()
    }

    fun setChainLabel(label: String?) {
        updateRuntimeStateSnapshot(chainLabel = label.orEmpty())
    }

    fun getSelectedNodeLabel(): String = mmkv.decodeString(KEY_SELECTED_NODE_LABEL, "") ?: ""

    fun setSelectedNodeLabel(label: String?) {
        mmkv.encode(KEY_SELECTED_NODE_LABEL, label ?: "")
    }

    fun getSelectedProfileId(): String = mmkv.decodeString(KEY_SELECTED_PROFILE_ID, "") ?: ""

    fun getSelectedNodeId(): String = mmkv.decodeString(KEY_SELECTED_NODE_ID, "") ?: ""

    fun setSelectedNode(profileId: String?, nodeId: String?) {
        mmkv.encode(KEY_SELECTED_PROFILE_ID, profileId ?: "")
        mmkv.encode(KEY_SELECTED_NODE_ID, nodeId ?: "")
    }

    fun getLastError(): String {
        return readRuntimeStateSnapshot()?.lastError
            ?: mmkv.decodeString(KEY_VPN_LAST_ERROR, "").orEmpty()
    }

    fun setLastError(message: String?) {
        updateRuntimeStateSnapshot(lastError = message.orEmpty())
    }

    fun isManuallyStopped(): Boolean {
        return readRuntimeStateSnapshot()?.manuallyStopped
            ?: mmkv.decodeBool(KEY_VPN_MANUALLY_STOPPED, false)
    }

    fun setManuallyStopped(value: Boolean) {
        updateRuntimeStateSnapshot(manuallyStopped = value)
    }

    internal fun getRuntimeStateSnapshot(): RuntimeStateSnapshot {
        return readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
    }

    internal fun updateRuntimeStateSnapshot(
        state: ServiceState? = null,
        activeLabel: String? = null,
        lastError: String? = null,
        manuallyStopped: Boolean? = null,
        readiness: DataPlaneReadinessSnapshot? = null,
        chainLabel: String? = null
    ): RuntimeStateSnapshot {
        return transformRuntimeStateSnapshot { current ->
            current.copy(
                stateOrdinal = state?.ordinal ?: current.stateOrdinal,
                activeLabel = activeLabel ?: current.activeLabel,
                lastError = lastError ?: current.lastError,
                manuallyStopped = manuallyStopped ?: current.manuallyStopped,
                readiness = readiness ?: current.readiness,
                chainLabel = chainLabel ?: current.chainLabel
            )
        }
    }

    private fun transformRuntimeStateSnapshot(
        transform: (RuntimeStateSnapshot) -> RuntimeStateSnapshot
    ): RuntimeStateSnapshot {
        return try {
            runtimeStateFileLock.tryWithLock(RUNTIME_STATE_LOCK_TIMEOUT_MS) {
                transformRuntimeStateSnapshotLocked(transform)
            } ?: run {
                // 锁超时：先更新内存缓存保证本进程读到新值，落盘转 IO 线程。
                val current = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
                val updated = buildNextRuntimeStateSnapshot(current, transform = transform)
                updateSnapshotCache(encodeRuntimeStateSnapshot(updated), updated)
                Log.w(TAG, "Runtime state lock timeout, async persist generation=${updated.generation}")
                scheduleAsyncPersist(updated)
                updated
            }
        } catch (error: Exception) {
            if (!isFileDescriptorExhaustion(error)) throw error
            val current = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
            Log.e(TAG, "FD exhausted while locking runtime state; returning in-memory update", error)
            buildNextRuntimeStateSnapshot(current, transform = transform)
        }
    }

    private fun transformRuntimeStateSnapshotLocked(
        transform: (RuntimeStateSnapshot) -> RuntimeStateSnapshot
    ): RuntimeStateSnapshot {
        val current = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
        val updated = buildNextRuntimeStateSnapshot(current, transform = transform)
        return persistRuntimeStateSnapshot(updated, previous = current)
    }

    internal fun buildNextRuntimeStateSnapshot(
        current: RuntimeStateSnapshot,
        monotonicCandidate: Long = SystemClock.elapsedRealtimeNanos(),
        transform: (RuntimeStateSnapshot) -> RuntimeStateSnapshot
    ): RuntimeStateSnapshot {
        val generation = nextRuntimeGeneration(current.generation, monotonicCandidate)
        return normalizeRuntimeStateSnapshot(
            transform(current).copy(generation = generation)
        ).let { updated ->
            updated.copy(readiness = updated.readiness.copy(generation = generation))
        }
    }

    internal fun persistRuntimeStateSnapshotBestEffort(snapshot: RuntimeStateSnapshot): Boolean {
        return runCatching {
            val persisted = runtimeStateFileLock.tryWithLock(RUNTIME_STATE_LOCK_TIMEOUT_MS) {
                val current = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
                if (current.generation > snapshot.generation) {
                    false
                } else {
                    persistRuntimeStateSnapshot(snapshot, previous = current)
                    true
                }
            }
            if (persisted == null) {
                Log.w(TAG, "Persist runtime state lock timeout, async persist generation=${snapshot.generation}")
                scheduleAsyncPersist(snapshot)
                false
            } else {
                persisted
            }
        }.onFailure { error ->
            Log.e(TAG, "Failed to persist runtime state snapshot generation=${snapshot.generation}", error)
        }.getOrDefault(false)
    }

    private fun persistRuntimeStateSnapshot(
        snapshot: RuntimeStateSnapshot,
        previous: RuntimeStateSnapshot
    ): RuntimeStateSnapshot {
        val encoded = encodeRuntimeStateSnapshot(snapshot)
        mmkv.encode(KEY_RUNTIME_STATE_SNAPSHOT, encoded)
        updateSnapshotCache(encoded, snapshot)
        mmkv.encode(KEY_VPN_ACTIVE, snapshot.stateOrdinal == ServiceState.RUNNING.ordinal)
        mmkv.encode(KEY_VPN_ACTIVE_LABEL, snapshot.activeLabel)
        mmkv.encode(KEY_VPN_LAST_ERROR, snapshot.lastError)
        mmkv.encode(KEY_VPN_MANUALLY_STOPPED, snapshot.manuallyStopped)
        if (snapshot.manuallyStopped && !previous.manuallyStopped) {
            mmkv.encode(KEY_LAST_MANUAL_STOP_AT_MS, System.currentTimeMillis())
        }
        if (shouldResetResourceRecoveryBudget(previous.manuallyStopped, snapshot.manuallyStopped)) {
            resetResourceRecoveryBudgetLocked()
        }
        return snapshot
    }

    private fun readRuntimeStateSnapshot(): RuntimeStateSnapshot? {
        val raw = mmkv.decodeString(KEY_RUNTIME_STATE_SNAPSHOT, null)
        if (raw == null) {
            // 异步落盘尚未写入时，本进程缓存的新快照仍然有效。
            return cachedSnapshot
        }
        if (raw == cachedSnapshotRaw) {
            cachedSnapshot?.let { return it }
        }
        val parsed = decodeRuntimeStateSnapshot(raw)
        val cached = cachedSnapshot
        if (cached != null && (parsed == null || cached.generation > parsed.generation)) {
            // 缓存比落盘新（锁超时异步落盘中）：不回退到旧值。
            return cached
        }
        if (parsed != null) {
            updateSnapshotCache(raw, parsed)
        }
        return parsed
    }

    private fun readLegacyRuntimeStateSnapshot(): RuntimeStateSnapshot {
        val pending = mmkv.decodeString(KEY_VPN_PENDING, "").orEmpty()
        val state = when {
            pending == "starting" -> ServiceState.STARTING
            pending == "stopping" -> ServiceState.STOPPING
            mmkv.decodeBool(KEY_VPN_ACTIVE, false) -> ServiceState.RUNNING
            else -> ServiceState.STOPPED
        }
        return RuntimeStateSnapshot(
            stateOrdinal = state.ordinal,
            activeLabel = mmkv.decodeString(KEY_VPN_ACTIVE_LABEL, "").orEmpty(),
            lastError = mmkv.decodeString(KEY_VPN_LAST_ERROR, "").orEmpty(),
            manuallyStopped = mmkv.decodeBool(KEY_VPN_MANUALLY_STOPPED, false)
        )
    }

    internal fun encodeRuntimeStateSnapshot(snapshot: RuntimeStateSnapshot): String {
        return gson.toJson(snapshot)
    }

    @Suppress("CyclomaticComplexMethod")
    internal fun decodeRuntimeStateSnapshot(raw: String): RuntimeStateSnapshot? {
        if (raw.isBlank()) return null
        return runCatching {
            val json = JsonParser.parseString(raw)
            if (!json.isJsonObject) return@runCatching null
            val snapshot = json.asJsonObject
            val generationValue = snapshot.get(SNAPSHOT_JSON_GENERATION)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asString
                ?.toLongOrNull()
                ?: return@runCatching null
            val stateOrdinalValue = snapshot.get(SNAPSHOT_JSON_STATE_ORDINAL)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }
                ?.asString
                ?.toIntOrNull()
                ?: return@runCatching null
            val activeLabelValue = snapshot.get(SNAPSHOT_JSON_ACTIVE_LABEL)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?: return@runCatching null
            val lastErrorValue = snapshot.get(SNAPSHOT_JSON_LAST_ERROR)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                ?: return@runCatching null
            val manuallyStoppedValue = snapshot.get(SNAPSHOT_JSON_MANUALLY_STOPPED)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
                ?.asBoolean
                ?: return@runCatching null
            // 旧快照无此 key：缺省空串，不能像必填字段那样整份判 null。
            val chainLabelValue = snapshot.get(SNAPSHOT_JSON_CHAIN_LABEL)
                ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString
                .orEmpty()
            val readinessValue = snapshot.get(SNAPSHOT_JSON_READINESS)
                ?.takeIf { it.isJsonObject }
                ?.let { gson.fromJson(it, DataPlaneReadinessSnapshot::class.java) }
                ?: DataPlaneReadinessSnapshot.stopped()
            normalizeRuntimeStateSnapshot(
                RuntimeStateSnapshot(
                    generation = generationValue,
                    stateOrdinal = stateOrdinalValue,
                    activeLabel = activeLabelValue,
                    lastError = lastErrorValue,
                    manuallyStopped = manuallyStoppedValue,
                    readiness = readinessValue,
                    chainLabel = chainLabelValue
                )
            )
        }.onFailure { error ->
            runCatching { Log.w(TAG, "Failed to decode runtime state snapshot", error) }
        }.getOrNull()
    }

    internal fun normalizeRuntimeStateSnapshot(snapshot: RuntimeStateSnapshot): RuntimeStateSnapshot {
        val generation = snapshot.generation.coerceAtLeast(0L)
        val stateOrdinal = ServiceState.values().getOrNull(snapshot.stateOrdinal)?.ordinal
            ?: ServiceState.STOPPED.ordinal
        return snapshot.copy(
            generation = generation,
            stateOrdinal = stateOrdinal,
            activeLabel = snapshot.activeLabel.orEmpty(),
            lastError = snapshot.lastError.orEmpty(),
            // 链式前置只在连接期间有意义：STOPPED 快照一律清零，防旧标签残留到下次启动。
            chainLabel = if (stateOrdinal == ServiceState.STOPPED.ordinal) {
                ""
            } else {
                snapshot.chainLabel.orEmpty()
            },
            readiness = snapshot.readiness.normalized().copy(generation = generation)
        )
    }

    internal fun nextRuntimeGeneration(current: Long, monotonicCandidate: Long): Long {
        val incremented = if (current == Long.MAX_VALUE) Long.MAX_VALUE else current + 1L
        return maxOf(incremented, monotonicCandidate.coerceAtLeast(1L))
    }

    fun getMode(): CoreMode {
        val raw = mmkv.decodeString(KEY_CORE_MODE, CoreMode.NONE.name) ?: CoreMode.NONE.name
        return runCatching { CoreMode.valueOf(raw) }.getOrDefault(CoreMode.NONE)
    }

    fun setMode(mode: CoreMode) {
        mmkv.encode(KEY_CORE_MODE, mode.name)
    }

    fun getStopOwnerMode(): CoreMode? {
        val raw = mmkv.decodeString(KEY_STOP_OWNER_MODE, null).orEmpty()
        if (raw.isBlank()) return null
        return runCatching { CoreMode.valueOf(raw) }
            .getOrNull()
            ?.takeUnless { it == CoreMode.NONE }
    }

    fun setStopOwnerMode(mode: CoreMode) {
        if (mode == CoreMode.NONE) return
        mmkv.encode(KEY_STOP_OWNER_MODE, mode.name)
    }

    fun clearStopOwnerMode() {
        mmkv.removeValueForKey(KEY_STOP_OWNER_MODE)
    }

    fun getLastAppMode(): String = mmkv.decodeString(KEY_LAST_APP_MODE, "") ?: ""

    fun setLastAppMode(mode: String) {
        mmkv.encode(KEY_LAST_APP_MODE, mode)
    }

    fun getLastAllowlistHash(): Int = mmkv.decodeInt(KEY_LAST_ALLOWLIST_HASH, 0)

    fun setLastAllowlistHash(hash: Int) {
        mmkv.encode(KEY_LAST_ALLOWLIST_HASH, hash)
    }

    fun getLastBlocklistHash(): Int = mmkv.decodeInt(KEY_LAST_BLOCKLIST_HASH, 0)

    fun setLastBlocklistHash(hash: Int) {
        mmkv.encode(KEY_LAST_BLOCKLIST_HASH, hash)
    }

    fun savePerAppVpnSettings(appMode: String, allowlist: String?, blocklist: String?) {
        setLastAppMode(appMode)
        setLastAllowlistHash(allowlist?.hashCode() ?: 0)
        setLastBlocklistHash(blocklist?.hashCode() ?: 0)
    }

    fun hasPerAppVpnSettingsChanged(appMode: String, allowlist: String?, blocklist: String?): Boolean {
        val lastMode = getLastAppMode()

        if (lastMode.isEmpty()) {
            Log.d("VpnStateStore", "hasPerAppVpnSettingsChanged: lastMode is empty, returning false")
            return false
        }

        val lastAllowHash = getLastAllowlistHash()
        val lastBlockHash = getLastBlocklistHash()

        val currentAllowHash = allowlist?.hashCode() ?: 0
        val currentBlockHash = blocklist?.hashCode() ?: 0

        val changed = lastMode != appMode || when (appMode) {
            VpnAppMode.ALLOWLIST.name -> lastAllowHash != currentAllowHash
            VpnAppMode.BLOCKLIST.name -> lastBlockHash != currentBlockHash
            else -> false
        }
        Log.d(
            "VpnStateStore",
            "hasPerAppVpnSettingsChanged: lastMode=$lastMode, appMode=$appMode, " +
                "lastAllowHash=$lastAllowHash, currentAllowHash=$currentAllowHash, changed=$changed"
        )
        return changed
    }

    fun saveRoutingMode(mode: String) {
        mmkv.encode(KEY_LAST_ROUTING_MODE, mode)
    }

    fun hasRoutingModeChanged(mode: String): Boolean {
        val lastMode = mmkv.decodeString(KEY_LAST_ROUTING_MODE, "").orEmpty()
        val changed = lastMode.isBlank() || lastMode != mode
        Log.d(TAG, "hasRoutingModeChanged: last=$lastMode, current=$mode, changed=$changed")
        return changed
    }

    fun saveTunSettings(tunMtu: Int, autoRoute: Boolean, strictRoute: Boolean, proxyPort: Int) {
        val hash = computeTunSettingsHash(tunMtu, autoRoute, strictRoute, proxyPort)
        mmkv.encode(KEY_LAST_TUN_SETTINGS_HASH, hash)
    }

    fun hasTunSettingsChanged(
        tunMtu: Int,
        autoRoute: Boolean,
        strictRoute: Boolean,
        proxyPort: Int
    ): Boolean {
        val lastHash = mmkv.decodeInt(KEY_LAST_TUN_SETTINGS_HASH, 0)
        if (lastHash == 0) {
            Log.d("VpnStateStore", "hasTunSettingsChanged: no previous hash, returning false")
            return false
        }
        val currentHash = computeTunSettingsHash(tunMtu, autoRoute, strictRoute, proxyPort)
        val changed = lastHash != currentHash
        Log.d("VpnStateStore", "hasTunSettingsChanged: lastHash=$lastHash, currentHash=$currentHash, changed=$changed")
        return changed
    }

    private fun computeTunSettingsHash(
        tunMtu: Int,
        autoRoute: Boolean,
        strictRoute: Boolean,
        proxyPort: Int
    ): Int {
        var result = tunMtu
        result = 31 * result + autoRoute.hashCode()
        result = 31 * result + strictRoute.hashCode()
        result = 31 * result + proxyPort
        return result
    }

    /**
     * Cross-process throttle for ACTION_PREPARE_RESTART senders.
     *
     * Returns true if the caller should proceed (and records the timestamp), false if it's too soon.
     */
    fun shouldTriggerPrepareRestart(minIntervalMs: Long): Boolean {
        if (minIntervalMs <= 0) return true
        val now = System.currentTimeMillis()
        val last = mmkv.decodeLong(KEY_LAST_PREPARE_RESTART_AT_MS, 0L)
        val elapsed = now - last
        if (elapsed in 0 until minIntervalMs) {
            return false
        }
        mmkv.encode(KEY_LAST_PREPARE_RESTART_AT_MS, now)
        return true
    }

    /**
     * 恢复互斥：进程内 synchronized，写入 token 后二次确认，降低跨进程叠枪概率。
     * 非严格 CAS（MMKV 无原生 compare-and-swap），服务侧幂等仍是最终兜底。
     */
    fun tryClaimRecovery(windowMs: Long): Boolean {
        if (windowMs <= 0) return true
        val now = System.currentTimeMillis()
        val token = "${android.os.Process.myPid()}:$now:${System.identityHashCode(Thread.currentThread())}"
        synchronized(recoveryClaimLock) {
            val last = mmkv.decodeLong(KEY_LAST_RECOVERY_ISSUED_AT_MS, 0L)
            if (now - last in 0 until windowMs) return false
            mmkv.encode(KEY_LAST_RECOVERY_ISSUED_AT_MS, now)
            mmkv.encode(KEY_LAST_RECOVERY_CLAIM_TOKEN, token)
            val storedAt = mmkv.decodeLong(KEY_LAST_RECOVERY_ISSUED_AT_MS, 0L)
            val storedToken = mmkv.decodeString(KEY_LAST_RECOVERY_CLAIM_TOKEN, null)
            return storedAt == now && storedToken == token
        }
    }

    /** Releases the recovery claim, e.g. when the issued start failed immediately. */
    fun clearRecoveryClaim() {
        synchronized(recoveryClaimLock) {
            mmkv.removeValueForKey(KEY_LAST_RECOVERY_ISSUED_AT_MS)
            mmkv.removeValueForKey(KEY_LAST_RECOVERY_CLAIM_TOKEN)
        }
    }

    fun getTrafficClearTimestamp(): Long = mmkv.decodeLong(KEY_TRAFFIC_CLEAR_TIMESTAMP, 0L)

    fun setTrafficClearTimestamp(timestamp: Long) {
        mmkv.encode(KEY_TRAFFIC_CLEAR_TIMESTAMP, timestamp)
    }

    fun getLogClearGeneration(): Long = mmkv.decodeLong(KEY_LOG_CLEAR_GENERATION, 0L)

    fun setLogClearGeneration(generation: Long) {
        mmkv.encode(KEY_LOG_CLEAR_GENERATION, generation)
    }

    fun getLastAutoFailoverAtMs(): Long = mmkv.decodeLong(KEY_LAST_AUTO_FAILOVER_AT_MS, 0L)

    fun setLastAutoFailoverAtMs(timestamp: Long) {
        mmkv.encode(KEY_LAST_AUTO_FAILOVER_AT_MS, timestamp)
    }

    fun getAutoFailoverWindowStartAtMs(): Long = mmkv.decodeLong(KEY_AUTO_FAILOVER_WINDOW_START_AT_MS, 0L)

    fun setAutoFailoverWindowStartAtMs(timestamp: Long) {
        mmkv.encode(KEY_AUTO_FAILOVER_WINDOW_START_AT_MS, timestamp)
    }

    fun getAutoFailoverCountInWindow(): Int = mmkv.decodeInt(KEY_AUTO_FAILOVER_COUNT_IN_WINDOW, 0)

    fun setAutoFailoverCountInWindow(count: Int) {
        mmkv.encode(KEY_AUTO_FAILOVER_COUNT_IN_WINDOW, count)
    }

    fun getAutoFailoverQuarantinedTags(): String = mmkv.decodeString(KEY_AUTO_FAILOVER_QUARANTINED_TAGS, "") ?: ""

    fun setAutoFailoverQuarantinedTags(value: String?) {
        mmkv.encode(KEY_AUTO_FAILOVER_QUARANTINED_TAGS, value ?: "")
    }

    fun setLastAutoFailoverNodeTag(tag: String?) {
        mmkv.encode(KEY_LAST_AUTO_FAILOVER_NODE_TAG, tag ?: "")
    }

    fun clear() {
        Log.i(TAG, "Clearing VPN config state keys")
        clearConfig()
    }

    fun clearAll() {
        Log.w(TAG, "Clearing all VPN state store data")
        runtimeStateFileLock.withLock {
            mmkv.clearAll()
            cachedSnapshotRaw = null
            cachedSnapshot = null
        }
    }

    fun getAppliedPerAppPolicy(): AppliedPerAppPolicySnapshot = runCatching {
        mmkv.decodeString(KEY_APPLIED_PER_APP_POLICY, "")
            ?.takeIf(String::isNotBlank)
            ?.let { gson.fromJson(it, AppliedPerAppPolicySnapshot::class.java) }
    }.getOrNull() ?: AppliedPerAppPolicySnapshot()

    fun commitAppliedPerAppPolicy(snapshot: AppliedPerAppPolicySnapshot): Boolean {
        if (snapshot.revision < 0L || snapshot.serviceInstanceId.isBlank() || snapshot.digest.isBlank()) {
            Log.e(
                TAG,
                "Applied per-app policy commit rejected: invalid snapshot " +
                    "revision=${snapshot.revision}, serviceInstanceId=${snapshot.serviceInstanceId}, " +
                    "digestBlank=${snapshot.digest.isBlank()}"
            )
            return false
        }
        return runCatching {
            runtimeStateFileLock.withLock {
                val runtime = readRuntimeStateSnapshot() ?: readLegacyRuntimeStateSnapshot()
                val current = getAppliedPerAppPolicy()
                if (!canCommitAppliedPerAppPolicy(
                        current,
                        snapshot,
                        runtime.readiness.serviceInstanceId,
                        runtime.stateOrdinal == ServiceState.RUNNING.ordinal
                    )
                ) {
                    Log.e(
                        TAG,
                        "Applied per-app policy commit rejected: runtimeState=${runtime.stateOrdinal}, " +
                            "activeServiceInstanceId=${runtime.readiness.serviceInstanceId}, " +
                            "currentServiceInstanceId=${current.serviceInstanceId}, " +
                            "currentRevision=${current.revision}, " +
                            "incomingServiceInstanceId=${snapshot.serviceInstanceId}, " +
                            "incomingRevision=${snapshot.revision}, runtimeGeneration=${runtime.generation}, " +
                            "incomingRuntimeGeneration=${snapshot.runtimeGeneration}"
                    )
                    return@withLock false
                }
                mmkv.encode(KEY_APPLIED_PER_APP_POLICY, gson.toJson(snapshot)).also { committed ->
                    if (!committed) Log.e(TAG, "Failed to persist applied per-app VPN policy")
                }
            }
        }.onFailure { error ->
            Log.e(TAG, "Applied per-app policy commit failed", error)
        }.getOrDefault(false)
    }

    @Suppress("ReturnCount")
    internal fun canCommitAppliedPerAppPolicy(
        current: AppliedPerAppPolicySnapshot,
        incoming: AppliedPerAppPolicySnapshot,
        activeServiceInstanceId: String,
        activeServiceRunning: Boolean
    ): Boolean {
        if (activeServiceRunning) {
            if (activeServiceInstanceId.isNotBlank() && incoming.serviceInstanceId != activeServiceInstanceId) {
                return false
            }
            if (activeServiceInstanceId.isBlank() && current.serviceInstanceId.isNotBlank() &&
                current.serviceInstanceId != incoming.serviceInstanceId
            ) {
                return false
            }
        }
        if (current.serviceInstanceId == incoming.serviceInstanceId &&
            incoming.runtimeGeneration < current.runtimeGeneration
        ) {
            return false
        }
        return current.serviceInstanceId != incoming.serviceInstanceId || current.revision <= incoming.revision
    }

    fun tryConsumeResourceRecovery(
        action: ResourceRecoveryAction,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean = runtimeStateFileLock.withLock {
        val current = ResourceRecoveryBudgetState(
            windowStartAtMs = mmkv.decodeLong(KEY_RESOURCE_RECOVERY_WINDOW_START_AT_MS, 0L),
            coreRestartCount = mmkv.decodeInt(KEY_RESOURCE_CORE_RESTART_COUNT, 0),
            processReclaimCount = mmkv.decodeInt(KEY_RESOURCE_PROCESS_RECLAIM_COUNT, 0)
        )
        val result = consumeResourceRecoveryBudget(current, action, nowMs)
        if (!result.consumed) return@withLock false
        val saved = mmkv.encode(KEY_RESOURCE_RECOVERY_WINDOW_START_AT_MS, result.state.windowStartAtMs) &&
            mmkv.encode(KEY_RESOURCE_CORE_RESTART_COUNT, result.state.coreRestartCount) &&
            mmkv.encode(KEY_RESOURCE_PROCESS_RECLAIM_COUNT, result.state.processReclaimCount)
        saved
    }

    fun resetResourceRecoveryBudget() {
        runtimeStateFileLock.withLock { resetResourceRecoveryBudgetLocked() }
    }

    internal fun shouldResetResourceRecoveryBudget(
        previousManuallyStopped: Boolean,
        manuallyStopped: Boolean
    ): Boolean = previousManuallyStopped && !manuallyStopped

    private fun resetResourceRecoveryBudgetLocked() {
        mmkv.removeValueForKey(KEY_RESOURCE_RECOVERY_WINDOW_START_AT_MS)
        mmkv.removeValueForKey(KEY_RESOURCE_CORE_RESTART_COUNT)
        mmkv.removeValueForKey(KEY_RESOURCE_PROCESS_RECLAIM_COUNT)
    }

    internal fun consumeResourceRecoveryBudget(
        current: ResourceRecoveryBudgetState,
        action: ResourceRecoveryAction,
        nowMs: Long,
        windowMs: Long = RESOURCE_RECOVERY_WINDOW_MS,
        coreRestartLimit: Int = RESOURCE_CORE_RESTART_LIMIT,
        processReclaimLimit: Int = RESOURCE_PROCESS_RECLAIM_LIMIT
    ): ResourceRecoveryBudgetResult {
        val resetWindow = current.windowStartAtMs <= 0L || nowMs < current.windowStartAtMs ||
            nowMs - current.windowStartAtMs >= windowMs
        val base = if (resetWindow) ResourceRecoveryBudgetState(windowStartAtMs = nowMs) else current
        return when (action) {
            ResourceRecoveryAction.CORE_RESTART -> {
                if (base.coreRestartCount >= coreRestartLimit) {
                    ResourceRecoveryBudgetResult(base, consumed = false)
                } else {
                    ResourceRecoveryBudgetResult(
                        base.copy(coreRestartCount = base.coreRestartCount + 1),
                        consumed = true
                    )
                }
            }
            ResourceRecoveryAction.PROCESS_RECLAIM -> {
                if (base.processReclaimCount >= processReclaimLimit) {
                    ResourceRecoveryBudgetResult(base, consumed = false)
                } else {
                    ResourceRecoveryBudgetResult(
                        base.copy(processReclaimCount = base.processReclaimCount + 1),
                        consumed = true
                    )
                }
            }
        }
    }

    fun clearConfig() {
        runtimeStateFileLock.withLock {
            cachedSnapshotRaw = null
            cachedSnapshot = null
            mmkv.removeValueForKey(KEY_RUNTIME_STATE_SNAPSHOT)
            mmkv.removeValueForKey(KEY_VPN_ACTIVE)
            mmkv.removeValueForKey(KEY_VPN_PENDING)
            mmkv.removeValueForKey(KEY_VPN_ACTIVE_LABEL)
            mmkv.removeValueForKey(KEY_VPN_LAST_ERROR)
            mmkv.removeValueForKey(KEY_VPN_MANUALLY_STOPPED)
            mmkv.removeValueForKey(KEY_CORE_MODE)
            mmkv.removeValueForKey(KEY_STOP_OWNER_MODE)
            mmkv.removeValueForKey(KEY_LAST_APP_MODE)
            mmkv.removeValueForKey(KEY_LAST_ALLOWLIST_HASH)
            mmkv.removeValueForKey(KEY_LAST_BLOCKLIST_HASH)
            mmkv.removeValueForKey(KEY_APPLIED_PER_APP_POLICY)
            mmkv.removeValueForKey(KEY_LAST_TUN_SETTINGS_HASH)
            mmkv.removeValueForKey(KEY_LAST_ROUTING_MODE)
            mmkv.removeValueForKey(KEY_LAST_MANUAL_STOP_AT_MS)
            clearAutoFailoverRuntimeState()
        }
    }

    /**
     * Clears only transient runtime state (active, pending, activeLabel, lastError).
     * Preserves manuallyStopped and all config hashes to maintain manual-stop semantics
     * and avoid unnecessary re-computation of settings.
     */
    fun clearRuntimeState(preserveLastError: Boolean = false) {
        Log.i(TAG, "Clearing transient runtime state")
        runtimeStateFileLock.withLock {
            mmkv.removeValueForKey(KEY_VPN_PENDING)
            mmkv.removeValueForKey(KEY_APPLIED_PER_APP_POLICY)
            transformRuntimeStateSnapshotLocked { current ->
                current.copy(
                    stateOrdinal = ServiceState.STOPPED.ordinal,
                    activeLabel = "",
                    chainLabel = "",
                    lastError = if (preserveLastError) current.lastError else "",
                    readiness = DataPlaneReadinessSnapshot.stopped(current.readiness.serviceInstanceId)
                )
            }
        }
        clearAutoFailoverRuntimeState()
    }

    fun clearAutoFailoverRuntimeState() {
        mmkv.removeValueForKey(KEY_LAST_AUTO_FAILOVER_AT_MS)
        mmkv.removeValueForKey(KEY_AUTO_FAILOVER_WINDOW_START_AT_MS)
        mmkv.removeValueForKey(KEY_AUTO_FAILOVER_COUNT_IN_WINDOW)
        mmkv.removeValueForKey(KEY_AUTO_FAILOVER_QUARANTINED_TAGS)
        mmkv.removeValueForKey(KEY_LAST_AUTO_FAILOVER_NODE_TAG)
    }
}
