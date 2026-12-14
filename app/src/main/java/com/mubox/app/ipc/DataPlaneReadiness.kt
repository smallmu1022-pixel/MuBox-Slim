package com.mubox.app.ipc
import com.google.gson.annotations.SerializedName

import com.mubox.app.service.ServiceState
import com.mubox.app.model.isRootSha256

enum class DataPlaneStatus {
    STOPPED,
    STARTING,
    BLOCKING,
    READY,
    RECOVERING,
    FAILED_BLOCKED,
    FAILED_UNPROTECTED
}

enum class VpnOwnerStatus {
    MATCH,
    MISMATCH,
    UNKNOWN
}

enum class VpnNetworkOwnership {
    OWNED,
    FOREIGN,
    UNKNOWN,
    IGNORE
}

enum class VpnLockdownStatus {
    ENABLED,
    DISABLED,
    UNKNOWN
}

data class DataPlaneReadinessSnapshot(
    @field:SerializedName("schemaVersion")
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    @field:SerializedName("status")
    val status: DataPlaneStatus = DataPlaneStatus.STOPPED,
    @field:SerializedName("tunEstablished")
    val tunEstablished: Boolean = false,
    @field:SerializedName("systemVpnTransport")
    val systemVpnTransport: Boolean = false,
    @field:SerializedName("systemVpnOwnerStatus")
    val systemVpnOwnerStatus: VpnOwnerStatus = VpnOwnerStatus.UNKNOWN,
    @field:SerializedName("coreReady")
    val coreReady: Boolean = false,
    @field:SerializedName("selectorReady")
    val selectorReady: Boolean = false,
    @field:SerializedName("recoveryActive")
    val recoveryActive: Boolean = false,
    @field:SerializedName("routingScope")
    val routingScope: String = "unknown",
    @field:SerializedName("lockdownStatus")
    val lockdownStatus: VpnLockdownStatus = VpnLockdownStatus.UNKNOWN,
    @field:SerializedName("foreignVpnDetected")
    val foreignVpnDetected: Boolean = false,
    @field:SerializedName("ownedVpnNetworkLost")
    val ownedVpnNetworkLost: Boolean = false,
    @field:SerializedName("ownedVpnNetworkHandle")
    val ownedVpnNetworkHandle: Long = 0L,
    @field:SerializedName("observedVpnNetworkHandle")
    val observedVpnNetworkHandle: Long = 0L,
    @field:SerializedName("rootPid")
    val rootPid: Int = 0,
    @field:SerializedName("rootFdCount")
    val rootFdCount: Int = 0,
    @field:SerializedName("rootRuntimeSessionId")
    val rootRuntimeSessionId: String = "",
    @field:SerializedName("rootRuleRevision")
    val rootRuleRevision: Long = 0L,
    @field:SerializedName("rootRoutingGeneration")
    val rootRoutingGeneration: Long = 0L,
    @field:SerializedName("rootConfigSha256")
    val rootConfigSha256: String = "",
    @field:SerializedName("rootSidecarSha256")
    val rootSidecarSha256: String = "",
    @field:SerializedName("rootStaticPlanSha256")
    val rootStaticPlanSha256: String = "",
    @field:SerializedName("rootAppRoutingSha256")
    val rootAppRoutingSha256: String = "",
    @field:SerializedName("rootResolvedPlanSha256")
    val rootResolvedPlanSha256: String = "",
    @field:SerializedName("rootWatchdogReady")
    val rootWatchdogReady: Boolean = false,
    @field:SerializedName("rootRulesInstalled")
    val rootRulesInstalled: Boolean = false,
    @field:SerializedName("lastReadinessReason")
    val lastReadinessReason: String = "",
    @field:SerializedName("updatedAtElapsedMs")
    val updatedAtElapsedMs: Long = 0L,
    @field:SerializedName("serviceInstanceId")
    val serviceInstanceId: String = "",
    @field:SerializedName("generation")
    val generation: Long = 0L,
    @field:SerializedName("vpnSessionId")
    val vpnSessionId: Long = 0L
) {
    @Suppress("UNNECESSARY_SAFE_CALL", "USELESS_ELVIS")
    fun normalized(): DataPlaneReadinessSnapshot = copy(
        schemaVersion = schemaVersion.coerceAtLeast(0),
        // Gson 反射可把缺失/改名字段写成 null，绕过 Kotlin 非空类型
        status = status ?: DataPlaneStatus.STOPPED,
        systemVpnOwnerStatus = systemVpnOwnerStatus ?: VpnOwnerStatus.UNKNOWN,
        lockdownStatus = lockdownStatus ?: VpnLockdownStatus.UNKNOWN,
        routingScope = routingScope?.ifBlank { "unknown" } ?: "unknown",
        ownedVpnNetworkHandle = ownedVpnNetworkHandle.coerceAtLeast(0L),
        observedVpnNetworkHandle = observedVpnNetworkHandle.coerceAtLeast(0L),
        rootPid = rootPid.coerceAtLeast(0),
        rootFdCount = rootFdCount.coerceAtLeast(0),
        rootRuleRevision = rootRuleRevision.coerceAtLeast(0L),
        rootRoutingGeneration = rootRoutingGeneration.coerceAtLeast(0L),
        updatedAtElapsedMs = updatedAtElapsedMs.coerceAtLeast(0L),
        generation = generation.coerceAtLeast(0L),
        vpnSessionId = vpnSessionId.coerceAtLeast(0L)
    )

    internal fun beginVpnSession(
        serviceInstanceId: String,
        sessionId: Long
    ): DataPlaneReadinessSnapshot = DataPlaneReadinessSnapshot(
        status = DataPlaneStatus.STARTING,
        serviceInstanceId = serviceInstanceId,
        lastReadinessReason = "service_starting",
        vpnSessionId = sessionId.coerceAtLeast(0L)
    )

    internal fun observeVpnNetwork(
        ownership: VpnNetworkOwnership,
        networkHandle: Long,
        serviceState: ServiceState
    ): DataPlaneReadinessSnapshot {
        val handle = networkHandle.coerceAtLeast(0L)
        return when (ownership) {
            VpnNetworkOwnership.OWNED -> {
                val canBeReady = serviceState == ServiceState.RUNNING &&
                    coreReady && selectorReady && tunEstablished && !recoveryActive
                val updated = copy(
                    systemVpnTransport = true,
                    systemVpnOwnerStatus = VpnOwnerStatus.MATCH,
                    foreignVpnDetected = false,
                    ownedVpnNetworkLost = false,
                    ownedVpnNetworkHandle = handle,
                    observedVpnNetworkHandle = handle,
                    lastReadinessReason = "vpn_owner_match"
                )
                updated.copy(status = updated.resolveVpnStatus(canBeReady))
            }

            VpnNetworkOwnership.UNKNOWN -> {
                val updated = copy(
                    systemVpnTransport = true,
                    systemVpnOwnerStatus = VpnOwnerStatus.UNKNOWN,
                    observedVpnNetworkHandle = handle,
                    lastReadinessReason = "vpn_owner_verifying"
                )
                updated.copy(status = updated.resolveVpnStatus(canBeReady = false))
            }

            VpnNetworkOwnership.FOREIGN -> copy(
                status = if (serviceState == ServiceState.RUNNING || serviceState == ServiceState.STARTING) {
                    DataPlaneStatus.FAILED_UNPROTECTED
                } else {
                    status
                },
                systemVpnTransport = true,
                systemVpnOwnerStatus = VpnOwnerStatus.MISMATCH,
                foreignVpnDetected = true,
                observedVpnNetworkHandle = handle,
                lastReadinessReason = "foreign_vpn_confirmed"
            )

            VpnNetworkOwnership.IGNORE -> this
        }
    }

    internal fun resolveVpnStatus(canBeReady: Boolean): DataPlaneStatus {
        return when {
            status == DataPlaneStatus.FAILED_BLOCKED -> DataPlaneStatus.FAILED_BLOCKED
            foreignVpnDetected || ownedVpnNetworkLost -> DataPlaneStatus.FAILED_UNPROTECTED
            canBeReady -> DataPlaneStatus.READY
            recoveryActive -> DataPlaneStatus.RECOVERING
            else -> DataPlaneStatus.BLOCKING
        }
    }

    internal fun observeOwnedVpnNetworkLost(
        networkHandle: Long,
        serviceState: ServiceState
    ): DataPlaneReadinessSnapshot {
        val handle = networkHandle.coerceAtLeast(0L)
        if (ownedVpnNetworkHandle <= 0L || ownedVpnNetworkHandle != handle) return this
        val protectionLost = serviceState == ServiceState.RUNNING && !recoveryActive
        return copy(
            status = when {
                protectionLost -> DataPlaneStatus.FAILED_UNPROTECTED
                serviceState == ServiceState.STOPPED -> DataPlaneStatus.STOPPED
                else -> DataPlaneStatus.BLOCKING
            },
            systemVpnTransport = false,
            systemVpnOwnerStatus = VpnOwnerStatus.UNKNOWN,
            ownedVpnNetworkLost = true,
            ownedVpnNetworkHandle = 0L,
            observedVpnNetworkHandle = 0L,
            lastReadinessReason = "owned_vpn_network_lost"
        )
    }

    fun isFresh(nowElapsedMs: Long): Boolean {
        if (schemaVersion != CURRENT_SCHEMA_VERSION || updatedAtElapsedMs <= 0L) return false
        val ageMs = nowElapsedMs - updatedAtElapsedMs
        return ageMs in 0 until MAX_READINESS_AGE_MS
    }

    fun isReady(
        serviceState: ServiceState,
        mode: VpnStateStore.CoreMode,
        ipcBound: Boolean,
        apiLevel: Int,
        nowElapsedMs: Long
    ): Boolean {
        if (!hasReadyControlPlane(serviceState, ipcBound, nowElapsedMs)) return false
        if (mode == VpnStateStore.CoreMode.PROXY) return true
        if (mode == VpnStateStore.CoreMode.ROOT) {
            return rootPid > 0 &&
                rootRuntimeSessionId.isNotBlank() &&
                rootRoutingGeneration > 0L &&
                isRootSha256(rootConfigSha256) &&
                isRootSha256(rootSidecarSha256) &&
                isRootSha256(rootStaticPlanSha256) &&
                isRootSha256(rootAppRoutingSha256) &&
                isRootSha256(rootResolvedPlanSha256) &&
                rootWatchdogReady &&
                rootRulesInstalled
        }
        if (mode != VpnStateStore.CoreMode.VPN) return false
        return hasReadyVpnDataPlane(apiLevel)
    }

    private fun hasReadyControlPlane(
        serviceState: ServiceState,
        ipcBound: Boolean,
        nowElapsedMs: Long
    ): Boolean {
        val running = ipcBound && serviceState == ServiceState.RUNNING && status == DataPlaneStatus.READY
        val healthy = coreReady && selectorReady && !recoveryActive
        return running && healthy && isFresh(nowElapsedMs)
    }

    private fun hasReadyVpnDataPlane(apiLevel: Int): Boolean {
        val vpnPresent = tunEstablished && systemVpnTransport
        val vpnExclusive = !foreignVpnDetected && !ownedVpnNetworkLost
        if (!vpnPresent || !vpnExclusive) return false
        return if (apiLevel >= OWNER_UID_MIN_API) {
            systemVpnOwnerStatus == VpnOwnerStatus.MATCH
        } else {
            ownedVpnNetworkHandle > 0L && observedVpnNetworkHandle == ownedVpnNetworkHandle
        }
    }

    companion object {
        const val CURRENT_SCHEMA_VERSION = 3
        // 新鲜度窗口必须覆盖省电心跳：2 个省电周期 + 看门狗粒度余量。
        // 否则省电期快照大半时间“过期”，主进程看门狗会每 5s 发一次
        // binder 同步，省电收益被吃回去。代价：:bg 假死（binder 还活着）
        // 的发现从 ~10s 放宽到 ~65s；进程真死仍由 binder 断连事件即时发现。
        const val MAX_READINESS_AGE_MS = 65_000L
        const val HEARTBEAT_INTERVAL_MS = 5_000L
        const val POWER_SAVING_HEARTBEAT_INTERVAL_MS = 30_000L
        // 落盘以状态变化为主（persistenceKey 覆盖安全相关字段，变化即写），
        // 心跳落盘只作冗余保险，5 分钟一次足够；心跳写盘 120 次/小时 -> 12 次/小时。
        const val PERSIST_HEARTBEAT_INTERVAL_MS = 300_000L
        const val OWNER_UID_MIN_API = 30

        fun stopped(serviceInstanceId: String = ""): DataPlaneReadinessSnapshot =
            DataPlaneReadinessSnapshot(serviceInstanceId = serviceInstanceId)
    }
}
