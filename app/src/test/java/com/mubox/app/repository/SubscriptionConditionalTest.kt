package com.mubox.app.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubscriptionConditionalTest {

    @Test
    fun buildConditionalHeaders_onlyEtag() {
        val headers = ConfigRepository.buildConditionalHeaders(
            SubscriptionConditional(etag = "\"abc123\"")
        )
        assertEquals(mapOf("If-None-Match" to "\"abc123\""), headers)
    }

    @Test
    fun buildConditionalHeaders_onlyLastModified() {
        val headers = ConfigRepository.buildConditionalHeaders(
            SubscriptionConditional(lastModified = "Wed, 21 Oct 2015 07:28:00 GMT")
        )
        assertEquals(mapOf("If-Modified-Since" to "Wed, 21 Oct 2015 07:28:00 GMT"), headers)
    }

    @Test
    fun buildConditionalHeaders_both() {
        val headers = ConfigRepository.buildConditionalHeaders(
            SubscriptionConditional(etag = "\"abc\"", lastModified = "Wed, 21 Oct 2015 07:28:00 GMT")
        )
        assertEquals(
            mapOf(
                "If-None-Match" to "\"abc\"",
                "If-Modified-Since" to "Wed, 21 Oct 2015 07:28:00 GMT"
            ),
            headers
        )
    }

    @Test
    fun buildConditionalHeaders_emptyWhenNull() {
        assertEquals(emptyMap<String, String>(), ConfigRepository.buildConditionalHeaders(null))
        assertEquals(
            emptyMap<String, String>(),
            ConfigRepository.buildConditionalHeaders(SubscriptionConditional())
        )
    }

    @Test
    fun buildConditionalHeaders_weakValidatorPassedThrough() {
        // 弱验证器 W/"..." 原样发，不剥离前缀。
        val headers = ConfigRepository.buildConditionalHeaders(
            SubscriptionConditional(etag = "W/\"abc\"")
        )
        assertEquals(mapOf("If-None-Match" to "W/\"abc\""), headers)
    }

    @Test
    fun buildConditionalHeaders_blankCountsAsAbsent() {
        val headers = ConfigRepository.buildConditionalHeaders(
            SubscriptionConditional(etag = "   ", lastModified = "")
        )
        assertEquals(emptyMap<String, String>(), headers)
    }

    @Test
    fun subscriptionConditionalKey_stableAndOpaque() {
        val url = "https://example.com/sub?token=secret-token-123"
        val key1 = ConfigRepository.subscriptionConditionalKey(url)
        val key2 = ConfigRepository.subscriptionConditionalKey(url)
        assertEquals(key1, key2)
        assertNotEquals(key1, ConfigRepository.subscriptionConditionalKey("https://example.com/other"))
        // 键是哈希，不含 URL 原文与 token 子串。
        assertFalse(key1.contains("example.com"))
        assertFalse(key1.contains("secret-token-123"))
        assertFalse(key1.contains("token"))
        assertEquals(64, key1.length)
    }

    @Test
    fun sha256_sameBodySameHashOneByteDiffers() {
        val body = "vless://uuid@host:443?security=reality#Node"
        val hash1 = ConfigRepository.sha256(body)
        val hash2 = ConfigRepository.sha256(body)
        assertEquals(hash1, hash2)
        assertEquals(64, hash1.length)
        assertNotEquals(hash1, ConfigRepository.sha256(body + "x"))
        assertNotEquals(hash1, ConfigRepository.sha256(body.dropLast(1)))
    }

    @Test
    fun shouldSkipSubscriptionRebuild_notModifiedSkipsFetchedDoesNot() {
        assertTrue(
            ConfigRepository.shouldSkipSubscriptionRebuild(SubscriptionFetchOutcome.NotModified)
        )
        assertFalse(
            ConfigRepository.shouldSkipSubscriptionRebuild(
                SubscriptionFetchOutcome.Fetched(
                    ConfigRepositoryFetchResult(
                        config = com.mubox.app.model.SingBoxConfig(),
                        userInfo = null
                    )
                )
            )
        )
    }

    @Test
    fun rollbackSnapshotRestoreRoundTrip() {
        // 模拟 importFromSubscriptionUpdate 的失败回滚：删前快照 → 删除 → 抛错 → 按快照写回。
        // 这里只验数据流形状（快照取哪些键、恢复写回哪些值）；真机路径由设备验证覆盖。
        val latencyMemory = mutableMapOf("node-a" to 120L, "node-b" to 88L)
        val eligibility = mutableMapOf("node-a" to false, "node-b" to true)
        val protected = mutableMapOf("node-a" to false, "node-b" to true)
        val removedNodeIds = setOf("node-a", "node-b")

        val latencySnapshot = removedNodeIds.mapNotNull { id -> latencyMemory[id]?.let { id to it } }
        val eligibilitySnapshot = removedNodeIds.associateWith { id -> eligibility.getOrDefault(id, true) }
        val protectionSnapshot = removedNodeIds.associateWith { id -> protected.getOrDefault(id, false) }

        // 删除
        removedNodeIds.forEach { id ->
            latencyMemory.remove(id)
            eligibility.remove(id)
            protected.remove(id)
        }
        assertTrue(latencyMemory.isEmpty())
        assertTrue(eligibility.isEmpty())
        assertTrue(protected.isEmpty())

        // 按快照恢复（与 catch 块一致：延迟写回内存 + DAO，资格写回，只恢复曾是保护态的）
        val restoredDao = mutableMapOf<String, Long>()
        latencySnapshot.forEach { (id, ms) ->
            latencyMemory[id] = ms
            restoredDao[id] = ms
        }
        eligibilitySnapshot.forEach { (id, eligible) -> eligibility[id] = eligible }
        protectionSnapshot.filterValues { it }.keys.forEach { id -> protected[id] = true }

        assertEquals(mapOf("node-a" to 120L, "node-b" to 88L), latencyMemory)
        assertEquals(mapOf("node-a" to 120L, "node-b" to 88L), restoredDao)
        assertEquals(mapOf("node-a" to false, "node-b" to true), eligibility)
        assertEquals(mapOf("node-b" to true), protected)
    }
}
