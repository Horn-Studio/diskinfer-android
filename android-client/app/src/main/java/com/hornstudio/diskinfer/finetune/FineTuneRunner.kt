package com.hornstudio.diskinfer.finetune

import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Owns the training child process and turns its stdout/stderr into whole lines.
 *
 * llama.cpp progress lines are frequently written with a bare `\r` and no `\n`, so a
 * plain BufferedReader.readLine() would stall until the process exits. The pump
 * below treats both `\r` and `\n` as terminators, which keeps the UI in sync with
 * the binary's own redraw cadence.
 */
class FineTuneRunner {

    @Volatile
    private var process: Process? = null

    @Volatile
    private var binaryPath: String = ""

    @Volatile
    var stopping: Boolean = false
        private set

    val isRunning: Boolean
        get() = process?.isAlive == true

    @Synchronized
    fun start(
        command: TrainCommand,
        onLine: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): Result<Unit> {
        if (isRunning) {
            return Result.failure(IllegalStateException("训练进程已在运行"))
        }
        return try {
            val pb = ProcessBuilder(command.argv)
            command.workingDir.mkdirs()
            pb.directory(command.workingDir)
            if (command.env.isNotEmpty()) pb.environment().putAll(command.env)
            pb.redirectErrorStream(true)
            val p = pb.start()
            process = p
            binaryPath = command.argv.firstOrNull() ?: ""
            stopping = false

            Thread({
                try {
                    pump(p.inputStream, onLine)
                } catch (_: Throwable) {
                    // process died while reading; the wait thread reports the code
                }
            }, "finetune-log").apply { isDaemon = true }.start()

            Thread({
                val code = try {
                    p.waitFor()
                } catch (_: InterruptedException) {
                    -1
                }
                process = null
                onExit(code)
            }, "finetune-wait").apply { isDaemon = true }.start()

            Result.success(Unit)
        } catch (t: Throwable) {
            process = null
            binaryPath = ""
            Result.failure(IllegalStateException(t.message ?: "无法启动训练进程"))
        }
    }

    /** SIGTERM first, SIGKILL when the binary ignores it for a few seconds. */
    fun stop() {
        val p = process ?: return
        stopping = true
        runCatching { p.destroy() }
        Thread({
            runCatching {
                if (!p.waitFor(4, TimeUnit.SECONDS)) p.destroyForcibly()
            }
        }, "finetune-stop").apply { isDaemon = true }.start()
    }

    fun destroyNow() {
        val p = process ?: return
        stopping = true
        runCatching { p.destroyForcibly() }
        process = null
        binaryPath = ""
    }

    /**
     * pid of the training child (it is our direct child), located through /proc
     * because `Process.pid()` is not available on every supported API level.
     */
    fun childPid(): Int? {
        val marker = binaryPath
        if (marker.isBlank()) return null
        val myPid = android.os.Process.myPid()
        return runCatching {
            File("/proc").listFiles { f -> f.name.all { it.isDigit() } }?.firstNotNullOfOrNull { dir ->
                val pid = dir.name.toIntOrNull() ?: return@firstNotNullOfOrNull null
                if (pid == myPid) return@firstNotNullOfOrNull null
                val cmdline = runCatching {
                    File(dir, "cmdline").readText().replace('\u0000', ' ')
                }.getOrNull() ?: return@firstNotNullOfOrNull null
                if (!cmdline.contains(marker)) return@firstNotNullOfOrNull null
                val stat = runCatching { File(dir, "stat").readText() }.getOrNull()
                    ?: return@firstNotNullOfOrNull null
                val close = stat.lastIndexOf(')')
                if (close < 0) return@firstNotNullOfOrNull null
                val ppid = stat.substring(close + 1).trim().split(Regex("\\s+"))
                    .getOrNull(1)?.toIntOrNull()
                if (ppid == myPid) pid else null
            }
        }.getOrNull()
    }

    private fun pump(input: InputStream, onLine: (String) -> Unit) {
        val reader = InputStreamReader(input, Charsets.UTF_8)
        val buffer = CharArray(4096)
        val line = StringBuilder()
        try {
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                for (i in 0 until n) {
                    val c = buffer[i]
                    if (c == '\n' || c == '\r') {
                        if (line.isNotEmpty()) {
                            onLine(line.toString())
                            line.setLength(0)
                        }
                    } else if (line.length < 16_384) {
                        line.append(c)
                    }
                }
            }
            if (line.isNotEmpty()) onLine(line.toString())
        } finally {
            runCatching { reader.close() }
            runCatching { input.close() }
        }
    }
}
