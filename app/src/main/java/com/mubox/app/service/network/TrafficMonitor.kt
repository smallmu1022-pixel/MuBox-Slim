package com.mubox.app.service.network

class TrafficMonitor {

    data class TrafficSnapshot(
        val uploadSpeed: Long,
        val downloadSpeed: Long,
        val uploadDelta: Long,
        val downloadDelta: Long
    ) {
        companion object {
            val ZERO = TrafficSnapshot(0L, 0L, 0L, 0L)
        }
    }

    private var hasBaseline = false
    private var lastUploadTotal = 0L
    private var lastDownloadTotal = 0L
    private var lastSampleTimeMs = 0L

    @Synchronized
    fun updateTotals(uploadTotal: Long, downloadTotal: Long, sampleTimeMs: Long): TrafficSnapshot {
        if (uploadTotal < 0L || downloadTotal < 0L) {
            reset()
            return TrafficSnapshot.ZERO
        }

        val invalidTime = !hasBaseline || sampleTimeMs <= lastSampleTimeMs
        val countersRolledBack = uploadTotal < lastUploadTotal || downloadTotal < lastDownloadTotal
        if (invalidTime || countersRolledBack) {
            setBaseline(uploadTotal, downloadTotal, sampleTimeMs)
            return TrafficSnapshot.ZERO
        }

        val elapsedMs = sampleTimeMs - lastSampleTimeMs
        val uploadDelta = uploadTotal - lastUploadTotal
        val downloadDelta = downloadTotal - lastDownloadTotal
        setBaseline(uploadTotal, downloadTotal, sampleTimeMs)
        return TrafficSnapshot(
            uploadSpeed = bytesPerSecond(uploadDelta, elapsedMs),
            downloadSpeed = bytesPerSecond(downloadDelta, elapsedMs),
            uploadDelta = uploadDelta,
            downloadDelta = downloadDelta
        )
    }

    @Synchronized
    fun reset() {
        hasBaseline = false
        lastUploadTotal = 0L
        lastDownloadTotal = 0L
        lastSampleTimeMs = 0L
    }

    private fun setBaseline(uploadTotal: Long, downloadTotal: Long, sampleTimeMs: Long) {
        hasBaseline = true
        lastUploadTotal = uploadTotal
        lastDownloadTotal = downloadTotal
        lastSampleTimeMs = sampleTimeMs
    }

    companion object {
        internal fun bytesPerSecond(bytes: Long, elapsedMs: Long): Long {
            if (bytes <= 0L || elapsedMs <= 0L) return 0L
            return if (bytes > Long.MAX_VALUE / 1_000L) {
                Long.MAX_VALUE
            } else {
                bytes * 1_000L / elapsedMs
            }
        }
    }
}

/**
 * 通知速率专用：只累计 route==PROXY 的连接事件 delta（与今日代理流量
 * 同口径，调用方按 AttributedConnectionTraffic.route 过滤、排除自有包，
 * 链式双 target 只加一次），再用 TrafficMonitor 对累计量差分。
 * CommandStatus 总量含 direct，不能直接当代理速率。
 * 无新事件时 snapshot 仍按实际 elapsed 差分，速率自然衰减到 0。
 */
class ProxyTrafficSpeedTracker {
    private val monitor = TrafficMonitor()
    private var uploadTotal = 0L
    private var downloadTotal = 0L

    @Synchronized
    fun addProxyDelta(uploadDelta: Long, downloadDelta: Long) {
        if (uploadDelta > 0L) uploadTotal += uploadDelta
        if (downloadDelta > 0L) downloadTotal += downloadDelta
    }

    @Synchronized
    fun snapshot(sampleTimeMs: Long): TrafficMonitor.TrafficSnapshot =
        monitor.updateTotals(uploadTotal, downloadTotal, sampleTimeMs)

    @Synchronized
    fun reset() {
        uploadTotal = 0L
        downloadTotal = 0L
        monitor.reset()
    }
}
