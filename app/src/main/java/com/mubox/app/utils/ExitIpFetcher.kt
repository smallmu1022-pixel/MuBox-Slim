package com.mubox.app.utils

import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Request
import okhttp3.Response
import kotlin.coroutines.resume

/**
 * 出口 IP 获取：只走本地代理（127.0.0.1:proxyPort），流量经 VPN 隧道出去，
 * 回显地址看到的才是节点出口 IP。直连会暴露真实 IP，禁止回退直连。
 * 复用诊断页已有的回显地址 https://api.ip.sb/geoip 与
 * NetworkClient.createClientWithProxy 的走代理通道，不引入新依赖。
 * 失败返回 null，由调用方显示“获取失败”，不要崩、不要卡界面。
 */
object ExitIpFetcher {
    private const val TAG = "ExitIpFetcher"
    private const val EXIT_IP_ENDPOINT = "https://api.ip.sb/geoip"

    private val gson = Gson()

    /**
     * 自动拉取失败后的重试等待阶梯（毫秒）：共重试 2 次、总计 3 次尝试。
     * 切节点冷启动时核心热身很快，短阶梯比一次等 3 秒更早命中。
     */
    internal fun retryDelaysMs(): List<Long> = listOf(800L, 2_000L)

    /** 单次尝试的超时预算（秒）。 */
    internal data class AttemptTimeouts(
        val connectSeconds: Long,
        val readSeconds: Long,
        val writeSeconds: Long,
        val callSeconds: Long
    )

    /**
     * 每次尝试的超时阶梯，与 [retryDelaysMs] 一一对应（尝试数 = 间隔数 + 1）。
     *
     * 链式代理（机场前置 + SOCKS 出口）是两跳：机场拨号（蜂窝下日志见
     * 0.9–2.4 秒、偶发拨号超时）+ 出口 SOCKS 拨号 + 核心为 api.ip.sb 做
     * 远程 DNS（日志见 DNS exchange 10 秒超时）+ TLS。旧实现每次尝试都
     * 是 connect/read/write 4 秒、call 6 秒：单跳够用，但 call 6 秒比核心
     * 一次 DNS exchange 的 10 秒还短，DNS 冷/慢时每次尝试都在 DNS 返回
     * 前被自己掐死，重试只是把同样的 6 秒再跑两遍，必然“获取失败”。
     *
     * 阶梯递进：第 1 次保持旧的快失败预算（单跳热身好时立刻命中、坏时
     * 早点重试让链路热起来）；第 2 次 call 12 秒，能扛住一次完整的 10 秒
     * DNS exchange 加拨号；第 3 次 call 15 秒，给两跳拨号都慢 + DNS 慢
     * 留余量。成功路径不受影响（拿到响应即返回），变长的只是最终判定
     * 失败的时间。
     */
    internal fun attemptTimeouts(): List<AttemptTimeouts> = listOf(
        AttemptTimeouts(connectSeconds = 4, readSeconds = 4, writeSeconds = 4, callSeconds = 6),
        // read 必须与 call 对齐：CONNECT/TLS 等待阶段无字节流动，
        // 由 readTimeout 封顶而非 callTimeout，read 小于核心 10 秒
        // DNS exchange 时 call 预算用不上、仍会被提前掐死。
        AttemptTimeouts(connectSeconds = 8, readSeconds = 12, writeSeconds = 8, callSeconds = 12),
        AttemptTimeouts(connectSeconds = 10, readSeconds = 15, writeSeconds = 10, callSeconds = 15)
    )

    /**
     * 拉一次出口 IP。协程取消时联动 [Call.cancel] 立即断连（旧实现用阻塞
     * execute() + runCatching，取消既停不下请求、CancellationException 还
     * 被吞成 null，旧节点的结果随后可能写回新节点）。[attemptIndex]
     * 决定本轮超时预算（见 [attemptTimeouts]），越界时钳到阶梯两端。取消以
     * [CancellationException] 向上抛，普通失败仍返回 null。
     */
    suspend fun fetchExitIp(
        proxyPort: Int,
        attemptIndex: Int = 0,
        timeoutSecondsOverride: Long? = null
    ): String? {
        if (proxyPort <= 0) return null
        val request = Request.Builder()
            .url(EXIT_IP_ENDPOINT)
            .header("Accept", "application/json")
            .build()
        // 回前台探针用固定短预算（3s）快判链路死活，不走重试阶梯；
        // 普通拉取仍用阶梯预算扛冷 DNS/两跳拨号。
        val timeouts = timeoutSecondsOverride?.takeIf { it > 0L }?.let { seconds ->
            AttemptTimeouts(
                connectSeconds = seconds,
                readSeconds = seconds,
                writeSeconds = seconds,
                callSeconds = seconds
            )
        } ?: attemptTimeouts()[
            attemptIndex.coerceIn(0, attemptTimeouts().lastIndex)
        ]
        val call = try {
            NetworkClient.createClientWithProxy(
                proxyPort = proxyPort,
                connectTimeoutSeconds = timeouts.connectSeconds,
                readTimeoutSeconds = timeouts.readSeconds,
                writeTimeoutSeconds = timeouts.writeSeconds,
                callTimeoutSeconds = timeouts.callSeconds
            ).newBuilder()
                // 每次尝试都用全新连接池：createClientWithProxy 基于共享
                // client 派生、共用连接池，池里可能留着切节点/换前置前经
                // 旧 outbound 建的 api.ip.sb 连接（keepAlive 5 分钟）。
                // 复用它要么显示旧出口 IP，要么在已死连接上耗满超时；
                // 出口 IP 必须经当前 selector/detour 新建连接才可信。
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build()
                .newCall(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Failed to fetch exit IP", e)
            return null
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    // 已取消时 continuation 不再 active，迟到回调直接丢弃。
                    if (!continuation.isActive) return
                    Log.w(TAG, "Failed to fetch exit IP", e)
                    continuation.resume(null)
                }

                override fun onResponse(call: Call, response: Response) {
                    val ip = response.use {
                        if (!it.isSuccessful) return@use null
                        runCatching {
                            val body = it.body.string()
                            if (body.isBlank()) return@use null
                            gson.fromJson(body, IpSbGeoIpResponse::class.java)?.ip
                                ?.takeIf { ip -> ip.isNotBlank() }
                        }.onFailure { error ->
                            Log.w(TAG, "Failed to parse exit IP response", error)
                        }.getOrNull()
                    }
                    if (continuation.isActive) continuation.resume(ip)
                }
            })
        }
    }

    /**
     * 经本地代理对 [url] 发一次真实请求探链路（回前台探针的确认
     * 通道）：拿到任意 HTTP 响应即链路通（状态码不限，204/200/
     * 甚至 4xx 都证明前置+出口+TLS 全程走通）；超时/连接失败为
     * 不通。全新连接池，不复用可能已死的旧连接。取消向上抛。
     */
    suspend fun probeUrlThroughProxy(
        url: String,
        proxyPort: Int,
        timeoutSeconds: Long
    ): Boolean {
        if (proxyPort <= 0 || url.isBlank() || timeoutSeconds <= 0L) return false
        val request = Request.Builder().url(url).get().build()
        val call = try {
            NetworkClient.createClientWithProxy(
                proxyPort = proxyPort,
                connectTimeoutSeconds = timeoutSeconds,
                readTimeoutSeconds = timeoutSeconds,
                writeTimeoutSeconds = timeoutSeconds,
                callTimeoutSeconds = timeoutSeconds
            ).newBuilder()
                .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
                .build()
                .newCall(request)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Foreground probe setup failed", e)
            return false
        }
        return suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(false)
                }

                override fun onResponse(call: Call, response: Response) {
                    response.close()
                    if (continuation.isActive) continuation.resume(true)
                }
            })
        }
    }

    /**
     * 隐藏出口 IP：IPv4 只遮后两段（86.53.180.55 -> 86.53.***.**）；
     * IPv6 只留第一组（240e:xxxx -> 240e:***）；其他只留前 4 个字符。
     */
    fun maskExitIp(ip: String): String {
        val trimmed = ip.trim()
        val v4 = trimmed.split(".")
        if (v4.size == 4 && v4.all { part -> part.isNotEmpty() && part.all(Char::isDigit) }) {
            return "${v4[0]}.${v4[1]}.***.**"
        }
        val firstColon = trimmed.indexOf(':')
        if (firstColon > 0) return trimmed.substring(0, firstColon) + ":***"
        return trimmed.take(4) + "***"
    }

    private data class IpSbGeoIpResponse(
        @SerializedName("ip") val ip: String? = null
    )
}
