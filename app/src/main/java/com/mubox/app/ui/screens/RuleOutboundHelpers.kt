package com.mubox.app.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.mubox.app.R
import com.mubox.app.model.NodeUi
import com.mubox.app.model.ProfileUi
import com.mubox.app.model.RuleSetOutboundMode

/**
 * 出站文案解析（DomainRules / AppRouting 两处 private 实现的合并）。
 *
 * 逐字比对结论：两份实现的唯一差别在 NODE 分支对空 value 的处理——
 * Domain 版遇空 value 直接返回“未选择”，AppRouting 版会继续按空 id/空 name
 * 查节点。NodeUi 的 id 是 stableNodeId(profileId, outbound) 的指纹哈希
 *（只含协议/服务器/端口/凭据等身份字段，与名字无关）、name 是
 * 非空的 outbound.tag（见 ConfigRepository.createNodeUi，开头即过滤空 tag），
 * 空 id/空 name 永远查不到节点，两种写法在全部可达输入下行为完全一致，
 * 故只保留这一份（Domain 版的提前返回形式）。
 */
@Composable
internal fun resolveOutboundText(
    mode: RuleSetOutboundMode,
    value: String?,
    nodes: List<NodeUi>,
    profiles: List<ProfileUi>
): String {
    return when (mode) {
        RuleSetOutboundMode.DIRECT -> stringResource(R.string.outbound_tag_direct)
        RuleSetOutboundMode.BLOCK -> stringResource(R.string.outbound_tag_block)
        RuleSetOutboundMode.PROXY -> stringResource(R.string.outbound_tag_proxy)
        RuleSetOutboundMode.NODE -> {
            if (value.isNullOrBlank()) return stringResource(R.string.app_rules_not_selected)
            val parts = value.split("::", limit = 2)
            val node = if (parts.size == 2) {
                val profileId = parts[0]
                val name = parts[1]
                nodes.find { it.sourceProfileId == profileId && it.name == name }
            } else {
                nodes.find { it.id == value } ?: nodes.find { it.name == value }
            }
            val profileName = profiles.find { p -> p.id == node?.sourceProfileId }?.name
            if (node != null && profileName != null) "${node.name} ($profileName)" else stringResource(R.string.app_rules_not_selected)
        }
        RuleSetOutboundMode.PROFILE -> profiles.find { it.id == value }?.name ?: stringResource(R.string.app_rules_unknown_profile)
    }
}

/**
 * 按存储值解析节点（DomainRules / AppRoutingComponents / RuleSets 三处
 * private/local 实现的合并）。三份逐字相同，仅列表变量名不同（nodes/allNodes），
 * 故只保留这一份，列表由调用方传入。
 */
internal fun resolveNodeByStoredValue(value: String?, nodes: List<NodeUi>): NodeUi? {
    if (value.isNullOrBlank()) return null
    val parts = value.split("::", limit = 2)
    if (parts.size == 2) {
        val profileId = parts[0]
        val name = parts[1]
        return nodes.find { it.sourceProfileId == profileId && it.name == name }
    }
    return nodes.find { it.id == value } ?: nodes.find { it.name == value }
}

internal fun toNodeRef(node: NodeUi): String = "${node.sourceProfileId}::${node.name}"
