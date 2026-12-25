package com.mubox.app.utils.dns

import android.net.Network
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.selects.select
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.Proxy
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit

data class DnsResolveResult(
    val ip: String?,
    val source: String,
    val error: String? = null
) {
    val isSuccess: Boolean get() = ip != null && error == null
}

class DnsResolver(
    private val client: OkHttpClient = createDefaultClient()
) {
    companion object {
        private const val TAG = "DnsResolver"

        const val DOH_CLOUDFLARE = "https://1.1.1.1/dns-query"
        const val DOH_GOOGLE = "https://8.8.8.8/dns-query"
        const val DOH_ALIDNS = "https://223.5.5.5/dns-query"

        internal const val DNS_TYPE_A = 1
        internal const val DNS_TYPE_AAAA = 28

        private val IPV4_REGEX = Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")
        private val IPV6_REGEX = Regex("^[0-9a-fA-F:]+$")

        private fun createDefaultClient(): OkHttpClient {
            return OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(3, TimeUnit.SECONDS)
                .build()
        }

        /**
         */
        fun isIpAddress(host: String): Boolean {
            return IPV4_REGEX.matches(host) || (host.contains(":") && IPV6_REGEX.matches(host))
        }
    }

    /**
     *
     */
    /**
     */
    internal suspend fun resolveViaSystem(
        domain: String,
        network: Network? = null
    ): DnsResolveResult = withContext(Dispatchers.IO) {
        if (isIpAddress(domain)) {
            return@withContext DnsResolveResult(domain, "direct")
        }

        try {
            // Bound to the physical network when given: resolving on the
            // default route while the TUN is up sends the query into the
            // tunnel, where the exit's DNS may not answer airport domains.
            val addresses = if (network != null) {
                network.getAllByName(domain)
            } else {
                InetAddress.getAllByName(domain)
            }
            val ip = addresses
                .sortedBy { if (it is Inet4Address) 0 else 1 }
                .firstOrNull()?.hostAddress
            if (ip != null) {
                Log.d(TAG, "System resolved $domain -> $ip")
                DnsResolveResult(ip, "system")
            } else {
                DnsResolveResult(null, "system", "No address found")
            }
        } catch (e: Exception) {
            Log.w(TAG, "System resolve failed for $domain: ${e.message}")
            DnsResolveResult(null, "system", e.message)
        }
    }

    /**
     */
    @Suppress("CognitiveComplexMethod")
    private suspend fun resolveViaDoHAsync(
        domain: String,
        dohServer: String,
        queryType: Int = DNS_TYPE_A,
        network: Network? = null,
        sourceLabel: String = "doh"
    ): DnsResolveResult = suspendCancellableCoroutine { cont ->
        val query = buildDnsQuery(domain, queryType)

        val request = Request.Builder()
            .url(dohServer)
            .header("Accept", "application/dns-message")
            .header("Content-Type", "application/dns-message")
            .post(query.toRequestBody("application/dns-message".toMediaType()))
            .build()

        // Physical-network socket factory + NO_PROXY: the DoH query must
        // bypass the TUN/proxy, otherwise airport domains get resolved
        // through the exit (or not at all) during latency tests.
        val callClient = if (network != null) {
            client.newBuilder()
                .proxy(Proxy.NO_PROXY)
                .socketFactory(network.socketFactory)
                .build()
        } else {
            client
        }
        val call = callClient.newCall(request)

        cont.invokeOnCancellation {
            call.cancel()
        }

        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (cont.isActive) {
                    Log.w(TAG, "DoH resolve failed for $domain: ${e.message}")
                    cont.resume(DnsResolveResult(null, sourceLabel, e.message))
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                if (!cont.isActive) {
                    response.close()
                    return
                }

                response.use { resp ->
                    if (!resp.isSuccessful) {
                        cont.resume(DnsResolveResult(null, sourceLabel, "HTTP ${resp.code}"))
                        return
                    }

                    val body = resp.body?.bytes()
                    if (body == null) {
                        cont.resume(DnsResolveResult(null, sourceLabel, "Empty response"))
                        return
                    }

                    val ip = try {
                        parseDnsResponse(body)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to parse DoH response for $domain: ${e.message}")
                        cont.resume(DnsResolveResult(null, sourceLabel, e.message))
                        return
                    }
                    if (ip != null) {
                        Log.d(TAG, "DoH resolved $domain -> $ip")
                        cont.resume(DnsResolveResult(ip, sourceLabel))
                    } else {
                        cont.resume(DnsResolveResult(null, sourceLabel, "No A/AAAA record found"))
                    }
                }
            }
        })
    }

    /**
     */
    @Suppress("CognitiveComplexMethod")
    suspend fun resolve(
        domain: String,
        dohServer: String? = DOH_CLOUDFLARE
    ): DnsResolveResult = withContext(Dispatchers.IO) {
        if (isIpAddress(domain)) {
            return@withContext DnsResolveResult(domain, "direct")
        }

        if (dohServer != null) {
            val dohResultA = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_A)
            if (dohResultA.isSuccess) return@withContext dohResultA
            val dohResultAAAA = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_AAAA)
            if (dohResultAAAA.isSuccess) return@withContext dohResultAAAA
            Log.w(TAG, "DoH failed for $domain")
            return@withContext dohResultA
        }

        resolveViaSystem(domain)
    }

    /**
     * Single DoH server, A first then AAAA, optionally bound to the
     * physical [network]. Used by the latency-test race in LatencyProbe,
     * which owns caching / single-flight / circuit breaking itself.
     */
    internal suspend fun resolveViaDoH(
        domain: String,
        dohServer: String,
        network: Network? = null,
        sourceLabel: String = "doh"
    ): DnsResolveResult {
        if (isIpAddress(domain)) return DnsResolveResult(domain, "direct")
        val a = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_A, network, sourceLabel)
        if (a.isSuccess) return a
        val aaaa = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_AAAA, network, sourceLabel)
        return if (aaaa.isSuccess) aaaa else a
    }

    /**
     * 并行竞速解析：系统 DNS + 阿里 DoH + Cloudflare DoH 同时尝试，
     * 先成功者胜，其余取消；总上限 [timeoutMs]（默认 2.5s），避免
     * 单一解析器（如后台唤醒时直连阿里 DoH 超时 5-10s）卡住前置
     * 建连。全部失败返回最后一个失败结果，不抛异常。
     */
    suspend fun resolveRace(
        domain: String,
        timeoutMs: Long = 2_500L,
        network: Network? = null
    ): DnsResolveResult = withContext(Dispatchers.IO) {
        if (isIpAddress(domain)) {
            return@withContext DnsResolveResult(domain, "direct")
        }
        val attempts = listOf(
            async { resolveViaSystem(domain, network) },
            async { resolveViaDoHAsync(domain, DOH_ALIDNS, DNS_TYPE_A, network, "ali_doh") },
            async { resolveViaDoHAsync(domain, DOH_CLOUDFLARE, DNS_TYPE_A, network, "cloudflare_doh") }
        )
        try {
            val winner = withTimeoutOrNull(timeoutMs) {
                var remaining = attempts.toMutableList()
                var lastFailure: DnsResolveResult? = null
                while (remaining.isNotEmpty()) {
                    val (done, result) = select<Pair<kotlinx.coroutines.Deferred<DnsResolveResult>, DnsResolveResult>> {
                        remaining.forEach { deferred ->
                            deferred.onAwait { deferred to it }
                        }
                    }
                    remaining.remove(done)
                    if (result.isSuccess) return@withTimeoutOrNull result
                    lastFailure = result
                }
                lastFailure
            }
            winner ?: DnsResolveResult(null, "race", "timeout ${timeoutMs}ms")
        } finally {
            attempts.forEach { it.cancel() }
        }
    }

    /**
     */
    suspend fun resolveBatch(
        domains: List<String>,
        dohServer: String? = DOH_CLOUDFLARE,
        concurrency: Int = 8
    ): Map<String, DnsResolveResult> = withContext(Dispatchers.IO) {
        val uniqueDomains = domains.filter { !isIpAddress(it) }.distinct()
        if (uniqueDomains.isEmpty()) {
            return@withContext emptyMap()
        }

        Log.d(TAG, "Batch resolving ${uniqueDomains.size} domains...")

        val semaphore = Semaphore(concurrency)
        val results = uniqueDomains.map { domain ->
            async {
                semaphore.withPermit {
                    domain to resolveRace(domain)
                }
            }
        }.awaitAll()

        val resultMap = results.toMap()
        val successCount = resultMap.values.count { result -> result.isSuccess }
        Log.d(TAG, "Batch resolved: $successCount/${uniqueDomains.size} succeeded")

        resultMap
    }

    internal fun parseDnsResponseForTest(data: ByteArray): String? {
        return parseDnsResponse(data)
    }

    /**
     */
    private fun buildDnsQuery(domain: String, queryType: Int = DNS_TYPE_A): ByteArray {
        val buffer = ByteBuffer.allocate(512)

        // Transaction ID (random)
        buffer.putShort((System.currentTimeMillis() and 0xFFFF).toShort())

        // Flags: standard query, recursion desired
        buffer.putShort(0x0100.toShort())

        // Questions: 1, Answers: 0, Authority: 0, Additional: 0
        buffer.putShort(1)
        buffer.putShort(0)
        buffer.putShort(0)
        buffer.putShort(0)

        // Question section
        val labels = domain.split(".")
        for (label in labels) {
            buffer.put(label.length.toByte())
            buffer.put(label.toByteArray(Charsets.US_ASCII))
        }
        buffer.put(0) // End of name

        // Type: A (1) or AAAA (28)
        buffer.putShort(queryType.toShort())
        // Class: IN (1)
        buffer.putShort(1)

        val result = ByteArray(buffer.position())
        buffer.flip()
        buffer.get(result)
        return result
    }

    /**
     */
    private fun parseDnsResponse(data: ByteArray): String? {
        if (data.size < 12) return null

        val buffer = ByteBuffer.wrap(data)

        // Skip header (12 bytes)
        buffer.position(12)

        // Skip question section
        skipName(buffer)
        buffer.position(buffer.position() + 4) // Type + Class

        // Read answer count from header
        val answerCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)

        // Parse answers
        repeat(answerCount) {
            if (buffer.remaining() >= 12) {
                skipName(buffer)

                val type = buffer.short.toInt() and 0xFFFF
                buffer.short // Class
                buffer.int // TTL
                val rdLength = buffer.short.toInt() and 0xFFFF
                val ip = parseAnswerAddress(buffer, type, rdLength)
                if (ip != null) return ip
            }
        }

        return null
    }

    private fun parseAnswerAddress(buffer: ByteBuffer, type: Int, rdLength: Int): String? {
        return if (type == 1 && rdLength == 4) {
            val ip = ByteArray(4)
            buffer.get(ip)
            "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}." +
                "${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
        } else if (type == 28 && rdLength == 16) {
            val ip = ByteArray(16)
            buffer.get(ip)
            Inet6Address.getByAddress(ip).hostAddress
        } else {
            buffer.position(buffer.position() + rdLength)
            null
        }
    }

    /**
     */
    @Suppress("LoopWithTooManyJumpStatements")
    private fun skipName(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            val len = buffer.get().toInt() and 0xFF
            if (len == 0) break
            if ((len and 0xC0) == 0xC0) {
                buffer.get() // Compression pointer
                break
            }
            buffer.position(buffer.position() + len)
        }
    }
}
