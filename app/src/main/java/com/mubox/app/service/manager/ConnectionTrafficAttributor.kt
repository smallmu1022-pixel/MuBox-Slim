package com.mubox.app.service.manager

import com.mubox.app.repository.AppTrafficRoute
import com.mubox.app.repository.RuntimeNodeRef

internal data class ConnectionTrafficEventData(
    val type: Int,
    val id: String,
    val tags: List<String> = emptyList(),
    val uploadDelta: Long = 0L,
    val downloadDelta: Long = 0L,
    val uid: Int? = null,
    val packageNames: List<String> = emptyList(),
    val inbound: String? = null,
    val network: String? = null,
    val protocol: String? = null,
    val source: String? = null,
    val outbound: String? = null,
    val fromOutbound: String? = null,
    val chain: List<String> = emptyList(),
    val routeRule: String? = null,
    val destination: String? = null,
    val domain: String? = null,
    val routeRuleSemantic: String = "unknown",
    val attributionStatus: String = "unknown"
)

internal data class AttributedConnectionTraffic(
    val targets: Set<RuntimeNodeRef>,
    val uploadDelta: Long,
    val downloadDelta: Long,
    /** 该连接归属的应用包名；拿不到进程信息时为 null（记到“未归属”）。 */
    val packageName: String? = null,
    /** 该连接走代理 / 直连 / 无法判定。按连接的最终出站判定，不按节点名猜。 */
    val route: AppTrafficRoute = AppTrafficRoute.UNKNOWN
)

internal object ConnectionTrafficEventReader {
    @Suppress("CognitiveComplexMethod")
    fun read(events: io.nekohasekai.libbox.ConnectionEvents): List<ConnectionTrafficEventData> {
        val iterator = events.iterator()
        return buildList {
            while (iterator.hasNext()) {
                val event = iterator.next()
                if (event != null) {
                    val connection = event.connection
                    val id = event.id?.takeIf(String::isNotBlank)
                        ?: connection?.id?.takeIf(String::isNotBlank)
                    if (id != null) {
                        val chain = readIterator(runCatching { connection?.chain() }.getOrNull())
                        val outbound = runCatching { connection?.outbound }.getOrNull()?.takeIf(String::isNotBlank)
                        val fromOutbound = runCatching { connection?.fromOutbound }.getOrNull()
                            ?.takeIf(String::isNotBlank)
                        val processInfo = runCatching { connection?.processInfo }.getOrNull()
                        val routeRule = runCatching { connection?.rule }.getOrNull()?.takeIf(String::isNotBlank)
                        add(
                            ConnectionTrafficEventData(
                                type = event.type,
                                id = id,
                                tags = buildList {
                                    outbound?.let(::add)
                                    fromOutbound?.let(::add)
                                    addAll(chain)
                                }.distinct(),
                                uploadDelta = event.uplinkDelta,
                                downloadDelta = event.downlinkDelta,
                                uid = runCatching { processInfo?.userID }.getOrNull()?.takeIf { it > 0 },
                                packageNames = readIterator(
                                    runCatching { processInfo?.packageNames() }.getOrNull()
                                ),
                                inbound = runCatching { connection?.inbound }.getOrNull()
                                    ?.takeIf(String::isNotBlank),
                                network = runCatching { connection?.network }.getOrNull()
                                    ?.takeIf(String::isNotBlank),
                                protocol = runCatching { connection?.protocol }.getOrNull()
                                    ?.takeIf(String::isNotBlank),
                                source = runCatching { connection?.source }.getOrNull()
                                    ?.takeIf(String::isNotBlank),
                                outbound = outbound,
                                fromOutbound = fromOutbound,
                                chain = chain,
                                routeRule = routeRule,
                                destination = runCatching { connection?.destination }.getOrNull()
                                    ?.takeIf(String::isNotBlank),
                                domain = runCatching { connection?.domain }.getOrNull()?.takeIf(String::isNotBlank),
                                routeRuleSemantic = classifyRouteRuleSemantic(routeRule),
                                attributionStatus = if (processInfo != null) "attributed" else "unknown"
                            )
                        )
                    }
                }
            }
        }
    }

    private fun readIterator(iterator: io.nekohasekai.libbox.StringIterator?): List<String> {
        iterator ?: return emptyList()
        return buildList {
            while (iterator.hasNext()) {
                iterator.next()?.takeIf(String::isNotBlank)?.let(::add)
            }
        }.distinct()
    }

    internal fun classifyRouteRuleSemantic(rule: String?): String {
        val value = rule?.lowercase().orEmpty()
        return when {
            value.isBlank() -> "unknown"
            "package_name" in value || "process_name" in value || "user_id" in value -> "user_app_rule"
            "rule_set" in value -> "user_rule_set"
            "ip_is_private" in value || "private" in value -> "private_network"
            "icmp" in value -> "icmp"
            "final" in value -> "fallback_final"
            else -> "unknown"
        }
    }
}

/** 按连接的真实 outbound 与 chain 归属流量，不读取界面当前节点。 */
internal class ConnectionTrafficAttributor {
    private val targetsByConnectionId = mutableMapOf<String, Set<RuntimeNodeRef>>()
    private val packageByConnectionId = mutableMapOf<String, String>()
    private val routeByConnectionId = mutableMapOf<String, AppTrafficRoute>()

    fun apply(
        reset: Boolean,
        events: List<ConnectionTrafficEventData>,
        runtimeMappings: Map<String, RuntimeNodeRef>
    ): List<AttributedConnectionTraffic> {
        if (reset) {
            targetsByConnectionId.clear()
            packageByConnectionId.clear()
            routeByConnectionId.clear()
        }
        return buildList {
            events.forEach { event ->
                val targets = resolveTargets(event, runtimeMappings)
                val packageName = resolvePackageName(event)
                val route = resolveRoute(event, targets)
                val upload = event.uploadDelta.coerceAtLeast(0L)
                val download = event.downloadDelta.coerceAtLeast(0L)
                if (upload > 0L || download > 0L) {
                    add(
                        AttributedConnectionTraffic(
                            targets = targets,
                            uploadDelta = upload,
                            downloadDelta = download,
                            packageName = packageName,
                            route = route
                        )
                    )
                }
                if (event.type == EVENT_CLOSED) {
                    targetsByConnectionId.remove(event.id)
                    packageByConnectionId.remove(event.id)
                    routeByConnectionId.remove(event.id)
                }
            }
        }
    }

    /**
     * 连接归属的应用包名。UPDATE 事件可能不带进程信息，沿用该连接第一次
     * 出现时记下的包名（和 targetsByConnectionId 同一套做法）。
     */
    private fun resolvePackageName(event: ConnectionTrafficEventData): String? {
        val current = event.packageNames.firstOrNull()?.takeIf { it.isNotBlank() }
        if (current != null) {
            packageByConnectionId[event.id] = current
        }
        return current ?: packageByConnectionId[event.id]
    }

    /**
     * 直连 / 代理判定（按连接的最终出站，不按节点名猜）：
     * - 出站是 direct（outbound / chain / tags 里有 direct）→ 直连。
     *   判定式和 DirectConnectionIncidentHistory 里现成的直连定义一致。
     * - 否则能解析到代理节点 → 代理。
     * - 两者都不是（dns-out、block 等）→ 无法判定，记到“未归属”，不硬猜。
     * UPDATE 事件不带路由信息时沿用该连接记下的判定。
     */
    private fun resolveRoute(
        event: ConnectionTrafficEventData,
        targets: Set<RuntimeNodeRef>
    ): AppTrafficRoute {
        val hasRoutingInfo = event.tags.isNotEmpty() ||
            !event.outbound.isNullOrBlank() ||
            event.chain.isNotEmpty()
        if (!hasRoutingInfo) {
            return routeByConnectionId[event.id] ?: AppTrafficRoute.UNKNOWN
        }
        val route = when {
            event.outbound == "direct" || "direct" in event.chain || "direct" in event.tags ->
                AppTrafficRoute.DIRECT
            targets.isNotEmpty() -> AppTrafficRoute.PROXY
            else -> AppTrafficRoute.UNKNOWN
        }
        routeByConnectionId[event.id] = route
        return route
    }

    fun resolveTargets(
        event: ConnectionTrafficEventData,
        runtimeMappings: Map<String, RuntimeNodeRef>
    ): Set<RuntimeNodeRef> {
        val resolvedTargets = event.tags.asSequence()
            .mapNotNull(runtimeMappings::get)
            .distinctBy(RuntimeNodeRef::nodeId)
            .toSet()
        if (resolvedTargets.isNotEmpty()) {
            targetsByConnectionId[event.id] = resolvedTargets
        }
        return resolvedTargets.ifEmpty {
            targetsByConnectionId[event.id].orEmpty()
        }
    }

    fun clear() {
        targetsByConnectionId.clear()
        packageByConnectionId.clear()
        routeByConnectionId.clear()
    }

    companion object {
        const val EVENT_NEW = 0
        const val EVENT_UPDATE = 1
        const val EVENT_CLOSED = 2
    }
}
