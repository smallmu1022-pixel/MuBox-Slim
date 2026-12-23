package com.mubox.app.service

import java.util.ArrayDeque

internal enum class HealthSignalKind {
    REMOTE_DNS_TIMEOUT,
    ACTIVE_PROBE_FAILED,
    RESOURCE_EXHAUSTED
}

/**
 * 传输失败归一化类型：只保留类别进信号/日志，绝不带原始行，
 * 避免域名/IP 随 always log 泄漏。
 */
internal enum class TransportErrorKind(val logName: String) {
    TIMEOUT("timeout"),
    REFUSED("refused"),
    RESET("reset"),
    UNREACHABLE("unreachable"),
    OTHER("other")
}

internal data class HealthSignal(
    val kind: HealthSignalKind,
    val dnsServerTag: String? = null,
    val outboundTag: String? = null,
    val domains: Set<String> = emptySet(),
    val failureCount: Int = 0,
    val firstAtMs: Long,
    val lastAtMs: Long,
    // 末尾追加带默认值，不影响既有位置参数构造。
    val errorKinds: Set<TransportErrorKind> = emptySet()
)

internal class HealthSignalAggregator(
    private val dnsWindowMs: Long = 7_000L,
    private val minDnsFailures: Int = 3,
    private val minDnsQueryIds: Int = 2,
    private val dnsRouteBindingTtlMs: Long = 60_000L,
    private val transportWindowMs: Long = 7_000L,
    private val minTransportFailures: Int = 3
) {
    private data class DnsRouteBinding(
        val dnsServerTag: String,
        val atMs: Long
    )

    private data class DnsFailure(
        val queryId: String,
        val domain: String,
        val dnsServerTag: String,
        val atMs: Long
    )

    private data class TransportFailure(
        var outboundTag: String?,
        val bucketKey: String?,
        val connectionId: String?,
        var errorKinds: Set<TransportErrorKind>,
        val atMs: Long
    )

    private val queryDnsServer = mutableMapOf<String, DnsRouteBinding>()
    private val dnsFailures = ArrayDeque<DnsFailure>()
    private val transportFailures = ArrayDeque<TransportFailure>()
    // live 验收独立计数：不被 emit 信号时的 removeAll 消费
    private val observedDnsFailureAtMs = ArrayDeque<Long>()

    @Synchronized
    @Suppress("ReturnCount")
    fun observeKernelLog(line: String, nowMs: Long): HealthSignal? {
        val normalizedLine = stripAnsi(line)
        if (normalizedLine.contains("too many open files", ignoreCase = true)) {
            return HealthSignal(
                kind = HealthSignalKind.RESOURCE_EXHAUSTED,
                failureCount = 1,
                firstAtMs = nowMs,
                lastAtMs = nowMs
            )
        }
        trimRouteBindings(nowMs)
        observeDnsRoute(normalizedLine, nowMs)
        parseDnsFailure(normalizedLine, nowMs)?.let { failure ->
            dnsFailures.addLast(failure)
            observedDnsFailureAtMs.addLast(nowMs)
            trimFailures(nowMs)
            trimObservedFailures(nowMs)
            resolveDnsSignal(nowMs)?.let { return it }
        }

        val errorKind = classifyTransportError(normalizedLine) ?: return null
        val outboundTag = OUTBOUND_TAG_REGEX.find(normalizedLine)?.groupValues?.getOrNull(1)
        val bucketKey = outboundTag?.let { transportBucketKey(it) }
        val connectionId = QUERY_ID_REGEX.find(normalizedLine)?.groupValues?.getOrNull(1)
        trimTransportFailures(nowMs)
        // 同一连接同一故障常打两行（出口 tag + detour-auto-<出口>
        // 组 tag）：同 bucket 同 connection id 只计一次，否则一次
        // 故障被双计、且两桶各凑不满阈值。去重时把 tag 升级为组
        // tag（信号要能触发 detour 前置切换）并合并 errorKind。
        val duplicate = if (connectionId == null) {
            null
        } else {
            transportFailures.firstOrNull {
                it.connectionId == connectionId && it.bucketKey == bucketKey
            }
        }
        if (duplicate != null) {
            if (outboundTag != null && isDetourAutoGroupTag(outboundTag) &&
                duplicate.outboundTag?.let { isDetourAutoGroupTag(it) } != true
            ) {
                duplicate.outboundTag = outboundTag
            }
            duplicate.errorKinds = duplicate.errorKinds + errorKind
            return resolveTransportSignal(nowMs)
        }
        transportFailures.addLast(
            TransportFailure(
                outboundTag = outboundTag,
                bucketKey = bucketKey,
                connectionId = connectionId,
                errorKinds = setOf(errorKind),
                atMs = nowMs
            )
        )
        return resolveTransportSignal(nowMs)
    }

    /** live 验收观察窗：统计最近远程 DNS 超时次数，不消费失败队列。 */
    @Synchronized
    fun recentRemoteDnsFailureCount(nowMs: Long, windowMs: Long = dnsWindowMs): Int {
        trimObservedFailures(nowMs, windowMs)
        return observedDnsFailureAtMs.size
    }

    /** 切换后开始 live 观察前清空，避免把旧超时算到新节点头上。 */
    @Synchronized
    fun clearDnsFailures() {
        dnsFailures.clear()
        observedDnsFailureAtMs.clear()
        transportFailures.clear()
    }

    private fun trimObservedFailures(nowMs: Long, windowMs: Long = dnsWindowMs) {
        while (observedDnsFailureAtMs.isNotEmpty() && nowMs - observedDnsFailureAtMs.first > windowMs) {
            observedDnsFailureAtMs.removeFirst()
        }
    }

    private fun observeDnsRoute(line: String, nowMs: Long) {
        val queryId = QUERY_ID_REGEX.find(line)?.groupValues?.getOrNull(1) ?: return
        val dnsTag = DNS_ROUTE_REGEX.find(line)?.groupValues?.getOrNull(1) ?: return
        queryDnsServer[queryId] = DnsRouteBinding(dnsServerTag = dnsTag, atMs = nowMs)
    }

    private fun parseDnsFailure(line: String, nowMs: Long): DnsFailure? {
        val match = DNS_TIMEOUT_REGEX.find(line) ?: return null
        val queryId = QUERY_ID_REGEX.find(line)?.groupValues?.getOrNull(1) ?: return null
        val dnsTag = queryDnsServer[queryId]?.dnsServerTag ?: return null
        val domain = match.groupValues[1].trimEnd('.')
        return DnsFailure(
            queryId = queryId,
            domain = domain,
            dnsServerTag = dnsTag,
            atMs = nowMs
        )
    }

    private fun trimFailures(nowMs: Long) {
        while (dnsFailures.isNotEmpty() && nowMs - dnsFailures.first.atMs > dnsWindowMs) {
            dnsFailures.removeFirst()
        }
    }

    private fun trimTransportFailures(nowMs: Long) {
        while (transportFailures.isNotEmpty() && nowMs - transportFailures.first.atMs > transportWindowMs) {
            transportFailures.removeFirst()
        }
    }

    private fun trimRouteBindings(nowMs: Long) {
        queryDnsServer.entries.removeAll { (_, binding) -> nowMs - binding.atMs > dnsRouteBindingTtlMs }
    }

    private fun resolveDnsSignal(nowMs: Long): HealthSignal? {
        val group = dnsFailures
            .groupBy { it.dnsServerTag }
            .values
            .firstOrNull { failures ->
                failures.size >= minDnsFailures &&
                    failures.map { it.queryId }.distinct().size >= minDnsQueryIds
            }
            ?: return null

        dnsFailures.removeAll(group.toSet())
        return HealthSignal(
            kind = HealthSignalKind.REMOTE_DNS_TIMEOUT,
            dnsServerTag = group.first().dnsServerTag,
            domains = group.map { it.domain }.toSet(),
            failureCount = group.size,
            firstAtMs = group.minOf { it.atMs },
            lastAtMs = nowMs
        )
    }

    private fun resolveTransportSignal(nowMs: Long): HealthSignal? {
        // 出口 tag 与 detour-auto-<出口> 组 tag 是同一故障的两面，
        // 按 bucketKey 合并计数；信号 outboundTag 优先组 tag，
        // 下游 resolveDetourSwitchPlan 才能给出前置切换计划。
        val group = transportFailures
            .filter { !it.bucketKey.isNullOrBlank() }
            .groupBy { it.bucketKey }
            .values
            .firstOrNull { it.size >= minTransportFailures }
            ?: return null
        transportFailures.removeAll(group.toSet())
        val signalTag = group.firstOrNull {
            it.outboundTag?.let { tag -> isDetourAutoGroupTag(tag) } == true
        }?.outboundTag ?: group.first().outboundTag
        return HealthSignal(
            kind = HealthSignalKind.ACTIVE_PROBE_FAILED,
            outboundTag = signalTag,
            errorKinds = group.flatMap { it.errorKinds }.toSet(),
            failureCount = group.size,
            firstAtMs = group.minOf { it.atMs },
            lastAtMs = nowMs
        )
    }

    /** 传输失败行 -> 归一化 errorKind；非传输失败行返回 null。 */
    private fun classifyTransportError(line: String): TransportErrorKind? {
        if (line.contains("dns:", ignoreCase = true)) return null
        if (!line.contains("ERROR")) return null
        val matched = TRANSPORT_FAILURE_REGEX.find(line)?.value?.lowercase() ?: return null
        return when {
            "timeout" in matched || "deadline" in matched -> TransportErrorKind.TIMEOUT
            "refused" in matched -> TransportErrorKind.REFUSED
            "unreachable" in matched || "no route" in matched -> TransportErrorKind.UNREACHABLE
            "reset" in matched || "broken pipe" in matched || "closed" in matched ->
                TransportErrorKind.RESET
            else -> TransportErrorKind.OTHER
        }
    }

    private fun stripAnsi(line: String): String {
        return ANSI_ESCAPE_REGEX.replace(line, "")
    }

    companion object {
        private val ANSI_ESCAPE_REGEX = Regex("\u001B\\[[;?0-9]*[ -/]*[@-~]")
        private val QUERY_ID_REGEX = Regex("""\[(\d+)\s+[^\]]+]""")
        private val DNS_ROUTE_REGEX = Regex("""route\((dns-remote-[^)]+)\)""")
        private val DNS_TIMEOUT_REGEX = Regex(
            """dns:\s+exchange failed for\s+(.+?)\.\s+IN\s+(?:A|AAAA|HTTPS):\s+context deadline exceeded""",
            RegexOption.IGNORE_CASE
        )
        private val TRANSPORT_FAILURE_REGEX = Regex(
            """(?i)(?:i/o timeout|context deadline exceeded|network is unreachable|no route to host|""" +
                """connection reset by peer|connection refused|broken pipe|use of closed network connection)"""
        )
        private val OUTBOUND_TAG_REGEX = Regex("""outbound/[^\[]+\[([^]]+)]""", RegexOption.IGNORE_CASE)

        private const val DETOUR_AUTO_GROUP_PREFIX = "detour-auto-"

        internal fun isDetourAutoGroupTag(tag: String): Boolean =
            tag.startsWith(DETOUR_AUTO_GROUP_PREFIX) &&
                tag.length > DETOUR_AUTO_GROUP_PREFIX.length

        /**
         * 计数 bucket：detour-auto-<出口> 归到 <出口>，与出口自身
         * 失败合并。带碰撞后缀（detour-auto-<出口>-2）归到
         * <出口>-2 不合并，宁可不合并也不误并。
         */
        internal fun transportBucketKey(outboundTag: String): String =
            if (isDetourAutoGroupTag(outboundTag)) {
                outboundTag.removePrefix(DETOUR_AUTO_GROUP_PREFIX)
            } else {
                outboundTag
            }

        /** error= 字段格式：按枚举序逗号连接，空集为 none。 */
        internal fun formatErrorKinds(errorKinds: Set<TransportErrorKind>): String =
            errorKinds.sortedBy { it.ordinal }
                .joinToString(separator = ",") { it.logName }
                .ifBlank { "none" }

        fun buildSummary(signal: HealthSignal): String {
            val domains = signal.domains.joinToString(separator = ",").ifBlank { "(none)" }
            val dns = signal.dnsServerTag ?: "(unknown)"
            val windowMs = (signal.lastAtMs - signal.firstAtMs).coerceAtLeast(0L)
            return when (signal.kind) {
                HealthSignalKind.REMOTE_DNS_TIMEOUT ->
                    "WARN: Remote DNS timeout detected domains=$domains dns=$dns " +
                        "dns_channel=remote diagnosis=remote_dns_timeout " +
                        "failures=${signal.failureCount} window=${windowMs}ms"
                HealthSignalKind.ACTIVE_PROBE_FAILED ->
                    "WARN: Active transport failures detected " +
                        "outbound=${signal.outboundTag ?: "(unknown)"} " +
                        "error=${formatErrorKinds(signal.errorKinds)} " +
                        "diagnosis=active_probe_failed failures=${signal.failureCount} " +
                        "window=${windowMs}ms"
                HealthSignalKind.RESOURCE_EXHAUSTED ->
                    "ERROR: Process resource exhausted diagnosis=too_many_open_files"
            }
        }
    }
}
