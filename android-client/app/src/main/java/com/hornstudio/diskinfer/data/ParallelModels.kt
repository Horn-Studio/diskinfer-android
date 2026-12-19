package com.hornstudio.diskinfer.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class ParallelModelConfig(
    val id: String,
    val name: String,
    val modelId: String,
    val host: String,
    val port: Int,
    val split: Int,
    val online: Boolean,
    val createdAt: Long,
)

class ParallelModelsRepository(context: Context) {
    private val file = File(context.applicationContext.filesDir, "parallel_models.json")

    fun load(): List<ParallelModelConfig> = runCatching {
        if (!file.isFile) return emptyList()
        val arr = JSONArray(file.readText())
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ParallelModelConfig(
                id = o.optString("id"),
                name = o.optString("name"),
                modelId = o.optString("modelId"),
                host = o.optString("host"),
                port = o.optInt("port", 3249),
                split = o.optInt("split", 10),
                online = o.optBoolean("online", false),
                createdAt = o.optLong("createdAt", 0L),
            )
        }
    }.getOrDefault(emptyList())

    fun save(list: List<ParallelModelConfig>) {
        runCatching {
            val arr = JSONArray()
            for (m in list) {
                arr.put(JSONObject().apply {
                    put("id", m.id)
                    put("name", m.name)
                    put("modelId", m.modelId)
                    put("host", m.host)
                    put("port", m.port)
                    put("split", m.split)
                    put("online", m.online)
                    put("createdAt", m.createdAt)
                })
            }
            file.writeText(arr.toString())
        }
    }

    fun upsert(list: List<ParallelModelConfig>, model: ModelEntry, host: String, port: Int, split: Int, online: Boolean): List<ParallelModelConfig> {
        val existing = list.firstOrNull { it.modelId == model.id && it.host == host && it.port == port }
        val updated = if (existing != null) {
            list.map { if (it.id == existing.id) it.copy(split = split, online = online) else it }
        } else {
            list + ParallelModelConfig(
                id = UUID.randomUUID().toString(),
                name = "${model.displayName.removeSuffix(".gguf")} · 并行",
                modelId = model.id,
                host = host,
                port = port,
                split = split,
                online = online,
                createdAt = System.currentTimeMillis(),
            )
        }
        save(updated)
        return updated
    }

    fun setOnline(list: List<ParallelModelConfig>, online: Boolean): List<ParallelModelConfig> {
        val updated = list.map { if (online && it.online) it else it.copy(online = online) }
        save(updated)
        return updated
    }
}
