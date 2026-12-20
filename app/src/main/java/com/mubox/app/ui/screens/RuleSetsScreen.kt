package com.mubox.app.ui.screens

import com.mubox.app.R
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.zIndex
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material3.*
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavController
import com.mubox.app.model.RuleSet
import com.mubox.app.repository.RuleSetRepository
import com.mubox.app.ui.components.AppNotificationManager
import com.mubox.app.ui.components.ConfirmDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.InputDialog
import com.mubox.app.ui.components.SettingItem
import com.mubox.app.ui.components.SettingSwitchItem
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.ui.components.rememberLocalNetworkPermissionRequest
import com.mubox.app.ui.navigation.Screen
import androidx.compose.foundation.shape.RoundedCornerShape
import com.mubox.app.viewmodel.NodesViewModel
import com.mubox.app.viewmodel.ProfilesViewModel
import com.mubox.app.viewmodel.SettingsViewModel
import com.mubox.app.model.RuleSetOutboundMode
import com.mubox.app.model.RuleSetType
import com.mubox.app.ui.theme.LiquidGlassDialogEffect
import com.mubox.app.ui.theme.isLiquidGlassTheme
import com.mubox.app.ui.theme.liquidGlassCheckboxColors
import com.mubox.app.ui.theme.liquidGlassDialogContainerColor
import com.mubox.app.ui.theme.liquidGlassDialogPanel
import com.mubox.app.ui.theme.liquidGlassEmptyStatePanel
import com.mubox.app.ui.theme.liquidGlassPanel
import com.mubox.app.ui.theme.liquidGlassPressFeedback
import com.mubox.app.ui.theme.liquidGlassTextButtonContentColor
import com.mubox.app.ui.theme.liquidGlassTextButtonColors
import com.mubox.app.ui.theme.liquidGlassTextButtonPanel
import kotlinx.coroutines.launch
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal val defaultRuleSetTags = setOf(
    "geosite-cn",
    "geoip-cn",
    "geosite-geolocation-!cn",
    "geosite-category-ads-all",
    "geosite-private"
)

@Composable
private fun Modifier.ruleSetInboundOptionPanel(isSelected: Boolean): Modifier {
    return if (isLiquidGlassTheme()) {
        liquidGlassPanel(
            shape = RoundedCornerShape(10.dp),
            selected = isSelected,
            shadowElevation = 4.dp
        )
    } else {
        this
    }
}

@Composable
private fun Modifier.ruleSetSortItemPressFeedback(
    enabled: Boolean,
    onClick: () -> Unit
): Modifier = liquidGlassPressFeedback(
    enabled = enabled,
    label = "liquid_glass_rule_set_sort_item_scale",
    onClick = onClick
)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun RuleSetsScreen(
    navController: NavController,
    settingsViewModel: SettingsViewModel = viewModel(),
    nodesViewModel: NodesViewModel = viewModel(),
    profilesViewModel: ProfilesViewModel = viewModel()
) {
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    val downloadingRuleSets by settingsViewModel.downloadingRuleSets.collectAsStateWithLifecycle()
    val defaultRuleSetDownloadState by settingsViewModel.defaultRuleSetDownloadState.collectAsStateWithLifecycle()
    val missingRuleSetTags by settingsViewModel.missingRuleSetTags.collectAsStateWithLifecycle()
    val allNodes by nodesViewModel.allNodes.collectAsStateWithLifecycle()
    val nodesForSelection by nodesViewModel.filteredAllNodes.collectAsStateWithLifecycle()
    val profiles by profilesViewModel.profiles.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val requestLocalNetworkPermission = rememberLocalNetworkPermissionRequest()

    DisposableEffect(Unit) {
        nodesViewModel.setAllNodesUiActive(true)
        onDispose {
            nodesViewModel.setAllNodesUiActive(false)
        }
    }

    LaunchedEffect(settings.ruleSets.isEmpty()) {
        if (settings.ruleSets.isEmpty()) {
            settingsViewModel.ensureDefaultRuleSetsReady()
        }
    }

    var showAddDialog by remember { mutableStateOf(false) }
    var editingRuleSet by remember { mutableStateOf<RuleSet?>(null) }
    val listState = rememberLazyListState()

    var isSelectionMode by remember { mutableStateOf(false) }
    val selectedItems = remember { mutableStateMapOf<String, Boolean>() }
    var showDeleteConfirmDialog by remember { mutableStateOf(false) }

    // Outbound/Inbound dialog states
    var outboundEditingRuleSet by remember { mutableStateOf<RuleSet?>(null) }
    var showOutboundModeDialog by remember { mutableStateOf(false) }
    var showTargetSelectionDialog by remember { mutableStateOf(false) }
    var showNodeSelectionDialog by remember { mutableStateOf(false) }
    var showInboundDialog by remember { mutableStateOf(false) }
    var targetSelectionTitle by remember { mutableStateOf("") }
    var targetOptions by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val availableInbounds = listOf("tun", "mixed")

    val selectionNodes = nodesForSelection

    // Reordering State
    val ruleSets = remember { mutableStateListOf<RuleSet>() }
    // Only sync if dragging is NOT active to avoid conflicts
    val isDragging = remember { mutableStateOf(false) }
    var suppressPlacementAnimation by remember { mutableStateOf(false) }
    val enablePlacementAnimation = false

    LaunchedEffect(settings.ruleSets) {
        if (!isDragging.value) {
            // Only update if the set of IDs has changed or size changed
            // This prevents overwriting local reordering with stale remote data immediately after drop
            val currentIds = ruleSets.map { it.id }.toSet()
            val newIds = settings.ruleSets.map { it.id }.toSet()

            if (currentIds != newIds || ruleSets.size != settings.ruleSets.size || ruleSets.isEmpty()) {
                ruleSets.clear()
                ruleSets.addAll(settings.ruleSets)
            } else {
                // If IDs match but order differs, we assume local state is correct (unless we want to force sync)
                // To be safe, if the lists are drastically different (e.g. initial load), we sync.
                // But for reordering, we trust the local operation.
                // Double check if we need to sync for property updates (e.g. name change)
                if (ruleSets.map { it.toString() } != settings.ruleSets.map { it.toString() }) {
                    // Content might have changed, but try to preserve order if possible?
                    // For now, simpler approach: if local state matches the ID set, we trust local order.
                    // But if properties changed, we should update items in place?
                    // Let's just do a smart update:
                    settings.ruleSets.forEach { newRule ->
                        val index = ruleSets.indexOfFirst { it.id == newRule.id }
                        if (index != -1 && ruleSets[index] != newRule) {
                            ruleSets[index] = newRule
                        }
                    }
                }
            }
        }
    }

    var draggingItemIndex by remember { mutableStateOf<Int?>(null) }
    var draggingItemOffset by remember { mutableFloatStateOf(0f) }
    var draggingItemId by remember { mutableStateOf<String?>(null) }
    var settlingItemId by remember { mutableStateOf<String?>(null) }
    var itemHeightPx by remember { mutableFloatStateOf(0f) }

    val density = androidx.compose.ui.platform.LocalDensity.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current

    fun exitSelectionMode() {
        isSelectionMode = false
        selectedItems.clear()
    }

    fun toggleSelection(id: String) {
        selectedItems[id] = !(selectedItems[id] ?: false)
        if (selectedItems.none { it.value }) {
            exitSelectionMode()
        }
    }

    if (showAddDialog) {
        RuleSetEditorDialog(
            onDismiss = { showAddDialog = false },
            onConfirm = { ruleSet ->
                settingsViewModel.addRuleSet(ruleSet)
                showAddDialog = false
            }
        )
    }

    if (editingRuleSet != null) {
        val currentRuleSet = checkNotNull(editingRuleSet)
        RuleSetEditorDialog(
            initialRuleSet = currentRuleSet,
            onDismiss = { editingRuleSet = null },
            onConfirm = { ruleSet ->
                settingsViewModel.updateRuleSet(ruleSet)
                editingRuleSet = null
            },
            onDelete = {
                settingsViewModel.deleteRuleSet(currentRuleSet.id)
                editingRuleSet = null
            }
        )
    }

    if (defaultRuleSetDownloadState.isActive) {
        DefaultRuleSetProgressDialog(
            state = defaultRuleSetDownloadState,
            onCancel = { settingsViewModel.cancelDefaultRuleSetDownload() }
        )
    }

    // Pre-load string resources for use in callbacks
    val profilesDeletedMsg = stringResource(R.string.profiles_deleted)
    val selectProfileMsg = stringResource(R.string.rulesets_select_profile)

    if (showDeleteConfirmDialog) {
        val selectedCount = selectedItems.count { it.value }
        ConfirmDialog(
            title = stringResource(R.string.rulesets_delete_title),
            message = pluralStringResource(R.plurals.rulesets_delete_batch_confirm, selectedCount, selectedCount),
            confirmText = stringResource(R.string.common_delete),
            onConfirm = {
                val idsToDelete = selectedItems.filter { it.value }.keys.toList()
                settingsViewModel.deleteRuleSets(idsToDelete)
                AppNotificationManager.showMessage(navController.context, profilesDeletedMsg)
                showDeleteConfirmDialog = false
                exitSelectionMode()
            },
            onDismiss = { showDeleteConfirmDialog = false }
        )
    }

    // Outbound Mode Dialog
    if (showOutboundModeDialog && outboundEditingRuleSet != null) {
        val currentRuleSet = checkNotNull(outboundEditingRuleSet)
        val options = RuleSetOutboundMode.entries.map { stringResource(it.displayNameRes) }
        val currentMode = currentRuleSet.outboundMode ?: RuleSetOutboundMode.DIRECT
        SingleSelectDialog(
            title = stringResource(R.string.rulesets_select_outbound),
            options = options,
            selectedIndex = RuleSetOutboundMode.entries.indexOf(currentMode),
            onSelect = { index ->
                val selectedMode = RuleSetOutboundMode.entries[index]
                val updatedRuleSet = currentRuleSet.copy(
                    outboundMode = selectedMode,
                    outboundValue = null
                )

                if (selectedMode == RuleSetOutboundMode.NODE ||
                    selectedMode == RuleSetOutboundMode.PROFILE
                ) {
                    outboundEditingRuleSet = updatedRuleSet
                    showOutboundModeDialog = false

                    when (selectedMode) {
                        RuleSetOutboundMode.NODE -> {
                            showNodeSelectionDialog = true
                        }
                        RuleSetOutboundMode.PROFILE -> {
                            targetSelectionTitle = selectProfileMsg
                            targetOptions = profiles.map { it.name to it.id }
                        }
                    }
                    if (selectedMode != RuleSetOutboundMode.NODE) {
                        showTargetSelectionDialog = true
                    }
                } else if (selectedMode == RuleSetOutboundMode.DIRECT) {
                    requestLocalNetworkPermission {
                        settingsViewModel.updateRuleSet(updatedRuleSet)
                    }
                    outboundEditingRuleSet = null
                    showOutboundModeDialog = false
                } else {
                    settingsViewModel.updateRuleSet(updatedRuleSet)
                    outboundEditingRuleSet = null
                    showOutboundModeDialog = false
                }
            },
            onDismiss = {
                showOutboundModeDialog = false
                outboundEditingRuleSet = null
            }
        )
    }

    // Target Selection Dialog
    if (showTargetSelectionDialog && outboundEditingRuleSet != null) {
        val currentRuleSet = checkNotNull(outboundEditingRuleSet)
        val currentValue = currentRuleSet.outboundValue
        val currentRef = resolveNodeByStoredValue(currentValue, allNodes)?.let { toNodeRef(it) } ?: currentValue
        val selectedIndex = targetOptions.indexOfFirst { it.second == currentRef }
        SingleSelectDialog(
            title = targetSelectionTitle,
            options = targetOptions.map { it.first },
            selectedIndex = selectedIndex.coerceAtLeast(0),
            onSelect = { index ->
                val selectedValue = targetOptions.getOrNull(index)?.second ?: return@SingleSelectDialog
                val updatedRuleSet = currentRuleSet.copy(outboundValue = selectedValue)
                settingsViewModel.updateRuleSet(updatedRuleSet)
                showTargetSelectionDialog = false
                outboundEditingRuleSet = null
            },
            onDismiss = {
                showTargetSelectionDialog = false
                outboundEditingRuleSet = null
            }
        )
    }

    if (showNodeSelectionDialog && outboundEditingRuleSet != null) {
        val currentRuleSet = checkNotNull(outboundEditingRuleSet)
        val currentValue = currentRuleSet.outboundValue
        val selectedNode = resolveNodeByStoredValue(currentValue, allNodes)
        NodePickerPage(
            title = stringResource(R.string.rulesets_select_node),
            profiles = profiles,
            allNodes = allNodes,
            displayedNodes = selectionNodes,
            selectedNodeId = selectedNode?.id,
            onSelectNode = { node ->
                val updatedRuleSet = currentRuleSet.copy(outboundValue = toNodeRef(node))
                settingsViewModel.updateRuleSet(updatedRuleSet)
            },
            onDismiss = {
                showNodeSelectionDialog = false
                outboundEditingRuleSet = null
            }
        )
    }

    // Inbound Dialog
    if (showInboundDialog && outboundEditingRuleSet != null) {
        val currentRuleSet = checkNotNull(outboundEditingRuleSet)
        AlertDialog(
            modifier = Modifier.liquidGlassDialogPanel(RoundedCornerShape(24.dp)),
            onDismissRequest = {
                showInboundDialog = false
                outboundEditingRuleSet = null
            },
            containerColor = liquidGlassDialogContainerColor(),
            tonalElevation = androidx.compose.ui.unit.Dp(0f),
            shape = RoundedCornerShape(24.dp),
            title = { Text(stringResource(R.string.rulesets_select_inbound), color = MaterialTheme.colorScheme.onSurface) },
            text = {
                LiquidGlassDialogEffect()
                Column {
                    availableInbounds.forEach { inbound ->
                        val ruleSet = outboundEditingRuleSet ?: currentRuleSet
                        val inboundList = ruleSet.inbounds ?: emptyList()
                        val isSelected = inboundList.contains(inbound)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .ruleSetInboundOptionPanel(isSelected)
                                .liquidGlassPressFeedback(
                                    label = "liquid_glass_rule_set_inbound_option_scale"
                                ) {
                                    val currentInbounds = inboundList.toMutableList()
                                    if (currentInbounds.contains(inbound)) {
                                        currentInbounds.remove(inbound)
                                    } else {
                                        currentInbounds.add(inbound)
                                    }
                                    outboundEditingRuleSet = ruleSet.copy(inbounds = currentInbounds)
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = null,
                                colors = liquidGlassCheckboxColors()
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = inbound, color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.liquidGlassTextButtonPanel(),
                    colors = liquidGlassTextButtonColors(
                        contentColor = liquidGlassTextButtonContentColor(MaterialTheme.colorScheme.primary)
                    ),
                    onClick = {
                        val ruleSet = outboundEditingRuleSet ?: currentRuleSet
                        settingsViewModel.updateRuleSet(ruleSet)
                        showInboundDialog = false
                        outboundEditingRuleSet = null
                    }
                ) {
                    Text(stringResource(R.string.common_ok))
                }
            },
            dismissButton = {
                TextButton(
                    modifier = Modifier.liquidGlassTextButtonPanel(),
                    colors = liquidGlassTextButtonColors(
                        contentColor = liquidGlassTextButtonContentColor(
                            defaultColor = MaterialTheme.colorScheme.primary,
                            liquidColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    ),
                    onClick = {
                        showInboundDialog = false
                        outboundEditingRuleSet = null
                    }
                ) {
                    Text(stringResource(R.string.common_cancel))
                }
            }
        )
    }

    FloatingPageLayout(
        title = if (isSelectionMode) {
            pluralStringResource(R.plurals.rulesets_selection_mode, selectedItems.count { it.value }, selectedItems.count { it.value })
        } else {
            stringResource(R.string.rulesets_title)
        },
        onBack = {
            if (isSelectionMode) {
                exitSelectionMode()
            } else {
                navController.popBackStack()
            }
        },
        actions = {
            if (isSelectionMode) {
                val selectedCount = selectedItems.count { it.value }
                IconButton(
                    onClick = { showDeleteConfirmDialog = true },
                    enabled = selectedCount > 0
                ) {
                    Icon(
                        Icons.Rounded.Delete,
                        contentDescription = "Delete",
                        tint = if (selectedCount > 0) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            } else {
                IconButton(
                    onClick = { navController.navigate(Screen.RuleSetHub.route) }
                ) {
                    Icon(
                        Icons.Rounded.CloudDownload,
                        contentDescription = "Download",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
                IconButton(onClick = { showAddDialog = true }) {
                    Icon(
                        Icons.Rounded.Add,
                        contentDescription = "Add",
                        tint = MaterialTheme.colorScheme.onBackground
                    )
                }
            }
        },
        circularAction = isSelectionMode
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { padding ->
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = contentTopPadding + 16.dp,
                    end = 16.dp,
                    bottom = 16.dp + WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                ),
                state = listState,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 规则集更新卡片（原抽屉工具组「更新规则集」+ 设置组「规则集定时更新/更新间隔」移入此处）
                item(key = "rulesets_update_card") {
                    RuleSetUpdateCard(settingsViewModel = settingsViewModel)
                }
                if (ruleSets.isEmpty() && !defaultRuleSetDownloadState.isActive) {
                    item {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .liquidGlassEmptyStatePanel()
                                .padding(32.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.rulesets_empty),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    }
                }
                items(ruleSets.size, key = { ruleSets[it].id }) { index ->
                    val ruleSet = ruleSets[index]
                    val isDraggingItem = draggingItemIndex == index
                    val isSettlingItem = settlingItemId == ruleSet.id
                    val isCurrentlyDragging = isDragging.value
                    val currentDraggingIndex = draggingItemIndex
                    val currentDragOffset = draggingItemOffset

                    var targetTranslationY = 0f
                    var zIndex = 0f
                    val canDisplace = !isSelectionMode &&
                        currentDraggingIndex != null &&
                        itemHeightPx > 0f &&
                        !isDraggingItem
                    if (currentDraggingIndex != null && itemHeightPx > 0f) {
                        if (isDraggingItem) {
                            targetTranslationY = currentDragOffset
                            zIndex = 1f
                        } else if (canDisplace) {
                            val dragProgress = currentDragOffset / itemHeightPx
                            val rawEndProgress = when {
                                dragProgress > 0f -> kotlin.math.ceil(dragProgress)
                                dragProgress < 0f -> kotlin.math.floor(dragProgress)
                                else -> 0.0
                            }
                            val clampedStart = currentDraggingIndex.coerceIn(0, ruleSets.lastIndex)
                            val clampedEnd = (currentDraggingIndex + rawEndProgress.toInt())
                                .coerceIn(0, ruleSets.lastIndex)

                            when {
                                clampedStart < clampedEnd && index > clampedStart && index <= clampedEnd -> {
                                    val itemSlotOffset = index - currentDraggingIndex
                                    targetTranslationY = -(dragProgress - (itemSlotOffset - 1)) * itemHeightPx
                                    targetTranslationY = targetTranslationY.coerceIn(-itemHeightPx, 0f)
                                }
                                clampedStart > clampedEnd && index < clampedStart && index >= clampedEnd -> {
                                    val itemSlotOffset = currentDraggingIndex - index
                                    targetTranslationY = (-dragProgress - (itemSlotOffset - 1)) * itemHeightPx
                                    targetTranslationY = targetTranslationY.coerceIn(0f, itemHeightPx)
                                }
                            }
                        }
                    }

                    val dragScale by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = when {
                            isDraggingItem && isCurrentlyDragging -> 1.02f
                            isSettlingItem -> 1.01f
                            else -> 1f
                        },
                        animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.8f, stiffness = 260f),
                        label = "dragScale"
                    )
                    val dragShadow by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = when {
                            isDraggingItem && isCurrentlyDragging -> 8f
                            isSettlingItem -> 4f
                            else -> 0f
                        },
                        animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.82f, stiffness = 260f),
                        label = "dragShadow"
                    )
                    val dragAlpha by androidx.compose.animation.core.animateFloatAsState(
                        targetValue = when {
                            isDraggingItem && isCurrentlyDragging -> 0.94f
                            isSettlingItem -> 0.98f
                            else -> 1f
                        },
                        animationSpec = androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 280f),
                        label = "dragAlpha"
                    )

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .zIndex(zIndex)
                            .onGloballyPositioned { coordinates ->
                                if (itemHeightPx == 0f) {
                                    val spacingPx = with(density) { 16.dp.toPx() }
                                    itemHeightPx = coordinates.size.height.toFloat() + spacingPx
                                }
                            }
                            .graphicsLayer {
                                this.translationY = targetTranslationY
                                scaleX = dragScale
                                scaleY = dragScale
                                shadowElevation = dragShadow
                                alpha = dragAlpha
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            }
                            .then(
                                if (!enablePlacementAnimation || suppressPlacementAnimation) {
                                    Modifier
                                } else {
                                    Modifier.animateItem()
                                }
                            )
                            .ruleSetSortItemPressFeedback(
                                enabled = !isDraggingItem || !isCurrentlyDragging
                            ) {
                                if (isSelectionMode) {
                                    toggleSelection(ruleSet.id)
                                }
                            }
                            .pointerInput(index) {
                                detectDragGesturesAfterLongPress(
                                    onDragStart = {
                                        if (!isSelectionMode) {
                                            draggingItemIndex = index
                                            draggingItemId = ruleSet.id
                                            draggingItemOffset = 0f
                                            isDragging.value = true
                                            haptic.performHapticFeedback(
                                                androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress
                                            )
                                        }
                                    },
                                    onDragEnd = {
                                        draggingItemIndex?.let { startIdx ->
                                            val dist = if (itemHeightPx > 0f) {
                                                kotlin.math.round(draggingItemOffset / itemHeightPx).toInt()
                                            } else {
                                                0
                                            }
                                            val endIdx = (startIdx + dist).coerceIn(0, ruleSets.lastIndex)

                                            val settledRuleSetId = ruleSet.id
                                            settlingItemId = settledRuleSetId
                                            suppressPlacementAnimation = true

                                            val firstVisibleIndex = listState.firstVisibleItemIndex
                                            val firstVisibleOffset = listState.firstVisibleItemScrollOffset

                                            if (startIdx != endIdx) {
                                                val item = ruleSets.removeAt(startIdx)
                                                ruleSets.add(endIdx, item)
                                                settingsViewModel.reorderRuleSets(ruleSets.toList())
                                            }

                                            if (startIdx != endIdx) {
                                                scope.launch {
                                                    listState.scrollToItem(firstVisibleIndex, firstVisibleOffset)
                                                }
                                            }

                                            draggingItemIndex = null
                                            draggingItemId = null
                                            draggingItemOffset = 0f
                                            isDragging.value = false

                                            scope.launch {
                                                androidx.compose.runtime.withFrameNanos { }
                                                suppressPlacementAnimation = false
                                            }
                                            scope.launch {
                                                kotlinx.coroutines.delay(220)
                                                if (settlingItemId == settledRuleSetId) {
                                                    settlingItemId = null
                                                }
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        draggingItemIndex = null
                                        draggingItemId = null
                                        draggingItemOffset = 0f
                                        settlingItemId = null
                                        isDragging.value = false
                                        suppressPlacementAnimation = false
                                    },
                                    onDrag = { change, dragAmount ->
                                        change.consume()
                                        draggingItemOffset += dragAmount.y
                                    }
                                )
                            }
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            RuleSetItem(
                                ruleSet = ruleSet,
                                isSelectionMode = isSelectionMode,
                                isSelected = selectedItems[ruleSet.id] ?: false,
                                isDownloading = downloadingRuleSets.contains(ruleSet.tag),
                                onClick = {
                                    if (isSelectionMode) {
                                        toggleSelection(ruleSet.id)
                                    }
                                },
                                onToggle = { enabled ->
                                    if (enabled && ruleSet.outboundMode == RuleSetOutboundMode.DIRECT) {
                                        requestLocalNetworkPermission {
                                            settingsViewModel.updateRuleSet(ruleSet.copy(enabled = true))
                                        }
                                    } else {
                                        settingsViewModel.updateRuleSet(ruleSet.copy(enabled = enabled))
                                    }
                                },
                                onEditClick = { editingRuleSet = ruleSet },
                                onDeleteClick = { settingsViewModel.deleteRuleSet(ruleSet.id) },
                                outboundDisplayName = when (ruleSet.outboundMode) {
                                    RuleSetOutboundMode.NODE -> resolveNodeByStoredValue(ruleSet.outboundValue, allNodes)?.name
                                    RuleSetOutboundMode.PROFILE -> profiles.find { it.id == ruleSet.outboundValue }?.name
                                    else -> null
                                },
                                onOutboundClick = {
                                    outboundEditingRuleSet = ruleSet
                                    showOutboundModeDialog = true
                                },
                                onInboundClick = {
                                    outboundEditingRuleSet = ruleSet
                                    showInboundDialog = true
                                }
                            )
                            RuleSetFreshnessLine(
                                ruleSet = ruleSet,
                                settingsViewModel = settingsViewModel,
                                missingRuleSetTags = missingRuleSetTags
                            )
                        }
                    }
                }
            }
        }
    }
}


/**
 * 规则集更新卡片（原抽屉「更新规则集」动作行 + 「规则集定时更新」开关 +
 * 「更新间隔」条件行移入此处）。更新逻辑照抄抽屉 AppDrawer.kt L247-280。
 */
@Composable
private fun RuleSetUpdateCard(
    settingsViewModel: SettingsViewModel
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings by settingsViewModel.settings.collectAsStateWithLifecycle()
    var isUpdatingRuleSets by remember { mutableStateOf(false) }
    var updateMessage by remember { mutableStateOf("") }
    var showIntervalDialog by remember { mutableStateOf(false) }

    val preparingUpdateMsg = stringResource(R.string.settings_preparing_update)
    val updateSuccessMsg = stringResource(R.string.settings_update_success)
    val updateFailedMsg = stringResource(R.string.settings_update_failed)
    val rulesetUpdateSuccessMsg = stringResource(R.string.settings_ruleset_update_success)
    val rulesetUpdateFailedMsg = stringResource(R.string.settings_ruleset_update_failed)
    val intervalMinMsg = stringResource(R.string.settings_update_interval_min)

    if (showIntervalDialog) {
        InputDialog(
            title = stringResource(R.string.settings_update_interval),
            initialValue = settings.ruleSetAutoUpdateInterval.toString(),
            onConfirm = { newValue ->
                val interval = newValue.filter { it.isDigit() }.toIntOrNull()
                if (interval != null && interval >= 15) {
                    settingsViewModel.setRuleSetAutoUpdateInterval(interval)
                } else {
                    AppNotificationManager.showMessage(context, intervalMinMsg)
                }
                showIntervalDialog = false
            },
            onDismiss = { showIntervalDialog = false }
        )
    }

    StandardCard {
        Column {
            SettingItem(
                title = stringResource(R.string.settings_update_rulesets),
                subtitle = if (isUpdatingRuleSets) updateMessage.takeIf { it.isNotEmpty() } else null,
                trailing = {
                    TextButton(
                        modifier = Modifier.liquidGlassTextButtonPanel(),
                        colors = liquidGlassTextButtonColors(
                            contentColor = liquidGlassTextButtonContentColor(MaterialTheme.colorScheme.primary)
                        ),
                        enabled = !isUpdatingRuleSets,
                        onClick = {
                            if (!isUpdatingRuleSets) {
                                isUpdatingRuleSets = true
                                updateMessage = preparingUpdateMsg
                                scope.launch {
                                    try {
                                        val success = RuleSetRepository.getInstance(context).ensureRuleSetsReady(
                                            forceUpdate = true,
                                            allowNetwork = true
                                        ) {
                                            updateMessage = it
                                        }
                                        updateMessage = if (success) updateSuccessMsg else updateFailedMsg
                                        AppNotificationManager.showMessage(
                                            context = context,
                                            message = if (success) rulesetUpdateSuccessMsg else rulesetUpdateFailedMsg
                                        )
                                    } catch (e: Exception) {
                                        updateMessage = "Error: ${e.message}"
                                        AppNotificationManager.showMessage(
                                            context = context,
                                            message = "$rulesetUpdateFailedMsg: ${e.message}"
                                        )
                                    } finally {
                                        kotlinx.coroutines.delay(1000)
                                        settingsViewModel.refreshMissingRuleSetTags()
                                        isUpdatingRuleSets = false
                                    }
                                }
                            }
                        }
                    ) {
                        Text(stringResource(R.string.common_update))
                    }
                }
            )
            SettingSwitchItem(
                title = stringResource(R.string.settings_ruleset_auto_update),
                subtitle = if (settings.ruleSetAutoUpdateEnabled) {
                    pluralStringResource(
                        R.plurals.settings_ruleset_auto_update_enabled,
                        settings.ruleSetAutoUpdateInterval,
                        settings.ruleSetAutoUpdateInterval
                    )
                } else {
                    stringResource(R.string.settings_ruleset_auto_update_disabled)
                },
                checked = settings.ruleSetAutoUpdateEnabled,
                onCheckedChange = { settingsViewModel.setRuleSetAutoUpdateEnabled(it) }
            )
            if (settings.ruleSetAutoUpdateEnabled) {
                SettingItem(
                    title = stringResource(R.string.settings_update_interval),
                    value = pluralStringResource(
                        R.plurals.settings_update_interval_value,
                        settings.ruleSetAutoUpdateInterval,
                        settings.ruleSetAutoUpdateInterval
                    ),
                    onClick = { showIntervalDialog = true }
                )
            }
        }
    }
}

/**
 * 每行规则集下面的小字：最后更新时间 + 过期标记（>24h 标“已过期”）；
 * 文件缺失时显示“文件缺失，点我重新下载”，点后调 redownloadRuleSet。
 * 数据来自 SettingsViewModel 的接口约定方法（另一位起草员实现）。
 * 注意：缺失判断取 missingRuleSetTags 与 ruleSetLastUpdatedMs(tag) == null
 * 的并集——任一口径说缺失就按缺失显示，避免静默漏报。
 */
@Composable
private fun RuleSetFreshnessLine(
    ruleSet: RuleSet,
    settingsViewModel: SettingsViewModel,
    missingRuleSetTags: Set<String>
) {
    val lastUpdatedMs = settingsViewModel.ruleSetLastUpdatedMs(ruleSet.tag)
    val isMissing = ruleSet.tag in missingRuleSetTags || lastUpdatedMs == null
    if (isMissing) {
        // LOCAL 集没有远程可重下，只显示缺失、不给点击；REMOTE 才可点重下载。
        val isRemote = ruleSet.type == RuleSetType.REMOTE
        Text(
            text = stringResource(
                if (isRemote) R.string.rulesets_file_missing_redownload
                else R.string.rulesets_file_missing_local
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (isRemote) Modifier.clickable { settingsViewModel.redownloadRuleSet(ruleSet.tag) }
                    else Modifier
                )
                .padding(start = 16.dp, top = 4.dp, bottom = 4.dp)
        )
    } else {
        val dateText = remember(lastUpdatedMs) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(lastUpdatedMs))
        }
        val expired = settingsViewModel.isRuleSetExpired(ruleSet.tag)
        Text(
            text = buildString {
                append(stringResource(R.string.rulesets_last_updated, dateText))
                if (expired) append(" · ${stringResource(R.string.rulesets_expired)}")
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (expired) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, top = 4.dp, bottom = 4.dp)
        )
    }
}
