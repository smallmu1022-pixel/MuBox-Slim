package com.mubox.app.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.mubox.app.R
import com.mubox.app.ui.theme.isLiquidGlassTheme
import com.mubox.app.ui.theme.liquidGlassPanel
import com.mubox.app.ui.theme.liquidGlassProgressColor
import com.mubox.app.ui.theme.liquidGlassProgressTrackColor
import com.mubox.app.utils.ExitIpFetcher
import com.mubox.app.viewmodel.ExitIpState
import com.mubox.app.viewmodel.formatConnectedDurationHms

@Suppress("LongMethod")
@Composable
fun InfoCard(
    modifier: Modifier = Modifier,
    uploadSpeed: String = "0 KB/s",
    downloadSpeed: String = "0 KB/s",
    ping: String = "0 ms",
    isPingLoading: Boolean = false,
    onPingClick: (() -> Unit)? = null,
    durationMs: Long? = null,
    exitIpState: ExitIpState? = null,
    ipHidden: Boolean = false,
    onToggleIpVisibility: (() -> Unit)? = null,
    onRefreshExitIp: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(16.dp)
    val containerModifier = if (isLiquidGlassTheme()) {
        modifier
            .fillMaxWidth()
            .liquidGlassPanel(shape = shape)
    } else {
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(1.dp, MaterialTheme.colorScheme.outline, shape)
    }

    Column(modifier = containerModifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 三等分，保证水平间距一致且整体居中
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center
            ) {
                InfoItem(
                    icon = Icons.Rounded.ArrowUpward,
                    label = stringResource(R.string.info_card_upload),
                    value = uploadSpeed
                )
            }
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center
            ) {
                InfoItem(
                    icon = Icons.Rounded.ArrowDownward,
                    label = stringResource(R.string.info_card_download),
                    value = downloadSpeed
                )
            }
            Box(
                modifier = Modifier.weight(1f),
                contentAlignment = Alignment.Center
            ) {
                // 固定正圆点击区，加载态不变成圆角矩形
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .then(
                            if (onPingClick != null) {
                                Modifier.clickable(
                                    enabled = !isPingLoading,
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = true),
                                    onClick = onPingClick
                                )
                            } else {
                                Modifier
                            }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    InfoItem(
                        icon = Icons.Rounded.Speed,
                        label = stringResource(R.string.info_card_ping),
                        value = ping,
                        isLoading = isPingLoading
                    )
                }
            }
        }

        // 底部一行：已连接时长（左）+ 出口 IP（右）。原首页独立 ExitIpRow
        // 并入流量卡；durationMs 与 exitIpState 同时传入时才显示。
        if (durationMs != null && exitIpState != null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .height(1.dp)
                    .background(MaterialTheme.colorScheme.outlineVariant)
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 3.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 左：已连接时长（stats.duration 每秒走一格；未连接时为 0 -> 00:00:00）
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.dashboard_connected_duration),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = formatConnectedDurationHms(durationMs),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                // 中间分隔线
                Box(
                    modifier = Modifier
                        .width(1.dp)
                        .height(24.dp)
                        .background(MaterialTheme.colorScheme.outlineVariant)
                )
                // 右：出口 IP
                Column(
                    modifier = Modifier.weight(1f),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(R.string.dashboard_exit_ip),
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = when (val state = exitIpState) {
                                ExitIpState.Unavailable -> "—"
                                ExitIpState.Failed -> stringResource(R.string.dashboard_exit_ip_failed)
                                is ExitIpState.Available ->
                                    if (ipHidden) ExitIpFetcher.maskExitIp(state.ip) else state.ip
                            },
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            // 已拿到 IP 或获取失败时，点 IP 手动重新拉取一次；
                            // 未连接（“—”）时不响应点击。
                            modifier = if (exitIpState is ExitIpState.Available || exitIpState is ExitIpState.Failed) {
                                Modifier.clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ripple(bounded = false, radius = 12.dp),
                                    onClick = { onRefreshExitIp?.invoke() }
                                )
                            } else {
                                Modifier
                            }
                        )
                        if (exitIpState is ExitIpState.Available) {
                            // 不用 IconButton：它强制 48dp 最小触摸区，会把行高撑大；
                            // 这里用小面积 clickable，保持行高约 36dp。
                            Row(
                                modifier = Modifier
                                    .clickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = ripple(bounded = false, radius = 12.dp),
                                        onClick = { onToggleIpVisibility?.invoke() }
                                    )
                                    .padding(2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (ipHidden) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = stringResource(
                                        if (ipHidden) R.string.dashboard_exit_ip_show else R.string.dashboard_exit_ip_hide
                                    ),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun InfoItem(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    label: String,
    value: String,
    isLoading: Boolean = false
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.height(4.dp))
        Box(
            modifier = Modifier.height(24.dp),
            contentAlignment = Alignment.Center
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = liquidGlassProgressColor(MaterialTheme.colorScheme.onSurface),
                    strokeWidth = 2.dp,
                    trackColor = liquidGlassProgressTrackColor(Color.Transparent)
                )
            } else {
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
