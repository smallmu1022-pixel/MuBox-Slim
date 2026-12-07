package com.mubox.app.core

import com.mubox.app.model.LatencyTestMethod
import com.mubox.app.model.Outbound
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.TransportConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * P2 (QUIC handshake timing) tests.
 *
 * The crypto and packet framing are validated byte-for-byte against the
 * RFC 9001 Appendix A (QUIC v1) and RFC 9369 Appendix A (QUIC v2) test
 * vectors, so the probe's Initial is one a real QUIC server accepts. The
 * fake UDP server below is a strict QUIC peer: it removes header
 * protection, decrypts the Initial with the client keys, and verifies
 * the ClientHello before answering — so a passing round-trip test proves
 * the whole send path, not just that some bytes left the socket.
 */
class QuicHandshakeProbeTest {

        private const val RFC_CRYPTO_FRAME_HEX =
        "060040f1010000ed0303ebf8fa56f12939b9584a3896472ec40bb863cfd3e868" +
        "04fe3a47f06a2b69484c00000413011302010000c000000010000e00000b6578" +
        "616d706c652e636f6dff01000100000a00080006001d00170018001000070005" +
        "04616c706e000500050100000000003300260024001d00209370b2c9caa47fba" +
        "baf4559fedba753de171fa71f50f1ce15d43e994ec74d748002b000302030400" +
        "0d0010000e0403050306030203080408050806002d00020101001c0002400100" +
        "3900320408ffffffffffffffff05048000ffff07048000ffff08011001048000" +
        "75300901100f088394c8f03e51570806048000ffff"

        private const val RFC_V1_CLIENT_INITIAL_HEX =
        "c000000001088394c8f03e5157080000449e7b9aec34d1b1c98dd7689fb8ec11" +
        "d242b123dc9bd8bab936b47d92ec356c0bab7df5976d27cd449f63300099f399" +
        "1c260ec4c60d17b31f8429157bb35a1282a643a8d2262cad67500cadb8e7378c" +
        "8eb7539ec4d4905fed1bee1fc8aafba17c750e2c7ace01e6005f80fcb7df6212" +
        "30c83711b39343fa028cea7f7fb5ff89eac2308249a02252155e2347b63d58c5" +
        "457afd84d05dfffdb20392844ae812154682e9cf012f9021a6f0be17ddd0c208" +
        "4dce25ff9b06cde535d0f920a2db1bf362c23e596d11a4f5a6cf3948838a3aec" +
        "4e15daf8500a6ef69ec4e3feb6b1d98e610ac8b7ec3faf6ad760b7bad1db4ba3" +
        "485e8a94dc250ae3fdb41ed15fb6a8e5eba0fc3dd60bc8e30c5c4287e53805db" +
        "059ae0648db2f64264ed5e39be2e20d82df566da8dd5998ccabdae053060ae6c" +
        "7b4378e846d29f37ed7b4ea9ec5d82e7961b7f25a9323851f681d582363aa5f8" +
        "9937f5a67258bf63ad6f1a0b1d96dbd4faddfcefc5266ba6611722395c906556" +
        "be52afe3f565636ad1b17d508b73d8743eeb524be22b3dcbc2c7468d54119c74" +
        "68449a13d8e3b95811a198f3491de3e7fe942b330407abf82a4ed7c1b311663a" +
        "c69890f4157015853d91e923037c227a33cdd5ec281ca3f79c44546b9d90ca00" +
        "f064c99e3dd97911d39fe9c5d0b23a229a234cb36186c4819e8b9c5927726632" +
        "291d6a418211cc2962e20fe47feb3edf330f2c603a9d48c0fcb5699dbfe58964" +
        "25c5bac4aee82e57a85aaf4e2513e4f05796b07ba2ee47d80506f8d2c25e50fd" +
        "14de71e6c418559302f939b0e1abd576f279c4b2e0feb85c1f28ff18f58891ff" +
        "ef132eef2fa09346aee33c28eb130ff28f5b766953334113211996d20011a198" +
        "e3fc433f9f2541010ae17c1bf202580f6047472fb36857fe843b19f5984009dd" +
        "c324044e847a4f4a0ab34f719595de37252d6235365e9b84392b061085349d73" +
        "203a4a13e96f5432ec0fd4a1ee65accdd5e3904df54c1da510b0ff20dcc0c77f" +
        "cb2c0e0eb605cb0504db87632cf3d8b4dae6e705769d1de354270123cb11450e" +
        "fc60ac47683d7b8d0f811365565fd98c4c8eb936bcab8d069fc33bd801b03ade" +
        "a2e1fbc5aa463d08ca19896d2bf59a071b851e6c239052172f296bfb5e724047" +
        "90a2181014f3b94a4e97d117b438130368cc39dbb2d198065ae3986547926cd2" +
        "162f40a29f0c3c8745c0f50fba3852e566d44575c29d39a03f0cda721984b6f4" +
        "40591f355e12d439ff150aab7613499dbd49adabc8676eef023b15b65bfc5ca0" +
        "6948109f23f350db82123535eb8a7433bdabcb909271a6ecbcb58b936a88cd4e" +
        "8f2e6ff5800175f113253d8fa9ca8885c2f552e657dc603f252e1a8e308f76f0" +
        "be79e2fb8f5d5fbbe2e30ecadd220723c8c0aea8078cdfcb3868263ff8f09400" +
        "54da48781893a7e49ad5aff4af300cd804a6b6279ab3ff3afb64491c85194aab" +
        "760d58a606654f9f4400e8b38591356fbf6425aca26dc85244259ff2b19c41b9" +
        "f96f3ca9ec1dde434da7d2d392b905ddf3d1f9af93d1af5950bd493f5aa731b4" +
        "056df31bd267b6b90a079831aaf579be0a39013137aac6d404f518cfd4684064" +
        "7e78bfe706ca4cf5e9c5453e9f7cfd2b8b4c8d169a44e55c88d4a9a7f9474241" +
        "e221af44860018ab0856972e194cd934"

        private const val RFC_V2_CLIENT_INITIAL_HEX =
        "d76b3343cf088394c8f03e5157080000449ea0c95e82ffe67b6abcdb4298b485" +
        "dd04de806071bf03dceebfa162e75d6c96058bdbfb127cdfcbf903388e99ad04" +
        "9f9a3dd4425ae4d0992cfff18ecf0fdb5a842d09747052f17ac2053d21f57c5d" +
        "250f2c4f0e0202b70785b7946e992e58a59ac52dea6774d4f03b55545243cf1a" +
        "12834e3f249a78d395e0d18f4d766004f1a2674802a747eaa901c3f10cda5500" +
        "cb9122faa9f1df66c392079a1b40f0de1c6054196a11cbea40afb6ef5253cd68" +
        "18f6625efce3b6def6ba7e4b37a40f7732e093daa7d52190935b8da58976ff33" +
        "12ae50b187c1433c0f028edcc4c2838b6a9bfc226ca4b4530e7a4ccee1bfa2a3" +
        "d396ae5a3fb512384b2fdd851f784a65e03f2c4fbe11a53c7777c023462239dd" +
        "6f7521a3f6c7d5dd3ec9b3f233773d4b46d23cc375eb198c63301c21801f6520" +
        "bcfb7966fc49b393f0061d974a2706df8c4a9449f11d7f3d2dcbb90c6b877045" +
        "636e7c0c0fe4eb0f697545460c806910d2c355f1d253bc9d2452aaa549e27a1f" +
        "ac7cf4ed77f322e8fa894b6a83810a34b361901751a6f5eb65a0326e07de7c12" +
        "16ccce2d0193f958bb3850a833f7ae432b65bc5a53975c155aa4bcb4f7b2c4e5" +
        "4df16efaf6ddea94e2c50b4cd1dfe06017e0e9d02900cffe1935e0491d77ffb4" +
        "fdf85290fdd893d577b1131a610ef6a5c32b2ee0293617a37cbb08b847741c3b" +
        "8017c25ca9052ca1079d8b78aebd47876d330a30f6a8c6d61dd1ab5589329de7" +
        "14d19d61370f8149748c72f132f0fc99f34d766c6938597040d8f9e2bb522ff9" +
        "9c63a344d6a2ae8aa8e51b7b90a4a806105fcbca31506c446151adfeceb51b91" +
        "abfe43960977c87471cf9ad4074d30e10d6a7f03c63bd5d4317f68ff325ba3bd" +
        "80bf4dc8b52a0ba031758022eb025cdd770b44d6d6cf0670f4e990b22347a7db" +
        "848265e3e5eb72dfe8299ad7481a408322cac55786e52f633b2fb6b614eaed18" +
        "d703dd84045a274ae8bfa73379661388d6991fe39b0d93debb41700b41f90a15" +
        "c4d526250235ddcd6776fc77bc97e7a417ebcb31600d01e57f32162a8560cacc" +
        "7e27a096d37a1a86952ec71bd89a3e9a30a2a26162984d7740f81193e8238e61" +
        "f6b5b984d4d3dfa033c1bb7e4f0037febf406d91c0dccf32acf423cfa1e70710" +
        "10d3f270121b493ce85054ef58bada42310138fe081adb04e2bd901f2f13458b" +
        "3d6758158197107c14ebb193230cd1157380aa79cae1374a7c1e5bbcb80ee23e" +
        "06ebfde206bfb0fcbc0edc4ebec309661bdd908d532eb0c6adc38b7ca7331dce" +
        "8dfce39ab71e7c32d318d136b6100671a1ae6a6600e3899f31f0eed19e3417d1" +
        "34b90c9058f8632c798d4490da4987307cba922d61c39805d072b589bd52fdf1" +
        "e86215c2d54e6670e07383a27bbffb5addf47d66aa85a0c6f9f32e59d85a44dd" +
        "5d3b22dc2be80919b490437ae4f36a0ae55edf1d0b5cb4e9a3ecabee93dfc6e3" +
        "8d209d0fa6536d27a5d6fbb17641cde27525d61093f1b28072d111b2b4ae5f89" +
        "d5974ee12e5cf7d5da4d6a31123041f33e61407e76cffcdcfd7e19ba58cf4b53" +
        "6f4c4938ae79324dc402894b44faf8afbab35282ab659d13c93f70412e85cb19" +
        "9a37ddec600545473cfb5a05e08d0b209973b2172b4d21fb69745a262ccde96b" +
        "a18b2faa745b6fe189cf772a9f84cbfc"

        private const val RFC_V1_SERVER_INITIAL_HEX =
        "cf000000010008f067a5502a4262b5004075c0d95a482cd0991cd25b0aac406a" +
        "5816b6394100f37a1c69797554780bb38cc5a99f5ede4cf73c3ec2493a1839b3" +
        "dbcba3f6ea46c5b7684df3548e7ddeb9c3bf9c73cc3f3bded74b562bfb19fb84" +
        "022f8ef4cdd93795d77d06edbb7aaf2f58891850abbdca3d20398c276456cbc4" +
        "2158407dd074ee"

        private const val RFC_SERVER_INITIAL_PAYLOAD_HEX =
        "02000000000600405a020000560303eefce7f7b37ba1d1632e96677825ddf739" +
        "88cfc79825df566dc5430b9a045a1200130100002e00330024001d00209d3c94" +
        "0d89690b84d08a60993c144eca684d1081287c834d5311bcf32bb9da1a002b00" +
        "020304"

    // ---- RFC 9001 Appendix A (QUIC v1) ----

    @Test
    fun hkdfMatchesRfc9001AppendixA() {
        val dcid = hex(RFC_DCID_HEX)
        assertEquals(
            "7db5df06e7a69e432496adedb00851923595221596ae2ae9fb8115c1e9ed0a44",
            QuicHandshakeProbe.deriveInitialSecret(QuicHandshakeProbe.QUIC_VERSION_1, dcid).toHex()
        )
        val client = QuicHandshakeProbe.deriveInitialKeys(QuicHandshakeProbe.QUIC_VERSION_1, dcid)
        assertEquals("1f369613dd76d5467730efcbe3b1a22d", client.key.toHex())
        assertEquals("fa044b2f42a3fd3b46fb255c", client.iv.toHex())
        assertEquals("9f50449e04a0e810283a1e9933adedd2", client.hp.toHex())
        val server = QuicHandshakeProbe.deriveServerInitialKeys(QuicHandshakeProbe.QUIC_VERSION_1, dcid)
        assertEquals("cf3a5331653c364c88f0f379b6067e37", server.key.toHex())
        assertEquals("0ac1493ca1905853b0bba03e", server.iv.toHex())
        assertEquals("c206b8d9b9f0f37644430b490eeaa314", server.hp.toHex())
    }

    @Test
    fun sealMatchesRfc9001AppendixAClientInitial() {
        val dcid = hex(RFC_DCID_HEX)
        val payload = hex(RFC_CRYPTO_FRAME_HEX) + ByteArray(1162 - 245)
        val keys = QuicHandshakeProbe.deriveInitialKeys(QuicHandshakeProbe.QUIC_VERSION_1, dcid)
        val packet = QuicHandshakeProbe.sealInitialPacket(
            version = QuicHandshakeProbe.QUIC_VERSION_1,
            dcid = dcid,
            scid = byteArrayOf(),
            payload = payload,
            packetNumber = 2,
            packetNumberLength = 4,
            keys = keys
        )
        assertEquals(hex(RFC_V1_CLIENT_INITIAL_HEX).toList(), packet.toList())
    }

    @Test
    fun unsealMatchesRfc9001AppendixAServerInitial() {
        val dcid = hex(RFC_DCID_HEX)
        val serverKeys = QuicHandshakeProbe.deriveServerInitialKeys(QuicHandshakeProbe.QUIC_VERSION_1, dcid)
        val unsealed = QuicHandshakeProbe.unsealInitialPacket(
            hex(RFC_V1_SERVER_INITIAL_HEX), serverKeys
        )
        assertNotNull(unsealed)
        val result = requireNotNull(unsealed)
        assertEquals(hex(RFC_SERVER_INITIAL_PAYLOAD_HEX).toList(), result.payload.toList())
        assertEquals(1L, result.packetNumber)
        assertEquals(QuicHandshakeProbe.QUIC_VERSION_1, result.version)
        assertEquals(0, result.dcid.size)
        assertEquals(hex("f067a5502a4262b5").toList(), result.scid.toList())
    }

    // ---- RFC 9369 Appendix A (QUIC v2) ----

    @Test
    fun hkdfMatchesRfc9369AppendixA() {
        val dcid = hex(RFC_DCID_HEX)
        assertEquals(
            "2062e8b3cd8d52092614b8071d0aa1fb7c2e3ac193f78b280e72d8f5751f6aba",
            QuicHandshakeProbe.deriveInitialSecret(QuicHandshakeProbe.QUIC_VERSION_2, dcid).toHex()
        )
        val client = QuicHandshakeProbe.deriveInitialKeys(QuicHandshakeProbe.QUIC_VERSION_2, dcid)
        assertEquals("8b1a0bc121284290a29e0971b5cd045d", client.key.toHex())
        assertEquals("91f73e2351d8fa91660e909f", client.iv.toHex())
        assertEquals("45b95e15235d6f45a6b19cbcb0294ba9", client.hp.toHex())
        val server = QuicHandshakeProbe.deriveServerInitialKeys(QuicHandshakeProbe.QUIC_VERSION_2, dcid)
        assertEquals("82db637861d55e1d011f19ea71d5d2a7", server.key.toHex())
        assertEquals("dd13c276499c0249d3310652", server.iv.toHex())
        assertEquals("edf6d05c83121201b436e16877593c3a", server.hp.toHex())
    }

    @Test
    fun sealMatchesRfc9369AppendixAClientInitial() {
        val dcid = hex(RFC_DCID_HEX)
        val payload = hex(RFC_CRYPTO_FRAME_HEX) + ByteArray(1162 - 245)
        val keys = QuicHandshakeProbe.deriveInitialKeys(QuicHandshakeProbe.QUIC_VERSION_2, dcid)
        val packet = QuicHandshakeProbe.sealInitialPacket(
            version = QuicHandshakeProbe.QUIC_VERSION_2,
            dcid = dcid,
            scid = byteArrayOf(),
            payload = payload,
            packetNumber = 2,
            packetNumberLength = 4,
            keys = keys
        )
        assertEquals(hex(RFC_V2_CLIENT_INITIAL_HEX).toList(), packet.toList())
    }

    // ---- ClientHello structure ----

    @Test
    fun clientHelloContainsQuicExtensions() {
        val scid = hex("0102030405060708")
        val hello = QuicHandshakeProbe.buildClientHello(
            sni = "example.com",
            scid = scid,
            randomBytes = ByteArray(32) { it.toByte() },
            keyShare = ByteArray(32) { (it + 1).toByte() }
        )
        assertTrue(hello.size < QuicHandshakeProbe.MIN_INITIAL_PACKET_SIZE)
        // A QUIC ClientHello is a bare handshake message (RFC 9001 §4):
        // type 0x01 + 3-byte body length, no TLS record layer.
        assertEquals(0x01, hello[0].toInt() and 0xFF)
        val bodyLen = ((hello[1].toInt() and 0xFF) shl 16) or
            ((hello[2].toInt() and 0xFF) shl 8) or (hello[3].toInt() and 0xFF)
        assertEquals(hello.size - 4, bodyLen)
        val extensions = parseClientHelloExtensions(hello)
        assertEquals("example.com", parseSni(requireNotNull(extensions[0x0000])))
        // Exact RFC 8446 encoding: list length 0x000e, host_name, length 11.
        assertEquals(
            "000e00000b6578616d706c652e636f6d",
            requireNotNull(extensions[0x0000]).toHex()
        )
        val alpn = requireNotNull(extensions[0x0010])
        assertTrue(alpn.toList().containsAll("h3".toByteArray(Charsets.US_ASCII).toList()))
        val keyShare = requireNotNull(extensions[0x0033])
        assertEquals(0x00, keyShare[2].toInt() and 0xFF)
        assertEquals(0x1d, keyShare[3].toInt() and 0xFF)
        assertTrue(extensions.containsKey(0x0039))
        // The transport parameters carry our SCID (initial_source_connection_id).
        val transportParams = requireNotNull(extensions[0x0039])
        assertTrue(transportParams.toList().containsAll(scid.toList()))
    }

    @Test
    fun clientHelloOmitsSniForIpLiteral() {
        val hello = QuicHandshakeProbe.buildClientHello(
            sni = null,
            scid = hex("0102030405060708"),
            randomBytes = ByteArray(32),
            keyShare = ByteArray(32)
        )
        assertNull(parseClientHelloExtensions(hello)[0x0000])
    }

    // ---- SNI resolution ----

    @Test
    fun resolveSniPrefersTlsServerName() {
        val outbound = Outbound(
            type = "hysteria2",
            server = "node.example",
            serverPort = 443,
            tls = TlsConfig(serverName = "tls.example")
        )
        assertEquals("tls.example", QuicHandshakeProbe.resolveSni(outbound))
    }

    @Test
    fun resolveSniFallsBackToDomainAndOmitsIp() {
        assertEquals(
            "node.example",
            QuicHandshakeProbe.resolveSni(Outbound(type = "hysteria2", server = "node.example", serverPort = 443))
        )
        assertNull(
            QuicHandshakeProbe.resolveSni(Outbound(type = "hysteria2", server = "86.53.180.55", serverPort = 443))
        )
        assertNull(
            QuicHandshakeProbe.resolveSni(Outbound(type = "hysteria2", server = "2001:db8::1", serverPort = 443))
        )
    }

    // ---- response classification ----

    @Test
    fun classifyResponseAcceptsServerInitialAndRetry() {
        val myScid = hex("0102030405060708")
        val serverKeys = QuicHandshakeProbe.deriveServerInitialKeys(
            QuicHandshakeProbe.QUIC_VERSION_1, hex(RFC_DCID_HEX)
        )
        val serverInitial = QuicHandshakeProbe.sealInitialPacket(
            version = QuicHandshakeProbe.QUIC_VERSION_1,
            dcid = myScid,
            scid = hex("1112131415161718"),
            payload = hex(RFC_SERVER_INITIAL_PAYLOAD_HEX),
            packetNumber = 1,
            packetNumberLength = 2,
            keys = serverKeys
        )
        assertEquals(
            QuicHandshakeProbe.QuicResponse.Handshake,
            QuicHandshakeProbe.classifyResponse(serverInitial, myScid)
        )
        // A Retry header (v1 type 0b11) addressed to us also counts.
        val retryHeader = byteArrayOf(
            0xF0.toByte(), 0x00, 0x00, 0x00, 0x01, 0x08
        ) + myScid + byteArrayOf(0x08) + hex("2122232425262728") + byteArrayOf(0x00)
        assertEquals(
            QuicHandshakeProbe.QuicResponse.Handshake,
            QuicHandshakeProbe.classifyResponse(retryHeader, myScid)
        )
        // Wrong DCID, short header, and unknown version are not ours.
        val wrongDcid = serverInitial.copyOf().also { it[6] = (it[6].toInt() xor 0x01).toByte() }
        assertEquals(
            QuicHandshakeProbe.QuicResponse.NotOurs,
            QuicHandshakeProbe.classifyResponse(wrongDcid, myScid)
        )
        assertEquals(
            QuicHandshakeProbe.QuicResponse.NotOurs,
            QuicHandshakeProbe.classifyResponse(byteArrayOf(0x40, 0, 0, 0, 0, 0), myScid)
        )
    }

    @Test
    fun classifyResponseParsesVersionNegotiation() {
        val vn = ByteArrayOutputStream()
        vn.write(0x80)
        vn.write(byteArrayOf(0, 0, 0, 0))
        vn.write(ByteBuffer.allocate(4).putInt(QuicHandshakeProbe.QUIC_VERSION_2).array())
        vn.write(ByteBuffer.allocate(4).putInt(QuicHandshakeProbe.QUIC_VERSION_1).array())
        val response = QuicHandshakeProbe.classifyResponse(vn.toByteArray(), hex("0102030405060708"))
        assertTrue(response is QuicHandshakeProbe.QuicResponse.VersionNegotiation)
        val versions = (response as QuicHandshakeProbe.QuicResponse.VersionNegotiation).versions
        assertEquals(
            listOf(QuicHandshakeProbe.QUIC_VERSION_2, QuicHandshakeProbe.QUIC_VERSION_1),
            versions
        )
    }

    // ---- end-to-end probe against a strict fake QUIC server ----

    @Test
    fun quicHandshakeRoundTripOnLoopback() {
        val server = FakeQuicServer(FakeServerMode.V1_ONLY)
        try {
            val outbound = Outbound(
                type = "hysteria2",
                tag = "test",
                server = "127.0.0.1",
                serverPort = server.port,
                tls = TlsConfig(serverName = "test.example")
            )
            val latencyMs = runBlocking {
                QuicHandshakeProbe.quicHandshakePing(null, outbound, 5_000)
            }
            assertTrue("expected a positive handshake latency, got $latencyMs", latencyMs > 0)
            assertNull(server.serverFailure.get())
            assertEquals(1, server.received.size)
            assertEquals(QuicHandshakeProbe.QUIC_VERSION_1, server.received.first().version)
        } finally {
            server.close()
        }
    }

    @Test
    fun quicHandshakeRetriesWithV2OnVersionNegotiation() {
        val server = FakeQuicServer(FakeServerMode.VN_THEN_V2)
        try {
            val outbound = Outbound(
                type = "hysteria2",
                tag = "test",
                server = "127.0.0.1",
                serverPort = server.port,
                tls = TlsConfig(serverName = "test.example")
            )
            val latencyMs = runBlocking {
                QuicHandshakeProbe.quicHandshakePing(null, outbound, 5_000)
            }
            assertTrue("expected a positive handshake latency, got $latencyMs", latencyMs > 0)
            assertNull(server.serverFailure.get())
            assertEquals(2, server.received.size)
            assertEquals(QuicHandshakeProbe.QUIC_VERSION_1, server.received[0].version)
            assertEquals(QuicHandshakeProbe.QUIC_VERSION_2, server.received[1].version)
        } finally {
            server.close()
        }
    }

    @Test
    fun quicHandshakeTimesOutWhenServerSilent() {
        // A loopback port with no listener: the probe must give up, not hang.
        val port = DatagramSocket(0).use { it.localPort }
        val outbound = Outbound(
            type = "hysteria2",
            tag = "test",
            server = "127.0.0.1",
            serverPort = port,
            tls = TlsConfig(serverName = "test.example")
        )
        val latencyMs = runBlocking {
            QuicHandshakeProbe.quicHandshakePing(null, outbound, 300)
        }
        assertEquals(-1L, latencyMs)
    }

    // ---- TCP protocols are untouched by P2 ----

    @Test
    fun tcpProtocolUnaffectedByQuicProbe() {
        val tcpVless = Outbound(type = "vless", tag = "tcp", server = "1.2.3.4", serverPort = 443)
        assertEquals(LatencyTestMethod.TCP_PING, LatencyRoutePolicy.resolve(LatencyTestMethod.AUTO, tcpVless))
        val quicVless = Outbound(
            type = "vless",
            tag = "quic",
            server = "1.2.3.4",
            serverPort = 443,
            transport = TransportConfig(type = "quic")
        )
        assertEquals(LatencyTestMethod.URL_TEST, LatencyRoutePolicy.resolve(LatencyTestMethod.AUTO, quicVless))
        val hy2 = Outbound(type = "hysteria2", tag = "hy2", server = "1.2.3.4", serverPort = 443)
        assertEquals(LatencyTestMethod.URL_TEST, LatencyRoutePolicy.resolve(LatencyTestMethod.AUTO, hy2))
    }

    // ---- integration: QUIC first, HTTP probe stays the fallback ----

    @Test
    fun batchTriesQuicHandshakeBeforeTemporaryService() {
        val source = File(
            "src/main/java/com/mubox/app/core/SingBoxLatencyRuntime.kt"
        ).readText()
        val batchBody = source.substringAfter(
            "private suspend fun SingBoxCore.testOutboundsLatencyBatchInternal("
        )
        // P2 runs before any temporary-service port is allocated.
        val quicIndex = batchBody.indexOf("runQuicHandshakeBatch(quicTargets")
        val serviceIndex = batchBody.indexOf("allocateLatencyBatchPorts(")
        assertTrue(quicIndex > 0)
        assertTrue(serviceIndex > 0)
        assertTrue(quicIndex < serviceIndex)
        // Only handshake failures reach the temporary service (P0 fallback).
        assertTrue(batchBody.contains("serviceTargets = serviceTargets.filter { it.tag !in quicTargetTags || it.tag in quicFailedTags }"))
        assertTrue(batchBody.contains("runCoreUrlTests(portToTagMap"))
    }

    @Test
    fun singleNodeTriesQuicHandshakeBeforeHttpProbe() {
        val source = File(
            "src/main/java/com/mubox/app/core/SingBoxCore.kt"
        ).readText()
        val body = source.substringAfter(
            "private suspend fun testOutboundLatencyWithOfflineTemporaryService("
        ).substringBefore("internal fun resolveDependencyOutbounds(")
        val quicIndex = body.indexOf("QuicHandshakeProbe.quicHandshakePing(context, prepared, timeoutMs)")
        val httpIndex = body.indexOf("testWithLocalHttpProxy(")
        assertTrue(quicIndex > 0)
        assertTrue(httpIndex > 0)
        assertTrue(quicIndex < httpIndex)
        // A successful handshake returns immediately; a failure falls
        // through to the HTTP probe instead of recording a timeout.
        assertTrue(body.contains("if (quicLatency > 0) return@withContext quicLatency"))
    }

    // ---- helpers ----

    private fun hex(s: String): ByteArray = QuicHandshakeProbe.hexToBytes(s)

    private fun ByteArray.toHex(): String =
        joinToString("") { "%02x".format(it) }

    private fun parseClientHelloExtensions(message: ByteArray): Map<Int, ByteArray> {
        var offset = 4 // handshake header (type 1 + length 3)
        offset += 2 // legacy_version
        offset += 32 // random
        val sessionIdLen = message[offset++].toInt() and 0xFF
        offset += sessionIdLen
        val suitesLen = ((message[offset].toInt() and 0xFF) shl 8) or (message[offset + 1].toInt() and 0xFF)
        offset += 2 + suitesLen
        val compressionLen = message[offset++].toInt() and 0xFF
        offset += compressionLen
        val extensionsLen = ((message[offset].toInt() and 0xFF) shl 8) or (message[offset + 1].toInt() and 0xFF)
        offset += 2
        val end = offset + extensionsLen
        val extensions = mutableMapOf<Int, ByteArray>()
        while (offset + 4 <= end) {
            val type = ((message[offset].toInt() and 0xFF) shl 8) or (message[offset + 1].toInt() and 0xFF)
            val len = ((message[offset + 2].toInt() and 0xFF) shl 8) or (message[offset + 3].toInt() and 0xFF)
            offset += 4
            extensions[type] = message.copyOfRange(offset, offset + len)
            offset += len
        }
        return extensions
    }

    private fun parseSni(sniExt: ByteArray): String {
        val hostLen = ((sniExt[3].toInt() and 0xFF) shl 8) or (sniExt[4].toInt() and 0xFF)
        return sniExt.copyOfRange(5, 5 + hostLen).toString(Charsets.US_ASCII)
    }

    private enum class FakeServerMode { V1_ONLY, VN_THEN_V2 }

    private data class ReceivedInitial(
        val version: Int,
        val dcid: ByteArray,
        val scid: ByteArray,
        val payload: ByteArray
    )

    /**
     * A strict QUIC peer on loopback: it removes header protection and
     * decrypts every received Initial with the client keys, verifies the
     * ClientHello (SNI `test.example`, ALPN `h3`, transport parameters),
     * then answers with a sealed server Initial — or, in VN_THEN_V2 mode,
     * with a Version Negotiation packet for a v1 Initial and a v2 server
     * Initial for the retried v2 Initial.
     */
    private class FakeQuicServer(private val mode: FakeServerMode) {
        private val socket = DatagramSocket(0)
        val port: Int get() = socket.localPort
        val received = Collections.synchronizedList(mutableListOf<ReceivedInitial>())
        val serverFailure = AtomicReference<Throwable?>(null)
        private val serverThread = thread(name = "fake-quic-server", isDaemon = true) {
            try {
                socket.soTimeout = 10_000
                val buffer = ByteArray(4096)
                while (!socket.isClosed) {
                    val datagram = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(datagram)
                    } catch (_: java.net.SocketTimeoutException) {
                        break
                    }
                    handle(buffer.copyOf(datagram.length), datagram.address, datagram.port)
                }
            } catch (failure: Throwable) {
                if (!socket.isClosed) serverFailure.set(failure)
            }
        }

        fun close() {
            socket.close()
            serverThread.join(5_000)
        }

        private fun handle(bytes: ByteArray, address: InetAddress, port: Int) {
            val header = parseInitialHeader(bytes) ?: error("not a QUIC Initial")
            val version = header.first
            val dcid = header.second
            val scid = header.third
            val keys = QuicHandshakeProbe.deriveInitialKeys(version, dcid)
            val unsealed = QuicHandshakeProbe.unsealInitialPacket(bytes, keys)
                ?: error("client Initial failed to unseal")
            assertClientHello(unsealed.payload, expectedSni = "test.example")
            received += ReceivedInitial(version, dcid, scid, unsealed.payload)
            if (mode == FakeServerMode.VN_THEN_V2 && version == QuicHandshakeProbe.QUIC_VERSION_1) {
                val vn = ByteArrayOutputStream()
                vn.write(0x80)
                vn.write(byteArrayOf(0, 0, 0, 0))
                vn.write(ByteBuffer.allocate(4).putInt(QuicHandshakeProbe.QUIC_VERSION_2).array())
                vn.write(ByteBuffer.allocate(4).putInt(QuicHandshakeProbe.QUIC_VERSION_1).array())
                val vnBytes = vn.toByteArray()
                socket.send(DatagramPacket(vnBytes, vnBytes.size, InetSocketAddress(address, port)))
                return
            }
            // Server Initial: DCID echoes the client's SCID; keys derive
            // from the client's Initial DCID (RFC 9001 §5.2).
            val serverScid = ByteArray(8).also { SecureRandom().nextBytes(it) }
            val serverKeys = QuicHandshakeProbe.deriveServerInitialKeys(version, dcid)
            val response = QuicHandshakeProbe.sealInitialPacket(
                version = version,
                dcid = scid,
                scid = serverScid,
                payload = buildServerInitialPayload(),
                packetNumber = 1,
                packetNumberLength = 2,
                keys = serverKeys
            )
            socket.send(DatagramPacket(response, response.size, InetSocketAddress(address, port)))
        }

        private fun parseInitialHeader(packet: ByteArray): Triple<Int, ByteArray, ByteArray>? {
            if (packet.size < 6) return null
            if (packet[0].toInt() and 0x80 == 0) return null
            val version = ByteBuffer.wrap(packet, 1, 4).int
            var offset = 5
            if (offset >= packet.size) return null
            val dcidLen = packet[offset++].toInt() and 0xFF
            if (dcidLen > 20 || offset + dcidLen > packet.size) return null
            val dcid = packet.copyOfRange(offset, offset + dcidLen)
            offset += dcidLen
            if (offset >= packet.size) return null
            val scidLen = packet[offset++].toInt() and 0xFF
            if (scidLen > 20 || offset + scidLen > packet.size) return null
            val scid = packet.copyOfRange(offset, offset + scidLen)
            return Triple(version, dcid, scid)
        }

        private fun assertClientHello(payload: ByteArray, expectedSni: String) {
            assertEquals(0x06, payload[0].toInt() and 0xFF)
            val (offset, offsetLen) = QuicHandshakeProbe.readQuicVarint(payload, 1)
                ?: error("bad CRYPTO offset")
            assertEquals(0L, offset)
            val (length, lengthLen) = QuicHandshakeProbe.readQuicVarint(payload, 1 + offsetLen)
                ?: error("bad CRYPTO length")
            val recordStart = 1 + offsetLen + lengthLen
            val message = payload.copyOfRange(recordStart, recordStart + length.toInt())
            assertEquals(0x01, message[0].toInt() and 0xFF)
            val extensions = parseClientHelloExtensions(message)
            assertEquals(expectedSni, parseSni(requireNotNull(extensions[0x0000])))
            val alpn = requireNotNull(extensions[0x0010])
            assertTrue(alpn.toList().containsAll("h3".toByteArray(Charsets.US_ASCII).toList()))
            val keyShare = requireNotNull(extensions[0x0033])
            assertEquals(0x00, keyShare[2].toInt() and 0xFF)
            assertEquals(0x1d, keyShare[3].toInt() and 0xFF)
            assertTrue(extensions.containsKey(0x0039))
        }

        private fun buildServerInitialPayload(): ByteArray {
            val serverHelloBody = ByteArrayOutputStream()
            serverHelloBody.write(byteArrayOf(0x03, 0x03))
            serverHelloBody.write(ByteArray(32))
            serverHelloBody.write(0x00)
            serverHelloBody.write(byteArrayOf(0x13, 0x01))
            serverHelloBody.write(0x00)
            serverHelloBody.write(byteArrayOf(0x00, 0x00))
            val body = serverHelloBody.toByteArray()
            // Bare handshake message (RFC 9001 §4): no TLS record layer.
            val message = ByteArrayOutputStream()
            message.write(0x02) // server_hello
            message.write((body.size ushr 16) and 0xFF)
            message.write((body.size ushr 8) and 0xFF)
            message.write(body.size and 0xFF)
            message.write(body)
            val recordBytes = message.toByteArray()
            val payload = ByteArrayOutputStream()
            payload.write(byteArrayOf(0x02, 0x00, 0x00, 0x00, 0x00))
            payload.write(0x06)
            payload.write(QuicHandshakeProbe.quicVarint(0))
            payload.write(QuicHandshakeProbe.quicVarint(recordBytes.size.toLong()))
            payload.write(recordBytes)
            return payload.toByteArray()
        }
    }

    companion object {
        private const val RFC_DCID_HEX = "8394c8f03e515708"

        private const val RFC_CRYPTO_FRAME_HEX =
        "060040f1010000ed0303ebf8fa56f12939b9584a3896472ec40bb863cfd3e868" +
        "04fe3a47f06a2b69484c00000413011302010000c000000010000e00000b6578" +
        "616d706c652e636f6dff01000100000a00080006001d00170018001000070005" +
        "04616c706e000500050100000000003300260024001d00209370b2c9caa47fba" +
        "baf4559fedba753de171fa71f50f1ce15d43e994ec74d748002b000302030400" +
        "0d0010000e0403050306030203080408050806002d00020101001c0002400100" +
        "3900320408ffffffffffffffff05048000ffff07048000ffff08011001048000" +
        "75300901100f088394c8f03e51570806048000ffff"

        private const val RFC_V1_CLIENT_INITIAL_HEX =
        "c000000001088394c8f03e5157080000449e7b9aec34d1b1c98dd7689fb8ec11" +
        "d242b123dc9bd8bab936b47d92ec356c0bab7df5976d27cd449f63300099f399" +
        "1c260ec4c60d17b31f8429157bb35a1282a643a8d2262cad67500cadb8e7378c" +
        "8eb7539ec4d4905fed1bee1fc8aafba17c750e2c7ace01e6005f80fcb7df6212" +
        "30c83711b39343fa028cea7f7fb5ff89eac2308249a02252155e2347b63d58c5" +
        "457afd84d05dfffdb20392844ae812154682e9cf012f9021a6f0be17ddd0c208" +
        "4dce25ff9b06cde535d0f920a2db1bf362c23e596d11a4f5a6cf3948838a3aec" +
        "4e15daf8500a6ef69ec4e3feb6b1d98e610ac8b7ec3faf6ad760b7bad1db4ba3" +
        "485e8a94dc250ae3fdb41ed15fb6a8e5eba0fc3dd60bc8e30c5c4287e53805db" +
        "059ae0648db2f64264ed5e39be2e20d82df566da8dd5998ccabdae053060ae6c" +
        "7b4378e846d29f37ed7b4ea9ec5d82e7961b7f25a9323851f681d582363aa5f8" +
        "9937f5a67258bf63ad6f1a0b1d96dbd4faddfcefc5266ba6611722395c906556" +
        "be52afe3f565636ad1b17d508b73d8743eeb524be22b3dcbc2c7468d54119c74" +
        "68449a13d8e3b95811a198f3491de3e7fe942b330407abf82a4ed7c1b311663a" +
        "c69890f4157015853d91e923037c227a33cdd5ec281ca3f79c44546b9d90ca00" +
        "f064c99e3dd97911d39fe9c5d0b23a229a234cb36186c4819e8b9c5927726632" +
        "291d6a418211cc2962e20fe47feb3edf330f2c603a9d48c0fcb5699dbfe58964" +
        "25c5bac4aee82e57a85aaf4e2513e4f05796b07ba2ee47d80506f8d2c25e50fd" +
        "14de71e6c418559302f939b0e1abd576f279c4b2e0feb85c1f28ff18f58891ff" +
        "ef132eef2fa09346aee33c28eb130ff28f5b766953334113211996d20011a198" +
        "e3fc433f9f2541010ae17c1bf202580f6047472fb36857fe843b19f5984009dd" +
        "c324044e847a4f4a0ab34f719595de37252d6235365e9b84392b061085349d73" +
        "203a4a13e96f5432ec0fd4a1ee65accdd5e3904df54c1da510b0ff20dcc0c77f" +
        "cb2c0e0eb605cb0504db87632cf3d8b4dae6e705769d1de354270123cb11450e" +
        "fc60ac47683d7b8d0f811365565fd98c4c8eb936bcab8d069fc33bd801b03ade" +
        "a2e1fbc5aa463d08ca19896d2bf59a071b851e6c239052172f296bfb5e724047" +
        "90a2181014f3b94a4e97d117b438130368cc39dbb2d198065ae3986547926cd2" +
        "162f40a29f0c3c8745c0f50fba3852e566d44575c29d39a03f0cda721984b6f4" +
        "40591f355e12d439ff150aab7613499dbd49adabc8676eef023b15b65bfc5ca0" +
        "6948109f23f350db82123535eb8a7433bdabcb909271a6ecbcb58b936a88cd4e" +
        "8f2e6ff5800175f113253d8fa9ca8885c2f552e657dc603f252e1a8e308f76f0" +
        "be79e2fb8f5d5fbbe2e30ecadd220723c8c0aea8078cdfcb3868263ff8f09400" +
        "54da48781893a7e49ad5aff4af300cd804a6b6279ab3ff3afb64491c85194aab" +
        "760d58a606654f9f4400e8b38591356fbf6425aca26dc85244259ff2b19c41b9" +
        "f96f3ca9ec1dde434da7d2d392b905ddf3d1f9af93d1af5950bd493f5aa731b4" +
        "056df31bd267b6b90a079831aaf579be0a39013137aac6d404f518cfd4684064" +
        "7e78bfe706ca4cf5e9c5453e9f7cfd2b8b4c8d169a44e55c88d4a9a7f9474241" +
        "e221af44860018ab0856972e194cd934"

        private const val RFC_V2_CLIENT_INITIAL_HEX =
        "d76b3343cf088394c8f03e5157080000449ea0c95e82ffe67b6abcdb4298b485" +
        "dd04de806071bf03dceebfa162e75d6c96058bdbfb127cdfcbf903388e99ad04" +
        "9f9a3dd4425ae4d0992cfff18ecf0fdb5a842d09747052f17ac2053d21f57c5d" +
        "250f2c4f0e0202b70785b7946e992e58a59ac52dea6774d4f03b55545243cf1a" +
        "12834e3f249a78d395e0d18f4d766004f1a2674802a747eaa901c3f10cda5500" +
        "cb9122faa9f1df66c392079a1b40f0de1c6054196a11cbea40afb6ef5253cd68" +
        "18f6625efce3b6def6ba7e4b37a40f7732e093daa7d52190935b8da58976ff33" +
        "12ae50b187c1433c0f028edcc4c2838b6a9bfc226ca4b4530e7a4ccee1bfa2a3" +
        "d396ae5a3fb512384b2fdd851f784a65e03f2c4fbe11a53c7777c023462239dd" +
        "6f7521a3f6c7d5dd3ec9b3f233773d4b46d23cc375eb198c63301c21801f6520" +
        "bcfb7966fc49b393f0061d974a2706df8c4a9449f11d7f3d2dcbb90c6b877045" +
        "636e7c0c0fe4eb0f697545460c806910d2c355f1d253bc9d2452aaa549e27a1f" +
        "ac7cf4ed77f322e8fa894b6a83810a34b361901751a6f5eb65a0326e07de7c12" +
        "16ccce2d0193f958bb3850a833f7ae432b65bc5a53975c155aa4bcb4f7b2c4e5" +
        "4df16efaf6ddea94e2c50b4cd1dfe06017e0e9d02900cffe1935e0491d77ffb4" +
        "fdf85290fdd893d577b1131a610ef6a5c32b2ee0293617a37cbb08b847741c3b" +
        "8017c25ca9052ca1079d8b78aebd47876d330a30f6a8c6d61dd1ab5589329de7" +
        "14d19d61370f8149748c72f132f0fc99f34d766c6938597040d8f9e2bb522ff9" +
        "9c63a344d6a2ae8aa8e51b7b90a4a806105fcbca31506c446151adfeceb51b91" +
        "abfe43960977c87471cf9ad4074d30e10d6a7f03c63bd5d4317f68ff325ba3bd" +
        "80bf4dc8b52a0ba031758022eb025cdd770b44d6d6cf0670f4e990b22347a7db" +
        "848265e3e5eb72dfe8299ad7481a408322cac55786e52f633b2fb6b614eaed18" +
        "d703dd84045a274ae8bfa73379661388d6991fe39b0d93debb41700b41f90a15" +
        "c4d526250235ddcd6776fc77bc97e7a417ebcb31600d01e57f32162a8560cacc" +
        "7e27a096d37a1a86952ec71bd89a3e9a30a2a26162984d7740f81193e8238e61" +
        "f6b5b984d4d3dfa033c1bb7e4f0037febf406d91c0dccf32acf423cfa1e70710" +
        "10d3f270121b493ce85054ef58bada42310138fe081adb04e2bd901f2f13458b" +
        "3d6758158197107c14ebb193230cd1157380aa79cae1374a7c1e5bbcb80ee23e" +
        "06ebfde206bfb0fcbc0edc4ebec309661bdd908d532eb0c6adc38b7ca7331dce" +
        "8dfce39ab71e7c32d318d136b6100671a1ae6a6600e3899f31f0eed19e3417d1" +
        "34b90c9058f8632c798d4490da4987307cba922d61c39805d072b589bd52fdf1" +
        "e86215c2d54e6670e07383a27bbffb5addf47d66aa85a0c6f9f32e59d85a44dd" +
        "5d3b22dc2be80919b490437ae4f36a0ae55edf1d0b5cb4e9a3ecabee93dfc6e3" +
        "8d209d0fa6536d27a5d6fbb17641cde27525d61093f1b28072d111b2b4ae5f89" +
        "d5974ee12e5cf7d5da4d6a31123041f33e61407e76cffcdcfd7e19ba58cf4b53" +
        "6f4c4938ae79324dc402894b44faf8afbab35282ab659d13c93f70412e85cb19" +
        "9a37ddec600545473cfb5a05e08d0b209973b2172b4d21fb69745a262ccde96b" +
        "a18b2faa745b6fe189cf772a9f84cbfc"

        private const val RFC_V1_SERVER_INITIAL_HEX =
        "cf000000010008f067a5502a4262b5004075c0d95a482cd0991cd25b0aac406a" +
        "5816b6394100f37a1c69797554780bb38cc5a99f5ede4cf73c3ec2493a1839b3" +
        "dbcba3f6ea46c5b7684df3548e7ddeb9c3bf9c73cc3f3bded74b562bfb19fb84" +
        "022f8ef4cdd93795d77d06edbb7aaf2f58891850abbdca3d20398c276456cbc4" +
        "2158407dd074ee"

        private const val RFC_SERVER_INITIAL_PAYLOAD_HEX =
        "02000000000600405a020000560303eefce7f7b37ba1d1632e96677825ddf739" +
        "88cfc79825df566dc5430b9a045a1200130100002e00330024001d00209d3c94" +
        "0d89690b84d08a60993c144eca684d1081287c834d5311bcf32bb9da1a002b00" +
        "020304"
    }
}
