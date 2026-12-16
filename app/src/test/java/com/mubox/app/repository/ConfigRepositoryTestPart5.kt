package com.mubox.app.repository

import com.mubox.app.model.AppSettings
import com.mubox.app.model.CacheFileConfig
import com.mubox.app.model.DnsConfig
import com.mubox.app.model.DnsServer
import com.mubox.app.model.ExperimentalConfig
import com.mubox.app.model.Inbound
import com.mubox.app.model.Outbound
import com.mubox.app.model.RouteConfig
import com.mubox.app.model.RouteRule
import com.mubox.app.model.RuleSet
import com.mubox.app.model.RuleSetConfig
import com.mubox.app.model.RuleSetOutboundMode
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.model.BatchUpdateResult
import com.mubox.app.model.RoutingMode
import com.mubox.app.model.SubscriptionUpdateStage
import com.mubox.app.model.SubscriptionUpdateResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.SocketTimeoutException

@Suppress("TooManyFunctions")
abstract class ConfigRepositoryTestPart5 : ConfigRepositoryTestPart4() {
    override fun testSanitizeInjectedDnsServerForcesDetourOnUdpWithoutDetour() {
        val server = com.mubox.app.model.DnsServer(
            tag = "ad-block", type = "udp", server = "8.8.8.8"
        )
        val result = ConfigRepository.sanitizeInjectedDnsServerForRuntime(
            server = server,
            routingMode = RoutingMode.GLOBAL_PROXY,
            proxyDetourTag = "node-hk"
        )
        assertEquals("node-hk", result.detour)
    }

    @Test
    override fun testSanitizeInjectedDnsServerPreservesExistingDetour() {
        val server = com.mubox.app.model.DnsServer(
            tag = "custom", type = "https", server = "dns.google", detour = "my-proxy"
        )
        val result = ConfigRepository.sanitizeInjectedDnsServerForRuntime(
            server = server,
            routingMode = RoutingMode.GLOBAL_PROXY,
            proxyDetourTag = "node-hk"
        )
        assertEquals("my-proxy", result.detour)
    }

    @Test
    override fun testSanitizeInjectedDnsServerSkipsFakeip() {
        val server = com.mubox.app.model.DnsServer(tag = "fakeip-dns", type = "fakeip")
        val result = ConfigRepository.sanitizeInjectedDnsServerForRuntime(
            server = server,
            routingMode = RoutingMode.GLOBAL_PROXY,
            proxyDetourTag = "node-hk"
        )
        assertNull(result.detour)
    }

    @Test
    override fun testSanitizeInjectedDnsServerSkipsDirectTaggedServer() {
        val server = com.mubox.app.model.DnsServer(
            tag = "leak", type = "udp", server = "1.1.1.1"
        )
        val result = ConfigRepository.sanitizeInjectedDnsServerForRuntime(
            server = server,
            routingMode = RoutingMode.RULE,
            proxyDetourTag = "node-hk",
            directDnsServerTags = setOf("leak")
        )
        assertNull(result.detour)
    }

    protected override fun invokeAppliedRemoteRuleSetFilter(
        ruleSets: List<RuleSet>,
        validRuleSets: List<RuleSetConfig>
    ): List<RuleSet> {
        val validTags = validRuleSets.mapNotNull { it.tag }.toSet()
        return ConfigRepository.filterAppliedRemoteRuleSets(ruleSets, validTags)
    }

    protected override fun bestvmrDnsOverrideJson(): String =
        """
        {
          "dns": {
            "servers": [
              { "tag": "bestvmr-dns", "address": "udp://47.110.75.65:8053" }
            ],
            "rules": [
              {
                "domain_suffix": [".bestvmr.com"],
                "server": "bestvmr-dns",
                "disable_cache": true
              },
              {
                "domain": ["bestvmr.com"],
                "server": "bestvmr-dns",
                "disable_cache": true
              }
            ]
          }
        }
        """.trimIndent()

    protected override fun bestvmrNodeOutbound(): Outbound =
        Outbound(
            type = "vless",
            tag = "airport-node",
            server = "fly-nnca.bestvmr.com"
        )

    @Test
    override fun testStableNodeIdConsistency() {
        val outbound = Outbound(
            type = "vless",
            tag = "node-abc",
            server = "example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555"
        )

        val id1 = ConfigRepository.nodeFingerprintId(outbound)
        val id2 = ConfigRepository.nodeFingerprintId(outbound)

        assertEquals(id1, id2)
        assertTrue(id1.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
    }

    @Test
    override fun testStableNodeIdDifferentInputs() {
        val base = Outbound(
            type = "vless",
            tag = "node-a",
            server = "a.example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555"
        )
        val differentServer = base.copy(server = "b.example.com")
        val differentUuid = base.copy(uuid = "99999999-8888-7777-6666-555555555555")
        val differentPort = base.copy(serverPort = 8443)
        // 仅改名不改身份；同一端点在不同配置里也是同一节点。
        val renamed = base.copy(tag = "node-b")
        val sameEndpointOtherProfile = base.copy(tag = "node-a-in-other-profile")

        val id1 = ConfigRepository.nodeFingerprintId(base)
        assertNotEquals(id1, ConfigRepository.nodeFingerprintId(differentServer))
        assertNotEquals(id1, ConfigRepository.nodeFingerprintId(differentUuid))
        assertNotEquals(id1, ConfigRepository.nodeFingerprintId(differentPort))
        assertEquals(id1, ConfigRepository.nodeFingerprintId(renamed))
        assertEquals(id1, ConfigRepository.nodeFingerprintId(sameEndpointOtherProfile))
    }

    @Test
    override fun testStableNodeIdSpecialCharacters() {
        val outbound = Outbound(
            type = "vless",
            tag = "node#with#hash",
            server = "exa mple.com",
            serverPort = 443,
            uuid = "uuid/with/slashes#hash"
        )

        val id = ConfigRepository.nodeFingerprintId(outbound)

        assertNotNull(id)
        assertTrue(id.isNotBlank())
        assertEquals(id, ConfigRepository.nodeFingerprintId(outbound))
    }

    @Test
    override fun testBuildConfigWithOutboundsPreservesExistingProfileSettings() {
        val existingConfig = SingBoxConfig(
            dns = DnsConfig(
                servers = listOf(DnsServer(tag = "remote", type = "https", server = "dns.example.com")),
                finalServer = "remote"
            ),
            inbounds = listOf(Inbound(type = "tun", tag = "tun-in")),
            outbounds = listOf(Outbound(type = "vless", tag = "old")),
            route = RouteConfig(
                rules = listOf(RouteRule(domainSuffix = listOf("example.com"), outbound = "PROXY")),
                finalOutbound = "PROXY"
            ),
            experimental = ExperimentalConfig(cacheFile = CacheFileConfig(enabled = true))
        )
        val newOutbounds = listOf(
            Outbound(type = "vless", tag = "old"),
            Outbound(type = "trojan", tag = "new"),
            Outbound(type = "direct", tag = "direct")
        )

        val updatedConfig = ConfigRepository.buildConfigWithOutboundsPreservingProfileSettings(
            existingConfig = existingConfig,
            outbounds = newOutbounds
        )

        assertEquals(existingConfig.dns, updatedConfig.dns)
        assertEquals(existingConfig.inbounds, updatedConfig.inbounds)
        assertEquals(existingConfig.route, updatedConfig.route)
        assertEquals(existingConfig.experimental, updatedConfig.experimental)
        assertEquals(newOutbounds, updatedConfig.outbounds)
    }

    @Test
    override fun testStableNodeIdEmptyInputs() {
        val empty = Outbound()
        val withServer = Outbound(server = "example.com")
        val withTagOnly = Outbound(tag = "node")

        val id1 = ConfigRepository.nodeFingerprintId(empty)
        val id2 = ConfigRepository.nodeFingerprintId(withServer)
        val id3 = ConfigRepository.nodeFingerprintId(withTagOnly)

        assertNotNull(id1)
        assertNotNull(id2)
        assertNotNull(id3)
        assertNotEquals(id1, id2)
        // 只有 tag 不同、端点都为空：同一个（空）端点。
        assertEquals(id1, id3)
        assertEquals(id1, ConfigRepository.nodeFingerprintId(Outbound()))
    }

    @Test
    override fun testStableNodeIdUnicodeCharacters() {
        val outbound = Outbound(
            type = "vless",
            tag = "香港节点-01",
            server = "节点.example.com",
            serverPort = 443
        )

        val id = ConfigRepository.nodeFingerprintId(outbound)

        assertNotNull(id)
        assertTrue(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))

        val id2 = ConfigRepository.nodeFingerprintId(outbound)
        assertEquals(id, id2)
    }

    @Test
    override fun testStableNodeIdCacheEfficiency() {
        val outbound = Outbound(
            type = "vless",
            tag = "cache-test-node",
            server = "example.com",
            serverPort = 443,
            uuid = "11111111-2222-3333-4444-555555555555"
        )

        val startTime = System.nanoTime()
        repeat(10000) {
            ConfigRepository.nodeFingerprintId(outbound)
        }
        val duration = System.nanoTime() - startTime

        // 无缓存设计（纯 SHA-256）；10k 次应在 500ms 内。
        assertTrue(duration < 500_000_000L)
    }

    @Test
    override fun testExtractSubscriptionUrlFromHtml() {
        val html = """
            <html>
            <body>
              <input
                type="text"
                value="https://conf1.example.com/token-123"
                readonly
                id="sub_url"
                class="link-input">
            </body>
            </html>
        """.trimIndent()

        val actual = ConfigRepository.extractSubscriptionUrlFromHtml(html)

        assertEquals("https://conf1.example.com/token-123", actual)
    }

    @Test
    override fun testLooksLikeHtmlSubscriptionPageDoesNotTrustContentTypeAloneForYamlBody() {
        val result = ConfigRepository.looksLikeHtmlSubscriptionPage(
            contentType = "text/html; charset=utf-8",
            body = "mixed-port: 7890"
        )

        assertFalse(result)
    }

    @Test
    override fun testLooksLikeHtmlSubscriptionPageDoesNotTrustContentTypeAloneForBase64Body() {
        val result = ConfigRepository.looksLikeHtmlSubscriptionPage(
            contentType = "text/html; charset=utf-8",
            body = "c3M6Ly9ZV1Z6TFRFeU9DMW5ZMjA9QDEyNy4wLjAuMTo0NDMjVEVTVA=="
        )

        assertFalse(result)
    }

    @Test
    override fun testLooksLikeHtmlSubscriptionPageByBodyPrefix() {
        val result = ConfigRepository.looksLikeHtmlSubscriptionPage(
            contentType = null,
            body = "<!DOCTYPE html><html><body>订阅信息</body></html>"
        )

        assertTrue(result)
    }

    @Test
    override fun testLooksLikeHtmlSubscriptionPageByHtmlTagPrefixEvenWhenContentTypeIsTextHtml() {
        val result = ConfigRepository.looksLikeHtmlSubscriptionPage(
            contentType = "text/html; charset=utf-8",
            body = "<html><body>订阅信息</body></html>"
        )

        assertTrue(result)
    }

    @Test
    override fun testExtractSubscriptionHost() {
        val host = ConfigRepository.extractSubscriptionHost(
            "https://1.811200.xyz/api/v1/client/subscribe?token=abc"
        )

        assertEquals("1.811200.xyz", host)
    }

    @Test
    override fun testLooksLikeSubscriptionUrlForImportAcceptsSubscriptionApiUrl() {
        assertTrue(
            ConfigRepository.looksLikeSubscriptionUrlForImport(
                "https://sub.example.com/api/v1/client/subscribe?token=abc123"
            )
        )
    }

    @Test
    override fun testLooksLikeSubscriptionUrlForImportAcceptsPortedSubscriptionApiUrl() {
        assertTrue(
            ConfigRepository.looksLikeSubscriptionUrlForImport(
                "https://sub.example.com:8443/api/v1/client/subscribe?token=abc123"
            )
        )
    }

    @Test
    override fun testLooksLikeSubscriptionUrlForImportRejectsHttpProxyLink() {
        assertFalse(
            ConfigRepository.looksLikeSubscriptionUrlForImport(
                "http://proxy.example.com:3128#NoAuthProxy"
            )
        )
    }

    @Test
    override fun testPrioritizeUserAgentsWithPreferredValue() {
        val currentSingBoxUa = ConfigRepository.USER_AGENTS.first { it.startsWith("sing-box/") }
        val prioritized = ConfigRepository.prioritizeUserAgents(currentSingBoxUa)

        assertEquals(currentSingBoxUa, prioritized.first())
        assertEquals(prioritized.size, prioritized.distinct().size)
        assertTrue(prioritized.any { it.contains("; mihomo/1.19.") })
    }

    @Test
    override fun testPrioritizeUserAgentsWithoutPreferredValue() {
        val prioritized = ConfigRepository.prioritizeUserAgents(null)

        assertTrue(prioritized.first().startsWith("ClashMeta/1.19."))
        // 前 3 个尝试必须跨家族：mihomo + sing-box
        assertTrue(prioritized.take(3).any { it.contains("mihomo") })
        assertTrue(prioritized.take(3).any { it.startsWith("sing-box/") })
        assertTrue(prioritized.any { it.startsWith("sing-box/1.14.") })
    }
    @Test
    fun testBuildUserAgentsAutoAdvancesVersion() {
        val anchorMs = 1797379200000L // 2026-12-16
        val dayMs = 86_400_000L
        // 锚点日：核实的真实版本
        assertEquals("ClashMeta/1.19.35; mihomo/1.19.35", buildUserAgents(anchorMs).first())
        assertTrue(buildUserAgents(anchorMs).contains("sing-box/1.14.9"))
        // 锚点前不倒退
        assertEquals("ClashMeta/1.19.35; mihomo/1.19.35", buildUserAgents(anchorMs - 30 * dayMs).first())
        // mihomo 约 22 天 +1，sing-box 约 10 天 +1
        assertEquals("ClashMeta/1.19.36; mihomo/1.19.36", buildUserAgents(anchorMs + 22 * dayMs).first())
        assertTrue(buildUserAgents(anchorMs + 10 * dayMs).contains("sing-box/1.14.10"))
        // 封顶：mihomo 最多 +12，sing-box 最多 +8
        assertEquals("ClashMeta/1.19.47; mihomo/1.19.47", buildUserAgents(anchorMs + 3650 * dayMs).first())
        assertTrue(buildUserAgents(anchorMs + 3650 * dayMs).contains("sing-box/1.14.17"))
    }


    @Test
    override fun testFilterCircuitBrokenUserAgents() {
        val result = ConfigRepository.filterCircuitBrokenUserAgents(
            userAgents = listOf("ClashMeta/1.18.0", "Clash/1.18.0", "sing-box/1.13.1"),
            circuitBrokenUserAgents = setOf("ClashMeta/1.18.0", "Clash/1.18.0")
        )

        assertEquals(listOf("sing-box/1.13.1"), result)
    }

    @Test
    override fun testFilterCircuitBrokenUserAgentsFallsBackWhenAllBlocked() {
        val original = listOf("ClashMeta/1.18.0", "Clash/1.18.0")
        val result = ConfigRepository.filterCircuitBrokenUserAgents(
            userAgents = original,
            circuitBrokenUserAgents = original.toSet()
        )

        assertEquals(original, result)
    }

    @Test
    override fun testBuildSubscriptionAttemptUserAgentsKeepsRememberedUserAgentFirst() {
        val userAgents = ConfigRepository.buildSubscriptionAttemptUserAgents(
            preferredUserAgent = ConfigRepository.USER_AGENTS.first { it.startsWith("sing-box/") },
            circuitBrokenUserAgents = setOf("Clash/1.18.0")
        )

        assertTrue(userAgents.first().startsWith("sing-box/1.14."))
        assertTrue(!userAgents.contains("Clash/1.18.0"))
        assertTrue(userAgents.size <= 3)
    }

    @Test
    override fun testResolveSubscriptionUpdateBudgetSecondsFallsBackToDefaultWhenNonPositive() {
        val budgetSeconds = ConfigRepository.resolveSubscriptionUpdateBudgetSeconds(0)

        assertEquals(AppSettings().subscriptionUpdateTimeout.toLong(), budgetSeconds)
    }

    @Test
    override fun testResolveSubscriptionAttemptTimeoutBudgetCapsPerAttemptTimeout() {
        val budget = ConfigRepository.resolveSubscriptionAttemptTimeoutBudget(
            totalBudgetSeconds = 30,
            elapsedMs = 0
        )

        assertNotNull(budget)
        // 单次尝试封顶 8 秒：总预算 30 秒也不再全部分给一次尝试。
        assertEquals(8L, budget?.connectTimeoutSeconds)
        assertEquals(8L, budget?.readTimeoutSeconds)
        assertEquals(8L, budget?.writeTimeoutSeconds)
        assertEquals(8L, budget?.callTimeoutSeconds)
    }

    @Test
    override fun testResolveSubscriptionAttemptTimeoutBudgetRoundsUpRemainingBudget() {
        val budget = ConfigRepository.resolveSubscriptionAttemptTimeoutBudget(
            totalBudgetSeconds = 30,
            elapsedMs = 29_100
        )

        assertNotNull(budget)
        assertEquals(1L, budget?.connectTimeoutSeconds)
        assertEquals(1L, budget?.readTimeoutSeconds)
        assertEquals(1L, budget?.writeTimeoutSeconds)
        assertEquals(1L, budget?.callTimeoutSeconds)
    }

    @Test
    override fun testResolveSubscriptionAttemptTimeoutBudgetReturnsNullWhenBudgetExhausted() {
        val budget = ConfigRepository.resolveSubscriptionAttemptTimeoutBudget(
            totalBudgetSeconds = 30,
            elapsedMs = 30_000
        )

        assertNull(budget)
    }

    @Test
    override fun testSubscriptionContentLengthLimitAllowsUnknownOrBoundedLength() {
        assertFalse(ConfigRepository.isSubscriptionContentLengthTooLarge(-1))
        assertFalse(ConfigRepository.isSubscriptionContentLengthTooLarge(1024))
        assertFalse(
            ConfigRepository.isSubscriptionContentLengthTooLarge(
                ConfigRepository.SUBSCRIPTION_RESPONSE_MAX_BYTES
            )
        )
    }

    @Test
    override fun testSubscriptionContentLengthLimitRejectsOversizedLength() {
        assertTrue(
            ConfigRepository.isSubscriptionContentLengthTooLarge(
                ConfigRepository.SUBSCRIPTION_RESPONSE_MAX_BYTES + 1
            )
        )
    }

    @Test
    override fun testResolveSubscriptionUpdateStageMapsKnownStages() {
        assertEquals(
            SubscriptionUpdateStage.Requesting,
            ConfigRepository.resolveSubscriptionUpdateStage("requesting")
        )
        assertEquals(
            SubscriptionUpdateStage.Parsing,
            ConfigRepository.resolveSubscriptionUpdateStage("parsing")
        )
        assertEquals(
            SubscriptionUpdateStage.Saving,
            ConfigRepository.resolveSubscriptionUpdateStage("saving")
        )
        assertNull(ConfigRepository.resolveSubscriptionUpdateStage("unknown"))
    }

    @Test
    override fun testBatchUpdateResultAggregatesMixedSubscriptionResults() {
        val result = BatchUpdateResult(
            successWithChanges = 1,
            successNoChanges = 2,
            failed = 1,
            details = listOf(
                SubscriptionUpdateResult.SuccessWithChanges("A", 1, 0, 3),
                SubscriptionUpdateResult.SuccessNoChanges("B", 2),
                SubscriptionUpdateResult.SuccessNoChanges("C", 2),
                SubscriptionUpdateResult.Failed("D", "timeout")
            )
        )

        assertEquals(4, result.totalCount)
        assertEquals(3, result.successCount)
        assertEquals(4, result.details.size)
    }

    @Test
    override fun testResolveAppRuleOutboundModeDefaultsToProxy() {
        val resolved = ConfigRepository.resolveAppRuleOutboundMode(null)

        assertEquals(RuleSetOutboundMode.PROXY, resolved)
    }

    @Test
    override fun testResolveAppRuleOutboundModeKeepsExplicitMode() {
        val resolved = ConfigRepository.resolveAppRuleOutboundMode(RuleSetOutboundMode.DIRECT)

        assertEquals(RuleSetOutboundMode.DIRECT, resolved)
    }

    @Test
    override fun testShouldRecordSubscriptionNetworkFailureForConnectException() {
        assertTrue(
            ConfigRepository.shouldRecordSubscriptionNetworkFailure(
                ConnectException("failed to connect")
            )
        )
    }

    @Test
    override fun testShouldRecordSubscriptionNetworkFailureForTimeoutException() {
        assertTrue(
            ConfigRepository.shouldRecordSubscriptionNetworkFailure(
                SocketTimeoutException("timeout")
            )
        )
    }

    @Test
    override fun testShouldRecordSubscriptionNetworkFailureForParseError() {
        val result = ConfigRepository.shouldRecordSubscriptionNetworkFailure(
            IllegalArgumentException("parse failed")
        )

        assertTrue(!result)
    }

    @Test
    override fun testShouldStopSubscriptionFallbackForHtmlInfoPage() {
        val result = ConfigRepository.shouldStopSubscriptionFallback(
            looksLikeHtmlInfoPage = true
        )

        assertTrue(result)
    }

    @Test
    override fun testShouldStopSubscriptionFallbackForHttp429() {
        val result = ConfigRepository.shouldStopSubscriptionFallback(
            httpStatusCode = 429
        )

        assertTrue(result)
        assertEquals(0L, ConfigRepository.resolveSubscriptionRetryDelayMs(0))
        assertTrue(ConfigRepository.resolveSubscriptionRetryDelayMs(1) >= 1500L)
        assertEquals(5 * 60_000L, ConfigRepository.resolveSubscriptionRateLimitCooldownMs(null))
        assertEquals(120_000L, ConfigRepository.resolveSubscriptionRateLimitCooldownMs("120"))
        assertEquals(30 * 60_000L, ConfigRepository.resolveSubscriptionRateLimitCooldownMs("99999"))
    }

    @Test
    override fun testShouldNotStopSubscriptionFallbackForOrdinaryParseFailureOrOtherHttpErrors() {
        val parseFailureResult = ConfigRepository.shouldStopSubscriptionFallback()
        val serverErrorResult = ConfigRepository.shouldStopSubscriptionFallback(httpStatusCode = 503)

        assertFalse(parseFailureResult)
        assertFalse(serverErrorResult)
    }

    // 订阅条件请求缓存（item 1/6）：ETag / 304 / 内容哈希纯函数分支。
    @Test
    override fun testSubscriptionCacheKeyIsStableForSameUrl() {
        val url = "https://sub.example.com/link?token=abc123"
        val first = ConfigRepository.subscriptionCacheKey(url)
        val second = ConfigRepository.subscriptionCacheKey(url)

        assertEquals(first, second)
        // SHA-256 hex：64 位小写十六进制，且不含原 URL（token 不进键）。
        assertEquals(64, first.length)
        assertTrue(first.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(first.contains("abc123"))
    }

    @Test
    override fun testSubscriptionCacheKeyDiffersForDifferentUrls() {
        val first = ConfigRepository.subscriptionCacheKey("https://sub.example.com/link?token=aaa")
        val second = ConfigRepository.subscriptionCacheKey("https://sub.example.com/link?token=bbb")

        assertNotEquals(first, second)
    }

    @Test
    override fun testSubscriptionContentHashMatchesKnownSha256Vector() {
        // 标准 SHA-256 测试向量：sha256("abc")，校验哈希函数本身算得对。
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            ConfigRepository.sha256("abc")
        )
    }

    @Test
    override fun testBuildSubscriptionConditionalHeadersSendsStoredValidators() {
        val headers = ConfigRepository.buildSubscriptionConditionalHeaders(
            SubscriptionCacheState(
                eTag = "\"v1-abc\"",
                lastModified = "Wed, 01 Jan 2025 00:00:00 GMT",
                contentHash = "deadbeef"
            )
        )

        assertEquals("\"v1-abc\"", headers["If-None-Match"])
        assertEquals("Wed, 01 Jan 2025 00:00:00 GMT", headers["If-Modified-Since"])
        assertEquals(2, headers.size)
    }

    @Test
    override fun testBuildSubscriptionConditionalHeadersSkipsBlankValidators() {
        assertTrue(ConfigRepository.buildSubscriptionConditionalHeaders(null).isEmpty())
        assertTrue(
            ConfigRepository.buildSubscriptionConditionalHeaders(
                SubscriptionCacheState(eTag = "   ", lastModified = null, contentHash = null)
            ).isEmpty()
        )
        // 只有 ETag 有值时只发 If-None-Match，不补发空的 If-Modified-Since。
        val headers = ConfigRepository.buildSubscriptionConditionalHeaders(
            SubscriptionCacheState(eTag = "\"v1\"", lastModified = "", contentHash = null)
        )
        assertEquals(mapOf("If-None-Match" to "\"v1\""), headers)
    }

    @Test
    override fun testBuildSubscriptionConditionalHeadersStripsCrLf() {
        val headers = ConfigRepository.buildSubscriptionConditionalHeaders(
            SubscriptionCacheState(
                eTag = "\"v1\"\r\nInjected: evil",
                lastModified = "Wed, 01 Jan 2025 00:00:00 GMT\r\n",
                contentHash = null
            )
        )

        assertEquals("\"v1\"Injected: evil", headers["If-None-Match"])
        assertEquals("Wed, 01 Jan 2025 00:00:00 GMT", headers["If-Modified-Since"])
        assertTrue(headers.values.none { it.contains('\r') || it.contains('\n') })
    }

    @Test
    override fun testIsSubscriptionContentUnchangedMatchesStoredHash() {
        val body = "vless://example-node-1\nvless://example-node-2\n"
        val storedHash = ConfigRepository.sha256(body)

        assertTrue(ConfigRepository.isSubscriptionContentUnchanged(storedHash, body))
    }

    @Test
    override fun testIsSubscriptionContentUnchangedRejectsDifferentBody() {
        val storedHash = ConfigRepository.sha256("vless://example-node-1\n")

        assertFalse(
            ConfigRepository.isSubscriptionContentUnchanged(
                storedHash,
                "vless://example-node-1\nvless://example-node-2\n"
            )
        )
    }

    @Test
    override fun testIsSubscriptionContentUnchangedRejectsMissingHash() {
        val body = "vless://example-node-1\n"

        assertFalse(ConfigRepository.isSubscriptionContentUnchanged(null, body))
        assertFalse(ConfigRepository.isSubscriptionContentUnchanged("   ", body))
    }

    @Test
    override fun testResolveSubscriptionCacheStateAfterAttemptKeepsPreviousValidatorsWhenResponseHasNone() {
        val previous = SubscriptionCacheState(
            eTag = "\"v1\"",
            lastModified = "Wed, 01 Jan 2025 00:00:00 GMT",
            contentHash = "oldhash"
        )

        // 304 无 body、无新校验器：旧值原样保留，绝不被清空。
        val resolved = ConfigRepository.resolveSubscriptionCacheStateAfterAttempt(
            previous = previous,
            eTag = null,
            lastModified = null,
            contentHash = null
        )

        assertEquals(previous, resolved)
    }

    @Test
    override fun testResolveSubscriptionCacheStateAfterAttemptPrefersNewValidators() {
        val previous = SubscriptionCacheState(
            eTag = "\"v1\"",
            lastModified = "Wed, 01 Jan 2025 00:00:00 GMT",
            contentHash = "oldhash"
        )

        val resolved = ConfigRepository.resolveSubscriptionCacheStateAfterAttempt(
            previous = previous,
            eTag = "\"v2\"",
            lastModified = null,
            contentHash = "newhash"
        )

        assertEquals("\"v2\"", resolved?.eTag)
        assertEquals("Wed, 01 Jan 2025 00:00:00 GMT", resolved?.lastModified)
        assertEquals("newhash", resolved?.contentHash)
    }

    @Test
    override fun testResolveSubscriptionCacheStateAfterAttemptReturnsNullWhenNothingStored() {
        val resolved = ConfigRepository.resolveSubscriptionCacheStateAfterAttempt(
            previous = null,
            eTag = null,
            lastModified = null,
            contentHash = null
        )

        assertNull(resolved)
    }

    @Test
    override fun testBuildBootstrapDnsRulesOnlyTargetsResolverDomains() {
        val rules = ConfigRepository.buildBootstrapDnsRules(
            serverAddresses = listOf(
                "https://dns.google/dns-query",
                "https://dns.alidns.com/dns-query",
                "https://1.1.1.1/dns-query",
                "119.29.29.29",
                "local"
            ),
            bootstrapV4Tag = "dns-bootstrap-v4",
            bootstrapV6Tag = "dns-bootstrap-v6",
            bootstrapTag = "dns-bootstrap"
        )

        assertEquals(3, rules.size)
        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[0].domain)
        assertEquals(listOf("A"), rules[0].queryType)
        assertEquals("dns-bootstrap-v4", rules[0].server)
        assertNull(rules[0].outboundRaw)

        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[1].domain)
        assertEquals(listOf("AAAA"), rules[1].queryType)
        assertEquals("dns-bootstrap-v6", rules[1].server)
        assertNull(rules[1].outboundRaw)

        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[2].domain)
        assertEquals("dns-bootstrap", rules[2].server)
        assertNull(rules[2].outboundRaw)
    }

    @Test
    override fun testBuildBootstrapDnsRulesSkipsIpAndLocalAddresses() {
        val rules = ConfigRepository.buildBootstrapDnsRules(
            serverAddresses = listOf(
                "local",
                "223.5.5.5",
                "https://1.1.1.1/dns-query",
                "https://[2606:4700:4700::1111]/dns-query"
            ),
            bootstrapV4Tag = "dns-bootstrap-v4",
            bootstrapV6Tag = "dns-bootstrap-v6",
            bootstrapTag = "dns-bootstrap"
        )

        assertTrue(rules.isEmpty())
    }

    @Test
    override fun testBuildBootstrapDnsRulesStripsPortFromBareHostAddress() {
        val rules = ConfigRepository.buildBootstrapDnsRules(
            serverAddresses = listOf(
                "dns.google:853",
                "dns.alidns.com:443"
            ),
            bootstrapV4Tag = "dns-bootstrap-v4",
            bootstrapV6Tag = "dns-bootstrap-v6",
            bootstrapTag = "dns-bootstrap"
        )

        assertEquals(3, rules.size)
        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[0].domain)
        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[1].domain)
        assertEquals(listOf("dns.google", "dns.alidns.com"), rules[2].domain)
    }
}
