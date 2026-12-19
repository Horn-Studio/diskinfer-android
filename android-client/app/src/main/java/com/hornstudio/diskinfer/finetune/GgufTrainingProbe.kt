package com.hornstudio.diskinfer.finetune

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * The handful of GGUF metadata values a LoRA run needs.
 *
 * `Gguf` in data/Models.kt only reads architecture / name / chat template, and that
 * file is shared, so this is an independent reader for training specific keys.
 */
data class GgufDims(
    val architecture: String,
    val layers: Int,
    val embedding: Int,
    val feedForward: Int,
    val heads: Int,
    val kvHeads: Int,
    val contextLength: Int,
    val fileBytes: Long,
    val fileType: Int,
)

/**
 * Minimal GGUF v2/v3 metadata reader.
 *
 * Only `general.architecture`, the `<arch>.*` sizing keys and `general.file_type`
 * are materialised; tokenizer arrays and tensor data are skipped by seeking, so a
 * multi-GB model costs a few milliseconds to inspect.
 */
object GgufTrainingProbe {

    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12

    fun read(file: File): GgufDims? {
        if (!file.isFile || file.length() < 32) return null
        return try {
            RandomAccessFile(file, "r").use { raf -> parse(raf, file.length()) }
        } catch (_: Exception) {
            null
        }
    }

    private fun parse(raf: RandomAccessFile, fileBytes: Long): GgufDims? {
        val magic = ByteArray(4)
        raf.readFully(magic)
        if (magic.size != 4) return null
        if (String(magic, StandardCharsets.US_ASCII) != "GGUF") return null
        val version = readU32(raf)
        if (version < 2 || version > 3) return null
        readU64(raf) // tensor count
        val kvCount = readU64(raf)
        if (kvCount < 0 || kvCount > 200_000) return null

        var arch: String? = null
        val ints = HashMap<String, Long>()
        var i = 0L
        while (i < kvCount) {
            val key = readString(raf) ?: return null
            val type = readU32(raf)
            when {
                key == "general.architecture" && type == TYPE_STRING -> {
                    arch = readString(raf)
                }
                type == TYPE_ARRAY -> {
                    // attention.head_count_kv is often an array (one entry per layer)
                    if (key.endsWith(".attention.head_count_kv")) {
                        readFirstArrayInt(raf)?.let { ints[key] = it }
                    } else {
                        skipArray(raf, 0)
                    }
                }
                isIntType(type) -> {
                    ints[key] = readIntValue(raf, type)
                }
                type == TYPE_STRING -> skipString(raf)
                type == TYPE_FLOAT32 || type == TYPE_FLOAT64 -> skipBytes(raf, if (type == TYPE_FLOAT32) 4 else 8)
                type == TYPE_BOOL -> skipBytes(raf, 1)
                else -> skipBytes(raf, scalarSize(type))
            }
            i++
        }

        val a = arch ?: return null
        fun value(suffix: String): Long? = ints["$a.$suffix"]
        val layers = value("block_count")?.toInt() ?: return null
        val embedding = value("embedding_length")?.toInt() ?: return null
        if (layers <= 0 || embedding <= 0) return null
        val ff = value("feed_forward_length")?.toInt() ?: 0
        val heads = value("attention.head_count")?.toInt() ?: 0
        val kvHeads = value("attention.head_count_kv")?.toInt()?.takeIf { it > 0 } ?: heads
        val ctx = value("context_length")?.toInt() ?: 0
        val fileType = ints["general.file_type"]?.toInt() ?: -1

        return GgufDims(
            architecture = a,
            layers = layers,
            embedding = embedding,
            feedForward = ff.coerceAtLeast(0),
            heads = heads.coerceAtLeast(0),
            kvHeads = kvHeads.coerceAtLeast(0),
            contextLength = ctx.coerceAtLeast(0),
            fileBytes = fileBytes,
            fileType = fileType,
        )
    }

    // ------------------------------------------------------------------ primitives

    private fun isIntType(type: Int): Boolean = when (type) {
        TYPE_UINT8, TYPE_INT8, TYPE_UINT16, TYPE_INT16,
        TYPE_UINT32, TYPE_INT32, TYPE_UINT64, TYPE_INT64,
        -> true
        else -> false
    }

    private fun scalarSize(type: Int): Long = when (type) {
        TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> 1L
        TYPE_UINT16, TYPE_INT16 -> 2L
        TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> 4L
        TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> 8L
        else -> 0L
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
        for (i in 7 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xff)
        return v
    }

    private fun readString(raf: RandomAccessFile): String? {
        val n = readU64(raf)
        if (n < 0 || n > (1L shl 20)) return null
        val b = ByteArray(n.toInt())
        raf.readFully(b)
        return String(b, StandardCharsets.UTF_8)
    }

    private fun skipString(raf: RandomAccessFile) {
        val n = readU64(raf)
        if (n > 0) skipBytes(raf, n)
    }

    private fun readIntValue(raf: RandomAccessFile, type: Int): Long {
        val b = ByteArray(scalarSize(type).toInt())
        raf.readFully(b)
        return when (type) {
            TYPE_UINT8 -> b[0].toLong() and 0xff
            TYPE_INT8 -> b[0].toLong()
            TYPE_UINT16 -> ((b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8))
            TYPE_INT16 -> (((b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8)).toShort()).toLong()
            TYPE_UINT32 -> ((b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8) or
                ((b[2].toLong() and 0xff) shl 16) or ((b[3].toLong() and 0xff) shl 24))
            TYPE_INT32 -> ((b[0].toLong() and 0xff) or ((b[1].toLong() and 0xff) shl 8) or
                ((b[2].toLong() and 0xff) shl 16) or ((b[3].toLong() and 0xff) shl 24)).toInt().toLong()
            TYPE_UINT64, TYPE_INT64 -> {
                var v = 0L
                for (i in 7 downTo 0) v = (v shl 8) or (b[i].toLong() and 0xff)
                v
            }
            else -> 0L
        }
    }

    private fun readFirstArrayInt(raf: RandomAccessFile): Long? {
        val itemType = readU32(raf)
        val count = readU64(raf)
        if (count < 0 || count > 4_000_000L) throw IllegalStateException("bad gguf array")
        if (count == 0L) return null
        if (!isIntType(itemType)) {
            skipBytes(raf, count * scalarSize(itemType))
            return null
        }
        val size = scalarSize(itemType)
        val first = readIntValue(raf, itemType)
        if (count > 1) skipBytes(raf, (count - 1) * size)
        return first
    }

    private fun skipArray(raf: RandomAccessFile, depth: Int) {
        if (depth > 8) throw IllegalStateException("gguf array too deep")
        val itemType = readU32(raf)
        val count = readU64(raf)
        if (count < 0 || count > 4_000_000L) throw IllegalStateException("bad gguf array")
        when {
            itemType == TYPE_STRING -> {
                var i = 0L
                while (i < count) {
                    skipString(raf)
                    i++
                }
            }
            itemType == TYPE_ARRAY -> {
                var i = 0L
                while (i < count) {
                    skipArray(raf, depth + 1)
                    i++
                }
            }
            else -> skipBytes(raf, count * scalarSize(itemType))
        }
    }

    /** `skipBytes` on RandomAccessFile may skip less than requested; seek instead. */
    private fun skipBytes(raf: RandomAccessFile, n: Long) {
        if (n <= 0) return
        val target = raf.filePointer + n
        if (target < 0) throw IllegalStateException("negative seek")
        raf.seek(target)
    }
}

/**
 * Rough LoRA sizing from GGUF metadata.
 *
 * This is intentionally conservative arithmetic, not a benchmark: it counts the
 * adapter matrices that `rank` would introduce for the selected modules, adds the
 * f32 gradient / Adam slots, and reserves a small activation budget. The numbers
 * are labelled as estimates everywhere they are shown.
 */
data class TrainingEstimate(
    val loraParams: Long,
    val moduleCount: Int,
    val timingModules: List<String>,
    val loraMiB: Double,
    val activationMiB: Double,
    val extraMiB: Double,
    val modelMiB: Double,
    val warnings: List<String>,
) {
    val note: String
        get() = "估算：LoRA 参数 = rank × Σ(in+out) × 层数；额外内存 = 参数 × 16B + 激活粗估。" +
            "基础权重按 mmap 读取，不计入常驻。"
}

object TrainingEstimator {

    private const val MIB = 1024.0 * 1024.0

    fun estimate(dims: GgufDims, config: FineTuneConfig, availableMemMiB: Double): TrainingEstimate {
        val headDim = if (dims.heads > 0) dims.embedding / dims.heads else 0
        val kvDim = if (headDim > 0 && dims.kvHeads > 0) headDim * dims.kvHeads else dims.embedding
        val warnings = ArrayList<String>()
        val shapes = LinkedHashMap<String, Pair<Int, Int>>()

        for (module in config.moduleList()) {
            val shape = when (module) {
                "attn_q" -> dims.embedding to dims.embedding
                "attn_k", "attn_v" -> dims.embedding to kvDim
                "attn_o" -> kvDim to dims.embedding
                "attn_qkv" -> dims.embedding to (dims.embedding + 2 * kvDim)
                "ffn_gate", "ffn_up" ->
                    if (dims.feedForward > 0) dims.embedding to dims.feedForward else null
                "ffn_down" ->
                    if (dims.feedForward > 0) dims.feedForward to dims.embedding else null
                "output" -> dims.embedding to dims.embedding
                else -> {
                    warnings.add("未知模块「$module」未计入估算")
                    null
                }
            } ?: continue
            shapes[module] = shape
        }

        if (dims.feedForward <= 0 && shapes.keys.any { it.startsWith("ffn_") }) {
            warnings.add("GGUF 缺少 feed_forward_length，ffn_* 未计入估算")
        }
        if (dims.heads <= 0) warnings.add("GGUF 缺少 attention.head_count，K/V 按整维估算")
        if (shapes.isEmpty()) warnings.add("没有可估算的 LoRA 模块")

        val perLayer = shapes.values.sumOf { (input, output) ->
            config.loraRank.toLong() * (input.toLong() + output.toLong())
        }
        val params = perLayer * dims.layers
        val loraBytes = params * 16.0
        val activationBytes = config.contextLength.toDouble() *
            config.batchSize.toDouble() *
            dims.embedding.toDouble() * 16.0
        val extraMiB = (loraBytes + activationBytes) / MIB
        if (availableMemMiB > 0 && extraMiB > availableMemMiB * 0.8) {
            warnings.add(
                String.format(
                    "预计额外内存 %.0f MiB，接近或超过设备可用 %.0f MiB",
                    extraMiB,
                    availableMemMiB,
                )
            )
        }
        return TrainingEstimate(
            loraParams = params,
            moduleCount = shapes.size,
            timingModules = shapes.keys.toList(),
            loraMiB = loraBytes / MIB,
            activationMiB = activationBytes / MIB,
            extraMiB = extraMiB,
            modelMiB = dims.fileBytes / MIB,
            warnings = warnings,
        )
    }
}
