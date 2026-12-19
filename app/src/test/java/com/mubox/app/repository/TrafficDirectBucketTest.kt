package com.mubox.app.repository

import org.junit.Assert.assertEquals
import org.junit.Test

class TrafficDirectBucketTest {

    @Test
    fun directRouteUsesDirectTrafficBucket() {
        assertEquals(
            TrafficRepository.DIRECT_NODE_ID,
            TrafficRepository.fallbackNodeId(AppTrafficRoute.DIRECT)
        )
    }

    @Test
    fun unknownRouteStaysUnattributed() {
        assertEquals(
            TrafficRepository.UNATTRIBUTED_NODE_ID,
            TrafficRepository.fallbackNodeId(AppTrafficRoute.UNKNOWN)
        )
    }

    @Test
    fun proxyRouteWithoutNodeStaysUnattributed() {
        assertEquals(
            TrafficRepository.UNATTRIBUTED_NODE_ID,
            TrafficRepository.fallbackNodeId(AppTrafficRoute.PROXY)
        )
    }
}
