@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons", "MatchingDeclarationName")

package com.mubox.app.repository

import android.util.Log
import com.google.gson.JsonPrimitive
import com.mubox.app.database.entity.ProfileEntity
import com.mubox.app.model.*
import com.mubox.app.repository.config.InboundBuilder
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 节点/前置域名在内核 DNS 缓存中的重写 TTL（秒）：防后台过期假死。 */
internal const val OUTBOUND_DOMAIN_REWRITE_TTL_SECONDS = 1800L

internal data class RootLaneRuntimeBinding(
    val lane: RootAppRouteLane,
    val inboundTags: List<String>,
    val routeRule: RouteRule,
    val dnsRule: DnsRule,
    val dnsServerTag: String?
)

internal fun ConfigRepository.Companion.buildRootLaneRuntimeBindings(
    plan: RootAppRoutingPlan
): List<RootLaneRuntimeBinding> = plan.lanes.sortedBy(RootAppRouteLane::slot).map { lane ->
    require(lane.targetKind in setOf("DIRECT", "OUTBOUND", "BLOCK")) {
        "Invalid Root lane target: ${lane.laneId}"
    }
    val inboundTags = lane.inboundTags(plan.proxyIpv4, plan.proxyIpv6)
    val routeRule = if (lane.targetKind == "BLOCK") {
        RouteRule(inbound = inboundTags, action = "reject")
    } else {
        RouteRule(inbound = inboundTags, action = "route", outbound = lane.outboundTag)
    }
    val dnsServerTag = when (lane.targetKind) {
        "DIRECT" -> "local"
        "OUTBOUND" -> ConfigRepository.buildDynamicDnsServerTag(lane.outboundTag)
        else -> null
    }
    val dnsRule = if (lane.targetKind == "BLOCK") {
        DnsRule(inbound = inboundTags, action = "predefined", rcode = JsonPrimitive("NOERROR"))
    } else {
        DnsRule(
            inbound = inboundTags,
            action = "route",
            server = dnsServerTag,
            queryType = IP_DNS_QUERY_TYPES.takeIf {
                plan.fakeDnsEnabled && lane.targetKind == "OUTBOUND"
            }
        )
    }
    RootLaneRuntimeBinding(lane, inboundTags, routeRule, dnsRule, dnsServerTag)
}

internal fun ConfigRepository.Companion.requireValidRootApplicationRoutes(
    config: SingBoxConfig,
    plan: RootAppRoutingPlan,
    bindings: List<RootLaneRuntimeBinding>? = null
) {
    val effectivePlan = if (plan.schema == 1) {
        // Legacy snapshots lack the explicit flag; infer only from the hash-verified DNS configuration.
        plan.copy(fakeDnsEnabled = config.dns?.fakeip?.enabled == true || config.dns?.servers.orEmpty().any {
            it.tag == "fakeip-dns" && it.type == "fakeip"
        })
    } else {
        plan
    }
    val runtimeBindings = bindings ?: buildRootLaneRuntimeBindings(effectivePlan)
    require(runtimeBindings.map { it.lane } == plan.lanes.sortedBy(RootAppRouteLane::slot)) {
        "Root binding snapshot mismatch: generation=${plan.generation}"
    }
    val inboundTags = config.inbounds.orEmpty().mapNotNullTo(mutableSetOf(), Inbound::tag)
    val outboundTags = config.outbounds.orEmpty().mapTo(mutableSetOf(), Outbound::tag) +
        config.endpoints.orEmpty().map(Endpoint::tag)
    val dnsServerTags = config.dns?.servers.orEmpty().mapNotNullTo(mutableSetOf(), DnsServer::tag)
    val routeRules = config.route?.rules.orEmpty()
    val dnsRules = config.dns?.rules.orEmpty()
    require(config.inbounds.orEmpty().mapNotNull(Inbound::tag).size == inboundTags.size) {
        "Root inbound tag is duplicated"
    }
    require(config.dns?.servers.orEmpty().mapNotNull(DnsServer::tag).size == dnsServerTags.size) {
        "Root DNS server tag is duplicated"
    }
    require(routeRules.none { !it.packageName.isNullOrEmpty() }) {
        "Root 运行配置仍含 package_name 路由，已阻止不确定应用分流"
    }
    require(dnsRules.none { !it.packageName.isNullOrEmpty() }) {
        "Root 运行配置仍含 package_name DNS 规则，已阻止不确定应用分流"
    }
    runtimeBindings.forEach { binding ->
        // Check the compiled binding against plan semantics independently of the emitter.
        val lane = binding.lane
        require(binding.inboundTags == lane.inboundTags(plan.proxyIpv4, plan.proxyIpv6)) {
            "Root lane ${lane.laneId} binding inbound mismatch"
        }
        require(binding.routeRule.outbound == lane.outboundTag.takeUnless { lane.targetKind == "BLOCK" }) {
            "Root lane ${lane.laneId} binding outbound mismatch"
        }
        val blocked = lane.targetKind == "BLOCK"
        require(binding.routeRule.action == if (blocked) "reject" else "route") {
            "Root lane ${lane.laneId} binding route action mismatch"
        }
        require(binding.dnsRule.action == if (blocked) "predefined" else "route") {
            "Root lane ${lane.laneId} binding DNS action mismatch"
        }
        val expectedServer = when (lane.targetKind) {
            "DIRECT" -> "local"
            "OUTBOUND" -> buildDynamicDnsServerTag(lane.outboundTag)
            else -> null
        }
        require(binding.dnsServerTag == expectedServer && binding.dnsRule.server == expectedServer) {
            "Root lane ${lane.laneId} binding DNS server mismatch"
        }
        require(binding.dnsRule.queryType == IP_DNS_QUERY_TYPES.takeIf {
            effectivePlan.fakeDnsEnabled && lane.targetKind == "OUTBOUND"
        }) { "Root lane ${lane.laneId} binding queryType mismatch" }
        requireValidRootLaneListeners(config.inbounds.orEmpty(), plan, lane)
        requireValidRootLaneRoute(binding, inboundTags, outboundTags, routeRules)
        requireValidRootLaneDns(
            binding,
            dnsServerTags,
            dnsRules
        )
        if (lane.targetKind == "OUTBOUND") {
            val server = config.dns?.servers.orEmpty().single { it.tag == expectedServer }
            require(server.detour == lane.outboundTag) {
                "Root lane ${lane.laneId} DNS detour mismatch: expected=${lane.outboundTag}, actual=${server.detour}"
            }
        }
    }
    require(plan.staticPlanSha256 == RootAppRoutingCanonical.staticPlanSha256(plan)) {
        "Root static plan digest mismatch"
    }
    require(plan.appRoutingSha256 == RootAppRoutingCanonical.appRoutingSha256(plan)) {
        "Root app routing digest mismatch"
    }
}

private fun requireValidRootLaneListeners(
    inbounds: List<Inbound>,
    plan: RootAppRoutingPlan,
    lane: RootAppRouteLane
) {
    val expected = buildList {
        if (plan.proxyIpv4) {
            add(Triple(lane.tcpInboundIpv4, lane.tcpPortIpv4, "redirect"))
            add(Triple(lane.udpInboundIpv4, lane.udpPortIpv4, "tproxy"))
        }
        if (plan.proxyIpv6) {
            add(Triple(lane.tcpInboundIpv6, lane.tcpPortIpv6, "redirect"))
            add(Triple(lane.udpInboundIpv6, lane.udpPortIpv6, "tproxy"))
        }
    }
    val enabledTags = expected.map { it.first }.toSet()
    val disabledTags = lane.inboundTags(true, true).filterNot(enabledTags::contains)
    require(inbounds.none { it.tag in disabledTags }) { "Root lane ${lane.laneId} disabled IP family listener" }
    expected.forEach { (tag, port, type) ->
        val actual = inbounds.singleOrNull { it.tag == tag }
        require(actual?.listenPort == port && actual.type == type &&
            actual.listen == (if (tag.endsWith("-v6")) "::" else "0.0.0.0") &&
            (type != "tproxy" || actual.network == "udp")) {
            "Root lane ${lane.laneId} listener mismatch: tag=$tag expected=$type:$port " +
                "actual=${actual?.type}:${actual?.listenPort} network=${actual?.network}"
        }
    }
}

internal fun ConfigRepository.Companion.requireValidRootLaneRoute(
    binding: RootLaneRuntimeBinding,
    inboundTags: Set<String>,
    outboundTags: Set<String>,
    routeRules: List<RouteRule>
) {
    val lane = binding.lane
    require(binding.inboundTags.isNotEmpty() && binding.inboundTags.all(inboundTags::contains)) {
        "Root lane ${lane.laneId} 缺少 inbound: expected=${binding.inboundTags}"
    }
    val matchCount = routeRules.count(binding.routeRule::equals)
    require(matchCount == 1) {
        val reason = if (matchCount == 0) "缺少" else "重复"
        "Root lane ${lane.laneId} ${reason}唯一且完整的 TCP/UDP 路由规则: " +
            "expected=${binding.routeRule}, matches=$matchCount, actual=" +
            routeRules.filter { it.inbound.orEmpty().any(binding.inboundTags::contains) }.take(3)
    }
    if (lane.targetKind != "BLOCK") {
        require(lane.outboundTag == "direct" || lane.outboundTag in outboundTags) {
            "Root lane ${lane.laneId} 目标 ${lane.outboundTag} 不存在"
        }
    }
}

internal fun ConfigRepository.Companion.requireValidRootLaneDns(
    binding: RootLaneRuntimeBinding,
    dnsServerTags: Set<String>,
    dnsRules: List<DnsRule>
) {
    val lane = binding.lane
    val matchCount = dnsRules.count(binding.dnsRule::equals)
    require(matchCount == 1) {
        val reason = if (matchCount == 0) "缺少" else "重复"
        "Root lane ${lane.laneId} ${reason}唯一且完整的 DNS 规则: " +
            "expected=${binding.dnsRule}, matches=$matchCount, actual=" +
            dnsRules.filter { it.inbound.orEmpty().any(binding.inboundTags::contains) }.take(3)
    }
    binding.dnsServerTag?.let { expectedDnsServer ->
        require(expectedDnsServer in dnsServerTags) {
            "Root lane ${lane.laneId} DNS server 不存在: tag=$expectedDnsServer"
        }
    }
}

internal fun ConfigRepository.Companion.toRootAppRoutingAssignment(
    packageNames: List<String>,
    semantic: ConfigRepository.OutboundSemantic,
    selectorTag: String,
    sourceLabel: String
): RootAppRoutingAssignment = when (semantic) {
    ConfigRepository.OutboundSemantic.Direct -> RootAppRoutingAssignment(
        packageNames = packageNames,
        targetKind = "DIRECT",
        outboundTag = "direct",
        sourceLabel = sourceLabel
    )
    ConfigRepository.OutboundSemantic.Block -> RootAppRoutingAssignment(
        packageNames = packageNames,
        targetKind = "BLOCK",
        routeAction = "reject",
        sourceLabel = sourceLabel
    )
    ConfigRepository.OutboundSemantic.Proxy -> RootAppRoutingAssignment(
        packageNames = packageNames,
        targetKind = "OUTBOUND",
        outboundTag = selectorTag,
        sourceLabel = sourceLabel
    )
    is ConfigRepository.OutboundSemantic.RouteTag -> RootAppRoutingAssignment(
        packageNames = packageNames,
        targetKind = "OUTBOUND",
        outboundTag = semantic.tag,
        sourceLabel = sourceLabel
    )
    is ConfigRepository.OutboundSemantic.FallbackProxy -> error(
        "Root app route cannot use fallback outbound: ${semantic.tag}"
    )
}

internal fun ConfigRepository.Companion.rootLaneSemantic(lane: RootAppRouteLane): ConfigRepository.OutboundSemantic = when {
    lane.targetKind == "DIRECT" -> ConfigRepository.OutboundSemantic.Direct
    lane.targetKind == "BLOCK" -> ConfigRepository.OutboundSemantic.Block
    lane.targetKind == "OUTBOUND" && lane.outboundTag.isNotBlank() ->
        ConfigRepository.OutboundSemantic.RouteTag(lane.outboundTag)
    else -> error("Invalid Root lane target: ${lane.laneId}")
}

internal fun ConfigRepository.Companion.buildRunRouteRulesForTest(
    settings: AppSettings,
    selectorTag: String,
    outbounds: List<Outbound>,
    profiles: List<ProfileEntity>,
    validRuleSets: List<RuleSetConfig>,
    nodeTagResolver: (String?) -> String? = { null }): List<RouteRule> {
    val profileUis = profiles.map { it.toUiModel() }
    return buildRunRouteRules(
        settings = settings,
        selectorTag = selectorTag,
        outbounds = outbounds,
        profiles = profileUis,
        nodeTagResolver = nodeTagResolver,
        validRuleSets = validRuleSets
    )
}

internal fun ConfigRepository.Companion.captureInboundTags(
    settings: AppSettings,
    rootRoutingPlan: RootAppRoutingPlan? = null
): List<String> = when (settings.resolvedTrafficCaptureMode()) {
    TrafficCaptureMode.VPN -> listOf("tun-in")
    TrafficCaptureMode.ROOT_TRANSPARENT -> buildList {
        if (settings.ipVersionMode != IpVersionMode.IPV6_ONLY) {
            add(InboundBuilder.ROOT_REDIRECT_TAG_IPV4)
            add(InboundBuilder.ROOT_TPROXY_TAG_IPV4)
        }
        if (settings.ipVersionMode != IpVersionMode.IPV4_ONLY) {
            add(InboundBuilder.ROOT_REDIRECT_TAG_IPV6)
            add(InboundBuilder.ROOT_TPROXY_TAG_IPV6)
        }
        rootRoutingPlan?.let { plan ->
            plan.lanes.forEach { lane ->
                addAll(lane.inboundTags(plan.proxyIpv4, plan.proxyIpv6))
            }
        }
    }
    TrafficCaptureMode.PROXY_ONLY -> emptyList()
}

internal fun ConfigRepository.Companion.buildHijackDnsRulesStatic(
    settings: AppSettings = AppSettings(),
    rootRoutingPlan: RootAppRoutingPlan? = null,
    quicBlockRule: List<RouteRule> = emptyList()
): List<RouteRule> {
    // sing-box 1.13 的 sniff 是非终止动作，协议规则必须位于其后；TUN 53 端口保留前置劫持。
    val captureTags = captureInboundTags(settings, rootRoutingPlan)
    val sniffInboundTags = if (settings.resolvedTrafficCaptureMode() == TrafficCaptureMode.ROOT_TRANSPARENT) {
        captureTags
    } else {
        (captureTags + "mixed-in").distinct()
    }
    return buildList {
        captureTags.takeIf(List<String>::isNotEmpty)?.let {
            add(RouteRule(inbound = it, port = listOf(53), action = "hijack-dns"))
        }
        // A1：QUIC 拒绝紧跟 TUN 53 端口劫持、位于 sniff 之前（抄 OwnBox 的顶层顺序）：
        // UDP 443 第一包即拒绝，不经过嗅探，彻底消除“分片 ClientHello 先等嗅探
        // （默认 300ms）、再拒绝”的慢路径。protocol=dns 劫持仍在 sniff 之后（见下）。
        // quicBlockRule 为空时（开关关）输出与旧版完全一致，现有测试不受影响。
        addAll(quicBlockRule)
        // A2：sniff 显式 timeout="35ms" + sniffer=[tls,http,quic]（抄 OwnBox）：
        // 不完整包最多等 35ms（原默认 300ms），且只嗅探本应用需要的三种协议。
        add(RouteRule(inbound = sniffInboundTags, action = "sniff", timeout = "35ms", sniffer = listOf("tls", "http", "quic")))
        add(RouteRule(protocolRaw = listOf("dns"), action = "hijack-dns"))
        add(RouteRule(port = listOf(853), action = "reject"))
    }
}

@Suppress("LongParameterList")
internal fun ConfigRepository.Companion.buildRunRouteRules(
    settings: AppSettings,
    selectorTag: String,
    outbounds: List<Outbound>,
    profiles: List<ProfileUi>,
    nodeTagResolver: (String?) -> String?,
    validRuleSets: List<RuleSetConfig>
): List<RouteRule> {
    val customRuleSetRules = buildCustomRuleSetRulesStatic(
        settings = settings,
        defaultProxyTag = selectorTag,
        outbounds = outbounds,
        profiles = profiles,
        nodeTagResolver = nodeTagResolver,
        validRuleSets = validRuleSets
    )
    val quicRule = buildQuicBlockRuleStatic(settings)
    val webRtcLeakProtectionRules = buildWebRtcLeakProtectionRulesStatic()
    val multicastRejectRules = buildMulticastRejectRulesStatic(settings)
    val bypassLanRules = buildBypassLanRulesStatic(settings)
    val icmpEchoRules = buildIcmpEchoRulesStatic(settings)
    val defaultRuleCatchAll = buildDefaultRulesStatic(settings, selectorTag)
    // A1：QUIC 拒绝已由 buildHijackDnsRulesStatic 插在 TUN 53 劫持与 sniff 之间
    // （见该函数的注释），这里不再单独拼进 baseRules。
    val hijackDnsRule = buildHijackDnsRulesStatic(settings, quicBlockRule = quicRule)
    val googlePlayRouteRules = buildGooglePlayRouteRules(settings, selectorTag)
    return selectRunRouteRulesStatic(
        settings = settings,
        // B3：Play 专线路由规则附在 baseRules 末尾（仅智能分流模式生效，见 builder 注释）：
        // 在全部用户规则之前先生效，防止 Play 域名/包名被用户直连规则误杀。
        baseRules = multicastRejectRules + hijackDnsRule + webRtcLeakProtectionRules +
            icmpEchoRules + googlePlayRouteRules,
        bypassLanRules = bypassLanRules,
        customDomainRules = emptyList(),
        appRoutingRules = emptyList(),
        customRuleSetRules = customRuleSetRules,
        defaultRuleCatchAll = defaultRuleCatchAll
    )
}

internal fun ConfigRepository.Companion.buildQuicBlockRuleStatic(settings: AppSettings): List<RouteRule> {
    return if (settings.blockQuic) {
        // 与 buildQuicBlockRule 同款：路由入口按端口拦截 UDP 443 + no_drop，
        // 见该函数的注释（嗅探依赖 + reject 洪水防护是旧写法拖慢 Play 的原因）。
        listOf(
            RouteRule(
                networkRaw = listOf("udp"),
                port = listOf(443),
                action = "reject",
                noDrop = true
            )
        )
    } else {
        emptyList()
    }
}

// B3：Google Play 专线保护的域名后缀表，照抄 OwnBox（ConfigBuilder.kt:65-89 的
// GOOGLE_PLAY_DOMAIN_SUFFIXES，27 项原样复制）。
// 注意：xn--ngstr-lra8j.com 按 IDNA 解出的是 ångströ.com，不是调查报告里写的
// googlevideo（googlevideo 是纯 ASCII、没有 xn-- 形式）；照抄保留、不删项——
// 作为后缀匹配它不与任何常用域名冲突，删改反而偏离 OwnBox 的对照表。
internal val GOOGLE_PLAY_DOMAIN_SUFFIXES: List<String> = listOf(
    "googleapis.cn",
    "google.cn",
    "play.googleapis.com",
    "play.google.com",
    "market.android.com",
    "android.clients.google.com",
    "playstoregatewayadapter-pa.googleapis.com",
    "firebaselogging-pa.googleapis.com",
    "dl.google.com",
    "dl-ssl.google.com",
    "mtalk.google.com",
    "googlezip.net",
    "xn--ngstr-lra8j.com",
    "xn--ngstr-cn-8za9o.com",
    "gvt1.com",
    "gvt2.com",
    "gvt3.com",
    "gvt4.com",
    "gvt5.com",
    "gvt6.com",
    "gvt7.com",
    "gvt8.com",
    "gvt9.com",
    "gvt1-cn.com",
    "gvt2-cn.com",
    "googleusercontent.com",
    "ggpht.com"
)

// B3：Google Play 专线保护的 DNS 规则（抄 OwnBox）：Play 域名强制走远程 DNS 服务器
// （MuBox 的 "remote"，detour 到代理选择器），防止被 geosite:cn 等用户规则提前
// 劫持到国内 DNS。由 buildRunDns 插在用户 DNS 规则之前（见 Part7）。
internal fun ConfigRepository.Companion.buildGooglePlayProtectionDnsRule(): DnsRule {
    return DnsRule(domainSuffix = GOOGLE_PLAY_DOMAIN_SUFFIXES, action = "route", server = "remote")
}

// B3：Google Play 专线保护的路由规则（抄 OwnBox，仅智能分流模式）：
// Play 域名与 Play 系包名强制走代理选择器，附在 baseRules 末尾、在全部用户规则之前。
// 全局模式下不生成（final 已是 PROXY，全部流量本来就走代理，加规则只是噪音）。
// 包名规则只在 VPN 抓包模式下生成（包名归属需 TUN；Root/ProxyOnly 下无归属依据），
// 且跳过用户已在应用规则/分组里显式指定过的包名——否则 requireValidApplicationRoutes
// 会因“同一包名指向两个目标”直接阻止启动。
internal fun ConfigRepository.Companion.buildGooglePlayRouteRules(
    settings: AppSettings,
    selectorTag: String
): List<RouteRule> {
    if (settings.routingMode != RoutingMode.RULE) return emptyList()
    val domainRule = RouteRule(domainSuffix = GOOGLE_PLAY_DOMAIN_SUFFIXES, outbound = selectorTag)
    if (settings.resolvedTrafficCaptureMode() != TrafficCaptureMode.VPN) return listOf(domainRule)
    val claimedPackages = buildSet {
        settings.appRules.filter { it.enabled }.mapTo(this) { it.packageName.trim() }
        settings.appGroups.filter { it.enabled }.flatMapTo(this) { group ->
            group.apps.map { it.packageName.trim() }
        }
    }
    val playPackages = listOf(
        "com.android.vending",
        "com.google.android.gms",
        "com.google.android.gsf"
    ).filter { it !in claimedPackages }
    if (playPackages.isEmpty()) return listOf(domainRule)
    return listOf(
        domainRule,
        RouteRule(packageName = playPackages, outbound = selectorTag)
    )
}

internal fun ConfigRepository.Companion.buildWebRtcLeakProtectionRulesStatic(): List<RouteRule> {
    return listOf(RouteRule(protocolRaw = listOf("stun"), action = "reject"))
}

internal fun ConfigRepository.Companion.buildIcmpEchoRulesStatic(settings: AppSettings): List<RouteRule> {
    if (!settings.icmpEchoRoutingEnabled) return emptyList()

    return when (settings.routingMode) {
        RoutingMode.GLOBAL_PROXY -> listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
        RoutingMode.RULE -> when (settings.defaultRule) {
            DefaultRule.DIRECT -> listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
            DefaultRule.BLOCK -> listOf(RouteRule(networkRaw = listOf("icmp"), action = "reject"))
            DefaultRule.PROXY -> listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
        }
    }
}

internal fun ConfigRepository.Companion.buildDefaultRulesStatic(settings: AppSettings, selectorTag: String): List<RouteRule> {
    return when (settings.defaultRule) {
        DefaultRule.DIRECT -> listOf(RouteRule(outbound = "direct"))
        DefaultRule.BLOCK -> listOf(RouteRule(action = "reject"))
        DefaultRule.PROXY -> listOf(RouteRule(outbound = selectorTag))
    }
}

/**
 * 规则集匹配顺序：特定服务 > 通用集 > 国家/地区泛化 > geolocation 泛化。
 * 同级保持用户拖拽顺序（stable sort），避免 geosite-geolocation-!cn 抢先吞掉 openai/google 等专项规则。
 */
internal fun ConfigRepository.Companion.sortRuleSetsForRouting(ruleSets: List<RuleSet>): List<RuleSet> {
    return ruleSets.sortedBy { ruleSet ->
        val tag = ruleSet.tag.trim().lowercase()
        when {
            tag.contains("geolocation-!cn") || tag.contains("geolocation_!cn") -> 200
            tag.contains("geolocation-cn") || tag.contains("geolocation_cn") -> 199
            tag.contains("!cn") -> 198
            tag.matches(Regex("^geo(site|ip)-[a-z]{2}$")) -> 100
            tag.contains("private") || tag.contains("category-ads") -> 50
            else -> 0
        }
    }
}

internal fun ConfigRepository.Companion.buildCustomRuleSetRulesStatic(
    settings: AppSettings,
    defaultProxyTag: String,
    outbounds: List<Outbound>,
    profiles: List<ProfileUi>,
    nodeTagResolver: (String?) -> String? = { null },
    validRuleSets: List<RuleSetConfig>
): List<RouteRule> {
    val rules = mutableListOf<RouteRule>()
    val validTags = validRuleSets.mapNotNull { it.tag }.toSet()
    val orderedRuleSets = sortRuleSetsForRouting(
        settings.ruleSets.filter { it.enabled && it.tag in validTags }
    )

    orderedRuleSets.forEach { ruleSet ->
        val semantic = resolveAppOutboundSemanticStrict(
            mode = resolveRuleSetOutboundMode(ruleSet.outboundMode),
            value = ruleSet.outboundValue,
            context = ConfigRepositoryOutboundSemanticContext(
                selectorTag = defaultProxyTag,
                outbounds = outbounds,
                profiles = profiles,
                nodeTagResolver = nodeTagResolver
            ),
            label = "静态规则集「${ruleSet.tag}」"
        )
        val baseRule = toRouteRule(semantic, defaultProxyTag)
        val inboundTags = normalizeRuleSetInboundTags(ruleSet.inbounds, settings)

        rules.add(
            baseRule.copy(
                ruleSet = listOf(ruleSet.tag),
                inbound = inboundTags
            )
        )
    }

    return rules
}

internal fun ConfigRepository.Companion.buildBypassLanRulesStatic(settings: AppSettings): List<RouteRule> {
    return if (settings.bypassLan) {
        listOf(RouteRule(ipIsPrivate = true, outbound = "direct"))
    } else {
        emptyList()
    }
}

internal fun ConfigRepository.Companion.buildMulticastRejectRulesStatic(settings: AppSettings): List<RouteRule> {
    val cidrs = mutableListOf<String>()
    if (settings.ipVersionMode.includesIpv4) cidrs.add("224.0.0.0/3")
    if (settings.ipVersionMode.includesIpv6) cidrs.add("ff00::/8")
    return if (cidrs.isEmpty()) {
        emptyList()
    } else {
        listOf(RouteRule(ipCidr = cidrs, action = "reject"))
    }
}

internal fun ConfigRepository.Companion.resolveOutboundSemantic(
    mode: RuleSetOutboundMode?,
    value: String?,
    context: ConfigRepositoryOutboundSemanticContext
): ConfigRepository.OutboundSemantic {
    val selectorTag = context.selectorTag
    val outbounds = context.outbounds
    val profiles = context.profiles
    val nodeTagResolver = context.nodeTagResolver
    return when (mode ?: RuleSetOutboundMode.PROXY) {
        RuleSetOutboundMode.DIRECT -> ConfigRepository.OutboundSemantic.Direct
        RuleSetOutboundMode.BLOCK -> ConfigRepository.OutboundSemantic.Block
        RuleSetOutboundMode.PROXY -> ConfigRepository.OutboundSemantic.Proxy
        RuleSetOutboundMode.NODE -> {
            val resolvedTag = nodeTagResolver(value)
            if (resolvedTag != null) {
                ConfigRepository.OutboundSemantic.RouteTag(resolvedTag)
            } else {
                Log.w(TAG, "Node ID '$value' not resolved to any tag, falling back to $selectorTag")
                ConfigRepository.OutboundSemantic.FallbackProxy(selectorTag)
            }
        }
        RuleSetOutboundMode.PROFILE -> {
            val profileId = value
            if (profileId.isNullOrBlank()) {
                Log.w(TAG, "Profile ID is null or blank, falling back to $selectorTag")
                return ConfigRepository.OutboundSemantic.FallbackProxy(selectorTag)
            }
            val profileName = profiles.find { it.id == profileId }?.name
            if (profileName == null) {
                Log.w(TAG, "Profile with ID '$profileId' not found, falling back to $selectorTag")
                return ConfigRepository.OutboundSemantic.FallbackProxy(selectorTag)
            }
            val tag = buildProfileRouteTag(profileId, profileName)
            if (outbounds.any { it.tag == tag }) {
                ConfigRepository.OutboundSemantic.RouteTag(tag)
            } else {
                Log.w(TAG, "Profile selector tag '$tag' not found in outbounds, falling back to $selectorTag")
                ConfigRepository.OutboundSemantic.FallbackProxy(selectorTag)
            }
        }
    }
}

internal fun ConfigRepository.Companion.resolveOutboundSemanticForTest(
    input: ConfigRepository.OutboundSemanticTestInput
): ConfigRepository.OutboundSemantic {
    val profileUis = input.profiles.map { it.toUiModel() }
    return resolveOutboundSemantic(
        input.mode,
        input.value,
        ConfigRepositoryOutboundSemanticContext(
            input.selectorTag,
            input.outbounds,
            profileUis,
            input.nodeTagResolver
        )
    )
}

internal fun ConfigRepository.Companion.buildDynamicDnsServerTag(detourTag: String): String {
    val normalized = detourTag
        .lowercase()
        .replace(Regex("[^a-z0-9]+"), "-")
        .trim('-')
        .ifBlank { "tag" }
        .take(24)
    val hash = detourTag.toByteArray(Charsets.UTF_8)
        .fold(0x811c9dc5.toInt()) { acc, byte ->
            (acc xor byte.toInt()) * 0x01000193
        }
        .toUInt()
        .toString(16)
        .padStart(8, '0')
    return "dns-remote-$normalized-$hash"
}

internal fun ConfigRepository.Companion.ensureDynamicRemoteDnsServers(
    dnsServers: MutableList<DnsServer>,
    semantics: List<ConfigRepository.OutboundSemantic>,
    remoteDnsAddr: String,
    remoteStrategy: String?,
    remoteResolver: DomainResolveConfig?,
    connectTimeout: String? = null
) {
    semantics.asSequence()
        .filterIsInstance<ConfigRepository.OutboundSemantic.RouteTag>()
        .map { it.tag }
        .distinct()
        .forEach { detourTag ->
            val serverTag = buildDynamicDnsServerTag(detourTag)
            if (dnsServers.none { it.tag == serverTag }) {
                dnsServers.add(
                    buildDynamicRemoteDnsServer(
                        detourTag = detourTag,
                        remoteDnsAddr = remoteDnsAddr,
                        remoteStrategy = remoteStrategy,
                        remoteResolver = remoteResolver,
                        connectTimeout = connectTimeout
                    )
                )
            }
        }
}

internal fun ConfigRepository.Companion.buildDynamicDnsServersForTest(
    semantics: List<ConfigRepository.OutboundSemantic>,
    remoteDnsAddr: String,
    remoteStrategy: String?,
    remoteResolver: DomainResolveConfig?,
    connectTimeout: String? = null
): List<DnsServer> {
    val servers = mutableListOf<DnsServer>()
    ensureDynamicRemoteDnsServers(servers, semantics, remoteDnsAddr, remoteStrategy, remoteResolver, connectTimeout)
    return servers
}

internal fun ConfigRepository.Companion.buildDynamicRemoteDnsServer(
    detourTag: String,
    remoteDnsAddr: String,
    remoteStrategy: String?,
    remoteResolver: DomainResolveConfig?,
    connectTimeout: String? = null
): DnsServer {
    return buildDnsServer(
        address = remoteDnsAddr,
        tag = buildDynamicDnsServerTag(detourTag),
        detour = detourTag,
        domainStrategy = remoteStrategy,
        domainResolver = remoteResolver,
        connectTimeout = connectTimeout
    )
}

internal fun ConfigRepository.Companion.resolveActiveEchDnsServer(activeTag: String, outbounds: List<Outbound>): String? {
    val activeOutbound = outbounds.firstOrNull { it.tag == activeTag }
    val activeDnsServer = activeOutbound
        ?.tls
        ?.ech
        ?.dnsServer
        ?.trim()
        ?.takeIf { it.isNotBlank() }
    if (activeDnsServer != null) return activeDnsServer

    if (activeOutbound?.tls?.ech?.enabled != true) return null

    val candidates = outbounds
        .mapNotNull { it.tls?.ech?.dnsServer?.trim()?.takeIf(String::isNotBlank) }
        .distinct()
    return candidates.singleOrNull()
}

internal fun ConfigRepository.Companion.needsLegacyEchDnsRepair(config: SingBoxConfig): Boolean {
    return config.outbounds.orEmpty().any { outbound ->
        val ech = outbound.tls?.ech ?: return@any false
        val hasEch = ech.enabled == true ||
            !ech.queryServerName.isNullOrBlank() ||
            !ech.config.isNullOrEmpty()
        hasEch && ech.dnsServer.isNullOrBlank() && ech.config.isNullOrEmpty()
    }
}

internal fun ConfigRepository.Companion.resolveFakeIpRanges(fakeIpRange: String?): ConfigRepositoryFakeIpRanges {
    val ranges = fakeIpRange.orEmpty()
        .split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }

    val inet4Range = ranges.firstOrNull { it.contains(".") } ?: "198.18.0.0/15"
    val inet6Range = ranges.firstOrNull { it.contains(":") } ?: "fc00::/18"
    return ConfigRepositoryFakeIpRanges(inet4Range = inet4Range, inet6Range = inet6Range)
}

internal fun ConfigRepository.Companion.buildFakeIpDnsServer(fakeIpRange: String?): DnsServer {
    val ranges = resolveFakeIpRanges(fakeIpRange)
    return DnsServer(
        tag = "fakeip-dns",
        type = "fakeip",
        inet4Range = ranges.inet4Range,
        inet6Range = ranges.inet6Range
    )
}

internal fun ConfigRepository.Companion.buildFakeIpConfig(fakeIpRange: String?): DnsFakeIpConfig {
    val ranges = resolveFakeIpRanges(fakeIpRange)
    return DnsFakeIpConfig(
        enabled = true,
        inet4Range = ranges.inet4Range,
        inet6Range = ranges.inet6Range
    )
}

internal fun ConfigRepository.Companion.dnsServerTagForSemantic(
    semantic: ConfigRepository.OutboundSemantic,
    fakeDnsEnabled: Boolean,
    directServerTag: String = "local",
    proxyServerTag: String = if (fakeDnsEnabled) "fakeip-dns" else "remote"): String? {
    return when (semantic) {
        ConfigRepository.OutboundSemantic.Direct -> directServerTag
        ConfigRepository.OutboundSemantic.Block -> {
            Log.d(TAG, "DNS rule for Block semantic, skipping DNS server assignment")
            null
        }
        ConfigRepository.OutboundSemantic.Proxy -> proxyServerTag
        is ConfigRepository.OutboundSemantic.FallbackProxy -> proxyServerTag
        is ConfigRepository.OutboundSemantic.RouteTag -> buildDynamicDnsServerTag(semantic.tag)
    }
}

internal fun ConfigRepository.Companion.buildTunFakeIpDnsRulesStatic(
    fakeDnsEnabled: Boolean,
    settings: AppSettings = AppSettings()
): List<DnsRule> {
    if (!fakeDnsEnabled) return emptyList()
    val captureTags = captureInboundTags(settings).takeIf(List<String>::isNotEmpty) ?: return emptyList()
    return listOf(
        DnsRule(
            queryType = listOf("A", "AAAA"),
            inbound = captureTags,
            action = "route",
            server = "fakeip-dns"
        )
    )
}

internal fun ConfigRepository.Companion.buildOutboundDomainResolverDnsRules(outbounds: List<Outbound>): List<DnsRule> {
    val domainToResolver = linkedMapOf<String, DomainResolveConfig>()
    outbounds.forEach { outbound ->
        val domain = outbound.server
            ?.trim()
            ?.takeIf { it.isNotBlank() && !isIpAddressValue(it) }
            ?.let { normalizeDnsRuleDomain(it) }
            ?: return@forEach
        val resolver = outbound.domainResolver ?: return@forEach
        val resolverServer = resolver
            .server
            ?.trim()
            ?.takeIf { it.isNotBlank() && it != "fakeip-dns" }
            ?: return@forEach
        domainToResolver.putIfAbsent(domain, resolver.copy(server = resolverServer))
    }
    return domainToResolver.map { (domain, resolver) ->
        DnsRule(
            domain = listOf(domain),
            queryType = IP_DNS_QUERY_TYPES,
            action = "route",
            server = resolver.server,
            disableCache = resolver.disableCache,
            // 节点域名 TTL 常只有十几秒，后台挂久即过期、唤醒后解析
            // 超时假死；重写为 1800s 让内核缓存前置 IP 半小时。
            rewriteTtl = resolver.rewriteTtl ?: OUTBOUND_DOMAIN_REWRITE_TTL_SECONDS,
            clientSubnet = resolver.clientSubnet
        )
    }
}

internal fun ConfigRepository.Companion.applyDefaultOutboundDomainResolver(
    outbounds: List<Outbound>,
    defaultResolverTag: String,
    defaultResolverStrategy: String? = null): List<Outbound> {
    return outbounds.map { outbound ->
        val server = outbound.server?.trim().orEmpty()
        val existing = outbound.domainResolver
        val existingServer = existing?.server?.trim()?.takeIf(String::isNotBlank)
        val needsDefaultResolver = server.isNotBlank() && !isIpAddressValue(server) ||
            !outbound.domainStrategy.isNullOrBlank()
        val resolverServer = existingServer ?: defaultResolverTag.takeIf { needsDefaultResolver }
        val resolver = resolverServer?.let {
            (existing ?: DomainResolveConfig()).copy(
                server = it,
                strategy = existing?.strategy ?: outbound.domainStrategy ?: defaultResolverStrategy,
                rewriteTtl = existing?.rewriteTtl ?: OUTBOUND_DOMAIN_REWRITE_TTL_SECONDS
            )
        }
        outbound.copy(
            domainResolver = resolver,
            domainStrategy = null
        )
    }
}

internal fun ConfigRepository.Companion.buildEchAwareHttpsSvcbDnsRules(
    blockQuic: Boolean,
    outbounds: List<Outbound>,
    echQueryServerTag: String
): List<DnsRule> {
    val rules = buildEchDnsRules(outbounds, echQueryServerTag).toMutableList()
    val hasEchOutbound = outbounds.any { it.tls?.ech?.enabled == true }
    if (blockQuic && hasEchOutbound) {
        rules.add(
            DnsRule(
                queryType = listOf("HTTPS", "SVCB"),
                action = "predefined",
                rcode = JsonPrimitive("NOERROR")
            )
        )
    }
    return rules
}

internal fun ConfigRepository.Companion.buildEchDnsRules(outbounds: List<Outbound>, serverTag: String): List<DnsRule> {
    val queryServerNames = outbounds
        .mapNotNull { it.tls?.ech?.queryServerName?.trim() }
        .filter { it.isNotBlank() }
        .distinct()
    if (queryServerNames.isEmpty()) {
        return emptyList()
    }
    return listOf(
        DnsRule(
            action = "route",
            domain = queryServerNames,
            queryType = listOf("HTTPS", "SVCB"),
            server = serverTag
        )
    )
}

/**
 * ECH query routing that actually uses each node's ech.dns_server.
 *
 * Nodes whose ECH config names a DNS server get a dedicated direct
 * dns-ech-N server (no detour: the HTTPS/SVCB lookup must not depend on
 * the proxy outbound that itself needs the ECH config) and their
 * query_server_name routes to it. Nodes without one fall back to
 * [fallbackServerTag] (bootstrap), as before. An unparseable dns_server
 * value also falls back instead of failing config generation or silently
 * dropping the rule. Returns (servers to add, rules to add); the
 * blockQuic predefined rule stays last, matching
 * buildEchAwareHttpsSvcbDnsRules.
 */
internal fun ConfigRepository.Companion.buildEchDnsServersAndRules(
    blockQuic: Boolean,
    outbounds: List<Outbound>,
    fallbackServerTag: String
): Pair<List<DnsServer>, List<DnsRule>> {
    // query_server_name -> dns_server address (first non-blank wins for a
    // name shared by several nodes; deterministic in outbound order).
    val addressByQueryName = linkedMapOf<String, String?>()
    outbounds.forEach { outbound ->
        val ech = outbound.tls?.ech ?: return@forEach
        val queryName = ech.queryServerName?.trim()?.takeIf(String::isNotBlank) ?: return@forEach
        val address = ech.dnsServer?.trim()?.takeIf(String::isNotBlank)
        val existing = addressByQueryName[queryName]
        if (queryName !in addressByQueryName || (existing == null && address != null)) {
            addressByQueryName[queryName] = address
        }
    }
    if (addressByQueryName.isEmpty()) {
        val hasEchOutbound = outbounds.any { it.tls?.ech?.enabled == true }
        val rules = if (blockQuic && hasEchOutbound) {
            listOf(
                DnsRule(
                    queryType = listOf("HTTPS", "SVCB"),
                    action = "predefined",
                    rcode = JsonPrimitive("NOERROR")
                )
            )
        } else {
            emptyList()
        }
        return emptyList<DnsServer>() to rules
    }

    val servers = mutableListOf<DnsServer>()
    val tagByAddress = linkedMapOf<String, String>()
    fun serverTagFor(address: String?): String {
        if (address == null) return fallbackServerTag
        tagByAddress[address]?.let { return it }
        val tag = "dns-ech-${tagByAddress.size + 1}"
        val server = runCatching {
            buildDnsServer(
                address = address,
                tag = tag,
                domainResolver = buildDnsResolverForAddress(address)
            )
        }.getOrNull() ?: return fallbackServerTag
        tagByAddress[address] = tag
        servers.add(server)
        return tag
    }

    val namesByServerTag = linkedMapOf<String, MutableList<String>>()
    addressByQueryName.forEach { (queryName, address) ->
        namesByServerTag.getOrPut(serverTagFor(address)) { mutableListOf() }.add(queryName)
    }
    val rules = namesByServerTag.map { (serverTag, queryNames) ->
        DnsRule(
            action = "route",
            domain = queryNames.distinct(),
            queryType = listOf("HTTPS", "SVCB"),
            server = serverTag
        )
    }.toMutableList()
    if (blockQuic && outbounds.any { it.tls?.ech?.enabled == true }) {
        rules.add(
            DnsRule(
                queryType = listOf("HTTPS", "SVCB"),
                action = "predefined",
                rcode = JsonPrimitive("NOERROR")
            )
        )
    }
    return servers to rules
}

internal fun ConfigRepository.Companion.buildDnsRouteToDirect(
    serverTag: String,
    rule: DnsRule
): DnsRule {
    return rule.copy(action = "route", server = serverTag)
}

internal fun ConfigRepository.Companion.buildDnsRouteToNonDirect(
    fakeDnsEnabled: Boolean,
    serverTag: String,
    rule: DnsRule
): List<DnsRule> {
    fun dnsRouteTo(server: String, currentRule: DnsRule): DnsRule =
        currentRule.copy(action = "route", server = server)

    val routedRule = if (fakeDnsEnabled) {
        rule.copy(queryType = IP_DNS_QUERY_TYPES)
    } else {
        rule
    }
    return listOf(dnsRouteTo(serverTag, routedRule))
}

internal fun ConfigRepository.Companion.buildOrderedDnsRules(
    entries: List<Pair<DnsRule, ConfigRepository.OutboundSemantic>>,
    fakeDnsEnabled: Boolean,
    directServerTag: String,
    proxyServerTag: String
): List<DnsRule> = buildList {
    entries.forEach { (rule, semantic) ->
        if (semantic == ConfigRepository.OutboundSemantic.Block) {
            add(rule.copy(action = "predefined", rcode = JsonPrimitive("NOERROR")))
            return@forEach
        }
        val serverTag = dnsServerTagForSemantic(
            semantic = semantic,
            fakeDnsEnabled = fakeDnsEnabled,
            directServerTag = directServerTag,
            proxyServerTag = proxyServerTag
        ) ?: return@forEach
        if (serverTag == directServerTag) {
            add(buildDnsRouteToDirect(serverTag, rule))
        } else {
            addAll(buildDnsRouteToNonDirect(fakeDnsEnabled, serverTag, rule))
        }
    }
}

internal fun ConfigRepository.Companion.buildCustomDnsRuleMatcher(type: RuleType, values: List<String>): DnsRule? {
    return when (type) {
        RuleType.DOMAIN -> DnsRule(domain = values)
        RuleType.DOMAIN_SUFFIX -> DnsRule(domainSuffix = values)
        RuleType.DOMAIN_KEYWORD -> DnsRule(domainKeyword = values)
        // 内核已移除 DNS 规则 geosite 字段（sanitize 会整条丢弃），转成
        // rule_set 形式：cn -> geosite-cn，与默认规则集 tag 对齐；
        // 规则集未启用/未下载时 sanitize 按 availableRuleSetTags 丢弃并在
        // Part7 打日志，不再生成必被丢的 geosite 规则。
        RuleType.GEOSITE -> DnsRule(
            ruleSet = values.map { value ->
                val name = value.trim().removePrefix("geosite:")
                if (name.startsWith("geosite-")) name else "geosite-$name"
            }.distinct()
        )
        else -> null
    }
}

internal fun ConfigRepository.Companion.resolveProxyDnsDetourTagForTest(
    selectorTag: String,
    outbounds: List<Outbound> = emptyList()
): String {
    fun resolveCurrent(tag: String): String {
        val outbound = outbounds.firstOrNull { it.tag == tag } ?: return tag
        return when (outbound.type) {
            "selector" -> resolveCurrent(outbound.default ?: outbound.outbounds?.firstOrNull() ?: tag)
            "urltest", "url-test" -> resolveCurrent(outbound.outbounds?.firstOrNull() ?: tag)
            else -> tag
        }
    }
    return resolveCurrent(selectorTag)
}

internal fun ConfigRepository.Companion.resolveRunDnsFinalServerForTest(
    routingMode: RoutingMode,
    defaultRule: DefaultRule,
    fakeDnsEnabled: Boolean,
    proxyServerTag: String,
    stableRemoteServerTag: String = "remote",
    directServerTag: String = "local"): String {
    return when (routingMode) {
        RoutingMode.GLOBAL_PROXY -> stableRemoteServerTag
        RoutingMode.RULE -> when (defaultRule) {
            DefaultRule.PROXY -> proxyServerTag
            DefaultRule.DIRECT -> directServerTag
            DefaultRule.BLOCK -> if (fakeDnsEnabled) stableRemoteServerTag else proxyServerTag
        }
    }
}

internal fun ConfigRepository.Companion.sanitizeInjectedDnsServerForRuntime(
    server: DnsServer,
    routingMode: RoutingMode,
    proxyDetourTag: String,
    directDnsServerTags: Set<String> = emptySet()): DnsServer {
    val normalizedServer = normalizeInjectedDnsServer(server)
    val serverTag = normalizedServer.tag?.trim().orEmpty()
    val t = normalizedServer.type?.lowercase().orEmpty()
    val shouldKeepDirect = serverTag.isNotBlank() && serverTag in directDnsServerTags
    val shouldPreserve = shouldKeepDirect ||
        !normalizedServer.detour.isNullOrBlank() ||
        t in setOf("fakeip", "local", "hosts", "dhcp", "resolved")
    return if (shouldPreserve) normalizedServer else normalizedServer.copy(detour = proxyDetourTag)
}

internal fun ConfigRepository.Companion.normalizeInjectedDnsServer(server: DnsServer): DnsServer {
    val tag = server.tag?.trim()?.takeIf(String::isNotBlank)
    val legacyAddress = server.address?.trim()?.takeIf(String::isNotBlank)
    require(!legacyAddress.orEmpty().startsWith("rcode://", ignoreCase = true)) {
        "rcode DNS server must be migrated to a predefined DNS rule"
    }

    val declaredType = server.type?.trim()?.lowercase()?.takeIf {
        it.isNotBlank() && it != "legacy"
    }
    val converted = legacyAddress?.let { address ->
        buildDnsServer(
            address = address,
            tag = tag.orEmpty(),
            detour = server.detour,
            domainStrategy = server.addressStrategy ?: server.domainStrategy,
            domainResolver = server.domainResolver ?: server.addressResolver
                ?.trim()
                ?.takeIf(String::isNotBlank)
                ?.let { DomainResolveConfig(server = it) }
        )
    }
    val type = declaredType ?: converted?.type ?: "udp".takeIf { !server.server.isNullOrBlank() }
        ?: throw IllegalArgumentException("DNS server ${tag.orEmpty()} has no type or legacy address")
    val remoteServer = server.server?.trim()?.takeIf(String::isNotBlank) ?: converted?.server
    val resolverInput = server.domainResolver ?: converted?.domainResolver ?: server.addressResolver
        ?.trim()
        ?.takeIf(String::isNotBlank)
        ?.let { DomainResolveConfig(server = it) }
    val resolverServer = resolverInput?.server?.trim()?.takeIf(String::isNotBlank)
        ?: DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG.takeIf {
            !remoteServer.isNullOrBlank() && !isIpAddressValue(remoteServer) &&
                tag != DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
        }
    val resolver = resolverServer?.let {
        (resolverInput ?: DomainResolveConfig()).copy(
            server = it,
            strategy = resolverInput?.strategy ?: server.addressStrategy ?: server.domainStrategy
        )
    }
    val normalizedServer = server.copy(
        tag = tag,
        type = type,
        server = remoteServer,
        serverPort = server.serverPort ?: converted?.serverPort,
        pathRaw = server.pathRaw ?: converted?.pathRaw,
        domainResolver = resolver,
        domainStrategy = null,
        fallbackDelay = server.fallbackDelay ?: server.addressFallbackDelay ?: converted?.fallbackDelay,
        interfaceName = server.interfaceName ?: converted?.interfaceName,
        address = null,
        addressResolver = null,
        addressStrategy = null,
        addressFallbackDelay = null,
        // 旧格式 server 级 client_subnet/strategy 内核新格式不支持，
        // 统一在此清除（订阅与 DNS override 两条路径同一口径，
        // override 不再因这两个字段整份被拒）。
        clientSubnet = null,
        strategy = null
    )
    return when (type) {
        "local" -> normalizedServer.copy(server = null, serverPort = null, pathRaw = null)
        "fakeip" -> normalizedServer.copy(
            server = null,
            serverPort = null,
            pathRaw = null,
            domainResolver = null,
            detour = null
        )
        "dhcp" -> normalizedServer.copy(
            server = null,
            serverPort = null,
            pathRaw = null,
            interfaceName = normalizedServer.interfaceName?.takeUnless { it.equals("auto", ignoreCase = true) }
        )
        else -> normalizedServer
    }
}
