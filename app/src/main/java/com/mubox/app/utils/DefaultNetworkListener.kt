package com.mubox.app.utils

import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import android.os.Handler
import android.os.Looper
import android.util.Log

internal data class PhysicalNetworkCandidate<T>(
    val network: T,
    val identity: Long,
    val isActive: Boolean,
    val isValidated: Boolean,
    val transportPriority: Int,
    val isCurrent: Boolean
)

/**
 * 网络回调注册失败后的重试等待（毫秒）：attempt 从 0 起，返回 null 表示
 * 退避耗尽、停止自动重试（下一次 start 仍会再试，见 registered 标志）。
 */
internal fun networkListenerRetryDelayMs(attempt: Int): Long? =
    listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 30_000L).getOrNull(attempt)

internal fun <T> selectPreferredPhysicalNetwork(candidates: List<PhysicalNetworkCandidate<T>>): T? {
    return candidates
        .distinctBy(PhysicalNetworkCandidate<T>::identity)
        .maxWithOrNull(
            compareBy<PhysicalNetworkCandidate<T>> { it.isActive }
                .thenBy { it.isValidated }
                .thenBy { it.transportPriority }
                .thenBy { it.isCurrent }
        )
        ?.network
}

object DefaultNetworkListener {
    private const val TAG = "DefaultNetworkListener"
    private const val NETWORK_SWITCH_DELAY_MS = 2000L

    private sealed class NetworkMessage {
        class Start(val key: Any, val listener: (Network?) -> Unit) : NetworkMessage()
        class Stop(val key: Any) : NetworkMessage()
        class Set(val network: Network?) : NetworkMessage()
        class RetryRegister(val generation: Long) : NetworkMessage()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Suppress("OPT_IN_USAGE")
    private val networkActor = scope.actor<NetworkMessage>(capacity = Channel.UNLIMITED) {
        val listeners = mutableMapOf<Any, (Network?) -> Unit>()
        var network: Network? = null
        // 注册状态显式跟踪：旧实现只在 listeners 为空时 register() 一次，
        // 注册失败（权限/TooManyRequests 等）后 listeners 非空，后续 start
        // 永不重试，监听静默失效到进程重启。现在失败按退避自动重试，
        // 退避耗尽后下一次 start 也会再试。
        var registered = false
        var retryAttempt = 0
        var retryGeneration = 0L

        fun scheduleRegisterRetry() {
            val delayMs = networkListenerRetryDelayMs(retryAttempt)
            if (delayMs == null) {
                Log.w(TAG, "Network listener registration retries exhausted")
                return
            }
            retryAttempt++
            val generation = ++retryGeneration
            scope.launch {
                delay(delayMs)
                enqueue(NetworkMessage.RetryRegister(generation))
            }
        }

        fun tryRegister() {
            if (registered) return
            if (register()) {
                registered = true
                retryAttempt = 0
                retryGeneration++
            } else {
                scheduleRegisterRetry()
            }
        }

        for (message in channel) when (message) {
            is NetworkMessage.Start -> {
                listeners[message.key] = message.listener
                if (!registered) tryRegister()
                if (network != null) message.listener(network)
            }
            is NetworkMessage.Stop -> {
                listeners.remove(message.key)
                if (listeners.isEmpty()) {
                    // 作废已排队的重试；未注册成功时没有回调可注销。
                    retryGeneration++
                    retryAttempt = 0
                    if (registered) {
                        unregister()
                        registered = false
                    }
                    network = null
                    underlyingNetwork = null
                }
            }
            is NetworkMessage.Set -> {
                if (!hasSameIdentity(network, message.network)) {
                    network = message.network
                    listeners.values.forEach { it(network) }
                }
            }
            is NetworkMessage.RetryRegister -> {
                if (message.generation == retryGeneration &&
                    listeners.isNotEmpty() &&
                    !registered
                ) {
                    tryRegister()
                }
            }
        }
    }

    @Volatile
    var underlyingNetwork: Network? = null
        private set

    private var connectivityManagerRef: WeakReference<ConnectivityManager>? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val callbackGeneration = AtomicLong(0L)

    private val request = NetworkRequest.Builder().apply {
        addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
        // 禁止把 VPN 网络缓存为物理底层网络。
        addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }.build()

    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            Log.d(TAG, "Network available: $network")
            refreshSelectedNetwork()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            refreshSelectedNetwork()
        }

        override fun onLost(network: Network) {
            Log.d(TAG, "Network lost: $network")
            val cm = connectivityManagerRef?.get() ?: return
            val generation = callbackGeneration.get()
            val replacement = selectBestPhysicalNetwork(cm, excludedNetwork = network)
            if (replacement != null) {
                publishSelectedNetwork(replacement)
                return
            }

            mainHandler.postDelayed({
                if (callbackGeneration.get() != generation) return@postDelayed
                val activeManager = connectivityManagerRef?.get() ?: return@postDelayed
                val delayedReplacement = selectBestPhysicalNetwork(activeManager, excludedNetwork = network)
                if (delayedReplacement == null) {
                    Log.d(TAG, "No replacement network found")
                }
                publishSelectedNetwork(delayedReplacement)
            }, NETWORK_SWITCH_DELAY_MS)
        }
    }

    @Suppress("DEPRECATION")
    internal fun selectBestPhysicalNetwork(
        connectivityManager: ConnectivityManager,
        excludedNetwork: Network? = null
    ): Network? {
        return runCatching {
            val activeNetwork = connectivityManager.activeNetwork
            val activeIdentity = activeNetwork?.networkHandle
            val currentIdentity = underlyingNetwork?.networkHandle
            val excludedIdentity = excludedNetwork?.networkHandle
            val candidates = buildList {
                activeNetwork?.let(::add)
                underlyingNetwork?.let(::add)
                addAll(connectivityManager.allNetworks)
            }.distinctBy { network -> network.networkHandle }.mapNotNull { network ->
                if (network.networkHandle == excludedIdentity) return@mapNotNull null
                val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return@mapNotNull null
                if (!isUsablePhysicalNetwork(capabilities)) return@mapNotNull null
                PhysicalNetworkCandidate(
                    network = network,
                    identity = network.networkHandle,
                    isActive = network.networkHandle == activeIdentity,
                    isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    transportPriority = transportPriority(capabilities),
                    isCurrent = network.networkHandle == currentIdentity
                )
            }
            selectPreferredPhysicalNetwork(candidates)
        }.onFailure { error ->
            Log.w(TAG, "Failed to select physical network", error)
        }.getOrNull()
    }

    private fun isUsablePhysicalNetwork(capabilities: NetworkCapabilities): Boolean {
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) &&
            !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
    }

    private fun transportPriority(capabilities: NetworkCapabilities): Int {
        return when {
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
            else -> 0
        }
    }

    private fun refreshSelectedNetwork() {
        val cm = connectivityManagerRef?.get() ?: return
        publishSelectedNetwork(selectBestPhysicalNetwork(cm))
    }

    private fun publishSelectedNetwork(network: Network?) {
        if (hasSameIdentity(underlyingNetwork, network)) return
        Log.i(TAG, "Selected physical network: $underlyingNetwork -> $network")
        underlyingNetwork = network
        enqueue(NetworkMessage.Set(network))
    }

    private fun hasSameIdentity(first: Network?, second: Network?): Boolean {
        return first?.networkHandle == second?.networkHandle
    }

    fun start(connectivityManager: ConnectivityManager, key: Any, listener: (Network?) -> Unit) {
        connectivityManagerRef = WeakReference(connectivityManager)
        enqueue(NetworkMessage.Start(key, listener))
    }

    fun stop(key: Any) {
        enqueue(NetworkMessage.Stop(key))
    }

    private fun enqueue(message: NetworkMessage) {
        if (networkActor.trySend(message).isFailure) {
            Log.e(TAG, "Network listener actor is unavailable: ${message.javaClass.simpleName}")
        }
    }

    /** @return 是否注册成功；失败由 actor 按退避重试。 */
    private fun register(): Boolean {
        val cm = connectivityManagerRef?.get() ?: return false
        callbackGeneration.incrementAndGet()
        return try {
            when {
                Build.VERSION.SDK_INT >= 31 -> {
                    cm.registerBestMatchingNetworkCallback(request, Callback, mainHandler)
                }
                Build.VERSION.SDK_INT >= 26 -> {
                    cm.registerNetworkCallback(request, Callback, mainHandler)
                }
                else -> {
                    cm.registerNetworkCallback(request, Callback)
                }
            }
            publishSelectedNetwork(selectBestPhysicalNetwork(cm))
            Log.i(TAG, "Network listener registered (SDK ${Build.VERSION.SDK_INT})")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to register network listener", e)
            false
        }
    }

    private fun unregister() {
        callbackGeneration.incrementAndGet()
        val cm = connectivityManagerRef?.get()
        connectivityManagerRef = null
        if (cm != null) {
            runCatching { cm.unregisterNetworkCallback(Callback) }
                .onFailure { error -> Log.w(TAG, "Failed to unregister network listener", error) }
        }
    }
}
