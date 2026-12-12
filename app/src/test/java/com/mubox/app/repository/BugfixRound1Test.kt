package com.mubox.app.repository

import com.google.gson.Gson
import com.mubox.app.ipc.DataPlaneReadinessSnapshot
import com.mubox.app.ipc.DataPlaneStatus
import com.mubox.app.utils.dns.DnsResolveStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BugfixRound1Test {

    @Test
    fun `backup profile id rejects path traversal`() {
        assertTrue(DataExportRepository.isSafeProfileId("abc-123_DEF.1"))
        assertFalse(DataExportRepository.isSafeProfileId("../running_config"))
        assertFalse(DataExportRepository.isSafeProfileId("a/b"))
        assertFalse(DataExportRepository.isSafeProfileId("a\\b"))
        assertFalse(DataExportRepository.isSafeProfileId(""))
        assertFalse(DataExportRepository.isSafeProfileId(".."))
    }

    @Test
    fun `readiness snapshot keeps stable json field names`() {
        val gson = Gson()
        val json = gson.toJson(
            DataPlaneReadinessSnapshot(status = DataPlaneStatus.READY, routingScope = "vpn")
        )
        assertTrue(json.contains("\"status\":\"READY\""))
        assertTrue(json.contains("\"routingScope\":\"vpn\""))
        val restored = gson.fromJson(json, DataPlaneReadinessSnapshot::class.java).normalized()
        assertEquals(DataPlaneStatus.READY, restored.status)
        assertEquals("vpn", restored.routingScope)
    }

    @Test
    fun `readiness normalized repairs gson null fields`() {
        val restored = Gson().fromJson(
            """{"status":null,"routingScope":null}""",
            DataPlaneReadinessSnapshot::class.java
        ).normalized()
        assertEquals(DataPlaneStatus.STOPPED, restored.status)
        assertEquals("unknown", restored.routingScope)
    }

    @Test
    fun `resolved entry keeps stable json field names`() {
        val gson = Gson()
        val json = gson.toJson(
            DnsResolveStore.ResolvedEntry(ip = "1.2.3.4", resolvedAt = 42L, ttlSeconds = 60)
        )
        assertTrue(json.contains("\"resolvedAt\":42"))
        val restored = gson.fromJson(json, DnsResolveStore.ResolvedEntry::class.java)
        assertEquals("1.2.3.4", restored.ip)
        assertEquals(42L, restored.resolvedAt)
    }
}
