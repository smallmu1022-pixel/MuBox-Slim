@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.repository

import android.annotation.TargetApi
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import com.mubox.app.model.*
import com.mubox.app.model.effectiveDetourRefs
import com.mubox.app.model.isSelectorOrUrlTestGroup
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import okhttp3.ResponseBody

internal val TAG = "ConfigRepository"

internal val PLACEHOLDER_NODE_SERVERS = setOf("127.0.0.1", "0.0.0.0", "::1")

internal val TAILSCALE_UNSUPPORTED_MESSAGE =
    "Tailscale 不受支持：为控制 APK 体积，当前 Android 内核未编译 with_tailscale，" +
        "请移除 Tailscale endpoint 或 DNS server 后重试"
internal val TOR_UNSUPPORTED_MESSAGE =
    "Tor 不受支持：当前 Android 内核未包含嵌入式 Tor，应用也未打包 Tor 可执行文件，" +
        "请移除 Tor outbound 后重试"
internal val NEIGHBOR_RULE_UNSUPPORTED_MESSAGE =
    "source_mac_address/source_hostname 规则不受支持：Android 未提供邻居表监听接口，请移除后重试"

internal fun ConfigRepository.Companion.findUnsupportedAndroidCapability(config: SingBoxConfig): String? {
    val configuredTypes = buildList {
        config.endpoints.orEmpty().mapTo(this) { it.type }
        config.outbounds.orEmpty().mapTo(this) { it.type }
        config.proxies.orEmpty().mapTo(this) { it.type }
        config.dns?.servers.orEmpty().mapTo(this) { it.type.orEmpty() }
    }
    return unsupportedAndroidCapabilityMessage(configuredTypes)
}

internal fun ConfigRepository.Companion.findUnsupportedAndroidCapabilityInJson(content: String): String? {
    val root = runCatching { JsonParser.parseString(content) }.getOrNull() ?: return null
    if (root.containsJsonKey("source_mac_address") || root.containsJsonKey("source_hostname")) {
        return NEIGHBOR_RULE_UNSUPPORTED_MESSAGE
    }
    val configuredTypes = jsonConfigObjects(root).flatMap { it.configuredTypes() }
    return unsupportedAndroidCapabilityMessage(configuredTypes)
}

internal fun com.google.gson.JsonElement.containsJsonKey(key: String): Boolean {
    return when {
        isJsonObject -> asJsonObject.entrySet().any { (name, value) ->
            name == key || value.containsJsonKey(key)
        }
        isJsonArray -> asJsonArray.any { it.containsJsonKey(key) }
        else -> false
    }
}

internal fun ConfigRepository.Companion.unsupportedAndroidCapabilityMessage(configuredTypes: Iterable<String?>): String? {
    val normalizedTypes = configuredTypes.mapNotNull { type ->
        type?.trim()?.takeIf { it.isNotEmpty() }
    }
    return when {
        normalizedTypes.any { it.equals("tailscale", ignoreCase = true) } -> TAILSCALE_UNSUPPORTED_MESSAGE
        normalizedTypes.any { it.equals("tor", ignoreCase = true) } -> TOR_UNSUPPORTED_MESSAGE
        else -> null
    }
}

internal fun ConfigRepository.Companion.jsonConfigObjects(root: com.google.gson.JsonElement): List<JsonObject> {
    return when {
        root.isJsonArray -> root.asJsonArray.mapNotNull { value ->
            value.takeIf { it.isJsonObject }?.asJsonObject
        }
        root.isJsonObject -> listOf(root.asJsonObject)
        else -> emptyList()
    }
}

internal fun JsonObject.configuredTypes(): List<String> {
    return buildList {
        configuredType()?.let { add(it) }
        listOf("endpoints", "outbounds", "proxies", "servers").forEach { key ->
            addAll(arrayConfiguredTypes(key))
        }
        get("dns")
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.arrayConfiguredTypes("servers")
            ?.let { addAll(it) }
    }
}

internal fun JsonObject.configuredType(): String? {
    return get("type")?.takeIf { it.isJsonPrimitive }?.asString
}

internal fun JsonObject.arrayConfiguredTypes(key: String): List<String> {
    return get(key)
        ?.takeIf { it.isJsonArray }
        ?.asJsonArray
        ?.mapNotNull { value -> value.takeIf { it.isJsonObject }?.asJsonObject?.configuredType() }
        .orEmpty()
}

internal fun ConfigRepository.Companion.buildLatencyProbeTag(nodeId: String): String {
    return "latency-probe-$nodeId"
}

/** 延迟探测用：WireGuard 不走 OutboundFixer，仅规范化 peers 后保留逻辑 outbound。 */
internal fun ConfigRepository.Companion.prepareLatencyRuntimeOutbound(
    outbound: Outbound,
    buildNonWireGuard: (Outbound) -> Outbound?
): Outbound? {
    if (outbound.type.equals("wireguard", ignoreCase = true)) {
        return outbound.copy(peers = normalizeWireGuardPeersForRuntime(outbound.peers))
    }
    return buildNonWireGuard(outbound)
}

internal fun ConfigRepository.Companion.buildLatencyRuntimeOutbounds(
    config: SingBoxConfig,
    buildNonWireGuard: (Outbound) -> Outbound?
): List<Outbound> {
    val normalized = normalizeWireGuardEndpointsForInternalUse(config)
    return normalized.outbounds.orEmpty().mapNotNull { outbound ->
        prepareLatencyRuntimeOutbound(outbound, buildNonWireGuard)
    }
}

internal fun ConfigRepository.Companion.resolveLatencyRuntimeDetours(
    sourceProfileId: String,
    sourceOutbounds: List<Outbound>,
    isProtectedReference: (sourceProfileId: String, reference: String) -> Boolean = { _, _ -> false },
    latencyTestUrl: String? = null,
    loadProfileOutbounds: (String) -> List<Outbound>?
): List<Outbound> {
    val rootReferences = sourceOutbounds.map { sourceProfileId to it.tag }
    return RuntimeOutboundDependencyResolver(
        initialOutboundsByProfile = mapOf(sourceProfileId to sourceOutbounds),
        reservedTags = emptySet(),
        allowProtectedRoots = false,
        isProtectedReference = isProtectedReference,
        latencyTestUrl = latencyTestUrl,
        loadProfileOutbounds = loadProfileOutbounds
    ).resolve(rootReferences).outbounds
}

internal fun ConfigRepository.Companion.resolveRuntimeOutboundDependencies(
    rootReferences: List<Pair<String, String>>,
    reservedTags: Set<String>,
    isProtectedReference: (sourceProfileId: String, reference: String) -> Boolean = { _, _ -> false },
    latencyTestUrl: String? = null,
    loadProfileOutbounds: (String) -> List<Outbound>?
): ConfigRepositoryRuntimeOutboundResolution {
    return RuntimeOutboundDependencyResolver(
        initialOutboundsByProfile = emptyMap(),
        reservedTags = reservedTags,
        allowProtectedRoots = true,
        isProtectedReference = isProtectedReference,
        latencyTestUrl = latencyTestUrl,
        loadProfileOutbounds = loadProfileOutbounds
    ).resolve(rootReferences)
}

internal class RuntimeOutboundDependencyResolver(
    initialOutboundsByProfile: Map<String, List<Outbound>>,
    reservedTags: Set<String>,
    private val allowProtectedRoots: Boolean,
    private val isProtectedReference: (sourceProfileId: String, reference: String) -> Boolean,
    private val latencyTestUrl: String? = null,
    private val loadProfileOutbounds: (String) -> List<Outbound>?
) {
    private val outboundsByProfile = initialOutboundsByProfile.toMutableMap()
    private val externalRuntimeTags = reservedTags.toSet()
    private val runtimeTags = mutableMapOf<Pair<String, String>, String>()
    private val usedTags = reservedTags.toMutableSet()
    private val resolving = mutableSetOf<Pair<String, String>>()
    private val resolvedOutbounds = linkedMapOf<Pair<String, String>, Outbound>()
    private val blockedOutbounds = mutableSetOf<Pair<String, String>>()
    private val groupTypes = setOf("selector", "urltest", "url-test")
    private var rootKeys = emptySet<Pair<String, String>>()

    fun resolve(rootReferences: List<Pair<String, String>>): ConfigRepositoryRuntimeOutboundResolution {
        val orderedRootKeys = rootReferences.distinct()
        rootKeys = orderedRootKeys.toSet()
        orderedRootKeys.forEach(::allocateRuntimeTag)
        orderedRootKeys.forEach { resolveOutbound(it) }
        // 拓扑序输出：resolvedOutbounds 是依赖插入序——resolveOutbound
        // 先递归解析前置成员、再插入 detour-auto 组、最后插入 owner，
        // 即成员 → 组 → owner。旧实现把 root 提前到最前，owner 作为
        // root 时排在组/成员之前，sing-box 按列表顺序创建并 Start，
        // owner 穿过尚未 Start 的 urltest 组拨号会在上游 nil group
        // Touch 处 panic。无依赖时插入序与 root 序一致。
        val outbounds = resolvedOutbounds.values.toList()
        return ConfigRepositoryRuntimeOutboundResolution(
            outbounds = outbounds,
            runtimeTags = runtimeTags.filterKeys { it in resolvedOutbounds }
        )
    }

    private fun outboundsFor(profileId: String): List<Outbound>? {
        outboundsByProfile[profileId]?.let { return it }
        return loadProfileOutbounds(profileId)?.also { outboundsByProfile[profileId] = it }
    }

    private fun resolveReference(profileId: String, reference: String): Pair<String, String>? {
        val parts = reference.split("::", limit = 2)
        val targetProfileId = if (parts.size == 2) parts[0] else profileId
        val targetTag = if (parts.size == 2) parts[1] else reference
        if (targetProfileId.isBlank() || targetTag.isBlank()) return null
        val targetExists = outboundsFor(targetProfileId)?.any { it.tag == targetTag } == true
        return (targetProfileId to targetTag).takeIf { targetExists }
    }

    private fun allocateRuntimeTag(key: Pair<String, String>): String {
        runtimeTags[key]?.let { return it }
        val (profileId, originalTag) = key
        var candidate = originalTag
        if (candidate in usedTags) {
            val suffix = profileId.take(8).ifBlank { "profile" }
            val base = "$originalTag#$suffix"
            candidate = base
            var index = 2
            while (candidate in usedTags) {
                candidate = "$base-$index"
                index++
            }
        }
        runtimeTags[key] = candidate
        usedTags.add(candidate)
        return candidate
    }

    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    private fun resolveOutbound(key: Pair<String, String>): String? {
        if (key in blockedOutbounds) return null
        if (key in resolving) return blockOutbound(key)
        val knownTag = resolvedOutbounds[key]?.tag
        if (knownTag != null) return knownTag
        val (profileId, sourceTag) = key
        val source = outboundsFor(profileId)?.firstOrNull { it.tag == sourceTag }
            ?: return blockOutbound(key)
        if ((!allowProtectedRoots || key !in rootKeys) && isProtectedReference(profileId, sourceTag)) {
            return blockOutbound(key)
        }
        val runtimeTag = allocateRuntimeTag(key)
        resolving.add(key)
        // 分组前置不生效：不拉入引用、不合成 detour-auto 孤儿组。
        val detourRefs = if (source.isSelectorOrUrlTestGroup()) {
            emptyList()
        } else {
            source.effectiveDetourRefs()
        }
        if (detourRefs.any { isProtectedReference(profileId, it) }) {
            return blockOutbound(key)
        }
        val memberTags = mutableListOf<String>()
        for (ref in detourRefs) {
            val detourKey = resolveReference(profileId, ref)
            if (detourKey == null) {
                if (isExternalRuntimeReference(ref)) memberTags.add(ref) else return blockOutbound(key)
            } else {
                val resolved = resolveOutbound(detourKey)
                if (resolved == null || detourKey in blockedOutbounds) return blockOutbound(key)
                memberTags.add(resolved)
            }
        }
        val distinctMembers = memberTags.filter { it != runtimeTag }.distinct()
        // 自引用口径与 Part8 一致：部分自引用过滤后继续；全部自引用视为
        // 无效前置，阻断该节点（Part8 抛错），不再静默降级为直连测速。
        if (detourRefs.isNotEmpty() && distinctMembers.isEmpty()) {
            return blockOutbound(key)
        }
        var detourAutoGroup: Outbound? = null
        var detourSelectorGroup: Outbound? = null
        val resolvedDetour = when {
            distinctMembers.isEmpty() -> null
            distinctMembers.size == 1 -> distinctMembers.single()
            else -> {
                // 多选前置代理：合成 urltest 组自动优选最低延迟。
                val groupTag = buildDetourAutoGroupTag(runtimeTag, usedTags)
                usedTags.add(groupTag)
                val selectorTag = buildDetourSelectorTag(runtimeTag, usedTags)
                usedTags.add(selectorTag)
                detourSelectorGroup = Outbound(
                    type = "selector",
                    tag = selectorTag,
                    outbounds = listOf(groupTag) + distinctMembers,
                    default = groupTag,
                    interruptExistConnections = false
                )
                detourAutoGroup = Outbound(
                    type = "urltest",
                    tag = groupTag,
                    outbounds = distinctMembers,
                    // 与 Part8 detour 组同一口径：带用户测速 URL，
                    // 否则改测速 URL 对测速/跨配置路径不生效（内核走默认）。
                    url = latencyTestUrl?.let { AppSettings.requireLatencyTestUrl(it) },
                    interval = DETOUR_AUTO_TEST_INTERVAL,
                    tolerance = ROUTE_GROUP_AUTO_TEST_TOLERANCE,
                    // 存量连接不打断：切换只对新拨号生效，旧连接钉死旧前置
                    // 直到自然关闭；改 true 会在每次 urltest 重选时全断。
                    interruptExistConnections = false
                )
                selectorTag
            }
        }
        val groupSafeSource = resolveGroupReferences(profileId, source) ?: return blockOutbound(key)
        detourAutoGroup?.let { resolvedOutbounds[profileId to "__detour_auto__$runtimeTag"] = it }
        detourSelectorGroup?.let { resolvedOutbounds[profileId to "__detour_sel__$runtimeTag"] = it }
        resolvedOutbounds[key] = groupSafeSource.copy(tag = runtimeTag, detour = resolvedDetour, detours = null)
        resolving.remove(key)
        return runtimeTag
    }

    private fun resolveGroupReferences(profileId: String, source: Outbound): Outbound? {
        if (source.type.lowercase() !in groupTypes) return source

        fun resolveGroupReference(reference: String): String? {
            if (isProtectedReference(profileId, reference)) return null
            val targetKey = resolveReference(profileId, reference)
                ?: return reference.takeIf(::isExternalRuntimeReference)
            val runtimeTag = resolveOutbound(targetKey)
            return runtimeTag?.takeUnless { targetKey in blockedOutbounds }
        }

        val candidates = source.outbounds.orEmpty().map { reference ->
            resolveGroupReference(reference) ?: return null
        }
        val default = source.default?.let { reference ->
            resolveGroupReference(reference) ?: return null
        }
        return source.copy(outbounds = candidates, default = default)
    }

    private fun isExternalRuntimeReference(reference: String): Boolean {
        return "::" !in reference && reference in externalRuntimeTags
    }

    private fun blockOutbound(key: Pair<String, String>): String? {
        resolving.remove(key)
        resolvedOutbounds.remove(key)
        blockedOutbounds.add(key)
        return null
    }
}

internal fun ConfigRepository.Companion.buildNodeTestInfosFromContexts(
    nodes: List<NodeUi>,
    loadContext: (String) -> ConfigRepositoryLatencyRuntimeContext?
): List<ConfigRepositoryNodeTestInfo> {
    return nodes.groupBy { it.sourceProfileId }.flatMap { (profileId, profileNodes) ->
        val context = loadContext(profileId) ?: return@flatMap emptyList()
        val outboundsByTag = context.outbounds.associateBy { it.tag }
        profileNodes.mapNotNull { node ->
            val outbound = outboundsByTag[node.name] ?: return@mapNotNull null
            ConfigRepositoryNodeTestInfo(
                outbound = outbound,
                nodeId = node.id,
                profileId = profileId,
                dnsConfig = context.dnsConfig,
                allOutbounds = context.outbounds
            )
        }
    }
}

internal fun ConfigRepository.Companion.applyLatencyResultsToNodes(
    nodes: List<NodeUi>,
    results: Map<String, SavedNodeLatency>
): List<NodeUi> {
    if (results.isEmpty()) return nodes
    return nodes.map { node ->
        val latency = results[node.id] ?: return@map node
        node.copy(latencyMs = latency.latencyMs, latencyTestMethod = latency.testMethod, latencyTestedAt = latency.testedAt.takeIf { it > 0L })
    }
}

internal val ROUTE_GROUP_AUTO_TAG_SUFFIX = "#AUTO"

internal val RUNTIME_RELOAD_POLL_INTERVAL_MS = 250L
internal val RUNTIME_RELOAD_TIMEOUT_MS = 30_000L
internal val MANUAL_HOT_SWITCH_CONFIRMATION_TIMEOUT_MS = 3_000L
internal val AUTO_GROUP_RESOLUTION_TIMEOUT_MS = 10_000L

internal fun ConfigRepository.Companion.resolveOutboundServerAddressStrategy(
    strategy: DnsStrategy,
    ipVersionMode: IpVersionMode
): String {
    return ipVersionMode.resolveDnsStrategy(strategy)
}

/**
 * 直连 DNS：双栈下 AUTO 映射为 ipv4_only，避免无 IPv6 出口时国内站 AAAA 直连失败。
 * 用户显式选择 PREFER_IPV4/PREFER_IPV6 等时仍按原规则解析。
 */
internal fun ConfigRepository.Companion.resolveDirectDnsStrategy(
    strategy: DnsStrategy,
    ipVersionMode: IpVersionMode
): String {
    if (ipVersionMode == IpVersionMode.DUAL_STACK && strategy == DnsStrategy.AUTO) {
        return "ipv4_only"
    }
    return ipVersionMode.resolveDnsStrategy(strategy)
}

internal fun ConfigRepository.Companion.buildOutboundServerAddressStrategyLog(
    scope: String,
    strategy: DnsStrategy,
    ipVersionMode: IpVersionMode,
    resolvedStrategy: String
): String {
    return "INFO [CFG] outbound_server_domain_resolver scope=$scope " +
        "serverAddressStrategy=${strategy.name} " +
        "ipVersionMode=${ipVersionMode.name} " +
        "strategy=$resolvedStrategy"
}

internal val ROUTE_GROUP_AUTO_TEST_INTERVAL = "30m"

// detour-auto 前置组单独 10m（省电，刘 2026-12-23 定）：前置失败时内核 urltest 能自愈切换
// （健康信号触发的主动切换是第一道，见 handleActiveOutboundFailure）；
// 路由组仍 30m。Part8 与 Statics1 两条合成路径必须同用此常量。
internal val DETOUR_AUTO_TEST_INTERVAL = "10m"

internal val ROUTE_GROUP_AUTO_TEST_TOLERANCE = 50

internal val PARALLEL_CONCURRENCY = 8

internal val SUBSCRIPTION_FAILURE_THRESHOLD = 1

internal val SUBSCRIPTION_CIRCUIT_BREAKER_WINDOW_MS = 10 * 60 * 1000L

internal val SUBSCRIPTION_RESPONSE_MAX_BYTES = 1024 * 1024L

internal val CONFIG_CACHE_EXPIRY_MS = 30 * 60 * 1000L

internal val CONFIG_CACHE_CLEANUP_INTERVAL_MINUTES = 30L

internal val REGEX_TRAFFIC = Regex("([\\d.]+)\\s*([KMGTPE]?)B?")

internal val REGEX_KV_PAIRS =
    Regex("(?i)\\b(upload|download|total|expire)\\b\\s*[:=]\\s*\"?([^,;\\s\\n\\r}]+)\"?")

internal val REGEX_SUBSCRIPTION_USERINFO = Regex("(?i)subscription[-_]userinfo\\s*[:=]\\s*\"?([^\"\\n\\r]+)\"?")

internal val REGEX_TOTAL = Regex("TOT:([\\d.]+[KMGTPE]?)B?")

internal val REGEX_EXPIRE_DATE = Regex("Expires:(\\d{4}-\\d{2}-\\d{2})")

internal val REGEX_TRAFFIC_VALUE = Regex("([\\d.]+[KMGTPE]?)B?")

internal val REGEX_REMAINING =
    Regex("(?i)(remaining|balance)\\s*[:=]?\\s*([\\d.]+\\s*[KMGTPE]?)\\s*B?")

internal val REGEX_EXPIRE = Regex("(?i)(expiry|expires?|expire)\\s*[:=]?\\s*([^\\s,;]+)")

internal val REGEX_SANITIZE_UUID = Regex("(?i)uuid\\s*[:=]\\s*[^\\\\n]+")

internal val REGEX_SANITIZE_PASSWORD = Regex("(?i)password\\s*[:=]\\s*[^\\\\n]+")

internal val REGEX_SANITIZE_TOKEN = Regex("(?i)token\\s*[:=]\\s*[^\\\\n]+")

internal val REGEX_WHITESPACE_DASH = Regex("[\\s\\-_]")

internal val REGEX_RULE_SET_JSON_KEYS = Regex("\"(version|rules|rule_set|type|tag|path|url|payload)\"\\s*:")

internal val REGEX_RULE_SET_TEXT_LINE = Regex(
    "^(payload:|rules:|type:|version:|mode:|tag:|-\\s+|" +
        "[a-z0-9*._-]+\\.[a-z]{2,}|[a-z0-9*._-]+/[a-z0-9*._/-]+|[0-9a-f:.]+/[0-9]{1,3})",
    RegexOption.IGNORE_CASE
)

internal val REGEX_RULE_SET_ERROR_TEXT = Regex(
    "^(error|forbidden|not found|404|403|401|429|500|access denied|" +
        "invalid request|too many requests|rate limit|rate limited)\\b",
    RegexOption.IGNORE_CASE
)

internal val RULE_SET_BINARY_MAGIC = "SRS"

internal val RULE_SET_MIN_SIZE_BYTES = 10L

internal val RULE_SET_SNIFF_BYTES = 512

internal val RULE_SET_TEXT_PARSE_LIMIT_BYTES = 256 * 1024L

internal val RULE_SET_IP_THRESHOLD = 0.6

internal val IP_DNS_QUERY_TYPES = listOf("A", "AAAA")

internal val REGEX_IP_CIDR = Regex("^((25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)\\.){3}" +
    "(25[0-5]|2[0-4][0-9]|[01]?[0-9][0-9]?)/([0-9]|[1-2][0-9]|3[0-2])\$")

internal val REGEX_DOMAIN_LINE = Regex("^[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?(\\." +
    "[a-zA-Z0-9]([a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?)*\\.[a-zA-Z]{2,}\$")

internal val TYPE_SAVED_PROFILES_DATA = object : TypeToken<SavedProfilesData>() {}.type

internal val TYPE_OUTBOUND_LIST = object : TypeToken<List<Outbound>>() {}.type

internal val REGEX_HTML_SUBSCRIPTION_INPUT = Regex(
    """<input[^>]+id=["']sub_url["'][^>]*>""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)

internal val REGEX_HTML_INPUT_VALUE = Regex(
    """value=["']([^"']+)["']""",
    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
)

// 订阅 UA 自动推算：旧 UA（ClashMeta/1.18.0 等）会被机场面板/WAF 直接 403，
// 硬编码版本号几个月后又变旧。锚点为 2027-01-01 核实的真实版本，之后按
// 上游发版节奏推算 patch 号（2027-01-01 按上游 release 日期核验：
// mihomo 近期约 22 天/个，sing-box 1.14.x 近期约 5 天/个，推算取 6 天/个留余量，
// 避免报出还没发布的版本号）；
// 推算封顶，避免长期不更新 App 时报出不存在的夸张版本号。
// 前 3 个必须跨家族（mihomo + sing-box），因为单次拉取最多试 3 个。
internal const val UA_ANCHOR_EPOCH_DAY = 20819L // 2027-01-01
internal const val MIHOMO_UA_BASE_PATCH = 36 // 1.19.36（2026-12-24 发布）
internal const val SING_BOX_UA_BASE_PATCH = 13 // 1.14.13（2026-12-31 发布）

internal fun resolveUaPatch(
    basePatch: Int,
    nowMs: Long,
    daysPerPatch: Long,
    maxAdvance: Int
): Int {
    val elapsedDays = nowMs / 86_400_000L - UA_ANCHOR_EPOCH_DAY
    if (elapsedDays <= 0L) return basePatch
    val advance = (elapsedDays / daysPerPatch).coerceAtMost(maxAdvance.toLong())
    return basePatch + advance.toInt()
}

internal fun buildUserAgents(nowMs: Long): List<String> {
    val mihomoVersion = "1.19." + resolveUaPatch(MIHOMO_UA_BASE_PATCH, nowMs, 22L, 12)
    val singBoxVersion = "1.14." + resolveUaPatch(SING_BOX_UA_BASE_PATCH, nowMs, 6L, 12)
    return listOf(
        "ClashMeta/$mihomoVersion; mihomo/$mihomoVersion",
        "clash.meta/$mihomoVersion",
        "sing-box/$singBoxVersion",
        "SFA (sing-box $singBoxVersion; language zh_CN)",
        "ClashMeta/1.18.0"
    )
}

// 每次访问按当前日期推算，不缓存旧版本号。
internal val USER_AGENTS: List<String> get() = buildUserAgents(System.currentTimeMillis())

internal val DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG = "dns-bootstrap"

internal fun ConfigRepository.Companion.shouldActivateCreatedNode(activeProfileId: String?): Boolean {
    return activeProfileId == null
}

internal fun ConfigRepository.Companion.resolveManualProfileTarget(
    nodes: List<NodeUi>,
    rememberedNodeId: String?,
    autoSelectionEnabled: Boolean
): NodeUi? {
    val candidates = nodes.filter { node ->
        !node.meteredProtected && (!autoSelectionEnabled || node.autoSelectionEligible)
    }
    return candidates.firstOrNull { it.id == rememberedNodeId }
        ?: candidates.minByOrNull(NodeUi::id)
        ?: nodes.firstOrNull { it.id == rememberedNodeId }
        ?: nodes.minByOrNull(NodeUi::id)
}

/**
 * 节点端点指纹 ID（item 2/6，替代旧的 profileId|tag 方案）。
 *
 * 旧方案 stableNodeId(profileId, tag) 把显示名（tag）当成身份：改名、订阅刷新改 tag
 * 都会丢掉延迟记录、记住的选择等按 ID 存的状态。新方案只用端点属性做身份，tag 纯展示。
 *
 * 规范字符串（字段顺序固定，改动即改变全部节点 ID；缺失值记为空串）：
 *  0 固定前缀 "outbound"
 *  1 type（小写）  2 server（去空白、小写）  3 server_port
 *  4 uuid  5 password  6 security/cipher  7 method  8 flow  9 encryption
 *  10 alter_id  11 packet_encoding  12 plugin  13 plugin_opts
 *  14 user  15 username  16 version
 *  17 tls.enabled  18 tls.server_name（SNI） 19 tls.insecure
 *  20 tls.alpn（排序后逗号连接） 21 tls.min_version  22 tls.max_version
 *  23 tls.cipher_suites（排序） 24 tls.curve_preferences（排序）
 *  25 tls.utls.fingerprint  26 tls.reality.enabled  27 tls.reality.public_key
 *  28 tls.reality.short_id  29 tls.ech.enabled  30 tls.ech.query_server_name
 *  31 transport.type  32 transport.path  33 transport.method
 *  34 transport.host（排序） 35 transport.service_name
 *  36 transport.headers（按 key 排序，k=v 逗号连接） 37 transport.idle_timeout
 *  38 transport.ping_timeout  39 （原 transport.mode，XHTTP 已移除，保留空槽防指纹漂移）
 *  40 obfs.type  41 obfs.password
 *  42 network（排序） 43 server_ports（排序） 44 path  45 headers（按 key 排序）
 *  46 hysteria2: up / down / up_mbps / down_mbps / auth / auth_str
 *  47 congestion_control  48 quic
 *  49 wireguard: local_address（排序） 50 private_key（排序）
 *  51 peers（每项 server:port:public_key:pre_shared_key:allowed_ips（排序），
 *     多项排序后分号连接）
 * 不参与：tag（显示名）、detour（路由引用，用 tag 寻址，计入会重新引入 tag 依赖）、
 * 本地绑定/超时/域名解析等与对端身份无关的字段。
 * 构造：字段以 '\n' 连接后 SHA-256，取前 16 字节，按 RFC 4122 v4 置位后拼成 UUID
 * 字符串，与旧 ID 同为 UUID 形态，各存储可沿用字符串 key。
 */
internal fun ConfigRepository.Companion.buildNodeFingerprintCanonicalString(outbound: Outbound): String {
    val tls = outbound.tls
    val reality = tls?.reality
    val utls = tls?.utls
    val ech = tls?.ech
    val transport = outbound.transport
    val obfs = outbound.obfs
    return listOf(
        "outbound",
        outbound.type.trim().lowercase(),
        outbound.server?.trim()?.lowercase().orEmpty(),
        outbound.serverPort?.toString().orEmpty(),
        outbound.uuid?.trim().orEmpty(),
        outbound.password?.trim().orEmpty(),
        outbound.security?.trim().orEmpty(),
        outbound.method?.trim().orEmpty(),
        outbound.flow?.trim().orEmpty(),
        outbound.encryption?.trim().orEmpty(),
        outbound.alterId?.toString().orEmpty(),
        outbound.packetEncoding?.trim().orEmpty(),
        outbound.plugin?.trim().orEmpty(),
        outbound.pluginOpts?.trim().orEmpty(),
        outbound.user?.trim().orEmpty(),
        outbound.username?.trim().orEmpty(),
        outbound.version?.toString().orEmpty(),
        tls?.enabled?.toString().orEmpty(),
        tls?.serverName?.trim().orEmpty(),
        tls?.insecure?.toString().orEmpty(),
        tls?.alpn.fingerprintList().orEmpty(),
        tls?.minVersion?.trim().orEmpty(),
        tls?.maxVersion?.trim().orEmpty(),
        tls?.cipherSuites.fingerprintList().orEmpty(),
        tls?.curvePreferences.fingerprintList().orEmpty(),
        utls?.fingerprint?.trim().orEmpty(),
        reality?.enabled?.toString().orEmpty(),
        reality?.publicKey?.trim().orEmpty(),
        reality?.shortId?.trim().orEmpty(),
        ech?.enabled?.toString().orEmpty(),
        ech?.queryServerName?.trim().orEmpty(),
        transport?.type?.trim().orEmpty(),
        transport?.path?.trim().orEmpty(),
        transport?.method?.trim().orEmpty(),
        transport?.host.fingerprintList().orEmpty(),
        transport?.serviceName?.trim().orEmpty(),
        transport?.headers.fingerprintMap().orEmpty(),
        transport?.idleTimeout?.trim().orEmpty(),
        transport?.pingTimeout?.trim().orEmpty(),
        "", // 原 transport.mode 槽位：XHTTP 已移除，保留空串防节点指纹 ID 漂移
        obfs?.type?.trim().orEmpty(),
        obfs?.password?.trim().orEmpty(),
        outbound.network.fingerprintList(),
        outbound.serverPorts.fingerprintList(),
        outbound.path?.trim().orEmpty(),
        outbound.headers.fingerprintMap(),
        outbound.up?.toString().orEmpty(),
        outbound.down?.toString().orEmpty(),
        outbound.upMbps?.toString().orEmpty(),
        outbound.downMbps?.toString().orEmpty(),
        outbound.auth?.trim().orEmpty(),
        outbound.authStr?.trim().orEmpty(),
        outbound.congestionControl?.trim().orEmpty(),
        outbound.quic?.toString().orEmpty(),
        outbound.localAddress.fingerprintList(),
        outbound.privateKey.fingerprintList(),
        outbound.peers.fingerprintWireGuardPeers()
    ).joinToString("\n")
}

internal fun ConfigRepository.Companion.nodeFingerprintId(outbound: Outbound): String {
    return sha256ToUuid(buildNodeFingerprintCanonicalString(outbound))
}

/**
 * WireGuard endpoint 的指纹 ID：与 outbound 共用“端点属性定身份”的规则，
 * 字段为 type / address（排序）/ private_key（排序）/ listen_port / peers。
 * tag 不参与。private_key 只进 SHA-256，不落盘、不进日志。
 */
internal fun ConfigRepository.Companion.nodeFingerprintId(endpoint: Endpoint): String {
    val canonical = listOf(
        "endpoint",
        endpoint.type.trim().lowercase(),
        endpoint.address.fingerprintList(),
        endpoint.privateKey?.trim().orEmpty(),
        endpoint.listenPort?.toString().orEmpty(),
        endpoint.peers.fingerprintWireGuardPeers()
    ).joinToString("\n")
    return sha256ToUuid(canonical)
}

/** 旧 ID 构造（"profileId|tag" 的 nameUUID），仅供一次性迁移把旧 key 映射到新指纹；新代码禁止使用。 */
internal fun ConfigRepository.Companion.legacyNodeId(profileId: String, outboundTag: String): String {
    val key = "$profileId|$outboundTag"
    return UUID.nameUUIDFromBytes(key.toByteArray(Charsets.UTF_8)).toString()
}

private fun sha256ToUuid(canonical: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
    val raw = digest.copyOfRange(0, 16)
    raw[6] = (raw[6].toInt() and 0x0f or 0x40).toByte()
    raw[8] = (raw[8].toInt() and 0x3f or 0x80).toByte()
    val buffer = ByteBuffer.wrap(raw)
    return UUID(buffer.long, buffer.long).toString()
}

private fun List<String>?.fingerprintList(): String =
    this.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.sorted().joinToString(",")

private fun Map<String, String>?.fingerprintMap(): String =
    this.orEmpty().entries.sortedBy { it.key }.joinToString(",") { "${it.key.trim()}=${it.value.trim()}" }

private fun List<WireGuardPeer>?.fingerprintWireGuardPeers(): String =
    this.orEmpty().map { peer ->
        listOf(
            peer.server?.trim()?.lowercase().orEmpty(),
            peer.serverPort?.toString().orEmpty(),
            peer.publicKey?.trim().orEmpty(),
            peer.preSharedKey?.trim().orEmpty(),
            peer.allowedIps.fingerprintList()
        ).joinToString(":")
    }.sorted().joinToString(";")

internal fun ConfigRepository.Companion.buildRouteGroupAutoTag(groupTag: String): String {
    return "$groupTag$ROUTE_GROUP_AUTO_TAG_SUFFIX"
}

internal fun ConfigRepository.Companion.buildProfileRouteTag(profileId: String, profileName: String): String {
    val readableName = profileName.trim().ifBlank { "Profile" }
    return "P:$readableName#$profileId"
}

internal fun ConfigRepository.Companion.resolveRunLogLevel(captureMode: TrafficCaptureMode): String =
    if (captureMode == TrafficCaptureMode.ROOT_TRANSPARENT) "debug" else "info"

internal fun ConfigRepository.Companion.buildConfigWithOutboundsPreservingProfileSettings(
    existingConfig: SingBoxConfig?,
    outbounds: List<Outbound>
): SingBoxConfig {
    return existingConfig?.copy(outbounds = outbounds) ?: SingBoxConfig(outbounds = outbounds)
}

internal fun ConfigRepository.Companion.isSubscriptionContentLengthTooLarge(contentLength: Long): Boolean {
    return contentLength > SUBSCRIPTION_RESPONSE_MAX_BYTES
}

internal fun ConfigRepository.Companion.readSubscriptionResponseBody(responseBody: ResponseBody): String {
    val contentLength = responseBody.contentLength()
    require(!isSubscriptionContentLengthTooLarge(contentLength)) {
        "Subscription response body is too large: $contentLength bytes"
    }

    val charset = responseBody.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
    val output = ByteArrayOutputStream(
        contentLength.takeIf { it in 0..SUBSCRIPTION_RESPONSE_MAX_BYTES }?.toInt() ?: 8192
    )
    var totalBytes = 0L
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

    responseBody.byteStream().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            totalBytes += read
            require(totalBytes <= SUBSCRIPTION_RESPONSE_MAX_BYTES) {
                "Subscription response body exceeds $SUBSCRIPTION_RESPONSE_MAX_BYTES bytes"
            }
            output.write(buffer, 0, read)
        }
    }

    return output.toString(charset.name())
}

internal fun ConfigRepository.Companion.writeTextFileAtomically(targetFile: File, content: String) {
    targetFile.parentFile?.mkdirs()
    val tempFile = createSiblingTempFile(targetFile)

    try {
        // rename 前先 fsync 临时文件、rename 后 fsync 父目录：旧实现只
        // writeText + rename，断电/崩溃时目录项已指向新文件但数据页未
        // 落盘，目标文件可被截断成空/半截。fsync 失败直接上抛，不把
        // 没落盘的写当成功。
        FileOutputStream(tempFile).use { output ->
            output.write(content.toByteArray(Charsets.UTF_8))
            output.flush()
            output.fd.sync()
        }
        moveTempFileIntoPlace(tempFile, targetFile)
        syncParentDirectory(targetFile)
    } finally {
        if (tempFile.isFile && !tempFile.delete()) {
            Log.w(TAG, "Failed to delete config temp file: ${tempFile.absolutePath}")
        }
    }
}

/** fsync 目标文件所在目录，让 rename 的目录项变更落盘。尽力而为：失败只记日志。 */
internal fun ConfigRepository.Companion.syncParentDirectory(targetFile: File) {
    val parent = targetFile.absoluteFile.parentFile ?: return
    // JVM 单测 SDK_INT=0、API<21 无 Os：跳过目录 fsync（文件 fsync 已做）。
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return
    var fd: java.io.FileDescriptor? = null
    try {
        fd = Os.open(parent.absolutePath, OsConstants.O_RDONLY, 0)
        Os.fsync(fd)
    } catch (e: Exception) {
        Log.w(TAG, "Failed to fsync config directory: ${parent.absolutePath}", e)
    } finally {
        fd?.let { runCatching { Os.close(it) } }
    }
}

internal fun ConfigRepository.Companion.createSiblingTempFile(targetFile: File): File {
    targetFile.parentFile?.mkdirs()
    val prefix = "${targetFile.name.take(64)}.".takeIf { it.length >= 3 } ?: "tmp."
    return File.createTempFile(prefix, ".tmp", targetFile.parentFile)
}

internal fun ConfigRepository.Companion.moveTempFileIntoPlace(tempFile: File, targetFile: File) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
        moveTempFileWithFileApi(tempFile, targetFile)
        return
    }

    try {
        moveTempFileWithNio(tempFile, targetFile, atomic = true)
    } catch (_: IOException) {
        moveTempFileWithNio(tempFile, targetFile, atomic = false)
    }
}

@TargetApi(Build.VERSION_CODES.O)
internal fun ConfigRepository.Companion.moveTempFileWithNio(tempFile: File, targetFile: File, atomic: Boolean) {
    if (atomic) {
        Files.move(
            tempFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    } else {
        Files.move(
            tempFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING
        )
    }
}

internal fun ConfigRepository.Companion.moveTempFileWithFileApi(tempFile: File, targetFile: File) {
    if (targetFile.exists() && !targetFile.delete()) {
        throw IOException("Failed to delete old config file: ${targetFile.absolutePath}")
    }
    if (tempFile.renameTo(targetFile)) return

    tempFile.copyTo(targetFile, overwrite = true)
    if (!tempFile.delete()) {
        Log.w(TAG, "Failed to delete moved config temp file: ${tempFile.absolutePath}")
    }
}

internal fun ConfigRepository.Companion.sanitizeSelectorSafeOutbounds(
    outbounds: List<Outbound>,
    additionalTags: Set<String> = emptySet()
): List<Outbound> {
    // 迭代剔除：成员全被过滤变空、或只引用自身的分组整组删除，
    // 否则空组进内核校验会让整份配置生成失败。删组可能让上层组
    // 也变空，重复到不动点。
    var current = outbounds
    while (true) {
        val allOutboundTags = current.map { it.tag }.toSet() + additionalTags
        val sanitized = current.mapNotNull { outbound ->
            if (outbound.type == "selector" || outbound.type == "urltest" || outbound.type == "url-test") {
                val cleaned = sanitizeSelectorLikeOutbound(
                    outbound,
                    allOutboundTags - outbound.tag
                )
                if (cleaned.outbounds.isNullOrEmpty()) {
                    Log.w(TAG, "Dropping empty group outbound: ${outbound.tag}")
                    null
                } else {
                    cleaned
                }
            } else {
                outbound
            }
        }
        if (sanitized.size == current.size) return sanitized
        current = sanitized
    }
}

internal fun ConfigRepository.Companion.filterAutomaticGroupCandidates(
    outbounds: List<Outbound>,
    excludedNodeTags: Set<String>
): List<Outbound> {
    if (excludedNodeTags.isEmpty()) return outbounds
    return outbounds.map { outbound ->
        if (outbound.type == "urltest" || outbound.type == "url-test") {
            outbound.copy(outbounds = outbound.outbounds?.filterNot(excludedNodeTags::contains))
        } else {
            outbound
        }
    }
}

@Suppress("CyclomaticComplexMethod")
internal fun ConfigRepository.Companion.pruneUnreachableGroupOutbounds(
    outbounds: List<Outbound>,
    route: RouteConfig,
    dns: DnsConfig,
    endpoints: List<Endpoint> = emptyList()
): List<Outbound> {
    val groupTypes = setOf("selector", "urltest", "url-test")
    val groupsByTag = outbounds
        .filter { it.type in groupTypes }
        .associateBy { it.tag }
    if (groupsByTag.isEmpty()) return outbounds

    val reachableGroups = mutableSetOf<String>()
    val pendingGroups = mutableListOf<String>()
    fun enqueue(tag: String?) {
        if (!tag.isNullOrBlank() && tag in groupsByTag && reachableGroups.add(tag)) {
            pendingGroups.add(tag)
        }
    }

    enqueue(route.finalOutbound)
    route.rules.orEmpty().forEach { enqueue(it.outbound) }
    route.ruleSet.orEmpty().forEach { enqueue(it.downloadDetour) }
    dns.servers.orEmpty().forEach { enqueue(it.detour) }
    outbounds.filter { it.type !in groupTypes }.forEach { enqueue(it.detour) }
    endpoints.forEach { enqueue(it.detour) }

    while (pendingGroups.isNotEmpty()) {
        val group = groupsByTag.getValue(pendingGroups.removeAt(pendingGroups.lastIndex))
        group.outbounds.orEmpty().forEach(::enqueue)
        enqueue(group.detour)
    }

    val pruned = outbounds.filter { it.type !in groupTypes || it.tag in reachableGroups }
    if (pruned.size != outbounds.size) {
        val removedTags = outbounds.asSequence()
            .filter { it.type in groupTypes && it.tag !in reachableGroups }
            .map { it.tag }
            .toList()
        Log.i(TAG, "Pruned unreachable runtime groups: $removedTags")
    }
    return pruned
}

internal fun ConfigRepository.Companion.sanitizeSelectorLikeOutbound(outbound: Outbound, allOutboundTags: Set<String>): Outbound {
    val safeRefs = outbound.outbounds?.filter { allOutboundTags.contains(it) }.orEmpty()

    if (safeRefs.size != (outbound.outbounds?.size ?: 0)) {
        Log.w(TAG, "Filtered invalid refs in ${outbound.tag}: ${outbound.outbounds} -> $safeRefs")
    }

    return if (outbound.type == "selector") {
        val currentDefault = outbound.default
        val safeDefault = if (currentDefault != null && safeRefs.contains(currentDefault)) {
            currentDefault
        } else {
            safeRefs.firstOrNull()
        }
        outbound.copy(outbounds = safeRefs, default = safeDefault)
    } else {
        outbound.copy(outbounds = safeRefs, default = null)
    }
}

internal fun ConfigRepository.Companion.expandSharedUidPackageNames(
    packageNames: List<String>,
    resolveUid: (String) -> Int?,
    resolvePackages: (Int) -> List<String>
): List<String> {
    return packageNames.asSequence()
        .map(String::trim)
        .filter(String::isNotBlank)
        .flatMap { packageName ->
            val uid = runCatching { resolveUid(packageName) }.getOrNull()
            val sharedPackages = uid
                ?.let { runCatching { resolvePackages(it) }.getOrDefault(emptyList()) }
                .orEmpty()
            (sharedPackages + packageName).asSequence()
        }
        .map(String::trim)
        .filter(String::isNotBlank)
        .distinct()
        .toList()
}

internal val ConfigRepository.Companion.TAG get() = com.mubox.app.repository.TAG
internal val ConfigRepository.Companion.PLACEHOLDER_NODE_SERVERS get() = com.mubox.app.repository.PLACEHOLDER_NODE_SERVERS
internal val ConfigRepository.Companion.TAILSCALE_UNSUPPORTED_MESSAGE get() = com.mubox.app.repository.TAILSCALE_UNSUPPORTED_MESSAGE
internal val ConfigRepository.Companion.TOR_UNSUPPORTED_MESSAGE get() = com.mubox.app.repository.TOR_UNSUPPORTED_MESSAGE
internal val ConfigRepository.Companion.ROUTE_GROUP_AUTO_TAG_SUFFIX get() = com.mubox.app.repository.ROUTE_GROUP_AUTO_TAG_SUFFIX
internal val ConfigRepository.Companion.RUNTIME_RELOAD_POLL_INTERVAL_MS get() = com.mubox.app.repository.RUNTIME_RELOAD_POLL_INTERVAL_MS
internal val ConfigRepository.Companion.RUNTIME_RELOAD_TIMEOUT_MS get() = com.mubox.app.repository.RUNTIME_RELOAD_TIMEOUT_MS
internal val ConfigRepository.Companion.MANUAL_HOT_SWITCH_CONFIRMATION_TIMEOUT_MS get() = com.mubox.app.repository.MANUAL_HOT_SWITCH_CONFIRMATION_TIMEOUT_MS
internal val ConfigRepository.Companion.AUTO_GROUP_RESOLUTION_TIMEOUT_MS get() = com.mubox.app.repository.AUTO_GROUP_RESOLUTION_TIMEOUT_MS
internal val ConfigRepository.Companion.ROUTE_GROUP_AUTO_TEST_INTERVAL get() = com.mubox.app.repository.ROUTE_GROUP_AUTO_TEST_INTERVAL
internal val ConfigRepository.Companion.ROUTE_GROUP_AUTO_TEST_TOLERANCE get() = com.mubox.app.repository.ROUTE_GROUP_AUTO_TEST_TOLERANCE
internal val ConfigRepository.Companion.PARALLEL_CONCURRENCY get() = com.mubox.app.repository.PARALLEL_CONCURRENCY
internal val ConfigRepository.Companion.SUBSCRIPTION_FAILURE_THRESHOLD get() = com.mubox.app.repository.SUBSCRIPTION_FAILURE_THRESHOLD
internal val ConfigRepository.Companion.SUBSCRIPTION_CIRCUIT_BREAKER_WINDOW_MS get() = com.mubox.app.repository.SUBSCRIPTION_CIRCUIT_BREAKER_WINDOW_MS
internal val ConfigRepository.Companion.SUBSCRIPTION_RESPONSE_MAX_BYTES get() = com.mubox.app.repository.SUBSCRIPTION_RESPONSE_MAX_BYTES
internal val ConfigRepository.Companion.CONFIG_CACHE_EXPIRY_MS get() = com.mubox.app.repository.CONFIG_CACHE_EXPIRY_MS
internal val ConfigRepository.Companion.CONFIG_CACHE_CLEANUP_INTERVAL_MINUTES get() = com.mubox.app.repository.CONFIG_CACHE_CLEANUP_INTERVAL_MINUTES
internal val ConfigRepository.Companion.REGEX_TRAFFIC get() = com.mubox.app.repository.REGEX_TRAFFIC
internal val ConfigRepository.Companion.REGEX_KV_PAIRS get() = com.mubox.app.repository.REGEX_KV_PAIRS
internal val ConfigRepository.Companion.REGEX_SUBSCRIPTION_USERINFO get() = com.mubox.app.repository.REGEX_SUBSCRIPTION_USERINFO
internal val ConfigRepository.Companion.REGEX_TOTAL get() = com.mubox.app.repository.REGEX_TOTAL
internal val ConfigRepository.Companion.REGEX_EXPIRE_DATE get() = com.mubox.app.repository.REGEX_EXPIRE_DATE
internal val ConfigRepository.Companion.REGEX_TRAFFIC_VALUE get() = com.mubox.app.repository.REGEX_TRAFFIC_VALUE
internal val ConfigRepository.Companion.REGEX_REMAINING get() = com.mubox.app.repository.REGEX_REMAINING
internal val ConfigRepository.Companion.REGEX_EXPIRE get() = com.mubox.app.repository.REGEX_EXPIRE
internal val ConfigRepository.Companion.REGEX_SANITIZE_UUID get() = com.mubox.app.repository.REGEX_SANITIZE_UUID
internal val ConfigRepository.Companion.REGEX_SANITIZE_PASSWORD get() = com.mubox.app.repository.REGEX_SANITIZE_PASSWORD
internal val ConfigRepository.Companion.REGEX_SANITIZE_TOKEN get() = com.mubox.app.repository.REGEX_SANITIZE_TOKEN
internal val ConfigRepository.Companion.REGEX_WHITESPACE_DASH get() = com.mubox.app.repository.REGEX_WHITESPACE_DASH
internal val ConfigRepository.Companion.REGEX_RULE_SET_JSON_KEYS get() = com.mubox.app.repository.REGEX_RULE_SET_JSON_KEYS
internal val ConfigRepository.Companion.REGEX_RULE_SET_TEXT_LINE get() = com.mubox.app.repository.REGEX_RULE_SET_TEXT_LINE
internal val ConfigRepository.Companion.REGEX_RULE_SET_ERROR_TEXT get() = com.mubox.app.repository.REGEX_RULE_SET_ERROR_TEXT
internal val ConfigRepository.Companion.RULE_SET_BINARY_MAGIC get() = com.mubox.app.repository.RULE_SET_BINARY_MAGIC
internal val ConfigRepository.Companion.RULE_SET_MIN_SIZE_BYTES get() = com.mubox.app.repository.RULE_SET_MIN_SIZE_BYTES
internal val ConfigRepository.Companion.RULE_SET_SNIFF_BYTES get() = com.mubox.app.repository.RULE_SET_SNIFF_BYTES
internal val ConfigRepository.Companion.RULE_SET_TEXT_PARSE_LIMIT_BYTES get() = com.mubox.app.repository.RULE_SET_TEXT_PARSE_LIMIT_BYTES
internal val ConfigRepository.Companion.RULE_SET_IP_THRESHOLD get() = com.mubox.app.repository.RULE_SET_IP_THRESHOLD
internal val ConfigRepository.Companion.IP_DNS_QUERY_TYPES get() = com.mubox.app.repository.IP_DNS_QUERY_TYPES
internal val ConfigRepository.Companion.REGEX_IP_CIDR get() = com.mubox.app.repository.REGEX_IP_CIDR
internal val ConfigRepository.Companion.REGEX_DOMAIN_LINE get() = com.mubox.app.repository.REGEX_DOMAIN_LINE
internal val ConfigRepository.Companion.TYPE_SAVED_PROFILES_DATA get() = com.mubox.app.repository.TYPE_SAVED_PROFILES_DATA
internal val ConfigRepository.Companion.TYPE_OUTBOUND_LIST get() = com.mubox.app.repository.TYPE_OUTBOUND_LIST
internal val ConfigRepository.Companion.REGEX_HTML_SUBSCRIPTION_INPUT get() = com.mubox.app.repository.REGEX_HTML_SUBSCRIPTION_INPUT
internal val ConfigRepository.Companion.REGEX_HTML_INPUT_VALUE get() = com.mubox.app.repository.REGEX_HTML_INPUT_VALUE
internal val ConfigRepository.Companion.USER_AGENTS get() = com.mubox.app.repository.USER_AGENTS
internal val ConfigRepository.Companion.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG get() = com.mubox.app.repository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
