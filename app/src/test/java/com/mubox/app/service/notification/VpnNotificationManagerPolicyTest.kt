package com.mubox.app.service.notification

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnNotificationManagerPolicyTest {

    @Test
    fun suppressingUpdatesCancelsPendingNotificationJob() {
        val source = File(
            "src/main/java/com/mubox/app/service/notification/VpnNotificationManager.kt"
        ).readText(Charsets.UTF_8)
        val body = source.functionBody("fun setSuppressUpdates(")

        assertTrue(body.contains("if (suppress)"))
        assertTrue(body.contains("updateJob?.cancel()"))
        assertTrue(body.contains("updateJob = null"))
    }

    @Test
    fun delayedUpdateRechecksSuppressionBeforePublishing() {
        val source = File(
            "src/main/java/com/mubox/app/service/notification/VpnNotificationManager.kt"
        ).readText(Charsets.UTF_8)
        val body = source.functionBody("fun requestNotificationUpdate(")
        val delayedUpdate = body.substringAfter("updateJob = serviceScope.launch")

        assertTrue(delayedUpdate.contains("delay(delayMs)"))
        assertTrue(delayedUpdate.contains("!suppressUpdates && !latest.state.isStopping"))
        assertTrue(
            delayedUpdate.indexOf("!suppressUpdates && !latest.state.isStopping") <
                delayedUpdate.indexOf("updateNotification(latest.state, latest.service)")
        )
    }

    @Test
    fun delayedUpdatePublishesLatestPendingState() {
        val source = File(
            "src/main/java/com/mubox/app/service/notification/VpnNotificationManager.kt"
        ).readText(Charsets.UTF_8)
        val body = source.functionBody("fun requestNotificationUpdate(")
        val storeIndex = body.indexOf("pendingUpdate = PendingUpdate(state, service)")
        val activeJobIndex = body.indexOf("if (updateJob?.isActive == true) return")
        val delayedUpdate = body.substringAfter("updateJob = serviceScope.launch")

        assertTrue(storeIndex >= 0)
        assertTrue(storeIndex < activeJobIndex)
        assertTrue(delayedUpdate.contains("pendingUpdate.also { pendingUpdate = null }"))
        assertTrue(delayedUpdate.contains("updateNotification(latest.state, latest.service)"))
    }

@Test
    fun backgroundNotificationRefreshUsesLongerDebounce() {
        assertEquals(3_000L, VpnNotificationManager.updateDebounceMs(screenOn = true, appInForeground = true))
        assertEquals(10_000L, VpnNotificationManager.updateDebounceMs(screenOn = false, appInForeground = true))
        assertEquals(30_000L, VpnNotificationManager.updateDebounceMs(screenOn = true, appInForeground = false))
        assertEquals(30_000L, VpnNotificationManager.updateDebounceMs(screenOn = false, appInForeground = false))
    }

    @Test
    fun idleNotificationRefreshSkipsWhenNothingChanged() {
        val source = File(
            "src/main/java/com/mubox/app/service/notification/VpnNotificationManager.kt"
        ).readText(Charsets.UTF_8)
        val body = source.functionBody("fun requestNotificationUpdate(")
        // 无流量 + 上次发的也是无流量 + 非速度内容没变：直接跳过，不排防抖任务
        assertTrue(body.contains("state.uploadSpeed == 0L && state.downloadSpeed == 0L"))
        assertTrue(body.contains("!lastPostedHadTraffic"))
        assertTrue(body.contains("notificationNonSpeedKey(state) == lastPostedNonSpeedKey"))
        // 后台走 30 秒防抖，而不是沿用 3 秒
        assertTrue(body.contains("updateDebounceMs(isScreenOn(), isAppInForeground())"))
    }

    @Test
    fun nonSpeedKeyIgnoresSpeedValuesButNotNodeOrStatus() {
        val withTraffic = notificationNonSpeedKey(
            VpnNotificationManager.NotificationState(
                isRunning = true, activeNodeName = "UK",
                showSpeed = true, uploadSpeed = 1_000L, downloadSpeed = 2_000L
            )
        )
        val idle = notificationNonSpeedKey(
            VpnNotificationManager.NotificationState(
                isRunning = true, activeNodeName = "UK",
                showSpeed = true, uploadSpeed = 0L, downloadSpeed = 0L
            )
        )
        assertEquals(withTraffic, idle)
        val otherNode = notificationNonSpeedKey(
            VpnNotificationManager.NotificationState(
                isRunning = true, activeNodeName = "HK",
                showSpeed = true, uploadSpeed = 0L, downloadSpeed = 0L
            )
        )
        assertNotEquals(withTraffic, otherNode)
    }

    private fun String.functionBody(startToken: String): String {
        val start = indexOf(startToken)
        require(start >= 0) { "未找到 $startToken" }
        val openingBrace = indexOf('{', start)
        require(openingBrace >= 0) { "$startToken 缺少函数体" }
        var depth = 0
        for (index in openingBrace until length) {
            when (this[index]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return substring(start, index + 1)
            }
        }
        error("$startToken 函数体未闭合")
    }
}
