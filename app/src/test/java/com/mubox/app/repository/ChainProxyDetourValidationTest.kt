package com.mubox.app.repository

import com.mubox.app.model.Outbound
import com.mubox.app.model.TransportConfig
import com.mubox.app.model.XHTTPDownloadSettings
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

    // 拓扑序：detour-auto 组必须排在 owner 之前，sing-box 按列表顺序
    // 创建并 Start，owner 穿过未 Start 的 urltest 组拨号会 panic。
    @Test
    fun detourAutoGroupIsInsertedBeforeOwner() {
        val owner = Outbound(
            type = "vless",
            tag = "exit",
            detours = listOf("node-a", "node-b")
        )
        val outbounds = listOf(
            Outbound(type = "selector", tag = "PROXY", outbounds = listOf("exit")),
            owner,
            Outbound(type = "vless", tag = "node-a"),
            Outbound(type = "vless", tag = "node-b"),
            Outbound(type = "direct", tag = "direct")
        )
        val expanded = expandDetourAutoGroups(
            outbounds = outbounds,
            existingTags = outbounds.map { it.tag }.toSet(),
            nodeTagResolver = { it },
            groupUrl = { "https://example.com/generate_204" }
        )
        val tags = expanded.map { it.tag }
        assertEquals(
            listOf("PROXY", "detour-auto-exit", "detour-sel-exit", "exit", "node-a", "node-b", "direct"),
            tags
        )
        val group = expanded.first { it.tag == "detour-auto-exit" }
        assertEquals("urltest", group.type)
        assertEquals(listOf("node-a", "node-b"), group.outbounds)
        assertEquals("detour-sel-exit", expanded.first { it.tag == "exit" }.detour)
        val selector = expanded.first { it.tag == "detour-sel-exit" }
        assertEquals("selector", selector.type)
        assertEquals(listOf("detour-auto-exit", "node-a", "node-b"), selector.outbounds)
        assertEquals("detour-auto-exit", selector.default)
        assertNull(expanded.first { it.tag == "exit" }.detours)
    }

    // 2027-01-01 XHTTP 链式不通排查：配置层必须证明 XHTTP 出口的
    // 多选前置展开为 detour-sel 组且 transport/download_settings 不被
    // 白名单重建丢弃。判据能区分生效与假通过：detour 指向 selector 组
    // （不是 null 直连）、组排在 owner 之前、下载分流端口原样保留。
    @Test
    fun xhttpOwnerMultiDetourExpandsAndKeepsTransport() {
        val owner = Outbound(
            type = "vless",
            tag = "UK-XHTTP-9163",
            server = "203.0.113.10",
            serverPort = 9163,
            transport = TransportConfig(
                type = "xhttp",
                path = "/test-path",
                mode = "auto",
                downloadSettings = XHTTPDownloadSettings(
                    server = "203.0.113.10",
                    serverPort = 9410
                )
            ),
            detours = listOf("front-a", "front-b", "front-c", "front-d")
        )
        val outbounds = listOf(
            owner,
            Outbound(type = "vless", tag = "front-a"),
            Outbound(type = "vless", tag = "front-b"),
            Outbound(type = "vless", tag = "front-c"),
            Outbound(type = "vless", tag = "front-d")
        )
        val expanded = expandDetourAutoGroups(
            outbounds = outbounds,
            existingTags = outbounds.map { it.tag }.toSet(),
            nodeTagResolver = { it },
            groupUrl = { "https://example.com/generate_204" }
        )
        val tags = expanded.map { it.tag }
        val expandedOwner = expanded.first { it.tag == "UK-XHTTP-9163" }
        assertEquals("detour-sel-UK-XHTTP-9163", expandedOwner.detour)
        assertNull(expandedOwner.detours)
        assertTrue(tags.indexOf("detour-auto-UK-XHTTP-9163") < tags.indexOf("UK-XHTTP-9163"))
        assertTrue(tags.indexOf("detour-sel-UK-XHTTP-9163") < tags.indexOf("UK-XHTTP-9163"))
        assertEquals(
            listOf("front-a", "front-b", "front-c", "front-d"),
            expanded.first { it.tag == "detour-auto-UK-XHTTP-9163" }.outbounds
        )
        assertEquals("xhttp", expandedOwner.transport?.type)
        assertEquals("auto", expandedOwner.transport?.mode)
        assertEquals(9410, expandedOwner.transport?.downloadSettings?.serverPort)
        // 最终 JSON 剥离不得去掉非分组 owner 的 detour。
        assertEquals(
            "detour-sel-UK-XHTTP-9163",
            stripRuntimeInternalMetadata(expandedOwner).detour
        )
    }

    @Test
    fun eachDetourAutoGroupPrecedesItsOwner() {
        val outbounds = listOf(
            Outbound(type = "socks", tag = "exit-1", detours = listOf("node-a", "node-b")),
            Outbound(type = "socks", tag = "exit-2", detours = listOf("node-a", "node-b")),
            Outbound(type = "vless", tag = "node-a"),
            Outbound(type = "vless", tag = "node-b")
        )
        val expanded = expandDetourAutoGroups(
            outbounds = outbounds,
            existingTags = outbounds.map { it.tag }.toSet(),
            nodeTagResolver = { it },
            groupUrl = { "https://example.com/generate_204" }
        )
        val tags = expanded.map { it.tag }
        assertTrue(tags.indexOf("detour-auto-exit-1") < tags.indexOf("exit-1"))
        assertTrue(tags.indexOf("detour-auto-exit-2") < tags.indexOf("exit-2"))
    }

    // resolver 拓扑序：成员 → detour-auto 组 → owner。owner 是 root 时
    // 也不能被提前到组/成员之前。
    @Test
    fun runtimeResolverOrdersMembersGroupThenOwner() {
        val source = listOf(
            Outbound(type = "vless", tag = "exit", detours = listOf("node-a", "node-b")),
            Outbound(type = "vless", tag = "node-a"),
            Outbound(type = "vless", tag = "node-b")
        )
        val resolution = ConfigRepository.resolveRuntimeOutboundDependencies(
            rootReferences = listOf("profile-a" to "exit"),
            reservedTags = emptySet()
        ) { profileId ->
            if (profileId == "profile-a") source else null
        }
        assertEquals(
            listOf("node-a", "node-b", "detour-auto-exit", "detour-sel-exit", "exit"),
            resolution.outbounds.map { it.tag }
        )
        assertEquals(
            "detour-sel-exit",
            resolution.outbounds.first { it.tag == "exit" }.detour
        )
        assertEquals(
            listOf("node-a", "node-b"),
            resolution.outbounds.first { it.tag == "detour-auto-exit" }.outbounds
        )
    }

    @Test
    fun runtimeResolverOrdersSingleDetourMemberBeforeOwner() {
        val source = listOf(
            Outbound(type = "vless", tag = "exit", detour = "node-a"),
            Outbound(type = "vless", tag = "node-a")
        )
        val resolution = ConfigRepository.resolveRuntimeOutboundDependencies(
            rootReferences = listOf("profile-a" to "exit"),
            reservedTags = emptySet()
        ) { profileId ->
            if (profileId == "profile-a") source else null
        }
        assertEquals(listOf("node-a", "exit"), resolution.outbounds.map { it.tag })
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
