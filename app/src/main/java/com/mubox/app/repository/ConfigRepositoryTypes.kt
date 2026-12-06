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
    // 服务器明确说内容未变（304）或内容哈希与已存一致：调用方应跳过解析/重建全套。
    val notModified: Boolean = false,
    // 本次成功响应带回的条件值（供调用方持久化；304 / 哈希命中时为空）。
    val etag: String? = null,
    val lastModified: String? = null,
    val contentHash: String? = null
)

/** 订阅条件请求记忆（ETag / Last-Modified / 内容哈希），只以拆散的字符串进 MMKV。 */
internal data class SubscriptionConditional(
    val etag: String? = null,
    val lastModified: String? = null,
    val contentHash: String? = null
)

/** fetchAndParseSubscription 的显式返回：拉到内容，或明确未变化（不用 null 冒充）。 */
internal sealed interface SubscriptionFetchOutcome {
    data class Fetched(val result: ConfigRepositoryFetchResult) : SubscriptionFetchOutcome
    object NotModified : SubscriptionFetchOutcome
}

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
