package com.mubox.app.repository

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LogRepositoryTest {

    private val repository = LogRepository.getInstance()

    @After
    fun tearDown() {
        repository.setEnabled(false)
        repository.clearLogs()
    }

    @Test
    fun addLogIgnoresMessagesWhenDisabled() {
        repository.setEnabled(false)
        repository.clearLogs()

        repository.addLog("INFO test log")

        assertFalse(repository.getLogsAsText().contains("INFO test log"))
    }

    @Test
    fun addLogRecordsMessagesWhenEnabled() {
        repository.setEnabled(true)
        repository.clearLogs()

        repository.addLog("INFO test log")

        val logs = repository.getLogsAsText()
        assertEquals(1, logs.lineSequence().count { it.contains("INFO test log") })
        assertTrue(logs.contains("INFO test log"))
    }

    @Test
    fun userClearRemovesRecoveryDiagnostics() {
        repository.setEnabled(false)
        repository.clearLogs()

        repository.addAlwaysLog("INFO [Recovery] cold start probe")
        assertTrue(repository.getLogsAsText().contains("INFO [Recovery] cold start probe"))

        repository.clearLogs()
        assertFalse(repository.getLogsAsText().contains("INFO [Recovery] cold start probe"))
    }

    @Test
    fun internalClearPreservesRecoveryDiagnostics() {
        repository.setEnabled(false)
        repository.clearLogs()

        repository.addAlwaysLog("INFO [Recovery] cold start probe")
        repository.clearLogs(preserveRecoveryDiagnostics = true)

        assertTrue(repository.getLogsAsText().contains("INFO [Recovery] cold start probe"))
    }

    @Test
    fun preservedDiagnosticMarkerMatchesRecoveryLinesOnly() {
        assertTrue(LogRepository.isPreservedDiagnosticLine("INFO [Recovery] sticky"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("INFO [Lifecycle] service=vpn event=create"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("METRIC resource_fd process=bg count=32700"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("WARN recovery resource_exhausted stage=restart_core"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("INFO recovery same_node stage=RESET_NETWORK"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("ERROR [METERED_GUARD] closed=true"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("ERROR [CONNECTION_STORM] closed=true"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("INFO [HOT_SWITCH] outcome=success"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("WARN [COMMAND_LOG] disconnected"))
        assertTrue(LogRepository.isPreservedDiagnosticLine("WARN diagnosis=remote_dns_timeout"))
        assertTrue(
            LogRepository.isPreservedDiagnosticLine(
                "INFO [BackgroundProbe] probe_ok=false failures=1 action=detour_switch_attempted"
            )
        )
        assertFalse(LogRepository.isPreservedDiagnosticLine("INFO [IPC] state update"))
    }

    @Test
    fun startupAndControlDiagnosticsSurviveReplayWithDebugDisabled() {
        repository.setEnabled(false)
        repository.clearLogs()
        val messages = listOf(
            "INFO [Startup] config_generation_begin",
            "INFO [Startup] readiness=BLOCKING reason=command_channel_lost",
            "ERROR [COMMAND_DIAG] event=base_heartbeat_timeout stale=STATUS"
        )
        messages.forEach(repository::addAlwaysLog)
        repeat(2) { repository.clearLogs(preserveRecoveryDiagnostics = true) }
        messages.forEach { assertTrue(repository.getLogsAsText().contains(it)) }
        repository.clearLogs()
        messages.forEach { assertFalse(repository.getLogsAsText().contains(it)) }
    }

    @Test
    fun persistedLogTimestampContainsDateAndMilliseconds() {
        assertEquals("yyyy-MM-dd HH:mm:ss.SSS", LOG_TIMESTAMP_PATTERN)
    }

    @Test
    fun staleCrossProcessBatchRebasesOnlyRecoveryDiagnostics() {
        val stale = LogPersistenceBatch(
            lines = listOf("INFO ordinary", "WARN [COMMAND_LOG] disconnected"),
            rewriteAll = true,
            generation = 4L,
            queueGeneration = 9L
        )

        val rebased = rebaseStaleDiagnosticBatch(stale, currentGeneration = 5L)

        assertEquals(listOf("WARN [COMMAND_LOG] disconnected"), rebased?.lines)
        assertEquals(false, rebased?.rewriteAll)
        assertEquals(5L, rebased?.generation)
        assertEquals(9L, rebased?.queueGeneration)
        assertEquals(
            null,
            rebaseStaleDiagnosticBatch(stale.copy(lines = listOf("INFO ordinary")), currentGeneration = 5L)
        )
    }

    @Test
    fun lifecycleDiagnosticContainsProcessSessionAndReason() {
        val line = buildServiceLifecycleDiagnostic(
            service = "vpn",
            event = "destroy",
            reason = "unexpected_destroy",
            pid = 12186,
            details = "process_started_at_epoch_ms=1700000000000 app_version_code=6913 " +
                "mode=VPN manually_stopped=false recovery=true action=START"
        )

        assertTrue(line.contains("service=vpn event=destroy reason=unexpected_destroy pid=12186"))
        assertTrue(line.contains("process_started_at_epoch_ms=1700000000000 app_version_code=6913"))
        assertTrue(line.contains("mode=VPN manually_stopped=false recovery=true action=START"))
    }

    @Test
    fun bufferOverflowKeepsResourceDiagnostics() {
        repository.setEnabled(false)
        repository.clearLogs()
        repository.addAlwaysLog("METRIC resource_fd process=bg count=32700")

        repeat(2_100) { index ->
            repository.addAlwaysLog("INFO connection completed index=$index")
        }

        assertTrue(repository.getLogsAsText().contains("resource_fd process=bg count=32700"))
    }

    @Test
    fun logFileWriteBatchDelayIsShortInDiagnosticMode() {
        assertEquals(100L, LogRepository.logFileWriteBatchDelayMs(true))
    }

    @Test
    fun logFileWriteBatchDelayIsBatchedOutsideDiagnosticMode() {
        assertEquals(5_000L, LogRepository.logFileWriteBatchDelayMs(false))
        assertTrue(LogRepository.logFileWriteBatchDelayMs(false) > LogRepository.logFileWriteBatchDelayMs(true))
    }

    @Test
    fun headersFpCappedAndDiagnosticsSurviveBoundedSelection() {
        val lines = buildList {
            add("INFO [Dashboard] state=Connecting requested=Connected")
            repeat(2_000) { index -> add("INFO connection completed index=$index") }
            repeat(500) { index ->
                add("INFO [HeadersFp] tag=node-$index type=vless headers=2 fp=chrome")
            }
            add("INFO [Foreground] bound_ms=10 connected_ms=20 probe_ms=30 probe_ok=true exit_ip_ms=40 attempt=1")
            add("INFO recovery detour_front_switched group=detour-sel-x target=y")
        }
        val selected = selectBoundedLogLines(lines, 2_000)
        assertEquals(2_000, selected.size)
        assertEquals(
            LogRepository.MAX_HEADERS_FP_LINES,
            selected.count { it.contains("[HeadersFp]") }
        )
        assertTrue(selected.any { it.contains("[Dashboard]") })
        assertTrue(selected.any { it.contains("[Foreground]") })
        assertTrue(selected.any { it.contains("detour_front_switched") })
        // 保留的是最近的 HeadersFp，不是最早的
        assertTrue(selected.any { it.contains("tag=node-499") })
        assertFalse(selected.any { it.contains("tag=node-0 ") })
    }

    @Test
    fun headersFpNotPreservedButForegroundAndDashboardAre() {
        assertFalse(
            LogRepository.isPreservedDiagnosticLine(
                "INFO [HeadersFp] tag=x type=vless headers=2 fp=chrome"
            )
        )
        assertTrue(
            LogRepository.isPreservedDiagnosticLine(
                "INFO [Foreground] bound_ms=1 connected_ms=2 probe_ms=3 " +
                    "probe_ok=true exit_ip_ms=4 attempt=1"
            )
        )
        assertTrue(
            LogRepository.isPreservedDiagnosticLine(
                "INFO [Dashboard] state=Connecting requested=Connected"
            )
        )
        assertTrue(
            LogRepository.isPreservedDiagnosticLine(
                "INFO recovery detour_front_switched group=g target=t"
            )
        )
    }

    @Test
    fun identicalHeadersFpLinesDedupedInBuffer() {
        repository.setEnabled(false)
        repository.clearLogs()
        val line = "INFO [HeadersFp] tag=uk type=vless transport=ws headers=2 fp=chrome"
        repeat(5) { repository.addAlwaysLog(line) }
        repository.addAlwaysLog(
            "INFO [HeadersFp] tag=jp type=vless transport=ws headers=2 fp=safari"
        )
        val text = repository.getLogsAsText()
        assertEquals(1, text.lineSequence().count { it.contains("tag=uk") })
        assertEquals(1, text.lineSequence().count { it.contains("tag=jp") })
    }

    @Test
    fun persistLoopUsesModeDependentBatchDelay() {
        val source = File("src/main/java/com/mubox/app/repository/LogRepository.kt")
            .readText(Charsets.UTF_8)
        assertTrue(source.contains("delay(logFileWriteBatchDelayMs(enabled))"))
        assertTrue(source.contains("NON_DIAGNOSTIC_FILE_WRITE_BATCH_DELAY_MS = 5_000L"))
    }
}
