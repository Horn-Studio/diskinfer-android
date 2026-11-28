package com.hornstudio.diskinfer.data

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URL
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Mounts a GGUF shard set that lives on a remote HTTP / WebDAV source.
 *
 * The local model file is a sparse file containing only the GGUF header prefix.
 * The large tensors stay remote; when the engine asks the in-app localhost
 * proxy for a byte range, [RemoteRangeProxy] forwards that Range request to the
 * remote manifest's /model endpoint.
 */
object RemoteModelManager {

    fun mount(
        context: Context,
        manifestUrl: String,
        username: String,
        password: String,
    ): ModelEntry {
        val url = manifestUrl.trim()
        require(url.startsWith("http://") || url.startsWith("https://")) {
            "清单地址必须是 http:// 或 https://"
        }
        val auth = basicAuth(username, password)
        val text = httpText(url, auth)
        val json = JSONObject(text)
        val size = json.optLong("size", 0L)
        require(size > 0) { "manifest 缺少 size" }
        val shardBytes = json.optLong("shard_bytes", 32L * 1024 * 1024)
        var headerBytes = json.optLong("header_bytes", minOf(size, shardBytes))
        headerBytes = headerBytes.coerceIn(1L, size)
        val rangeUrl = json.optString("range_url").ifBlank {
            url.substringBeforeLast('/') + "/model"
        }
        val modelName = json.optString("model", "remote-model.gguf")
        val authHeader = auth ?: ""

        val root = File(context.filesDir, "remote-models").apply { mkdirs() }
        val id = UUID.randomUUID().toString()
        val sparse = File(root, "$id.gguf")
        RandomAccessFile(sparse, "rw").use { raf -> raf.setLength(size) }
        downloadRangeToFile(rangeUrl, authHeader, 0L, headerBytes, sparse)

        val arch = Gguf.read(sparse)?.architecture ?: ""
        val nameTemplate = Gguf.read(sparse)?.chatTemplate
        return ModelEntry(
            id = id,
            displayName = "$modelName (远程)",
            path = sparse.absolutePath,
            sizeBytes = size,
            arch = arch.ifBlank { "unknown" },
            iconKey = iconKeyFor(arch, modelName),
            addedAt = System.currentTimeMillis(),
            kind = ModelEntry.KIND_GGUF,
            supportsThinking = nameTemplate?.lowercase()?.let {
                it.contains("enable_thinking") || it.contains("thinking")
            } ?: false,
            metadataChecked = true,
            remoteRangeUrl = rangeUrl,
            remoteManifestUrl = url,
            remoteAuth = authHeader,
            remoteHeaderBytes = headerBytes,
        )
    }

    private fun basicAuth(user: String, pass: String): String? {
        if (user.isBlank() && pass.isBlank()) return null
        val raw = "$user:$pass".toByteArray()
        return "Basic " + Base64.getEncoder().encodeToString(raw)
    }

    private fun httpText(url: String, auth: String?): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 20_000
        conn.readTimeout = 60_000
        conn.requestMethod = "GET"
        auth?.let { conn.setRequestProperty("Authorization", it) }
        conn.setRequestProperty("Accept", "application/json")
        return conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun downloadRangeToFile(
        rangeUrl: String,
        auth: String?,
        offset: Long,
        length: Long,
        file: File,
    ) {
        RandomAccessFile(file, "rw").use { raf ->
            val conn = URL(rangeUrl).openConnection() as HttpURLConnection
            conn.connectTimeout = 20_000
            conn.readTimeout = 120_000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
            conn.setRequestProperty("Accept-Encoding", "identity")
            auth?.let { conn.setRequestProperty("Authorization", it) }
            val code = conn.responseCode
            if (code !in listOf(200, 206)) throw IllegalStateException("远端返回 HTTP $code")
            raf.seek(offset)
            val buf = ByteArray(1024 * 1024)
            var got = 0L
            conn.inputStream.use { input ->
                while (got < length) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), length - got).toInt())
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    got += n
                }
            }
            if (got < length) throw IllegalStateException("远端 header 只收到 $got/$length 字节")
        }
    }
}

/** Localhost HTTP Range relay used by the native diskinfer engine. */
class RemoteRangeProxy(
    private val upstream: String,
    private val auth: String,
) {
    private val running = AtomicBoolean(false)
    // Bind IPv4 explicitly: native remote reads connect to 127.0.0.1, while
    // getLoopbackAddress() can resolve to ::1 on Android and leave the proxy
    // unreachable.
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newFixedThreadPool(4)
    val port: Int = server.localPort
    val url: String = "http://127.0.0.1:$port/model"
    private var thread: Thread? = null

    fun start() {
        android.util.Log.i("RemoteProxy", "listening $url -> $upstream")
        running.set(true)
        thread = Thread({
            while (running.get()) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                workers.execute { handle(socket) }
            }
        }, "remote-range-accept").apply { isDaemon = true; start() }
    }

    fun close() {
        running.set(false)
        runCatching { server.close() }
        thread?.interrupt()
        workers.shutdownNow()
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            try {
                val input = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                val requestLine = input.readLine() ?: return
                val parts = requestLine.split(' ')
                if (parts.size < 2 || parts[0] != "GET") {
                    writeResponse(s, 405, "Method Not Allowed", ByteArray(0))
                    return
                }
                var range: String? = null
                while (true) {
                    val line = input.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        val k = line.substring(0, idx).trim()
                        val v = line.substring(idx + 1).trim()
                        if (k.equals("Range", true)) range = v
                    }
                }
                val conn = URL(upstream).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000
                conn.readTimeout = 120_000
                conn.requestMethod = "GET"
                conn.setRequestProperty("Accept-Encoding", "identity")
                range?.let { conn.setRequestProperty("Range", it) }
                if (auth.isNotBlank()) conn.setRequestProperty("Authorization", auth)
                val code = conn.responseCode
                if (code !in listOf(200, 206)) {
                    writeResponse(s, code, "remote HTTP $code", ByteArray(0))
                    return
                }
                val body = conn.inputStream
                val headers = buildString {
                    append("HTTP/1.1 ${conn.responseCode} ${conn.responseMessage}\r\n")
                    append("Content-Type: application/octet-stream\r\n")
                    conn.getHeaderField("Content-Length")?.let { append("Content-Length: $it\r\n") }
                    conn.getHeaderField("Content-Range")?.let { append("Content-Range: $it\r\n") }
                    append("Accept-Ranges: bytes\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.ISO_8859_1)
                s.getOutputStream().apply { write(headers); flush() }
                body.use { input ->
                    val buf = ByteArray(1024 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        s.getOutputStream().write(buf, 0, n)
                        s.getOutputStream().flush()
                    }
                }
            } catch (e: Exception) {
                android.util.Log.e("RemoteProxy", "range failed", e)
            }
        }
    }

    private fun writeResponse(s: Socket, code: Int, message: String, body: ByteArray) {
        val head = "HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        s.getOutputStream().write(head)
        s.getOutputStream().write(body)
        s.getOutputStream().flush()
    }
}
