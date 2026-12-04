package com.mubox.app.ui.screens

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import java.util.Locale
import androidx.navigation.NavController
import com.mubox.app.R
import com.mubox.app.repository.AppTrafficStats
import com.mubox.app.repository.InstalledAppsRepository
import com.mubox.app.repository.NodeTrafficStats
import com.mubox.app.repository.TrafficPeriod
import com.mubox.app.repository.TrafficRepository
import com.mubox.app.ui.components.ConfirmDialog
import com.mubox.app.ui.components.FloatingPageLayout
import com.mubox.app.ui.components.StandardCard
import com.mubox.app.ui.theme.LiquidGlassFilterChip
import com.mubox.app.ui.theme.isLiquidGlassTheme
import com.mubox.app.ui.theme.liquidGlassPanel
import com.mubox.app.ui.theme.liquidGlassPressFeedback
import com.mubox.app.ui.theme.liquidGlassProgressColor
import com.mubox.app.ui.theme.liquidGlassProgressTrackColor
import com.mubox.app.viewmodel.TrafficStatsViewModel
import com.mubox.app.ui.theme.liquidGlassTopAppBarContainerColor

private val chartColors = listOf(
    Color(0xFF2D83CC),
    Color(0xFF43A7D9),
    Color(0xFF68BCE7),
    Color(0xFF86CBEF),
    Color(0xFF5E92C2),
    Color(0xFF8FAEC8),
    Color(0xFF3D9DC8),
    Color(0xFF9CC4E2),
    Color(0xFF6E9FCB),
    Color(0xFFB1C7D9)
)

@Composable
private fun Modifier.trafficStatIconPanel(defaultColor: Color): Modifier {
    return if (isLiquidGlassTheme()) {
        liquidGlassPanel(shape = CircleShape, shadowElevation = 6.dp)
    } else {
        background(defaultColor, CircleShape)
    }
}

@Composable
private fun Modifier.trafficRankPanel(defaultColor: Color): Modifier {
    return if (isLiquidGlassTheme()) {
        liquidGlassPanel(shape = CircleShape, selected = true, shadowElevation = 5.dp)
    } else {
        background(defaultColor, CircleShape)
    }
}

@Composable
private fun trafficRankTextColor(rank: Int): Color {
    return if (isLiquidGlassTheme()) {
        MaterialTheme.colorScheme.primary
    } else if (rank <= 3) {
        Color.White
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
}

@Composable
private fun Modifier.trafficLegendMarkerPanel(defaultColor: Color): Modifier {
    return if (isLiquidGlassTheme()) {
        size(14.dp)
            .liquidGlassPanel(shape = CircleShape, selected = true, shadowElevation = 3.dp)
    } else {
        size(12.dp)
            .clip(CircleShape)
            .background(defaultColor)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod")
fun TrafficStatsScreen(
    navController: NavController,
    viewModel: TrafficStatsViewModel = viewModel()
) {
    val scrollState = rememberScrollState()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    var showClearDialog by remember { mutableStateOf(false) }
    val useLiquidGlass = isLiquidGlassTheme()

    // Refresh button interaction
    val refreshInteractionSource = remember { MutableInteractionSource() }
    val isRefreshPressed = if (useLiquidGlass) {
        refreshInteractionSource.collectIsPressedAsState().value
    } else {
        false
    }

    val refreshRotation = if (uiState.isLoading) {
        val transition = rememberInfiniteTransition(label = "refresh")
        val rotation by transition.animateFloat(
            initialValue = 0f,
            targetValue = 360f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1000, easing = LinearEasing)
            ),
            label = "refresh_rotation"
        )
        rotation
    } else {
        0f
    }

    if (showClearDialog) {
        ConfirmDialog(
            title = stringResource(R.string.traffic_stats_clear_title),
            message = stringResource(R.string.traffic_stats_clear_message),
            confirmText = stringResource(R.string.traffic_stats_clear_button),
            onConfirm = {
                viewModel.clearAllStats()
                showClearDialog = false
            },
            onDismiss = { showClearDialog = false }
        )
    }

    FloatingPageLayout(
        title = stringResource(R.string.traffic_stats_title),
        onBack = { navController.popBackStack() },
        actions = {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(
                        if (isRefreshPressed || uiState.isLoading) {
                            MaterialTheme.colorScheme.primary.copy(
                                alpha = if (useLiquidGlass) 0.12f else 0.2f
                            )
                        } else {
                            Color.Transparent
                        }
                    )
                    .liquidGlassPressFeedback(
                        useLiquidGlass = useLiquidGlass,
                        pressedScale = 0.96f,
                        animationSpec = tween(durationMillis = 150),
                        label = "liquid_glass_traffic_refresh_scale",
                        interactionSource = refreshInteractionSource,
                        onClick = viewModel::refresh
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Rounded.Refresh,
                    contentDescription = stringResource(R.string.common_refresh),
                    tint = if (uiState.isLoading) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onBackground
                    },
                    modifier = if (uiState.isLoading) {
                        Modifier.rotate(refreshRotation)
                    } else {
                        Modifier
                    }
                )
            }
            IconButton(onClick = { showClearDialog = true }) {
                Icon(
                    Icons.Rounded.Delete,
                    contentDescription = stringResource(R.string.traffic_stats_clear_title),
                    tint = MaterialTheme.colorScheme.onBackground
                )
            }
        },
        circularAction = false
    ) { contentTopPadding ->
        Scaffold(
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            containerColor = liquidGlassTopAppBarContainerColor(MaterialTheme.colorScheme.background)
        ) { innerPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .verticalScroll(scrollState)
                    .padding(
                        start = 16.dp,
                        top = contentTopPadding + 16.dp,
                        end = 16.dp,
                        bottom = 16.dp
                    )
                    .navigationBarsPadding()
            ) {
                PeriodSelector(
                    selectedPeriod = uiState.selectedPeriod,
                    onPeriodSelected = { viewModel.selectPeriod(it) }
                )

                Spacer(modifier = Modifier.height(16.dp))

                uiState.summary?.let { summary ->
                    TotalTrafficCard(
                        totalUpload = summary.totalUpload,
                        totalDownload = summary.totalDownload,
                        proxyTotal = uiState.proxyTotal
                    )

                    Spacer(modifier = Modifier.height(16.dp))

                    if (uiState.nodePercentages.isNotEmpty()) {
                        TrafficDistributionCard(
                            nodePercentages = uiState.nodePercentages.take(8),
                            nodeNames = uiState.nodeNames
                        )

                        Spacer(modifier = Modifier.height(16.dp))
                    }

                    if (uiState.topNodes.isNotEmpty()) {
                        NodeRankingCard(
                            nodes = uiState.topNodes,
                            totalTraffic = summary.totalUpload + summary.totalDownload,
                            nodeNames = uiState.nodeNames
                        )
                    }

                    if (uiState.appSplit.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(16.dp))

                        AppSplitCard(
                            apps = uiState.appSplit,
                            appNames = uiState.appNames
                        )
                    }
                }

                if (uiState.summary == null ||
                    (uiState.topNodes.isEmpty() && uiState.appSplit.isEmpty())
                ) {
                    EmptyStateCard()
                }

                Spacer(modifier = Modifier.height(32.dp))
            }
        }
    }
}

@Composable
private fun PeriodSelector(
    selectedPeriod: TrafficPeriod,
    onPeriodSelected: (TrafficPeriod) -> Unit
) {
    val useLiquidGlass = isLiquidGlassTheme()
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        TrafficPeriod.entries.forEach { period ->
            val label = when (period) {
                TrafficPeriod.TODAY -> stringResource(R.string.traffic_stats_period_today)
                TrafficPeriod.THIS_WEEK -> stringResource(R.string.traffic_stats_period_this_week)
                TrafficPeriod.THIS_MONTH -> stringResource(R.string.traffic_stats_period_this_month)
                TrafficPeriod.ALL_TIME -> stringResource(R.string.traffic_stats_period_all)
            }
            val isSelected = selectedPeriod == period
            LiquidGlassFilterChip(
                selected = isSelected,
                onClick = { onPeriodSelected(period) },
                label = {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium
                    )
                },
                colors = FilterChipDefaults.filterChipColors(
                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                )
            )
        }
    }
}

@Composable
private fun TotalTrafficCard(
    totalUpload: Long,
    totalDownload: Long,
    proxyTotal: Long
) {
    StandardCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.traffic_stats_total_traffic),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly
            ) {
                TrafficStatItem(
                    icon = Icons.Rounded.ArrowUpward,
                    label = stringResource(R.string.traffic_stats_upload),
                    value = formatBytes(totalUpload),
                    color = Color(0xFF22C55E)
                )
                TrafficStatItem(
                    icon = Icons.Rounded.ArrowDownward,
                    label = stringResource(R.string.traffic_stats_download),
                    value = formatBytes(totalDownload),
                    color = Color(0xFF3B82F6)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(
                        R.string.traffic_stats_total_format,
                        formatBytes(totalUpload + totalDownload)
                    ),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // 代理流量：总计里走代理的那部分（和首页“今日代理流量”同一个数）。
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                Text(
                    text = stringResource(
                        R.string.traffic_stats_proxy_traffic,
                        formatBytes(proxyTotal)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun TrafficStatItem(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String,
    color: Color
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .trafficStatIconPanel(color.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(24.dp)
            )
        }
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
private fun TrafficDistributionCard(
    nodePercentages: List<Pair<NodeTrafficStats, Float>>,
    nodeNames: Map<String, String>
) {
    StandardCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.traffic_stats_distribution),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(16.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center
            ) {
                DonutChart(
                    data = nodePercentages.map { it.second },
                    colors = chartColors.take(nodePercentages.size),
                    modifier = Modifier.size(160.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))

            nodePercentages.forEachIndexed { index, (stats, percentage) ->
                ChartLegendItem(
                    color = chartColors[index % chartColors.size],
                    label = stats.nodeId?.let { nodeNames[it] }
                        ?: stats.nodeName
                        ?: stringResource(R.string.traffic_stats_unknown_node),
                    percentage = percentage,
                    traffic = formatBytes(stats.upload + stats.download)
                )
                if (index < nodePercentages.size - 1) {
                    Spacer(modifier = Modifier.height(8.dp))
                }
            }
        }
    }
}

@Composable
private fun DonutChart(
    data: List<Float>,
    colors: List<Color>,
    modifier: Modifier = Modifier
) {
    val total = data.sum()
    if (total <= 0f) return

    val animatedProgress by animateFloatAsState(
        targetValue = 1f,
        animationSpec = tween(durationMillis = 800),
        label = "donut_animation"
    )

    Canvas(modifier = modifier) {
        val strokeWidth = 32.dp.toPx()
        val radius = (size.minDimension - strokeWidth) / 2
        val center = Offset(size.width / 2, size.height / 2)

        var startAngle = -90f

        data.forEachIndexed { index, value ->
            val sweepAngle = (value / total) * 360f * animatedProgress
            drawArc(
                color = colors[index % colors.size],
                startAngle = startAngle,
                sweepAngle = sweepAngle,
                useCenter = false,
                topLeft = Offset(center.x - radius, center.y - radius),
                size = Size(radius * 2, radius * 2),
                style = Stroke(width = strokeWidth, cap = StrokeCap.Butt)
            )
            startAngle += sweepAngle
        }
    }
}

@Composable
private fun ChartLegendItem(
    color: Color,
    label: String,
    percentage: Float,
    traffic: String
) {
    val useLiquidGlass = isLiquidGlassTheme()
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .trafficLegendMarkerPanel(color)
        ) {
            if (useLiquidGlass) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .background(color, CircleShape)
                )
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(
            text = String.format(Locale.US, "%.1f%%", percentage),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(
            text = traffic,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.primary
        )
    }
}

@Composable
private fun NodeRankingCard(
    nodes: List<NodeTrafficStats>,
    totalTraffic: Long,
    nodeNames: Map<String, String>
) {
    StandardCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.traffic_stats_top_nodes),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(12.dp))

            nodes.forEachIndexed { index, stats ->
                NodeRankingItem(
                    rank = index + 1,
                    stats = stats,
                    totalTraffic = totalTraffic,
                    color = chartColors[index % chartColors.size],
                    displayName = stats.nodeId?.let { nodeNames[it] }
                        ?: stats.nodeName
                        ?: stringResource(R.string.traffic_stats_unknown_node)
                )
                if (index < nodes.size - 1) {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
@Suppress("LongMethod")
private fun NodeRankingItem(
    rank: Int,
    stats: NodeTrafficStats,
    totalTraffic: Long,
    color: Color,
    displayName: String
) {
    val nodeTotal = stats.upload + stats.download
    val progress = if (totalTraffic > 0) nodeTotal.toFloat() / totalTraffic else 0f
    val rankColor = when (rank) {
        1 -> Color(0xFFFFD700)
        2 -> Color(0xFFC0C0C0)
        3 -> Color(0xFFCD7F32)
        else -> MaterialTheme.colorScheme.surfaceVariant
    }

    val animatedProgress by animateFloatAsState(
        targetValue = progress,
        animationSpec = tween(durationMillis = 600),
        label = "progress_animation"
    )

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .trafficRankPanel(rankColor),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = rank.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = trafficRankTextColor(rank)
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = displayName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Row {
                    Text(
                        text = stringResource(R.string.traffic_stats_upload_short, formatBytes(stats.upload)),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF22C55E)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(R.string.traffic_stats_download_short, formatBytes(stats.download)),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF3B82F6)
                    )
                }
            }

            Text(
                text = formatBytes(nodeTotal),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        LinearProgressIndicator(
            progress = { animatedProgress },
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp)),
            color = liquidGlassProgressColor(color),
            trackColor = liquidGlassProgressTrackColor(MaterialTheme.colorScheme.surfaceVariant),
        )
    }
}

@Composable
private fun AppSplitCard(
    apps: List<AppTrafficStats>,
    appNames: Map<String, String>
) {
    val context = LocalContext.current
    val installedAppsRepository = remember {
        InstalledAppsRepository.getInstance(context)
    }
    StandardCard {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = stringResource(R.string.traffic_stats_app_split),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(12.dp))

            apps.forEachIndexed { index, stats ->
                AppSplitRow(
                    stats = stats,
                    displayName = stats.packageName?.let { appNames[it] }
                        ?: stats.appName
                        ?: stringResource(R.string.traffic_stats_app_unattributed),
                    loadIcon = installedAppsRepository::loadIcon
                )
                if (index < apps.size - 1) {
                    Spacer(modifier = Modifier.height(12.dp))
                }
            }
        }
    }
}

@Composable
private fun rememberAppIcon(
    packageName: String,
    loadIcon: suspend (String) -> Bitmap?
): Bitmap? {
    var icon by remember(packageName) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(packageName, loadIcon) {
        icon = loadIcon(packageName)
    }
    return icon
}

@Composable
private fun AppSplitRow(
    stats: AppTrafficStats,
    displayName: String,
    loadIcon: suspend (String) -> Bitmap?
) {
    val packageName = stats.packageName
    val icon = if (packageName != null &&
        packageName != TrafficRepository.UNATTRIBUTED_APP_ID
    ) {
        rememberAppIcon(packageName, loadIcon)
    } else {
        null
    }
    val proxyTotal = stats.proxyUpload + stats.proxyDownload
    val directTotal = stats.directUpload + stats.directDownload
    val otherTotal = stats.otherUpload + stats.otherDownload
    val legend = stringResource(
        R.string.traffic_stats_app_split_format,
        formatBytes(proxyTotal),
        formatBytes(directTotal)
    )
    val legendText = if (otherTotal > 0) {
        "$legend · " + stringResource(
            R.string.traffic_stats_app_split_other,
            formatBytes(otherTotal)
        )
    } else {
        legend
    }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (icon != null) {
                Image(
                    bitmap = icon.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "?",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Text(
                text = displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )

            Text(
                text = formatBytes(stats.total),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // 分流条：蓝色=代理，绿色=直连，灰色=无法判定（只在“未归属”行出现）。
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(6.dp)
                .clip(RoundedCornerShape(3.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant)
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                if (proxyTotal > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(proxyTotal.toFloat())
                            .background(Color(0xFF3B82F6))
                    )
                }
                if (directTotal > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(directTotal.toFloat())
                            .background(Color(0xFF22C55E))
                    )
                }
                if (otherTotal > 0) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .weight(otherTotal.toFloat())
                            .background(Color(0xFF94A3B8))
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(6.dp))

        Text(
            text = legendText,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EmptyStateCard() {
    StandardCard {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = stringResource(R.string.traffic_stats_no_data),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.traffic_stats_no_data_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
            )
        }
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val kb = bytes / 1024.0
    if (kb < 1024) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    if (mb < 1024) return String.format(Locale.US, "%.1f MB", mb)
    val gb = mb / 1024.0
    return String.format(Locale.US, "%.2f GB", gb)
}
