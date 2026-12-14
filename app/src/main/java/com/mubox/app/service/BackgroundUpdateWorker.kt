package com.mubox.app.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager
import android.util.Log
import androidx.work.*
import com.mubox.app.model.ProfileType
import com.mubox.app.model.RuleSetType
import com.mubox.app.model.SubscriptionUpdateResult
import com.mubox.app.repository.*
import com.mubox.app.repository.awaitInitialProfilesLoaded
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit

/**
 * 后台更新合并任务（item 4/6）：订阅自动更新 + 规则集自动更新合并为单一周期任务，
 * 设备一次唤醒完成两件事，不再由两个独立任务各唤醒一次。
 *
 * 调度规则：
 * - 合并窗口取两者中更严格（更小）的间隔，各自仍按原最小间隔 15 分钟归一；
 *   窗口内每个订阅按自身的 lastUpdated 判断是否到期，规则集按
 *   lastBackgroundRuleSetUpdateMs 判断是否到期——窗口变密不会
 *   让低频任务提前多跑。
 * - 订阅阶段是廉价条件请求（ETag/304，item 1/6），到期就跑；规则集全量下载
 *   只在亮屏且不限量网络/充电时跑，否则走廉价检查（缺失/过期才下载），
 *   超过 2 倍间隔仍未跑则强制全量，避免无限期拖延。
 * - 失败退避基数每次入队抖动 10~14 分钟，与其它任务的固定退避错开。
 * - 熄屏运行时只留一条汇总日志，不逐条打日志。
 *
 * 升级兼容：旧版的两个独立周期任务仍在 WorkManager 队列里，重算窗口时
 * cancelLegacyWorks 会先取消它们；旧 Worker 类保留为兼容层，其 schedule /
 * cancel 入口全部转调本任务，不再单独入队。
 */
internal object BackgroundUpdatePolicy {
    internal const val MIN_INTERVAL_MINUTES = 15
    internal const val MAX_RUN_ATTEMPTS = 3
    internal const val BASE_BACKOFF_MINUTES = 10
    internal const val BACKOFF_JITTER_MINUTES = 5
    internal const val RULESET_OVERDUE_MULTIPLIER = 2L

    fun normalizeIntervalMinutes(intervalMinutes: Int): Int {
        return when {
            intervalMinutes <= 0 -> 0
            intervalMinutes < MIN_INTERVAL_MINUTES -> MIN_INTERVAL_MINUTES
            else -> intervalMinutes
        }
    }

    /**
     * 合并窗口间隔：所有启用订阅的归一化间隔与规则集间隔中最小者；
     * 没有任何启用任务时返回 0（调用方取消合并任务）。
     */
    fun mergedIntervalMinutes(
        subscriptionIntervals: List<Int>,
        ruleSetIntervalMinutes: Int,
        ruleSetEnabled: Boolean
    ): Int {
        val candidates = subscriptionIntervals
            .map { normalizeIntervalMinutes(it) }
            .filter { it > 0 }
            .toMutableList()
        if (ruleSetEnabled) {
            normalizeIntervalMinutes(ruleSetIntervalMinutes)
                .takeIf { it > 0 }
                ?.let { candidates += it }
        }
        return candidates.minOrNull() ?: 0
    }

    /**
     * 单个订阅是否到期。lastUpdated <= 0（未知）或时钟回拨时按“包含”处理：
     * 宁可多跑一次，也不静默跳过一次应有的更新。
     */
    fun isSubscriptionProfileDue(nowMs: Long, lastUpdatedMs: Long, intervalMinutes: Int): Boolean {
        if (intervalMinutes <= 0) return false
        if (lastUpdatedMs <= 0) return true
        val elapsedMs = nowMs - lastUpdatedMs
        if (elapsedMs < 0) return true
        return elapsedMs >= intervalMinutes.toLong() * 60_000L
    }

    enum class RuleSetPhaseDecision {
        SKIP,
        CHEAP_CHECK,
        FULL_REFRESH
    }

    /**
     * 规则集阶段的执行决策：
     * - 未启用/未到期 -> SKIP；
     * - 到期且亮屏 + 大下载条件满足（不限量网络或充电中）-> FULL_REFRESH；
     * - 到期但熄屏或计量网络 -> CHEAP_CHECK（只下载缺失/过期的，缓存新鲜的不下载）；
     * - 超过 2 倍间隔仍未跑 -> FULL_REFRESH（兜底，不让更新无限期拖延）；
     * - 上次运行时间未知（0）或时钟回拨 -> 按到期处理。
     */
    fun decideRuleSetPhase(
        nowMs: Long,
        lastRunMs: Long,
        intervalMinutes: Int,
        screenOff: Boolean,
        largeDownloadAllowed: Boolean
    ): RuleSetPhaseDecision {
        if (intervalMinutes <= 0) return RuleSetPhaseDecision.SKIP
        if (lastRunMs > 0) {
            val elapsedMs = nowMs - lastRunMs
            val intervalMs = intervalMinutes.toLong() * 60_000L
            if (elapsedMs >= 0 && elapsedMs < intervalMs) {
                return RuleSetPhaseDecision.SKIP
            }
            if (elapsedMs >= RULESET_OVERDUE_MULTIPLIER * intervalMs) {
                return RuleSetPhaseDecision.FULL_REFRESH
            }
            // elapsedMs < 0（时钟回拨）按到期处理，落到下面的条件分支。
        }
        return if (!screenOff && largeDownloadAllowed) {
            RuleSetPhaseDecision.FULL_REFRESH
        } else {
            RuleSetPhaseDecision.CHEAP_CHECK
        }
    }

    /**
     * 抖动退避基数：baseMinutes ~ baseMinutes + [BACKOFF_JITTER_MINUTES] 分钟，
     * 同一 salt 结果确定，便于测试；入队时用当前分钟做 salt，每次入队的
     * 退避基数不同，失败重试不与其它任务对齐唤醒。
     */
    fun jitteredBackoffDelayMinutes(baseMinutes: Int, salt: Int): Int {
        return baseMinutes + Math.floorMod(salt, BACKOFF_JITTER_MINUTES)
    }

    /**
     * 是否熄屏。拿不到 PowerManager 时按亮屏处理：未知按“包含”处理，
     * 不静默跳过更新。
     */
    fun isScreenOff(context: Context): Boolean {
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.let { !it.isInteractive } ?: false
    }

    /**
     * 是否允许大下载：不限量网络（通常是 Wi-Fi）或充电中。
     * 计量网络 + 未充电时只允许廉价检查，不拉全量规则集。
     */
    fun isLargeDownloadAllowed(context: Context): Boolean {
        val connectivityManager =
            context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val capabilities = connectivityManager?.getNetworkCapabilities(connectivityManager.activeNetwork)
        if (capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == true) {
            return true
        }
        val batteryManager = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return batteryManager?.isCharging == true
    }
}

class BackgroundUpdateWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        private const val TAG = "BackgroundUpdate"
        internal const val WORK_NAME = "background_auto_update"
        internal const val LEGACY_RULESET_WORK_NAME = "ruleset_global_auto_update"
        internal const val LEGACY_SUBSCRIPTION_WORK_TAG = "SubscriptionAutoUpdate"

        private val rescheduleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        // Tag encoding the scheduled period, so a later rescheduleAll can
        // tell "same interval already enqueued" apart from an interval
        // change without persisting extra state.
        private fun intervalTag(intervalMinutes: Int): String = "interval:$intervalMinutes"

        /**
         * True when an active (enqueued/running/blocked) periodic work with
         * the same interval tag already exists. Re-enqueueing with REPLACE
         * in that case resets the period from now, so an app that is opened
         * more often than the interval (e.g. daily opens vs a 24h period)
         * would starve the worker forever. Unknown/failed lookup returns
         * false: reschedule rather than silently skip.
         */
        private fun hasActiveWorkWithInterval(
            workManager: WorkManager,
            intervalMinutes: Int
        ): Boolean {
            val workInfos = runCatching {
                workManager.getWorkInfosForUniqueWork(WORK_NAME).get()
            }.getOrNull() ?: return false
            return workInfos.any { info ->
                info.state in setOf(
                    WorkInfo.State.ENQUEUED,
                    WorkInfo.State.RUNNING,
                    WorkInfo.State.BLOCKED
                ) && intervalTag(intervalMinutes) in info.tags
            }
        }

        /**
         * 同步调用点（设置变更、配置增删改）用的重算入口：不直接入队，
         * 后台按最新配置 + 设置重算单一合并窗口。
         */
        fun requestReschedule(context: Context) {
            rescheduleScope.launch {
                rescheduleAll(context.applicationContext)
            }
        }

        /**
         * 取消旧版本遗留的两个独立周期任务，防止与合并任务并行唤醒设备。
         * 每次重算窗口前都调用：升级后首次启动即清掉旧任务。
         */
        fun cancelLegacyWorks(context: Context) {
            val workManager = WorkManager.getInstance(context)
            workManager.cancelUniqueWork(LEGACY_RULESET_WORK_NAME)
            workManager.cancelAllWorkByTag(LEGACY_SUBSCRIPTION_WORK_TAG)
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        suspend fun rescheduleAll(context: Context) = withContext(Dispatchers.IO) {
            try {
                val appContext = context.applicationContext
                cancelLegacyWorks(appContext)
                val configRepository = ConfigRepository.getInstance(appContext)
                val settingsRepository = SettingsRepository.getInstance(appContext)
                // 冷启动时 profiles 异步加载未完成会拿到空列表，误判无订阅并取消周期任务
                configRepository.awaitInitialProfilesLoaded()
                val profiles = configRepository.profiles.first()
                val settings = settingsRepository.settings.first()

                val subscriptionIntervals = profiles
                    .filter { profile ->
                        profile.type == ProfileType.Subscription &&
                            profile.enabled &&
                            profile.autoUpdateInterval > 0
                    }
                    .map { it.autoUpdateInterval }
                val intervalMinutes = BackgroundUpdatePolicy.mergedIntervalMinutes(
                    subscriptionIntervals = subscriptionIntervals,
                    ruleSetIntervalMinutes = settings.ruleSetAutoUpdateInterval,
                    ruleSetEnabled = settings.ruleSetAutoUpdateEnabled
                )

                if (intervalMinutes <= 0) {
                    cancel(appContext)
                    return@withContext
                }

                val workManager = WorkManager.getInstance(appContext)
                // Same interval already scheduled: keep the existing period
                // (KEEP semantics for the unchanged case). Only an interval
                // change, a missing/finished work, or an unknown lookup
                // falls through to REPLACE below.
                if (hasActiveWorkWithInterval(workManager, intervalMinutes)) {
                    return@withContext
                }
                val constraints = Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED)
                    .build()
                val backoffMinutes = BackgroundUpdatePolicy.jitteredBackoffDelayMinutes(
                    baseMinutes = BackgroundUpdatePolicy.BASE_BACKOFF_MINUTES,
                    salt = (System.currentTimeMillis() / 60_000L).toInt()
                )

                val workRequest = PeriodicWorkRequestBuilder<BackgroundUpdateWorker>(
                    intervalMinutes.toLong(),
                    TimeUnit.MINUTES
                )
                    .addTag(TAG)
                    .addTag(intervalTag(intervalMinutes))
                    .setConstraints(constraints)
                    .setBackoffCriteria(
                        BackoffPolicy.LINEAR,
                        backoffMinutes.toLong(),
                        TimeUnit.MINUTES
                    )
                    .build()

                workManager.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.REPLACE,
                    workRequest
                )
            } catch (e: Exception) {
                Log.e(TAG, "Failed to reschedule background update task", e)
            }
        }
    }

    @Suppress("LongMethod", "CognitiveComplexMethod")
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val screenOff = BackgroundUpdatePolicy.isScreenOff(applicationContext)
        val largeDownloadAllowed = BackgroundUpdatePolicy.isLargeDownloadAllowed(applicationContext)
        var retryableFailure = false
        var subscriptionChecked = 0
        var subscriptionFailed = 0
        var ruleSetDecision = BackgroundUpdatePolicy.RuleSetPhaseDecision.SKIP
        var ruleSetSucceeded = 0
        var ruleSetFailed = 0

        // Phase 1: subscription updates first. 廉价条件请求（ETag/304），
        // 到期就跑，熄屏也不跳过；单个订阅失败不跳过其余订阅，
        // 第一阶段失败也不跳过第二阶段——两阶段相互独立。
        try {
            val configRepository = ConfigRepository.getInstance(applicationContext)
            configRepository.awaitInitialProfilesLoaded()
            val profiles = configRepository.profiles.first()
            profiles
                .filter { it.type == ProfileType.Subscription && it.enabled }
                .forEach { profile ->
                    if (!BackgroundUpdatePolicy.isSubscriptionProfileDue(
                            nowMs = nowMs,
                            lastUpdatedMs = profile.lastUpdated,
                            intervalMinutes = profile.autoUpdateInterval
                        )
                    ) {
                        return@forEach
                    }
                    subscriptionChecked++
                    try {
                        when (val result = configRepository.updateProfile(profile.id)) {
                            is SubscriptionUpdateResult.SuccessNoChanges,
                            is SubscriptionUpdateResult.SuccessWithChanges -> Unit

                            is SubscriptionUpdateResult.Failed -> {
                                subscriptionFailed++
                                retryableFailure = true
                                if (!screenOff) {
                                    Log.w(
                                        TAG,
                                        "Auto-update failed for profile: ${profile.id}, " +
                                            "profile=${result.profileName}, error=${result.error}"
                                    )
                                }
                            }
                        }
                    } catch (e: Exception) {
                        subscriptionFailed++
                        retryableFailure = true
                        Log.e(TAG, "Auto-update failed for profile: ${profile.id}", e)
                    }
                }
        } catch (e: Exception) {
            retryableFailure = true
            Log.e(TAG, "Subscription auto-update failed", e)
        }

        // Phase 2: rule set updates. 全量下载只在亮屏且不限量网络/充电时跑；
        // 熄屏或计量网络时只做廉价检查（缺失/过期才下载）；超过 2 倍间隔
        // 仍未跑则强制全量，不让规则集无限期过期。
        try {
            val settingsRepository = SettingsRepository.getInstance(applicationContext)
            val ruleSetRepository = RuleSetRepository.getInstance(applicationContext)
            val settings = settingsRepository.settings.first()

            if (settings.ruleSetAutoUpdateEnabled) {
                ruleSetDecision = BackgroundUpdatePolicy.decideRuleSetPhase(
                    nowMs = nowMs,
                    lastRunMs = settings.lastBackgroundRuleSetUpdateMs,
                    intervalMinutes = settings.ruleSetAutoUpdateInterval,
                    screenOff = screenOff,
                    largeDownloadAllowed = largeDownloadAllowed
                )
                if (ruleSetDecision != BackgroundUpdatePolicy.RuleSetPhaseDecision.SKIP) {
                    val remoteRuleSets = settings.ruleSets.filter { ruleSet ->
                        ruleSet.enabled && ruleSet.type == RuleSetType.REMOTE
                    }
                    val forceUpdate =
                        ruleSetDecision == BackgroundUpdatePolicy.RuleSetPhaseDecision.FULL_REFRESH
                    remoteRuleSets.forEach { ruleSet ->
                        try {
                            val success = ruleSetRepository.prefetchRuleSet(
                                ruleSet = ruleSet,
                                forceUpdate = forceUpdate,
                                allowNetwork = true
                            )
                            if (success) {
                                ruleSetSucceeded++
                            } else {
                                ruleSetFailed++
                                if (!screenOff) {
                                    Log.w(TAG, "Failed to update rule set: ${ruleSet.tag}")
                                }
                            }
                        } catch (e: Exception) {
                            ruleSetFailed++
                            Log.e(TAG, "Error updating rule set: ${ruleSet.tag}", e)
                        }
                    }
                    if (remoteRuleSets.isNotEmpty() && (ruleSetFailed == 0 || ruleSetSucceeded > 0)) {
                        settingsRepository.setLastBackgroundRuleSetUpdateMs(nowMs)
                    }
                    if (ruleSetFailed > 0 && ruleSetSucceeded == 0) {
                        retryableFailure = true
                    }
                }
            }
        } catch (e: Exception) {
            retryableFailure = true
            Log.e(TAG, "Rule set auto-update failed", e)
        }

        // 熄屏运行时只留一条汇总日志，不逐条打日志；亮屏保持原有逐条日志。
        Log.i(
            TAG,
            "Background update finished: screenOff=$screenOff, " +
                "subscriptions checked=$subscriptionChecked failed=$subscriptionFailed, " +
                "ruleSets decision=$ruleSetDecision " +
                "succeeded=$ruleSetSucceeded failed=$ruleSetFailed"
        )

        when {
            retryableFailure && runAttemptCount < BackgroundUpdatePolicy.MAX_RUN_ATTEMPTS ->
                Result.retry()

            retryableFailure -> Result.failure()
            else -> Result.success()
        }
    }
}
