package com.mubox.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RuleSetAutoUpdateWorkerTest {

    @Test
    fun normalizeIntervalMinutesKeepsDisabledValue() {
        assertEquals(0, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(0))
        assertEquals(0, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(-1))
    }

    @Test
    fun normalizeIntervalMinutesRaisesPositiveValuesBelowWorkManagerMinimum() {
        assertEquals(15, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(1))
        assertEquals(15, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(14))
    }

    @Test
    fun normalizeIntervalMinutesKeepsLegalValues() {
        assertEquals(15, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(15))
        assertEquals(60, RuleSetAutoUpdateWorker.normalizeIntervalMinutes(60))
    }

    @Test
    fun mergedScheduleRequiresConnectedNetwork() {
        // item 4/6：调度已并入 BackgroundUpdateWorker，约束随之迁移。
        val source = File("src/main/java/com/mubox/app/service/BackgroundUpdateWorker.kt")
            .readText(Charsets.UTF_8)

        assertTrue(source.contains("val constraints = Constraints.Builder()"))
        assertTrue(source.contains(".setRequiredNetworkType(NetworkType.CONNECTED)"))
        assertTrue(source.contains(".setConstraints(constraints)"))
    }
}

