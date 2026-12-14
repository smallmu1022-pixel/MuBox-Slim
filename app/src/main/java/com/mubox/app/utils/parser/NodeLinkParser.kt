@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "LongMethod", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.utils.parser

import android.util.Log
import com.google.gson.Gson
import com.mubox.app.model.EchConfig
import com.mubox.app.model.Outbound
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.TransportConfig
import com.mubox.app.model.UInt32JsonAdapter
import com.mubox.app.model.V2RAY_TRANSPORT_TYPES
import com.mubox.app.model.XHTTPDownloadSettings

@Suppress("TooManyFunctions", "LargeClass")
class NodeLinkParser(internal val gson: Gson) {
    companion object {
        internal val SUPPORTED_LINK_PREFIXES = listOf(
            "vless://", "trojan://",
            "hysteria2://", "hy2://", "anytls://",
            "socks4://", "socks4a://", "socks5://", "socks://", "http://", "https://"
        )

        // 瘦身版已移除的协议（内核未编入）：仅用于识别与提示，永不解析。
        // 订阅/导入遇到这些类型时静默跳过；手动粘贴时给出明确提示。
        internal val REMOVED_OUTBOUND_TYPES = setOf(
            "vmess", "shadowsocks", "hysteria", "tuic", "wireguard",
            "ssh", "naive", "snell", "tor", "shadowtls", "ssmapi"
        )

        // 瘦身版可用的出站协议（与 extractNodesFromConfig 的 proxyTypes 一致）。
        // 订阅拉取是否成功，应以“是否含可用节点”判定，而非“是否有出站”：
        // 只剩分组选择器的配置也算非空，会误让 UA 轮询提前停止。
        internal val SUPPORTED_PROXY_OUTBOUND_TYPES = setOf(
            "vless", "trojan", "hysteria2", "anytls", "http", "socks"
        )

        internal val REMOVED_LINK_SCHEMES = linkedMapOf(
            "vmess://" to "VMess",
            "ss://" to "Shadowsocks",
            "hysteria://" to "Hysteria",
            "tuic://" to "TUIC",
            "naive+https://" to "Naive",
            "naive://" to "Naive",
            "wireguard://" to "WireGuard",
            "wg://" to "WireGuard",
            "ssh://" to "SSH"
        )

        // 订阅文本中仍需能定位到已移除协议的链接（定位后跳过并计数），故抽取面 = 支持面 + 已移除面。
        internal val EXTRACTABLE_LINK_PREFIXES = SUPPORTED_LINK_PREFIXES + REMOVED_LINK_SCHEMES.keys

        internal fun isRemovedOutboundType(type: String?): Boolean {
            return type?.trim()?.lowercase() in REMOVED_OUTBOUND_TYPES
        }

        internal fun removedProtocolDisplayName(link: String): String? {
            val value = link.trim()
            return REMOVED_LINK_SCHEMES.entries.firstOrNull { (scheme, _) ->
                value.startsWith(scheme, ignoreCase = true)
            }?.value
        }
        internal fun isSupportedLink(link: String): Boolean {
            val value = link.trim()
            val prefix = SUPPORTED_LINK_PREFIXES.firstOrNull { value.startsWith(it, ignoreCase = true) }
                ?: return false
            if (prefix != "http://" && prefix != "https://") return true
            return runCatching {
                val uri = java.net.URI(value)
                !uri.userInfo.isNullOrBlank() || uri.port > 0 || !uri.fragment.isNullOrBlank()
            }.getOrDefault(false)
        }
    }

    internal fun firstParam(params: Map<String, String>, vararg keys: String): String? {
        return keys.firstNotNullOfOrNull { key ->
            params.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value
        }
    }

    internal fun hasRequiredLinkFields(protocol: String, server: String?, credential: String?, port: Int): Boolean {
        if (server.isNullOrBlank()) {
            Log.w("NodeLinkParser", "$protocol link missing server")
            return false
        }
        if (credential.isNullOrBlank()) {
            Log.w("NodeLinkParser", "$protocol link missing credential")
            return false
        }
        if (port !in 1..65535) {
            Log.w("NodeLinkParser", "$protocol link has invalid port: $port")
            return false
        }
        return true
    }

    internal fun parseBooleanFlag(value: String?): Boolean? {
        val normalized = value?.trim()?.lowercase() ?: return null
        return when (normalized) {
            "1", "true", "yes", "on" -> true
            "0", "false", "no", "off" -> false
            else -> null
        }
    }

    internal fun buildXhttpTransport(
        host: String?,
        path: String?,
        value: (String) -> Any?
    ): TransportConfig {
        fun longValue(name: String): Long? = when (val raw = value(name)) {
            is Number -> raw.toLong()
            else -> raw?.toString()?.toLongOrNull()
        }
        // Link params use Xray camelCase names; snake_case (the sing-box /
        // Go overlay JSON name) is accepted as an alias so a value copied
        // from a JSON config still parses instead of being silently dropped.
        fun stringValue(camelName: String, snakeName: String): String? =
            (value(camelName) ?: value(snakeName))?.toString()?.takeIf { it.isNotBlank() }
        fun intValue(camelName: String, snakeName: String): Int? =
            longValue(camelName)?.toInt() ?: longValue(snakeName)?.toInt()

        // G4/G5 downloadSettings：链接参数名用 Xray 的字段名
        // downloadSettings，值是 XHTTPDownloadSettings 的 JSON（导出
        // 时同样写这个参数）。JSON 坏了直接抛错，不静默丢配置。
        val downloadSettingsRaw = value("downloadSettings")
        val parsedDownloadSettings = when (downloadSettingsRaw) {
            null -> null
            is String -> downloadSettingsRaw.takeIf { it.isNotBlank() }?.let { raw ->
                runCatching {
                    gson.fromJson(raw, XHTTPDownloadSettings::class.java)
                }.getOrElse { cause ->
                    throw IllegalArgumentException("Invalid downloadSettings JSON in xhttp link", cause)
                }
            }
            // 结构化来源（JSON 配置导入）直接给对象时先转 JSON 再解析。
            else -> runCatching {
                gson.fromJson(gson.toJson(downloadSettingsRaw), XHTTPDownloadSettings::class.java)
            }.getOrElse { cause ->
                throw IllegalArgumentException("Invalid downloadSettings value in xhttp link", cause)
            }
        }
        // 空对象 {} 解析出来 5 个字段全空：Go 侧 options.DownloadSettings
        // != nil 即判 stream-up，会把 auto+Reality 从 packet-up 误翻成
        // stream-up；全空的 tls {} 同理会让下载腿走明文。所以这里归一为
        // null（与导出端的 hasValue 守门对称），只留真正有内容的块。
        val downloadSettings = parsedDownloadSettings?.takeIf { ds ->
            !ds.path.isNullOrBlank() || !ds.headers.isNullOrEmpty() ||
                !ds.server.isNullOrBlank() || ds.serverPort != null ||
                (ds.tls != null && ds.tls != TlsConfig())
        }

        return TransportConfig(
            type = "xhttp",
            path = path.orEmpty().ifBlank { "/" },
            host = parseHostList(host),
            mode = value("mode")?.toString(),
            xPaddingBytes = value("xPaddingBytes")?.toString(),
            scMaxEachPostBytes = longValue("scMaxEachPostBytes"),
            scMinPostsIntervalMs = longValue("scMinPostsIntervalMs"),
            scMaxBufferedPosts = longValue("scMaxBufferedPosts"),
            noGRPCHeader = parseBooleanFlag(value("noGRPCHeader")?.toString()),
            noSSEHeader = parseBooleanFlag(value("noSSEHeader")?.toString()),
            downloadSettings = downloadSettings,
            uplinkHTTPMethod = stringValue("uplinkHTTPMethod", "uplink_http_method"),
            sessionIDTable = stringValue("sessionIDTable", "session_id_table"),
            sessionIDLength = intValue("sessionIDLength", "session_id_length"),
            hKeepAlivePeriod = intValue("hKeepAlivePeriod", "h_keep_alive_period"),
            // G6 placement / G10 obfs：参数名用 Xray config.proto 的
            // 字段名（camelCase）。值不合规不由这里拦，内核
            // NewClient 校验时报出来。
            sessionIDPlacement = value("sessionIDPlacement")?.toString()?.takeIf { it.isNotBlank() },
            sessionIDKey = value("sessionIDKey")?.toString()?.takeIf { it.isNotBlank() },
            seqPlacement = value("seqPlacement")?.toString()?.takeIf { it.isNotBlank() },
            seqKey = value("seqKey")?.toString()?.takeIf { it.isNotBlank() },
            uplinkDataPlacement = value("uplinkDataPlacement")?.toString()?.takeIf { it.isNotBlank() },
            uplinkDataKey = value("uplinkDataKey")?.toString()?.takeIf { it.isNotBlank() },
            xPaddingObfsMode = parseBooleanFlag(value("xPaddingObfsMode")?.toString()),
            xPaddingPlacement = value("xPaddingPlacement")?.toString()?.takeIf { it.isNotBlank() },
            xPaddingKey = value("xPaddingKey")?.toString()?.takeIf { it.isNotBlank() },
            xPaddingHeader = value("xPaddingHeader")?.toString()?.takeIf { it.isNotBlank() },
            xPaddingMethod = value("xPaddingMethod")?.toString()?.takeIf { it.isNotBlank() }
        )
    }

    internal fun parseHostList(value: String?): List<String>? {
        if (value.isNullOrBlank()) return null
        val hosts = value.split(',').map { it.trim() }.filter { it.isNotBlank() }
        return hosts.takeIf { it.isNotEmpty() }
    }

    internal fun parseSingleHost(value: String?): List<String>? {
        return parseHostList(value)?.firstOrNull()?.let { listOf(it) }
    }

    internal fun isUnsupportedV2RayTransport(type: String): Boolean =
        type.isNotEmpty() && type !in V2RAY_TRANSPORT_TYPES

    internal fun parseEchConfig(params: Map<String, String>): EchConfig? {
        val echParam = firstParam(params, "ech") ?: return null
        val disabled = echParam.isBlank() ||
            echParam.equals("0", ignoreCase = true) ||
            echParam.equals("false", ignoreCase = true)
        val queryServerName = echParam
            .substringBefore('+')
            .substringBefore(' ')
            .takeIf { it.contains(".") }
        val dnsServerSource = if (echParam.contains("+")) {
            echParam.substringAfter('+')
        } else {
            echParam.substringAfter(' ', missingDelimiterValue = "")
        }
        val dnsServer = dnsServerSource
            .substringBefore(' ')
            .takeIf { it.isNotBlank() && it.contains(".") }
        return if (disabled) {
            null
        } else {
            EchConfig(enabled = true, queryServerName = queryServerName, dnsServer = dnsServer)
        }
    }

    internal fun parseWebSocketPathConfig(rawPath: String?): NodeLinkParserWebSocketPathConfig? {
        if (rawPath.isNullOrBlank()) {
            return NodeLinkParserWebSocketPathConfig(path = "/", maxEarlyData = null, earlyDataHeaderName = null)
        }

        val trimmed = rawPath.trim().ifEmpty { "/" }
        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val questionIndex = normalized.indexOf('?')
        if (questionIndex == -1) {
            return NodeLinkParserWebSocketPathConfig(path = normalized, maxEarlyData = null, earlyDataHeaderName = null)
        }

        val basePath = normalized.substring(0, questionIndex).ifEmpty { "/" }
        val queryParams = parseQueryParams(normalized.substring(questionIndex + 1))
        val rawMaxEarlyData = firstParam(queryParams, "ed")
        val maxEarlyData = rawMaxEarlyData?.toLongOrNull()?.let { value ->
            runCatching { UInt32JsonAdapter.requireValue(value) }.getOrNull()
        }
        if (rawMaxEarlyData != null && maxEarlyData == null) return null
        val earlyDataHeaderName = if (maxEarlyData != null) "Sec-WebSocket-Protocol" else null
        return NodeLinkParserWebSocketPathConfig(
            path = basePath,
            maxEarlyData = maxEarlyData,
            earlyDataHeaderName = earlyDataHeaderName
        )
    }

    internal fun parseQueryParams(query: String?): Map<String, String> {
        if (query.isNullOrBlank()) return emptyMap()
        val params = mutableMapOf<String, String>()
        query.split("&").forEach { param ->
            val parts = param.split("=", limit = 2)
            if (parts.size == 2) {
                params[parts[0]] = java.net.URLDecoder.decode(parts[1], "UTF-8")
            }
        }
        return params
    }

    internal fun isIpLiteral(value: String?): Boolean {
        if (value.isNullOrBlank()) return false
        val candidate = value.trim().removeSurrounding("[", "]")
        val ipv4Pattern = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
        return ipv4Pattern.matches(candidate) || candidate.contains(":")
    }

    internal fun defaultTlsServerName(
        explicitServerName: String?,
        primaryFallback: String? = null,
        server: String?
    ): String? {
        val explicit = explicitServerName?.takeIf { it.isNotBlank() }
        if (explicit != null) return explicit

        val fallback = primaryFallback?.takeIf { it.isNotBlank() }
        if (fallback != null) return fallback

        return server?.takeIf { it.isNotBlank() && !isIpLiteral(it) }
    }

    internal fun sanitizeUri(link: String): String {
        var result = link

        val hashIndex = result.indexOf('#')
        var fragment = ""
        if (hashIndex != -1) {
            fragment = result.substring(hashIndex + 1)
            result = result.substring(0, hashIndex)
        }

        val questionIndex = result.indexOf('?')
        if (questionIndex != -1) {
            val base = result.substring(0, questionIndex)
            val query = result.substring(questionIndex + 1)

            val cleanedQuery = query
                .replace(Regex("\\s*=\\s*"), "=")
                .replace(Regex("\\s*&\\s*"), "&")
                .replace(" ", "%20")
            result = "$base?$cleanedQuery"
        }

        if (fragment.isNotEmpty()) {
            result = "$result#${fragment.replace(" ", "%20")}"
        }

        return result
    }

    internal fun normalizeInputLink(link: String): String {
        val trimmed = link.trim().trim('`', '"', '\'')
        val prefixMatch = Regex("^[A-Za-z][A-Za-z0-9+.-]*://\\S+")
            .find(trimmed)
            ?.value
            ?: trimmed
        return prefixMatch.trimEnd(',', '，', ';', '；', '。')
    }

    fun parse(link: String): Outbound? {
        val normalizedLink = normalizeInputLink(link)
        removedProtocolDisplayName(normalizedLink)?.let { removedName ->
            Log.w("NodeLinkParser", "Skipping node of removed protocol: $removedName")
            return null
        }
        return when {
            normalizedLink.startsWith("vless://") -> parseVLessLink(normalizedLink)
            normalizedLink.startsWith("trojan://") -> parseTrojanLink(normalizedLink)
            normalizedLink.startsWith("hysteria2://") ||
                normalizedLink.startsWith("hy2://") -> parseHysteria2Link(normalizedLink)
            normalizedLink.startsWith("anytls://") -> parseAnyTLSLink(normalizedLink)
            normalizedLink.startsWith("https://") -> parseHttpLink(normalizedLink, useTls = true)
            normalizedLink.startsWith("http://") -> parseHttpLink(normalizedLink, useTls = false)
            normalizedLink.startsWith("socks5://") ||
                normalizedLink.startsWith("socks4a://") ||
                normalizedLink.startsWith("socks4://") ||
                normalizedLink.startsWith("socks://") -> parseSocks5Link(normalizedLink)
            else -> null
        }
    }

    internal fun tryDecodeBase64(content: String): String? {

        val cleaned = content.trim()
            .replace("\n", "")
            .replace("\r", "")
            .replace(" ", "")
        val padded = padBase64(cleaned)

        decodeWithJvmBase64(padded, urlSafe = true)?.let { decoded ->
            if (decoded.isNotEmpty()) return String(decoded, Charsets.UTF_8)
        }
        decodeWithJvmBase64(padded, urlSafe = false)?.let { decoded ->
            if (decoded.isNotEmpty()) return String(decoded, Charsets.UTF_8)
        }

        val candidates = arrayOf(
            android.util.Base64.DEFAULT,
            android.util.Base64.NO_WRAP,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING or android.util.Base64.NO_WRAP
        )
        for (flags in candidates) {
            try {
                val decoded = android.util.Base64.decode(padded, flags)
                // Basic validation: string should not contain excessive control chars
                if (decoded.isNotEmpty()) {
                    return String(decoded, Charsets.UTF_8)
                }
            } catch (_: Exception) {
                // Continue
            }
        }
        return null
    }

    internal fun padBase64(content: String): String {
        return when (content.length % 4) {
            2 -> content + "=="
            3 -> content + "="
            else -> content
        }
    }

    internal fun decodeWithJvmBase64(content: String, urlSafe: Boolean): ByteArray? {
        return try {
            val base64Class = Class.forName("java.util.Base64")
            val methodName = if (urlSafe) "getUrlDecoder" else "getDecoder"
            val decoder = base64Class.getMethod(methodName).invoke(null)
            decoder.javaClass.getMethod("decode", String::class.java).invoke(decoder, content) as? ByteArray
        } catch (_: ReflectiveOperationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: ClassCastException) {
            null
        }
    }

}
