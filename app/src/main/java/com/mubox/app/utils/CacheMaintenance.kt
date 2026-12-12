package com.mubox.app.utils

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/**
 * 缓存上限与孤儿清理（刘 2026-12-12：后台一晚上存储涨到 99MB，要求缓存上限优化）。
 *
 * 只删可重建的东西：超限的 cache.db、已死进程的 libbox_<pid> 目录、
 * 设置里已不存在的规则集缓存文件、过期的测速临时残留。
 * 所有删除失败只记日志，不阻塞启动；调用方负责在 IO 线程执行。
 */
internal object CacheMaintenance {

    private const val TAG = "CacheMaintenance"

    /** cache.db 上限：超过就在下次 VPN 启动前删掉重建（运行中绝不删）。 */
    internal const val CACHE_DB_MAX_BYTES = 16L * 1024 * 1024

    /** cacheDir/singbox_temp 里非测速命名的残留，超过这个年龄才删。 */
    internal const val TEMP_RESIDUE_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    internal fun shouldDeleteCacheDb(sizeBytes: Long, maxBytes: Long = CACHE_DB_MAX_BYTES): Boolean =
        sizeBytes > maxBytes

    /**
     * VPN 启动前调用（核心尚未启动）：cache.db 超上限才删，未超限保留。
     * 返回是否真的删掉了。
     */
    internal fun trimCacheDbIfOversized(filesDir: File): Boolean {
        return try {
            val cacheDb = File(File(filesDir, "singbox_data"), "cache.db")
            if (!cacheDb.isFile) return false
            val size = cacheDb.length()
            if (!shouldDeleteCacheDb(size)) return false
            val deleted = cacheDb.delete()
            Log.i(TAG, "cache.db oversized (${size / 1024 / 1024}MB > ${CACHE_DB_MAX_BYTES / 1024 / 1024}MB), deleted=$deleted")
            deleted
        } catch (e: Exception) {
            Log.w(TAG, "Failed to trim cache.db", e)
            false
        }
    }

    /**
     * libbox_<pid> 孤儿判定：目录名能解析出 pid、pid 不是当前进程、
     * 且不在存活 pid 集合里，才是孤儿。解析不出 pid 的目录一律保留
     *（防御性：不删不认识的东西）。
     */
    internal fun orphanLibboxDirNames(dirNames: List<String>, alivePids: Set<Int>, currentPid: Int): List<String> =
        dirNames.filter { name ->
            if (!name.startsWith("libbox_")) return@filter false
            val pid = name.removePrefix("libbox_").toIntOrNull() ?: return@filter false
            pid != currentPid && pid !in alivePids
        }

    /**
     * 清理已死进程留下的 libbox_<pid> 目录。存活判断取并集：
     * /proc/<pid> 存在，或 ActivityManager 里仍是本包进程，任一成立即存活；
     * 当前进程永不删。并集只会漏删（下次启动再清），不会误删刚起的 :bg 进程。
     */
    internal fun cleanupOrphanedLibboxDirs(context: Context) {
        try {
            val filesDir = context.filesDir
            val dirs = filesDir.listFiles { file -> file.isDirectory && file.name.startsWith("libbox_") }
                ?: return
            if (dirs.isEmpty()) return

            val alivePids = mutableSetOf(Process.myPid())
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            activityManager?.runningAppProcesses
                ?.filter { it.processName == context.packageName || it.processName.startsWith("${context.packageName}:") }
                ?.forEach { alivePids.add(it.pid) }
            dirs.forEach { dir ->
                val pid = dir.name.removePrefix("libbox_").toIntOrNull()
                if (pid != null && File("/proc/$pid").exists()) alivePids.add(pid)
            }

            val orphans = orphanLibboxDirNames(dirs.map { it.name }, alivePids, Process.myPid())
            var cleaned = 0
            orphans.forEach { name ->
                if (File(filesDir, name).deleteRecursively()) cleaned++
            }
            if (cleaned > 0) {
                Log.i(TAG, "Cleaned $cleaned orphaned libbox dirs")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cleanup orphaned libbox dirs", e)
        }
    }

    /**
     * 规则集缓存孤儿判定：expectedFileNames 是设置里全部规则集
     *（含停用的）对应的缓存文件名及其 .source 文件。
     * 不在期望集合里的文件是孤儿；正在下载的 .tmp 临时文件
     * 年龄不足 [TEMP_RESIDUE_MAX_AGE_MS] 时保留，避免误删进行中的下载。
     */
    internal fun orphanRuleSetFileNames(
        files: List<Pair<String, Long>>,
        expectedFileNames: Set<String>,
        nowMs: Long
    ): List<String> = files.mapNotNull { (name, lastModifiedMs) ->
        when {
            name in expectedFileNames -> null
            name.endsWith(".tmp") && nowMs - lastModifiedMs < TEMP_RESIDUE_MAX_AGE_MS -> null
            else -> name
        }
    }

    /**
     * 距下一个本地午夜（明天 00:00）的毫秒数，至少 1 秒，
     * 供流量统计凌晨自动清零的定时协程使用（不轮询，一天只醒一次）。
     */
    internal fun millisUntilNextMidnight(
        nowMs: Long,
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val calendar = Calendar.getInstance(timeZone).apply { timeInMillis = nowMs }
        calendar.add(Calendar.DAY_OF_MONTH, 1)
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return (calendar.timeInMillis - nowMs).coerceAtLeast(1_000L)
    }
}
