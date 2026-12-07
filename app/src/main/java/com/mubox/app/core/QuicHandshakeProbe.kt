package com.mubox.app.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.util.Log
import com.mubox.app.model.Outbound
import com.mubox.app.utils.DefaultNetworkListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * P2: QUIC handshake timing probe.
 *
 * For Hysteria2 and VLESS/Trojan-over-QUIC nodes (the targets
 * [LatencyRoutePolicy.requiresUrlTestForTcpPing] routes to URL Test), a full
 * HTTP round trip measures QUIC handshake + TLS handshake + HTTP GET
 * (~1950ms China-to-UK). A QUIC handshake is the UDP equivalent of a TCP
 * connect: send one Initial packet, time the first server response. That
 * puts HY2 on the same caliber as TCP Ping (~400ms) so the two are
 * directly comparable in the node list.
 *
 * The probe is a minimal, self-contained QUIC client (RFC 9000 / RFC 9001):
 * a TLS 1.3 ClientHello (SNI + ALPN `h3` + QUIC transport parameters) in a
 * CRYPTO frame, sealed with the version-specific Initial keys
 * (HKDF-SHA256 over the version salt + Destination Connection ID,
 * AEAD_AES_128_GCM, AES header protection). Android has no built-in QUIC
 * client, so the Initial is built and sealed by hand. The server response
 * is never decrypted: for timing, only its long header is parsed (the
 * server echoes our SCID as the response DCID).
 *
 * Version negotiation is handled properly (RFC 9000 §6): a v1 Initial that
 * draws a Version Negotiation packet is retried once with v2 (RFC 9369:
 * version 0x6b3343cf, its own 20-byte salt, permuted long-header types,
 * `quicv2` HKDF labels) when the server offers it. The forbidden shortcut
 * of sending a bogus version to provoke a VN reply is never used.
 *
 * On any failure (no response, version negotiation without a known
 * version, timeout) this returns -1 and the caller falls back to the P0
 * App-side HTTP probe ([LatencyProbe.httpTestViaProxy]) instead of
 * recording a timeout.
 *
 * Fragility note (also in the PR body): a QUIC handshake probe is
 * inherently more brittle than TCP Ping or the HTTP probe. A server that
 * rate-limits abnormal Initials, requires a Retry token, or speaks a
 * QUIC version/extension this probe does not know will simply not answer;
 * that is a probe limitation, not a node failure, which is why the HTTP
 * probe remains as the fallback. If on-device verification shows a HY2
 * server that never answers, the fallback is the correct result — do not
 * chase server-specific adapters.
 */
internal object QuicHandshakeProbe {
    private const val TAG = "QuicHandshakeProbe"

    /** QUIC version 1 (RFC 9000). */
    const val QUIC_VERSION_1 = 0x00000001

    /** QUIC version 2 (RFC 9369 §3.1). */
    const val QUIC_VERSION_2 = 0x6b3343cf

    /** Initial salt, QUIC v1 (RFC 9001 §5.2), 20 bytes. */
    private val V1_INITIAL_SALT = hexToBytes("38762cf7f55934b34d179ae6a4c80cadccbb7f0a")

    /** Initial salt, QUIC v2 (RFC 9369 §3.3.1), 20 bytes. */
    private val V2_INITIAL_SALT = hexToBytes("0dede3def700a6db819381be6e269dcbf9bd2ed9")

    /** A client Initial datagram must be at least this large (RFC 9000 §14.1). */
    const val MIN_INITIAL_PACKET_SIZE = 1200

    private const val MAX_RESPONSE_DATAGRAM_SIZE = 4096

    // Long-header Initial type bits (RFC 9000 §17.2 Table 3 / RFC 9369 §3.2).
    private const val V1_INITIAL_TYPE = 0b00
    private const val V2_INITIAL_TYPE = 0b01

    // ---- public entry point ----

    /**
     * Times one QUIC handshake against the outbound's server endpoint,
     * dialed on the physical network (like [LatencyProbe.tcpPing], so a
     * running tunnel can never capture the probe). Returns the round-trip
     * milliseconds, or -1 when the server does not answer.
     *
     * [context] may be null in unit tests; then no network binding is done
     * and the host is resolved with the default resolver.
     */
    suspend fun quicHandshakePing(context: Context?, outbound: Outbound, timeoutMs: Int): Long =
        withContext(Dispatchers.IO) {
            val host = outbound.server?.trim().orEmpty()
            val port = outbound.serverPort ?: -1
            if (host.isEmpty() || port !in 1..65535) return@withContext -1L
            val boundedTimeout = timeoutMs.coerceIn(1, LatencyProbe.MAX_CORE_TIMEOUT_MS)
            val sni = resolveSni(outbound)

            val connectivityManager =
                context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = connectivityManager?.let {
                DefaultNetworkListener.selectBestPhysicalNetwork(it)
            }
            val addresses = try {
                val resolved = if (network != null) {
                    network.getAllByName(host)
                } else {
                    InetAddress.getAllByName(host)
                }
                resolved?.toList().orEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "QUIC probe resolution failed for $host: ${e.message}")
                return@withContext -1L
            }
            if (addresses.isEmpty()) return@withContext -1L

            // IPv4 first, matching the core's prefer_ipv4 caliber; the total
            // time budget is shared across all address attempts.
            val ordered = addresses.sortedBy { if (it is Inet4Address) 0 else 1 }
            val deadlineNanos = System.nanoTime() + boundedTimeout.toLong() * 1_000_000L
            for (address in ordered) {
                val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L).toInt()
                if (remainingMs <= 0) break
                val latency = quicHandshakeOnce(network, address, port, sni, remainingMs)
                if (latency > 0) return@withContext latency
            }
            -1L
        }

    /**
     * The SNI for the QUIC ClientHello: the node's configured TLS server
     * name when present, else the server hostname when it is a domain
     * (the SNI sing-box would use); an IP literal carries no SNI.
     */
    internal fun resolveSni(outbound: Outbound): String? {
        outbound.tls?.serverName?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val server = outbound.server?.trim().orEmpty()
        if (server.isEmpty() || isIpLiteral(server)) return null
        return server
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains(':')) return true // IPv6 literal
        val parts = host.split('.')
        return parts.size == 4 && parts.all { it.isNotEmpty() && it.all { c -> c.isDigit() } }
    }

    /**
     * One handshake attempt against a single resolved address: send a v1
     * Initial, wait for the first server response; on a Version Negotiation
     * that offers v2, retry once with a v2 Initial on the same socket.
     * Returns the handshake milliseconds, or -1.
     */
    private fun quicHandshakeOnce(
        network: Network?,
        address: InetAddress,
        port: Int,
        sni: String?,
        timeoutMs: Int
    ): Long {
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        val random = SecureRandom()
        return try {
            DatagramSocket().use { socket ->
                if (network != null) runCatching { network.bindSocket(socket) }
                var version = QUIC_VERSION_1
                var dcid = ByteArray(8).also { random.nextBytes(it) }
                var scid = ByteArray(8).also { random.nextBytes(it) }
                var initial = buildInitialPacket(
                    version, dcid, scid, buildClientHello(sni, scid, random)
                )
                val started = System.nanoTime()
                socket.send(DatagramPacket(initial, initial.size, InetSocketAddress(address, port)))
                while (true) {
                    val remainingMs = ((deadlineNanos - System.nanoTime()) / 1_000_000L).toInt()
                    if (remainingMs <= 0) return -1L
                    socket.soTimeout = remainingMs
                    val buffer = ByteArray(MAX_RESPONSE_DATAGRAM_SIZE)
                    val received = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(received)
                    } catch (_: SocketTimeoutException) {
                        return -1L
                    }
                    val packet = buffer.copyOf(received.length)
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    when (val response = classifyResponse(packet, scid)) {
                        is QuicResponse.Handshake -> return elapsedMs.coerceAtLeast(1L)
                        is QuicResponse.VersionNegotiation -> {
                            if (version == QUIC_VERSION_1 &&
                                response.versions.contains(QUIC_VERSION_2)
                            ) {
                                // Proper incompatible version negotiation:
                                // retry once with the offered version.
                                version = QUIC_VERSION_2
                                dcid = ByteArray(8).also { random.nextBytes(it) }
                                scid = ByteArray(8).also { random.nextBytes(it) }
                                initial = buildInitialPacket(
                                    version, dcid, scid, buildClientHello(sni, scid, random)
                                )
                                socket.send(
                                    DatagramPacket(
                                        initial, initial.size,
                                        InetSocketAddress(address, port)
                                    )
                                )
                            } else {
                                Log.w(
                                    TAG,
                                    "QUIC probe: server offered no usable version " +
                                        "(${response.versions})"
                                )
                                return -1L
                            }
                        }
                        is QuicResponse.NotOurs -> {
                            // Stray packet (not a QUIC long header for this
                            // connection); keep waiting until the deadline.
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "QUIC probe failed for $address:$port: ${e.message}")
            -1L
        }
    }

    // ---- response classification (header only, no decryption) ----

    internal sealed interface QuicResponse {
        /** A server Initial, Handshake, or Retry packet addressed to us. */
        data object Handshake : QuicResponse

        /** Version Negotiation listing the versions the server supports. */
        data class VersionNegotiation(val versions: List<Int>) : QuicResponse

        /** Not a QUIC long-header packet for this probe; ignore it. */
        data object NotOurs : QuicResponse
    }

    /**
     * Classifies one received datagram by its long header. A server
     * Initial / Handshake / Retry echoes our SCID as its DCID, which is
     * the check that the packet belongs to this probe. A Version
     * Negotiation packet (version 0) carries no connection IDs.
     */
    internal fun classifyResponse(packet: ByteArray, expectedScid: ByteArray): QuicResponse {
        if (packet.size < 6) return QuicResponse.NotOurs
        val firstByte = packet[0].toInt() and 0xFF
        if (firstByte and 0x80 == 0) return QuicResponse.NotOurs // short header
        val version = ByteBuffer.wrap(packet, 1, 4).int
        if (version == 0) {
            val versions = mutableListOf<Int>()
            var offset = 5
            while (offset + 4 <= packet.size) {
                versions += ByteBuffer.wrap(packet, offset, 4).int
                offset += 4
            }
            return QuicResponse.VersionNegotiation(versions)
        }
        // Long-header packet types depend on the version
        // (RFC 9000 §17.2 / RFC 9369 §3.2).
        val initialType: Int
        val handshakeType: Int
        val retryType: Int
        when (version) {
            QUIC_VERSION_1 -> {
                initialType = 0b00
                handshakeType = 0b10
                retryType = 0b11
            }
            QUIC_VERSION_2 -> {
                initialType = 0b01
                handshakeType = 0b11
                retryType = 0b00
            }
            else -> return QuicResponse.NotOurs
        }
        val type = (firstByte ushr 4) and 0x03
        if (type != initialType && type != handshakeType && type != retryType) {
            return QuicResponse.NotOurs // 0-RTT or unknown; not a handshake reply
        }
        var offset = 5
        if (offset >= packet.size) return QuicResponse.NotOurs
        val dcidLen = packet[offset++].toInt() and 0xFF
        if (dcidLen > 20 || offset + dcidLen > packet.size) return QuicResponse.NotOurs
        val dcid = packet.copyOfRange(offset, offset + dcidLen)
        if (!dcid.contentEquals(expectedScid)) return QuicResponse.NotOurs
        return QuicResponse.Handshake
    }

    // ---- HKDF (RFC 5869) + HKDF-Expand-Label (RFC 8446 §7.1) ----

    internal fun hkdfExtract(salt: ByteArray, ikm: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(salt, "HmacSHA256"))
        return mac.doFinal(ikm)
    }

    internal fun hkdfExpand(prk: ByteArray, info: ByteArray, length: Int): ByteArray {
        require(length in 1..32) { "hkdfExpand only supports a single HMAC block (length <= 32)" }
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info)
        mac.update(0x01)
        return mac.doFinal().copyOf(length)
    }

    internal fun hkdfExpandLabel(
        secret: ByteArray,
        label: String,
        context: ByteArray,
        length: Int
    ): ByteArray {
        val fullLabel = ("tls13 " + label).toByteArray(Charsets.US_ASCII)
        val info = ByteBuffer.allocate(2 + 1 + fullLabel.size + 1 + context.size)
            .putShort(length.toShort())
            .put(fullLabel.size.toByte())
            .put(fullLabel)
            .put(context.size.toByte())
            .put(context)
            .array()
        return hkdfExpand(secret, info, length)
    }

    internal data class InitialKeys(val key: ByteArray, val iv: ByteArray, val hp: ByteArray)

    /** The version-specific Initial salt (RFC 9001 §5.2 / RFC 9369 §3.3.1). */
    internal fun initialSalt(version: Int): ByteArray = when (version) {
        QUIC_VERSION_1 -> V1_INITIAL_SALT
        QUIC_VERSION_2 -> V2_INITIAL_SALT
        else -> throw IllegalArgumentException("Unsupported QUIC version: $version")
    }

    /** The HKDF key-label prefix: "quic" for v1, "quicv2" for v2 (RFC 9369 §3.3.2). */
    internal fun keyLabelPrefix(version: Int): String = when (version) {
        QUIC_VERSION_1 -> "quic"
        QUIC_VERSION_2 -> "quicv2"
        else -> throw IllegalArgumentException("Unsupported QUIC version: $version")
    }

    /** Initial secret = HKDF-Extract(salt, DCID) (RFC 9001 §5.2). */
    internal fun deriveInitialSecret(version: Int, dcid: ByteArray): ByteArray =
        hkdfExtract(initialSalt(version), dcid)

    /**
     * Client Initial keys (RFC 9001 §5.2): the "client in" secret, then
     * key / iv / hp via HKDF-Expand-Label. The "client in" / "server in"
     * labels are version-independent; only the key labels gain the v2
     * prefix.
     */
    internal fun deriveInitialKeys(version: Int, dcid: ByteArray): InitialKeys {
        val prefix = keyLabelPrefix(version)
        val clientSecret = hkdfExpandLabel(deriveInitialSecret(version, dcid), "client in", byteArrayOf(), 32)
        return InitialKeys(
            key = hkdfExpandLabel(clientSecret, "$prefix key", byteArrayOf(), 16),
            iv = hkdfExpandLabel(clientSecret, "$prefix iv", byteArrayOf(), 12),
            hp = hkdfExpandLabel(clientSecret, "$prefix hp", byteArrayOf(), 16)
        )
    }

    /** Server Initial keys (same derivation with the "server in" secret). */
    internal fun deriveServerInitialKeys(version: Int, dcid: ByteArray): InitialKeys {
        val prefix = keyLabelPrefix(version)
        val serverSecret = hkdfExpandLabel(deriveInitialSecret(version, dcid), "server in", byteArrayOf(), 32)
        return InitialKeys(
            key = hkdfExpandLabel(serverSecret, "$prefix key", byteArrayOf(), 16),
            iv = hkdfExpandLabel(serverSecret, "$prefix iv", byteArrayOf(), 12),
            hp = hkdfExpandLabel(serverSecret, "$prefix hp", byteArrayOf(), 16)
        )
    }

    // ---- QUIC varint (RFC 9000 §16) ----

    internal fun quicVarint(value: Long): ByteArray {
        require(value >= 0) { "QUIC varint must not be negative" }
        return when {
            value < 64 -> byteArrayOf(value.toByte())
            value < 16384 -> byteArrayOf(
                (0x40 or (value ushr 8)).toByte(),
                value.toByte()
            )
            value < 1073741824 -> byteArrayOf(
                (0x80 or (value ushr 24)).toByte(),
                (value ushr 16).toByte(),
                (value ushr 8).toByte(),
                value.toByte()
            )
            else -> {
                val out = ByteArray(8)
                out[0] = (0xC0 or (value ushr 56)).toByte()
                for (i in 1 until 8) out[i] = (value ushr (8 * (7 - i))).toByte()
                out
            }
        }
    }

    /** Reads a QUIC varint at [offset]; returns (value, encoded length) or null. */
    internal fun readQuicVarint(bytes: ByteArray, offset: Int): Pair<Long, Int>? {
        if (offset >= bytes.size) return null
        val first = bytes[offset].toInt() and 0xFF
        val length = 1 shl (first ushr 6)
        if (offset + length > bytes.size) return null
        var value = (first and 0x3F).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (bytes[offset + i].toInt() and 0xFF).toLong()
        }
        return value to length
    }

    // ---- TLS 1.3 ClientHello (RFC 8446) with QUIC transport parameters ----

    internal fun buildClientHello(sni: String?, scid: ByteArray, random: SecureRandom): ByteArray {
        val randomBytes = ByteArray(32).also { random.nextBytes(it) }
        val keyShare = ByteArray(32).also { random.nextBytes(it) }
        return buildClientHello(sni, scid, randomBytes, keyShare)
    }

    /**
     * Minimal TLS 1.3 ClientHello for a QUIC handshake: SNI, supported
     * groups (x25519 first), signature algorithms, TLS 1.3, ALPN `h3`,
     * an x25519 key share (32 random bytes are a valid u-coordinate; the
     * handshake is never completed, only the server's first response is
     * timed), the QUIC transport parameters extension (0x39, RFC 9000
     * §18 / RFC 9001 §8.2), and psk_dhe_ke. Deterministic given
     * [randomBytes] / [keyShare] so tests can reproduce it.
     */
    internal fun buildClientHello(
        sni: String?,
        scid: ByteArray,
        randomBytes: ByteArray,
        keyShare: ByteArray
    ): ByteArray {
        require(randomBytes.size == 32) { "ClientHello random must be 32 bytes" }
        require(keyShare.size == 32) { "x25519 key share must be 32 bytes" }
        val extensions = ByteArrayOutputStream()
        if (sni != null) {
            val hostBytes = sni.toByteArray(Charsets.US_ASCII)
            val entry = ByteArrayOutputStream()
            entry.write(0) // name_type = host_name
            entry.write((hostBytes.size ushr 8) and 0xFF)
            entry.write(hostBytes.size and 0xFF)
            entry.write(hostBytes)
            val entryBytes = entry.toByteArray()
            val list = ByteArrayOutputStream()
            list.write((entryBytes.size ushr 8) and 0xFF)
            list.write(entryBytes.size and 0xFF)
            list.write(entryBytes)
            writeExtension(extensions, 0x0000, list.toByteArray())
        }
        // supported_groups (0x000a): x25519, secp256r1, secp384r1
        writeExtension(
            extensions, 0x000a,
            byteArrayOf(0x00, 0x06, 0x00, 0x1d, 0x00, 0x17, 0x00, 0x18)
        )
        // signature_algorithms (0x000d)
        writeExtension(
            extensions, 0x000d,
            byteArrayOf(
                0x00, 0x0e, 0x04, 0x03, 0x05, 0x03, 0x06, 0x03,
                0x02, 0x03, 0x08, 0x04, 0x08, 0x05, 0x08, 0x06
            )
        )
        // supported_versions (0x002b): TLS 1.3
        writeExtension(extensions, 0x002b, byteArrayOf(0x02, 0x03, 0x04))
        // ALPN (0x0010): "h3"
        writeExtension(extensions, 0x0010, byteArrayOf(0x00, 0x03, 0x02, 0x68, 0x33))
        // key_share (0x0033): x25519
        val keyShareExt = ByteArrayOutputStream()
        keyShareExt.write(0x00)
        keyShareExt.write(0x24) // client_shares length = 36
        keyShareExt.write(0x00)
        keyShareExt.write(0x1d) // group x25519
        keyShareExt.write(0x00)
        keyShareExt.write(0x20) // key_exchange length = 32
        keyShareExt.write(keyShare)
        writeExtension(extensions, 0x0033, keyShareExt.toByteArray())
        // quic_transport_parameters (0x0039)
        writeExtension(extensions, 0x0039, buildQuicTransportParameters(scid))
        // psk_key_exchange_modes (0x002d): psk_dhe_ke
        writeExtension(extensions, 0x002d, byteArrayOf(0x01, 0x01))

        val extBytes = extensions.toByteArray()
        val body = ByteArrayOutputStream()
        body.write(0x03)
        body.write(0x03) // legacy_version TLS 1.2
        body.write(randomBytes)
        body.write(0x00) // session_id length
        body.write(0x00)
        body.write(0x06) // cipher_suites length
        body.write(0x13)
        body.write(0x01) // TLS_AES_128_GCM_SHA256
        body.write(0x13)
        body.write(0x02) // TLS_AES_256_GCM_SHA384
        body.write(0x13)
        body.write(0x03) // TLS_CHACHA20_POLY1305_SHA256
        body.write(0x01) // compression_methods length
        body.write(0x00) // null compression
        body.write((extBytes.size ushr 8) and 0xFF)
        body.write(extBytes.size and 0xFF)
        body.write(extBytes)
        val bodyBytes = body.toByteArray()

        // QUIC carries TLS handshake messages directly in CRYPTO frames;
        // there is no TLS record layer (RFC 9001 §4), so the message is
        // returned bare: type 0x01 + 3-byte length + body.
        val message = ByteArrayOutputStream()
        message.write(0x01) // client_hello
        message.write((bodyBytes.size ushr 16) and 0xFF)
        message.write((bodyBytes.size ushr 8) and 0xFF)
        message.write(bodyBytes.size and 0xFF)
        message.write(bodyBytes)
        return message.toByteArray()
    }

    private fun writeExtension(out: ByteArrayOutputStream, type: Int, value: ByteArray) {
        out.write((type ushr 8) and 0xFF)
        out.write(type and 0xFF)
        out.write((value.size ushr 8) and 0xFF)
        out.write(value.size and 0xFF)
        out.write(value)
    }

    /** QUIC transport parameters (RFC 9000 §18), varint-encoded. */
    internal fun buildQuicTransportParameters(scid: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        fun param(type: Long, value: ByteArray) {
            out.write(quicVarint(type))
            out.write(quicVarint(value.size.toLong()))
            out.write(value)
        }
        fun intParam(type: Long, value: Long) = param(type, quicVarint(value))
        intParam(0x01, 30_000) // max_idle_timeout (ms)
        intParam(0x03, 1200) // max_udp_payload_size
        intParam(0x04, 1_048_576) // initial_max_data
        intParam(0x05, 65_535) // initial_max_stream_data_bidi_local
        intParam(0x06, 65_535) // initial_max_stream_data_bidi_remote
        intParam(0x07, 65_535) // initial_max_stream_data_uni
        intParam(0x08, 16) // initial_max_streams_bidi
        intParam(0x09, 16) // initial_max_streams_uni
        param(0x0f, scid) // initial_source_connection_id
        return out.toByteArray()
    }

    // ---- Initial packet sealing / unsealing (RFC 9001 §5) ----

    /**
     * Builds a complete client Initial datagram: the ClientHello in a
     * CRYPTO frame, padded with PADDING frames so the datagram is at
     * least [MIN_INITIAL_PACKET_SIZE] bytes, then sealed with the
     * version-specific Initial keys (packet number 0, 1-byte encoding).
     */
    internal fun buildInitialPacket(
        version: Int,
        dcid: ByteArray,
        scid: ByteArray,
        clientHello: ByteArray
    ): ByteArray {
        val cryptoFrame = ByteArrayOutputStream()
        cryptoFrame.write(0x06) // CRYPTO frame
        cryptoFrame.write(quicVarint(0)) // offset
        cryptoFrame.write(quicVarint(clientHello.size.toLong())) // length
        cryptoFrame.write(clientHello)
        val cryptoBytes = cryptoFrame.toByteArray()
        // Header without the Length varint: first byte, version, DCID
        // length + DCID, SCID length + SCID, token length (0).
        val headerWithoutLength = 1 + 4 + 1 + dcid.size + 1 + scid.size + 1
        val packetNumberLength = 1
        // The Length field is a 2-byte varint at these sizes; the payload
        // is sized so the whole datagram is exactly 1200 bytes.
        val targetPayloadLen = MIN_INITIAL_PACKET_SIZE -
            (headerWithoutLength + 2 + packetNumberLength + 16)
        val paddingLen = (targetPayloadLen - cryptoBytes.size).coerceAtLeast(0)
        val payload = cryptoBytes + ByteArray(paddingLen)
        val keys = deriveInitialKeys(version, dcid)
        return sealInitialPacket(
            version = version,
            dcid = dcid,
            scid = scid,
            payload = payload,
            packetNumber = 0,
            packetNumberLength = packetNumberLength,
            keys = keys
        )
    }

    /**
     * Seals one Initial packet (RFC 9001 §5.3/§5.4): AEAD_AES_128_GCM
     * over [payload] with the unprotected header as associated data, then
     * header protection (AES-ECB mask from the 16-byte ciphertext sample
     * starting 4 bytes after the packet number field, §5.4.2).
     */
    internal fun sealInitialPacket(
        version: Int,
        dcid: ByteArray,
        scid: ByteArray,
        payload: ByteArray,
        packetNumber: Long,
        packetNumberLength: Int,
        keys: InitialKeys
    ): ByteArray {
        require(packetNumberLength in 1..4) { "Packet number length must be 1..4" }
        require(dcid.size <= 20 && scid.size <= 20) { "Connection IDs must be <= 20 bytes" }
        val initialType = when (version) {
            QUIC_VERSION_1 -> V1_INITIAL_TYPE
            QUIC_VERSION_2 -> V2_INITIAL_TYPE
            else -> throw IllegalArgumentException("Unsupported QUIC version: $version")
        }
        val firstByte = 0xC0 or (initialType shl 4) or (packetNumberLength - 1)
        val lengthValue = packetNumberLength + payload.size + 16 // PN + payload + GCM tag
        val lengthVarint = quicVarint(lengthValue.toLong())
        val pnBytes = ByteArray(packetNumberLength) { i ->
            ((packetNumber ushr (8 * (packetNumberLength - 1 - i))) and 0xFF).toByte()
        }
        val header = ByteBuffer.allocate(
            1 + 4 + 1 + dcid.size + 1 + scid.size + 1 + lengthVarint.size + packetNumberLength
        )
            .put(firstByte.toByte())
            .putInt(version)
            .put(dcid.size.toByte()).put(dcid)
            .put(scid.size.toByte()).put(scid)
            .put(0.toByte()) // token length = 0
            .put(lengthVarint)
            .put(pnBytes)
            .array()
        val nonce = nonceFor(keys.iv, packetNumber)
        val ciphertext = aesGcmEncrypt(keys.key, nonce, header, payload)
        // Header protection sample: packet[pnOffset + 4 .. pnOffset + 20],
        // i.e. ciphertext[4 - pnLen .. 20 - pnLen] (RFC 9001 §5.4.2).
        val pnOffset = header.size - packetNumberLength
        val sampleStart = 4 - packetNumberLength
        val sample = ciphertext.copyOfRange(sampleStart, sampleStart + 16)
        val mask = aesEcbEncrypt(keys.hp, sample)
        val protectedHeader = header.copyOf()
        protectedHeader[0] = (header[0].toInt() xor (mask[0].toInt() and 0x0F)).toByte()
        for (i in 0 until packetNumberLength) {
            protectedHeader[pnOffset + i] =
                (header[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        }
        return protectedHeader + ciphertext
    }

    internal data class UnsealedInitial(
        val payload: ByteArray,
        val packetNumber: Long,
        val dcid: ByteArray,
        val scid: ByteArray,
        val version: Int
    )

    /**
     * Inverse of [sealInitialPacket]: removes header protection and
     * decrypts one Initial packet. Used by the test fake server to verify
     * a client Initial end-to-end. Returns null when the packet is not a
     * well-formed Initial or authentication fails.
     */
    internal fun unsealInitialPacket(packet: ByteArray, keys: InitialKeys): UnsealedInitial? {
        if (packet.size < 22) return null
        val firstByte = packet[0].toInt() and 0xFF
        if (firstByte and 0x80 == 0) return null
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
        offset += scidLen
        val (tokenLen, tokenLenBytes) = readQuicVarint(packet, offset) ?: return null
        offset += tokenLenBytes
        if (tokenLen < 0 || offset + tokenLen > packet.size) return null
        offset += tokenLen.toInt()
        val (length, lengthBytes) = readQuicVarint(packet, offset) ?: return null
        offset += lengthBytes
        val pnOffset = offset
        if (packet.size < pnOffset + 4 + 16) return null
        if (pnOffset + length > packet.size) return null
        val sample = packet.copyOfRange(pnOffset + 4, pnOffset + 4 + 16)
        val mask = aesEcbEncrypt(keys.hp, sample)
        val unmaskedFirst = firstByte xor (mask[0].toInt() and 0x0F)
        val pnLen = (unmaskedFirst and 0x03) + 1
        if (pnOffset + pnLen > packet.size) return null
        val pnBytes = ByteArray(pnLen) { i ->
            (packet[pnOffset + i].toInt() xor mask[1 + i].toInt()).toByte()
        }
        var pn = 0L
        for (b in pnBytes) pn = (pn shl 8) or (b.toInt() and 0xFF).toLong()
        // Associated data is the unprotected header (RFC 9001 §5.3).
        val header = packet.copyOfRange(0, pnOffset + pnLen)
        header[0] = unmaskedFirst.toByte()
        pnBytes.copyInto(header, pnOffset)
        val ciphertextEnd = (pnOffset + length).toInt()
        val ciphertext = packet.copyOfRange(pnOffset + pnLen, ciphertextEnd)
        val plaintext = aesGcmDecrypt(keys.key, nonceFor(keys.iv, pn), header, ciphertext)
            ?: return null
        return UnsealedInitial(plaintext, pn, dcid, scid, version)
    }

    /** AEAD nonce: the IV with the packet number XORed into its low 64 bits (RFC 9001 §5.3). */
    internal fun nonceFor(iv: ByteArray, packetNumber: Long): ByteArray {
        val nonce = iv.copyOf()
        for (i in 0 until 8) {
            val shift = 8 * (7 - i)
            val pnByte = ((packetNumber ushr shift) and 0xFF).toInt()
            nonce[nonce.size - 8 + i] = (nonce[nonce.size - 8 + i].toInt() xor pnByte).toByte()
        }
        return nonce
    }

    private fun aesGcmEncrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun aesGcmDecrypt(key: ByteArray, nonce: ByteArray, aad: ByteArray, ciphertext: ByteArray): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (_: Exception) {
            null
        }
    }

    private fun aesEcbEncrypt(key: ByteArray, block: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/ECB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
        return cipher.doFinal(block)
    }

    internal fun hexToBytes(hex: String): ByteArray {
        val clean = hex.filter { it.isLetterOrDigit() }
        require(clean.length % 2 == 0) { "Hex string must have even length" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
