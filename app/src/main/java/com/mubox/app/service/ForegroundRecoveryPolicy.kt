package com.mubox.app.service

/**
 * 长后台回前台恢复的纯判定（无 Android 依赖，可单测）。
 *
 * 背景（2026-12-25 日志）：长后台后前置反复超时，自动切换只在两个
 * 前置间来回且被 60s 冷却挡住，存量连接钉在坏前置上等超时；
 * 状态校准固定等待、出口 IP 每次冷拉、HeadersFp 刷屏挤掉诊断行。
 * 本策略只决定“回前台那一刻”的一次性动作，不引入任何后台轮询：
 * 探针只在用户返回事件触发，60s 去抖，前置 urltest 仍 10m。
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
}
