package com.mubox.app.service.manager

import com.mubox.app.service.manager.ShutdownManager.ShutdownKind
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 干净手动断开后杀 :bg 进程的判定（ShutdownManager.shouldKillBgProcessOnFinalStop）。
 *
 * 判定是纯函数：FINAL_STOP + completion.stopService + 本次手动停止，三者缺一不可。
 * 覆盖：手动断开杀进程；自动停止不杀；重启（CORE_RECOVERY / TUN_REBUILD）不杀；
 * stopService=false 的清理不杀。
 */
class ShutdownManagerFinalStopTest {

    @Test
    fun `manual final stop kills bg process`() {
        assertTrue(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.FINAL_STOP,
                stopService = true,
                manualStop = true
            )
        )
    }

    @Test
    fun `automatic final stop does not kill bg process`() {
        // 系统回收 / 可信 Wi-Fi / 流量保护等自动停止：进程留给系统管理，不主动杀。
        assertFalse(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.FINAL_STOP,
                stopService = true,
                manualStop = false
            )
        )
    }

    @Test
    fun `core recovery restart does not kill bg process`() {
        // 节点切换 / 路由模式切换触发的 core restart：同一进程内重启，
        // 杀进程会打断 pendingStartConfigPath 的接续启动。
        assertFalse(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.CORE_RECOVERY,
                stopService = true,
                manualStop = true
            )
        )
    }

    @Test
    fun `tun rebuild restart does not kill bg process`() {
        assertFalse(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.TUN_REBUILD,
                stopService = true,
                manualStop = true
            )
        )
    }

    @Test
    fun `final stop without stopService does not kill bg process`() {
        // stopService=false 的清理只是停核心、留服务，杀进程无意义。
        assertFalse(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.FINAL_STOP,
                stopService = false,
                manualStop = true
            )
        )
    }

    @Test
    fun `nothing requested does not kill bg process`() {
        assertFalse(
            ShutdownManager.shouldKillBgProcessOnFinalStop(
                kind = ShutdownKind.FINAL_STOP,
                stopService = false,
                manualStop = false
            )
        )
    }
}
