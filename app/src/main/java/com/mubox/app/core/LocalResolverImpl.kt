package com.mubox.app.core

import android.annotation.TargetApi
import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import com.mubox.app.utils.DefaultNetworkListener
import io.nekohasekai.libbox.LocalDNSExchangeResult
import io.nekohasekai.libbox.LocalDNSLookupResult
import io.nekohasekai.libbox.LocalDNSTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine

object LocalResolverImpl : LocalDNSTransport {
    private const val RCODE_SERVFAIL = 2
    private const val RCODE_NXDOMAIN = 3

    /**
     * 系统解析前置缓存（item 5/6）：TTL / 短否定缓存 / 网络切换失效 / 并发去重，见 [LocalDnsCache]。
     * 仅内存态，不写磁盘，不跨重启持久化。
     */
    internal val dnsCache = LocalDnsCache()

    /**
     * 与设置里的 DNS 缓存开关同步（默认 true，与 `dnsCacheEnabled` 默认值一致）。
     * 由 SingBoxService（:bg 进程，服务创建时订阅设置）与配置生成（buildRunDns）写入；
     * 关时本缓存整体旁路，退化为改动前行为（每次都查系统解析器）。
     */
    @Volatile
    var cacheEnabled: Boolean = true

    /** 物理网络切换（Wi-Fi ↔ 蜂窝）时调用：丢弃旧网络下解析出的全部条目。 */
    fun invalidateCacheForNetworkSwitch() {
        dnsCache.invalidateAll()
    }

    private fun lookupOk(joined: String) = LocalDNSLookupResult(
        addresses = joined.split("\n").filter { it.isNotEmpty() }, rcode = 0, errno = 0
    )
    private fun lookupErr(rcode: Int) = LocalDNSLookupResult(emptyList(), rcode, 0)
    private fun exchangeOk(message: ByteArray) = LocalDNSExchangeResult(message, 0, 0)
    private fun exchangeErr(rcode: Int) = LocalDNSExchangeResult(ByteArray(0), rcode, 0)

    override fun raw(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    override suspend fun lookup(network: String, domain: String): LocalDNSLookupResult {
        val defaultNetwork = DefaultNetworkListener.underlyingNetwork
            ?: return lookupErr(RCODE_SERVFAIL)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            lookupWithDnsResolver(defaultNetwork, network, domain)
        } else {
            lookupWithNetworkGetAllByName(defaultNetwork, domain)
        }
    }

    override suspend fun exchange(message: ByteArray): LocalDNSExchangeResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return exchangeErr(RCODE_SERVFAIL)
        val defaultNetwork = DefaultNetworkListener.underlyingNetwork
            ?: return exchangeErr(RCODE_SERVFAIL)
        return exchangeWithDnsResolver(defaultNetwork, message)
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun lookupWithDnsResolver(
        defaultNetwork: android.net.Network,
        network: String,
        domain: String
    ): LocalDNSLookupResult {
        val key = LocalDnsCache.lookupKey(network, domain)
        while (true) {
            if (cacheEnabled) {
                dnsCache.lookupAnswer(key)?.let { answer ->
                    return lookupOk(answer)
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    return lookupErr(rcode)
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    // 已有在途解析：等它结束再查缓存；等超时则自行解析，不无限等。
                    if (!dnsCache.awaitLeader(key)) {
                        return resolveLookupWithDnsResolver(defaultNetwork, network, domain, key, null)
                    }
                    continue
                }
                try {
                    return resolveLookupWithDnsResolver(defaultNetwork, network, domain, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            return resolveLookupWithDnsResolver(defaultNetwork, network, domain, key, null)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun resolveLookupWithDnsResolver(
        defaultNetwork: android.net.Network,
        network: String,
        domain: String,
        key: String,
        ticket: LocalDnsCache.ResolutionTicket?
    ): LocalDNSLookupResult {
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                    if (rcode == 0) {
                        val joined = answer.mapNotNull { it.hostAddress }.joinToString("\n")
                        // DnsResolver 回调不带 TTL：用保守默认 TTL 缓存（见 LocalDnsCache）。
                        if (ticket != null) {
                            dnsCache.putLookupAnswer(key, joined, LocalDnsCache.DEFAULT_TTL_SECONDS, ticket)
                        }
                        continuation.resume(lookupOk(joined))
                    } else {
                        if (ticket != null) dnsCache.putNegative(key, rcode, ticket)
                        continuation.resume(lookupErr(rcode))
                    }
                }

                override fun onError(error: DnsResolver.DnsException) {
                    val dnsResult = handleDnsError(error)
                    // 传输层失败也只短暂记一笔 SERVFAIL，避免失败域名被反复重查。
                    if (ticket != null) dnsCache.putNegative(key, RCODE_SERVFAIL, ticket)
                    continuation.resume(dnsResult)
                }
            }
            val queryType = when {
                network.endsWith("4") -> DnsResolver.TYPE_A
                network.endsWith("6") -> DnsResolver.TYPE_AAAA
                else -> null
            }
            if (queryType != null) {
                DnsResolver.getInstance().query(
                    defaultNetwork,
                    domain,
                    queryType,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback
                )
            } else {
                DnsResolver.getInstance().query(
                    defaultNetwork,
                    domain,
                    DnsResolver.FLAG_NO_RETRY,
                    Dispatchers.IO.asExecutor(),
                    signal,
                    callback
                )
            }
        }
    }

    private fun lookupWithNetworkGetAllByName(
        defaultNetwork: android.net.Network,
        domain: String
    ): LocalDNSLookupResult {
        val key = LocalDnsCache.lookupKey("legacy", domain)
        while (true) {
            if (cacheEnabled) {
                dnsCache.lookupAnswer(key)?.let { answer ->
                    return lookupOk(answer)
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    return lookupErr(rcode)
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    if (!dnsCache.awaitLeader(key)) {
                        return resolveLookupWithNetworkGetAllByName(defaultNetwork, domain, key, null)
                    }
                    continue
                }
                try {
                    return resolveLookupWithNetworkGetAllByName(defaultNetwork, domain, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            return resolveLookupWithNetworkGetAllByName(defaultNetwork, domain, key, null)
        }
    }

    private fun resolveLookupWithNetworkGetAllByName(
        defaultNetwork: android.net.Network,
        domain: String,
        key: String,
        ticket: LocalDnsCache.ResolutionTicket?
    ): LocalDNSLookupResult {
        val answer = try {
            defaultNetwork.getAllByName(domain)
        } catch (_: UnknownHostException) {
            if (ticket != null) dnsCache.putNegative(key, RCODE_NXDOMAIN, ticket)
            return lookupErr(RCODE_NXDOMAIN)
        }
        val joined = answer.mapNotNull { it.hostAddress }.joinToString("\n")
        // Network.getAllByName 不带 TTL：用保守默认 TTL 缓存（见 LocalDnsCache）。
        if (ticket != null) {
            dnsCache.putLookupAnswer(key, joined, LocalDnsCache.DEFAULT_TTL_SECONDS, ticket)
        }
        return lookupOk(joined)
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun exchangeWithDnsResolver(
        defaultNetwork: android.net.Network,
        message: ByteArray
    ): LocalDNSExchangeResult {
        // 问题区无法解析的报文不进缓存：直接解析，退化为改动前行为。
        val key = if (cacheEnabled) LocalDnsCache.exchangeKey(message) else null
        while (true) {
            if (key != null) {
                dnsCache.rawResponse(key, message)?.let { served ->
                    return exchangeOk(served)
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    return lookupErr(rcode)
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    if (!dnsCache.awaitLeader(key)) {
                        return resolveExchangeWithDnsResolver(defaultNetwork, message, key, null)
                    }
                    continue
                }
                try {
                    return resolveExchangeWithDnsResolver(defaultNetwork, message, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            return resolveExchangeWithDnsResolver(defaultNetwork, message, key, null)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun resolveExchangeWithDnsResolver(
        defaultNetwork: android.net.Network,
        message: ByteArray,
        key: String?,
        ticket: LocalDnsCache.ResolutionTicket?
    ): LocalDNSExchangeResult {
        return suspendCancellableCoroutine { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            val callback = object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    if (rcode == 0) {
                        // 按报文中应答记录的最小 TTL 缓存（无应答/解析失败用默认 TTL）。
                        if (key != null && ticket != null) dnsCache.putRawResponse(key, answer, ticket)
                        continuation.resume(exchangeOk(answer))
                    } else {
                        if (key != null && ticket != null) dnsCache.putNegative(key, rcode, ticket)
                        continuation.resume(exchangeErr(rcode))
                    }
                }

                override fun onError(error: DnsResolver.DnsException) {
                    val dnsResult = handleDnsError(error)
                    if (key != null && ticket != null) dnsCache.putNegative(key, RCODE_SERVFAIL, ticket)
                    continuation.resume(LocalDNSExchangeResult(ByteArray(0), dnsResult.rcode, dnsResult.errno))
                }
            }
            DnsResolver.getInstance().rawQuery(
                defaultNetwork,
                message,
                DnsResolver.FLAG_NO_RETRY,
                Dispatchers.IO.asExecutor(),
                signal,
                callback
            )
        }
    }

    private fun handleDnsError(error: DnsResolver.DnsException): LocalDNSLookupResult {
        return when (val cause = error.cause) {
            is ErrnoException -> LocalDNSLookupResult(emptyList(), 0, cause.errno)
            else -> lookupErr(RCODE_SERVFAIL)
        }
    }
}
