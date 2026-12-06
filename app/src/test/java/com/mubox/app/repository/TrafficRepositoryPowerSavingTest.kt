package com.mubox.app.repository

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficRepositoryPowerSavingTest {

    @Test
    fun saveDelayIs30sWhenScreenOnAnd120sWhenScreenOff() {
        assertEquals(30_000L, TrafficRepository.saveDelayMs(true))
        assertEquals(120_000L, TrafficRepository.saveDelayMs(false))
    }

    @Test
    fun schedulerWithDelayProviderStillCoalescesRepeatedRequests() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val saveCount = AtomicInteger(0)
        val scheduler = MergedTrafficSaveScheduler(scope, delayMsProvider = { 40L }) {
            saveCount.incrementAndGet()
            true
        }

        repeat(5) { scheduler.requestSave() }
        delay(180L)

        assertEquals(1, saveCount.get())
        scheduler.cancel()
        scope.cancel()
    }
}
