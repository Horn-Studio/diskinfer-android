package com.hornstudio.diskinfer.engine

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * Installs an engine pack (.zip) into the app private directory.
 *
 * Pack layout (flat, or with one wrapper directory):
 *
 *   engine.zip                        engine.zip
 *   ├── engine.json                   └── my-engine/
 *   └── bin/                              ├── engine.json
 *       ├── arm64-v8a/engine              └── bin/
 *       ├── armeabi-v7a/engine                ├── arm64-v8a/engine
 *       └── x86_64/engine                     └── ...
 *
 * engine.json:
 * {
 *   "id": "my-engine",             // [a-z0-9._-], must not clash with builtins
 *   "displayName": "My Engine",
 *   "version": "1.0.0",
 *   "apiFlavor": "diskinfer",      // or "llamacpp"
 *   "binary": "engine",            // optional, default "engine"
 *   "capabilities": { "arena": true, "moe": true,
 *                     "layerProgress": true, "chatTemplateToggle": true },
 *   "extraArgs": ["--foo"],
 *   "env": { "LLAMA_DISK_STREAM_MB": "0" }
 * }
 *
 * The binary for the current ABI is chmod +x'd and executed directly; shared
 * libraries shipped next to it are exposed through LD_LIBRARY_PATH.
 */
class EnginePackInstaller(
    context: Context,
    private val registry: EngineRegistry,
) {
    private val appContext = context.applicationContext
    private val enginesDir = File(appContext.filesDir, "engines")

    private val builtinIds = setOf("diskinfer", "llamacpp")
    private val idRegex = Regex("^[a-z0-9][a-z0-9._-]{0,40}$")

    sealed class Result {
        data class Ok(val spec: EngineSpec) : Result()
        data class Err(val message: String) : Result()
    }

    fun install(uri: Uri): Result {
        val tmp = File(appContext.filesDir, "engine-import-${UUID.randomUUID()}")
        try {
            tmp.mkdirs()
            val input = appContext.contentResolver.openInputStream(uri)
                ?: return Result.Err("无法打开 zip 文件")
            val root = extract(input, tmp) ?: return Result.Err("zip 里没有 engine.json")
            val metaFile = File(root, "engine.json")
            val meta = runCatching { JSONObject(metaFile.readText()) }.getOrNull()
                ?: return Result.Err("engine.json 不是有效的 JSON")

            val id = meta.optString("id", "").trim().lowercase()
            if (!idRegex.matches(id)) return Result.Err("engine.json 的 id 非法（仅 a-z 0-9 . _ -）")
            if (id in builtinIds) return Result.Err("id「$id」与内置引擎冲突，请换一个 id")

            val binaryName = meta.optString("binary", "").ifBlank { "engine" }
            if (binaryName.contains('/') || binaryName.contains('\\') || binaryName.contains("..")) {
                return Result.Err("engine.json 的 binary 非法")
            }
            val binRoot = File(root, "bin")
            val abiDirs = binRoot.listFiles { f -> f.isDirectory }?.toList() ?: emptyList()
            val anyBinary = abiDirs.map { File(it, binaryName) }.firstOrNull { it.isFile }
                ?: return Result.Err("zip 里没有任何架构的引擎二进制：bin/<架构>/$binaryName")
            if (!looksLikeElf(anyBinary) && !abiDirs.any { looksLikeElf(File(it, binaryName)) }) {
                return Result.Err("引擎二进制不是有效的 ELF 文件")
            }
            // packages built for other ABIs are still installed; the settings list
            // shows them in the collapsed "other devices" group on this phone
            abiDirs.forEach { dir ->
                val f = File(dir, binaryName)
                if (f.isFile) makeExecutable(f)
            }

            val target = File(enginesDir, id)
            if (target.exists()) target.deleteRecursively()
            enginesDir.mkdirs()
            if (!root.renameTo(target)) {
                copyDir(root, target)
                root.deleteRecursively()
            }
            target.walkTopDown().filter { it.isFile }.forEach {
                if (it.name == binaryName && it.parentFile?.name == registry.abi) makeExecutable(it)
            }

            registry.reload()
            val spec = registry.engines.firstOrNull { it.id == id }
                ?: return Result.Err("引擎包已解压但无法加载（检查 apiFlavor/二进制）")
            return Result.Ok(spec)
        } catch (t: Throwable) {
            return Result.Err(t.message ?: "导入失败")
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    fun uninstall(id: String): Boolean {
        val spec = registry.engines.firstOrNull { it.id == id } ?: return false
        if (!spec.imported) return false
        val dir = File(enginesDir, id)
        val ok = !dir.exists() || dir.deleteRecursively()
        registry.reload()
        return ok
    }

    /**
     * Extracts every safe entry below [tmp] and returns the directory that holds
     * engine.json (either [tmp] itself or a single wrapper directory below it).
     */
    private fun extract(input: InputStream, tmp: File): File? {
        var total = 0L
        var entries = 0
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > 4000) throw IllegalStateException("zip 条目过多")
                val raw = entry.name.replace('\\', '/').trimStart('/')
                if (raw.isEmpty() || raw.endsWith("/")) continue
                if (raw.contains("../") || raw == ".." || raw.startsWith("/")) {
                    throw IllegalStateException("zip 路径非法：${entry.name}")
                }
                total += entry.size.coerceAtLeast(0)
                if (total > 512L * 1024 * 1024) throw IllegalStateException("引擎包解压后超过 512 MiB")
                val out = File(tmp, raw)
                val canon = out.canonicalFile
                if (!canon.path.startsWith(tmp.canonicalFile.path + File.separator)) {
                    throw IllegalStateException("zip 路径越界")
                }
                out.parentFile?.mkdirs()
                out.outputStream().buffered().use { os -> zip.copyTo(os, 64 * 1024) }
                zip.closeEntry()
            }
        }
        val direct = File(tmp, "engine.json")
        if (direct.isFile) return tmp
        val nested = tmp.listFiles { f -> f.isDirectory && File(f, "engine.json").isFile }
            ?.sortedBy { it.name }
            ?.firstOrNull()
        return nested
    }

    private fun looksLikeElf(file: File): Boolean {
        if (file.length() < 4) return false
        return runCatching {
            file.inputStream().use { ins ->
                val b = ByteArray(4)
                if (ins.read(b) != 4) return@runCatching false
                b[0] == 0x7f.toByte() && b[1] == 'E'.code.toByte() &&
                    b[2] == 'L'.code.toByte() && b[3] == 'F'.code.toByte()
            }
        }.getOrDefault(false)
    }

    private fun makeExecutable(file: File) {
        file.setReadable(true, false)
        file.setExecutable(true, false)
        file.setWritable(true, true)
    }

    private fun copyDir(src: File, dst: File) {
        src.walkTopDown().forEach { f ->
            val rel = f.relativeTo(src)
            val target = File(dst, rel.path)
            if (f.isDirectory) target.mkdirs() else {
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = true)
            }
        }
    }
}
