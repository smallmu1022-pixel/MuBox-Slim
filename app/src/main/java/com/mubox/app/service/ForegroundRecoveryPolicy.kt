package com.mubox.app.service

/**
 * 长后台回前台恢复的纯判定（无 Android 依赖，可单测）。
 *
 * 背景（2026-12-25 日志）：长后台后前置反复超时，自动切换只在两个
 * 前置间来回且被 60s 冷却挡住，存量连接钉在坏前置上等超时；
 * 状态校准固定等待、出口 IP 每次冷拉、HeadersFp 刷屏挤掉诊断行。
 * 本策略只决定“回前台那一刻”的一次性动作：回前台探针只在
 * 用户返回事件触发，60s 去抖，前置 urltest 仍 10m。后台
 * 60/120s 探活 + 流量触发见 BackgroundProbePolicy。
 */
internal object ForegroundRecoveryPolicy {

    /** 探针去抖：60s 内多次回前台只探一次。 */
    const val PROBE_DEBOUNCE_MS = 60_000L

    /** 单次探针超时预算（秒）：链式两跳冷拨号的上限，不等 DNS 10s。 */
    const val PROBE_TIMEOUT_SECONDS = 3L

    /** 省电阈值设为 NEVER 时探针仍用的长后台门槛（只影响回前台一次探针，不改省电行为）。 */
    const val DEFAULT_LONG_BACKGROUND_MS = 15 * 60 * 1000L

    /** 有效长后台门槛：NEVER（Long.MAX_VALUE）退回默认 15 分钟，其余用用户阈值。 */
    fun effectiveLongBackgroundThresholdMs(powerSavingThresholdMs: Long): Long =
        if (powerSavingThresholdMs == Long.MAX_VALUE || powerSavingThresholdMs <= 0L) {
            DEFAULT_LONG_BACKGROUND_MS
        } else {
            powerSavingThresholdMs
        }

    /**
     * 是否跑回前台探针：服务运行中、非启动中，且（刚退出省电 或
     * 离开时长达到长后台门槛），且距上次探针已过去抖间隔。
     * 未知离开时长（<=0，如进程重建丢了起点）不猜长后台：
     * 只有 wasPowerSaving 为真才探，避免每次冷启动都打一发。
     */
    fun shouldRunForegroundProbe(
        awayDurationMs: Long,
        powerSavingThresholdMs: Long,
        wasPowerSaving: Boolean,
        serviceRunning: Boolean,
        serviceStarting: Boolean,
        lastProbeAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!serviceRunning || serviceStarting) return false
        val longAway = awayDurationMs >=
            effectiveLongBackgroundThresholdMs(powerSavingThresholdMs)
        if (!wasPowerSaving && !longAway) return false
        if (lastProbeAtMs > 0L && nowMs - lastProbeAtMs < PROBE_DEBOUNCE_MS) return false
        return true
    }

    /**
     * 探针失败后是否可绕过前置切换冷却：仅限回前台恢复这一发
     * （探针本身 60s 去抖，且刚实测链路坏），后台信号仍守冷却。
     */
    fun shouldBypassDetourCooldown(foregroundRecovery: Boolean, probeFailed: Boolean): Boolean =
        foregroundRecovery && probeFailed

    /**
     * 是否关闭存量连接：仅当回前台探针实测失败、且连接是回前台
     * 触发时刻之前就存在的存量（触发时快照的 id 集合）时才关。
     * 回前台后新建的连接（用户刚开始的下载）不在快照里，永不误关。
     */
    fun shouldCloseStaleConnections(
        foregroundRecovery: Boolean,
        probeFailed: Boolean,
        staleConnectionCount: Int
    ): Boolean = foregroundRecovery && probeFailed && staleConnectionCount > 0

    /**
     * 出口 IP 缓存是否可立即显示：缓存的节点键与连接锚点必须与
     * 当前完全一致。换节点（键变）或真断开重连（锚点变）一律不用，
     * 防旧出口冒充新节点。任一未知（空键/锚点<=0）按不可用处理。
     */
    fun isExitIpCacheUsable(
        cachedIp: String?,
        cachedNodeKey: String?,
        cachedAnchorMs: Long,
        currentNodeKey: String?,
        currentAnchorMs: Long
    ): Boolean {
        if (cachedIp.isNullOrBlank()) return false
        if (cachedNodeKey.isNullOrBlank() || currentNodeKey.isNullOrBlank()) return false
        if (cachedNodeKey != currentNodeKey) return false
        if (cachedAnchorMs <= 0L || currentAnchorMs <= 0L) return false
        return cachedAnchorMs == currentAnchorMs
    }

    /**
     * 回前台出口 IP 补拉是否跳过 1.2s 错峰：长后台返回（或主进程
     * 冷启动、离开时长未知）时补拉本身就是链路热身，立即发；
     * 短暂切后台回来仍错峰，避免与 IPC 校准/采样恢复叠峰值。
     */
    fun shouldSkipExitIpStagger(
        awayDurationMs: Long?,
        powerSavingThresholdMs: Long
    ): Boolean {
        // null = 主进程被杀重建、离开时长未知：按长后台处理，立即补拉。
        if (awayDurationMs == null) return true
        return awayDurationMs >=
            effectiveLongBackgroundThresholdMs(powerSavingThresholdMs)
    }
    /**
     * 出口 IP 缓存新鲜窗口：探针/主界面任一进程刚拉到的结果，
     * 15s 内另一触发直接共用，不再冷拨号。debug-613 日志实锤
     * 回前台一刻三份 api.ip.sb 并发（主界面初始+补拉+:bg 探针），
     * 设计的"合并热身"没成立，本窗口 + 探针标记等待是修复。
     */
    const val EXIT_IP_CACHE_FRESH_MS = 15_000L

    /**
     * 主界面等待 :bg 探针共享结果的上限：探针预算 3s + 落盘余量。
     * 只在回前台触发的那一次拉取里有界等待，不是后台轮询；
     * 超时或探针失败就走自己的重试阶梯，不无限等。
     */
    const val EXIT_IP_PROBE_SHARE_WAIT_MS = 4_000L

    /** 缓存是否新鲜到可跳过本次拉取：时间戳未知/来自未来一律不算新鲜。 */
    fun isExitIpCacheFresh(fetchedAtMs: Long, nowMs: Long): Boolean {
        if (fetchedAtMs <= 0L || nowMs < fetchedAtMs) return false
        return nowMs - fetchedAtMs <= EXIT_IP_CACHE_FRESH_MS
    }

    /**
     * 是否应等 :bg 探针的共享结果：探针标记必须同节点同锚点、
     * 且刚启动不久。键不一致（换节点/重连）绝不等旧探针，
     * 标记过期（探针进程死了没清）也不等。
     */
    fun shouldWaitForExitIpProbeShare(
        probeStartedAtMs: Long,
        probeNodeKey: String?,
        probeAnchorMs: Long,
        currentNodeKey: String?,
        currentAnchorMs: Long,
        nowMs: Long
    ): Boolean {
        if (probeStartedAtMs <= 0L || nowMs < probeStartedAtMs) return false
        if (nowMs - probeStartedAtMs > EXIT_IP_PROBE_SHARE_WAIT_MS) return false
        if (probeNodeKey.isNullOrBlank() || currentNodeKey.isNullOrBlank()) return false
        if (probeNodeKey != currentNodeKey) return false
        if (probeAnchorMs <= 0L || currentAnchorMs <= 0L) return false
        return probeAnchorMs == currentAnchorMs
    }

    /**
     * 双进程同时想拨 api.ip.sb 时谁让行：先启动者拨号、后到者
     * 等共享缓存；同一毫秒启动时探针优先（主界面让行），避免
     * 双方互等到超时再双拨。debug-613 实测主界面先拨 442ms、
     * 探针后拨，只让主界面等探针治不了这种先后，必须双向。
     */
    fun shouldYieldToOtherExitIpFetch(
        otherStartedAtMs: Long,
        myStartedAtMs: Long,
        otherIsProbe: Boolean
    ): Boolean {
        if (otherStartedAtMs <= 0L || myStartedAtMs <= 0L) return false
        return if (otherIsProbe) {
            otherStartedAtMs <= myStartedAtMs
        } else {
            otherStartedAtMs < myStartedAtMs
        }
    }

    /** 探针共享缓存是否已落盘：可用性另行判定，这里只看是不是探针启动后写的。 */
    fun isExitIpProbeShareReady(cacheFetchedAtMs: Long, probeStartedAtMs: Long): Boolean =
        probeStartedAtMs > 0L && cacheFetchedAtMs >= probeStartedAtMs
}

/**
 * 出口 IP 拉取单飞门（主进程内）：同节点同锚点的并发触发
 * （连接键变化的初始拉取 + 回前台补拉 + 手动点击）合并为
 * 一次在飞请求，后到者共用结果、不取消重发——旧实现每次
 * 触发都 cancel 旧 Job 重拨，debug-613 日志里回前台一刻
 * 因此出现两份主进程 api.ip.sb 连接。
 *
 * 换节点/换锚点的新触发作废旧代次（RESTART），旧结果迟到
 * 时 [finish] 返回 current=false 被丢弃，不冒充新节点。
 * 失败同样清在飞状态，下一次触发可重试，不毒化缓存/状态。
 * 合并时 autoRetry/keepCurrentOnFailure/foregroundReturn
 * 取或，避免后到触发的语义被先到者吞掉。
 */
internal class ExitIpFetchGate {

    data class Key(val anchorMs: Long, val nodeKey: String)

    enum class Decision { START, COALESCE, RESTART }

    data class Request(val decision: Decision, val generation: Long)

    data class Finish(
        val current: Boolean,
        val autoRetry: Boolean,
        val keepCurrentOnFailure: Boolean,
        val foregroundReturn: Boolean
    )

    private var inFlightKey: Key? = null
    private var generation = 0L
    private var autoRetry = false
    private var keepCurrentOnFailure = false
    private var foregroundReturn = false

    @Synchronized
    fun request(
        key: Key,
        autoRetry: Boolean,
        keepCurrentOnFailure: Boolean,
        foregroundReturn: Boolean
    ): Request {
        val coalescable = inFlightKey == key &&
            key.anchorMs > 0L && key.nodeKey.isNotBlank()
        if (coalescable) {
            this.autoRetry = this.autoRetry || autoRetry
            this.keepCurrentOnFailure =
                this.keepCurrentOnFailure || keepCurrentOnFailure
            this.foregroundReturn = this.foregroundReturn || foregroundReturn
            return Request(Decision.COALESCE, generation)
        }
        val decision = if (inFlightKey == null) Decision.START else Decision.RESTART
        inFlightKey = key
        generation++
        this.autoRetry = autoRetry
        this.keepCurrentOnFailure = keepCurrentOnFailure
        this.foregroundReturn = foregroundReturn
        return Request(decision, generation)
    }

    /**
     * 在飞请求结束（成功或失败都调）：代次仍是当前才允许写回，
     * 并清在飞状态让下一次触发（重试/手动）能重新发起。
     * 旧代次迟到只返回 current=false，不清新请求的在飞状态。
     */
    @Synchronized
    fun finish(requestGeneration: Long): Finish {
        if (requestGeneration != generation || inFlightKey == null) {
            return Finish(
                current = false,
                autoRetry = autoRetry,
                keepCurrentOnFailure = keepCurrentOnFailure,
                foregroundReturn = foregroundReturn
            )
        }
        val result = Finish(
            current = true,
            autoRetry = autoRetry,
            keepCurrentOnFailure = keepCurrentOnFailure,
            foregroundReturn = foregroundReturn
        )
        inFlightKey = null
        return result
    }

    /** 合并后的触发语义快照（不结束请求）：重试判定在拉取中途读。 */
    @Synchronized
    fun mergedFlags(requestGeneration: Long): Finish = Finish(
        current = requestGeneration == generation && inFlightKey != null,
        autoRetry = autoRetry,
        keepCurrentOnFailure = keepCurrentOnFailure,
        foregroundReturn = foregroundReturn
    )

    /** 本代次是否仍是在飞的那一发（换节点/断开作废后为假）。 */
    @Synchronized
    fun isCurrent(requestGeneration: Long, key: Key): Boolean =
        requestGeneration == generation && inFlightKey == key

    /** 断开/状态失效时作废在飞请求：旧结果迟到一律丢弃。 */
    @Synchronized
    fun invalidate() {
        inFlightKey = null
        generation++
    }

    @Synchronized
    fun isInFlight(key: Key): Boolean = inFlightKey == key
}
