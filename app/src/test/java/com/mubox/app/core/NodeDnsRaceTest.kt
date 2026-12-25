package com.mubox.app.core

import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicInteger

class NodeDnsRaceTest {

    @Test
    fun firstSuccessWinsAndSlowLoserIsCancelled() = runBlocking {
        val outcome = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to {
                    delay(5_000)
                    NodeDnsAttempt(NODE_DNS_SOURCE_SYSTEM, listOf("10.0.0.1"))
                },
                NODE_DNS_SOURCE_ALI to {
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, listOf("203.0.113.7"))
                }
            ),
            timeoutMs = 1_000
        )
        assertTrue(outcome.isSuccess)
        assertEquals(NODE_DNS_SOURCE_ALI, outcome.source)
        assertEquals(listOf("203.0.113.7"), outcome.addresses)
        // The pending loser is accounted for, not silently dropped.
        assertEquals("system:cancelled,ali_doh:ok", outcome.attemptsSummary())
    }

    @Test
    fun rescueLineShowsSystemFailureAliWinAndCancelledLane() = runBlocking {
        val outcome = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
                NODE_DNS_SOURCE_ALI to {
                    delay(50)
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, listOf("203.0.113.8"))
                },
                NODE_DNS_SOURCE_CLOUDFLARE to {
                    delay(5_000)
                    NodeDnsAttempt(NODE_DNS_SOURCE_CLOUDFLARE, listOf("198.51.100.8"))
                }
            ),
            timeoutMs = 1_000
        )
        assertTrue(outcome.isSuccess)
        assertEquals(NODE_DNS_SOURCE_ALI, outcome.source)
        // Log-provable rescue: system failed first, Ali won, the
        // still-pending Cloudflare lane is cancelled, not omitted.
        assertEquals(
            "system:UnknownHostException,ali_doh:ok,cloudflare_doh:cancelled",
            outcome.attemptsSummary()
        )
    }

    @Test
    fun systemFailureRescuedByDoh() = runBlocking {
        val outcome = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
                NODE_DNS_SOURCE_ALI to {
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, errorClass = "NoRecord")
                },
                NODE_DNS_SOURCE_CLOUDFLARE to {
                    NodeDnsAttempt(NODE_DNS_SOURCE_CLOUDFLARE, listOf("198.51.100.9"))
                }
            ),
            timeoutMs = 1_000
        )
        assertTrue(outcome.isSuccess)
        assertEquals(NODE_DNS_SOURCE_CLOUDFLARE, outcome.source)
        assertTrue(outcome.attemptsSummary().contains("system:UnknownHostException"))
    }

    @Test
    fun allSourcesFailIsDnsFailureWithEveryAttempt() = runBlocking {
        val outcome = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
                NODE_DNS_SOURCE_ALI to {
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, errorClass = "NoRecord")
                },
                NODE_DNS_SOURCE_CLOUDFLARE to {
                    NodeDnsAttempt(NODE_DNS_SOURCE_CLOUDFLARE, errorClass = "HTTP_403")
                }
            ),
            timeoutMs = 1_000
        )
        assertFalse(outcome.isSuccess)
        assertEquals(3, outcome.attempts.size)
        assertEquals(
            "system:UnknownHostException,ali_doh:NoRecord,cloudflare_doh:HTTP_403",
            outcome.attemptsSummary()
        )
    }

    @Test
    fun hangingSourcesHitCapAndCountAsTimeout() = runBlocking {
        val startedAtMs = System.currentTimeMillis()
        val outcome = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to {
                    delay(5_000)
                    NodeDnsAttempt(NODE_DNS_SOURCE_SYSTEM, listOf("10.0.0.1"))
                },
                NODE_DNS_SOURCE_ALI to {
                    delay(5_000)
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, listOf("10.0.0.2"))
                }
            ),
            timeoutMs = 150
        )
        assertFalse(outcome.isSuccess)
        assertTrue(System.currentTimeMillis() - startedAtMs < 2_000)
        assertTrue(outcome.attemptsSummary().contains("ali_doh:timeout"))
    }

    @Test
    fun breakerOpensAfterThresholdAndRecoversAfterWindow() = runBlocking {
        var nowMs = 1_000_000L
        val breaker = NodeDnsCircuitBreaker(failureThreshold = 3, openMs = 60_000)
        val aliCalls = AtomicInteger(0)
        val sources: List<Pair<String, (suspend () -> NodeDnsAttempt)>> = listOf(
            NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
            NODE_DNS_SOURCE_ALI to {
                aliCalls.incrementAndGet()
                NodeDnsAttempt(NODE_DNS_SOURCE_ALI, errorClass = "Timeout")
            }
        )
        repeat(3) {
            raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { nowMs })
        }
        assertEquals(3, aliCalls.get())

        val skipped = raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { nowMs })
        assertEquals(3, aliCalls.get())
        assertTrue(skipped.attemptsSummary().contains("ali_doh:breaker_open"))
        // System is never breaker-gated.
        assertTrue(skipped.attemptsSummary().contains("system:UnknownHostException"))

        nowMs += 60_001
        raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { nowMs })
        assertEquals(4, aliCalls.get())
    }

    @Test
    fun noRecordAnswersNeverTripBreaker() = runBlocking {
        // debug-616 regression: three dead domains answered NoRecord
        // by Ali opened its breaker, so the next live domain lost
        // the Ali rescue lane. NoRecord proves the channel works.
        val breaker = NodeDnsCircuitBreaker(failureThreshold = 3, openMs = 60_000)
        val aliCalls = AtomicInteger(0)
        val deadSources: List<Pair<String, (suspend () -> NodeDnsAttempt)>> = listOf(
            NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
            NODE_DNS_SOURCE_ALI to {
                aliCalls.incrementAndGet()
                NodeDnsAttempt(NODE_DNS_SOURCE_ALI, errorClass = "NoRecord")
            }
        )
        repeat(3) {
            val outcome = raceNodeDns(
                deadSources, timeoutMs = 500, breaker = breaker, nowMs = { 1_000_000L }
            )
            assertFalse(outcome.isSuccess)
            assertTrue(outcome.attemptsSummary().contains("ali_doh:NoRecord"))
        }
        assertEquals(3, aliCalls.get())
        assertTrue(breaker.allow(NODE_DNS_SOURCE_ALI, 1_000_000L))

        // Fourth domain is still queried via Ali — and rescued.
        val rescued = raceNodeDns(
            sources = listOf(
                NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
                NODE_DNS_SOURCE_ALI to {
                    aliCalls.incrementAndGet()
                    NodeDnsAttempt(NODE_DNS_SOURCE_ALI, listOf("203.0.113.9"))
                }
            ),
            timeoutMs = 500,
            breaker = breaker,
            nowMs = { 1_000_000L }
        )
        assertEquals(4, aliCalls.get())
        assertTrue(rescued.isSuccess)
        assertFalse(rescued.attemptsSummary().contains("breaker_open"))
    }

    @Test
    fun noRecordResetsChannelFailureStreak() = runBlocking {
        val breaker = NodeDnsCircuitBreaker(failureThreshold = 3, openMs = 60_000)
        val aliCalls = AtomicInteger(0)
        val aliAnswers = ArrayDeque(
            listOf("Timeout", "Timeout", "NoRecord", "Timeout", "Timeout", "Timeout")
        )
        val sources: List<Pair<String, (suspend () -> NodeDnsAttempt)>> = listOf(
            NODE_DNS_SOURCE_SYSTEM to { throw UnknownHostException("nx") },
            NODE_DNS_SOURCE_ALI to {
                aliCalls.incrementAndGet()
                NodeDnsAttempt(NODE_DNS_SOURCE_ALI, errorClass = aliAnswers.removeFirst())
            }
        )
        // 2 channel failures, NoRecord reset, 2 more: still closed.
        repeat(5) {
            raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { 0L })
        }
        assertEquals(5, aliCalls.get())
        assertTrue(breaker.allow(NODE_DNS_SOURCE_ALI, 0L))

        // Third consecutive channel failure after the reset opens it.
        raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { 0L })
        assertEquals(6, aliCalls.get())
        val skipped = raceNodeDns(sources, timeoutMs = 500, breaker = breaker, nowMs = { 0L })
        assertEquals(6, aliCalls.get())
        assertTrue(skipped.attemptsSummary().contains("ali_doh:breaker_open"))
    }

    @Test
    fun breakerSuccessResetsConsecutiveFailures() {
        val breaker = NodeDnsCircuitBreaker(failureThreshold = 3, openMs = 60_000)
        breaker.record(NODE_DNS_SOURCE_ALI, false, 0)
        breaker.record(NODE_DNS_SOURCE_ALI, false, 0)
        breaker.record(NODE_DNS_SOURCE_ALI, true, 0)
        breaker.record(NODE_DNS_SOURCE_ALI, false, 0)
        breaker.record(NODE_DNS_SOURCE_ALI, false, 0)
        assertTrue(breaker.allow(NODE_DNS_SOURCE_ALI, 0))
    }

    @Test
    fun positiveCacheHitSkipsResolveAndBypassForcesFresh() = runBlocking {
        var nowMs = 0L
        val cache = NodeDnsCache(positiveTtlMs = 300_000, negativeTtlMs = 30_000)
        val calls = AtomicInteger(0)
        val resolve: suspend () -> NodeDnsOutcome = {
            calls.incrementAndGet()
            NodeDnsOutcome(listOf("203.0.113.1"), NODE_DNS_SOURCE_ALI, emptyList())
        }
        val first = cache.getOrResolve("a.example", nowMs = { nowMs }, resolve = resolve)
        val second = cache.getOrResolve("a.example", nowMs = { nowMs }, resolve = resolve)
        assertFalse(first.fromCache)
        assertTrue(second.fromCache)
        assertEquals(1, calls.get())

        // Retry path bypasses even a fresh positive entry (stale-IP swap).
        cache.getOrResolve("a.example", bypassCache = true, nowMs = { nowMs }, resolve = resolve)
        assertEquals(2, calls.get())

        nowMs += 300_001
        cache.getOrResolve("a.example", nowMs = { nowMs }, resolve = resolve)
        assertEquals(3, calls.get())
    }

    @Test
    fun negativeCacheExpiresAfterThirtySeconds() = runBlocking {
        var nowMs = 0L
        val cache = NodeDnsCache(positiveTtlMs = 300_000, negativeTtlMs = 30_000)
        val calls = AtomicInteger(0)
        val resolve: suspend () -> NodeDnsOutcome = {
            calls.incrementAndGet()
            NodeDnsOutcome(emptyList(), null, emptyList())
        }
        cache.getOrResolve("dead.example", nowMs = { nowMs }, resolve = resolve)
        nowMs += 29_000
        val cached = cache.getOrResolve("dead.example", nowMs = { nowMs }, resolve = resolve)
        assertTrue(cached.fromCache)
        assertEquals(1, calls.get())

        nowMs += 2_000
        cache.getOrResolve("dead.example", nowMs = { nowMs }, resolve = resolve)
        assertEquals(2, calls.get())
    }

    @Test
    fun concurrentSameDomainResolvesOnce() = runBlocking {
        val cache = NodeDnsCache()
        val calls = AtomicInteger(0)
        val resolve: suspend () -> NodeDnsOutcome = {
            calls.incrementAndGet()
            delay(100)
            NodeDnsOutcome(listOf("203.0.113.2"), NODE_DNS_SOURCE_SYSTEM, emptyList())
        }
        val jobs = (1..8).map {
            async { cache.getOrResolve("shared.example", resolve = resolve) }
        }
        val outcomes = jobs.map { it.await() }
        assertEquals(1, calls.get())
        assertTrue(outcomes.all { it.isSuccess })
    }

    @Test
    fun retryAfterFailureCanSucceed() = runBlocking {
        val cache = NodeDnsCache()
        val calls = AtomicInteger(0)
        val resolve: suspend () -> NodeDnsOutcome = {
            if (calls.incrementAndGet() == 1) {
                NodeDnsOutcome(emptyList(), null, emptyList())
            } else {
                NodeDnsOutcome(listOf("203.0.113.3"), NODE_DNS_SOURCE_ALI, emptyList())
            }
        }
        val first = cache.getOrResolve("flaky.example", resolve = resolve)
        assertFalse(first.isSuccess)
        // The tcpPing retry bypasses the negative entry instead of
        // waiting out its 30 s TTL.
        val retry = cache.getOrResolve("flaky.example", bypassCache = true, resolve = resolve)
        assertTrue(retry.isSuccess)
        assertEquals(NODE_DNS_SOURCE_ALI, retry.source)
    }
}
