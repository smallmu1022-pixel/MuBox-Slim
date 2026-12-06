package com.mubox.app.repository

import com.mubox.app.repository.RuleSetRepository.RuleSetSweepFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleSetSweepTest {

    private val now = 1_000_000_000L
    private val cap = 1000L

    private fun file(name: String, size: Long, ageMs: Long = 0L): RuleSetSweepFile {
        return RuleSetSweepFile(name, size, now - ageMs)
    }

    @Test
    fun orphanSrsDeleted_knownKept() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("geoip-cn.srs", 100),
                file("old-deleted.srs", 100),
                file("geoip-cn.srs.source", 10)
            ),
            expectedNames = setOf("geoip-cn.srs", "geoip-cn.srs.source"),
            disabledNames = emptySet(),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertEquals(listOf("old-deleted.srs"), plan)
    }

    @Test
    fun orphanSourceDeleted() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("geoip-cn.srs", 100),
                file("geoip-cn.srs.source", 10),
                file("gone.srs.source", 10)
            ),
            expectedNames = setOf("geoip-cn.srs", "geoip-cn.srs.source"),
            disabledNames = emptySet(),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertEquals(listOf("gone.srs.source"), plan)
    }

    @Test
    fun tempFiles_onlyOldOnesDeleted() {
        val hour = RuleSetRepository.ORPHAN_TEMP_FILE_MIN_AGE_MS
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("geoip-cn.srs123456.tmp", 100, ageMs = hour + 1),
                file("geoip-cn.srs789012.tmp", 100, ageMs = 1000),
                file("geoip-cn.srs", 100)
            ),
            expectedNames = setOf("geoip-cn.srs"),
            disabledNames = emptySet(),
            nowMs = now,
            maxTotalBytes = cap
        )
        // 老的临时文件是崩溃残留，删；新的可能是正在下载，不能动。
        assertEquals(listOf("geoip-cn.srs123456.tmp"), plan)
    }

    @Test
    fun underCap_disabledKept() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("enabled.srs", 400),
                file("disabled.srs", 400),
                file("disabled.srs.source", 10)
            ),
            expectedNames = setOf("enabled.srs", "disabled.srs", "disabled.srs.source"),
            disabledNames = setOf("disabled.srs", "disabled.srs.source"),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun overCap_deletesDisabledOldestFirst_stopsWhenUnderCap() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("enabled.srs", 600),
                file("old-disabled.srs", 300, ageMs = 10_000),
                file("new-disabled.srs", 300, ageMs = 1000)
            ),
            expectedNames = setOf("enabled.srs", "old-disabled.srs", "new-disabled.srs"),
            disabledNames = setOf("old-disabled.srs", "new-disabled.srs"),
            nowMs = now,
            maxTotalBytes = cap
        )
        // 总量 1200 > 1000：先删最旧的停用（300），剩 900，不再删。
        assertEquals(listOf("old-disabled.srs"), plan)
    }

    @Test
    fun overCap_srsAndSourceDeletedAsGroup() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("enabled.srs", 800),
                file("disabled.srs", 300, ageMs = 10_000),
                // .source 比 .srs 新，但成组删，不会只删一半留一个孤标记。
                file("disabled.srs.source", 10, ageMs = 1000)
            ),
            expectedNames = setOf("enabled.srs", "disabled.srs", "disabled.srs.source"),
            disabledNames = setOf("disabled.srs", "disabled.srs.source"),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertEquals(listOf("disabled.srs", "disabled.srs.source"), plan)
    }

    @Test
    fun overCap_enabledNeverDeleted() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(file("big-enabled.srs", 5000)),
            expectedNames = setOf("big-enabled.srs"),
            disabledNames = emptySet(),
            nowMs = now,
            maxTotalBytes = cap
        )
        // 单个已启用文件就超上限：删无可删，停下，不硬凑。
        assertTrue(plan.isEmpty())
    }

    @Test
    fun emptyDir_emptyPlan() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = emptyList(),
            expectedNames = emptySet(),
            disabledNames = emptySet(),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun exactlyAtCap_nothingDeleted() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("enabled.srs", 600),
                file("disabled.srs", 400)
            ),
            expectedNames = setOf("enabled.srs", "disabled.srs"),
            disabledNames = setOf("disabled.srs"),
            nowMs = now,
            maxTotalBytes = cap
        )
        assertTrue(plan.isEmpty())
    }

    @Test
    fun overCap_deletesMultipleDisabledGroupsUntilUnderCap() {
        val plan = RuleSetRepository.planRuleSetSweep(
            files = listOf(
                file("enabled.srs", 100),
                file("d1.srs", 400, ageMs = 30_000),
                file("d2.srs", 400, ageMs = 20_000),
                file("d3.srs", 400, ageMs = 10_000)
            ),
            expectedNames = setOf("enabled.srs", "d1.srs", "d2.srs", "d3.srs"),
            disabledNames = setOf("d1.srs", "d2.srs", "d3.srs"),
            nowMs = now,
            maxTotalBytes = 800
        )
        // 总量 1300：删 d1（900，仍超 800）→ 删 d2（500，够了），d3 留下。
        assertEquals(listOf("d1.srs", "d2.srs"), plan)
    }
}
