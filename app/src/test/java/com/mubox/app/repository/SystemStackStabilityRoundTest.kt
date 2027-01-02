package com.mubox.app.repository

import com.mubox.app.model.AppSettings
import com.mubox.app.model.BackgroundPowerSavingDelay
import com.mubox.app.service.manager.BackgroundPowerManager
import java.io.File
import com.mubox.app.model.LatencyAge
import com.mubox.app.model.NodeUi
import com.mubox.app.model.Outbound
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.model.latencyAge
import com.mubox.app.repository.config.InboundBuilder
import com.mubox.app.repository.config.OutboundFixer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemStackStabilityRoundTest {

    private fun node(id: String, name: String) = NodeUi(
        id = id,
        name = name,
        protocol = "vless",
        group = "g",
        sourceProfileId = "airport"
    )

    @Test
    fun tunInboundUsesSystemStackAnd120sUdpTimeout() {
        val tun = InboundBuilder.build(AppSettings())
            .first { it.type == "tun" }
        assertEquals("system", tun.stack)
        assertEquals("120s", tun.udpTimeout)
    }

    @Test
    fun renamedNodesDetectedByFingerprintNotName() {
        val renames = renamedNodeNamesOnSubscriptionUpdate(
            oldNodes = listOf(node("id1", "日本01"), node("id2", "香港01"), node("id3", "已删")),
            newNodes = listOf(node("id1", "日本高速01"), node("id2", "香港01"), node("id4", "新增"))
        )
        assertEquals(mapOf("日本01" to "日本高速01"), renames)
    }

    @Test
    fun detourRefsMigrateQualifiedAndUniqueBareNames() {
        val config = SingBoxConfig(
            outbounds = listOf(
                Outbound(
                    type = "socks", tag = "exit",
                    detours = listOf("airport::日本01", "香港01", "other::日本01")
                )
            )
        )
        val rewritten = rewriteDetourRefsForRenames(
            config = config,
            profileId = "airport",
            renames = mapOf("日本01" to "日本高速01", "香港01" to "香港高速01"),
            uniqueBareNames = setOf("香港01")
        )
        val refs = rewritten.outbounds!!.first().detours!!
        assertTrue("airport::日本高速01" in refs)
        assertTrue("香港高速01" in refs)
        // 其他分组的同名引用不误伤
        assertTrue("other::日本01" in refs)
    }

    @Test
    fun detourRewriteNoChangeReturnsSameConfig() {
        val config = SingBoxConfig(
            outbounds = listOf(Outbound(type = "socks", tag = "exit", detour = "airport::日本01"))
        )
        assertSame(
            config,
            rewriteDetourRefsForRenames(config, "airport", emptyMap(), emptySet())
        )
    }

    @Test
    fun rollbackSnapshotPruneKeepsNewestAndRecent() {
        val now = 100L * 24 * 60 * 60 * 1000
        val day = 24L * 60 * 60 * 1000
        val expired = DataExportRepository.expiredRollbackSnapshots(
            listOf(
                "rollback-${now - day}.json",
                "rollback-${now - 8 * day}.json",
                "rollback-${now - 30 * day}.json",
                "other.txt"
            ),
            now
        )
        assertEquals(
            setOf("rollback-${now - 8 * day}.json", "rollback-${now - 30 * day}.json"),
            expired.toSet()
        )
        // 只有一份且已过期：最新一份永远保留
        assertTrue(
            DataExportRepository.expiredRollbackSnapshots(
                listOf("rollback-${now - 30 * day}.json"), now
            ).isEmpty()
        )
        assertNull(DataExportRepository.rollbackSnapshotTimestamp("rollback-abc.json"))
    }

    @Test
    fun latencyAgeBuckets() {
        val now = 10_000_000_000L
        assertNull(latencyAge(null, now))
        assertNull(latencyAge(0L, now))
        assertEquals(LatencyAge.JustNow, latencyAge(now - 30_000L, now))
        assertEquals(LatencyAge.Minutes(5), latencyAge(now - 5 * 60_000L, now))
        assertEquals(LatencyAge.Hours(3), latencyAge(now - 3 * 60 * 60_000L, now))
        assertEquals(LatencyAge.Days(2), latencyAge(now - 2 * 24 * 60 * 60_000L, now))
    }

    @Test
    fun emptyAndSelfReferencingGroupsDroppedIteratively() {
        val outbounds = listOf(
            Outbound(type = "vless", tag = "node1"),
            Outbound(type = "urltest", tag = "empty-group", outbounds = listOf("missing")),
            Outbound(type = "selector", tag = "self-group", outbounds = listOf("self-group")),
            Outbound(type = "selector", tag = "parent", outbounds = listOf("empty-group")),
            Outbound(type = "urltest", tag = "good-group", outbounds = listOf("node1", "missing"))
        )
        val sanitized = ConfigRepository.sanitizeSelectorSafeOutbounds(outbounds)
        assertEquals(listOf("node1", "good-group"), sanitized.map { it.tag })
        assertEquals(listOf("node1"), sanitized.last().outbounds)
    }

    @Test
    fun urltestIntervalClampedTo180sMinimum() {
        val tiny = OutboundFixer.fix(
            Outbound(type = "urltest", tag = "g", outbounds = listOf("a"), interval = "1")
        )
        assertEquals("3m", tiny.interval)
        val zero = OutboundFixer.fix(
            Outbound(type = "urltest", tag = "g", outbounds = listOf("a"), interval = "0")
        )
        assertEquals("3m", zero.interval)
        val normal = OutboundFixer.fix(
            Outbound(type = "urltest", tag = "g", outbounds = listOf("a"), interval = "10m")
        )
        assertEquals("10m", normal.interval)
    }

    @Test
    fun runningLogAppendRotatesWhenOverCap() {
        val dir = kotlin.io.path.createTempDirectory("logcap").toFile()
        try {
            val file = File(dir, "running.log")
            // 先写一份超上限的日志（诊断行 + 大量普通行）
            val big = buildString {
                appendLine("# MuBox log generation: 1")
                appendLine("INFO [Foreground] preserved-diagnostic")
                // 80000 行约 3.5MB，必须真超 2MB 上限（40000 行只有约 1.75MB）
                repeat(80000) { appendLine("ordinary line $it padding padding padding") }
            }
            file.writeText(big)
            assertTrue(file.length() > MAX_LOG_FILE_BYTES)
            val batch = LogPersistenceBatch(
                lines = listOf("INFO [NodeDns] new-diagnostic"),
                rewriteAll = false, generation = 1L, queueGeneration = 1L
            )
            assertTrue(writeLogBatchIfCurrent(file, 1L, batch, maxLines = 2000))
            // 轮转后封顶：行数 bounded，诊断行保留
            val lines = file.readLines()
            assertTrue(lines.size <= 2001)
            assertTrue(lines.any { it.contains("preserved-diagnostic") })
            assertTrue(lines.any { it.contains("new-diagnostic") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun backgroundPowerSavingImmediateEntersNow() {
        assertEquals(0L, BackgroundPowerSavingDelay.IMMEDIATE.delayMs)
        assertEquals(
            BackgroundPowerSavingDelay.IMMEDIATE,
            AppSettings().backgroundPowerSavingDelay
        )
        assertTrue(
            BackgroundPowerManager.shouldEnterPowerSavingNow(
                thresholdMs = 0L, userAwayAtMs = 1000L, nowMs = 1000L
            )
        )
    }
}
