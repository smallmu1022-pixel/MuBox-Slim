package com.mubox.app.repository

import com.google.gson.Gson
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 回归测试：traffic_snapshot.json 的写读往返。
 *
 * 背景（v1.1.4）：正式版 R8 混淆了 TrafficPersistenceSnapshot /
 * StoredSnapshot / AppTrafficStats 的字段名，导致快照写后读不回来，
 * 统计页/节点卡片/首页全部为 0，而 debug 预览版（无混淆）一直正常。
 *
 * 本测试走 TrafficSnapshotFileStore.save() -> load() 的真实路径，内部
 * 正好是 gson.toJson(TrafficPersistenceSnapshot) ->
 * gson.fromJson(StoredSnapshot)，覆盖写读双方 key 不一致的问题
 * （例如月度 map 的 "monthly" key）。
 *
 * 注意：单元测试跑在 debug（无 R8），所以 R8 混淆本身不在本测试覆盖
 * 范围内——那部分由发版后对正式版 APK 的 dex 核对覆盖
 * （快照类名/字段名必须以原名出现在 dex 里）。
 */
class TrafficSnapshotFileStoreRoundTripTest {
    @Test
    fun saveThenLoadKeepsDailyMonthlyAllTimeAndProxyFields() {
        val directory = Files.createTempDirectory("traffic-round-trip-").toFile()
        val store = TrafficSnapshotFileStore(directory)

        val nodeStats = NodeTrafficStats(
            nodeId = "node-a",
            upload = 111L,
            download = 222L,
            lastUpdated = 5L,
            nodeName = "Node A"
        )
        val appStats = AppTrafficStats(
            packageName = "com.example.app",
            proxyUpload = 10L,
            proxyDownload = 20L,
            directUpload = 30L,
            directDownload = 40L,
            otherUpload = 1L,
            otherDownload = 2L,
            lastUpdated = 7L,
            appName = "Example"
        )
        val dateKey = "2026-12-5"
        val snapshot = TrafficPersistenceSnapshot(
            generation = 3L,
            traffic = mapOf("node-a" to nodeStats),
            daily = mapOf(
                dateKey to DailyTrafficRecord(dateKey).apply {
                    this.nodeStats["node-a"] = nodeStats.copy()
                    this.appStats["com.example.app"] = appStats.copy()
                    proxyUploadBytes = 10L
                    proxyDownloadBytes = 20L
                }
            ),
            monthKey = "2026-12",
            allTimeTraffic = mapOf("node-a" to nodeStats.copy()),
            allTimeAppTraffic = mapOf("com.example.app" to appStats.copy()),
            allTimeProxyUpload = 1000L,
            allTimeProxyDownload = 2000L
        )

        // 写方必须用 "monthly" 做月度 map 的 key，否则读方拿不到。
        assertTrue(Gson().toJson(snapshot).contains("\"monthly\""))
        assertTrue(store.save(snapshot, clearCutoffGeneration = 0L))

        val loaded = store.load(clearCutoffGeneration = 0L)
        assertNotNull(loaded)

        // 月度 map + 月份 key。
        assertEquals(111L, loaded?.traffic?.get("node-a")?.upload)
        assertEquals(222L, loaded?.traffic?.get("node-a")?.download)
        assertEquals("2026-12", loaded?.monthKey)
        // 日记录（含节点分量、分应用、代理小计）。
        val day = loaded?.daily?.get(dateKey)
        assertNotNull(day)
        assertEquals(111L, day?.nodeStats?.get("node-a")?.upload)
        assertEquals(10L, day?.proxyUploadBytes)
        assertEquals(20L, day?.proxyDownloadBytes)
        assertEquals(30L, day?.appStats?.get("com.example.app")?.directUpload)
        // 全部周期 + 代理累计。
        assertEquals(111L, loaded?.allTimeTraffic?.get("node-a")?.upload)
        assertEquals(40L, loaded?.allTimeAppTraffic?.get("com.example.app")?.directDownload)
        assertEquals(1000L, loaded?.allTimeProxyUpload)
        assertEquals(2000L, loaded?.allTimeProxyDownload)
        assertEquals(3L, loaded?.generation)
    }
}
