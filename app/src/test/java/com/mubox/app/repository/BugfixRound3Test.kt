package com.mubox.app.repository

import com.mubox.app.repository.store.SettingsStore
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BugfixRound3Test {

    @Test
    fun settingsRefreshWhenOtherProcessChangedDatabase() {
        assertTrue(
            SettingsStore.shouldRefreshFromDatabase(
                loadFailed = false,
                lastKnownPersistedJson = """{"a":1}""",
                databaseJson = """{"a":2}"""
            )
        )
    }

    @Test
    fun settingsNoRefreshWhenDatabaseUnchanged() {
        assertFalse(
            SettingsStore.shouldRefreshFromDatabase(
                loadFailed = false,
                lastKnownPersistedJson = """{"a":1}""",
                databaseJson = """{"a":1}"""
            )
        )
    }

    @Test
    fun settingsNoRefreshWhenLoadFailedOrDatabaseMissing() {
        assertFalse(
            SettingsStore.shouldRefreshFromDatabase(
                loadFailed = true,
                lastKnownPersistedJson = """{"a":1}""",
                databaseJson = """{"a":2}"""
            )
        )
        assertFalse(
            SettingsStore.shouldRefreshFromDatabase(
                loadFailed = false,
                lastKnownPersistedJson = """{"a":1}""",
                databaseJson = null
            )
        )
    }

    @Test
    fun settingsRefreshWhenLastKnownUnknown() {
        // 未知按“可能已变”处理：多读一次，不回滚另一进程的修改
        assertTrue(
            SettingsStore.shouldRefreshFromDatabase(
                loadFailed = false,
                lastKnownPersistedJson = null,
                databaseJson = """{"a":1}"""
            )
        )
    }
}
