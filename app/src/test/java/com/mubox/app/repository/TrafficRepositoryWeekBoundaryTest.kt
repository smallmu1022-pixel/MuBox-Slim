package com.mubox.app.repository

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 凌晨日清的保留判断测试（刘 2026-12-10：统计只保留今日）。
 * 原周边界测试随本周/本月/全部删除而失效（trafficWeekStartMillis、
 * isTrafficDateOnOrAfterWeekStart 已删）；文件名保留是因为快照推送不支持删文件。
 */
class TrafficRepositoryDayClearTest {
    @Test
    fun todayIsKept() {
        assertTrue(isTrafficDateToday("2026-12-10", "2026-12-10"))
    }

    @Test
    fun yesterdayIsDropped() {
        assertFalse(isTrafficDateToday("2026-12-9", "2026-12-10"))
    }

    @Test
    fun earlierThisMonthIsDropped() {
        assertFalse(isTrafficDateToday("2026-12-1", "2026-12-10"))
    }

    @Test
    fun monthBoundaryDropsLastDayOfPreviousMonth() {
        assertFalse(isTrafficDateToday("2026-12-31", "2027-1-1"))
        assertTrue(isTrafficDateToday("2027-1-1", "2027-1-1"))
    }

    @Test
    fun yearBoundaryDropsLastDayOfPreviousYear() {
        assertFalse(isTrafficDateToday("2025-12-31", "2026-1-1"))
        assertTrue(isTrafficDateToday("2026-1-1", "2026-1-1"))
    }

    @Test
    fun unparseableKeysAreKept() {
        assertTrue(isTrafficDateToday("not-a-date", "2026-12-10"))
        assertTrue(isTrafficDateToday("2026-12", "2026-12-10"))
        assertTrue(isTrafficDateToday("", "2026-12-10"))
        assertTrue(isTrafficDateToday("2026-x-10", "2026-12-10"))
    }
}
