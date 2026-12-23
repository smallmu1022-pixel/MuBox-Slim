package com.mubox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.mubox.app.model.PingResultCode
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
 * probe and distort the number. The host is resolved on that same network
 * and resolved addresses race concurrently (IPv4 first); resolution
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

            val addresses = try {
                val resolved = if (network != null) {
                    network.getAllByName(host)
                } else {
                    InetAddress.getAllByName(host)
                }
                resolved?.toList().orEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logWarn("TCPing resolution failed for $host: ${e.message}")
                return@withContext PingResultCode.DNS_FAILED
            }
            if (addresses.isEmpty()) return@withContext PingResultCode.DNS_FAILED

            // IPv4 first, matching the core's prefer_ipv4 caliber. Addresses
            // race concurrently, each with the full timeout: previously they
            // shared one serial budget, so a dead first address consumed the
            // whole budget and a working later address never got tried.
            val ordered = addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
            raceTcpConnect(ordered, port, boundedTimeout) { socket ->
                if (network != null) {
                    runCatching { network.bindSocket(socket) }
                }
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
