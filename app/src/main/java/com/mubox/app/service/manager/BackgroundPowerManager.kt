package com.mubox.app.service.manager

import android.os.SystemClock
import android.util.Log
import com.mubox.app.repository.LogRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BackgroundPowerManager(
    private val serviceScope: CoroutineScope
) {
    companion object {
        private const val TAG = "BackgroundPowerManager"

        const val DEFAULT_BACKGROUND_THRESHOLD_MS = 15 * 60 * 1000L

        const val MIN_THRESHOLD_MS = 5 * 60 * 1000L

        const val MAX_THRESHOLD_MS = 2 * 60 * 60 * 1000L

        internal fun remainingPowerSavingDelayMs(
            thresholdMs: Long,
            userAwayAtMs: Long,
            nowMs: Long
        ): Long {
            if (thresholdMs == Long.MAX_VALUE || userAwayAtMs <= 0L) return thresholdMs
            val awayDurationMs = (nowMs - userAwayAtMs).coerceAtLeast(0L)
            return (thresholdMs - awayDurationMs).coerceAtLeast(0L)
        }
    }

    enum class PowerMode {
        NORMAL,
        POWER_SAVING
    }

    interface Callbacks {
        fun suspendNonEssentialProcesses()

        fun resumeNonEssentialProcesses()
    }

    private var callbacks: Callbacks? = null
    private var backgroundThresholdMs: Long = DEFAULT_BACKGROUND_THRESHOLD_MS
    private var powerSavingJob: Job? = null
    private val powerStateLock = Any()

    @Volatile
    private var currentMode: PowerMode = PowerMode.NORMAL

    @Volatile
    private var userAwayAtMs: Long = 0L

    @Volatile
    private var isAppInBackground: Boolean = false

    @Volatile
    private var isScreenOff: Boolean = false

    @Volatile
    private var backgroundStartTimeMs: Long = 0L

    private val logRepo by lazy { LogRepository.getInstance() }

    private fun logState(message: String) {
        Log.i(TAG, message)
        runCatching { logRepo.addLog("INFO [Power] $message") }
    }

    val powerMode: PowerMode get() = currentMode

    val isPowerSaving: Boolean get() = currentMode == PowerMode.POWER_SAVING

    private val isUserAway: Boolean get() = isAppInBackground || isScreenOff

    fun init(callbacks: Callbacks, thresholdMs: Long = DEFAULT_BACKGROUND_THRESHOLD_MS) {
        this.callbacks = callbacks
        this.backgroundThresholdMs = if (thresholdMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            thresholdMs.coerceIn(MIN_THRESHOLD_MS, MAX_THRESHOLD_MS)
        }
        val thresholdDisplay = if (backgroundThresholdMs == Long.MAX_VALUE) "NEVER" else "${backgroundThresholdMs / 1000 / 60}min"
        Log.i(TAG, "BackgroundPowerManager initialized (threshold=$thresholdDisplay)")
    }

    fun initializeDeviceState(screenOn: Boolean, appInForeground: Boolean?) {
        val wasAppInBackground = isAppInBackground
        // null = 未知：保留 IPC 已知电平，不覆盖回放结果；初始默认在场。
        if (appInForeground != null) {
            isAppInBackground = !appInForeground
        }
        isScreenOff = !screenOn
        if (isAppInBackground) {
            if (!wasAppInBackground || backgroundStartTimeMs == 0L) {
                backgroundStartTimeMs = SystemClock.elapsedRealtime()
            }
        } else {
            backgroundStartTimeMs = 0L
        }
        Log.i(TAG, "Initial device state applied: screenOn=$screenOn appInForeground=$appInForeground")
        evaluateUserPresence()
    }

    fun setThreshold(thresholdMs: Long) {
        backgroundThresholdMs = if (thresholdMs == Long.MAX_VALUE) {
            Long.MAX_VALUE
        } else {
            thresholdMs.coerceIn(MIN_THRESHOLD_MS, MAX_THRESHOLD_MS)
        }
        val thresholdDisplay = if (backgroundThresholdMs == Long.MAX_VALUE) "NEVER" else "${backgroundThresholdMs / 1000 / 60}min"
        Log.i(TAG, "Threshold updated to $thresholdDisplay")
        if (isUserAway) {
            schedulePowerSaving()
        }
    }

    fun onAppBackground() {
        if (!isAppInBackground) {
            isAppInBackground = true
            backgroundStartTimeMs = SystemClock.elapsedRealtime()
            Log.i(TAG, "[IPC] App entered background at $backgroundStartTimeMs")
        }
        // 电平校准：标志已是目标值也复查，不能边沿早退后永不评估。
        evaluateUserPresence()
    }

    fun onAppForeground() {
        // 无条件清标志并复查：旧实现标志错位（已清）时直接 return，
        // 省电模式永远退不出（isScreenOff 残留/双门边沿丢失）。
        val now = SystemClock.elapsedRealtime()
        val backgroundDuration = if (backgroundStartTimeMs > 0) {
            now - backgroundStartTimeMs
        } else {
            0L
        }
        val wasInBackground = isAppInBackground
        isAppInBackground = false
        // 回到前台必然亮屏：顺带校准可能漏收的亮屏广播残留标志。
        isScreenOff = false
        if (wasInBackground) {
            logState("[IPC] App returned to foreground after ${backgroundDuration / 1000}s")
        } else {
            logState("[IPC] App foreground recalibrated (flag already clear), re-evaluating power state")
        }
        backgroundStartTimeMs = 0L
        evaluateUserPresence()
    }

    fun onScreenOff() {
        if (!isScreenOff) {
            isScreenOff = true
            Log.i(TAG, "[Screen] Screen turned OFF")
        }
        evaluateUserPresence()
    }

    fun onScreenOn() {
        val wasScreenOff = isScreenOff
        isScreenOff = false
        if (wasScreenOff) {
            logState("[Screen] Screen turned ON")
        }
        evaluateUserPresence()
    }

    private fun evaluateUserPresence() {
        if (isUserAway) {
            val thresholdDisplay = synchronized(powerStateLock) {
                if (userAwayAtMs != 0L) {
                    null
                } else {
                    userAwayAtMs = SystemClock.elapsedRealtime()
                    if (backgroundThresholdMs == Long.MAX_VALUE) {
                        "NEVER"
                    } else {
                        "${backgroundThresholdMs / 1000 / 60}min"
                    }
                }
            }
            if (thresholdDisplay != null) {
                Log.i(
                    TAG,
                    "User away (background=$isAppInBackground, " +
                        "screenOff=$isScreenOff), threshold=$thresholdDisplay"
                )
            }
            schedulePowerSaving()
            return
        }

        val awayDuration = synchronized(powerStateLock) {
            powerSavingJob?.cancel()
            powerSavingJob = null
            val duration = userAwayAtMs.takeIf { it > 0L }?.let {
                SystemClock.elapsedRealtime() - it
            }
            userAwayAtMs = 0L
            duration
        }
        if (awayDuration != null) {
            Log.i(TAG, "User returned after ${awayDuration / 1000}s")
        }
        exitPowerSavingMode()
    }

    private fun schedulePowerSaving() {
        val scheduledJob = synchronized(powerStateLock) {
            powerSavingJob?.cancel()
            powerSavingJob = null
            if (!isUserAway || backgroundThresholdMs == Long.MAX_VALUE || currentMode == PowerMode.POWER_SAVING) {
                return
            }

            val remainingDelayMs = remainingPowerSavingDelayMs(
                thresholdMs = backgroundThresholdMs,
                userAwayAtMs = userAwayAtMs,
                nowMs = SystemClock.elapsedRealtime()
            )
            serviceScope.launch(start = CoroutineStart.LAZY) {
                delay(remainingDelayMs)
                val shouldEnterPowerSaving = synchronized(powerStateLock) {
                    if (powerSavingJob !== coroutineContext[Job]) {
                        false
                    } else {
                        powerSavingJob = null
                        isUserAway
                    }
                }
                if (shouldEnterPowerSaving) {
                    enterPowerSavingMode()
                }
            }.also { powerSavingJob = it }
        }
        scheduledJob.start()
    }

    private fun enterPowerSavingMode() {
        val activeCallbacks = synchronized(powerStateLock) {
            if (currentMode == PowerMode.POWER_SAVING) return
            currentMode = PowerMode.POWER_SAVING
            callbacks
        }
        activeCallbacks?.suspendNonEssentialProcesses()
        logState("Entered power saving mode")
    }

    private fun exitPowerSavingMode() {
        val activeCallbacks = synchronized(powerStateLock) {
            if (currentMode == PowerMode.NORMAL) return
            currentMode = PowerMode.NORMAL
            callbacks
        }
        activeCallbacks?.resumeNonEssentialProcesses()
        logState("Exited power saving mode")
    }

    fun forceEnterPowerSaving() {
        enterPowerSavingMode()
    }

    fun forceExitPowerSaving() {
        exitPowerSavingMode()
    }

    fun cleanup() {
        // 先 resume 再清 callbacks：旧实现直接清模式不清回调，
        // 省电中 cleanup 后命令通道间隔永远停在降频档。
        exitPowerSavingMode()
        synchronized(powerStateLock) {
            powerSavingJob?.cancel()
            powerSavingJob = null
            currentMode = PowerMode.NORMAL
        }
        isAppInBackground = false
        isScreenOff = false
        userAwayAtMs = 0L
        backgroundStartTimeMs = 0L
        callbacks = null
        Log.i(TAG, "BackgroundPowerManager cleaned up")
    }

    fun getStats(): Map<String, Any> {
        return mapOf(
            "currentMode" to currentMode.name,
            "isAppInBackground" to isAppInBackground,
            "isScreenOff" to isScreenOff,
            "isUserAway" to isUserAway,
            "thresholdMin" to if (backgroundThresholdMs == Long.MAX_VALUE) {
                Long.MAX_VALUE
            } else {
                backgroundThresholdMs / 1000 / 60
            },
            "awayDurationSec" to if (userAwayAtMs > 0) {
                (SystemClock.elapsedRealtime() - userAwayAtMs) / 1000
            } else {
                0L
            },
            "backgroundDurationSec" to if (backgroundStartTimeMs > 0) {
                (SystemClock.elapsedRealtime() - backgroundStartTimeMs) / 1000
            } else {
                0L
            }
        )
    }
}
