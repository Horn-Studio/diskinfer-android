/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). Directory layout, zip import and package installation follow
 * data/Model.kt and service/ModelDownloadService.kt.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.creation

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.compose.runtime.mutableStateListOf
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.zip.ZipInputStream

sealed class CreationInstallResult {
    data class Ok(val model: InstalledCreationModel) : CreationInstallResult()
    data class NeedsType(val files: List<String>) : CreationInstallResult()
    data class Failed(
        val message: String,
        val missing: List<String> = emptyList(),
    ) : CreationInstallResult()
}

private data class CreationManifest(
    val id: String,
    val name: String,
    val type: CreationBackendType,
    val specId: String?,
    val installedAt: Long,
)

/**
 * Owns the on-disk creation model library:
 *   files/creation/models/<id>/        installed fixed-layout models
 *   files/creation/downloads/          downloaded/imported zips
 *   files/optional-backends/creation/<id>/runtime_libs/  QNN runtime (optional backend package)
 *   files/optional-backends/creation/<id>/dit/           DiT engine (optional backend package)
 */
class CreationStore(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("creation_prefs", Context.MODE_PRIVATE)

    val root: File get() = File(appContext.filesDir, "creation").apply { mkdirs() }
    val modelsDir: File get() = File(root, "models").apply { mkdirs() }
    val downloadsDir: File get() = File(root, "downloads").apply { mkdirs() }

    /**
     * Native runtime directories. The QNN runtime and DiT engine are no longer
     * packaged inside the APK; they come from the optional `creation` backend
     * package imported in Settings → 可选引擎. When no package is installed the
     * legacy private dirs are used (empty) so `CreationEngine.inspect()` can
     * report the missing artifacts honestly.
     */
    private val legacyRuntimeDir: File get() = File(root, "runtime_libs").apply { mkdirs() }
    private val legacyDitDir: File get() = File(root, "dit").apply { mkdirs() }
    val runtimeDir: File get() = optionalPayloadDir()?.let { File(it, "runtime_libs") }?.takeIf { it.isDirectory }
        ?: legacyRuntimeDir
    val ditDir: File get() = optionalPayloadDir()?.let { File(it, "dit") }?.takeIf { it.isDirectory }
        ?: legacyDitDir

    /** First installed optional creation backend package, if any. */
    fun optionalPayloadDir(): File? {
        val kindRoot = File(appContext.filesDir, "optional-backends/creation")
        val dirs = runCatching { kindRoot.listFiles { f -> f.isDirectory && File(f, ENGINE_JSON).isFile } }
            .getOrNull() ?: return null
        return dirs.sortedBy { it.name }.firstOrNull()
    }

    val models = mutableStateListOf<InstalledCreationModel>()

    init {
        reload()
    }

    // ------------------------------------------------------------- selection
    fun loadSelectedId(): String? = prefs.getString("selected_model", null)

    fun saveSelectedId(id: String?) {
        prefs.edit().putString("selected_model", id).apply()
    }

    fun loadPreferMirror(): Boolean = prefs.getBoolean("prefer_mirror", false)

    fun savePreferMirror(value: Boolean) {
        prefs.edit().putBoolean("prefer_mirror", value).apply()
    }

    fun loadParams(): CreationParams {
        val raw = prefs.getString("params", null) ?: return CreationParams()
        return try {
            val o = JSONObject(raw)
            CreationParams(
                prompt = o.optString("prompt", ""),
                negativePrompt = o.optString("negativePrompt", ""),
                steps = o.optInt("steps", 20).coerceIn(1, 50),
                cfg = o.optDouble("cfg", 7.0).toFloat().coerceIn(1f, 30f),
                width = o.optInt("width", 512),
                height = o.optInt("height", 512),
                seed = o.optLong("seed", -1L),
                scheduler = o.optString("scheduler", "dpm").takeIf { it in CreationSchedulers.ALL } ?: "dpm",
                useOpenCl = o.optBoolean("useOpenCl", false),
            )
        } catch (_: Exception) {
            CreationParams()
        }
    }

    fun saveParams(params: CreationParams) {
        val o = JSONObject().apply {
            put("prompt", params.prompt)
            put("negativePrompt", params.negativePrompt)
            put("steps", params.steps)
            put("cfg", params.cfg.toDouble())
            put("width", params.width)
            put("height", params.height)
            put("seed", params.seed)
            put("scheduler", params.scheduler)
            put("useOpenCl", params.useOpenCl)
        }
        prefs.edit().putString("params", o.toString()).apply()
    }

    // ---------------------------------------------------------------- library
    fun installed(id: String?): InstalledCreationModel? =
        id?.let { target -> models.firstOrNull { it.id == target } }

    fun specFor(model: InstalledCreationModel?): CreationModelSpec? =
        model?.specId?.let { CreationCatalog.byId(it) }

    fun reload() {
        recoverInterruptedSwap()
        val list = ArrayList<InstalledCreationModel>()
        val dirs = modelsDir.listFiles()?.filter {
            it.isDirectory && !it.name.startsWith(".") && it.name != "cache"
        }.orEmpty()
        for (dir in dirs) {
            val names = dir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
            if (names.isEmpty()) continue
            val manifest = readManifest(dir)
            val type = manifest?.type
                ?: CreationLayout.detect(names)
                ?: continue
            val size = runCatching {
                dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            }.getOrDefault(0L)
            list.add(
                InstalledCreationModel(
                    id = dir.name,
                    name = manifest?.name?.takeIf { it.isNotBlank() } ?: dir.name,
                    backend = type,
                    dir = dir.absolutePath,
                    sizeBytes = size,
                    installedAt = manifest?.installedAt ?: dir.lastModified(),
                    specId = manifest?.specId,
                    files = names,
                )
            )
        }
        models.clear()
        models.addAll(list.sortedByDescending { it.installedAt })
    }

    fun delete(id: String): Boolean {
        val dir = File(modelsDir, id)
        if (!dir.exists()) return false
        val ok = dir.deleteRecursively()
        if (ok) reload()
        return ok
    }

    fun modelDir(id: String): File = File(modelsDir, id)

    fun effectiveDefaults(model: InstalledCreationModel): CreationDefaults {
        val spec = specFor(model)
        val code = spec?.defaults ?: CreationDefaults()
        val config = CreationLayout.readConfigDefaults(File(model.dir)) ?: CreationDefaults()
        return code.withFallback(config)
    }

    fun sizesFor(model: InstalledCreationModel): List<Int> {
        val base = CreationCatalog.sizesFor(model.backend)
        if (model.backend != CreationBackendType.SD15_NPU) return base
        val patches = CreationLayout.patchSizes(File(model.dir))
        return (base + patches).distinct().sorted()
    }

    // ------------------------------------------------------------- zip import
    fun importZipFromUri(
        uri: Uri,
        forcedType: CreationBackendType?,
        onProgress: (String, Float) -> Unit,
    ): CreationInstallResult {
        val displayName = displayNameOf(uri) ?: "model.zip"
        val target = File(downloadsDir, "import-${UUID.randomUUID()}.zip")
        onProgress("复制 zip…", 0f)
        try {
            val total = sizeOf(uri)
            val input = appContext.contentResolver.openInputStream(uri)
                ?: return CreationInstallResult.Failed("无法读取所选文件")
            input.use { source ->
                BufferedOutputStream(FileOutputStream(target), 256 * 1024).use { out ->
                    val buffer = ByteArray(256 * 1024)
                    var done = 0L
                    var last = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read <= 0) break
                        out.write(buffer, 0, read)
                        done += read
                        if (done - last > 4L * 1024 * 1024) {
                            last = done
                            val fraction = if (total > 0) (done.toFloat() / total * 0.25f) else 0.1f
                            onProgress("复制 zip…", fraction.coerceIn(0f, 0.25f))
                        }
                    }
                }
            }
            val result = installZip(target, forcedType, displayName.removeSuffix(".zip"), null, onProgress)
            if (result is CreationInstallResult.Ok) {
                target.delete()
            }
            return result
        } catch (t: Throwable) {
            return CreationInstallResult.Failed("导入失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    fun installZip(
        zip: File,
        forcedType: CreationBackendType?,
        displayName: String?,
        specId: String?,
        onProgress: (String, Float) -> Unit = { _, _ -> },
    ): CreationInstallResult {
        if (!zip.isFile || zip.length() <= 0L) {
            return CreationInstallResult.Failed("zip 文件不存在或为空")
        }
        val free = freeBytes()
        val needed = (zip.length() * 17 / 10).coerceAtLeast(512L * 1024 * 1024)
        if (free in 1 until needed) {
            return CreationInstallResult.Failed(
                "存储空间不足：需要约 ${CreationFormat.bytes(needed)}，剩余 ${CreationFormat.bytes(free)}"
            )
        }
        val temp = File(modelsDir, ".tmp-${UUID.randomUUID()}")
        temp.mkdirs()
        try {
            unzip(zip, temp, onProgress)
            onProgress("校验模型布局…", 0.92f)
            val result = installDirectory(temp, forcedType, displayName, specId)
            if (result is CreationInstallResult.Ok) {
                onProgress("完成", 1f)
            } else {
                temp.deleteRecursively()
            }
            return result
        } catch (t: Throwable) {
            temp.deleteRecursively()
            return CreationInstallResult.Failed("解压失败：${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * Moves a fully extracted [temp] directory into the library after checking
     * the fixed layout. On failure the caller keeps ownership of [temp].
     */
    fun installDirectory(
        temp: File,
        forcedType: CreationBackendType?,
        displayName: String?,
        specId: String?,
    ): CreationInstallResult {
        val names = temp.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        if (names.isEmpty()) return CreationInstallResult.Failed("压缩包内没有可识别的模型文件")
        val detected = CreationLayout.detect(names)
        val type = forcedType ?: detected
        if (type == null) {
            return if (names.any { it == "dit.safetensors" || it == "dit.gguf" }) {
                CreationInstallResult.NeedsType(names)
            } else {
                CreationInstallResult.Failed(
                    "无法识别模型类型。请手动选择类型后重试。" +
                        "SD1.5 需要 tokenizer.json + clip_v2.mnn/bin + unet.mnn/bin；" +
                        "SDXL 需要 clip.mnn + clip_2.mnn + unet.mnn/bin。"
                )
            }
        }
        if (forcedType != null && detected != null && forcedType != detected) {
            // Allow DiT overrides (several DiT variants share one layout) but
            // warn for other mismatches by validating against the chosen type.
            val mismatch = when {
                forcedType.isDit && detected.isDit -> false
                else -> true
            }
            if (mismatch) {
                val missing = CreationLayout.missingFiles(temp, forcedType)
                if (missing.isNotEmpty()) {
                    return CreationInstallResult.Failed(
                        "所选类型「${forcedType.label}」与文件不匹配",
                        missing,
                    )
                }
            }
        }
        val missing = CreationLayout.missingFiles(temp, type)
        if (missing.isNotEmpty()) {
            return CreationInstallResult.Failed(
                "模型文件不完整（${type.label}）",
                missing,
            )
        }
        val name = displayName?.trim()?.takeIf { it.isNotEmpty() }
            ?: specId?.let { CreationCatalog.byId(it)?.name }
            ?: "创造模型"
        var id = CreationFormat.slug(name)
        if (id == "model") {
            // Non-ASCII display names all collapse to "model"; keep them unique.
            id = "model-" + System.currentTimeMillis().toString(36)
        }
        val dest = File(modelsDir, id)
        val backup = File(modelsDir, ".backup-$id")
        var hadOld = false
        if (dest.exists()) {
            backup.deleteRecursively()
            if (!dest.renameTo(backup)) {
                return CreationInstallResult.Failed("无法替换已有模型目录：${dest.name}")
            }
            hadOld = true
        }
        val moved = temp.renameTo(dest) || runCatching {
            copyDirectory(temp, dest)
            temp.deleteRecursively()
            true
        }.getOrDefault(false)
        if (!moved) {
            dest.deleteRecursively()
            if (hadOld) runCatching { backup.renameTo(dest) }
            return CreationInstallResult.Failed("无法写入模型目录")
        }
        if (hadOld) backup.deleteRecursively()
        // Local Dream writes a marker file for each DiT package; keep the same
        // convention so an import that loses its manifest can still be detected.
        CreationLayout.ditMarkerName(type)?.let { marker ->
            runCatching { File(dest, marker).createNewFile() }
        }
        writeManifest(dest, CreationManifest(id, name, type, specId, System.currentTimeMillis()))
        reload()
        val entry = installed(id)
            ?: return CreationInstallResult.Failed("模型已安装但索引失败，请重新打开创造页")
        return CreationInstallResult.Ok(entry)
    }

    fun listDownloadedZips(): List<File> =
        downloadsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".zip", true) }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()

    fun deleteDownloadedZip(file: File): Boolean = file.isFile && file.delete()

    fun freeBytes(): Long = try {
        StatFs(root.absolutePath).availableBytes
    } catch (_: Exception) {
        0L
    }

    // --------------------------------------------------------------- assets
    /**
     * The QNN runtime (libQnnHtp*.so, ~250 MB) and the DiT engine
     * (libdit_engine.so, ~56 MB) are no longer packaged inside the APK. They are
     * part of the optional `creation` backend package (Settings → 可选引擎) and
     * are used in place from `files/optional-backends/creation/<id>/`.
     *
     * This method is kept as the single "prepare native runtime" entry point
     * called by [CreationViewModel]; it only verifies the imported package.
     */
    fun ensureAssets(onLog: ((String) -> Unit)? = null) {
        val payload = optionalPayloadDir()
        if (payload == null) {
            onLog?.invoke("未安装画图可选引擎：请到 设置 → 可选引擎 导入 creation 包（含 runtime_libs/ 与 dit/）")
            return
        }
        val runtime = File(payload, "runtime_libs")
        val dit = File(payload, "dit")
        if (!runtime.isDirectory && !dit.isDirectory) {
            onLog?.invoke("画图可选引擎缺少 runtime_libs/ 或 dit/：${payload.absolutePath}")
        } else {
            onLog?.invoke("已加载画图可选引擎：${payload.name}")
        }
    }

    // ---------------------------------------------------------------- private
    /**
     * A crash between "rename old model to .backup-<id>" and "rename temp to
     * <id>" would otherwise drop a working model from the library. Restore the
     * backup when the final directory is missing.
     */
    private fun recoverInterruptedSwap() {
        modelsDir.listFiles()?.forEach { file ->
            if (!file.isDirectory || !file.name.startsWith(".backup-")) return@forEach
            val id = file.name.removePrefix(".backup-")
            val dest = File(modelsDir, id)
            if (dest.exists()) {
                file.deleteRecursively()
            } else {
                file.renameTo(dest)
            }
        }
    }

    private fun unzip(zip: File, dest: File, onProgress: (String, Float) -> Unit): List<String> {
        val total = zip.length().coerceAtLeast(1L)
        val names = ArrayList<String>()
        val counting = CountingInputStream(BufferedInputStream(FileInputStream(zip), 256 * 1024))
        counting.use { source ->
            ZipInputStream(source).use { zis ->
                var lastFraction = -1f
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.replace('\\', '/').substringAfterLast('/')
                        val skip = name.isBlank() || name.startsWith(".") ||
                            name.equals("Thumbs.db", true) || name.startsWith("__MACOSX")
                        if (!skip) {
                            val target = File(dest, name)
                            if (target.parentFile?.canonicalPath == dest.canonicalPath) {
                                BufferedOutputStream(FileOutputStream(target), 256 * 1024).use { out ->
                                    zis.copyTo(out, 256 * 1024)
                                }
                                names.add(name)
                            }
                        }
                    }
                    val fraction = (counting.count.toFloat() / total * 0.65f + 0.25f)
                        .coerceIn(0.25f, 0.9f)
                    if (fraction - lastFraction > 0.01f) {
                        lastFraction = fraction
                        onProgress("解压 ${entry.name.substringAfterLast('/')}…", fraction)
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
        return names
    }

    private fun displayNameOf(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }
        } catch (_: Exception) {
            null
        } ?: uri.lastPathSegment
    }

    private fun sizeOf(uri: Uri): Long = try {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst() && !cursor.isNull(0)) cursor.getLong(0) else 0L
            } ?: 0L
    } catch (_: Exception) {
        0L
    }

    private fun readManifest(dir: File): CreationManifest? {
        val file = File(dir, MANIFEST)
        if (!file.isFile) return null
        return try {
            val o = JSONObject(file.readText())
            CreationManifest(
                id = o.optString("id", dir.name),
                name = o.optString("name", dir.name),
                type = CreationBackendType.fromName(o.optString("type"))
                    ?: CreationBackendType.fromCli(o.optString("type"))
                    ?: return null,
                specId = o.optString("specId").takeIf { it.isNotBlank() && it != "null" },
                installedAt = o.optLong("installedAt", dir.lastModified()),
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeManifest(dir: File, manifest: CreationManifest) {
        runCatching {
            val o = JSONObject().apply {
                put("id", manifest.id)
                put("name", manifest.name)
                put("type", manifest.type.name)
                put("specId", manifest.specId ?: JSONObject.NULL)
                put("installedAt", manifest.installedAt)
            }
            File(dir, MANIFEST).writeText(o.toString())
        }
    }

    private fun copyDirectory(source: File, target: File) {
        target.mkdirs()
        source.listFiles()?.forEach { file ->
            val dst = File(target, file.name)
            if (file.isDirectory) copyDirectory(file, dst) else file.copyTo(dst, overwrite = true)
        }
    }

    private class CountingInputStream(delegate: InputStream) : FilterInputStream(delegate) {
        var count: Long = 0L
            private set

        override fun read(): Int {
            val value = super.read()
            if (value >= 0) count++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val read = super.read(b, off, len)
            if (read > 0) count += read
            return read
        }

        override fun skip(n: Long): Long {
            val skipped = super.skip(n)
            if (skipped > 0) count += skipped
            return skipped
        }
    }

    companion object {
        const val MANIFEST = "creation-manifest.json"
        private const val ENGINE_JSON = "engine.json"
    }
}
