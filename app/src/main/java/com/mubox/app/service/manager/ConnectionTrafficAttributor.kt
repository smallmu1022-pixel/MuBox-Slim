package com.mubox.app.service.manager

import com.mubox.app.repository.AppTrafficRoute
import com.mubox.app.repository.RuntimeNodeRef
import io.nekohasekai.libbox.Connection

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
    /**
     * 把快照里的一条连接转成事件数据。beta.4 的 Connection 是普通数据对象：
     * chain / packageNames 已是 List，进程信息用 hasProcessInfo 门控，
     * 不再有旧 gomobile 的 iterator 形态。
     */
    fun read(
        connection: Connection,
        type: Int,
        uploadDelta: Long,
        downloadDelta: Long
    ): ConnectionTrafficEventData? {
        val id = connection.id?.takeIf(String::isNotBlank) ?: return null
        val chain = connection.chain.orEmpty()
            .map(String::trim)
            .filter(String::isNotBlank)
            .distinct()
        val outbound = connection.outbound?.takeIf(String::isNotBlank)
        val fromOutbound = connection.fromOutbound?.takeIf(String::isNotBlank)
        val processInfo = if (connection.hasProcessInfo) connection.processInfo else null
        val routeRule = connection.rule?.takeIf(String::isNotBlank)
        return ConnectionTrafficEventData(
            type = type,
            id = id,
            tags = buildList {
                outbound?.let(::add)
                fromOutbound?.let(::add)
                addAll(chain)
            }.distinct(),
            uploadDelta = uploadDelta.coerceAtLeast(0L),
            downloadDelta = downloadDelta.coerceAtLeast(0L),
            uid = processInfo?.userID?.toInt()?.takeIf { it > 0 },
            packageNames = processInfo?.packageNames.orEmpty()
                .map(String::trim)
                .filter(String::isNotBlank)
                .distinct(),
            inbound = connection.inbound?.takeIf(String::isNotBlank),
            network = connection.network?.takeIf(String::isNotBlank),
            protocol = connection.protocol?.takeIf(String::isNotBlank),
            source = connection.source?.takeIf(String::isNotBlank),
            outbound = outbound,
            fromOutbound = fromOutbound,
            chain = chain,
            routeRule = routeRule,
            destination = connection.destination?.takeIf(String::isNotBlank),
            domain = connection.domain?.takeIf(String::isNotBlank),
            routeRuleSemantic = classifyRouteRuleSemantic(routeRule),
            attributionStatus = if (processInfo != null) "attributed" else "unknown"
        )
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

/** 一次快照差分的结果：reset 表示下游须先清缓存再按 events 重建。 */
internal data class ConnectionSnapshotDiff(
    val reset: Boolean,
    val events: List<ConnectionTrafficEventData>
)

/**
 * beta.4 的 ConnectionEvents 是不透明对象（无 iterator / reset / 逐条
 * event），只能 applyEvents 进 store 再 query 全量快照。本类把相邻两份
 * 快照差分成旧的 NEW / UPDATE / CLOSED 事件流，下游的流量归属、直连
 * 守卫、连接风暴语义因此不用改：
 *
 * - 新 id = NEW，delta = 该连接的 total（间隔内已发生的流量不丢）；
 * - 已有 id 的 total 增量 = UPDATE / CLOSED 的 delta；无增量且归属元数据
 *   没变时不发事件（与旧内核只在变化时推 UPDATE 一致）；
 * - closedAt 由 0 变非 0 = CLOSED，delta 为最后一段增量；
 * - 首次见到时已关闭（间隔内建了又关）= NEW + CLOSED 一对：风暴守卫
 *   计一次创建、直连守卫能记 incident、流量按 total 计，CLOSED 随即
 *   清掉各下游缓存；计量守卫排除同批已关闭的 id，不会因关一个死连接
 *   失败而误关全部；
 * - reset（清缓存重建基线）：首份快照、未关闭的 id 从快照消失、任一
 *   total 倒退、同一 id 的 createdAt 变化（id 复用 / 内核重启）。reset
 *   时每条现存连接发 NEW（已关闭的再跟一条 CLOSED）且 delta 一律 0，
 *   基线之前的累计流量不重复计数；之后恢复正常差分。
 *
 * 已关闭的 id 从快照消失是 store 的正常清理（CLOSED 已发过），只丢
 * 墓碑不 reset；否则每次清理都会误清下游缓存并丢一轮流量增量。
 */
internal class ConnectionSnapshotDiffer {
    private data class TrackedConnection(
        val uploadTotal: Long,
        val downloadTotal: Long,
        val closedAt: Long,
        val createdAt: Long,
        /** 归属元数据模板（type/delta 已归一），用于判定 UPDATE 是否要发。 */
        val template: ConnectionTrafficEventData
    )

    private val tracked = mutableMapOf<String, TrackedConnection>()
    private var baselinePending = true

    /** 下一份快照按 reset 基线处理（store 重建 / 服务重启时调用）。 */
    @Synchronized
    fun clear() {
        tracked.clear()
        baselinePending = true
    }

    @Synchronized
    fun diff(items: List<Connection>): ConnectionSnapshotDiff {
        val current = LinkedHashMap<String, Connection>()
        items.forEach { connection ->
            val id = connection.id?.takeIf(String::isNotBlank) ?: return@forEach
            if (id !in current) current[id] = connection
        }
        if (baselinePending || isDiscontinuity(current)) {
            return resetTo(current)
        }
        val events = buildList {
            current.forEach { (id, connection) ->
                val uploadTotal = connection.uplinkTotal.toLong()
                val downloadTotal = connection.downlinkTotal.toLong()
                val closedAt = connection.closedAt.toLong()
                val previous = tracked[id]
                when {
                    previous == null -> {
                        // 新 id：delta = total，间隔内流量不丢。
                        ConnectionTrafficEventReader.read(
                            connection,
                            ConnectionTrafficAttributor.EVENT_NEW,
                            uploadTotal,
                            downloadTotal
                        )?.let(::add)
                        if (closedAt != 0L) {
                            ConnectionTrafficEventReader.read(
                                connection,
                                ConnectionTrafficAttributor.EVENT_CLOSED,
                                0L,
                                0L
                            )?.let(::add)
                        }
                    }
                    previous.closedAt == 0L && closedAt != 0L -> {
                        ConnectionTrafficEventReader.read(
                            connection,
                            ConnectionTrafficAttributor.EVENT_CLOSED,
                            uploadTotal - previous.uploadTotal,
                            downloadTotal - previous.downloadTotal
                        )?.let(::add)
                    }
                    previous.closedAt != 0L && closedAt == 0L -> {
                        // 同 id 复活（createdAt 没变、total 没倒退才走到这里）：
                        // 按新连接处理，delta 只算复活后新增的部分。
                        ConnectionTrafficEventReader.read(
                            connection,
                            ConnectionTrafficAttributor.EVENT_NEW,
                            uploadTotal - previous.uploadTotal,
                            downloadTotal - previous.downloadTotal
                        )?.let(::add)
                    }
                    previous.closedAt != 0L -> {
                        // 已关闭后 total 还在涨（最后一段字节迟到）：补一条
                        // CLOSED 计增量，下游缓存已清，靠事件自带元数据归属。
                        val uploadDelta = uploadTotal - previous.uploadTotal
                        val downloadDelta = downloadTotal - previous.downloadTotal
                        if (uploadDelta > 0L || downloadDelta > 0L) {
                            ConnectionTrafficEventReader.read(
                                connection,
                                ConnectionTrafficAttributor.EVENT_CLOSED,
                                uploadDelta,
                                downloadDelta
                            )?.let(::add)
                        }
                    }
                    else -> {
                        val uploadDelta = uploadTotal - previous.uploadTotal
                        val downloadDelta = downloadTotal - previous.downloadTotal
                        val template = templateOf(connection)
                        if (uploadDelta > 0L || downloadDelta > 0L || template != previous.template) {
                            ConnectionTrafficEventReader.read(
                                connection,
                                ConnectionTrafficAttributor.EVENT_UPDATE,
                                uploadDelta,
                                downloadDelta
                            )?.let(::add)
                        }
                    }
                }
            }
        }
        rebuildTracked(current)
        return ConnectionSnapshotDiff(reset = false, events = events)
    }

    /**
     * 快照不连续判定：未关闭的 id 消失、total 倒退、createdAt 变化，
     * 任一成立都说明 store / 内核状态已换代，旧差分基准不可信。
     * 已关闭 id 消失不在此列（正常清理）。
     */
    private fun isDiscontinuity(current: Map<String, Connection>): Boolean {
        return tracked.any { (id, previous) ->
            val connection = current[id]
            when {
                connection == null -> previous.closedAt == 0L
                connection.uplinkTotal.toLong() < previous.uploadTotal -> true
                connection.downlinkTotal.toLong() < previous.downloadTotal -> true
                previous.createdAt > 0L && connection.createdAt.toLong() > 0L &&
                    connection.createdAt.toLong() != previous.createdAt -> true
                else -> false
            }
        }
    }

    private fun resetTo(current: Map<String, Connection>): ConnectionSnapshotDiff {
        baselinePending = false
        val events = buildList {
            current.values.forEach { connection ->
                ConnectionTrafficEventReader.read(
                    connection,
                    ConnectionTrafficAttributor.EVENT_NEW,
                    0L,
                    0L
                )?.let(::add)
                if (connection.closedAt.toLong() != 0L) {
                    ConnectionTrafficEventReader.read(
                        connection,
                        ConnectionTrafficAttributor.EVENT_CLOSED,
                        0L,
                        0L
                    )?.let(::add)
                }
            }
        }
        rebuildTracked(current)
        return ConnectionSnapshotDiff(reset = true, events = events)
    }

    private fun rebuildTracked(current: Map<String, Connection>) {
        tracked.clear()
        current.forEach { (id, connection) ->
            tracked[id] = TrackedConnection(
                uploadTotal = connection.uplinkTotal.toLong(),
                downloadTotal = connection.downlinkTotal.toLong(),
                closedAt = connection.closedAt.toLong(),
                createdAt = connection.createdAt.toLong(),
                template = templateOf(connection)
            )
        }
    }

    private fun templateOf(connection: Connection): ConnectionTrafficEventData =
        checkNotNull(
            ConnectionTrafficEventReader.read(
                connection,
                ConnectionTrafficAttributor.EVENT_UPDATE,
                0L,
                0L
            )
        ) { "Connection without id reached snapshot differ" }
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
