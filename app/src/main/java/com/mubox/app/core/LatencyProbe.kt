package com.mubox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.mubox.app.model.PingResultCode
import com.mubox.app.repository.LogRepository
import com.mubox.app.utils.dns.DnsResolver
import com.mubox.app.utils.DefaultNetworkListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.ConnectException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Latency probes backing the two test methods since v1.0.1.
 *
 * URL_TEST: delegated to the sing-box core itself through the temporary
 * service's Clash API delay endpoint, so the reported number is the core's
 * own urltest result (the same caliber other sing-box clients show).
 * Note: the core refuses http:// probe URLs and falls back to its built-in
 * https://www.gstatic.com/generate_204 default; https URLs are honored.
 *
 * TCP_PING: a TCP connect to the node's server endpoint, dialed on the
 * physical (non-VPN) network so a running tunnel can never capture the
 * probe and distort the number. The host is resolved by racing that
 * network's system DNS against Ali / Cloudflare DoH bound to the same
 * network (see [NodeDnsRace]); resolved addresses race concurrently
 * (IPv4 first); resolution
 * time is not counted, only the connect handshake. Failures keep their
 * cause: [PingResultCode.DNS_FAILED] when the name does not resolve,
 * [PingResultCode.REFUSED] when the endpoint actively refuses, and
 * [PingResultCode.FAILED_TIMEOUT] otherwise.
 */
internal object LatencyProbe {
    private const val TAG = "LatencyProbe"

    // runCatching: JVM unit tests hit the android.util.Log stub.
    private fun logWarn(message: String) {
        runCatching { Log.w(TAG, message) }
    }

    // The core's per-proxy delay endpoint parses timeout as int16; stay below.
    const val MAX_CORE_TIMEOUT_MS = 30_000

    private val CORE_DELAY_REGEX = Regex(""""delay"\s*:\s*(-?\d+)""")

    /** Explicit `delay` field of a Clash API delay response; null when absent/invalid. */
    internal fun parseCoreDelayMs(body: String): Long? =
        CORE_DELAY_REGEX.find(body)?.groupValues?.get(1)?.toLongOrNull()

    private val baseClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(3, TimeUnit.SECONDS)
            .build()
    }

    suspend fun urlTestViaCore(
        clashPort: Int,
        clashSecret: String,
        outboundTag: String,
        targetUrl: String,
        timeoutMs: Int
    ): Long = withContext(Dispatchers.IO) {
        val boundedTimeout = timeoutMs.coerceIn(1, MAX_CORE_TIMEOUT_MS)
        val url = "http://127.0.0.1:$clashPort".toHttpUrl().newBuilder()
            .addPathSegment("proxies")
            .addPathSegment(outboundTag)
            .addPathSegment("delay")
            .addQueryParameter("url", targetUrl)
            .addQueryParameter("timeout", boundedTimeout.toString())
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $clashSecret")
            .get()
            .build()
        val callClient = baseClient.newBuilder()
            .readTimeout(boundedTimeout + 5_000L, TimeUnit.MILLISECONDS)
            .callTimeout(boundedTimeout + 8_000L, TimeUnit.MILLISECONDS)
            .build()
        try {
            callClient.newCall(request).execute().use { response ->
                val body = response.body?.string()
                when {
                    response.isSuccessful -> {
                        // 200 但无合法 delay 是核心/API 协议问题，不是节点超时。
                        // 不用 org.json：JVM 单测里它是 stub（optLong 恒返回 0，
                        // 合法 delay 也会被误判超时）；且 {} 时 optLong 默认 -1
                        // 会落入超时分支。正则只认显式 delay 字段，缺失即 unavailable。
                        val delay = body?.let { parseCoreDelayMs(it) }
                        when {
                            delay == null -> {
                                logWarn(
                                    "Core urltest unavailable for tag=$outboundTag: " +
                                        "http=${response.code} body=${body?.take(120)}"
                                )
                                PingResultCode.UNAVAILABLE
                            }
                            delay in 1..boundedTimeout.toLong() -> delay
                            else -> {
                                logWarn(
                                    "Core urltest timeout for tag=$outboundTag: " +
                                        "delay=$delay timeoutMs=$boundedTimeout"
                                )
                                PingResultCode.FAILED_TIMEOUT
                            }
                        }
                    }
                    // Clash API 对节点 delay 失败（超时/不可达）返回 503：这是节点结果。
                    response.code == 503 -> {
                        logWarn(
                            "Core urltest node-failed for tag=$outboundTag: " +
                                "http=503 body=${body?.take(120)}"
                        )
                        PingResultCode.FAILED_TIMEOUT
                    }
                    // 400/401/404 等是请求/鉴权/tag 不存在等基础设施问题，
                    // 不能写成节点超时，否则可用节点会被误报 timeout。
                    else -> {
                        logWarn(
                            "Core urltest unavailable for tag=$outboundTag: " +
                                "http=${response.code} body=${body?.take(120)}"
                        )
                        PingResultCode.UNAVAILABLE
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SocketTimeoutException) {
            // 本地 API 读超时：已超出节点 timeout+5s，按节点超时计并留分类日志。
            logWarn("Core urltest api-timeout for tag=$outboundTag: ${e.message}")
            PingResultCode.FAILED_TIMEOUT
        } catch (e: IOException) {
            // 连不上本地 Clash API（核心未起/端口未就绪）是基础设施失败，不是节点超时。
            logWarn(
                "Core urltest api-unreachable for tag=$outboundTag: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            PingResultCode.UNAVAILABLE
        } catch (e: Exception) {
            logWarn(
                "Core urltest unavailable for tag=$outboundTag: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
            PingResultCode.UNAVAILABLE
        }
    }

    // Node-domain resolution state shared across batch tests: cache +
    // same-domain single-flight + per-DoH-source circuit breaker.
    private val nodeDnsCache = NodeDnsCache()
    private val nodeDnsBreaker = NodeDnsCircuitBreaker()
    private val nodeDnsResolver by lazy { DnsResolver() }
    private val nodeDnsLogAtMs = ConcurrentHashMap<String, Long>()

    suspend fun tcpPing(context: Context, server: String?, serverPort: Int?, timeoutMs: Int): Long =
        withContext(Dispatchers.IO) {
            val host = server?.trim().orEmpty()
            val port = serverPort ?: -1
            if (host.isEmpty() || port !in 1..65535) return@withContext PingResultCode.UNAVAILABLE
            val boundedTimeout = timeoutMs.coerceIn(1, MAX_CORE_TIMEOUT_MS)

            // Dial on the physical network: a socket bound to it bypasses the
            // app's own TUN entirely, so testing while connected measures the
            // real direct handshake instead of a trip through the tunnel.
            val connectivityManager =
                context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = connectivityManager?.let {
                DefaultNetworkListener.selectBestPhysicalNetwork(it)
            }
            // Fault-localization label for the [NodeDns] log line:
            // transport type of the physical network actually dialed
            // (wifi/cellular/ethernet/vpn/unknown), nothing more.
            val networkLabel = physicalNetworkTransportLabel(context, network)

            val first = tcpPingOnce(host, port, boundedTimeout, network, networkLabel, bypassDnsCache = false, retry = false)
            if (first > 0 || first == PingResultCode.REFUSED) return@withContext first
            // One retry for DNS failure / connect timeout, bypassing the
            // resolution cache: a polluted or stale first answer (the
            // 2026-12-25 解析失败 batch) gets a fresh multi-source race,
            // matching the Windows two-pass caliber. REFUSED is an active
            // answer from the endpoint and is not retried.
            tcpPingOnce(host, port, boundedTimeout, network, networkLabel, bypassDnsCache = true, retry = true)
        }

    private suspend fun tcpPingOnce(
        host: String,
        port: Int,
        timeoutMs: Int,
        network: Network?,
        networkLabel: String,
        bypassDnsCache: Boolean,
        retry: Boolean
    ): Long {
        val outcome = resolveNodeHost(host, network, networkLabel, bypassDnsCache, retry)
        if (!outcome.isSuccess) return PingResultCode.DNS_FAILED

        // IPv4 first, matching the core's prefer_ipv4 caliber. Addresses
        // race concurrently, each with the full timeout: previously they
        // shared one serial budget, so a dead first address consumed the
        // whole budget and a working later address never got tried.
        val addresses = outcome.addresses
            .mapNotNull { runCatching { InetAddress.getByName(it) }.getOrNull() }
            .sortedBy { if (it is Inet4Address) 0 else 1 }
        if (addresses.isEmpty()) return PingResultCode.DNS_FAILED
        return raceTcpConnect(addresses, port, timeoutMs) { socket ->
            if (network != null) {
                runCatching { network.bindSocket(socket) }
            }
        }
    }

    /**
     * Resolve a node server host by racing physical-network system DNS
     * against Ali / Cloudflare DoH bound to the same physical network,
     * so queries never enter the TUN or resolve through the exit. First
     * valid answer wins inside [NODE_DNS_RACE_TIMEOUT_MS]; results are
     * cached (positive 5 min, negative 30 s) with same-domain
     * single-flight, and a dead DoH leg trips its circuit breaker
     * instead of taxing every node in the batch.
     */
    private suspend fun resolveNodeHost(
        host: String,
        network: Network?,
        networkLabel: String,
        bypassCache: Boolean,
        retry: Boolean
    ): NodeDnsOutcome {
        if (DnsResolver.isIpAddress(host)) {
            return NodeDnsOutcome(listOf(host), "direct", emptyList())
        }
        val startedAtMs = System.currentTimeMillis()
        val outcome = nodeDnsCache.getOrResolve(
            key = "$host|${network?.networkHandle ?: 0L}",
            bypassCache = bypassCache
        ) {
            raceNodeDns(
                sources = listOf(
                    NODE_DNS_SOURCE_SYSTEM to {
                        val addresses = if (network != null) {
                            network.getAllByName(host)
                        } else {
                            InetAddress.getAllByName(host)
                        }
                        val ips = addresses.mapNotNull { it.hostAddress }
                        if (ips.isEmpty()) {
                            NodeDnsAttempt(NODE_DNS_SOURCE_SYSTEM, errorClass = "EmptyAnswer")
                        } else {
                            NodeDnsAttempt(NODE_DNS_SOURCE_SYSTEM, ips)
                        }
                    },
                    NODE_DNS_SOURCE_ALI to {
                        dohAttempt(host, DnsResolver.DOH_ALIDNS, network, NODE_DNS_SOURCE_ALI)
                    },
                    NODE_DNS_SOURCE_CLOUDFLARE to {
                        dohAttempt(
                            host,
                            DnsResolver.DOH_CLOUDFLARE,
                            network,
                            NODE_DNS_SOURCE_CLOUDFLARE
                        )
                    }
                ),
                breaker = nodeDnsBreaker
            )
        }
        logNodeDns(host, outcome, networkLabel, retry, System.currentTimeMillis() - startedAtMs)
        return outcome
    }

    private suspend fun dohAttempt(
        host: String,
        dohServer: String,
        network: Network?,
        source: String
    ): NodeDnsAttempt {
        val result = nodeDnsResolver.resolveViaDoH(host, dohServer, network, source)
        val ip = result.ip
        return if (result.isSuccess && ip != null) {
            NodeDnsAttempt(source, listOf(ip))
        } else {
            NodeDnsAttempt(source, errorClass = dnsErrorClass(result.error))
        }
    }

    /** Error class only; raw messages never reach the log line. */
    private fun dnsErrorClass(error: String?): String = when {
        error == null -> "failed"
        error.contains("No A/AAAA") -> "NoRecord"
        error.startsWith("HTTP ") -> error.replace(" ", "_")
        error.contains("timeout", ignoreCase = true) -> "Timeout"
        error.contains("Unable to resolve host") -> "UnknownHost"
        else -> error.take(40).replace(Regex("[^A-Za-z0-9_.-]"), "_")
    }

    /**
     * Searchable evidence line: every resolution failure, plus successes
     * a DoH leg rescued (source != system) or a retry recovered. Plain
     * system-DNS successes stay silent so a 65-node batch does not flood
     * the retained log; identical lines dedupe for 60 s. Host is the
     * node server domain only — no credentials or UUIDs.
     */
    private fun logNodeDns(host: String, outcome: NodeDnsOutcome, networkLabel: String, retry: Boolean, elapsedMs: Long) {
        val noteworthy = !outcome.isSuccess || retry ||
            (outcome.source != null && outcome.source != NODE_DNS_SOURCE_SYSTEM)
        if (!noteworthy) return
        val result = if (outcome.isSuccess) "ok" else "dns_failed"
        val dedupeKey = "$host|$result|${outcome.source}|$networkLabel|$retry"
        val nowMs = System.currentTimeMillis()
        val lastAtMs = nodeDnsLogAtMs[dedupeKey] ?: 0L
        if (nowMs - lastAtMs < 60_000L) return
        nodeDnsLogAtMs[dedupeKey] = nowMs
        if (nodeDnsLogAtMs.size > 512) nodeDnsLogAtMs.clear()
        runCatching {
            LogRepository.getInstance().addAlwaysLog(
                "INFO [NodeDns] host=$host result=$result source=${outcome.source ?: "none"} " +
                    "attempts=${outcome.attemptsSummary()} network=$networkLabel retry=$retry " +
                    "cache=${outcome.fromCache} ms=$elapsedMs"
            )
        }
    }

    /** Cap on concurrently raced addresses; DNS answers beyond this are ignored. */
    internal const val MAX_RACED_ADDRESSES = 8

    /**
     * Race TCP connects to [addresses]: first success wins and the losing
     * sockets are closed (closing is what unblocks their blocking connect).
     * Every attempt gets the full [timeoutMs]; worst case stays [timeoutMs].
     * All-refused maps to [PingResultCode.REFUSED], anything else to
     * [PingResultCode.FAILED_TIMEOUT] (previous classification precedence).
     */
    internal suspend fun raceTcpConnect(
        addresses: List<InetAddress>,
        port: Int,
        timeoutMs: Int,
        bindSocket: (Socket) -> Unit = {}
    ): Long = coroutineScope {
        val targets = addresses.take(MAX_RACED_ADDRESSES)
        if (targets.isEmpty()) return@coroutineScope PingResultCode.DNS_FAILED
        val winner = CompletableDeferred<Long>()
        val sockets = ConcurrentLinkedQueue<Socket>()
        val sawRefusal = AtomicBoolean(false)
        val remaining = AtomicInteger(targets.size)
        val jobs = targets.map { address ->
            async(Dispatchers.IO) {
                val socket = Socket()
                sockets.add(socket)
                try {
                    bindSocket(socket)
                    val started = System.nanoTime()
                    socket.connect(InetSocketAddress(address, port), timeoutMs)
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    if (elapsedMs in 0..timeoutMs.toLong()) {
                        winner.complete(elapsedMs.coerceAtLeast(1L))
                    }
                } catch (e: ConnectException) {
                    // A loser socket closed after a winner also lands here or
                    // in the generic branch; only pre-winner refusals count.
                    if (!winner.isCompleted) {
                        sawRefusal.set(true)
                        logWarn("TCPing refused via $address:$port: ${e.message}")
                    }
                } catch (e: SocketTimeoutException) {
                    if (!winner.isCompleted) {
                        logWarn("TCPing timeout via $address:$port")
                    }
                } catch (e: Exception) {
                    if (!winner.isCompleted) {
                        logWarn(
                            "TCPing failed via $address:$port: " +
                                "${e.javaClass.simpleName}: ${e.message}"
                        )
                    }
                } finally {
                    runCatching { socket.close() }
                    if (remaining.decrementAndGet() == 0 && !winner.isCompleted) {
                        winner.complete(
                            if (sawRefusal.get()) {
                                PingResultCode.REFUSED
                            } else {
                                PingResultCode.FAILED_TIMEOUT
                            }
                        )
                    }
                }
            }
        }
        try {
            winner.await()
        } finally {
            // Unblock and reap losers; also runs on caller cancellation.
            sockets.forEach { runCatching { it.close() } }
            jobs.forEach { it.cancel() }
        }
    }
}
