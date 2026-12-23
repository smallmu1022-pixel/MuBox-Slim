package com.mubox.app.core

import android.util.Log
import io.nekohasekai.libbox.CommandClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal data class KernelSelectionObservation(
    val revision: Long,
    val groupTag: String,
    val selectedTag: String
)

internal class KernelSelectionTracker {
    private val revision = AtomicLong(0L)
    private val observations = ConcurrentHashMap<String, MutableStateFlow<KernelSelectionObservation?>>()

    fun currentRevision(): Long = revision.get()

    fun record(groupTag: String, selectedTag: String) {
        observationFor(groupTag).value = KernelSelectionObservation(
            revision = revision.incrementAndGet(),
            groupTag = groupTag,
            selectedTag = selectedTag
        )
    }

    suspend fun awaitSelection(
        groupTag: String,
        expectedTag: String,
        afterRevision: Long,
        timeoutMs: Long
    ): String? {
        var latestSelection: String? = null
        val confirmed = withTimeoutOrNull(timeoutMs) {
            observationFor(groupTag)
                .filter { current ->
                    current != null && current.revision > afterRevision
                }
                .onEach { current -> latestSelection = current?.selectedTag }
                .first { current -> current?.selectedTag?.trim() == expectedTag.trim() }
        }
        return if (confirmed != null) expectedTag else latestSelection
    }

    /** 当前已知的最新选择（不限 revision），确认超时后复查实际选择用。 */
    fun currentSelection(groupTag: String): String? =
        observations[groupTag]?.value?.selectedTag

    /** 本次请求之后到达的最新选择；旧 observation 不能确认新请求。 */
    fun currentSelectionAfter(groupTag: String, afterRevision: Long): String? =
        observations[groupTag]?.value
            ?.takeIf { it.revision > afterRevision }
            ?.selectedTag

    fun clear() {
        observations.clear()
    }

    private fun observationFor(groupTag: String): MutableStateFlow<KernelSelectionObservation?> {
        return observations.computeIfAbsent(groupTag) { MutableStateFlow(null) }
    }
}

object SelectorManager {
    private const val TAG = "SelectorManager"
    private const val PROXY_SELECTOR_TAG = "PROXY"

    @Volatile
    private var currentSelectorSignature: String? = null

    @Volatile
    private var currentOutboundTags: List<String> = emptyList()

    @Volatile
    private var commandClient: CommandClient? = null

    // 绑定者标识：只有绑定者本人 detach 时才解绑，避免旧 runtime
    // 拆除时把新 runtime 刚绑定的 client 一并清掉（或反之留 stale）。
    @Volatile
    private var commandClientOwner: Any? = null
    private val commandClientLock = Any()

    @Volatile
    private var pendingSelectionTarget: String? = null

    private val _selectedOutbound = MutableStateFlow<String?>(null)

    private val _canHotSwitch = MutableStateFlow(false)
    private val kernelSelectionTracker = KernelSelectionTracker()
    private val selectionMutex = Mutex()

    sealed class SwitchResult {
        data class Success(val method: String) : SwitchResult()
        data class NeedRestart(val reason: String) : SwitchResult()
    }

    fun updateCommandClient(client: CommandClient?) {
        updateCommandClient(client, owner = null)
    }

    fun updateCommandClient(client: CommandClient?, owner: Any?) {
        synchronized(commandClientLock) {
            commandClient = client
            commandClientOwner = owner
        }
    }

    /** 仅当当前绑定属于 [owner] 时解绑；返回是否真的解绑。 */
    fun clearCommandClient(owner: Any): Boolean = synchronized(commandClientLock) {
        if (commandClientOwner !== owner) {
            false
        } else {
            commandClient = null
            commandClientOwner = null
            true
        }
    }

    internal fun currentCommandClientOwner(): Any? = commandClientOwner

    fun recordSelectorSignature(outboundTags: List<String>) {
        currentOutboundTags = outboundTags.toList()
        currentSelectorSignature = computeSignature(outboundTags)
        _canHotSwitch.value = outboundTags.isNotEmpty()
        _selectedOutbound.value = null
        Log.d(TAG, "Recorded selector: ${outboundTags.size} outbounds, sig=$currentSelectorSignature")
    }

    fun recordKernelSelection(groupTag: String, selectedTag: String) {
        if (groupTag.isBlank() || selectedTag.isBlank()) return
        kernelSelectionTracker.record(groupTag, selectedTag)
        if (groupTag == PROXY_SELECTOR_TAG) {
            _selectedOutbound.value = selectedTag
        }
    }

    fun canHotSwitch(newOutboundTags: List<String>): Boolean {
        val currentSig = currentSelectorSignature ?: return false
        val newSig = computeSignature(newOutboundTags)
        val canSwitch = currentSig == newSig
        Log.d(TAG, "canHotSwitch: current=$currentSig, new=$newSig, result=$canSwitch")
        return canSwitch
    }

    suspend fun switchNode(
        nodeTag: String,
        confirmationTimeoutMs: Long = SELECTION_CONFIRMATION_TIMEOUT_MS
    ): SwitchResult = switchNode(PROXY_SELECTOR_TAG, nodeTag, currentOutboundTags, confirmationTimeoutMs)

    suspend fun switchNode(
        groupTag: String,
        nodeTag: String,
        allowedOutboundTags: Collection<String>,
        confirmationTimeoutMs: Long = SELECTION_CONFIRMATION_TIMEOUT_MS
    ): SwitchResult = switchNodeWithCommand(
        groupTag,
        nodeTag,
        allowedOutboundTags,
        confirmationTimeoutMs,
        { commandClient?.let { it::selectOutbound } }
    )

    // ponytail: 只隔离 JNI 调用以便本地回归测试，不引入 native mocking 依赖。
    internal suspend fun switchNodeWithCommand(
        groupTag: String,
        nodeTag: String,
        allowedOutboundTags: Collection<String>,
        confirmationTimeoutMs: Long,
        commandProvider: () -> ((String, String) -> Unit)?
    ): SwitchResult = selectionMutex.withLock {
        currentCoroutineContext().ensureActive()
        if (groupTag.isBlank() || nodeTag !in allowedOutboundTags) {
            return@withLock SwitchResult.NeedRestart("Node not in current selector")
        }

        val command = commandProvider() ?: run {
            Log.e(TAG, "Hot switch unavailable: reason=$REASON_COMMAND_CLIENT_MISSING " +
                "group=$groupTag target=$nodeTag")
            return@withLock SwitchResult.NeedRestart(REASON_COMMAND_CLIENT_MISSING)
        }
        val beforeRevision = kernelSelectionTracker.currentRevision()
        pendingSelectionTarget = nodeTag
        try {
            command(groupTag, nodeTag)
            currentCoroutineContext().ensureActive()
            val awaited = kernelSelectionTracker.awaitSelection(
                groupTag = groupTag,
                expectedTag = nodeTag,
                afterRevision = beforeRevision,
                timeoutMs = confirmationTimeoutMs
            )
            // 确认超时先复查实际选择：内核可能已切过去只是 ack 慢。只认本次
            // 请求之后到达的 ack（旧 observation 不能确认新请求），先看快照、
            // 再给一个短宽限等迟到 ack；实际已是目标就按成功，不回滚不误报。
            val actual = if (awaited?.trim() == nodeTag.trim()) {
                awaited
            } else if (awaited == null) {
                val rechecked = kernelSelectionTracker
                    .currentSelectionAfter(groupTag, beforeRevision)
                    ?.takeIf { it.trim() == nodeTag.trim() }
                    ?.let { nodeTag }
                    ?: kernelSelectionTracker.awaitSelection(
                        groupTag = groupTag,
                        expectedTag = nodeTag,
                        afterRevision = beforeRevision,
                        timeoutMs = CONFIRMATION_RECHECK_MS
                    )?.takeIf { it.trim() == nodeTag.trim() }?.let { nodeTag }
                rechecked ?: awaited
            } else {
                awaited
            }
            currentCoroutineContext().ensureActive()
            when (actual) {
                nodeTag -> {
                    Log.i(TAG, "Hot switch confirmed by kernel: $groupTag -> $nodeTag")
                    SwitchResult.Success("CommandClient+KernelAck")
                }
                null -> {
                    Log.e(TAG, "Hot switch confirmation timed out: expected=$nodeTag")
                    SwitchResult.NeedRestart("Kernel selection confirmation timed out: expected=$nodeTag")
                }
                else -> {
                    Log.e(TAG, "Hot switch confirmation mismatched: expected=$nodeTag actual=$actual")
                    SwitchResult.NeedRestart(
                        "Kernel selection confirmation mismatched: expected=$nodeTag actual=$actual"
                    )
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (e: Exception) {
            val reason = selectOutboundExceptionReason(e)
            Log.e(TAG, "Hot switch via CommandClient failed: reason=$reason " +
                "group=$groupTag target=$nodeTag")
            SwitchResult.NeedRestart(reason)
        } finally {
            pendingSelectionTarget = null
        }
    }

    fun getSelectedOutbound(): String? = _selectedOutbound.value

    fun isSelectionPending(): Boolean = pendingSelectionTarget != null

    fun getCurrentOutboundTags(): List<String> = currentOutboundTags

    fun hasSelector(): Boolean = currentSelectorSignature != null && currentOutboundTags.isNotEmpty()

    fun clear() {
        currentSelectorSignature = null
        currentOutboundTags = emptyList()
        _selectedOutbound.value = null
        _canHotSwitch.value = false
        synchronized(commandClientLock) {
            commandClient = null
            commandClientOwner = null
        }
        pendingSelectionTarget = null
        kernelSelectionTracker.clear()
        Log.d(TAG, "Selector state cleared")
    }

    private fun computeSignature(tags: List<String>): String {
        return tags.sorted().hashCode().toString()
    }

    internal const val SELECTION_CONFIRMATION_TIMEOUT_MS = 2_500L
    internal const val CONFIRMATION_RECHECK_MS = 500L
    internal const val REASON_COMMAND_CLIENT_MISSING = "command_client_missing"

    /**
     * selectOutbound 抛异常的归一化原因：类名 + 截断消息（空白折叠，
     * 最长 120 字），与 command_client_missing 明确区分，便于 always
     * log 直接判读是未绑定还是内核调用失败。
     */
    internal fun selectOutboundExceptionReason(error: Exception): String {
        val detail = error.message.orEmpty()
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(120)
        val base = "select_outbound_exception:${error.javaClass.simpleName}"
        return if (detail.isBlank()) base else "$base:$detail"
    }
}
