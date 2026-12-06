package com.mubox.app.repository

import com.mubox.app.model.Endpoint
import com.mubox.app.model.NodeUi
import com.mubox.app.model.ObfsConfig
import com.mubox.app.model.Outbound
import com.mubox.app.model.RealityConfig
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.TransportConfig
import com.mubox.app.model.UtlsConfig
import com.mubox.app.model.WireGuardPeer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StableNodeIdTest {

    private fun vlessOutbound(tag: String = "UK-1") = Outbound(
        type = "vless",
        tag = tag,
        server = "86.53.180.55",
        serverPort = 35566,
        uuid = "11111111-2222-3333-4444-555555555555",
        flow = "xtls-rprx-vision",
        tls = TlsConfig(
            serverName = "www.microsoft.com",
            reality = RealityConfig(publicKey = "pubkey", shortId = "ab12")
        )
    )

    private fun wireGuardPeer(
        server: String = "10.0.0.1",
        publicKey: String = "peer-pub-key"
    ) = WireGuardPeer(
        server = server,
        serverPort = 51820,
        publicKey = publicKey,
        preSharedKey = "psk",
        allowedIps = listOf("0.0.0.0/0", "::/0")
    )

    @Test
    fun pureRenameKeepsId() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound("UK-1"))
        val id2 = ConfigRepository.stableNodeId("profile-1", vlessOutbound("UK-1-renamed"))
        assertEquals(id1, id2)
    }

    @Test
    fun serverChangeChangesId() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(server = "86.53.180.56")
        )
        assertNotEquals(id1, id2)
    }

    @Test
    fun uuidChangeChangesId() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(uuid = "99999999-8888-7777-6666-555555555555")
        )
        assertNotEquals(id1, id2)
    }

    @Test
    fun typeCaseInsensitive() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId("profile-1", vlessOutbound().copy(type = "VLESS"))
        assertEquals(id1, id2)
    }

    @Test
    fun domainServerCaseInsensitive() {
        val id1 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(server = "Example.COM")
        )
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(server = "example.com")
        )
        assertEquals(id1, id2)
    }

    @Test
    fun ipLiteralCasePreserved() {
        // IP 字面量按原样进指纹：大小写不同视为不同服务器。
        val id1 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(server = "2001:DB8::1")
        )
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(server = "2001:db8::1")
        )
        assertNotEquals(id1, id2)
    }

    @Test
    fun nullEqualsBlank() {
        val base = vlessOutbound()
        val idNull = ConfigRepository.stableNodeId("profile-1", base.copy(uuid = null))
        val idEmpty = ConfigRepository.stableNodeId("profile-1", base.copy(uuid = ""))
        val idBlank = ConfigRepository.stableNodeId("profile-1", base.copy(uuid = "   "))
        assertEquals(idNull, idEmpty)
        assertEquals(idNull, idBlank)
    }

    @Test
    fun transportHeaderOrderInsensitive() {
        val headersA = mapOf("Host" to "example.com", "User-Agent" to "sing-box")
        val headersB = mapOf("User-Agent" to "sing-box", "Host" to "example.com")
        val id1 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(transport = TransportConfig(type = "ws", path = "/ws", headers = headersA))
        )
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(transport = TransportConfig(type = "ws", path = "/ws", headers = headersB))
        )
        assertEquals(id1, id2)
        val id3 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(
                transport = TransportConfig(
                    type = "ws",
                    path = "/ws",
                    headers = mapOf("Host" to "other.com", "User-Agent" to "sing-box")
                )
            )
        )
        assertNotEquals(id1, id3)
    }

    @Test
    fun peerOrderInsensitive() {
        val peerA = wireGuardPeer(server = "10.0.0.1", publicKey = "key-a")
        val peerB = wireGuardPeer(server = "10.0.0.2", publicKey = "key-b")
        val id1 = ConfigRepository.stableNodeId(
            "profile-1",
            Outbound(type = "wireguard", tag = "wg", privateKey = listOf("priv"), peers = listOf(peerA, peerB))
        )
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            Outbound(type = "wireguard", tag = "wg", privateKey = listOf("priv"), peers = listOf(peerB, peerA))
        )
        assertEquals(id1, id2)
    }

    @Test
    fun endpointMatchesConvertedOutbound() {
        // 运行时映射（endpoint 分支）与节点列表（outbound 分支）对同一 WireGuard 节点
        // 必须算出同一个 ID，否则计费保护/延迟查找会 miss。
        val endpoint = Endpoint(
            type = "wireguard",
            tag = "wg-1",
            privateKey = "priv-key",
            peers = listOf(wireGuardPeer())
        )
        val converted = ConfigRepository.convertWireGuardEndpointToOutbound(endpoint)!!
        val endpointId = ConfigRepository.stableNodeId("profile-1", endpoint)
        val outboundId = ConfigRepository.stableNodeId("profile-1", converted)
        assertEquals(outboundId, endpointId)
    }

    @Test
    fun hysteria2CredentialFieldsMatter() {
        val base = Outbound(
            type = "hysteria2",
            tag = "hy2",
            server = "1.2.3.4",
            serverPort = 443,
            password = "pass",
            obfs = ObfsConfig(type = "salamander", password = "obfs-pass")
        )
        val id1 = ConfigRepository.stableNodeId("profile-1", base)
        assertNotEquals(id1, ConfigRepository.stableNodeId("profile-1", base.copy(password = "other")))
        assertNotEquals(id1, ConfigRepository.stableNodeId("profile-1", base.copy(authStr = "auth")))
        assertNotEquals(
            id1,
            ConfigRepository.stableNodeId(
                "profile-1",
                base.copy(obfs = ObfsConfig(type = "salamander", password = "other-obfs"))
            )
        )
    }

    @Test
    fun excludedFieldsDoNotMatter() {
        // mtu / detour 是运行期字段，不参与身份。
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(mtu = 1400, detour = "front")
        )
        assertEquals(id1, id2)
    }

    @Test
    fun differentProfilesDifferentIds() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId("profile-2", vlessOutbound())
        assertNotEquals(id1, id2)
    }

    @Test
    fun fingerprintCacheEfficiency() {
        val outbound = vlessOutbound()
        val start = System.nanoTime()
        repeat(1000) {
            ConfigRepository.stableNodeId("profile-cache", outbound)
        }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("1000 fingerprint ID lookups took ${elapsedMs}ms", elapsedMs < 500)
    }

    @Test
    fun deduplicateNodeIdsKeepsFirst() {
        val first = NodeUi(
            id = "id-same",
            name = "Node-A",
            protocol = "vless",
            group = "g",
            sourceProfileId = "profile-1"
        )
        val second = first.copy(name = "Node-A-copy")
        val other = first.copy(id = "id-other", name = "Node-B")
        val result = ConfigRepository.deduplicateNodeIds("profile-1", listOf(first, second, other))
        assertEquals(listOf(first, other), result)
    }

    @Test
    fun utlsFingerprintChangeChangesId() {
        val id1 = ConfigRepository.stableNodeId("profile-1", vlessOutbound())
        val id2 = ConfigRepository.stableNodeId(
            "profile-1",
            vlessOutbound().copy(
                tls = TlsConfig(
                    serverName = "www.microsoft.com",
                    utls = UtlsConfig(fingerprint = "chrome"),
                    reality = RealityConfig(publicKey = "pubkey", shortId = "ab12")
                )
            )
        )
        assertNotEquals(id1, id2)
    }
}
