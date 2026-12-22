package com.mubox.app.repository

import com.mubox.app.model.AppSettings
import com.mubox.app.model.DnsConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L1 DNS timeout tests: hardcoded 5s query timeout + remote DoH connect timeout.
 * The configurable dnsQueryTimeoutSec setting arrives in L2; here the caller
 * always passes the literal 5.
 */
class ConfigRepositoryDnsTimeoutTest {

    @Test
    fun dnsTimeoutStringMapsFiveToFiveSeconds() {
        assertEquals("5s", ConfigRepository.dnsTimeoutString(5))
    }

    @Test
    fun dnsTimeoutStringClampsBelowMinimumToThreeSeconds() {
        assertEquals("3s", ConfigRepository.dnsTimeoutString(1))
        assertEquals("3s", ConfigRepository.dnsTimeoutString(2))
    }

    @Test
    fun dnsTimeoutStringClampsAboveMaximumToTenSeconds() {
        assertEquals("10s", ConfigRepository.dnsTimeoutString(11))
        assertEquals("10s", ConfigRepository.dnsTimeoutString(99))
    }

    @Test
    fun dnsTimeoutStringKeepsInRangeValues() {
        assertEquals("3s", ConfigRepository.dnsTimeoutString(3))
        assertEquals("10s", ConfigRepository.dnsTimeoutString(10))
    }

    @Test
    fun dnsTimeoutStringMapsMissingValueZeroToDefaultTenSeconds() {
        // Gson reads a missing stored timeout as 0; it must map to the 10s
        // default, not clamp to the 3s minimum.
        assertEquals("10s", ConfigRepository.dnsTimeoutString(0))
        assertEquals("10s", ConfigRepository.dnsTimeoutString(-2))
    }

    @Test
    fun dnsQueryTimeoutSecSettingFeedsDnsTimeoutString() {
        // L2: the dnsQueryTimeoutSec setting now feeds dnsTimeoutString in
        // buildRunDns (L1 hardcoded the literal 5 there).
        val settings = AppSettings().copy(dnsQueryTimeoutSec = 7)

        assertEquals("7s", ConfigRepository.dnsTimeoutString(settings.dnsQueryTimeoutSec))
    }

    @Test
    fun remoteDnsConnectTimeoutFastFailsAtThreeSeconds() {
        assertEquals("3s", ConfigRepository.remoteDnsConnectTimeoutString(10))
        assertEquals("3s", ConfigRepository.remoteDnsConnectTimeoutString(0))
        assertEquals("3s", ConfigRepository.remoteDnsConnectTimeoutString(5))
    }

    @Test
    fun outboundDomainResolverRewritesTtlForFrontIpCache() {
        val outbounds = ConfigRepository.applyDefaultOutboundDomainResolver(
            listOf(
                com.mubox.app.model.Outbound(
                    type = "vless",
                    tag = "front-a",
                    server = "front.example.com",
                    serverPort = 443
                )
            ),
            defaultResolverTag = "dns-bootstrap"
        )
        assertEquals(1800L, outbounds.single().domainResolver?.rewriteTtl)
        val rules = ConfigRepository.buildOutboundDomainResolverDnsRules(outbounds)
        assertEquals(1800L, rules.single().rewriteTtl)
        assertEquals("dns-bootstrap", rules.single().server)
    }

    @Test
    fun staleFrontIpUsableWithin24HoursOnly() {
        val now = 100_000_000_000L
        val fresh = com.mubox.app.utils.dns.DnsResolveStore.ResolvedEntry(
            ip = "1.2.3.4", resolvedAt = now - 5 * 60 * 60 * 1000L
        )
        val tooOld = fresh.copy(resolvedAt = now - 25 * 60 * 60 * 1000L)
        assertTrue(fresh.isExpired())
        assertTrue(fresh.isStaleUsable(now))
        assertFalse(tooOld.isStaleUsable(now))
    }

    @Test
    fun buildDnsServerPassesConnectTimeoutForBareEndpoint() {
        val server = ConfigRepository.buildDnsServer(
            address = "1.1.1.1",
            tag = "remote",
            connectTimeout = "5s"
        )

        assertEquals("udp", server.type)
        assertEquals("5s", server.connectTimeout)
    }

    @Test
    fun buildDnsServerLeavesConnectTimeoutNullForBareEndpointWhenUnset() {
        val server = ConfigRepository.buildDnsServer("1.1.1.1", "remote")

        assertNull(server.connectTimeout)
    }

    @Test
    fun buildDnsServerPassesConnectTimeoutForDohUri() {
        val server = ConfigRepository.buildDnsServer(
            address = "https://1.1.1.1/dns-query",
            tag = "remote",
            connectTimeout = "5s"
        )

        assertEquals("https", server.type)
        assertEquals("5s", server.connectTimeout)
    }

    @Test
    fun buildDnsServerLeavesConnectTimeoutNullForDohUriWhenUnset() {
        val server = ConfigRepository.buildDnsServer("https://1.1.1.1/dns-query", "remote")

        assertNull(server.connectTimeout)
    }

    @Test
    fun buildDnsServerDoesNotSetConnectTimeoutForSpecialServers() {
        val local = ConfigRepository.buildDnsServer("local", "local", connectTimeout = "5s")
        assertEquals("local", local.type)
        assertNull(local.connectTimeout)

        val fakeIp = ConfigRepository.buildDnsServer("fakeip", "fakeip", connectTimeout = "5s")
        assertEquals("fakeip", fakeIp.type)
        assertNull(fakeIp.connectTimeout)
    }

    @Test
    fun buildDnsServerDoesNotSetConnectTimeoutForDhcp() {
        val server = ConfigRepository.buildDnsServer("dhcp://auto", "dhcp", connectTimeout = "5s")

        assertEquals("dhcp", server.type)
        assertNull(server.connectTimeout)
    }

    @Test
    fun dynamicRemoteDnsServerPassesConnectTimeout() {
        val server = ConfigRepository.buildDynamicRemoteDnsServer(
            detourTag = "proxy",
            remoteDnsAddr = "https://1.1.1.1/dns-query",
            remoteStrategy = null,
            remoteResolver = null,
            connectTimeout = "5s"
        )

        assertEquals("5s", server.connectTimeout)
    }

    @Test
    fun dynamicRemoteDnsServersForTestPassConnectTimeout() {
        val servers = ConfigRepository.buildDynamicDnsServersForTest(
            semantics = listOf(ConfigRepository.OutboundSemantic.RouteTag("proxy")),
            remoteDnsAddr = "https://1.1.1.1/dns-query",
            remoteStrategy = null,
            remoteResolver = null,
            connectTimeout = "5s"
        )

        assertEquals(1, servers.size)
        assertEquals("5s", servers.single().connectTimeout)
    }

    @Test
    fun dynamicRemoteDnsServerLeavesConnectTimeoutNullWhenUnset() {
        val server = ConfigRepository.buildDynamicRemoteDnsServer(
            detourTag = "proxy",
            remoteDnsAddr = "https://1.1.1.1/dns-query",
            remoteStrategy = null,
            remoteResolver = null
        )

        assertNull(server.connectTimeout)
    }

    @Test
    fun applyDnsOverridePrefersOverrideTimeout() {
        val merged = ConfigRepository.applyDnsOverride(
            baseConfig = DnsConfig(timeout = "10s"),
            overrideConfig = DnsConfig(timeout = "5s")
        )

        assertEquals("5s", merged.timeout)
    }

    @Test
    fun applyDnsOverrideKeepsBaseTimeoutWhenOverrideHasNone() {
        val merged = ConfigRepository.applyDnsOverride(
            baseConfig = DnsConfig(timeout = "5s"),
            overrideConfig = DnsConfig()
        )

        assertEquals("5s", merged.timeout)
    }

    @Test
    fun dnsConfigCopyPreservesTimeout() {
        // Mirrors the buildRunDns final return, which copies only rules /
        // independentCache / fakeip: timeout must survive the copy.
        val config = DnsConfig(timeout = "5s")
            .copy(rules = emptyList(), independentCache = null, fakeip = null)

        assertEquals("5s", config.timeout)
    }
}

