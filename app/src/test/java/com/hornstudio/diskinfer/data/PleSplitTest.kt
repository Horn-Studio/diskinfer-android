package com.hornstudio.diskinfer.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

class PleSplitTest {

    @Test
    fun parsesRealQwen4PleShardWhenPresent() {
        val f = File("D:/LMStudioModel/unsloth/Qwen4-35B-A3B-GGUF/Qwen4-35B-A3B-UD-Q2_K_XL-00002-of-00002.gguf")
        if (!f.isFile) return
        val layout = PleSplit.layout(f)
        assertNotNull(layout)
        layout!!
        assertEquals(192L, layout.dataOffset)
        assertEquals(160003584L, layout.totalRows)
        assertEquals(72, layout.rowBytes)
        val rows = layout.rowsOf(1, 2)
        assertEquals(80001792L, rows.first)
        assertEquals(160003583L, rows.last)
    }

    @Test
    fun sliceCreationKeepsHeaderAndOnlyLocalRows() {
        val dir = File(System.getProperty("java.io.tmpdir"), "ple-split-test")
        dir.mkdirs()
        val src = File(dir, "src.gguf")
        createSyntheticPle(src, rows = 100, rowBytes = 16)
        val layout = PleSplit.layout(src)!!
        assertEquals(100L, layout.totalRows)
        assertEquals(16, layout.rowBytes)
        val dst = File(dir, "slice.gguf")
        PleSplit.createSlice(src, layout, dst, 40, 60)
        assertEquals(src.length(), dst.length())
        RandomAccessFile(dst, "r").use { raf ->
            val headerLen = layout.headerLen
            val header = ByteArray(headerLen)
            raf.readFully(header)
            assertTrue(header[0] == 'G'.code.toByte())
            val row = ByteArray(layout.rowBytes)
            raf.seek(layout.dataOffset + 40L * layout.rowBytes)
            raf.readFully(row)
            // synthetic data: byte at row r, column c = (r + c) & 0xff
            assertEquals(((40 + 0) and 0xff).toByte(), row[0])
            assertEquals(((40 + 15) and 0xff).toByte(), row[15])
            raf.seek(layout.dataOffset + 39L * layout.rowBytes)
            raf.readFully(row)
            assertTrue(row.all { it == 0.toByte() }) // hole before the slice
        }
    }

    /** Writes a minimal single-tensor PLE-only GGUF (v3, one tensor, f16 rows). */
    private fun createSyntheticPle(file: File, rows: Long, rowBytes: Int) {
        val alignment = 32L
        // metadata: general.architecture = "qwen4exp"
        val kvName = "general.architecture".toByteArray()
        val arch = "qwen4exp".toByteArray()
        val tensorName = "per_layer_token_embd.weight".toByteArray()
        val header = java.io.ByteArrayOutputStream()
        fun u32(v: Int) { header.write(byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())) }
        fun u64(v: Long) { for (i in 0 until 8) header.write(((v shr (8 * i)) and 0xff).toByte().toInt()) }
        fun str(s: ByteArray) { u64(s.size.toLong()); header.write(s) }
        header.write("GGUF".toByteArray()); u32(3); u64(1); u64(2)
        str(kvName); u32(8); str(arch)
        str("qwen4exp.ple.layers".toByteArray()); u32(9); u32(4); u64(1); u32(1) // arr[u32] len 1
        str(tensorName); u32(2); u64(128); u64(rows); u32(1); u64(0) // type 1 = f16
        val rawHeader = header.toByteArray()
        val headerPadded = ((rawHeader.size + alignment - 1) / alignment) * alignment
        file.parentFile?.mkdirs()
        RandomAccessFile(file, "rw").use { raf ->
            raf.setLength(headerPadded + rows * rowBytes)
            raf.seek(0)
            raf.write(rawHeader)
            // padding stays zero, then synthetic row data
            for (r in 0 until rows) {
                val row = ByteArray(rowBytes) { c -> ((r + c) and 0xff).toByte() }
                raf.seek(headerPadded + r * rowBytes)
                raf.write(row)
            }
        }
    }
}
