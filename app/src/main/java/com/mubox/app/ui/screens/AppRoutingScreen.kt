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
        } else if (settings.appGroups.isEmpty()) {
            item {
                EmptyState(
                    Icons.Rounded.Folder,
                    stringResource(R.string.app_rules_empty_groups),
                    stringResource(R.string.app_rules_empty_groups_hint)
                )
            }
        } else {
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
