package com.mubox.app.ui.screens

import android.graphics.Bitmap
import com.mubox.app.R
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.*
import com.mubox.app.repository.InstalledAppsRepository
import com.mubox.app.ui.components.ConfirmDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.rememberLocalNetworkPermissionRequest
import com.mubox.app.ui.theme.Neutral500
import com.mubox.app.viewmodel.InstalledAppsViewModel
import com.mubox.app.viewmodel.NodesViewModel
import com.mubox.app.viewmodel.ProfilesViewModel
import com.mubox.app.viewmodel.SettingsViewModel
import com.mubox.app.ui.theme.liquidGlassEmptyStatePanel
import com.mubox.app.ui.theme.liquidGlassMutedContentColor
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor
import com.mubox.app.utils.LocalNetworkPermission
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoutingScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel(),
    nodesViewModel: NodesViewModel = viewModel(),
    profilesViewModel: ProfilesViewModel = viewModel(),
    installedAppsViewModel: InstalledAppsViewModel = viewModel()
) {
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val appRoutingSupported = settings.resolvedTrafficCaptureMode() != TrafficCaptureMode.PROXY_ONLY

    var showAddGroupDialog by remember { mutableStateOf(false) }

    FloatingPageLayout(
        title = stringResource(R.string.app_rules_title),
        onBack = { navController.popBackStack() },
        actions = {
            if (appRoutingSupported) {
                IconButton(onClick = { showAddGroupDialog = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = stringResource(R.string.common_add), tint = MaterialTheme.colorScheme.onBackground)
                }
            }
        }
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { padding ->
            AppRoutingContent(
                settingsViewModel = settingsViewModel,
                nodesViewModel = nodesViewModel,
                profilesViewModel = profilesViewModel,
                installedAppsViewModel = installedAppsViewModel,
                showAddDialog = showAddGroupDialog,
                onAddDialogChange = { showAddGroupDialog = it },
                contentTopPadding = contentTopPadding,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            )
        }
    }
}

/**
 * 应用分流列表 + 分组编辑对话框内容（不含顶栏/脚手架），供 AppRoutingScreen
 * 薄壳与 CustomRulesScreen 的「应用分流」标签复用。新增对话框的显隐由调用方
 * 通过 showAddDialog / onAddDialogChange 控制，编辑/删除状态留在内部。
 * PROXY_ONLY 模式下不显示新增入口，只显示不支持提示（与原页一致）。
 */
@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppRoutingContent(
    settingsViewModel: SettingsViewModel = viewModel(),
    nodesViewModel: NodesViewModel = viewModel(),
    profilesViewModel: ProfilesViewModel = viewModel(),
    installedAppsViewModel: InstalledAppsViewModel = viewModel(),
    showAddDialog: Boolean,
    onAddDialogChange: (Boolean) -> Unit,
    contentTopPadding: Dp,
    modifier: Modifier = Modifier
) {
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val appRoutingSupported = settings.resolvedTrafficCaptureMode() != TrafficCaptureMode.PROXY_ONLY
    val context = LocalContext.current
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest()

    var editingGroup by remember { mutableStateOf<AppGroup?>(null) }
    var showDeleteGroupConfirm by remember { mutableStateOf<AppGroup?>(null) }
    // 合并名单（排除列表 + 应用分流）：搜索/筛选/指定出口对话框状态。
    var mergedQuery by remember { mutableStateOf("") }
    var mergedFilter by remember { mutableStateOf("all") }
    var specifyingApp by remember { mutableStateOf<InstalledAppUi?>(null) }

    val allNodes by nodesViewModel.allNodes.collectAsStateWithLifecycle()
    val nodesForSelection by nodesViewModel.filteredAllNodes.collectAsStateWithLifecycle()
    val profiles by profilesViewModel.profiles.collectAsStateWithLifecycle()

    DisposableEffect(Unit) {
        nodesViewModel.setAllNodesUiActive(true)
        onDispose {
            nodesViewModel.setAllNodesUiActive(false)
        }
    }

    LaunchedEffect(Unit) {
        installedAppsViewModel.loadAppsIfNeeded()
    }

    val installedApps by installedAppsViewModel.appItems.collectAsStateWithLifecycle()
    val installedPackageNames by installedAppsViewModel.installedPackageNames.collectAsStateWithLifecycle()
    val inventoryState by installedAppsViewModel.loadingState.collectAsStateWithLifecycle()
    val inventoryAvailable = installedPackageNames.isNotEmpty() ||
        inventoryState is InstalledAppsRepository.LoadingState.Loaded
    val capturedPackages = remember(settings, installedApps, context.packageName) {
        PerAppVpnScopeResolver.resolve(
            policy = PerAppVpnPolicy.from(settings),
            installedApps = installedApps,
            selfPackage = context.packageName
        ).capturedPackages
    }
    val selectableApps = remember(installedApps, capturedPackages) {
        installedApps.filter { it.packageName in capturedPackages }
    }
    val loadAppIcon = remember(installedAppsViewModel) {
        installedAppsViewModel::loadIcon
    }
    val loadAppIcons = remember(installedAppsViewModel) {
        installedAppsViewModel::loadIcons
    }
    val previewPackages = remember(settings.appGroups, inventoryAvailable, capturedPackages) {
        settings.appGroups.asSequence()
            .flatMap { group ->
                group.apps.asSequence()
                    // 清单未就绪时按已存分组原样读，未知不等于未接管，
                    // 否则应用分流会读不全（图标/计数先空后补）。
                    .filter { !inventoryAvailable || it.packageName in capturedPackages }
                    .take(8)
            }
            .map(AppInfo::packageName)
            .distinct()
            .toList()
    }
    var previewIcons by remember { mutableStateOf<Map<String, Bitmap>>(emptyMap()) }
    LaunchedEffect(previewPackages, loadAppIcons) {
        previewIcons = loadAppIcons(previewPackages)
    }

    fun saveGroupWithPermissionCheck(group: AppGroup, save: () -> Unit) {
        if (LocalNetworkPermission.requiresLocalNetworkAccess(
                AppSettings(bypassLan = false, appGroups = listOf(group))
            )
        ) {
            requestLocalNetworkPermission(save)
        } else {
            save()
        }
    }

    fun toggleGroupWithPermissionCheck(group: AppGroup) {
        val toggle = { settingsViewModel.toggleAppGroupEnabled(group.id) }
        if (
            !group.enabled &&
            LocalNetworkPermission.requiresLocalNetworkAccess(
                AppSettings(bypassLan = false, appGroups = listOf(group.copy(enabled = true)))
            )
        ) {
            requestLocalNetworkPermission(toggle)
        } else {
            toggle()
        }
    }

    if (showAddDialog) {
        AppGroupEditorDialog(
            installedApps = selectableApps,
            nodes = allNodes,
            nodesForSelection = nodesForSelection,
            profiles = profiles,
            loadIcon = loadAppIcon,
            loadIcons = loadAppIcons,
            onDismiss = { onAddDialogChange(false) },
            onConfirm = { group ->
                saveGroupWithPermissionCheck(group) {
                    settingsViewModel.addAppGroup(group)
                    onAddDialogChange(false)
                }
            }
        )
    }

    if (editingGroup != null) {
        val originalGroup = requireNotNull(editingGroup)
        val dormantApps = if (inventoryAvailable) {
            // 未接管（含已卸载/被排除）的已存应用保存时原样带回，不丢数据。
            originalGroup.apps.filter { it.packageName !in capturedPackages }
        } else {
            emptyList()
        }
        AppGroupEditorDialog(
            initialGroup = originalGroup.copy(
                apps = if (inventoryAvailable) {
                    originalGroup.apps.filter { it.packageName in capturedPackages }
                } else {
                    // 清单未就绪：原样带入已存应用，保存不会把分组清空。
                    originalGroup.apps
                }
            ),
            installedApps = selectableApps,
            nodes = allNodes,
            nodesForSelection = nodesForSelection,
            profiles = profiles,
            loadIcon = loadAppIcon,
            loadIcons = loadAppIcons,
            onDismiss = { editingGroup = null },
            onConfirm = { group ->
                val mergedGroup = group.copy(
                    apps = (dormantApps + group.apps).distinctBy(AppInfo::packageName)
                )
                saveGroupWithPermissionCheck(mergedGroup) {
                    settingsViewModel.updateAppGroup(mergedGroup)
                    editingGroup = null
                }
            }
        )
    }

    val groupToDelete = showDeleteGroupConfirm
    if (groupToDelete != null) {
        ConfirmDialog(
            title = stringResource(R.string.app_groups_delete_title),
            message = stringResource(
                R.string.app_groups_delete_confirm,
                groupToDelete.name,
                groupToDelete.apps.size
            ),
            confirmText = stringResource(R.string.common_delete),
            onConfirm = {
                settingsViewModel.deleteAppGroup(groupToDelete.id)
                showDeleteGroupConfirm = null
            },
            onDismiss = { showDeleteGroupConfirm = null }
        )
    }

    // ---- 合并名单数据与动作 ----
    // 直连 = 原排除语义：BLOCKLIST 模式进 vpnBlocklist（Builder exclusion，
    // 不进 VPN）；ALLOWLIST 模式移出 allowlist；ALL 模式切到 BLOCKLIST
    // 只排除该应用、其余仍全部接管。代理 = 反向操作进 VPN 走当前节点。
    // 指定节点/拦截 = 单应用 AppGroup（outboundMode NODE/BLOCK，
    // outboundValue 存节点指纹 id，改名不失效）；配置生成会把指定节点
    // 拉入 outbounds，节点失效时严格报错，绝不静默直连/改走主节点。
    val policy = PerAppVpnPolicy.from(settings)
    fun parsePackages(raw: String): LinkedHashSet<String> = raw
        .split("\n", "\r", ",", ";", " ", "\t")
        .map { it.trim() }.filter { it.isNotEmpty() }
        .toCollection(linkedSetOf())
    val blocklistPackages = parsePackages(settings.vpnBlocklist)
    val allowlistPackages = parsePackages(settings.vpnAllowlist)
    val groupByPackage = remember(settings.appGroups) {
        buildMap<String, AppGroup> {
            settings.appGroups.filter { it.enabled }.forEach { group ->
                group.apps.forEach { app -> putIfAbsent(app.packageName, group) }
            }
        }
    }
    fun ensureCaptured(packageName: String) {
        when (settings.vpnAppMode) {
            VpnAppMode.BLOCKLIST -> if (packageName in blocklistPackages) {
                settingsViewModel.setVpnBlocklist(
                    (blocklistPackages - packageName).joinToString("\n")
                )
            }
            VpnAppMode.ALLOWLIST -> if (packageName !in allowlistPackages) {
                settingsViewModel.setVpnAllowlist(
                    (allowlistPackages + packageName).joinToString("\n")
                )
            }
            VpnAppMode.ALL -> Unit
        }
    }
    fun setDirect(packageName: String) {
        when (settings.vpnAppMode) {
            VpnAppMode.BLOCKLIST -> if (packageName !in blocklistPackages) {
                settingsViewModel.setVpnBlocklist(
                    (blocklistPackages + packageName).joinToString("\n")
                )
            }
            VpnAppMode.ALLOWLIST -> if (packageName in allowlistPackages) {
                settingsViewModel.setVpnAllowlist(
                    (allowlistPackages - packageName).joinToString("\n")
                )
            }
            VpnAppMode.ALL -> {
                settingsViewModel.setVpnBlocklist(packageName)
                settingsViewModel.setVpnAppMode(VpnAppMode.BLOCKLIST)
            }
        }
    }
    fun removeSingleAppGroup(packageName: String) {
        groupByPackage[packageName]
            ?.takeIf { it.apps.size == 1 }
            ?.let { settingsViewModel.deleteAppGroup(it.id) }
    }
    fun upsertSingleAppGroup(app: InstalledAppUi, mode: RuleSetOutboundMode, value: String?) {
        val existing = groupByPackage[app.packageName]?.takeIf { it.apps.size == 1 }
        val group = AppGroup(
            id = existing?.id ?: java.util.UUID.randomUUID().toString(),
            name = app.appName,
            apps = listOf(AppInfo(app.packageName, app.appName)),
            outboundMode = mode,
            outboundValue = value,
            enabled = true
        )
        if (existing == null) settingsViewModel.addAppGroup(group)
        else settingsViewModel.updateAppGroup(group)
    }
    val directCount = installedApps.count {
        groupByPackage[it.packageName] == null &&
            !policy.captures(it.packageName, context.packageName)
    }
    val ruleAppCount = groupByPackage.keys.count { pkg ->
        installedApps.any { it.packageName == pkg }
    }
    val mergedApps = remember(
        installedApps, mergedQuery, mergedFilter, settings, groupByPackage
    ) {
        installedApps.filter { app ->
            val matchesQuery = mergedQuery.isBlank() ||
                app.appName.contains(mergedQuery, ignoreCase = true) ||
                app.packageName.contains(mergedQuery, ignoreCase = true)
            val group = groupByPackage[app.packageName]
            val captured = policy.captures(app.packageName, context.packageName)
            val matchesFilter = when (mergedFilter) {
                "direct" -> group == null && !captured
                "proxy" -> group == null && captured
                "rule" -> group != null
                else -> true
            }
            matchesQuery && matchesFilter
        }
    }

    val specifying = specifyingApp
    if (specifying != null) {
        AlertDialog(
            onDismissRequest = { specifyingApp = null },
            title = { Text(specifying.appName) },
            text = {
                LazyColumn(modifier = Modifier.height(480.dp)) {
                    item {
                        Text(
                            stringResource(R.string.app_merged_specify_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                    }
                    item {
                        TextButton(onClick = {
                            removeSingleAppGroup(specifying.packageName)
                            ensureCaptured(specifying.packageName)
                            specifyingApp = null
                        }) { Text(stringResource(R.string.app_merged_follow_current)) }
                    }
                    item {
                        TextButton(onClick = {
                            removeSingleAppGroup(specifying.packageName)
                            setDirect(specifying.packageName)
                            specifyingApp = null
                        }) { Text(stringResource(R.string.app_merged_direct_no_vpn)) }
                    }
                    item {
                        TextButton(onClick = {
                            ensureCaptured(specifying.packageName)
                            upsertSingleAppGroup(
                                specifying, RuleSetOutboundMode.BLOCK, null
                            )
                            specifyingApp = null
                        }) { Text(stringResource(R.string.outbound_tag_block)) }
                    }
                    item {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            stringResource(R.string.app_merged_specify_node),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                    items(allNodes) { node ->
                        val selected = groupByPackage[specifying.packageName]
                            ?.let {
                                it.outboundMode == RuleSetOutboundMode.NODE &&
                                    resolveNodeByStoredValue(it.outboundValue, allNodes)?.id == node.id
                            } == true
                        TextButton(onClick = {
                            ensureCaptured(specifying.packageName)
                            upsertSingleAppGroup(
                                specifying, RuleSetOutboundMode.NODE, node.id
                            )
                            specifyingApp = null
                        }) {
                            Text(
                                (if (selected) "✓ " else "") + node.name +
                                    " · " + node.protocolDisplay +
                                    (node.latencyMs?.let { " · ${it}ms" } ?: "")
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { specifyingApp = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    LazyColumn(
        modifier = modifier,
        contentPadding = PaddingValues(
            start = 16.dp,
            top = contentTopPadding + 16.dp,
            end = 16.dp,
            bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        ),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (!appRoutingSupported) {
            item {
                EmptyState(
                    Icons.Rounded.Info,
                    stringResource(R.string.app_routing_proxy_only_unsupported),
                    stringResource(R.string.app_routing_proxy_only_unsupported_hint)
                )
            }
        } else {
            item {
                OutlinedTextField(
                    value = mergedQuery,
                    onValueChange = { mergedQuery = it },
                    label = { Text(stringResource(R.string.app_merged_search_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        "all" to stringResource(R.string.app_merged_filter_all),
                        "direct" to stringResource(R.string.app_merged_filter_direct, directCount),
                        "proxy" to stringResource(R.string.app_merged_filter_proxy),
                        "rule" to stringResource(R.string.app_merged_filter_rule, ruleAppCount)
                    ).forEach { (key, label) ->
                        if (mergedFilter == key) {
                            Button(onClick = { mergedFilter = key }) { Text(label) }
                        } else {
                            OutlinedButton(onClick = { mergedFilter = key }) { Text(label) }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = stringResource(R.string.app_merged_new_app_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            items(mergedApps, key = { it.packageName }) { app ->
                val group = groupByPackage[app.packageName]
                val captured = policy.captures(app.packageName, context.packageName)
                val stateText = when {
                    group != null -> resolveOutboundText(
                        group.outboundMode ?: RuleSetOutboundMode.PROXY,
                        group.outboundValue, allNodes, profiles
                    ) + " ›"
                    !captured -> stringResource(R.string.app_merged_state_direct)
                    else -> stringResource(R.string.app_merged_state_proxy)
                }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(app.appName, style = MaterialTheme.typography.bodyLarge)
                    Text(
                        app.packageName + " · " + stateText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            removeSingleAppGroup(app.packageName)
                            setDirect(app.packageName)
                        }) { Text(stringResource(R.string.app_merged_filter_direct_plain)) }
                        OutlinedButton(onClick = {
                            removeSingleAppGroup(app.packageName)
                            ensureCaptured(app.packageName)
                        }) { Text(stringResource(R.string.app_merged_filter_proxy)) }
                        TextButton(onClick = {
                            if (group != null && group.apps.size > 1) {
                                editingGroup = group
                            } else {
                                specifyingApp = app
                            }
                        }) { Text(stringResource(R.string.app_merged_specify_entry)) }
                    }
                }
            }
            if (settings.appGroups.isNotEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.app_merged_groups_header),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (appRoutingSupported && settings.appGroups.isEmpty()) {
            item {
                EmptyState(
                    Icons.Rounded.Folder,
                    stringResource(R.string.app_rules_empty_groups),
                    stringResource(R.string.app_rules_empty_groups_hint)
                )
            }
        } else if (appRoutingSupported) {
            item {
                Text(
                    text = "经系统组件（WebView/下载器）发出的流量不受排除控制",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            items(settings.appGroups) { group ->
                val effectiveGroup = group.copy(
                    apps = if (inventoryAvailable) {
                        group.apps.filter { it.packageName in capturedPackages }
                    } else {
                        group.apps
                    }
                )
                val mode = group.outboundMode ?: RuleSetOutboundMode.PROXY
                val outboundText = resolveOutboundText(mode, group.outboundValue, allNodes, profiles)
                AppGroupCard(
                    group = effectiveGroup,
                    outboundText = "${stringResource(mode.displayNameRes)} -> $outboundText",
                    icons = previewIcons,
                    onClick = { editingGroup = group },
                    onToggle = { toggleGroupWithPermissionCheck(group) },
                    onDelete = { showDeleteGroupConfirm = group }
                )
            }
        }
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, subtitle: String) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .liquidGlassEmptyStatePanel()
            .padding(32.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                icon,
                contentDescription = null,
                tint = liquidGlassMutedContentColor(Neutral500),
                modifier = Modifier.size(48.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(8.dp))
            Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
        }
    }
}
