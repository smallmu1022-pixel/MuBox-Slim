package com.mubox.app.service.manager

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestEventGateTest {

    @Test
    fun onlyNewestQueuedEventIsLatest() {
        val gate = LatestEventGate()
        val wifi = gate.next()
        val cellular = gate.next()
        // WiFi 事件排队期间蜂窝事件到达：WiFi 已过期，只处理蜂窝。
        assertFalse(gate.isLatest(wifi))
        assertTrue(gate.isLatest(cellular))
    }

    @Test
    fun singleEventIsLatest() {
        val gate = LatestEventGate()
        assertTrue(gate.isLatest(gate.next()))
    }
}
