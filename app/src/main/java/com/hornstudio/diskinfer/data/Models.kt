package com.hornstudio.diskinfer.data

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.snapshotFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.util.UUID

data class ModelEntry(
    val id: String,
    val displayName: String,
    val path: String,
    val sizeBytes: Long,
    val arch: String,
    val iconKey: String?,   // asset name without .svg, null -> letter icon
    val addedAt: Long,
    val kind: String = KIND_GGUF,          // gguf | vision (mmproj)
    val visionTowerId: String? = null,     // GGUF -> selected vision tower entry
    val visionTowerPath: String? = null,   // resolved mmproj path for the engine
    val supportsThinking: Boolean = false, // model's chat template can toggle thinking
    val metadataChecked: Boolean = false,   // chat template / vision metadata scanned
    // split GGUF (-00001-of-0000N.gguf): path points at the first shard, all
    // shards stay next to it and the native loader discovers them itself
    val shardCount: Int = 1,
    val shardPaths: List<String> = emptyList(),
    // remote shard model: the local path is a sparse header file, the range URL
    // is served through the in-app localhost proxy while the engine runs
    val remoteRangeUrl: String = "",
    val remoteManifestUrl: String = "",
    val remoteAuth: String = "",         // "Basic ..." sent to the remote source
    val remoteHeaderBytes: Long = 0,
    // desktop remote connection: one Range URL per GGUF shard, in loader order
    val remoteShardUrls: List<String> = emptyList(),
) {
    val isVision: Boolean get() = kind == KIND_VISION

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("displayName", displayName)
        put("path", path)
        put("sizeBytes", sizeBytes)
        put("arch", arch)
        put("iconKey", iconKey ?: JSONObject.NULL)
        put("addedAt", addedAt)
        put("kind", kind)
        put("visionTowerId", visionTowerId ?: JSONObject.NULL)
        put("visionTowerPath", visionTowerPath ?: JSONObject.NULL)
        put("supportsThinking", supportsThinking)
        put("metadataChecked", metadataChecked)
        put("shardCount", shardCount)
        put("shardPaths", JSONArray().apply { shardPaths.forEach { put(it) } })
        put("remoteRangeUrl", remoteRangeUrl)
        put("remoteManifestUrl", remoteManifestUrl)
        put("remoteAuth", remoteAuth)
        put("remoteHeaderBytes", remoteHeaderBytes)
        put("remoteShardUrls", JSONArray().apply { remoteShardUrls.forEach { put(it) } })
    }

    companion object {
        const val KIND_GGUF = "gguf"
        const val KIND_VISION = "vision"

        fun fromJson(o: JSONObject) = ModelEntry(
            id = o.optString("id"),
            displayName = o.optString("displayName"),
            path = o.optString("path"),
            sizeBytes = o.optLong("sizeBytes"),
            arch = o.optString("arch"),
            iconKey = if (o.isNull("iconKey")) null else o.optString("iconKey").ifEmpty { null },
            addedAt = o.optLong("addedAt"),
            kind = o.optString("kind", KIND_GGUF).ifBlank { KIND_GGUF },
            visionTowerId = if (o.isNull("visionTowerId")) null else o.optString("visionTowerId").ifEmpty { null },
            visionTowerPath = if (o.isNull("visionTowerPath")) null else o.optString("visionTowerPath").ifEmpty { null },
            supportsThinking = o.optBoolean("supportsThinking", false),
            metadataChecked = o.optBoolean("metadataChecked", false),
            shardCount = o.optInt("shardCount", 1),
            shardPaths = o.optJSONArray("shardPaths")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it)?.takeIf { s -> s.isNotBlank() } }
            } ?: emptyList(),
            remoteRangeUrl = o.optString("remoteRangeUrl", ""),
            remoteManifestUrl = o.optString("remoteManifestUrl", ""),
            remoteAuth = o.optString("remoteAuth", ""),
            remoteHeaderBytes = o.optLong("remoteHeaderBytes", 0),
            remoteShardUrls = o.optJSONArray("remoteShardUrls")?.let { arr ->
                (0 until arr.length()).map { arr.optString(it) }.filter { it.isNotBlank() }
            } ?: emptyList(),
        )
    }
}

data class GgufMeta(
    val architecture: String,
    val name: String?,
    val chatTemplate: String? = null,
    val hasVision: Boolean = false,
    val splitNo: Int = 0,
    val splitCount: Int = 0,
)

object Gguf {
    fun read(file: File): GgufMeta? {
        if (!file.isFile || file.length() < 32) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val buf = ByteArray(4)
                raf.readFully(buf)
                if (buf[0] != 'G'.code.toByte() || buf[1] != 'G'.code.toByte() ||
                    buf[2] != 'U'.code.toByte() || buf[3] != 'F'.code.toByte()
                ) {
                    return null
                }
                val version = readU32(raf)
                if (version < 2 || version > 3) return null
                readU64(raf)                 // tensor count
                val nKv = readU64(raf)
                if (nKv <= 0 || nKv > 8192) return null

                var arch: String? = null
                var name: String? = null
                var chatTemplate: String? = null
                var vision = false
                var splitNo = 0
                var splitCount = 0
                var i = 0L
                while (i < nKv) {
                    val key = readString(raf) ?: return@use null
                    val type = readU32(raf)
                    when {
                        key == "general.architecture" && type == 8 -> {
                            arch = readString(raf)
                            if (arch.equals("clip", true)) vision = true
                        }
                        key == "general.name" && type == 8 -> name = readString(raf)
                        key == "tokenizer.chat_template" && type == 8 -> chatTemplate = readString(raf)
                        (key == "split.no" || key == "split.count") && (type == 4 || type == 5) -> {
                            val v = readU32(raf)
                            if (key == "split.no") splitNo = v else splitCount = v
                        }
                        key.startsWith("clip.") -> {
                            vision = true
                            skipValue(raf, type)
                        }
                        else -> skipValue(raf, type)
                    }
                    i++
                }
                if (arch.isNullOrBlank()) arch = if (vision) "clip" else null
                if (arch.isNullOrBlank()) null else GgufMeta(arch, name, chatTemplate, vision, splitNo, splitCount)
            }
        } catch (_: Exception) {
            null
        }
    }
    private fun readU32(raf: RandomAccessFile): Int {
        val b = ByteArray(4)
        raf.readFully(b)
        return (b[0].toInt() and 0xff) or
            ((b[1].toInt() and 0xff) shl 8) or
            ((b[2].toInt() and 0xff) shl 16) or
            ((b[3].toInt() and 0xff) shl 24)
    }

    private fun readU64(raf: RandomAccessFile): Long {
        val b = ByteArray(8)
        raf.readFully(b)
        var v = 0L
        for (i in 7 downTo 0) {
            v = (v shl 8) or (b[i].toLong() and 0xff)
        }
        return v
    }

    private fun readString(raf: RandomAccessFile): String? {
        val n = readU64(raf)
        if (n < 0 || n > 1 shl 20) return null
        val b = ByteArray(n.toInt())
        raf.readFully(b)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun skipValue(raf: RandomAccessFile, type: Int) {
        when (type) {
            0, 1 -> raf.skipBytes(1)
            2, 3 -> raf.skipBytes(2)
            4, 5, 6 -> raf.skipBytes(4)
            7 -> raf.skipBytes(1)
            8 -> {
                val n = readU64(raf)
                if (n < 0) throw IllegalStateException("bad string length")
                raf.skipBytes(n.toInt())
            }
            9 -> {
                val itemType = readU32(raf)
                val count = readU64(raf)
                if (count < 0 || count > 1 shl 26) throw IllegalStateException("bad array length")
                for (i in 0 until count) skipValue(raf, itemType)
            }
            10, 11, 12 -> raf.skipBytes(8)
            else -> throw IllegalStateException("unknown gguf type $type")
        }
    }
}

/** maps the GGUF architecture / file name to a bundled brand icon */
fun iconKeyFor(arch: String, name: String): String? {
    val a = arch.lowercase()
    val n = name.lowercase()
    fun has(vararg keys: String) = keys.any { a.contains(it) || n.contains(it) }
    return when {
        has("qwen", "qwq", "qvq") -> "qwen-color"
        has("chatglm", "glm") -> "zhipu-color"
        has("hunyuan", "hunyuan") -> "hunyuan-color"
        n.startsWith("hy") || a.startsWith("hy") -> "hunyuan-color"
        has("deepseek") -> "deepseek-color"
        has("llama", "meta", "codellama") -> "meta-color"
        has("gemma") -> "gemma-color"
        has("mistral", "mixtral", "magistral") -> "mistral-color"
        has("kimi", "moonshot") -> "kimi-color"
        has("minimax") -> "minimax-color"
        has("nanbeige") -> "nanbeige-color"
        has("internlm") -> "internlm-color"
        has("stepfun", "step-") -> "stepfun-color"
        has("gemini") -> "gemini-color"
        has("claude", "anthropic") -> "claude-color"
        has("openai", "gpt-", "chatgpt") -> "openai"
        has("grok", "xai") -> "grok"
        has("doubao", "bytedance", "seed-oss") -> "doubao-color"
        has("longcat") -> "longcat-color"
        has("xiaomi", "mimo") -> "xiaomimimo"
        has("nvidia", "nemotron") -> "nvidia-color"
        has("cohere", "command-r") -> "cohere-color"
        has("perplexity", "pplx") -> "perplexity-color"
        has("ollama") -> "ollama"
        else -> null
    }
}

object ModelFiles {
    /** best-effort: turn a SAF/content URI into a real filesystem path the native engine can open */
    fun resolvePath(context: Context, uri: Uri): String? {
        if (uri.scheme == "file") {
            uri.path?.let { p ->
                val f = File(p)
                if (f.canRead()) return p
            }
        }
        // 1) external storage provider id -> /storage/emulated/0/... or /storage/XXXX-XXXX/...
        try {
            if (uri.authority == "com.android.externalstorage.documents") {
                val docId = DocumentsContract.getDocumentId(uri)
                val parts = docId.split(":", limit = 2)
                if (parts.size == 2) {
                    val root = if (parts[0].equals("primary", true)) {
                        Environment.getExternalStorageDirectory().absolutePath
                    } else {
                        "/storage/${parts[0]}"
                    }
                    val f = File(root, parts[1])
                    if (f.canRead()) return f.absolutePath
                }
            }
        } catch (_: Exception) {
        }
        // 2) DATA column (legacy / all-files-access devices)
        try {
            val proj = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    val size = if (c.columnCount > 1) c.getLong(1) else 0L
                    scanFor(name, size)?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        try {
            @Suppress("DEPRECATION")
            val dataCol = android.provider.MediaStore.MediaColumns.DATA
            context.contentResolver.query(uri, arrayOf(dataCol), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val p = c.getString(0)
                    if (p != null && File(p).canRead()) return p
                }
            }
        } catch (_: Exception) {
        }
        // 3) brute-force scan of the usual model folders (requires all-files access on 11+)
        try {
            val proj = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            context.contentResolver.query(uri, proj, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val name = c.getString(0)
                    val size = if (c.columnCount > 1) c.getLong(1) else 0L
                    scanFor(name, size)?.let { return it }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    fun scanFor(name: String?, size: Long?): String? {
        if (name.isNullOrBlank()) return null
        val roots = mutableListOf<File>()
        roots.add(Environment.getExternalStorageDirectory())
        roots.add(File("/storage/emulated/0"))
        val result = ArrayList<String>()
        for (root in roots) {
            if (!root.canRead()) continue
            findInDir(root, name, size, 0, 3, result)
            if (result.isNotEmpty()) return result[0]
        }
        return null
    }

    private fun findInDir(dir: File, name: String, size: Long?, depth: Int, maxDepth: Int, out: MutableList<String>) {
        if (out.isNotEmpty() || depth > maxDepth) return
        val children = try {
            dir.listFiles() ?: return
        } catch (_: Exception) {
            return
        }
        for (f in children) {
            if (f.isFile) {
                if (f.name.equals(name, ignoreCase = true) && (size == null || size <= 0L || f.length() == size)) {
                    out.add(f.absolutePath)
                    return
                }
            }
        }
        if (depth == maxDepth) return
        for (f in children) {
            if (f.isDirectory && !f.name.startsWith(".")) {
                findInDir(f, name, size, depth + 1, maxDepth, out)
                if (out.isNotEmpty()) return
            }
        }
    }

    fun copyToAppModels(context: Context, uri: Uri, displayName: String): String? {
        return try {
            val dir = File(context.filesDir, "models").apply { mkdirs() }
            val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "model.gguf" }
            val target = File(dir, safeName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                target.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
            } ?: return null
            target.absolutePath
        } catch (_: Exception) {
            null
        }
    }

    fun displayNameOf(context: Context, uri: Uri): String {
        try {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "model.gguf"
            }
        } catch (_: Exception) {
        }
        return uri.lastPathSegment ?: "model.gguf"
    }
}

/**
 * Split GGUF naming used by llama.cpp: `<stem>-00001-of-0000N.gguf`.
 * The native loader auto-discovers the numbered siblings from the first shard,
 * so a shard set is represented by one model entry pointing at shard 1.
 */
object GgufSplit {
    private val SHARD_RE = Regex("""^(.*)-(\d{5})-of-(\d{5})\.gguf$""", RegexOption.IGNORE_CASE)

    data class Info(val prefix: String, val index: Int, val count: Int)

    fun parse(fileName: String): Info? {
        val m = SHARD_RE.matchEntire(fileName) ?: return null
        val index = m.groupValues[2].toIntOrNull() ?: return null
        val count = m.groupValues[3].toIntOrNull() ?: return null
        if (index <= 0 || count <= 0 || index > count) return null
        return Info(m.groupValues[1], index, count)
    }

    fun shardName(prefix: String, index: Int, count: Int): String =
        "%s-%05d-of-%05d.gguf".format(prefix, index, count)

    /** first shard for the set that [file] belongs to (null when it is not split) */
    fun firstShard(file: File): File? {
        val info = parse(file.name) ?: return null
        val first = File(file.parentFile ?: return null, shardName(info.prefix, 1, info.count))
        return first.takeIf { it.isFile }
    }

    /** all shards 1..count for the set starting at [firstShard] */
    fun siblings(firstShard: File, count: Int): List<File>? {
        val info = parse(firstShard.name) ?: return null
        val dir = firstShard.parentFile ?: return null
        val names = dir.list()?.toHashSet() ?: return null
        val out = ArrayList<File>(count)
        for (i in 1..count) {
            val name = shardName(info.prefix, i, count)
            if (name !in names) return null
            val f = File(dir, name)
            if (!f.isFile) return null
            out.add(f)
        }
        return out
    }
}

class ModelsRepository(context: Context) {
    private val appContext = context.applicationContext
    private val file = File(appContext.filesDir, "models.json")

    val models = mutableStateListOf<ModelEntry>()

    init {
        load()
    }

    private fun load() {
        if (!file.exists()) return
        try {
            val arr = JSONArray(file.readText())
            val list = ArrayList<ModelEntry>()
            for (i in 0 until arr.length()) list.add(ModelEntry.fromJson(arr.getJSONObject(i)))
            var migrated = false
            val checked = list.map { m ->
                if (m.metadataChecked) return@map m
                val f = File(m.path)
                val meta = if (f.isFile) Gguf.read(f) else null
                migrated = true
                if (meta == null) {
                    m.copy(metadataChecked = true)
                } else {
                    val isVision = meta.hasVision || m.path.contains("mmproj", true)
                    m.copy(
                        kind = if (isVision) ModelEntry.KIND_VISION else m.kind,
                        supportsThinking = !isVision && supportsThinkingTemplate(meta.chatTemplate),
                        metadataChecked = true,
                    )
                }
            }
            models.clear()
            models.addAll(checked)
            if (migrated) save()
        } catch (_: Exception) {
        }
    }

    fun save() {
        try {
            val arr = JSONArray()
            for (m in models) arr.put(m.toJson())
            file.writeText(arr.toString())
        } catch (_: Exception) {
        }
    }

    fun rename(id: String, newName: String): ModelEntry? {
        val idx = models.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val name = newName.trim()
        if (name.isEmpty()) return models[idx]
        val updated = models[idx].copy(displayName = name)
        models[idx] = updated
        save()
        return updated
    }

    fun addFromPath(path: String): ModelEntry? {
        val f = File(path)
        if (!f.isFile) return null
        // Split GGUF: any shard maps to the same entry, anchored at shard 1.
        val splitInfo = GgufSplit.parse(f.name)
        val firstShard = GgufSplit.firstShard(f)
        val shards = firstShard?.let { first ->
            GgufSplit.siblings(first, splitInfo?.count ?: 0)
        }
        val canonical = if (splitInfo != null && shards != null && shards.isNotEmpty()) shards[0] else f
        val canonicalPath = canonical.absolutePath
        if (models.any { it.path == canonicalPath }) return models.first { it.path == canonicalPath }
        if (shards != null) {
            models.firstOrNull { it.shardPaths.contains(path) || it.shardPaths.contains(canonicalPath) }
                ?.let { return it }
        }
        val meta = Gguf.read(canonical)
        val arch = meta?.architecture ?: ""
        val kind = if (meta?.hasVision == true || arch.equals("clip", true) ||
            canonical.name.contains("mmproj", true)
        ) ModelEntry.KIND_VISION else ModelEntry.KIND_GGUF
        val isSplit = shards != null && shards.size > 1
        val stem = if (isSplit) (splitInfo?.prefix ?: canonical.nameWithoutExtension) else canonical.nameWithoutExtension
        val display = if (kind == ModelEntry.KIND_VISION) {
            canonical.nameWithoutExtension
        } else if (isSplit) {
            meta?.name?.takeIf { it.isNotBlank() }?.let { "$it ($stem)" } ?: stem
        } else {
            meta?.name?.takeIf { it.isNotBlank() }?.let { "$it (${canonical.name})" } ?: stem
        }
        val entry = ModelEntry(
            id = UUID.randomUUID().toString(),
            displayName = display,
            path = canonicalPath,
            sizeBytes = if (isSplit) shards!!.sumOf { it.length() } else canonical.length(),
            arch = arch.ifBlank { if (kind == ModelEntry.KIND_VISION) "clip" else "unknown" },
            iconKey = if (kind == ModelEntry.KIND_VISION) null else iconKeyFor(arch, canonical.name),
            addedAt = System.currentTimeMillis(),
            kind = kind,
            supportsThinking = kind == ModelEntry.KIND_GGUF && supportsThinkingTemplate(meta?.chatTemplate),
            metadataChecked = true,
            shardCount = if (isSplit) shards!!.size else 1,
            shardPaths = if (isSplit) shards!!.map { it.absolutePath } else emptyList(),
        )
        models.add(entry)
        save()
        return entry
    }

    fun addEntry(entry: ModelEntry): ModelEntry {
        models.removeAll { it.id == entry.id || (it.path == entry.path && entry.path.isNotBlank()) }
        models.add(entry)
        save()
        return entry
    }

    private fun supportsThinkingTemplate(template: String?): Boolean {
        if (template.isNullOrBlank()) return false
        val t = template.lowercase()
        return t.contains("enable_thinking") || t.contains("thinking") || t.contains("think")
    }

    /** associate (or clear) the vision tower used by a GGUF model */
    fun setVisionTower(ggufId: String, towerId: String?) {
        val idx = models.indexOfFirst { it.id == ggufId && !it.isVision }
        if (idx < 0) return
        val tower = towerId?.let { id -> models.firstOrNull { it.id == id && it.isVision } }
        models[idx] = models[idx].copy(visionTowerId = tower?.id, visionTowerPath = tower?.path)
        save()
    }

    fun ggufModels(): List<ModelEntry> = models.filter { !it.isVision }
    fun visionModels(): List<ModelEntry> = models.filter { it.isVision }

    fun remove(id: String) {
        models.removeAll { it.id == id }
        val cleared = models.map { m ->
            if (m.visionTowerId == id) m.copy(visionTowerId = null, visionTowerPath = null) else m
        }
        models.clear()
        models.addAll(cleared)
        save()
    }

    fun find(id: String?): ModelEntry? = models.firstOrNull { it.id == id }

    companion object {
        fun formatSize(bytes: Long): String {
            val mib = bytes / 1024.0 / 1024.0
            return if (mib >= 1024) String.format("%.2f GiB", mib / 1024.0) else String.format("%.0f MiB", mib)
        }
    }
}
