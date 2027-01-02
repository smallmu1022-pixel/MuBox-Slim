@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeCons")

package com.mubox.app.repository

import android.util.Log
import com.mubox.app.R
import com.mubox.app.core.LatencyRoutePolicy
import com.mubox.app.database.entity.NodeLatencyEntity
import com.mubox.app.database.entity.ProfileEntity
import com.mubox.app.ipc.SingBoxRemote
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.*
import com.mubox.app.service.ServiceState
import com.mubox.app.model.PingResultCode
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal suspend fun ConfigRepository.deleteProfile(profileId: String) = withContext(Dispatchers.IO) {
    com.mubox.app.service.SubscriptionAutoUpdateWorker.cancel(context, profileId)
    val allNodesSnapshot = _allNodes.value.takeIf { it.isNotEmpty() } ?: loadAllNodesSnapshot()
    val removedNodes = allNodesSnapshot.filter { it.sourceProfileId == profileId }.ifEmpty {
        loadConfig(profileId)?.let { config -> extractNodesFromConfigSync(config, profileId) }.orEmpty()
    }
    val removedNodeIds = removedNodes.map { it.id }
    val removedNodeIdSet = removedNodeIds.toSet()
    val remainingNodes = allNodesSnapshot.filterNot { it.id in removedNodeIdSet }
    val removedNodeReferences = removedNodes.flatMap { node ->
        buildList {
            add("${node.sourceProfileId}::${node.name}")
            if (remainingNodes.none { it.name == node.name }) add(node.name)
        }
    }.toSet()
    val runtimeTags = NodeProtectionStore.runtimeMappings()
        .filterValues { reference -> reference.nodeId in removedNodeIdSet }
        .keys
    check(
        settingsRepository.removeDeletedRoutingReferences(
            deletedProfileId = profileId,
            deletedNodeIds = removedNodeIdSet,
            deletedNodeReferences = removedNodeReferences
        )
    ) { "Failed to remove routing references for deleted profile $profileId" }

    _profiles.update { list -> list.filter { it.id != profileId } }
    removeCachedConfig(profileId)
    dnsResolveStore.removeAllForProfile(profileId)
    profileNodes.remove(profileId)
    profileLastSelectedNode.remove(profileId)
    profileNodeMemoryMmkv.removeValueForKey(profileId)
    profileAutoSelectionMmkv.removeValueForKey(profileId)
    _profileAutoSelections.update { it - profileId }
    removeNodeLatencies(removedNodeIds)
    removedNodeIds.forEach { nodeId ->
        nodeAutoSelectionMmkv.removeValueForKey(nodeId)
        NodeProtectionStore.removeNode(nodeId)
    }
    if (runtimeTags.isNotEmpty()) lastTagToNodeName = lastTagToNodeName - runtimeTags
    updateAllNodesAndGroups()
    val configFile = File(configDir, "$profileId.json")
    if (configFile.exists() && !configFile.delete()) {
        Log.w(ConfigRepository.TAG, "Failed to delete profile config file: ${configFile.absolutePath}")
    }
    try {
        profileDao.deleteById(profileId)
    } catch (e: Exception) {
        Log.e(ConfigRepository.TAG, "Failed to delete profile from Room", e)
    }

    if (_activeProfileId.value == profileId) {
        val newActiveId = _profiles.value.firstOrNull()?.id
        _activeProfileId.value = newActiveId
        if (newActiveId != null) {
            setActiveProfile(newActiveId)
        } else {
            _nodes.value = emptyList()
            _activeNodeId.value = null
            VpnStateStore.setSelectedNode(null, null)
            VpnStateStore.setSelectedNodeLabel(null)
        }
    } else if (VpnStateStore.getSelectedProfileId() == profileId) {
        VpnStateStore.setSelectedNode(_activeProfileId.value, _activeNodeId.value)
        VpnStateStore.setSelectedNodeLabel(
            _nodes.value.firstOrNull { it.id == _activeNodeId.value }?.name
        )
    }
    saveProfiles()
    reloadRuntimeAfterDestructiveMutation("profile_deleted")
}

internal suspend fun ConfigRepository.importProfileDirectly(profile: ProfileUi, config: SingBoxConfig) = withContext(Dispatchers.IO) {
    val deduplicatedConfig = deduplicateTags(config)
    val sortOrder = (profileDao.getMaxSortOrder() ?: -1) + 1
    val entity = ProfileEntity.fromUiModel(profile, sortOrder = sortOrder)
    val nodes = extractNodesFromConfigSync(deduplicatedConfig, profile.id)

    profileDao.insert(entity)
    cacheConfig(profile.id, deduplicatedConfig)
    profileNodes[profile.id] = nodes
    _profiles.update { list ->
        val filtered = list.filter { it.id != profile.id }
        filtered + profile
    }
    updateAllNodesAndGroups()
    if (_activeProfileId.value == null) {
        setActiveProfile(profile.id)
    }
}

internal fun ConfigRepository.toggleProfileEnabled(profileId: String) {
    var updatedProfile: ProfileUi? = null
    _profiles.update { list ->
        list.map {
            if (it.id == profileId) {
                it.copy(enabled = !it.enabled).also { profile ->
                    updatedProfile = profile
                }
            } else {
                it
            }
        }
    }
    saveProfiles()
    updatedProfile?.let { profile ->
        if (profile.type == ProfileType.Subscription) {
            if (profile.enabled && profile.autoUpdateInterval > 0) {
                com.mubox.app.service.SubscriptionAutoUpdateWorker.schedule(
                    context,
                    profile.id,
                    profile.autoUpdateInterval
                )
            } else {
                com.mubox.app.service.SubscriptionAutoUpdateWorker.cancel(context, profile.id)
            }
        }
    }
}

internal fun ConfigRepository.reorderProfiles(newProfiles: List<ProfileUi>) {
    _profiles.value = newProfiles
    saveProfiles()
}

internal fun ConfigRepository.updateProfileMetadata(
    profileId: String,
    newName: String,
    newUrl: String?,
    autoUpdateInterval: Int = 0,
    dnsPreResolve: Boolean = false,
    dnsServer: String? = null,
    dnsOverride: String? = null) {
    val normalizedAutoUpdateInterval =
        com.mubox.app.service.SubscriptionAutoUpdateWorker.normalizeIntervalMinutes(autoUpdateInterval)
    _profiles.update { list ->
        list.map {
            if (it.id == profileId) {
                it.copy(
                    name = newName,
                    url = newUrl,
                    autoUpdateInterval = normalizedAutoUpdateInterval,
                    dnsPreResolve = dnsPreResolve,
                    dnsServer = dnsServer,
                    dnsOverride = dnsOverride
                )
            } else {
                it
            }
        }
    }
    saveProfiles()
    com.mubox.app.service.SubscriptionAutoUpdateWorker.schedule(context, profileId, normalizedAutoUpdateInterval)
}

internal suspend fun ConfigRepository.testNodeLatency(
    nodeId: String,
    methodOverride: LatencyTestMethod? = null
): Long {
    val existing = inFlightLatencyTests[nodeId]
    if (existing != null) {
        return existing.await()
    }

    val deferred = CompletableDeferred<Long>()
    val prev = inFlightLatencyTests.putIfAbsent(nodeId, deferred)
    if (prev != null) {
        return prev.await()
    }

    try {
        val result = withContext(Dispatchers.IO) {
            run {
                try {
                    val node = _nodes.value.find { it.id == nodeId }
                        ?: _allNodes.value.find { it.id == nodeId }
                    if (node == null) {
                        Log.e(ConfigRepository.TAG, "Node not found: $nodeId")
                        return@withContext -1L
                    }
                    if (node.meteredProtected && !isMeteredNodeUseAuthorized(nodeId)) {
                        LogRepository.getInstance().addLog(
                            "WARN: 计费节点保护已阻止测速：${node.name}"
                        )
                        return@withContext PingResultCode.METERED_SELECTION_REQUIRED
                    }

                    val loadedConfig = loadConfig(node.sourceProfileId)
                    if (loadedConfig == null) {
                        Log.e(ConfigRepository.TAG, "Config not found for profile: ${node.sourceProfileId}")
                        return@withContext -1L
                    }
                    // endpoint-only WireGuard 归一为逻辑 outbound，避免测延迟时找不到节点
                    val config = ConfigRepository.normalizeWireGuardEndpointsForInternalUse(loadedConfig)

                    val rawOutbound = config.outbounds?.find { it.tag == node.name }
                    if (rawOutbound == null) {
                        Log.e(ConfigRepository.TAG, "Outbound not found: ${node.name}")
                        return@withContext -1L
                    }

                    val settings = settingsRepository.settings.first()
                    val runtimeContext = buildLatencyRuntimeContext(
                        profileId = node.sourceProfileId,
                        config = config,
                        settings = settings,
                        allowedProtectedNodeId = node.id.takeIf { node.meteredProtected }
                    )
                    val fixedOutbound = runtimeContext.outbounds.find { it.tag == rawOutbound.tag }
                    if (fixedOutbound == null) {
                        Log.e(ConfigRepository.TAG, "Outbound type removed: ${rawOutbound.type}")
                        return@withContext -1L
                    }
                    val allOutbounds = runtimeContext.outbounds
                    val actualMethod = LatencyRoutePolicy.resolve(
                        methodOverride ?: settings.latencyTestMethod,
                        fixedOutbound
                    )
                    // 与批量测速同一口径：VPN 连接时委托 :bg 进程执行，避免临时实例出站
                    // 被自身 TUN 回环捕获；未送达（服务不可用）时回退本地执行。
                    // 本函数也被 :bg 的 IPC Hub 调用，那边 isMainProcess 为 false，直接走本地。
                    val remoteLatency = if (
                        isMainProcess && SingBoxRemote.state.value == ServiceState.RUNNING
                    ) {
                        SingBoxRemote.testOutboundLatencyInService(
                            outbound = fixedOutbound,
                            allOutbounds = allOutbounds,
                            dnsConfig = runtimeContext.dnsConfig,
                            methodOverride = actualMethod
                        )
                    } else {
                        null
                    }
                    val latency = remoteLatency ?: singBoxCore.testOutboundLatency(
                        fixedOutbound,
                        allOutbounds,
                        runtimeContext.dnsConfig,
                        methodOverride = actualMethod
                    )

                    _nodes.update { list ->
                        list.map {
                            if (it.id == nodeId) {
                                it.copy(
                                    latencyMs = normalizeLatencyValue(latency),
                                    latencyTestMethod = actualMethod
                                )
                            } else {
                                it
                            }
                        }
                    }

                    profileNodes[node.sourceProfileId] = profileNodes[node.sourceProfileId]?.map {
                        if (it.id == nodeId) {
                            it.copy(
                                latencyMs = normalizeLatencyValue(latency),
                                latencyTestMethod = actualMethod
                            )
                        } else {
                            it
                        }
                    } ?: emptyList()
                    updateLatencyInAllNodes(nodeId, latency, actualMethod)

                    latency
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) {
                        throw e
                    }
                    Log.e(ConfigRepository.TAG, "Latency test error for $nodeId", e)
                    val nodeName = _nodes.value.find { it.id == nodeId }?.name
                        ?: _allNodes.value.find { it.id == nodeId }?.name
                    LogRepository.getInstance().addLog(context.getString(R.string.nodes_test_failed, nodeName ?: nodeId) + ": ${e.message}")
                    -1L
                }
            }
        }
        deferred.complete(result)
        return result
    } catch (e: CancellationException) {
        deferred.cancel(e)
        throw e
    } catch (e: Exception) {
        deferred.complete(-1L)
        return -1L
    } finally {
        inFlightLatencyTests.remove(nodeId, deferred)
    }
}

internal suspend fun ConfigRepository.clearAllNodesLatency() = withContext(Dispatchers.IO) {
    savedNodeLatencies.clear()
    nodeLatencyDao.deleteAll()

    _nodes.update { list ->
        list.map { it.copy(latencyMs = null, latencyTestMethod = null, latencyTestedAt = null) }
    }

    // Update profileNodes map
    profileNodes.keys.forEach { profileId ->
        profileNodes[profileId] = profileNodes[profileId]?.map {
            it.copy(latencyMs = null, latencyTestMethod = null, latencyTestedAt = null)
        } ?: emptyList()
    }
    _allNodes.update { list ->
        list.map { it.copy(latencyMs = null, latencyTestMethod = null, latencyTestedAt = null) }
    }
}

internal suspend fun ConfigRepository.testAllNodesLatency(
    targetNodeIds: List<String>? = null,
    useAllNodes: Boolean = false,
    methodOverride: LatencyTestMethod? = null,
    onNodeComplete: ((nodeId: String, latencyMs: Long) -> Unit)? = null) = withContext(Dispatchers.IO) {
    val sourceNodes = if (useAllNodes) _allNodes.value else _nodes.value
    val selectedNodes = if (targetNodeIds != null) {
        sourceNodes.filter { it.id in targetNodeIds }
    } else {
        sourceNodes
    }
    val nodes = selectedNodes.filterNot(NodeUi::meteredProtected)

    val settings = settingsRepository.settings.first()
    val requestedMethod = methodOverride ?: settings.latencyTestMethod
    val testInfoList = buildNodeTestInfos(nodes, settings)

    if (testInfoList.isEmpty()) {
        Log.w(ConfigRepository.TAG, "No valid nodes to test")
        return@withContext
    }

    val results = ConcurrentHashMap<String, SavedNodeLatency>()
    runLatencyBatchAndApply(
        runBatch = {
            testRegularOutboundsLatency(testInfoList, results, onNodeComplete, requestedMethod)
        },
        applyResults = {
            applyLatencyResults(results)
        }
    )
}

internal suspend fun ConfigRepository.updateAllProfiles(): BatchUpdateResult = withContext(Dispatchers.IO) {
    val enabledProfiles = _profiles.value.filter { it.enabled && it.type == ProfileType.Subscription }

    if (enabledProfiles.isEmpty()) {
        return@withContext BatchUpdateResult()
    }
    val semaphore = Semaphore(3)
    val results = enabledProfiles.map { profile ->
        async {
            semaphore.withPermit {
                updateProfile(profile.id)
            }
        }
    }.awaitAll()

    BatchUpdateResult(
        successWithChanges = results.count { it is SubscriptionUpdateResult.SuccessWithChanges },
        successNoChanges = results.count { it is SubscriptionUpdateResult.SuccessNoChanges },
        failed = results.count { it is SubscriptionUpdateResult.Failed },
        details = results
    )
}

@Suppress("LongMethod", "CognitiveComplexMethod")
internal suspend fun ConfigRepository.updateProfile(profileId: String): SubscriptionUpdateResult {
    val profile = _profiles.value.find { it.id == profileId }
        ?: return SubscriptionUpdateResult.Failed("Unknown Profile", "Profile not found")

    if (profile.url.isNullOrBlank()) {
        return SubscriptionUpdateResult.Failed(profile.name, "Subscription URL is empty")
    }

    val updateRunId = beginProfileUpdateRun(profileId)
    profileResetJobs.remove(profileId)?.cancel()
    updateProfileForCurrentRun(profileId, updateRunId) {
        it.copy(
            updateStatus = UpdateStatus.Updating,
            updateStage = SubscriptionUpdateStage.Requesting
        )
    }

    val result = try {
        importFromSubscriptionUpdate(profile, updateRunId)
    } catch (e: CancellationException) {
        // 取消不吞：旧实现把取消当更新失败，继续写状态/排重置任务，
        // updateAllProfiles 的 awaitAll 也感知不到取消。回滚已在
        // importFromSubscriptionUpdate 内以 NonCancellable 完成；这里
        // 只把状态从 Updating 复位后原样上抛。
        updateProfileForCurrentRun(profileId, updateRunId) {
            if (it.updateStatus == UpdateStatus.Updating) {
                it.copy(updateStatus = UpdateStatus.Idle, updateStage = null)
            } else {
                it
            }
        }
        throw e
    } catch (e: Exception) {
        SubscriptionUpdateResult.Failed(profile.name, e.message ?: "Subscription update failed")
    }
    updateProfileForCurrentRun(profileId, updateRunId) {
        it.copy(
            updateStatus = if (result is SubscriptionUpdateResult.Failed) {
                UpdateStatus.Failed
            } else {
                UpdateStatus.Success
            },
            lastUpdated = if (result is SubscriptionUpdateResult.Failed) {
                it.lastUpdated
            } else {
                System.currentTimeMillis()
            },
            updateStage = when {
                result is SubscriptionUpdateResult.Failed -> null
                it.updateStage == SubscriptionUpdateStage.DnsBackground -> it.updateStage
                else -> null
            }
        )
    }
    val resetJob = scope.launch {
        kotlinx.coroutines.delay(2000)
        updateProfileForCurrentRun(profileId, updateRunId) {
            if (it.updateStatus == UpdateStatus.Updating) {
                it
            } else {
                it.copy(
                    updateStatus = UpdateStatus.Idle,
                    updateStage = it.updateStage.takeIf { stage ->
                        stage == SubscriptionUpdateStage.DnsBackground
                    }
                )
            }
        }
    }
    resetJob.invokeOnCompletion {
        profileResetJobs.remove(profileId, resetJob)
    }
    profileResetJobs[profileId] = resetJob

    return result
}

/**
 * Old stored-latency ids that a subscription update must drop because
 * the node kept its name but its endpoint fingerprint changed (server /
 * port / credentials rotated): the new fingerprint has no latency
 * record, so the node correctly shows untested instead of the old
 * endpoint's 解析失败/超时, and deleting the orphan record stops that
 * stale result resurrecting if the endpoint ever flips back.
 * Unchanged nodes (same fingerprint id) keep their latency; nodes
 * removed by name are handled by the caller's removed-node path.
 * Pure function for unit tests.
 */
internal fun staleLatencyNodeIdsOnSubscriptionUpdate(
    oldNodes: List<NodeUi>,
    newNodes: List<NodeUi>
): Set<String> {
    val newIds = newNodes.mapTo(mutableSetOf()) { it.id }
    val newNames = newNodes.mapTo(mutableSetOf()) { it.name }
    return oldNodes
        .filter { it.id !in newIds && it.name in newNames }
        .mapTo(mutableSetOf()) { it.id }
}

@Suppress("LongMethod", "CognitiveComplexMethod")
internal suspend fun ConfigRepository.importFromSubscriptionUpdate(
    profile: ProfileUi,
    updateRunId: Long
): SubscriptionUpdateResult = withContext(Dispatchers.IO) {
    var previousConfigText: String? = null
    // 失败回滚用：本次更新删掉的节点延迟快照（内存最新值），写入配置后、删延迟前才取值。
    var removedLatencySnapshot: List<NodeLatencyEntity>? = null

    // 失败/取消回滚：恢复旧配置文本与被删节点的延迟记录。取消路径下
    // 调用方以 NonCancellable 包裹，否则回滚里的挂起写（Room）会立刻
    // 再抛 CancellationException、回滚做一半。
    suspend fun rollbackSubscriptionUpdate() {
        previousConfigText?.let { oldText ->
            runCatching {
                val oldConfig = gson.fromJson(oldText, SingBoxConfig::class.java)
                ConfigRepository.writeTextFileAtomically(File(configDir, "${profile.id}.json"), oldText)
                cacheConfig(profile.id, oldConfig)
                profileNodes[profile.id] = extractNodesFromConfigSync(oldConfig, profile.id)
                updateAllNodesAndGroups()
            }.onFailure { restoreError ->
                Log.e(ConfigRepository.TAG, "Failed to restore previous config after subscription update failure", restoreError)
            }
        }
        // 解析失败发生在拉取阶段、任何写操作之前，此时快照为 null，本分支不执行；
        // 写配置/删延迟之后才失败时，把快照里的延迟记录写回内存与 Room。
        removedLatencySnapshot?.let { snapshot ->
            // 不用 runCatching 包挂起写：回滚中途被取消时 CE 不能被吞。
            try {
                nodeLatencyDao.insertAll(snapshot)
                snapshot.forEach { entity ->
                    savedNodeLatencies[entity.nodeId] = SavedNodeLatency(
                        latencyMs = entity.latencyMs,
                        testedAt = entity.testedAt,
                        testMethod = entity.testMethod?.let { name ->
                            runCatching { LatencyTestMethod.valueOf(name).normalized() }.getOrNull()
                        }
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (restoreError: Exception) {
                Log.e(ConfigRepository.TAG, "Failed to restore node latencies after subscription update failure", restoreError)
            }
        }
    }

    try {
        val oldNodes = profileNodes[profile.id]
            ?: loadConfig(profile.id)?.let { oldConfig ->
                extractNodesFromConfigSync(oldConfig, profile.id)
            }.orEmpty()
        val oldNodeNames = oldNodes.map { it.name }.toSet()
        val profileUrl = profile.url
        if (profileUrl.isNullOrBlank()) {
            return@withContext SubscriptionUpdateResult.Failed(profile.name, "Subscription URL is empty")
        }

        val fetchResult = when (val outcome = fetchAndParseSubscription(
            url = profileUrl,
            onProgress = {},
            onStageChanged = { stage -> setProfileUpdateStage(profile.id, updateRunId, stage) },
            // 条件请求缓存（item 1/6）：带上已存 ETag / Last-Modified / 内容哈希。
            cacheState = getSubscriptionCacheState(profileUrl)
        )) {
            is SubscriptionFetchOutcome.Fetched -> outcome.result
            // 绝对规则：304 / 内容哈希未变时直接返回，配置、延迟记录、运行状态一律不动，
            // 绝不触发 VPN 重载。此时本次更新之前没有任何写操作，无需回滚。
            SubscriptionFetchOutcome.NotModified -> {
                Log.i(
                    ConfigRepository.TAG,
                    "Subscription unchanged (304/hash), skipping rebuild for ${profile.name}"
                )
                return@withContext SubscriptionUpdateResult.SuccessNoChanges(
                    profileName = profile.name,
                    totalCount = oldNodes.size
                )
            }
            SubscriptionFetchOutcome.Unavailable -> {
                return@withContext SubscriptionUpdateResult.Failed(profile.name, "Failed to fetch subscription")
            }
        }

        val config = fetchResult.config
        val userInfo = fetchResult.userInfo

        val deduplicatedConfig = deduplicateTags(config)
        val newNodes = extractNodesFromConfig(deduplicatedConfig, profile.id)
        val newNodeNames = newNodes.map { it.name }.toSet()
        val addedNodes = newNodeNames - oldNodeNames
        val removedNodes = oldNodeNames - newNodeNames
        val removedNodeItems = oldNodes.filter { it.name in removedNodes }
        // 改名节点（指纹不变）不是删除：id 仍在新节点中，不能进删除清理，
        // 否则路由引用/自动选择/保护状态会被误清，detour 引用靠改名迁移保住。
        val newNodeIds = newNodes.mapTo(mutableSetOf(), NodeUi::id)
        val removedNodeIds = removedNodeItems.mapTo(mutableSetOf(), NodeUi::id) - newNodeIds
        val allNodesBeforeUpdate = _allNodes.value.takeIf { it.isNotEmpty() } ?: loadAllNodesSnapshot()
        val remainingNodes = allNodesBeforeUpdate.filter { it.sourceProfileId != profile.id } + newNodes
        // 同名但端点指纹变化：旧延迟记录失效删除，新节点显示未测，
        // 不挂旧端点的解析失败；指纹未变的节点延迟保留。其他分组仍
        // 在用同一指纹的记录不删（延迟按指纹跨分组共享）。
        val remainingNodeIds = remainingNodes.mapTo(mutableSetOf()) { it.id }
        val staleLatencyIds = (removedNodeIds +
            staleLatencyNodeIdsOnSubscriptionUpdate(oldNodes, newNodes)) - remainingNodeIds
        val removedNodeReferences = removedNodeItems.flatMapTo(mutableSetOf()) { node ->
            buildList {
                add("${node.sourceProfileId}::${node.name}")
                if (remainingNodes.none { it.name == node.name }) add(node.name)
            }
        }
        val removedRuntimeTags = NodeProtectionStore.runtimeMappings()
            .filterValues { reference -> reference.nodeId in removedNodeIds }
            .keys
        setProfileUpdateStage(profile.id, updateRunId, SubscriptionUpdateStage.Saving)
        previousConfigText = File(configDir, "${profile.id}.json")
            .takeIf { it.exists() }
            ?.readText()
        writeConfigFileOrThrow(profile.id, deduplicatedConfig)

        cacheConfig(profile.id, deduplicatedConfig)
        migrateDetourRefsAfterSubscriptionRename(
            profileId = profile.id,
            oldNodes = oldNodes,
            newNodes = newNodes,
            allNodesBeforeUpdate = allNodesBeforeUpdate
        )
        if (staleLatencyIds.isNotEmpty()) {
            // 先快照后删除：后续任一步失败时 catch 里把延迟记录写回（内存 + Room）。
            removedLatencySnapshot = staleLatencyIds.mapNotNull { nodeId ->
                savedNodeLatencies[nodeId]?.let { saved ->
                    NodeLatencyEntity(
                        nodeId = nodeId,
                        latencyMs = saved.latencyMs,
                        testedAt = saved.testedAt,
                        testMethod = saved.testMethod?.name
                    )
                }
            }.takeIf { it.isNotEmpty() }
            // 路由引用只清真正按名删除的节点；同名换端点的节点仍在，
            // 只失效它的旧延迟记录，不动引用与勾选状态。
            if (removedNodeIds.isNotEmpty()) {
                check(
                    settingsRepository.removeDeletedRoutingReferences(
                        deletedNodeIds = removedNodeIds,
                        deletedNodeReferences = removedNodeReferences
                    )
                ) { "Failed to remove routing references for deleted subscription nodes" }
            }
            removeNodeLatencies(staleLatencyIds)
            removedNodeIds.forEach { nodeId ->
                nodeAutoSelectionMmkv.removeValueForKey(nodeId)
                NodeProtectionStore.removeNode(nodeId)
            }
            if (removedRuntimeTags.isNotEmpty()) {
                lastTagToNodeName = lastTagToNodeName - removedRuntimeTags
            }
        }
        profileNodes[profile.id] = newNodes
        updateAllNodesAndGroups()
        if (_activeProfileId.value == profile.id) {
            applyActiveProfileNodes(profile.id, newNodes)
        }
        val defaultQrName = context.getString(R.string.profiles_qrcode_subscription)
        val finalName = resolveSubscriptionProfileName(
            currentName = profile.name,
            defaultQrName = defaultQrName,
            subscriptionName = fetchResult.subscriptionName
        )

        _profiles.update { list ->
            list.map {
                if (it.id == profile.id) {
                    it.copy(
                        name = finalName,
                        expireDate = userInfo?.expire ?: it.expireDate,
                        totalTraffic = userInfo?.total ?: it.totalTraffic,
                        usedTraffic = if (userInfo != null) (userInfo.upload + userInfo.download) else it.usedTraffic
                    )
                } else {
                    it
                }
            }
        }

        saveProfiles()
        if (removedNodeIds.isNotEmpty()) {
            reloadRuntimeAfterDestructiveMutation("subscription_nodes_removed")
        }
        if (profile.dnsPreResolve) {
            scope.launch {
                setProfileUpdateStage(profile.id, updateRunId, SubscriptionUpdateStage.DnsBackground)
                val success = preResolveDomainsForProfileBestEffort(
                    profile.id,
                    deduplicatedConfig,
                    profile.dnsServer
                )
                Log.d(
                    ConfigRepository.TAG,
                    "Background DNS pre-resolve for ${profile.id}, run=$updateRunId: success=$success"
                )
                setProfileUpdateStage(profile.id, updateRunId, null)
            }
        }
        buildSubscriptionUpdateSuccessResult(
            profileName = profile.name,
            addedNodes = addedNodes,
            removedNodes = removedNodes,
            totalCount = newNodes.size
        )
    } catch (e: CancellationException) {
        // 取消不吞成 Failed：先在 NonCancellable 里把已写入的配置/已删
        // 的延迟回滚完，再原样上抛，让调用方（awaitAll/Worker）感知取消。
        withContext(NonCancellable) { rollbackSubscriptionUpdate() }
        throw e
    } catch (e: Exception) {
        rollbackSubscriptionUpdate()
        SubscriptionUpdateResult.Failed(profile.name, e.message ?: "Subscription update failed")
    }
}

internal fun ConfigRepository.buildSubscriptionUpdateSuccessResult(
    profileName: String,
    addedNodes: Set<String>,
    removedNodes: Set<String>,
    totalCount: Int
): SubscriptionUpdateResult {
    return if (addedNodes.isNotEmpty() || removedNodes.isNotEmpty()) {
        SubscriptionUpdateResult.SuccessWithChanges(
            profileName = profileName,
            addedCount = addedNodes.size,
            removedCount = removedNodes.size,
            totalCount = totalCount
        )
    } else {
        SubscriptionUpdateResult.SuccessNoChanges(
            profileName = profileName,
            totalCount = totalCount
        )
    }
}

@Suppress("LongMethod", "CyclomaticComplexMethod", "CognitiveComplexMethod")
internal suspend fun ConfigRepository.generateConfigFile(
    selectedProfileId: String? = null,
    selectedNodeId: String? = null,
    forceManualSelection: Boolean = false,
    candidateRequestId: String? = null
): ConfigRepository.ConfigGenerationResult? = withContext(Dispatchers.IO) {
    val generationStartedAtMs = android.os.SystemClock.elapsedRealtime()
    var stageStartedAtMs = generationStartedAtMs
    fun recordStage(stage: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        LogRepository.getInstance().addAlwaysLog(
            "INFO [Startup] config_stage=$stage elapsed_ms=${now - stageStartedAtMs}"
        )
        stageStartedAtMs = now
    }
    LogRepository.getInstance().addAlwaysLog("INFO [Startup] config_generation_begin")
    lastConfigGenerationError = null
    try {
        settingsRepository.reloadFromStorage()
        awaitInitialProfilesLoaded()
        recordStage("load_settings")
        val activeId = selectedProfileId?.takeIf { it.isNotBlank() }
            ?: _activeProfileId.value
            ?: activeStateDao.get()?.activeProfileId
            ?: return@withContext null
        val activeProfile = _profiles.value.find { it.id == activeId }
        // ponytail: 连接只使用本地配置；订阅内容修复由已有的订阅更新流程处理。
        val config = loadConfig(activeId) ?: return@withContext null
        recordStage("load_profile")
        ConfigRepository.findUnsupportedAndroidCapability(config)?.let { message ->
            throw IllegalArgumentException(message)
        }
        val activeNodeId = selectedNodeId?.takeIf { it.isNotBlank() }
            ?: _activeNodeId.value
            ?: activeStateDao.get()?.activeNodeId
        val activeProfileAutoSelectionEnabled =
            !forceManualSelection && isProfileAutoSelectionEnabled(activeId)

        val allNodesSnapshot = _allNodes.value.takeIf { it.isNotEmpty() } ?: loadAllNodesSnapshot()
        val activeNode = _nodes.value.find {
            it.id == activeNodeId && it.sourceProfileId == activeId
        } ?: allNodesSnapshot.find {
            it.id == activeNodeId && it.sourceProfileId == activeId
        }
        check(
            settingsRepository.removeInvalidRoutingReferences(
                validProfileIds = _profiles.value.mapTo(mutableSetOf(), ProfileUi::id),
                validNodeIds = allNodesSnapshot.mapTo(mutableSetOf(), NodeUi::id),
                validQualifiedNodeReferences = allNodesSnapshot.mapTo(mutableSetOf()) { node ->
                    "${node.sourceProfileId}::${node.name}"
                },
                validBareNodeNames = allNodesSnapshot.mapTo(mutableSetOf(), NodeUi::name)
            )
        ) { "Failed to repair invalid routing references" }
        val sanitizedSettings = settingsRepository.settings.first()
        val telegramCapturedPackages = filterVpnCapturedPackages(
            sanitizedSettings,
            listOf("org.telegram.messenger")
        )
        val appRouteScopeTrace = "[APP_ROUTE_TRACE] scope mode=${sanitizedSettings.routingMode} " +
            "capture=${sanitizedSettings.resolvedTrafficCaptureMode()} " +
            "vpnAppMode=${sanitizedSettings.vpnAppMode} " +
            "telegramCaptured=${telegramCapturedPackages.isNotEmpty()} " +
            "telegramPackages=${telegramCapturedPackages.joinToString("|")} " +
            "appRules=${sanitizedSettings.appRules.count { it.enabled }} " +
            "appGroups=${sanitizedSettings.appGroups.count { it.enabled }}"
        Log.i(ConfigRepository.TAG, appRouteScopeTrace)
        LogRepository.getInstance().addAlwaysLog("INFO $appRouteScopeTrace")
        if (activeNode?.meteredProtected == true &&
            !NodeProtectionStore.isUseAuthorized(
                nodeId = activeNode.id,
                activeNodeId = activeNodeId,
                autoSelectionEnabled = activeProfileAutoSelectionEnabled
            ) &&
            !activeProfileAutoSelectionEnabled
        ) {
            throw MeteredNodeConfigurationException(
                listOf("受保护节点「${activeNode.name}」尚未经过本次手动选择授权")
            )
        }
        val log = buildRunLogConfig(sanitizedSettings)
        val experimental = buildRunExperimentalConfig(sanitizedSettings, activeId)
        val customRuleSets = buildCustomRuleSets(sanitizedSettings)

        val dnsOverrideConfig = parseDnsOverride(activeProfile?.dnsOverride)
        recordStage("prepare_rules")
        val rawOutboundsContext = buildRunOutbounds(
            config,
            activeId,
            activeNode,
            sanitizedSettings,
            allNodesSnapshot,
            activeProfile?.dnsPreResolve ?: false,
            dnsOverrideConfig,
            activeProfileAutoSelectionEnabled
        )
        recordStage("build_outbounds")
        val rootTransparent = sanitizedSettings.resolvedTrafficCaptureMode() == TrafficCaptureMode.ROOT_TRANSPARENT
        val serverAddressStrategy = if (rootTransparent) {
            "ipv4_only"
        } else {
            ConfigRepository.resolveOutboundServerAddressStrategy(
                sanitizedSettings.serverAddressStrategy,
                sanitizedSettings.ipVersionMode
            )
        }
        logOutboundServerAddressStrategy(
            scope = "run_config",
            strategy = sanitizedSettings.serverAddressStrategy,
            ipVersionMode = sanitizedSettings.ipVersionMode,
            resolvedStrategy = serverAddressStrategy
        )
        val defaultResolverOutbounds = ConfigRepository.applyDefaultOutboundDomainResolver(
            rawOutboundsContext.outbounds,
            ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG,
            serverAddressStrategy
        )
        val profileResolverOutbounds = config.dns?.let { profileDns ->
            ConfigRepository.applyDnsOverrideDomainResolvers(defaultResolverOutbounds, profileDns)
        } ?: defaultResolverOutbounds
        val outboundsContext = rawOutboundsContext.copy(
            outbounds = if (dnsOverrideConfig != null) {
                ConfigRepository.applyDnsOverrideDomainResolvers(profileResolverOutbounds, dnsOverrideConfig)
            } else {
                profileResolverOutbounds
            }
        )
        val rootRoutingPlan = if (rootTransparent) {
            buildRootAppRoutingPlan(
                settings = sanitizedSettings,
                outboundsContext = outboundsContext,
                generation = RootGenerationStore.nextGeneration(context.filesDir)
            )
        } else {
            null
        }
        val rootBindings = rootRoutingPlan?.let(ConfigRepository::buildRootLaneRuntimeBindings)
        val inbounds = buildRunInbounds(sanitizedSettings, rootRoutingPlan)
        val endpoints = buildRunEndpoints(
            baseConfig = config,
            activeProfileId = activeId,
            allNodes = allNodesSnapshot,
            nodeTagMap = outboundsContext.nodeTagMap,
            excludedOutboundTags = outboundsContext.disallowedProtectedTags
        )
        val dns = buildRunDns(
            sanitizedSettings,
            customRuleSets,
            outboundsContext,
            dnsOverrideConfig,
            config.dns,
            rootRoutingPlan,
            rootBindings
        )
        val route = buildRunRoute(
            sanitizedSettings,
            outboundsContext.selectorTag,
            outboundsContext.outbounds,
            outboundsContext.ruleNodeTagResolver,
            customRuleSets,
            rootRoutingPlan,
            rootBindings
        )
        val runtimeOutbounds = ConfigRepository.pruneUnreachableGroupOutbounds(
            outbounds = outboundsContext.outbounds,
            route = route,
            dns = dns,
            endpoints = endpoints.orEmpty()
        )

        lastTagToNodeName = outboundsContext.nodeTagMap.mapNotNull { (nodeId, tag) ->
            val name = allNodesSnapshot.firstOrNull { it.id == nodeId }?.name
            if (name.isNullOrBlank() || tag.isBlank()) null else (tag to name)
        }.toMap()

        val runConfig = config.copy(
            log = log,
            experimental = experimental,
            inbounds = inbounds,
            dns = dns,
            route = route,
            endpoints = endpoints,
            outbounds = runtimeOutbounds
        )

        val runtimeMappings = buildRuntimeNodeMappings(
            activeProfileId = activeId,
            baseConfig = config,
            runtimeOutbounds = runtimeOutbounds,
            runtimeEndpoints = endpoints.orEmpty(),
            nodeTagMap = outboundsContext.nodeTagMap,
            allNodes = allNodesSnapshot,
            explicitlyRoutedProtectedNodeIds = outboundsContext.explicitlyRoutedProtectedNodeIds
        )
        val routeOnlyProtectedTags = runtimeMappings
            .filterValues { it.nodeId in outboundsContext.routeOnlyProtectedNodeIds }
            .keys
        MeteredNodeConfigGuard.requireNoViolations(
            MeteredNodeConfigGuard.findExplicitRouteScopeViolations(
                config = runConfig,
                protectedTags = routeOnlyProtectedTags
            )
        )
        val unauthorizedRuntimeNodes = MeteredNodeConfigGuard.findUnauthorizedRuntimeNodes(
            mappings = runtimeMappings,
            protectedNodeIds = NodeProtectionStore.protectedNodeIds(),
            selectedNodeId = activeNodeId,
            manuallyAuthorizedNodeId = activeNodeId?.let(NodeProtectionStore::authorizedManualNodeId)
        )

        MeteredNodeConfigGuard.requireNoViolations(
            MeteredNodeConfigGuard.findConfigViolations(
                config = runConfig,
                protectedTags = outboundsContext.disallowedProtectedTags + unauthorizedRuntimeNodes.keys,
                includeGroupReferences = true
            )
        )

        ConfigRepository.requireValidApplicationRoutes(
            route = runConfig.route,
            availableTags = runtimeOutbounds.mapTo(mutableSetOf(), Outbound::tag) +
                endpoints.orEmpty().map(Endpoint::tag)
        )
        rootRoutingPlan?.let {
            ConfigRepository.requireValidRootApplicationRoutes(runConfig, it, requireNotNull(rootBindings))
        }

        recordStage("build_routes_dns")
        val validation = singBoxCore.validateConfig(stripInternalMetadata(runConfig))
        recordStage("validate_config")
        validation.exceptionOrNull()?.let { e ->
            val msg = e.cause?.message ?: e.message ?: "unknown error"
            Log.e(ConfigRepository.TAG, "Config pre-validation failed: $msg", e)
            throw Exception("Config validation failed: $msg", e)
        }
        val allTags = runConfig.outbounds.orEmpty().map { it.tag }.toSet() +
            runConfig.endpoints.orEmpty().map { it.tag }
        val activeProfileName = _profiles.value.find { it.id == activeId }?.name ?: "Profile"
        val activeAutoTag = ConfigRepository.buildRouteGroupAutoTag(
            ConfigRepository.buildProfileRouteTag(activeId, activeProfileName)
        ).takeIf { tag -> activeProfileAutoSelectionEnabled && tag in allTags }
        val candidateTag = activeAutoTag
            ?: activeNodeId?.let { outboundsContext.nodeTagMap[it] }
            ?: activeNode?.name

        val resolvedTag = when {
            candidateTag == null -> {
                val proxySelector = runConfig.outbounds?.find { it.tag == "PROXY" }
                proxySelector?.default ?: proxySelector?.outbounds?.firstOrNull()
            }
            allTags.contains(candidateTag) -> candidateTag
            else -> {
                Log.e(ConfigRepository.TAG, "Selected node tag '$candidateTag' not found in runtime outbounds, aborting switch")
                throw IllegalStateException("Selected node is not available in runtime outbounds: $candidateTag")
            }
        }
        val runtimeConfigContent = gson.toJson(stripInternalMetadata(runConfig))
        val requestId = candidateRequestId.orEmpty()
        if (requestId.isNotBlank()) {
            require(requestId.all { it.isLetterOrDigit() || it == '-' || it == '_' }) {
                "Invalid candidate config request ID"
            }
        }
        val rootGenerationDir = rootRoutingPlan?.let { plan ->
            RootGenerationStore.generationDirectory(context.filesDir, plan.generation).also { directory ->
                check(!Files.isSymbolicLink(directory.toPath())) {
                    "Root routing generation directory cannot be a symbolic link"
                }
                check(!directory.exists() || directory.isDirectory) {
                    "Root routing generation path is not a directory"
                }
                check(!directory.exists() && directory.mkdirs()) {
                    "Cannot create Root routing generation directory"
                }
            }
        }
        val configFile = rootGenerationDir?.let { File(it, "config.json") } ?: if (requestId.isBlank()) {
            File(context.filesDir, "running_config.json")
        } else {
            File(context.filesDir, "running_config_candidate_$requestId.json")
        }
        if (requestId.isBlank()) {
            check(NodeProtectionStore.replaceRuntimeMappings(runtimeMappings, runtimeConfigContent)) {
                "无法持久化运行时节点映射，已阻止启动"
            }
        }
        ConfigRepository.writeTextFileAtomically(configFile, runtimeConfigContent)
        val configDigest = ConfigRepository.sha256(runtimeConfigContent)
        val boundRootPlan = rootRoutingPlan?.copy(configFileSha256 = configDigest)
        val sidecarFile = rootGenerationDir?.let { File(it, "root-routing.json") }
        val manifestFile = rootGenerationDir?.let { File(it, "manifest.json") }
        val sidecarJson = boundRootPlan?.let(gson::toJson).orEmpty()
        val sidecarDigest = sidecarJson.takeIf(String::isNotEmpty)?.let(ConfigRepository::sha256).orEmpty()
        if (boundRootPlan != null && sidecarFile != null && manifestFile != null) {
            try {
                check(boundRootPlan.staticPlanSha256 == RootAppRoutingCanonical.staticPlanSha256(boundRootPlan)) {
                    "Root static plan changed while binding config"
                }
                check(boundRootPlan.appRoutingSha256 == RootAppRoutingCanonical.appRoutingSha256(boundRootPlan)) {
                    "Root app routing plan changed while binding config"
                }
                ConfigRepository.writeTextFileAtomically(sidecarFile, sidecarJson)
                check(RootRoutingArtifactValidator.requireBoundPlanJson(sidecarJson) == boundRootPlan) {
                    "Root sidecar serialization changed the routing plan"
                }
                val manifest = RootRoutingManifest(
                    generation = boundRootPlan.generation,
                    configLength = runtimeConfigContent.toByteArray(Charsets.UTF_8).size.toLong(),
                    configFileSha256 = configDigest,
                    sidecarLength = sidecarJson.toByteArray(Charsets.UTF_8).size.toLong(),
                    sidecarFileSha256 = sidecarDigest,
                    staticPlanSha256 = boundRootPlan.staticPlanSha256,
                    appRoutingSha256 = boundRootPlan.appRoutingSha256
                )
                val manifestJson = gson.toJson(manifest)
                RootRoutingArtifactValidator.requireManifestJson(manifestJson)
                ConfigRepository.writeTextFileAtomically(manifestFile, manifestJson)
            } catch (error: Exception) {
                runCatching {
                    RootGenerationStore.deleteGeneration(context.filesDir, boundRootPlan.generation)
                }.onFailure(error::addSuppressed)
                throw error
            }
        }
        if (requestId.isNotBlank()) {
            if (!NodeProtectionStore.stageRuntimeMappings(requestId, runtimeMappings, runtimeConfigContent)) {
                runCatching {
                    rootRoutingPlan?.let { plan ->
                        RootGenerationStore.deleteGeneration(context.filesDir, plan.generation)
                    } ?: configFile.delete()
                }
                throw IllegalStateException("无法暂存候选配置的运行时节点映射，已阻止启动")
            }
        }
        logRunningConfigPath(configFile, resolvedTag, allTags.size)

        ConfigRepository.ConfigGenerationResult(
            path = configFile.absolutePath,
            activeNodeTag = resolvedTag,
            outboundTags = allTags,
            activeNodeName = activeNode?.name.takeIf { activeAutoTag == null },
            requestId = requestId,
            configDigest = configDigest,
            appRoutingDigest = ConfigRepository.appRoutingDigest(sanitizedSettings),
            rootRoutingSidecarJson = sidecarJson,
            rootRoutingSidecarDigest = sidecarDigest,
            rootRoutingStaticPlanDigest = boundRootPlan?.staticPlanSha256.orEmpty(),
            rootRoutingAppDigest = boundRootPlan?.appRoutingSha256.orEmpty(),
            rootRoutingGeneration = boundRootPlan?.generation ?: 0L
        )
    } catch (e: Exception) {
        lastConfigGenerationError = e.message ?: "配置生成失败"
        Log.e(ConfigRepository.TAG, "Failed to generate config file", e)
        LogRepository.getInstance().addAlwaysLog(
            "ERROR [CFG] ${lastConfigGenerationError.orEmpty()}"
        )
        null
    } finally {
        LogRepository.getInstance().addAlwaysLog(
            "INFO [Startup] config_generation_end elapsed_ms=" +
                (android.os.SystemClock.elapsedRealtime() - generationStartedAtMs)
        )
    }
}

@Suppress("LongParameterList")
internal fun ConfigRepository.buildRuntimeNodeMappings(
    activeProfileId: String,
    baseConfig: SingBoxConfig,
    runtimeOutbounds: List<Outbound>,
    runtimeEndpoints: List<Endpoint>,
    nodeTagMap: Map<String, String>,
    allNodes: List<NodeUi>,
    explicitlyRoutedProtectedNodeIds: Set<String>
): Map<String, RuntimeNodeRef> {
    val physicalTypes = setOf(
        "vless", "trojan", "hysteria2", "anytls", "http", "socks"
    )
    val runtimePhysicalTags = runtimeOutbounds
        .filter { it.type.lowercase() in physicalTypes }
        .mapTo(mutableSetOf(), Outbound::tag)
        .apply { runtimeEndpoints.mapTo(this, Endpoint::tag) }
    val nodesById = allNodes.associateBy(NodeUi::id)
    val result = linkedMapOf<String, RuntimeNodeRef>()

    nodeTagMap.forEach { (nodeId, runtimeTag) ->
        if (runtimeTag !in runtimePhysicalTags) return@forEach
        val node = nodesById[nodeId]
        result[runtimeTag] = RuntimeNodeRef(
            nodeId = nodeId,
            nodeName = node?.name ?: runtimeTag,
            meteredProtected = NodeProtectionStore.isProtected(nodeId),
            explicitRouteAuthorized = nodeId in explicitlyRoutedProtectedNodeIds
        )
    }
    baseConfig.outbounds.orEmpty()
        .filter { it.type.lowercase() in physicalTypes && it.tag in runtimePhysicalTags }
        .forEach { outbound ->
            if (result.containsKey(outbound.tag)) return@forEach
            val nodeId = ConfigRepository.nodeFingerprintId(outbound)
            result[outbound.tag] = RuntimeNodeRef(
                nodeId = nodeId,
                nodeName = outbound.tag,
                meteredProtected = NodeProtectionStore.isProtected(nodeId),
                explicitRouteAuthorized = nodeId in explicitlyRoutedProtectedNodeIds
            )
        }
    baseConfig.endpoints.orEmpty()
        .filter { it.tag in runtimePhysicalTags }
        .forEach { endpoint ->
            if (result.containsKey(endpoint.tag)) return@forEach
            val nodeId = ConfigRepository.nodeFingerprintId(endpoint)
            result[endpoint.tag] = RuntimeNodeRef(
                nodeId = nodeId,
                nodeName = endpoint.tag,
                meteredProtected = NodeProtectionStore.isProtected(nodeId),
                explicitRouteAuthorized = nodeId in explicitlyRoutedProtectedNodeIds
            )
        }
    return result
}

internal fun ConfigRepository.logRunningConfigPath(configFile: File, activeNodeTag: String?, outboundCount: Int) {
    val logRepo = LogRepository.getInstance()
    if (!logRepo.isEnabled()) return

    val exportDir = context.getExternalFilesDir(null)?.let { File(it, "exports").absolutePath }
        ?: "(unavailable)"
    logRepo.addLog(
        "INFO [CFG] running_config.json generated: path=${configFile.absolutePath}, " +
            "size=${configFile.length()} bytes, activeNodeTag=${activeNodeTag ?: "(none)"}, " +
            "outbounds=$outboundCount"
    )
    logRepo.addLog("INFO [CFG] running_config export dir: $exportDir")
}
