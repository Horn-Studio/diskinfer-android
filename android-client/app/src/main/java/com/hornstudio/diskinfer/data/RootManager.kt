package com.hornstudio.diskinfer.data

import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Optional root support for advanced memory / lifetime control.
 * The app never requires root: when `su` is unavailable every call fails
 * silently and the normal arena slider limit stays in effect.
 */
object RootManager {
    @Volatile
    var granted: Boolean = false
        private set

    fun request(): Boolean {
        if (granted) return true
        granted = runCatching {
            val p = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
            val out = BufferedReader(InputStreamReader(p.inputStream)).use { it.readText() }
            p.waitFor()
            out.contains("uid=0")
        }.getOrDefault(false)
        return granted
    }

    /** Best-effort OOM protection for the engine child process. */
    fun protect(pid: Int) {
        if (!granted || pid <= 0) return
        runCatching {
            ProcessBuilder(
                "su", "-c",
                "echo -1000 > /proc/$pid/oom_score_adj; " +
                    "renice -n -10 -p $pid >/dev/null 2>&1 || true",
            ).redirectErrorStream(true).start().waitFor()
        }
    }
}
