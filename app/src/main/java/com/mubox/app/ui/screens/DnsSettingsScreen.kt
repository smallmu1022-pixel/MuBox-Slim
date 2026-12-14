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
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.DnsStrategy
import com.mubox.app.model.forcedDnsStrategy
import com.mubox.app.ui.components.InputDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.SettingItem
import com.mubox.app.ui.components.SettingSwitchItem
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.viewmodel.SettingsViewModel
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DnsSettingsScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel()
) {
    val scrollState = rememberScrollState()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()

    // State for Dialogs
    var showLocalDnsDialog by remember { mutableStateOf(false) }
    var showRemoteDnsDialog by remember { mutableStateOf(false) }
    var showStrategyDialog by remember { mutableStateOf(false) }
    var showRemoteStrategyDialog by remember { mutableStateOf(false) }
    var showDirectStrategyDialog by remember { mutableStateOf(false) }
    var showServerStrategyDialog by remember { mutableStateOf(false) }
    var showCacheDialog by remember { mutableStateOf(false) }
    var showRemoteFallbackDnsDialog by remember { mutableStateOf(false) }
    var showQueryTimeoutDialog by remember { mutableStateOf(false) }

    if (showLocalDnsDialog) {
        InputDialog(
            title = stringResource(R.string.settings_local_dns),
            initialValue = settings.localDns,
            onConfirm = {
                settingsViewModel.setLocalDns(it)
                showLocalDnsDialog = false
            },
            onDismiss = { showLocalDnsDialog = false }
        )
    }

    if (showRemoteDnsDialog) {
        InputDialog(
            title = stringResource(R.string.settings_remote_dns),
            initialValue = settings.remoteDns,
            onConfirm = {
                settingsViewModel.setRemoteDns(it)
                showRemoteDnsDialog = false
            },
            onDismiss = { showRemoteDnsDialog = false }
        )
    }

    if (showStrategyDialog) {
        val options = DnsStrategy.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_strategy),
            options = options,
            selectedIndex = DnsStrategy.entries.indexOf(settings.dnsStrategy).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setDnsStrategy(DnsStrategy.entries[index])
                showStrategyDialog = false
            },
            onDismiss = { showStrategyDialog = false }
        )
    }

    if (showRemoteStrategyDialog) {
        val options = DnsStrategy.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_remote_strategy),
            options = options,
            selectedIndex = DnsStrategy.entries.indexOf(settings.remoteDnsStrategy).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setRemoteDnsStrategy(DnsStrategy.entries[index])
                showRemoteStrategyDialog = false
            },
            onDismiss = { showRemoteStrategyDialog = false }
        )
    }

    if (showDirectStrategyDialog) {
        val options = DnsStrategy.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_direct_strategy),
            options = options,
            selectedIndex = DnsStrategy.entries.indexOf(settings.directDnsStrategy).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setDirectDnsStrategy(DnsStrategy.entries[index])
                showDirectStrategyDialog = false
            },
            onDismiss = { showDirectStrategyDialog = false }
        )
    }

    if (showServerStrategyDialog) {
        val options = DnsStrategy.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_server_strategy),
            options = options,
            selectedIndex = DnsStrategy.entries.indexOf(settings.serverAddressStrategy).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setServerAddressStrategy(DnsStrategy.entries[index])
                showServerStrategyDialog = false
            },
            onDismiss = { showServerStrategyDialog = false }
        )
    }

    if (showCacheDialog) {
        val options = listOf(stringResource(R.string.common_enabled), stringResource(R.string.common_disabled))
        val currentIndex = if (settings.dnsCacheEnabled) 0 else 1
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_cache),
            options = options,
            selectedIndex = currentIndex,
            onSelect = { index ->
                settingsViewModel.setDnsCacheEnabled(index == 0)
                showCacheDialog = false
            },
            onDismiss = { showCacheDialog = false }
        )
    }

    if (showRemoteFallbackDnsDialog) {
        InputDialog(
            title = stringResource(R.string.dns_settings_remote_fallback),
            initialValue = settings.remoteDnsFallbackUrl,
            onConfirm = {
                settingsViewModel.setRemoteDnsFallbackUrl(it)
                showRemoteFallbackDnsDialog = false
            },
            onDismiss = { showRemoteFallbackDnsDialog = false }
        )
    }

    if (showQueryTimeoutDialog) {
        val options = listOf(3, 5, 10).map { stringResource(R.string.dns_settings_query_timeout_seconds, it) }
        SingleSelectDialog(
            title = stringResource(R.string.dns_settings_query_timeout),
            options = options,
            selectedIndex = listOf(3, 5, 10).indexOf(settings.dnsQueryTimeoutSec).coerceAtLeast(0),
            onSelect = { index ->
                settingsViewModel.setDnsQueryTimeoutSec(listOf(3, 5, 10)[index])
                showQueryTimeoutDialog = false
            },
            onDismiss = { showQueryTimeoutDialog = false }
        )
    }

    FloatingPageLayout(
        title = stringResource(R.string.dns_settings_title),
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
                StandardCard {
                    SettingItem(title = stringResource(R.string.settings_local_dns), value = settings.localDns, onClick = { showLocalDnsDialog = true })
                    SettingItem(title = stringResource(R.string.settings_remote_dns), value = settings.remoteDns, onClick = { showRemoteDnsDialog = true })
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Single-stack IP modes override all four strategy selectors
                // at generation time; grey them out and label the strategy
                // that actually takes effect instead of silently ignoring
                // the user's selection.
                val forcedStrategy = settings.ipVersionMode.forcedDnsStrategy
                val strategyOverriddenSubtitle = forcedStrategy?.let {
                    stringResource(
                        R.string.dns_settings_strategy_overridden_subtitle,
                        stringResource(settings.ipVersionMode.displayNameRes),
                        stringResource(it.displayNameRes)
                    )
                }
                StandardCard {
                    SettingItem(title = stringResource(R.string.dns_settings_strategy), subtitle = strategyOverriddenSubtitle, value = stringResource(settings.dnsStrategy.displayNameRes), enabled = forcedStrategy == null, onClick = { showStrategyDialog = true })
                    SettingItem(title = stringResource(R.string.dns_settings_remote_strategy), subtitle = strategyOverriddenSubtitle, value = stringResource(settings.remoteDnsStrategy.displayNameRes), enabled = forcedStrategy == null, onClick = { showRemoteStrategyDialog = true })
                    SettingItem(title = stringResource(R.string.dns_settings_direct_strategy), subtitle = strategyOverriddenSubtitle, value = stringResource(settings.directDnsStrategy.displayNameRes), enabled = forcedStrategy == null, onClick = { showDirectStrategyDialog = true })
                    SettingItem(title = stringResource(R.string.dns_settings_server_strategy), subtitle = strategyOverriddenSubtitle, value = stringResource(settings.serverAddressStrategy.displayNameRes), enabled = forcedStrategy == null, onClick = { showServerStrategyDialog = true })
                    SettingItem(title = stringResource(R.string.dns_settings_cache), value = if (settings.dnsCacheEnabled) stringResource(R.string.common_enabled) else stringResource(R.string.common_disabled), onClick = { showCacheDialog = true })
                }

                Spacer(modifier = Modifier.height(16.dp))

                StandardCard {
                    SettingSwitchItem(
                        title = stringResource(R.string.dns_settings_remote_fallback_enabled),
                        checked = settings.remoteDnsFallbackEnabled,
                        onCheckedChange = { settingsViewModel.setRemoteDnsFallbackEnabled(it) }
                    )
                    SettingItem(
                        title = stringResource(R.string.dns_settings_remote_fallback),
                        value = settings.remoteDnsFallbackUrl,
                        onClick = { showRemoteFallbackDnsDialog = true }
                    )
                    SettingItem(
                        title = stringResource(R.string.dns_settings_query_timeout),
                        value = stringResource(
                            R.string.dns_settings_query_timeout_seconds,
                            settings.dnsQueryTimeoutSec
                        ),
                        onClick = { showQueryTimeoutDialog = true }
                    )
                }
            }
        }
    }
}

