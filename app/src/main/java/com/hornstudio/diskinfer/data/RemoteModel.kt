package com.hornstudio.diskinfer.data

import android.content.Context
import org.json.JSONArray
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
/** Localhost HTTP Range relay used by the native diskinfer engine. */
class RemoteRangeProxy(
    private val upstreams: List<String>,
    private val auth: String,
) {
    constructor(upstream: String, auth: String) : this(listOf(upstream), auth)

    private val running = AtomicBoolean(false)
    // Bind IPv4 explicitly: native remote reads connect to 127.0.0.1, while
    // getLoopbackAddress() can resolve to ::1 on Android and leave the proxy
    // unreachable.
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val workers = Executors.newFixedThreadPool(8)
    val port: Int = server.localPort
    val url: String = "http://127.0.0.1:$port/model"
    // the engine replaces {} with the model file index (split GGUF shards)
    val urlPattern: String = "http://127.0.0.1:$port/model{}"
    private var thread: Thread? = null
    private val pools: List<UpstreamPool> = upstreams.map { UpstreamPool(it, auth) }
    // big engine reads are split into parallel Range sub-requests: several TCP
    // flows aggregate better over emulator/Wi-Fi NAT than one serial stream
    private val fetchPool = Executors.newFixedThreadPool(8)
    private val startedAt = System.currentTimeMillis()
    private val requestCount = java.util.concurrent.atomic.AtomicLong()
    private val byteCount = java.util.concurrent.atomic.AtomicLong()

    fun start() {
        android.util.Log.i("RemoteProxy", "listening $urlPattern -> $upstreams")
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
        fetchPool.shutdownNow()
        pools.forEach { it.close() }
        val seconds = ((System.currentTimeMillis() - startedAt) / 1000.0).coerceAtLeast(0.001)
        android.util.Log.i(
            "RemoteProxy",
            "closed: ${requestCount.get()} requests, ${byteCount.get() / 1048576.0} MiB in ${"%.1f".format(seconds)} s (${"%.1f".format(byteCount.get() / 1048576.0 / seconds)} MiB/s)",
        )
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            val reader = try {
                s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            } catch (_: Exception) {
                return
            }
            val out = s.getOutputStream()
            while (running.get()) {
                val requestLine = try {
                    reader.readLine()
                } catch (_: Exception) {
                    break
                } ?: break
                if (requestLine.isBlank()) continue
                val parts = requestLine.split(' ')
                if (parts.size < 2 || parts[0] != "GET") {
                    writeResponse(out, 405, "Method Not Allowed", ByteArray(0), close = true)
                    break
                }
                var closeAfter = false
                var range: String? = null
                while (true) {
                    val line = try {
                        reader.readLine()
                    } catch (_: Exception) {
                        return
                    } ?: return
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx <= 0) continue
                    val k = line.substring(0, idx).trim()
                    val v = line.substring(idx + 1).trim()
                    when {
                        k.equals("Range", true) -> range = v
                        k.equals("Connection", true) && v.equals("close", true) -> closeAfter = true
                    }
                }
                var shardIndex = 0
                runCatching {
                    val path = parts[1].substringBefore('?')
                    val tail = path.removePrefix("/model").trim('/')
                    if (tail.isNotEmpty()) shardIndex = tail.toInt()
                }
                val parsed = parseRange(range)
                val pool = pools.getOrNull(shardIndex)
                if (parsed == null || pool == null) {
                    writeResponse(out, 416, "Range Not Satisfiable", ByteArray(0), close = true)
                    break
                }
                val (start, end) = parsed
                try {
                    val fetched = fetchParallel(pool, start, end)
                    requestCount.incrementAndGet()
                    byteCount.addAndGet(fetched.first.size.toLong())
                    writeRange(out, fetched.first, start, fetched.second, closeAfter)
                } catch (e: Exception) {
                    android.util.Log.w("RemoteProxy", "range $start-$end failed: ${e.message}")
                    writeResponse(out, 502, "Bad Gateway", ByteArray(0), close = true)
                    break
                }
                if (closeAfter) break
            }
        }
    }

    /** Splits a large Range request into up to 4 parallel sub-requests. */
    private fun fetchParallel(pool: UpstreamPool, start: Long, end: Long): Pair<ByteArray, Long> {
        val totalLen = end - start + 1
        if (totalLen < 2L * 1024 * 1024) return pool.fetch(start, end)
        val parts = 4
        val chunk = (totalLen + parts - 1) / parts
        val futures = ArrayList<java.util.concurrent.Future<Pair<ByteArray, Long>>>(parts)
        for (i in 0 until parts) {
            val s = start + i * chunk
            if (s > end) break
            val e = minOf(s + chunk - 1, end)
            futures.add(fetchPool.submit(java.util.concurrent.Callable { pool.fetch(s, e) }))
        }
        val data = ByteArray(totalLen.toInt())
        var total = -1L
        var offset = 0
        for (f in futures) {
            val (chunkData, chunkTotal) = f.get()
            chunkData.copyInto(data, offset, 0, minOf(chunkData.size, data.size - offset))
            offset += chunkData.size
            if (chunkTotal > 0) total = chunkTotal
        }
        return Pair(if (offset == data.size) data else data.copyOf(offset), total)
    }

    private fun writeRange(out: java.io.OutputStream, data: ByteArray, start: Long, total: Long, close: Boolean) {
        val contentRange = if (total > 0) "bytes $start-${start + data.size - 1}/$total"
                           else "bytes $start-${start + data.size - 1}/*"
        val head = buildString {
            append("HTTP/1.1 206 Partial Content\r\n")
            append("Content-Type: application/octet-stream\r\n")
            append("Content-Length: ${data.size}\r\n")
            append("Content-Range: $contentRange\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Connection: ${if (close) "close" else "keep-alive"}\r\n\r\n")
        }.toByteArray(Charsets.ISO_8859_1)
        out.write(head)
        out.write(data)
        out.flush()
    }

    private fun writeResponse(out: java.io.OutputStream, code: Int, message: String, body: ByteArray, close: Boolean) {
        val head = "HTTP/1.1 $code $message\r\nContent-Length: ${body.size}\r\nConnection: ${if (close) "close" else "keep-alive"}\r\n\r\n"
            .toByteArray(Charsets.ISO_8859_1)
        out.write(head)
        out.write(body)
        out.flush()
    }

    private fun parseRange(range: String?): Pair<Long, Long>? {
        if (range == null) return null
        val m = Regex("bytes=(\\d+)-(\\d*)").find(range) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val endText = m.groupValues[2]
        val end = if (endText.isBlank()) Long.MAX_VALUE else (endText.toLongOrNull() ?: return null)
        return Pair(start, end)
    }
}

/**
 * Keeps a few HTTP/1.1 connections alive per shard. The desktop remote server
 * supports keep-alive, which removes the TCP setup cost from every Range read.
 */
private class UpstreamPool(private val urlText: String, private val auth: String) {
    private class Conn(val socket: Socket, val input: java.io.BufferedInputStream, val output: java.io.OutputStream)

    private val u = URL(urlText)
    private val host = u.host
    private val port = if (u.port > 0) u.port else 80
    private val path = (u.path.ifBlank { "/" }) + (if (u.query.isNullOrBlank()) "" else "?${u.query}")
    private val idle = ArrayDeque<Conn>()
    private val lock = Any()

    fun close() {
        synchronized(lock) {
            idle.forEach { runCatching { it.socket.close() } }
            idle.clear()
        }
    }

    fun fetch(start: Long, end: Long): Pair<ByteArray, Long> {
        val want = (end - start + 1).coerceAtMost(64L * 1024 * 1024).toInt()
        val data = ByteArray(want)
        var got = 0
        var total = -1L
        var failures = 0
        while (got < want) {
            val conn = borrow()
            var reuse = false
            try {
                val (chunk, tot) = request(conn, start + got, start + want - 1)
                if (chunk.isNotEmpty()) {
                    chunk.copyInto(data, got)
                    got += chunk.size
                }
                if (tot > 0) total = tot
                reuse = !conn.socket.isClosed && chunk.isNotEmpty()
                failures = 0
            } catch (e: Exception) {
                failures++
                if (failures >= 10) throw e
                runCatching { conn.socket.close() }
            } finally {
                if (reuse) release(conn) else runCatching { conn.socket.close() }
            }
            if (got < want) {
                try { Thread.sleep((50L * (failures + 1)).coerceAtMost(400L)) } catch (_: InterruptedException) {}
            }
        }
        return Pair(data, total)
    }

    private fun borrow(): Conn {
        synchronized(lock) {
            while (idle.isNotEmpty()) {
                val c = idle.removeLast()
                if (!c.socket.isClosed) return c
            }
        }
        val s = Socket()
        s.connect(java.net.InetSocketAddress(host, port), 15000)
        s.soTimeout = 120000
        s.tcpNoDelay = true
        return Conn(s, java.io.BufferedInputStream(s.getInputStream()), s.getOutputStream())
    }

    private fun release(c: Conn) {
        synchronized(lock) {
            if (idle.size < 16 && !c.socket.isClosed) idle.addLast(c) else runCatching { c.socket.close() }
        }
    }

    /** Returns (body bytes, total size or -1). A short body means the server closed early. */
    private fun request(c: Conn, start: Long, end: Long): Pair<ByteArray, Long> {
        val req = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $host:$port\r\n")
            append("Range: bytes=$start-$end\r\n")
            append("Accept-Encoding: identity\r\n")
            append("Connection: keep-alive\r\n")
            if (auth.isNotBlank()) append("Authorization: $auth\r\n")
            append("\r\n")
        }
        c.output.write(req.toByteArray(Charsets.ISO_8859_1))
        c.output.flush()
        val headerBytes = java.io.ByteArrayOutputStream()
        var crlf = 0
        var done = false
        while (!done) {
            val b = c.input.read()
            if (b < 0) throw java.io.EOFException("upstream header eof")
            headerBytes.write(b)
            crlf = if ((crlf == 0 || crlf == 2) && b == 13) crlf + 1
                   else if ((crlf == 1 || crlf == 3) && b == 10) crlf + 1
                   else 0
            if (crlf >= 4) done = true
        }
        val lines = headerBytes.toString("ISO-8859-1").split("\r\n")
        val status = lines.firstOrNull().orEmpty()
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        if (code != 206 && code != 200) throw IllegalStateException("upstream $status")
        var contentLength = -1L
        var total = -1L
        var close = false
        for (line in lines) {
            val idx = line.indexOf(':')
            if (idx <= 0) continue
            val k = line.substring(0, idx).trim()
            val v = line.substring(idx + 1).trim()
            when {
                k.equals("Content-Length", true) -> contentLength = v.toLongOrNull() ?: -1L
                k.equals("Content-Range", true) -> total = v.substringAfterLast('/').trim().toLongOrNull() ?: -1L
                k.equals("Connection", true) && v.equals("close", true) -> close = true
            }
        }
        if (close) runCatching { c.socket.close() }
        var bodyLength = when {
            contentLength >= 0 -> contentLength
            end != Long.MAX_VALUE -> end - start + 1
            else -> 0L
        }
        if (bodyLength > (64L * 1024 * 1024)) bodyLength = 64L * 1024 * 1024
        val body = ByteArray(bodyLength.toInt())
        var got = 0
        while (got < body.size) {
            val n = c.input.read(body, got, body.size - got)
            if (n <= 0) break
            got += n
        }
        return Pair(if (got == body.size) body else body.copyOf(got), total)
    }
}

/** A model offered by the DisCInfer desktop "remote connection" server. */
data class DesktopShard(
    val index: Int,
    val name: String,
    val size: Long,
    val url: String,
)

data class DesktopRemoteModel(
    val id: String,
    val name: String,
    val displayName: String,
    val arch: String,
    val size: Long,
    val shards: List<DesktopShard>,
)

/**
 * Talks to the PC side "远程连接" server: scans the models it offers and mounts one
 * as a sparse local shard set whose large ranges are streamed through
 * [RemoteRangeProxy] while the engine runs.
 */
object DesktopModelClient {

    fun normalizeHost(input: String): String {
        var host = input.trim()
        if (host.isEmpty()) throw IllegalArgumentException("请输入桌面端 IP 地址")
        if (!host.startsWith("http://", true) && !host.startsWith("https://", true)) {
            host = "http://$host"
        }
        host = host.trimEnd('/')
        val afterScheme = host.substringAfter("://")
        if (!afterScheme.contains(':')) host += ":8765"
        return host
    }

    fun scan(host: String, token: String, timeoutMs: Int = 6000): List<DesktopRemoteModel> {
        val base = normalizeHost(host)
        val url = "$base/api/remote/models" + (if (token.isBlank()) "" else "?token=${urlEncode(token)}")
        val json = httpJson(url, token, timeoutMs)
        val models = json.optJSONArray("models") ?: return emptyList()
        val out = ArrayList<DesktopRemoteModel>(models.length())
        for (i in 0 until models.length()) {
            val m = models.optJSONObject(i) ?: continue
            val shardsJson = m.optJSONArray("shards") ?: JSONArray()
            val shards = ArrayList<DesktopShard>()
            for (j in 0 until shardsJson.length()) {
                val sh = shardsJson.optJSONObject(j) ?: continue
                shards.add(
                    DesktopShard(
                        index = sh.optInt("index", j),
                        name = sh.optString("name", "shard-$j.gguf"),
                        size = sh.optLong("size", 0L),
                        url = sh.optString("url", ""),
                    )
                )
            }
            if (shards.isEmpty()) continue
            out.add(
                DesktopRemoteModel(
                    id = m.optString("id"),
                    name = m.optString("name", shards.first().name),
                    displayName = m.optString("display_name", m.optString("name", shards.first().name)),
                    arch = m.optString("arch", ""),
                    size = m.optLong("size", shards.sumOf { it.size }),
                    shards = shards,
                )
            )
        }
        return out
    }

    fun mount(context: Context, host: String, modelId: String, token: String): ModelEntry {
        val base = normalizeHost(host)
        val extra = if (token.isBlank()) "" else "?token=${urlEncode(token)}"
        val manifestUrl = "$base/api/remote/manifest/$modelId$extra"
        val json = httpJson(manifestUrl, token, 15000)
        val display = json.optString("display_name", json.optString("model", "远程模型"))
        val arch = json.optString("arch", "")
        val headerBytes = json.optLong("header_bytes", 32L * 1024 * 1024)
        val shardsJson = json.optJSONArray("shards") ?: throw IllegalStateException("manifest 缺少 shards")
        val shards = ArrayList<DesktopShard>()
        for (j in 0 until shardsJson.length()) {
            val sh = shardsJson.optJSONObject(j) ?: continue
            val rawUrl = sh.optString("range_url", sh.optString("url", ""))
            if (rawUrl.isBlank()) continue
            val url = if (token.isBlank() || rawUrl.contains("token=")) rawUrl
                      else rawUrl + (if (rawUrl.contains('?')) "&" else "?") + "token=${urlEncode(token)}"
            shards.add(
                DesktopShard(
                    index = sh.optInt("index", j),
                    name = sh.optString("name", "shard-$j.gguf"),
                    size = sh.optLong("size", 0L),
                    url = url,
                )
            )
        }
        if (shards.isEmpty()) throw IllegalStateException("manifest 没有可分片")

        val root = File(context.filesDir, "remote-models/${modelId.ifBlank { "desktop" }}")
        root.mkdirs()
        val files = ArrayList<File>()
        for (sh in shards) {
            val f = File(root, sh.name.ifBlank { "shard-${sh.index}.gguf" })
            RandomAccessFile(f, "rw").use { raf -> raf.setLength(sh.size) }
            val head = minOf(headerBytes, sh.size).coerceAtLeast(1L)
            downloadRangeToFile(sh.url, token, 0L, head, f)
            files.add(f)
        }
        val first = files.first()
        val gguf = runCatching { Gguf.read(first) }.getOrNull()
        return ModelEntry(
            id = "desktop-$modelId",
            displayName = "$display (远程)",
            path = first.absolutePath,
            sizeBytes = shards.sumOf { it.size },
            arch = gguf?.architecture?.takeIf { it.isNotBlank() } ?: arch.ifBlank { "unknown" },
            iconKey = iconKeyFor(arch, display),
            addedAt = System.currentTimeMillis(),
            kind = ModelEntry.KIND_GGUF,
            supportsThinking = gguf?.chatTemplate?.lowercase()?.let {
                it.contains("enable_thinking") || it.contains("thinking")
            } ?: false,
            metadataChecked = true,
            remoteRangeUrl = shards.first().url,
            remoteManifestUrl = manifestUrl,
            remoteAuth = "",
            remoteHeaderBytes = headerBytes,
            remoteShardUrls = shards.map { it.url },
        )
    }

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private fun httpJson(url: String, token: String, timeoutMs: Int): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.requestMethod = "GET"
        conn.setRequestProperty("Accept", "application/json")
        if (token.isNotBlank()) conn.setRequestProperty("X-Auth-Token", token)
        val code = conn.responseCode
        if (code !in 200..299) throw IllegalStateException("桌面端返回 HTTP $code")
        return JSONObject(conn.inputStream.use { it.readBytes().toString(Charsets.UTF_8) })
    }

    private fun downloadRangeToFile(url: String, token: String, offset: Long, length: Long, file: File) {
        // Some LAN HTTP servers close a response a few bytes early (and a RST can
        // discard the tail). Ask for the missing remainder again instead of failing
        // the whole mount: this converges even when every connection loses a few bytes.
        var done = 0L
        var failures = 0
        while (done < length) {
            val got = try {
                downloadRangeOnce(url, token, offset + done, length - done, file)
            } catch (e: Exception) {
                failures++
                android.util.Log.w("DesktopModelClient", "range $offset+$length retry $failures: ${e.message}")
                try { Thread.sleep(300L * failures) } catch (_: InterruptedException) {}
                if (failures >= 10) throw e
                continue
            }
            if (got <= 0) {
                failures++
                if (failures >= 10) throw java.io.EOFException("分片 header 只收到 $done/$length 字节")
                continue
            }
            failures = 0
            done += got
        }
    }

    private fun downloadRangeOnce(url: String, token: String, offset: Long, length: Long, file: File): Long {
        // Android's HttpURLConnection/OkHttp occasionally throws "unexpected end of
        // stream" on long Range responses from simple local servers; use a raw
        // socket HTTP/1.1 client for the header window download instead.
        val u = URL(url)
        if (!u.protocol.equals("http", ignoreCase = true)) {
            return downloadRangeHttp(url, token, offset, length, file)
        }
        val host = u.host
        val port = if (u.port > 0) u.port else 80
        val path = (u.path.ifBlank { "/" }) + (if (u.query.isNullOrBlank()) "" else "?${u.query}")
        var gotTotal = 0L
        Socket().use { socket ->
            socket.connect(java.net.InetSocketAddress(host, port), 15000)
            socket.soTimeout = 120000
            val out = socket.getOutputStream()
            val req = buildString {
                append("GET $path HTTP/1.0\r\n")
                append("Host: $host:$port\r\n")
                append("Range: bytes=$offset-${offset + length - 1}\r\n")
                append("Accept-Encoding: identity\r\n")
                if (token.isNotBlank()) append("X-Auth-Token: $token\r\n")
                append("Connection: close\r\n\r\n")
            }
            out.write(req.toByteArray(Charsets.ISO_8859_1))
            out.flush()
            val rawInput = socket.getInputStream()
            // read until the end of the HTTP headers; byte-wise so no body byte is lost
            val headerBytes = java.io.ByteArrayOutputStream()
            var crlf = 0
            while (crlf < 4) {
                val b = rawInput.read()
                if (b < 0) throw java.io.EOFException("连接在响应头之前关闭")
                headerBytes.write(b)
                crlf = when {
                    (crlf == 0 || crlf == 2) && b == '\r'.code -> crlf + 1
                    (crlf == 1 || crlf == 3) && b == '\n'.code -> crlf + 1
                    else -> 0
                }
            }
            val headerText = headerBytes.toString("ISO-8859-1")
            val lines = headerText.split("\r\n")
            val status = lines.firstOrNull().orEmpty()
            val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            if (code != 206 && code != 200) throw IllegalStateException("分片返回 $status")
            var contentLength = -1L
            for (line in lines) {
                val idx = line.indexOf(':')
                if (idx <= 0) continue
                val k = line.substring(0, idx).trim()
                val v = line.substring(idx + 1).trim()
                if (k.equals("Content-Length", true)) contentLength = v.toLongOrNull() ?: -1L
            }
            RandomAccessFile(file, "rw").use { raf ->
                if (code == 200 && offset > 0) {
                    // server ignored Range: skip to the requested offset first
                    var skip = offset
                    while (skip > 0) {
                        val n = rawInput.read(ByteArray(minOf(skip, 1024L * 1024L).toInt()))
                        if (n <= 0) throw java.io.EOFException("skip failed")
                        skip -= n
                    }
                }
                raf.seek(offset)
                val buf = ByteArray(1024 * 1024)
                var got = 0L
                while (got < length) {
                    val n = rawInput.read(buf, 0, minOf(buf.size.toLong(), length - got).toInt())
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    got += n
                    gotTotal = got
                }
                if (code == 200 && contentLength > 0 && length > contentLength) {
                    throw java.io.EOFException("远端只返回 $contentLength 字节")
                }
            }
        }
        return gotTotal
    }

    private fun downloadRangeHttp(url: String, token: String, offset: Long, length: Long, file: File): Long {
        RandomAccessFile(file, "rw").use { raf ->
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 120000
            conn.requestMethod = "GET"
            conn.setRequestProperty("Range", "bytes=$offset-${offset + length - 1}")
            conn.setRequestProperty("Accept-Encoding", "identity")
            if (token.isNotBlank()) conn.setRequestProperty("X-Auth-Token", token)
            val code = conn.responseCode
            if (code !in listOf(200, 206)) throw IllegalStateException("分片返回 HTTP $code")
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
            return got
        }
    }
}
