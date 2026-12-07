package com.mubox.app.service

import android.content.Context
import android.util.Log
import androidx.work.*
import com.mubox.app.model.SubscriptionUpdateResult
import com.mubox.app.repository.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 兼容层（item 4/6）：订阅自动更新已并入 [BackgroundUpdateWorker] 的单一周期任务，
 * 本类的 schedule / cancel / rescheduleAll 全部转调合并任务，不再单独入队。
 * doWork 保留：升级前已入队的旧周期任务可能在首次重算前触发一次，仍按原逻辑执行一次。
 */
class SubscriptionAutoUpdateWorker(
    context: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(context, workerParams) {

    companion object {
        private const val TAG = "SubscriptionAutoUpdate"

        fun normalizeIntervalMinutes(intervalMinutes: Int): Int {
            return BackgroundUpdatePolicy.normalizeIntervalMinutes(intervalMinutes)
        }

        /**
         * @param context Context
         * @param profileId 兼容旧调用点保留；合并任务按全部配置重算窗口，不再按单个配置入队
         */
        fun schedule(context: Context, profileId: String, intervalMinutes: Int) {
            BackgroundUpdateWorker.requestReschedule(context)
        }

        fun cancel(context: Context, profileId: String) {
            BackgroundUpdateWorker.requestReschedule(context)
        }

        fun cancelAll(context: Context) {
            BackgroundUpdateWorker.cancelLegacyWorks(context)
            BackgroundUpdateWorker.requestReschedule(context)
        }

        suspend fun rescheduleAll(context: Context) {
            BackgroundUpdateWorker.rescheduleAll(context)
        }
    }

    @Suppress("CognitiveComplexMethod")
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val profileId = inputData.getString("profile_id")

        if (profileId.isNullOrBlank()) {
            Log.e(TAG, "Profile ID is missing")
            return@withContext Result.failure()
        }

        try {
            val configRepository = ConfigRepository.getInstance(applicationContext)

            val profile = configRepository.profiles.first().find { it.id == profileId }
            if (profile == null) {
                Log.w(TAG, "Profile not found: $profileId, cancelling auto-update")
                cancel(applicationContext, profileId)
                return@withContext Result.failure()
            }

            if (!profile.enabled) {
                cancel(applicationContext, profileId)
                return@withContext Result.success()
            }

            if (profile.autoUpdateInterval <= 0) {
                cancel(applicationContext, profileId)
                return@withContext Result.success()
            }

            when (val result = configRepository.updateProfile(profileId)) {
                is SubscriptionUpdateResult.SuccessNoChanges,
                is SubscriptionUpdateResult.SuccessWithChanges -> Result.success()

                is SubscriptionUpdateResult.Failed -> {
                    Log.w(
                        TAG,
                        "Auto-update failed for profile: $profileId, " +
                            "profile=${result.profileName}, error=${result.error}"
                    )
                    if (runAttemptCount < 3) {
                        Result.retry()
                    } else {
                        Result.failure()
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Auto-update failed for profile: $profileId", e)

            if (runAttemptCount < 3) {
                Result.retry()
            } else {
                Result.failure()
            }
        }
    }
}
