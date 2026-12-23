package com.mubox.app.core

import com.mubox.app.model.Outbound
import com.mubox.app.model.PingResultCode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class LatencyProbeTest {

    @Test
    fun urlTestUsesCoreDelayEndpointAndBearerToken() {
        val probe = serveCoreDelayRequest(
            timeoutMs = LatencyProbe.MAX_CORE_TIMEOUT_MS + 10_000,
            responseStatus = "HTTP/1.1 503 Service Unavailable",
            responseBody = "unavailable"
        )

        assertEquals(-1L, probe.latencyMs)
        assertNull(probe.serverFailure)
        assertNotNull(probe.requestLines)
        val requestLines = requireNotNull(probe.requestLines)
        val requestLine = requestLines.first()
        assertTrue(requestLine.startsWith("GET /proxies/proxy-node/delay?"))
        assertTrue(requestLine.contains("url=https%3A%2F%2Fwww.gstatic.com%2Fgenerate_204"))
        assertTrue(requestLine.endsWith("timeout=${LatencyProbe.MAX_CORE_TIMEOUT_MS} HTTP/1.1"))
        assertTrue(
            requestLines.drop(1).any {
                it.equals("Authorization: Bearer test-secret", ignoreCase = true)
            }
        )
    }

    @Test
    fun urlTestReturnsUnavailableForCoreAuthError() {
        val probe = serveCoreDelayRequest(
            timeoutMs = 1,
            responseStatus = "HTTP/1.1 401 Unauthorized",
            responseBody = "unauthorized"
        )

        // 401 是鉴权/基础设施问题，不能写成节点 timeout（-1）。
        assertEquals(PingResultCode.UNAVAILABLE, probe.latencyMs)
        assertNull(probe.serverFailure)
        assertNotNull(probe.requestLines)
        val requestLines = requireNotNull(probe.requestLines)
        assertTrue(requestLines.first().endsWith("timeout=1 HTTP/1.1"))
    }


    @Test
    fun urlTestReturnsDelayFromCoreSuccessResponse() {
        val probe = serveCoreDelayRequest(
            timeoutMs = 5_000,
            responseStatus = "HTTP/1.1 200 OK",
            responseBody = "{\"delay\":123}"
        )
        assertEquals(123L, probe.latencyMs)
        assertNull(probe.serverFailure)
    }

    @Test
    fun urlTestSuccessWithoutDelayIsUnavailableNotTimeout() {
        val probe = serveCoreDelayRequest(
            timeoutMs = 5_000,
            responseStatus = "HTTP/1.1 200 OK",
            responseBody = "{}"
        )
        assertEquals(PingResultCode.UNAVAILABLE, probe.latencyMs)
    }

    @Test
    fun urlTestUnknownProxyTagIsUnavailableNotTimeout() {
        val probe = serveCoreDelayRequest(
            timeoutMs = 5_000,
            responseStatus = "HTTP/1.1 404 Not Found",
            responseBody = "not found"
        )
        assertEquals(PingResultCode.UNAVAILABLE, probe.latencyMs)
    }

    @Test
    fun dependencyClosureExpandsSelectorAndUrltestMembersRecursively() {
        // detour 指向多选前置 urltest 组：成员及成员的 detour 必须全展开，
        // 旧实现只跟 detour 链，成员缺失导致整批 timeout。
        val exit = Outbound(type = "socks", tag = "exit", detour = "front-group")
        val frontGroup = Outbound(
            type = "urltest",
            tag = "front-group",
            outbounds = listOf("front-a", "front-b"),
            default = "front-a"
        )
        val frontA = Outbound(type = "vless", tag = "front-a", detour = "front-a-detour")
        val frontADetour = Outbound(type = "socks", tag = "front-a-detour")
        val frontB = Outbound(type = "trojan", tag = "front-b")
        val unrelated = Outbound(type = "vless", tag = "unrelated")
        val sources = listOf(exit, frontGroup, frontA, frontADetour, frontB, unrelated)

        val closure = resolveLatencyDependencyClosure(exit, sources).map { it.tag }

        assertEquals(
            listOf("front-group", "front-a", "front-b", "front-a-detour"),
            closure
        )
    }

    @Test
    fun dependencyClosureIsCycleSafeAndSkipsMissingTags() {
        val a = Outbound(type = "selector", tag = "a", outbounds = listOf("b", "missing"))
        val b = Outbound(type = "selector", tag = "b", outbounds = listOf("a"), detour = "a")
        val closure = resolveLatencyDependencyClosure(a, listOf(a, b)).map { it.tag }
        assertEquals(listOf("b"), closure)
    }

    @Test
    fun tcpRaceSucceedsViaLaterAddressWhenFirstIsDead() {
        ServerSocket(0).use { server ->
            val acceptThread = thread(isDaemon = true) {
                runCatching { server.accept().use { } }
            }
            val dead = InetAddress.getByName("10.255.255.1")
            val alive = InetAddress.getByName("127.0.0.1")
            val started = System.nanoTime()
            val latency = runBlocking {
                LatencyProbe.raceTcpConnect(listOf(dead, alive), server.localPort, 5_000)
            }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertTrue("expected positive latency, got $latency", latency > 0)
            // 串行共享预算时死地址会吃掉整个 5s；竞速应在远小于预算内返回。
            assertTrue("race took ${elapsedMs}ms", elapsedMs < 4_000)
            acceptThread.join(2_000)
        }
    }

    @Test
    fun tcpRaceAllRefusedMapsToRefused() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val latency = runBlocking {
            LatencyProbe.raceTcpConnect(
                listOf(InetAddress.getByName("127.0.0.1")),
                closedPort,
                5_000
            )
        }
        assertEquals(PingResultCode.REFUSED, latency)
    }

    private fun serveCoreDelayRequest(
        timeoutMs: Int,
        responseStatus: String,
        responseBody: String
    ): ProbeResult {
        val server = ServerSocket(0)
        val requestLines = AtomicReference<List<String>?>(null)
        val serverFailure = AtomicReference<Throwable?>(null)
        val serverThread = thread(name = "latency-probe-test-server", isDaemon = true) {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val reader = BufferedReader(
                        InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII)
                    )
                    val captured = mutableListOf<String>()
                    captured += reader.readLine() ?: error("No HTTP request line received")
                    while (true) {
                        val header = reader.readLine() ?: break
                        if (header.isEmpty()) break
                        captured += header
                    }
                    requestLines.set(captured)

                    val bodyBytes = responseBody.toByteArray(StandardCharsets.UTF_8)
                    val responseHeaders = (
                        "$responseStatus\r\n" +
                            "Content-Type: text/plain\r\n" +
                            "Content-Length: ${bodyBytes.size}\r\n" +
                            "Connection: close\r\n\r\n"
                        ).toByteArray(StandardCharsets.US_ASCII)
                    socket.getOutputStream().use { output ->
                        output.write(responseHeaders)
                        output.write(bodyBytes)
                        output.flush()
                    }
                }
            } catch (failure: Throwable) {
                serverFailure.set(failure)
            }
        }

        val latencyMs = try {
            runBlocking {
                LatencyProbe.urlTestViaCore(
                    clashPort = server.localPort,
                    clashSecret = "test-secret",
                    outboundTag = "proxy-node",
                    targetUrl = "https://www.gstatic.com/generate_204",
                    timeoutMs = timeoutMs
                )
            }
        } finally {
            server.close()
            serverThread.join(5_000)
        }

        return ProbeResult(latencyMs, requestLines.get(), serverFailure.get())
    }

    private data class ProbeResult(
        val latencyMs: Long,
        val requestLines: List<String>?,
        val serverFailure: Throwable?
    )
}
