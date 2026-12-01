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
    val parsedButNoValidNodes: Boolean = false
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
