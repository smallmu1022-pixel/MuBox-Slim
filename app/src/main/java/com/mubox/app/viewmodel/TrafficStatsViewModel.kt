package com.mubox.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.mubox.app.R
import com.mubox.app.repository.*
import com.mubox.app.repository.AppTrafficStats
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
    /** 该周期走代理的流量总量（上传 + 下载；和首页“今日代理流量”共用同一字段）。 */
    val proxyTotal: Long = 0L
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

                TrafficStatsUiState(
                    isLoading = false,
                    selectedPeriod = period,
                    summary = summary,
                    topNodes = topNodes,
                    nodePercentages = percentages,
                    nodeNames = nodeNames,
                    appSplit = appSummary.apps.take(10),
                    appNames = emptyMap(),
                    proxyTotal = summary.proxyUpload + summary.proxyDownload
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

    fun clearAllStats() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                TrafficRepository.getInstance(appContext).clearAllStats()
            }
            loadTrafficData()
        }
    }

}
