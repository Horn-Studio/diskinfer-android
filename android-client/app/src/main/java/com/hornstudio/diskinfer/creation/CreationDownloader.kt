/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). Download behaviour and package file lists follow
 * data/Model.kt and service/ModelDownloadService.kt.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.creation

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.UUID

data class CreationDownloadUpdate(
    val title: String,
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val state: String = "下载中",
    val error: String = "",
)

data class CreationRemoteRepo(
    val id: String,
    val downloads: Long = 0L,
    val likes: Int = 0,
    val pipeline: String = "",
    val tags: List<String> = emptyList(),
)

data class CreationRemoteFile(val path: String, val size: Long = 0L) {
    val name: String get() = path.substringAfterLast('/')
}

class CreationCancelledException : IOException("已取消")

/**
 * Downloads Local Dream packages from HuggingFace or hf-mirror. Only called on
 * an explicit user action; the built-in catalog itself never touches network.
 */
class CreationDownloader(
    @Suppress("UNUSED_PARAMETER") context: Context,
    private val store: CreationStore,
) {
    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var cancelled = false

    fun reset() {
        cancelled = false
    }

    fun cancel() {
        cancelled = true
        runCatching { activeConnection?.disconnect() }
    }

    private fun checkCancelled() {
        if (cancelled) throw CreationCancelledException()
    }

    // ------------------------------------------------------------------ spec
    fun downloadSpec(
        spec: CreationModelSpec,
        preferMirror: Boolean,
        onUpdate: (CreationDownloadUpdate) -> Unit,
    ): CreationInstallResult {
        reset()
        val suffix = CreationDevice.chipsetSuffix()
        val primary = CreationCatalog.downloadBase(preferMirror).removeSuffix("/")
        val fallback = CreationCatalog.downloadBase(!preferMirror).removeSuffix("/")
        val bases = listOf(primary, fallback).distinct()

        val zipPath = CreationCatalog.resolveZipPath(spec, suffix)
        if (zipPath != null) {
            val target = File(store.downloadsDir, "${spec.id}.zip")
            val downloaded = downloadWithFallback(bases, zipPath, target, spec.name, onUpdate)
                ?: return CreationInstallResult.Failed("下载失败：无法连接下载源")
            onUpdate(CreationDownloadUpdate(spec.name, downloaded.length(), downloaded.length(), "校验中"))
            val result = store.installZip(downloaded, spec.backend, spec.name, spec.id)
            if (result is CreationInstallResult.Ok) {
                downloaded.delete()
            }
            return result
        }

        if (!spec.isPackage) {
            return CreationInstallResult.Failed("此模型没有配置下载地址，请使用本地导入")
        }

        val temp = File(store.modelsDir, ".tmp-${spec.id}-${UUID.randomUUID()}")
        temp.mkdirs()
        var completedBytes = 0L
        var completedTotal = 0L
        try {
            for ((index, part) in spec.source.files.withIndex()) {
                checkCancelled()
                val target = File(temp, part.localName)
                val label = "${spec.name}（${index + 1}/${spec.source.files.size}）"
                val baseDone = completedBytes
                val baseTotal = completedTotal
                val file = downloadPartWithFallback(bases, part.remotePath, target, label) { done, total ->
                    onUpdate(
                        CreationDownloadUpdate(
                            title = label,
                            doneBytes = baseDone + done,
                            totalBytes = baseTotal + if (total > 0L) total else 0L,
                            state = "下载中",
                        )
                    )
                } ?: return CreationInstallResult.Failed("下载失败：${part.localName}")
                completedBytes += file.length()
                completedTotal += file.length()
            }
            onUpdate(CreationDownloadUpdate(spec.name, completedTotal, completedTotal, "校验中"))
            return store.installDirectory(temp, spec.backend, spec.name, spec.id)
        } finally {
            runCatching { temp.deleteRecursively() }
        }
    }

    private fun downloadWithFallback(
        bases: List<String>,
        path: String,
        target: File,
        title: String,
        onUpdate: (CreationDownloadUpdate) -> Unit,
    ): File? {
        var lastError = ""
        for (base in bases) {
            checkCancelled()
            try {
                val url = buildUrl(base, path)
                downloadFile(url, target) { done, total ->
                    onUpdate(CreationDownloadUpdate(title, done, total, "下载中"))
                }
                if (target.isFile && target.length() > 0L) return target
            } catch (c: CreationCancelledException) {
                throw c
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                onUpdate(CreationDownloadUpdate(title, 0, 0, "下载中", lastError))
                runCatching { target.delete() }
            }
        }
        onUpdate(CreationDownloadUpdate(title, 0, 0, "失败", lastError.ifBlank { "下载源不可用" }))
        return null
    }

    private fun downloadPartWithFallback(
        bases: List<String>,
        path: String,
        target: File,
        title: String,
        onBytes: (Long, Long) -> Unit,
    ): File? {
        var lastError = ""
        for (base in bases) {
            checkCancelled()
            try {
                val url = buildUrl(base, path)
                downloadFile(url, target, onBytes)
                if (target.isFile && target.length() > 0L) return target
            } catch (c: CreationCancelledException) {
                throw c
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
                runCatching { target.delete() }
            }
        }
        throw IOException("$title 下载失败：${lastError.ifBlank { "下载源不可用" }}")
    }

    // ------------------------------------------------------------- repo zips
    fun downloadRepoZip(
        repoId: String,
        file: CreationRemoteFile,
        preferMirror: Boolean,
        onUpdate: (CreationDownloadUpdate) -> Unit,
    ): CreationInstallResult {
        reset()
        val bases = listOf(
            CreationCatalog.downloadBase(preferMirror).removeSuffix("/"),
            CreationCatalog.downloadBase(!preferMirror).removeSuffix("/"),
        ).distinct()
        val target = File(store.downloadsDir, "repo-${CreationFormat.slug(repoId)}-${file.name}")
        val path = "$repoId/resolve/main/${file.path}"
        val downloaded = downloadWithFallback(bases, path, target, file.name, onUpdate)
            ?: return CreationInstallResult.Failed("下载失败：无法连接下载源")
        onUpdate(CreationDownloadUpdate(file.name, downloaded.length(), downloaded.length(), "校验中"))
        val result = store.installZip(downloaded, null, file.name.removeSuffix(".zip"), null)
        if (result is CreationInstallResult.Ok) {
            downloaded.delete()
        }
        return result
    }

    // ----------------------------------------------------------- hf-mirror api
    fun searchRepos(query: String, preferMirror: Boolean): List<CreationRemoteRepo> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val bases = listOf(
            CreationCatalog.downloadBase(preferMirror).removeSuffix("/"),
            CreationCatalog.downloadBase(!preferMirror).removeSuffix("/"),
        ).distinct()
        for (base in bases) {
            val body = httpGet("$base/api/models?search=${encode(q)}&limit=20&full=true")
                ?: continue
            val parsed = parseRepos(body)
            if (parsed.isNotEmpty()) return parsed
        }
        return emptyList()
    }

    fun repoFiles(repoId: String, preferMirror: Boolean): List<CreationRemoteFile> {
        val bases = listOf(
            CreationCatalog.downloadBase(preferMirror).removeSuffix("/"),
            CreationCatalog.downloadBase(!preferMirror).removeSuffix("/"),
        ).distinct()
        for (base in bases) {
            val body = httpGet("$base/api/models/$repoId") ?: continue
            val files = parseRepoFiles(body)
            if (files.isNotEmpty()) return files
        }
        return emptyList()
    }

    private fun parseRepos(body: String): List<CreationRemoteRepo> = try {
        val arr = JSONArray(body)
        val out = ArrayList<CreationRemoteRepo>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            val tags = o.optJSONArray("tags")?.let { tagArray ->
                (0 until tagArray.length()).mapNotNull { idx ->
                    tagArray.optString(idx).takeIf { it.isNotBlank() }
                }
            } ?: emptyList()
            out.add(
                CreationRemoteRepo(
                    id = id,
                    downloads = o.optLong("downloads"),
                    likes = o.optInt("likes"),
                    pipeline = o.optString("pipeline_tag"),
                    tags = tags,
                )
            )
        }
        out
    } catch (_: Exception) {
        emptyList()
    }

    private fun parseRepoFiles(body: String): List<CreationRemoteFile> = try {
        val root = JSONObject(body)
        val arr = root.optJSONArray("siblings") ?: JSONArray()
        val out = ArrayList<CreationRemoteFile>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val path = o.optString("rfilename")
            if (path.isBlank() || !path.endsWith(".zip", ignoreCase = true)) continue
            out.add(CreationRemoteFile(path, o.optLong("size")))
        }
        out.sortedBy { it.size }
    } catch (_: Exception) {
        emptyList()
    }

    // ---------------------------------------------------------------- private
    private fun downloadFile(
        url: String,
        target: File,
        onBytes: (Long, Long) -> Unit = { _, _ -> },
    ) {
        checkCancelled()
        val existing = if (target.isFile) target.length() else 0L
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                if (existing > 0L) setRequestProperty("Range", "bytes=$existing-")
            }
            activeConnection = connection
            val code = connection.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            val append = code == 206 && existing > 0L
            val contentLength = connection.contentLengthLong
            val total = when {
                contentLength > 0L && append -> contentLength + existing
                contentLength > 0L -> contentLength
                else -> 0L
            }
            if (total > 0L) {
                val free = store.freeBytes()
                if (free in 1 until total + 256L * 1024 * 1024) {
                    throw IOException(
                        "存储空间不足：需要约 ${CreationFormat.bytes(total)}，剩余 ${CreationFormat.bytes(free)}"
                    )
                }
            }
            var done = if (append) existing else 0L
            if (!append && target.isFile) target.delete()
            target.parentFile?.mkdirs()
            connection.inputStream.use { input ->
                FileOutputStream(target, append).use { output ->
                    val buffer = ByteArray(256 * 1024)
                    var lastReport = 0L
                    while (true) {
                        checkCancelled()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        done += read
                        if (done - lastReport > 2L * 1024 * 1024) {
                            lastReport = done
                            onBytes(done, total)
                        }
                    }
                }
            }
            onBytes(done, total)
        } catch (c: CreationCancelledException) {
            throw c
        } finally {
            runCatching { connection?.disconnect() }
            if (activeConnection === connection) activeConnection = null
        }
    }

    private fun httpGet(url: String, timeoutMs: Int = 20_000): String? {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            activeConnection = connection
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { connection?.disconnect() }
            if (activeConnection === connection) activeConnection = null
        }
    }

    private fun buildUrl(base: String, path: String): String {
        val encoded = path.split('/').joinToString("/") { segment ->
            encode(segment)
        }
        return "$base/$encoded?download=true"
    }

    private fun encode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    companion object {
        private const val USER_AGENT = "diskinfer-creation/1.0 (local-dream port)"
    }
}
