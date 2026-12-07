package com.mubox.app.service

import com.mubox.app.service.manager.UrlTestTagMatcher
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.absoluteValue

object NodeAutoFailoverPolicy {

    internal const val RECENT_TRAFFIC_WINDOW_MS = 30_000L
    internal const val AUTO_FAILOVER_COOLDOWN_MS = 60_000L
    /**
     * 健康快路径冷却（15s）。快路径信号（远程 DNS 超时 / 主动探测失败）以前完全绕过
     * 60s 冷却，同一节点抖动时可能在 60s 内反复触发探测+切换。
     * 快路径信号本身已是在 7s 内攒够 3 次失败才发出，说明在线流量已死，
     * 等满 60s 会让用户离线太久；但 0s 又会让抖动节点紧循环重触发。
     * 折中用 15s：仍允许 15s 后重试，同时挡住紧循环；
     * 10 分钟 / 3 次预算与 10 分钟隔离仍是真正的防抖护栏。
     */
    internal const val FAST_PATH_COOLDOWN_MS = 15_000L
    internal const val AUTO_FAILOVER_BUDGET_WINDOW_MS = 10 * 60_000L
    internal const val AUTO_FAILOVER_BUDGET_MAX_COUNT = 3
    internal const val NODE_QUARANTINE_MS = 10 * 60_000L

    /**
     * 连续失败 N 次才判节点不可用。N=3 与现有各层一致：
     * HealthSignalAggregator（DNS/传输信号 7s 内 3 次才发出）与
     * RootRuntimeFailureTracker（20s 内 3 次才上报），避免各层阈值打架。
     * 单次失败只计分、不切换。
     */
    internal const val CONSECUTIVE_FAILURES_TO_MARK_UNAVAILABLE = 3

    /**
     * 切换迟滞（50ms）：备用节点必须比当前节点上次健康时的延迟快出该幅度才值得切；
     * 50ms 以内都是“差不多”，切过去还要重新握手、排空连接，得不偿失。
     * 迟滞永不拦已判不可用（连续失败满 N 次）的节点——死节点再快也得切。
     */
    internal const val FAILOVER_HYSTERESIS_MS = 50

    internal data class TriggerContext(
        val isVpnRunning: Boolean,
        val isManuallyStopped: Boolean,
        val isAutoFailoverInFlight: Boolean,
        val inStartupGracePeriod: Boolean,
        val inNetworkChangeGracePeriod: Boolean,
        val isProxyIdle: Boolean,
        val lastMeaningfulTrafficAtMs: Long,
        val nowAtMs: Long,
        val lastAutoFailoverAtMs: Long,
        val budgetWindowStartAtMs: Long,
        val budgetCount: Int,
        val isAutoSelectionEnabled: Boolean = false,
        val hasResourceFailure: Boolean = false,
        val hasPhysicalNetwork: Boolean = true
    )

    enum class ProbeOutcome {
        CURRENT_HEALTHY,
        CURRENT_FAILED_WITH_ALTERNATIVE,
        /**
         * 瞬时抖动：当前节点只失败了 1~N-1 次、尚未判不可用，
         * 或备用只比当前节点健康时快一点点——留在当前节点重连，不切换。
         * 携带 alternativeTag/alternativeDelayMs 仅供日志，调用方必须以
         * outcome（而非 alternativeTag 是否为空）决定是否切换。
         */
        PREFER_RECONNECT_CURRENT,
        NETWORK_FAILURE,
        NO_CURRENT_SELECTION,
        NO_RESULTS
    }

    data class ProbeEvaluation(
        val outcome: ProbeOutcome,
        val currentTag: String? = null,
        val currentDelayMs: Int? = null,
        val alternativeTag: String? = null,
        val alternativeDelayMs: Int? = null
    )

    internal data class BudgetState(
        val windowStartAtMs: Long,
        val count: Int
    )

    data class QuarantinedNode(
        val tag: String,
        val expiresAtMs: Long
    )

    /**
     * 单节点的失败计分：一次探测/连接结果只记一分。
     * lastLatencyMs 是该节点上次健康时的延迟（失败不覆盖，作为迟滞比较的基线）；
     * lastJitterMs 是相邻两次健康延迟的绝对差（抖动幅度）。
     * 纯内存态：随进程/服务重建而清空；计分只影响“切不切”，不影响流量统计，
     * 成功一次就清零，不存在跨进程旧数据交接问题。
     */
    internal data class NodeFailureScore(
        val tag: String,
        val consecutiveFailures: Int = 0,
        val lastLatencyMs: Int? = null,
        val lastJitterMs: Int? = null,
        val lastFailureAtMs: Long = 0L,
        val lastSuccessAtMs: Long = 0L
    ) {
        /** 记一次失败：连续失败 +1；不碰健康延迟基线（失败的探测没有可信延迟）。 */
        fun withFailure(nowMs: Long): NodeFailureScore {
            return copy(
                consecutiveFailures = consecutiveFailures + 1,
                lastFailureAtMs = nowMs
            )
        }

        /** 记一次成功：连续失败清零；有延迟时更新基线与抖动（与上次健康延迟的绝对差）。 */
        fun withSuccess(nowMs: Long, latencyMs: Int?): NodeFailureScore {
            val jitterMs = if (latencyMs != null && lastLatencyMs != null) {
                absoluteValue(latencyMs - lastLatencyMs)
            } else {
                null
            }
            return copy(
                consecutiveFailures = 0,
                lastLatencyMs = latencyMs ?: lastLatencyMs,
                lastJitterMs = jitterMs,
                lastSuccessAtMs = nowMs
            )
        }
    }

    internal fun recordFailure(score: NodeFailureScore, nowMs: Long): NodeFailureScore {
        return score.withFailure(nowMs)
    }

    internal fun recordSuccess(
        score: NodeFailureScore,
        nowMs: Long,
        latencyMs: Int?
    ): NodeFailureScore {
        return score.withSuccess(nowMs, latencyMs)
    }

    internal fun isNodeUnavailable(score: NodeFailureScore): Boolean {
        return score.consecutiveFailures >= CONSECUTIVE_FAILURES_TO_MARK_UNAVAILABLE
    }

    internal fun isTransientJitter(score: NodeFailureScore): Boolean {
        return score.consecutiveFailures in 1 until CONSECUTIVE_FAILURES_TO_MARK_UNAVAILABLE
    }

    /**
     * 备用是否值得切：只有比当前快出迟滞幅度才值得。
     * 当前延迟未知（测不到/已失败）时无法比较，返回 true——不能拿迟滞去拦一个
     * 已测不到的节点，是否切由失败计分决定。
     */
    internal fun isSwitchWorthwhile(
        currentDelayMs: Int?,
        alternativeDelayMs: Int,
        hysteresisMs: Int = FAILOVER_HYSTERESIS_MS
    ): Boolean {
        val current = currentDelayMs ?: return true
        return alternativeDelayMs + hysteresisMs < current
    }

    /**
     * 逐节点的内存计分表：key 为归一化 tag（大小写/空白不敏感，与隔离表一致）。
     * 不建表、不落盘——失败计分是瞬时运行态，进程重建即清空；
     * 未记录过的节点查不到（null），调用方按“无计分数据”走现有行为。
     */
    internal class NodeFailureScorer {
        private val scores = ConcurrentHashMap<String, NodeFailureScore>()

        fun scoreFor(tag: String): NodeFailureScore? {
            return scores[UrlTestTagMatcher.normalizeTag(tag)]
        }

        fun recordFailure(tag: String, nowMs: Long): NodeFailureScore {
            val key = UrlTestTagMatcher.normalizeTag(tag)
            val previous = scores[key] ?: NodeFailureScore(tag = tag.trim())
            val updated = previous.withFailure(nowMs)
            scores[key] = updated
            return updated
        }

        fun recordSuccess(tag: String, nowMs: Long, latencyMs: Int?): NodeFailureScore {
            val key = UrlTestTagMatcher.normalizeTag(tag)
            val previous = scores[key] ?: NodeFailureScore(tag = tag.trim())
            val updated = previous.withSuccess(nowMs, latencyMs)
            scores[key] = updated
            return updated
        }

        fun clear() {
            scores.clear()
        }
    }

    internal fun shouldStartProbe(context: TriggerContext): Boolean {
        return shouldStartProbe(context, trigger = "")
    }

    internal fun shouldStartProbe(context: TriggerContext, trigger: String): Boolean {
        if (!context.isAutoSelectionEnabled || !context.isVpnRunning || context.isManuallyStopped) {
            return false
        }
        if (context.hasResourceFailure || !context.hasPhysicalNetwork) {
            return false
        }
        if (context.isAutoFailoverInFlight) {
            return false
        }
        if (context.inStartupGracePeriod || context.inNetworkChangeGracePeriod || context.isProxyIdle) {
            return false
        }
        if (!hasRecentMeaningfulTraffic(context.lastMeaningfulTrafficAtMs, context.nowAtMs)) {
            return false
        }
        val budgetExhausted = isBudgetExhausted(
            windowStartAtMs = context.budgetWindowStartAtMs,
            count = context.budgetCount,
            nowAtMs = context.nowAtMs
        )
        if (budgetExhausted) {
            return false
        }

        // 快路径也受冷却约束，只是用更短的 15s（见 FAST_PATH_COOLDOWN_MS）；
        // 普通触发仍用完整 60s。预算与隔离在上面已先行判断，不受影响。
        val cooldownMs = if (isHealthFastPathTrigger(trigger)) {
            FAST_PATH_COOLDOWN_MS
        } else {
            AUTO_FAILOVER_COOLDOWN_MS
        }
        if (isCooldownActive(context.lastAutoFailoverAtMs, context.nowAtMs, cooldownMs)) {
            return false
        }
        return true
    }

    internal fun isHealthFastPathTrigger(trigger: String): Boolean {
        return trigger.startsWith("dns_remote_timeout") || trigger.startsWith("active_probe_failed")
    }

    internal fun hasRecentMeaningfulTraffic(
        lastMeaningfulTrafficAtMs: Long,
        nowAtMs: Long,
        recentTrafficWindowMs: Long = RECENT_TRAFFIC_WINDOW_MS
    ): Boolean {
        if (lastMeaningfulTrafficAtMs <= 0L || nowAtMs < lastMeaningfulTrafficAtMs) {
            return false
        }
        return nowAtMs - lastMeaningfulTrafficAtMs <= recentTrafficWindowMs
    }

    internal fun isCooldownActive(
        lastAutoFailoverAtMs: Long,
        nowAtMs: Long,
        cooldownMs: Long = AUTO_FAILOVER_COOLDOWN_MS
    ): Boolean {
        if (lastAutoFailoverAtMs <= 0L || nowAtMs < lastAutoFailoverAtMs) {
            return false
        }
        return nowAtMs - lastAutoFailoverAtMs < cooldownMs
    }

    internal fun isBudgetExhausted(
        windowStartAtMs: Long,
        count: Int,
        nowAtMs: Long,
        budgetWindowMs: Long = AUTO_FAILOVER_BUDGET_WINDOW_MS,
        budgetMaxCount: Int = AUTO_FAILOVER_BUDGET_MAX_COUNT
    ): Boolean {
        if (count < budgetMaxCount || windowStartAtMs <= 0L || nowAtMs < windowStartAtMs) {
            return false
        }
        return nowAtMs - windowStartAtMs < budgetWindowMs
    }

    internal fun registerFailoverAttempt(
        windowStartAtMs: Long,
        count: Int,
        nowAtMs: Long,
        budgetWindowMs: Long = AUTO_FAILOVER_BUDGET_WINDOW_MS
    ): BudgetState {
        if (windowStartAtMs <= 0L || nowAtMs < windowStartAtMs || nowAtMs - windowStartAtMs >= budgetWindowMs) {
            return BudgetState(windowStartAtMs = nowAtMs, count = 1)
        }
        return BudgetState(windowStartAtMs = windowStartAtMs, count = count + 1)
    }

    /**
     * @param treatCurrentAsFailed 运行态已判定当前节点失效（如远程 DNS 超时）时为 true。
     * 此时忽略离线延迟，避免“测速有延迟但实际上网死”挡住自动切换。
     * @param currentScore 当前节点的失败计分（null 表示无计分数据，退化为现有行为）。
     * @param hysteresisMs 切换迟滞幅度；备用必须比当前节点上次健康时快出该幅度才值得切。
     */
    internal fun evaluateProbe(
        currentTag: String?,
        urlTestResults: Map<String, Int>,
        quarantinedTags: Set<String> = emptySet(),
        treatCurrentAsFailed: Boolean = false,
        currentScore: NodeFailureScore? = null,
        hysteresisMs: Int = FAILOVER_HYSTERESIS_MS
    ): ProbeEvaluation {
        val normalizedCurrentTag = currentTag?.trim().orEmpty()
        val alternative = urlTestResults.asSequence()
            .map { (tag, delay) -> tag.trim() to delay }
            .filter { (tag, delay) ->
                tag.isNotBlank() &&
                    delay > 0 &&
                    UrlTestTagMatcher.normalizeTag(tag) != UrlTestTagMatcher.normalizeTag(normalizedCurrentTag) &&
                    quarantinedTags.none { quarantined ->
                        UrlTestTagMatcher.normalizeTag(quarantined) == UrlTestTagMatcher.normalizeTag(tag)
                    }
            }
            .minByOrNull { (_, delay) -> delay }
        val currentDelay = resolvePositiveDelay(normalizedCurrentTag, urlTestResults)

        return when {
            normalizedCurrentTag.isBlank() -> ProbeEvaluation(outcome = ProbeOutcome.NO_CURRENT_SELECTION)
            urlTestResults.isEmpty() -> ProbeEvaluation(
                outcome = ProbeOutcome.NO_RESULTS,
                currentTag = normalizedCurrentTag
            )
            // 离线延迟仅作初筛；运行态已失败时不得因假活延迟放行当前节点
            !treatCurrentAsFailed && currentDelay != null -> ProbeEvaluation(
                outcome = ProbeOutcome.CURRENT_HEALTHY,
                currentTag = normalizedCurrentTag,
                currentDelayMs = currentDelay
            )
            alternative == null -> ProbeEvaluation(
                outcome = ProbeOutcome.NETWORK_FAILURE,
                currentTag = normalizedCurrentTag,
                currentDelayMs = currentDelay
            )
            else -> scoredSwitchEvaluation(
                normalizedCurrentTag = normalizedCurrentTag,
                currentDelayMs = currentDelay,
                alternative = alternative,
                currentScore = currentScore,
                hysteresisMs = hysteresisMs
            ) ?: ProbeEvaluation(
                outcome = ProbeOutcome.CURRENT_FAILED_WITH_ALTERNATIVE,
                currentTag = normalizedCurrentTag,
                currentDelayMs = currentDelay,
                alternativeTag = alternative.first,
                alternativeDelayMs = alternative.second
            )
        }
    }

    /**
     * 计分/迟滞门：只在“本来要切换”时介入。
     * 返回 null 表示按原行为切换；返回 PREFER_RECONNECT_CURRENT 表示留在当前节点。
     * - 无计分数据（null）或计分仍为 0：退化为现有行为，直接切。
     * - 已连续失败 N 次（不可用）：迟滞不拦死节点，直接切。
     * - 仅 1~N-1 次连续失败（瞬时抖动）：只有备用比当前节点上次健康时
     *   快出迟滞幅度才切，否则留当前节点重连。
     * 注意：比较用的是上次健康延迟基线，不是本轮延迟——快路径下本轮延迟
     * 可能是“假活”（探测通但真实 DNS 已死），不能用来判当前节点健康。
     */
    internal fun scoredSwitchEvaluation(
        normalizedCurrentTag: String,
        currentDelayMs: Int?,
        alternative: Pair<String, Int>,
        currentScore: NodeFailureScore?,
        hysteresisMs: Int
    ): ProbeEvaluation? {
        val score = currentScore ?: return null
        if (!isTransientJitter(score)) return null
        val baselineMs = score.lastLatencyMs
        val decisivelyBetter = baselineMs != null &&
            isSwitchWorthwhile(
                currentDelayMs = baselineMs,
                alternativeDelayMs = alternative.second,
                hysteresisMs = hysteresisMs
            )
        if (decisivelyBetter) return null
        return ProbeEvaluation(
            outcome = ProbeOutcome.PREFER_RECONNECT_CURRENT,
            currentTag = normalizedCurrentTag,
            currentDelayMs = currentDelayMs,
            alternativeTag = alternative.first,
            alternativeDelayMs = alternative.second
        )
    }

    internal fun createQuarantineRecord(
        tag: String,
        nowAtMs: Long,
        quarantineMs: Long = NODE_QUARANTINE_MS
    ): QuarantinedNode {
        return QuarantinedNode(tag = tag.trim(), expiresAtMs = nowAtMs + quarantineMs)
    }

    internal fun cleanupExpiredQuarantine(
        records: List<QuarantinedNode>,
        nowAtMs: Long
    ): List<QuarantinedNode> {
        val latestByTag = linkedMapOf<String, QuarantinedNode>()
        records.asSequence()
            .filter { it.tag.isNotBlank() && it.expiresAtMs > nowAtMs }
            .forEach { record ->
                val normalizedTag = UrlTestTagMatcher.normalizeTag(record.tag)
                val current = latestByTag[normalizedTag]
                if (current == null || record.expiresAtMs > current.expiresAtMs) {
                    latestByTag[normalizedTag] = record
                }
            }
        return latestByTag.values.toList()
    }

    internal fun encodeQuarantine(records: List<QuarantinedNode>): String {
        return records.joinToString(separator = ";") { "${it.tag}|${it.expiresAtMs}" }
    }

    internal fun decodeQuarantine(raw: String?): List<QuarantinedNode> {
        return raw
            .orEmpty()
            .split(';')
            .mapNotNull { entry ->
                val tag = entry.substringBefore('|').trim()
                val expiresAtMs = entry.substringAfter('|', missingDelimiterValue = "").trim().toLongOrNull()
                if (tag.isBlank() || expiresAtMs == null) {
                    null
                } else {
                    QuarantinedNode(tag = tag, expiresAtMs = expiresAtMs)
                }
            }
    }

    private fun resolvePositiveDelay(queryTag: String, results: Map<String, Int>): Int? {
        return UrlTestTagMatcher.resolveDelayDetail(results, queryTag)
            ?.delay
            ?.takeIf { it > 0 }
    }
}
