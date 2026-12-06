package com.mubox.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CacheCleanupTest {

    // ---------- parseLibboxPid ----------

    @Test
    fun parseLibboxPid_valid() {
        assertEquals(123, CacheCleanup.parseLibboxPid("libbox_123"))
        assertEquals(1, CacheCleanup.parseLibboxPid("libbox_1"))
    }

    @Test
    fun parseLibboxPid_notLibboxName() {
        assertNull(CacheCleanup.parseLibboxPid("singbox_work"))
        assertNull(CacheCleanup.parseLibboxPid("libbox"))
        assertNull(CacheCleanup.parseLibboxPid("other_123"))
        assertNull(CacheCleanup.parseLibboxPid(""))
    }

    @Test
    fun parseLibboxPid_invalidPid() {
        assertNull(CacheCleanup.parseLibboxPid("libbox_abc"))
        assertNull(CacheCleanup.parseLibboxPid("libbox_"))
        assertNull(CacheCleanup.parseLibboxPid("libbox_0"))
        assertNull(CacheCleanup.parseLibboxPid("libbox_-1"))
        assertNull(CacheCleanup.parseLibboxPid("libbox_123_extra"))
        assertNull(CacheCleanup.parseLibboxPid("libbox_12.5"))
    }

    // ---------- isPidLive: union semantics ----------

    @Test
    fun isPidLive_inActivityManagerOnly() {
        // 只在 AM 列表里（/proc 还没建好或已不可见）：仍视为存活，不删。
        assertTrue(CacheCleanup.isPidLive(100, setOf(100), { false }))
    }

    @Test
    fun isPidLive_inProcOnly() {
        // 只在 /proc 里（刚起的 :bg 还没进 AM 列表）：仍视为存活，不删。
        // 这正是不能用交集的原因：交集会误删这种进程的目录。
        assertTrue(CacheCleanup.isPidLive(100, emptySet(), { true }))
    }

    @Test
    fun isPidLive_bothSignals() {
        assertTrue(CacheCleanup.isPidLive(100, setOf(100), { true }))
    }

    @Test
    fun isPidLive_neitherSignal() {
        assertFalse(CacheCleanup.isPidLive(100, setOf(200), { false }))
        assertFalse(CacheCleanup.isPidLive(100, emptySet(), { false }))
    }

    // ---------- isOrphanedLibboxDir ----------

    @Test
    fun isOrphanedLibboxDir_deadPid() {
        assertTrue(
            CacheCleanup.isOrphanedLibboxDir("libbox_100", setOf(200), 999) { false }
        )
    }

    @Test
    fun isOrphanedLibboxDir_liveViaActivityManager() {
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("libbox_100", setOf(100), 999) { false }
        )
    }

    @Test
    fun isOrphanedLibboxDir_liveViaProc() {
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("libbox_100", emptySet(), 999) { it == 100 }
        )
    }

    @Test
    fun isOrphanedLibboxDir_currentPidNeverDeleted() {
        // 当前进程：即使两个存活信号都缺席（AM 列表还没刷出来）也不删。
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("libbox_100", emptySet(), 100) { false }
        )
    }

    @Test
    fun isOrphanedLibboxDir_nonLibboxName() {
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("singbox_work", emptySet(), 999) { false }
        )
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("libbox_abc", emptySet(), 999) { false }
        )
    }

    @Test
    fun isOrphanedLibboxDir_pidReuseDoesNotDelete() {
        // 死进程的 pid 被无关进程复用（/proc 存在）：并集判定为存活，
        // 漏删一次（下次启动再清），安全方向。
        assertFalse(
            CacheCleanup.isOrphanedLibboxDir("libbox_100", emptySet(), 999) { true }
        )
    }

    // ---------- isStaleTempFile ----------

    @Test
    fun isStaleTempFile_testPrefixesAlwaysStale() {
        val now = 1_000_000_000L
        assertTrue(CacheCleanup.isStaleTempFile("test_abc.db", now, now))
        assertTrue(CacheCleanup.isStaleTempFile("batch_test_abc.db", now, now))
        // 刚生成的测速临时库也删：与原有启动清理行为一致（崩溃残留）。
        assertTrue(CacheCleanup.isStaleTempFile("test_abc.db", now - 1000, now))
    }

    @Test
    fun isStaleTempFile_otherFileOlderThan7Days() {
        val now = 1_000_000_000L
        val sevenDays = CacheCleanup.STALE_TEMP_FILE_AGE_MS
        assertTrue(CacheCleanup.isStaleTempFile("stray.db", now - sevenDays - 1, now))
        assertTrue(CacheCleanup.isStaleTempFile("stray.db", now - sevenDays * 2, now))
    }

    @Test
    fun isStaleTempFile_otherFileWithin7Days() {
        val now = 1_000_000_000L
        val sevenDays = CacheCleanup.STALE_TEMP_FILE_AGE_MS
        assertFalse(CacheCleanup.isStaleTempFile("stray.db", now - sevenDays, now))
        assertFalse(CacheCleanup.isStaleTempFile("stray.db", now - 1000, now))
        assertFalse(CacheCleanup.isStaleTempFile("stray.db", now, now))
    }

    @Test
    fun isStaleTempFile_futureTimestampNotStale() {
        val now = 1_000_000_000L
        assertFalse(CacheCleanup.isStaleTempFile("stray.db", now + 60_000, now))
    }
}
