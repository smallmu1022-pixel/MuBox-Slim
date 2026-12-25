package com.mubox.app.repository

import com.mubox.app.model.NodeUi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionLatencyInvalidationTest {

    private fun node(id: String, name: String) = NodeUi(
        id = id,
        name = name,
        protocol = "vless",
        group = "Default",
        sourceProfileId = "profile-1"
    )

    @Test
    fun sameNameChangedFingerprintDropsOldLatencyId() {
        // Server rotated under the same node name: old endpoint's
        // stored 解析失败 must not follow or resurrect.
        val old = listOf(node("fp-old", "台湾-住宅"), node("fp-same", "香港高速03"))
        val new = listOf(node("fp-new", "台湾-住宅"), node("fp-same", "香港高速03"))
        assertEquals(
            setOf("fp-old"),
            staleLatencyNodeIdsOnSubscriptionUpdate(old, new)
        )
    }

    @Test
    fun unchangedNodesKeepLatency() {
        val nodes = listOf(node("fp-a", "日本-流媒体01"), node("fp-b", "新加坡-流媒体01"))
        assertTrue(staleLatencyNodeIdsOnSubscriptionUpdate(nodes, nodes).isEmpty())
    }

    @Test
    fun renamedNodeWithSameFingerprintKeepsLatency() {
        // Fingerprint ignores tag: a pure rename keeps the same id
        // and its latency record.
        val old = listOf(node("fp-a", "香港 hkb 家宽"))
        val new = listOf(node("fp-a", "HK香港-hkb家宽2"))
        assertTrue(staleLatencyNodeIdsOnSubscriptionUpdate(old, new).isEmpty())
    }

    @Test
    fun removedByNameIsNotDoubleCountedHere() {
        // Name-gone nodes go through the caller's removed-node path.
        val old = listOf(node("fp-gone", "越南-原生01"), node("fp-a", "香港高速03"))
        val new = listOf(node("fp-a", "香港高速03"))
        assertTrue(staleLatencyNodeIdsOnSubscriptionUpdate(old, new).isEmpty())
    }

    @Test
    fun brandNewNodesInvalidateNothing() {
        val old = listOf(node("fp-a", "香港高速03"))
        val new = listOf(node("fp-a", "香港高速03"), node("fp-new", "台湾-住宅2"))
        assertTrue(staleLatencyNodeIdsOnSubscriptionUpdate(old, new).isEmpty())
    }
}
