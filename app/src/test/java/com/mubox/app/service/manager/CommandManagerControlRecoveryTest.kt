package com.mubox.app.service.manager

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandManagerControlRecoveryTest {
    @Test
    fun logReadinessTimeoutIsRetryableAndNextAttemptCanSucceed() = runBlocking {
        val first = CommandManager.CommandLogAttemptSignals()
        val failure = runCatching { awaitCommandLogAttemptReady(first, timeoutMs = 1L) }.exceptionOrNull()

        assertTrue(failure is IllegalStateException)
        assertFalse(failure is CancellationException)

        val next = CommandManager.CommandLogAttemptSignals()
        next.ready.complete(Unit)
        awaitCommandLogAttemptReady(next)
    }

    @Test
    fun externalCancellationStillStopsLogReadinessWait() = runBlocking {
        val signals = CommandManager.CommandLogAttemptSignals()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) {
            awaitCommandLogAttemptReady(signals)
        }
        waiting.cancel(CancellationException("service stopped"))

        assertTrue(runCatching { waiting.await() }.exceptionOrNull() is CancellationException)
        assertFalse(signals.ready.isCompleted)
    }

    @Test
    fun disconnectBeforeLogReadinessIsAnAttemptFailure() = runBlocking {
        val signals = CommandManager.CommandLogAttemptSignals()
        signals.disconnected.complete("stream closed")

        val failure = runCatching { awaitCommandLogAttemptReady(signals) }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertTrue(failure?.message.orEmpty().contains("stream closed"))
    }

    @Test
    fun fdRecoveryAllowsRemoteServerAndRetriesAfterMissingClientHandle() {
        val source = managerSource()
        val recovery = source.substringAfter("internal suspend fun reconnectControlClients(")
            .substringBefore("internal fun startCommandClients(")

        assertTrue(recovery.contains("fdProvider != null || commandServer != null"))
        assertFalse(recovery.contains("handle.server"))
        assertFalse(recovery.contains("error(\"Control runtime is not active\")"))
        assertTrue(recovery.contains("handle?.statusClient"))
        assertTrue(recovery.contains("detachCommandRuntime(preserveServer = true)"))
        assertTrue(recovery.contains("preserveServerOnFailure = true"))
        assertFalse(recovery.contains("closeService("))
    }

    @Test
    fun localDisconnectAndStaleHeartbeatBothRequestFencedClientRecovery() {
        val source = File("src/main/java/com/mubox/app/service/manager/runtime/CommandManagerRuntime.kt")
            .readText(Charsets.UTF_8)
        val stale = source.substringAfter("internal fun CommandManager.requireBaseCommandHeartbeats(")
            .substringBefore("internal fun CommandManager.controlChannelDiagnosticSnapshot(")
        val disconnected = source.substringAfter("internal fun CommandManager.markBaseCommandHealth(")
            .substringBefore("internal fun CommandManager.consumeCommandLogMessages(")
        val recovery = source.substringAfter("internal fun CommandManager.requestControlChannelRecovery(")
            .substringBefore("internal fun CommandManager.createLogClientHandler(")

        assertTrue(stale.contains("requestControlChannelRecovery("))
        assertTrue(disconnected.contains("requestControlChannelRecovery("))
        assertTrue(recovery.contains("callbacks?.onControlChannelRecoveryRequired(reason)"))
        assertTrue(recovery.contains("commandFdProvider != null"))
        assertTrue(recovery.contains("localControlRecoveryJob != null"))
        assertTrue(recovery.contains("currentRuntimeGeneration() != expectedGeneration"))
        assertTrue(recovery.contains("reconnectControlClients(expectedGeneration = expectedGeneration)"))
        assertFalse(recovery.contains("repeat(3)"))
    }

    @Test
    fun rootControlRecoveryKeepsRetryingOutsideLifecycleLockAndDestroyClearsFlags() {
        val runtime = File("src/main/java/com/mubox/app/service/root/runtime/RootTransparentForegroundRuntime.kt")
            .readText(Charsets.UTF_8)
            .substringAfter("internal fun RootTransparentForegroundService.scheduleControlChannelRecovery(")
            .substringBefore("internal fun RootTransparentForegroundService.recordSelector(")
        assertFalse(runtime.contains("repeat(3)"))
        assertFalse(runtime.contains("recovery_exhausted"))
        assertTrue(runtime.indexOf("delay(") < runtime.indexOf("lifecycleMutex.withLock"))
        val destroy = File("src/main/java/com/mubox/app/service/root/RootTransparentForegroundService.kt")
            .readText(Charsets.UTF_8)
            .substringAfter("override fun onDestroy()")
            .substringBefore("internal fun requestRunningRuntime(")
        assertTrue(destroy.contains("isStopping = false"))
    }

    @Test
    fun stoppingCancelsLocalRecoveryWhileFailedAttemptsPreserveServer() {
        val source = managerSource()
        val stop = source.substringAfter("fun stop(\n")
            .substringBefore("fun stopTrafficUpdatesAndWait()")
        val detach = source.substringAfter("internal fun detachCommandRuntime(")
            .substringBefore("internal suspend fun awaitCommandLogReady(")
        val recovery = source.substringAfter("internal suspend fun reconnectControlClients(")
            .substringBefore("internal fun startCommandClients(")

        assertTrue(stop.contains("detachCommandRuntime(expectedRuntimeGeneration, preserveServer = !closeServer)"))
        assertTrue(detach.contains("if (!preserveServer)"))
        assertTrue(detach.contains("localControlRecoveryJob?.cancel()"))
        assertTrue(detach.contains("commandServer = handle?.server.takeIf { preserveServer }"))
        assertTrue(recovery.contains("expectedGeneration == currentRuntimeGeneration()"))
        assertTrue(recovery.contains("stop(closeServer = false, expectedRuntimeGeneration = generation)"))
        assertTrue(recovery.contains("check(!controlRecoveryStopped)"))
    }

    @Test
    fun shutdownCapturesGenerationOnlyAfterCancelledRecoveryFinishesCleanup() = runBlocking {
        val generation = AtomicLong(7L)
        val cleanupEntered = CompletableDeferred<Unit>()
        val releaseCleanup = CompletableDeferred<Unit>()
        val recovery = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    cleanupEntered.complete(Unit)
                    releaseCleanup.await()
                    generation.incrementAndGet()
                }
            }
        }
        recovery.cancel()
        val stoppedGeneration = async(start = CoroutineStart.UNDISPATCHED) {
            awaitControlRecoveryStopAndSnapshot(recovery) { generation.get() }
        }

        cleanupEntered.await()
        assertFalse(stoppedGeneration.isCompleted)
        releaseCleanup.complete(Unit)
        assertEquals(8L, stoppedGeneration.await())
    }

    @Test
    fun shutdownFreezesRecoveryBeforeCoreStopAndClientCleanupIsGenerationFenced() {
        val shutdown = File("src/main/java/com/mubox/app/service/manager/ShutdownManager.kt")
            .readText(Charsets.UTF_8)
        assertTrue(shutdown.indexOf("prepareControlRecoveryStop()") < shutdown.indexOf("cleanupScope.launch {"))
        assertTrue(
            shutdown.indexOf("awaitControlRecoveryStopAndSnapshot(controlRecoveryJob)") <
                shutdown.indexOf("coreManager.stopCorePreservingTun(coreRuntimeGeneration)")
        )
        val source = managerSource()
        val startup = source.substringAfter("internal fun startCommandClients(")
            .substringBefore("suspend fun stopAndWaitPortRelease(")
        assertTrue(startup.contains("expectedRuntimeGeneration = generation"))
        assertFalse(startup.contains("if (stillOwnsStartup)"))
    }


    @Test
    fun logReadinessAcceptsConnectedOrFirstLogBatchAndServerClosesOnce() {
        val runtime = File("src/main/java/com/mubox/app/service/manager/runtime/CommandManagerRuntime.kt")
            .readText(Charsets.UTF_8)
        val logHandler = runtime.substringAfter("internal fun CommandManager.createLogClientHandler(")
            .substringBefore("internal fun CommandManager.acceptsCommandLogCallback(")
        // connected() 先到即就绪，不必等首批 writeLogs 回放。
        assertTrue(logHandler.contains("override fun connected()"))
        assertTrue(
            logHandler.substringAfter("override fun connected()")
                .substringBefore("override fun disconnected(")
                .contains("signals.ready.complete(Unit)")
        )
        // 首批 writeLogs 先到同样就绪（原路径保留）。
        assertTrue(
            logHandler.substringAfter("override fun writeLogs(")
                .contains("signals.ready.complete(Unit)")
        )
        // sing-ffi 句柄 close() 已含 Go 侧关闭，禁止再 goClose() 双关
        // 关坏运行时（连接中切换订阅后新 CommandServer 起不来）。
        val serverOwners = listOf(
            "src/main/java/com/mubox/app/core/SingBoxCore.kt",
            "src/main/java/com/mubox/app/core/SingBoxLatencyRuntime.kt",
            "src/main/java/com/mubox/app/service/ProxyOnlyService.kt",
            "src/main/java/com/mubox/app/service/SingBoxService.kt",
            "src/main/java/com/mubox/app/service/manager/CommandManager.kt",
            "src/main/java/com/mubox/app/service/manager/CoreManager.kt",
            "src/main/java/com/mubox/app/service/proxy/ProxyCoreRuntime.kt",
            "src/main/java/com/mubox/app/service/root/MuBoxRootService.kt"
        )
        for (path in serverOwners) {
            assertFalse(path, File(path).readText(Charsets.UTF_8).contains("goClose"))
        }
    }

    @Test
    fun initialClientsBindSelectorAndDetachUnbindsByOwner() {
        val source = managerSource()
        val startup = source.substringAfter("internal fun startCommandClients(")
            .substringBefore("suspend fun stopAndWaitPortRelease(")
        // 初始路径与三路 client 安装同一临界区绑定热切换 client。
        assertTrue(startup.contains("SelectorManager.updateCommandClient(statusClient, this)"))
        val detach = source.substringAfter("internal fun detachCommandRuntime(")
            .substringBefore("internal suspend fun awaitCommandLogReady(")
        assertTrue(detach.contains("SelectorManager.clearCommandClient(this)"))
        // stale generation 早退在解绑之前，不误清新 runtime 绑定。
        assertTrue(
            detach.indexOf("Skip stale command cleanup") <
                detach.indexOf("SelectorManager.clearCommandClient(this)")
        )
        val rebuild = source.substringAfter("internal suspend fun rebuildBaseClientsForPowerSaving(")
            .substringBefore("internal var appliedBaseClientPowerSavingMode")
        assertTrue(rebuild.contains("SelectorManager.updateCommandClient(statusClient, this)"))
    }

    private fun managerSource(): String = File("src/main/java/com/mubox/app/service/manager/CommandManager.kt")
        .readText(Charsets.UTF_8)
}
