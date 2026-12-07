package com.mubox.app.service

import android.os.SystemClock
import android.util.Log
import com.mubox.app.model.AppSettings
import com.mubox.app.utils.dns.DnsResolver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * L2 remote-DNS auto-fallback.
 *
 * Design (fixed):
 * - "3 consecutive failures" = 3 consecutive REMOTE_DNS_TIMEOUT signals, EACH
 *   confirmed by a [DnsResolver] probe of the primary that fails. A successful
 *   probe resets the counter. One signal is already 3 kernel timeouts in 7s
 *   across >= 2 query IDs, so 3 signals is ~9 kernel timeouts — the intended bar.
 * - Fallback order: primary 1.1.1.1 (via proxy) -> backup 8.8.8.8 (also via
 *   proxy) -> fail. NEVER the local direct DNS (pollution).
 * - [RemoteDnsHealthStore] is in-memory only. A core restart does not kill the
 *   service process, so the state survives the fallback's own restart; an
 *   app-process restart resets to primary (safe default).
 * - The probe goes DIRECT (DnsResolver's OkHttp client, no proxy), while the
 *   kernel's remote DNS goes via the proxy detour. So a successful probe means
 *   the upstream is alive and the proxy path is the problem — no switch, let
 *   same-node recovery handle the proxy. A failed probe means the upstream
 *   itself (or the direct path) is dead — switch.
 * - Switches are executed by the owning service through [onSwitchRequested]:
 *   it regenerates the running config (which reads the flipped store via
 *   ConfigRepository.resolveEffectiveRemoteDns) and restarts the core. The
 *   callback MUST call healthSignalAggregator.clearDnsFailures() first, so the
 *   post-switch live check does not blame the new upstream for pre-switch
 *   timeouts. It returns false when the switch could not be executed, and the
 *   monitor rolls the store back so store and running config cannot diverge.
 * - No hot reload for DNS changes: the tags are unchanged, so the Part4
 *   hot-switch path would never restart the core.
 */

/** Which upstream the running config should use after a switch. */
internal enum class DnsUpstream {
    PRIMARY,
    FALLBACK
}

/** Consecutive successful primary probes needed to switch back. */
internal const val PRIMARY_RECOVERIES_TO_SWITCH_BACK = 3

/** Interval between primary probes while on the backup. */
internal const val REMOTE_DNS_SWITCH_BACK_PROBE_INTERVAL_MS = 60_000L

/**
 * Quiet window for switch-back: the backup must not have produced a
 * REMOTE_DNS_TIMEOUT for this long. One probe interval: a backup that fails
 * every query never opens the window, which is intended — while the backup is
 * actively failing, the shared proxy path is likely sick, and switching back
 * would only flap. (Known edge: a permanently dead backup with a live primary
 * also waits for a quiet gap; see the L2 report.)
 */
internal const val REMOTE_DNS_SWITCH_BACK_QUIET_WINDOW_MS = 60_000L

/** Host probed to confirm the primary upstream. */
internal const val REMOTE_DNS_PROBE_DOMAIN = "www.gstatic.com"

/**
 * In-memory fallback state. Never persisted to AppSettings/Room.
 *
 * L2 additions beyond the brief's field list: [switchInFlight] (a probe/switch
 * is running, so a new signal must not start a duplicate), [switchBackRunning]
 * (the switch-back probe loop is alive), [lastBackupTimeoutAtMs] (last
 * REMOTE_DNS_TIMEOUT observed while on the backup, for the quiet window).
 */
internal object RemoteDnsHealthStore {
    @Volatile var isPrimaryUnhealthy: Boolean = false
    @Volatile var lastSwitchAtMs: Long = 0L
    @Volatile var consecutiveFailures: Int = 0
    @Volatile var consecutivePrimaryRecoveries: Int = 0
    @Volatile var budgetWindowStartMs: Long = 0L
    @Volatile var budgetCount: Int = 0
    @Volatile var quarantinedUntilMs: Long = 0L
    @Volatile var lastProbeAtMs: Long = 0L
    @Volatile var switchInFlight: Boolean = false
    @Volatile var switchBackRunning: Boolean = false
    @Volatile var lastBackupTimeoutAtMs: Long = 0L

    /** Tests only: reset every field to its initial value. */
    fun reset() {
        isPrimaryUnhealthy = false
        lastSwitchAtMs = 0L
        consecutiveFailures = 0
        consecutivePrimaryRecoveries = 0
        budgetWindowStartMs = 0L
        budgetCount = 0
        quarantinedUntilMs = 0L
        lastProbeAtMs = 0L
        switchInFlight = false
        switchBackRunning = false
        lastBackupTimeoutAtMs = 0L
    }
}

/** True for the main remote server tag and the dynamic remote server tags. */
internal fun isRemoteDnsServerTag(tag: String?): Boolean {
    val normalized = tag?.trim().orEmpty()
    return normalized.equals("remote", ignoreCase = true) ||
        normalized.startsWith("dns-remote-", ignoreCase = true)
}

/**
 * Pure switch-to-backup decision. Reuses the node-failover constants verbatim:
 * 3 consecutive failures, the 60s cooldown and the 10-minute / 3-attempt
 * budget. Does NOT reuse FAST_PATH_COOLDOWN_MS (15s), FAILOVER_HYSTERESIS_MS
 * or NodeFailureScorer.
 */
internal fun shouldSwitchToBackup(
    failures: Int,
    nowMs: Long,
    lastSwitchAtMs: Long,
    windowStartMs: Long,
    count: Int
): Boolean {
    return failures >= NodeAutoFailoverPolicy.CONSECUTIVE_FAILURES_TO_MARK_UNAVAILABLE &&
        !NodeAutoFailoverPolicy.isCooldownActive(
            lastSwitchAtMs,
            nowMs,
            NodeAutoFailoverPolicy.AUTO_FAILOVER_COOLDOWN_MS
        ) &&
        !NodeAutoFailoverPolicy.isBudgetExhausted(windowStartMs, count, nowMs)
}

/**
 * Pure switch-back decision (liveness / quarantine / quiet window). The caller
 * (the switch-back loop) additionally checks the cooldown and budget gates
 * before executing. A backup-timeout signal does NOT reset the success streak:
 * the streak measures primary liveness only; the quiet window separately gates
 * on backup stability.
 */
internal fun shouldSwitchBack(
    successes: Int,
    quarantinedUntilMs: Long,
    nowMs: Long,
    lastBackupTimeoutAtMs: Long,
    quietWindowMs: Long = REMOTE_DNS_SWITCH_BACK_QUIET_WINDOW_MS
): Boolean {
    return successes >= PRIMARY_RECOVERIES_TO_SWITCH_BACK &&
        nowMs >= quarantinedUntilMs &&
        (lastBackupTimeoutAtMs <= 0L || nowMs - lastBackupTimeoutAtMs >= quietWindowMs)
}

internal object RemoteDnsHealthMonitor {
    private const val TAG = "RemoteDnsHealthMonitor"

    private val dnsResolver = DnsResolver()

    /**
     * Test seam: when set, probes call this instead of the real [DnsResolver].
     * Tests set it in setUp and clear it in tearDown.
     */
    internal var probeOverride: (suspend (primaryUrl: String) -> Boolean)? = null

    /**
     * Gate for the kernel-log handlers. True when this REMOTE_DNS_TIMEOUT
     * signal should be routed to the monitor instead of the existing
     * same-node recovery / notification fall-through. Also true when a switch
     * is already decided or in flight, so the caller suppresses the duplicate
     * recovery. Placed here (not in NodeAutoFailoverPolicy): it reads the
     * DNS-fallback store and the DNS settings, which are this monitor's domain.
     *
     * The primary's quarantine is deliberately NOT consulted here: it gates
     * switch-back (see [shouldSwitchBack]), not switch-to-backup — a
     * quarantined primary is exactly the upstream we are leaving.
     */
    @Suppress("ReturnCount")
    fun shouldPreferDnsFallback(
        signal: HealthSignal,
        settings: AppSettings,
        nowMs: Long,
        inGracePeriod: Boolean = false,
        hasRecentTraffic: Boolean = true
    ): Boolean {
        if (signal.kind != HealthSignalKind.REMOTE_DNS_TIMEOUT) return false
        if (!isRemoteDnsServerTag(signal.dnsServerTag)) return false
        if (!settings.remoteDnsFallbackEnabled) return false
        if (inGracePeriod) return false
        if (!hasRecentTraffic) return false
        val store = RemoteDnsHealthStore
        // A switch is already decided / in flight: suppress the duplicate recovery.
        if (store.switchInFlight) return true
        // Already on the fallback: the monitor owns DNS recovery now (the
        // switch-back loop keeps probing the primary).
        if (store.isPrimaryUnhealthy) return true
        if (
            NodeAutoFailoverPolicy.isCooldownActive(
                store.lastSwitchAtMs,
                nowMs,
                NodeAutoFailoverPolicy.AUTO_FAILOVER_COOLDOWN_MS
            )
        ) {
            return false
        }
        if (
            NodeAutoFailoverPolicy.isBudgetExhausted(
                store.budgetWindowStartMs,
                store.budgetCount,
                nowMs
            )
        ) {
            return false
        }
        return true
    }

    /**
     * Entry point from the two kernel-log handlers. The handlers must have
     * checked [shouldPreferDnsFallback] first.
     *
     * @param canSwitchNow re-checked just before flipping the store: the
     *   owning service's grace / traffic / running gates, which may have
     *   changed during the probe.
     * @param onSwitchRequested executes the switch: clearDnsFailures(), then
     *   regenerate the running config and restart the core if running. Returns
     *   true when the store flip should stand (executed, or the service is not
     *   running so the flip is just persisted for the next start); false when
     *   the switch could not be executed, in which case the monitor rolls the
     *   store back.
     */
    fun onRemoteDnsTimeout(
        signal: HealthSignal,
        settings: AppSettings,
        scope: CoroutineScope,
        canSwitchNow: () -> Boolean = { true },
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ) {
        val store = RemoteDnsHealthStore
        val nowMs = SystemClock.elapsedRealtime()
        if (store.isPrimaryUnhealthy) {
            // Already on the backup: this signal means the backup is failing
            // too. Record it for the switch-back quiet window; the switch-back
            // loop keeps probing the primary. Do not start another probe.
            // The success streak is NOT reset here (see shouldSwitchBack).
            store.lastBackupTimeoutAtMs = nowMs
            Log.i(
                TAG,
                "Remote DNS timeout on backup upstream dns=${signal.dnsServerTag} " +
                    "failures=${signal.failureCount}; waiting for primary recovery"
            )
            // The service may have restarted while on fallback (the loop died
            // with the old scope): resume probing the primary.
            resumeSwitchBackIfNeeded(settings, scope, canSwitchNow, onSwitchRequested)
            return
        }
        if (store.switchInFlight) return
        store.switchInFlight = true
        val job = scope.launch {
            try {
                handlePrimaryTimeout(settings, scope, canSwitchNow, onSwitchRequested)
            } finally {
                store.switchInFlight = false
            }
        }
        // Also clear on completion: if the scope is already cancelled, the
        // coroutine may never start, and the flag would otherwise wedge the
        // monitor (every later signal would look "already in flight").
        job.invokeOnCompletion { store.switchInFlight = false }
    }

    /**
     * Resumes the switch-back probe loop after a service (re)start while the
     * store still says the primary is unhealthy. No-op unless on fallback and
     * no loop is running. Called from the service start paths and from the
     * on-backup signal branch.
     */
    fun resumeSwitchBackIfNeeded(
        settings: AppSettings,
        scope: CoroutineScope,
        canSwitchNow: () -> Boolean = { true },
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ) {
        val store = RemoteDnsHealthStore
        if (!store.isPrimaryUnhealthy || store.switchBackRunning) return
        startSwitchBackLoop(settings, scope, canSwitchNow, onSwitchRequested)
    }

    internal suspend fun handlePrimaryTimeout(
        settings: AppSettings,
        scope: CoroutineScope,
        canSwitchNow: () -> Boolean,
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ) {
        val store = RemoteDnsHealthStore
        if (probePrimary(primaryProbeUrl(settings))) {
            store.consecutiveFailures = 0
            Log.i(TAG, "Primary remote DNS probe succeeded; staying on primary")
            return
        }
        val nowMs = SystemClock.elapsedRealtime()
        store.consecutiveFailures += 1
        val failures = store.consecutiveFailures
        if (
            !shouldSwitchToBackup(
                failures,
                nowMs,
                store.lastSwitchAtMs,
                store.budgetWindowStartMs,
                store.budgetCount
            )
        ) {
            Log.i(
                TAG,
                "Primary remote DNS probe failed " +
                    "($failures/${NodeAutoFailoverPolicy.CONSECUTIVE_FAILURES_TO_MARK_UNAVAILABLE}); " +
                    "not switching yet"
            )
            return
        }
        if (!canSwitchNow()) {
            Log.i(TAG, "DNS fallback switch deferred by grace/traffic gate ($failures failures counted)")
            return
        }
        if (
            executeSwitch(
                target = DnsUpstream.FALLBACK,
                settings = settings,
                onSwitchRequested = onSwitchRequested
            )
        ) {
            startSwitchBackLoop(settings, scope, canSwitchNow, onSwitchRequested)
        }
    }

    /**
     * Flips the store, then asks the service to execute the switch. Returns
     * true when the flip stands. On false the store is rolled back to its
     * previous values so it cannot diverge from the running config.
     */
    internal suspend fun executeSwitch(
        target: DnsUpstream,
        settings: AppSettings,
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ): Boolean {
        val store = RemoteDnsHealthStore
        val nowMs = SystemClock.elapsedRealtime()
        val previousUnhealthy = store.isPrimaryUnhealthy
        val previousLastSwitchAtMs = store.lastSwitchAtMs
        val previousBudgetWindowStartMs = store.budgetWindowStartMs
        val previousBudgetCount = store.budgetCount
        val previousQuarantinedUntilMs = store.quarantinedUntilMs
        val previousRecoveries = store.consecutivePrimaryRecoveries
        val previousFailures = store.consecutiveFailures

        val budget = NodeAutoFailoverPolicy.registerFailoverAttempt(
            store.budgetWindowStartMs,
            store.budgetCount,
            nowMs
        )
        store.isPrimaryUnhealthy = target == DnsUpstream.FALLBACK
        store.lastSwitchAtMs = nowMs
        store.budgetWindowStartMs = budget.windowStartAtMs
        store.budgetCount = budget.count
        store.consecutiveFailures = 0
        store.consecutivePrimaryRecoveries = 0
        store.quarantinedUntilMs = if (target == DnsUpstream.FALLBACK) {
            NodeAutoFailoverPolicy.createQuarantineRecord("primary", nowMs).expiresAtMs
        } else {
            0L
        }
        val primaryUrl = primaryProbeUrl(settings)
        val fallbackUrl = settings.remoteDnsFallbackUrl.trim()
            .ifBlank { AppSettings.DEFAULT_REMOTE_DNS_FALLBACK }
        if (target == DnsUpstream.FALLBACK) {
            Log.i(TAG, "Remote DNS fallback: primary=$primaryUrl failed, switching to fallback=$fallbackUrl")
        } else {
            Log.i(TAG, "Remote DNS fallback: primary=$primaryUrl recovered, switching back to primary")
        }
        val executed = runCatching { onSwitchRequested(target) }.getOrDefault(false)
        if (!executed) {
            store.isPrimaryUnhealthy = previousUnhealthy
            store.lastSwitchAtMs = previousLastSwitchAtMs
            store.budgetWindowStartMs = previousBudgetWindowStartMs
            store.budgetCount = previousBudgetCount
            store.quarantinedUntilMs = previousQuarantinedUntilMs
            store.consecutivePrimaryRecoveries = previousRecoveries
            store.consecutiveFailures = previousFailures
            Log.w(
                TAG,
                "DNS switch to $target was not executed; rolled back to " +
                    if (previousUnhealthy) "fallback" else "primary"
            )
            return false
        }
        return true
    }

    private fun startSwitchBackLoop(
        settings: AppSettings,
        scope: CoroutineScope,
        canSwitchNow: () -> Boolean,
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ) {
        val store = RemoteDnsHealthStore
        if (store.switchBackRunning) return
        store.switchBackRunning = true
        val job = scope.launch {
            try {
                while (store.isPrimaryUnhealthy) {
                    delay(REMOTE_DNS_SWITCH_BACK_PROBE_INTERVAL_MS)
                    if (!store.isPrimaryUnhealthy) break
                    if (probePrimary(primaryProbeUrl(settings))) {
                        store.consecutivePrimaryRecoveries += 1
                    } else {
                        store.consecutivePrimaryRecoveries = 0
                    }
                    if (trySwitchBack(settings, canSwitchNow, onSwitchRequested)) break
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.w(TAG, "DNS switch-back loop failed", error)
            } finally {
                store.switchBackRunning = false
            }
        }
        // Same never-started guard as switchInFlight above.
        job.invokeOnCompletion { store.switchBackRunning = false }
    }

    /**
     * One switch-back attempt: the pure liveness/quiet/quarantine decision,
     * then the cooldown/budget gates and the service's grace/traffic gate.
     * Returns true only when the switch back actually executed.
     */
    private suspend fun trySwitchBack(
        settings: AppSettings,
        canSwitchNow: () -> Boolean,
        onSwitchRequested: suspend (target: DnsUpstream) -> Boolean
    ): Boolean {
        val store = RemoteDnsHealthStore
        val successes = store.consecutivePrimaryRecoveries
        val nowMs = SystemClock.elapsedRealtime()
        if (
            !shouldSwitchBack(
                successes = successes,
                quarantinedUntilMs = store.quarantinedUntilMs,
                nowMs = nowMs,
                lastBackupTimeoutAtMs = store.lastBackupTimeoutAtMs
            )
        ) {
            Log.i(TAG, "Primary probe successes=$successes; switch-back not ready yet")
            return false
        }
        if (isSwitchBackGated(nowMs)) {
            Log.i(TAG, "Switch-back deferred by cooldown/budget gate (successes=$successes)")
            return false
        }
        if (!canSwitchNow()) {
            Log.i(TAG, "Switch-back deferred by grace/traffic gate (successes=$successes)")
            return false
        }
        val switchedBack = executeSwitch(
            target = DnsUpstream.PRIMARY,
            settings = settings,
            onSwitchRequested = onSwitchRequested
        )
        if (switchedBack) {
            Log.i(TAG, "Remote DNS fallback: primary recovered, switched back to primary")
        }
        return switchedBack
    }

    /** Cooldown (60s since any switch) or failover budget (3 per 10 min) active. */
    private fun isSwitchBackGated(nowMs: Long): Boolean {
        val store = RemoteDnsHealthStore
        return NodeAutoFailoverPolicy.isCooldownActive(
            store.lastSwitchAtMs,
            nowMs,
            NodeAutoFailoverPolicy.AUTO_FAILOVER_COOLDOWN_MS
        ) ||
            NodeAutoFailoverPolicy.isBudgetExhausted(
                store.budgetWindowStartMs,
                store.budgetCount,
                nowMs
            )
    }

    private suspend fun probePrimary(primaryUrl: String): Boolean {
        val store = RemoteDnsHealthStore
        store.lastProbeAtMs = SystemClock.elapsedRealtime()
        probeOverride?.let { override ->
            return override(primaryUrl)
        }
        // DnsResolver has no cache and a 3s connect/read/write timeout; A then
        // AAAA sequentially, worst case ~6s. The upstream is passed explicitly:
        // the default param is DOH_CLOUDFLARE, so probing the backup would
        // require DOH_GOOGLE — here we always probe the primary.
        val result = runCatching {
            dnsResolver.resolve(REMOTE_DNS_PROBE_DOMAIN, dohServer = primaryUrl)
        }.getOrNull()
        val success = result?.isSuccess == true
        Log.i(
            TAG,
            "Primary DNS probe ${if (success) "succeeded" else "failed"} " +
                "url=$primaryUrl ip=${result?.ip} error=${result?.error}"
        )
        return success
    }

    private fun primaryProbeUrl(settings: AppSettings): String {
        return settings.remoteDns.trim().ifBlank { AppSettings.DEFAULT_REMOTE_DNS }
    }
}
