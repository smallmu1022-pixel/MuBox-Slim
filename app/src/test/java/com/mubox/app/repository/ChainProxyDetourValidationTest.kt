package com.mubox.app.repository

import com.mubox.app.model.Outbound
import com.mubox.app.model.effectiveDetourRefs
import com.mubox.app.model.isSelectorOrUrlTestGroup
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChainProxyDetourValidationTest {

    // 模拟 filterValidOutbounds 的关键行为：detour 目标不在本批 outbounds
    // 里时 checkConfig 失败，节点被丢弃。
    private fun simulateFilterValidTags(outbounds: List<Outbound>): Set<String> {
        val tags = outbounds.map { it.tag }.toSet()
        return outbounds
            .filter { it.detour.isNullOrBlank() || it.detour in tags }
            .map { it.tag }
            .toSet()
    }

    @Test
    fun crossProfileDetourSocksNodeSurvivesValidationAndStaysInProxySelector() {
        val exitNode = Outbound(
            type = "socks",
            tag = "static-exit",
            server = "203.0.113.10",
            serverPort = 8022,
            detour = "airport-profile::airport-node"
        )
        val direct = Outbound(type = "direct", tag = "direct")
        val processed = listOf(exitNode, direct)

        // 未修复路径：跨配置引用未解析，出口节点被校验丢弃。
        assertTrue("static-exit" !in simulateFilterValidTags(processed))

        // 修复路径：校验副本剥离未解析引用，节点保留并进入 PROXY selector。
        val validationCopies = processed.map { stripUnresolvedCrossProfileDetourForValidation(it) }
        val validTags = simulateFilterValidTags(validationCopies)
        val fixedOutbounds = processed.filter { it.tag in validTags }
        val proxyTags = fixedOutbounds
            .filter { it.type in listOf("vless", "trojan", "hysteria2", "anytls", "http", "socks") }
            .map { it.tag }
        assertTrue("static-exit" in proxyTags)

        // 原 outbound 的 detour 不变，后续归一化/存在性校验仍能看到引用。
        assertEquals("airport-profile::airport-node", exitNode.detour)
        assertNull(validationCopies.first { it.tag == "static-exit" }.detour)
    }

    @Test
    fun sameProfileDetourIsNotStripped() {
        val node = Outbound(type = "socks", tag = "exit", detour = "local-entry")
        assertEquals("local-entry", stripUnresolvedCrossProfileDetourForValidation(node).detour)
    }

    @Test
    fun multiDetourRefsSurviveValidationStripping() {
        val exitNode = Outbound(
            type = "socks",
            tag = "static-exit",
            server = "203.0.113.10",
            serverPort = 8022,
            detours = listOf("airport::node-a", "airport::node-b")
        )
        assertEquals(listOf("airport::node-a", "airport::node-b"), exitNode.effectiveDetourRefs())
        val copy = stripUnresolvedCrossProfileDetourForValidation(exitNode)
        assertNull(copy.detour)
        assertNull(copy.detours)
        // 原节点多选引用不变，生成末尾展开 urltest 组。
        assertEquals(2, exitNode.effectiveDetourRefs().size)
        assertTrue("static-exit" in simulateFilterValidTags(listOf(copy)))
    }

    @Test
    fun legacySingleDetourIsOneRefAndDetoursTakePriority() {
        val legacy = Outbound(type = "socks", tag = "exit", detour = "airport::node-a")
        assertEquals(listOf("airport::node-a"), legacy.effectiveDetourRefs())
        val both = legacy.copy(detours = listOf("airport::node-b", "airport::node-c"))
        assertEquals(listOf("airport::node-b", "airport::node-c"), both.effectiveDetourRefs())
        val blank = Outbound(type = "socks", tag = "exit", detours = listOf("", " "))
        assertTrue(blank.effectiveDetourRefs().isEmpty())
    }

    @Test
    fun detourAutoGroupTagAvoidsExistingTags() {
        assertEquals("detour-auto-exit", buildDetourAutoGroupTag("exit", setOf("exit")))
        assertEquals(
            "detour-auto-exit-2",
            buildDetourAutoGroupTag("exit", setOf("detour-auto-exit"))
        )
    }

    @Test
    fun blankDetourIsUnchanged() {
        val node = Outbound(type = "socks", tag = "exit", detour = null)
        assertNull(stripUnresolvedCrossProfileDetourForValidation(node).detour)
    }

    @Test
    fun groupOutboundsAreDetectedAndStripDropsGroupDetour() {
        // 分组判据：selector/urltest/url-test（含大小写）为分组，真实协议不是。
        assertTrue(Outbound(type = "selector", tag = "g").isSelectorOrUrlTestGroup())
        assertTrue(Outbound(type = "urltest", tag = "g").isSelectorOrUrlTestGroup())
        assertTrue(Outbound(type = "URL-Test", tag = "g").isSelectorOrUrlTestGroup())
        assertFalse(Outbound(type = "socks", tag = "exit").isSelectorOrUrlTestGroup())
        assertFalse(Outbound(type = "vless", tag = "exit").isSelectorOrUrlTestGroup())

        // JSON 边界：分组存量前置（单选/多选）剥离，真实节点前置保留。
        val group = Outbound(
            type = "urltest",
            tag = "group",
            detour = "entry-a",
            detours = listOf("entry-a", "entry-b")
        )
        val strippedGroup = stripRuntimeInternalMetadata(group)
        assertNull(strippedGroup.detour)
        assertNull(strippedGroup.detours)
        val exit = Outbound(type = "socks", tag = "exit", detour = "entry-a")
        assertEquals("entry-a", stripRuntimeInternalMetadata(exit).detour)
    }

    @Test
    fun parseProxyChainLinesCleansPrefixesAndSkipsUnparseable() {
        val parsed = parseProxyChainLines(
            listOf("- vless://node-a", "\"trojan://node-b\"", "`socks://node-c`", "junk", "  ")
        ) { line ->
            if ("://" in line) {
                Outbound(type = line.substringBefore("://"), tag = line)
            } else {
                null
            }
        }
        assertEquals(
            listOf("vless://node-a", "trojan://node-b", "socks://node-c"),
            parsed.map { it.tag }
        )
    }
}
