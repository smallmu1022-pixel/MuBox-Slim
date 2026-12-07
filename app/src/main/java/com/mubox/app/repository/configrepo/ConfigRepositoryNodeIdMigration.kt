@file:Suppress("UnusedImports", "TooManyFunctions", "LongMethod", "LargeClass", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.mubox.app.repository

import android.util.Log
import com.mubox.app.ipc.VpnStateStore
import com.mubox.app.model.ProfileUi
import com.tencent.mmkv.MMKV

private const val NODE_ID_MIGRATION_MMKV_ID = "node_id_migration"
private const val NODE_ID_MIGRATION_DONE_KEY = "node_fingerprint_migrated_v1"

/**
 * 把 (profileId, tag) 解析成节点端点指纹 ID：读目标配置、按 tag 找 outbound/endpoint。
 * 供计费节点保护等需要“引用 → ID”的调用方使用（item 2/6；指纹只能从 outbound 算出）。
 * 找不到时返回 null（节点已删或配置读不到），调用方按“非受保护”处理。
 */
internal fun ConfigRepository.resolveNodeFingerprintId(profileId: String, tag: String): String? {
    val config = loadConfig(profileId) ?: return null
    config.outbounds?.firstOrNull { it.tag == tag }?.let { return ConfigRepository.nodeFingerprintId(it) }
    config.proxies?.firstOrNull { it.tag == tag }?.let { return ConfigRepository.nodeFingerprintId(it) }
    config.endpoints?.firstOrNull { it.tag == tag }?.let { return ConfigRepository.nodeFingerprintId(it) }
    return null
}

/**
 * 节点 ID 一次性迁移（item 2/6）：旧 ID 是 "profileId|tag" 的 nameUUID，新 ID 是端点指纹。
 * 升级后首次启动时跑一次，把所有按旧 ID 存的状态搬到新 ID 上：
 * 延迟记录（内存 + node_latencies 表）、记住的选择（profile_node_memory +
 * VpnStateStore + active_state 表）、自动选择开关（node_auto_selection）、
 * 计费节点保护（NodeProtectionStore，含手动授权、待授权与运行时映射）、
 * 节点流量（TrafficRepository 快照）、分流规则里的节点引用与自定义节点顺序
 * （AppSettings，经 SettingsRepository 一次写回）。
 *
 * 幂等：每一步只搬旧 key（搬完即删旧 key），中途失败下次启动重跑，已搬过的条目
 * 不再命中旧 key；全部成功后才写完成标记。映射只能覆盖当前配置里还存在的节点：
 * 配置文件丢失/损坏的配置、以及升级前已删节点的残留状态无法映射，会以旧 key
 * 残留（不影响新节点；流量页的旧 key 残留会在月结/60 天过期后消失）。
 * 收藏：isFavorite 目前没有可写的持久化入口（createNodeUi 恒为 false，nodes 表
 * 是无 DAO 的遗留表），没有可迁移的收藏状态。
 *
 * 跨进程注意：主进程与 :bg 进程都可能第一个创建 ConfigRepository 并触发迁移，
 * MMKV 标记保证只跑一次；但 :bg 进程若在迁移前已加载旧流量快照，其未落盘的
 * 旧 ID 增量可能在迁移后又合并回文件，形成旧 ID 孤儿条目（仅流量统计可见，
 * 按 ID 查不到节点；月结后消失）。升级会杀掉 :bg 进程，窗口极小。
 */
internal suspend fun ConfigRepository.migrateNodeIdsToFingerprints(
    profiles: List<ProfileUi>
): Map<String, String> {
    val migrationMmkv = MMKV.mmkvWithID(NODE_ID_MIGRATION_MMKV_ID, MMKV.MULTI_PROCESS_MODE)
    if (migrationMmkv.decodeBool(NODE_ID_MIGRATION_DONE_KEY, false)) return emptyMap()
    val mapping = buildLegacyNodeIdMapping(profiles)
    if (mapping.isEmpty()) {
        migrationMmkv.encode(NODE_ID_MIGRATION_DONE_KEY, true)
        return emptyMap()
    }
    var allSucceeded = true
    allSucceeded = migrateNodeLatenciesToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateProfileNodeMemoryToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateSelectedNodeStateToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateNodeAutoSelectionToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateMeteredProtectionToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateNodeTrafficToFingerprints(mapping) && allSucceeded
    allSucceeded = migrateNodeSettingsToFingerprints(mapping) && allSucceeded
    if (allSucceeded) {
        migrationMmkv.encode(NODE_ID_MIGRATION_DONE_KEY, true)
        Log.i(ConfigRepository.TAG, "节点 ID 迁移完成：${mapping.size} 个节点旧 ID 已映射到端点指纹")
    } else {
        Log.w(ConfigRepository.TAG, "节点 ID 迁移未全部成功，下次启动重试")
    }
    return mapping
}

/** 按当前配置重建旧 ID → 新指纹的映射：与 createNodeUi 用同一份节点提取，保证一一对应。 */
internal fun ConfigRepository.buildLegacyNodeIdMapping(profiles: List<ProfileUi>): Map<String, String> {
    val mapping = linkedMapOf<String, String>()
    var unreadableProfiles = 0
    profiles.forEach { profile ->
        val config = loadConfig(profile.id)
        if (config == null) {
            unreadableProfiles++
            return@forEach
        }
        extractNodesFromConfigSync(config, profile.id).forEach { node ->
            mapping[ConfigRepository.legacyNodeId(profile.id, node.name)] = node.id
        }
    }
    if (unreadableProfiles > 0) {
        Log.w(
            ConfigRepository.TAG,
            "节点 ID 迁移：$unreadableProfiles 个配置无法读取，其旧 ID 下的状态无法迁移"
        )
    }
    return mapping
}

private suspend fun ConfigRepository.migrateNodeLatenciesToFingerprints(
    mapping: Map<String, String>
): Boolean {
    val migrated = mutableListOf<Triple<String, String, SavedNodeLatency>>()
    mapping.forEach { (oldId, newId) ->
        if (oldId == newId) return@forEach
        val latency = savedNodeLatencies.remove(oldId) ?: return@forEach
        val existing = savedNodeLatencies[newId]
        if (existing == null || latency.testedAt > existing.testedAt) {
            savedNodeLatencies[newId] = latency
        }
        migrated.add(Triple(oldId, newId, savedNodeLatencies.getValue(newId)))
    }
    if (migrated.isEmpty()) return true
    return runCatching {
        migrated.forEach { (_, newId, latency) ->
            nodeLatencyDao.upsert(newId, latency.latencyMs, latency.testedAt, latency.testMethod?.name)
        }
        nodeLatencyDao.deleteByNodeIds(migrated.map { it.first }.distinct())
        true
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：延迟记录落盘失败", error)
    }.getOrDefault(false)
}

private fun ConfigRepository.migrateProfileNodeMemoryToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        profileNodeMemoryMmkv.allKeys().orEmpty().forEach { profileId ->
            val nodeId = profileNodeMemoryMmkv.decodeString(profileId, null) ?: return@forEach
            val newId = mapping[nodeId] ?: return@forEach
            if (newId == nodeId) return@forEach
            check(profileNodeMemoryMmkv.encode(profileId, newId)) {
                "Failed to migrate profile node memory for $profileId"
            }
            profileLastSelectedNode[profileId] = newId
        }
        true
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：记住的选择迁移失败", error)
    }.getOrDefault(false)
}

private suspend fun ConfigRepository.migrateSelectedNodeStateToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        val selectedNodeId = VpnStateStore.getSelectedNodeId().takeIf { it.isNotBlank() }
        if (selectedNodeId != null) {
            mapping[selectedNodeId]?.takeIf { it != selectedNodeId }?.let { newId ->
                VpnStateStore.setSelectedNode(VpnStateStore.getSelectedProfileId(), newId)
            }
        }
        val activeState = activeStateDao.get()
        if (activeState != null) {
            val activeNodeId = activeState.activeNodeId
            if (activeNodeId != null) {
                mapping[activeNodeId]?.takeIf { it != activeNodeId }?.let { newId ->
                    activeStateDao.save(activeState.copy(activeNodeId = newId))
                }
            }
        }
        true
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：选中状态迁移失败", error)
    }.getOrDefault(false)
}

private fun ConfigRepository.migrateNodeAutoSelectionToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        nodeAutoSelectionMmkv.allKeys().orEmpty().forEach { oldId ->
            val newId = mapping[oldId] ?: return@forEach
            if (newId == oldId) return@forEach
            // 碰撞时取 AND：任一旧 ID 下被关掉自动选择，新 ID 也关掉（保守）。
            val mergedEligible = nodeAutoSelectionMmkv.decodeBool(oldId, true) &&
                nodeAutoSelectionMmkv.decodeBool(newId, true)
            check(nodeAutoSelectionMmkv.encode(newId, mergedEligible)) {
                "Failed to migrate node auto-selection for $oldId"
            }
            nodeAutoSelectionMmkv.removeValueForKey(oldId)
        }
        true
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：自动选择开关迁移失败", error)
    }.getOrDefault(false)
}

private fun migrateMeteredProtectionToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        mapping.forEach { (oldId, newId) ->
            // migrateNode 内部已按 OR 合并保护、迁移手动授权与待授权、改写运行时映射；
            // 名字不参与迁移，运行时映射的 nodeName 保持原值。
            NodeProtectionStore.migrateNode(oldId, newId)
        }
        true
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：计费节点保护迁移失败", error)
    }.getOrDefault(false)
}

private fun ConfigRepository.migrateNodeTrafficToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        TrafficRepository.getInstance(context).migrateNodeIds(mapping)
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：节点流量迁移失败", error)
    }.getOrDefault(false)
}

private suspend fun ConfigRepository.migrateNodeSettingsToFingerprints(mapping: Map<String, String>): Boolean {
    return runCatching {
        settingsRepository.migrateNodeIds(mapping)
    }.onFailure { error ->
        Log.w(ConfigRepository.TAG, "节点 ID 迁移：分流规则引用迁移失败", error)
    }.getOrDefault(false)
}
