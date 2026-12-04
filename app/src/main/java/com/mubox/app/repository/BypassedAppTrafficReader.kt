package com.mubox.app.repository

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Process
import android.util.Log

/**
 * 已排除应用的直连流量：这些应用的包不进隧道，内核看不到，只能在打开统计页时
 * 向系统按 UID 现查一次（NetworkStatsManager 一次性查询，不后台轮询、不留服务、
 * 不唤醒）。没授予“用量访问权限”时查不到，调用方只显示隧道内流量并给脚注提示。
 *
 * 只查物理链路（WIFI + MOBILE）：被排除的应用流量直接走物理网卡；不查 VPN
 * 类型，避免把隧道流量重复算进来。走隧道的流量在系统侧记在 VPN 应用自己的
 * UID 下，所以这里只查被排除的包，不会和隧道内统计重复。
 */
internal object BypassedAppTrafficReader {
    private const val TAG = "BypassedAppTraffic"

    /** ALL_TIME 周期向系统查询的窗口：系统只保留有限历史，超过的部分查不到。 */
    const val ALL_TIME_QUERY_WINDOW_MS = 90L * 24L * 60L * 60L * 1000L

    /** 是否已授予“用量访问权限”（PACKAGE_USAGE_STATS）。没授予就查不到。 */
    fun hasUsageAccess(context: Context): Boolean {
        val appOps = context.getSystemService(AppOpsManager::class.java) ?: return false
        return try {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName
            ) == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 查一批包在 [startMs, endMs) 内的直连流量。返回包名 -> (上传, 下载)；
     * 查不到（没权限、没装、区间内没流量）的包不出现在结果里。
     */
    @Suppress("DEPRECATION")
    fun queryDirectBytes(
        context: Context,
        packageNames: Collection<String>,
        startMs: Long,
        endMs: Long
    ): Map<String, Pair<Long, Long>> {
        if (packageNames.isEmpty() || startMs >= endMs) return emptyMap()
        if (!hasUsageAccess(context)) return emptyMap()
        val statsManager = context.getSystemService(NetworkStatsManager::class.java)
            ?: return emptyMap()
        val packageManager = context.packageManager
        val result = mutableMapOf<String, Pair<Long, Long>>()
        packageNames.forEach { packageName ->
            val uid = runCatching {
                packageManager.getApplicationInfo(packageName, 0).uid
            }.getOrNull() ?: return@forEach
            var upload = 0L
            var download = 0L
            var sawStateAllBucket = false
            var fallbackUpload = 0L
            var fallbackDownload = 0L
            listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE).forEach { networkType ->
                runCatching {
                    statsManager.queryDetailsForUid(
                        networkType, null, startMs, endMs, uid
                    ).use { stats ->
                        val bucket = NetworkStats.Bucket()
                        while (stats.hasNextBucket()) {
                            stats.getNextBucket(bucket)
                            if (bucket.state == NetworkStats.Bucket.STATE_ALL) {
                                sawStateAllBucket = true
                                upload = addCapped(upload, bucket.txBytes)
                                download = addCapped(download, bucket.rxBytes)
                            } else {
                                fallbackUpload = addCapped(fallbackUpload, bucket.txBytes)
                                fallbackDownload = addCapped(fallbackDownload, bucket.rxBytes)
                            }
                        }
                    }
                }.onFailure { error ->
                    Log.w(TAG, "Failed to query usage for $packageName type=$networkType", error)
                }
            }
            // 有 STATE_ALL 汇总桶就以它为准（各分桶是它的切分，混加会重复计）；
            // 没有就把各分桶加起来（分桶之间按 tag/状态/计量互不重叠）。
            if (!sawStateAllBucket) {
                upload = fallbackUpload
                download = fallbackDownload
            }
            if (upload > 0L || download > 0L) {
                result[packageName] = upload to download
            }
        }
        return result
    }

    private fun addCapped(current: Long, delta: Long): Long {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - safeCurrent < safeDelta) {
            Long.MAX_VALUE
        } else {
            safeCurrent + safeDelta
        }
    }
}
