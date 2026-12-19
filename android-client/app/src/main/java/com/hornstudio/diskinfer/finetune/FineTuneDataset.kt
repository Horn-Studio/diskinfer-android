package com.hornstudio.diskinfer.finetune

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DatasetFormat(val label: String, val jsonLines: Boolean = false) {
    CHAT_JSONL("ChatML JSONL", jsonLines = true),
    SHAREGPT_JSONL("ShareGPT JSONL", jsonLines = true),
    ALPACA_JSONL("Alpaca JSONL", jsonLines = true),
    PLAIN_TEXT("纯文本"),
    UNKNOWN("未知"),
}


/**
 * Result of looking at a dataset file. `examples` counts non-empty JSONL records
 * (chat format) or non-empty lines (plain text). Counting stops after
 * [FineTuneDatasetStore.MAX_SCAN_LINES] records so huge files stay cheap to inspect.
 */
data class DatasetInfo(
    val path: String,
    val name: String,
    val bytes: Long,
    val examples: Int,
    val format: DatasetFormat,
    val sample: String = "",
    val truncated: Boolean = false,
    val error: String? = null,
) {
    val isValid: Boolean get() = error == null && examples > 0 && format != DatasetFormat.UNKNOWN

    val sizeText: String
        get() = when {
            bytes >= 1024L * 1024L -> String.format("%.2f MiB", bytes / 1024.0 / 1024.0)
            bytes >= 1024L -> String.format("%.0f KiB", bytes / 1024.0)
            else -> "$bytes B"
        }

    val summary: String
        get() = buildString {
            append(format.label)
            append(" · ")
            append(examples)
            append(if (format == DatasetFormat.PLAIN_TEXT) " 行" else " 条")
            append(" · ")
            append(sizeText)
            if (truncated) append(" · 仅统计前 $MAX_SCAN_LINES 条")
        }

    companion object {
        const val MAX_SCAN_LINES = 50_000
    }
}

/**
 * Dataset inbox for the fine-tune screen.
 *
 * SAF URIs are copied into the app private directory because the training binary is
 * a native child process: it cannot read a content:// URI and it cannot open files
 * inside another app's sandbox.
 */
object FineTuneDatasetStore {

    private const val MAX_IMPORT_BYTES = 256L * 1024L * 1024L
    private const val PEEK_BYTES = 64 * 1024

    fun datasetsDir(context: Context): File =
        File(context.filesDir, "finetune/datasets").apply { mkdirs() }

    fun list(context: Context): List<DatasetInfo> {
        val dir = datasetsDir(context)
        val files = dir.listFiles { f -> f.isFile } ?: return emptyList()
        return files.sortedByDescending { it.lastModified() }.map { inspect(it) }
    }

    fun inspect(file: File): DatasetInfo {
        if (!file.isFile) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = 0,
                examples = 0,
                format = DatasetFormat.UNKNOWN,
                error = "文件不存在或无法读取",
            )
        }
        val bytes = file.length()
        val prefix = runCatching { readPrefix(file, PEEK_BYTES) }.getOrDefault("")
        val format = detectFormat(prefix)
        var examples = 0
        var truncated = false
        var firstBadLine = -1
        var checkedLines = 0
        try {
            file.bufferedReader().use { reader ->
                var lineNo = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    lineNo++
                    val text = line.trim()
                    if (text.isEmpty()) continue
                    if (format.jsonLines && checkedLines < 200) {
                        checkedLines++
                        val ok = runCatching { JSONObject(text.removePrefix("\uFEFF")) }.isSuccess
                        if (!ok) {
                            if (firstBadLine < 0) firstBadLine = lineNo
                        }
                    }
                    examples++
                    if (examples >= DatasetInfo.MAX_SCAN_LINES) {
                        truncated = reader.readLine() != null
                        break
                    }
                }
            }
        } catch (t: Throwable) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = bytes,
                examples = examples,
                format = format,
                error = "读取失败：${t.message ?: "未知错误"}",
            )
        }

        if (bytes < 2L) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = bytes,
                examples = 0,
                format = format,
                error = "数据集为空",
            )
        }
        if (format == DatasetFormat.UNKNOWN) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = bytes,
                examples = examples,
                format = format,
                error = "无法识别数据集格式（支持 ChatML / ShareGPT / Alpaca JSONL 或纯文本）",
            )
        }
        if (format.jsonLines && firstBadLine > 0) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = bytes,
                examples = examples,
                format = format,
                error = "第 $firstBadLine 行不是有效 JSON",
            )
        }
        if (examples == 0) {
            return DatasetInfo(
                path = file.absolutePath,
                name = file.name,
                bytes = bytes,
                examples = 0,
                format = format,
                error = "数据集中没有有效样本",
            )
        }
        return DatasetInfo(
            path = file.absolutePath,
            name = file.name,
            bytes = bytes,
            examples = examples,
            format = format,
            sample = firstSample(prefix, format),
            truncated = truncated,
        )
    }

    fun importFromUri(context: Context, uri: Uri): Result<DatasetInfo> {
        val display = displayNameOf(context, uri) ?: "dataset.jsonl"
        val safe = sanitize(display)
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val target = File(datasetsDir(context), "${safe.substringBeforeLast('.')}_$stamp.${safe.substringAfterLast('.', "jsonl")}")
        return try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return Result.failure(IllegalStateException("无法打开所选文件"))
            var copied = 0L
            input.use { ins ->
                target.outputStream().buffered().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        copied += n
                        if (copied > MAX_IMPORT_BYTES) {
                            out.flush()
                            target.delete()
                            return Result.failure(
                                IllegalStateException("数据集超过 ${MAX_IMPORT_BYTES / 1024 / 1024} MiB")
                            )
                        }
                        out.write(buf, 0, n)
                    }
                }
            }
            if (copied == 0L) {
                target.delete()
                return Result.failure(IllegalStateException("所选文件为空"))
            }
            val info = inspect(target)
            if (!info.isValid) {
                target.delete()
                return Result.failure(IllegalStateException(info.error ?: "数据集不可用"))
            }
            Result.success(info)
        } catch (t: Throwable) {
            runCatching { if (target.isFile) target.delete() }
            Result.failure(IllegalStateException(t.message ?: "导入数据集失败"))
        }
    }

    /**
     * Converts ShareGPT / Alpaca JSONL to the ChatML JSONL that the bundled
     * qvac trainer understands. ChatML and plain text are returned unchanged.
     */
    fun prepareForTraining(info: DatasetInfo, outDir: File): Result<File> {
        val source = File(info.path)
        if (!source.isFile) return Result.failure(IllegalStateException("数据集文件不存在"))
        if (info.format == DatasetFormat.CHAT_JSONL || info.format == DatasetFormat.PLAIN_TEXT) {
            return Result.success(source)
        }
        if (!info.format.jsonLines) {
            return Result.failure(IllegalStateException("该格式不能转换为 ChatML：${info.format.label}"))
        }
        outDir.mkdirs()
        val target = File(outDir, "dataset-chatml.jsonl")
        return try {
            target.bufferedWriter(Charsets.UTF_8).use { out ->
                source.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    lines.forEach { line ->
                        val text = line.trim()
                        if (text.isEmpty()) return@forEach
                        val root = JSONObject(text.removePrefix("\uFEFF"))
                        val messages = ArrayList<JSONObject>()
                        when (info.format) {
                            DatasetFormat.SHAREGPT_JSONL -> {
                                fun add(role: String, content: String) {
                                    if (content.isBlank()) return
                                    messages.add(JSONObject().put("role", role).put("content", content))
                                }
                                val system = root.optString("system", "").trim()
                                if (system.isNotEmpty()) add("system", system)
                                val conv = root.optJSONArray("conversations")
                                if (conv != null) {
                                    for (i in 0 until conv.length()) {
                                        val turn = conv.optJSONObject(i) ?: continue
                                        val from = turn.optString("from", turn.optString("role", ""))
                                        val value = turn.optString("value", turn.optString("content", ""))
                                        val role = when (from.lowercase()) {
                                            "system" -> "system"
                                            "human", "user" -> "user"
                                            "gpt", "assistant", "bot" -> "assistant"
                                            else -> "user"
                                        }
                                        add(role, value)
                                    }
                                }
                            }
                            DatasetFormat.ALPACA_JSONL -> {
                                val system = root.optString("system", "").trim()
                                if (system.isNotEmpty()) messages.add(JSONObject().put("role", "system").put("content", system))
                                val instruction = root.optString("instruction", "").trim()
                                val input = root.optString("input", "").trim()
                                val user = if (input.isBlank()) instruction else instruction + "\n\n" + input
                                val output = root.optString("output", "").trim()
                                if (user.isNotBlank()) messages.add(JSONObject().put("role", "user").put("content", user))
                                if (output.isNotBlank()) messages.add(JSONObject().put("role", "assistant").put("content", output))
                            }
                            else -> Unit
                        }
                        if (messages.any { it.optString("role") == "assistant" }) {
                            out.write(JSONObject().put("messages", org.json.JSONArray(messages)).toString())
                            out.newLine()
                        }
                    }
                }
            }
            Result.success(target)
        } catch (t: Throwable) {
            runCatching { target.delete() }
            Result.failure(IllegalStateException("转换数据集失败：${t.message ?: "格式错误"}"))
        }
    }

    /**
     * A small, real ChatML dataset that ships with the app so the picker and the
     * trainer can be exercised without hunting for data. It is ordinary training
     * data, not a simulated run.
     */
    fun ensureSample(context: Context): DatasetInfo {
        val file = File(datasetsDir(context), "sample-chat.jsonl")
        if (!file.isFile || file.length() == 0L) {
            runCatching { file.writeText(SAMPLE_JSONL, Charsets.UTF_8) }
        }
        return inspect(file)
    }

    fun delete(file: File): Boolean = runCatching { file.delete() }.getOrDefault(false)

    // ------------------------------------------------------------------- internals

    private fun readPrefix(file: File, maxBytes: Int): String {
        file.inputStream().use { ins ->
            val buf = ByteArray(maxBytes)
            var read = 0
            while (read < maxBytes) {
                val n = ins.read(buf, read, maxBytes - read)
                if (n <= 0) break
                read += n
            }
            return String(buf, 0, read, Charsets.UTF_8)
        }
    }

    private fun detectFormat(prefix: String): DatasetFormat {
        val first = prefix.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            ?: return DatasetFormat.UNKNOWN
        val body = first.removePrefix("\uFEFF")
        return when {
            body.startsWith("{") && prefix.contains("\"messages\"") -> DatasetFormat.CHAT_JSONL
            body.startsWith("{") && prefix.contains("\"conversations\"") -> DatasetFormat.SHAREGPT_JSONL
            body.startsWith("{") && prefix.contains("\"instruction\"") &&
                prefix.contains("\"output\"") -> DatasetFormat.ALPACA_JSONL
            body.startsWith("[") -> DatasetFormat.UNKNOWN
            else -> DatasetFormat.PLAIN_TEXT
        }
    }

    private fun firstSample(prefix: String, format: DatasetFormat): String {
        val line = prefix.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
        return when (format) {
            DatasetFormat.CHAT_JSONL -> runCatching {
                val obj = JSONObject(line.removePrefix("\uFEFF"))
                val messages = obj.optJSONArray("messages")
                if (messages == null || messages.length() == 0) {
                    line
                } else {
                    val last = messages.optJSONObject(messages.length() - 1)
                    val role = last?.optString("role", "") ?: ""
                    val content = last?.optString("content", "") ?: ""
                    if (content.isBlank()) line else "$role: $content"
                }
            }.getOrDefault(line)
            DatasetFormat.SHAREGPT_JSONL -> runCatching {
                val conv = JSONObject(line.removePrefix("\uFEFF")).optJSONArray("conversations")
                val last = conv?.optJSONObject((conv.length() - 1).coerceAtLeast(0))
                val role = last?.optString("from", "") ?: ""
                val value = last?.optString("value", "") ?: ""
                if (value.isBlank()) line else "$role: $value"
            }.getOrDefault(line)
            DatasetFormat.ALPACA_JSONL -> runCatching {
                val obj = JSONObject(line.removePrefix("\uFEFF"))
                val instruction = obj.optString("instruction", "")
                val output = obj.optString("output", "")
                if (output.isBlank()) line else "assistant: $output"
            }.getOrDefault(line)
            DatasetFormat.PLAIN_TEXT -> line
            DatasetFormat.UNKNOWN -> line
        }.take(180)
    }

    private fun displayNameOf(context: Context, uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun sanitize(name: String): String {
        val base = name.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_', '.')
        val withExt = if (base.contains('.')) base else "$base.jsonl"
        return withExt.takeLast(80).ifBlank { "dataset.jsonl" }
    }

    // Eight genuine ChatML records about the app's own domain (on-device inference).
    private val SAMPLE_JSONL = """
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"diskinfer 的磁盘流式推理是什么？"},{"role":"assistant","content":"推理时按计算图节点从磁盘按需读取权重，用很小的 arena 跑大模型，模型只需记录路径，不必整份载入内存。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"为什么模型不用复制进 App 目录？"},{"role":"assistant","content":"模型页只保存 GGUF 的绝对路径，引擎启动时直接读取该文件，所以换模型不需要重复拷贝。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"视觉输入需要什么条件？"},{"role":"assistant","content":"需要一个 mmproj 视觉塔文件并选择给当前 GGUF，加载时引擎会带上 --mmproj 参数，并且要打开使用聊天模板。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"targetSdk 为什么固定 28？"},{"role":"assistant","content":"Android 10 起对 targetSdk 29 以上的应用禁止执行从导入目录来的二进制，而引擎是独立可执行文件，所以固定在 28。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"LoRA 微调和全量微调有什么区别？"},{"role":"assistant","content":"LoRA 只训练低秩旁路矩阵 A 和 B，基础权重冻结，显存和可训练参数都小得多；全量微调要更新全部权重，手机上通常放不下。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"手机上训练 LoRA 需要注意什么？"},{"role":"assistant","content":"用小模型和小上下文，先 0.6B 级别试跑；注意散热和内存，训练时保持应用在前台，并适当调低 batch。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"训练日志里的 loss 说明什么？"},{"role":"assistant","content":"loss 是当前批次的交叉熵，整体应当缓慢下降；剧烈震荡通常意味着学习率过大，样本太少时也很难稳定。"}]}
{"messages":[{"role":"system","content":"你是 diskinfer-android 的本地助手，回答简短准确。"},{"role":"user","content":"LoRA 适配器怎么用来推理？"},{"role":"assistant","content":"把导出的适配器 GGUF 交给 llama.cpp 的 --lora 参数，和同一个基础模型一起加载即可。"}]}
""".trimIndent() + "\n"
}
