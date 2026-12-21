package com.mubox.app.ui.screens

import com.mubox.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.*
import com.mubox.app.repository.InstalledAppsRepository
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
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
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
 * 应用分流合并名单（不含顶栏/脚手架），供 AppRoutingScreen 薄壳与
 * CustomRulesScreen 的「应用分流」标签复用。新增分组对话框的显隐由调用方
 * 通过 showAddDialog / onAddDialogChange 控制。
 *
 * 名单是唯一的展示面：原「应用分组规则」卡片区块已删除，分组里的应用
 * 全部展开进名单逐行显示（带「原<分组名>」小标签）。存储不变——
 * appGroups / vpnBlocklist / vpnAllowlist 原样保留，配置生成路径不变，
 * 因此改版前后逐 APP 出口等价；行状态由 [classifyMergedAppExit] 按与
 * 配置生成相同的规则判定（接管范围、智能/全局模式、分组启用与默认
 * 出口），不出现显示直连实际代理。逐行改出口时只把该应用从原分组
 * 摘出（其余成员与分组出口不变），不迁移、不删除整组数据。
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

    // 合并名单：搜索/筛选/指定出口对话框状态。
    var mergedQuery by remember { mutableStateOf("") }
    var mergedFilter by remember { mutableStateOf("all") }
    // 排除系统应用：只影响名单显示，不触碰 appGroups/vpnBlocklist/
    // appRules 存储与直连/指定计数口径；开关状态持久化，下次进入保留。
    val uiPrefs = remember(context) {
        context.getSharedPreferences("app_routing_ui", android.content.Context.MODE_PRIVATE)
    }
    var excludeSystemApps by remember {
        mutableStateOf(uiPrefs.getBoolean("exclude_system_apps", false))
    }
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

    // 全部已安装应用（含系统应用，不含自身），搜索与名单都读这一份。
    val installedApps by installedAppsViewModel.appItems.collectAsStateWithLifecycle()
    val inventoryState by installedAppsViewModel.loadingState.collectAsStateWithLifecycle()
    // 接管范围与配置生成同源：PerAppVpnScopeResolver 含共享 UID 展开，
    // 与 ConfigRepository.filterVpnCapturedPackages 的判定一致。
    // 清单未就绪时 installedApps 为空、名单只显示加载提示，不会把
    // 未知状态误报成直连。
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

    // ---- 合并名单数据与动作 ----
    // 直连 = 原排除语义：BLOCKLIST 模式进 vpnBlocklist（Builder exclusion，
    // 不进 VPN）；ALLOWLIST 模式移出 allowlist；ALL 模式切到 BLOCKLIST
    // 只排除该应用、其余仍全部接管。代理 = 反向操作进 VPN 走当前节点。
    // 指定节点/配置/拦截 = 单应用 AppGroup（outboundMode NODE/PROFILE/
    // BLOCK，outboundValue 存节点指纹 id，改名不失效）；配置生成会把
    // 指定节点拉入 outbounds，节点失效时严格报错，绝不静默直连/改走
    // 主节点。写入单应用分组时 upsertExclusiveAppGroup 会把该应用从
    // 原多应用分组原子摘出，其余成员不变。
    fun parsePackages(raw: String): LinkedHashSet<String> = raw
        .split("\n", "\r", ",", ";", " ", "\t")
        .map { it.trim() }.filter { it.isNotEmpty() }
        .toCollection(linkedSetOf())
    val blocklistPackages = parsePackages(settings.vpnBlocklist)
    val allowlistPackages = parsePackages(settings.vpnAllowlist)
    // 存储层 normalizeExclusiveAppAssignments 保证一个包最多在一个分组
    // （重复时后写者胜），这里同样后写覆盖，与归一化结果一致；停用
    // 分组也保留映射，用于「原<分组名>（已停用）」标签与摘出动作，
    // 但分类时停用分组不生效（与配置生成 filter(enabled) 一致）。
    val groupByPackage = remember(settings.appGroups) {
        buildMap<String, AppGroup> {
            settings.appGroups.forEach { group ->
                group.apps.forEach { app -> put(app.packageName, group) }
            }
        }
    }
    val ruleByPackage = remember(settings.appRules) {
        settings.appRules.associateBy { it.packageName }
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
    // 只摘出这一个应用：单应用分组整组删除（即该应用的指定出口）；
    // 多应用分组保留其余成员与原出口，数据不丢。
    fun detachFromGroup(packageName: String) {
        val group = groupByPackage[packageName] ?: return
        if (group.apps.size <= 1) {
            settingsViewModel.deleteAppGroup(group.id)
        } else {
            settingsViewModel.updateAppGroup(
                group.copy(apps = group.apps.filterNot { it.packageName == packageName })
            )
        }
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
    fun setAppDirect(app: InstalledAppUi) {
        detachFromGroup(app.packageName)
        setDirect(app.packageName)
    }
    fun setAppProxy(app: InstalledAppUi) {
        detachFromGroup(app.packageName)
        ensureCaptured(app.packageName)
    }

    val exitByPackage = remember(
        installedApps, capturedPackages, settings.routingMode, groupByPackage, ruleByPackage
    ) {
        installedApps.associate { app ->
            app.packageName to classifyMergedAppExit(
                captured = app.packageName in capturedPackages,
                routingMode = settings.routingMode,
                group = groupByPackage[app.packageName],
                rule = ruleByPackage[app.packageName]
            )
        }
    }
    val directCount = exitByPackage.values.count { it.category.isDirect }
    val specifiedCount = exitByPackage.values.count {
        it.category == MergedAppExitCategory.SPECIFIED
    }
    // isSystemApp 由 repository 按 FLAG_SYSTEM 判定；更新过的系统应用
    // 同时带 FLAG_UPDATED_SYSTEM_APP 且保留 FLAG_SYSTEM，仍算系统应用。
    val hiddenSystemCount = remember(installedApps) {
        installedApps.count { it.isSystemApp }
    }
    val mergedApps = remember(
        installedApps, mergedQuery, mergedFilter, exitByPackage, groupByPackage,
        excludeSystemApps
    ) {
        installedApps.filter { app ->
            if (excludeSystemApps && app.isSystemApp) return@filter false
            val groupName = groupByPackage[app.packageName]
                ?.takeIf { it.apps.size > 1 }?.name
            val matchesQuery = mergedQuery.isBlank() ||
                app.appName.contains(mergedQuery, ignoreCase = true) ||
                app.packageName.contains(mergedQuery, ignoreCase = true) ||
                groupName?.contains(mergedQuery, ignoreCase = true) == true
            val category = exitByPackage[app.packageName]?.category
            val matchesFilter = when (mergedFilter) {
                "direct" -> category?.isDirect == true
                "proxy" -> category == MergedAppExitCategory.PROXY_CURRENT
                "specified" -> category == MergedAppExitCategory.SPECIFIED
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
                            setAppProxy(specifying)
                            specifyingApp = null
                        }) { Text(stringResource(R.string.app_merged_follow_current)) }
                    }
                    item {
                        TextButton(onClick = {
                            setAppDirect(specifying)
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
                    if (profiles.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                stringResource(R.string.app_merged_specify_profile),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                        items(profiles) { profile ->
                            val selected = groupByPackage[specifying.packageName]
                                ?.let {
                                    it.outboundMode == RuleSetOutboundMode.PROFILE &&
                                        it.outboundValue == profile.id
                                } == true
                            TextButton(onClick = {
                                ensureCaptured(specifying.packageName)
                                upsertSingleAppGroup(
                                    specifying, RuleSetOutboundMode.PROFILE, profile.id
                                )
                                specifyingApp = null
                            }) {
                                Text((if (selected) "✓ " else "") + profile.name)
                            }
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
                // 刷新：强制重读全部已安装应用（repository 全量扫描，含
                // 系统/无启动器应用），新装应用随之进入名单、计数重算；
                // 直连/指定节点等已存设置不触碰。刷新中按钮禁用防连点。
                val isRefreshingApps =
                    inventoryState is InstalledAppsRepository.LoadingState.Loading
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    OutlinedTextField(
                        value = mergedQuery,
                        onValueChange = { mergedQuery = it },
                        label = { Text(stringResource(R.string.app_merged_search_hint)) },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        val spinTransition = rememberInfiniteTransition(label = "appRefreshSpin")
                        val spinDegrees by spinTransition.animateFloat(
                            initialValue = 0f,
                            targetValue = 360f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(900, easing = LinearEasing),
                                repeatMode = RepeatMode.Restart
                            ),
                            label = "appRefreshDegrees"
                        )
                        IconButton(
                            onClick = { installedAppsViewModel.reloadApps() },
                            enabled = !isRefreshingApps,
                            modifier = Modifier
                                .background(
                                    color = MaterialTheme.colorScheme.primary,
                                    shape = CircleShape
                                )
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = stringResource(R.string.common_refresh),
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.graphicsLayer {
                                    rotationZ = if (isRefreshingApps) spinDegrees else 0f
                                }
                            )
                        }
                        Text(
                            text = stringResource(
                                if (isRefreshingApps) R.string.app_merged_refreshing
                                else R.string.common_refresh
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (isRefreshingApps) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(
                            R.string.app_merged_refreshing_status, installedApps.size
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    listOf(
                        "all" to stringResource(R.string.app_merged_filter_all),
                        "direct" to stringResource(R.string.app_merged_filter_direct, directCount),
                        "proxy" to stringResource(R.string.app_merged_filter_proxy),
                        "specified" to stringResource(
                            R.string.app_merged_filter_specified, specifiedCount
                        )
                    ).forEach { (key, label) ->
                        if (mergedFilter == key) {
                            Button(onClick = { mergedFilter = key }) { Text(label) }
                        } else {
                            OutlinedButton(onClick = { mergedFilter = key }) { Text(label) }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                // 排除系统应用胶囊按钮（刘确认不要开关）：点一下屏蔽
                // 系统应用，再点恢复；只隐藏显示，原直连/指定设置保留
                // 不丢失，计数口径不变，状态持久化。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    val toggleExcludeSystem = {
                        val next = !excludeSystemApps
                        excludeSystemApps = next
                        uiPrefs.edit()
                            .putBoolean("exclude_system_apps", next)
                            .apply()
                    }
                    if (excludeSystemApps) {
                        Button(onClick = toggleExcludeSystem) {
                            Text(
                                text = stringResource(
                                    R.string.app_merged_exclude_system_on,
                                    hiddenSystemCount
                                )
                            )
                        }
                    } else {
                        OutlinedButton(onClick = toggleExcludeSystem) {
                            Text(
                                text = stringResource(
                                    R.string.app_merged_exclude_system
                                )
                            )
                        }
                    }
                    Text(
                        text = stringResource(
                            if (excludeSystemApps) {
                                R.string.app_merged_exclude_system_restore_hint
                            } else {
                                R.string.app_merged_exclude_system_off
                            }
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                // 新安装应用跟随规则：与 TUN 设置里同一开关同一存储，
                // 副标题按当前接管模式说明新应用实际落点。
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.tun_settings_follow_new_apps),
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = stringResource(
                                when (settings.vpnAppMode) {
                                    VpnAppMode.ALLOWLIST ->
                                        R.string.tun_settings_follow_allowlist_subtitle
                                    VpnAppMode.BLOCKLIST ->
                                        R.string.tun_settings_follow_blocklist_subtitle
                                    VpnAppMode.ALL ->
                                        R.string.tun_settings_all_apps_captured
                                }
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (settings.vpnAppMode != VpnAppMode.ALL) {
                        Switch(
                            checked = settings.autoIncludeNewAppsInPerAppRules,
                            onCheckedChange = settingsViewModel::setAutoIncludeNewAppsInPerAppRules
                        )
                    }
                }
                if (settings.routingMode == RoutingMode.GLOBAL_PROXY) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.app_merged_global_mode_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            if (installedApps.isEmpty()) {
                item {
                    Text(
                        text = when (val inventory = inventoryState) {
                            is InstalledAppsRepository.LoadingState.Error ->
                                inventory.message
                            else -> stringResource(R.string.app_merged_loading_apps)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else if (mergedApps.isEmpty()) {
                item {
                    Text(
                        text = stringResource(R.string.app_merged_empty_result),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            items(mergedApps, key = { it.packageName }) { app ->
                val group = groupByPackage[app.packageName]
                val exit = exitByPackage[app.packageName]
                    ?: classifyMergedAppExit(
                        captured = app.packageName in capturedPackages,
                        routingMode = settings.routingMode,
                        group = group,
                        rule = ruleByPackage[app.packageName]
                    )
                val stateText = when (exit.category) {
                    MergedAppExitCategory.DIRECT_OUTSIDE_VPN ->
                        stringResource(R.string.app_merged_state_direct)
                    MergedAppExitCategory.DIRECT_IN_VPN ->
                        stringResource(R.string.app_merged_state_direct_in_vpn)
                    MergedAppExitCategory.PROXY_CURRENT ->
                        stringResource(R.string.app_merged_state_proxy)
                    MergedAppExitCategory.SPECIFIED -> {
                        val mode = exit.mode ?: RuleSetOutboundMode.PROXY
                        if (mode == RuleSetOutboundMode.BLOCK) {
                            stringResource(R.string.outbound_tag_block) + " ›"
                        } else {
                            stringResource(
                                R.string.app_merged_state_specified,
                                resolveOutboundText(mode, exit.value, allNodes, profiles)
                            ) + " ›"
                        }
                    }
                }
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AppIconSmall(icon = rememberRoutingAppIcon(app.packageName, loadAppIcon))
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                app.appName,
                                style = MaterialTheme.typography.bodyLarge,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                app.packageName + " · " + stateText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (group != null && group.apps.size > 1) {
                            Text(
                                text = stringResource(
                                    if (group.enabled) {
                                        R.string.app_merged_origin_group
                                    } else {
                                        R.string.app_merged_origin_group_disabled
                                    },
                                    group.name
                                ),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                modifier = Modifier
                                    .background(
                                        MaterialTheme.colorScheme.surfaceVariant,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (exit.category.isDirect) {
                            Button(onClick = { setAppDirect(app) }) {
                                Text(stringResource(R.string.app_merged_filter_direct_plain))
                            }
                        } else {
                            OutlinedButton(onClick = { setAppDirect(app) }) {
                                Text(stringResource(R.string.app_merged_filter_direct_plain))
                            }
                        }
                        if (exit.category == MergedAppExitCategory.PROXY_CURRENT) {
                            Button(onClick = { setAppProxy(app) }) {
                                Text(stringResource(R.string.app_merged_filter_proxy))
                            }
                        } else {
                            OutlinedButton(onClick = { setAppProxy(app) }) {
                                Text(stringResource(R.string.app_merged_filter_proxy))
                            }
                        }
                        if (exit.category == MergedAppExitCategory.SPECIFIED) {
                            Button(onClick = { specifyingApp = app }) {
                                Text(stringResource(R.string.app_merged_specify_entry))
                            }
                        } else {
                            TextButton(onClick = { specifyingApp = app }) {
                                Text(stringResource(R.string.app_merged_specify_entry))
                            }
                        }
                    }
                }
            }
            item {
                Text(
                    text = stringResource(R.string.app_merged_system_component_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

/** 合并名单行出口类别，与配置生成的实际出口一一对应。 */
internal enum class MergedAppExitCategory {
    /** 未被 VPN 接管（排除/不在允许列表/共享 UID 被排除）：直连，不进 VPN。 */
    DIRECT_OUTSIDE_VPN,

    /** 被接管且应用规则出口为直连：流量进 TUN 后走 direct 出口。 */
    DIRECT_IN_VPN,

    /** 被接管且无指定出口（或全局代理模式）：跟随当前节点。 */
    PROXY_CURRENT,

    /** 被接管且应用规则指定节点/配置/拦截。 */
    SPECIFIED;

    val isDirect: Boolean
        get() = this == DIRECT_OUTSIDE_VPN || this == DIRECT_IN_VPN
}

internal data class MergedAppExit(
    val category: MergedAppExitCategory,
    val mode: RuleSetOutboundMode? = null,
    val value: String? = null
)

/**
 * 行状态判定，与配置生成同源，逐项对应：
 * - 未接管（[captured] 含共享 UID 展开）→ 配置里不生成该应用的
 *   路由规则、Builder 不接管，实际直连不进 VPN；分组规则此时不
 *   生效（filterVpnCapturedPackages 先过滤），不能显示指定节点。
 * - 全局代理（routingMode != RULE）→ shouldApplyCustomAndAppRules
 *   为 false，应用规则整段不生成，被接管应用统一走当前节点；
 *   不能把分组直连显示成直连（实际代理）。
 * - 智能分流 + 启用分组 → 分组出口；outboundMode 为空时分组默认
 *   直连（resolveAppGroupOutboundMode），单应用规则默认代理
 *   （resolveAppRuleOutboundMode）。停用分组/规则不生效。
 * 存储层保证分组与单应用规则互斥且一个包最多在一个分组，分组
 * 优先只是防御性顺序，正常数据下两者不会同时命中。
 */
internal fun classifyMergedAppExit(
    captured: Boolean,
    routingMode: RoutingMode,
    group: AppGroup?,
    rule: AppRule?
): MergedAppExit {
    if (!captured) return MergedAppExit(MergedAppExitCategory.DIRECT_OUTSIDE_VPN)
    if (routingMode != RoutingMode.RULE) {
        return MergedAppExit(MergedAppExitCategory.PROXY_CURRENT)
    }
    val mode: RuleSetOutboundMode
    val value: String?
    when {
        group != null && group.enabled -> {
            mode = group.outboundMode ?: RuleSetOutboundMode.DIRECT
            value = group.outboundValue
        }
        rule != null && rule.enabled -> {
            mode = rule.outboundMode ?: RuleSetOutboundMode.PROXY
            value = rule.outboundValue
        }
        else -> return MergedAppExit(MergedAppExitCategory.PROXY_CURRENT)
    }
    return when (mode) {
        RuleSetOutboundMode.DIRECT ->
            MergedAppExit(MergedAppExitCategory.DIRECT_IN_VPN, mode, value)
        RuleSetOutboundMode.PROXY ->
            MergedAppExit(MergedAppExitCategory.PROXY_CURRENT, mode, value)
        RuleSetOutboundMode.NODE,
        RuleSetOutboundMode.PROFILE,
        RuleSetOutboundMode.BLOCK ->
            MergedAppExit(MergedAppExitCategory.SPECIFIED, mode, value)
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
