package com.mubox.app.service

/**
 * 后台低频探活 + 前置切换冷却绕过的纯判定（无 Android 依赖，可单测）。
 *
 * 背景（2027-01-02 刘日志）：离开 12 分钟、was_power_saving=true，
 * 回前台探针 6.69s、stale=1 才发现链路已坏；期间内核
 * active_probe_failed（timeout）触发的前置切换被 60s 冷却挡住
 * （remaining 54s→25s），假连接一直挂到用户切回 App。
 *
 * 硬目标（刘 2027-01-02）：不管 App 后台多久，打开别的软件
 * 立马能上网。正常链路探活不挡流量、打开即通；失效时靠三层
 * 把恢复压到秒级：①周期轻探提前发现（正常 60s/省电 120s
 * 一发，省电降档/切后台不暂停）；②流量恢复触发即时探活
 * （深睡周期探活被系统推迟时，用户打开别的软件的流量一到
 * 就双端点并行确认，≤3s 判死）；③失败立即切前置并可绕过
 * 冷却。最坏时延数字见运行时注释与交付报告。
 *
 * 冷却绕过：探活失败或失败计数成串可绕过前置切换冷却，
 * 但非回前台绕过有最小间隔预算，防两前置来回横跳。后台
 * 探活失败直接走既有 detour 切换/存量关闭路径，不依赖
 * 用户切回 App（运行时接线见 SingBoxStartupRuntime）。
 */
internal object BackgroundProbePolicy {

    /** 深睡 alarm 兜底 action（:bg receiver，与省电 alarm 分离）。 */
    const val ACTION_BACKGROUND_PROBE = "com.mubox.app.ACTION_BACKGROUND_PROBE"

    /**
     * 后台探活间隔：正常 60s 一发轻请求（成功只发 1 个小请求）。
     * 5 分钟间隔最坏要等 5 分钟才发现失效，不满足“打开别的
     * 软件立马能上网”，故压到 60s；代价是探活次数变为 5 倍
     * （60 发/小时），耗电靠省电档放宽 + 流量触发兜底平衡。
     */
    const val PROBE_INTERVAL_MS = 60_000L

    /**
     * 省电档探活间隔：120s。长后台省电时周期探活放宽一倍省电，
     * 用户打开别的软件时由流量触发即时探活补上（见下），
     * 不靠周期探活的时延保证恢复速度。
     */
    const val POWER_SAVING_PROBE_INTERVAL_MS = 120_000L

    /** 当前档位探活间隔：省电 120s，其余 60s；两档都不暂停。 */
    fun probeIntervalMs(powerSaving: Boolean): Long =
        if (powerSaving) POWER_SAVING_PROBE_INTERVAL_MS else PROBE_INTERVAL_MS

    /**
     * 连续失败退避上限：探活连续失败（切换也救不回）时周期
     * 间隔逐级拉长封顶 300s。debug-681 刘日志 failures 到 5、
     * 每发都切前置，YouTube 一分多钟缓存不出——全前置不通时
     * 高频切只会反复打断连接。流量触发（用户正在等网）不受
     * 退避影响，仍按 30s 去抖即时探。
     */
    const val MAX_BACKOFF_PROBE_INTERVAL_MS = 300_000L

    /**
     * 含退避的探活间隔：失败 <3 次用档位间隔；>=3 次每多
     * 一次翻倍（3 次 2 倍、4 次 4 倍…），封顶
     * [MAX_BACKOFF_PROBE_INTERVAL_MS]。成功清零失败计数后
     * 自动回到档位间隔。
     */
    fun probeIntervalMs(powerSaving: Boolean, consecutiveFailures: Int): Long {
        val base = probeIntervalMs(powerSaving)
        if (consecutiveFailures < 3) return base
        val shift = (consecutiveFailures - 2).coerceAtMost(4)
        return (base shl shift).coerceAtMost(MAX_BACKOFF_PROBE_INTERVAL_MS)
    }

    /**
     * 切前置所需的连续探活失败次数：单次失败不切（双端点
     * 仍可能同刻抖动/端点故障），连续 2 次才切。运行时首次
     * 失败后 2s 立即确认探一发，不等下一周期，用户等网
     * 时延只多约 2s+一发探活。
     */
    const val SWITCH_FAILURE_THRESHOLD = 2

    /** 首次失败后确认探的间隔。 */
    const val CONFIRM_PROBE_DELAY_MS = 2_000L

    /** 是否已达到切前置的连续失败门槛。 */
    fun shouldSwitchAfterFailures(consecutiveFailures: Int): Boolean =
        consecutiveFailures >= SWITCH_FAILURE_THRESHOLD

    /**
     * 一轮恢复最多试几个前置：切后立即探活验证，不通继续
     * 切下一个，最多 3 个；3 个都不通停手退避，不再横跳
     * 打断连接（debug-681 failures=5 连切教训）。
     */
    const val MAX_SWITCH_ATTEMPTS_PER_RECOVERY = 3

    /** 切后验证失败是否还能再试下一个前置（attempt 从 1 计）。 */
    fun canTryNextFront(attempt: Int): Boolean =
        attempt in 1 until MAX_SWITCH_ATTEMPTS_PER_RECOVERY

    /**
     * 睡眠污染判定：硬超时且整发耗时远超硬超时（>硬超时+5s），
     * 说明探活跨了深睡冻结（debug-681 traffic probe_ms=236029、
     * 18610 等），这一发测的是睡眠不是链路，不算失败、不切
     * 前置；醒来后立即重探一发，只看醒来后的结果。正常硬
     * 超时（约 5006ms）是真失败，照常计数。
     */
    const val SLEEP_CONTAMINATION_GRACE_MS = 5_000L

    fun isSleepContaminatedProbe(probeMs: Long, hardTimedOut: Boolean): Boolean =
        hardTimedOut &&
            probeMs > PROBE_HARD_TIMEOUT_MS + SLEEP_CONTAMINATION_GRACE_MS

    /**
     * 流量触发门槛：无有意义流量达到 60s 后再出现流量
     * （用户打开别的软件/点链接），且距上次探活已 30s，
     * 立即探一发不等周期。连续流量中不触发（链路正在被
     * 真实流量验证，失效走内核健康信号快路径），避免
     * 刷视频时每 30s 白探一发耗电。
     */
    const val TRAFFIC_PROBE_MIN_IDLE_MS = 60_000L
    const val TRAFFIC_PROBE_MIN_PROBE_AGE_MS = 30_000L

    /** 单发探针超时预算（秒）：与回前台探针一致，不等 DNS 长超时。 */
    const val PROBE_TIMEOUT_SECONDS = 3L

    /**
     * 整发探活硬超时：5s。单端点 3s 超时挡不住深睡冻结——
     * 刘日志 2027-01-02 alarm 探活 probe_ms=191371：进程被
     * 系统冻结时 socket 超时不跑，醒来才返回，链路死活
     * 3 分钟没人知道。整发（含串行第二端点确认）超过 5s
     * 直接判失败切前置，不等挂起的请求自己返回；冻结中
     * 没有代码能跑，判定时点是唤醒瞬间（硬超时计时含
     * 睡眠时长，醒来立即到期），不再多等 socket 超时。
     */
    const val PROBE_HARD_TIMEOUT_MS = 5_000L

    /**
     * 整发探活是否已硬超时。probeStartMs 未知（<=0）不判
     * 超时，避免未知时刻误杀；恰好 5s 算超时。
     */
    fun isProbeHardTimedOut(
        probeStartMs: Long,
        nowMs: Long,
        hardTimeoutMs: Long = PROBE_HARD_TIMEOUT_MS
    ): Boolean {
        if (probeStartMs <= 0L) return false
        return nowMs - probeStartMs >= hardTimeoutMs
    }

    /** 失败计数达到此值视为“连续/成串失败”，可申请绕过冷却。 */
    const val COOLDOWN_BYPASS_FAILURE_THRESHOLD = 3

    /**
     * 非回前台绕过的最小间隔：同一前置组 5 分钟内只绕过一次。
     * 绕过后仍重记 60s 冷却，正常尝试节奏不变；预算只限制
     * “提前”次数，避免双前置都坏时信号连发导致来回横跳。
     */
    const val COOLDOWN_BYPASS_MIN_INTERVAL_MS = 5 * 60 * 1000L

    /**
     * alarm 兜底提前量：深睡推迟协程 delay 时 alarm 唤醒补探，
     * 允许比间隔早 30s 触发（alarm 本身非精确），去重靠
     * lastProbeAtMs + 在飞标记，不会与 delay 循环双发。
     */
    const val ALARM_EARLY_TOLERANCE_MS = 30_000L

    /**
     * 现在是否该跑一发后台探活。powerSaving / appInForeground
     * 显式入参但不作门控：省电降档（命令通道降频、释放锁）
     * 与切后台都不得暂停探活，否则假连接又要等用户回来。
     * 未知上次时刻（<=0，如刚连接）按到期处理，但运行时循环
     * 首发在连接后一个间隔，不在连接瞬间打扰启动。
     */
    @Suppress("UNUSED_PARAMETER")
    fun shouldRunBackgroundProbe(
        serviceRunning: Boolean,
        serviceStarting: Boolean,
        stopping: Boolean,
        manuallyStopped: Boolean,
        powerSaving: Boolean,
        appInForeground: Boolean,
        lastProbeAtMs: Long,
        nowMs: Long,
        intervalMs: Long = PROBE_INTERVAL_MS
    ): Boolean {
        if (!serviceRunning || serviceStarting || stopping || manuallyStopped) {
            return false
        }
        // powerSaving / appInForeground 只记录进日志，不暂停探活。
        if (lastProbeAtMs <= 0L) return true
        return nowMs - lastProbeAtMs >= intervalMs
    }

    /** 距下一发探活的等待毫秒；已到期或未知上次时刻为 0。 */
    fun nextProbeDelayMs(
        lastProbeAtMs: Long,
        nowMs: Long,
        intervalMs: Long = PROBE_INTERVAL_MS
    ): Long {
        if (lastProbeAtMs <= 0L) return 0L
        return (lastProbeAtMs + intervalMs - nowMs).coerceAtLeast(0L)
    }

    /** alarm 唤醒时是否已到期补探（容忍非精确 alarm 的提前量）。 */
    fun isAlarmProbeDue(
        lastProbeAtMs: Long,
        nowMs: Long,
        intervalMs: Long = PROBE_INTERVAL_MS
    ): Boolean {
        if (lastProbeAtMs <= 0L) return true
        return nowMs - lastProbeAtMs >= intervalMs - ALARM_EARLY_TOLERANCE_MS
    }

    enum class CooldownBypass {
        /** 不绕过，守冷却。 */
        NONE,

        /** 回前台探针刚实测失败：既有行为，不受预算限制。 */
        FOREGROUND_PROBE_FAILED,

        /** 后台探活双端点确认失败：不等用户切回 App。 */
        BACKGROUND_PROBE_FAILED,

        /** 内核信号失败计数成串（>= 阈值）：冷却不该挡住恢复。 */
        REPEATED_FAILURES
    }

    /**
     * 前置切换冷却绕过判定。
     *
     * - 回前台探针失败：无条件绕过（探针自身 60s 去抖，既有行为）；
     * - 后台探活失败（双端点都失败才算，运行时保证）或失败计数
     *   >= [COOLDOWN_BYPASS_FAILURE_THRESHOLD]：预算内绕过，
     *   同组距上次非回前台绕过不足
     *   [COOLDOWN_BYPASS_MIN_INTERVAL_MS] 时守冷却；
     * - 其余（单次零星失败、预热失败等）守冷却，防横跳。
     *
     * lastBypassAtMs 未知（<=0）按从未绕过处理。
     */
    fun detourCooldownBypass(
        foregroundRecovery: Boolean,
        backgroundProbeRecovery: Boolean,
        probeFailed: Boolean,
        failureCount: Int,
        lastBypassAtMs: Long,
        nowMs: Long
    ): CooldownBypass {
        if (!probeFailed && failureCount < COOLDOWN_BYPASS_FAILURE_THRESHOLD) {
            return CooldownBypass.NONE
        }
        if (foregroundRecovery && probeFailed) {
            return CooldownBypass.FOREGROUND_PROBE_FAILED
        }
        val budgetAvailable = lastBypassAtMs <= 0L ||
            nowMs - lastBypassAtMs >= COOLDOWN_BYPASS_MIN_INTERVAL_MS
        if (!budgetAvailable) return CooldownBypass.NONE
        return when {
            backgroundProbeRecovery && probeFailed ->
                CooldownBypass.BACKGROUND_PROBE_FAILED
            failureCount >= COOLDOWN_BYPASS_FAILURE_THRESHOLD ->
                CooldownBypass.REPEATED_FAILURES
            else -> CooldownBypass.NONE
        }
    }

    /**
     * 流量恢复是否触发即时探活：有流量增量（打开别的软件的
     * 请求字节，链路已死时只有上行小包也算）、此前空闲达到
     * [TRAFFIC_PROBE_MIN_IDLE_MS]（lastMeaningfulTrafficAtMs
     * 未知按长空闲，连接后一直没流量正是此景）、距上次探活
     * 达到 [TRAFFIC_PROBE_MIN_PROBE_AGE_MS]（刚探过且成功
     * 说明链路刚验证过，不重复探；也作触发去抖）。
     * 服务未运行/启动中/停止中/手动停止不触发。
     */
    fun shouldTriggerTrafficProbe(
        hasTrafficDelta: Boolean,
        serviceRunning: Boolean,
        serviceStarting: Boolean,
        stopping: Boolean,
        manuallyStopped: Boolean,
        lastMeaningfulTrafficAtMs: Long,
        lastProbeAtMs: Long,
        nowMs: Long
    ): Boolean {
        if (!hasTrafficDelta) return false
        if (!serviceRunning || serviceStarting || stopping || manuallyStopped) {
            return false
        }
        if (lastProbeAtMs <= 0L) return false
        if (nowMs - lastProbeAtMs < TRAFFIC_PROBE_MIN_PROBE_AGE_MS) return false
        if (lastMeaningfulTrafficAtMs > 0L &&
            nowMs - lastMeaningfulTrafficAtMs < TRAFFIC_PROBE_MIN_IDLE_MS
        ) {
            return false
        }
        return true
    }

    /** 绕过原因的日志字段值，与既有 foreground_probe_failed 命名一致。 */
    fun bypassReasonLogValue(bypass: CooldownBypass): String = when (bypass) {
        CooldownBypass.NONE -> "none"
        CooldownBypass.FOREGROUND_PROBE_FAILED -> "foreground_probe_failed"
        CooldownBypass.BACKGROUND_PROBE_FAILED -> "background_probe_failed"
        CooldownBypass.REPEATED_FAILURES -> "repeated_failures_bypass"
    }
}
