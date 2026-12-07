package com.mubox.app.core

import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 本地系统解析（[LocalResolverImpl]）的前置缓存：TTL / 否定缓存 / 网络切换失效 / 并发去重。
 *
 * 只在内存里：进程退出即丢弃，不写磁盘、不跨重启持久化（Liu 2026-12-07 已明确不要 DNS 持久化）。
 * 与 sing-box 自身的 DNS 缓存（cache.db，由设置 `dnsCacheEnabled` 控制）是两层不同的缓存；
 * 本缓存由同一开关经 [LocalResolverImpl.cacheEnabled] 同步，关时整体旁路。
 *
 * TTL 取值（与 DNS 语义对齐）：
 * - 原始 DNS 报文路径（`exchange`，Q+ 上 sing-box 实际走的路径）：取应答区各记录 TTL 的最小值。
 * - `lookup` 路径：Android `DnsResolver` 的回调不带 TTL，取保守默认值 [DEFAULT_TTL_SECONDS]。
 * - 下限 [MIN_TTL_SECONDS]：TTL 为 0 或极小也至少缓存 30s，避免缓存击穿（stampede）。
 * - 上限 [MAX_TTL_SECONDS]：TTL 再大也只缓存 1h，避免一条旧记录长期滞留。
 * - 否定缓存 [NEGATIVE_CACHE_SECONDS]：解析失败只记 30s，窗口过后正常重试，不长期缓存失败。
 *
 * 网络切换：调用 [invalidateAll] 丢弃全部条目（含正向与否定），并递增代次；
 * 切换前已开始、切换后才完成的解析，其写入会被代次校验拒绝，不会把旧网络的答案存回来。
 */
class LocalDnsCache(
    private val nowMs: () -> Long = { System.currentTimeMillis() }
) {
    companion object {
        /** TTL 下限：TTL=0 或极小也至少缓存这么久，避免反复查系统解析器。 */
        const val MIN_TTL_SECONDS = 30L

        /** TTL 上限：再大的 TTL 也只缓存 1 小时。 */
        const val MAX_TTL_SECONDS = 3600L

        /**
         * 默认 TTL：`lookup` 路径拿不到 TTL、或原始报文无应答记录/解析失败时用。
         * 60s 是保守值：既能挡住短时间内的重复查询，又不会让过期地址滞留太久。
         */
        const val DEFAULT_TTL_SECONDS = 60L

        /** 否定缓存窗口：失败域名只记 30s，过期后正常重试。 */
        const val NEGATIVE_CACHE_SECONDS = 30L

        /** 每类缓存的条目上限：防内存无界增长；满了先清过期条目，仍满则拒绝新写入。 */
        const val MAX_ENTRIES = 512

        /** 等待在途解析的最长等待：超时后调用方自行解析，不无限等。 */
        const val IN_FLIGHT_WAIT_TIMEOUT_MS = 15_000L

        /** TTL 生效值：夹在 [MIN_TTL_SECONDS] 与 [MAX_TTL_SECONDS] 之间。 */
        fun effectiveTtlSeconds(ttlSeconds: Long): Long {
            return ttlSeconds.coerceIn(MIN_TTL_SECONDS, MAX_TTL_SECONDS)
        }

        /** `lookup` 缓存键：区分查询类型（network 尾缀 4/6 对应 A/AAAA），域名不区分大小写。 */
        fun lookupKey(network: String, domain: String): String {
            return "lookup:$network:${domain.lowercase()}"
        }

        /**
         * `exchange` 缓存键：只取 DNS 报文的问题区（QNAME+QTYPE+QCLASS），不取整个报文——
         * 每次查询的报文 ID 是随机的，用整报文做键永远命中不了。
         * 非单问题报文或解析失败返回 null，调用方此时应旁路缓存直接解析。
         */
        fun exchangeKey(message: ByteArray): String? {
            val questionEnd = questionSectionEnd(message) ?: return null
            val question = message.copyOfRange(12, questionEnd)
            return "exchange:" + question.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        /** DNS 报文头部的 RCODE（低 4 位），报文短于 4 字节返回 null。 */
        fun rcodeOf(message: ByteArray): Int? {
            if (message.size < 4) return null
            return message[3].toInt() and 0x0F
        }

        /**
         * 取原始 DNS 报文应答区各记录 TTL 的最小值。
         * 无应答记录或报文损坏返回 null，调用方用 [DEFAULT_TTL_SECONDS]。
         */
        fun minAnswerTtlSeconds(message: ByteArray): Long? {
            val walked = walkAnswerRecords(message) ?: return null
            return walked.ttls.minOrNull()
        }

        /**
         * 返回一份 TTL 扣减后的报文拷贝：应答区各 TTL 减去 [elapsedSeconds]（不低于 0）。
         * 报文损坏时原样返回拷贝，不因此拒绝服务。
         */
        fun withAdjustedTtls(message: ByteArray, elapsedSeconds: Long): ByteArray {
            val copy = message.copyOf()
            val walked = walkAnswerRecords(copy) ?: return copy
            walked.ttlOffsets.forEachIndexed { index, offset ->
                val remaining = (walked.ttls[index] - elapsedSeconds).coerceAtLeast(0L)
                writeU32(copy, offset, remaining)
            }
            return copy
        }

        fun sha256Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }

        private class WalkedAnswers(val ttlOffsets: List<Int>, val ttls: List<Long>)

        private fun u16(bytes: ByteArray, offset: Int): Int {
            return ((bytes[offset].toInt() and 0xFF) shl 8) or
                (bytes[offset + 1].toInt() and 0xFF)
        }

        private fun u32(bytes: ByteArray, offset: Int): Long {
            return ((bytes[offset].toLong() and 0xFF) shl 24) or
                ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
                ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
                (bytes[offset + 3].toLong() and 0xFF)
        }

        private fun writeU32(bytes: ByteArray, offset: Int, value: Long) {
            bytes[offset] = ((value ushr 24) and 0xFF).toByte()
            bytes[offset + 1] = ((value ushr 16) and 0xFF).toByte()
            bytes[offset + 2] = ((value ushr 8) and 0xFF).toByte()
            bytes[offset + 3] = (value and 0xFF).toByte()
        }

        /**
         * 跳过一个域名：普通 label 按长度跳，压缩指针（0xC0 开头）占 2 字节即结束。
         * 越界或保留 label 类型返回 null。
         */
        private fun skipName(message: ByteArray, start: Int): Int? {
            var pos = start
            while (true) {
                if (pos >= message.size) return null
                val len = message[pos].toInt() and 0xFF
                when {
                    len == 0 -> return pos + 1
                    len and 0xC0 == 0xC0 -> {
                        if (pos + 1 >= message.size) return null
                        return pos + 2
                    }
                    len and 0xC0 != 0 -> return null
                    else -> {
                        pos += 1 + len
                        if (pos > message.size) return null
                    }
                }
            }
        }

        /** 返回问题区的结束位置（即第一个应答记录的起始位置），非单问题报文返回 null。 */
        private fun questionSectionEnd(message: ByteArray): Int? {
            if (message.size < 12) return null
            if (u16(message, 4) != 1) return null
            var pos = skipName(message, 12) ?: return null
            if (pos + 4 > message.size) return null
            return pos + 4
        }

        /**
         * 遍历应答区：返回每条记录的 TTL 字段偏移与 TTL 值。
         * 报文截断、越界返回 null。Authority/Additional 区不处理（只缓存应答）。
         */
        private fun walkAnswerRecords(message: ByteArray): WalkedAnswers? {
            if (message.size < 12) return null
            val answerCount = u16(message, 6)
            var pos = questionSectionEnd(message) ?: return null
            val ttlOffsets = ArrayList<Int>(answerCount)
            val ttls = ArrayList<Long>(answerCount)
            repeat(answerCount) {
                pos = skipName(message, pos) ?: return null
                if (pos + 10 > message.size) return null
                val ttl = u32(message, pos + 4)
                val rdLength = u16(message, pos + 8)
                ttlOffsets.add(pos + 4)
                ttls.add(ttl)
                pos += 10 + rdLength
                if (pos > message.size) return null
            }
            return WalkedAnswers(ttlOffsets, ttls)
        }
    }

    private class PositiveEntry(
        val payload: ByteArray,
        val storedAtMs: Long,
        val expiresAtMs: Long,
        val generation: Long
    )

    private class NegativeEntry(
        val rcode: Int,
        val expiresAtMs: Long,
        val generation: Long
    )

    /**
     * 在途解析的凭证：只有持票的调用方是该 key 的解析者（leader），
     * 其它并发调用方等待后重新查缓存。代次用于拒绝网络切换后才完成的旧解析写入。
     */
    class ResolutionTicket internal constructor(
        val key: String,
        internal val generation: Long,
        internal val latch: CountDownLatch
    )

    private val lookupAnswers = ConcurrentHashMap<String, PositiveEntry>()
    private val rawResponses = ConcurrentHashMap<String, PositiveEntry>()
    private val negativeEntries = ConcurrentHashMap<String, NegativeEntry>()
    private val inFlight = ConcurrentHashMap<String, CountDownLatch>()
    private val generation = AtomicLong(0L)

    /** TTL 内未过期的 `lookup` 答案（地址串，`\n` 分隔），过期/无记录返回 null。 */
    fun lookupAnswer(key: String): String? {
        val entry = lookupAnswers[key] ?: return null
        if (isExpired(entry)) {
            lookupAnswers.remove(key, entry)
            return null
        }
        if (entry.generation != generation.get()) return null
        return entry.payload.decodeToString()
    }

    fun putLookupAnswer(
        key: String,
        answer: String,
        ttlSeconds: Long = DEFAULT_TTL_SECONDS,
        ticket: ResolutionTicket? = null
    ): Boolean {
        if (ticket != null && !isCurrentTicket(ticket, key)) return false
        val now = nowMs()
        val entry = PositiveEntry(
            payload = answer.toByteArray(),
            storedAtMs = now,
            expiresAtMs = now + effectiveTtlSeconds(ttlSeconds) * 1000L,
            generation = generation.get()
        )
        return store(lookupAnswers, key, entry)
    }

    /**
     * TTL 内未过期的原始 DNS 应答：把报文 ID 改写为本次查询的 ID，
     * 并把应答区 TTL 扣掉已流逝的秒数后返回；过期/无记录返回 null。
     */
    fun rawResponse(key: String, queryMessage: ByteArray): ByteArray? {
        val entry = rawResponses[key] ?: return null
        if (isExpired(entry)) {
            rawResponses.remove(key, entry)
            return null
        }
        if (entry.generation != generation.get()) return null
        if (queryMessage.size < 2) return null
        val served = withAdjustedTtls(entry.payload, (nowMs() - entry.storedAtMs) / 1000L)
        served[0] = queryMessage[0]
        served[1] = queryMessage[1]
        return served
    }

    fun putRawResponse(
        key: String,
        message: ByteArray,
        ticket: ResolutionTicket? = null
    ): Boolean {
        if (ticket != null && !isCurrentTicket(ticket, key)) return false
        val now = nowMs()
        val ttlSeconds = minAnswerTtlSeconds(message) ?: DEFAULT_TTL_SECONDS
        val entry = PositiveEntry(
            payload = message.copyOf(),
            storedAtMs = now,
            expiresAtMs = now + effectiveTtlSeconds(ttlSeconds) * 1000L,
            generation = generation.get()
        )
        return store(rawResponses, key, entry)
    }

    /** 否定缓存窗口内失败的 rcode，过期/无记录返回 null。 */
    fun negativeRcode(key: String): Int? {
        val entry = negativeEntries[key] ?: return null
        if (nowMs() >= entry.expiresAtMs) {
            negativeEntries.remove(key, entry)
            return null
        }
        if (entry.generation != generation.get()) return null
        return entry.rcode
    }

    fun putNegative(key: String, rcode: Int, ticket: ResolutionTicket? = null): Boolean {
        if (ticket != null && !isCurrentTicket(ticket, key)) return false
        val now = nowMs()
        val entry = NegativeEntry(
            rcode = rcode,
            expiresAtMs = now + NEGATIVE_CACHE_SECONDS * 1000L,
            generation = generation.get()
        )
        return store(negativeEntries, key, entry)
    }

    /**
     * 抢占该 key 的解析权：成功返回凭证（调用方成为 leader），
     * 已有在途解析返回 null（调用方应等待后重新查缓存）。
     */
    fun tryBecomeLeader(key: String): ResolutionTicket? {
        val latch = CountDownLatch(1)
        val existing = inFlight.putIfAbsent(key, latch)
        if (existing != null) return null
        return ResolutionTicket(key, generation.get(), latch)
    }

    /**
     * 等待在途解析完成：true 表示已结束（或已无在途解析，可重新查缓存），
     * false 表示等待超时，调用方应自行解析，不无限等。
     */
    fun awaitLeader(key: String, timeoutMs: Long = IN_FLIGHT_WAIT_TIMEOUT_MS): Boolean {
        val latch = inFlight[key] ?: return true
        return latch.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /** leader 完成解析后释放等待者；无论解析成败都要调用。 */
    fun complete(ticket: ResolutionTicket) {
        inFlight.remove(ticket.key, ticket.latch)
        ticket.latch.countDown()
    }

    /** 网络切换：丢弃全部缓存条目并递增代次，旧网络的在途解析写入随即失效。 */
    fun invalidateAll() {
        generation.incrementAndGet()
        lookupAnswers.clear()
        rawResponses.clear()
        negativeEntries.clear()
    }

    fun entryCount(): Int {
        return lookupAnswers.size + rawResponses.size + negativeEntries.size
    }

    private fun isExpired(entry: PositiveEntry): Boolean {
        return nowMs() >= entry.expiresAtMs
    }

    private fun isCurrentTicket(ticket: ResolutionTicket, key: String): Boolean {
        return ticket.key == key && ticket.generation == generation.get()
    }

    private fun <T> store(map: ConcurrentHashMap<String, T>, key: String, entry: T): Boolean {
        if (map.size >= MAX_ENTRIES) {
            evictExpired(map)
            if (map.size >= MAX_ENTRIES) return false
        }
        map[key] = entry
        return true
    }

    private fun <T> evictExpired(map: ConcurrentHashMap<String, T>) {
        val now = nowMs()
        for ((key, value) in map) {
            val expired = when (value) {
                is PositiveEntry -> now >= value.expiresAtMs
                is NegativeEntry -> now >= value.expiresAtMs
                else -> false
            }
            if (expired) map.remove(key, value)
        }
    }
}
