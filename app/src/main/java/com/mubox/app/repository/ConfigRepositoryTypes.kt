package com.mubox.app.repository

import com.mubox.app.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ConfigRepositoryNodeTestInfo(
    val outbound: Outbound,
    val nodeId: String,
    val profileId: String,
    val dnsConfig: DnsConfig?,
    val allOutbounds: List<Outbound>
)

data class ConfigRepositoryLatencyRuntimeContext(
    val outbounds: List<Outbound>,
    val dnsConfig: DnsConfig?
)

data class ConfigRepositoryRuntimeOutboundResolution(
    val outbounds: List<Outbound>,
    val runtimeTags: Map<Pair<String, String>, String>
)

data class SavedNodeLatency(
    val latencyMs: Long,
    val testedAt: Long,
    val testMethod: LatencyTestMethod? = null
)

data class ConfigRepositorySubscriptionAttemptContext(
    val host: String,
    val userAgent: String,
    val isRemembered: Boolean
)

/**
 * 订阅条件请求缓存状态（item 1/6）：与订阅 URL 一一对应（键为 URL 的 SHA-256），
 * 存于 subscription_cache MMKV；无数据库迁移，老版本无此数据时返回 null，走现有行为。
 * 仅在解析成功（或 304 / 哈希未变）后更新；任何失败都不改写，永不拿坏数据覆盖好数据。
 */
data class SubscriptionCacheState(
    val eTag: String? = null,
    val lastModified: String? = null,
    val contentHash: String? = null
)

/**
 * fetchAndParseSubscription 的结果：304 / 内容哈希未变时返回 [NotModified]，
 * 调用方必须直接跳过重建与 VPN 重载；[Unavailable] 表示所有 UA 尝试均无可用结果。
 */
sealed class SubscriptionFetchOutcome {
    data class Fetched(val result: ConfigRepositoryFetchResult) : SubscriptionFetchOutcome()
    object NotModified : SubscriptionFetchOutcome()
    object Unavailable : SubscriptionFetchOutcome()
}

data class ConfigRepositoryFetchResult(
    val config: SingBoxConfig,
    val userInfo: ConfigRepository.SubscriptionUserInfo?,
    val subscriptionName: String? = null
)

data class ConfigRepositorySubscriptionAttemptResult(
    val fetchResult: ConfigRepositoryFetchResult? = null,
    val shouldStopFallback: Boolean = false,
    val terminalError: Exception? = null,
    // 本次已解析出配置，但其中没有瘦身版可用的节点（只剩分组选择器等）。
    val parsedButNoValidNodes: Boolean = false,
    // 服务端 304 或响应体 SHA-256 与已存哈希一致：内容未变，调用方必须跳过重建与 VPN 重载。
    val notModified: Boolean = false,
    // 本次响应的校验器与内容哈希（304 时无 body，contentHash 为 null；失败时全部为 null）。
    val responseETag: String? = null,
    val responseLastModified: String? = null,
    val responseContentHash: String? = null,
    val httpStatusCode: Int? = null,
    val retryAfterSeconds: Long? = null
)

data class ConfigRepositoryRunOutboundsContext(
    val outbounds: List<Outbound>,
    val selectorTag: String,
    val nodeTagResolver: (String?) -> String?,
    val ruleNodeTagResolver: (String?) -> String?,
    val nodeTagMap: Map<String, String>,
    val disallowedProtectedTags: Set<String> = emptySet(),
    val explicitlyRoutedProtectedNodeIds: Set<String> = emptySet(),
    val routeOnlyProtectedNodeIds: Set<String> = emptySet()
)

data class ConfigRepositoryOutboundSemanticContext(
    val selectorTag: String,
    val outbounds: List<Outbound>,
    val profiles: List<ProfileUi>,
    val nodeTagResolver: (String?) -> String?
)

data class ConfigRepositoryFakeIpRanges(
    val inet4Range: String,
    val inet6Range: String
)
