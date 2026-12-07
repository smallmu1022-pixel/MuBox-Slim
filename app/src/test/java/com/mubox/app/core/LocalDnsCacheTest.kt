package com.mubox.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * item 5/6：DNS TTL / 否定缓存 / 网络切换失效 / 并发去重（[LocalDnsCache]）的模拟断言。
 * 纯 JVM 测试：用可注入的假时钟控制时间，不依赖 Android API 与真网络。
 */
class LocalDnsCacheTest {

    private class FakeClock(var nowMs: Long = 0L) {
        fun now(): Long = nowMs
    }

    private fun cache(clock: FakeClock) = LocalDnsCache(nowMs = clock::now)

    @Test
    fun ttlFloorKeepsZeroTtlFromStampeding() {
        assertEquals(LocalDnsCache.MIN_TTL_SECONDS, LocalDnsCache.effectiveTtlSeconds(0))
        assertEquals(LocalDnsCache.MIN_TTL_SECONDS, LocalDnsCache.effectiveTtlSeconds(-5))
        assertEquals(LocalDnsCache.MIN_TTL_SECONDS, LocalDnsCache.effectiveTtlSeconds(5))
    }

    @Test
    fun ttlCapLimitsHugeTtl() {
        assertEquals(LocalDnsCache.MAX_TTL_SECONDS, LocalDnsCache.effectiveTtlSeconds(86_400))
        assertEquals(300L, LocalDnsCache.effectiveTtlSeconds(300))
    }

    @Test
    fun lookupAnswerServedWithinTtlAndResolvedAgainAfterExpiry() {
        val clock = FakeClock(1_000L)
        val c = cache(clock)
        val key = LocalDnsCache.lookupKey("udp4", "Example.COM")
        assertTrue(c.putLookupAnswer(key, "1.2.3.4", 60))
        assertEquals("1.2.3.4", c.lookupAnswer(key))
        clock.nowMs += 59_000
        assertEquals("1.2.3.4", c.lookupAnswer(key))
        clock.nowMs += 2_000
        assertNull(c.lookupAnswer(key))
    }

    @Test
    fun lookupKeyIsCaseInsensitive() {
        assertEquals(
            LocalDnsCache.lookupKey("udp4", "example.com"),
            LocalDnsCache.lookupKey("udp4", "EXAMPLE.COM")
        )
    }

    @Test
    fun negativeCacheHoldsBrieflyThenRetries() {
        val clock = FakeClock(0L)
        val c = cache(clock)
        val key = LocalDnsCache.lookupKey("udp4", "missing.example")
        assertTrue(c.putNegative(key, 3))
        assertEquals(3, c.negativeRcode(key))
        clock.nowMs += 29_000
        assertEquals(3, c.negativeRcode(key))
        clock.nowMs += 2_000
        assertNull(c.negativeRcode(key))
    }

    @Test
    fun networkSwitchInvalidatesOldNetworkEntries() {
        val clock = FakeClock(0L)
        val c = cache(clock)
        val lookupKey = LocalDnsCache.lookupKey("udp4", "example.com")
        assertTrue(c.putLookupAnswer(lookupKey, "1.2.3.4", 300))
        assertTrue(c.putNegative(LocalDnsCache.lookupKey("udp4", "bad.example"), 3))
        c.invalidateAll()
        assertNull(c.lookupAnswer(lookupKey))
        assertNull(c.negativeRcode(LocalDnsCache.lookupKey("udp4", "bad.example")))
        assertEquals(0, c.entryCount())
    }

    @Test
    fun staleGenerationPutIsDroppedAfterInvalidation() {
        val clock = FakeClock(0L)
        val c = cache(clock)
        val key = LocalDnsCache.lookupKey("udp4", "example.com")
        val ticket = c.tryBecomeLeader(key)
        assertNotNull(ticket)
        // 切换发生在解析途中：旧网络的答案不许再写回缓存。
        c.invalidateAll()
        assertEquals(false, c.putLookupAnswer(key, "1.2.3.4", 300, requireNotNull(ticket)))
        assertNull(c.lookupAnswer(key))
        c.complete(requireNotNull(ticket))
    }

    @Test
    fun concurrentDuplicateLookupsIssueSingleResolution() {
        val c = LocalDnsCache()
        val key = LocalDnsCache.lookupKey("udp4", "example.com")
        val runs = AtomicInteger(0)
        val threads = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val pool = Executors.newFixedThreadPool(threads)
        repeat(threads) {
            pool.execute {
                try {
                    start.await()
                    while (true) {
                        if (c.lookupAnswer(key) != null) return@execute
                        val ticket = c.tryBecomeLeader(key)
                        if (ticket == null) {
                            if (!c.awaitLeader(key)) return@execute
                            continue
                        }
                        try {
                            Thread.sleep(50)
                            runs.incrementAndGet()
                            c.putLookupAnswer(key, "1.2.3.4", 300, ticket)
                        } finally {
                            c.complete(ticket)
                        }
                        return@execute
                    }
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))
        pool.shutdown()
        assertEquals(1, runs.get())
        assertEquals("1.2.3.4", c.lookupAnswer(key))
    }

    @Test
    fun rawResponseUsesMinAnswerTtl() {
        assertEquals(300L, LocalDnsCache.minAnswerTtlSeconds(dnsResponse(ttlSeconds = 300)))
        assertNull(LocalDnsCache.minAnswerTtlSeconds(dnsResponse(ttlSeconds = 300, answerCount = 0)))
        assertNull(LocalDnsCache.minAnswerTtlSeconds(byteArrayOf(0x12, 0x34)))
    }

    @Test
    fun rawResponseRcodeIsReadFromHeader() {
        assertEquals(0, LocalDnsCache.rcodeOf(dnsResponse(ttlSeconds = 300)))
        assertEquals(3, LocalDnsCache.rcodeOf(dnsResponse(ttlSeconds = 300, rcode = 3, answerCount = 0)))
        assertNull(LocalDnsCache.rcodeOf(byteArrayOf(0x12)))
    }

    @Test
    fun exchangeKeyIgnoresTransactionId() {
        val first = LocalDnsCache.exchangeKey(dnsResponse(ttlSeconds = 300, id = 0x1234))
        val second = LocalDnsCache.exchangeKey(dnsResponse(ttlSeconds = 300, id = 0x5678))
        assertNotNull(first)
        assertEquals(first, second)
    }

    @Test
    fun rawResponseServedWithRewrittenIdAndDecrementedTtl() {
        val clock = FakeClock(0L)
        val c = cache(clock)
        val firstQuery = dnsResponse(ttlSeconds = 300, id = 0x1234)
        val key = requireNotNull(LocalDnsCache.exchangeKey(firstQuery))
        assertTrue(c.putRawResponse(key, firstQuery))
        // 60 秒后用新 ID 查询：应答 ID 改写为新查询的 ID，TTL 从 300 扣到 240。
        clock.nowMs += 60_000
        val secondQuery = dnsResponse(ttlSeconds = 300, id = 0x5678)
        val served = c.rawResponse(key, secondQuery)
        assertNotNull(served)
        val bytes = requireNotNull(served)
        assertEquals(0x56, bytes[0].toInt() and 0xFF)
        assertEquals(0x78, bytes[1].toInt() and 0xFF)
        assertEquals(240L, readU32(bytes, ANSWER_TTL_OFFSET))
        // TTL 到期后不再服务缓存。
        clock.nowMs += 241_000
        assertNull(c.rawResponse(key, secondQuery))
    }

    @Test
    fun rawResponseWithoutAnswersUsesDefaultTtl() {
        val clock = FakeClock(0L)
        val c = cache(clock)
        val query = dnsResponse(ttlSeconds = 300, answerCount = 0)
        val key = requireNotNull(LocalDnsCache.exchangeKey(query))
        assertTrue(c.putRawResponse(key, query))
        clock.nowMs += 59_000
        assertNotNull(c.rawResponse(key, query))
        clock.nowMs += 2_000
        assertNull(c.rawResponse(key, query))
    }

    /**
     * 应答区 TTL 字段在合成报文中的偏移：
     * 头 12 + 问题区（1+7 + 1+3 + 1 + 4 = 17）+ 应答名指针 2 + 类型/类别 4 = 35。
     */
    private companion object {
        const val ANSWER_TTL_OFFSET = 35
    }

    private fun readU32(bytes: ByteArray, offset: Int): Long {
        return ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)
    }

    /**
     * 合成 DNS 应答报文：example.com 的 A 记录，RDATA 1.2.3.4，
     * 应答名用指向偏移 12 的压缩指针。
     */
    private fun dnsResponse(
        ttlSeconds: Long,
        id: Int = 0x1234,
        rcode: Int = 0,
        answerCount: Int = 1
    ): ByteArray {
        val out = mutableListOf<Byte>()
        fun u16(value: Int) {
            out += ((value ushr 8) and 0xFF).toByte()
            out += (value and 0xFF).toByte()
        }
        fun u32(value: Long) {
            out += ((value ushr 24) and 0xFF).toByte()
            out += ((value ushr 16) and 0xFF).toByte()
            out += ((value ushr 8) and 0xFF).toByte()
            out += (value and 0xFF).toByte()
        }
        u16(id)
        u16(0x8000 or rcode)
        u16(1)
        u16(answerCount)
        u16(0)
        u16(0)
        out += 7.toByte()
        "example".forEach { out += it.code.toByte() }
        out += 3.toByte()
        "com".forEach { out += it.code.toByte() }
        out += 0.toByte()
        u16(1)
        u16(1)
        repeat(answerCount) {
            out += 0xC0.toByte()
            out += 12.toByte()
            u16(1)
            u16(1)
            u32(ttlSeconds)
            u16(4)
            out += 1.toByte()
            out += 2.toByte()
            out += 3.toByte()
            out += 4.toByte()
        }
        return out.toByteArray()
    }
}
