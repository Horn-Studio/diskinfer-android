package com.hornstudio.diskinfer.data

import java.io.File
import java.io.RandomAccessFile

/**
 * PLE (per-layer token embedding) shard support for multi-device clusters.
 *
 * Qwen4 keeps its 10.9 GB PLE table in a separate PLE-only GGUF shard
 * (`per_layer_token_embd.weight`, full row count in dim 1).  A cluster device
 * only needs the rows it owns; the engine fetches the remaining rows from the
 * other devices over the cluster LAN.
 *
 * A slice file is a sparse copy of the original PLE GGUF: the GGUF header is
 * copied byte-for-byte (so the file is still a valid PLE-only GGUF with the
 * full tensor shape), but only the rows of this device are written.  The
 * engine reads its local rows from the slice and asks the owning peer for the
 * rest.
 */
object PleSplit {

    data class Layout(
        val file: File,
        val headerLen: Int,     // bytes before the tensor data area (GGUF header)
        val dataOffset: Long,   // absolute offset of row 0 of the PLE tensor
        val totalRows: Long,
        val rowBytes: Int,
        val totalSize: Long,
    ) {
        fun rowsOf(index: Int, count: Int): LongRange {
            if (count <= 1) return 0 until totalRows
            val rowsPer = (totalRows + count - 1) / count
            val start = (rowsPer * index).coerceAtMost(totalRows)
            val end = (start + rowsPer).coerceAtMost(totalRows)
            return start until end
        }
    }

    /** Parses the PLE-only GGUF and validates that it contains exactly that tensor. */
    fun layout(pleFile: File): Layout? = runCatching {
        require(pleFile.isFile && pleFile.length() > 0)
        RandomAccessFile(pleFile, "r").use { raf ->
            val magic = ByteArray(4)
            raf.readFully(magic)
            require(magic[0] == 'G'.code.toByte() && magic[1] == 'G'.code.toByte() &&
                magic[2] == 'U'.code.toByte() && magic[3] == 'F'.code.toByte()) { "not GGUF" }
            val version = readU32(raf)
            require(version in 2..3) { "unsupported GGUF version $version" }
            val nTensors = readU64(raf)
            val nKv = readU64(raf)
            require(nTensors in 1..1_000_000 && nKv in 0..100_000)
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
            var pleOffset = -1L
            var pleRows = -1L
            for (i in 0 until nTensors) {
                val name = readString(raf)
                val nDims = readU32(raf)
                var dim1 = -1L
                repeat(nDims) { d ->
                    val v = readU64(raf)
                    if (d == 1) dim1 = v
                }
                readU32(raf) // ggml type
                val off = readU64(raf)
                if (name == "per_layer_token_embd.weight") {
                    pleOffset = off
                    pleRows = dim1
                }
            }
            require(pleOffset >= 0 && pleRows > 0) { "missing per_layer_token_embd.weight" }
            val headerEnd = raf.filePointer
            val dataStart = align(headerEnd, alignment)
            val absOffset = dataStart + pleOffset
            val totalSize = pleFile.length()
            val dataBytes = totalSize - absOffset
            require(dataBytes > 0 && dataBytes % pleRows == 0L) {
                "unexpected PLE data size: $dataBytes bytes for $pleRows rows"
            }
            Layout(pleFile, dataStart.toInt(), absOffset, pleRows, (dataBytes / pleRows).toInt(), totalSize)
        }
    }.getOrNull()

    /**
     * Creates (or re-creates) a sparse slice file holding [startRow, endRow).
     * The GGUF header is copied so the engine can open the file as a PLE-only
     * GGUF; only the local row range is materialised on disk.
     */
    fun createSlice(source: File, layout: Layout, target: File, startRow: Long, endRow: Long) {
        require(startRow in 0..layout.totalRows && endRow in startRow..layout.totalRows)
        val headerLen = layout.headerLen
        require(headerLen in 0..layout.dataOffset)
        target.parentFile?.mkdirs()
        RandomAccessFile(source, "r").use { src ->
            RandomAccessFile(target, "rw").use { dst ->
                dst.setLength(layout.totalSize)
                val header = ByteArray(headerLen.toInt())
                src.seek(0)
                src.readFully(header)
                dst.seek(0)
                dst.write(header)
                val rowOff = layout.dataOffset + startRow * layout.rowBytes
                val len = (endRow - startRow) * layout.rowBytes
                val buf = ByteArray(1 shl 20)
                var done = 0L
                while (done < len) {
                    val n = minOf(buf.size.toLong(), len - done).toInt()
                    src.seek(rowOff + done)
                    src.readFully(buf, 0, n)
                    dst.seek(rowOff + done)
                    dst.write(buf, 0, n)
                    done += n
                }
            }
        }
    }

    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5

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
        require(n in 0..(1 shl 24))
        val b = ByteArray(n.toInt())
        raf.readFully(b)
        return String(b, Charsets.UTF_8)
    }

    private fun skipValue(raf: RandomAccessFile, type: Int) {
        when (type) {
            0, 1 -> raf.seek(raf.filePointer + 1)
            2, 3 -> raf.seek(raf.filePointer + 2)
            4, 5, 6 -> raf.seek(raf.filePointer + 4)
            7 -> raf.seek(raf.filePointer + 1)
            10, 11, 12 -> raf.seek(raf.filePointer + 8)
            8 -> readString(raf)
            9 -> {
                val at = readU32(raf)
                val n = readU64(raf)
                repeat(n.toInt().coerceAtLeast(0)) { skipValue(raf, at) }
            }
            else -> throw IllegalArgumentException("bad gguf type $type")
        }
    }
}
