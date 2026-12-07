package com.mubox.app.ui

import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.mubox.app.R
import com.mubox.app.model.NodeUi
import com.mubox.app.repository.ConfigRepository
import com.mubox.app.repository.SettingsRepository
import com.mubox.app.repository.setActiveNodeWithResult
import com.mubox.app.ui.theme.LiquidGlassDialogEffect
import com.mubox.app.ui.theme.SingBoxTheme
import com.mubox.app.ui.theme.isLiquidGlassTheme
import com.mubox.app.ui.theme.liquidGlassDialogPanel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 通知栏“切换节点”弹窗：透明 Activity，只显示一个居中的节点选择框。
 *
 * 主题跟随系统：内容包在 SingBoxTheme 里，appTheme 默认 SYSTEM，
 * 由 isSystemInDarkTheme 决定深浅色，和主界面同一套主题，不写死深色。
 * 点某个节点后走 ConfigRepository.setActiveNodeWithResult 完整选择事务
 * （授权 + 重新生成配置 + 热切或重启，和节点列表里点选同一条路），
 * 切完 Toast 提示并关闭。
 */
class NodeSwitchPickerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val settingsRepository = remember { SettingsRepository.getInstance(this) }
            val settings by settingsRepository.settings.collectAsStateWithLifecycle()
            SingBoxTheme(appTheme = settings.appTheme) {
                NodeSwitchPickerDialog(
                    onDismiss = { finish() },
                    onSwitch = { node -> switchToNode(node) }
                )
            }
        }
    }

    private fun switchToNode(node: NodeUi) {
        lifecycleScope.launch {
            val repository = ConfigRepository.getInstance(this@NodeSwitchPickerActivity)
            val result = repository.setActiveNodeWithResult(node.id)
            val message = when (result) {
                is ConfigRepository.NodeSwitchResult.Success,
                is ConfigRepository.NodeSwitchResult.NotRunning ->
                    getString(R.string.node_switch_success, node.name)
                is ConfigRepository.NodeSwitchResult.Failed -> result.reason
            }
            Toast.makeText(this@NodeSwitchPickerActivity, message, Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}

@Composable
private fun Modifier.nodeSwitchPickerPanel(shape: RoundedCornerShape = RoundedCornerShape(28.dp)): Modifier {
    return if (isLiquidGlassTheme()) {
        liquidGlassDialogPanel(shape = shape, shadowElevation = 24.dp)
    } else {
        background(MaterialTheme.colorScheme.surface, shape)
    }
}

@Composable
private fun NodeSwitchPickerDialog(
    onDismiss: () -> Unit,
    onSwitch: (NodeUi) -> Unit
) {
    val context = LocalContext.current
    val configRepository = remember { ConfigRepository.getInstance(context) }
    val nodes by configRepository.nodes.collectAsStateWithLifecycle()
    val activeNodeId by configRepository.activeNodeId.collectAsStateWithLifecycle()
    var switching by remember { mutableStateOf(false) }
    var loadTimedOut by remember { mutableStateOf(false) }

    // 冷启动时节点列表还在从磁盘加载，先转圈；3 秒还没出来就显示“暂无可用节点”。
    LaunchedEffect(nodes.isEmpty()) {
        if (nodes.isEmpty()) {
            delay(3000)
            loadTimedOut = true
        }
    }

    // 和通知栏旧的盲切同一批候选：可自动选择、非计量保护节点。
    // 计量保护节点运行时不能热切，setActiveNodeWithResult 会直接拒绝，索性不列出来。
    val candidates = remember(nodes) {
        // 按延迟从低到高排，没测过（latencyMs 为空）的放最后。
        nodes.filter { it.autoSelectionEligible && !it.meteredProtected }
            .sortedBy { it.latencyMs ?: Long.MAX_VALUE }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        LiquidGlassDialogEffect()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp)
                .nodeSwitchPickerPanel()
                .padding(24.dp)
        ) {
            Text(
                text = stringResource(R.string.dashboard_select_node),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(16.dp))

            when {
                candidates.isEmpty() && !loadTimedOut -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 24.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator()
                    }
                }
                candidates.isEmpty() -> {
                    Text(
                        text = stringResource(R.string.dashboard_no_nodes_available),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                else -> {
                    LazyColumn(modifier = Modifier.heightIn(max = 480.dp)) {
                        items(candidates, key = { it.id + "|" + it.name }) { node ->
                            NodeSwitchPickerRow(
                                node = node,
                                isCurrent = node.id == activeNodeId,
                                enabled = !switching,
                                onClick = {
                                    if (!switching) {
                                        switching = true
                                        onSwitch(node)
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 保存的延迟（与节点列表同款）：有值为 "311ms"，没测过或上次测速失败时显示 "---"。 */
private fun pickerLatencyText(latencyMs: Long?): String {
    val ms = latencyMs?.takeIf { it >= 0 } ?: return "---"
    return "$ms ms"
}

@Composable
private fun NodeSwitchPickerRow(
    node: NodeUi,
    isCurrent: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .background(
                if (isCurrent) {
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.1f)
                } else {
                    Color.Transparent
                },
                RoundedCornerShape(16.dp)
            )
            .padding(vertical = 12.dp, horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = node.displayName,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                color = if (isCurrent) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurface
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = node.protocolDisplay + " · " + pickerLatencyText(node.latencyMs),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (isCurrent) {
            Text(
                text = stringResource(R.string.node_switch_picker_current),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.width(4.dp))
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        }
    }
}
