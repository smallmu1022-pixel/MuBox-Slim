package com.mubox.app.viewmodel

import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.ipc.DataPlaneReadinessSnapshot
import com.mubox.app.ipc.DataPlaneStatus
import com.mubox.app.model.ConnectionState
import com.mubox.app.model.FilterMode
import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.model.NodeFilter
import com.mubox.app.model.NodeSortType
import com.mubox.app.model.NodeUi
import com.mubox.app.service.ServiceState

internal fun resolveTrustedDashboardConnectionState(
    serviceState: ServiceState,
    ipcBound: Boolean,
    readiness: DataPlaneReadinessSnapshot = DataPlaneReadinessSnapshot.stopped(),
    mode: VpnStateStore.CoreMode = VpnStateStore.CoreMode.NONE,
    apiLevel: Int = 0,
    nowElapsedMs: Long = 0L,
    persistedActive: Boolean = false
): ConnectionState {
    return when {
        // STARTING/RUNNING 绝不映射 Idle：IPC 未绑定（冷起/重连）时服务可能已在跑，
        // mode 尚未同步（NONE）也不能据此显示未连接，否则主页假 Idle 而服务在跑。
        serviceState == ServiceState.STARTING -> ConnectionState.Connecting
        serviceState == ServiceState.STOPPING && (
            readiness.status == DataPlaneStatus.FAILED_BLOCKED ||
                readiness.status == DataPlaneStatus.FAILED_UNPROTECTED
            ) -> ConnectionState.Error
        serviceState == ServiceState.STOPPING -> ConnectionState.Disconnecting
        // 前台返回/进程重建校准：IPC 未绑定时 state 还是默认 STOPPED，
        // 但 persisted active 证明服务在跑，显示 Connecting 等同步，
        // 不假 Idle（10:14 实测 state=Idle requested=Connected）。
        serviceState == ServiceState.STOPPED && !ipcBound && persistedActive ->
            ConnectionState.Connecting
        serviceState == ServiceState.STOPPED -> ConnectionState.Idle
        serviceState == ServiceState.RUNNING -> when {
            !ipcBound -> ConnectionState.Connecting
            readiness.status == DataPlaneStatus.FAILED_BLOCKED ||
                readiness.status == DataPlaneStatus.FAILED_UNPROTECTED -> ConnectionState.Error
            readiness.isReady(serviceState, mode, ipcBound, apiLevel, nowElapsedMs) ->
                ConnectionState.Connected
            else -> ConnectionState.Connecting
        }
        // 未知/新增状态：宁可显示连接中等待同步，也不假报 Idle。
        else -> ConnectionState.Connecting
    }
}

/**
 * 启动同步时是否允许清掉 persisted active：
 * 仅当无系统 VPN、persisted active、VPN 模式，且 IPC 已确认服务 STOPPED。
 * IPC 未可信（未绑定/冷起）时只显示同步中，不写运行态，避免加宽"假停"窗口。
 */
internal fun shouldClearPersistedActiveOnBoot(
    hasSystemVpn: Boolean,
    persistedActive: Boolean,
    mode: VpnStateStore.CoreMode,
    ipcBound: Boolean,
    serviceState: ServiceState
): Boolean {
    if (hasSystemVpn || !persistedActive) return false
    if (mode != VpnStateStore.CoreMode.VPN) return false
    return ipcBound && serviceState == ServiceState.STOPPED
}

/**
 * 主页节点名：已连接时优先运行态标签，连接中显示本次用户选择。
 */
internal fun resolveDashboardDisplayedNodeName(
    connectionState: ConnectionState,
    runtimeLabel: String?,
    selectedNodeDisplayName: String?
): String? {
    if (connectionState == ConnectionState.Connected) {
        runtimeLabel?.takeIf { it.isNotBlank() }?.let { return it }
    }
    return selectedNodeDisplayName?.takeIf { it.isNotBlank() }
}

internal fun buildDashboardNodes(
    nodes: List<NodeUi>,
    filter: NodeFilter,
    sortType: NodeSortType,
    customOrder: List<String>
): List<NodeUi> {
    val filtered = when (filter.filterMode) {
        FilterMode.NONE -> nodes
        FilterMode.INCLUDE -> {
            val keywords = filter.effectiveIncludeKeywords
            if (keywords.isEmpty()) {
                nodes
            } else {
                nodes.filter { node ->
                    keywords.any { keyword -> node.displayName.contains(keyword, ignoreCase = true) }
                }
            }
        }
        FilterMode.EXCLUDE -> {
            val keywords = filter.effectiveExcludeKeywords
            if (keywords.isEmpty()) {
                nodes
            } else {
                nodes.filter { node ->
                    keywords.none { keyword -> node.displayName.contains(keyword, ignoreCase = true) }
                }
            }
        }
    }

    return when (sortType) {
        NodeSortType.DEFAULT -> filtered
        NodeSortType.LATENCY -> filtered.sortedWith(
            compareBy<NodeUi> {
                when (it.latencyTestMethod?.normalized()) {
                    LatencyTestMethod.TCP_PING -> 0
                    LatencyTestMethod.URL_TEST -> 1
                    else -> 2
                }
            }.thenBy {
                val latency = it.latencyMs
                if (latency == null || latency <= 0) Long.MAX_VALUE else latency
            }
        )
        NodeSortType.NAME,
        NodeSortType.REGION -> filtered.sortedBy { it.name }
        NodeSortType.CUSTOM -> {
            val orderMap = customOrder.withIndex().associate { it.value to it.index }
            filtered.sortedBy { orderMap[it.id] ?: Int.MAX_VALUE }
        }
    }
}
