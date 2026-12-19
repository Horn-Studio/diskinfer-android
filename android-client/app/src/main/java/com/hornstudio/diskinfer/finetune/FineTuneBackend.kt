package com.hornstudio.diskinfer.finetune

import android.content.Context
import android.net.Uri
import android.os.Build
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/** A concrete training executable that passed the ELF / ABI / exec checks. */
data class BackendBinary(
    val path: String,
    val dialect: TrainDialect,
    val libDirs: List<String>,
    val fullFineTune: Boolean,
    val versionLine: String = "",
) {
    val file: File get() = File(path)
    val name: String get() = file.name

    val label: String
        get() = buildString {
            append(name)
            append(" · ")
            append(dialect.label)
            if (fullFineTune) append(" · 全量微调")
        }
}

/**
 * Result of looking for a training backend.
 *
 * [available] is only true when an executable exists, is readable/executable, is an
 * ELF for this device's ABI and responds to `--help`/`--version` (or, when probing
 * is disabled, at least passes the file checks). There is no synthetic fallback:
 * when nothing is installed the screen says so and shows the exact installation
 * path instead of pretending to train.
 */
data class BackendAvailability(
    val available: Boolean,
    val binary: BackendBinary?,
    val checked: List<String>,
    val reason: String,
    val hint: String,
)

/**
 * Locates and installs a llama.cpp compatible LoRA training executable.
 *
 * Search order:
 *  1. `files/finetune/backend` (recursive)  – packs installed from this screen
 *  2. `files/finetune/bin` (recursive)      – manual `adb push` / run-as location
 *  3. `files/optional-backends/finetune`    – optional backend package imported from Settings
 *  4. `files/engines/<id>/bin/<abi>`        – a training binary imported as an engine pack
 *  5. `nativeLibraryDir`                    – in case a future build bundles it
 *
 * The binary is executed as a child process from app-private storage. That works
 * because this app targets SDK 28 (see README): Android 10+ forbids executing files
 * from the app home directory for targetSdk >= 29.
 */
class FineTuneBackend(context: Context) {

    private val appContext = context.applicationContext
    private val installedRoot: File get() = File(appContext.filesDir, "finetune/backend")
    private val manualRoot: File get() = File(appContext.filesDir, "finetune/bin")
    private val optionalRoot: File get() = File(appContext.filesDir, "optional-backends/finetune")
    private val engineRoot: File get() = File(appContext.filesDir, "engines")
    private val nativeDir: File get() = File(appContext.applicationInfo.nativeLibraryDir)

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var cached: BackendAvailability? = null

    /**
     * Probing executes `--help`/`--version`, so results are cached for [CACHE_MS] to
     * keep tab switches cheap. `force` is used by refresh/install/remove actions.
     */
    fun probe(force: Boolean = false): BackendAvailability {
        if (!force) {
            val hit = cached
            if (hit != null && System.currentTimeMillis() - cachedAt < CACHE_MS) return hit
        }
        val result = probeUncached()
        cached = result
        cachedAt = System.currentTimeMillis()
        return result
    }

    private fun probeUncached(): BackendAvailability {
        val checked = ArrayList<String>()
        val roots = listOf(
            "files/finetune/backend" to installedRoot,
            "files/finetune/bin" to manualRoot,
            "files/optional-backends/finetune" to optionalRoot,
            "files/engines" to engineRoot,
            "nativeLibraryDir" to nativeDir,
        )
        val rejected = ArrayList<String>()
        val cpu = CpuFeatures.read()
        checked.add("CPU：${cpu.describe()}")
        for ((label, root) in roots) {
            if (!root.exists()) {
                checked.add("$label：不存在")
                continue
            }
            val candidates = findCandidates(root)
            if (candidates.isEmpty()) {
                checked.add("$label：未找到 ${BINARY_NAMES.joinToString(" / ")}")
                continue
            }
            for (candidate in candidates) {
                // The bundled qvac arm64 trainer is built with i8mm/dotprod/fp16/LSE
                // code paths. Starting it on an older CPU ends in SIGILL (exit 132),
                // which used to look like an unexplained training failure.
                if (candidate.name == "llama-finetune-lora" && cpu.arm64 && !cpu.qvacCompatible) {
                    val reason = "qvac 训练后端与当前 CPU 不兼容：${cpu.missingForQvac.joinToString("、")}"
                    checked.add("$label：${candidate.name}（CPU 不兼容）")
                    rejected.add(reason)
                    continue
                }
                val check = checkBinary(candidate)
                if (check != null) {
                    checked.add("$label：${candidate.name}（${check.first}）")
                    rejected.add(check.second)
                } else {
                    val detection = detectDialect(candidate)
                    val version = capture(candidate, "--version", timeoutMs = 2500)
                        ?.lineSequence()
                        ?.map { it.trim() }
                        ?.firstOrNull { it.isNotEmpty() }
                        ?.take(120)
                        ?: ""
                    val libDirs = libraryDirs(candidate)
                    val binary = BackendBinary(
                        path = candidate.absolutePath,
                        dialect = detection,
                        libDirs = libDirs.map { it.absolutePath },
                        fullFineTune = candidate.name == "llama-finetune",
                        versionLine = version,
                    )
                    checked.add("$label：${candidate.absolutePath}")
                    return BackendAvailability(
                        available = true,
                        binary = binary,
                        checked = checked,
                        reason = "已找到训练后端",
                        hint = buildHint(installed = true),
                    )
                }
            }
        }
        return BackendAvailability(
            available = false,
            binary = null,
            checked = checked,
            reason = rejected.firstOrNull()
                ?: "未安装训练后端（本 APK 不内置训练二进制）",
            hint = buildHint(installed = false),
        )
    }

    /**
     * Installs a zip that contains a training executable. Accepts the qvac release
     * archive as-is (`llama-finetune-lora` plus shared libraries next to it) or a
     * hand-made `bin/<abi>/llama-finetune` layout.
     *
     * Note: this is the in-screen fallback installer. The supported way to enable
     * the whole tab is Settings → 可选引擎, which installs a package with engine.json
     * into `files/optional-backends/finetune/<id>/`.
     */
    fun installZip(uri: Uri): Result<BackendBinary> {
        val tmp = File(appContext.cacheDir, "finetune-import-${UUID.randomUUID()}")
        return try {
            tmp.mkdirs()
            val input = appContext.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalStateException("无法打开 zip 文件"))
            extractZip(input, tmp)
            val binaries = findCandidates(tmp)
            if (binaries.isEmpty()) {
                return Result.failure(
                    IllegalStateException(
                        "zip 里没有找到 ${BINARY_NAMES.joinToString(" / ")}"
                    )
                )
            }
            val unmatched = binaries.filter { checkBinary(it) != null }
            if (unmatched.size == binaries.size) {
                val why = checkBinary(unmatched.first())?.second ?: "二进制不可用"
                return Result.failure(IllegalStateException(why))
            }
            installedRoot.mkdirs()
            val stamp = System.currentTimeMillis().toString()
            val target = File(installedRoot, stamp)
            if (target.exists()) target.deleteRecursively()
            if (!tmp.renameTo(target)) {
                copyDir(tmp, target)
            }
            target.walkTopDown().filter { it.isFile }.forEach { f ->
                if (f.name in BINARY_NAMES || f.parentFile?.name == "bin") {
                    makeExecutable(f)
                }
            }
            val installed = findCandidates(target)
                .firstOrNull { checkBinary(it) == null }
                ?: return Result.failure(IllegalStateException("解压成功但没有可执行的训练二进制"))
            // Probe the installed copy, not the temporary one.
            val detection = detectDialect(installed)
            val binary = BackendBinary(
                path = installed.absolutePath,
                dialect = detection,
                libDirs = libraryDirs(installed).map { it.absolutePath },
                fullFineTune = installed.name == "llama-finetune",
                versionLine = capture(installed, "--version", timeoutMs = 3000)
                    ?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() } ?: "",
            )
            Result.success(binary)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(t.message ?: "导入训练后端失败"))
        } finally {
            if (tmp.exists()) runCatching { tmp.deleteRecursively() }
        }
    }

    fun removeInstalled(): Boolean {
        val ok = !installedRoot.exists() || installedRoot.deleteRecursively()
        return ok
    }

    fun installedRoots(): List<File> {
        val dirs = installedRoot.listFiles { f -> f.isDirectory } ?: return emptyList()
        return dirs.sortedByDescending { it.name }
    }

    // ------------------------------------------------------------------- internals

    private fun findCandidates(root: File): List<File> {
        if (root == nativeDir) {
            val direct = BINARY_NAMES.map { File(root, it) }.filter { it.isFile }
            val so = BINARY_NAMES.map { File(root, "lib$it.so") }.filter { it.isFile }
            return (direct + so).distinct()
        }
        val out = ArrayList<File>()
        walk(root, 0, out)
        // LoRA binaries must win over the full fine-tune binary when a qvac pack ships both.
        return out.sortedWith(
            compareBy<File> { candidate ->
                val index = BINARY_NAMES.indexOf(candidate.name)
                if (index < 0) BINARY_NAMES.size else index
            }.thenByDescending { it.length() }
        )
    }

    private fun walk(dir: File, depth: Int, out: MutableList<File>) {
        if (depth > 4 || out.size > 32) return
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return
        for (child in children) {
            if (child.isDirectory) {
                if (child.name.startsWith(".")) continue
                walk(child, depth + 1, out)
            } else if (child.name in BINARY_NAMES) {
                out.add(child)
            }
        }
    }

    /**
     * Returns null when the binary is usable, or `summary to reason` when it is not.
     */
    private fun checkBinary(file: File): Pair<String, String>? {
        if (!file.isFile || file.length() < 1024) return "文件过小" to "${file.name} 不是有效二进制"
        if (!isElf(file)) return "非 ELF" to "${file.name} 不是 ELF 可执行文件"
        val machine = elfMachine(file)
        val expected = expectedElfMachines()
        if (expected.isNotEmpty() && machine != null && machine !in expected) {
            val name = elfMachineName(machine)
            return "架构不匹配（$name）" to
                "${file.name} 是为 $name 编译的，当前设备 ${Build.SUPPORTED_ABIS.firstOrNull() ?: "?"} 无法执行"
        }
        if (!file.canExecute()) makeExecutable(file)
        if (!file.canExecute()) return "无执行权限" to "${file.name} 没有执行权限"
        return null
    }

    private fun isElf(file: File): Boolean = runCatching {
        file.inputStream().use { ins ->
            val b = ByteArray(4)
            if (ins.read(b) != 4) return@use false
            b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() &&
                b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
        }
    }.getOrDefault(false)

    private fun elfMachine(file: File): Int? = runCatching {
        file.inputStream().use { ins ->
            val header = ByteArray(20)
            if (ins.read(header) != 20) return@use null
            val littleEndian = header[5].toInt() == 1
            val lo = header[18].toInt() and 0xff
            val hi = header[19].toInt() and 0xff
            if (littleEndian) lo or (hi shl 8) else (lo shl 8) or hi
        }
    }.getOrNull()

    private fun elfMachineName(machine: Int): String = when (machine) {
        183 -> "arm64-v8a"
        40 -> "armeabi-v7a"
        62 -> "x86_64"
        3 -> "x86"
        else -> "machine $machine"
    }

    private fun expectedElfMachines(): Set<Int> {
        val abis = Build.SUPPORTED_ABIS.map { it.lowercase() }
        return when {
            "arm64-v8a" in abis -> setOf(183)
            "armeabi-v7a" in abis -> setOf(40)
            "x86_64" in abis -> setOf(62)
            "x86" in abis -> setOf(3)
            else -> emptySet()
        }
    }

    private fun makeExecutable(file: File) {
        runCatching {
            file.setReadable(true, false)
            file.setExecutable(true, false)
        }
    }

    /** Dialect from `--help`, falling back to the file name when the probe fails. */
    private fun detectDialect(file: File): TrainDialect {
        val help = capture(file, "--help", timeoutMs = 3000)
        if (!help.isNullOrBlank()) {
            if (help.contains("--num-epochs") || help.contains("--lora-rank")) {
                return TrainDialect.QVAC_LORA
            }
            if (help.contains("--train-data") || help.contains("--n-iter")) {
                return TrainDialect.LEGACY_FINETUNE
            }
        }
        val hint = (file.name + " " + file.parentFile?.path).lowercase()
        return if (hint.contains("lora") || hint.contains("qvac")) {
            TrainDialect.QVAC_LORA
        } else {
            TrainDialect.LEGACY_FINETUNE
        }
    }

    private fun libraryDirs(binary: File): List<File> {
        val out = ArrayList<File>()
        var current: File? = binary.parentFile
        var depth = 0
        while (depth < 4) {
            val dir = current ?: break
            if (dir.isDirectory && out.none { it.absolutePath == dir.absolutePath }) {
                out.add(dir)
            }
            current = dir.parentFile
            depth++
        }
        return out
    }

    private fun capture(binary: File, vararg args: String, timeoutMs: Long): String? {
        return try {
            val pb = ProcessBuilder(listOf(binary.absolutePath) + args)
            pb.directory(binary.parentFile ?: appContext.filesDir)
            pb.redirectErrorStream(true)
            pb.environment()["LD_LIBRARY_PATH"] =
                libraryDirs(binary).joinToString(File.pathSeparator) { it.absolutePath }
            val p = pb.start()
            val out = StringBuilder()
            val reader = Thread {
                runCatching {
                    p.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val buf = CharArray(2048)
                        while (true) {
                            val n = r.read(buf)
                            if (n < 0) break
                            if (out.length < 32_000) out.append(buf, 0, n)
                        }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                runCatching { p.destroyForcibly() }
                reader.join(300)
                null
            } else {
                reader.join(500)
                out.toString()
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun extractZip(input: InputStream, tmp: File) {
        var total = 0L
        var entries = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > 8000) throw IllegalStateException("zip 条目过多")
                val raw = entry.name.replace('\\', '/').trimStart('/')
                if (raw.isEmpty() || raw.endsWith("/")) continue
                if (raw.contains("../") || raw == "..") {
                    throw IllegalStateException("zip 路径非法：${entry.name}")
                }
                total += entry.size.coerceAtLeast(0L)
                if (total > 2L * 1024 * 1024 * 1024) throw IllegalStateException("训练包解压后超过 2 GiB")
                val out = File(tmp, raw)
                val canon = out.canonicalFile
                if (!canon.path.startsWith(tmp.canonicalFile.path + File.separator)) {
                    throw IllegalStateException("zip 路径越界")
                }
                out.parentFile?.mkdirs()
                out.outputStream().buffered().use { os -> zip.copyTo(os, 128 * 1024) }
                zip.closeEntry()
            }
        }
    }

    private fun copyDir(src: File, dst: File) {
        src.walkTopDown().forEach { f ->
            val target = File(dst, f.relativeTo(src).path)
            if (f.isDirectory) target.mkdirs() else {
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = true)
            }
        }
    }

    private fun buildHint(installed: Boolean): String = buildString {
        if (installed) {
            append("已检测到可执行训练后端。首次运行会加载模型并写 LoRA 适配器，训练期间请保持应用在前台。")
        } else {
            append("本安装包不再内置训练后端，需要通过「设置 → 可选引擎 → 导入可选引擎」安装 finetune 包，")
            append("安装后底部导航的「微调」Tab 才会出现。\n\n")
            append("安装包可以从 DiscInfer 桌面端或 ModelScope 下载，也可以用 qvac 上游的 Android 训练包自己打包：\n")
            append("1. 下载 qvac Android 训练包（arm64-v8a、Android 10+）：\n")
            append("   https://github.com/tetherto/qvac-fabric/releases/download/v1.0/qvac-android-adreno-arm64-v1.0.zip\n")
            append("2. 解压后加入 engine.json（kind=finetune、abi=arm64-v8a），重新压成 zip，")
            append("在设置里导入；文件会解压到 App 私有目录 files/optional-backends/finetune/<id>/ 并自动 chmod +x。\n")
            append("3. 本页的「导入训练后端（zip）」仍可作为临时方案，只安装训练二进制（不带 engine.json 元数据）。\n\n")
            append("注意：qvac 的 Android 包只提供 arm64-v8a；x86_64 模拟器上无法运行。")
        }
    }

    companion object {
        val BINARY_NAMES = listOf("llama-finetune-lora", "llama-finetune", "finetune")
        private const val CACHE_MS = 15_000L
    }
}
