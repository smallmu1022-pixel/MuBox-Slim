package com.mubox.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mubox.app.R
import com.mubox.app.model.PerAppVpnPolicy
import com.mubox.app.model.VpnAppMode
import com.mubox.app.repository.*
import com.mubox.app.repository.AppTrafficStats
import com.mubox.app.repository.BypassedAppTrafficReader
import com.mubox.app.repository.NodeTrafficStats
import com.mubox.app.repository.TrafficPeriod
import com.mubox.app.repository.TrafficRepository
import com.mubox.app.repository.TrafficSummary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class TrafficStatsUiState(
    val isLoading: Boolean = true,
    val selectedPeriod: TrafficPeriod = TrafficPeriod.THIS_MONTH,
    val summary: TrafficSummary? = null,
    val topNodes: List<NodeTrafficStats> = emptyList(),
    val nodePercentages: List<Pair<NodeTrafficStats, Float>> = emptyList(),
    val nodeNames: Map<String, String> = emptyMap(),
    val appSplit: List<AppTrafficStats> = emptyList(),
    val appNames: Map<String, String> = emptyMap(),
    /** 有被排除的应用、但它的直连流量没能计入（没开用量访问权限，或应用列表没枚举到）。 */
    val excludedDirectFootnote: Boolean = false
)

internal fun buildNodeNameMap(
    topNodes: List<NodeTrafficStats>,
    percentages: List<Pair<NodeTrafficStats, Float>>,
    fallbackName: (String) -> String?
): Map<String, String> {
    val nodeIds = linkedSetOf<String>()
    val nodeNames = linkedMapOf<String, String>()

    fun collect(stats: NodeTrafficStats) {
        val nodeId = stats.nodeId ?: return
        nodeIds += nodeId
        stats.nodeName
            ?.takeIf { it.isNotBlank() }
            ?.let { nodeNames.putIfAbsent(nodeId, it) }
    }

    topNodes.forEach(::collect)
    percentages.forEach { (stats, _) -> collect(stats) }
    nodeIds.forEach { nodeId ->
        if (nodeId !in nodeNames) {
            fallbackName(nodeId)?.let { nodeNames[nodeId] = it }
        }
    }
    return nodeNames
}

class TrafficStatsViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext

    private val _uiState = MutableStateFlow(TrafficStatsUiState())
    val uiState: StateFlow<TrafficStatsUiState> = _uiState.asStateFlow()

    private var loadTrafficDataJob: Job? = null

    init {
        loadTrafficData()
    }

    fun selectPeriod(period: TrafficPeriod) {
        _uiState.value = _uiState.value.copy(selectedPeriod = period, isLoading = true)
        loadTrafficData()
    }

    fun refresh() {
        _uiState.value = _uiState.value.copy(isLoading = true)
        loadTrafficData()
    }

    private fun loadTrafficData() {
        loadTrafficDataJob?.cancel()
        loadTrafficDataJob = viewModelScope.launch {
            val period = _uiState.value.selectedPeriod
            // 流量是在 :bg 进程里记的（服务进程的 TrafficRepository 单例写盘），
            // 统计页跑在主进程，主进程的单例只在创建时从磁盘加载过一次快照，
            // 之后再打开页面、切换周期都不刷新，所以今天/本周一直是 0、
            // 本月停在上次冷启动时的数据。每次加载前先从磁盘重读一次快照
            // （前台读一次小 JSON 文件，不新增后台任务、不轮询），再读内存汇总。
            withContext(Dispatchers.IO) {
                TrafficRepository.getInstance(appContext).reloadFromDisk()
            }
            val trafficRepository = withContext(Dispatchers.IO) {
                TrafficRepository.getInstance(appContext)
            }
            val configRepository = withContext(Dispatchers.IO) {
                ConfigRepository.getInstance(appContext)
            }
            // 被排除应用的直连流量：打开页面时向系统现查一次（不后台轮询）。
            val bypassedDirect = withContext(Dispatchers.IO) {
                queryBypassedDirectBytes(period)
            }

            val loadedState = withContext(Dispatchers.Default) {
                val summary = trafficRepository.getTrafficSummary(period)
                val topNodes = trafficRepository.getTopNodes(summary, 10)
                val percentages = trafficRepository.getNodeTrafficPercentages(summary)
                val fallbackNames = (
                    configRepository.allNodes.value + configRepository.nodes.value
                    ).associate { node -> node.id to node.name }

                val nodeNames = buildNodeNameMap(topNodes, percentages) { nodeId ->
                    fallbackNames[nodeId]
                }

                val appSummary = trafficRepository.getAppTrafficSummary(period)
                val mergedApps = mergeBypassedDirect(
                    appSummary.apps,
                    bypassedDirect.bytes
                ).take(10)

                TrafficStatsUiState(
                    isLoading = false,
                    selectedPeriod = period,
                    summary = summary,
                    topNodes = topNodes,
                    nodePercentages = percentages,
                    nodeNames = nodeNames,
                    appSplit = mergedApps,
                    appNames = emptyMap(),
                    excludedDirectFootnote = bypassedDirect.footnote
                )
            }

            // 应用显示名：打开页面时现查 PackageManager（前台、不缓存到磁盘）。
            val appNames = withContext(Dispatchers.IO) {
                resolveAppNames(loadedState.appSplit)
            }

            if (_uiState.value.selectedPeriod != period) return@launch

            _uiState.value = loadedState.copy(appNames = appNames)
        }
    }

    private data class BypassedDirectResult(
        val bytes: Map<String, Pair<Long, Long>>,
        val footnote: Boolean
    )

    /**
     * 被排除应用的直连流量（它们的包不进隧道，内核看不到）：
     * 打开统计页时向系统按 UID 现查一次。BLOCKLIST 模式排除的是 blocklist
     * 里的包；ALLOWLIST 模式排除的是已装应用里不在 allowlist 的包（用已加载
     * 的已装应用快照枚举，没加载过就枚举不到）；ALL 模式没有被排除的应用。
     * 没开“用量访问权限”或枚举不到时查不到，返回空结果并打脚注。
     */
    private fun queryBypassedDirectBytes(period: TrafficPeriod): BypassedDirectResult {
        val settings = SettingsRepository.getInstance(appContext).settings.value
        val policy = PerAppVpnPolicy.from(settings)
        val installed = InstalledAppsRepository.getInstance(appContext)
            .installedPackageNames.value
        val bypassed: Set<String> = when (policy.mode) {
            VpnAppMode.ALL -> emptySet()
            VpnAppMode.BLOCKLIST -> policy.blocklist
            VpnAppMode.ALLOWLIST -> installed - policy.allowlist
        }
        val hasBypassedApps = when (policy.mode) {
            VpnAppMode.ALL -> false
            VpnAppMode.BLOCKLIST -> policy.blocklist.isNotEmpty()
            VpnAppMode.ALLOWLIST -> installed.isEmpty() ||
                (installed - policy.allowlist).isNotEmpty()
        }
        val usageGranted = BypassedAppTrafficReader.hasUsageAccess(appContext)
        val enumerated = policy.mode != VpnAppMode.ALLOWLIST || installed.isNotEmpty()
        if (!usageGranted || bypassed.isEmpty()) {
            return BypassedDirectResult(
                bytes = emptyMap(),
                footnote = hasBypassedApps && !(usageGranted && enumerated)
            )
        }
        val endMs = System.currentTimeMillis()
        val startMs = if (period == TrafficPeriod.ALL_TIME) {
            endMs - BypassedAppTrafficReader.ALL_TIME_QUERY_WINDOW_MS
        } else {
            trafficPeriodStartMillis(period, endMs)
        }
        val bytes = BypassedAppTrafficReader.queryDirectBytes(
            appContext, bypassed, startMs, endMs
        )
        return BypassedDirectResult(bytes = bytes, footnote = false)
    }

    /**
     * 把系统查到的被排除应用直连流量并进隧道内分应用汇总。
     * 被排除的应用本来没有隧道内记录，就新起一行（只有直连）；中途改过排除
     * 设置的应用可能两边都有，代理部分来自隧道，直连部分来自系统查询。
     */
    private fun mergeBypassedDirect(
        apps: List<AppTrafficStats>,
        bypassedDirect: Map<String, Pair<Long, Long>>
    ): List<AppTrafficStats> {
        if (bypassedDirect.isEmpty()) return apps
        val byPackage = apps.associateBy { it.packageName }.toMutableMap()
        bypassedDirect.forEach { (packageName, bytes) ->
            val (upload, download) = bytes
            val existing = byPackage[packageName]
            if (existing != null) {
                byPackage[packageName] = existing.copy(
                    directUpload = addCapped(existing.directUpload, upload),
                    directDownload = addCapped(existing.directDownload, download)
                )
            } else {
                byPackage[packageName] = AppTrafficStats(
                    packageName = packageName,
                    directUpload = upload,
                    directDownload = download,
                    lastUpdated = System.currentTimeMillis()
                )
            }
        }
        return byPackage.values.filter { it.total > 0 }.sortedByDescending { it.total }
    }

    private fun resolveAppNames(apps: List<AppTrafficStats>): Map<String, String> {
        val packageManager = appContext.packageManager
        val names = mutableMapOf<String, String>()
        apps.forEach { stats ->
            val packageName = stats.packageName ?: return@forEach
            if (packageName == TrafficRepository.UNATTRIBUTED_APP_ID) {
                names[packageName] = appContext.getString(R.string.traffic_stats_app_unattributed)
                return@forEach
            }
            val label = runCatching {
                packageManager.getApplicationLabel(
                    packageManager.getApplicationInfo(packageName, 0)
                ).toString()
            }.getOrNull()?.takeIf { it.isNotBlank() }
            names[packageName] = label
                ?: stats.appName?.takeIf { it.isNotBlank() }
                ?: packageName
        }
        return names
    }

    private fun addCapped(current: Long, delta: Long): Long {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - safeCurrent < safeDelta) {
            Long.MAX_VALUE
        } else {
            safeCurrent + safeDelta
        }
    }

    fun clearAllStats() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                TrafficRepository.getInstance(appContext).clearAllStats()
            }
            loadTrafficData()
        }
    }

}
