package com.hornstudio.diskinfer.engine

import com.hornstudio.diskinfer.data.EngineMemory
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Polls the running engine's /metrics endpoint.
 *
 * The engine lives in its own process, so the app cannot introspect its
 * allocations directly; the engine reports RSS / peak, the disk arena, the KV
 * cache and the model-load checkpoints itself. With probe=true the engine also
 * creates a throw-away context once, which makes llama.cpp report the exact KV,
 * recurrent and compute buffer sizes (only used while the engine is idle).
 */
object EngineMetrics {
    fun fetch(port: Int, probe: Boolean = false): EngineMemory? = runCatching {
        val suffix = if (probe) "?probe=1" else ""
        val conn = (URL("http://127.0.0.1:$port/metrics$suffix").openConnection() as HttpURLConnection)
            .apply {
                connectTimeout = 800
                readTimeout = if (probe) 4000 else 900
                requestMethod = "GET"
            }
        val text = conn.inputStream.bufferedReader().use { it.readText() }
        conn.disconnect()
        parse(text)
    }.getOrNull()

    private fun parse(text: String): EngineMemory? {
        val root = JSONObject(text)
        if (root.optInt("ok", 0) != 1) return null
        val load = root.optJSONObject("load") ?: JSONObject()
        val probe = root.optJSONObject("probe") ?: JSONObject()
        val disk = root.optJSONObject("disk") ?: JSONObject()

        fun mb(obj: JSONObject, key: String): Double = obj.optDouble(key, 0.0) / 1024.0

        return EngineMemory(
            rssMiB = mb(root, "rss_kb"),
            peakMiB = mb(root, "hwm_kb"),
            arenaMiB = mb(root, "arena_kb"),
            kvMiB = mb(root, "kv_kb"),
            kvEstimated = root.optInt("kv_is_estimate", 1) == 1,
            vocabMiB = mb(load, "vocab_delta_kb"),
            metaMiB = mb(load, "meta_kb"),
            tensorsMiB = mb(load, "tensors_delta_kb"),
            probeOk = probe.optInt("ok", 0) == 1,
            recurrentMiB = mb(probe, "recurrent_kb"),
            computeMiB = mb(probe, "compute_kb"),
            scratchMiB = mb(probe, "scratch_kb"),
            diskReadBytes = disk.optLong("read_bytes", 0L),
            diskReadOps = disk.optLong("read_ops", 0L),
            diskIoUs = disk.optLong("io_us", 0L),
            active = root.optInt("active", 0) == 1,
        )
    }
}
