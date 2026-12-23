@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons")

package com.mubox.app.repository

import android.util.Log
import com.mubox.app.model.*
import com.mubox.app.model.effectiveDetourRefs
import com.mubox.app.model.isSelectorOrUrlTestGroup
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/**
 * 跨配置前置代理引用（`profileId::节点名`）在运行配置生成早期尚未解析，
 * 目标节点要到后面才会被拉入。校验阶段若带着未解析引用送 checkConfig，
 * 出口节点会被误判无效并丢弃，最终 PROXY selector 里找不到选中节点。
 * 因此校验副本临时剥离这类引用；原 outbound 不变，最终 detour 存在性
 * 仍由 buildRunOutbounds 末尾的归一化校验兜底，真失效引用不会被放过。
 */
internal fun stripUnresolvedCrossProfileDetourForValidation(outbound: Outbound): Outbound {
    val refs = outbound.effectiveDetourRefs()
    // 多选引用在运行配置生成末尾才展开为 urltest 组，校验阶段一律剥离；
    // 单选跨配置引用同理。原 outbound 不变，存在性由末尾校验兜底。
    return if (refs.size > 1 || refs.any { it.contains("::") }) {
        outbound.copy(detour = null, detours = null)
    } else {
        outbound
    }
}

/** 前置代理多选展开的 urltest 组 tag，避开已有 tag。 */
internal fun buildDetourAutoGroupTag(ownerTag: String, existingTags: Set<String>): String {
    val base = "detour-auto-$ownerTag"
    if (base !in existingTags) return base
    var index = 2
    while ("$base-$index" in existingTags) index++
    return "$base-$index"
}

/** detour selector tag：selectOutbound 只能切 selector，不能切 urltest。 */
internal fun buildDetourSelectorTag(ownerTag: String, existingTags: Set<String>): String {
    val base = "detour-sel-$ownerTag"
    if (base !in existingTags) return base
    var index = 2
    while ("$base-$index" in existingTags) index++
    return "$base-$index"
}

/**
 * 把多选前置代理展开为 detour-auto urltest 组，并把组插到 owner 之前。
 *
 * 顺序是拓扑序要求：sing-box 按 outbound 列表顺序创建并 Start，owner
 * （如 XHTTP 出口）若排在组之前，它构造/启动时穿过尚未 Start 的 urltest
 * 组拨号会在上游 nil group Touch 处 panic 杀进程。组必须先于 owner
 * 出现，不能像旧实现那样统一追加到列表末尾。单选/无前置/分组的
 * 归一化口径与旧实现一致。
 */
internal fun expandDetourAutoGroups(
    outbounds: List<Outbound>,
    existingTags: Set<String>,
    nodeTagResolver: (String?) -> String?,
    groupUrl: () -> String
): List<Outbound> {
    val detourGroupTags = existingTags.toMutableSet()
    val result = mutableListOf<Outbound>()
    for (outbound in outbounds) {
        // 分组无 dial 字段：忽略存量前置引用，不展开 detour-auto 孤儿组。
        if (outbound.isSelectorOrUrlTestGroup()) {
            result.add(outbound.copy(detour = null, detours = null))
            continue
        }
        val refs = outbound.effectiveDetourRefs()
        if (refs.isEmpty()) {
            result.add(outbound.copy(detours = null))
            continue
        }
        if (refs.size == 1) {
            val mappedDetourTag = nodeTagResolver(refs.single())
            // 失效前置引用（订阅更新后指纹变化等）不阻断整份配置：
            // 清除该前置并记日志，节点本身仍可用；用户重选前置即可恢复链式。
            if (mappedDetourTag == null) {
                LogRepository.getInstance().addAlwaysLog(
                    "WARN [CFG] stale_detour_ref_cleared outbound=${outbound.tag} ref=${refs.single().take(8)}"
                )
            }
            result.add(outbound.copy(detour = mappedDetourTag, detours = null))
            continue
        }
        // 多选：全部引用必须可解析（订阅更新改名/删节点时明确报错，不静默丢弃），
        // 展开为 urltest 组自动优选最低延迟，出口 detour 指向该组。
        val memberTags = refs.mapNotNull { ref ->
            nodeTagResolver(ref).also { resolved ->
                if (resolved == null) {
                    LogRepository.getInstance().addAlwaysLog(
                        "WARN [CFG] stale_detour_ref_cleared outbound=${outbound.tag} ref=${ref.take(8)}"
                    )
                }
            }
        }.filter { it != outbound.tag }.distinct()
        when {
            memberTags.isEmpty() ->
                result.add(outbound.copy(detour = null, detours = null))
            memberTags.size == 1 ->
                result.add(outbound.copy(detour = memberTags.single(), detours = null))
            else -> {
                val groupTag = buildDetourAutoGroupTag(outbound.tag, detourGroupTags)
                detourGroupTags.add(groupTag)
                val selectorTag = buildDetourSelectorTag(outbound.tag, detourGroupTags)
                detourGroupTags.add(selectorTag)
                // 拓扑序：urltest -> selector -> owner。selector 默认指
                // urltest 自动优选；故障时 App 用 selectOutbound 切
                // selector 到具体好前置（urltest 本身不可 select，
                // 内核报 outbound is not a selector），10m 后回 auto。
                result.add(
                    Outbound(
                        type = "urltest",
                        tag = groupTag,
                        outbounds = memberTags,
                        url = groupUrl(),
                        interval = DETOUR_AUTO_TEST_INTERVAL,
                        tolerance = ROUTE_GROUP_AUTO_TEST_TOLERANCE,
                        interruptExistConnections = false
                    )
                )
                result.add(
                    Outbound(
                        type = "selector",
                        tag = selectorTag,
                        outbounds = listOf(groupTag) + memberTags,
                        default = groupTag,
                        interruptExistConnections = false
                    )
                )
                result.add(outbound.copy(detour = selectorTag, detours = null))
            }
        }
    }
    return result
}

internal fun ConfigRepository.buildRunEndpoints(
    baseConfig: SingBoxConfig,
    activeProfileId: String,
    allNodes: List<NodeUi>,
    nodeTagMap: Map<String, String>,
    excludedOutboundTags: Set<String> = emptySet()
): List<Endpoint>? {
    val convertedEndpoints = mutableListOf<Endpoint>()
    baseConfig.outbounds.orEmpty()
        // 瘦身版：新内核无 wireguard 类型，存量配置里的 WG outbound 不再转 endpoint，直接丢弃。
        .filterNot { it.tag in excludedOutboundTags || it.type == "wireguard" }
        .mapNotNullTo(convertedEndpoints) {
            ConfigRepository.convertWireGuardOutboundToEndpoint(it)
        }

    val sourceConfigs = mutableMapOf<String, SingBoxConfig?>()
    nodeTagMap.forEach { (nodeId, runtimeTag) ->
        val node = allNodes.firstOrNull { it.id == nodeId } ?: return@forEach
        val sourceConfig = if (node.sourceProfileId == activeProfileId) {
            baseConfig
        } else {
            sourceConfigs.getOrPut(node.sourceProfileId) { loadConfig(node.sourceProfileId) }
        } ?: return@forEach
        val sourceOutbound = sourceConfig.outbounds.orEmpty().firstOrNull { it.tag == node.name }
            ?: sourceConfig.outbounds.orEmpty().firstOrNull { it.tag.equals(node.name, ignoreCase = true) }
            ?: return@forEach
        ConfigRepository.convertWireGuardOutboundToEndpoint(sourceOutbound, runtimeTag)
            ?.let(convertedEndpoints::add)
    }

    return ConfigRepository.mergeRuntimeEndpoints(
        convertedEndpoints = convertedEndpoints,
        existingEndpoints = baseConfig.endpoints.orEmpty()
            .filterNot { it.tag in excludedOutboundTags || it.type == "wireguard" }
    ).takeIf(List<Endpoint>::isNotEmpty)
}

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod", "NestedBlockDepth")
internal fun ConfigRepository.buildRunOutbounds(
    baseConfig: SingBoxConfig,
    activeProfileId: String,
    activeNode: NodeUi?,
    settings: AppSettings,
    allNodes: List<NodeUi>,
    dnsPreResolve: Boolean = false,
    dnsOverrideConfig: DnsConfig? = null,
    activeProfileAutoSelectionEnabled: Boolean = isProfileAutoSelectionEnabled(activeProfileId)
): ConfigRepositoryRunOutboundsContext {
    fun profileAutoSelectionEnabled(profileId: String): Boolean {
        return if (profileId == activeProfileId) {
            activeProfileAutoSelectionEnabled
        } else {
            isProfileAutoSelectionEnabled(profileId)
        }
    }

    fun resolveNodeRefToId(value: String?): String? {
        if (value.isNullOrBlank()) return null
        val parts = value.split("::", limit = 2)
        if (parts.size == 2) {
            val refProfileId = parts[0]
            val nodeName = parts[1]
            return allNodes.firstOrNull {
                it.sourceProfileId == refProfileId && it.name == nodeName
            }?.id
        }
        if (allNodes.any { it.id == value }) return value
        return allNodes.firstOrNull { it.sourceProfileId == activeProfileId && it.name == value }?.id
            ?: allNodes.firstOrNull { it.name == value }?.id
    }

    val protectedNodes = allNodes.filter(NodeUi::meteredProtected)
    val protectedNodeIds = NodeProtectionStore.protectedNodeIds()
    val explicitNodeReferences = buildList {
        if (ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode)) {
            settings.appRules
                .filter {
                    it.enabled && it.outboundMode == RuleSetOutboundMode.NODE &&
                        filterVpnCapturedPackages(settings, listOf(it.packageName)).isNotEmpty()
                }
                .mapNotNullTo(this) { it.outboundValue }
            settings.appGroups
                .filter {
                    it.enabled && it.outboundMode == RuleSetOutboundMode.NODE &&
                        filterVpnCapturedPackages(settings, it.apps.map(AppInfo::packageName)).isNotEmpty()
                }
                .mapNotNullTo(this) { it.outboundValue }
            settings.customRules
                .filter { it.enabled && it.outboundMode == RuleSetOutboundMode.NODE }
                .mapNotNullTo(this) { it.outboundValue }
        }
        if (ConfigRepository.shouldApplyRuleSetRules(settings.routingMode)) {
            settings.ruleSets
                .filter { it.enabled && it.outboundMode == RuleSetOutboundMode.NODE }
                .mapNotNullTo(this) { it.outboundValue }
        }
    }
    val explicitNodeIds = explicitNodeReferences.mapNotNull(::resolveNodeRefToId).toSet()
    val explicitlyRoutedProtectedNodeIds = explicitNodeIds
        .filterTo(mutableSetOf(), protectedNodeIds::contains)
    val allowedProtectedNodeId = activeNode
        ?.takeIf { node ->
            node.meteredProtected && NodeProtectionStore.isUseAuthorized(
                nodeId = node.id,
                activeNodeId = activeNode.id,
                autoSelectionEnabled = activeProfileAutoSelectionEnabled
            )
        }
        ?.id
    MeteredNodeConfigGuard.requireNoViolations(
        MeteredNodeConfigGuard.findSettingsViolations(
            settings = settings,
            nodes = allNodes,
            allowedProtectedNodeId = allowedProtectedNodeId,
            isPackageCaptured = { packageName ->
                filterVpnCapturedPackages(settings, listOf(packageName)).isNotEmpty()
            }
        )
    )
    MeteredNodeConfigGuard.requireNoViolations(
        MeteredNodeConfigGuard.findSourceConfigViolations(
            config = baseConfig,
            sourceProfileId = activeProfileId,
            protectedNodeIds = protectedNodeIds,
            includeGroupReferences = false,
            resolveNodeId = { profileId, tag -> resolveNodeFingerprintId(profileId, tag) }
        )
    )
    dnsOverrideConfig?.let { overrideConfig ->
        MeteredNodeConfigGuard.requireNoViolations(
            MeteredNodeConfigGuard.findSourceConfigViolations(
                config = SingBoxConfig(dns = overrideConfig),
                sourceProfileId = activeProfileId,
                protectedNodeIds = protectedNodeIds,
                includeGroupReferences = false,
                resolveNodeId = { profileId, tag -> resolveNodeFingerprintId(profileId, tag) }
            ).map { violation -> "DNS 覆盖：$violation" }
        )
    }
    val routeOnlyProtectedNodeIds = explicitlyRoutedProtectedNodeIds - setOfNotNull(allowedProtectedNodeId)
    val disallowedProtectedNodes = protectedNodes.filter {
        it.id != allowedProtectedNodeId && it.id !in explicitlyRoutedProtectedNodeIds
    }
    val disallowedProtectedNodeIds = disallowedProtectedNodes.mapTo(mutableSetOf(), NodeUi::id)
    val disallowedProtectedTags = disallowedProtectedNodes
        .filter { it.sourceProfileId == activeProfileId }
        .mapTo(mutableSetOf(), NodeUi::name)
    val routeOnlyProtectedTags = protectedNodes
        .filter { it.sourceProfileId == activeProfileId && it.id in routeOnlyProtectedNodeIds }
        .mapTo(mutableSetOf(), NodeUi::name)
    val excludedAutomaticTags = allNodes.asSequence()
        .filter {
            it.sourceProfileId == activeProfileId &&
                (!isNodeAutoSelectionEligible(it.id) || it.meteredProtected)
        }
        .map { it.name }
        .toSet()
    val rawOutbounds = baseConfig.outbounds
        ?.let { ConfigRepository.filterAutomaticGroupCandidates(it, excludedAutomaticTags) }
        ?.let { MeteredNodeConfigGuard.removeDisallowedNodes(it, disallowedProtectedTags) }
        ?.let { MeteredNodeConfigGuard.removeGroupReferences(it, routeOnlyProtectedTags) }
    rawOutbounds?.let { sanitizedOutbounds ->
        MeteredNodeConfigGuard.requireNoViolations(
            MeteredNodeConfigGuard.findSourceConfigViolations(
                config = SingBoxConfig(outbounds = sanitizedOutbounds),
                sourceProfileId = activeProfileId,
                protectedNodeIds = protectedNodeIds,
                includeGroupReferences = true,
                includeDeclaredNodes = false,
                allowedProtectedNodeId = allowedProtectedNodeId,
                resolveNodeId = { profileId, tag -> resolveNodeFingerprintId(profileId, tag) }
            )
        )
    }
    val runtimeEndpointTags = buildSet {
        baseConfig.endpoints.orEmpty().mapTo(this) { it.tag }
        rawOutbounds.orEmpty()
            .filter { it.type.equals("wireguard", ignoreCase = true) }
            .mapTo(this) { it.tag }
    }.filter(String::isNotBlank).toMutableSet()
    if (rawOutbounds.isNullOrEmpty()) {
        Log.w(ConfigRepository.TAG, "No outbounds found in base config, adding defaults")
    }

    val processedOutbounds = rawOutbounds.orEmpty().mapNotNull { outbound ->
        var processed = buildOutboundForRuntime(outbound) ?: return@mapNotNull null
        val server = processed.server?.trim().orEmpty()
        if (dnsPreResolve && ConfigRepository.shouldApplyDnsPreResolveToDomain(
                server,
                dnsOverrideConfig,
                processed.tag
            )
        ) {
            processed = applyDnsResolveToOutbound(activeProfileId, processed)
        }
        processed
    }
    val validTags = singBoxCore.filterValidOutbounds(
        processedOutbounds.map { stripInternalMetadata(stripUnresolvedCrossProfileDetourForValidation(it)) }
    )
        .mapTo(mutableSetOf()) { it.tag }
    val fixedOutbounds = processedOutbounds.filter { it.tag in validTags }.toMutableList()

    if (fixedOutbounds.none { it.tag == "direct" }) {
        fixedOutbounds.add(Outbound(type = "direct", tag = "direct"))
    }
    val requiredNodeIds = explicitlyRoutedProtectedNodeIds.toMutableSet()
    val requiredProfileIds = mutableSetOf<String>()
    settings.appRules
        .filter {
            ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled &&
                filterVpnCapturedPackages(settings, listOf(it.packageName)).isNotEmpty()
        }
        .forEach { rule ->
            when (rule.outboundMode) {
                RuleSetOutboundMode.NODE -> resolveNodeRefToId(rule.outboundValue)?.let { requiredNodeIds.add(it) }
                RuleSetOutboundMode.PROFILE -> rule.outboundValue?.let { requiredProfileIds.add(it) }
                else -> {}
            }
        }
    settings.appGroups
        .filter {
            ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled &&
                filterVpnCapturedPackages(settings, it.apps.map(AppInfo::packageName)).isNotEmpty()
        }
        .forEach { group ->
            when (group.outboundMode) {
                RuleSetOutboundMode.NODE -> resolveNodeRefToId(group.outboundValue)?.let { requiredNodeIds.add(it) }
                RuleSetOutboundMode.PROFILE -> group.outboundValue?.let { requiredProfileIds.add(it) }
                else -> {}
            }
        }
    settings.ruleSets
        .filter { ConfigRepository.shouldApplyRuleSetRules(settings.routingMode) && it.enabled }
        .forEach { ruleSet ->
            when (ruleSet.outboundMode) {
                RuleSetOutboundMode.NODE -> resolveNodeRefToId(ruleSet.outboundValue)
                    ?.let { requiredNodeIds.add(it) }
                RuleSetOutboundMode.PROFILE -> ruleSet.outboundValue?.let { requiredProfileIds.add(it) }
                else -> {}
            }
        }
    settings.customRules
        .filter { ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode) && it.enabled }
        .forEach { rule ->
            when (rule.outboundMode) {
                RuleSetOutboundMode.NODE -> resolveNodeRefToId(rule.outboundValue)?.let { requiredNodeIds.add(it) }
                RuleSetOutboundMode.PROFILE -> rule.outboundValue?.let { requiredProfileIds.add(it) }
                else -> {}
            }
        }
    // 分组前置不生效，不为其拉入跨配置节点。
    fixedOutbounds.filterNot { it.isSelectorOrUrlTestGroup() }
        .flatMap { it.effectiveDetourRefs() }.forEach { detourValue ->
        resolveNodeRefToId(detourValue)?.let { requiredNodeIds.add(it) }
    }
    if (settings.resolvedTrafficCaptureMode() == TrafficCaptureMode.ROOT_TRANSPARENT) {
        explicitNodeIds.mapNotNullTo(requiredProfileIds) { nodeId ->
            allNodes.firstOrNull { it.id == nodeId }?.sourceProfileId
        }
    }
    if (activeProfileAutoSelectionEnabled) {
        requiredProfileIds.add(activeProfileId)
    }
    activeNode?.takeIf { it.id !in disallowedProtectedNodeIds }
        ?.let { requiredNodeIds.add(it.id) }
    val strictlyRequiredNodeIds = requiredNodeIds.toSet()
    requiredProfileIds.forEach { requiredProfileId ->
        allNodes.filter {
            it.sourceProfileId == requiredProfileId && it.id !in disallowedProtectedNodeIds
        }.forEach { node ->
            requiredNodeIds.add(node.id)
        }
    }
    val nodeTagMap = mutableMapOf<String, String>()
    val existingTags = (fixedOutbounds.map { it.tag } + runtimeEndpointTags).toMutableSet()
    Log.d(ConfigRepository.TAG, "buildRunOutbounds: activeProfileId=$activeProfileId, existingTags count=${existingTags.size}")
    Log.d(ConfigRepository.TAG, "  existingTags (first 10): ${existingTags.take(10)}")
    val profileNodes = allNodes.filter { it.sourceProfileId == activeProfileId }
    Log.d(ConfigRepository.TAG, "  profileNodes count=${profileNodes.size}")
    profileNodes.forEach { node ->
        if (existingTags.contains(node.name)) {
            nodeTagMap[node.id] = node.name
        } else {
            val fuzzyMatch = existingTags.find { it.equals(node.name, ignoreCase = true) }
            if (fuzzyMatch != null) {
                nodeTagMap[node.id] = fuzzyMatch
                Log.w(ConfigRepository.TAG, "  Fuzzy matched node '${node.name}' to tag '$fuzzyMatch'")
            } else {
                Log.w(ConfigRepository.TAG, "  WARNING: Node '${node.name}' (id=${node.id.take(8)}) not found in existingTags!")
            }
        }
    }
    val sourceConfigCache = mutableMapOf<String, SingBoxConfig?>()
    val crossProfileRoots = linkedMapOf<String, Pair<String, String>>()
    requiredNodeIds.forEach { nodeId ->
        if (nodeTagMap.containsKey(nodeId)) return@forEach

        val node = allNodes.find { it.id == nodeId }
        if (node == null) {
            Log.w(ConfigRepository.TAG, "Cross-profile node not found in allNodes: nodeId=$nodeId")
            return@forEach
        }
        val sourceProfileId = node.sourceProfileId
        if (sourceProfileId == activeProfileId) {
            Log.w(ConfigRepository.TAG, "Cross-profile node belongs to activeProfile but not in outbounds: ${node.name}")
            return@forEach
        }
        val sourceConfig = sourceConfigCache.getOrPut(sourceProfileId) { loadConfig(sourceProfileId) }
        if (sourceConfig == null) {
            Log.e(
                ConfigRepository.TAG,
                "Failed to load source config for cross-profile node: " +
                    "profileId=$sourceProfileId, nodeName=${node.name}"
            )
            return@forEach
        }
        val sourceOutbound = sourceConfig.outbounds?.find { it.tag == node.name }
            ?: sourceConfig.outbounds?.find { it.tag.equals(node.name, ignoreCase = true) }
            ?: sourceConfig.outbounds?.find {
                it.tag.replace(ConfigRepository.REGEX_WHITESPACE_DASH, "").equals(
                    node.name.replace(ConfigRepository.REGEX_WHITESPACE_DASH, ""),
                    ignoreCase = true
                )
            }

        if (sourceOutbound == null) {
            Log.e(
                ConfigRepository.TAG,
                "Cross-profile outbound not found: nodeName=${node.name}, profileId=$sourceProfileId, " +
                    "available tags: ${sourceConfig.outbounds?.map { it.tag }?.take(10)}"
            )
            return@forEach
        }
        MeteredNodeConfigGuard.requireNoViolations(
            MeteredNodeConfigGuard.findSourceConfigViolations(
                config = SingBoxConfig(outbounds = listOf(sourceOutbound)),
                sourceProfileId = sourceProfileId,
                protectedNodeIds = protectedNodeIds,
                includeGroupReferences = false,
                resolveNodeId = { profileId, tag -> resolveNodeFingerprintId(profileId, tag) }
            ).map { violation -> "跨配置节点「${node.name}」：$violation" }
        )
        crossProfileRoots[nodeId] = sourceProfileId to sourceOutbound.tag
    }
    if (crossProfileRoots.isNotEmpty()) {
        val runtimeOutboundsCache = mutableMapOf<String, List<Outbound>?>()
        val resolution = ConfigRepository.resolveRuntimeOutboundDependencies(
            rootReferences = crossProfileRoots.values.toList(),
            reservedTags = existingTags,
            latencyTestUrl = settings.latencyTestUrl,
            isProtectedReference = { sourceProfileId, reference ->
                MeteredNodeConfigGuard.isProtectedNodeReference(
                    sourceProfileId = sourceProfileId,
                    reference = reference,
                    protectedNodeIds = protectedNodeIds,
                    allowedProtectedNodeId = allowedProtectedNodeId,
                    resolveNodeId = { profileId, tag -> resolveNodeFingerprintId(profileId, tag) }
                )
            }
        ) { sourceProfileId ->
            runtimeOutboundsCache.getOrPut(sourceProfileId) {
                val sourceConfig = sourceConfigCache.getOrPut(sourceProfileId) {
                    loadConfig(sourceProfileId)
                } ?: return@getOrPut null
                val runtimeOutbounds = ConfigRepository.buildLatencyRuntimeOutbounds(sourceConfig) { outbound ->
                    buildOutboundForRuntime(outbound)
                }
                val validRuntimeTags = singBoxCore.filterValidOutbounds(
                    runtimeOutbounds.filterNot { it.type.equals("wireguard", ignoreCase = true) }
                        .map { stripInternalMetadata(stripUnresolvedCrossProfileDetourForValidation(it)) }
                ).mapTo(mutableSetOf()) { it.tag }
                runtimeOutbounds.filter { it.type.equals("wireguard", ignoreCase = true) || it.tag in validRuntimeTags }
            }
        }
        val missingStrictNodes = crossProfileRoots.filter { (nodeId, rootReference) ->
            nodeId in strictlyRequiredNodeIds && rootReference !in resolution.runtimeTags
        }.keys
        if (missingStrictNodes.isNotEmpty()) {
            val names = missingStrictNodes.mapNotNull { nodeId -> allNodes.find { it.id == nodeId }?.name }
            throw IllegalStateException("跨配置节点依赖不完整：${names.joinToString()}")
        }
        resolution.outbounds.forEach { outbound ->
            if (outbound.type.equals("wireguard", ignoreCase = true)) {
                runtimeEndpointTags.add(outbound.tag)
            } else {
                fixedOutbounds.add(outbound)
            }
            existingTags.add(outbound.tag)
        }
        resolution.runtimeTags.forEach { (sourceReference, runtimeTag) ->
            val (sourceProfileId, sourceTag) = sourceReference
            allNodes.firstOrNull {
                it.sourceProfileId == sourceProfileId && it.name == sourceTag
            }?.let { node -> nodeTagMap[node.id] = runtimeTag }
        }
        crossProfileRoots.forEach { (nodeId, rootReference) ->
            resolution.runtimeTags[rootReference]?.let { runtimeTag -> nodeTagMap[nodeId] = runtimeTag }
        }
    }
    requiredProfileIds.forEach { requiredProfileId ->
        val availableProfileNodes = allNodes
            .filter { it.sourceProfileId == requiredProfileId }
        val isProfileAutoSelectionEnabled = profileAutoSelectionEnabled(requiredProfileId)
        val explicitlySelectedNodeId = activeNode
            ?.takeIf {
                requiredProfileId == activeProfileId &&
                    !isProfileAutoSelectionEnabled &&
                    (!it.meteredProtected || it.id == allowedProtectedNodeId)
            }
            ?.id
        val storedNodeId = getProfileLastSelectedNode(requiredProfileId)
        val rememberedNodeId = storedNodeId?.takeIf { rememberedId ->
            availableProfileNodes.any { it.id == rememberedId }
        } ?: availableProfileNodes.minByOrNull { it.id }?.id?.also { fallbackNodeId ->
            saveProfileNodeMemory(requiredProfileId, fallbackNodeId)
            LogRepository.getInstance().addAlwaysLog(
                "INFO [CFG] profile_selection_fallback profile=$requiredProfileId node=$fallbackNodeId"
            )
        }
        val profileNodes = availableProfileNodes
            .sortedWith(compareBy<NodeUi> { if (it.id == rememberedNodeId) 0 else 1 }.thenBy { it.id })
        val nodeIds = profileNodes.map { it.id }
        val nodeTags = nodeIds.mapNotNull { nodeTagMap[it] }.distinct()
        val autoCandidateTags = profileNodes
            .filter { isNodeAutoSelectionEligible(it.id) && !it.meteredProtected }
            .mapNotNull { nodeTagMap[it.id] }
            .distinct()
        val eligibleNodeTags = profileNodes
            .filter {
                (isNodeAutoSelectionEligible(it.id) && !it.meteredProtected) ||
                    it.id == explicitlySelectedNodeId
            }
            .mapNotNull { nodeTagMap[it.id] }
            .distinct()
        val profileName = _profiles.value.find { it.id == requiredProfileId }?.name ?: "Profile"
        val tag = ConfigRepository.buildProfileRouteTag(requiredProfileId, profileName)
        if (nodeTags.isNotEmpty()) {
            val routeGroupOutbounds = ConfigRepository.buildProfileRouteGroupOutbounds(
                groupTag = tag,
                nodeTags = nodeTags,
                eligibleNodeTags = eligibleNodeTags,
                testUrl = settings.latencyTestUrl,
                autoCandidateTags = autoCandidateTags,
                preferredNodeTag = rememberedNodeId?.let { nodeTagMap[it] }
            )
            if (routeGroupOutbounds.isNotEmpty()) {
                val generatedTags = routeGroupOutbounds.map { it.tag }.toSet()
                fixedOutbounds.removeAll { it.tag in generatedTags }
                fixedOutbounds.addAll(0, routeGroupOutbounds)
            }
        }
    }
    val routeOnlyRuntimeTags = routeOnlyProtectedNodeIds.mapNotNullTo(mutableSetOf()) { nodeTagMap[it] }
    val proxyTags = fixedOutbounds.filter {
        it.tag !in routeOnlyRuntimeTags &&
            it.type in listOf(
            "vless", "trojan", "hysteria2", "anytls", "http", "socks"
        )
    }.map { it.tag }
        .plus(runtimeEndpointTags.filterNot(routeOnlyRuntimeTags::contains))
        .distinct()
        .toMutableList()
    val selectorTag = "PROXY"
    val activeProfileName = _profiles.value.find { it.id == activeProfileId }?.name ?: "Profile"
    val activeAutoTag = ConfigRepository.buildRouteGroupAutoTag(
        ConfigRepository.buildProfileRouteTag(activeProfileId, activeProfileName)
    ).takeIf { autoTag ->
        activeProfileAutoSelectionEnabled && fixedOutbounds.any { it.tag == autoTag }
    }
    if (activeAutoTag != null) {
        proxyTags.add(0, activeAutoTag)
    }
    if (proxyTags.isEmpty()) {
        proxyTags.add("direct")
    }

    val selectedNodeTag = activeNode?.let { nodeTagMap[it.id] ?: it.name }
    if (activeNode != null) {
        val mappedTag = nodeTagMap[activeNode.id]
        Log.d(
            ConfigRepository.TAG,
            "Selector target: activeNode=${activeNode.name}, id=${activeNode.id}, " +
                "mappedTag=$mappedTag, mappedTagInProxyTags=${mappedTag in proxyTags}"
        )
    }
    val selectorDefault = when {
        activeAutoTag != null -> activeAutoTag
        selectedNodeTag != null -> {
            check(selectedNodeTag in proxyTags) {
                "Selected node is not available in PROXY selector: " +
                    "${activeNode?.name ?: selectedNodeTag} (tag=$selectedNodeTag)"
            }
            selectedNodeTag
        }
        else -> proxyTags.firstOrNull()
    }

    val selectorOutbound = Outbound(
        type = "selector",
        tag = selectorTag,
        outbounds = proxyTags,
        default = selectorDefault,
        // 手动切换只影响新连接，避免全量中断触发应用和核心同时重连。
        interruptExistConnections = false
    )
    val existingProxyIndexes = fixedOutbounds.withIndex()
        .filter { it.value.tag == selectorTag }
        .map { it.index }
    if (existingProxyIndexes.isNotEmpty()) {
        existingProxyIndexes.asReversed().forEach { idx ->
            fixedOutbounds.removeAt(idx)
        }
    }
    fixedOutbounds.add(0, selectorOutbound)
    val nodeTagResolver: (String?) -> String? = { value ->
        if (value.isNullOrBlank()) {
            null
        } else {
            nodeTagMap[value]
                ?: resolveNodeRefToId(value)?.let { nodeTagMap[it] }
                ?: if (fixedOutbounds.any { it.tag == value } || value in runtimeEndpointTags) value else null
        }
    }
    // 所有规则都使用同一套解析结果。显式 NODE 不能悄悄变成 selector，
    // 否则首页切换或自动探测会改变应用已经指定的节点。
    val ruleNodeTagResolver: (String?) -> String? = nodeTagResolver

    // Final safety check:
    // 1) Normalize detour node refs to runtime tag
    // 2) Filter out non-existent references in Selector/URLTest
    // 3) Validate detour target exists
    val detourNormalizedOutbounds = expandDetourAutoGroups(
        outbounds = fixedOutbounds,
        existingTags = fixedOutbounds.map { it.tag }.toSet() + runtimeEndpointTags,
        nodeTagResolver = nodeTagResolver,
        groupUrl = { AppSettings.requireLatencyTestUrl(settings.latencyTestUrl) }
    )

    val selectorSafeOutbounds = applySelectorSafeOutbounds(detourNormalizedOutbounds, runtimeEndpointTags)

    val finalTags = selectorSafeOutbounds.map { it.tag }.toSet() + runtimeEndpointTags
    selectorSafeOutbounds.forEach { outbound ->
        val detourTag = outbound.detour
        if (detourTag.isNullOrBlank()) return@forEach

        val isInvalidDetour = detourTag == outbound.tag || detourTag !in finalTags
        if (isInvalidDetour) {
            throw IllegalStateException(
                "运行出站「${outbound.tag}」的前置代理「$detourTag」不存在或形成自引用"
            )
        }
    }

    return ConfigRepositoryRunOutboundsContext(
        outbounds = selectorSafeOutbounds,
        selectorTag = selectorTag,
        nodeTagResolver = nodeTagResolver,
        ruleNodeTagResolver = ruleNodeTagResolver,
        nodeTagMap = nodeTagMap,
        disallowedProtectedTags = disallowedProtectedTags,
        explicitlyRoutedProtectedNodeIds = explicitlyRoutedProtectedNodeIds,
        routeOnlyProtectedNodeIds = routeOnlyProtectedNodeIds
    )
}

internal fun ConfigRepository.applySelectorSafeOutbounds(
    outbounds: List<Outbound>,
    additionalTags: Set<String> = emptySet()
): List<Outbound> {
    return ConfigRepository.sanitizeSelectorSafeOutbounds(outbounds, additionalTags)
}

internal fun ConfigRepository.buildQuicBlockRule(settings: AppSettings): List<RouteRule> {
    return if (settings.blockQuic) {
        // 路由入口按端口拦截 UDP 443（不需要嗅探，第一包就匹配）+ no_drop：
        // 旧写法按协议嗅探（protocol=["quic"]）要先等 QUIC ClientHello 嗅探完成，
        // 大 ClientHello（分片/跨包）会让 pre-match 直接放行、拒绝来得晚；
        // 且 sing-box 的 reject 自带 30 秒内超过 50 次就静默丢弃的洪水防护，
        // Play 下载并行连接一多就触发，之后拒绝不再回 ICMP、App 只能等超时。
        // UDP 443 实际就是 QUIC/HTTP3（其余协议极少用该端口），与别家做法一致；
        // no_drop=true 让每次拒绝都立即回 ICMP 端口不可达，Play/YouTube 立刻回退 TCP。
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

internal fun ConfigRepository.buildWebRtcLeakProtectionRules(): List<RouteRule> {
    return ConfigRepository.buildWebRtcLeakProtectionRulesStatic()
}

internal fun ConfigRepository.buildBypassLanRules(settings: AppSettings): List<RouteRule> {
    return ConfigRepository.buildBypassLanRulesStatic(settings)
}

internal fun ConfigRepository.buildMulticastRejectRules(settings: AppSettings): List<RouteRule> {
    return ConfigRepository.buildMulticastRejectRulesStatic(settings)
}

internal fun ConfigRepository.buildIcmpEchoRules(settings: AppSettings): List<RouteRule> {
    if (!settings.icmpEchoRoutingEnabled) return emptyList()

    return when (settings.routingMode) {
        RoutingMode.GLOBAL_PROXY -> {
            Log.w(ConfigRepository.TAG, "ICMP echo proxy outbound is limited; fallback to direct routing")
            listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
        }
        RoutingMode.RULE -> when (settings.defaultRule) {
            DefaultRule.DIRECT -> listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
            DefaultRule.BLOCK -> listOf(RouteRule(networkRaw = listOf("icmp"), action = "reject"))
            DefaultRule.PROXY -> {
                Log.w(ConfigRepository.TAG, "ICMP echo with PROXY default rule falls back to direct routing")
                listOf(RouteRule(networkRaw = listOf("icmp"), outbound = "direct"))
            }
        }
    }
}

internal fun ConfigRepository.buildDefaultRules(settings: AppSettings, selectorTag: String): List<RouteRule> {
    return when (settings.defaultRule) {
        DefaultRule.DIRECT -> listOf(RouteRule(outbound = "direct"))
        DefaultRule.BLOCK -> listOf(RouteRule(action = "reject"))
        DefaultRule.PROXY -> listOf(RouteRule(outbound = selectorTag))
    }
}

internal fun ConfigRepository.normalizeRunRouteRules(allRules: List<RouteRule>): List<RouteRule> {
    return allRules.map { rule ->
        if (rule.outbound == "block") {
            // sing-box 1.13.0+: "block" outbound removed, use "reject" action
            rule.copy(outbound = null, action = "reject")
        } else if (rule.action == "reject" && !rule.outbound.isNullOrBlank()) {
            rule.copy(outbound = null)
        } else if (!rule.outbound.isNullOrBlank() && rule.action.isNullOrBlank()) {
            rule.copy(action = "route")
        } else {
            rule
        }
    }
}

@Suppress("CyclomaticComplexMethod", "CognitiveComplexMethod", "LongMethod")
internal fun ConfigRepository.buildRunRoute(
    settings: AppSettings,
    selectorTag: String,
    outbounds: List<Outbound>,
    nodeTagResolver: (String?) -> String?,
    validRuleSets: List<RuleSetConfig>,
    rootRoutingPlan: RootAppRoutingPlan? = null,
    rootBindings: List<RootLaneRuntimeBinding>? = rootRoutingPlan?.let(ConfigRepository::buildRootLaneRuntimeBindings)
): RouteConfig {
    val profileUis = _profiles.value
    val appRoutingRules = if (ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode)) {
        if (rootRoutingPlan != null) {
            requireNotNull(rootBindings).map(RootLaneRuntimeBinding::routeRule)
        } else {
            buildAppRoutingRules(
                settings = settings,
                defaultProxyTag = selectorTag,
                outbounds = outbounds,
                profiles = profileUis,
                nodeTagResolver = nodeTagResolver
            )
        }
    } else {
        emptyList()
    }
    val customRuleSetRules = if (ConfigRepository.shouldApplyRuleSetRules(settings.routingMode)) {
        buildCustomRuleSetRules(
            settings = settings,
            defaultProxyTag = selectorTag,
            outbounds = outbounds,
            profiles = profileUis,
            nodeTagResolver = nodeTagResolver,
            validRuleSets = validRuleSets
        )
    } else {
        emptyList()
    }

    val quicRule = buildQuicBlockRule(settings)
    val webRtcLeakProtectionRules = buildWebRtcLeakProtectionRules()
    val multicastRejectRules = buildMulticastRejectRules(settings)
    val bypassLanRules = buildBypassLanRules(settings)
    val icmpEchoRules = buildIcmpEchoRules(settings)
    val customDomainRules = if (ConfigRepository.shouldApplyCustomAndAppRules(settings.routingMode)) {
        buildCustomDomainRules(
            settings = settings,
            defaultProxyTag = selectorTag,
            outbounds = outbounds,
            profiles = profileUis,
            nodeTagResolver = nodeTagResolver
        )
    } else {
        emptyList()
    }
    val defaultRuleCatchAll = buildDefaultRules(settings, selectorTag)
    // A1：QUIC 拒绝已由 buildHijackDnsRulesStatic 插在 TUN 53 劫持与 sniff 之间
    // （见该函数的注释），这里不再单独拼进 baseRules。
    // 仍不能放到组播之前：RoutingP1 测试约束 TUN 53 端口劫持之前只能有 ip_cidr
    // 规则（组播），QUIC 规则没有 ipCidr，放最前会破坏该不变量。
    val hijackDnsRule = ConfigRepository.buildHijackDnsRulesStatic(settings, rootRoutingPlan, quicRule)
    val googlePlayRouteRules = ConfigRepository.buildGooglePlayRouteRules(settings, selectorTag)
    // B3：Play 专线路由规则附在 baseRules 末尾（仅智能分流模式生效）：
    // 在全部用户规则之前先生效，防止 Play 域名/包名被用户直连规则误杀。
    val baseRules = multicastRejectRules + hijackDnsRule + webRtcLeakProtectionRules + icmpEchoRules +
        googlePlayRouteRules
    val allRules = ConfigRepository.selectRunRouteRulesStatic(
        settings = settings,
        baseRules = baseRules,
        bypassLanRules = bypassLanRules,
        customDomainRules = customDomainRules,
        appRoutingRules = appRoutingRules,
        customRuleSetRules = customRuleSetRules,
        defaultRuleCatchAll = defaultRuleCatchAll
    )

    val bootstrapStrategy = resolveDnsStrategy(settings.serverAddressStrategy, settings.ipVersionMode)
    val defaultResolverTag = "dns-bootstrap"

    val normalizedRules = normalizeRunRouteRules(allRules)
    normalizedRules.withIndex()
        .filter { (_, rule) -> "org.telegram.messenger" in rule.packageName.orEmpty() }
        .forEach { (index, rule) ->
            val trace = "[APP_ROUTE_TRACE] config ruleIndex=$index " +
                "packages=${rule.packageName.orEmpty().joinToString("|")} " +
                "outbound=${rule.outbound.orEmpty()} action=${rule.action.orEmpty()} " +
                "selector=$selectorTag available=${outbounds.joinToString("|") { it.tag }}"
            Log.i(ConfigRepository.TAG, trace)
            LogRepository.getInstance().addAlwaysLog("INFO $trace")
        }

    return RouteConfig(
        ruleSet = validRuleSets,
        rules = normalizedRules,
        finalOutbound = selectorTag,
        autoDetectInterface = true,
        defaultDomainResolver = DomainResolveConfig(
            server = defaultResolverTag,
            strategy = bootstrapStrategy
        )
    )
}
