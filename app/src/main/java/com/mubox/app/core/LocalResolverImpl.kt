package com.mubox.app.core

import android.annotation.TargetApi
import android.net.DnsResolver
import android.os.Build
import android.os.CancellationSignal
import android.system.ErrnoException
import com.mubox.app.utils.DefaultNetworkListener
import io.nekohasekai.libbox.ExchangeContext
import io.nekohasekai.libbox.LocalDNSTransport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.suspendCoroutine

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

    override fun raw(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
    }

    override fun lookup(ctx: ExchangeContext, network: String, domain: String) {
        val defaultNetwork = DefaultNetworkListener.underlyingNetwork
        if (defaultNetwork == null) {
            ctx.errorCode(RCODE_SERVFAIL)
            return
        }

        runBlocking {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                lookupWithDnsResolver(ctx, defaultNetwork, network, domain)
            } else {
                lookupWithNetworkGetAllByName(ctx, defaultNetwork, domain)
            }
        }
    }

    override fun exchange(ctx: ExchangeContext, message: ByteArray) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            ctx.errorCode(RCODE_SERVFAIL)
            return
        }
        val defaultNetwork = DefaultNetworkListener.underlyingNetwork
        if (defaultNetwork == null) {
            ctx.errorCode(RCODE_SERVFAIL)
            return
        }

        runBlocking {
            exchangeWithDnsResolver(ctx, defaultNetwork, message)
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun lookupWithDnsResolver(
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        network: String,
        domain: String
    ) {
        val key = LocalDnsCache.lookupKey(network, domain)
        while (true) {
            if (cacheEnabled) {
                dnsCache.lookupAnswer(key)?.let { answer ->
                    ctx.success(answer)
                    return
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    ctx.errorCode(rcode)
                    return
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    // 已有在途解析：等它结束再查缓存；等超时则自行解析，不无限等。
                    if (!dnsCache.awaitLeader(key)) {
                        resolveLookupWithDnsResolver(ctx, defaultNetwork, network, domain, key, null)
                        return
                    }
                    continue
                }
                try {
                    resolveLookupWithDnsResolver(ctx, defaultNetwork, network, domain, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            resolveLookupWithDnsResolver(ctx, defaultNetwork, network, domain, key, null)
            return
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun resolveLookupWithDnsResolver(
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        network: String,
        domain: String,
        key: String,
        ticket: LocalDnsCache.ResolutionTicket?
    ) {
        suspendCoroutine { continuation ->
            val signal = CancellationSignal()
            ctx.onCancel(signal::cancel)
            val callback = object : DnsResolver.Callback<Collection<InetAddress>> {
                override fun onAnswer(answer: Collection<InetAddress>, rcode: Int) {
                    if (rcode == 0) {
                        val joined = answer.mapNotNull { it.hostAddress }.joinToString("\n")
                        // DnsResolver 回调不带 TTL：用保守默认 TTL 缓存（见 LocalDnsCache）。
                        if (ticket != null) {
                            dnsCache.putLookupAnswer(key, joined, LocalDnsCache.DEFAULT_TTL_SECONDS, ticket)
                        }
                        ctx.success(joined)
                    } else {
                        if (ticket != null) dnsCache.putNegative(key, rcode, ticket)
                        ctx.errorCode(rcode)
                    }
                    continuation.resume(Unit)
                }

                override fun onError(error: DnsResolver.DnsException) {
                    handleDnsError(ctx, error)
                    // 传输层失败也只短暂记一笔 SERVFAIL，避免失败域名被反复重查。
                    if (ticket != null) dnsCache.putNegative(key, RCODE_SERVFAIL, ticket)
                    continuation.resume(Unit)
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
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        domain: String
    ) {
        val key = LocalDnsCache.lookupKey("legacy", domain)
        while (true) {
            if (cacheEnabled) {
                dnsCache.lookupAnswer(key)?.let { answer ->
                    ctx.success(answer)
                    return
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    ctx.errorCode(rcode)
                    return
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    if (!dnsCache.awaitLeader(key)) {
                        resolveLookupWithNetworkGetAllByName(ctx, defaultNetwork, domain, key, null)
                        return
                    }
                    continue
                }
                try {
                    resolveLookupWithNetworkGetAllByName(ctx, defaultNetwork, domain, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            resolveLookupWithNetworkGetAllByName(ctx, defaultNetwork, domain, key, null)
            return
        }
    }

    private fun resolveLookupWithNetworkGetAllByName(
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        domain: String,
        key: String,
        ticket: LocalDnsCache.ResolutionTicket?
    ) {
        val answer = try {
            defaultNetwork.getAllByName(domain)
        } catch (_: UnknownHostException) {
            if (ticket != null) dnsCache.putNegative(key, RCODE_NXDOMAIN, ticket)
            ctx.errorCode(RCODE_NXDOMAIN)
            return
        }
        val joined = answer.mapNotNull { it.hostAddress }.joinToString("\n")
        // Network.getAllByName 不带 TTL：用保守默认 TTL 缓存（见 LocalDnsCache）。
        if (ticket != null) {
            dnsCache.putLookupAnswer(key, joined, LocalDnsCache.DEFAULT_TTL_SECONDS, ticket)
        }
        ctx.success(joined)
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun exchangeWithDnsResolver(
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        message: ByteArray
    ) {
        // 问题区无法解析的报文不进缓存：直接解析，退化为改动前行为。
        val key = if (cacheEnabled) LocalDnsCache.exchangeKey(message) else null
        while (true) {
            if (key != null) {
                dnsCache.rawResponse(key, message)?.let { served ->
                    ctx.rawSuccess(served)
                    return
                }
                dnsCache.negativeRcode(key)?.let { rcode ->
                    ctx.errorCode(rcode)
                    return
                }
                val ticket = dnsCache.tryBecomeLeader(key)
                if (ticket == null) {
                    if (!dnsCache.awaitLeader(key)) {
                        resolveExchangeWithDnsResolver(ctx, defaultNetwork, message, key, null)
                        return
                    }
                    continue
                }
                try {
                    resolveExchangeWithDnsResolver(ctx, defaultNetwork, message, key, ticket)
                } finally {
                    dnsCache.complete(ticket)
                }
                return
            }
            resolveExchangeWithDnsResolver(ctx, defaultNetwork, message, key, null)
            return
        }
    }

    @TargetApi(Build.VERSION_CODES.Q)
    private suspend fun resolveExchangeWithDnsResolver(
        ctx: ExchangeContext,
        defaultNetwork: android.net.Network,
        message: ByteArray,
        key: String?,
        ticket: LocalDnsCache.ResolutionTicket?
    ) {
        suspendCoroutine { continuation ->
            val signal = CancellationSignal()
            ctx.onCancel(signal::cancel)
            val callback = object : DnsResolver.Callback<ByteArray> {
                override fun onAnswer(answer: ByteArray, rcode: Int) {
                    if (rcode == 0) {
                        // 按报文中应答记录的最小 TTL 缓存（无应答/解析失败用默认 TTL）。
                        if (key != null && ticket != null) dnsCache.putRawResponse(key, answer, ticket)
                        ctx.rawSuccess(answer)
                    } else {
                        if (key != null && ticket != null) dnsCache.putNegative(key, rcode, ticket)
                        ctx.errorCode(rcode)
                    }
                    continuation.resume(Unit)
                }

                override fun onError(error: DnsResolver.DnsException) {
                    handleDnsError(ctx, error)
                    if (key != null && ticket != null) dnsCache.putNegative(key, RCODE_SERVFAIL, ticket)
                    continuation.resume(Unit)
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

    private fun handleDnsError(ctx: ExchangeContext, error: DnsResolver.DnsException) {
        when (val cause = error.cause) {
            is ErrnoException -> ctx.errnoCode(cause.errno)
            else -> ctx.errorCode(RCODE_SERVFAIL)
        }
    }
}
