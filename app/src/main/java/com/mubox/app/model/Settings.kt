package com.mubox.app.model

import androidx.annotation.StringRes
import com.google.gson.annotations.SerializedName
import com.mubox.app.R
import java.net.InetAddress
import java.net.URI

data class AppSettings(

    @SerializedName("autoConnect") val autoConnect: Boolean = false,
    @SerializedName("networkAutoSwitchEnabled") val networkAutoSwitchEnabled: Boolean = false,
    @SerializedName("trustedWifiSsids") val trustedWifiSsids: String = "",
    @SerializedName("excludeFromRecent") val excludeFromRecent: Boolean = false,
    // 主题“跟随系统”开关：SYSTEM = 开（深/浅随系统），LIGHT = 关
    // （默认亮色，不随系统变暗）。无手动暗色选项；旧备份的 DARK
    // 在 normalized() 归一化为 SYSTEM。默认 SYSTEM（开关开），与
    // 此前版本一直跟随系统的行为一致，升级不改变外观。
    @SerializedName("appTheme") val appTheme: AppThemeMode = AppThemeMode.SYSTEM,
    // Legacy backup compatibility; active UI always uses AppThemeStyle.DEFAULT.
    @SerializedName("appThemeStyle") val appThemeStyle: AppThemeStyle = AppThemeStyle.DEFAULT,
    // Gradient colour theme picked in the drawer 应用主题 entry. Light
    // vs dark is decided by appTheme above; each gradient carries a
    // light and a dark palette and the system mode picks which one
    // renders. Missing in old records/backups: Gson reads it as null,
    // normalized() restores OCEAN.
    @SerializedName("appGradientTheme") val appGradientTheme: AppGradientTheme = AppGradientTheme.OCEAN,
    @SerializedName("appLanguage") val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    @SerializedName("showNotificationSpeed") val showNotificationSpeed: Boolean = true,
    // 主界面出口 IP 眼睛开关：true = 隐藏（遮后两段），持久化，随设置保存。
    @SerializedName("hideExitIp") val hideExitIp: Boolean = false,
    @SerializedName("acquireWakeLock") val acquireWakeLock: Boolean = false,

    @SerializedName("tunEnabled") val tunEnabled: Boolean = true,
    @SerializedName("trafficCaptureMode") val trafficCaptureMode: TrafficCaptureMode? = TrafficCaptureMode.VPN,
    @SerializedName("ipVersionMode") val ipVersionMode: IpVersionMode = IpVersionMode.IPV4_ONLY,
    // Throughput defaults:
    // - 1280 is IPv6 minimum MTU, safe but often reduces throughput.
    // - 1400 是抄 OwnBox 的默认值：TCP 段顶到 1500 时路径 MTU 不足会分片/黑洞，
    //   QUIC 包小不受影响；1400 让 TCP 与 QUIC 走同一安全线。仅改默认值，
    //   设置项保留，用户仍可手动改回 1500；已存的 1500 不受影响（见 CHANGES）。
    @SerializedName("tunMtu") val tunMtu: Int = 1400,
    // Higher MTU for QUIC-based proxies (Hysteria2/TUIC) to avoid fragmentation blackholes.
    // Note: For existing installs, Gson may deserialize missing boolean fields as false.
    @SerializedName("tunMtuAuto") val tunMtuAuto: Boolean = true,
    @SerializedName("autoRoute") val autoRoute: Boolean = false,
    @SerializedName("strictRoute") val strictRoute: Boolean = true,
    @SerializedName("vpnRouteMode") val vpnRouteMode: VpnRouteMode = VpnRouteMode.GLOBAL,
    @SerializedName("vpnRouteIncludeCidrs") val vpnRouteIncludeCidrs: String = "",
    // 自动判定：勾直连进排除列表、未勾代理，模式固定 BLOCKLIST。
    @SerializedName("vpnAppMode") val vpnAppMode: VpnAppMode = VpnAppMode.BLOCKLIST,
    @SerializedName("vpnAllowlist") val vpnAllowlist: String = "",
    @SerializedName("vpnBlocklist") val vpnBlocklist: String = "",
    @SerializedName("perAppPolicyRevision") val perAppPolicyRevision: Long = 0L,
    @SerializedName("autoIncludeNewAppsInPerAppRules") val autoIncludeNewAppsInPerAppRules: Boolean = false,

    @SerializedName("proxyPort") val proxyPort: Int = 2080,
    @SerializedName("allowLan") val allowLan: Boolean = false,
    // Dead switch removed from UI (2026-12-14 ineffective-items fix): the
    // append path in VpnTunManager is unreachable in every capture mode, so
    // there is no longer any writer. Field kept only so old backups/stored
    // rows still deserialize and re-export losslessly.
    @SerializedName("appendHttpProxy") val appendHttpProxy: Boolean = false,

    @SerializedName("localDns") val localDns: String = DEFAULT_LOCAL_DNS,

    @SerializedName("remoteDns") val remoteDns: String = DEFAULT_REMOTE_DNS,
    // L2: remote DNS auto-fallback. Gson reads a missing Boolean as false and a
    // missing Int as 0, so pre-L2 records are migrated in SettingsStore
    // (version < 15) to the intended defaults below; see migrateRemoteDnsFallback.
    @SerializedName("remoteDnsFallbackEnabled") val remoteDnsFallbackEnabled: Boolean = true,
    @SerializedName("remoteDnsFallbackUrl") val remoteDnsFallbackUrl: String = DEFAULT_REMOTE_DNS_FALLBACK,
    @SerializedName("dnsQueryTimeoutSec") val dnsQueryTimeoutSec: Int = 10,
    @SerializedName("fakeDnsEnabled") val fakeDnsEnabled: Boolean = false,
    @SerializedName("fakeIpRange") val fakeIpRange: String = DEFAULT_FAKE_IP_RANGE,
    @SerializedName("fakeIpExcludeDomains") val fakeIpExcludeDomains: String = "",
    @SerializedName("fakeDnsExcludedDomains") val fakeDnsExcludedDomains: String = "",
    @SerializedName("dnsStrategy") val dnsStrategy: DnsStrategy = DnsStrategy.PREFER_IPV4,
    @SerializedName("remoteDnsStrategy") val remoteDnsStrategy: DnsStrategy = DnsStrategy.AUTO,
    // 直连 DNS 默认仅 IPv4：双栈 TUN 下 prefer/auto 仍会返回 AAAA，底层无 IPv6 时国内直连会失败
    @SerializedName("directDnsStrategy") val directDnsStrategy: DnsStrategy = DnsStrategy.ONLY_IPV4,
    @SerializedName("serverAddressStrategy") val serverAddressStrategy: DnsStrategy = DnsStrategy.AUTO,
    @SerializedName("dnsCacheEnabled") val dnsCacheEnabled: Boolean = true,

    @SerializedName("routingMode") val routingMode: RoutingMode = RoutingMode.RULE,
    @SerializedName("defaultRule") val defaultRule: DefaultRule = DefaultRule.PROXY,
    @SerializedName("bypassLan") val bypassLan: Boolean = true,
    @SerializedName("icmpEchoRoutingEnabled") val icmpEchoRoutingEnabled: Boolean = false,
    // Throughput default: block QUIC/HTTP3. Some networks/ISPs throttle or
    // break QUIC, which stalls Play/YouTube downloads; with the port-based
    // reject (UDP 443) + MTU 1400 fix, downloads stay fast even with QUIC
    // blocked, so blocking is the safer default. Users can still turn it off.
    @SerializedName("blockQuic") val blockQuic: Boolean = true,
    @SerializedName("debugLoggingEnabled") val debugLoggingEnabled: Boolean = false,

    @SerializedName("tcpKeepAliveEnabled") val tcpKeepAliveEnabled: Boolean = true,

    @SerializedName("tcpKeepAliveInterval") val tcpKeepAliveInterval: Int = 15,

    // 拨号超时默认 5s（抄 OwnBox；原 10s）：拨号挂起时失败回收更快，体感“掉线”更短。
    @SerializedName("connectTimeout") val connectTimeout: Int = 5,

    @SerializedName("latencyTestMethod") val latencyTestMethod: LatencyTestMethod = LatencyTestMethod.AUTO,
    @SerializedName("latencyTestUrl") val latencyTestUrl: String = DEFAULT_LATENCY_TEST_URL,
    @SerializedName("latencyTestTimeout") val latencyTestTimeout: Int = 5000,
    @SerializedName("latencyTestConcurrency") val latencyTestConcurrency: Int = 5,

    @SerializedName("ghProxyMirror") val ghProxyMirror: GhProxyMirror = GhProxyMirror.JSDELIVR_CDN,

    @SerializedName("customRules") val customRules: List<CustomRule> = emptyList(),
    @SerializedName("ruleSets") val ruleSets: List<RuleSet> = emptyList(),
    // First-install bootstrap marker (v16): tags of the five default rule
    // sets that the startup bootstrap has already processed. A per-tag set,
    // not a single boolean, so a partially successful first run retries only
    // the missing tags next startup, and a tag the user manually disabled
    // after it was enabled is never re-processed. Missing in old records:
    // Gson reads it as null, normalized to emptySet() by the v16 migration.
    @SerializedName("defaultRuleSetsBootstrappedTags") val defaultRuleSetsBootstrappedTags: Set<String> = emptySet(),
    @SerializedName("appRules") val appRules: List<AppRule> = emptyList(),
    @SerializedName("appGroups") val appGroups: List<AppGroup> = emptyList(),

    @SerializedName("ruleSetAutoUpdateEnabled") val ruleSetAutoUpdateEnabled: Boolean = true,
    @SerializedName("ruleSetAutoUpdateInterval") val ruleSetAutoUpdateInterval: Int = 1440, // 分钟
    @SerializedName("lastBackgroundRuleSetUpdateMs") val lastBackgroundRuleSetUpdateMs: Long = 0L, // 上次后台规则集更新（成功/部分成功）时间戳，毫秒；0 表示未知，按到期处理

    @SerializedName("subscriptionUpdateTimeout") val subscriptionUpdateTimeout: Int = 30,

    @SerializedName("nodeFilter") val nodeFilter: NodeFilter = NodeFilter(),
    @SerializedName("nodeSortType") val nodeSortType: NodeSortType = NodeSortType.DEFAULT,
    @SerializedName("customNodeOrder") val customNodeOrder: List<String> = emptyList(),

    @SerializedName("autoCheckUpdate") val autoCheckUpdate: Boolean = true,

    @SerializedName("backgroundPowerSavingDelay") val backgroundPowerSavingDelay: BackgroundPowerSavingDelay = BackgroundPowerSavingDelay.MINUTES_15,

    @SerializedName("nodeColumnCount") val nodeColumnCount: Int = 1
) {
    fun resolvedTrafficCaptureMode(): TrafficCaptureMode = when {
        trafficCaptureMode == TrafficCaptureMode.ROOT_TRANSPARENT -> TrafficCaptureMode.ROOT_TRANSPARENT
        trafficCaptureMode == TrafficCaptureMode.PROXY_ONLY -> TrafficCaptureMode.PROXY_ONLY
        tunEnabled -> TrafficCaptureMode.VPN
        else -> TrafficCaptureMode.PROXY_ONLY
    }

    /**
     * Full null/zero recovery for Gson-deserialized settings (stored rows and
     * backup imports share this). Gson bypasses Kotlin defaults: a missing
     * enum/String/List field reads as null and a missing numeric field as 0,
     * even though the declared types are non-null. Every such field is
     * restored to its declared default (or clamped into its valid range)
     * here so no null reaches UI/generation code. Booleans are deliberately
     * untouched: missing and explicitly-false are indistinguishable without
     * a stored version, and version-gated migrations in SettingsStore own
     * the cases where a missing Boolean must mean true.
     */
    fun normalized(): AppSettings {
        val appThemeOrNull: AppThemeMode? = appTheme
        val appThemeStyleOrNull: AppThemeStyle? = appThemeStyle
        val appGradientThemeOrNull: AppGradientTheme? = appGradientTheme
        val appLanguageOrNull: AppLanguage? = appLanguage
        val ipVersionModeOrNull: IpVersionMode? = ipVersionMode
        val dnsStrategyOrNull: DnsStrategy? = dnsStrategy
        val remoteDnsStrategyOrNull: DnsStrategy? = remoteDnsStrategy
        val directDnsStrategyOrNull: DnsStrategy? = directDnsStrategy
        val serverAddressStrategyOrNull: DnsStrategy? = serverAddressStrategy
        val routingModeOrNull: RoutingMode? = routingMode
        val defaultRuleOrNull: DefaultRule? = defaultRule
        val latencyTestMethodOrNull: LatencyTestMethod? = latencyTestMethod
        val ghProxyMirrorOrNull: GhProxyMirror? = ghProxyMirror
        val nodeSortTypeOrNull: NodeSortType? = nodeSortType
        val backgroundDelayOrNull: BackgroundPowerSavingDelay? = backgroundPowerSavingDelay
        val trustedWifiSsidsOrNull: String? = trustedWifiSsids
        val vpnRouteIncludeCidrsOrNull: String? = vpnRouteIncludeCidrs
        val vpnAllowlistOrNull: String? = vpnAllowlist
        val vpnBlocklistOrNull: String? = vpnBlocklist
        val localDnsOrNull: String? = localDns
        val remoteDnsOrNull: String? = remoteDns
        val remoteDnsFallbackUrlOrNull: String? = remoteDnsFallbackUrl
        val fakeIpRangeOrNull: String? = fakeIpRange
        val fakeIpExcludeDomainsOrNull: String? = fakeIpExcludeDomains
        val fakeDnsExcludedDomainsOrNull: String? = fakeDnsExcludedDomains
        val customRulesOrNull: List<CustomRule>? = customRules
        val ruleSetsOrNull: List<RuleSet>? = ruleSets
        val bootstrappedTagsOrNull: Set<String>? = defaultRuleSetsBootstrappedTags
        val appRulesOrNull: List<AppRule>? = appRules
        val appGroupsOrNull: List<AppGroup>? = appGroups
        val customNodeOrderOrNull: List<String>? = customNodeOrder
        val nodeFilterOrNull: NodeFilter? = nodeFilter
        val resolvedMode = resolvedTrafficCaptureMode()
        return copy(
            // 跟随系统开关：LIGHT（关，默认亮色）保留；SYSTEM（开）
            // 保留；旧备份的 DARK 与缺失值（null）归一化为 SYSTEM，
            // 不提供手动暗色。
            appTheme = if (appThemeOrNull == AppThemeMode.LIGHT) {
                AppThemeMode.LIGHT
            } else {
                AppThemeMode.SYSTEM
            },
            appThemeStyle = appThemeStyleOrNull ?: AppThemeStyle.DEFAULT,
            appGradientTheme = appGradientThemeOrNull ?: AppGradientTheme.OCEAN,
            appLanguage = appLanguageOrNull ?: AppLanguage.SYSTEM,
            trafficCaptureMode = resolvedMode,
            tunEnabled = resolvedMode == TrafficCaptureMode.VPN,
            ipVersionMode = ipVersionModeOrNull ?: IpVersionMode.IPV4_ONLY,
            // Missing reads as 0 -> declared default; an explicit out-of-range
            // value is clamped to the nearest valid bound instead.
            tunMtu = if (tunMtu <= 0) DEFAULT_TUN_MTU else sanitizeTunMtu(tunMtu),
            // 自动判定迁移：接管固定全局、直连名单(vpnBlocklist)原样保留，
            // 绝不重置为 ALL；旧 CUSTOM/ALLOWLIST 字段保留不删。
            vpnRouteMode = VpnRouteMode.GLOBAL,
            vpnRouteIncludeCidrs = vpnRouteIncludeCidrsOrNull.orEmpty(),
            vpnAppMode = VpnAppMode.BLOCKLIST,
            vpnAllowlist = vpnAllowlistOrNull.orEmpty(),
            vpnBlocklist = vpnBlocklistOrNull.orEmpty(),
            perAppPolicyRevision = perAppPolicyRevision.coerceAtLeast(0L),
            trustedWifiSsids = trustedWifiSsidsOrNull.orEmpty(),
            proxyPort = if (proxyPort <= 0) DEFAULT_PROXY_PORT else proxyPort.coerceIn(1, 65535),
            localDns = localDnsOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_LOCAL_DNS,
            remoteDns = remoteDnsOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_REMOTE_DNS,
            remoteDnsFallbackUrl = remoteDnsFallbackUrlOrNull?.trim()?.takeIf { it.isNotEmpty() }
                ?: DEFAULT_REMOTE_DNS_FALLBACK,
            dnsQueryTimeoutSec = if (dnsQueryTimeoutSec <= 0) 10 else dnsQueryTimeoutSec.coerceIn(3, 10),
            fakeIpRange = fakeIpRangeOrNull?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FAKE_IP_RANGE,
            fakeIpExcludeDomains = fakeIpExcludeDomainsOrNull.orEmpty(),
            fakeDnsExcludedDomains = fakeDnsExcludedDomainsOrNull.orEmpty(),
            dnsStrategy = dnsStrategyOrNull ?: DnsStrategy.PREFER_IPV4,
            remoteDnsStrategy = remoteDnsStrategyOrNull ?: DnsStrategy.AUTO,
            directDnsStrategy = directDnsStrategyOrNull ?: DnsStrategy.ONLY_IPV4,
            serverAddressStrategy = serverAddressStrategyOrNull ?: DnsStrategy.AUTO,
            routingMode = routingModeOrNull ?: RoutingMode.RULE,
            defaultRule = defaultRuleOrNull ?: DefaultRule.PROXY,
            tcpKeepAliveInterval = if (tcpKeepAliveInterval <= 0) 15 else tcpKeepAliveInterval,
            connectTimeout = if (connectTimeout <= 0) 5 else connectTimeout,
            latencyTestMethod = (latencyTestMethodOrNull ?: LatencyTestMethod.AUTO).normalized(),
            latencyTestUrl = validateLatencyTestUrl(latencyTestUrl) ?: DEFAULT_LATENCY_TEST_URL,
            latencyTestTimeout = if (latencyTestTimeout <= 0) {
                DEFAULT_LATENCY_TEST_TIMEOUT_MS
            } else {
                sanitizeLatencyTestTimeout(latencyTestTimeout)
            },
            latencyTestConcurrency = if (latencyTestConcurrency <= 0) {
                DEFAULT_LATENCY_TEST_CONCURRENCY
            } else {
                latencyTestConcurrency.coerceIn(1, 20)
            },
            ghProxyMirror = ghProxyMirrorOrNull ?: GhProxyMirror.JSDELIVR_CDN,
            customRules = customRulesOrNull.orEmpty(),
            ruleSets = ruleSetsOrNull.orEmpty(),
            defaultRuleSetsBootstrappedTags = bootstrappedTagsOrNull.orEmpty(),
            appRules = appRulesOrNull.orEmpty(),
            appGroups = appGroupsOrNull.orEmpty(),
            ruleSetAutoUpdateInterval = if (ruleSetAutoUpdateInterval <= 0) {
                DEFAULT_RULE_SET_AUTO_UPDATE_INTERVAL_MIN
            } else {
                ruleSetAutoUpdateInterval
            },
            lastBackgroundRuleSetUpdateMs = lastBackgroundRuleSetUpdateMs.coerceAtLeast(0L),
            subscriptionUpdateTimeout = if (subscriptionUpdateTimeout <= 0) {
                DEFAULT_SUBSCRIPTION_UPDATE_TIMEOUT_SEC
            } else {
                sanitizeSubscriptionUpdateTimeout(subscriptionUpdateTimeout)
            },
            nodeFilter = nodeFilterOrNull?.normalized() ?: NodeFilter(),
            nodeSortType = nodeSortTypeOrNull ?: NodeSortType.DEFAULT,
            customNodeOrder = customNodeOrderOrNull.orEmpty(),
            backgroundPowerSavingDelay = backgroundDelayOrNull ?: BackgroundPowerSavingDelay.MINUTES_15,
            nodeColumnCount = nodeColumnCount.coerceIn(1, 3)
        )
    }

    companion object {
        const val DEFAULT_TUN_MTU = 1400
        const val MIN_TUN_MTU = 576
        const val MAX_TUN_MTU = 9000
        const val DEFAULT_PROXY_PORT = 2080
        const val DEFAULT_LATENCY_TEST_TIMEOUT_MS = 5000
        const val MIN_LATENCY_TEST_TIMEOUT_MS = 500
        const val MAX_LATENCY_TEST_TIMEOUT_MS = 30000
        const val DEFAULT_LATENCY_TEST_CONCURRENCY = 5
        const val DEFAULT_SUBSCRIPTION_UPDATE_TIMEOUT_SEC = 30
        const val MIN_SUBSCRIPTION_UPDATE_TIMEOUT_SEC = 10
        const val MAX_SUBSCRIPTION_UPDATE_TIMEOUT_SEC = 300
        const val DEFAULT_RULE_SET_AUTO_UPDATE_INTERVAL_MIN = 1440

        fun sanitizeTunMtu(value: Int): Int = value.coerceIn(MIN_TUN_MTU, MAX_TUN_MTU)

        fun sanitizeLatencyTestTimeout(value: Int): Int =
            value.coerceIn(MIN_LATENCY_TEST_TIMEOUT_MS, MAX_LATENCY_TEST_TIMEOUT_MS)

        fun sanitizeSubscriptionUpdateTimeout(value: Int): Int =
            value.coerceIn(MIN_SUBSCRIPTION_UPDATE_TIMEOUT_SEC, MAX_SUBSCRIPTION_UPDATE_TIMEOUT_SEC)

        const val DEFAULT_LOCAL_DNS = "https://223.5.5.5/dns-query"
        const val DEFAULT_REMOTE_DNS = "https://1.1.1.1/dns-query"
        // L2 fallback upstream: also reached via the proxy detour, never direct
        // local DNS (which would risk pollution).
        const val DEFAULT_REMOTE_DNS_FALLBACK = "https://8.8.8.8/dns-query"
        const val DEFAULT_LATENCY_TEST_URL = "https://www.gstatic.com/generate_204"
        const val DEFAULT_FAKE_IP_RANGE = "198.18.0.0/15,fc00::/18"
        const val LEGACY_LOCAL_DNS = "local"
        const val LEGACY_DOMAIN_LOCAL_DNS = "https://dns.alidns.com/dns-query"
        const val DEFAULT_FAKE_DNS_EXCLUDED_DOMAINS = "accounts.google.com\noauth.googleusercontent.com\n" +
            "appleid.apple.com\nidmsa.apple.com\nlogin.microsoftonline.com\nlogin.live.com\n" +
            "lan\nlocal\nlocalhost\nlocaldomain\narpa"

        fun validateLatencyTestUrl(value: String?): String? {
            val candidate = value?.trim().orEmpty()
            if (candidate.isEmpty()) return null

            return runCatching {
                val uri = URI(candidate)
                require(
                    uri.scheme.equals("http", ignoreCase = true) ||
                        uri.scheme.equals("https", ignoreCase = true)
                )
                require(!uri.host.isNullOrBlank())
                require(uri.userInfo == null)
                require(uri.port == -1 || uri.port in 1..65535)
                require(!isUnsafeLatencyTestHost(uri.host))
                uri.toString()
            }.getOrNull()
        }

        fun normalizeLatencyTestUrl(value: String?): String =
            validateLatencyTestUrl(value) ?: DEFAULT_LATENCY_TEST_URL

        fun requireLatencyTestUrl(value: String?): String =
            requireNotNull(validateLatencyTestUrl(value)) { "Invalid latency test URL" }

        fun latencyTestUri(value: String?): URI = URI(requireLatencyTestUrl(value))

        private fun isUnsafeLatencyTestHost(rawHost: String): Boolean {
            val host = rawHost.removePrefix("[").removeSuffix("]")
            val isLocalhost = host.equals("localhost", ignoreCase = true) ||
                host.endsWith(".localhost", ignoreCase = true)
            val ipv4 = parseIpv4Host(host)
            return isLocalhost || (ipv4?.let(::isUnsafeIpv4Host) ?: isUnsafeIpv6Host(host))
        }

        private fun parseIpv4Host(host: String): List<Int>? {
            val parts = host.split('.')
            if (parts.size != 4) return null
            return parts.mapNotNull(String::toIntOrNull).takeIf { values ->
                values.size == 4 && values.all { it in 0..255 }
            }
        }

        private fun isUnsafeIpv4Host(parts: List<Int>): Boolean {
            val first = parts[0]
            val second = parts[1]
            return first == 0 || first == 10 || first == 127 || first >= 224 ||
                (first == 169 && second == 254) ||
                (first == 172 && second in 16..31) ||
                (first == 192 && second == 168)
        }

        private fun isUnsafeIpv6Host(host: String): Boolean {
            if (!host.contains(':')) return false
            val address = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return true
            return address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress
        }
    }
}

enum class TrafficCaptureMode(@StringRes val displayNameRes: Int) {
    @SerializedName("VPN") VPN(R.string.traffic_capture_mode_vpn),
    @SerializedName("ROOT_TRANSPARENT") ROOT_TRANSPARENT(R.string.traffic_capture_mode_root),
    @SerializedName("PROXY_ONLY") PROXY_ONLY(R.string.traffic_capture_mode_proxy_only)
}

enum class LatencyTestMethod(@StringRes val displayNameRes: Int) {
    @SerializedName("AUTO") AUTO(R.string.latency_test_auto),
    @SerializedName("URL_TEST") URL_TEST(R.string.latency_method_url_test),
    @SerializedName("TCP_PING") TCP_PING(R.string.latency_method_tcp_ping),

    // Legacy values from before v1.0.1. Kept only so existing settings still
    // deserialize; they are normalized to a selectable method on load and are
    // never offered in the UI.
    @SerializedName("TCP") TCP(R.string.latency_test_tcp),
    @SerializedName("REAL_RTT") REAL_RTT(R.string.latency_test_rtt),
    @SerializedName("HANDSHAKE") HANDSHAKE(R.string.latency_test_handshake);

    fun normalized(): LatencyTestMethod = when (this) {
        TCP -> TCP_PING
        REAL_RTT, HANDSHAKE -> URL_TEST
        AUTO, URL_TEST, TCP_PING -> this
    }

    companion object {
        val selectable: List<LatencyTestMethod> = listOf(AUTO, URL_TEST, TCP_PING)

    }
}

enum class IpVersionMode(@StringRes val displayNameRes: Int) {
    @SerializedName("IPV4_ONLY") IPV4_ONLY(R.string.ip_version_mode_ipv4_only),
    @SerializedName("DUAL_STACK") DUAL_STACK(R.string.ip_version_mode_dual_stack),
    @SerializedName("PREFER_IPV6") PREFER_IPV6(R.string.ip_version_mode_prefer_ipv6),
    @SerializedName("IPV6_ONLY") IPV6_ONLY(R.string.ip_version_mode_ipv6_only);

    companion object {
    }
}

enum class VpnRouteMode(@StringRes val displayNameRes: Int) {
    @SerializedName("GLOBAL") GLOBAL(R.string.vpn_route_mode_global),
    @SerializedName("CUSTOM") CUSTOM(R.string.vpn_route_mode_custom);

    companion object {
    }
}

enum class VpnAppMode(@StringRes val displayNameRes: Int) {
    @SerializedName("ALL") ALL(R.string.vpn_app_mode_all),
    @SerializedName("ALLOWLIST") ALLOWLIST(R.string.vpn_app_mode_allowlist),
    @SerializedName("BLOCKLIST") BLOCKLIST(R.string.vpn_app_mode_blocklist);

    companion object {
    }
}

enum class DnsStrategy(@StringRes val displayNameRes: Int) {
    @SerializedName("AUTO") AUTO(R.string.dns_strategy_auto),
    @SerializedName("PREFER_IPV4") PREFER_IPV4(R.string.dns_strategy_prefer_ipv4),
    @SerializedName("PREFER_IPV6") PREFER_IPV6(R.string.dns_strategy_prefer_ipv6),
    @SerializedName("ONLY_IPV4") ONLY_IPV4(R.string.dns_strategy_only_ipv4),
    @SerializedName("ONLY_IPV6") ONLY_IPV6(R.string.dns_strategy_only_ipv6);

    companion object {
    }
}

enum class RoutingMode(@StringRes val displayNameRes: Int) {
    @SerializedName("RULE") RULE(R.string.routing_mode_rule),
    @SerializedName("GLOBAL_PROXY") GLOBAL_PROXY(R.string.routing_mode_global_proxy);

    companion object {
    }
}

enum class DefaultRule(@StringRes val displayNameRes: Int) {
    @SerializedName("DIRECT") DIRECT(R.string.default_rule_direct),
    @SerializedName("PROXY") PROXY(R.string.default_rule_proxy),
    @SerializedName("BLOCK") BLOCK(R.string.default_rule_block);

    companion object {
    }
}

enum class AppThemeMode(@StringRes val displayNameRes: Int) {
    @SerializedName("SYSTEM") SYSTEM(R.string.theme_system),
    @SerializedName("LIGHT") LIGHT(R.string.theme_light),
    @SerializedName("DARK") DARK(R.string.theme_dark);

    companion object {
    }
}

enum class AppGradientTheme(@StringRes val displayNameRes: Int) {
    @SerializedName("OCEAN") OCEAN(R.string.gradient_theme_ocean),
    @SerializedName("VIOLET") VIOLET(R.string.gradient_theme_violet),
    @SerializedName("TEAL") TEAL(R.string.gradient_theme_teal),
    @SerializedName("ROSE") ROSE(R.string.gradient_theme_rose),
    @SerializedName("SUNSET") SUNSET(R.string.gradient_theme_sunset),
    @SerializedName("FOREST") FOREST(R.string.gradient_theme_forest),
    @SerializedName("INDIGO") INDIGO(R.string.gradient_theme_indigo),
    @SerializedName("AMBER") AMBER(R.string.gradient_theme_amber),
    @SerializedName("AURORA") AURORA(R.string.gradient_theme_aurora),
    @SerializedName("SUNSET_GLOW") SUNSET_GLOW(R.string.gradient_theme_sunset_glow),
    @SerializedName("ISLAND") ISLAND(R.string.gradient_theme_island),
    @SerializedName("CANDY") CANDY(R.string.gradient_theme_candy),
    @SerializedName("NEON_NIGHT") NEON_NIGHT(R.string.gradient_theme_neon_night),
    @SerializedName("MIST_FOREST") MIST_FOREST(R.string.gradient_theme_mist_forest),
    @SerializedName("SUNRISE") SUNRISE(R.string.gradient_theme_sunrise),
    @SerializedName("GLACIER") GLACIER(R.string.gradient_theme_glacier),
    @SerializedName("PEACH_SODA") PEACH_SODA(R.string.gradient_theme_peach_soda),
    @SerializedName("LIME_MINT") LIME_MINT(R.string.gradient_theme_lime_mint),
    @SerializedName("DESERT_GOLD") DESERT_GOLD(R.string.gradient_theme_desert_gold),
    @SerializedName("RAINBOW_CANDY") RAINBOW_CANDY(R.string.gradient_theme_rainbow_candy);

    companion object {
    }
}

enum class AppThemeStyle {
    @SerializedName("DEFAULT") DEFAULT,
    @SerializedName("LIQUID_GLASS") LIQUID_GLASS;

    companion object {
    }
}

enum class AppLanguage(@StringRes val displayNameRes: Int, val localeCode: String) {
    @SerializedName("SYSTEM") SYSTEM(R.string.language_system, ""),
    @SerializedName("CHINESE") CHINESE(R.string.language_chinese, "zh"),
    @SerializedName("ENGLISH") ENGLISH(R.string.language_english, "en");

    companion object {
        fun fromLocaleCode(code: String): AppLanguage {
            return entries.find { it.localeCode == code } ?: SYSTEM
        }

    }
}

enum class GhProxyMirror(val url: String, @StringRes val displayNameRes: Int) {
    @SerializedName("SAGERNET_ORIGIN") SAGERNET_ORIGIN("https://raw.githubusercontent.com/", R.string.gh_mirror_sagernet),
    @SerializedName("JSDELIVR_CDN") JSDELIVR_CDN("https://cdn.jsdelivr.net/gh/", R.string.gh_mirror_jsdelivr);

    companion object {
        fun fromUrl(url: String): GhProxyMirror {
            return entries.find { url.startsWith(it.url) } ?: SAGERNET_ORIGIN
        }

    }
}

enum class BackgroundPowerSavingDelay(val delayMs: Long, @StringRes val displayNameRes: Int) {
    @SerializedName("MINUTES_5") MINUTES_5(5 * 60 * 1000L, R.string.power_saving_delay_5min),
    @SerializedName("MINUTES_15") MINUTES_15(15 * 60 * 1000L, R.string.power_saving_delay_15min),
    @SerializedName("MINUTES_30") MINUTES_30(30 * 60 * 1000L, R.string.power_saving_delay_30min),
    @SerializedName("HOURS_1") HOURS_1(60 * 60 * 1000L, R.string.power_saving_delay_1hour),
    @SerializedName("HOURS_2") HOURS_2(2 * 60 * 60 * 1000L, R.string.power_saving_delay_2hours),
    @SerializedName("NEVER") NEVER(Long.MAX_VALUE, R.string.power_saving_delay_never);

    companion object {
    }
}


