package com.mubox.app.ui

import com.mubox.app.model.AppGroup
import com.mubox.app.model.AppInfo
import com.mubox.app.model.AppRule
import com.mubox.app.model.RoutingMode
import com.mubox.app.model.RuleSetOutboundMode
import com.mubox.app.ui.screens.MergedAppExitCategory
import com.mubox.app.ui.screens.classifyMergedAppExit
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 合并名单行状态与配置生成出口的等价性：分组展开进名单只是显示层
 * 变化，逐 APP 分类必须与 ConfigRepository 生成规则的判定一致。
 */
class AppRoutingMergedExitTest {

    private fun group(
        mode: RuleSetOutboundMode?,
        enabled: Boolean = true,
        value: String? = null,
        apps: Int = 51
    ) = AppGroup(
        name = "系统应用",
        apps = (1..apps).map { AppInfo("com.example.app$it", "App $it") },
        outboundMode = mode,
        outboundValue = value,
        enabled = enabled
    )

    @Test
    fun capturedDirectGroupShowsDirectInVpn() {
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = group(RuleSetOutboundMode.DIRECT),
            rule = null
        )
        assertEquals(MergedAppExitCategory.DIRECT_IN_VPN, exit.category)
    }

    @Test
    fun capturedProxyGroupShowsFollowCurrentNode() {
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = group(RuleSetOutboundMode.PROXY, apps = 9),
            rule = null
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }

    @Test
    fun groupNullModeDefaultsToDirectLikeConfig() {
        // resolveAppGroupOutboundMode: 分组 outboundMode 为空默认直连。
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = group(null),
            rule = null
        )
        assertEquals(MergedAppExitCategory.DIRECT_IN_VPN, exit.category)
    }

    @Test
    fun ruleNullModeDefaultsToProxyLikeConfig() {
        // resolveAppRuleOutboundMode: 单应用规则 outboundMode 为空默认代理。
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = null,
            rule = AppRule(
                packageName = "com.example.app1",
                appName = "App 1",
                outboundMode = null
            )
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }

    @Test
    fun notCapturedShowsDirectOutsideVpnEvenWithSpecifiedGroup() {
        // 未接管时配置生成先过滤包名，分组指定节点不生效，实际直连。
        val exit = classifyMergedAppExit(
            captured = false,
            routingMode = RoutingMode.RULE,
            group = group(RuleSetOutboundMode.NODE, value = "node-id"),
            rule = null
        )
        assertEquals(MergedAppExitCategory.DIRECT_OUTSIDE_VPN, exit.category)
    }

    @Test
    fun globalProxyIgnoresDirectGroupSoNeverShowsDirect() {
        // 全局代理不生成应用规则，被接管应用实际走当前节点；
        // 显示直连就是假通过，必须显示代理。
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.GLOBAL_PROXY,
            group = group(RuleSetOutboundMode.DIRECT),
            rule = null
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }

    @Test
    fun globalProxyIgnoresSpecifiedGroup() {
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.GLOBAL_PROXY,
            group = group(RuleSetOutboundMode.NODE, value = "node-id"),
            rule = null
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }

    @Test
    fun disabledGroupDoesNotApply() {
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = group(RuleSetOutboundMode.DIRECT, enabled = false),
            rule = null
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }

    @Test
    fun specifiedModesKeepModeAndValue() {
        listOf(
            RuleSetOutboundMode.NODE,
            RuleSetOutboundMode.PROFILE,
            RuleSetOutboundMode.BLOCK
        ).forEach { mode ->
            val exit = classifyMergedAppExit(
                captured = true,
                routingMode = RoutingMode.RULE,
                group = group(mode, value = "target", apps = 1),
                rule = null
            )
            assertEquals(MergedAppExitCategory.SPECIFIED, exit.category)
            assertEquals(mode, exit.mode)
            assertEquals("target", exit.value)
        }
    }

    @Test
    fun capturedWithoutAnyRuleFollowsCurrentNode() {
        val exit = classifyMergedAppExit(
            captured = true,
            routingMode = RoutingMode.RULE,
            group = null,
            rule = null
        )
        assertEquals(MergedAppExitCategory.PROXY_CURRENT, exit.category)
    }
}
