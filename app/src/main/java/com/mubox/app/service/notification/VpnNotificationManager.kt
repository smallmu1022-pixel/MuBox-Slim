package com.mubox.app.service.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.mubox.app.MainActivity
import com.mubox.app.R
import com.mubox.app.ui.NodeSwitchPickerActivity
import com.mubox.app.service.SingBoxService
import com.mubox.app.service.SingBoxService.Companion.ACTION_STOP
import com.mubox.app.service.SingBoxService.Companion.ACTION_SWITCH_NODE
import com.mubox.app.service.SingBoxService.Companion.ACTION_RESET_CONNECTIONS
import com.mubox.app.service.manager.VpnStopInitiator
import com.mubox.app.ipc.DataPlaneStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class NotificationActionConfig(
    val serviceClass: Class<out Service>,
    val switchNodeAction: String,
    val resetConnectionsAction: String,
    val stopAction: String
)

class VpnNotificationManager(
    private val context: Context,
    private val serviceScope: CoroutineScope,
    private val notificationId: Int = NOTIFICATION_ID,
    private val channelId: String = CHANNEL_ID,
    private val channelName: String = "MuBox VPN",
    private val actions: NotificationActionConfig = NotificationActionConfig(
        serviceClass = SingBoxService::class.java,
        switchNodeAction = ACTION_SWITCH_NODE,
        resetConnectionsAction = ACTION_RESET_CONNECTIONS,
        stopAction = ACTION_STOP
    ),
    private val isScreenOn: () -> Boolean = { true },
    private val isAppInForeground: () -> Boolean = { true }
) {
    companion object {
        private const val TAG = "VpnNotificationManager"
        const val NOTIFICATION_ID = 1
        const val CHANNEL_ID = "singbox_vpn_service_silent"
        private const val LEGACY_CHANNEL_ID = "singbox_vpn_service"
        private const val UPDATE_DEBOUNCE_MS = 3000L
        internal const val SCREEN_OFF_UPDATE_DEBOUNCE_MS = 10_000L
        internal const val BACKGROUND_UPDATE_DEBOUNCE_MS = 30_000L

        // 通知速度刷新防抖（实际 notify 节奏；内核状态本身仍每 1 秒推一次）：
        // 前台亮屏有流量 3 秒；灭屏 10 秒；App 在后台 30 秒。
        // 无流量时不靠防抖——由 requestNotificationUpdate 直接跳过重复刷新，
        // 等流量恢复或节点/状态变化再发。
        internal fun updateDebounceMs(screenOn: Boolean, appInForeground: Boolean = true): Long =
            if (!appInForeground) BACKGROUND_UPDATE_DEBOUNCE_MS
            else if (screenOn) UPDATE_DEBOUNCE_MS
            else SCREEN_OFF_UPDATE_DEBOUNCE_MS
    }

    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(NotificationManager::class.java)
    }

    private val lastUpdateAtMs = AtomicLong(0L)
    private val hasForegroundStarted = AtomicBoolean(false)

    @Volatile
    private var updateJob: Job? = null

    private val updateLock = Any()
    private var pendingUpdate: PendingUpdate? = null

    @Volatile
    private var suppressUpdates = false

    @Volatile
    private var lastTextLogged: String? = null

    // 上次实际发出去的通知内容 key（标题 + 正文 + 数据面状态）。
    // 内容没变时跳过重发，避免系统重画通知打断通知栏长按/展开动画。
    @Volatile
    private var lastPostedContentKey: String? = null

    // 上次实际发出去的通知是否带流量（速度 > 0），以及除速度外的显示内容 key
    // （节点名 + 数据面状态 + 开关）。无流量时靠它判断：从有流量变到 0 只发一次，
    // 之后速度一直是 0 且节点/状态没变，就不再刷新，等流量恢复或内容变化再发。
    @Volatile
    private var lastPostedHadTraffic: Boolean = false

    @Volatile
    private var lastPostedNonSpeedKey: String? = null

    data class NotificationState(
        val isRunning: Boolean = false,
        val isStopping: Boolean = false,
        val activeNodeName: String? = null,
        val showSpeed: Boolean = true,
        val uploadSpeed: Long = 0L,
        val downloadSpeed: Long = 0L,
        val dataPlaneStatus: DataPlaneStatus = DataPlaneStatus.STOPPED
    )

    private data class PendingUpdate(
        val state: NotificationState,
        val service: Service
    )

    fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {

            if (channelId == CHANNEL_ID) {
                runCatching { notificationManager.deleteNotificationChannel("singbox_vpn") }
                runCatching { notificationManager.deleteNotificationChannel(LEGACY_CHANNEL_ID) }
            }

            val channel = NotificationChannel(
                channelId,
                channelName,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "VPN Service Notification"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
                setSound(null, null)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    fun updateNotification(state: NotificationState, service: Service) {
        val notification = createNotification(state)

        val title = runCatching {
            notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        }.getOrNull().orEmpty()
        val text = runCatching {
            notification.extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        }.getOrNull()

        if (!text.isNullOrBlank() && text != lastTextLogged) {
            lastTextLogged = text
            Log.i(TAG, "Notification content: $text")
        }

        // 显示内容（标题 + 正文 + 数据面状态）没变就跳过这次重发：
        // 速度刷新时每 3 秒一次 notify 会让系统重画这条通知，撞上用户
        // 长按通知/展开收起动画就会卡顿。首次 startForeground 必须发，
        // 所以只在已进入前台且 key 相同才跳过；节点切换、状态变化都会
        // 改变标题或正文，key 一定不同，该发的还是会发。
        val contentKey = notificationContentKey(title, text.orEmpty(), state.dataPlaneStatus)
        if (hasForegroundStarted.get() && contentKey == lastPostedContentKey) {
            return
        }

        if (!hasForegroundStarted.get()) {
            runCatching {
                service.startForeground(notificationId, notification)
                hasForegroundStarted.set(true)
                markNotificationPosted(state, contentKey)
            }.onFailure { e ->
                Log.w(TAG, "Failed to call startForeground, fallback to notify()", e)
                notificationManager.notify(notificationId, notification)
                markNotificationPosted(state, contentKey)
            }
        } else {
            runCatching {
                notificationManager.notify(notificationId, notification)
                markNotificationPosted(state, contentKey)
            }.onFailure { e ->
                Log.w(TAG, "Failed to update notification via notify()", e)
            }
        }
    }

    // 只有真正发出去了才更新“上次发出”的记录（内容相同被去重 early-return
    // 时不更新）；无流量跳过规则和后台防抖都以它为准。
    private fun markNotificationPosted(state: NotificationState, contentKey: String) {
        lastPostedContentKey = contentKey
        lastPostedHadTraffic = state.uploadSpeed > 0L || state.downloadSpeed > 0L
        lastPostedNonSpeedKey = notificationNonSpeedKey(state)
    }

    fun requestNotificationUpdate(
        state: NotificationState,
        service: Service,
        force: Boolean = false
    ) {
        if (suppressUpdates) return
        if (state.isStopping) return

        // 无流量时跳过重复刷新：速度一直是 0、节点名/状态/开关都没变，
        // 正文和上次发出去的完全一样（内容 key 去重本来也会跳过），这里
        // 连防抖任务都不排，等流量恢复或内容变化再发。注意：从有流量变
        // 到 0 的那一次不跳过（lastPostedHadTraffic 为 true），让通知
        // 先把速度落到 0 B/s，不会一直挂着旧速度；force（节点切换、
        // 状态变化等）也不跳过。
        if (!force && state.dataPlaneStatus == DataPlaneStatus.READY &&
            state.uploadSpeed == 0L && state.downloadSpeed == 0L &&
            !lastPostedHadTraffic &&
            notificationNonSpeedKey(state) == lastPostedNonSpeedKey
        ) {
            return
        }

        synchronized(updateLock) {
            val now = SystemClock.elapsedRealtime()
            val last = lastUpdateAtMs.get()

            if (force) {
                lastUpdateAtMs.set(now)
                pendingUpdate = null
                updateJob?.cancel()
                updateJob = null
                updateNotification(state, service)
                return
            }

            val debounceMs = updateDebounceMs(isScreenOn(), isAppInForeground())
            val delayMs = (debounceMs - (now - last)).coerceAtLeast(0L)
            if (delayMs <= 0L) {
                lastUpdateAtMs.set(now)
                pendingUpdate = null
                updateJob?.cancel()
                updateJob = null
                updateNotification(state, service)
                return
            }

            pendingUpdate = PendingUpdate(state, service)
            if (updateJob?.isActive == true) return
            updateJob = serviceScope.launch {
                delay(delayMs)
                synchronized(updateLock) {
                    val latest = pendingUpdate.also { pendingUpdate = null }
                    updateJob = null
                    if (latest != null && !suppressUpdates && !latest.state.isStopping) {
                        lastUpdateAtMs.set(SystemClock.elapsedRealtime())
                        updateNotification(latest.state, latest.service)
                    }
                }
            }
        }
    }

    fun createNotification(state: NotificationState): Notification {

        if (state.isStopping) {
            return buildNotificationBuilder()
                .setContentTitle(state.activeNodeName ?: "MuBox VPN")
                .setContentText(context.getString(R.string.connection_disconnecting))
                .setSmallIcon(R.drawable.ic_notification)
                .setOngoing(true)
                .build()
        }

        val mainIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val mainPendingIntent = PendingIntent.getActivity(
            context, 0, mainIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        // 切换节点改为打开节点选择弹窗（之前是直接发 ACTION_SWITCH_NODE 盲切下一个节点，
        // 没有弹窗可选）。弹窗里点哪个节点，就切哪个节点。
        // NEW_TASK + 弹窗独立 taskAffinity：弹窗在自己的任务里打开，不把主 App 整个
        // 任务顶到前台；关掉弹窗后回到用户原来的 App。
        val switchIntent = Intent(context, NodeSwitchPickerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val switchPendingIntent = PendingIntent.getActivity(
            context, 1, switchIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val stopIntent = Intent(context, actions.serviceClass).apply {
            action = actions.stopAction
            putExtra(SingBoxService.EXTRA_STOP_INITIATOR, VpnStopInitiator.NOTIFICATION.wireValue)
        }
        val stopPendingIntent = PendingIntent.getService(
            context, 2, stopIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val resetIntent = Intent(context, actions.serviceClass).apply {
            action = actions.resetConnectionsAction
        }
        val resetPendingIntent = PendingIntent.getService(
            context, 3, resetIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val nodeName = state.activeNodeName ?: context.getString(
            if (state.dataPlaneStatus == DataPlaneStatus.READY) R.string.connection_connected else R.string.app_name
        )

        val safetyText = when (state.dataPlaneStatus) {
            DataPlaneStatus.STOPPED,
            DataPlaneStatus.STARTING -> context.getString(R.string.connection_connecting)
            DataPlaneStatus.BLOCKING -> context.getString(R.string.vpn_status_blocking)
            DataPlaneStatus.RECOVERING -> context.getString(R.string.vpn_status_recovering)
            DataPlaneStatus.FAILED_BLOCKED -> context.getString(R.string.vpn_status_failed_blocked)
            DataPlaneStatus.FAILED_UNPROTECTED -> context.getString(R.string.vpn_status_failed_unprotected)
            else -> null
        }
        val contentText = safetyText ?: if (state.showSpeed) {
            val uploadStr = formatSpeed(state.uploadSpeed)
            val downloadStr = formatSpeed(state.downloadSpeed)
            context.getString(R.string.notification_speed_format, uploadStr, downloadStr)
        } else {
            context.getString(R.string.connection_connected)
        }

        return buildNotificationBuilder()
            .setContentTitle(nodeName)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(mainPendingIntent)
            .setOngoing(true)
            .apply {
                if (state.dataPlaneStatus == DataPlaneStatus.READY) {
                    addAction(
                        Notification.Action.Builder(
                            android.R.drawable.ic_menu_revert,
                            context.getString(R.string.notification_switch_node),
                            switchPendingIntent
                        ).build()
                    )
                }
            }
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_rotate,
                    context.getString(R.string.notification_reset_connections),
                    resetPendingIntent
                ).build()
            )
            .addAction(
                Notification.Action.Builder(
                    android.R.drawable.ic_menu_close_clear_cancel,
                    context.getString(R.string.notification_disconnect),
                    stopPendingIntent
                ).build()
            )
            .build()
    }

    fun createStartingNotification(message: String): Notification {
        return buildNotificationBuilder()
            .setContentTitle("MuBox VPN")
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .build()
    }

    fun showTemporaryNotification(id: Int, notification: Notification) {
        notificationManager.notify(notificationId + id, notification)
    }

    fun cancelNotification(id: Int = notificationId) {
        notificationManager.cancel(id)
    }

    fun setSuppressUpdates(suppress: Boolean) {
        suppressUpdates = suppress
        if (suppress) {
            synchronized(updateLock) {
                pendingUpdate = null
                updateJob?.cancel()
                updateJob = null
            }
        }
    }

    fun resetState() {
        synchronized(updateLock) {
            pendingUpdate = null
            updateJob?.cancel()
            updateJob = null
        }
        hasForegroundStarted.set(false)
        suppressUpdates = false
        lastTextLogged = null
        lastPostedContentKey = null
        lastPostedHadTraffic = false
        lastPostedNonSpeedKey = null
    }

    fun hasForegroundStarted(): Boolean = hasForegroundStarted.get()

    fun markForegroundStarted() {
        hasForegroundStarted.set(true)
    }

    private fun buildNotificationBuilder(): Notification.Builder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, channelId)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(context)
        }
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        return android.text.format.Formatter.formatFileSize(context, bytesPerSecond) + "/s"
    }
}

/**
 * 通知内容去重 key：只由最终显示出来的标题、正文和数据面状态决定。
 *
 * 签名刻意没有用 NotificationState：key 必须按格式化后的显示文字算
 * （两个不同的原始速度可能格式化成同一串文字，那次重发本来就不会让
 * 用户看到任何变化），而格式化要走 Context.getString / Formatter，
 * 单元测试里没有 Robolectric 跑不了。所以 updateNotification 先从建
 * 好的通知里取出标题和正文（就是系统要显示的原样文字），再用这个纯
 * 函数拼 key；状态也放进 key，因为它决定按钮组（READY 才有切换节点）。
 */
internal fun notificationContentKey(
    title: String,
    contentText: String,
    dataPlaneStatus: DataPlaneStatus
): String = "$title\u0000$contentText\u0000${dataPlaneStatus.name}"

/**
 * 通知非速度内容 key：除速度外所有决定显示内容的东西（是否运行中/正在断开、
 * 节点名、速度开关、数据面状态）。速度不参与：无流量跳过规则只关心
 * “除了速度之外有没有变化”——速度变了由内容 key 去重管，节点切换/
 * 状态变化由这个 key 放行。
 */
internal fun notificationNonSpeedKey(state: VpnNotificationManager.NotificationState): String =
    "${state.isRunning}\u0000${state.isStopping}\u0000${state.activeNodeName.orEmpty()}" +
        "\u0000${state.showSpeed}\u0000${state.dataPlaneStatus.name}"
