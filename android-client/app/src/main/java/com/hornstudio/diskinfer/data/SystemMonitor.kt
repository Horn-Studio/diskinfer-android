package com.hornstudio.diskinfer.data

import android.app.ActivityManager
import android.content.Context
import java.io.File

data class SystemStats(
    val cpuPercent: Double? = null,
    val memUsedMiB: Double = 0.0,
    val memTotalMiB: Double = 0.0,
    val readMiBs: Double? = null,
    val writeMiBs: Double? = null,
    val scope: String = "应用 + 引擎",
)

/**
 * Phone monitor for the model screen.
 *
 * Android 10+ hides system-wide /proc/stat and /proc/diskstats from normal apps,
 * so CPU and disk throughput are sampled from the app process plus the engine
 * child process (same UID). Memory comes from ActivityManager and is system-wide.
 */
class SystemMonitor(context: Context) {
    private val activityManager = context.applicationContext
        .getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    private var lastCpuMs = -1L
    private var lastIo = LongArray(2) { -1L }
    private var lastAt = 0L

    fun sample(extraPids: List<Int> = emptyList()): SystemStats {
        val now = System.currentTimeMillis()
        val dt = if (lastAt > 0) (now - lastAt).coerceAtLeast(1) else 1000L
        lastAt = now
        val pids = (listOf(android.os.Process.myPid()) + extraPids).distinct()

        var memUsed = 0.0
        var memTotal = 0.0
        runCatching {
            val info = ActivityManager.MemoryInfo()
            activityManager?.getMemoryInfo(info)
            memTotal = info.totalMem / 1024.0 / 1024.0
            memUsed = (info.totalMem - info.availMem) / 1024.0 / 1024.0
        }

        var cpu: Double? = null
        runCatching {
            var cpuMs = 0L
            var found = false
            for (pid in pids) {
                val t = readStat(pid) ?: continue
                found = true
                cpuMs += t
            }
            if (!found) return@runCatching
            val last = lastCpuMs
            if (last >= 0 && cpuMs >= last) {
                val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
                cpu = ((cpuMs - last).toDouble() / (dt * cores)).coerceIn(0.0, 1.0) * 100.0
            }
            lastCpuMs = cpuMs
        }

        var read: Double? = null
        var write: Double? = null
        runCatching {
            var r = 0L
            var w = 0L
            var found = false
            for (pid in pids) {
                val io = readIo(pid) ?: continue
                found = true
                r += io[0]
                w += io[1]
            }
            if (!found) return@runCatching
            val last = lastIo
            if (last[0] >= 0 && r >= last[0] && w >= last[1]) {
                val sec = dt / 1000.0
                read = (r - last[0]) / 1024.0 / 1024.0 / sec
                write = (w - last[1]) / 1024.0 / 1024.0 / sec
            }
            lastIo = longArrayOf(r, w)
        }

        return SystemStats(
            cpuPercent = cpu,
            memUsedMiB = memUsed,
            memTotalMiB = memTotal,
            readMiBs = read,
            writeMiBs = write,
        )
    }

    /** utime + stime in milliseconds for /proc/<pid>/stat */
    private fun readStat(pid: Int): Long? {
        val text = runCatching { File("/proc/$pid/stat").readText() }.getOrNull() ?: return null
        val close = text.lastIndexOf(')')
        if (close < 0) return null
        val tokens = text.substring(close + 1).trim().split(Regex("\\s+"))
        // after ')' the first token is field 3 (state); utime is field 14
        val utime = tokens.getOrNull(11)?.toLongOrNull() ?: return null
        val stime = tokens.getOrNull(12)?.toLongOrNull() ?: return null
        return (utime + stime) * 10L // 100 Hz clock
    }

    private fun readIo(pid: Int): LongArray? {
        val lines = runCatching { File("/proc/$pid/io").readLines() }.getOrNull() ?: return null
        var read = 0L
        var write = 0L
        var found = false
        for (line in lines) {
            when {
                line.startsWith("read_bytes:") -> {
                    read = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    found = true
                }
                line.startsWith("write_bytes:") -> {
                    write = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                    found = true
                }
            }
        }
        return if (found) longArrayOf(read, write) else null
    }
}
