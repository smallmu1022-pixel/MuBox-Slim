package com.mubox.app.repository

import com.mubox.app.model.AppSettings
import com.mubox.app.service.RemoteDnsHealthStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * L2 remote-DNS fallback tests: effective remote address selection, the
 * dnsQueryTimeoutSec wiring, and the fallback URL's server/resolver shape.
 */
class ConfigRepositoryRemoteDnsFallbackTest {

    @Before
    fun setUp() {
        RemoteDnsHealthStore.reset()
    }

    @After
    fun tearDown() {
        RemoteDnsHealthStore.reset()
    }

    @Test
    fun effectiveAddressUsesPrimaryWhenHealthy() {
        assertEquals(
            "https://1.1.1.1/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "https://8.8.8.8/dns-query",
                fallbackEnabled = true,
                primaryUnhealthy = false
            )
        )
    }

    @Test
    fun effectiveAddressUsesFallbackWhenUnhealthyAndEnabled() {
        assertEquals(
            "https://8.8.8.8/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "https://8.8.8.8/dns-query",
                fallbackEnabled = true,
                primaryUnhealthy = true
            )
        )
    }

    @Test
    fun effectiveAddressIgnoresFallbackWhenDisabled() {
        assertEquals(
            "https://1.1.1.1/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "https://8.8.8.8/dns-query",
                fallbackEnabled = false,
                primaryUnhealthy = true
            )
        )
    }

    @Test
    fun effectiveAddressIgnoresFallbackEqualToPrimary() {
        assertEquals(
            "https://1.1.1.1/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "https://1.1.1.1/dns-query",
                fallbackEnabled = true,
                primaryUnhealthy = true
            )
        )
    }

    @Test
    fun effectiveAddressIgnoresFallbackEqualToPrimaryIgnoringCase() {
        assertEquals(
            "https://1.1.1.1/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "HTTPS://1.1.1.1/DNS-QUERY",
                fallbackEnabled = true,
                primaryUnhealthy = true
            )
        )
    }

    @Test
    fun effectiveAddressIgnoresBlankFallback() {
        assertEquals(
            "https://1.1.1.1/dns-query",
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "https://1.1.1.1/dns-query",
                fallbackUrl = "   ",
                fallbackEnabled = true,
                primaryUnhealthy = true
            )
        )
    }

    @Test
    fun effectiveAddressDefaultsBlankPrimary() {
        assertEquals(
            AppSettings.DEFAULT_REMOTE_DNS,
            ConfigRepository.resolveEffectiveRemoteDnsAddress(
                primary = "",
                fallbackUrl = "https://8.8.8.8/dns-query",
                fallbackEnabled = true,
                primaryUnhealthy = false
            )
        )
    }

    @Test
    fun resolveEffectiveRemoteDnsReadsStore() {
        val settings = AppSettings()

        assertEquals(AppSettings.DEFAULT_REMOTE_DNS, ConfigRepository.resolveEffectiveRemoteDns(settings))

        RemoteDnsHealthStore.isPrimaryUnhealthy = true
        assertEquals(AppSettings.DEFAULT_REMOTE_DNS_FALLBACK, ConfigRepository.resolveEffectiveRemoteDns(settings))
    }

    @Test
    fun dnsQueryTimeoutSecSevenProducesSevenSeconds() {
        val settings = AppSettings().copy(dnsQueryTimeoutSec = 7)

        assertEquals("7s", ConfigRepository.dnsTimeoutString(settings.dnsQueryTimeoutSec))
    }

    @Test
    fun dnsQueryTimeoutSecBoundsProduceTimeoutString() {
        val three = AppSettings().copy(dnsQueryTimeoutSec = 3).dnsQueryTimeoutSec
        val ten = AppSettings().copy(dnsQueryTimeoutSec = 10).dnsQueryTimeoutSec

        assertEquals("3s", ConfigRepository.dnsTimeoutString(three))
        assertEquals("10s", ConfigRepository.dnsTimeoutString(ten))
    }

    @Test
    fun fallbackUrlBuildsHttpsServerWithTimeout() {
        val server = ConfigRepository.buildDnsServer(
            address = "https://8.8.8.8/dns-query",
            tag = "remote",
            connectTimeout = "5s"
        )

        assertEquals("https", server.type)
        assertEquals("8.8.8.8", server.server)
        assertEquals("5s", server.connectTimeout)
    }

    @Test
    fun fallbackIpUrlNeedsNoBootstrapResolver() {
        // An IP host needs no domain resolution: null is the correct result
        // (the L2 brief's "builds a DomainResolveConfig" holds only for
        // hostname URLs — see the hostname test below).
        assertNull(ConfigRepository.buildDnsResolverForAddress("https://8.8.8.8/dns-query"))
    }

    @Test
    fun hostnameFallbackUrlBuildsBootstrapResolver() {
        val resolver = ConfigRepository.buildDnsResolverForAddress("https://dns.google/dns-query")

        assertNotNull(resolver)
        assertEquals("dns-bootstrap", resolver?.server)
    }
}
