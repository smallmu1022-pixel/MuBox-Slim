package com.mubox.app.ui.components

import com.mubox.app.R
import com.mubox.app.model.LatencyAge
import com.mubox.app.model.latencyAge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.ui.theme.*

private val NodeSelectedPulseGreen = Color(0xFF22C55E)
private val NodeDetourPulsePurple = Color(0xFF8B5CF6)

@Composable
private fun Modifier.nodeOverflowMenuPanel(): Modifier {
    // Surface and border come from the unified popup surface in
    // LiquidGlassDropdownMenu; here only the width is set.
    return width(100.dp)
}

/** 节点卡片流量格式化（1 位小数，B/KB/MB/GB/TB），列表与网格卡片共用。 */
private fun formatTraffic(bytes: Long): String {
    if (bytes <= 0) return ""
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unitIndex = 0
    while (value >= 1024 && unitIndex < units.size - 1) {
        value /= 1024
        unitIndex++
    }
    return String.format(java.util.Locale.US, "%.1f %s", value, units[unitIndex])
}

@Suppress("LongParameterList", "LongMethod", "CognitiveComplexMethod", "CyclomaticComplexMethod")
@Composable
fun NodeCard(
    name: String,
    type: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onLatency: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    latency: Long? = null,
    latencyTestMethod: LatencyTestMethod? = null,
    latencyTestedAt: Long? = null,
    hasDetour: Boolean = false,
    isSwitching: Boolean = false,
    isTesting: Boolean = false,
    trafficUsed: Long = 0,
    showLatency: Boolean = true,
    showActions: Boolean = true,
    multiSelect: Boolean = false
) {
    var showMenu by remember { mutableStateOf(false) }
    val listInteractionSource = remember { MutableInteractionSource() }

    val shape = RoundedCornerShape(16.dp)
    val useLiquidGlass = isLiquidGlassTheme()
    val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    val borderWidth = 1.dp
    val cardModifier = if (useLiquidGlass) {
        modifier
            .fillMaxWidth()
            .liquidGlassPanel(shape = shape, selected = isSelected, shadowElevation = 0.dp)
    } else {
        modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(borderWidth, borderColor, shape)
    }
    Box(
        modifier = cardModifier
            .semantics { selected = isSelected }
            .liquidGlassPressFeedback(
                interactionSource = listInteractionSource,
                label = "liquid_glass_node_card_scale",
                onClick = onClick
            )
            .padding(16.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f)
            ) {
                if (multiSelect) {
                    MultiSelectCheckIndicator(selected = isSelected)
                } else {
                    SelectedPulseIndicator(
                        selected = isSelected,
                        hasDetour = hasDetour,
                        animationLabel = "node_list_selected",
                        isSwitching = isSwitching
                    )
                }

                Spacer(modifier = Modifier.width(16.dp))

                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = type,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.width(if (showLatency) 8.dp else 0.dp))

                        if (isTesting && showLatency) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(12.dp),
                                color = liquidGlassProgressColor(
                                    MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                                ),
                                strokeWidth = 2.dp,
                                trackColor = liquidGlassProgressTrackColor(Color.Transparent)
                            )
                        } else {
                            val placeholderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                            val latencyColor = remember(latency) {
                                when {
                                    latency == null -> placeholderColor
                                    latency < 0 -> placeholderColor // 超时灰显
                                    latency < 100 -> Color(0xFF3DDC84)
                                    latency <= 200 -> Color(0xFFFFC857)
                                    else -> Color(0xFFFF7B72)
                                }
                            }
                            val timeoutText = stringResource(R.string.common_timeout)
                            val ipv6OnlyText = stringResource(R.string.common_ipv6_only)
                            val dnsFailedText = stringResource(R.string.common_dns_failed)
                            val refusedText = stringResource(R.string.common_refused)
                            val ageSuffix = latencyAgeSuffix(latencyTestedAt)
                            val latencyText = remember(
                                showLatency,
                                latency,
                                ageSuffix,
                                timeoutText,
                                ipv6OnlyText,
                                dnsFailedText,
                                refusedText
                            ) {
                                when {
                                    !showLatency -> ""
                                    latency == null -> "---"
                                    latency == com.mubox.app.model.PingResultCode.IPV6_ONLY -> ipv6OnlyText
                                    latency == com.mubox.app.model.PingResultCode.DNS_FAILED -> dnsFailedText
                                    latency == com.mubox.app.model.PingResultCode.REFUSED -> refusedText
                                    latency < 0 -> timeoutText
                                    else -> "${latency}ms$ageSuffix"
                                }
                            }
                            val latencyWeight = if (latency == null) FontWeight.Normal else FontWeight.Bold

                            Text(
                                text = latencyText,
                                style = MaterialTheme.typography.labelSmall,
                                color = latencyColor,
                                fontWeight = latencyWeight
                            )
                        }
                    }
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = if (trafficUsed > 0 || showActions) Modifier.padding(start = 8.dp) else Modifier
            ) {
                if (trafficUsed > 0) {
                    Text(
                        text = "本月 " + formatTraffic(trafficUsed),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = liquidGlassMutedContentColor(Color(0xFF9575CD)),
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }

                Box(
                    modifier = Modifier
                        .wrapContentSize(Alignment.TopStart)
                ) {
                    // showActions=false 的卡片（自动选择等）保留同尺寸的禁用按钮占位：
                    // 圆圈位置与普通卡片严格一致；不许用 size(0) 隐藏，
                    // 否则按钮会被最小触控尺寸挤出卡片（曾出现圆圈半挂在卡外）。
                    IconButton(
                        onClick = { showMenu = true },
                        enabled = showActions,
                        modifier = Modifier
                            .size(48.dp)
                            .liquidGlassIconButtonPanel(shadowElevation = 3.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.MoreVert,
                            contentDescription = if (showActions) "More" else null,
                            tint = if (showActions) {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            } else {
                                Color.Transparent
                            },
                            modifier = Modifier.size(20.dp)
                        )
                    }

                    MaterialTheme(
                        shapes = MaterialTheme.shapes.copy(extraSmall = RoundedCornerShape(12.dp))
                    ) {
                        LiquidGlassDropdownMenu(
                            expanded = showActions && showMenu,
                            onDismissRequest = { showMenu = false },
                            modifier = Modifier.nodeOverflowMenuPanel()
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            stringResource(R.string.common_edit),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    showMenu = false
                                    onEdit()
                                },
                                colors = liquidGlassDropdownMenuItemColors()
                            )
                            DropdownMenuItem(
                                text = {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            stringResource(R.string.common_export),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    showMenu = false
                                    onExport()
                                },
                                colors = liquidGlassDropdownMenuItemColors()
                            )
                            DropdownMenuItem(
                                text = {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            stringResource(R.string.common_latency),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    showMenu = false
                                    onLatency()
                                },
                                colors = liquidGlassDropdownMenuItemColors()
                            )
                            DropdownMenuItem(
                                text = {
                                    Box(
                                        modifier = Modifier.fillMaxWidth(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            stringResource(R.string.common_delete),
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                },
                                onClick = {
                                    showMenu = false
                                    onDelete()
                                },
                                colors = liquidGlassDropdownMenuItemColors()
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun BreathingDot(animationLabel: String, color: Color) {
    val infiniteTransition = rememberInfiniteTransition(label = "${animationLabel}_pulse")
    val pulseProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "${animationLabel}_pulse_progress"
    )

    Box(
        modifier = Modifier.size(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .graphicsLayer {
                    val pulseScale = 0.75f + (pulseProgress * 0.5f)
                    scaleX = pulseScale
                    scaleY = pulseScale
                    alpha = 0.36f - (pulseProgress * 0.18f)
                }
                .background(color, CircleShape)
        )
        Box(
            modifier = Modifier
                .size(7.dp)
                .background(color, CircleShape)
        )
    }
}

@Composable
internal fun MultiSelectCheckIndicator(selected: Boolean, slotSize: Dp = 24.dp) {
    Box(
        modifier = Modifier
            .size(slotSize)
            .background(
                if (selected) Color(0xFF3DDC84) else Color.Transparent,
                CircleShape
            )
            .border(
                width = 2.dp,
                color = if (selected) Color(0xFF3DDC84) else MaterialTheme.colorScheme.outline,
                shape = CircleShape
            ),
        contentAlignment = Alignment.Center
    ) {
        if (selected) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = Color(0xFF06281A),
                modifier = Modifier.size(slotSize * 0.65f)
            )
        }
    }
}

@Composable
internal fun SelectedPulseIndicator(
    selected: Boolean,
    animationLabel: String,
    hasDetour: Boolean = false,
    isSwitching: Boolean = false,
    slotSize: Dp = 24.dp
) {
    val indicatorColor = if (hasDetour) NodeDetourPulsePurple else NodeSelectedPulseGreen
    Box(
        modifier = Modifier.size(slotSize),
        contentAlignment = Alignment.Center
    ) {
        if (isSwitching) {
            CircularProgressIndicator(
                modifier = Modifier.size(slotSize.coerceAtMost(16.dp)),
                color = NodeSelectedPulseGreen,
                strokeWidth = 2.dp
            )
        } else {
            AnimatedVisibility(
                visible = selected,
                enter = fadeIn(
                    animationSpec = tween(durationMillis = 200, easing = FastOutSlowInEasing)
                ) + scaleIn(
                    initialScale = 0.55f,
                    animationSpec = tween(durationMillis = 220, easing = FastOutSlowInEasing)
                ),
                exit = fadeOut(
                    animationSpec = tween(durationMillis = 160, easing = FastOutSlowInEasing)
                ) + scaleOut(
                    targetScale = 0.55f,
                    animationSpec = tween(durationMillis = 180, easing = FastOutSlowInEasing)
                )
            ) {
                BreathingDot(animationLabel = animationLabel, color = indicatorColor)
            }
        }
    }
}

@Suppress("LongParameterList", "LongMethod", "CognitiveComplexMethod")
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun NodeGridCard(
    name: String,
    type: String,
    isSelected: Boolean,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onExport: () -> Unit,
    onLatency: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    latency: Long? = null,
    latencyTestMethod: LatencyTestMethod? = null,
    latencyTestedAt: Long? = null,
    hasDetour: Boolean = false,
    isSwitching: Boolean = false,
    isTesting: Boolean = false,
    trafficUsed: Long = 0,
    showLatency: Boolean = true,
    showActions: Boolean = true,
    multiSelect: Boolean = false
) {
    var showMenu by remember { mutableStateOf(false) }
    val gridInteractionSource = remember { MutableInteractionSource() }

    val shape = RoundedCornerShape(12.dp)
    val useLiquidGlass = isLiquidGlassTheme()
    val borderColor = if (isSelected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
    }
    val borderWidth = 1.dp
    val cardModifier = if (useLiquidGlass) {
        modifier
            .fillMaxWidth()
            .height(84.dp)
            .liquidGlassPanel(
                shape = shape,
                selected = isSelected,
                shadowElevation = 0.dp
            )
    } else {
        modifier
            .fillMaxWidth()
            .height(84.dp)
            .background(MaterialTheme.colorScheme.surface, shape)
            .border(borderWidth, borderColor, shape)
    }
    Box(
        modifier = cardModifier
            .semantics { selected = isSelected }
            .liquidGlassPressFeedback(
                interactionSource = gridInteractionSource,
                label = "liquid_glass_node_grid_card_scale",
                onLongClick = if (showActions) ({ showMenu = true }) else null,
                onClick = onClick
            )
            .padding(10.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 名称与选中指示器独立占位，双列和三列下都不会互相覆盖。
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.Top
            ) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                if (multiSelect) {
                    MultiSelectCheckIndicator(selected = isSelected, slotSize = 20.dp)
                } else {
                    SelectedPulseIndicator(
                        selected = isSelected,
                        animationLabel = "node_grid_selected",
                        hasDetour = hasDetour,
                        isSwitching = isSwitching,
                        slotSize = 16.dp
                    )
                }
            }

            // Protocol & Latency
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Protocol
                Text(
                    text = type,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )

                Spacer(modifier = Modifier.width(if (showLatency) 4.dp else 0.dp))

                // Latency / Testing
                if (isTesting && showLatency) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(10.dp),
                        color = liquidGlassProgressColor(
                            MaterialTheme.colorScheme.primary.copy(alpha = 0.7f)
                        ),
                        strokeWidth = 1.5.dp,
                        trackColor = liquidGlassProgressTrackColor(Color.Transparent)
                    )
                } else {
                    val placeholderColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                    val latencyColor = remember(latency) {
                        when {
                            latency == null -> placeholderColor
                            latency < 0 -> placeholderColor // 超时灰显
                            latency < 100 -> Color(0xFF3DDC84)
                            latency <= 200 -> Color(0xFFFFC857)
                            else -> Color(0xFFFF7B72)
                        }
                    }
                    val timeoutText = stringResource(R.string.common_timeout)
                    val ipv6OnlyText = stringResource(R.string.common_ipv6_only)
                    val ageSuffix = latencyAgeSuffix(latencyTestedAt)
                    val latencyText = remember(showLatency, latency, timeoutText, ipv6OnlyText, ageSuffix) {
                        when {
                            !showLatency -> ""
                            latency == null -> "---"
                            latency == com.mubox.app.model.PingResultCode.IPV6_ONLY -> ipv6OnlyText
                            latency < 0 -> timeoutText
                            else -> "${latency}ms$ageSuffix"
                        }
                    }
                    Text(
                        text = latencyText,
                        style = MaterialTheme.typography.labelSmall,
                        color = latencyColor,
                        fontWeight = if (latency == null) FontWeight.Normal else FontWeight.Bold,
                        maxLines = 1
                    )
                }
                if (trafficUsed > 0) {
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "本月 " + formatTraffic(trafficUsed),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = liquidGlassMutedContentColor(Color(0xFF9575CD)),
                        maxLines = 1
                    )
                }
            }
        }

        if (showActions && showMenu) {
            MaterialTheme(
                shapes = MaterialTheme.shapes.copy(extraSmall = RoundedCornerShape(12.dp))
            ) {
                LiquidGlassDropdownMenu(
                    expanded = showMenu,
                    onDismissRequest = { showMenu = false },
                    modifier = Modifier.nodeOverflowMenuPanel()
                ) {
                    DropdownMenuItem(
                        text = {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    stringResource(R.string.common_edit),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        },
                        onClick = {
                            showMenu = false
                            onEdit()
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                    DropdownMenuItem(
                        text = {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    stringResource(R.string.common_export),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        },
                        onClick = {
                            showMenu = false
                            onExport()
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                    DropdownMenuItem(
                        text = {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    stringResource(R.string.common_latency),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        },
                        onClick = {
                            showMenu = false
                            onLatency()
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                    DropdownMenuItem(
                        text = {
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    stringResource(R.string.common_delete),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        },
                        onClick = {
                            showMenu = false
                            onDelete()
                        },
                        colors = liquidGlassDropdownMenuItemColors()
                    )
                }
            }
        }
    }
}

@Composable
private fun latencyAgeSuffix(testedAt: Long?): String {
    val age = latencyAge(testedAt, System.currentTimeMillis()) ?: return ""
    val text = when (age) {
        LatencyAge.JustNow -> stringResource(R.string.latency_age_just_now)
        is LatencyAge.Minutes -> stringResource(R.string.latency_age_minutes, age.value)
        is LatencyAge.Hours -> stringResource(R.string.latency_age_hours, age.value)
        is LatencyAge.Days -> stringResource(R.string.latency_age_days, age.value)
    }
    return " · $text"
}
