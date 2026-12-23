@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "LongMethod", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.core

import android.util.Log
import com.mubox.app.model.AppSettings
import com.mubox.app.model.DnsConfig
import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.model.DomainResolveConfig
import com.mubox.app.model.Outbound
import com.mubox.app.model.PingResultCode
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.repository.*
import com.mubox.app.repository.stripRuntimeInternalMetadata
import com.mubox.app.repository.config.OutboundFixer
import io.nekohasekai.libbox.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** 非 WireGuard 走 OutboundFixer；WireGuard 保留逻辑 outbound 供路由 tag / endpoint 转换。 */
internal fun SingBoxCore.prepareLatencyProbeTarget(outbound: Outbound): Outbound? {
    if (SingBoxCore.isWireGuardOutbound(outbound)) {
        return SingBoxCore.prepareWireGuardLatencyTarget(outbound)
    }
    return OutboundFixer.buildForRuntime(context, outbound)?.let {
        SingBoxCore.applyLatencyBootstrapDomainResolver(it)
    }
}

// 测速与正式运行共用同一套 strip（stripRuntimeInternalMetadata），
// 避免 detours/proxies/services 等字段在测速 JSON 里漏剥。
internal fun SingBoxCore.stripLatencyRuntimeMetadata(config: SingBoxConfig): SingBoxConfig =
    stripRuntimeInternalMetadata(config)

internal fun SingBoxCore.stripLatencyRuntimeMetadata(outbound: Outbound): Outbound =
    stripRuntimeInternalMetadata(outbound)

@Suppress("LongParameterList")
internal suspend fun SingBoxCore.testOutboundsLatencyOfflineWithTemporaryService(
    outbounds: List<Outbound>,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    dnsConfig: DnsConfig? = null,
    dependencySourceOutbounds: List<Outbound> = outbounds,
    portReadyTimeoutMs: Long = SingBoxCore.DEFAULT_PORT_READY_TIMEOUT_MS,
    trafficKind: LatencyProbeTrafficKind,
    onResult: (tag: String, latency: Long) -> Unit
) = withContext(Dispatchers.IO) {

    val batchSize = 50

    outbounds.chunked(batchSize).forEach { batch ->

        testOutboundsLatencyBatchInternal(
            batch,
            targetUrl,
            timeoutMs,
            settings,
            dnsConfig,
            dependencySourceOutbounds,
            portReadyTimeoutMs,
            trafficKind,
            onResult
        )
    }
}

@Suppress("LongParameterList")
private suspend fun SingBoxCore.testOutboundsLatencyBatchInternal(
    batchOutbounds: List<Outbound>,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    dnsConfig: DnsConfig? = null,
    dependencySourceOutbounds: List<Outbound> = batchOutbounds,
    portReadyTimeoutMs: Long = SingBoxCore.DEFAULT_PORT_READY_TIMEOUT_MS,
    trafficKind: LatencyProbeTrafficKind,
    onResult: (tag: String, latency: Long) -> Unit
) {
    if (batchOutbounds.isEmpty()) return

    val prepared = prepareLatencyBatchTargets(batchOutbounds, dependencySourceOutbounds, onResult)
        ?: return

    // Auto and TCP Ping use direct TCP connects where supported; Hysteria2 and
    // VLESS/Trojan over QUIC instead need a core URL Test through the node.
    var serviceTargets = prepared.targets
    if (settings.latencyTestMethod.normalized() != LatencyTestMethod.URL_TEST) {
        val (urlTestTargets, tcpTargets) = prepared.targets.partition {
            LatencyRoutePolicy.requiresUrlTestForTcpPing(it)
        }
        if (tcpTargets.isNotEmpty()) {
            runTcpingBatch(tcpTargets, timeoutMs, settings, onResult)
        }
        if (urlTestTargets.isEmpty()) return
        serviceTargets = urlTestTargets
    }

    testServiceTargetsWithIsolation(
        serviceTargets,
        targetUrl,
        timeoutMs,
        settings,
        dnsConfig,
        prepared.dependencySources,
        portReadyTimeoutMs,
        trafficKind,
        onResult
    )
}

/**
 * 批级基础设施失败（配置组装失败/端口分配失败/临时服务起不来）绝不整批写 -1：
 * 一个坏节点（依赖缺失、WG 转换失败等）曾把同批 50 个可用节点全标 timeout。
 * 失败时二分重试隔离坏节点；单节点仍失败只标该节点 UNAVAILABLE（非 timeout），
 * 其余节点拿到真实结果。已交付过结果的批不再重试（见 runLatencyBatchService）。
 */
@Suppress("LongParameterList")
private suspend fun SingBoxCore.testServiceTargetsWithIsolation(
    serviceTargets: List<Outbound>,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    dnsConfig: DnsConfig?,
    dependencySources: List<Outbound>,
    portReadyTimeoutMs: Long,
    trafficKind: LatencyProbeTrafficKind,
    onResult: (tag: String, latency: Long) -> Unit
) {
    if (serviceTargets.isEmpty()) return
    val handled = runServiceBatchOnce(
        serviceTargets,
        targetUrl,
        timeoutMs,
        settings,
        dnsConfig,
        dependencySources,
        portReadyTimeoutMs,
        trafficKind,
        onResult
    )
    if (handled) return
    if (serviceTargets.size == 1) {
        Log.w(
            SingBoxCore.TAG,
            "Latency batch isolated failure tag=${serviceTargets.single().tag}: marking unavailable"
        )
        onResult(serviceTargets.single().tag, PingResultCode.UNAVAILABLE)
        return
    }
    val mid = serviceTargets.size / 2
    Log.w(
        SingBoxCore.TAG,
        "Latency batch infra failure size=${serviceTargets.size}: bisecting to isolate bad node"
    )
    testServiceTargetsWithIsolation(
        serviceTargets.subList(0, mid),
        targetUrl, timeoutMs, settings, dnsConfig, dependencySources,
        portReadyTimeoutMs, trafficKind, onResult
    )
    testServiceTargetsWithIsolation(
        serviceTargets.subList(mid, serviceTargets.size),
        targetUrl, timeoutMs, settings, dnsConfig, dependencySources,
        portReadyTimeoutMs, trafficKind, onResult
    )
}

/** @return true 已交付结果或已部分交付；false 基础设施失败且未交付任何结果，可二分重试。 */
@Suppress("LongParameterList")
private suspend fun SingBoxCore.runServiceBatchOnce(
    serviceTargets: List<Outbound>,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    dnsConfig: DnsConfig?,
    dependencySources: List<Outbound>,
    portReadyTimeoutMs: Long,
    trafficKind: LatencyProbeTrafficKind,
    onResult: (tag: String, latency: Long) -> Unit
): Boolean {
    // One extra port hosts the temporary service's Clash API (core urltest entry point).
    val ports = allocateLatencyBatchPorts(serviceTargets.size + 1)
        ?: return false
    val clashPort = ports.last()
    val probePorts = ports.dropLast(1)
    val clashSecret = UUID.randomUUID().toString()

    val portToTagMap = probePorts.zip(serviceTargets.map { it.tag }).toMap()
    val config = buildBatchTestConfig(
        serviceTargets,
        probePorts,
        settings,
        dnsConfig,
        dependencySources,
        clashPort,
        clashSecret
    ) ?: run {
        Log.w(
            SingBoxCore.TAG,
            "Latency batch config assembly failed size=${serviceTargets.size} " +
                "tags=${serviceTargets.map { it.tag }}"
        )
        return false
    }
    return libboxMutex.withLock {
        runLatencyBatchService(
            config = config,
            ports = probePorts,
            portToTagMap = portToTagMap,
            targetUrl = targetUrl,
            timeoutMs = timeoutMs,
            settings = settings,
            portReadyTimeoutMs = portReadyTimeoutMs,
            batchOutbounds = serviceTargets,
            trafficKind = trafficKind,
            clashPort = clashPort,
            clashSecret = clashSecret,
            onResult = onResult
        )
    }
}

internal data class LatencyBatchPrepared(
    val targets: List<Outbound>,
    val dependencySources: List<Outbound>
)

private fun SingBoxCore.prepareLatencyBatchTargets(
    batchOutbounds: List<Outbound>,
    dependencySourceOutbounds: List<Outbound>,
    onResult: (tag: String, latency: Long) -> Unit
): LatencyBatchPrepared? {
    val fixedOutbounds = batchOutbounds.mapNotNull { outbound ->
        val fixed = prepareLatencyProbeTarget(outbound)
        if (fixed == null) {
            // 节点配置本身无法组装：不可用，不是超时。
            Log.w(SingBoxCore.TAG, "Latency target prepare failed tag=${outbound.tag}")
            onResult(outbound.tag, PingResultCode.UNAVAILABLE)
        }
        fixed
    }
    if (fixedOutbounds.isEmpty()) return null
    val fixedDependencySourceOutbounds = dependencySourceOutbounds.mapNotNull {
        prepareLatencyProbeTarget(it)
    }
    return LatencyBatchPrepared(fixedOutbounds, fixedDependencySourceOutbounds)
}

private fun SingBoxCore.allocateLatencyBatchPorts(count: Int): List<Int>? {
    return try {
        allocateMultipleLocalPorts(count)
    } catch (e: Exception) {
        // 基础设施失败：不写任何节点结果，交二分重试（更少端口可能成功）。
        Log.e(SingBoxCore.TAG, "Failed to allocate ports for batch test", e)
        null
    }
}

@Suppress("LongParameterList")
private suspend fun SingBoxCore.runLatencyBatchService(
    config: SingBoxConfig,
    ports: List<Int>,
    portToTagMap: Map<Int, String>,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    portReadyTimeoutMs: Long,
    batchOutbounds: List<Outbound>,
    trafficKind: LatencyProbeTrafficKind,
    clashPort: Int,
    clashSecret: String,
    onResult: (tag: String, latency: Long) -> Unit
): Boolean {
    val configJson = gson.toJson(stripLatencyRuntimeMetadata(config))
    val batchTestDbPath = config.experimental?.cacheFile?.path
    var commandServer: CommandServer? = null
    var trafficRecorder: TemporaryProbeTrafficRecorder? = null
    val deliveredResults = AtomicInteger(0)
    try {
        SingBoxCore.ensureLibboxSetup(context)
        val platformInterface = TestPlatformInterface(context)
        val serverHandler = TestCommandServerHandler()
        commandServer = checkNotNull(newCommandServer(serverHandler, platformInterface))
        commandServer?.start()
        val overrideOptions = OverrideOptions(autoRedirect = false, includePackage = emptyList(), excludePackage = emptyList())
        commandServer?.startOrReloadService(configJson, overrideOptions)
        trafficRecorder = TemporaryProbeTrafficRecorder(context, trafficKind).also { it.start() }
        val portsReady = waitForPortsReady(ports + clashPort, portReadyTimeoutMs)
        if (!portsReady) {
            // 冷起/配置错误导致服务没起来：不整批写 -1，交二分隔离。
            Log.e(
                SingBoxCore.TAG,
                "Batch test: ports not ready size=${batchOutbounds.size} " +
                    "tags=${batchOutbounds.map { it.tag }}"
            )
            return false
        }
        runCoreUrlTests(portToTagMap.values, clashPort, clashSecret, targetUrl, timeoutMs, settings) { tag, latency ->
            deliveredResults.incrementAndGet()
            onResult(tag, latency)
        }
        return true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(SingBoxCore.TAG, "Batch test failed delivered=${deliveredResults.get()}", e)
        // 已交付部分结果时不再整批重试覆盖；未交付才二分隔离坏节点。
        return deliveredResults.get() > 0
    } finally {
        trafficRecorder?.stopAndRecord()
        runCatching { commandServer?.closeService() }
        runCatching { commandServer?.close() }
        batchTestDbPath?.let { path ->
            runCatching { File(path).delete() }
            runCatching { File("$path-shm").delete() }
            runCatching { File("$path-wal").delete() }
        }
    }
}

private fun SingBoxCore.buildBatchTestConfig(
    batchOutbounds: List<Outbound>,
    ports: List<Int>,
    settings: AppSettings,
    dnsConfig: DnsConfig? = null,
    dependencySourceOutbounds: List<Outbound> = batchOutbounds,
    clashPort: Int,
    clashSecret: String
): SingBoxConfig? {
    val probeParts = assembleLatencyProbeParts(batchOutbounds, dependencySourceOutbounds)
        ?: return null

    val inbounds = ArrayList<com.mubox.app.model.Inbound>()
    val rules = ArrayList<com.mubox.app.model.RouteRule>()
    batchOutbounds.forEachIndexed { index, outbound ->
        val port = ports[index]
        val inboundTag = "test-in-$index"
        inbounds.add(
            com.mubox.app.model.Inbound(
                type = "mixed",
                tag = inboundTag,
                listen = "127.0.0.1",
                listenPort = port
            )
        )
        rules.add(
            com.mubox.app.model.RouteRule(
                inbound = listOf(inboundTag),
                outbound = outbound.tag
            )
        )
    }

    val dnsSourceOutbounds = probeParts.outbounds + batchOutbounds
    val latencyDnsConfig = dnsConfig ?: SingBoxCore.buildLatencyTestDnsConfig(settings, dnsSourceOutbounds)
    val batchTestDbPath = File(tempDir, "batch_test_${UUID.randomUUID()}.db").absolutePath

    return SingBoxConfig(
        log = com.mubox.app.model.LogConfig(level = "debug", timestamp = true),
        dns = latencyDnsConfig,
        inbounds = inbounds,
        outbounds = probeParts.outbounds,
        endpoints = probeParts.endpoints.takeIf { it.isNotEmpty() },
        route = com.mubox.app.model.RouteConfig(
            rules = listOf(
                com.mubox.app.model.RouteRule(protocolRaw = listOf("dns"), outbound = "direct")
            ) + rules,
            finalOutbound = "direct",
            autoDetectInterface = true,
            defaultDomainResolver = com.mubox.app.model.DomainResolveConfig(
                server = SingBoxCore.LATENCY_LOCAL_DNS_TAG,
                strategy = "prefer_ipv4"
            )
        ),
        experimental = com.mubox.app.model.ExperimentalConfig(
            cacheFile = com.mubox.app.model.CacheFileConfig(
                enabled = false,
                path = batchTestDbPath,
                storeFakeip = false
            ),
            clashApi = com.mubox.app.model.ClashApiConfig(
                externalController = "127.0.0.1:$clashPort",
                secret = clashSecret
            )
        )
    )
}

/**
 * 将延迟探测目标拆成 outbounds + endpoints。
 * WireGuard 不得出现在 outbounds（sing-box 1.13 仅 endpoint）。
 */
internal fun SingBoxCore.assembleLatencyProbeParts(
    targets: List<Outbound>,
    dependencySourceOutbounds: List<Outbound>
): LatencyProbeParts? {
    return SingBoxCore.buildLatencyProbeParts(
        targets = targets,
        resolveDependencies = { target ->
            resolveLatencyDependencyClosure(target, dependencySourceOutbounds)
        }
    )
}

/**
 * 延迟探测的递归依赖闭包。
 *
 * 旧的 resolveDependencyOutbounds 只跟 detour 链：目标是 selector/urltest 组、
 * 或 detour 指向多选前置 urltest 组时，组成员（outbounds）不展开，临时配置
 * 引用不存在的 tag，核心起不来，整批节点被写 timeout——节点本身明明可用。
 * 这里递归展开 detour + outbounds 成员 + default，visited 防环，
 * 未知引用跳过（由批级二分隔离兜底），目标自身不重复返回。
 */
internal fun resolveLatencyDependencyClosure(
    target: Outbound,
    dependencySourceOutbounds: List<Outbound>
): List<Outbound> {
    val byTag = LinkedHashMap<String, Outbound>()
    for (source in dependencySourceOutbounds) {
        if (source.tag.isNotBlank() && source.tag !in byTag) {
            byTag[source.tag] = source
        }
    }
    val visited = mutableSetOf(target.tag)
    val dependencies = mutableListOf<Outbound>()
    val queue = ArrayDeque<Outbound>()
    queue.add(target)
    while (queue.isNotEmpty()) {
        val current = queue.removeFirst()
        val referencedTags = buildList {
            current.detour?.takeIf { it.isNotBlank() }?.let { add(it) }
            current.outbounds?.forEach { tag ->
                if (tag.isNotBlank()) add(tag)
            }
            current.default?.takeIf { it.isNotBlank() }?.let { add(it) }
        }
        for (tag in referencedTags) {
            if (!visited.add(tag)) continue
            val dependency = byTag[tag] ?: continue
            dependencies.add(dependency)
            queue.add(dependency)
        }
    }
    return dependencies
}

private suspend fun SingBoxCore.waitForPortsReady(
    ports: List<Int>,
    portReadyTimeoutMs: Long = SingBoxCore.DEFAULT_PORT_READY_TIMEOUT_MS
): Boolean {
    val boundedTimeoutMs = portReadyTimeoutMs.coerceAtLeast(50L)
    val deadline = System.currentTimeMillis() + boundedTimeoutMs
    while (System.currentTimeMillis() < deadline) {
        val allPortsReady = ports.all { port ->
            isLocalPortReady(port)
        }
        if (allPortsReady) {
            return true
        }
        delay(50)
    }
    Log.e(SingBoxCore.TAG, "Batch test: ports not ready after ${boundedTimeoutMs}ms")
    return false
}

private fun SingBoxCore.isLocalPortReady(port: Int): Boolean {
    return try {
        Socket().use { s ->
            s.soTimeout = 50
            s.connect(InetSocketAddress("127.0.0.1", port), 50)
        }
        true
    } catch (_: Exception) {
        false
    }
}

private suspend fun SingBoxCore.runCoreUrlTests(
    tags: Collection<String>,
    clashPort: Int,
    clashSecret: String,
    targetUrl: String,
    timeoutMs: Int,
    settings: AppSettings,
    onResult: (tag: String, latency: Long) -> Unit
) {
    val semaphore = Semaphore(settings.latencyTestConcurrency)
    coroutineScope {
        val jobs = tags.map { tag ->
            async {
                semaphore.withPermit {
                    val latency = LatencyProbe.urlTestViaCore(
                        clashPort = clashPort,
                        clashSecret = clashSecret,
                        outboundTag = tag,
                        targetUrl = targetUrl,
                        timeoutMs = timeoutMs
                    )
                    onResult(tag, latency)
                }
            }
        }
        jobs.awaitAll()
    }
}

private suspend fun SingBoxCore.runTcpingBatch(
    targets: List<Outbound>,
    timeoutMs: Int,
    settings: AppSettings,
    onResult: (tag: String, latency: Long) -> Unit
) {
    val semaphore = Semaphore(settings.latencyTestConcurrency)
    coroutineScope {
        val jobs = targets.map { target ->
            async {
                semaphore.withPermit {
                    val latency = LatencyProbe.tcpPing(context, target.server, target.serverPort, timeoutMs)
                    onResult(target.tag, latency)
                }
            }
        }
        jobs.awaitAll()
    }
}

private fun SingBoxCore.allocateMultipleLocalPorts(count: Int): List<Int> {
    val ports = mutableListOf<Int>()
    val sockets = mutableListOf<ServerSocket>()
    try {
        for (i in 0 until count) {
            val socket = ServerSocket(0)
            socket.reuseAddress = true
            ports.add(socket.localPort)
            sockets.add(socket)
        }
    } catch (e: Exception) {
        sockets.forEach { runCatching { it.close() } }
        throw RuntimeException("Failed to allocate $count ports (allocated ${ports.size})", e)
    }
    sockets.forEach { runCatching { it.close() } }
    return ports
}
