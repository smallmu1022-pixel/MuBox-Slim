package com.mubox.app.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Sort
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.FilterAlt
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.ViewCompact
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.mubox.app.R
import com.mubox.app.model.FilterMode
import com.mubox.app.model.NodeSortType
import com.mubox.app.model.NodeUi
import com.mubox.app.model.ProfileUi
import com.mubox.app.ui.components.FullScreenDialogPage
import com.mubox.app.ui.components.NodeCard
import com.mubox.app.ui.components.NodeFilterDialog
import com.mubox.app.ui.components.NodeGridCard
import com.mubox.app.ui.components.SingleSelectDialog
import com.mubox.app.ui.theme.LiquidGlassDropdownMenu
import com.mubox.app.ui.theme.LiquidGlassFilterChip
import com.mubox.app.ui.theme.liquidGlassDropdownMenuItemColors
import com.mubox.app.viewmodel.NodesViewModel

internal fun resolveNodePickerProfileId(
    availableProfileIds: List<String>,
    currentProfileId: String?,
    selectedNodeProfileId: String?,
    activeProfileId: String?
): String? {
    return currentProfileId?.takeIf(availableProfileIds::contains)
        ?: selectedNodeProfileId?.takeIf(availableProfileIds::contains)
        ?: activeProfileId?.takeIf(availableProfileIds::contains)
        ?: availableProfileIds.firstOrNull()
}

// 多选（前置代理）时已勾选节点稳定排最前面：partition 保持已选/未选
// 各自组内的原顺序（即当前排序/过滤后的顺序），不按勾选先后排。
// 单选场景 selectedNodeIds 为 null、或尚未勾选任何节点时原样返回，
// 不改变其它场景的列表顺序。勾选/取消后 selectedNodeIds 变化触发重排。
internal fun orderSelectedNodesFirst(
    nodes: List<NodeUi>,
    selectedNodeIds: Set<String>?
): List<NodeUi> {
    if (selectedNodeIds.isNullOrEmpty()) return nodes
    val (selected, unselected) = nodes.partition { it.id in selectedNodeIds }
    return if (selected.isEmpty() || unselected.isEmpty()) nodes else selected + unselected
}

@Composable
@Suppress("LongParameterList", "LongMethod", "CognitiveComplexMethod", "CyclomaticComplexMethod")
internal fun NodePickerPage(
    title: String,
    profiles: List<ProfileUi>,
    allNodes: List<NodeUi>,
    displayedNodes: List<NodeUi>,
    selectedNodeId: String?,
    testingNodeIds: Set<String> = emptySet(),
    isAutoSelectionEnabled: Boolean = false,
    autoSelectionSubtitle: String = "",
    onSelectAuto: (() -> Unit)? = null,
    onSelectNone: (() -> Unit)? = null,
    onSelectNode: (NodeUi) -> Unit,
    // 多选模式（前置代理）：点选切换勾选不关闭页面，selectedNodeIds 为已选集合。
    selectedNodeIds: Set<String>? = null,
    onToggleNode: ((NodeUi) -> Unit)? = null,
    enableLatencyTest: Boolean = false,
    onDismiss: () -> Unit,
    viewModel: NodesViewModel = viewModel()
) {
    val activeProfileId by viewModel.activeProfileId.collectAsStateWithLifecycle()
    val nodeFilter by viewModel.nodeFilter.collectAsStateWithLifecycle()
    val sortType by viewModel.sortType.collectAsStateWithLifecycle()
    val nodeColumnCount by viewModel.nodeColumnCount.collectAsStateWithLifecycle()
    val pickerTestingNodeIds by viewModel.testingNodeIds.collectAsStateWithLifecycle()
    val effectiveTestingNodeIds = testingNodeIds + pickerTestingNodeIds

    val profileIds = remember(profiles, allNodes) {
        val idsWithNodes = allNodes.mapTo(linkedSetOf()) { it.sourceProfileId }
        profiles.mapNotNullTo(mutableListOf()) { profile ->
            profile.id.takeIf(idsWithNodes::contains)
        }.apply {
            addAll(idsWithNodes.filterNot(::contains).sorted())
        }
    }
    val profileNames = remember(profiles) { profiles.associate { it.id to it.name } }
    val profileNodeCounts = remember(allNodes) { allNodes.groupingBy { it.sourceProfileId }.eachCount() }
    val selectedNodeProfileId = remember(allNodes, selectedNodeId) {
        allNodes.firstOrNull { it.id == selectedNodeId }?.sourceProfileId
    }

    var currentProfileId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(profileIds, selectedNodeProfileId, activeProfileId) {
        currentProfileId = resolveNodePickerProfileId(
            availableProfileIds = profileIds,
            currentProfileId = currentProfileId,
            selectedNodeProfileId = selectedNodeProfileId,
            activeProfileId = activeProfileId
        )
    }

    // 选择节点页不再显示本月用量（2026-12-05 刘确认取消；节点列表页保留）。
    // 之前这里在打开/回到本页时刷新各节点本月用量并传给卡片，
    // 现在卡片 trafficUsed 保持默认 0，即不显示。
    var searchQuery by rememberSaveable { mutableStateOf("") }
    var isSearchExpanded by rememberSaveable { mutableStateOf(false) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var showFilterDialog by remember { mutableStateOf(false) }
    var showSortDialog by remember { mutableStateOf(false) }

    val profileNodes = remember(displayedNodes, currentProfileId) {
        displayedNodes.filter { it.sourceProfileId == currentProfileId }
    }
    // 搜索过滤之后再把已勾选节点提前，搜索结果里仍是已选优先；
    // selectedNodeIds 作为 remember key，勾选/取消后即时重排。
    val visibleNodes = remember(profileNodes, searchQuery, selectedNodeIds) {
        val searchedNodes = if (searchQuery.isBlank()) {
            profileNodes
        } else {
            profileNodes.filter { it.displayName.contains(searchQuery, ignoreCase = true) }
        }
        orderSelectedNodesFirst(searchedNodes, selectedNodeIds)
    }

    if (showFilterDialog) {
        NodeFilterDialog(
            currentFilter = nodeFilter,
            onConfirm = { filter ->
                viewModel.setNodeFilter(filter)
                showFilterDialog = false
            },
            onDismiss = { showFilterDialog = false }
        )
    }

    if (showSortDialog) {
        val sortOptions = listOf(
            stringResource(R.string.nodes_sort_default) to NodeSortType.DEFAULT,
            stringResource(R.string.nodes_sort_latency) to NodeSortType.LATENCY,
            stringResource(R.string.nodes_sort_name) to NodeSortType.NAME
        )
        SingleSelectDialog(
            title = stringResource(R.string.nodes_sort),
            options = sortOptions.map { it.first },
            selectedIndex = sortOptions.indexOfFirst { it.second == sortType }.coerceAtLeast(0),
            onSelect = { index ->
                viewModel.setSortType(sortOptions[index].second)
                showSortDialog = false
            },
            onDismiss = { showSortDialog = false }
        )
    }

    val supportingContentHeight = if (profileIds.isEmpty()) 48.dp else 92.dp
    FullScreenDialogPage(
        title = title,
        onDismiss = onDismiss,
        actions = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                if (selectedNodeIds != null) {
                    TextButton(
                        onClick = onDismiss,
                        modifier = Modifier.height(48.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.common_confirm),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            Box {
                IconButton(
                    onClick = { showMoreMenu = true },
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.MoreVert,
                        contentDescription = stringResource(R.string.common_menu)
                    )
                }
                LiquidGlassDropdownMenu(
                    expanded = showMoreMenu,
                    onDismissRequest = { showMoreMenu = false },
                    modifier = Modifier.width(220.dp)
                ) {
                    val layoutIcon = when (nodeColumnCount) {
                        1 -> Icons.AutoMirrored.Rounded.ViewList
                        2 -> Icons.Rounded.GridView
                        else -> Icons.Rounded.ViewCompact
                    }
                    if (enableLatencyTest) {
                        DropdownMenuItem(
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Rounded.Speed,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary
                                )
                            },
                            text = { Text(stringResource(R.string.nodes_test_latency)) },
                            onClick = {
                                showMoreMenu = false
                                viewModel.testLatencyForNodes(visibleNodes.map { it.id })
                            },
                            colors = liquidGlassDropdownMenuItemColors()
                        )
                    }
                    DropdownMenuItem(
                        leadingIcon = { Icon(layoutIcon, contentDescription = null) },
                        text = { Text(stringResource(R.string.common_layout)) },
                        onClick = {
                            showMoreMenu = false
                            viewModel.setNodeColumnCount(
                                when (nodeColumnCount) {
                                    1 -> 2
                                    2 -> 3
                                    else -> 1
                                }
                            )
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                    DropdownMenuItem(
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.FilterAlt,
                                contentDescription = null,
                                tint = if (nodeFilter.filterMode == FilterMode.NONE) {
                                    MaterialTheme.colorScheme.onSurface
                                } else {
                                    MaterialTheme.colorScheme.primary
                                }
                            )
                        },
                        text = { Text(stringResource(R.string.nodes_filter)) },
                        onClick = {
                            showMoreMenu = false
                            showFilterDialog = true
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                    DropdownMenuItem(
                        leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Sort, contentDescription = null) },
                        text = { Text(stringResource(R.string.nodes_sort)) },
                        onClick = {
                            showMoreMenu = false
                            showSortDialog = true
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                }
            }
            }
        },
        supportingContentHeight = supportingContentHeight,
        supportingContent = {
            Column(modifier = Modifier.fillMaxSize()) {
                NodeSearchBar(
                    query = searchQuery,
                    onQueryChange = { searchQuery = it },
                    isExpanded = isSearchExpanded,
                    onToggle = { isSearchExpanded = !isSearchExpanded },
                    totalCount = profileNodes.size,
                    filteredCount = visibleNodes.size,
                    activeNodeName = allNodes.firstOrNull { it.id == selectedNodeId }?.displayName,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                )
                if (profileIds.isNotEmpty()) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(profileIds, key = { it }) { profileId ->
                            val profileName = profileNames[profileId]
                                ?: stringResource(R.string.rulesets_unknown_profile, profileId)
                            LiquidGlassFilterChip(
                                selected = currentProfileId == profileId,
                                onClick = {
                                    currentProfileId = profileId
                                    searchQuery = ""
                                },
                                label = {
                                    Text(
                                        text = "$profileName · ${profileNodeCounts[profileId] ?: 0}",
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        fontWeight = if (currentProfileId == profileId) {
                                            FontWeight.SemiBold
                                        } else {
                                            FontWeight.Normal
                                        }
                                    )
                                }
                            )
                        }
                    }
                }
            }
        }
    ) { contentTopPadding ->
        Column(modifier = Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(nodeColumnCount),
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(
                start = 16.dp,
                top = contentTopPadding + 12.dp,
                end = 16.dp,
                bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (onSelectNone != null) {
                item(key = "none", span = { GridItemSpan(maxLineSpan) }) {
                    NodePickerSpecialCard(
                        name = stringResource(R.string.common_none),
                        subtitle = stringResource(R.string.node_picker_no_detour),
                        isSelected = !isAutoSelectionEnabled &&
                            (if (selectedNodeIds != null) selectedNodeIds.isEmpty() else selectedNodeId == null),
                        onClick = {
                            onSelectNone()
                            if (selectedNodeIds == null) onDismiss()
                        }
                    )
                }
            }
            if (onSelectAuto != null) {
                item(key = "automatic-selection", span = { GridItemSpan(maxLineSpan) }) {
                    NodePickerSpecialCard(
                        name = stringResource(R.string.nodes_auto_selection),
                        subtitle = autoSelectionSubtitle,
                        isSelected = isAutoSelectionEnabled,
                        onClick = {
                            onSelectAuto()
                            onDismiss()
                        }
                    )
                }
            }
            if (visibleNodes.isEmpty()) {
                item(key = "empty", span = { GridItemSpan(maxLineSpan) }) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 64.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.dashboard_no_nodes_available),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                items(visibleNodes, key = { it.id + "|" + it.name }) { node ->
                    val isSelected = !isAutoSelectionEnabled &&
                        (if (selectedNodeIds != null) node.id in selectedNodeIds else node.id == selectedNodeId)
                    val onClick = {
                        if (selectedNodeIds != null && onToggleNode != null) {
                            onToggleNode(node)
                        } else {
                            onSelectNode(node)
                            onDismiss()
                        }
                    }
                    if (nodeColumnCount == 1) {
                        NodeCard(
                            name = node.displayName,
                            type = node.protocolDisplay,
                            latency = node.latencyMs,
                            latencyTestMethod = node.latencyTestMethod,
                            latencyTestedAt = node.latencyTestedAt,
                            isSelected = isSelected,
                            hasDetour = node.hasDetour,
                            isTesting = node.id in effectiveTestingNodeIds,
                            onClick = onClick,
                            onEdit = {},
                            onExport = {},
                            onLatency = {},
                            onDelete = {},
                            showActions = false,
                            multiSelect = selectedNodeIds != null
                        )
                    } else {
                        NodeGridCard(
                            name = node.displayName,
                            type = node.protocolDisplay,
                            latency = node.latencyMs,
                            latencyTestMethod = node.latencyTestMethod,
                            latencyTestedAt = node.latencyTestedAt,
                            isSelected = isSelected,
                            hasDetour = node.hasDetour,
                            isTesting = node.id in effectiveTestingNodeIds,
                            onClick = onClick,
                            onEdit = {},
                            onExport = {},
                            onLatency = {},
                            onDelete = {},
                            showActions = false,
                            multiSelect = selectedNodeIds != null
                        )
                    }
                }
            }
        }
        if (selectedNodeIds != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = stringResource(
                        R.string.node_detail_detour_selected_count,
                        selectedNodeIds.size
                    ) + " · " + stringResource(R.string.node_detail_detour_auto_hint),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
        }
        }
    }
}

@Composable
private fun NodePickerSpecialCard(
    name: String,
    subtitle: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    NodeCard(
        name = name,
        type = subtitle,
        isSelected = isSelected,
        onClick = onClick,
        onEdit = {},
        onExport = {},
        onLatency = {},
        onDelete = {},
        showLatency = false,
        showActions = false
    )
}
