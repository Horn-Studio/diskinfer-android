package com.hornstudio.diskinfer.data

import java.io.File
import java.io.RandomAccessFile

/**
 * Minimal GGUF tensor-table reader used for cluster sharding.
 *
 * The worker gets the original metadata and tensor table, but only the byte
 * ranges for its prefix block are transferred. The file is created sparse, so
 * skipped tensor ranges remain holes instead of occupying storage.
 */
data class GgufShardRange(val offset: Long, val length: Long)

data class GgufShardPlan(
    val totalSize: Long,
    val header: ByteArray,
    val dataStart: Long,
    val ranges: List<GgufShardRange>,
)

object GgufShards {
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

    private data class Tensor(val name: String, val offset: Long)

    fun planPrefix(file: File, splitLayer: Int): GgufShardPlan {
        RandomAccessFile(file, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            require(magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()) { "not a GGUF file" }
            val version = readU32(raf)
            require(version in 2..3) { "unsupported GGUF version $version" }
            val nTensors = readU64(raf)
            require(nTensors in 1..1_000_000) { "bad tensor count" }
            val nKv = readU64(raf)
            require(nKv in 0..100_000) { "bad metadata count" }

            var alignment = 32L
            for (i in 0 until nKv) {
                val key = readString(raf)
                val type = readU32(raf)
                if (key == "general.alignment" && (type == TYPE_UINT32 || type == TYPE_INT32)) {
                    alignment = readU32(raf).toLong()
                } else {
                    skipValue(raf, type)
                }
            }
            alignment = alignment.coerceIn(1, 1 shl 20)

            val tensors = ArrayList<Tensor>(nTensors.toInt())
            for (i in 0 until nTensors) {
                val name = readString(raf)
                val nDims = readU32(raf)
                repeat(nDims) { readU64(raf) }
                readU32(raf) // type
                val off = readU64(raf)
                tensors.add(Tensor(name, off))
            }
            val headerEnd = raf.filePointer
            val dataStart = align(headerEnd, alignment)
            val header = ByteArray(dataStart.toInt())
            raf.seek(0)
            raf.readFully(header)
            val total = file.length() - dataStart
            val sorted = tensors.sortedBy { it.offset }
            val selected = BooleanArray(sorted.size)
            for ((i, t) in sorted.withIndex()) {
                selected[i] = include(t.name, splitLayer)
            }
            val ranges = ArrayList<GgufShardRange>()
            var i = 0
            while (i < sorted.size) {
                if (!selected[i]) { i++; continue }
                val start = sorted[i].offset
                var end = if (i + 1 < sorted.size) sorted[i + 1].offset else total
                if (end <= start) end = start
                // merge contiguous selected tensors
                var j = i
                while (j + 1 < sorted.size && selected[j + 1] && sorted[j + 1].offset <= end) {
                    j++
                    if (j + 1 < sorted.size) end = sorted[j + 1].offset else end = total
                }
                ranges.add(GgufShardRange(start, (end - start).coerceAtLeast(0)))
                i = j + 1
            }
            return GgufShardPlan(file.length(), header, dataStart, ranges)
        }
    }

    private fun include(name: String, splitLayer: Int): Boolean {
        if (name == "token_embd.weight" || name.startsWith("token_embd.")) return true
        val m = Regex("""(?:^|\.)blk\.(\d+)\.(.*)$""").find(name) ?: return false
        val layer = m.groupValues[1].toIntOrNull() ?: return false
        return layer <= splitLayer
    }

    private fun align(v: Long, a: Long): Long = ((v + a - 1) / a) * a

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

    private fun readString(raf: RandomAccessFile): String {
        val n = readU64(raf)
        require(n in 0..(1L shl 20)) { "bad string length" }
        val b = ByteArray(n.toInt())
        raf.readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun skipValue(raf: RandomAccessFile, type: Int) {
        when (type) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> raf.skipBytes(1)
            TYPE_UINT16, TYPE_INT16 -> raf.skipBytes(2)
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> raf.skipBytes(4)
            TYPE_STRING -> {
                val n = readU64(raf)
                require(n in 0..(1L shl 26)) { "bad string length" }
                raf.skipBytes(n.toInt())
            }
            TYPE_ARRAY -> {
                val itemType = readU32(raf)
                val count = readU64(raf)
                require(count in 0..(1L shl 24)) { "bad array length" }
                for (i in 0 until count) skipValue(raf, itemType)
            }
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> raf.skipBytes(8)
            else -> throw IllegalStateException("unknown GGUF type $type")
        }
    }
}
