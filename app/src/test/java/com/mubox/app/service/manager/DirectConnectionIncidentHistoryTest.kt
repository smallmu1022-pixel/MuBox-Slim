package com.mubox.app.service.manager

import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DirectConnectionIncidentHistoryTest {
    @Test
    fun `route rule semantic keeps unknown instead of guessing`() {
        assertEquals("user_app_rule", ConnectionTrafficEventReader.classifyRouteRuleSemantic("package_name=x"))
        assertEquals("user_rule_set", ConnectionTrafficEventReader.classifyRouteRuleSemantic("rule_set=ads"))
        assertEquals("unknown", ConnectionTrafficEventReader.classifyRouteRuleSemantic("mystery=value"))
        assertEquals("unknown", ConnectionTrafficEventReader.classifyRouteRuleSemantic(null))
    }

    @Test
    fun `direct incidents are recorded once without plaintext targets`() {
        val directory = Files.createTempDirectory("direct-incidents").toFile()
        val file = directory.resolve("incidents.jsonl")
        try {
            val history = DirectConnectionIncidentHistory(file, maxSnapshots = 4)
            val event = ConnectionTrafficEventData(
                type = ConnectionTrafficAttributor.EVENT_NEW,
                id = "connection-1",
                outbound = "direct",
                routeRule = "package_name=com.browser",
                destination = "203.0.113.1:443",
                domain = "example.test",
                routeRuleSemantic = "user_app_rule",
                attributionStatus = "attributed"
            )
            assertEquals(1, history.recordNew(listOf(event)).size)
            assertEquals(0, history.recordNew(listOf(event)).size)
            val stored = history.read().single()
            assertEquals("user_app_rule", stored.routeRuleSemantic)
            assertNotEquals(event.destination, stored.destinationHash)
            assertNotEquals(event.domain, stored.domainHash)
            assertNull(stored.packageNames.firstOrNull())
            val raw = file.readText()
            assert(!raw.contains("203.0.113.1"))
            assert(!raw.contains("example.test"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `seen connection ids are capped so the set cannot grow without bound`() {
        val directory = Files.createTempDirectory("direct-incidents-cap").toFile()
        val file = directory.resolve("incidents.jsonl")
        try {
            val history = DirectConnectionIncidentHistory(file)
            val events = (1..5000).map { index ->
                ConnectionTrafficEventData(
                    type = ConnectionTrafficAttributor.EVENT_NEW,
                    id = "connection-$index",
                    outbound = "direct"
                )
            }
            assertEquals(5000, history.recordNew(events).size)
            // 5000 > 4096：下一次 recordNew 先 clear，之前记过的 id 会被再次记录。
            val firstAgain = ConnectionTrafficEventData(
                type = ConnectionTrafficAttributor.EVENT_NEW,
                id = "connection-1",
                outbound = "direct"
            )
            assertEquals(1, history.recordNew(listOf(firstAgain)).size)
            // clear 之后 recordNew 仍正常工作。
            val fresh = ConnectionTrafficEventData(
                type = ConnectionTrafficAttributor.EVENT_NEW,
                id = "connection-5001",
                outbound = "direct"
            )
            assertEquals(1, history.recordNew(listOf(fresh)).size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `seen connection ids are still deduped at exactly the cap`() {
        val directory = Files.createTempDirectory("direct-incidents-cap-boundary").toFile()
        val file = directory.resolve("incidents.jsonl")
        try {
            val history = DirectConnectionIncidentHistory(file)
            val events = (1..4096).map { index ->
                ConnectionTrafficEventData(
                    type = ConnectionTrafficAttributor.EVENT_NEW,
                    id = "connection-$index",
                    outbound = "direct"
                )
            }
            assertEquals(4096, history.recordNew(events).size)
            val firstAgain = ConnectionTrafficEventData(
                type = ConnectionTrafficAttributor.EVENT_NEW,
                id = "connection-1",
                outbound = "direct"
            )
            assertEquals(0, history.recordNew(listOf(firstAgain)).size)
            val oneMore = ConnectionTrafficEventData(
                type = ConnectionTrafficAttributor.EVENT_NEW,
                id = "connection-4097",
                outbound = "direct"
            )
            assertEquals(1, history.recordNew(listOf(oneMore)).size)
            assertEquals(1, history.recordNew(listOf(firstAgain)).size)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun `non direct events are ignored`() {
        val directory = Files.createTempDirectory("direct-incidents-ignore").toFile()
        try {
            val history = DirectConnectionIncidentHistory(directory.resolve("incidents.jsonl"))
            assertEquals(
                0,
                history.recordNew(
                    listOf(
                        ConnectionTrafficEventData(
                            type = ConnectionTrafficAttributor.EVENT_NEW,
                            id = "connection-2",
                            outbound = "proxy"
                        )
                    )
                ).size
            )
        } finally {
            directory.deleteRecursively()
        }
    }
}
