package com.mubox.app.utils

import com.mubox.app.repository.DailyTrafficRecord
import com.mubox.app.repository.NodeTrafficStats
import com.mubox.app.repository.TrafficPersistenceSnapshot
import com.mubox.app.repository.TrafficSnapshotFileStore
import com.mubox.app.repository.isTrafficDateToday
import com.mubox.app.repository.trafficDateKey
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.TimeZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheMaintenanceTest {

    @Test
    fun cacheDbDeletedOnlyWhenOversized() {
        assertFalse(CacheMaintenance.shouldDeleteCacheDb(0L))
        assertFalse(CacheMaintenance.shouldDeleteCacheDb(CacheMaintenance.CACHE_DB_MAX_BYTES))
        assertTrue(CacheMaintenance.shouldDeleteCacheDb(CacheMaintenance.CACHE_DB_MAX_BYTES + 1))
    }

    @Test
    fun trimCacheDbDeletesOversizedAndKeepsSmall() {
        val dir = Files.createTempDirectory("cache-maintenance").toFile()
        try {
            val dataDir = File(dir, "singbox_data").apply { mkdirs() }
            val cacheDb = File(dataDir, "cache.db")
            cacheDb.writeBytes(ByteArray(1024))
            assertFalse(CacheMaintenance.trimCacheDbIfOversized(dir))
            assertTrue(cacheDb.isFile)

            // 稀疏文件模拟超限，不真写 16MB
            java.io.RandomAccessFile(cacheDb, "rw").use {
                it.setLength(CacheMaintenance.CACHE_DB_MAX_BYTES + 1)
            }
            assertTrue(CacheMaintenance.trimCacheDbIfOversized(dir))
            assertFalse(cacheDb.exists())

            // 不存在时不报错
            assertFalse(CacheMaintenance.trimCacheDbIfOversized(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun orphanLibboxDirsExcludeAliveAndCurrentAndUnknown() {
        val names = listOf(
            "libbox_100", // 已死 -> 孤儿
            "libbox_200", // 存活（:bg）-> 保留
            "libbox_300", // 当前进程 -> 保留
            "libbox_abc", // 解析不出 pid -> 保留
            "libbox_", // 空 -> 保留
            "other_100" // 非 libbox -> 不碰
        )
        val orphans = CacheMaintenance.orphanLibboxDirNames(
            dirNames = names,
            alivePids = setOf(200, 300),
            currentPid = 300
        )
        assertEquals(listOf("libbox_100"), orphans)
    }

    @Test
    fun orphanRuleSetFilesKeepExpectedAndFreshTemp() {
        val now = 1_000_000_000_000L
        val files = listOf(
            "geosite-cn.srs" to now, // 已启用 -> 保留
            "geosite-cn.srs.source" to now, // 已启用来源记录 -> 保留
            "disabled-set.srs" to now, // 停用但设置里还在 -> 保留
            "deleted-set.srs" to now, // 设置里已删 -> 孤儿
            "deleted-set.srs.source" to now, // 同上 -> 孤儿
            "geosite-cn.srs.123.tmp" to now - 60_000L, // 正在下载 -> 保留
            "stale.srs.456.tmp" to now - CacheMaintenance.TEMP_RESIDUE_MAX_AGE_MS - 1 // 过期临时 -> 孤儿
        )
        val expected = setOf(
            "geosite-cn.srs", "geosite-cn.srs.source", "disabled-set.srs", "disabled-set.srs.source"
        )
        val orphans = CacheMaintenance.orphanRuleSetFileNames(files, expected, now)
        assertEquals(listOf("deleted-set.srs", "deleted-set.srs.source", "stale.srs.456.tmp"), orphans)
    }

    @Test
    fun millisUntilNextMidnightCrossesDayBoundary() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val beforeMidnight = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 12, 23, 59, 30)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        assertEquals(30_000L, CacheMaintenance.millisUntilNextMidnight(beforeMidnight, tz))

        val justAfterMidnight = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 13, 0, 0, 5)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        // 接近一整天，且不为 0/负数（不会忙等）
        val delay = CacheMaintenance.millisUntilNextMidnight(justAfterMidnight, tz)
        assertTrue(delay > 23L * 60 * 60 * 1000)
        assertTrue(delay <= 24L * 60 * 60 * 1000)
    }

    @Test
    fun midnightClearKeepsTodayAndDropsYesterday() {
        val tz = TimeZone.getTimeZone("Asia/Shanghai")
        val dec12 = Calendar.getInstance(tz).apply {
            set(2026, Calendar.DECEMBER, 12, 23, 59, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dec13 = dec12 + 2 * 60_000L // 12-13 00:01
        assertEquals("2026-12-12", trafficDateKey(dec12, tz))
        assertEquals("2026-12-13", trafficDateKey(dec13, tz))

        val todayKey = trafficDateKey(dec13, tz)
        assertTrue(isTrafficDateToday("2026-12-13", todayKey))
        assertFalse(isTrafficDateToday("2026-12-12", todayKey))
        assertFalse(isTrafficDateToday("2026-11-30", todayKey))
        // 无法解析的 key 防御性保留，不误删
        assertTrue(isTrafficDateToday("garbage", todayKey))
    }

    @Test
    fun midnightMergeDropsYesterdayDailyButKeepsMonthly() {
        val dir = Files.createTempDirectory("traffic-midnight").toFile()
        try {
            val todayKey = trafficDateKey()
            val yesterdayKey = trafficDateKey(System.currentTimeMillis() - 24L * 60 * 60 * 1000)
            val monthKey = todayKey.substringBeforeLast("-")
            val store = TrafficSnapshotFileStore(dir)
            // 模拟昨晚落盘的快照：昨日按日记录 + 本月月度汇总
            assertTrue(
                store.save(
                    TrafficPersistenceSnapshot(
                        generation = 1L,
                        traffic = mapOf("node-a" to NodeTrafficStats("node-a", 100L, 200L, 1L)),
                        daily = mapOf(
                            yesterdayKey to DailyTrafficRecord(yesterdayKey).apply {
                                proxyUploadBytes = 100L
                                proxyDownloadBytes = 200L
                            }
                        ),
                        monthKey = monthKey,
                        allTimeTraffic = emptyMap(),
                        allTimeAppTraffic = emptyMap()
                    ),
                    clearCutoffGeneration = 1L
                )
            )
            // 凌晨定时任务：无新流量增量，只触发落盘合并
            val merged = store.mergeDeltas(
                deltas = TrafficPersistenceSnapshot(
                    generation = 1L,
                    traffic = emptyMap(),
                    daily = emptyMap(),
                    monthKey = monthKey,
                    allTimeTraffic = emptyMap(),
                    allTimeAppTraffic = emptyMap()
                ),
                clearCutoffGeneration = 1L
            )
            assertNotNull(merged)
            // 昨日按日记录清掉（今日归零），本月汇总保留
            assertFalse(merged!!.daily.containsKey(yesterdayKey))
            assertEquals(100L, merged.traffic["node-a"]?.upload)
            assertEquals(200L, merged.traffic["node-a"]?.download)
            assertEquals(monthKey, merged.monthKey)
        } finally {
            dir.deleteRecursively()
        }
    }
}
