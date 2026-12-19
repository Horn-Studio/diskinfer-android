package com.hornstudio.diskinfer.optional

import android.content.Context
import android.net.Uri
import android.os.Build
import com.hornstudio.diskinfer.APP_VERSION
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipInputStream

/**
 * One optional backend that the APK does not ship by default.
 *
 * The heavy/native parts of two features are distributed as zip packages:
 *  - [KIND_FINETUNE] powers the "微调" tab (qvac llama-finetune-lora payload).
 *  - [KIND_CREATION] powers the "画图 / 创造" tab (QNN runtime + DiT engine).
 *  - [KIND_INFERENCE] is reserved for future inference engines; the existing
 *    `engine.json`/`bin/<abi>` engine-pack import keeps handling inference today.
 *
 * A backend lives in `filesDir/optional-backends/<kind>/<id>/` and the tab that
 * depends on it is only shown after at least one package of that kind has been
 * installed. Uninstalling hides the tab again.
 */
data class OptionalBackend(
    val id: String,
    val kind: String,
    val name: String,
    val version: String,
    val abi: String,
    val installed: Boolean,
    val dir: String,
    val entry: String = "",
    val description: String = "",
) {
    /** Human readable kind label used by the settings UI. */
    val kindLabel: String
        get() = when (kind) {
            OptionalBackendManager.KIND_FINETUNE -> "微调"
            OptionalBackendManager.KIND_CREATION -> "画图 / 创作"
            OptionalBackendManager.KIND_INFERENCE -> "推理"
            else -> kind
        }

    /** "已安装 v1.0.0" / "未安装（导入 zip 后可用）" status line. */
    val statusText: String
        get() = if (installed) "已安装 v$version" else "未安装（导入 zip 后可用）"

    fun summary(): String = "$name v$version · $kindLabel · $abi"
}

/**
 * Installs / lists / removes optional backend packages.
 *
 * Package layout (flat, or with a single wrapper directory):
 *
 *   optional-backend.zip
 *   ├── engine.json
 *   ├── bin/llama-finetune-lora      (finetune payload, any layout works)
 *   ├── libggml.so ...
 *   └── runtime_libs/ + dit/         (creation payload)
 *
 * engine.json:
 * {
 *   "name": "qvac LoRA 训练后端",   // required
 *   "kind": "finetune",             // required: finetune | creation | inference
 *   "version": "1.0.0",             // optional, default "1.0.0"
 *   "abi": "arm64-v8a",             // required: one or more of Build.SUPPORTED_ABIS, or universal
 *   "entry": "llama-finetune-lora", // optional main executable / payload (relative path)
 *   "description": "...",           // optional
 *   "minAppVersion": "1.1.0",       // optional, rejected when the App is older
 *   "sha256": "…"                   // optional: hex digest of entry (or of engine.json when entry is empty)
 *   "id": "qvac-finetune"           // optional: a-z0-9._- ; derived from name otherwise
 * }
 *
 * All methods do blocking file/zip I/O, so call them from Dispatchers.IO.
 */
object OptionalBackendManager {

    const val KIND_FINETUNE = "finetune"
    const val KIND_CREATION = "creation"
    const val KIND_INFERENCE = "inference"

    val KINDS = listOf(KIND_FINETUNE, KIND_CREATION, KIND_INFERENCE)

    /** Zip entries are capped so a malicious/broken package cannot fill the disk. */
    private const val MAX_ENTRIES = 20_000
    private const val MAX_TOTAL_BYTES = 4L * 1024 * 1024 * 1024
    private const val MAX_ID_LEN = 40

    private val ID_REGEX = Regex("^[a-z0-9][a-z0-9._-]{0,40}$")

    /** Names the app uses for its own data directories; a package may not claim them. */
    private val RESERVED_IDS = setOf("bundled-qvac-v1", "engines", "creation", "finetune")

    // ---------------------------------------------------------------- locations

    fun root(context: Context): File = File(context.filesDir, "optional-backends")

    fun kindRoot(context: Context, kind: String): File = File(root(context), kind)

    fun installedDir(context: Context, kind: String, id: String): File =
        File(kindRoot(context, kind), id)

    /** All installed packages, sorted by kind (finetune, creation, inference) then name. */
    fun list(context: Context): List<OptionalBackend> {
        val out = ArrayList<OptionalBackend>()
        for (kind in KINDS) {
            val dir = kindRoot(context, kind)
            val children = runCatching { dir.listFiles() }.getOrNull() ?: continue
            for (child in children) {
                if (!child.isDirectory || child.name.startsWith(".")) continue
                readBackend(child)?.let { out.add(it) }
            }
        }
        return out.sortedWith(compareBy({ KINDS.indexOf(it.kind) }, { it.name.lowercase() }))
    }

    fun isInstalled(context: Context, kind: String): Boolean {
        val dir = kindRoot(context, kind)
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return false
        return children.any { it.isDirectory && File(it, ENGINE_JSON).isFile }
    }

    fun findInstalled(context: Context, id: String): OptionalBackend? =
        list(context).firstOrNull { it.id == id }

    /** First installed package of [kind], if any. */
    fun payloadDir(context: Context, kind: String): File? =
        list(context).firstOrNull { it.kind == kind }?.let { File(it.dir) }

    /** Resolves a payload file inside the first installed package of [kind]. */
    fun payloadFile(context: Context, kind: String, vararg relativePaths: String): File? {
        val dir = payloadDir(context, kind) ?: return null
        for (relative in relativePaths) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
        }
        return null
    }

    // ------------------------------------------------------------------ install

    fun installFromZip(context: Context, uri: Uri): Result<OptionalBackend> {
        val app = context.applicationContext
        val tmp = File(app.cacheDir, "optional-import-${UUID.randomUUID()}")
        val staging = File(app.cacheDir, "optional-stage-${UUID.randomUUID()}")
        return try {
            tmp.mkdirs()
            val input = app.contentResolver.openInputStream(uri)
                ?: return fail("无法打开 zip 文件（没有读取权限或文件不存在）")
            extract(input, tmp)
            val packageRoot = findPackageRoot(tmp)
                ?: return fail("zip 里没有 engine.json（可选引擎包必须包含 engine.json）")
            val meta = parseEngineJson(File(packageRoot, ENGINE_JSON))
                ?: return fail("engine.json 不是有效的 JSON")

            val name = meta.optString("name", "").trim()
            if (name.isBlank()) return fail("engine.json 缺少 name")
            val kind = meta.optString("kind", "").trim().lowercase()
            if (kind !in KINDS) {
                return fail("engine.json 的 kind 非法：「$kind」（支持 finetune / creation / inference）")
            }
            val version = meta.optString("version", "").trim().ifBlank { "1.0.0" }
            val abiRaw = meta.optString("abi", "").trim()
            if (abiRaw.isBlank()) return fail("engine.json 缺少 abi（例如 arm64-v8a，或 universal）")
            if (!abiMatchesDevice(abiRaw)) {
                return fail("该安装包架构（$abiRaw）与当前设备（${deviceAbiLabel()}）不匹配")
            }
            val explicitId = meta.optString("id", "").trim().lowercase()
            val id = explicitId.ifBlank { deriveId(kind, name, version) }
            if (id.length > MAX_ID_LEN || !ID_REGEX.matches(id)) {
                return fail("engine.json 的 id 非法：「$id」（仅 a-z 0-9 . _ -，最多 $MAX_ID_LEN 字符）")
            }
            if (id in RESERVED_IDS) return fail("id「$id」是 app 保留名称，请换一个")

            val entry = meta.optString("entry", "").trim()
            if (entry.isNotBlank()) {
                if (!isSafeRelativePath(entry)) return fail("engine.json 的 entry 路径非法：$entry")
                if (!File(packageRoot, entry).isFile) return fail("engine.json 的 entry 指向的文件不存在：$entry")
            }

            val minAppVersion = meta.optString("minAppVersion", "").trim()
            if (minAppVersion.isNotBlank() && compareVersions(minAppVersion, APP_VERSION) > 0) {
                return fail("该安装包要求 App ≥ $minAppVersion，当前为 $APP_VERSION，请先升级 App")
            }

            val sha256 = meta.optString("sha256", "").trim()
            if (sha256.isNotBlank()) {
                val target = if (entry.isNotBlank()) File(packageRoot, entry) else File(packageRoot, ENGINE_JSON)
                val actual = runCatching { sha256Hex(target) }.getOrNull()
                    ?: return fail("无法读取文件用于 sha256 校验")
                if (!actual.equals(sha256, ignoreCase = true)) {
                    return fail("sha256 校验失败：engine.json 记录 ${sha256.take(16)}…，实际 ${actual.take(16)}…")
                }
            }
            val description = meta.optString("description", "").trim()

            staging.mkdirs()
            copyDir(packageRoot, staging)
            val targetDir = installedDir(app, kind, id)
            targetDir.parentFile?.mkdirs()
            if (targetDir.exists() && !targetDir.deleteRecursively()) {
                return fail("无法覆盖已安装的 ${kindLabelOf(kind)} 后端（请先在设置里卸载）")
            }
            if (!staging.renameTo(targetDir)) {
                copyDir(staging, targetDir)
                staging.deleteRecursively()
            }
            // Training executables must be executable; zips do not carry unix modes
            // through ZipInputStream, so chmod the entry (and anything in bin/).
            if (kind == KIND_FINETUNE) {
                val executable = if (entry.isNotBlank()) listOf(File(targetDir, entry)) else listOf()
                val binFiles = File(targetDir, "bin").let { bin ->
                    if (bin.isDirectory) bin.listFiles()?.filter { it.isFile }.orEmpty() else emptyList()
                }
                (executable + binFiles).forEach { runCatching { makeExecutable(it) } }
            }
            Result.success(
                OptionalBackend(
                    id = id,
                    kind = kind,
                    name = name,
                    version = version,
                    abi = abiRaw,
                    installed = true,
                    dir = targetDir.absolutePath,
                    entry = entry,
                    description = description,
                )
            )
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(friendlyMessage(t)))
        } finally {
            runCatching { if (tmp.exists()) tmp.deleteRecursively() }
            runCatching { if (staging.exists()) staging.deleteRecursively() }
        }
    }

    // ----------------------------------------------------------------- uninstall

    /** Removes the installed package with [id] (across kinds). Returns true when gone. */
    fun uninstall(context: Context, id: String): Boolean {
        val app = context.applicationContext
        val found = findInstalled(app, id) ?: return false
        val dir = File(found.dir)
        val deleted = !dir.exists() || dir.deleteRecursively()
        // drop an empty <kind> directory so list() stays clean
        val kindDir = kindRoot(app, found.kind)
        if (kindDir.listFiles()?.isEmpty() == true) runCatching { kindDir.delete() }
        return deleted || !dir.exists()
    }

    // --------------------------------------------------------------- internals

    private const val ENGINE_JSON = "engine.json"

    private fun fail(message: String): Result<OptionalBackend> =
        Result.failure(IllegalStateException(message))

    private fun kindLabelOf(kind: String): String = when (kind) {
        KIND_FINETUNE -> "微调"
        KIND_CREATION -> "画图 / 创作"
        KIND_INFERENCE -> "推理"
        else -> kind
    }

    private fun parseEngineJson(file: File): JSONObject? = runCatching {
        JSONObject(file.readText(Charsets.UTF_8))
    }.getOrNull()

    private fun readBackend(dir: File): OptionalBackend? {
        val metaFile = File(dir, ENGINE_JSON)
        if (!metaFile.isFile) return null
        val meta = parseEngineJson(metaFile) ?: return null
        val kind = meta.optString("kind", "").trim().lowercase()
        if (kind !in KINDS) return null
        val name = meta.optString("name", "").trim().ifBlank { dir.name }
        return OptionalBackend(
            id = meta.optString("id", "").trim().lowercase().ifBlank { dir.name },
            kind = kind,
            name = name,
            version = meta.optString("version", "").trim().ifBlank { "1.0.0" },
            abi = meta.optString("abi", "").trim(),
            installed = true,
            dir = dir.absolutePath,
            entry = meta.optString("entry", "").trim(),
            description = meta.optString("description", "").trim(),
        )
    }

    private fun findPackageRoot(tmp: File): File? {
        if (File(tmp, ENGINE_JSON).isFile) return tmp
        val depth1 = tmp.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
        for (dir in depth1.sortedBy { it.name }) {
            if (File(dir, ENGINE_JSON).isFile) return dir
            val depth2 = dir.listFiles { f -> f.isDirectory && !f.name.startsWith(".") }.orEmpty()
            for (sub in depth2.sortedBy { it.name }) {
                if (File(sub, ENGINE_JSON).isFile) return sub
            }
        }
        return null
    }

    /** Extracts every safe entry below [dest]; rejects traversal / oversized archives. */
    private fun extract(input: InputStream, dest: File) {
        var total = 0L
        var entries = 0
        val destCanonical = dest.canonicalFile
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (++entries > MAX_ENTRIES) throw IllegalStateException("zip 条目过多（> $MAX_ENTRIES）")
                val name = entry.name
                if (name.startsWith("/") || name.startsWith("\\")) {
                    throw IllegalStateException("zip 路径非法：$name")
                }
                val raw = name.replace('\\', '/')
                if (raw.isEmpty()) continue
                if (entry.isDirectory || raw.endsWith("/")) continue
                if (!isSafeRelativePath(raw)) throw IllegalStateException("zip 路径非法：$name")
                val out = File(dest, raw)
                if (!out.canonicalFile.path.startsWith(destCanonical.path + File.separator)) {
                    throw IllegalStateException("zip 路径越界：${entry.name}")
                }
                out.parentFile?.mkdirs()
                var written = 0L
                out.outputStream().buffered().use { os ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        val read = zip.read(buffer)
                        if (read <= 0) break
                        written += read
                        total += read
                        if (total > MAX_TOTAL_BYTES) throw IllegalStateException("可选引擎包解压后超过 4 GiB")
                        os.write(buffer, 0, read)
                    }
                }
                if (written == 0L && entry.size > 0L) {
                    throw IllegalStateException("zip 条目读取失败：${entry.name}")
                }
                zip.closeEntry()
            }
        }
    }

    private fun isSafeRelativePath(path: String): Boolean {
        val normalized = path.replace('\\', '/').trim()
        if (normalized.isBlank() || normalized.startsWith("/")) return false
        if (normalized.contains(':')) return false
        val parts = normalized.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) return false
        if (normalized.contains("../")) return false
        return true
    }

    private fun copyDir(src: File, dst: File) {
        src.walkTopDown().forEach { f ->
            val target = File(dst, f.relativeTo(src).path)
            if (f.isDirectory) {
                target.mkdirs()
            } else {
                target.parentFile?.mkdirs()
                f.copyTo(target, overwrite = true)
            }
        }
    }

    private fun makeExecutable(file: File) {
        if (!file.isFile) return
        file.setReadable(true, true)
        file.setExecutable(true, true)
    }

    // ---------------------------------------------------------------- device/ABI

    private fun deviceAbiLabel(): String = Build.SUPPORTED_ABIS.firstOrNull() ?: "未知"

    private fun abiMatchesDevice(abiRaw: String): Boolean {
        val supported = Build.SUPPORTED_ABIS.map { it.lowercase() }
        val wanted = abiRaw.lowercase()
            .split(',', ';', ' ', '/', '|')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        if (wanted.isEmpty()) return false
        if (wanted.any { it == "universal" || it == "all" || it == "*" || it == "any" }) return true
        return wanted.any { abi ->
            val canonical = when (abi) {
                "arm64" -> "arm64-v8a"
                "arm32", "arm" -> "armeabi-v7a"
                "x64" -> "x86_64"
                else -> abi
            }
            canonical in supported
        }
    }

    // ---------------------------------------------------------------- versions

    /** Numeric-aware compare: returns > 0 when [a] is newer than [b]. */
    internal fun compareVersions(a: String, b: String): Int {
        fun parse(value: String): List<Int> =
            value.split('.', '-', '_', '+')
                .map { part -> part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0 }
        val left = parse(a)
        val right = parse(b)
        val size = maxOf(left.size, right.size)
        for (i in 0 until size) {
            val diff = (left.getOrElse(i) { 0 }) - (right.getOrElse(i) { 0 })
            if (diff != 0) return diff
        }
        return 0
    }

    private fun deriveId(kind: String, name: String, version: String): String {
        val slug = buildString {
            for (ch in name.lowercase()) {
                if (ch in 'a'..'z' || ch in '0'..'9') append(ch) else append('-')
            }
        }.trim('-').replace(Regex("-+"), "-").take(MAX_ID_LEN - kind.length - 1)
        if (slug.isNotEmpty()) return "$kind-$slug"
        val hash = Integer.toHexString((name + ":" + version).hashCode())
        return "$kind-$hash"
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun friendlyMessage(t: Throwable): String {
        val raw = t.message?.trim().orEmpty()
        return when {
            raw.isEmpty() -> "导入可选引擎失败（${t.javaClass.simpleName}）"
            t is SecurityException -> "没有读取该 zip 的权限"
            else -> raw
        }
    }
}
