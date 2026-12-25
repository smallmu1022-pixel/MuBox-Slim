package com.mubox.app.lifecycle

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.mubox.app.ipc.SingBoxRemote
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.BackgroundPowerSavingDelay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object AppLifecycleObserver : DefaultLifecycleObserver {
    private const val TAG = "AppLifecycleObserver"
    private const val ACTION_KILL_PROCESS = "com.mubox.app.ACTION_KILL_MAIN_PROCESS"
    private const val REQUEST_CODE_KILL = 19527
    private const val MAIN_THREAD_WATCHDOG_DELAY_MS = 2_000L
    private const val MAIN_THREAD_WATCHDOG_THRESHOLD_MS = 2_500L

    private val _isAppInForeground = MutableStateFlow(true)
    val isAppInForeground: StateFlow<Boolean> = _isAppInForeground.asStateFlow()

    @Volatile
    private var isRegistered = false

    @Volatile
    private var backgroundTimeoutMs: Long = BackgroundPowerSavingDelay.MINUTES_15.delayMs

    @Volatile
    private var backgroundAtMs: Long = 0L

    /**
     * 最近一次回前台的离开时长（ms）。null = 本进程还没经历过
     * 切后台（主进程被杀重建，离开时长未知，按长后台处理）。
     * 供出口 IP 补拉决定是否跳过错峰。
     */
    @Volatile
    var lastForegroundReturnAwayMs: Long? = null
        private set

    private var appContext: Context? = null

    fun register(context: Context) {
        if (isRegistered) return
        isRegistered = true
        appContext = context.applicationContext
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
        Log.i(TAG, "AppLifecycleObserver registered with ProcessLifecycleOwner")
    }

    fun setBackgroundTimeout(timeoutMs: Long) {
        backgroundTimeoutMs = timeoutMs
        val displayMin = if (timeoutMs == Long.MAX_VALUE) "NEVER" else "${timeoutMs / 1000 / 60}min"
        Log.i(TAG, "Background timeout set to $displayMin")
        // 运行中改阈值且已在后台：kill alarm 按新阈值重排（NEVER 取消），
        // 不能只同步 :bg 一半、主进程还按旧阈值杀/不杀。
        if (!_isAppInForeground.value && backgroundAtMs > 0L) {
            if (timeoutMs == Long.MAX_VALUE) {
                cancelKillAlarm()
            } else {
                scheduleKillAlarm()
            }
        }
    }

    /** kill alarm 触发时刻：后台起点 + 阈值（改阈值重排不重新计时）。 */
    internal fun killAlarmTriggerAtMs(backgroundAtMs: Long, timeoutMs: Long): Long =
        backgroundAtMs + timeoutMs

    override fun onStart(owner: LifecycleOwner) {
        Log.i(TAG, "App entered FOREGROUND")
        _isAppInForeground.value = true
        if (backgroundAtMs > 0L) {
            lastForegroundReturnAwayMs =
                (SystemClock.elapsedRealtime() - backgroundAtMs).coerceAtLeast(0L)
        }
        backgroundAtMs = 0L

        cancelKillAlarm()
        startMainThreadWatchdog()

        SingBoxRemote.notifyAppLifecycle(isForeground = true)
        // 回前台电平校准：主动异步同步一次，不等界面 resume 才发现
        // binder 已失效/状态错位。同步在 IPC 线程，不卡主线程。
        appContext?.let { SingBoxRemote.ensureBound(it) }
    }

    /**
     * 主线程看门狗：回前台后 2 秒的延迟任务若被推迟执行，
     * 说明主线程被堵，记录实际延迟便于定位假死。
     */
    private fun startMainThreadWatchdog() {
        val scheduledAtMs = SystemClock.elapsedRealtime()
        Handler(Looper.getMainLooper()).postDelayed({
            val delayMs = SystemClock.elapsedRealtime() - scheduledAtMs
            if (delayMs > MAIN_THREAD_WATCHDOG_THRESHOLD_MS) {
                Log.w(
                    TAG,
                    "Main thread watchdog: foreground task delayed ${delayMs}ms " +
                        "(expected ${MAIN_THREAD_WATCHDOG_DELAY_MS}ms)"
                )
            }
        }, MAIN_THREAD_WATCHDOG_DELAY_MS)
    }

    override fun onStop(owner: LifecycleOwner) {
        Log.i(TAG, "App entered BACKGROUND")
        _isAppInForeground.value = false
        backgroundAtMs = SystemClock.elapsedRealtime()

        SingBoxRemote.notifyAppLifecycle(isForeground = false)

        scheduleKillAlarm()
    }

    private fun scheduleKillAlarm() {
        if (backgroundTimeoutMs == Long.MAX_VALUE) {
            Log.d(TAG, "Power saving disabled, skip scheduling kill alarm")
            return
        }

        if (!VpnStateStore.getActive()) {
            Log.d(TAG, "VPN not running (VpnStateStore), skip scheduling kill alarm")
            return
        }

        val context = appContext ?: return

        cancelKillAlarm()

        val intent = Intent(context, KillProcessReceiver::class.java).apply {
            action = ACTION_KILL_PROCESS
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_KILL,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val triggerAtMillis = if (backgroundAtMs > 0L) {
            killAlarmTriggerAtMs(backgroundAtMs, backgroundTimeoutMs)
                .coerceAtLeast(SystemClock.elapsedRealtime())
        } else {
            SystemClock.elapsedRealtime() + backgroundTimeoutMs
        }

        alarmManager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            triggerAtMillis,
            pendingIntent
        )

        Log.i(TAG, "Scheduled kill alarm in ${backgroundTimeoutMs / 1000 / 60}min")
    }

    private fun cancelKillAlarm() {
        val context = appContext ?: return
        val intent = Intent(context, KillProcessReceiver::class.java).apply {
            action = ACTION_KILL_PROCESS
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            REQUEST_CODE_KILL,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_NO_CREATE
        )
        if (pendingIntent != null) {
            val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            alarmManager?.cancel(pendingIntent)
            pendingIntent.cancel()
            Log.d(TAG, "Cancelled pending kill alarm")
        }
    }

    class KillProcessReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != ACTION_KILL_PROCESS) return

            if (!_isAppInForeground.value && VpnStateStore.getActive()) {
                Log.i(TAG, ">>> Kill alarm fired, killing main process to save power")
                Log.i(TAG, ">>> VPN will continue running in :bg process")
                android.os.Process.killProcess(android.os.Process.myPid())
            } else {
                Log.d(
                    TAG,
                    "Kill alarm fired but conditions not met " +
                        "(fg=${_isAppInForeground.value}, vpn=${VpnStateStore.getActive()})"
                )
            }
        }
    }
}
