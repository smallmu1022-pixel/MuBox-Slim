package com.mubox.app.service.notification

import com.mubox.app.ipc.DataPlaneStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/**
 * notificationContentKey 的单测：key 只由最终显示的标题、正文、数据面状态决定。
 *
 * 背景（2026-12-05）：通知在速度显示开启时最多每 3 秒重发一次，每次 notify
 * 系统都要重画这条通知，撞上用户长按通知/展开收起动画就会卡顿。
 * updateNotification 因此在内容没变时跳过重发，去重就靠这个 key。
 *
 * 注意：速度的格式化（Formatter / getString）在 updateNotification 里发生，
 * key 函数只看格式化后的文字；所以“两个不同速度格式化成同一串文字”
 * 的情况，这里体现为两次调用传入同一串文字，key 必然相同——这正是去重
 * 成立的前提：原始速度（Long）根本不参与 key。
 *
 * 注意：单元测试跑在 debug（无 R8），只覆盖 key 逻辑本身；真机上的
 * 长按是否还卡，要在真机上验证。
 */
class VpnNotificationManagerContentKeyTest {

    @Test
    fun sameTitleTextAndStatusProduceSameKey() {
        val first = notificationContentKey("UK-荫云", "↑ 1.0 KB/s ↓ 0 B/s", DataPlaneStatus.READY)
        val second = notificationContentKey("UK-荫云", "↑ 1.0 KB/s ↓ 0 B/s", DataPlaneStatus.READY)
        assertEquals(first, second)
    }

    @Test
    fun sameFormattedTextProducesSameKeyRegardlessOfRawSpeed() {
        // 1024 B/s 与 1025 B/s 格式化后都是 "1.0 KB"：updateNotification
        // 收到的是同一串显示文字，key 相同，那次重发会被跳过。
        val from1024 = notificationContentKey("UK-荫云", "↑ 1.0 KB/s ↓ 0 B/s", DataPlaneStatus.READY)
        val from1025 = notificationContentKey("UK-荫云", "↑ 1.0 KB/s ↓ 0 B/s", DataPlaneStatus.READY)
        assertEquals(from1024, from1025)
    }

    @Test
    fun differentFormattedSpeedTextProducesDifferentKey() {
        val idle = notificationContentKey("UK-荫云", "↑ 0 B/s ↓ 0 B/s", DataPlaneStatus.READY)
        val active = notificationContentKey("UK-荫云", "↑ 1.0 KB/s ↓ 0 B/s", DataPlaneStatus.READY)
        assertNotEquals(idle, active)
    }

    @Test
    fun differentTitleProducesDifferentKey() {
        val nodeA = notificationContentKey("UK-荫云", "↑ 0 B/s ↓ 0 B/s", DataPlaneStatus.READY)
        val nodeB = notificationContentKey("UK-懒猫云", "↑ 0 B/s ↓ 0 B/s", DataPlaneStatus.READY)
        assertNotEquals(nodeA, nodeB)
    }

    @Test
    fun differentStatusProducesDifferentKey() {
        val ready = notificationContentKey("UK-荫云", "↑ 0 B/s ↓ 0 B/s", DataPlaneStatus.READY)
        val blocking = notificationContentKey("UK-荫云", "↑ 0 B/s ↓ 0 B/s", DataPlaneStatus.BLOCKING)
        assertNotEquals(ready, blocking)
    }

    @Test
    fun differentSafetyTextProducesDifferentKey() {
        val starting = notificationContentKey("MuBox VPN", "text-starting", DataPlaneStatus.STARTING)
        val blocking = notificationContentKey("MuBox VPN", "text-blocking", DataPlaneStatus.BLOCKING)
        assertNotEquals(starting, blocking)
    }
}
