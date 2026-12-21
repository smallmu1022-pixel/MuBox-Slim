package com.mubox.app.ui.screens

import com.mubox.app.R
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.*
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.CustomRule
import com.mubox.app.model.OutboundTag
import com.mubox.app.model.RuleType
import com.mubox.app.model.TrafficCaptureMode
import com.mubox.app.ui.components.ClickableDropdownField
import com.mubox.app.ui.components.ConfirmDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.ui.components.StyledTextField
import androidx.compose.foundation.shape.RoundedCornerShape
import com.mubox.app.ui.theme.liquidGlassDialogContainerColor
import com.mubox.app.ui.theme.liquidGlassDialogPanel
import com.mubox.app.ui.theme.LiquidGlassDialogEffect
import com.mubox.app.ui.theme.liquidGlassEmptyStatePanel
import com.mubox.app.ui.theme.liquidGlassTextButtonContentColor
import com.mubox.app.ui.theme.liquidGlassTextButtonColors
import com.mubox.app.ui.theme.liquidGlassTextButtonPanel
import com.mubox.app.ui.theme.liquidGlassPressFeedback
import com.mubox.app.viewmodel.InstalledAppsViewModel
import com.mubox.app.viewmodel.NodesViewModel
import com.mubox.app.viewmodel.ProfilesViewModel
import com.mubox.app.viewmodel.SettingsViewModel
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@Composable
private fun Modifier.customRuleItemPressFeedback(onClick: () -> Unit): Modifier =
    liquidGlassPressFeedback(
        label = "liquid_glass_custom_rule_item_scale",
        onClick = onClick
    )

/** 自定义规则页的三个标签；未知 tab 参数一律回落到 ALL，绝不丢内容。 */
private enum class CustomRulesTab(val arg: String) {
    ALL("all"),
    DOMAIN("domain"),
    APP("app");

    companion object {
        fun from(arg: String?): CustomRulesTab =
            entries.find { it.arg == arg } ?: ALL
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CustomRulesScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel(),
    nodesViewModel: NodesViewModel = viewModel(),
    profilesViewModel: ProfilesViewModel = viewModel(),
    installedAppsViewModel: InstalledAppsViewModel = viewModel(),
    initialTab: String = "all"
) {
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    // 存 tab 的 arg 字符串（enum 本身不可 rememberSaveable）
    var selectedTabArg by rememberSaveable { mutableStateOf(CustomRulesTab.from(initialTab).arg) }
    val selectedTab = CustomRulesTab.from(selectedTabArg)
    var showAddDialog by remember { mutableStateOf(false) }
    var showDomainAddDialog by remember { mutableStateOf(false) }
    var editingRule by remember { mutableStateOf<CustomRule?>(null) }
    val (excludeSystemApps, toggleExcludeSystem) = rememberExcludeSystemApps()
    val installedApps by installedAppsViewModel.appItems.collectAsStateWithLifecycle()

    if (showAddDialog) {
        CustomRuleEditorDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { rule ->
                settingsViewModel.addCustomRule(rule)
                showAddDialog = false
            }
        )
    }

    if (editingRule != null) {
        val currentRule = checkNotNull(editingRule)
        CustomRuleEditorDialog(
            initialRule = currentRule,
            onDismiss = { editingRule = null },
            onConfirm = { rule ->
                settingsViewModel.updateCustomRule(rule)
                editingRule = null
            },
            onDelete = {
                settingsViewModel.deleteCustomRule(currentRule.id)
                editingRule = null
            }
        )
    }

    FloatingPageLayout(
        title = stringResource(R.string.custom_rules_title),
        onBack = { navController.popBackStack() },
        actions = {
            // ＋ 跟着标签走；应用分流在 PROXY_ONLY 模式下不显示
            val showAddButton = when (selectedTab) {
                CustomRulesTab.ALL -> true
                CustomRulesTab.DOMAIN -> true
                // 应用分流名单逐行直连/代理/指定出口已覆盖，＋ 入口冗余去除
                CustomRulesTab.APP -> false
            }
            if (selectedTab == CustomRulesTab.APP) {
                // ＋ 位置换成排除系统应用：点一次屏蔽、再点恢复
                ExcludeSystemAppsButton(
                    excludeSystemApps = excludeSystemApps,
                    hiddenSystemCount = installedApps.count { it.isSystemApp },
                    onToggle = toggleExcludeSystem
                )
            }
            if (showAddButton) {
                IconButton(onClick = {
                    when (selectedTab) {
                        CustomRulesTab.ALL -> showAddDialog = true
                        CustomRulesTab.DOMAIN -> showDomainAddDialog = true
                        CustomRulesTab.APP -> Unit
                    }
                }) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = stringResource(R.string.common_add),
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        }
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                TabRow(
                    selectedTabIndex = selectedTab.ordinal,
                    modifier = Modifier.padding(
                        start = 16.dp,
                        top = contentTopPadding + 16.dp,
                        end = 16.dp
                    )
                ) {
                    Tab(
                        selected = selectedTab == CustomRulesTab.ALL,
                        onClick = { selectedTabArg = CustomRulesTab.ALL.arg },
                        text = { Text(stringResource(R.string.common_all)) }
                    )
                    Tab(
                        selected = selectedTab == CustomRulesTab.DOMAIN,
                        onClick = { selectedTabArg = CustomRulesTab.DOMAIN.arg },
                        text = { Text(stringResource(R.string.domain_rules_title)) }
                    )
                    Tab(
                        selected = selectedTab == CustomRulesTab.APP,
                        onClick = { selectedTabArg = CustomRulesTab.APP.arg },
                        text = { Text(stringResource(R.string.app_rules_title)) }
                    )
                }

                when (selectedTab) {
                    CustomRulesTab.ALL -> {
                        LazyColumn(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                top = 16.dp,
                                end = 16.dp,
                                bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                            ),
                            verticalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            if (settings.customRules.isEmpty()) {
                                item {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .liquidGlassEmptyStatePanel()
                                            .padding(32.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = stringResource(R.string.custom_rules_empty),
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodyLarge
                                        )
                                    }
                                }
                            } else {
                                items(settings.customRules) { rule ->
                                    CustomRuleItem(
                                        rule = rule,
                                        onClick = { editingRule = rule }
                                    )
                                }
                            }
                        }
                    }
                    CustomRulesTab.DOMAIN -> {
                        DomainRulesContent(
                            settingsViewModel = settingsViewModel,
                            nodesViewModel = nodesViewModel,
                            profilesViewModel = profilesViewModel,
                            showAddDialog = showDomainAddDialog,
                            onAddDialogChange = { showDomainAddDialog = it },
                            contentTopPadding = 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }
                    CustomRulesTab.APP -> {
                        AppRoutingContent(
                            settingsViewModel = settingsViewModel,
                            nodesViewModel = nodesViewModel,
                            profilesViewModel = profilesViewModel,
                            installedAppsViewModel = installedAppsViewModel,
                            showAddDialog = false,
                            onAddDialogChange = {},
                            excludeSystemApps = excludeSystemApps,
                            contentTopPadding = 0.dp,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun CustomRuleItem(
    rule: CustomRule,
    onClick: () -> Unit
) {
    StandardCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .customRuleItemPressFeedback(onClick = onClick)
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = rule.name,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "${stringResource(rule.type.displayNameRes)}: ${rule.value}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
                Text(
                    text = "-> ${stringResource(rule.outbound.displayNameRes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold
                )
            }
            Icon(
                imageVector = Icons.Rounded.Edit,
                contentDescription = stringResource(R.string.common_edit),
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
@Suppress("CyclomaticComplexMethod", "CognitiveComplexMethod", "LongMethod")
fun CustomRuleEditorDialog(
    initialRule: CustomRule? = null,
    onDismiss: () -> Unit,
    onConfirm: (CustomRule) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    var name by rememberSaveable(initialRule?.name) {
        mutableStateOf(initialRule?.name ?: "")
    }
    var type by rememberSaveable(initialRule?.type) {
        mutableStateOf(initialRule?.type ?: RuleType.DOMAIN_SUFFIX)
    }
    var value by rememberSaveable(initialRule?.value) {
        mutableStateOf(initialRule?.value ?: "")
    }
    var outbound by rememberSaveable(initialRule?.outbound) {
        mutableStateOf(initialRule?.outbound ?: OutboundTag.PROXY)
    }

    var showTypeDialog by remember { mutableStateOf(false) }
    var showOutboundDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    if (showTypeDialog) {
        val options = RuleType.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.custom_rules_type),
            options = options,
            selectedIndex = RuleType.entries.indexOf(type),
            onSelect = { index ->
                type = RuleType.entries[index]
                showTypeDialog = false
            },
            onDismiss = { showTypeDialog = false }
        )
    }

    if (showOutboundDialog) {
        val options = OutboundTag.entries.map { stringResource(it.displayNameRes) }
        SingleSelectDialog(
            title = stringResource(R.string.common_outbound),
            options = options,
            selectedIndex = OutboundTag.entries.indexOf(outbound),
            onSelect = { index ->
                outbound = OutboundTag.entries[index]
                showOutboundDialog = false
            },
            onDismiss = { showOutboundDialog = false }
        )
    }

    if (showDeleteConfirm) {
        ConfirmDialog(
            title = stringResource(R.string.custom_rules_delete_title),
            message = stringResource(R.string.custom_rules_delete_confirm, name),
            confirmText = stringResource(R.string.common_delete),
            onConfirm = {
                onDelete?.invoke()
                showDeleteConfirm = false
            },
            onDismiss = { showDeleteConfirm = false }
        )
    }

    AlertDialog(
        modifier = Modifier.liquidGlassDialogPanel(RoundedCornerShape(24.dp)),
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(24.dp),
        containerColor = liquidGlassDialogContainerColor(),
            tonalElevation = androidx.compose.ui.unit.Dp(0f),
        title = {
            Text(
                text = if (initialRule == null) stringResource(R.string.custom_rules_add) else stringResource(R.string.custom_rules_edit),
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
        },
        text = {
            LiquidGlassDialogEffect()
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                StyledTextField(
                    label = stringResource(R.string.custom_rules_name),
                    value = name,
                    onValueChange = { name = it },
                    placeholder = stringResource(R.string.custom_rules_name_hint)
                )

                ClickableDropdownField(
                    label = stringResource(R.string.custom_rules_type),
                    value = stringResource(type.displayNameRes),
                    onClick = { showTypeDialog = true }
                )

                StyledTextField(
                    label = stringResource(R.string.custom_rules_content),
                    value = value,
                    onValueChange = { value = it },
                    placeholder = when (type) {
                        RuleType.DOMAIN -> "example.com"
                        RuleType.DOMAIN_SUFFIX -> "example.com"
                        RuleType.IP_CIDR -> "192.168.0.0/16"
                        else -> stringResource(R.string.custom_rules_content_hint)
                    }
                )

                ClickableDropdownField(
                    label = stringResource(R.string.common_outbound),
                    value = stringResource(outbound.displayNameRes),
                    onClick = { showOutboundDialog = true }
                )
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.liquidGlassTextButtonPanel(
                    enabled = name.isNotBlank() && value.isNotBlank()
                ),
                colors = liquidGlassTextButtonColors(
                    contentColor = liquidGlassTextButtonContentColor(MaterialTheme.colorScheme.primary)
                ),
                onClick = {
                    val newRule = initialRule?.copy(
                        name = name.trim(),
                        type = type,
                        value = value.trim(),
                        outbound = outbound
                    ) ?: CustomRule(
                        name = name.trim(),
                        type = type,
                        value = value.trim(),
                        outbound = outbound
                    )
                    onConfirm(newRule)
                },
                enabled = name.isNotBlank() && value.isNotBlank()
            ) {
                Text(stringResource(R.string.common_save))
            }
        },
        dismissButton = {
            Row {
                if (initialRule != null && onDelete != null) {
                    TextButton(
                        modifier = Modifier.liquidGlassTextButtonPanel(),
                        colors = liquidGlassTextButtonColors(
                            contentColor = liquidGlassTextButtonContentColor(
                                defaultColor = MaterialTheme.colorScheme.error,
                                liquidColor = MaterialTheme.colorScheme.error
                            )
                        ),
                        onClick = { showDeleteConfirm = true }
                    ) {
                        Text(
                            stringResource(R.string.common_delete),
                            color = liquidGlassTextButtonContentColor(
                                defaultColor = MaterialTheme.colorScheme.error,
                                liquidColor = MaterialTheme.colorScheme.error
                            )
                        )
                    }
                }
                TextButton(
                    modifier = Modifier.liquidGlassTextButtonPanel(),
                    colors = liquidGlassTextButtonColors(
                        contentColor = liquidGlassTextButtonContentColor(
                            defaultColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            liquidColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    ),
                    onClick = onDismiss
                ) {
                    Text(
                        stringResource(R.string.common_cancel),
                        color = liquidGlassTextButtonContentColor(
                            defaultColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            liquidColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    )
                }
            }
        }
    )
}
