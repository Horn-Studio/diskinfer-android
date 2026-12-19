/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). See app/src/main/assets/creation/NOTICE.txt and
 * docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.creation

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hornstudio.diskinfer.data.SettingsStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

data class CreationResultUi(
    val bitmap: Bitmap,
    val seed: Long,
    val elapsedMs: Long,
    val width: Int,
    val height: Int,
    val savedTo: String? = null,
)

data class CreationTaskUi(
    val title: String = "",
    val doneBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val state: String = "",
    val error: String = "",
)

/**
 * State holder for the Creation tab. It deliberately does not touch
 * AppViewModel or any shared screen: the Lead only needs to add
 * CreationScreen() to the navigation.
 */
class CreationViewModel(application: Application) : AndroidViewModel(application) {

    private val store = CreationStore(application)
    private val downloader = CreationDownloader(application, store)
    private val engine = CreationEngine(application, store)
    private val mainHandler = Handler(Looper.getMainLooper())
    private var previewFrames: Channel<Bitmap>? = null
    private var saving = false

    var selectedModelId by mutableStateOf<String?>(null)
        private set

    var params by mutableStateOf(store.loadParams())
        private set

    var preferMirror by mutableStateOf(store.loadPreferMirror())
        private set

    init {
        // Creation models live on HuggingFace/hf-mirror. The app-wide model
        // source setting decides which host is primary: HuggingFace -> direct,
        // ModelScope/hf-mirror -> mirror.
        runCatching {
            val source = SettingsStore(getApplication()).load().modelSource
            val mirror = source != "huggingface"
            preferMirror = mirror
            store.savePreferMirror(mirror)
        }
    }

    var engineStatus by mutableStateOf(CreationEngineStatus())
        private set

    var engineChecking by mutableStateOf(true)
        private set

    var loadingModel by mutableStateOf(false)
        private set

    var modelLoaded by mutableStateOf(false)
        private set

    var busy by mutableStateOf(false)
        private set

    var progress by mutableStateOf<CreationProgress?>(null)
        private set

    var preview by mutableStateOf<Bitmap?>(null)
        private set

    var result by mutableStateOf<CreationResultUi?>(null)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    var notice by mutableStateOf<String?>(null)
        private set

    var importBusy by mutableStateOf(false)
        private set

    var importProgress by mutableStateOf<String?>(null)
        private set

    var downloadTask by mutableStateOf<CreationTaskUi?>(null)
        private set

    var downloadBusy by mutableStateOf(false)
        private set

    // Local catalog browsing
    var query by mutableStateOf("")
        private set

    var filter by mutableStateOf(CreationFilter.ALL)
        private set

    // Optional online repository search (hf-mirror / HuggingFace API).
    var onlineQuery by mutableStateOf("")
        private set

    var onlineLoading by mutableStateOf(false)
        private set

    var onlineResults by mutableStateOf<List<CreationRemoteRepo>>(emptyList())
        private set

    var onlineError by mutableStateOf("")
        private set

    var selectedRepo by mutableStateOf<String?>(null)
        private set

    var repoFiles by mutableStateOf<List<CreationRemoteFile>>(emptyList())
        private set

    var repoLoading by mutableStateOf(false)
        private set

    private var paramsJob: Job? = null
    private var onlineJob: Job? = null

    val installedModels: List<InstalledCreationModel> get() = store.models

    val selectedModel: InstalledCreationModel? get() = store.installed(selectedModelId)

    val selectedSpec: CreationModelSpec? get() = store.specFor(selectedModel)

    val sizeOptions: List<Int>
        get() = selectedModel?.let { store.sizesFor(it) }
            ?: CreationCatalog.sizesFor(CreationBackendType.SD15_CPU)

    val canGenerate: Boolean
        get() = !busy && !engineChecking && modelLoaded && engineStatus.ready &&
            selectedModel != null && params.prompt.isNotBlank()

    val catalog: List<CreationModelSpec>
        get() {
            val installedIds = store.models.flatMap { model ->
                listOfNotNull(model.id, model.specId)
            }.toSet()
            return CreationCatalog.search(query).filter {
                CreationCatalog.filter(it, filter, installedIds)
            }
        }

    val downloadedZips: List<File> get() = store.listDownloadedZips()

    init {
        val initial = store.installed(store.loadSelectedId()) ?: store.models.firstOrNull()
        selectedModelId = initial?.id
        store.saveSelectedId(initial?.id)
        engineStatus = engine.inspect(initial)
        if (initial != null && params.prompt.isBlank()) {
            applyModelDefaults(initial)
        }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                store.ensureAssets()
                store.reload()
                val model = store.installed(selectedModelId) ?: store.models.firstOrNull()
                val status = engine.inspect(model)
                withContext(Dispatchers.Main) {
                    if (selectedModelId == null && model != null) {
                        selectedModelId = model.id
                        store.saveSelectedId(model.id)
                    }
                    engineStatus = status
                    engineChecking = false
                }
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    engineChecking = false
                }
            }
        }
    }

    // ---------------------------------------------------------------- browse
    fun updateQuery(value: String) {
        query = value
    }

    fun updateFilter(value: CreationFilter) {
        filter = value
    }

    fun updatePreferMirror(value: Boolean) {
        preferMirror = value
        store.savePreferMirror(value)
    }

    fun isInstalled(spec: CreationModelSpec): Boolean =
        store.models.any { it.specId == spec.id || it.id == spec.id }

    fun installedFor(spec: CreationModelSpec): InstalledCreationModel? =
        store.models.firstOrNull { it.specId == spec.id || it.id == spec.id }

    fun supported(spec: CreationModelSpec): Boolean = CreationDevice.supports(spec)

    fun unsupportedReason(spec: CreationModelSpec): String = CreationDevice.unsupportedReason(spec)

    // --------------------------------------------------------------- select
    fun selectModel(id: String?) {
        if (busy || selectedModelId == id) return
        if (engine.isServerRunning()) engine.stop()
        selectedModelId = id
        store.saveSelectedId(id)
        val model = store.installed(id)
        if (model != null) {
            applyModelDefaults(model)
        }
        engineStatus = engine.inspect(model)
        modelLoaded = false
        error = null
    }

    fun loadSelectedModel() {
        if (loadingModel || busy) return
        val model = selectedModel ?: run {
            error = "请先安装并选择一个创造模型"
            return
        }
        loadingModel = true
        error = null
        viewModelScope.launch(Dispatchers.IO) {
            val status = engine.inspect(model)
            if (!status.ready) {
                withContext(Dispatchers.Main) {
                    loadingModel = false
                    modelLoaded = false
                    engineStatus = status
                    error = "创造引擎未就绪：\n" +
                        (status.blockingReasons + status.modelMissingFiles.map { "缺少模型文件：$it" })
                            .joinToString("\n")
                }
                return@launch
            }
            val width = if (model.backend == CreationBackendType.SD15_NPU) 512 else params.width
            val result = engine.loadModel(model, width, params.height)
            val after = engine.inspect(model)
            withContext(Dispatchers.Main) {
                loadingModel = false
                engineStatus = after
                modelLoaded = result.isSuccess && after.ready
                result.onFailure { error = "加载模型失败：${it.message ?: "未知错误"}" }
            }
        }
    }

    fun unloadModel() {
        if (busy || loadingModel) return
        engine.stop()
        modelLoaded = false
        engineChecking = true
        viewModelScope.launch(Dispatchers.IO) {
            val status = engine.inspect(selectedModel)
            withContext(Dispatchers.Main) {
                engineStatus = status
                engineChecking = false
            }
        }
    }

    fun resetParamsToDefaults() {
        val model = selectedModel ?: return
        applyModelDefaults(model)
    }

    private fun applyModelDefaults(model: InstalledCreationModel) {
        val defaults = store.effectiveDefaults(model).resolve()
        val sizes = store.sizesFor(model)
        val spec = store.specFor(model)
        val target = spec?.generationSize ?: when (model.backend) {
            CreationBackendType.SDXL_QNN, CreationBackendType.SDXL_MNN -> 1024
            else -> 512
        }
        val size = sizes.minByOrNull { abs(it - target) } ?: target
        params = params.copy(
            prompt = if (defaults.prompt.isNotBlank()) defaults.prompt else params.prompt,
            negativePrompt = defaults.negativePrompt,
            steps = defaults.steps,
            cfg = defaults.cfg,
            scheduler = defaults.scheduler,
            width = size,
            height = size,
        )
        store.saveParams(params)
    }

    fun updateParams(transform: (CreationParams) -> CreationParams) {
        params = transform(params).let { next ->
            next.copy(
                steps = next.steps.coerceIn(1, 50),
                cfg = next.cfg.coerceIn(1f, 30f),
            )
        }
        paramsJob?.cancel()
        paramsJob = viewModelScope.launch {
            delay(400)
            store.saveParams(params)
        }
    }

    fun setSize(size: Int) {
        updateParams { it.copy(width = size, height = size) }
    }

    fun randomizeSeed() {
        updateParams { it.copy(seed = kotlin.random.Random.nextLong(1L, 1_000_000_000L)) }
    }

    // --------------------------------------------------------------- engine
    fun refreshEngine() {
        engineChecking = true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                store.ensureAssets()
                val status = engine.inspect(store.installed(selectedModelId))
                withContext(Dispatchers.Main) {
                    engineStatus = status
                    engineChecking = false
                }
            } catch (_: Throwable) {
                withContext(Dispatchers.Main) {
                    engineChecking = false
                }
            }
        }
    }

    fun releaseEngine() {
        viewModelScope.launch(Dispatchers.IO) {
            engine.stop()
            val status = engine.inspect(store.installed(selectedModelId))
            withContext(Dispatchers.Main) {
                engineStatus = status
                modelLoaded = false
                notice = "已释放创造引擎内存"
            }
        }
    }

    // ------------------------------------------------------------- generate
    fun generate() {
        if (busy) return
        if (!modelLoaded) {
            error = "请先点击「加载模型」，加载完成后再生成"
            return
        }
        val model = selectedModel ?: run {
            error = "请先安装并选择一个创造模型"
            return
        }
        val prompt = params.prompt.trim()
        if (prompt.isEmpty()) {
            error = "请先输入提示词"
            return
        }
        val status = engine.inspect(model)
        engineStatus = status
        if (!status.ready) {
            val reasons = status.blockingReasons + status.modelMissingFiles.map { "缺少模型文件：$it" }
            error = "创造引擎未就绪：\n" + reasons.joinToString("\n")
            return
        }
        val runParams = params.copy(
            prompt = prompt,
            seed = if (params.seed >= 0L) params.seed else params.resolvedSeed(),
        )
        busy = true
        result = null
        preview = null
        error = null
        progress = CreationProgress(0, runParams.steps, 0, "启动引擎…")
        val frames = Channel<Bitmap>(Channel.CONFLATED)
        previewFrames = frames
        viewModelScope.launch {
            val display = launch {
                for (bitmap in frames) {
                    if (previewFrames === frames) preview = bitmap
                }
            }
            try {
                val outcome = withContext(Dispatchers.IO) {
                    engine.generate(
                        model = model,
                        params = runParams,
                        onProgress = { update ->
                            mainHandler.post { if (previewFrames === frames) progress = update }
                        },
                        onPreview = { bitmap -> frames.trySend(bitmap) },
                    )
                }
                when (outcome) {
                    is CreationOutcome.Success -> {
                        result = CreationResultUi(
                            bitmap = outcome.bitmap,
                            seed = outcome.seed,
                            elapsedMs = outcome.elapsedMs,
                            width = outcome.width,
                            height = outcome.height,
                        )
                    }

                    CreationOutcome.Cancelled -> notice = "已停止生成"
                    is CreationOutcome.Failure -> {
                        error = "生成失败：${outcome.message}"
                    }

                    is CreationOutcome.Unavailable -> {
                        error = "创造引擎不可用：\n" + outcome.reasons.joinToString("\n")
                    }
                }
                engineStatus = engine.inspect(model)
            } finally {
                display.cancel()
                frames.cancel()
                previewFrames = null
                preview = null
                busy = false
                progress = null
            }
        }
    }

    fun cancelGeneration() {
        previewFrames?.cancel()
        previewFrames = null
        preview = null
        engine.cancel()
    }

    // ----------------------------------------------------------------- save
    fun saveResult() {
        val current = result ?: return
        if (saving) return
        saving = true
        viewModelScope.launch {
            try {
                val saved = withContext(Dispatchers.IO) {
                    CreationImages.save(getApplication<Application>(), current.bitmap, current.seed)
                }
                if (result !== current) return@launch
                saved.onSuccess { message ->
                    result = current.copy(savedTo = message)
                    notice = message
                }.onFailure { t ->
                    error = "保存失败：${t.message ?: "未知错误"}"
                }
            } finally {
                saving = false
            }
        }
    }

    // --------------------------------------------------------------- import
    fun importZip(uri: Uri, type: CreationBackendType?) {
        if (importBusy || busy) return
        importBusy = true
        error = null
        importProgress = "复制 zip…"
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    store.importZipFromUri(uri, type) { message, _ ->
                        mainHandler.post { importProgress = message }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                importBusy = false
                importProgress = null
                outcome.onSuccess { finishInstall(it) }
                    .onFailure { error = "导入失败：${it.message ?: "未知错误"}" }
            }
        }
    }

    fun importDownloadedZip(file: File, type: CreationBackendType?) {
        if (importBusy || busy) return
        importBusy = true
        error = null
        importProgress = "校验 ${file.name}…"
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    store.installZip(file, type, file.name.removeSuffix(".zip"), null) { message, _ ->
                        mainHandler.post { importProgress = message }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                importBusy = false
                importProgress = null
                outcome.onSuccess { finishInstall(it) }
                    .onFailure { error = "导入失败：${it.message ?: "未知错误"}" }
            }
        }
    }

    fun deleteDownloadedZip(file: File) {
        if (store.deleteDownloadedZip(file)) {
            notice = "已删除 ${file.name}"
        }
    }

    private fun finishInstall(outcome: CreationInstallResult) {
        when (outcome) {
            is CreationInstallResult.Ok -> {
                val model = outcome.model
                notice = "已安装 ${model.name}（${model.backend.label}）"
                selectModel(model.id)
                engineStatus = engine.inspect(model)
                refreshEngine()
            }

            is CreationInstallResult.NeedsType -> {
                error = "这是一个 DiT 模型包，但没有 Local Dream 的类型标记文件。" +
                    "请在导入时手动选择 Z-Image / Klein / Qwen Image / Krea 2 类型后重试。"
            }

            is CreationInstallResult.Failed -> {
                error = buildString {
                    append(outcome.message)
                    if (outcome.missing.isNotEmpty()) {
                        append("\n缺少：")
                        append(outcome.missing.joinToString("、"))
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------- download
    fun download(spec: CreationModelSpec) {
        if (downloadBusy || importBusy || busy) return
        if (!CreationDevice.supports(spec)) {
            error = "此模型无法在当前设备运行：${CreationDevice.unsupportedReason(spec)}"
            return
        }
        if (!spec.hasDownload) {
            error = "此模型没有配置下载地址，请使用本地导入"
            return
        }
        downloadBusy = true
        error = null
        downloadTask = CreationTaskUi(title = spec.name, state = "准备下载…")
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    downloader.downloadSpec(spec, preferMirror) { update ->
                        mainHandler.post { downloadTask = update.toTaskUi() }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                downloadBusy = false
                outcome.onSuccess { install ->
                    finishInstall(install)
                    downloadTask = when (install) {
                        is CreationInstallResult.Ok -> downloadTask?.copy(state = "完成")
                        is CreationInstallResult.NeedsType -> downloadTask?.copy(state = "需选择类型")
                        is CreationInstallResult.Failed -> downloadTask?.copy(
                            state = "失败",
                            error = install.message,
                        )
                    }
                }.onFailure { t ->
                    val cancelled = t is CreationCancelledException
                    downloadTask = downloadTask?.copy(
                        state = if (cancelled) "已取消" else "失败",
                        error = if (cancelled) "" else (t.message ?: t.javaClass.simpleName),
                    )
                    if (!cancelled) error = "下载失败：${t.message ?: "未知错误"}"
                }
            }
        }
    }

    fun cancelDownload() {
        downloader.cancel()
        downloadTask = downloadTask?.copy(state = "正在取消…")
    }

    fun clearDownloadTask() {
        if (!downloadBusy) downloadTask = null
    }

    // --------------------------------------------------------------- delete
    fun deleteModel(id: String) {
        if (busy || downloadBusy) {
            error = "正在生成或下载，暂时不能删除模型"
            return
        }
        val model = store.installed(id) ?: return
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                engine.stop()
                store.delete(id)
            }
            withContext(Dispatchers.Main) {
                if (deleted) {
                    if (selectedModelId == id) {
                        val next = store.models.firstOrNull()
                        selectedModelId = next?.id
                        store.saveSelectedId(next?.id)
                    }
                    notice = "已删除 ${model.name}"
                    refreshEngine()
                } else {
                    error = "删除失败：${model.name}"
                }
            }
        }
    }

    // ----------------------------------------------------------- online api
    fun updateOnlineQuery(value: String) {
        onlineQuery = value
    }

    fun searchOnline() {
        val query = onlineQuery.trim()
        if (query.isEmpty()) {
            onlineError = "请输入仓库关键词，例如 sdxl、anythingv5"
            return
        }
        onlineJob?.cancel()
        onlineLoading = true
        onlineError = ""
        onlineResults = emptyList()
        selectedRepo = null
        repoFiles = emptyList()
        onlineJob = viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) { downloader.searchRepos(query, preferMirror) }
            }
            withContext(Dispatchers.Main) {
                onlineLoading = false
                outcome.onSuccess { repos ->
                    onlineResults = repos
                    if (repos.isEmpty()) {
                        onlineError = "没有结果，或当前网络无法访问 HuggingFace / hf-mirror"
                    }
                }.onFailure { t ->
                    onlineError = "搜索失败：${t.message ?: "网络错误"}"
                }
            }
        }
    }

    fun openRepo(id: String) {
        selectedRepo = id
        repoFiles = emptyList()
        repoLoading = true
        onlineError = ""
        onlineJob?.cancel()
        onlineJob = viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) { downloader.repoFiles(id, preferMirror) }
            }
            withContext(Dispatchers.Main) {
                repoLoading = false
                outcome.onSuccess { files ->
                    repoFiles = files
                    if (files.isEmpty()) {
                        onlineError = "该仓库没有 .zip 格式的本地模型包，无法直接导入"
                    }
                }.onFailure { t ->
                    onlineError = "读取仓库失败：${t.message ?: "网络错误"}"
                }
            }
        }
    }

    fun closeRepo() {
        selectedRepo = null
        repoFiles = emptyList()
        onlineError = ""
    }

    fun downloadRepoZip(repoId: String, file: CreationRemoteFile) {
        if (downloadBusy || importBusy || busy) return
        downloadBusy = true
        error = null
        downloadTask = CreationTaskUi(title = file.name, state = "准备下载…")
        viewModelScope.launch {
            val outcome = runCatching {
                withContext(Dispatchers.IO) {
                    downloader.downloadRepoZip(repoId, file, preferMirror) { update ->
                        mainHandler.post { downloadTask = update.toTaskUi() }
                    }
                }
            }
            withContext(Dispatchers.Main) {
                downloadBusy = false
                outcome.onSuccess { install ->
                    finishInstall(install)
                    downloadTask = downloadTask?.copy(
                        state = if (install is CreationInstallResult.Failed) "失败" else "完成",
                        error = (install as? CreationInstallResult.Failed)?.message.orEmpty(),
                    )
                }.onFailure { t ->
                    val cancelled = t is CreationCancelledException
                    downloadTask = downloadTask?.copy(
                        state = if (cancelled) "已取消" else "失败",
                        error = if (cancelled) "" else (t.message ?: t.javaClass.simpleName),
                    )
                    if (!cancelled) error = "下载失败：${t.message ?: "未知错误"}"
                }
            }
        }
    }

    // --------------------------------------------------------------- notice
    fun clearError() {
        error = null
    }

    fun clearNotice() {
        notice = null
    }

    fun reportError(message: String) {
        error = message
    }

    override fun onCleared() {
        runCatching { store.saveParams(params) }
        // onCleared runs on the main thread; waiting for a native process to
        // die (up to 3s) must not block it.
        Thread {
            runCatching { engine.stop() }
            downloader.cancel()
        }.apply {
            isDaemon = true
            name = "creation-shutdown"
            start()
        }
        super.onCleared()
    }

    private fun CreationDownloadUpdate.toTaskUi(): CreationTaskUi = CreationTaskUi(
        title = title,
        doneBytes = doneBytes,
        totalBytes = totalBytes,
        state = state,
        error = error,
    )
}
