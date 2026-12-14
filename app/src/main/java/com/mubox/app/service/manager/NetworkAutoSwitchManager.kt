package com.mubox.app.service.manager

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.mubox.app.ipc.SingBoxRemote
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.manager.VpnServiceManager
import com.mubox.app.repository.SettingsRepository
import com.mubox.app.utils.DefaultNetworkListener
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object NetworkAutoSwitchManager {
    private const val TAG = "NetworkAutoSwitchManager"
    private const val PREFS_NAME = "network_auto_switch"
    private const val KEY_STOPPED_BY_TRUSTED_WIFI = "stopped_by_trusted_wifi"
    private const val ACTION_THROTTLE_MS = 1500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val listenerKey = Any()

    // 事件串行化 + 只处理最新：网络回调与设置变更都经 enqueueEvaluation
    // 入队。旧实现每个事件各 launch 一个协程跑在 Default 多线程池上，
    // 先到的 WiFi 事件可能后处理、覆盖后到的蜂窝事件（乱序停/启 VPN），
    // claimActionSlot 的节流判断也非原子。现在 Mutex 保证一次只处理一个，
    // 排队期间被更新事件取代的旧事件直接跳过。
    private val evaluationMutex = Mutex()
    private val evaluationGate = LatestEventGate()

    @Volatile
    private var started = false

    @Volatile
    private var lastActionAtMs = 0L

    fun start(context: Context) {
        if (started) return

        val appContext = context.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }

        scope.launch {
            val connectivityManager = appContext.getSystemService(ConnectivityManager::class.java)
            if (connectivityManager == null) {
                Log.w(TAG, "ConnectivityManager unavailable")
                return@launch
            }

            val settingsRepository = SettingsRepository.getInstance(appContext)
            DefaultNetworkListener.start(connectivityManager, listenerKey) { network ->
                enqueueEvaluation(appContext, settingsRepository, network)
            }
            // 改设置立即按当前网络评估一次：旧实现只等下一次网络变化，
            // 在可信 WiFi 上打开开关/添加 SSID 后 VPN 不会停，直到切网。
            // drop(1) 跳过订阅时的当前值（启动评估由监听器首个回调覆盖）；
            // 设置异步加载完成后的那次变化仍会触发评估。
            scope.launch {
                settingsRepository.settings
                    .map { it.networkAutoSwitchEnabled to it.trustedWifiSsids }
                    .distinctUntilChanged()
                    .drop(1)
                    .collect {
                        // 取不到当前网络时不入队：空评估会递增序号、
                        // 把排队中的真实网络事件误判为过期跳过。
                        currentPhysicalNetwork(connectivityManager)?.let { network ->
                            enqueueEvaluation(appContext, settingsRepository, network)
                        }
                    }
            }
            Log.i(TAG, "Network auto switch monitor started")
        }
    }

    fun requiredWifiSsidPermissions(): Array<String> {
        return buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }.toTypedArray()
    }

    fun hasWifiSsidPermission(context: Context): Boolean {
        return requiredWifiSsidPermissions().all { permission ->
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun enqueueEvaluation(
        context: Context,
        settingsRepository: SettingsRepository,
        network: Network?
    ) {
        val sequence = evaluationGate.next()
        scope.launch {
            evaluationMutex.withLock {
                // 排队期间已有更新的事件：本事件的网络快照已过期，跳过，
                // 只让最新事件决定停/启，避免乱序动作互相覆盖。
                if (!evaluationGate.isLatest(sequence)) return@withLock
                handleNetworkChanged(context, settingsRepository, network)
            }
        }
    }

    /** 当前物理网络：优先监听器已选定的底层网络，取不到再现选一个。 */
    private fun currentPhysicalNetwork(connectivityManager: ConnectivityManager): Network? {
        return DefaultNetworkListener.underlyingNetwork
            ?: DefaultNetworkListener.selectBestPhysicalNetwork(connectivityManager)
    }

    private fun handleNetworkChanged(
        context: Context,
        settingsRepository: SettingsRepository,
        network: Network?
    ) {
        if (network == null) return

        val settings = settingsRepository.settings.value
        if (!settings.networkAutoSwitchEnabled) return

        val networkType = resolveNetworkType(context, network)
        val ssid = if (networkType == NetworkAutoSwitchPolicy.NetworkType.WIFI) {
            readCurrentWifiSsid(context, network)
        } else {
            null
        }
        val stoppedByTrustedWifi = isStoppedByTrustedWifi(context)

        val action = NetworkAutoSwitchPolicy.evaluate(
            config = NetworkAutoSwitchPolicy.Config(
                enabled = settings.networkAutoSwitchEnabled,
                trustedWifiSsids = settings.trustedWifiSsids
            ),
            network = NetworkAutoSwitchPolicy.NetworkSnapshot(
                type = networkType,
                ssid = ssid
            ),
            vpn = NetworkAutoSwitchPolicy.VpnSnapshot(
                isRunning = VpnServiceManager.isRunning(),
                isStarting = VpnServiceManager.isStarting(),
                manuallyStopped = VpnStateStore.isManuallyStopped(),
                stoppedByTrustedWifi = stoppedByTrustedWifi
            )
        )

        when (action) {
            NetworkAutoSwitchPolicy.Action.StopForTrustedWifi -> stopForTrustedWifi(context, ssid)
            NetworkAutoSwitchPolicy.Action.StartForCellular -> startForCellular(context)
            NetworkAutoSwitchPolicy.Action.None -> Unit
        }
    }

    private fun stopForTrustedWifi(context: Context, ssid: String?) {
        if (!claimActionSlot()) return

        setStoppedByTrustedWifi(context, true)
        Log.i(TAG, "Stopping VPN for trusted WiFi: ${ssid.orEmpty()}")
        VpnServiceManager.stopVpn(context, VpnStopInitiator.TRUSTED_WIFI)
    }

    private fun startForCellular(context: Context) {
        if (!claimActionSlot()) return

        Log.i(TAG, "Starting VPN after switching to cellular")
        VpnServiceManager.startVpn(context)
            .onSuccess {
                setStoppedByTrustedWifi(context, false)
                SingBoxRemote.ensureBound(context)
            }
    }

    private fun claimActionSlot(): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now - lastActionAtMs < ACTION_THROTTLE_MS) {
            return false
        }
        lastActionAtMs = now
        return true
    }

    private fun resolveNetworkType(context: Context, network: Network): NetworkAutoSwitchPolicy.NetworkType {
        val cm = context.getSystemService(ConnectivityManager::class.java)
            ?: return NetworkAutoSwitchPolicy.NetworkType.OTHER
        val caps = cm.getNetworkCapabilities(network) ?: return NetworkAutoSwitchPolicy.NetworkType.OTHER

        return when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkAutoSwitchPolicy.NetworkType.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkAutoSwitchPolicy.NetworkType.CELLULAR
            else -> NetworkAutoSwitchPolicy.NetworkType.OTHER
        }
    }

    private fun readCurrentWifiSsid(context: Context, network: Network): String? {
        if (!hasWifiSsidPermission(context)) return null

        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(network)
        val transportSsid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            (caps?.transportInfo as? WifiInfo)?.ssid
        } else {
            null
        }

        NetworkAutoSwitchPolicy.normalizeSsid(transportSsid)?.let { return it }

        @Suppress("DEPRECATION")
        val legacySsid = runCatching {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            wifiManager?.connectionInfo?.ssid
        }.getOrNull()

        return NetworkAutoSwitchPolicy.normalizeSsid(legacySsid)
    }

    private fun isStoppedByTrustedWifi(context: Context): Boolean {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_STOPPED_BY_TRUSTED_WIFI, false)
    }

    private fun setStoppedByTrustedWifi(context: Context, value: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit { putBoolean(KEY_STOPPED_BY_TRUSTED_WIFI, value) }
    }
}

/**
 * 最新事件门：每次入队取一个递增序号，处理前校验自己是否仍是最新。
 * 与 Mutex 串行化配合，保证网络/设置事件按到达顺序、且只由最新事件
 * 产生动作。
 */
internal class LatestEventGate {
    private val sequence = AtomicLong(0L)

    fun next(): Long = sequence.incrementAndGet()

    fun isLatest(candidate: Long): Boolean = candidate == sequence.get()
}
