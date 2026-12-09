package com.mubox.app.repository

import android.annotation.TargetApi
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.system.Os
import android.util.Log
import androidx.core.content.edit
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import com.mubox.app.ipc.VpnStateStore
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Calendar
import java.util.TimeZone
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class MergedTrafficSaveScheduler(
    private val scope: CoroutineScope,
    private val delayMsProvider: () -> Long,
    private val save: () -> Boolean
) {
    constructor(
        scope: CoroutineScope,
        delayMs: Long,
        save: () -> Boolean
    ) : this(scope, { delayMs }, save)
    private val stateLock = Any()
    private val executionLock = Any()
    private var scheduledJob: Job? = null
    private var dirty = false
    private var generation = 0L

    fun requestSave() {
        synchronized(stateLock) {
            dirty = true
            scheduleLocked()
        }
    }

    fun flush(): Boolean {
        val job = synchronized(stateLock) {
            generation++
            dirty = false
            scheduledJob.also { scheduledJob = null }
        }
        job?.cancel()

        val success = synchronized(executionLock) { save() }
        if (!success) {
            synchronized(stateLock) {
                dirty = true
                scheduleLocked()
            }
        }
        return success
    }

    fun cancel() {
        val job = synchronized(stateLock) {
            generation++
            dirty = false
            scheduledJob.also { scheduledJob = null }
        }
        job?.cancel()
        synchronized(executionLock) { Unit }
    }

    private fun scheduleLocked() {
        if (scheduledJob?.isActive == true) return
        val expectedGeneration = generation
        scheduledJob = scope.launch {
            delay(delayMsProvider())
            runScheduledSave(expectedGeneration)
        }
    }

    private fun runScheduledSave(expectedGeneration: Long) {
        val shouldSave = synchronized(stateLock) {
            if (expectedGeneration != generation) {
                false
            } else {
                dirty = false
                true
            }
        }
        if (!shouldSave) return

        val success = synchronized(executionLock) {
            val stillCurrent = synchronized(stateLock) { expectedGeneration == generation }
            stillCurrent && save()
        }

        synchronized(stateLock) {
            if (expectedGeneration != generation) return
            scheduledJob = null
            if (!success) dirty = true
            if (dirty) scheduleLocked()
        }
    }
}

data class NodeTrafficStats(
    val nodeId: String? = null,
    var upload: Long = 0,
    var download: Long = 0,
    var lastUpdated: Long = 0,
    var nodeName: String? = null
) {
    fun isValid(): Boolean = !nodeId.isNullOrBlank()
}

data class DailyTrafficRecord(
    val dateKey: String,
    @Suppress("ConstructorParameterNaming")
    private var _nodeStats: MutableMap<String, NodeTrafficStats>? = null,
    @Suppress("ConstructorParameterNaming")
    private var _appStats: MutableMap<String, AppTrafficStats>? = null,
    /** 当天走代理的流量（按连接的最终出站判定；旧快照没有这两个字段时 Gson 默认为 0）。 */
    var proxyUploadBytes: Long = 0L,
    var proxyDownloadBytes: Long = 0L
) {
    val nodeStats: MutableMap<String, NodeTrafficStats>
        get() = _nodeStats ?: mutableMapOf<String, NodeTrafficStats>().also { _nodeStats = it }

    val appStats: MutableMap<String, AppTrafficStats>
        get() = _appStats ?: mutableMapOf<String, AppTrafficStats>().also { _appStats = it }
}

/** 单个应用在一条连接上的流量走代理还是直连（按连接的最终出站判定）。 */
enum class AppTrafficRoute {
    PROXY,
    DIRECT,
    UNKNOWN
}

/**
 * 单个应用某天的直连 / 代理流量。key 是包名；包名拿不到（内核没给进程信息）
 * 时记到 UNATTRIBUTED_APP_ID，在界面上单独列一行“未归属”，不硬摊到应用头上。
 *
 * 注意：字段全部用 @SerializedName 钉死 JSON key（与 TrafficPersistenceSnapshot /
 * StoredSnapshot 同一套做法）。v1.1.4 正式版曾因这类嵌在快照里的类没加 keep
 * 被 R8 混淆字段名，导致 traffic_snapshot.json 写后读不回来、统计全为 0；
 * 钉死 key 后即使将来 keep 规则被误删，磁盘格式也不会再变。
 */
data class AppTrafficStats(
    @SerializedName("packageName")
    val packageName: String? = null,
    @SerializedName("proxyUpload")
    var proxyUpload: Long = 0,
    @SerializedName("proxyDownload")
    var proxyDownload: Long = 0,
    @SerializedName("directUpload")
    var directUpload: Long = 0,
    @SerializedName("directDownload")
    var directDownload: Long = 0,
    /** 无法判定走代理还是直连的流量（dns-out、block 等），只记在“未归属”行。 */
    @SerializedName("otherUpload")
    var otherUpload: Long = 0,
    @SerializedName("otherDownload")
    var otherDownload: Long = 0,
    @SerializedName("lastUpdated")
    var lastUpdated: Long = 0,
    @SerializedName("appName")
    var appName: String? = null
) {
    fun isValid(): Boolean = !packageName.isNullOrBlank()

    val totalUpload: Long get() = proxyUpload + directUpload + otherUpload
    val totalDownload: Long get() = proxyDownload + directDownload + otherDownload
    val total: Long get() = totalUpload + totalDownload
}

data class AppTrafficSummary(
    val totalProxyUpload: Long,
    val totalProxyDownload: Long,
    val totalDirectUpload: Long,
    val totalDirectDownload: Long,
    val apps: List<AppTrafficStats>,
    val period: TrafficPeriod
)

enum class TrafficPeriod {
    TODAY,
    THIS_WEEK,
    THIS_MONTH,
    ALL_TIME
}

data class TrafficSummary(
    val totalUpload: Long,
    val totalDownload: Long,
    val nodeStats: List<NodeTrafficStats>,
    val period: TrafficPeriod,
    /** 该周期走代理的上传/下载（和首页“今日代理流量”共用同一字段）。 */
    val proxyUpload: Long = 0L,
    val proxyDownload: Long = 0L
)

/**
 * 快照文件 traffic_snapshot.json 的写方模型（gson.toJson 用它序列化）。
 * 每个字段都用 @SerializedName 钉死 JSON key，且必须与
 * TrafficSnapshotFileStore.StoredSnapshot（读方）逐字段相同，否则写后读不回来。
 * v1.1.4 正式版教训：这两个类没加 proguard keep，被 R8 混淆字段名后
 * 写读 key 对不上，统计全为 0；钉死 key 后磁盘格式与字段名/混淆无关。
 */
internal data class TrafficPersistenceSnapshot(
    @SerializedName("generation")
    val generation: Long,
    @SerializedName("monthly")
    val traffic: Map<String, NodeTrafficStats>,
    @SerializedName("daily")
    val daily: Map<String, DailyTrafficRecord>,
    @SerializedName("monthKey")
    val monthKey: String? = null,
    @SerializedName("allTimeTraffic")
    val allTimeTraffic: Map<String, NodeTrafficStats>? = null,
    @SerializedName("allTimeAppTraffic")
    val allTimeAppTraffic: Map<String, AppTrafficStats>? = null,
    /** 全部周期走代理的累计上传/下载（从本版开始累计，旧快照无此字段时为 0）。 */
    @SerializedName("allTimeProxyUpload")
    val allTimeProxyUpload: Long = 0L,
    @SerializedName("allTimeProxyDownload")
    val allTimeProxyDownload: Long = 0L
)

internal fun canCommitTrafficSnapshot(snapshotGeneration: Long, clearCutoffGeneration: Long): Boolean {
    return snapshotGeneration >= clearCutoffGeneration
}

/**
 * 节点 ID 迁移用的纯函数（item 2/6）：把按旧 ID key 的流量统计改写成新指纹 ID。
 * 同一端点在多个配置里出现时流量相加合并（上传/下载相加，lastUpdated 取最新，
 * nodeName 取先非空）；未命中映射的旧 key 原样保留。
 */
internal fun mergeNodeTrafficStats(first: NodeTrafficStats, second: NodeTrafficStats): NodeTrafficStats {
    fun addSaturating(current: Long, delta: Long): Long {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - safeCurrent < safeDelta) Long.MAX_VALUE else safeCurrent + safeDelta
    }
    return NodeTrafficStats(
        nodeId = first.nodeId,
        upload = addSaturating(first.upload, second.upload),
        download = addSaturating(first.download, second.download),
        lastUpdated = maxOf(first.lastUpdated, second.lastUpdated),
        nodeName = first.nodeName?.takeIf { it.isNotBlank() } ?: second.nodeName
    )
}

internal fun remapNodeTrafficStats(
    stats: Map<String, NodeTrafficStats>,
    idMapping: Map<String, String>
): Map<String, NodeTrafficStats> {
    if (idMapping.isEmpty()) return stats
    val remapped = mutableMapOf<String, NodeTrafficStats>()
    stats.forEach { (nodeId, entry) ->
        val newId = idMapping[nodeId] ?: nodeId
        val renamed = if (newId == nodeId) entry else entry.copy(nodeId = newId)
        val existing = remapped[newId]
        remapped[newId] = if (existing == null) renamed else mergeNodeTrafficStats(existing, renamed)
    }
    return remapped
}

internal fun remapDailyTrafficRecords(
    records: Map<String, DailyTrafficRecord>,
    idMapping: Map<String, String>
): Map<String, DailyTrafficRecord> {
    if (idMapping.isEmpty()) return records
    return records.mapValues { (_, record) ->
        DailyTrafficRecord(record.dateKey).apply {
            proxyUploadBytes = record.proxyUploadBytes
            proxyDownloadBytes = record.proxyDownloadBytes
            nodeStats.putAll(remapNodeTrafficStats(record.nodeStats, idMapping))
            appStats.putAll(record.appStats.mapValues { (_, appStats) -> appStats.copy() })
        }
    }
}

private fun nextTrafficGenerationAfter(generation: Long): Long {
    return if (generation == Long.MAX_VALUE) Long.MAX_VALUE else generation + 1L
}

internal fun trafficWeekStartMillis(
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
    firstDayOfWeek: Int = Calendar.getInstance(timeZone).firstDayOfWeek
): Long {
    require(firstDayOfWeek in Calendar.SUNDAY..Calendar.SATURDAY)
    val calendar = Calendar.getInstance(timeZone)
    calendar.firstDayOfWeek = firstDayOfWeek
    calendar.timeInMillis = nowMillis
    calendar.set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}

internal fun isTrafficDateOnOrAfterWeekStart(
    dateKey: String,
    weekStartMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault()
): Boolean {
    val parts = dateKey.split("-")
    if (parts.size != 3) return false
    val year = parts[0].toIntOrNull() ?: return false
    val month = parts[1].toIntOrNull() ?: return false
    val day = parts[2].toIntOrNull() ?: return false
    val dateMillis = runCatching {
        Calendar.getInstance(timeZone).apply {
            clear()
            isLenient = false
            set(year, month - 1, day, 0, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }.getOrNull() ?: return false
    return dateMillis >= weekStartMillis
}

/**
 * 自然月清除的保留判断（刘 2026-12-10 决定）：每日记录只保留当月，
 * 每月 1 号清除上个月及更早的记录。dateKey 是 "YYYY-M-D"
 *（getTodayKey 生成，不补零）；monthKey 是 "YYYY-M"
 *（getCurrentMonthKey 生成）。月份用 toIntOrNull 解析后比较，
 * 所以 "2026-07-11" 这类补零写法也能正确匹配。无法解析的 key
 * 一律保留（防御性：不删不认识的东西，和旧的 60 天实现一致）。
 * 时区：两边都用设备本地时区（Calendar.getInstance() 默认时区），
 * 月边界以本地时间为准。
 * 注意：本周跨月时，上月那几天会被清掉，本周视图在月初几天会缺失，
 * 这是自然月清除的已知取舍——只保留当月，不为本周破例。
 */
internal fun isTrafficDateInMonth(dateKey: String, monthKey: String): Boolean {
    val parts = dateKey.split("-")
    if (parts.size != 3) return true
    val year = parts[0].toIntOrNull() ?: return true
    val month = parts[1].toIntOrNull() ?: return true
    return "$year-$month" == monthKey
}

/** 统计周期的起始毫秒（本地时区）。ALL_TIME 没有固定起点，调用方自行定窗口。 */
internal fun trafficPeriodStartMillis(
    period: TrafficPeriod,
    nowMillis: Long = System.currentTimeMillis(),
    timeZone: TimeZone = TimeZone.getDefault()
): Long {
    val calendar = Calendar.getInstance(timeZone).apply { timeInMillis = nowMillis }
    return when (period) {
        TrafficPeriod.TODAY -> calendar.apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        TrafficPeriod.THIS_WEEK -> trafficWeekStartMillis(nowMillis, timeZone)
        TrafficPeriod.THIS_MONTH -> calendar.apply {
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        TrafficPeriod.ALL_TIME -> 0L
    }
}

internal class TrafficSnapshotFileStore(
    private val directory: File,
    private val gson: Gson = Gson()
) {
    companion object {
        private const val TAG = "TrafficSnapshotStore"
        private const val SNAPSHOT_FILE_NAME = "traffic_snapshot.json"
        private const val LOCK_FILE_NAME = "traffic_snapshot.lock"
        private const val GENERATION_FILE_NAME = "traffic_clear_generation"
        private const val LEGACY_STATS_FILE_NAME = "traffic_stats.json"
        private const val LEGACY_DAILY_FILE_NAME = "traffic_daily.json"
        private val LEGACY_STATS_TYPE = object : TypeToken<Map<String, NodeTrafficStats>>() {}.type
        private val LEGACY_DAILY_TYPE = object : TypeToken<Map<String, DailyTrafficRecord>>() {}.type
        private val processFileLock = Any()
    }

    /**
     * 快照文件 traffic_snapshot.json 的读方模型（gson.fromJson 用它反序列化）。
     * 每个字段的 @SerializedName 必须与 TrafficPersistenceSnapshot（写方）
     * 逐字段相同，否则写后读不回来。见写方注释里的 v1.1.4 教训。
     */
    private data class StoredSnapshot(
        @SerializedName("generation")
        val generation: Long = 0L,
        @SerializedName("monthly")
        val traffic: Map<String, NodeTrafficStats>? = null,
        @SerializedName("daily")
        val daily: Map<String, DailyTrafficRecord>? = null,
        @SerializedName("monthKey")
        val monthKey: String? = null,
        @SerializedName("allTimeTraffic")
        val allTimeTraffic: Map<String, NodeTrafficStats>? = null,
        @SerializedName("allTimeAppTraffic")
        val allTimeAppTraffic: Map<String, AppTrafficStats>? = null,
        @SerializedName("allTimeProxyUpload")
        val allTimeProxyUpload: Long = 0L,
        @SerializedName("allTimeProxyDownload")
        val allTimeProxyDownload: Long = 0L
    )

    private val snapshotFile = File(directory, SNAPSHOT_FILE_NAME)
    private val lockFile = File(directory, LOCK_FILE_NAME)
    private val generationFile = File(directory, GENERATION_FILE_NAME)
    private val legacyStatsFile = File(directory, LEGACY_STATS_FILE_NAME)
    private val legacyDailyFile = File(directory, LEGACY_DAILY_FILE_NAME)

    fun load(
        clearCutoffGeneration: Long,
        transform: (TrafficPersistenceSnapshot) -> TrafficPersistenceSnapshot = { it }
    ): TrafficPersistenceSnapshot? = withFileLock {
        var effectiveCutoff = persistCutoffLocked(clearCutoffGeneration)
        val snapshotExists = snapshotFile.exists()
        val snapshot = if (snapshotExists) {
            readSnapshotLocked()
        } else {
            readLegacySnapshotLocked(effectiveCutoff)
        } ?: return@withFileLock null
        if (snapshot.generation > effectiveCutoff) {
            effectiveCutoff = persistCutoffLocked(snapshot.generation)
        }
        if (!canCommitTrafficSnapshot(snapshot.generation, effectiveCutoff)) {
            return@withFileLock null
        }

        val migrated = snapshot.copy(
            allTimeTraffic = snapshot.allTimeTraffic
                ?: seedAllTimeTraffic(snapshot.daily, snapshot.traffic, snapshot.monthKey),
            allTimeAppTraffic = snapshot.allTimeAppTraffic
                ?: seedAllTimeAppTraffic(snapshot.daily)
        )
        val transformed = transform(migrated)
        if (!snapshotExists || transformed != snapshot) {
            writeSnapshotLocked(transformed)
        }
        deleteLegacyFilesLocked()
        transformed
    }

    fun save(snapshot: TrafficPersistenceSnapshot, clearCutoffGeneration: Long): Boolean {
        val content = gson.toJson(snapshot)
        return withFileLock {
            val effectiveCutoff = persistCutoffLocked(
                maxOf(clearCutoffGeneration, snapshot.generation)
            )
            if (!canCommitTrafficSnapshot(snapshot.generation, effectiveCutoff)) {
                return@withFileLock false
            }

            writeTextFileAtomically(snapshotFile, content)
            deleteLegacyFilesLocked()
            true
        }
    }

    /** 在文件锁内合并增量，避免主进程测速与 VPN 进程连接统计互相覆盖。 */
    fun mergeDeltas(
        deltas: TrafficPersistenceSnapshot,
        clearCutoffGeneration: Long
    ): TrafficPersistenceSnapshot? = withFileLock {
        val effectiveCutoff = persistCutoffLocked(clearCutoffGeneration)
        if (!canCommitTrafficSnapshot(deltas.generation, effectiveCutoff)) {
            return@withFileLock null
        }

        val stored = readSnapshotLocked()
            ?.takeIf { it.generation >= effectiveCutoff }
            ?: TrafficPersistenceSnapshot(
                generation = effectiveCutoff,
                traffic = emptyMap(),
                daily = emptyMap(),
                monthKey = deltas.monthKey,
                allTimeTraffic = emptyMap(),
                allTimeAppTraffic = emptyMap()
            )
        if (stored.generation > deltas.generation) return@withFileLock null

        val merged = TrafficPersistenceSnapshot(
            generation = maxOf(stored.generation, deltas.generation),
            traffic = mergeNodeStats(
                base = stored.traffic.takeIf { stored.monthKey == deltas.monthKey }.orEmpty(),
                deltas = deltas.traffic
            ),
            daily = mergeDailyStats(stored.daily, deltas.daily),
            monthKey = deltas.monthKey,
            allTimeTraffic = mergeNodeStats(
                base = stored.allTimeTraffic
                    ?: seedAllTimeTraffic(stored.daily, stored.traffic, stored.monthKey),
                deltas = deltas.allTimeTraffic.orEmpty()
            ),
            allTimeAppTraffic = mergeAppStats(
                base = stored.allTimeAppTraffic
                    ?: seedAllTimeAppTraffic(stored.daily),
                deltas = deltas.allTimeAppTraffic.orEmpty()
            ),
            allTimeProxyUpload = addTrafficValue(stored.allTimeProxyUpload, deltas.allTimeProxyUpload),
            allTimeProxyDownload = addTrafficValue(stored.allTimeProxyDownload, deltas.allTimeProxyDownload)
        )
        writeSnapshotLocked(merged)
        deleteLegacyFilesLocked()
        merged
    }

    fun clear(
        minimumGeneration: Long,
        monthKey: String,
        publishCutoff: (Long) -> Unit
    ): Long = withFileLock {
        val persistedGeneration = readPersistedGenerationLocked()
        val snapshotGeneration = readSnapshotLocked()?.generation ?: 0L
        val nextGeneration = maxOf(
            minimumGeneration,
            nextTrafficGenerationAfter(persistedGeneration),
            nextTrafficGenerationAfter(snapshotGeneration)
        )

        publishCutoff(nextGeneration)
        writeTextFileAtomically(generationFile, nextGeneration.toString())
        writeSnapshotLocked(
            TrafficPersistenceSnapshot(
                generation = nextGeneration,
                traffic = emptyMap(),
                daily = emptyMap(),
                monthKey = monthKey,
                allTimeTraffic = emptyMap(),
                allTimeAppTraffic = emptyMap()
            )
        )
        deleteLegacyFilesLocked()
        nextGeneration
    }

    private fun readLegacySnapshotLocked(generation: Long): TrafficPersistenceSnapshot? {
        if (!legacyStatsFile.exists() && !legacyDailyFile.exists()) return null

        return TrafficPersistenceSnapshot(
            generation = generation,
            traffic = readLegacyStatsLocked(),
            daily = readLegacyDailyLocked()
        )
    }

    private fun mergeNodeStats(
        base: Map<String, NodeTrafficStats>,
        deltas: Map<String, NodeTrafficStats>
    ): Map<String, NodeTrafficStats> {
        val merged = base.mapValuesTo(mutableMapOf()) { (_, stats) -> stats.copy() }
        deltas.forEach { (nodeId, delta) ->
            val target = merged.getOrPut(nodeId) { NodeTrafficStats(nodeId = nodeId) }
            target.upload = addTrafficValue(target.upload, delta.upload)
            target.download = addTrafficValue(target.download, delta.download)
            target.lastUpdated = maxOf(target.lastUpdated, delta.lastUpdated)
            if (!delta.nodeName.isNullOrBlank()) target.nodeName = delta.nodeName
        }
        return merged
    }

    private fun mergeDailyStats(
        base: Map<String, DailyTrafficRecord>,
        deltas: Map<String, DailyTrafficRecord>
    ): Map<String, DailyTrafficRecord> {
        val merged = base.mapValuesTo(mutableMapOf()) { (dateKey, record) ->
            DailyTrafficRecord(dateKey).apply {
                proxyUploadBytes = record.proxyUploadBytes
                proxyDownloadBytes = record.proxyDownloadBytes
                nodeStats.putAll(record.nodeStats.mapValues { (_, stats) -> stats.copy() })
                appStats.putAll(record.appStats.mapValues { (_, stats) -> stats.copy() })
            }
        }
        deltas.forEach { (dateKey, deltaRecord) ->
            val target = merged.getOrPut(dateKey) { DailyTrafficRecord(dateKey) }
            target.proxyUploadBytes = addTrafficValue(target.proxyUploadBytes, deltaRecord.proxyUploadBytes)
            target.proxyDownloadBytes = addTrafficValue(target.proxyDownloadBytes, deltaRecord.proxyDownloadBytes)
            val combined = mergeNodeStats(target.nodeStats, deltaRecord.nodeStats)
            target.nodeStats.clear()
            target.nodeStats.putAll(combined)
            val combinedApps = mergeAppStats(target.appStats, deltaRecord.appStats)
            target.appStats.clear()
            target.appStats.putAll(combinedApps)
        }
        return merged
    }

    private fun mergeAppStats(
        base: Map<String, AppTrafficStats>,
        deltas: Map<String, AppTrafficStats>
    ): Map<String, AppTrafficStats> {
        val merged = base.mapValuesTo(mutableMapOf()) { (_, stats) -> stats.copy() }
        deltas.forEach { (packageName, delta) ->
            val target = merged.getOrPut(packageName) { AppTrafficStats(packageName = packageName) }
            target.proxyUpload = addTrafficValue(target.proxyUpload, delta.proxyUpload)
            target.proxyDownload = addTrafficValue(target.proxyDownload, delta.proxyDownload)
            target.directUpload = addTrafficValue(target.directUpload, delta.directUpload)
            target.directDownload = addTrafficValue(target.directDownload, delta.directDownload)
            target.otherUpload = addTrafficValue(target.otherUpload, delta.otherUpload)
            target.otherDownload = addTrafficValue(target.otherDownload, delta.otherDownload)
            target.lastUpdated = maxOf(target.lastUpdated, delta.lastUpdated)
            if (!delta.appName.isNullOrBlank()) target.appName = delta.appName
        }
        return merged
    }

    private fun seedAllTimeAppTraffic(
        daily: Map<String, DailyTrafficRecord>
    ): Map<String, AppTrafficStats> {
        val seeded = mutableMapOf<String, AppTrafficStats>()
        daily.values.forEach { record ->
            record.appStats.forEach { (packageName, stats) ->
                val target = seeded.getOrPut(packageName) {
                    AppTrafficStats(packageName = packageName)
                }
                target.proxyUpload = addTrafficValue(target.proxyUpload, stats.proxyUpload)
                target.proxyDownload = addTrafficValue(target.proxyDownload, stats.proxyDownload)
                target.directUpload = addTrafficValue(target.directUpload, stats.directUpload)
                target.directDownload = addTrafficValue(target.directDownload, stats.directDownload)
                target.otherUpload = addTrafficValue(target.otherUpload, stats.otherUpload)
                target.otherDownload = addTrafficValue(target.otherDownload, stats.otherDownload)
                target.lastUpdated = maxOf(target.lastUpdated, stats.lastUpdated)
                if (!stats.appName.isNullOrBlank()) target.appName = stats.appName
            }
        }
        return seeded
    }

    private fun seedAllTimeTraffic(
        daily: Map<String, DailyTrafficRecord>,
        monthly: Map<String, NodeTrafficStats>,
        monthKey: String?
    ): Map<String, NodeTrafficStats> {
        val explicitMonthlyPeriod = normalizeTrafficMonthKey(monthKey)
        val dailyWithoutMonthlyDuplicates = mutableMapOf<String, NodeTrafficStats>()
        daily.forEach { (dateKey, record) ->
            val dailyPeriod = trafficMonthKeyFromDate(dateKey)
            record.nodeStats.forEach { (nodeId, stats) ->
                val monthlyPeriod = explicitMonthlyPeriod
                    ?: monthly[nodeId]?.lastUpdated?.let(::trafficMonthKeyFromTimestamp)
                val mayOverlapMonthly = nodeId in monthly &&
                    (monthlyPeriod == null || dailyPeriod == null || dailyPeriod == monthlyPeriod)
                if (!mayOverlapMonthly) {
                    val target = dailyWithoutMonthlyDuplicates.getOrPut(nodeId) {
                        NodeTrafficStats(nodeId = nodeId)
                    }
                    target.upload = addTrafficValue(target.upload, stats.upload)
                    target.download = addTrafficValue(target.download, stats.download)
                    target.lastUpdated = maxOf(target.lastUpdated, stats.lastUpdated)
                    if (!stats.nodeName.isNullOrBlank()) target.nodeName = stats.nodeName
                }
            }
        }
        return mergeNodeStats(dailyWithoutMonthlyDuplicates, monthly)
    }

    private fun trafficMonthKeyFromDate(dateKey: String): String? {
        val parts = dateKey.split("-")
        if (parts.size != 3) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        val day = parts[2].toIntOrNull() ?: return null
        if (year <= 0 || month !in 1..12 || day !in 1..31) return null
        return "$year-$month"
    }

    private fun normalizeTrafficMonthKey(monthKey: String?): String? {
        val parts = monthKey?.split("-") ?: return null
        if (parts.size != 2) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        if (year <= 0 || month !in 1..12) return null
        return "$year-$month"
    }

    private fun trafficMonthKeyFromTimestamp(timestamp: Long): String? {
        if (timestamp <= 0L) return null
        val calendar = Calendar.getInstance().apply { timeInMillis = timestamp }
        if (calendar.get(Calendar.YEAR) < 2000) return null
        return "${calendar.get(Calendar.YEAR)}-${calendar.get(Calendar.MONTH) + 1}"
    }

    private fun addTrafficValue(current: Long, delta: Long): Long {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - safeCurrent < safeDelta) Long.MAX_VALUE else safeCurrent + safeDelta
    }

    private fun readSnapshotLocked(): TrafficPersistenceSnapshot? {
        if (!snapshotFile.exists()) return null
        return try {
            val stored = gson.fromJson(snapshotFile.readText(Charsets.UTF_8), StoredSnapshot::class.java)
                ?: return null
            TrafficPersistenceSnapshot(
                generation = stored.generation,
                traffic = cleanTraffic(stored.traffic.orEmpty()),
                daily = cleanDaily(stored.daily.orEmpty()),
                monthKey = stored.monthKey,
                allTimeTraffic = stored.allTimeTraffic?.let(::cleanTraffic),
                allTimeAppTraffic = stored.allTimeAppTraffic?.let(::cleanAppTraffic),
                allTimeProxyUpload = stored.allTimeProxyUpload,
                allTimeProxyDownload = stored.allTimeProxyDownload
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read traffic snapshot", e)
            null
        }
    }

    private fun readLegacyStatsLocked(): Map<String, NodeTrafficStats> {
        if (!legacyStatsFile.exists()) return emptyMap()
        return try {
            val loaded: Map<String, NodeTrafficStats>? = gson.fromJson(
                legacyStatsFile.readText(Charsets.UTF_8),
                LEGACY_STATS_TYPE
            )
            cleanTraffic(loaded.orEmpty())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read legacy monthly traffic", e)
            emptyMap()
        }
    }

    private fun readLegacyDailyLocked(): Map<String, DailyTrafficRecord> {
        if (!legacyDailyFile.exists()) return emptyMap()
        return try {
            val loaded: Map<String, DailyTrafficRecord>? = gson.fromJson(
                legacyDailyFile.readText(Charsets.UTF_8),
                LEGACY_DAILY_TYPE
            )
            cleanDaily(loaded.orEmpty())
        } catch (e: Exception) {
            Log.e(TAG, "Failed to read legacy daily traffic", e)
            emptyMap()
        }
    }

    private fun cleanTraffic(source: Map<String, NodeTrafficStats>): Map<String, NodeTrafficStats> {
        return source.filterValues { stats -> runCatching { stats.isValid() }.getOrDefault(false) }
    }

    private fun cleanAppTraffic(source: Map<String, AppTrafficStats>): Map<String, AppTrafficStats> {
        return source.filterValues { stats -> runCatching { stats.isValid() }.getOrDefault(false) }
    }

    private fun cleanDaily(source: Map<String, DailyTrafficRecord>): Map<String, DailyTrafficRecord> {
        return buildMap {
            source.forEach { (dateKey, record) ->
                val validStats = runCatching { cleanTraffic(record.nodeStats) }.getOrNull()
                    ?: return@forEach
                val validAppStats = runCatching { cleanAppTraffic(record.appStats) }.getOrNull()
                    ?: return@forEach
                if (validStats.isNotEmpty() || validAppStats.isNotEmpty() ||
                    record.proxyUploadBytes > 0 || record.proxyDownloadBytes > 0
                ) {
                    val cleanRecord = DailyTrafficRecord(dateKey)
                    cleanRecord.proxyUploadBytes = record.proxyUploadBytes.coerceAtLeast(0L)
                    cleanRecord.proxyDownloadBytes = record.proxyDownloadBytes.coerceAtLeast(0L)
                    cleanRecord.nodeStats.putAll(validStats)
                    cleanRecord.appStats.putAll(validAppStats)
                    put(dateKey, cleanRecord)
                }
            }
        }
    }

    private fun writeSnapshotLocked(snapshot: TrafficPersistenceSnapshot) {
        writeTextFileAtomically(snapshotFile, gson.toJson(snapshot))
    }

    private fun persistCutoffLocked(requestedGeneration: Long): Long {
        val persistedGeneration = readPersistedGenerationLocked()
        val effectiveGeneration = maxOf(requestedGeneration, persistedGeneration)
        if (effectiveGeneration > persistedGeneration) {
            writeTextFileAtomically(generationFile, effectiveGeneration.toString())
        }
        return effectiveGeneration
    }

    private fun readPersistedGenerationLocked(): Long {
        if (!generationFile.exists()) return 0L
        return generationFile.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L
    }

    private fun deleteLegacyFilesLocked() {
        listOf(legacyStatsFile, legacyDailyFile).forEach { file ->
            if (file.exists() && !file.delete()) {
                Log.w(TAG, "Failed to delete legacy traffic file: ${file.absolutePath}")
            }
        }
    }

    private fun <T> withFileLock(block: () -> T): T {
        return synchronized(processFileLock) {
            check(directory.exists() || directory.mkdirs()) {
                "无法创建流量持久化目录: ${directory.absolutePath}"
            }
            RandomAccessFile(lockFile, "rw").use { lockAccess ->
                lockAccess.channel.lock().use { block() }
            }
        }
    }
}

private fun writeTextFileAtomically(targetFile: File, content: String) {
    targetFile.parentFile?.mkdirs()
    val tempFile = File.createTempFile("${targetFile.name.take(64)}.", ".tmp", targetFile.parentFile)
    try {
        tempFile.writeText(content, Charsets.UTF_8)
        moveTempFileIntoPlace(tempFile, targetFile)
    } finally {
        if (tempFile.isFile && !tempFile.delete()) {
            Log.w("TrafficSnapshotStore", "Failed to delete traffic temp file: ${tempFile.absolutePath}")
        }
    }
}

private fun moveTempFileIntoPlace(tempFile: File, targetFile: File) {
    if (Build.VERSION.SDK_INT == 0 || Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        try {
            moveTempFileWithNio(tempFile, targetFile, atomic = true)
        } catch (_: IOException) {
            moveTempFileWithNio(tempFile, targetFile, atomic = false)
        }
    } else {
        Os.rename(tempFile.absolutePath, targetFile.absolutePath)
    }
}

@TargetApi(Build.VERSION_CODES.O)
private fun moveTempFileWithNio(tempFile: File, targetFile: File, atomic: Boolean) {
    if (atomic) {
        Files.move(
            tempFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING,
            StandardCopyOption.ATOMIC_MOVE
        )
    } else {
        Files.move(
            tempFile.toPath(),
            targetFile.toPath(),
            StandardCopyOption.REPLACE_EXISTING
        )
    }
}

class TrafficRepository private constructor(context: Context) {
    private val context: Context = context.applicationContext

    companion object {
        const val UNATTRIBUTED_NODE_ID = "__unattributed__"
        const val UNATTRIBUTED_APP_ID = "__unattributed_app__"
        const val BACKGROUND_PROBE_NODE_ID = "__background_probe__"
        const val HEALTH_CHECK_NODE_ID = "__health_check__"
        private const val TAG = "TrafficRepository"
        private const val SAVE_DELAY_MS = 30_000L
        internal const val SCREEN_OFF_SAVE_DELAY_MS = 120_000L

        internal fun saveDelayMs(screenOn: Boolean): Long =
            if (screenOn) SAVE_DELAY_MS else SCREEN_OFF_SAVE_DELAY_MS

        @Volatile
        private var instance: TrafficRepository? = null

        fun getInstance(context: Context): TrafficRepository {
            return instance ?: synchronized(this) {
                instance ?: TrafficRepository(context.applicationContext).also { instance = it }
            }
        }

        private fun getTodayKey(): String {
            val cal = Calendar.getInstance()
            return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.MONTH) + 1}-${cal.get(Calendar.DAY_OF_MONTH)}"
        }

        private fun getCurrentMonthKey(): String {
            val cal = Calendar.getInstance()
            return "${cal.get(Calendar.YEAR)}-${cal.get(Calendar.MONTH) + 1}"
        }
    }

    private val statsLock = Any()
    private val trafficMap = mutableMapOf<String, NodeTrafficStats>()
    private val allTimeTrafficMap = mutableMapOf<String, NodeTrafficStats>()
    private val allTimeAppTrafficMap = mutableMapOf<String, AppTrafficStats>()
    private val dailyRecords = mutableMapOf<String, DailyTrafficRecord>()
    private val pendingTrafficDeltas = mutableMapOf<String, NodeTrafficStats>()
    private val pendingAllTimeTrafficDeltas = mutableMapOf<String, NodeTrafficStats>()
    private val pendingAllTimeAppTrafficDeltas = mutableMapOf<String, AppTrafficStats>()
    private val pendingDailyDeltas = mutableMapOf<String, DailyTrafficRecord>()
    /** 全部周期走代理的累计量（从本版开始累计；旧快照无此数据时从 0 起）。 */
    private var allTimeProxyUploadBytes = 0L
    private var allTimeProxyDownloadBytes = 0L
    private var pendingAllTimeProxyUploadBytes = 0L
    private var pendingAllTimeProxyDownloadBytes = 0L
    private val snapshotStore = TrafficSnapshotFileStore(context.filesDir)
    private var lastKnownClearTimestamp = 0L
    private var lastKnownMonthKey = getCurrentMonthKey()
    private val saveScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val saveScheduler = MergedTrafficSaveScheduler(saveScope, delayMsProvider = { saveDelayMs(isScreenOn()) }) {
        persistCurrentSnapshot()
    }

    private fun isScreenOn(): Boolean {
        // 与 ScreenStateManager 同源：PowerManager.isInteractive；取不到时按亮屏处理（不断数）。
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isInteractive ?: true
    }

    init {
        lastKnownClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
        loadSnapshotLocked()
    }

    private fun loadSnapshotLocked() {
        val clearCutoff = VpnStateStore.getTrafficClearTimestamp()
        lastKnownClearTimestamp = maxOf(lastKnownClearTimestamp, clearCutoff)
        try {
            val currentMonthKey = getCurrentMonthKey()
            val resetLegacyMonthly = shouldResetLegacyMonthly(currentMonthKey)
            val snapshot = snapshotStore.load(clearCutoff) { stored ->
                val shouldResetMonthly = stored.monthKey?.takeIf { it.isNotBlank() }
                    ?.let { it != currentMonthKey }
                    ?: resetLegacyMonthly
                stored.copy(
                    traffic = if (shouldResetMonthly) emptyMap() else stored.traffic,
                    daily = removeExpiredDailyRecords(stored.daily),
                    monthKey = currentMonthKey
                )
            } ?: return
            if (snapshot.generation > clearCutoff) {
                VpnStateStore.setTrafficClearTimestamp(snapshot.generation)
            }
            lastKnownClearTimestamp = maxOf(lastKnownClearTimestamp, snapshot.generation)
            lastKnownMonthKey = snapshot.monthKey ?: currentMonthKey
            trafficMap.putAll(snapshot.traffic)
            allTimeTrafficMap.putAll(snapshot.allTimeTraffic.orEmpty())
            allTimeAppTrafficMap.putAll(snapshot.allTimeAppTraffic.orEmpty())
            allTimeProxyUploadBytes = snapshot.allTimeProxyUpload
            allTimeProxyDownloadBytes = snapshot.allTimeProxyDownload
            dailyRecords.putAll(snapshot.daily)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load traffic stats", e)
        }
    }

    private fun shouldResetLegacyMonthly(currentMonthKey: String): Boolean {
        val prefs = context.getSharedPreferences("traffic_prefs", Context.MODE_PRIVATE)
        val currentMonth = Calendar.getInstance().get(Calendar.MONTH)
        val lastMonthKey = prefs.getString("last_month_key", null)
        val legacyLastMonth = prefs.getInt("last_month", -1)
        val shouldReset = when {
            !lastMonthKey.isNullOrBlank() -> lastMonthKey != currentMonthKey
            legacyLastMonth >= 0 -> legacyLastMonth != currentMonth
            else -> false
        }
        prefs.edit {
            putString("last_month_key", currentMonthKey)
            putInt("last_month", currentMonth)
        }
        return shouldReset
    }

    /**
     * 自然月清除（刘 2026-12-10 决定）：每日记录只保留当月，每月 1 号
     * 删除上个月及更早的记录。触发点不变，仍是快照加载时
     *（loadSnapshotLocked）和落盘合并后（persistCurrentSnapshot）；
     * 内存里的记录在月边界后的第一个保存周期（亮屏 30 秒/灭屏 120 秒）
     * 内即清；磁盘文件在下次 load() 时由 transform != snapshot 的
     * 写回一并清理（下次启动即缩库）。当月记录、总计（all-time 累计表）、
     * 月统计归零逻辑（monthKey 门控）都不动；本月汇总只读当月记录，
     * 保留期覆盖整个本月，无影响。
     */
    private fun removeExpiredDailyRecords(
        records: Map<String, DailyTrafficRecord>
    ): Map<String, DailyTrafficRecord> {
        val currentMonthKey = getCurrentMonthKey()
        return records.filterKeys { dateKey -> isTrafficDateInMonth(dateKey, currentMonthKey) }
    }

    fun saveStats() {
        saveScheduler.flush()
    }

    /**
     * 节点 ID 迁移（item 2/6）：把 monthly / all-time / 按日记录里旧 ID 的 key 一次性
     * 改写成新指纹 ID，同一端点在多个配置里出现时流量相加合并，然后全量落盘，
     * 旧 ID 不再写回。先 flush() 把待落盘增量排空，再改写，避免落盘时把旧 ID
     * 又合并回文件；落盘失败返回 false，内存不动，调用方下次启动重试。
     * 残留竞态：:bg 进程若在迁移前已加载旧快照，其旧 ID 增量可能在迁移后又
     * 合并回文件（仅流量统计可见的孤儿条目，月结后消失）。
     */
    fun migrateNodeIds(idMapping: Map<String, String>): Boolean {
        if (idMapping.isEmpty()) return true
        saveScheduler.flush()
        val snapshot = synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            TrafficPersistenceSnapshot(
                generation = lastKnownClearTimestamp,
                traffic = remapNodeTrafficStats(trafficMap, idMapping)
                    .mapValues { (_, stats) -> stats.snapshot() },
                daily = remapDailyTrafficRecords(dailyRecords, idMapping)
                    .mapValues { (_, record) -> record.snapshot() },
                monthKey = getCurrentMonthKey(),
                allTimeTraffic = remapNodeTrafficStats(allTimeTrafficMap, idMapping)
                    .mapValues { (_, stats) -> stats.snapshot() },
                allTimeAppTraffic = allTimeAppTrafficMap.mapValues { (_, stats) -> stats.snapshot() },
                allTimeProxyUpload = allTimeProxyUploadBytes,
                allTimeProxyDownload = allTimeProxyDownloadBytes
            )
        }
        if (!snapshotStore.save(snapshot, VpnStateStore.getTrafficClearTimestamp())) return false
        synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            remapTrafficMapsLocked(idMapping)
        }
        return true
    }

    private fun remapTrafficMapsLocked(idMapping: Map<String, String>) {
        val remappedMonthly = remapNodeTrafficStats(trafficMap, idMapping)
        val remappedAllTime = remapNodeTrafficStats(allTimeTrafficMap, idMapping)
        val remappedDaily = remapDailyTrafficRecords(dailyRecords, idMapping)
        val remappedPendingMonthly = remapNodeTrafficStats(pendingTrafficDeltas, idMapping)
        val remappedPendingAllTime = remapNodeTrafficStats(pendingAllTimeTrafficDeltas, idMapping)
        val remappedPendingDaily = remapDailyTrafficRecords(pendingDailyDeltas, idMapping)
        trafficMap.clear()
        trafficMap.putAll(remappedMonthly)
        allTimeTrafficMap.clear()
        allTimeTrafficMap.putAll(remappedAllTime)
        dailyRecords.clear()
        dailyRecords.putAll(remappedDaily)
        // 待落盘增量只含快照之后的新流量，改写后保留，由下次正常落盘写回；
        // 快照之前的内容已在上面落盘的全量快照里，不会重复计。
        pendingTrafficDeltas.clear()
        pendingTrafficDeltas.putAll(remappedPendingMonthly)
        pendingAllTimeTrafficDeltas.clear()
        pendingAllTimeTrafficDeltas.putAll(remappedPendingAllTime)
        pendingDailyDeltas.clear()
        pendingDailyDeltas.putAll(remappedPendingDaily)
    }

    @Suppress("LongMethod")
    private fun persistCurrentSnapshot(): Boolean {
        val currentClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
        val deltas = synchronized(statsLock) {
            checkCrossProcessClearLocked(currentClearTimestamp)
            checkMonthChangedLocked(getCurrentMonthKey())
            if (pendingTrafficDeltas.isEmpty() && pendingAllTimeTrafficDeltas.isEmpty() &&
                pendingAllTimeAppTrafficDeltas.isEmpty() &&
                pendingAllTimeProxyUploadBytes == 0L &&
                pendingAllTimeProxyDownloadBytes == 0L &&
                pendingDailyDeltas.isEmpty()
            ) {
                return true
            }
            TrafficPersistenceSnapshot(
                generation = lastKnownClearTimestamp,
                traffic = pendingTrafficDeltas.mapValues { it.value.snapshot() },
                daily = pendingDailyDeltas.mapValues { it.value.snapshot() },
                monthKey = getCurrentMonthKey(),
                allTimeTraffic = pendingAllTimeTrafficDeltas.mapValues { it.value.snapshot() },
                allTimeAppTraffic = pendingAllTimeAppTrafficDeltas.mapValues { it.value.snapshot() },
                allTimeProxyUpload = pendingAllTimeProxyUploadBytes,
                allTimeProxyDownload = pendingAllTimeProxyDownloadBytes
            ).also {
                pendingTrafficDeltas.clear()
                pendingAllTimeTrafficDeltas.clear()
                pendingAllTimeAppTrafficDeltas.clear()
                pendingAllTimeProxyUploadBytes = 0L
                pendingAllTimeProxyDownloadBytes = 0L
                pendingDailyDeltas.clear()
            }
        }

        val merged = try {
            snapshotStore.mergeDeltas(
                deltas = deltas,
                clearCutoffGeneration = VpnStateStore.getTrafficClearTimestamp()
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save traffic stats", e)
            null
        }
        if (merged == null) {
            val latestClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
            synchronized(statsLock) {
                if (deltas.generation >= latestClearTimestamp) {
                    restorePendingDeltasLocked(deltas)
                } else {
                    checkCrossProcessClearLocked(latestClearTimestamp)
                }
            }
            return deltas.generation < latestClearTimestamp
        }

        synchronized(statsLock) {
            if (lastKnownClearTimestamp != deltas.generation ||
                VpnStateStore.getTrafficClearTimestamp() > deltas.generation
            ) {
                return@synchronized
            }
            trafficMap.clear()
            trafficMap.putAll(merged.traffic.mapValues { (_, stats) -> stats.snapshot() })
            pendingTrafficDeltas.forEach { (nodeId, delta) ->
                applyNodeTrafficDelta(trafficMap, nodeId, delta)
            }
            allTimeTrafficMap.clear()
            allTimeTrafficMap.putAll(
                merged.allTimeTraffic.orEmpty().mapValues { (_, stats) -> stats.snapshot() }
            )
            pendingAllTimeTrafficDeltas.forEach { (nodeId, delta) ->
                applyNodeTrafficDelta(allTimeTrafficMap, nodeId, delta)
            }
            allTimeAppTrafficMap.clear()
            allTimeAppTrafficMap.putAll(
                merged.allTimeAppTraffic.orEmpty().mapValues { (_, stats) -> stats.snapshot() }
            )
            pendingAllTimeAppTrafficDeltas.forEach { (packageName, delta) ->
                applyAppTrafficDelta(allTimeAppTrafficMap, packageName, delta)
            }
            allTimeProxyUploadBytes =
                addTrafficValue(merged.allTimeProxyUpload, pendingAllTimeProxyUploadBytes)
            allTimeProxyDownloadBytes =
                addTrafficValue(merged.allTimeProxyDownload, pendingAllTimeProxyDownloadBytes)
            dailyRecords.clear()
            dailyRecords.putAll(
                removeExpiredDailyRecords(merged.daily).mapValues { (_, record) -> record.snapshot() }
            )
            pendingDailyDeltas.forEach { (dateKey, record) ->
                record.nodeStats.forEach { (nodeId, delta) ->
                    applyDailyTrafficDelta(dailyRecords, dateKey, nodeId, delta)
                }
                record.appStats.forEach { (packageName, delta) ->
                    applyDailyAppTrafficDelta(dailyRecords, dateKey, packageName, delta)
                }
                val target = dailyRecords.getOrPut(dateKey) { DailyTrafficRecord(dateKey) }
                target.proxyUploadBytes =
                    addTrafficValue(target.proxyUploadBytes, record.proxyUploadBytes)
                target.proxyDownloadBytes =
                    addTrafficValue(target.proxyDownloadBytes, record.proxyDownloadBytes)
            }
            lastKnownMonthKey = merged.monthKey ?: getCurrentMonthKey()
        }
        return true
    }

    fun addTraffic(nodeId: String, uploadDiff: Long, downloadDiff: Long, nodeName: String? = null) {
        if (uploadDiff <= 0 && downloadDiff <= 0) return
        val currentClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
        val upload = uploadDiff.coerceAtLeast(0L)
        val download = downloadDiff.coerceAtLeast(0L)
        val now = System.currentTimeMillis()

        synchronized(statsLock) {
            checkCrossProcessClearLocked(currentClearTimestamp)
            checkMonthChangedLocked(getCurrentMonthKey())

            val todayKey = getTodayKey()
            val delta = NodeTrafficStats(nodeId, upload, download, now, nodeName)
            applyNodeTrafficDelta(trafficMap, nodeId, delta)
            applyNodeTrafficDelta(allTimeTrafficMap, nodeId, delta)
            applyDailyTrafficDelta(dailyRecords, todayKey, nodeId, delta)
            applyNodeTrafficDelta(pendingTrafficDeltas, nodeId, delta)
            applyNodeTrafficDelta(pendingAllTimeTrafficDeltas, nodeId, delta)
            applyDailyTrafficDelta(pendingDailyDeltas, todayKey, nodeId, delta)
        }
        saveScheduler.requestSave()
    }

    private fun applyNodeTrafficDelta(
        target: MutableMap<String, NodeTrafficStats>,
        nodeId: String,
        delta: NodeTrafficStats
    ) {
        val stats = target.getOrPut(nodeId) { NodeTrafficStats(nodeId) }
        stats.upload = addTrafficValue(stats.upload, delta.upload)
        stats.download = addTrafficValue(stats.download, delta.download)
        stats.lastUpdated = maxOf(stats.lastUpdated, delta.lastUpdated)
        if (!delta.nodeName.isNullOrBlank()) stats.nodeName = delta.nodeName
    }

    private fun applyDailyTrafficDelta(
        target: MutableMap<String, DailyTrafficRecord>,
        dateKey: String,
        nodeId: String,
        delta: NodeTrafficStats
    ) {
        val record = target.getOrPut(dateKey) { DailyTrafficRecord(dateKey) }
        applyNodeTrafficDelta(record.nodeStats, nodeId, delta)
    }

    /**
     * 记一笔分应用流量（和 addTraffic 同一批连接事件里来，同一笔 30 秒延迟落盘）。
     * route 为 UNKNOWN（dns-out、block 等无法判定）或包名拿不到时，不硬摊到
     * 某个应用头上，统一记到 UNATTRIBUTED_APP_ID，界面上单独列一行“未归属”。
     * 后台测速/健康检查的流量不走连接事件（SingBoxCore 单独记到专用节点 id），
     * 所以不会混进应用分流里。
     */
    fun addAppTraffic(
        packageName: String?,
        uploadDiff: Long,
        downloadDiff: Long,
        route: AppTrafficRoute,
        appName: String? = null
    ) {
        if (uploadDiff <= 0 && downloadDiff <= 0) return
        val currentClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
        val upload = uploadDiff.coerceAtLeast(0L)
        val download = downloadDiff.coerceAtLeast(0L)
        val now = System.currentTimeMillis()
        val key = if (route == AppTrafficRoute.UNKNOWN ||
            packageName.isNullOrBlank()
        ) {
            UNATTRIBUTED_APP_ID
        } else {
            packageName
        }
        val delta = AppTrafficStats(
            packageName = key,
            proxyUpload = if (route == AppTrafficRoute.PROXY) upload else 0L,
            proxyDownload = if (route == AppTrafficRoute.PROXY) download else 0L,
            directUpload = if (route == AppTrafficRoute.DIRECT) upload else 0L,
            directDownload = if (route == AppTrafficRoute.DIRECT) download else 0L,
            otherUpload = if (route == AppTrafficRoute.UNKNOWN) upload else 0L,
            otherDownload = if (route == AppTrafficRoute.UNKNOWN) download else 0L,
            lastUpdated = now,
            appName = if (key == UNATTRIBUTED_APP_ID) null else appName
        )

        synchronized(statsLock) {
            checkCrossProcessClearLocked(currentClearTimestamp)
            checkMonthChangedLocked(getCurrentMonthKey())

            val todayKey = getTodayKey()
            applyAppTrafficDelta(allTimeAppTrafficMap, key, delta)
            applyDailyAppTrafficDelta(dailyRecords, todayKey, key, delta)
            applyAppTrafficDelta(pendingAllTimeAppTrafficDeltas, key, delta)
            applyDailyAppTrafficDelta(pendingDailyDeltas, todayKey, key, delta)
        }
        saveScheduler.requestSave()
    }

    private fun applyAppTrafficDelta(
        target: MutableMap<String, AppTrafficStats>,
        packageName: String,
        delta: AppTrafficStats
    ) {
        val stats = target.getOrPut(packageName) { AppTrafficStats(packageName) }
        stats.proxyUpload = addTrafficValue(stats.proxyUpload, delta.proxyUpload)
        stats.proxyDownload = addTrafficValue(stats.proxyDownload, delta.proxyDownload)
        stats.directUpload = addTrafficValue(stats.directUpload, delta.directUpload)
        stats.directDownload = addTrafficValue(stats.directDownload, delta.directDownload)
        stats.otherUpload = addTrafficValue(stats.otherUpload, delta.otherUpload)
        stats.otherDownload = addTrafficValue(stats.otherDownload, delta.otherDownload)
        stats.lastUpdated = maxOf(stats.lastUpdated, delta.lastUpdated)
        if (!delta.appName.isNullOrBlank()) stats.appName = delta.appName
    }

    private fun applyDailyAppTrafficDelta(
        target: MutableMap<String, DailyTrafficRecord>,
        dateKey: String,
        packageName: String,
        delta: AppTrafficStats
    ) {
        val record = target.getOrPut(dateKey) { DailyTrafficRecord(dateKey) }
        applyAppTrafficDelta(record.appStats, packageName, delta)
    }

    private fun restorePendingDeltasLocked(deltas: TrafficPersistenceSnapshot) {
        deltas.traffic.forEach { (nodeId, delta) ->
            applyNodeTrafficDelta(pendingTrafficDeltas, nodeId, delta)
        }
        deltas.allTimeTraffic.orEmpty().forEach { (nodeId, delta) ->
            applyNodeTrafficDelta(pendingAllTimeTrafficDeltas, nodeId, delta)
        }
        deltas.allTimeAppTraffic.orEmpty().forEach { (packageName, delta) ->
            applyAppTrafficDelta(pendingAllTimeAppTrafficDeltas, packageName, delta)
        }
        pendingAllTimeProxyUploadBytes =
            addTrafficValue(pendingAllTimeProxyUploadBytes, deltas.allTimeProxyUpload)
        pendingAllTimeProxyDownloadBytes =
            addTrafficValue(pendingAllTimeProxyDownloadBytes, deltas.allTimeProxyDownload)
        deltas.daily.forEach { (dateKey, record) ->
            record.nodeStats.forEach { (nodeId, delta) ->
                applyDailyTrafficDelta(pendingDailyDeltas, dateKey, nodeId, delta)
            }
            record.appStats.forEach { (packageName, delta) ->
                applyDailyAppTrafficDelta(pendingDailyDeltas, dateKey, packageName, delta)
            }
            val target = pendingDailyDeltas.getOrPut(dateKey) { DailyTrafficRecord(dateKey) }
            target.proxyUploadBytes =
                addTrafficValue(target.proxyUploadBytes, record.proxyUploadBytes)
            target.proxyDownloadBytes =
                addTrafficValue(target.proxyDownloadBytes, record.proxyDownloadBytes)
        }
    }

    /**
     * 按连接的最终出站记一笔代理流量（和 addTraffic / addAppTraffic 同一批连接
     * 事件里来，每笔只调一次，不按 targets 重复记；同一笔 30 秒延迟落盘）。
     * 只有 PROXY 累加到当日记录和全部累计；DIRECT / UNKNOWN 不进代理数
     * （直连 = 总计 − 代理 − 未判定，界面上不单独存直连数）。
     * 全部周期的代理数从装上本版后开始累计——旧快照里没有按出站分流的记录。
     */
    fun addRouteTraffic(route: AppTrafficRoute, uploadDiff: Long, downloadDiff: Long) {
        if (route != AppTrafficRoute.PROXY) return
        if (uploadDiff <= 0 && downloadDiff <= 0) return
        val currentClearTimestamp = VpnStateStore.getTrafficClearTimestamp()
        val upload = uploadDiff.coerceAtLeast(0L)
        val download = downloadDiff.coerceAtLeast(0L)

        synchronized(statsLock) {
            checkCrossProcessClearLocked(currentClearTimestamp)
            checkMonthChangedLocked(getCurrentMonthKey())

            val todayKey = getTodayKey()
            val record = dailyRecords.getOrPut(todayKey) { DailyTrafficRecord(todayKey) }
            record.proxyUploadBytes = addTrafficValue(record.proxyUploadBytes, upload)
            record.proxyDownloadBytes = addTrafficValue(record.proxyDownloadBytes, download)
            val pending = pendingDailyDeltas.getOrPut(todayKey) { DailyTrafficRecord(todayKey) }
            pending.proxyUploadBytes = addTrafficValue(pending.proxyUploadBytes, upload)
            pending.proxyDownloadBytes = addTrafficValue(pending.proxyDownloadBytes, download)
            allTimeProxyUploadBytes = addTrafficValue(allTimeProxyUploadBytes, upload)
            allTimeProxyDownloadBytes = addTrafficValue(allTimeProxyDownloadBytes, download)
            pendingAllTimeProxyUploadBytes =
                addTrafficValue(pendingAllTimeProxyUploadBytes, upload)
            pendingAllTimeProxyDownloadBytes =
                addTrafficValue(pendingAllTimeProxyDownloadBytes, download)
        }
        saveScheduler.requestSave()
    }

    private fun addTrafficValue(current: Long, delta: Long): Long {
        val safeCurrent = current.coerceAtLeast(0L)
        val safeDelta = delta.coerceAtLeast(0L)
        return if (Long.MAX_VALUE - safeCurrent < safeDelta) Long.MAX_VALUE else safeCurrent + safeDelta
    }

    private fun checkCrossProcessClearLocked(currentClearTs: Long) {
        if (currentClearTs > lastKnownClearTimestamp) {
            Log.i(TAG, "Cross-process clear detected, clearing local data")
            trafficMap.clear()
            allTimeTrafficMap.clear()
            allTimeAppTrafficMap.clear()
            allTimeProxyUploadBytes = 0L
            allTimeProxyDownloadBytes = 0L
            dailyRecords.clear()
            pendingTrafficDeltas.clear()
            pendingAllTimeTrafficDeltas.clear()
            pendingAllTimeAppTrafficDeltas.clear()
            pendingAllTimeProxyUploadBytes = 0L
            pendingAllTimeProxyDownloadBytes = 0L
            pendingDailyDeltas.clear()
            lastKnownClearTimestamp = currentClearTs
        }
    }

    private fun checkMonthChangedLocked(currentMonthKey: String) {
        if (currentMonthKey == lastKnownMonthKey) return
        Log.i(TAG, "Month changed ($lastKnownMonthKey -> $currentMonthKey), resetting monthly traffic")
        trafficMap.clear()
        pendingTrafficDeltas.clear()
        lastKnownMonthKey = currentMonthKey
    }

    fun getStats(nodeId: String): NodeTrafficStats? {
        return synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            trafficMap[nodeId]?.snapshot()
        }
    }

    fun getMonthlyTotal(nodeId: String): Long {
        return synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            val stats = trafficMap[nodeId] ?: return@synchronized 0L
            stats.upload + stats.download
        }
    }

    fun getTrafficSummary(period: TrafficPeriod): TrafficSummary {
        return synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            when (period) {
                TrafficPeriod.TODAY -> getTodayTrafficLocked()
                TrafficPeriod.THIS_WEEK -> getWeekTrafficLocked()
                TrafficPeriod.THIS_MONTH -> getMonthTrafficLocked()
                TrafficPeriod.ALL_TIME -> getAllTimeTrafficLocked()
            }
        }
    }

    private fun getTodayTrafficLocked(): TrafficSummary {
        val todayKey = getTodayKey()
        val record = dailyRecords[todayKey]

        if (record == null) {
            return TrafficSummary(0, 0, emptyList(), TrafficPeriod.TODAY)
        }

        var totalUp = 0L
        var totalDown = 0L
        record.nodeStats.values.forEach {
            totalUp += it.upload
            totalDown += it.download
        }

        val nodeList = record.nodeStats.values.map { it.snapshot() }.sortedByDescending { it.upload + it.download }
        return TrafficSummary(
            totalUp, totalDown, nodeList, TrafficPeriod.TODAY,
            proxyUpload = record.proxyUploadBytes,
            proxyDownload = record.proxyDownloadBytes
        )
    }

    @Suppress("NestedBlockDepth", "CognitiveComplexMethod")
    private fun getWeekTrafficLocked(): TrafficSummary {
        val localCalendar = Calendar.getInstance()
        val weekStart = trafficWeekStartMillis(
            nowMillis = System.currentTimeMillis(),
            timeZone = localCalendar.timeZone,
            firstDayOfWeek = localCalendar.firstDayOfWeek
        )

        val aggregated = mutableMapOf<String, NodeTrafficStats>()

        dailyRecords.values.forEach { record ->
            try {
                val parts = record.dateKey.split("-")
                if (parts.size == 3) {
                    if (isTrafficDateOnOrAfterWeekStart(record.dateKey, weekStart, localCalendar.timeZone)) {
                        record.nodeStats.forEach { (nodeId, stats) ->
                            val existing = aggregated.getOrPut(nodeId) { NodeTrafficStats(nodeId) }
                            existing.upload += stats.upload
                            existing.download += stats.download
                            if (stats.lastUpdated > existing.lastUpdated) {
                                existing.lastUpdated = stats.lastUpdated
                            }
                            if (existing.nodeName.isNullOrBlank() && !stats.nodeName.isNullOrBlank()) {
                                existing.nodeName = stats.nodeName
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ignoring invalid daily traffic key: ${record.dateKey}", e)
            }
        }

        var totalUp = 0L
        var totalDown = 0L
        var proxyUp = 0L
        var proxyDown = 0L
        aggregated.values.forEach {
            totalUp += it.upload
            totalDown += it.download
        }
        dailyRecords.values.forEach { record ->
            if (isTrafficDateOnOrAfterWeekStart(record.dateKey, weekStart, localCalendar.timeZone)) {
                proxyUp = addTrafficValue(proxyUp, record.proxyUploadBytes)
                proxyDown = addTrafficValue(proxyDown, record.proxyDownloadBytes)
            }
        }

        val nodeList = aggregated.values.toList().sortedByDescending { it.upload + it.download }
        return TrafficSummary(
            totalUp, totalDown, nodeList, TrafficPeriod.THIS_WEEK,
            proxyUpload = proxyUp,
            proxyDownload = proxyDown
        )
    }

    private fun getMonthTrafficLocked(): TrafficSummary {
        // 本月各节点、总计都从按日记录汇总（和本周口径一致），不再读 trafficMap：
        // trafficMap 是月度汇总 map，只在 merge/load 的 monthKey 门控下维护，
        // 旧快照交接时可能被门控丢掉（本月页只剩装新版后 20 分钟的 2.3 MB，
        // 12 月 1–4 日的历史没了），而按日记录没有 monthKey 门控、只保留当月
        //（每月 1 号清除上月及更早记录），覆盖整个本月，是更可靠的本月来源。只改本月的读路径，:bg 的记录
        // 路径（addTraffic / mergeDeltas）不动；汇总口径与原来一致：同一批
        // 连接事件同时写进 trafficMap 与按日记录，所以 daily 求和等于
        // trafficMap 完好时的数。修完后本月页总计会变成真正的 12 月总量
        // （GB 级，这是对的，不是 bug）。
        val monthKey = getCurrentMonthKey()
        val aggregated = mutableMapOf<String, NodeTrafficStats>()
        dailyRecords.values.forEach { record ->
            val parts = record.dateKey.split("-")
            if (parts.size == 3 && "${parts[0]}-${parts[1].toIntOrNull()}" == monthKey) {
                record.nodeStats.forEach { (nodeId, stats) ->
                    val existing = aggregated.getOrPut(nodeId) { NodeTrafficStats(nodeId) }
                    existing.upload += stats.upload
                    existing.download += stats.download
                    if (stats.lastUpdated > existing.lastUpdated) {
                        existing.lastUpdated = stats.lastUpdated
                    }
                    if (existing.nodeName.isNullOrBlank() && !stats.nodeName.isNullOrBlank()) {
                        existing.nodeName = stats.nodeName
                    }
                }
            }
        }

        var totalUp = 0L
        var totalDown = 0L
        var proxyUp = 0L
        var proxyDown = 0L
        aggregated.values.forEach {
            totalUp += it.upload
            totalDown += it.download
        }
        dailyRecords.values.forEach { record ->
            val parts = record.dateKey.split("-")
            if (parts.size == 3 && "${parts[0]}-${parts[1].toIntOrNull()}" == monthKey) {
                proxyUp = addTrafficValue(proxyUp, record.proxyUploadBytes)
                proxyDown = addTrafficValue(proxyDown, record.proxyDownloadBytes)
            }
        }

        val nodeList = aggregated.values.map { it.snapshot() }.sortedByDescending { it.upload + it.download }
        return TrafficSummary(
            totalUp, totalDown, nodeList, TrafficPeriod.THIS_MONTH,
            proxyUpload = proxyUp,
            proxyDownload = proxyDown
        )
    }

    private fun getAllTimeTrafficLocked(): TrafficSummary {
        var totalUp = 0L
        var totalDown = 0L
        allTimeTrafficMap.values.forEach {
            totalUp = addTrafficValue(totalUp, it.upload)
            totalDown = addTrafficValue(totalDown, it.download)
        }

        val nodeList = allTimeTrafficMap.values.map { it.snapshot() }
            .sortedByDescending { it.upload + it.download }
        return TrafficSummary(
            totalUp, totalDown, nodeList, TrafficPeriod.ALL_TIME,
            proxyUpload = allTimeProxyUploadBytes,
            proxyDownload = allTimeProxyDownloadBytes
        )
    }

    /**
     * 指定周期的分应用直连 / 代理汇总。TODAY / WEEK / MONTH 从按日记录里按
     * 日期聚合（按日记录只保留当月；本周跨月时上月那几天不计入）；ALL_TIME 读累计表。
     */
    fun getAppTrafficSummary(period: TrafficPeriod): AppTrafficSummary {
        return synchronized(statsLock) {
            checkCrossProcessClearLocked(VpnStateStore.getTrafficClearTimestamp())
            checkMonthChangedLocked(getCurrentMonthKey())
            when (period) {
                TrafficPeriod.TODAY -> getAppTrafficForDays(setOf(getTodayKey()), period)
                TrafficPeriod.THIS_WEEK -> {
                    val localCalendar = Calendar.getInstance()
                    val weekStart = trafficWeekStartMillis(
                        nowMillis = System.currentTimeMillis(),
                        timeZone = localCalendar.timeZone,
                        firstDayOfWeek = localCalendar.firstDayOfWeek
                    )
                    val keys = dailyRecords.keys.filter { dateKey ->
                        isTrafficDateOnOrAfterWeekStart(dateKey, weekStart, localCalendar.timeZone)
                    }.toSet()
                    getAppTrafficForDays(keys, period)
                }
                TrafficPeriod.THIS_MONTH -> {
                    val monthKey = getCurrentMonthKey()
                    val keys = dailyRecords.keys.filter { dateKey ->
                        val parts = dateKey.split("-")
                        parts.size == 3 &&
                            "${parts[0]}-${parts[1].toIntOrNull()}" == monthKey
                    }.toSet()
                    getAppTrafficForDays(keys, period)
                }
                TrafficPeriod.ALL_TIME -> buildAppTrafficSummary(
                    allTimeAppTrafficMap.values.toList(),
                    period
                )
            }
        }
    }

    private fun getAppTrafficForDays(
        dateKeys: Set<String>,
        period: TrafficPeriod
    ): AppTrafficSummary {
        val aggregated = mutableMapOf<String, AppTrafficStats>()
        dateKeys.forEach { dateKey ->
            dailyRecords[dateKey]?.appStats?.forEach { (packageName, stats) ->
                val target = aggregated.getOrPut(packageName) {
                    AppTrafficStats(packageName)
                }
                target.proxyUpload = addTrafficValue(target.proxyUpload, stats.proxyUpload)
                target.proxyDownload = addTrafficValue(target.proxyDownload, stats.proxyDownload)
                target.directUpload = addTrafficValue(target.directUpload, stats.directUpload)
                target.directDownload = addTrafficValue(target.directDownload, stats.directDownload)
                target.otherUpload = addTrafficValue(target.otherUpload, stats.otherUpload)
                target.otherDownload = addTrafficValue(target.otherDownload, stats.otherDownload)
                target.lastUpdated = maxOf(target.lastUpdated, stats.lastUpdated)
                if (!stats.appName.isNullOrBlank()) target.appName = stats.appName
            }
        }
        return buildAppTrafficSummary(aggregated.values.toList(), period)
    }

    private fun buildAppTrafficSummary(
        apps: List<AppTrafficStats>,
        period: TrafficPeriod
    ): AppTrafficSummary {
        val sorted = apps.filter { it.total > 0 }
            .map { it.snapshot() }
            .sortedByDescending { it.total }
        return AppTrafficSummary(
            totalProxyUpload = sorted.sumOf { it.proxyUpload },
            totalProxyDownload = sorted.sumOf { it.proxyDownload },
            totalDirectUpload = sorted.sumOf { it.directUpload },
            totalDirectDownload = sorted.sumOf { it.directDownload },
            apps = sorted,
            period = period
        )
    }

    fun getTopNodes(period: TrafficPeriod, limit: Int = 10): List<NodeTrafficStats> {
        return getTopNodes(getTrafficSummary(period), limit)
    }

    fun getTopNodes(summary: TrafficSummary, limit: Int = 10): List<NodeTrafficStats> {
        return mergeByNodeName(summary.nodeStats)
            .filter { it.upload + it.download > 0 }
            .sortedByDescending { it.upload + it.download }
            .take(limit)
    }

    private fun mergeByNodeName(stats: List<NodeTrafficStats>): List<NodeTrafficStats> {
        val byName = mutableMapOf<String, NodeTrafficStats>()
        stats.filter { it.isValid() }.forEach { stat ->
            val key = stat.nodeName ?: stat.nodeId ?: return@forEach
            val existing = byName[key]
            if (existing == null) {
                byName[key] = NodeTrafficStats(
                    stat.nodeId, stat.upload, stat.download, stat.lastUpdated, stat.nodeName
                )
            } else {
                existing.upload += stat.upload
                existing.download += stat.download
                if (stat.lastUpdated > existing.lastUpdated) {
                    existing.lastUpdated = stat.lastUpdated
                }
            }
        }
        return byName.values.toList()
    }

    fun getNodeTrafficPercentages(period: TrafficPeriod): List<Pair<NodeTrafficStats, Float>> {
        return getNodeTrafficPercentages(getTrafficSummary(period))
    }

    fun getNodeTrafficPercentages(summary: TrafficSummary): List<Pair<NodeTrafficStats, Float>> {
        val total = summary.totalUpload + summary.totalDownload
        if (total == 0L) return emptyList()

        return mergeByNodeName(summary.nodeStats)
            .filter { it.upload + it.download > 0 }
            .sortedByDescending { it.upload + it.download }
            .map { stats ->
                val nodeTotal = stats.upload + stats.download
                val percentage = (nodeTotal.toFloat() / total.toFloat()) * 100f
                Pair(stats, percentage)
            }
    }

    fun reloadFromDisk() {
        if (!saveScheduler.flush()) {
            Log.e(TAG, "Reload skipped because pending traffic could not be persisted")
            return
        }
        saveScheduler.cancel()
        synchronized(statsLock) {
            trafficMap.clear()
            allTimeTrafficMap.clear()
            allTimeAppTrafficMap.clear()
            allTimeProxyUploadBytes = 0L
            allTimeProxyDownloadBytes = 0L
            dailyRecords.clear()
            pendingTrafficDeltas.clear()
            pendingAllTimeTrafficDeltas.clear()
            pendingAllTimeAppTrafficDeltas.clear()
            pendingAllTimeProxyUploadBytes = 0L
            pendingAllTimeProxyDownloadBytes = 0L
            pendingDailyDeltas.clear()
            loadSnapshotLocked()
            Log.i(TAG, "Reloaded traffic stats from disk: ${trafficMap.size} nodes")
        }
    }

    fun clearAllStats() {
        saveScheduler.cancel()
        var clearFailure: Exception? = null
        val clearGeneration = synchronized(statsLock) {
            val minimumGeneration = maxOf(
                System.currentTimeMillis(),
                nextTrafficGenerationAfter(lastKnownClearTimestamp)
            )
            var publishedGeneration = minimumGeneration
            val appliedGeneration = try {
                snapshotStore.clear(minimumGeneration, getCurrentMonthKey()) { generation ->
                    publishedGeneration = generation
                    VpnStateStore.setTrafficClearTimestamp(generation)
                }
            } catch (e: Exception) {
                clearFailure = e
                VpnStateStore.setTrafficClearTimestamp(publishedGeneration)
                publishedGeneration
            }
            trafficMap.clear()
            allTimeTrafficMap.clear()
            allTimeAppTrafficMap.clear()
            allTimeProxyUploadBytes = 0L
            allTimeProxyDownloadBytes = 0L
            dailyRecords.clear()
            pendingTrafficDeltas.clear()
            pendingAllTimeTrafficDeltas.clear()
            pendingAllTimeAppTrafficDeltas.clear()
            pendingAllTimeProxyUploadBytes = 0L
            pendingAllTimeProxyDownloadBytes = 0L
            pendingDailyDeltas.clear()
            lastKnownClearTimestamp = appliedGeneration
            lastKnownMonthKey = getCurrentMonthKey()
            appliedGeneration
        }
        clearFailure?.let { error ->
            Log.e(TAG, "Failed to persist cleared traffic snapshot", error)
            runCatching {
                snapshotStore.save(
                    snapshot = TrafficPersistenceSnapshot(
                        generation = clearGeneration,
                        traffic = emptyMap(),
                        daily = emptyMap(),
                        monthKey = getCurrentMonthKey(),
                        allTimeTraffic = emptyMap(),
                        allTimeAppTraffic = emptyMap()
                    ),
                    clearCutoffGeneration = clearGeneration
                )
            }.onFailure { retryError ->
                Log.e(TAG, "Failed to retry cleared traffic snapshot", retryError)
            }
        }
        Log.i(TAG, "All traffic stats cleared, generation=$clearGeneration")
    }

    private fun NodeTrafficStats.snapshot(): NodeTrafficStats {
        return NodeTrafficStats(
            nodeId = nodeId,
            upload = upload,
            download = download,
            lastUpdated = lastUpdated,
            nodeName = nodeName
        )
    }

    private fun AppTrafficStats.snapshot(): AppTrafficStats {
        return AppTrafficStats(
            packageName = packageName,
            proxyUpload = proxyUpload,
            proxyDownload = proxyDownload,
            directUpload = directUpload,
            directDownload = directDownload,
            otherUpload = otherUpload,
            otherDownload = otherDownload,
            lastUpdated = lastUpdated,
            appName = appName
        )
    }

    private fun DailyTrafficRecord.snapshot(): DailyTrafficRecord {
        val copy = DailyTrafficRecord(dateKey)
        copy.proxyUploadBytes = proxyUploadBytes
        copy.proxyDownloadBytes = proxyDownloadBytes
        copy.nodeStats.putAll(nodeStats.mapValues { it.value.snapshot() })
        copy.appStats.putAll(appStats.mapValues { it.value.snapshot() })
        return copy
    }
}
