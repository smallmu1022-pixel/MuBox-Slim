@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons")

package com.mubox.app.repository

import android.util.Log
import com.mubox.app.core.LocalResolverImpl
import com.mubox.app.model.*
import com.mubox.app.repository.config.InboundBuilder
import java.io.File
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal fun ConfigRepository.buildRunLogConfig(settings: AppSettings): LogConfig {
    return LogConfig(
        level = ConfigRepository.resolveRunLogLevel(settings.resolvedTrafficCaptureMode()),
        timestamp = true
    )
}

internal fun ConfigRepository.getOrCreateClashApiSecret(): String {
    val secretFile = File(context.noBackupFilesDir, "clash_api.secret")
    val existing = runCatching {
        secretFile.takeIf(File::isFile)?.readText(Charsets.UTF_8)
    }.getOrNull()
    val secret = ConfigRepository.resolveClashApiSecret(existing) {
        buildString {
            repeat(2) { append(UUID.randomUUID().toString().replace("-", "")) }
        }
    }
    if (secret != existing?.trim()) {
        ConfigRepository.writeTextFileAtomically(secretFile, secret)
    }
    return secret
}

internal fun ConfigRepository.buildRunExperimentalConfig(
    settings: AppSettings,
    activeProfileId: String
): ExperimentalConfig {
    val singboxDataDir = File(context.filesDir, "singbox_data").also { it.mkdirs() }

    val clashApiPort = findAvailablePort(9090)
    val clashApi = ClashApiConfig(
        externalController = "127.0.0.1:$clashApiPort",
        secret = getOrCreateClashApiSecret(),
        defaultMode = "rule"
    )

    return ExperimentalConfig(
        cacheFile = CacheFileConfig(
            enabled = true,
            path = File(singboxDataDir, "cache.db").absolutePath,
            cacheId = activeProfileId,
            storeFakeip = settings.fakeDnsEnabled
        ),
        clashApi = clashApi
    )
}

internal fun ConfigRepository.buildRunInbounds(
    settings: AppSettings,
    rootRoutingPlan: RootAppRoutingPlan? = null
): List<Inbound> =
    InboundBuilder.build(
        settings.copy(tunMtu = getEffectiveTunMtu(settings)),
        rootRoutingPlan
    )

internal fun ConfigRepository.resolveRunDnsFinalServer(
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

@Suppress(
    "LongMethod",
    "CyclomaticComplexMethod",
    "CognitiveComplexMethod",
    "NestedBlockDepth"
)
internal fun ConfigRepository.buildRunDns(
    settings: AppSettings,
    validRuleSets: List<RuleSetConfig>,
    outboundsContext: ConfigRepositoryRunOutboundsContext,
    dnsOverride: DnsConfig? = null,
    originalDns: DnsConfig? = null,
    rootRoutingPlan: RootAppRoutingPlan? = null,
    rootBindings: List<RootLaneRuntimeBinding>? = rootRoutingPlan?.let(ConfigRepository::buildRootLaneRuntimeBindings)
): DnsConfig {
    val dnsServers = mutableListOf<DnsServer>()
    val dnsRules = mutableListOf<DnsRule>()
    val customDomainDnsRules = mutableListOf<DnsRule>()
    val appDnsRules = mutableListOf<DnsRule>()
    val ruleSetDnsRules = mutableListOf<DnsRule>()
    val rootProtectedInboundTags = rootRoutingPlan?.let {
        // Include the namespace even when this generation contains no application lanes.
        rootBindings.orEmpty().flatMap(RootLaneRuntimeBinding::inboundTags).toSet() + "root-lane-"
    }.orEmpty()
    ConfigRepository.requireNoRootDnsInboundOverrides(originalDns?.rules.orEmpty(), rootProtectedInboundTags)

    val profiles = _profiles.value
    val proxyDetourTag = outboundsContext.selectorTag
    val proxyServerTag = ConfigRepository.buildDynamicDnsServerTag(proxyDetourTag)
    val directServerTag = "local"

    fun parseDomainList(input: String): List<String> {
        return input
            .split("\n", "\r", ";")
            .flatMap { rawEntry ->
                val entry = rawEntry.trim()
                when {
                    entry.isEmpty() -> emptyList()
                    entry.contains(",") && !entry.contains(".") -> {
                        entry.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    }

                    else -> listOf(entry)
                }
            }
            .distinct()
    }

    val localDnsAddr = ConfigRepository.normalizeLocalDns(settings.localDns)
    // L2: the effective address is the fallback URL while the primary is
    // unhealthy (RemoteDnsHealthStore); everything downstream (remote server,
    // dynamic servers, bootstrap rules) derives from it.
    val remoteDnsAddr = ConfigRepository.resolveEffectiveRemoteDns(settings)
    val bootstrapStrategy = resolveDnsStrategy(settings.serverAddressStrategy, settings.ipVersionMode)
    val bootstrapTag = "dns-bootstrap"
    dnsServers.add(
        ConfigRepository.buildBootstrapDnsServer(
            localDnsAddress = localDnsAddr,
            tag = bootstrapTag,
            domainStrategy = bootstrapStrategy
        )
    )

    // ECH HTTPS/SVCB queries go to each node's own ech.dns_server when
    // set (dedicated dns-ech-* servers), bootstrap otherwise.
    val (echDnsServers, echDnsRules) = ConfigRepository.buildEchDnsServersAndRules(
        blockQuic = settings.blockQuic,
        outbounds = outboundsContext.outbounds,
        fallbackServerTag = bootstrapTag
    )
    dnsServers.addAll(echDnsServers)
    dnsRules.addAll(echDnsRules)
    // L2: the DNS query timeout is now the dnsQueryTimeoutSec setting
    // (dnsTimeoutString maps <= 0 to the 10s default, then clamps 3..10).
    val dnsTimeout = ConfigRepository.dnsTimeoutString(settings.dnsQueryTimeoutSec)
    val localResolver = ConfigRepository.buildDnsResolverForAddress(localDnsAddr)
    val localServer = ConfigRepository.buildDnsServer(
        address = localDnsAddr,
        tag = "local",
        domainStrategy = resolveDirectDnsStrategy(settings.directDnsStrategy, settings.ipVersionMode),
        domainResolver = localResolver
    )
    dnsServers.add(localServer)
    val remoteResolver = ConfigRepository.buildDnsResolverForAddress(remoteDnsAddr)
    val remoteDetour = proxyDetourTag
    val remoteServer = ConfigRepository.buildDnsServer(
        address = remoteDnsAddr,
        tag = "remote",
        detour = remoteDetour,
        domainStrategy = resolveDnsStrategy(settings.remoteDnsStrategy, settings.ipVersionMode),
        domainResolver = remoteResolver,
        connectTimeout = ConfigRepository.remoteDnsConnectTimeoutString(
            settings.dnsQueryTimeoutSec
        )
    )
    dnsServers.add(remoteServer)
    val remoteStrategy = resolveDnsStrategy(settings.remoteDnsStrategy, settings.ipVersionMode)
    ConfigRepository.ensureDynamicRemoteDnsServers(
        dnsServers = dnsServers,
        semantics = listOf(ConfigRepository.OutboundSemantic.RouteTag(proxyDetourTag)),
        remoteDnsAddr = remoteDnsAddr,
        remoteStrategy = remoteStrategy,
        remoteResolver = remoteResolver,
        connectTimeout = ConfigRepository.remoteDnsConnectTimeoutString(
            settings.dnsQueryTimeoutSec
        )
    )
    val bootstrapDnsAddresses = listOf(localDnsAddr, remoteDnsAddr)

    dnsRules.addAll(
        ConfigRepository.buildBootstrapDnsRules(
            serverAddresses = bootstrapDnsAddresses,
            bootstrapV4Tag = bootstrapTag,
            bootstrapV6Tag = bootstrapTag,
            bootstrapTag = bootstrapTag
        )
    )

    if (settings.fakeDnsEnabled) {
        dnsServers.add(ConfigRepository.buildFakeIpDnsServer(settings.fakeIpRange))
    }
    val customDomainRulesForDns = settings.customRules
        .filter { ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled }
        .filter {
            it.type == RuleType.DOMAIN ||
                it.type == RuleType.DOMAIN_SUFFIX ||
                it.type == RuleType.DOMAIN_KEYWORD ||
                it.type == RuleType.GEOSITE
        }
    val domainSemantics = mutableListOf<ConfigRepository.OutboundSemantic>()

    if (customDomainRulesForDns.isNotEmpty()) {
        val orderedRules = mutableListOf<Pair<DnsRule, ConfigRepository.OutboundSemantic>>()

        fun addDnsRuleForSemantic(rule: DnsRule, semantic: ConfigRepository.OutboundSemantic) {
            domainSemantics.add(semantic)
            orderedRules.add(rule to semantic)
        }

        customDomainRulesForDns.forEach { rule ->
            val values = rule.value
                .split("\n", "\r", ",", ";")
                .map { it.trim() }
                .filter { it.isNotEmpty() }

            if (values.isEmpty()) return@forEach

            val semantic = ConfigRepository.resolveAppOutboundSemanticStrict(
                mode = ConfigRepository.resolveCustomRuleOutboundMode(rule.outboundMode, rule.outbound),
                value = rule.outboundValue,
                context = ConfigRepositoryOutboundSemanticContext(
                    selectorTag = outboundsContext.selectorTag,
                    outbounds = outboundsContext.outbounds,
                    profiles = profiles,
                    nodeTagResolver = outboundsContext.ruleNodeTagResolver
                ),
                label = "DNS 自定义规则「${rule.name}」"
            )

            val matcher = ConfigRepository.buildCustomDnsRuleMatcher(rule.type, values.distinct())
            if (rule.type == RuleType.GEOSITE && matcher != null) {
                val availableTags = validRuleSets.mapNotNull { it.tag }.toSet()
                val missing = matcher.ruleSet.orEmpty().filter { it !in availableTags }
                if (missing.isNotEmpty()) {
                    Log.w(
                        ConfigRepository.TAG,
                        "自定义 GEOSITE 规则「${rule.name}」的 DNS 半边需要规则集 " +
                            "$missing，未启用/未下载时 DNS 规则不生效"
                    )
                }
            }
            matcher?.let { addDnsRuleForSemantic(it, semantic) }
        }

        customDomainDnsRules.addAll(
            ConfigRepository.buildOrderedDnsRules(
                entries = orderedRules,
                fakeDnsEnabled = settings.fakeDnsEnabled,
                directServerTag = directServerTag,
                proxyServerTag = proxyServerTag
            )
        )
    }
    val validRuleSetTags = validRuleSets.mapNotNull { it.tag }.toSet()
    val ipOnlyRuleSetTags = validRuleSets.mapNotNull { ruleSet ->
        val tag = ruleSet.tag ?: return@mapNotNull null
        val path = ruleSet.path ?: return@mapNotNull null
        tag.takeIf {
            ConfigRepository.detectRuleSetRuleTypeStatic(File(path), tag) ==
                ConfigRepository.RuleSetRuleType.IP
        }
    }.toSet()
    val orderedRuleSetRules = mutableListOf<Pair<DnsRule, ConfigRepository.OutboundSemantic>>()
    val ruleSetSemantics = mutableListOf<ConfigRepository.OutboundSemantic>()

    fun addRuleSetDnsRule(rule: DnsRule, semantic: ConfigRepository.OutboundSemantic) {
        ruleSetSemantics.add(semantic)
        orderedRuleSetRules.add(rule to semantic)
    }

    ConfigRepository.sortRuleSetsForRouting(
        settings.ruleSets.filter {
            ConfigRepository.shouldApplyRuleSetRules(settings.routingMode) && it.enabled
        }
    ).forEach { ruleSet ->
        val tag = ruleSet.tag
        if (tag.isBlank() || tag !in validRuleSetTags) return@forEach

        val ruleSetConfig = validRuleSets.find { it.tag == tag }
        val ruleSetPath = ruleSetConfig?.path ?: return@forEach
        val ruleSetFile = File(ruleSetPath)
        val ruleType = ConfigRepository.detectRuleSetRuleTypeStatic(ruleSetFile, tag)

        // Only add domain-based or mixed rulesets to DNS rules.
        // Pure IP rulesets (like GeoIP) should only be used in Route rules.
        if (ruleType == ConfigRepository.RuleSetRuleType.IP) {
            Log.d(ConfigRepository.TAG, "Skipping IP-only ruleset in DNS rules: $tag")
            return@forEach
        }

        val semantic = ConfigRepository.resolveAppOutboundSemanticStrict(
            mode = ConfigRepository.resolveRuleSetOutboundMode(ruleSet.outboundMode),
            value = ruleSet.outboundValue,
            context = ConfigRepositoryOutboundSemanticContext(
                selectorTag = outboundsContext.selectorTag,
                outbounds = outboundsContext.outbounds,
                profiles = profiles,
                nodeTagResolver = outboundsContext.ruleNodeTagResolver
            ),
            label = "DNS 规则集「${ruleSet.tag}」"
        )
        addRuleSetDnsRule(
            DnsRule(
                ruleSet = listOf(tag),
                inbound = ConfigRepository.normalizeRuleSetInboundTags(ruleSet.inbounds, settings)
            ),
            semantic
        )
    }

    ruleSetDnsRules.addAll(
        ConfigRepository.buildOrderedDnsRules(
            entries = orderedRuleSetRules,
            fakeDnsEnabled = settings.fakeDnsEnabled,
            directServerTag = directServerTag,
            proxyServerTag = proxyServerTag
        )
    )
    val orderedPackageRules = mutableListOf<Pair<DnsRule, ConfigRepository.OutboundSemantic>>()
    val packageSemantics = mutableListOf<ConfigRepository.OutboundSemantic>()

    fun addPackageDnsRule(rule: DnsRule, semantic: ConfigRepository.OutboundSemantic) {
        packageSemantics.add(semantic)
        orderedPackageRules.add(rule to semantic)
    }

    if (rootRoutingPlan != null) {
        require(rootRoutingPlan.fakeDnsEnabled == settings.fakeDnsEnabled) { "Root Fake DNS snapshot mismatch" }
        requireNotNull(rootBindings).forEach { binding ->
            appDnsRules.add(binding.dnsRule)
            packageSemantics.add(ConfigRepository.rootLaneSemantic(binding.lane))
        }
    } else {
        settings.appRules
            .filter { ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled }
            .forEach { rule ->
                val packageNames = resolvePackagesSharingUid(
                    filterVpnCapturedPackages(settings, listOf(rule.packageName))
                )
                if (packageNames.isEmpty()) return@forEach
                val semantic = ConfigRepository.resolveAppOutboundSemanticStrict(
                    mode = ConfigRepository.resolveAppRuleOutboundMode(rule.outboundMode),
                    value = rule.outboundValue,
                    context = ConfigRepositoryOutboundSemanticContext(
                        selectorTag = outboundsContext.selectorTag,
                        outbounds = outboundsContext.outbounds,
                        profiles = profiles,
                        nodeTagResolver = outboundsContext.ruleNodeTagResolver
                    ),
                    label = "应用「${rule.appName.ifBlank { rule.packageName }}」"
                )
                addPackageDnsRule(DnsRule(packageName = packageNames), semantic)
            }
        settings.appGroups
            .filter { ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled }
            .forEach { group ->
                val packageNames = resolvePackagesSharingUid(
                    filterVpnCapturedPackages(settings, group.apps.map { it.packageName })
                )
                if (packageNames.isEmpty()) return@forEach
                val semantic = ConfigRepository.resolveAppOutboundSemanticStrict(
                    mode = ConfigRepository.resolveAppGroupOutboundMode(group.outboundMode),
                    value = group.outboundValue,
                    context = ConfigRepositoryOutboundSemanticContext(
                        selectorTag = outboundsContext.selectorTag,
                        outbounds = outboundsContext.outbounds,
                        profiles = profiles,
                        nodeTagResolver = outboundsContext.ruleNodeTagResolver
                    ),
                    label = "应用分组「${group.name}」"
                )
                addPackageDnsRule(DnsRule(packageName = packageNames), semantic)
            }
    }

    appDnsRules.addAll(
        ConfigRepository.buildOrderedDnsRules(
            entries = orderedPackageRules,
            fakeDnsEnabled = settings.fakeDnsEnabled,
            directServerTag = directServerTag,
            proxyServerTag = proxyServerTag
        )
    )
    // B3：Google Play 专线保护（抄 OwnBox）：Play 域名强制走远程 DNS，插在用户
    // DNS 规则之前，防止 geosite:cn 等用户规则提前把 Play 域名劫持到国内 DNS。
    dnsRules.add(ConfigRepository.buildGooglePlayProtectionDnsRule())
    dnsRules.addAll(
        ConfigRepository.mergeUserDnsRules(
            domainRules = customDomainDnsRules,
            appRules = appDnsRules,
            ruleSetRules = ruleSetDnsRules
        )
    )
    ConfigRepository.ensureDynamicRemoteDnsServers(
        dnsServers = dnsServers,
        semantics = domainSemantics + ruleSetSemantics + packageSemantics,
        remoteDnsAddr = remoteDnsAddr,
        remoteStrategy = remoteStrategy,
        remoteResolver = remoteResolver,
        connectTimeout = dnsTimeout
    )

    dnsRules.addAll(ConfigRepository.buildOutboundDomainResolverDnsRules(outboundsContext.outbounds))

    val finalServer = resolveRunDnsFinalServer(
        routingMode = settings.routingMode,
        defaultRule = settings.defaultRule,
        fakeDnsEnabled = settings.fakeDnsEnabled,
        proxyServerTag = proxyServerTag
    )

    if (settings.fakeDnsEnabled) {
        val fakeIpExcludeDomains = buildList {
            parseDomainList(settings.fakeIpExcludeDomains).forEach { add(it) }
            val defaultExcludes = settings.fakeDnsExcludedDomains
                .takeIf { it.isNotBlank() }
                ?.split("\n", "\r")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?: AppSettings.DEFAULT_FAKE_DNS_EXCLUDED_DOMAINS
                    .split("\n", "\r")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            defaultExcludes.filter { it !in this }.forEach { add(it) }
        }.distinct()

        if (fakeIpExcludeDomains.isNotEmpty()) {
            dnsRules.addAll(
                ConfigRepository.buildFakeIpExcludeDnsRules(
                    values = fakeIpExcludeDomains,
                    serverTag = finalServer
                )
            )
        }
    }

    val fakeIpConfig = if (settings.fakeDnsEnabled) {
        ConfigRepository.buildFakeIpConfig(settings.fakeIpRange)
    } else {
        null
    }

    val directOverrideDnsServerTags =
        ConfigRepository.resolveDnsOverrideDirectDnsServerTags(outboundsContext.outbounds, originalDns) +
            ConfigRepository.resolveDnsOverrideDirectDnsServerTags(outboundsContext.outbounds, dnsOverride)

    fun sanitizeDnsServer(server: DnsServer): DnsServer {
        return ConfigRepository.sanitizeInjectedDnsServerForRuntime(
            server,
            settings.routingMode,
            proxyDetourTag,
            directOverrideDnsServerTags
        )
    }

    val rootProtectedServerTags = if (rootRoutingPlan != null) {
        dnsServers.mapNotNull(DnsServer::tag).toSet()
    } else {
        emptySet()
    }
    // 追加订阅原始配置中的 DNS servers 和 rules
    if (originalDns != null) {
        originalDns.servers?.forEach { server ->
            if (server.tag != null && dnsServers.none { it.tag == server.tag }) {
                runCatching { sanitizeDnsServer(server) }
                    .getOrNull()
                    ?.takeIf(ConfigRepository::isDnsServerValidForRuntime)
                    ?.let(dnsServers::add)
            }
        }
        originalDns.rules?.forEach { rule ->
            dnsRules.add(
                rule.copy(inbound = ConfigRepository.normalizeRuleSetInboundTags(rule.inbound, settings))
            )
        }
    }

    dnsRules.addAll(
        ConfigRepository.buildDefaultDnsBlockRules(
            routingMode = settings.routingMode,
            defaultRule = settings.defaultRule
        )
    )
    dnsRules.addAll(ConfigRepository.buildTunFakeIpDnsRulesStatic(settings.fakeDnsEnabled, settings))

    // item 5/6：本地解析器前置缓存与 sing-box 自身缓存用同一个开关；
    // 配置生成时同步，关时 LocalResolverImpl 旁路缓存。
    LocalResolverImpl.cacheEnabled = settings.dnsCacheEnabled

    val baseDnsConfig = DnsConfig(
        servers = dnsServers,
        rules = dnsRules,
        finalServer = finalServer,
        strategy = resolveDnsStrategy(settings.dnsStrategy, settings.ipVersionMode),
        disableCache = !settings.dnsCacheEnabled,
        // 订阅原始 DNS 顶层选项接线（此前只取 servers/rules，这四项被丢）；
        // 用户 DNS override 仍可覆盖（applyDnsOverride 合并口径不变）。
        disableExpire = originalDns?.disableExpire,
        reverseMapping = originalDns?.reverseMapping,
        cacheCapacity = originalDns?.cacheCapacity,
        clientSubnet = originalDns?.clientSubnet,
        timeout = dnsTimeout,
        fakeip = fakeIpConfig
    )

    val runtimeDns = if (dnsOverride != null) {
        ConfigRepository.applyDnsOverride(
            baseDnsConfig,
            dnsOverride.copy(
                rules = dnsOverride.rules?.map { rule ->
                    rule.copy(inbound = ConfigRepository.normalizeRuleSetInboundTags(rule.inbound, settings))
                }
            ),
            protectedServerTags = rootProtectedServerTags,
            protectedInboundTags = rootProtectedInboundTags,
            sanitizeServer = ::sanitizeDnsServer
        )
    } else {
        baseDnsConfig
    }
    val runtimeServerTags = runtimeDns.servers.orEmpty().mapNotNullTo(mutableSetOf()) { it.tag }
    return runtimeDns.copy(
        // sing-box 1.14 removed these legacy top-level DNS options. Keep them in
        // the import model, but never emit them into the runtime configuration.
        rules = ConfigRepository.sanitizeDnsRulesForRuntime(
            runtimeDns.rules.orEmpty(),
            runtimeServerTags,
            ipOnlyRuleSetTags,
            availableRuleSetTags = validRuleSetTags
        ),
        independentCache = null,
        fakeip = null
    )
}

