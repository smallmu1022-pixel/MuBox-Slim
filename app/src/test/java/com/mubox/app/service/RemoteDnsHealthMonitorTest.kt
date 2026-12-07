package com.mubox.app.service

import com.mubox.app.model.AppSettings
import com.mubox.app.utils.dns.DnsResolver
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * L2 remote-DNS fallback tests: pure decision functions, the gate, the
 * store flip/rollback, and the probe-confirmed switch flow (with a fake
 * probe). The 60s switch-back loop timing itself is not unit-tested: there
 * is no kotlinx-coroutines-test dependency, so virtual time is unavailable;
 * its decision inputs (shouldSwitchBack, cooldown/budget) are covered here.
 */
class RemoteDnsHealthMonitorTest {

    private lateinit var scope: CoroutineScope

    private fun dnsSignal(
        tag: String? = "remote",
        kind: HealthSignalKind = HealthSignalKind.REMOTE_DNS_TIMEOUT
    ): HealthSignal {
        return HealthSignal(
            kind = kind,
            dnsServerTag = tag,
            firstAtMs = 1_000L,
            lastAtMs = 1_000L
        )
    }

    private fun awaitCondition(timeoutMs: Long = 5_000L, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!condition()) {
            if (System.currentTimeMillis() > deadline) {
                throw AssertionError("Timed out waiting for condition")
            }
            Thread.sleep(10)
        }
    }

    @Before
    fun setUp() {
        RemoteDnsHealthStore.reset()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        RemoteDnsHealthMonitor.probeOverride = null
        RemoteDnsHealthStore.reset()
    }

    // shouldSwitchToBackup

    @Test
    fun shouldNotSwitchToBackupAfterTwoFailures() {
        assertFalse(shouldSwitchToBackup(2, 100_000L, 0L, 0L, 0))
    }

    @Test
    fun shouldSwitchToBackupAfterThreeFailures() {
        assertTrue(shouldSwitchToBackup(3, 100_000L, 0L, 0L, 0))
    }

    @Test
    fun shouldNotSwitchToBackupDuringCooldown() {
        assertFalse(shouldSwitchToBackup(3, 100_000L, 50_001L, 0L, 0))
    }

    @Test
    fun shouldSwitchToBackupAfterCooldownExpires() {
        assertTrue(shouldSwitchToBackup(3, 100_000L, 40_000L, 0L, 0))
    }

    @Test
    fun shouldNotSwitchToBackupWhenBudgetExhausted() {
        assertFalse(shouldSwitchToBackup(3, 100_000L, 0L, 95_000L, 3))
    }

    @Test
    fun shouldSwitchToBackupAfterBudgetWindowExpires() {
        assertTrue(shouldSwitchToBackup(3, 700_000L, 0L, 100_000L, 3))
    }

    // shouldSwitchBack

    @Test
    fun shouldNotSwitchBackAfterTwoSuccesses() {
        assertFalse(shouldSwitchBack(2, 0L, 100_000L, 0L))
    }

    @Test
    fun shouldSwitchBackAfterThreeSuccesses() {
        assertTrue(shouldSwitchBack(3, 0L, 100_000L, 0L))
    }

    @Test
    fun shouldNotSwitchBackWhileQuarantined() {
        assertFalse(shouldSwitchBack(3, 150_000L, 100_000L, 0L))
    }

    @Test
    fun shouldSwitchBackWhenQuarantineExpired() {
        assertTrue(shouldSwitchBack(3, 100_000L, 100_000L, 0L))
    }

    @Test
    fun shouldNotSwitchBackDuringQuietWindow() {
        assertFalse(shouldSwitchBack(3, 0L, 100_000L, 90_000L))
    }

    @Test
    fun shouldSwitchBackAfterQuietWindow() {
        assertTrue(shouldSwitchBack(3, 0L, 100_000L, 30_000L))
    }

    // isRemoteDnsServerTag

    @Test
    fun remoteDnsServerTagMatchesRemoteAndDynamicTags() {
        assertTrue(isRemoteDnsServerTag("remote"))
        assertTrue(isRemoteDnsServerTag("REMOTE"))
        assertTrue(isRemoteDnsServerTag("dns-remote-proxy"))
        assertTrue(isRemoteDnsServerTag("DNS-REMOTE-foo"))
    }

    @Test
    fun remoteDnsServerTagRejectsOtherTags() {
        assertFalse(isRemoteDnsServerTag("local"))
        assertFalse(isRemoteDnsServerTag("dns-bootstrap"))
        assertFalse(isRemoteDnsServerTag(null))
        assertFalse(isRemoteDnsServerTag(""))
        assertFalse(isRemoteDnsServerTag("remote2"))
        assertFalse(isRemoteDnsServerTag("dns-remote"))
    }

    // shouldPreferDnsFallback

    @Test
    fun gateRejectsNonDnsSignal() {
        val signal = dnsSignal(kind = HealthSignalKind.ACTIVE_PROBE_FAILED)
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(signal, AppSettings(), 100_000L))
    }

    @Test
    fun gateRejectsDisabledFallback() {
        val settings = AppSettings().copy(remoteDnsFallbackEnabled = false)
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), settings, 100_000L))
    }

    @Test
    fun gateRejectsLocalAndBootstrapTags() {
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal("local"), AppSettings(), 100_000L))
        assertFalse(
            RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal("dns-bootstrap"), AppSettings(), 100_000L)
        )
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(null), AppSettings(), 100_000L))
    }

    @Test
    fun gateAcceptsRemoteSignalWhenHealthy() {
        assertTrue(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), AppSettings(), 100_000L))
        assertTrue(
            RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal("dns-remote-proxy"), AppSettings(), 100_000L)
        )
    }

    @Test
    fun gateRejectsDuringCooldown() {
        RemoteDnsHealthStore.lastSwitchAtMs = 50_001L
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), AppSettings(), 100_000L))
    }

    @Test
    fun gateRejectsWhenBudgetExhausted() {
        RemoteDnsHealthStore.budgetWindowStartMs = 95_000L
        RemoteDnsHealthStore.budgetCount = 3
        assertFalse(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), AppSettings(), 100_000L))
    }

    @Test
    fun gateAcceptsWhenSwitchAlreadyInFlight() {
        // A switch already decided/in flight: suppress the duplicate recovery
        // even though the cooldown would otherwise block a new decision.
        RemoteDnsHealthStore.lastSwitchAtMs = 50_001L
        RemoteDnsHealthStore.switchInFlight = true
        assertTrue(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), AppSettings(), 100_000L))
    }

    @Test
    fun gateAcceptsWhileOnBackup() {
        RemoteDnsHealthStore.isPrimaryUnhealthy = true
        assertTrue(RemoteDnsHealthMonitor.shouldPreferDnsFallback(dnsSignal(), AppSettings(), 100_000L))
    }

    @Test
    fun gateRejectsDuringGracePeriod() {
        assertFalse(
            RemoteDnsHealthMonitor.shouldPreferDnsFallback(
                dnsSignal(),
                AppSettings(),
                100_000L,
                inGracePeriod = true
            )
        )
    }

    @Test
    fun gateRejectsWithoutRecentTraffic() {
        assertFalse(
            RemoteDnsHealthMonitor.shouldPreferDnsFallback(
                dnsSignal(),
                AppSettings(),
                100_000L,
                hasRecentTraffic = false
            )
        )
    }

    // executeSwitch: flip + rollback

    @Test
    fun executeSwitchFlipsStoreWhenCallbackSucceeds() = runBlocking {
        val switched = RemoteDnsHealthMonitor.executeSwitch(DnsUpstream.FALLBACK, AppSettings()) { true }

        assertTrue(switched)
        assertTrue(RemoteDnsHealthStore.isPrimaryUnhealthy)
        assertEquals(1, RemoteDnsHealthStore.budgetCount)
        assertTrue(RemoteDnsHealthStore.quarantinedUntilMs > 0L)
        assertEquals(0, RemoteDnsHealthStore.consecutiveFailures)
    }

    @Test
    fun executeSwitchRollsBackWhenCallbackFails() = runBlocking {
        RemoteDnsHealthStore.consecutiveFailures = 2
        val switched = RemoteDnsHealthMonitor.executeSwitch(DnsUpstream.FALLBACK, AppSettings()) { false }

        assertFalse(switched)
        assertFalse(RemoteDnsHealthStore.isPrimaryUnhealthy)
        assertEquals(0, RemoteDnsHealthStore.budgetCount)
        assertEquals(0L, RemoteDnsHealthStore.quarantinedUntilMs)
        assertEquals(2, RemoteDnsHealthStore.consecutiveFailures)
    }

    @Test
    fun executeSwitchBackClearsQuarantine() = runBlocking {
        RemoteDnsHealthStore.isPrimaryUnhealthy = true
        RemoteDnsHealthStore.quarantinedUntilMs = 12345L
        val switched = RemoteDnsHealthMonitor.executeSwitch(DnsUpstream.PRIMARY, AppSettings()) { true }

        assertTrue(switched)
        assertFalse(RemoteDnsHealthStore.isPrimaryUnhealthy)
        assertEquals(0L, RemoteDnsHealthStore.quarantinedUntilMs)
    }

    // onRemoteDnsTimeout flow (fake probe)

    @Test
    fun successfulProbeResetsConsecutiveFailures() {
        RemoteDnsHealthStore.consecutiveFailures = 2
        RemoteDnsHealthMonitor.probeOverride = { true }
        RemoteDnsHealthMonitor.onRemoteDnsTimeout(
            signal = dnsSignal(),
            settings = AppSettings(),
            scope = scope
        ) { true }
        awaitCondition { !RemoteDnsHealthStore.switchInFlight }

        assertEquals(0, RemoteDnsHealthStore.consecutiveFailures)
        assertFalse(RemoteDnsHealthStore.isPrimaryUnhealthy)
    }

    @Test
    fun twoFailedProbesDoNotSwitch() {
        RemoteDnsHealthMonitor.probeOverride = { false }
        var switchCalls = 0
        repeat(2) {
            RemoteDnsHealthMonitor.onRemoteDnsTimeout(
                signal = dnsSignal(),
                settings = AppSettings(),
                scope = scope
            ) {
                switchCalls += 1
                true
            }
            awaitCondition { !RemoteDnsHealthStore.switchInFlight }
        }

        assertEquals(2, RemoteDnsHealthStore.consecutiveFailures)
        assertEquals(0, switchCalls)
        assertFalse(RemoteDnsHealthStore.isPrimaryUnhealthy)
    }

    @Test
    fun threeConfirmedFailuresSwitchToFallback() {
        RemoteDnsHealthMonitor.probeOverride = { false }
        val switched = CountDownLatch(1)
        var switchedTarget: DnsUpstream? = null
        repeat(3) {
            RemoteDnsHealthMonitor.onRemoteDnsTimeout(
                signal = dnsSignal(),
                settings = AppSettings(),
                scope = scope
            ) { target ->
                switchedTarget = target
                switched.countDown()
                true
            }
            awaitCondition { !RemoteDnsHealthStore.switchInFlight }
        }

        assertTrue(switched.await(10, TimeUnit.SECONDS))
        assertEquals(DnsUpstream.FALLBACK, switchedTarget)
        assertTrue(RemoteDnsHealthStore.isPrimaryUnhealthy)
        assertEquals(0, RemoteDnsHealthStore.consecutiveFailures)
        assertTrue(RemoteDnsHealthStore.switchBackRunning)
    }

    @Test
    fun probeReceivesPrimaryUrlExplicitly() {
        var probedUrl: String? = null
        RemoteDnsHealthMonitor.probeOverride = { url ->
            probedUrl = url
            true
        }
        RemoteDnsHealthMonitor.onRemoteDnsTimeout(
            signal = dnsSignal(),
            settings = AppSettings().copy(remoteDns = "https://1.1.1.1/dns-query"),
            scope = scope
        ) { true }
        awaitCondition { !RemoteDnsHealthStore.switchInFlight }

        assertEquals("https://1.1.1.1/dns-query", probedUrl)
    }

    @Test
    fun signalOnBackupRecordsTimeoutWithoutNewProbe() {
        RemoteDnsHealthStore.isPrimaryUnhealthy = true
        var probeCalls = 0
        RemoteDnsHealthMonitor.probeOverride = {
            probeCalls += 1
            true
        }
        RemoteDnsHealthMonitor.onRemoteDnsTimeout(
            signal = dnsSignal(),
            settings = AppSettings(),
            scope = scope
        ) { true }

        assertEquals(0, probeCalls)
        assertFalse(RemoteDnsHealthStore.switchInFlight)
    }

    // Real DnsResolver probe: must return (success or explicit failure), never hang.
    // OkHttp bounds each attempt (3s connect/read/write; A then AAAA), so the
    // 20s test budget has ample margin even on a blackholed network.
    @Test
    fun dnsResolverProbeReturnsWithinTimeout() {
        val result = runBlocking {
            withTimeout(20_000L) {
                DnsResolver().resolve("www.gstatic.com", DnsResolver.DOH_GOOGLE)
            }
        }

        assertNotNull(result)
        assertTrue(
            "probe must succeed or fail explicitly, got $result",
            result.isSuccess || result.error != null
        )
    }
}
