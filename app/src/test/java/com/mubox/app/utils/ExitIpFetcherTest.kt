package com.mubox.app.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ExitIpFetcherTest {

    @Test
    fun retryDelaysAreShortLadder() {
        assertEquals(listOf(800L, 2_000L), ExitIpFetcher.retryDelaysMs())
    }

    @Test
    fun attemptTimeoutsEscalateForChainProxy() {
        val attempts = ExitIpFetcher.attemptTimeouts()
        // 尝试数 = 重试间隔数 + 1，调用方按 index+1 取下一档不会越界。
        assertEquals(ExitIpFetcher.retryDelaysMs().size + 1, attempts.size)
        // 第 1 次保持旧的快失败预算，单跳热身好时不拖慢判定。
        assertEquals(
            ExitIpFetcher.AttemptTimeouts(4, 4, 4, 6),
            attempts[0]
        )
        // 链式两跳 + 核心 DNS exchange 10 秒：后两次 call 超时必须
        // 超过 10 秒，否则每次尝试都在 DNS 返回前被自己掐死。
        assertTrue(attempts[1].callSeconds > 10)
        // CONNECT/TLS 等待由 readTimeout 封顶，后两档 read 也必须
        // 超过核心 10 秒 DNS exchange，否则 call 预算用不上。
        assertTrue(attempts[1].readSeconds > 10)
        assertTrue(attempts[2].readSeconds > attempts[1].readSeconds)
        assertTrue(attempts[2].callSeconds > attempts[1].callSeconds)
        // 每一档内部 connect/read/write 不超过 call 总预算，且逐档递增。
        attempts.forEach { attempt ->
            assertTrue(attempt.connectSeconds <= attempt.callSeconds)
            assertTrue(attempt.readSeconds <= attempt.callSeconds)
            assertTrue(attempt.writeSeconds <= attempt.callSeconds)
        }
        assertTrue(attempts[1].connectSeconds > attempts[0].connectSeconds)
        assertTrue(attempts[2].connectSeconds > attempts[1].connectSeconds)
    }

    @Test
    fun maskExitIpKeepsFirstTwoOctets() {
        assertEquals("86.53.***.**", ExitIpFetcher.maskExitIp("86.53.180.55"))
    }
}
