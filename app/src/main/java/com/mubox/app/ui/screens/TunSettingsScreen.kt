package com.mubox.app.ui.screens

import com.mubox.app.R
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.IpVersionMode
import com.mubox.app.model.TrafficCaptureMode
import com.mubox.app.model.RuleType
import com.mubox.app.model.VpnAppMode
import com.mubox.app.model.VpnRouteMode
import com.mubox.app.ui.components.AppMultiSelectDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.InputDialog
import com.mubox.app.ui.components.SettingItem
import com.mubox.app.ui.components.SettingSwitchItem
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.repository.InstalledAppsRepository
import com.mubox.app.ui.navigation.Screen
import com.mubox.app.viewmodel.SettingsViewModel
import com.mubox.app.viewmodel.PerAppPolicyApplyState
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor

@OptIn(ExperimentalMaterial3Api::class)
@Suppress("LongMethod", "CognitiveComplexMethod", "CyclomaticComplexMethod")
@Composable
fun TunSettingsScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel()
) {
    val scrollState = rememberScrollState()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val perAppApplyState by settingsViewModel.perAppPolicyApplyState.collectAsStateWithLifecycle()
    val rootCapabilityError by settingsViewModel.rootCapabilityError.collectAsStateWithLifecycle()
    val perAppApplying = perAppApplyState is PerAppPolicyApplyState.Applying

    val context = LocalContext.current
    val installedAppsRepo = remember { InstalledAppsRepository.getInstance(context) }
    val installedApps by installedAppsRepo.appItems.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) {
        if (installedAppsRepo.needsLoading()) {
            installedAppsRepo.loadApps()
        }
    }

    val installedPackageNames = remember(installedApps) {
        installedApps.map { it.packageName }.toSet()
    }

    // Dialog States
    var showCaptureModeDialog by remember { mutableStateOf(false) }
    var showIpVersionDialog by remember { mutableStateOf(false) }
    var showMtuDialog by remember { mutableStateOf(false) }
    var showRouteModeDialog by remember { mutableStateOf(false) }
    var showRouteCidrsDialog by remember { mutableStateOf(false) }
    var showAppModeDialog by remember { mutableStateOf(false) }
    var showAllowlistDialog by remember { mutableStateOf(false) }
    var showBlocklistDialog by remember { mutableStateOf(false) }

    if (showCaptureModeDialog) {
        val options = TrafficCaptureMode.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.tun_settings_capture_mode),
            options = options,
            selectedIndex = TrafficCaptureMode.entries
                .indexOf(settings.resolvedTrafficCaptureMode())
                .coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setTrafficCaptureMode(TrafficCaptureMode.entries[index])
                showCaptureModeDialog = false
            },
            onDismiss = { showCaptureModeDialog = false }
        )
    }

    if (showIpVersionDialog) {
        val options = IpVersionMode.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.tun_settings_ip_version_mode),
            options = options,
            selectedIndex = IpVersionMode.entries.indexOf(settings.ipVersionMode).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setIpVersionMode(IpVersionMode.entries[index])
                showIpVersionDialog = false
            },
            onDismiss = { showIpVersionDialog = false }
        )
    }

    if (showMtuDialog) {
        InputDialog(
            title = stringResource(R.string.tun_settings_mtu),
            initialValue = settings.tunMtu.toString(),
            onConfirm = {
                it.toIntOrNull()?.let { mtu -> settingsViewModel.setTunMtu(mtu) }
                showMtuDialog = false
            },
            onDismiss = { showMtuDialog = false }
        )
    }

    if (showRouteModeDialog) {
        val options = VpnRouteMode.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.tun_settings_route_mode),
            options = options,
            selectedIndex = VpnRouteMode.entries.indexOf(settings.vpnRouteMode).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setVpnRouteMode(VpnRouteMode.entries[index])
                showRouteModeDialog = false
            },
            onDismiss = { showRouteModeDialog = false }
        )
    }

    if (showRouteCidrsDialog) {
        InputDialog(
            title = stringResource(R.string.tun_settings_route_cidrs),
            initialValue = settings.vpnRouteIncludeCidrs,
            placeholder = "e.g.\n0.0.0.0/0\n10.0.0.0/8",
            singleLine = false,
            minLines = 4,
            maxLines = 8,
            onConfirm = {
                settingsViewModel.setVpnRouteIncludeCidrs(it)
                showRouteCidrsDialog = false
            },
            onDismiss = { showRouteCidrsDialog = false }
        )
    }

    if (showAppModeDialog) {
        val options = VpnAppMode.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.tun_settings_app_mode),
            options = options,
            selectedIndex = VpnAppMode.entries.indexOf(settings.vpnAppMode).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setVpnAppMode(VpnAppMode.entries[index])
                showAppModeDialog = false
            },
            onDismiss = { showAppModeDialog = false }
        )
    }

    if (showAllowlistDialog) {
        val selected = settings.vpnAllowlist
            .split("\n", "\r", ",", ";", " ", "\t")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        AppMultiSelectDialog(
            title = stringResource(R.string.tun_settings_select_allowlist_apps),
            selectedPackages = selected,
            enableQuickSelectCommonApps = true,
            onConfirm = { packages ->
                settingsViewModel.setVpnAllowlist(packages.joinToString("\n"))
                showAllowlistDialog = false
            },
            onDismiss = { showAllowlistDialog = false }
        )
    }

    if (showBlocklistDialog) {
        val selected = settings.vpnBlocklist
            .split("\n", "\r", ",", ";", " ", "\t")
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSet()

        AppMultiSelectDialog(
            title = stringResource(R.string.tun_settings_select_blocklist_apps),
            selectedPackages = selected,
            enableQuickSelectCommonApps = true,
            quickSelectExcludeCommonApps = true,
            onConfirm = { packages ->
                settingsViewModel.setVpnBlocklist(packages.joinToString("\n"))
                showBlocklistDialog = false
            },
            onDismiss = { showBlocklistDialog = false }
        )
    }

    FloatingPageLayout(
        title = stringResource(R.string.tun_settings_title),
        onBack = { navController.popBackStack() }
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .verticalScroll(scrollState)
                    .padding(
                        start = 16.dp,
                        top = contentTopPadding + 16.dp,
                        end = 16.dp,
                        bottom = 16.dp
                    )
                    .navigationBarsPadding()
            ) {
                // Mode gating: TUN inbound options are only consumed in VPN
                // mode; per-app lists apply in VPN + ROOT but not PROXY_ONLY.
                // Grey out what the current mode ignores, with a subtitle
                // saying so, instead of accepting edits that only earn a
                // restart toast.
                val captureMode = settings.resolvedTrafficCaptureMode()
                val isVpnMode = captureMode == TrafficCaptureMode.VPN
                val appListSupported = captureMode != TrafficCaptureMode.PROXY_ONLY
                val vpnOnlySubtitle = if (isVpnMode) {
                    null
                } else {
                    stringResource(R.string.settings_mode_vpn_only_subtitle)
                }
                val appListUnsupportedSubtitle = if (appListSupported) {
                    null
                } else {
                    stringResource(R.string.settings_mode_app_list_unsupported_subtitle)
                }
                StandardCard {
                    SettingItem(
                        title = stringResource(R.string.tun_settings_capture_mode),
                        value = stringResource(settings.resolvedTrafficCaptureMode().displayNameRes),
                        onClick = { showCaptureModeDialog = true }
                    )
                    if (settings.resolvedTrafficCaptureMode() == TrafficCaptureMode.ROOT_TRANSPARENT) {
                        SettingItem(
                            title = stringResource(R.string.root_mode_dns_title),
                            value = stringResource(R.string.root_mode_dns_subtitle)
                        )
                    }
                    if (rootCapabilityError.isNotBlank()) {
                        SettingItem(
                            title = stringResource(R.string.root_mode_capability_failed),
                            value = rootCapabilityError
                        )
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                StandardCard {
                    SettingItem(
                        title = stringResource(R.string.tun_settings_ip_version_mode),
                        value = stringResource(settings.ipVersionMode.displayNameRes),
                        onClick = { showIpVersionDialog = true }
                    )
                    SettingSwitchItem(
                        title = stringResource(R.string.tun_settings_mtu_auto),
                        subtitle = vpnOnlySubtitle
                            ?: stringResource(R.string.tun_settings_mtu_auto_subtitle),
                        checked = settings.tunMtuAuto,
                        enabled = isVpnMode,
                        onCheckedChange = { settingsViewModel.setTunMtuAuto(it) }
                    )
                    SettingItem(
                        title = stringResource(R.string.tun_settings_mtu),
                        subtitle = vpnOnlySubtitle,
                        value = if (settings.tunMtuAuto) {
                            stringResource(R.string.common_auto)
                        } else {
                            settings.tunMtu.toString()
                        },
                        enabled = isVpnMode && !settings.tunMtuAuto,
                        onClick = { showMtuDialog = true }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                StandardCard {
                    SettingSwitchItem(
                        title = stringResource(R.string.tun_settings_auto_route),
                        subtitle = vpnOnlySubtitle
                            ?: stringResource(R.string.tun_settings_auto_route_subtitle),
                        checked = settings.autoRoute,
                        enabled = isVpnMode,
                        onCheckedChange = { settingsViewModel.setAutoRoute(it) }
                    )
                    SettingSwitchItem(
                        title = stringResource(R.string.tun_settings_strict_route),
                        subtitle = vpnOnlySubtitle
                            ?: stringResource(R.string.tun_settings_strict_route_subtitle),
                        checked = settings.strictRoute,
                        enabled = isVpnMode,
                        onCheckedChange = { settingsViewModel.setStrictRoute(it) }
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                val cidrCount = settings.vpnRouteIncludeCidrs
                    .split("\n", "\r", ",", ";", " ", "\t")
                    .map { it.trim() }
                    .count { it.isNotEmpty() }
                val allowCount = settings.vpnAllowlist
                    .split("\n", "\r", ",", ";", " ", "\t")
                    .map { it.trim() }
                    .count { it.isNotEmpty() && (installedPackageNames.isEmpty() || it in installedPackageNames) }
                val blockCount = settings.vpnBlocklist
                    .split("\n", "\r", ",", ";", " ", "\t")
                    .map { it.trim() }
                    .count { it.isNotEmpty() && (installedPackageNames.isEmpty() || it in installedPackageNames) }

                StandardCard {
                    SettingItem(
                        title = stringResource(R.string.tun_settings_route_mode),
                        subtitle = vpnOnlySubtitle,
                        value = stringResource(settings.vpnRouteMode.displayNameRes),
                        enabled = isVpnMode,
                        onClick = { showRouteModeDialog = true }
                    )
                    SettingItem(
                        title = stringResource(R.string.tun_settings_route_cidrs),
                        subtitle = vpnOnlySubtitle,
                        value = if (settings.vpnRouteMode == VpnRouteMode.CUSTOM) {
                            pluralStringResource(R.plurals.tun_settings_route_cidrs_configured, cidrCount, cidrCount)
                        } else {
                            "-"
                        },
                        enabled = isVpnMode && settings.vpnRouteMode == VpnRouteMode.CUSTOM,
                        onClick = { if (settings.vpnRouteMode == VpnRouteMode.CUSTOM) showRouteCidrsDialog = true }
                    )
                    SettingItem(
                        title = stringResource(R.string.tun_settings_app_mode),
                        subtitle = appListUnsupportedSubtitle,
                        value = stringResource(settings.vpnAppMode.displayNameRes),
                        enabled = appListSupported && !perAppApplying,
                        onClick = { showAppModeDialog = true }
                    )
                    when (settings.vpnAppMode) {
                        VpnAppMode.ALL -> SettingItem(
                            title = stringResource(R.string.tun_settings_effective_scope),
                            subtitle = appListUnsupportedSubtitle,
                            value = stringResource(R.string.tun_settings_all_apps_captured),
                            enabled = appListSupported
                        )
                        VpnAppMode.ALLOWLIST -> {
                            SettingSwitchItem(
                                title = stringResource(R.string.tun_settings_follow_new_apps),
                                subtitle = appListUnsupportedSubtitle
                                    ?: stringResource(R.string.tun_settings_follow_allowlist_subtitle),
                                checked = settings.autoIncludeNewAppsInPerAppRules,
                                enabled = appListSupported && !perAppApplying,
                                onCheckedChange = settingsViewModel::setAutoIncludeNewAppsInPerAppRules
                            )
                            SettingItem(
                                title = stringResource(R.string.tun_settings_allowlist),
                                subtitle = appListUnsupportedSubtitle,
                                value = pluralStringResource(R.plurals.tun_settings_allowlist_configured, allowCount, allowCount),
                                enabled = appListSupported && !perAppApplying,
                                onClick = { showAllowlistDialog = true }
                            )
                        }
                        VpnAppMode.BLOCKLIST -> {
                            SettingSwitchItem(
                                title = stringResource(R.string.tun_settings_follow_new_apps),
                                subtitle = appListUnsupportedSubtitle
                                    ?: stringResource(R.string.tun_settings_follow_blocklist_subtitle),
                                checked = settings.autoIncludeNewAppsInPerAppRules,
                                enabled = appListSupported && !perAppApplying,
                                onCheckedChange = settingsViewModel::setAutoIncludeNewAppsInPerAppRules
                            )
                            SettingItem(
                                title = stringResource(R.string.tun_settings_blocklist),
                                subtitle = appListUnsupportedSubtitle,
                                value = pluralStringResource(R.plurals.tun_settings_blocklist_configured, blockCount, blockCount),
                                enabled = appListSupported && !perAppApplying,
                                onClick = { showBlocklistDialog = true }
                            )
                        }
                    }
                    when (perAppApplyState) {
                        is PerAppPolicyApplyState.Applying -> SettingItem(
                            title = stringResource(R.string.tun_settings_effective_scope),
                            value = stringResource(R.string.tun_settings_policy_applying)
                        )
                        is PerAppPolicyApplyState.Failed -> SettingItem(
                            title = stringResource(R.string.tun_settings_effective_scope),
                            value = stringResource(R.string.tun_settings_policy_apply_failed),
                            onClick = settingsViewModel::retryPerAppPolicyApply
                        )
                        PerAppPolicyApplyState.Idle -> Unit
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // 分流规则（自路由设置移入）：应用分流 + 域名分流。
                // 计数读全部规则（含已停用），避免停用规则在入口处读不全。
                val domainRuleCount = settings.customRules.count {
                    it.type == RuleType.DOMAIN ||
                        it.type == RuleType.DOMAIN_SUFFIX ||
                        it.type == RuleType.DOMAIN_KEYWORD
                }
                Text(
                    text = stringResource(R.string.tun_settings_split_rules),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                )
                StandardCard {
                    SettingItem(
                        title = stringResource(R.string.routing_settings_app_routing),
                        value = pluralStringResource(
                            R.plurals.routing_settings_app_routing_rules,
                            settings.appGroups.size,
                            settings.appGroups.size
                        ),
                        onClick = { navController.navigate(Screen.CustomRules.createRoute("app")) }
                    )
                    SettingItem(
                        title = stringResource(R.string.routing_settings_domain_routing),
                        value = pluralStringResource(
                            R.plurals.routing_settings_app_routing_rules,
                            domainRuleCount,
                            domainRuleCount
                        ),
                        onClick = { navController.navigate(Screen.CustomRules.createRoute("domain")) }
                    )
                }
            }
        }
    }
}
