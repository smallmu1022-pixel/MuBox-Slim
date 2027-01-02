@file:Suppress("InvalidPackageDeclaration")

package com.mubox.app.repository

import android.util.Log
import com.mubox.app.model.NodeUi
import com.mubox.app.model.SingBoxConfig
import com.mubox.app.model.effectiveDetourRefs

/**
 * 订阅更新防断链：机场节点改名（指纹 id 不变、名字变）时，
 * 把各分组配置里指向旧名的链式前置引用（profileId::旧名 / 裸旧名）
 * 迁移到新名，避免前置引用断裂要手动重选。真删除的节点不在此列，
 * 仍走原删除清理路径。
 */

/** 改名映射：同指纹 id、名字不同。纯函数，单测覆盖。 */
internal fun renamedNodeNamesOnSubscriptionUpdate(
    oldNodes: List<NodeUi>,
    newNodes: List<NodeUi>
): Map<String, String> {
    val newNameById = newNodes.associate { it.id to it.name }
    return oldNodes.mapNotNull { old ->
        val newName = newNameById[old.id]
        if (newName != null && newName != old.name) old.name to newName else null
    }.toMap()
}

/**
 * 把一份配置里所有 outbound 的 detour 引用按改名映射重写。
 * qualified 引用（profileId::旧名）只认本订阅 profileId；
 * 裸名引用仅当旧名在全部节点中唯一时才迁移，防误伤同名节点。
 * 返回重写后的配置；无变化返回原对象。纯函数，单测覆盖。
 */
internal fun rewriteDetourRefsForRenames(
    config: SingBoxConfig,
    profileId: String,
    renames: Map<String, String>,
    uniqueBareNames: Set<String>
): SingBoxConfig {
    if (renames.isEmpty()) return config
    var changed = false
    val outbounds = config.outbounds?.map { outbound ->
        val refs = outbound.effectiveDetourRefs()
        if (refs.isEmpty()) return@map outbound
        val rewritten = refs.map { ref ->
            val qualifiedOld = renames.keys.firstOrNull { ref == "$profileId::$it" }
            when {
                qualifiedOld != null -> "$profileId::${renames.getValue(qualifiedOld)}"
                ref in renames && ref in uniqueBareNames -> renames.getValue(ref)
                else -> ref
            }
        }.distinct()
        if (rewritten == refs) {
            outbound
        } else {
            changed = true
            outbound.copy(
                detour = rewritten.singleOrNull(),
                detours = rewritten.takeIf { it.size > 1 }
            )
        }
    }
    return if (changed) config.copy(outbounds = outbounds) else config
}

/**
 * 订阅更新写完新配置后调用：遍历全部分组配置迁移 detour 引用。
 * 任一分组失败只记日志不阻断更新（引用保持旧名，走原失效清理）。
 */
internal fun ConfigRepository.migrateDetourRefsAfterSubscriptionRename(
    profileId: String,
    oldNodes: List<NodeUi>,
    newNodes: List<NodeUi>,
    allNodesBeforeUpdate: List<NodeUi>
) {
    val renames = renamedNodeNamesOnSubscriptionUpdate(oldNodes, newNodes)
    if (renames.isEmpty()) return
    val nameCounts = allNodesBeforeUpdate.groupingBy { it.name }.eachCount()
    val uniqueBareNames = renames.keys.filter { nameCounts[it] == 1 }.toSet()
    Log.i(
        ConfigRepository.TAG,
        "Subscription rename detected profile=$profileId renames=${renames.size}, migrating detour refs"
    )
    _profiles.value.forEach { profile ->
        runCatching {
            val config = loadConfig(profile.id) ?: return@runCatching
            val rewritten = rewriteDetourRefsForRenames(config, profileId, renames, uniqueBareNames)
            if (rewritten !== config) {
                writeConfigFileOrThrow(profile.id, rewritten)
                cacheConfig(profile.id, rewritten)
                profileNodes[profile.id] = extractNodesFromConfigSync(rewritten, profile.id)
                Log.i(ConfigRepository.TAG, "Detour refs migrated in profile=${profile.id}")
            }
        }.onFailure { error ->
            Log.w(ConfigRepository.TAG, "Detour ref migration failed profile=${profile.id}", error)
        }
    }
}
