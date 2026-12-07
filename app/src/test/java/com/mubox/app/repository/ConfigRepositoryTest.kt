package com.mubox.app.repository

import com.mubox.app.model.Outbound
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("LargeClass")
class ConfigRepositoryTest : ConfigRepositoryTestPart9() {

    private fun vlessNode(tag: String) = Outbound(
        type = "vless",
        tag = tag,
        server = "example.com",
        serverPort = 443,
        uuid = "11111111-2222-3333-4444-555555555555"
    )

    @Test
    fun renamingNodeKeepsFingerprint() {
        val before = vlessNode("old-name")
        val after = vlessNode("new-name")

        assertEquals(
            ConfigRepository.nodeFingerprintId(before),
            ConfigRepository.nodeFingerprintId(after)
        )
    }

    @Test
    fun subscriptionRefreshKeepsFingerprint() {
        // 订阅刷新只改了显示名（甚至换了 detour 引用）：端点没变，仍是同一节点。
        val before = vlessNode("node-2026-12-01")
        val after = vlessNode("node-2026-12-07").copy(detour = "some-other-outbound")

        assertEquals(
            ConfigRepository.nodeFingerprintId(before),
            ConfigRepository.nodeFingerprintId(after)
        )
    }

    @Test
    fun endpointChangeChangesFingerprint() {
        val base = vlessNode("node")
        val differentServer = base.copy(server = "other.example.com")
        val differentUuid = base.copy(uuid = "99999999-8888-7777-6666-555555555555")
        val differentPort = base.copy(serverPort = 8443)

        assertNotEquals(
            ConfigRepository.nodeFingerprintId(base),
            ConfigRepository.nodeFingerprintId(differentServer)
        )
        assertNotEquals(
            ConfigRepository.nodeFingerprintId(base),
            ConfigRepository.nodeFingerprintId(differentUuid)
        )
        assertNotEquals(
            ConfigRepository.nodeFingerprintId(base),
            ConfigRepository.nodeFingerprintId(differentPort)
        )
    }

    @Test
    fun canonicalStringExcludesTagAndIncludesEndpointFields() {
        val canonical = ConfigRepository.buildNodeFingerprintCanonicalString(vlessNode("node-abc"))
        val renamedCanonical = ConfigRepository.buildNodeFingerprintCanonicalString(vlessNode("node-xyz"))

        assertEquals(canonical, renamedCanonical)
        assertTrue(canonical.contains("example.com"))
        assertTrue(canonical.contains("11111111-2222-3333-4444-555555555555"))
        assertTrue(!canonical.contains("node-abc"))
    }

    @Test
    fun fingerprintIsUuidV4Format() {
        val id = ConfigRepository.nodeFingerprintId(
            Outbound(type = "trojan", tag = "trojan-node", server = "trojan.example.com", serverPort = 443, password = "secret")
        )

        assertTrue(id.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")))
    }

    @Test
    fun legacyNodeIdMatchesStoredOldIdFormat() {
        // 迁移的旧侧 key 必须与升级前实际存的 ID 一致：旧 stableNodeId 就是
        // UUID.nameUUIDFromBytes("profileId|tag")。
        val expected = UUID.nameUUIDFromBytes(
            "profile-123|node-abc".toByteArray(Charsets.UTF_8)
        ).toString()

        assertEquals(expected, ConfigRepository.legacyNodeId("profile-123", "node-abc"))
        assertNotEquals(
            expected,
            ConfigRepository.nodeFingerprintId(vlessNode("node-abc"))
        )
    }

    @Test
    fun migrationMapsLegacyIdToFingerprint() {
        val source = File(
            "src/main/java/com/mubox/app/repository/configrepo/ConfigRepositoryNodeIdMigration.kt"
        ).readText()

        assertTrue(source.contains("mapping[ConfigRepository.legacyNodeId(profile.id, node.name)] = node.id"))
    }

    @Test
    fun loadSavedProfilesRunsNodeIdMigration() {
        val source = File(
            "src/main/java/com/mubox/app/repository/configrepo/ConfigRepositoryPart2.kt"
        ).readText()

        assertTrue(source.contains("migrateNodeIdsToFingerprints(profiles)"))
        assertTrue(source.contains("loadActiveProfileNodes(restoredProfileId, migratedNodeId)"))
        assertTrue(!source.contains("loadActiveProfileNodes(restoredProfileId, restoredNodeId)"))
    }
}
