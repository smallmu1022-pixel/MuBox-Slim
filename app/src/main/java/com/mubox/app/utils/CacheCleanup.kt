package com.mubox.app.utils

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.util.Log
import java.io.File

/**
 * App 启动时的孤儿缓存清理（第 5 项）。
 *
 * 两件事，都只在 App 启动时跑一次（IO 线程），失败只记日志，不阻塞启动：
 * 1. `filesDir/libbox_<pid>/`：每次进程启动新建一个，永不清理，数量无界。
 *    只删 pid 已不存在的目录；存活判断取并集——/proc 存在 或 ActivityManager
 *    里仍是本包进程，任一成立即视为存活。并集只会漏删（下次启动再清），
 *    不会误删：交集会误删刚起、还没进 ActivityManager 列表的 :bg 进程目录。
 *    当前进程的目录永远不删。
 * 2. `cacheDir/singbox_temp/`：只应有测速临时库（test_*.db / batch_test_*.db），
 *    原有清理只删这两种前缀；其余文件超 7 天也删。
 */
object CacheCleanup {

    private const val TAG = "SingBoxApp"

    /** singbox_temp 里非测速临时库文件的过期阈值（7 天）。 */
    internal const val STALE_TEMP_FILE_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** `libbox_<pid>` 目录名里的 pid；不是该格式（或 pid 非法）返回 null。 */
    internal fun parseLibboxPid(name: String): Int? {
        if (!name.startsWith("libbox_")) return null
        return name.removePrefix("libbox_").toIntOrNull()?.takeIf { it > 0 }
    }

    /**
     * pid 是否存活：任一信号成立即存活（并集，偏向不删）。
     * [amPids] 是 ActivityManager 里本包进程的 pid 集合；
     * [procExists] 是 /proc/<pid> 存在性（生产环境传 `File("/proc/$pid").exists()`）。
     */
    internal fun isPidLive(pid: Int, amPids: Set<Int>, procExists: (Int) -> Boolean): Boolean {
        return pid in amPids || procExists(pid)
    }

    /**
     * 纯函数：该 libbox 目录是否孤儿（可删）。
     * 判定：名字是 `libbox_<pid>`、不是当前进程、pid 在两个存活信号里都不存在。
     */
    internal fun isOrphanedLibboxDir(
        name: String,
        amPids: Set<Int>,
        currentPid: Int,
        procExists: (Int) -> Boolean
    ): Boolean {
        val pid = parseLibboxPid(name) ?: return false
        if (pid == currentPid) return false
        return !isPidLive(pid, amPids, procExists)
    }

    /**
     * 纯函数：singbox_temp 里的文件是否该删。
     * 测速临时库（test_ / batch_test_ 前缀）任何年龄都删；其余文件只删超 7 天的。
     * [nowMs] 由调用方传入（单测可控时间）；未来时间戳（时钟漂移）不删。
     */
    internal fun isStaleTempFile(name: String, lastModifiedMs: Long, nowMs: Long): Boolean {
        if (name.startsWith("test_") || name.startsWith("batch_test_")) return true
        return nowMs - lastModifiedMs > STALE_TEMP_FILE_AGE_MS
    }

    /** ActivityManager 里属于本包的进程 pid 集合（含主进程与 :bg）；取不到返回空集。 */
    private fun ownPackagePids(context: Context): Set<Int> {
        return runCatching {
            val activityManager =
                context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    ?: return emptySet()
            val packageName = context.packageName
            activityManager.runningAppProcesses
                ?.filter { it.processName == packageName || it.processName.startsWith("$packageName:") }
                ?.map { it.pid }
                ?.toSet()
                ?: emptySet()
        }.getOrElse { emptySet() }
    }

    /** 删 filesDir 下所有孤儿 libbox_<pid> 目录；不抛异常。 */
    fun sweepOrphanedLibboxDirs(context: Context) {
        try {
            val filesDir = context.filesDir
            val dirs = filesDir.listFiles() ?: return
            val amPids = ownPackagePids(context)
            val currentPid = Process.myPid()
            var deleted = 0
            for (dir in dirs) {
                if (!dir.isDirectory) continue
                if (!isOrphanedLibboxDir(dir.name, amPids, currentPid) { pid ->
                        File("/proc/$pid").exists()
                    }
                ) {
                    continue
                }
                val pid = parseLibboxPid(dir.name)
                Log.i(TAG, "Deleting orphaned libbox dir: ${dir.name} (pid $pid not running)")
                if (runCatching { dir.deleteRecursively() }.getOrDefault(false)) {
                    deleted++
                } else {
                    Log.w(TAG, "Failed to delete orphaned libbox dir: ${dir.name}")
                }
            }
            if (deleted > 0) {
                Log.i(TAG, "Cleaned $deleted orphaned libbox dirs")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to sweep orphaned libbox dirs", e)
        }
    }

    /** 删 cacheDir/singbox_temp 里超期的孤儿文件；不抛异常。 */
    fun sweepStaleSingboxTempFiles(context: Context) {
        try {
            val tempDir = File(context.cacheDir, "singbox_temp")
            if (!tempDir.exists() || !tempDir.isDirectory) return
            val nowMs = System.currentTimeMillis()
            val cleaned = mutableListOf<String>()
            tempDir.listFiles()?.forEach { file ->
                if (!file.isFile) return@forEach
                if (isStaleTempFile(file.name, file.lastModified(), nowMs)) {
                    if (file.delete()) {
                        cleaned.add(file.name)
                    }
                }
            }
            if (cleaned.isNotEmpty()) {
                Log.i(TAG, "Cleaned ${cleaned.size} orphaned temp files: ${cleaned.take(5).joinToString()}")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to cleanup orphaned temp files", e)
        }
    }
}
