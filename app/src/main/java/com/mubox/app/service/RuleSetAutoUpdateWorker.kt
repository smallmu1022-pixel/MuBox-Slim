package com.mubox.app.service

import android.content.Context
import android.util.Log
import androidx.work.*
import com.mubox.app.model.RuleSetType
import com.mubox.app.repository.RuleSetRepository
import com.mubox.app.repository.SettingsRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 兼容层（item 4/6）：规则集自动更新已并入 [BackgroundUpdateWorker] 的单一周期任务，
 * 本类的 schedule / cancel / rescheduleAll 全部转调合并任务，不再单独入队。
 * doWork 保留：升级前已入队的旧周期任务可能在首次重算前触发一次，仍按原逻辑执行一次。
 */
class RuleSetAutoUpdateWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        private const val TAG = "RuleSetAutoUpdate"

        fun normalizeIntervalMinutes(intervalMinutes: Int): Int {
            return BackgroundUpdatePolicy.normalizeIntervalMinutes(intervalMinutes)
        }

        /**
         * @param context Context
         */
        fun schedule(context: Context, intervalMinutes: Int) {
            BackgroundUpdateWorker.requestReschedule(context)
        }

        fun cancel(context: Context) {
            BackgroundUpdateWorker.requestReschedule(context)
        }

        suspend fun rescheduleAll(context: Context) {
            BackgroundUpdateWorker.rescheduleAll(context)
        }
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {

        try {
            val settingsRepository = SettingsRepository.getInstance(applicationContext)
            val ruleSetRepository = RuleSetRepository.getInstance(applicationContext)
            val settings = settingsRepository.settings.first()

            if (!settings.ruleSetAutoUpdateEnabled) {
                cancel(applicationContext)
                return@withContext Result.success()
            }

            val remoteRuleSets = settings.ruleSets.filter { ruleSet ->
                ruleSet.enabled && ruleSet.type == RuleSetType.REMOTE
            }

            if (remoteRuleSets.isEmpty()) {
                return@withContext Result.success()
            }

            var successCount = 0
            var failCount = 0

            remoteRuleSets.forEach { ruleSet ->
                try {
                    val success = ruleSetRepository.prefetchRuleSet(
                        ruleSet = ruleSet,
                        forceUpdate = true,
                        allowNetwork = true
                    )
                    if (success) {
                        successCount++
                    } else {
                        failCount++
                        Log.w(TAG, "Failed to update rule set: ${ruleSet.tag}")
                    }
                } catch (e: Exception) {
                    failCount++
                    Log.e(TAG, "Error updating rule set: ${ruleSet.tag}", e)
                }
            }

            when {
                failCount == 0 -> Result.success()
                successCount > 0 -> Result.success()
                runAttemptCount < 3 -> Result.retry()
                else -> Result.failure()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Auto-update failed", e)

            if (runAttemptCount < 3) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }
}
