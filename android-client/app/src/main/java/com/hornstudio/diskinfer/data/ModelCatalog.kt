package com.hornstudio.diskinfer.data

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

enum class ModelSource(val key: String, val label: String, val base: String) {
    MODELSCOPE("modelscope", "ModelScope", "https://modelscope.cn"),
    HF_MIRROR("hf-mirror", "hf-mirror", "https://hf-mirror.com"),
    HUGGINGFACE("huggingface", "HuggingFace", "https://huggingface.co");

    companion object {
        fun from(key: String?): ModelSource = entries.firstOrNull { it.key == key } ?: MODELSCOPE
    }
}

data class RemoteModel(
    val id: String,
    val downloads: Long = 0,
    val likes: Int = 0,
    val pipeline: String = "",
    val tags: List<String> = emptyList(),
) {
    val author: String get() = id.substringBefore("/", "")
    val name: String get() = id.substringAfter("/", id)
    val looksLikeGguf: Boolean
        get() = id.contains("gguf", true) || tags.any { it.equals("gguf", true) }
}

data class RepoFile(
    val path: String,
    val size: Long = 0,
) {
    val name: String get() = path.substringAfterLast('/')
    val isVision: Boolean
        get() = name.contains("mmproj", true) || name.contains("projector", true)
    val isGguf: Boolean get() = name.endsWith(".gguf", true)
    val quant: String?
        get() = QUANT_REGEX.find(name)?.value?.uppercase()
    companion object {
        private val QUANT_REGEX = Regex(
            "(?i)(IQ\\d+_[A-Z]+|Q\\d+_K_[A-Z]+|Q\\d+_K|Q\\d+_[01]|Q\\d+|F16|BF16|FP16|FP32|MXFP4)"
        )
    }
}

data class RepoDetail(
    val model: RemoteModel,
    val files: List<RepoFile>,
) {
    val ggufFiles: List<RepoFile> get() = files.filter { it.isGguf && !it.isVision }
    val visionFiles: List<RepoFile> get() = files.filter { it.isGguf && it.isVision }
}

object ModelCatalog {
    private const val HF_MIRROR_BASE = "https://hf-mirror.com"
    private const val HF_BASE = "https://huggingface.co"
    private const val MODELSCOPE_BASE = "https://modelscope.cn"

    @Volatile
    private var hfDirectProbe: Boolean? = null

    private fun hfDirectReachable(): Boolean {
        hfDirectProbe?.let { return it }
        val ok = httpGet("$HF_BASE/api/models?limit=1", 5_000) != null
        hfDirectProbe = ok
        return ok
    }

    private fun httpGet(url: String, timeoutMs: Int = 20_000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "diskinfer-android/1.2.0")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun httpGetRetry(url: String, timeoutMs: Int = 15_000, attempts: Int = 2): String? {
        repeat(attempts) {
            val body = httpGet(url, timeoutMs)
            if (body != null) return body
            Thread.sleep(250)
        }
        return null
    }

    private fun httpGetWithLink(url: String, timeoutMs: Int = 15_000): Pair<String?, String?> {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("User-Agent", "diskinfer-android/1.2.0")
            conn.setRequestProperty("Accept", "application/json")
            if (conn.responseCode !in 200..299) return null to null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            body to conn.getHeaderField("Link")
        } catch (_: Exception) {
            null to null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun nextPage(base: String, link: String?): String? {
        if (link.isNullOrBlank()) return null
        val m = Regex("<([^>]+)>;\\s*rel=\"next\"").find(link) ?: return null
        var next = m.groupValues[1].replace("&amp;", "&")
        next = next.replace("https://huggingface.co", base)
        if (!next.startsWith("http")) next = base + next
        return next
    }

    private fun httpPutJson(url: String, body: String, timeoutMs: Int = 30_000): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "PUT"
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.setRequestProperty("User-Agent", "diskinfer-android/1.2.0")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    fun recommended(source: ModelSource): List<RemoteModel> = when (source) {
        ModelSource.MODELSCOPE -> {
            modelScopeList("gguf", 100)
                .filter { it.isGgufModel() }
                .distinctBy { it.id }
                .take(40)
        }
        ModelSource.HF_MIRROR -> hfRecommended(listOf(HF_MIRROR_BASE))
        ModelSource.HUGGINGFACE -> {
            val direct = if (hfDirectReachable()) hfRecommended(listOf(HF_BASE)) else emptyList()
            if (direct.isNotEmpty()) direct else hfRecommended(listOf(HF_MIRROR_BASE))
        }
    }

    fun search(source: ModelSource, query: String): List<RemoteModel> {
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return when (source) {
            ModelSource.MODELSCOPE -> modelScopeSearch(q)
            ModelSource.HF_MIRROR -> hfSearch(listOf(HF_MIRROR_BASE), q)
            ModelSource.HUGGINGFACE -> {
                val direct = if (hfDirectReachable()) hfSearch(listOf(HF_BASE), q) else emptyList()
                if (direct.isNotEmpty()) direct else hfSearch(listOf(HF_MIRROR_BASE), q)
            }
        }
    }

    fun repo(source: ModelSource, repoId: String): RepoDetail? {
        val id = repoId.trim().trim('/')
        if (id.isBlank()) return null
        return when (source) {
            ModelSource.MODELSCOPE -> repoModelScope(id)
            ModelSource.HF_MIRROR, ModelSource.HUGGINGFACE -> {
                val bases = when (source) {
                    ModelSource.HUGGINGFACE -> if (hfDirectReachable()) {
                        listOf(HF_BASE, HF_MIRROR_BASE)
                    } else {
                        listOf(HF_MIRROR_BASE)
                    }
                    else -> listOf(HF_MIRROR_BASE)
                }
                for (base in bases) {
                    repoHf(base, id)?.let { return it }
                }
                null
            }
        }
    }

    private fun repoHf(base: String, id: String): RepoDetail? {
        val body = httpGetRetry("$base/api/models/$id?blobs=true", 20_000) ?: return null
        return try {
            val o = JSONObject(body)
            val tags = o.optJSONArray("tags")?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            } ?: emptyList()
            val model = RemoteModel(
                id = o.optString("id", id),
                downloads = o.optLong("downloads"),
                likes = o.optInt("likes"),
                pipeline = o.optString("pipeline_tag"),
                tags = tags,
            )
            val files = ArrayList<RepoFile>()
            val siblings = o.optJSONArray("siblings") ?: JSONArray()
            for (i in 0 until siblings.length()) {
                val s = siblings.optJSONObject(i) ?: continue
                val name = s.optString("rfilename")
                if (name.isBlank()) continue
                files.add(RepoFile(name, s.optLong("size")))
            }
            RepoDetail(model, files)
        } catch (_: Exception) {
            null
        }
    }

    private fun modelScopeList(name: String, pageSize: Int): List<RemoteModel> {
        val body = JSONObject().apply {
            put("PageSize", pageSize.coerceIn(1, 100))
            put("PageNumber", 1)
            put("SortBy", "DownloadsCount")
            put("Target", "")
            put("SingleCriterion", JSONArray())
            put("Name", name)
        }
        val raw = httpPutJson("$MODELSCOPE_BASE/api/v1/models", body.toString()) ?: return emptyList()
        return try {
            val data = JSONObject(raw).optJSONObject("Data") ?: return emptyList()
            val arr = data.optJSONArray("Models") ?: return emptyList()
            val out = ArrayList<RemoteModel>()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val modelName = m.optString("Name")
                if (modelName.isBlank()) continue
                val owner = m.optString("Path").trim('/')
                if (owner.isBlank()) continue
                val tags = m.optJSONArray("Tags")?.let { ta ->
                    (0 until ta.length()).mapNotNull { ta.optString(it).takeIf { s -> s.isNotBlank() } }
                } ?: emptyList()
                var pipeline = ""
                val tasks = m.optJSONArray("Tasks")
                if (tasks != null && tasks.length() > 0) {
                    val task = tasks.optJSONObject(0)
                    pipeline = task?.optString("Name").orEmpty()
                    if (pipeline.isBlank()) pipeline = task?.optString("ChineseName").orEmpty()
                }
                if (pipeline.isBlank()) pipeline = cleanPipeline(m.optString("ModelType"))
                out.add(
                    RemoteModel(
                        id = "$owner/$modelName",
                        downloads = m.optLong("Downloads"),
                        likes = m.optInt("Stars"),
                        pipeline = pipeline,
                        tags = tags,
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun modelScopeSearch(q: String): List<RemoteModel> {
        val merged = LinkedHashMap<String, RemoteModel>()
        // Query the keyword alone, plus keyword + gguf; the latter is noisier but adds
        // GGUF repos whose display name does not contain the exact keyword casing.
        val terms = q.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        for (name in listOf(q, "$q gguf")) {
            if (name != q && merged.size >= 8) break
            for (m in modelScopeList(name, 80)) {
                if (!m.isGgufModel()) continue
                if (!terms.all { term -> m.matchesTerm(term) }) continue
                merged.putIfAbsent(m.id, m)
            }
            if (name == q && merged.size >= 8) break
        }
        return merged.values.take(50)
    }

    private fun hfRecommended(bases: List<String>): List<RemoteModel> {
        val merged = LinkedHashMap<String, RemoteModel>()
        for (base in bases) {
            // Trending is capped at 20 by the mirror; keep only actual GGUF repos.
            parseTrending(httpGet("$base/api/trending?limit=20&type=model", 15_000))
                .filter { it.looksLikeGguf }
                .forEach { merged.putIfAbsent(it.id, it) }

            // Actual GGUF repos, sorted by HF default; follow one cursor page so the
            // hot list has more than the 20 results returned per request.
            val paths = listOf(
                "/api/models?filter=gguf&limit=20&full=true",
                "/api/models?search=GGUF&filter=gguf&limit=20&full=true",
            )
            for (path in paths) {
                var url: String? = base + path
                var page = 0
                while (url != null && page < 2) {
                    val (body, link) = httpGetWithLink(url, 15_000)
                    parseHfModelArray(body)
                        .filter { it.looksLikeGguf }
                        .forEach { merged.putIfAbsent(it.id, it) }
                    url = nextPage(base, link)
                    page++
                }
                if (merged.size >= 30) break
            }
            if (merged.size >= 30) break
        }
        return merged.values.toList()
    }

    private fun hfSearch(bases: List<String>, q: String): List<RemoteModel> {
        for (base in bases) {
            val merged = LinkedHashMap<String, RemoteModel>()
            val paths = listOf(
                "/api/models?search=${enc(q)}&filter=gguf&limit=20&full=true",
                "/api/models?search=${enc("$q gguf")}&filter=gguf&limit=20&full=true",
                "/api/models?search=${enc(q)}&limit=20&full=true",
            )
            for (path in paths) {
                val list = parseHfModelArray(httpGetRetry(base + path, 15_000))
                    .filter { it.looksLikeGguf }
                list.forEach { merged.putIfAbsent(it.id, it) }
                if (merged.size >= 20) break
            }
            if (merged.isNotEmpty()) return merged.values.toList()
        }
        return emptyList()
    }

    private fun repoModelScope(id: String): RepoDetail? {
        val detail = httpGet("$MODELSCOPE_BASE/api/v1/models/$id") ?: return null
        val filesBody = httpGet("$MODELSCOPE_BASE/api/v1/models/$id/repo/files?Revision=master&Recursive=true")
            ?: return null
        return try {
            val d = JSONObject(detail).optJSONObject("Data") ?: return null
            val taskArr = d.optJSONArray("Tasks")
            val pipeline = if (taskArr != null && taskArr.length() > 0) {
                val task = taskArr.optJSONObject(0)
                task?.optString("Name").orEmpty().ifBlank { task?.optString("ChineseName").orEmpty() }
            } else {
                d.optString("ModelType")
            }
            val tags = d.optJSONArray("Tags")?.let { ta ->
                (0 until ta.length()).mapNotNull { ta.optString(it).takeIf { s -> s.isNotBlank() } }
            } ?: emptyList()
            val model = RemoteModel(
                id = id,
                downloads = d.optLong("Downloads"),
                likes = d.optInt("Stars"),
                pipeline = pipeline,
                tags = tags,
            )
            val arr = JSONObject(filesBody).optJSONObject("Data")?.optJSONArray("Files") ?: JSONArray()
            val files = ArrayList<RepoFile>()
            for (i in 0 until arr.length()) {
                val f = arr.optJSONObject(i) ?: continue
                if (f.optString("Type") != "blob") continue
                val path = f.optString("Path")
                if (path.isBlank()) continue
                files.add(RepoFile(path, f.optLong("Size")))
            }
            RepoDetail(model, files)
        } catch (_: Exception) {
            null
        }
    }

    fun downloadUrl(source: ModelSource, repoId: String, path: String): String {
        val id = repoId.trim().trim('/')
        return when (source) {
            ModelSource.MODELSCOPE ->
                "$MODELSCOPE_BASE/api/v1/models/$id/repo?Revision=master&FilePath=${enc(path)}"
            ModelSource.HF_MIRROR ->
                "$HF_MIRROR_BASE/$id/resolve/main/${path.split('/').joinToString("/") { enc(it) }}?download=true"
            ModelSource.HUGGINGFACE ->
                // Direct HuggingFace is often unreachable from mainland China; the mirror
                // serves the same files. Keep the selected source label, download via mirror.
                "$HF_MIRROR_BASE/$id/resolve/main/${path.split('/').joinToString("/") { enc(it) }}?download=true"
        }
    }

    private fun parseTrending(body: String?): List<RemoteModel> {
        if (body == null) return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("recentlyTrending") ?: return emptyList()
            val out = ArrayList<RemoteModel>()
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                if (item.optString("repoType") != "model") continue
                val r = item.optJSONObject("repoData") ?: continue
                val id = r.optString("id")
                if (id.isBlank()) continue
                val tags = r.optJSONArray("tags")?.let { ta ->
                    (0 until ta.length()).mapNotNull { ta.optString(it).takeIf { s -> s.isNotBlank() } }
                } ?: emptyList()
                out.add(
                    RemoteModel(
                        id = id,
                        downloads = r.optLong("downloads"),
                        likes = r.optInt("likes"),
                        pipeline = r.optString("pipeline_tag"),
                        tags = tags,
                    )
                )
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun parseHfModelArray(body: String?): List<RemoteModel> {
        if (body == null) return emptyList()
        return try {
            val arr = JSONArray(body)
            val out = ArrayList<RemoteModel>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (id.isBlank()) continue
                val tags = o.optJSONArray("tags")?.let { ta ->
                    (0 until ta.length()).mapNotNull { ta.optString(it).takeIf { s -> s.isNotBlank() } }
                } ?: emptyList()
                out.add(
                    RemoteModel(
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
    }

    private fun RemoteModel.isGgufModel(): Boolean =
        looksLikeGguf || tags.any { it.equals("gguf", true) } ||
            name.contains("gguf", true)

    private fun RemoteModel.matchesTerm(term: String): Boolean =
        id.contains(term, true) || tags.any { it.contains(term, true) } ||
            pipeline.contains(term, true) || name.contains(term, true)

    private fun cleanPipeline(raw: String): String {
        val v = raw.trim()
        if (v.startsWith("[")) {
            return try {
                val arr = JSONArray(v)
                if (arr.length() > 0) arr.optString(0) else ""
            } catch (_: Exception) {
                ""
            }
        }
        return v
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
}
