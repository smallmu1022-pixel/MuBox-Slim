package com.mubox.app.utils

import android.util.Log
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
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

    /**
     * 拉一次出口 IP。协程取消时联动 [Call.cancel] 立即断连（旧实现用阻塞
     * execute() + runCatching，取消既停不下请求、CancellationException 还
     * 被吞成 null，旧节点的结果随后可能写回新节点）。取消以
     * [CancellationException] 向上抛，普通失败仍返回 null。
     */
    suspend fun fetchExitIp(proxyPort: Int): String? {
        if (proxyPort <= 0) return null
        val request = Request.Builder()
            .url(EXIT_IP_ENDPOINT)
            .header("Accept", "application/json")
            .build()
        val call = try {
            NetworkClient.createClientWithProxy(
                proxyPort = proxyPort,
                connectTimeoutSeconds = 4,
                readTimeoutSeconds = 4,
                writeTimeoutSeconds = 4,
                callTimeoutSeconds = 6
            ).newCall(request)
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
