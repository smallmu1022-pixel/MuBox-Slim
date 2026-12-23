package com.mubox.app.ui.screens

import android.text.format.Formatter
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavController
import com.mubox.app.ipc.SingBoxRemote
import com.mubox.app.model.ConnectionState
import com.mubox.app.model.PingDisplayText
import com.mubox.app.model.RoutingMode
import com.mubox.app.ui.navigation.Screen as AppScreen
import com.mubox.app.viewmodel.DashboardViewModel
import com.mubox.app.viewmodel.SettingsViewModel
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mubox.app.ui.components.BigToggle
import com.mubox.app.ui.components.ConfirmDialog
import com.mubox.app.ui.components.InfoCard
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.ui.components.ModeChip
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.components.StatusChip
import com.mubox.app.ui.components.AppNotificationManager
import com.mubox.app.ui.components.rememberLocalNetworkPermissionRequest
import com.mubox.app.ui.theme.Neutral500
import com.mubox.app.R
import com.mubox.app.utils.LocalNetworkPermission
import com.mubox.app.viewmodel.NodesViewModel
import android.app.Activity
import android.net.VpnService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.mubox.app.ui.theme.liquidGlassIconButtonPanel
import com.mubox.app.ui.theme.liquidGlassMutedContentColor
import com.mubox.app.ui.theme.liquidGlassStrongContentColor
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collectLatest

@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod", "FunctionNaming")
fun DashboardScreen(
    navController: NavController,
    viewModel: DashboardViewModel = viewModel(),
    settingsViewModel: SettingsViewModel = viewModel(),
    bottomContentPadding: Dp = 0.dp,
    onMenuClick: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val connectionState by viewModel.connectionState.collectAsStateWithLifecycle()
    val exitIpState by viewModel.exitIpState.collectAsStateWithLifecycle()
    val dataPlaneReadiness by viewModel.dataPlaneReadiness.collectAsStateWithLifecycle()
    val stats by viewModel.stats.collectAsStateWithLifecycle()
    // 速度采样暂停时（灭屏/切后台）显示 "-/s"，不把暂停前的旧速度当成实时值；
    // 恢复采样后第一条新样本到达前也显示 "-/s"，约 1 秒。
    val isSpeedStale by viewModel.isSpeedStale.collectAsStateWithLifecycle()
    val todayProxyTotal by viewModel.todayProxyTotal.collectAsStateWithLifecycle()
    val profiles by viewModel.profiles.collectAsStateWithLifecycle()
    val profilesReady by viewModel.profilesReady.collectAsStateWithLifecycle()
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    val activeNodeId by viewModel.activeNodeId.collectAsStateWithLifecycle()
    val isAutoSelectionEnabled by viewModel.isAutoSelectionEnabled.collectAsStateWithLifecycle()
    val activeNodeLatency by viewModel.activeNodeLatency.collectAsStateWithLifecycle()
    val isPingTesting by viewModel.isPingTesting.collectAsStateWithLifecycle()
    val nodes by viewModel.nodes.collectAsStateWithLifecycle()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val runtimeNodeLabel by SingBoxRemote.activeLabel.collectAsStateWithLifecycle()
    // 链式代理当前前置节点显示名（空串=无链式）；自动换节点时服务层更新此流，小字行随之同步
    val chainLabel by SingBoxRemote.chainLabel.collectAsStateWithLifecycle()

    val activeProfileName by remember {
        derivedStateOf {
            profiles.find { it.id == activeProfileId }?.name
        }
    }

    // 连接态优先显示运行态标签，避免自动切换后主页仍显示手选旧节点
    val activeNodeName by remember(activeNodeId, nodes, connectionState, runtimeNodeLabel) {
        derivedStateOf {
            viewModel.getActiveNodeName()
        }
    }
    val autoSelectionSubtitle = when {
        !isAutoSelectionEnabled -> stringResource(R.string.nodes_auto_selection_disabled)
        runtimeNodeLabel.isNotBlank() -> stringResource(R.string.nodes_auto_selection_current, runtimeNodeLabel)
        connectionState == ConnectionState.Connecting -> stringResource(R.string.nodes_auto_selection_selecting)
        else -> stringResource(R.string.nodes_auto_selection_unavailable)
    }
    val displayedNodeName = if (isAutoSelectionEnabled) {
        stringResource(
            R.string.nodes_auto_selection_label,
            activeNodeName ?: stringResource(R.string.nodes_auto_selection_selecting)
        )
    } else {
        activeNodeName
    }

    val currentMode = stringResource(settings.routingMode.displayNameRes)
    var showUpdateDialog by remember { mutableStateOf(false) }
    var showProfileDialog by remember { mutableStateOf(false) }
    var showNodeDialog by remember { mutableStateOf(false) }
    var lastConnectionState by remember { mutableStateOf<ConnectionState?>(null) }

    val vpnPermissionNeeded by viewModel.vpnPermissionNeeded.collectAsStateWithLifecycle()
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest()

    val vpnPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        viewModel.onVpnPermissionResult(result.resultCode == Activity.RESULT_OK)
    }

    LaunchedEffect(vpnPermissionNeeded) {
        if (vpnPermissionNeeded) {
            val prepareIntent = VpnService.prepare(context)
            if (prepareIntent != null) {
                vpnPermissionLauncher.launch(prepareIntent)
            } else {
                viewModel.onVpnPermissionResult(true)
            }
        }
    }

    LaunchedEffect(connectionState) {
        lastConnectionState = connectionState
    }

    LaunchedEffect(viewModel) {
        viewModel.toastEvents.collectLatest { message ->
            AppNotificationManager.showMessage(context, message)
        }
    }

    if (showUpdateDialog) {
        ConfirmDialog(
            title = stringResource(R.string.dashboard_update_subscription),
            message = stringResource(R.string.dashboard_update_subscription_confirm),
            confirmText = stringResource(R.string.common_update),
            onConfirm = {
                viewModel.updateAllSubscriptions()
                showUpdateDialog = false
            },
            onDismiss = { showUpdateDialog = false }
        )
    }

    if (showProfileDialog) {
        val options = profiles.map { it.name }
        SingleSelectDialog(
            title = stringResource(R.string.dashboard_select_profile),
            options = options,
            selectedIndex = profiles.indexOfFirst { it.id == activeProfileId }.let { idx ->
                when {
                    options.isEmpty() -> -1
                    idx >= 0 -> idx
                    else -> 0
                }
            },
            onSelect = { index ->
                profiles.getOrNull(index)?.id?.let { viewModel.setActiveProfile(it) }
                showProfileDialog = false
            },
            onDismiss = { showProfileDialog = false }
        )
    }

    if (showNodeDialog) {
        // 节点选择器只在打开时才创建 NodesViewModel 并订阅节点流：
        // 首页常驻订阅会与 DashboardViewModel.nodes 重复排序/过滤全部节点，
        // 长时间后台后回前台（主进程可能已被省电策略杀掉重建）时与冷启动
        // 叠加抢 CPU，是回前台卡顿的放大器。打开选择器时才付这份成本。
        val nodesViewModel: NodesViewModel = viewModel()
        val nodesForSelector by nodesViewModel.nodes.collectAsStateWithLifecycle()
        val rawNodesForSelector by nodesViewModel.rawNodes.collectAsStateWithLifecycle()
        val testingNodeIds by nodesViewModel.testingNodeIds.collectAsStateWithLifecycle()
        NodePickerPage(
            title = stringResource(R.string.dashboard_select_node),
            profiles = profiles,
            allNodes = rawNodesForSelector,
            displayedNodes = nodesForSelector,
            selectedNodeId = activeNodeId,
            isAutoSelectionEnabled = isAutoSelectionEnabled,
            autoSelectionSubtitle = autoSelectionSubtitle,
            testingNodeIds = testingNodeIds,
            onSelectAuto = viewModel::enableAutoSelection,
            onSelectNode = { node ->
                viewModel.setActiveNode(node.id)
            },
            onDismiss = { showNodeDialog = false }
        )
    }

    // Helper to format bytes
    fun formatBytes(bytes: Long): String = Formatter.formatFileSize(context, bytes)

    val statusBarPadding = WindowInsets.statusBars.asPaddingValues()

    Box(modifier = Modifier.fillMaxSize()) {

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = statusBarPadding.calculateTopPadding())
                .padding(24.dp)
                .padding(bottom = bottomContentPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. Status Bar (Chips)
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (onMenuClick != null) {
                        IconButton(
                            modifier = Modifier
                                .size(48.dp)
                                .liquidGlassIconButtonPanel(shadowElevation = 6.dp),
                            onClick = onMenuClick
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Menu,
                                contentDescription = stringResource(R.string.common_menu),
                                tint = MaterialTheme.colorScheme.onBackground
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.weight(1f),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                    val safetyStatusLabel = when {
                        dataPlaneReadiness.status == com.mubox.app.ipc.DataPlaneStatus.BLOCKING &&
                            connectionState == ConnectionState.Connecting ->
                            stringResource(R.string.dashboard_status_protecting)
                        dataPlaneReadiness.status == com.mubox.app.ipc.DataPlaneStatus.RECOVERING &&
                            connectionState == ConnectionState.Connecting ->
                            stringResource(R.string.dashboard_status_recovering)
                        dataPlaneReadiness.status == com.mubox.app.ipc.DataPlaneStatus.FAILED_BLOCKED &&
                            connectionState == ConnectionState.Error ->
                            stringResource(R.string.dashboard_status_blocked)
                        dataPlaneReadiness.status == com.mubox.app.ipc.DataPlaneStatus.FAILED_UNPROTECTED &&
                            connectionState == ConnectionState.Error ->
                            stringResource(R.string.connection_idle)
                        else -> stringResource(connectionState.displayNameRes)
                    }
                    StatusChip(
                        label = safetyStatusLabel,
                        isActive = connectionState == ConnectionState.Connected
                    )

                    val indicatorColor = when (connectionState) {
                        ConnectionState.Connected -> Color(0xFF4CAF50) // Green
                        ConnectionState.Error -> Color(0xFFF44336) // Red
                        else -> liquidGlassMutedContentColor(Neutral500)
                    }

                    ModeChip(
                        mode = currentMode,
                        indicatorColor = indicatorColor
                    ) {
                        scope.launch {
                            val nextMode = if (settings.routingMode == RoutingMode.RULE) {
                                RoutingMode.GLOBAL_PROXY
                            } else {
                                RoutingMode.RULE
                            }
                            settingsViewModel.setRoutingModeAndWait(
                                nextMode,
                                notifyRestartRequired = false
                            )
                            if (connectionState == ConnectionState.Connected || connectionState == ConnectionState.Connecting) {
                                viewModel.restartVpn()
                            }
                        }
                    }
                    }
                }

                val browserExcluded = connectionState == ConnectionState.Connected &&
                    dataPlaneReadiness.routingScope.contains("browser=excluded")
                val failedUnprotected =
                    connectionState == ConnectionState.Error &&
                        dataPlaneReadiness.status == com.mubox.app.ipc.DataPlaneStatus.FAILED_UNPROTECTED
                val protectionWarning = when {
                    browserExcluded ->
                        stringResource(R.string.vpn_browser_not_covered)
                    failedUnprotected -> stringResource(R.string.vpn_status_failed_unprotected)
                    else -> null
                }
                if (protectionWarning != null) {
                    Text(
                        text = protectionWarning,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (browserExcluded || failedUnprotected) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                runCatching { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                            }
                    )
                }

                val noProfileMsg = stringResource(R.string.dashboard_no_profiles_available)
                val noNodeMsg = stringResource(R.string.dashboard_no_nodes_available)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Start
                ) {
                    StatusChip(
                        // 加载中显示占位，不把空列表误报成“无配置”。
                        label = activeProfileName ?: if (profilesReady) {
                            stringResource(R.string.dashboard_no_profile_selected)
                        } else {
                            stringResource(R.string.nodes_auto_selection_selecting)
                        },
                        onClick = {
                            if (profiles.isNotEmpty()) {
                                showProfileDialog = true
                            } else if (profilesReady) {
                                AppNotificationManager.showMessage(context, noProfileMsg)
                            }
                        }
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    StatusChip(
                        label = displayedNodeName ?: stringResource(R.string.dashboard_no_node_selected),
                        onClick = {
                            if (nodes.isNotEmpty()) {
                                showNodeDialog = true
                            } else {
                                AppNotificationManager.showMessage(context, noNodeMsg)
                            }
                        }
                    )
                }
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier.weight(1f)
            ) {
                val isRunning = connectionState == ConnectionState.Connected ||
                    connectionState == ConnectionState.Connecting
                val toggleConnection = { viewModel.toggleConnection() }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    BigToggle(
                        isRunning = isRunning,
                        onClick = {
                            if (!isRunning && LocalNetworkPermission.requiresLocalNetworkAccess(settings)) {
                                requestLocalNetworkPermission(toggleConnection)
                            } else {
                                toggleConnection()
                            }
                        }
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    // 链式小字行：启动按钮正下方居中，只在链式连接时显示当前前置节点；
                    // 固定高度槽位常驻，无链式时留空，避免小字出现/消失时按钮跳动。
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(20.dp)
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isRunning && chainLabel.isNotBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.dashboard_chain_proxy_label,
                                    chainLabel
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            }

            // 3. Stats & Quick Actions
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Always show InfoCard but with placeholder data when not connected
                val isConnected = connectionState == ConnectionState.Connected

                val displayPing = activeNodeLatency

                val isPingLoading = isConnected && isPingTesting

                val timeoutMsg = stringResource(R.string.common_timeout)
                val unavailableMsg = stringResource(R.string.common_unavailable)
                val ipv6OnlyMsg = stringResource(R.string.common_ipv6_only)
                val pingText = PingDisplayText.resolve(
                    isConnected = isConnected,
                    displayPing = displayPing,
                    timeoutText = timeoutMsg,
                    unavailableText = unavailableMsg,
                    ipv6OnlyText = ipv6OnlyMsg,
                    dnsFailedText = stringResource(R.string.common_dns_failed),
                    refusedText = stringResource(R.string.common_refused)
                )
                InfoCard(
                    uploadSpeed = if (isConnected && !isSpeedStale) "${formatBytes(stats.uploadSpeed)}/s" else "-/s",
                    downloadSpeed = if (isConnected && !isSpeedStale) "${formatBytes(stats.downloadSpeed)}/s" else "-/s",
                    ping = pingText,
                    isPingLoading = isPingLoading,
                    onPingClick = if (isConnected) {
                        { viewModel.retestCurrentNodePing() }
                    } else {
                        null
                    },
                    // 出口 IP / 已连接时长并进流量卡底部一行
                    durationMs = stats.duration,
                    exitIpState = exitIpState,
                    ipHidden = settings.hideExitIp,
                    onToggleIpVisibility = { settingsViewModel.setHideExitIp(!settings.hideExitIp) },
                    onRefreshExitIp = { viewModel.refreshExitIpManually() }
                )
                Spacer(modifier = Modifier.height(16.dp))

                // Quick Actions Card（2026-11-22 改版：只留两个按钮，
                // 更新订阅靠左下、延迟测试靠右下；运行日志/网络诊断只在设置页进入）
                // 2026-12-04：中间加一格今日代理流量（纯展示，不可点、不跳转）。
                StandardCard(modifier = Modifier.fillMaxWidth(), border = null) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp, horizontal = 20.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        QuickActionButton(
                            Icons.Rounded.Refresh,
                            stringResource(R.string.dashboard_update_subscription)
                        ) {
                            showUpdateDialog = true
                        }
                        TodayProxyTrafficCell(
                            proxyTotalText = formatBytes(todayProxyTotal),
                            label = stringResource(R.string.dashboard_today_proxy_traffic)
                        )
                        QuickActionButton(
                            Icons.Rounded.Bolt,
                            stringResource(R.string.dashboard_latency_test)
                        ) {
                            // 使用测速设置中选定的 Auto 或手动方式。
                            viewModel.testAllNodesLatency()
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun QuickActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            modifier = Modifier.liquidGlassIconButtonPanel(),
            onClick = onClick
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = MaterialTheme.colorScheme.onBackground
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = liquidGlassStrongContentColor(MaterialTheme.colorScheme.onSurfaceVariant)
        )
    }
}

/**
 * 首页今日代理流量格：纯展示，只显示今日走代理的流量总数（上传 + 下载），
 * 不可点、不跳转。数字和两侧按钮的圆形图标同高（48dp），标签和两侧按钮的
 * 标签同字号（labelSmall）同色；数字字号按定稿预览图取 18sp。
 */
@Composable
private fun TodayProxyTrafficCell(
    proxyTotalText: String,
    label: String
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier.height(48.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = proxyTotalText,
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = liquidGlassStrongContentColor(MaterialTheme.colorScheme.onSurfaceVariant)
        )
    }
}
