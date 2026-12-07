package com.mubox.app.repository

import com.mubox.app.model.NodeUi
import com.mubox.app.model.Outbound
import com.mubox.app.model.TlsConfig
import com.mubox.app.model.TransportConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.0 回归：节点 ID 改为端点指纹（不含 tag）后，机场信息伪节点
 * （剩余流量 / 套餐到期）与真节点端点完全相同时算出同一个 ID，
 * 节点列表 / 选择器用 node.id 做 LazyColumn key，重复 key 让 Compose 抛错闪退。
 * extractNodesFromConfigSync 在提取后对重复指纹消重（只给重复项追加 tag）。
 * 本测试覆盖该消重逻辑（纯函数 deduplicateDuplicateFingerprintIds，
 * 即提取入口的消重步骤；extractNodesFromConfigSync 本身需 Android Context
 * 与 MMKV，无法在纯 JVM 单元测试里直接调用，故此处测其消重步骤本身）。
 */
class ConfigRepositoryDuplicateNodeIdTest {

    // 机场信息伪节点与真节点：端点完全相同，只 tag 不同（与一加用户日志一致）
    private fun endpointOutbound(tag: String): Outbound = Outbound(
        type = "vless",
        tag = tag,
        server = "cfyes.7770006.xyz",
        serverPort = 443,
        uuid = "11111111-2222-3333-4444-555555555555",
        tls = TlsConfig(enabled = true),
        transport = TransportConfig(
            type = "ws",
            path = "/liangxin/data/jp",
            host = listOf("jp1-lx.7770006.xyz"),
            headers = mapOf(
                "Host" to "jp1-lx.7770006.xyz",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:109.0) Gecko/20100101 Firefox/115.0"
            )
        )
    )

    private fun nodeUi(id: String, name: String): NodeUi = NodeUi(
        id = id,
        name = name,
        protocol = "vless",
        group = "Default",
        sourceProfileId = "profile"
    )

    @Test
    fun identicalEndpointsProduceSameFingerprintId() {
        // 前置条件：端点相同、tag 不同时，指纹 ID 必然相同（这就是闪退的根源）
        val pseudo = endpointOutbound("剩余流量：917.32 GB")
        val real = endpointOutbound("🇯🇵日本高速01|CTCU|0.5x")
        assertEquals(
            ConfigRepository.nodeFingerprintId(pseudo),
            ConfigRepository.nodeFingerprintId(real)
        )
    }

    @Test
    fun duplicateFingerprintIdsAreDisambiguated() {
        val fingerprint = ConfigRepository.nodeFingerprintId(endpointOutbound("剩余流量：917.32 GB"))
        val nodes = listOf(
            nodeUi(fingerprint, "剩余流量：917.32 GB"),
            nodeUi(fingerprint, "套餐到期：长期有效"),
            nodeUi(fingerprint, "🇯🇵日本高速01|CTCU|0.5x")
        )
        val deduped = deduplicateDuplicateFingerprintIds(nodes)
        // 三个重复 ID 必须互不相同，否则 LazyColumn key 重复会闪退
        assertEquals(3, deduped.size)
        assertEquals(3, deduped.map { it.id }.toSet().size)
        // 名字保持不变
        assertEquals(
            listOf("剩余流量：917.32 GB", "套餐到期：长期有效", "🇯🇵日本高速01|CTCU|0.5x"),
            deduped.map { it.name }
        )
        // 追加的是 tag，消重后的 ID 仍以原指纹开头
        assertTrue(deduped.all { it.id.startsWith(fingerprint) })
    }

    @Test
    fun nonDuplicateNodeIdIsUnchanged() {
        val fingerprint = ConfigRepository.nodeFingerprintId(endpointOutbound("剩余流量：917.32 GB"))
        val other = ConfigRepository.nodeFingerprintId(
            endpointOutbound("🇭🇰香港高速01|BGP|CMCU").copy(server = "aws-link1.lxyun.xyz")
        )
        assertNotEquals(fingerprint, other)
        val nodes = listOf(
            nodeUi(fingerprint, "剩余流量：917.32 GB"),
            nodeUi(other, "🇭🇰香港高速01|BGP|CMCU")
        )
        val deduped = deduplicateDuplicateFingerprintIds(nodes)
        // 无重复时 ID 原样返回（纯指纹不变），已迁移状态不受影响
        assertEquals(listOf(fingerprint, other), deduped.map { it.id })
    }
}
