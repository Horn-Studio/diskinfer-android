package com.hornstudio.diskinfer.api

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Minimal HTTP/1.1 server implementing the OpenAI compatible surface used by
 * the relay:
 *
 *   GET  /health                  (no auth)
 *   GET  /v1/models               list exposed models
 *   GET  /v1/models/{id}          single exposed model
 *   POST /v1/chat/completions     routed to local engine or external provider,
 *                                 SSE is streamed through chunked encoding
 *
 * Everything is hand written on top of ServerSocket: no framework, no
 * external dependency.  Each connection runs on its own daemon thread.
 */
internal class RelayServer(
    private val snapshotProvider: () -> RelaySnapshot,
    private val onEvent: (RelayEvent) -> Unit,
) {

    private val running = AtomicBoolean(false)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    private val clients = ConcurrentHashMap.newKeySet<Socket>()

    private val pool = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "api-relay-client").apply { isDaemon = true }
    }

    fun start(port: Int, lan: Boolean) {
        if (running.get()) return
        val socket = ServerSocket()
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(if (lan) "0.0.0.0" else "127.0.0.1", port), 64)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        serverSocket = socket
        running.set(true)
        acceptThread = thread(name = "api-relay-accept", isDaemon = true) {
            acceptLoop(socket)
        }
        emit(RelayEvent.Started)
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        acceptThread?.interrupt()
        acceptThread = null
        for (client in clients.toList()) {
            runCatching { client.close() }
        }
        clients.clear()
        pool.shutdownNow()
        emit(RelayEvent.Stopped)
    }

    // ------------------------------------------------------------------ accept

    private fun acceptLoop(server: ServerSocket) {
        while (running.get()) {
            val client = try {
                server.accept()
            } catch (_: Throwable) {
                break
            }
            clients.add(client)
            try {
                pool.execute { handleClient(client) }
            } catch (_: Throwable) {
                clients.remove(client)
                runCatching { client.close() }
            }
        }
    }

    private fun handleClient(client: Socket) {
        var output: BufferedOutputStream? = null
        var responded = false
        try {
            client.soTimeout = REQUEST_TIMEOUT_MS
            client.tcpNoDelay = true
            val input = BufferedInputStream(client.getInputStream())
            val out = BufferedOutputStream(client.getOutputStream())
            output = out

            val request = readRequest(input, out) ?: return

            if (request.method == "OPTIONS") {
                writeSimple(out, 204, null, null)
                responded = true
                notifyServed(request, 204, null, null)
                return
            }

            val path = normalizePath(request.path)
            when {
                request.method == "GET" && (path == "/health" || path == "/v1/health") -> {
                    writeJson(out, 200, healthJson())
                    responded = true
                }

                request.method == "GET" && (path == "/" || path == "/v1") -> {
                    writeJson(out, 200, rootJson())
                    responded = true
                }

                request.method == "GET" && path == "/v1/models" -> {
                    routeModels(request, out)
                    responded = true
                }

                request.method == "GET" && path.startsWith("/v1/models/") -> {
                    routeModelDetail(request, path, out)
                    responded = true
                }

                request.method == "POST" && path == "/v1/chat/completions" -> {
                    responded = routeChat(request, out)
                }

                else -> {
                    writeError(
                        out,
                        404,
                        "Unknown endpoint: ${request.method} ${request.path}",
                        "invalid_request_error",
                    )
                    responded = true
                    notifyServed(request, 404, null, null)
                }
            }
        } catch (e: HttpFailure) {
            if (!responded && output != null) {
                runCatching { writeError(output, e.status, e.message ?: "请求无效", e.type) }
            }
        } catch (_: IOException) {
            // client went away: nothing sensible to write back
        } catch (t: Throwable) {
            if (!responded && output != null) {
                runCatching {
                    writeError(
                        output,
                        500,
                        "中继内部错误：${t.message ?: t.javaClass.simpleName}",
                        "server_error",
                    )
                }
            }
            emit(RelayEvent.Failure(t.message ?: t.javaClass.simpleName))
        } finally {
            clients.remove(client)
            runCatching { client.close() }
        }
    }

    // ----------------------------------------------------------------- routing

    private fun routeModels(request: HttpRequest, out: BufferedOutputStream) {
        val snapshot = snapshotProvider()
        val keyId = authenticate(request, snapshot)
        if (keyId == null) {
            writeError(out, 401, AUTH_HINT, "authentication_error")
            notifyServed(request, 401, null, null)
            return
        }
        val data = JSONArray()
        val now = System.currentTimeMillis() / 1000L
        for (model in snapshot.exposed) {
            data.put(
                JSONObject().apply {
                    put("id", model.id)
                    put("object", "model")
                    put("created", now)
                    put("owned_by", model.source.wire)
                }
            )
        }
        val body = JSONObject().apply {
            put("object", "list")
            put("data", data)
        }
        writeJson(out, 200, body)
        notifyServed(request, 200, null, keyId)
    }

    private fun routeModelDetail(request: HttpRequest, path: String, out: BufferedOutputStream) {
        val snapshot = snapshotProvider()
        val keyId = authenticate(request, snapshot)
        if (keyId == null) {
            writeError(out, 401, AUTH_HINT, "authentication_error")
            notifyServed(request, 401, null, null)
            return
        }
        val rawId = path.removePrefix("/v1/models/")
        val modelId = runCatching { URLDecoder.decode(rawId, "UTF-8") }.getOrDefault(rawId)
        val model = snapshot.exposed.firstOrNull { it.id == modelId }
        if (model == null) {
            writeError(out, 404, "模型不存在：$modelId", "invalid_request_error")
            notifyServed(request, 404, modelId, keyId)
            return
        }
        val body = JSONObject().apply {
            put("id", model.id)
            put("object", "model")
            put("created", System.currentTimeMillis() / 1000L)
            put("owned_by", model.source.wire)
        }
        writeJson(out, 200, body)
        notifyServed(request, 200, model.id, keyId)
    }

    private fun routeChat(request: HttpRequest, out: BufferedOutputStream): Boolean {
        val snapshot = snapshotProvider()
        val keyId = authenticate(request, snapshot)
        if (keyId == null) {
            writeError(out, 401, AUTH_HINT, "authentication_error")
            notifyServed(request, 401, null, null)
            return true
        }
        val body = runCatching { JSONObject(String(request.body, Charsets.UTF_8)) }
            .getOrElse {
                writeError(out, 400, "请求体不是合法的 JSON", "invalid_request_error")
                notifyServed(request, 400, null, keyId)
                return true
            }
        val requestedModel = body.optString("model", "").trim()
        if (requestedModel.isEmpty()) {
            writeError(out, 400, "缺少 model 字段", "invalid_request_error")
            notifyServed(request, 400, null, keyId)
            return true
        }
        if (snapshot.exposed.isEmpty()) {
            writeError(
                out,
                503,
                "中继还没有对外暴露任何模型，请先在 API 管理器中勾选模型",
                "server_error",
            )
            notifyServed(request, 503, requestedModel, keyId)
            return true
        }
        val exposed = snapshot.exposed.firstOrNull { it.id == requestedModel }
        if (exposed == null) {
            writeError(
                out,
                404,
                "模型不存在：$requestedModel。可用模型：${snapshot.exposed.joinToString(", ") { it.id }}",
                "model_not_found",
            )
            notifyServed(request, 404, requestedModel, keyId)
            return true
        }
        val source = snapshot.sources[exposed.source]
        if (source == null || source.baseUrl.isBlank()) {
            writeError(
                out,
                503,
                "${exposed.source.title} 还没有配置接口地址",
                "server_error",
            )
            notifyServed(request, 503, exposed.id, keyId)
            return true
        }

        val stream = body.optBoolean("stream", false)
        val upstreamBody = body.toString().toByteArray(Charsets.UTF_8)
        val handle = try {
            ApiUpstream.openChat(source, upstreamBody, stream)
        } catch (t: Throwable) {
            val reason = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            writeError(out, 502, "无法连接上游（${source.baseUrl}）：$reason", "server_error")
            notifyServed(request, 502, exposed.id, keyId)
            return true
        }

        try {
            val connection = handle.connection
            if (connection == null) {
                val text = handle.errorBody?.let { String(it, Charsets.UTF_8) }.orEmpty()
                val payload = if (text.trimStart().startsWith("{")) {
                    text.toByteArray(Charsets.UTF_8)
                } else {
                    errorJson("上游返回 HTTP ${handle.status}", "server_error")
                        .toByteArray(Charsets.UTF_8)
                }
                val status = handle.status.coerceIn(400, 599)
                writeRaw(out, status, payload, handle.contentType.ifBlank { "application/json" })
                notifyServed(request, status, exposed.id, keyId)
                return true
            }

            val contentType = handle.contentType
            if (stream && contentType.contains("text/event-stream", ignoreCase = true)) {
                relaySse(connection, out, exposed.id)
                notifyServed(request, 200, exposed.id, keyId)
                return true
            }

            val bytes = connection.inputStream.use { readLimited(it) }
            val rewritten = rewriteModelBytes(bytes, exposed.id)
            writeRaw(
                out,
                handle.status,
                rewritten,
                contentType.ifBlank { "application/json" },
            )
            notifyServed(request, handle.status, exposed.id, keyId)
            return true
        } catch (t: Throwable) {
            emit(RelayEvent.Failure("上游响应失败：${t.message ?: t.javaClass.simpleName}"))
            runCatching {
                writeError(
                    out,
                    502,
                    "读取上游响应失败：${t.message ?: t.javaClass.simpleName}",
                    "server_error",
                )
            }
            return true
        } finally {
            runCatching { handle.connection?.disconnect() }
        }
    }

    // -------------------------------------------------------------------- auth

    private fun authenticate(request: HttpRequest, snapshot: RelaySnapshot): String? {
        val header = request.header("authorization")
        val token = when {
            header.isNullOrBlank() -> request.header("x-api-key")?.trim().orEmpty()
            header.startsWith("Bearer ", ignoreCase = true) -> header.substring(7).trim()
            else -> header.trim()
        }
        if (token.isEmpty()) return null
        val provided = token.toByteArray(Charsets.UTF_8)
        for ((secret, keyId) in snapshot.keys) {
            if (MessageDigest.isEqual(secret.toByteArray(Charsets.UTF_8), provided)) {
                return keyId
            }
        }
        return null
    }

    // --------------------------------------------------------------- http read

    private fun readRequest(input: InputStream, out: BufferedOutputStream): HttpRequest? {
        val requestLine = readAsciiLine(input, MAX_HEADER_LINE) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.trim().split(Regex("\\s+"))
        if (parts.size < 3) throw HttpFailure(400, "请求行格式错误")
        val method = parts[0].uppercase(Locale.US)
        if (method != "GET" && method != "POST" && method != "OPTIONS") {
            throw HttpFailure(405, "不支持的请求方法：$method")
        }
        val target = parts[1]
        if (!target.startsWith("/")) throw HttpFailure(400, "请求路径无效")

        val headers = LinkedHashMap<String, String>()
        var headerBytes = 0
        while (true) {
            val headerLine = readAsciiLine(input, MAX_HEADER_LINE)
                ?: throw HttpFailure(400, "请求头不完整")
            headerBytes += headerLine.length
            if (headerBytes > MAX_HEADER_BYTES) throw HttpFailure(431, "请求头过大")
            if (headerLine.isEmpty()) break
            val colon = headerLine.indexOf(':')
            if (colon <= 0) continue
            val name = headerLine.substring(0, colon).trim().lowercase(Locale.US)
            val value = headerLine.substring(colon + 1).trim()
            if (name.isNotEmpty() && headers.size < 100) headers[name] = value
        }

        if (headers["expect"]?.contains("100-continue", ignoreCase = true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }

        val body = readBody(input, headers)
        return HttpRequest(method, target, headers, body)
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val transfer = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        if (transfer.contains("chunked")) return readChunked(input)
        val length = headers["content-length"]?.trim()?.toLongOrNull() ?: -1L
        if (length <= 0L) return ByteArray(0)
        if (length > MAX_BODY_BYTES) throw HttpFailure(413, "请求体过大")
        val body = ByteArray(length.toInt())
        if (!readExact(input, body)) throw HttpFailure(400, "请求体不完整")
        return body
    }

    private fun readChunked(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input, 128)
                ?: throw HttpFailure(400, "分块请求体不完整")
            val size = sizeLine.substringBefore(';').trim().toLongOrNull(16)
                ?: throw HttpFailure(400, "分块请求体格式错误")
            if (size == 0L) {
                while (true) {
                    val trailer = readAsciiLine(input, MAX_HEADER_LINE) ?: break
                    if (trailer.isEmpty()) break
                }
                break
            }
            if (size < 0L || out.size().toLong() + size > MAX_BODY_BYTES) {
                throw HttpFailure(413, "请求体过大")
            }
            val chunk = ByteArray(size.toInt())
            if (!readExact(input, chunk)) throw HttpFailure(400, "分块请求体不完整")
            out.write(chunk)
            readAsciiLine(input, 8) // CRLF after chunk data
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream, limit: Int): String? {
        val buffer = ByteArrayOutputStream(128)
        while (true) {
            val value = input.read()
            if (value < 0) {
                if (buffer.size() == 0) return null
                break
            }
            when (value) {
                10 -> break // \n
                13 -> Unit // ignore \r
                else -> {
                    if (buffer.size() >= limit) throw HttpFailure(431, "请求头行过长")
                    buffer.write(value)
                }
            }
        }
        return String(buffer.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun readExact(input: InputStream, target: ByteArray): Boolean {
        var offset = 0
        while (offset < target.size) {
            val read = input.read(target, offset, target.size - offset)
            if (read < 0) return false
            offset += read
        }
        return true
    }

    // -------------------------------------------------------------- http write

    private fun writeJson(out: OutputStream, status: Int, body: JSONObject) {
        writeRaw(out, status, body.toString().toByteArray(Charsets.UTF_8), JSON_CONTENT_TYPE)
    }

    private fun writeError(out: OutputStream, status: Int, message: String, type: String) {
        writeRaw(out, status, errorJson(message, type).toByteArray(Charsets.UTF_8), JSON_CONTENT_TYPE)
    }

    private fun errorJson(message: String, type: String): String =
        JSONObject().apply {
            put(
                "error",
                JSONObject().apply {
                    put("message", message)
                    put("type", type)
                    put("code", type)
                },
            )
        }.toString()

    private fun writeRaw(
        out: OutputStream,
        status: Int,
        body: ByteArray,
        contentType: String?,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ) {
        writeSimple(out, status, body, contentType, extraHeaders)
    }

    private fun writeSimple(
        out: OutputStream,
        status: Int,
        body: ByteArray?,
        contentType: String?,
        extraHeaders: List<Pair<String, String>> = emptyList(),
    ) {
        val head = StringBuilder(256)
        head.append("HTTP/1.1 ").append(status).append(' ').append(reasonOf(status)).append("\r\n")
        head.append("Connection: close\r\n")
        head.append(CORS_HEADERS)
        if (contentType != null) {
            head.append("Content-Type: ").append(contentType).append("\r\n")
            head.append("Content-Length: ").append(body?.size ?: 0).append("\r\n")
        }
        for ((name, value) in extraHeaders) {
            head.append(name).append(": ").append(value).append("\r\n")
        }
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        if (body != null && body.isNotEmpty()) out.write(body)
        out.flush()
    }

    private fun writeSseHeaders(out: OutputStream) {
        val head = buildString(256) {
            append("HTTP/1.1 200 OK\r\n")
            append("Connection: close\r\n")
            append(CORS_HEADERS)
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("X-Accel-Buffering: no\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("\r\n")
        }
        out.write(head.toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    // --------------------------------------------------------------------- sse

    private fun relaySse(connection: HttpURLConnection, out: OutputStream, model: String) {
        writeSseHeaders(out)
        val chunked = ChunkedWriter(out)
        var sawDone = false
        try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.startsWith("data:")) {
                        val payload = line.substring(5).trim()
                        if (payload == "[DONE]") {
                            sawDone = true
                            chunked.writeLine(line)
                        } else if (payload.isEmpty()) {
                            chunked.writeLine(line)
                        } else {
                            chunked.writeLine("data: " + rewriteModel(payload, model))
                        }
                    } else {
                        chunked.writeLine(line)
                    }
                }
            }
            if (!sawDone) {
                chunked.writeLine("")
                chunked.writeLine("data: [DONE]")
                chunked.writeLine("")
            }
            chunked.finish()
        } catch (_: Throwable) {
            runCatching {
                if (!sawDone) {
                    chunked.writeLine("")
                    chunked.writeLine("data: [DONE]")
                    chunked.writeLine("")
                }
                chunked.finish()
            }
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun rewriteModel(payload: String, model: String): String =
        runCatching {
            val json = JSONObject(payload)
            json.put("model", model)
            json.toString()
        }.getOrDefault(payload)

    private fun rewriteModelBytes(bytes: ByteArray, model: String): ByteArray =
        runCatching {
            val json = JSONObject(String(bytes, Charsets.UTF_8))
            json.put("model", model)
            json.toString().toByteArray(Charsets.UTF_8)
        }.getOrDefault(bytes)

    // ----------------------------------------------------------------- helpers

    private fun readLimited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
            if (out.size() > MAX_RESPONSE_BYTES) break
        }
        return out.toByteArray()
    }

    private fun normalizePath(path: String): String {
        if (path.length <= 1) return "/"
        val trimmed = path.trimEnd('/')
        return trimmed.ifEmpty { "/" }
    }

    private fun notifyServed(
        request: HttpRequest,
        status: Int,
        model: String?,
        keyId: String?,
    ) {
        emit(RelayEvent.RequestServed(request.method, request.path, status, model, keyId))
    }

    private fun emit(event: RelayEvent) {
        runCatching { onEvent(event) }
    }

    private fun healthJson(): JSONObject = JSONObject().apply {
        put("status", "ok")
        put("relay", "horn-ai-studio")
        put("port", snapshotProvider().port)
    }

    private fun rootJson(): JSONObject = JSONObject().apply {
        put("name", "diskinfer API Relay")
        put("object", "relay")
        put("endpoints", JSONArray().apply {
            put("/health")
            put("/v1/models")
            put("/v1/models/{id}")
            put("/v1/chat/completions")
        })
    }

    private fun reasonOf(status: Int): String = when (status) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Response"
    }

    // ------------------------------------------------------------------ types

    private class HttpRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    ) {
        val path: String get() = target.substringBefore('?').ifEmpty { "/" }

        fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    }

    private class HttpFailure(
        val status: Int,
        message: String?,
        val type: String = "invalid_request_error",
    ) : Exception(message)

    private class ChunkedWriter(private val out: OutputStream) {
        fun writeLine(line: String) {
            writeBytes((line + "\n").toByteArray(Charsets.UTF_8))
        }

        fun writeBytes(bytes: ByteArray) {
            out.write((Integer.toHexString(bytes.size) + "\r\n").toByteArray(Charsets.ISO_8859_1))
            if (bytes.isNotEmpty()) out.write(bytes)
            out.write(CRLF_BYTES)
            out.flush()
        }

        fun finish() {
            out.write("0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    private companion object {
        const val REQUEST_TIMEOUT_MS = 30_000
        const val MAX_HEADER_LINE = 8 * 1024
        const val MAX_HEADER_BYTES = 32 * 1024
        const val MAX_BODY_BYTES = 16L * 1024 * 1024
        const val MAX_RESPONSE_BYTES = 32 * 1024 * 1024
        const val JSON_CONTENT_TYPE = "application/json; charset=utf-8"
        const val AUTH_HINT =
            "缺少或无效的 API 密钥。请在 API 管理器中生成 sk- 密钥，并使用 " +
                "Authorization: Bearer <key> 请求"
        const val CORS_HEADERS =
            "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Headers: Authorization, Content-Type, X-Api-Key\r\n" +
                "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n"
    }
}

private val CRLF_BYTES = "\r\n".toByteArray(Charsets.ISO_8859_1)
