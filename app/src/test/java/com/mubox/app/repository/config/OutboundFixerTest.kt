package com.mubox.app.repository.config

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.mubox.app.model.DomainResolveConfig
import com.mubox.app.model.ObfsConfig
import com.mubox.app.model.Outbound
import com.mubox.app.model.RealityConfig
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.TransportConfig
import com.mubox.app.model.UtlsConfig
import com.mubox.app.model.effectiveDetourRefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@Suppress("LargeClass")
class OutboundFixerTest {

    private val gson = Gson()

    @Test
    fun runtimeNormalizationPreservesMultiValueHeaders() {
        val outbound = gson.fromJson(
            """
                {
                  "type":"vless",
                  "tag":"httpupgrade",
                  "server":"up.example.com",
                  "server_port":443,
                  "uuid":"00000000-0000-0000-0000-000000000002",
                  "transport":{
                    "type":"httpupgrade",
                    "headers":{"Host":"cdn.example.com","X-Multi":["one","two"]}
                  }
                }
            """.trimIndent(),
            Outbound::class.java
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)
        assertNotNull(runtime)
        val json = JsonParser.parseString(gson.toJson(runtime)).asJsonObject
        val headers = json.getAsJsonObject("transport").getAsJsonObject("headers")

        assertTrue(headers.get("X-Multi").isJsonArray)
        assertEquals(2, headers.getAsJsonArray("X-Multi").size())
    }

    @Test
    fun runtimeJsonPreservesCustomHeaderAndUtlsFingerprint() {
        // Item5：自定义 header + TLS 指纹必须穿过白名单重建进入运行时 JSON，
        // 字段名与 sing-box 对齐：transport.headers / tls.utls.fingerprint。
        val outbound = Outbound(
            type = "vless",
            tag = "headers-fp-node",
            server = "example.com",
            serverPort = 443,
            uuid = "00000000-0000-0000-0000-000000000003",
            tls = TlsConfig(
                enabled = true,
                serverName = "example.com",
                utls = UtlsConfig(enabled = true, fingerprint = "firefox")
            ),
            transport = TransportConfig(
                type = "ws",
                path = "/ws",
                headers = mapOf("X-Custom" to "custom-value")
            )
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)
        assertNotNull(runtime)
        val json = JsonParser.parseString(gson.toJson(runtime)).asJsonObject

        val headers = json.getAsJsonObject("transport").getAsJsonObject("headers")
        assertEquals("custom-value", headers.get("X-Custom").asString)
        val utls = json.getAsJsonObject("tls").getAsJsonObject("utls")
        assertTrue(utls.get("enabled").asBoolean)
        assertEquals("firefox", utls.get("fingerprint").asString)
    }

    @Test
    fun testBuildForRuntimeRejectsRemovedNaiveWithH2Network() {
        val outbound = Outbound(
            type = "naive",
            tag = "naive-node",
            server = "naive.example.com",
            serverPort = 443,
            username = "u",
            password = "p",
            network = listOf("h2")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            outbound = outbound,
            tcpKeepAliveEnabled = false,
            tcpKeepAliveInterval = null,
            connectTimeout = null
        )

        assertNull(runtime)
        assertEquals(listOf("h2"), OutboundFixer.fix(outbound).network)
        assertEquals(listOf("h2"), outbound.network)
    }

    @Test
    fun testBuildRuntimeHysteria2PreservesCriticalFields() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 443,
            password = "secret",
            upMbps = 100,
            downMbps = 200,
            obfs = ObfsConfig(type = "salamander", password = "obfs-pass"),
            serverPorts = listOf("20000", "20001"),
            hopInterval = "30s",
            disableMtuDiscovery = true,
            brutalDebug = true,
            tls = TlsConfig(enabled = true, serverName = "edge.example.com")
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertEquals("hysteria2", runtime.type)
        assertEquals("secret", runtime.password)
        assertEquals(100, runtime.upMbps)
        assertEquals(200, runtime.downMbps)
        assertEquals("salamander", runtime.obfs?.type)
        assertEquals("obfs-pass", runtime.obfs?.password)
        assertEquals(listOf("20000", "20001"), runtime.serverPorts)
        assertEquals("30s", runtime.hopInterval)
        assertNull(runtime.disableMtuDiscovery)
        assertEquals(true, runtime.brutalDebug)
        assertEquals("edge.example.com", runtime.tls?.serverName)
    }

    @Test
    fun testBuildRuntimeHysteria2OmitsServerPortWhenServerPortsConfigured() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 60000,
            password = "secret",
            serverPorts = listOf("60000-65530"),
            tls = TlsConfig(enabled = true, serverName = "edge.example.com")
        )

        val fixed = OutboundFixer.fix(outbound)
        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(fixed)

        assertNull(runtime.serverPort)
        assertEquals(listOf("60000:65530"), runtime.serverPorts)
    }

    @Test
    fun testFixConvertsHysteriaDashPortRangeToColon() {
        val fixed = OutboundFixer.fix(
            Outbound(
                type = "hysteria2",
                tag = "hy2",
                server = "hy2.example.com",
                serverPorts = listOf("60000-65530", "443", "1000 - 2000")
            )
        )
        assertEquals(listOf("60000:65530", "443", "1000:2000"), fixed.serverPorts)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedHysteriaV1Outbound() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "hysteria", tag = "removed-hy1", server = "hy.example.com", serverPort = 443)
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedShadowsocksOutbound() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "shadowsocks", tag = "removed-ss", server = "ss.example.com", serverPort = 8388)
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildRuntimeHysteria2AddsBootstrapDomainResolverForHostnames() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 443,
            password = "secret"
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertEquals("dns-bootstrap", runtime.domainResolver?.server)
    }

    @Test
    fun testBuildRuntimeHysteria2PreservesExistingDomainResolver() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 443,
            password = "secret",
            domainResolver = DomainResolveConfig(server = "custom-bootstrap", strategy = "prefer_ipv4")
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertEquals("custom-bootstrap", runtime.domainResolver?.server)
        assertEquals("prefer_ipv4", runtime.domainResolver?.strategy)
    }

    @Test
    fun testBuildRuntimeHysteria2DoesNotAddBootstrapDomainResolverForIpLiteral() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "1.2.3.4",
            serverPort = 443,
            password = "secret"
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertNull(runtime.domainResolver)
    }

    @Test
    fun testBuildRuntimeHysteria2KeepsBandwidthUnsetWhenMissing() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 443,
            password = "secret"
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertNull(runtime.upMbps)
        assertNull(runtime.downMbps)
    }

    @Test
    fun testBuildRuntimeHysteria2DoesNotInjectTcpFields() {
        val outbound = Outbound(
            type = "hysteria2",
            tag = "hy2-node",
            server = "hy2.example.com",
            serverPort = 443,
            password = "secret"
        )

        val runtime = OutboundFixer.buildRuntimeHysteriaOutbound(outbound)

        assertNull(runtime.tcpKeepAlive)
        assertNull(runtime.tcpKeepAliveInterval)
        assertNull(runtime.connectTimeout)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedTuicOutboundWhenDisableSniEnabled() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "tuic", tag = "removed-tuic", server = "tuic.example.com", serverPort = 443)
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedTuicOutboundWhenDisableSniDisabled() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "tuic", tag = "removed-tuic", server = "tuic.example.com", serverPort = 443)
        )

        assertNull(runtime)
    }

    @Test
    fun testFixPreservesOfficialUrlTestWithoutDefault() {
        val outbound = Outbound(
            type = "urltest",
            tag = "P:HK#AUTO",
            outbounds = listOf("node-a", "node-b"),
            default = "node-b",
            url = "https://www.gstatic.com/generate_204",
            interval = "10m",
            tolerance = 50,
            idleTimeout = "30m"
        )

        val fixed = OutboundFixer.fix(outbound)

        assertEquals("urltest", fixed.type)
        assertEquals(listOf("node-a", "node-b"), fixed.outbounds)
        assertNull(fixed.default)
        assertEquals("https://www.gstatic.com/generate_204", fixed.url)
        assertEquals("10m", fixed.interval)
        assertEquals(50, fixed.tolerance)
        assertEquals("30m", fixed.idleTimeout)
    }

    @Test
    fun testBuildForRuntimeKeepsOfficialUrlTestWithoutDefault() {
        val outbound = Outbound(
            type = "urltest",
            tag = "manual-auto",
            outbounds = listOf("node-a", "node-b"),
            default = "node-b",
            url = "https://www.gstatic.com/generate_204",
            interval = "10m",
            tolerance = 50,
            idleTimeout = "30m"
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals("urltest", runtime?.type)
        assertEquals(listOf("node-a", "node-b"), runtime?.outbounds)
        assertNull(runtime?.default)
        assertEquals("https://www.gstatic.com/generate_204", runtime?.url)
        assertEquals("10m", runtime?.interval)
        assertEquals(50, runtime?.tolerance)
        assertEquals("30m", runtime?.idleTimeout)
    }

    @Test
    fun runtimeRejectsEmptySelectorAndUrlTestInsteadOfFallingBackToDirect() {
        listOf("selector", "urltest", "url-test").forEach { type ->
            val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
                Outbound(type = type, tag = "empty-$type", outbounds = emptyList())
            )

            assertNull(runtime)
        }
    }

    @Test
    fun testBuildForRuntimePreservesSupportedVlessEncryption() {
        val outbound = Outbound(
            type = "vless",
            tag = "encrypted-vless",
            server = "vless.example.com",
            serverPort = 443,
            uuid = "uuid",
            flow = "xtls-rprx-vision",
            encryption = "mlkem768x25519plus.native.0rtt.sample"
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("mlkem768x25519plus.native.0rtt.sample", runtime?.encryption)
        assertNull(runtime?.flow)
    }

    @Test
    fun testBuildForRuntimeRemovesCompatibleVlessNoneEncryption() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "vless",
                tag = "vless-none-encryption",
                server = "vless.example.com",
                serverPort = 443,
                uuid = "uuid",
                encryption = "none"
            )
        )

        assertNotNull(runtime)
        assertNull(runtime?.encryption)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedVmessOutbound() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "vmess", tag = "removed-vmess", server = "vmess.example.com", serverPort = 443)
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimePreservesExplicitlyDisabledVlessPacketEncoding() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "vless",
                tag = "vless-disabled-packet-encoding",
                server = "vless.example.com",
                serverPort = 443,
                uuid = "uuid",
                packetEncoding = ""
            )
        )

        assertEquals("", runtime?.packetEncoding)
    }

    @Test
    fun testBuildForRuntimeSupportsVlessXhttpTransport() {
        val headers = mapOf(
            "User-Agent" to "MuBox/1.2.1",
            "X-Test" to "yes"
        )
        val outbound = Outbound(
            type = "vless",
            tag = "xhttp-node",
            server = "xhttp.example.com",
            serverPort = 443,
            uuid = "uuid",
            transport = TransportConfig(type = "xhttp", path = "/x", headers = headers)
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("xhttp", runtime?.transport?.type)
        assertEquals("/x", runtime?.transport?.path)
        assertEquals(headers, runtime?.transport?.headers)
    }

    @Test
    fun testBuildForRuntimeCanonicalizesVlessSplitHttpTransport() {
        val outbound = Outbound(
            type = "vless",
            tag = "xhttp-node",
            server = "xhttp.example.com",
            serverPort = 443,
            uuid = "uuid",
            packetEncoding = "xudp",
            transport = TransportConfig(type = "splithttp", path = "/x")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("xhttp", runtime?.transport?.type)
        assertEquals("/x", runtime?.transport?.path)
    }

    @Test
    fun testBuildForRuntimePreservesPrivateEncryptionWithVlessWebSocket() {
        val outbound = Outbound(
            type = "vless",
            tag = "encrypted-ws-node",
            server = "34.150.59.170",
            serverPort = 39797,
            uuid = "b6fd6867-c239-4d95-8a98-cb036d34fc21",
            encryption = "mlkem768x25519plus.native.0rtt.sample",
            transport = TransportConfig(type = "ws", path = "/b6fd6867-c239-4d95-8a98-cb036d34fc21-vw")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("mlkem768x25519plus.native.0rtt.sample", runtime?.encryption)
        assertEquals("ws", runtime?.transport?.type)
    }

    @Test
    fun testBuildForRuntimeKeepsExplicitPacketEncodingWithVlessNoneEncryption() {
        val outbound = Outbound(
            type = "vless",
            tag = "encrypted-ws-node",
            server = "34.150.59.170",
            serverPort = 39797,
            uuid = "b6fd6867-c239-4d95-8a98-cb036d34fc21",
            packetEncoding = "xudp",
            encryption = "none",
            transport = TransportConfig(type = "ws", path = "/b6fd6867-c239-4d95-8a98-cb036d34fc21-vw")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals("xudp", runtime?.packetEncoding)
        assertEquals("ws", runtime?.transport?.type)
        assertNull(runtime?.encryption)
    }

    @Test
    fun testBuildForRuntimeSupportsRealityVisionXhttp() {
        val outbound = Outbound(
            type = "vless",
            tag = "reality-xhttp-node",
            server = "35.194.192.123",
            serverPort = 13324,
            uuid = "2edd765b-a895-46ab-a01c-c4719947546b",
            flow = "xtls-rprx-vision",
            packetEncoding = "xudp",
            tls = TlsConfig(
                enabled = true,
                serverName = "apple.com",
                reality = RealityConfig(
                    enabled = true,
                    publicKey = "HBnrh72W2LW-zJygpN_H0Kw5fO7kIWhw5Bd-8ieVGj0",
                    shortId = "94c5638d"
                ),
                utls = UtlsConfig(enabled = true, fingerprint = "chrome")
            ),
            transport = TransportConfig(
                type = "xhttp",
                path = "/2edd765b-a895-46ab-a01c-c4719947546b-xh"
            )
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("xhttp", runtime?.transport?.type)
        assertEquals("h2", runtime?.tls?.alpn?.single())
    }

    @Test
    fun testBuildForRuntimePreservesExplicitXhttpAlpn() {
        val outbound = Outbound(
            type = "vless",
            tag = "reality-xhttp-node",
            server = "35.194.192.123",
            serverPort = 13324,
            uuid = "2edd765b-a895-46ab-a01c-c4719947546b",
            flow = "xtls-rprx-vision",
            packetEncoding = "xudp",
            tls = TlsConfig(
                enabled = true,
                serverName = "apple.com",
                alpn = listOf("http/1.1"),
                reality = RealityConfig(
                    enabled = true,
                    publicKey = "HBnrh72W2LW-zJygpN_H0Kw5fO7kIWhw5Bd-8ieVGj0",
                    shortId = "94c5638d"
                ),
                utls = UtlsConfig(enabled = true, fingerprint = "chrome")
            ),
            transport = TransportConfig(
                type = "xhttp",
                path = "/2edd765b-a895-46ab-a01c-c4719947546b-xh"
            )
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNotNull(runtime)
        assertEquals("xhttp", runtime?.transport?.type)
        assertEquals(listOf("http/1.1"), runtime?.tls?.alpn)
    }

    @Test
    fun testBuildForRuntimeKeepsVlessHttpTransport() {
        val outbound = Outbound(
            type = "vless",
            tag = "vless-http-node",
            server = "18.225.57.7",
            serverPort = 32721,
            uuid = "c31a559b-8285-4b11-db99-d1edfc2b2b70",
            transport = TransportConfig(type = "http")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals("vless", runtime?.type)
        assertEquals("http", runtime?.transport?.type)
    }

    @Test
    fun testBuildForRuntimeKeepsHttpOutboundTopLevelPathAndHeaders() {
        val outbound = Outbound(
            type = "http",
            tag = "http-node",
            server = "proxy.example.com",
            serverPort = 443,
            username = "user",
            password = "pass",
            path = "/proxy",
            headers = mapOf("User-Agent" to "MuBox")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals("http", runtime?.type)
        assertEquals("/proxy", runtime?.path)
        assertEquals("MuBox", runtime?.headers?.get("User-Agent"))
        assertNull(runtime?.transport)
    }

    @Test
    fun testBuildForRuntimeDoesNotConvertOfficialNetworkToTransport() {
        val outbound = Outbound(
            type = "vless",
            tag = "udp-only",
            server = "vless.example.com",
            serverPort = 443,
            uuid = "uuid",
            network = listOf("udp")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals(listOf("udp"), runtime?.network)
        assertNull(runtime?.transport)
    }

    @Test
    fun testBuildForRuntimeRejectsUnknownV2RayTransportType() {
        val outbound = Outbound(
            type = "trojan",
            tag = "invalid-transport",
            server = "trojan.example.com",
            serverPort = 443,
            password = "secret",
            transport = TransportConfig(type = "h3")
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeValidatesWebSocketEarlyDataUInt32Range() {
        fun runtime(maxEarlyData: Long): Outbound? {
            return OutboundFixer.buildForRuntimeWithDialConfigForTest(
                Outbound(
                    type = "vless",
                    tag = "ws-$maxEarlyData",
                    server = "vless.example.com",
                    serverPort = 443,
                    uuid = "uuid",
                    transport = TransportConfig(type = "ws", maxEarlyData = maxEarlyData)
                )
            )
        }

        assertEquals(4_294_967_295L, runtime(4_294_967_295L)?.transport?.maxEarlyData)
        assertNull(runtime(4_294_967_296L))
        assertNull(runtime(-1L))
    }

    @Test
    fun testBuildForRuntimeMigratesWebSocketEarlyDataFromPath() {
        fun runtime(path: String): Outbound? {
            return OutboundFixer.buildForRuntimeWithDialConfigForTest(
                Outbound(
                    type = "trojan",
                    tag = "ws-path-early-data",
                    server = "trojan.example.com",
                    serverPort = 443,
                    password = "secret",
                    tls = TlsConfig(enabled = true),
                    transport = TransportConfig(type = "ws", path = path)
                )
            )
        }

        val valid = runtime("/ws?foo=bar&ed=2048")
        assertEquals("/ws?foo=bar", valid?.transport?.path)
        assertEquals(2048L, valid?.transport?.maxEarlyData)
        assertEquals("Sec-WebSocket-Protocol", valid?.transport?.earlyDataHeaderName)
        assertNull(runtime("/ws?ed=4294967296"))
        assertNull(runtime("/ws?ed=-1"))
    }

    @Test
    fun testBuildForRuntimeRejectsQuicWithoutTls() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "vmess",
                tag = "quic-without-tls",
                server = "vmess.example.com",
                serverPort = 443,
                uuid = "uuid",
                security = "auto",
                transport = TransportConfig(type = "quic")
            )
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeCleansFieldsOutsideTransportSchema() {
        fun runtime(type: String): TransportConfig? {
            return OutboundFixer.buildForRuntimeWithDialConfigForTest(
                Outbound(
                    type = "vless",
                    tag = "transport-$type",
                    server = "vless.example.com",
                    serverPort = 443,
                    uuid = "uuid",
                    tls = TlsConfig(enabled = true),
                    transport = TransportConfig(
                        type = type,
                        path = "/path",
                        method = "GET",
                        headers = mapOf("Host" to "header.example.com", "X-Test" to "value"),
                        serviceName = "service",
                        host = listOf("h1.example.com", "h2.example.com"),
                        idleTimeout = "10s",
                        pingTimeout = "5s",
                        permitWithoutStream = true,
                        earlyDataHeaderName = "X-Early-Data",
                        maxEarlyData = 2048L
                    )
                )
            )?.transport
        }

        val http = runtime("h2")
        assertEquals("http", http?.type)
        assertEquals("GET", http?.method)
        assertEquals(listOf("h1.example.com", "h2.example.com"), http?.host)
        assertNull(http?.serviceName)
        assertNull(http?.permitWithoutStream)
        assertNull(http?.earlyDataHeaderName)
        assertNull(http?.maxEarlyData)

        val ws = runtime("ws")
        assertEquals("ws", ws?.type)
        assertEquals("/path", ws?.path)
        assertEquals(2048L, ws?.maxEarlyData)
        assertNull(ws?.method)
        assertNull(ws?.serviceName)
        assertNull(ws?.host)
        assertNull(ws?.idleTimeout)
        assertNull(ws?.pingTimeout)
        assertNull(ws?.permitWithoutStream)

        assertEquals(TransportConfig(type = "quic"), runtime("quic"))

        val grpc = runtime("grpc")
        assertEquals("service", grpc?.serviceName)
        assertEquals("10s", grpc?.idleTimeout)
        assertEquals("5s", grpc?.pingTimeout)
        assertEquals(true, grpc?.permitWithoutStream)
        assertNull(grpc?.path)
        assertNull(grpc?.method)
        assertNull(grpc?.headers)
        assertNull(grpc?.host)
        assertNull(grpc?.earlyDataHeaderName)
        assertNull(grpc?.maxEarlyData)

        val httpUpgrade = runtime("httpupgrade")
        assertEquals(listOf("h1.example.com"), httpUpgrade?.host)
        assertEquals("value", httpUpgrade?.headers?.get("X-Test"))
        assertFalse(httpUpgrade?.headers?.containsKey("Host") == true)
        assertNull(httpUpgrade?.method)
        assertNull(httpUpgrade?.serviceName)
        assertNull(httpUpgrade?.idleTimeout)
        assertNull(httpUpgrade?.pingTimeout)
        assertNull(httpUpgrade?.permitWithoutStream)
        assertNull(httpUpgrade?.earlyDataHeaderName)
        assertNull(httpUpgrade?.maxEarlyData)
    }

    @Test
    fun testBuildForRuntimeRejectsRemovedNaiveQuicOutbound() {
        val outbound = Outbound(
            type = "naive",
            tag = "naive-quic",
            server = "naive.example.com",
            serverPort = 443,
            username = "user",
            password = "pass",
            network = listOf("quic"),
            quic = true,
            quicCongestionControl = "bbr",
            tls = TlsConfig(
                enabled = true,
                serverName = "naive.example.com",
                insecure = true,
                alpn = listOf("h3"),
                utls = UtlsConfig(enabled = true, fingerprint = "chrome"),
                reality = RealityConfig(enabled = true, publicKey = "key")
            )
        )

        assertNull(OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound = outbound))
        assertEquals(true, outbound.quic)
        assertEquals(listOf("quic"), outbound.network)
    }

    @Test
    fun testBuildForRuntimeRejectsRemovedWireGuardOutbound() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "wireguard", tag = "legacy-wireguard")
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeDropsRemovedSshOutbound() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(type = "ssh", tag = "removed-ssh", server = "ssh.example.com", serverPort = 22)
        )

        assertNull(runtime)
    }

    @Test
    fun testBuildForRuntimeDoesNotOverwriteExplicitWebSocketSni() {
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "vless",
                tag = "ws-explicit-sni",
                server = "edge.example.com",
                serverPort = 443,
                uuid = "uuid",
                tls = TlsConfig(enabled = true, serverName = "edge.example.com"),
                transport = TransportConfig(
                    type = "ws",
                    path = "/ws",
                    headers = mapOf("Host" to "cdn.example.com")
                )
            )
        )

        assertEquals("edge.example.com", runtime?.tls?.serverName)
    }

    @Test
    fun testBuildForRuntimeMigratesHttpUpgradeHostHeaderWithoutOverwritingSni() {
        val outbound = Outbound(
            type = "vless",
            tag = "legacy-httpupgrade-node",
            server = "edge.example.com",
            serverPort = 443,
            uuid = "uuid",
            tls = TlsConfig(enabled = true, serverName = "edge.example.com"),
            transport = TransportConfig(
                type = "httpupgrade",
                path = "/up",
                headers = mapOf(
                    "Host" to "cdn.example.com",
                    "User-Agent" to "custom-agent"
                )
            )
        )

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)

        assertEquals("httpupgrade", runtime?.transport?.type)
        assertEquals("/up", runtime?.transport?.path)
        assertEquals(listOf("cdn.example.com"), runtime?.transport?.host)
        assertFalse(runtime?.transport?.headers?.containsKey("Host") == true)
        assertEquals("custom-agent", runtime?.transport?.headers?.get("User-Agent"))
        assertEquals("edge.example.com", runtime?.tls?.serverName)
    }

    @Test
    fun testFixPreservesOuterSelectorDefaultForRouteGroup() {
        val outbound = Outbound(
            type = "selector",
            tag = "P:HK",
            outbounds = listOf("P:HK#AUTO", "PROXY"),
            default = "P:HK#AUTO"
        )

        val fixed = OutboundFixer.fix(outbound)

        assertEquals("selector", fixed.type)
        assertEquals(listOf("P:HK#AUTO", "PROXY"), fixed.outbounds)
        assertEquals("P:HK#AUTO", fixed.default)
    }

    @Test
    fun testFixPreservesNonRouteGroupUrlTest() {
        val outbound = Outbound(
            type = "urltest",
            tag = "manual-auto",
            outbounds = listOf("node-a", "node-b"),
            url = "https://example.com/test",
            interval = "5m",
            tolerance = 10
        )

        val fixed = OutboundFixer.fix(outbound)

        assertEquals("urltest", fixed.type)
        assertEquals(listOf("node-a", "node-b"), fixed.outbounds)
        assertNull(fixed.default)
        assertEquals("https://example.com/test", fixed.url)
        assertEquals("5m", fixed.interval)
        assertEquals(10, fixed.tolerance)
        assertEquals("15m", fixed.idleTimeout)
    }

    @Test
    fun testFixRaisesUrlTestIdleTimeoutWhenSmallerThanInterval() {
        val fixed = OutboundFixer.fix(
            Outbound(
                type = "urltest",
                tag = "auto",
                outbounds = listOf("a", "b"),
                interval = "10m",
                idleTimeout = "1m"
            )
        )

        assertEquals("10m", fixed.interval)
        assertEquals("30m", fixed.idleTimeout)
    }

    @Test
    fun testXhttpTransportConfigJsonRoundTripMatchesGoFieldNames() {
        // The JSON field names here must match Go V2RayXHTTPOptions exactly,
        // otherwise the kernel silently drops the field.
        val transport = TransportConfig(
            type = "xhttp",
            path = "/mubox",
            host = listOf("example.com"),
            mode = "stream-one",
            headers = mapOf("X-Custom" to "one"),
            scMaxEachPostBytes = 65536L,
            scMinPostsIntervalMs = 30L,
            scMaxBufferedPosts = 16L,
            xPaddingBytes = "100-200",
            noGRPCHeader = true,
            noSSEHeader = true
        )

        val json = Gson().toJson(transport)
        val obj = JsonParser.parseString(json).asJsonObject
        assertEquals("xhttp", obj.get("type").asString)
        assertEquals("/mubox", obj.get("path").asString)
        assertEquals("example.com", obj.get("host").asString)
        assertEquals("stream-one", obj.get("mode").asString)
        assertEquals("one", obj.getAsJsonObject("headers").get("X-Custom").asString)
        assertEquals(65536L, obj.get("sc_max_each_post_bytes").asLong)
        assertEquals(30L, obj.get("sc_min_posts_interval_ms").asLong)
        assertEquals(16L, obj.get("sc_max_buffered_posts").asLong)
        assertEquals("100-200", obj.get("x_padding_bytes").asString)
        assertTrue(obj.get("no_grpc_header").asBoolean)
        assertTrue(obj.get("no_sse_header").asBoolean)

        val decoded = Gson().fromJson(json, TransportConfig::class.java)
        assertEquals("xhttp", decoded.type)
        assertEquals("/mubox", decoded.path)
        assertEquals(listOf("example.com"), decoded.host)
        assertEquals("stream-one", decoded.mode)
        assertEquals(mapOf("X-Custom" to "one"), decoded.headers)
        assertEquals(65536L, decoded.scMaxEachPostBytes)
        assertEquals(30L, decoded.scMinPostsIntervalMs)
        assertEquals(16L, decoded.scMaxBufferedPosts)
        assertEquals("100-200", decoded.xPaddingBytes)
        assertEquals(true, decoded.noGRPCHeader)
        assertEquals(true, decoded.noSSEHeader)
    }

    @Test
    fun testFixAndRuntimePreserveAllXhttpFields() {
        val headers = mapOf("X-Custom" to "one")
        val outbound = Outbound(
            type = "vless",
            tag = "xhttp-full",
            server = "xhttp.example.com",
            serverPort = 443,
            uuid = "uuid",
            transport = TransportConfig(
                type = "xhttp",
                path = "/mubox",
                host = listOf("example.com"),
                mode = "stream-one",
                headers = headers,
                scMaxEachPostBytes = 65536L,
                scMinPostsIntervalMs = 30L,
                scMaxBufferedPosts = 16L,
                xPaddingBytes = "100-200",
                noGRPCHeader = true,
                noSSEHeader = true
            )
        )

        val fixed = OutboundFixer.fix(outbound)
        assertEquals("stream-one", fixed.transport?.mode)
        assertEquals(65536L, fixed.transport?.scMaxEachPostBytes)
        assertEquals(30L, fixed.transport?.scMinPostsIntervalMs)
        assertEquals(16L, fixed.transport?.scMaxBufferedPosts)
        assertEquals("100-200", fixed.transport?.xPaddingBytes)
        assertEquals(true, fixed.transport?.noGRPCHeader)
        assertEquals(true, fixed.transport?.noSSEHeader)
        assertEquals(headers, fixed.transport?.headers)
        assertEquals(listOf("example.com"), fixed.transport?.host)

        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(outbound)
        assertNotNull(runtime)
        assertEquals("xhttp", runtime?.transport?.type)
        assertEquals("stream-one", runtime?.transport?.mode)
        assertEquals(65536L, runtime?.transport?.scMaxEachPostBytes)
        assertEquals(30L, runtime?.transport?.scMinPostsIntervalMs)
        assertEquals(16L, runtime?.transport?.scMaxBufferedPosts)
        assertEquals("100-200", runtime?.transport?.xPaddingBytes)
        assertEquals(true, runtime?.transport?.noGRPCHeader)
        assertEquals(true, runtime?.transport?.noSSEHeader)
        assertEquals(headers, runtime?.transport?.headers)
    }

    @Test
    fun testFixPreservesXhttpModeAutoAndEmpty() {
        val auto = OutboundFixer.fix(
            Outbound(
                type = "vless",
                tag = "xhttp-auto",
                server = "xhttp.example.com",
                serverPort = 443,
                uuid = "uuid",
                transport = TransportConfig(type = "xhttp", path = "/mubox", mode = "auto")
            )
        )
        // "auto" is preserved for the kernel's EffectiveMode; the App does
        // not resolve it.
        assertEquals("auto", auto.transport?.mode)

        val empty = OutboundFixer.fix(
            Outbound(
                type = "vless",
                tag = "xhttp-empty",
                server = "xhttp.example.com",
                serverPort = 443,
                uuid = "uuid",
                transport = TransportConfig(type = "splithttp", path = "/mubox")
            )
        )
        assertEquals("xhttp", empty.transport?.type)
        // An XHTTP node without an explicit mode defaults to "auto".
        assertEquals("auto", empty.transport?.mode)
    }

    @Test
    fun testBuildForRuntimePreservesMultiDetours() {
        // P0 回归：多选前置 detours 经白名单重建后不得丢失。
        val runtime = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "socks",
                tag = "exit-socks",
                server = "exit.example.com",
                serverPort = 1080,
                detours = listOf("profile-a::entry-1", "profile-a::entry-2", "entry-3")
            )
        )
        assertNotNull(runtime)
        assertEquals(
            listOf("profile-a::entry-1", "profile-a::entry-2", "entry-3"),
            runtime?.detours
        )
        assertTrue(runtime!!.effectiveDetourRefs().isNotEmpty())
        assertEquals(3, runtime.effectiveDetourRefs().size)
    }

    @Test
    fun testBuildForRuntimePreservesGroupDetours() {
        // selector/urltest 提前返回分支同样保留 detour/detours（生成侧校验用）。
        val selector = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "selector",
                tag = "group",
                outbounds = listOf("a", "b"),
                detours = listOf("entry-1", "entry-2")
            )
        )
        assertEquals(listOf("entry-1", "entry-2"), selector?.detours)
        assertEquals(2, selector!!.effectiveDetourRefs().size)

        val urltest = OutboundFixer.buildForRuntimeWithDialConfigForTest(
            Outbound(
                type = "urltest",
                tag = "auto-group",
                outbounds = listOf("a", "b"),
                detour = "entry-1"
            )
        )
        assertEquals("entry-1", urltest?.detour)
        assertEquals(listOf("entry-1"), urltest!!.effectiveDetourRefs())
    }
}
