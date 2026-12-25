package com.mubox.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Pure policy for node-server domain resolution during latency tests.
 *
 * 2026-12-25 device evidence: the same 65-node subscription resolves fine
 * on Windows (system + Ali DoH + Cloudflare DoH race, retry once) while
 * Android showed many 解析失败 because tcpPing asked only the system
 * resolver once. This file holds the testable race / cache / breaker
 * logic; [LatencyProbe] supplies the Android-bound sources (physical
 * network system DNS + DoH bound to the same network, so queries never
 * enter the TUN or resolve through the exit).
 */

internal const val NODE_DNS_SOURCE_SYSTEM = "system"
internal const val NODE_DNS_SOURCE_ALI = "ali_doh"
internal const val NODE_DNS_SOURCE_CLOUDFLARE = "cloudflare_doh"

/** Hard cap for one resolution race; a hanging source never stalls a batch. */
internal const val NODE_DNS_RACE_TIMEOUT_MS = 2_500L

internal data class NodeDnsAttempt(
    val source: String,
    val addresses: List<String> = emptyList(),
    val errorClass: String? = null
) {
    val isSuccess: Boolean get() = addresses.isNotEmpty()

    /**
     * A valid DNS answer with no A/AAAA record: the domain is dead, but
     * the DoH channel itself worked. 2026-12-25 debug-616 log proof:
     * counting NoRecord as a breaker failure opened the Ali breaker
     * after three dead jiedddym domains, so later live domains lost
     * their rescue lane for 60 s.
     */
    val isNoRecord: Boolean get() = errorClass == "NoRecord"

    /**
     * Whether this attempt proves the source channel is reachable.
     * Only channel errors (timeout, HTTP error, IO/TLS) feed the
     * circuit breaker; success and NoRecord both reset it.
     */
    val isChannelHealthy: Boolean get() = isSuccess || isNoRecord
}

internal data class NodeDnsOutcome(
    val addresses: List<String>,
    val source: String?,
    val attempts: List<NodeDnsAttempt>,
    val fromCache: Boolean = false
) {
    val isSuccess: Boolean get() = addresses.isNotEmpty()

    /** Compact per-source evidence for the [NodeDns] log line. */
    fun attemptsSummary(): String = attempts.joinToString(",") { attempt ->
        if (attempt.isSuccess) "${attempt.source}:ok"
        else "${attempt.source}:${attempt.errorClass ?: "failed"}"
    }
}

/**
 * Per-source circuit breaker for the DoH legs: after [failureThreshold]
 * consecutive channel failures (timeout / HTTP / IO / TLS — never a
 * NoRecord answer, which proves the channel works) a source is skipped
 * for [openMs], so an unreachable DoH endpoint does not add the race
 * cap to every node in a batch. The system source is never
 * breaker-gated by callers.
 */
internal class NodeDnsCircuitBreaker(
    private val failureThreshold: Int = 3,
    private val openMs: Long = 60_000L
) {
    private data class State(var consecutiveFailures: Int = 0, var openUntilMs: Long = 0L)

    private val states = mutableMapOf<String, State>()

    @Synchronized
    fun allow(source: String, nowMs: Long): Boolean {
        val state = states[source] ?: return true
        return nowMs >= state.openUntilMs
    }

    /** [healthy] = success or NoRecord; only channel errors pass false. */
    @Synchronized
    fun record(source: String, healthy: Boolean, nowMs: Long) {
        val state = states.getOrPut(source) { State() }
        if (healthy) {
            state.consecutiveFailures = 0
            state.openUntilMs = 0L
        } else {
            state.consecutiveFailures += 1
            if (state.consecutiveFailures >= failureThreshold) {
                state.openUntilMs = nowMs + openMs
                state.consecutiveFailures = 0
            }
        }
    }
}

/**
 * Race [sources] concurrently: first non-empty answer wins, losers are
 * cancelled, one source failing never poisons the others. Sources the
 * [breaker] currently has open are skipped (recorded as `breaker_open`
 * attempts so the log shows why). Only [breakerSources] feed the
 * breaker, and only on channel errors — a NoRecord answer resets it.
 * Unfinished sources at the [timeoutMs] cap count as timeout channel
 * failures; lanes still pending when a winner is decided are recorded
 * as `cancelled` in attempts (never waited on, never breaker-fed), so
 * the [NodeDns] log line always accounts for every lane and a rescue
 * reads as e.g. `system:UnknownHostException,ali_doh:ok,
 * cloudflare_doh:cancelled` instead of a bare `ali_doh:ok`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal suspend fun raceNodeDns(
    sources: List<Pair<String, (suspend () -> NodeDnsAttempt)>>,
    timeoutMs: Long = NODE_DNS_RACE_TIMEOUT_MS,
    breaker: NodeDnsCircuitBreaker? = null,
    breakerSources: Set<String> = setOf(NODE_DNS_SOURCE_ALI, NODE_DNS_SOURCE_CLOUDFLARE),
    nowMs: () -> Long = System::currentTimeMillis
): NodeDnsOutcome = coroutineScope {
    val skipped = mutableListOf<NodeDnsAttempt>()
    val active = sources.filter { (source, _) ->
        val allowed = breaker?.allow(source, nowMs()) ?: true
        if (!allowed) skipped += NodeDnsAttempt(source, errorClass = "breaker_open")
        allowed
    }
    if (active.isEmpty()) {
        return@coroutineScope NodeDnsOutcome(emptyList(), null, skipped)
    }

    val jobs = active.map { (source, resolve) ->
        source to async {
            try {
                resolve()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                NodeDnsAttempt(source, errorClass = e.javaClass.simpleName)
            }
        }
    }
    val attempts = skipped.toMutableList()

    fun recordAttempt(attempt: NodeDnsAttempt) {
        attempts += attempt
        if (attempt.source in breakerSources) {
            breaker?.record(attempt.source, attempt.isChannelHealthy, nowMs())
        }
    }

    // At race decision, account for every lane without waiting:
    // lanes that already finished (but lost the select) contribute
    // their real attempt; lanes still pending are `cancelled` when a
    // winner exists, or `timeout` channel failures at the cap.
    fun settlePendingLanes(pendingErrorClass: String, feedBreaker: Boolean) {
        val answered = attempts.map { it.source }.toSet()
        jobs.forEach { (source, deferred) ->
            if (source in answered) return@forEach
            val finished = if (deferred.isCompleted &&
                deferred.getCompletionExceptionOrNull() == null
            ) {
                deferred.getCompleted()
            } else {
                null
            }
            if (finished != null) {
                recordAttempt(finished)
            } else {
                attempts += NodeDnsAttempt(source, errorClass = pendingErrorClass)
                if (feedBreaker && source in breakerSources) {
                    breaker?.record(source, false, nowMs())
                }
            }
        }
    }

    // Deterministic lane order for the log line, whatever order the
    // lanes happened to finish in.
    fun orderedAttempts(): List<NodeDnsAttempt> {
        val bySource = attempts.associateBy { it.source }
        return sources.mapNotNull { (source, _) -> bySource[source] }
    }

    try {
        val winner = withTimeoutOrNull(timeoutMs) {
            val remaining = jobs.toMutableList()
            var found: NodeDnsAttempt? = null
            while (remaining.isNotEmpty() && found == null) {
                val (done, attempt) = select<Pair<String, NodeDnsAttempt>> {
                    remaining.forEach { (source, deferred) ->
                        deferred.onAwait { source to it }
                    }
                }
                remaining.removeAll { it.first == done }
                recordAttempt(attempt)
                if (attempt.isSuccess) found = attempt
            }
            found
        }
        if (winner == null) {
            // Cap hit (or every source failed): sources that never
            // answered count as timeout channel failures so a dead
            // DoH leg trips its breaker instead of taxing every node.
            settlePendingLanes(pendingErrorClass = "timeout", feedBreaker = true)
            NodeDnsOutcome(emptyList(), null, orderedAttempts())
        } else {
            settlePendingLanes(pendingErrorClass = "cancelled", feedBreaker = false)
            NodeDnsOutcome(winner.addresses, winner.source, orderedAttempts())
        }
    } finally {
        jobs.forEach { it.second.cancel() }
    }
}

/**
 * In-memory resolution cache with same-key single-flight: a batch test
 * touching one domain from several nodes resolves it once. Positive
 * entries live [positiveTtlMs], failures only [negativeTtlMs] so a
 * transient DNS outage is retried soon. Deliberately not
 * DnsResolveStore: that store is profile-scoped with a 4h TTL for
 * config generation, while latency tests span groups and must reflect
 * current reachability.
 */
internal class NodeDnsCache(
    private val positiveTtlMs: Long = 300_000L,
    private val negativeTtlMs: Long = 30_000L,
    private val maxEntries: Int = 512
) {
    private data class Entry(val outcome: NodeDnsOutcome, val storedAtMs: Long)

    private val mutex = Mutex()
    private val entries = LinkedHashMap<String, Entry>()
    private val inFlight = mutableMapOf<String, CompletableDeferred<NodeDnsOutcome>>()

    suspend fun getOrResolve(
        key: String,
        bypassCache: Boolean = false,
        nowMs: () -> Long = System::currentTimeMillis,
        resolve: suspend () -> NodeDnsOutcome
    ): NodeDnsOutcome {
        val (deferred, leader) = mutex.withLock {
            if (!bypassCache) {
                entries[key]?.let { entry ->
                    val ttl = if (entry.outcome.isSuccess) positiveTtlMs else negativeTtlMs
                    if (nowMs() - entry.storedAtMs < ttl) {
                        return entry.outcome.copy(fromCache = true)
                    }
                }
            }
            val existing = inFlight[key]
            if (existing != null) {
                existing to false
            } else {
                val created = CompletableDeferred<NodeDnsOutcome>()
                inFlight[key] = created
                created to true
            }
        }
        if (!leader) return deferred.await()
        try {
            val outcome = resolve()
            mutex.withLock {
                entries[key] = Entry(outcome, nowMs())
                while (entries.size > maxEntries) {
                    entries.remove(entries.keys.first())
                }
                inFlight.remove(key)
            }
            deferred.complete(outcome)
            return outcome
        } catch (e: Throwable) {
            mutex.withLock { inFlight.remove(key) }
            deferred.completeExceptionally(e)
            throw e
        }
    }
}
