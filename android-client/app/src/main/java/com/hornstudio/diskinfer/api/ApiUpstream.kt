package com.hornstudio.diskinfer.api

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Thin HTTP client for the two upstream sources.  Only HttpURLConnection is
 * used (no OkHttp / Ktor dependency) so the relay stays self contained.
 */
internal object ApiUpstream {

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val MODELS_TIMEOUT_MS = 20_000
    private const val CHAT_TIMEOUT_MS = 300_000
    private const val STREAM_HEADER_TIMEOUT_MS = 60_000

    /** GET <base>/v1/models */
    fun listModels(source: RelaySource): List<ApiModelInfo> {
        val base = source.baseUrl.trimEnd('/')
        if (base.isEmpty()) throw IllegalStateException("接口地址为空")
        val conn = (URL("$base/models").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = MODELS_TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            if (source.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${source.apiKey}")
            }
        }
        try {
            val code = conn.responseCode
            val text = readText(conn, code)
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code ${snippet(text)}".trim())
            }
            val root = runCatching { JSONObject(text) }
                .getOrElse { throw IllegalStateException("返回内容不是 JSON：${snippet(text)}") }
            val array = root.optJSONArray("data") ?: root.optJSONArray("models") ?: JSONArray()
            val models = LinkedHashMap<String, ApiModelInfo>()
            for (i in 0 until array.length()) {
                when (val item = array.opt(i)) {
                    is JSONObject -> {
                        val id = item.optString("id", "").trim()
                        if (!ApiUrls.isValidModelId(id)) continue
                        models[id] = ApiModelInfo(
                            id = id,
                            ownedBy = item.optString("owned_by", item.optString("owner", "")),
                            created = item.optLong("created", 0L),
                        )
                    }
                    is String -> {
                        val id = item.trim()
                        if (ApiUrls.isValidModelId(id)) models[id] = ApiModelInfo(id)
                    }
                }
            }
            if (models.isEmpty()) {
                throw IllegalStateException("接口没有返回可用模型（data 为空）")
            }
            return models.values.sortedBy { it.id.lowercase() }
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    /**
     * POST <base>/v1/chat/completions.  When the upstream answers 2xx the
     * caller owns [UpstreamHandle.connection] and must close it.
     */
    fun openChat(source: RelaySource, body: ByteArray, stream: Boolean): UpstreamHandle {
        val base = source.baseUrl.trimEnd('/')
        if (base.isEmpty()) throw IllegalStateException("接口地址为空")
        val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            // bounded while waiting for response headers; SSE clears it below
            readTimeout = if (stream) STREAM_HEADER_TIMEOUT_MS else CHAT_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
            if (source.apiKey.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer ${source.apiKey}")
            }
        }
        try {
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty()
            if (stream && code in 200..299) {
                // long lived token stream: no idle read timeout once connected
                runCatching { conn.readTimeout = 0 }
            }
            if (code !in 200..299) {
                val errorBytes = runCatching { readAll(conn.errorStream ?: conn.inputStream) }
                    .getOrDefault(ByteArray(0))
                runCatching { conn.disconnect() }
                return UpstreamHandle(
                    connection = null,
                    status = code,
                    contentType = contentType.ifBlank { "application/json" },
                    errorBody = errorBytes,
                )
            }
            return UpstreamHandle(
                connection = conn,
                status = code,
                contentType = contentType.ifBlank {
                    if (stream) "text/event-stream" else "application/json"
                },
                errorBody = null,
            )
        } catch (t: Throwable) {
            runCatching { conn.disconnect() }
            throw t
        }
    }

    private fun readText(conn: HttpURLConnection, code: Int): String {
        val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        val bytes = readAll(stream)
        return String(bytes, Charsets.UTF_8)
    }
}

internal class UpstreamHandle(
    val connection: HttpURLConnection?,
    val status: Int,
    val contentType: String,
    val errorBody: ByteArray?,
)

private fun readAll(stream: InputStream?): ByteArray {
    if (stream == null) return ByteArray(0)
    return stream.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            // guard against a hostile upstream: 32 MiB is far beyond any chat body
            if (out.size() > 32 * 1024 * 1024) break
        }
        out.toByteArray()
    }
}

private fun snippet(text: String?): String {
    if (text.isNullOrBlank()) return ""
    val flat = text.replace(Regex("\\s+"), " ").trim()
    return if (flat.length <= 240) flat else flat.take(240) + "…"
}
