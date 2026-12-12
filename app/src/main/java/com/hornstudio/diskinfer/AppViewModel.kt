package com.hornstudio.diskinfer

import android.app.Application
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hornstudio.diskinfer.cluster.ClusterForegroundService
import com.hornstudio.diskinfer.cluster.ClusterManager
import com.hornstudio.diskinfer.data.ParallelModelConfig
import com.hornstudio.diskinfer.data.ParallelModelsRepository
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.ChatSession
import com.hornstudio.diskinfer.data.Gguf
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.ModelSource
import com.hornstudio.diskinfer.data.RootManager
import com.hornstudio.diskinfer.data.RepoFile
import com.hornstudio.diskinfer.data.ModelFiles
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.data.SessionStore
import com.hornstudio.diskinfer.data.SettingsStore
import com.hornstudio.diskinfer.data.EngineMemory
import com.hornstudio.diskinfer.data.SystemMonitor
import com.hornstudio.diskinfer.data.SystemStats
import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.data.iconKeyFor
import com.hornstudio.diskinfer.engine.ChatTurn
import com.hornstudio.diskinfer.engine.EngineController
import com.hornstudio.diskinfer.engine.EngineMetrics
import com.hornstudio.diskinfer.engine.EnginePackInstaller
import com.hornstudio.diskinfer.engine.EnginePhase
import com.hornstudio.diskinfer.engine.EngineProgress
import com.hornstudio.diskinfer.engine.EngineRegistry
import com.hornstudio.diskinfer.engine.EngineSpec
import com.hornstudio.diskinfer.engine.EngineStatus
import com.hornstudio.diskinfer.engine.GenerationStats
import com.hornstudio.diskinfer.update.UpdateManager
import com.hornstudio.diskinfer.i18n.Tr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

data class GenerationUi(
    val layer: Int = -1,
    val nLayer: Int = 0,
    val phase: Int = 0,
    val done: Int = 0,
    val total: Int = 0,
    val elapsedMs: Long = 0,
    val tokens: Int = 0,
    val prefill: Boolean = false,
) {
    val layerText: String
        get() = if (layer >= 0 && nLayer > 0) "计算到第 ${(layer + 1).coerceAtMost(nLayer)}/$nLayer 层" else ""
}

data class DownloadItem(
    val id: String,
    val repoId: String,
    val fileName: String,
    val isVision: Boolean,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val state: String = "等待中", // 等待中 | 下载中 | 完成 | 失败
    val error: String = "",
)

data class LoadUi(
    val progress: Float = 0f,
    val stage: String = "准备加载…",
    val elapsedMs: Long = 0,
    val detail: String = "",
)

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val settingsStore = SettingsStore(app)
    var settings by mutableStateOf(settingsStore.load())
        private set

    val models = ModelsRepository(app)
    val sessions = SessionStore(app)
    val registry = EngineRegistry(app)
    private val controller = EngineController(app, viewModelScope)
    val cluster = ClusterManager(app)
    val clusterState = cluster.state
    private val parallelRepo = ParallelModelsRepository(app)
    var parallelModels by mutableStateOf(parallelRepo.load())
        private set
    private var clusterMasterHost = ""
    private var clusterMasterPort = 3249
    private var clusterMasterSplit = 10
    val engineStatus = controller.status
    private val packInstaller = EnginePackInstaller(app, registry)

    /** builtin + imported engines; updated after zip import / delete */
    var engineList by mutableStateOf(registry.engines)
        private set

    val messages = mutableStateListOf<StoredMessage>()

    private val systemMonitor = SystemMonitor(app)
    var systemStats by mutableStateOf(SystemStats())
        private set
    var engineMemory by mutableStateOf<EngineMemory?>(null)
        private set
    // 引擎磁盘流式读取的实时速度（由 /metrics 的累计读字节数做差分）
    var engineDiskReadMiBs by mutableStateOf<Double?>(null)
        private set
    private var lastDiskBytes = -1L
    private var lastDiskAt = 0L
    private var engineMetricsProbed = false

    var loadUi by mutableStateOf<LoadUi?>(null)
        private set
    val downloads = mutableStateListOf<DownloadItem>()
    // disk desktop remote connection
    var desktopScanBusy by mutableStateOf(false)
        private set
    var desktopScanError by mutableStateOf("")
        private set
    var desktopModels by mutableStateOf<List<com.hornstudio.diskinfer.data.DesktopRemoteModel>>(emptyList())
        private set
    var desktopMessage by mutableStateOf("")
        private set
    var rootGranted by mutableStateOf(RootManager.granted)
        private set
    var rootBusy by mutableStateOf(false)
        private set
    var rootMessage by mutableStateOf("")
        private set
    var clusterMasterArgs by mutableStateOf<List<String>>(emptyList())
        private set
    var clusterWorkerRunning by mutableStateOf(false)
        private set
    var clusterEngineMessage by mutableStateOf("")
        private set
    var clusterWorkerLayer by mutableStateOf(-1)
        private set
    var clusterWorkerTokens by mutableStateOf(0)
        private set
    var clusterMonitor by mutableStateOf(false)
        private set
    private var lastClusterCommandRevision = 0L
    private var clusterMonitorJob: Job? = null
    var engineLoaded by mutableStateOf(false)
        private set
    var loadHighlight by mutableStateOf(false)
        private set
    var redirectToModels by mutableStateOf(false)
        private set

    var isGenerating by mutableStateOf(false)
        private set
    var generationUi by mutableStateOf<GenerationUi?>(null)
        private set
    var lastError by mutableStateOf<String?>(null)

    // ---------------------------------------------------- component updates
    // engines/backends published in the ModelScope manifest; only files that
    // are ABI-compatible with this device are kept, engines sorted first.
    var componentUpdates by mutableStateOf<List<UpdateManager.ComponentInfo>>(emptyList())
        private set
    var componentCheckBusy by mutableStateOf(false)
        private set
    var componentCheckError by mutableStateOf("")
        private set
    var componentChecked by mutableStateOf(false)
        private set
    var componentInstallBusy by mutableStateOf(false)
        private set
    var componentInstallKey by mutableStateOf("")
        private set

    /** status line for the component card, e.g. 「正在下载 llama.cpp 1.1.1…」 */
    var componentDownloadState by mutableStateOf("")
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private var apiSyncJob: Job? = null
    private var generationStart = 0L

    val engineSpec get() = registry.byId(settings.engineId)

    /** a vision tower is attached, the engine is llama.cpp and the model is loaded */
    val visionReady: Boolean
        get() = engineLoaded &&
            engineSpec.apiFlavor == "llamacpp" &&
            !currentModel?.visionTowerPath.isNullOrBlank()
    val engineLabel get() = registry.displayLabel(engineSpec)
    val currentModel: ModelEntry? get() = models.find(settings.selectedModelId)
    val estimateModel: ModelEntry?
        get() = models.find(settings.estimateModelId) ?: currentModel ?: models.models.firstOrNull()
    val currentSession: ChatSession? get() = sessions.find(sessions.currentId)

    init {
        cluster.onCommand = { action, port, split, startLayer, endLayer, nextHost, nextPort ->
            if (action == "start") {
                clusterMonitor = true
                startClusterWorker(
                    port.toString(), split.toString(),
                    startLayer, endLayer, nextHost, nextPort,
                )
            } else if (action == "stop") {
                stopClusterEngine()
                clusterMonitor = false
            }
        }
        // a freshly launched process has no running cluster engine yet
        if (parallelModels.isNotEmpty()) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
            parallelModels = parallelRepo.load()
        }
        viewModelScope.launch {
            var lastReceived = ""
            cluster.state.collect { snap ->
                if (snap.receivedModelPath.isNotBlank() && snap.receivedModelPath != lastReceived) {
                    lastReceived = snap.receivedModelPath
                    models.addFromPath(snap.receivedModelPath)?.let { entry ->
                        val arch = snap.receivedModelArch
                        val fixed = if (arch.isNotBlank() && !entry.arch.equals(arch, true)) {
                            models.addEntry(entry.copy(arch = arch))
                        } else entry
                        selectModel(fixed.id)
                        clusterEngineMessage = "已接收副设备模型：${fixed.displayName}（${arch.ifBlank { fixed.arch }}）"
                    }
                }
                if (snap.role == com.hornstudio.diskinfer.cluster.ClusterRole.WORKER &&
                    snap.commandRevision != lastClusterCommandRevision && snap.commandAction.isNotBlank()) {
                    android.util.Log.i("ClusterCmd", "vm command ${snap.commandAction} port=${snap.commandPort} split=${snap.commandSplit}")
                    lastClusterCommandRevision = snap.commandRevision
                    when (snap.commandAction) {
                        "start" -> {
                            clusterMonitor = true
                            startClusterWorker(snap.commandPort.toString(), snap.commandSplit.toString())
                        }
                        "stop" -> {
                            stopClusterEngine()
                            clusterMonitor = false
                        }
                    }
                }
                if (snap.role == com.hornstudio.diskinfer.cluster.ClusterRole.MASTER &&
                    clusterMasterArgs.isNotEmpty() && snap.peers.none { it.online }) {
                    if (parallelModels.any { it.online }) {
                        parallelModels = parallelRepo.setOnline(parallelModels, false)
                        parallelModels = parallelRepo.load()
                        clusterEngineMessage = "副设备已离线，并行模型卡置灰"
                    }
                }
            }
        }
        var cur = sessions.find(sessions.currentId) ?: sessions.create()
        sessions.setCurrent(cur.id)
        messages.clear()
        messages.addAll(cur.messages)

        val sel = models.find(settings.selectedModelId)
        if (sel == null && models.models.isNotEmpty()) {
            updateSettings(settings.copy(selectedModelId = models.models.first().id))
        }
        if (models.find(settings.estimateModelId) == null && models.models.isNotEmpty()) {
            updateSettings(settings.copy(estimateModelId = settings.selectedModelId ?: models.models.first().id))
        }
        if (settings.apiEnabled && currentModel != null) {
            scheduleApiSync()
        }

        viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(1000)
                val st = controller.status.value
                val stats = withContext(Dispatchers.IO) {
                    val pids = listOfNotNull(runCatching { controller.enginePid() }.getOrNull())
                    runCatching { systemMonitor.sample(pids) }.getOrDefault(SystemStats())
                }
                systemStats = stats
                if (st.phase == EnginePhase.READY && st.port > 0) {
                    // first poll after a load also asks the engine to measure the
                    // KV / recurrent / compute sizes with a throw-away context
                    val probeNow = !engineMetricsProbed && !isGenerating && loadUi == null
                    val mem = withContext(Dispatchers.IO) {
                        runCatching { EngineMetrics.fetch(st.port, probeNow) }.getOrNull()
                    }
                    if (mem != null) {
                        engineMemory = mem
                        if (probeNow) engineMetricsProbed = true
                        val now = System.currentTimeMillis()
                        if (lastDiskBytes >= 0L && mem.diskReadBytes >= lastDiskBytes && now > lastDiskAt) {
                            val dt = (now - lastDiskAt).coerceAtLeast(200L)
                            engineDiskReadMiBs = (mem.diskReadBytes - lastDiskBytes) / 1048576.0 / (dt / 1000.0)
                        } else {
                            engineDiskReadMiBs = 0.0
                        }
                        lastDiskBytes = mem.diskReadBytes
                        lastDiskAt = now
                    }
                } else {
                    engineMemory = null
                    engineDiskReadMiBs = null
                    lastDiskBytes = -1L
                    lastDiskAt = 0L
                    engineMetricsProbed = false
                }
            }
        }
    }

    fun loadModel() {
        if (isGenerating) {
            lastError = "生成中，暂时不能重新加载模型"
            return
        }
        val model = currentModel ?: run {
            lastError = "请先添加并选择一个 GGUF 模型"
            return
        }
        var engine = engineSpec
        // qwen4exp needs the fork's vocab/model support; an imported engine pack
        // (e.g. an older diskinfer/llama.cpp build) would fail with
        // "unknown pre-tokenizer type: qwen4". Always use the built-in fork engine.
        if (model.arch.equals("qwen4exp", ignoreCase = true) && engine.imported) {
            val builtin = registry.engines.firstOrNull {
                !it.imported && it.available && it.apiFlavor == "diskinfer"
            }
            if (builtin != null) {
                android.util.Log.i("DiskEngine", "qwen4exp: switching from imported engine ${engine.id} to builtin ${builtin.id}")
                selectEngine(builtin.id)
                engine = builtin
            }
        }
        if (loadUi != null) return
        loadHighlight = false
        redirectToModels = false
        val startedAt = System.currentTimeMillis()
        loadUi = LoadUi(0.02f, "启动引擎…", 0)
        lastError = null

        viewModelScope.launch {
            val finished = CompletableDeferred<Unit>()
            val task = async(Dispatchers.IO) {
                try {
                    controller.ensureServer(engine, model, registry, settings, clusterMasterArgs)
                } finally {
                    finished.complete(Unit)
                }
            }
            while (!finished.isCompleted) {
                delay(180)
                val elapsed = System.currentTimeMillis() - startedAt
                val logs = controller.recentLogs(24)
                val (progress, stage, detail) = estimateLoad(engine, model, elapsed, logs)
                loadUi = LoadUi(progress, stage, elapsed, detail)
            }
            val result = runCatching { task.await() }
            val elapsed = System.currentTimeMillis() - startedAt
            if (result.isSuccess) {
                engineLoaded = true
                if (clusterMasterArgs.isNotEmpty()) {
                    currentModel?.let { m ->
                        parallelModels = parallelRepo.upsert(
                            parallelModels, m, clusterMasterHost, clusterMasterPort,
                            clusterMasterSplit, online = true,
                        )
                    }
                }
                loadUi = LoadUi(1f, "加载完成", elapsed, "")
                delay(700)
                loadUi = null
            } else {
                engineLoaded = false
                loadUi = null
                lastError = "模型加载失败：${result.exceptionOrNull()?.message ?: "未知错误"}"
            }
        }
    }

    fun unloadModel() {
        if (cluster.state.value.role == com.hornstudio.diskinfer.cluster.ClusterRole.MASTER &&
            clusterMasterArgs.isNotEmpty()) {
            cluster.sendInferenceCommand("stop", clusterMasterPort, clusterMasterSplit)
        }
        clusterMonitor = false
        controller.stop()
        clusterMonitorJob?.cancel()
        clusterMonitorJob = null
        ClusterForegroundService.stop(getApplication<Application>())
        engineLoaded = false
        loadUi = null
        loadHighlight = false
        clusterMasterArgs = emptyList()
        clusterWorkerRunning = false
        clusterEngineMessage = ""
        if (parallelModels.isNotEmpty()) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
            parallelModels = parallelRepo.load()
        }
    }

    fun consumeRedirectToModels() {
        redirectToModels = false
    }

    private fun requestLoadRedirect() {
        loadHighlight = true
        redirectToModels = true
        viewModelScope.launch {
            delay(3500)
            loadHighlight = false
        }
    }

    private fun estimateLoad(
        engine: EngineSpec,
        model: ModelEntry,
        elapsedMs: Long,
        logs: String,
    ): Triple<Float, String, String> {
        val lines = logs.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val last = lines.lastOrNull()?.take(120) ?: ""
        val pct = Regex("(\\d{1,3})%").findAll(logs).lastOrNull()?.groupValues?.getOrNull(1)?.toIntOrNull()
        val modelMiB = model.sizeBytes / 1024.0 / 1024.0
        val estimateMs = if (engine.apiFlavor == "llamacpp") {
            2500.0 + modelMiB * 10.0
        } else {
            1200.0 + modelMiB * 2.0
        }
        val (stage, base) = when {
            logs.contains("model ready", true) || logs.contains("server is listening", true) ->
                "初始化完成…" to 0.92f
            logs.contains("streaming weights", true) -> "注册磁盘流式张量…" to 0.25f
            logs.contains("arena", true) || logs.contains("mlock", true) -> "分配内存池…" to 0.45f
            logs.contains("load_tensors", true) || logs.contains("loading model", true) ->
                "加载模型权重…" to 0.3f
            logs.contains("server", true) || logs.contains("listening", true) -> "启动推理服务…" to 0.8f
            logs.isNotEmpty() -> "加载引擎…" to 0.15f
            else -> "准备引擎…" to 0.05f
        }
        val byTime = (elapsedMs / estimateMs).coerceIn(0.0, 0.9).toFloat()
        val fromLogs = if (pct != null) (0.1 + pct / 100.0 * 0.75).toFloat() else base
        val progress = maxOf(byTime, fromLogs, base).coerceIn(0.02f, 0.98f)
        return Triple(progress, stage, last)
    }

    fun selectModel(id: String?) {
        updateSettings(settings.copy(selectedModelId = id, estimateModelId = settings.estimateModelId ?: id))
    }

    fun startRepoDownload(source: ModelSource, repoId: String, gguf: RepoFile?, vision: RepoFile?) {
        if (gguf == null && vision == null) return
        val group = UUID.randomUUID().toString()
        val dir = File(getApplication<android.app.Application>().filesDir, "models/downloads/" + repoId.replace(Regex("[^A-Za-z0-9._-]"), "_")).apply { mkdirs() }
        val jobs = ArrayList<Pair<RepoFile, Boolean>>()
        if (gguf != null) jobs.add(gguf to false)
        if (vision != null) jobs.add(vision to true)
        jobs.forEach { (file, isVision) ->
            downloads.add(
                DownloadItem(
                    id = "$group:${file.path}",
                    repoId = repoId,
                    fileName = file.name,
                    isVision = isVision,
                    totalBytes = file.size,
                    state = "等待中",
                )
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            var ggufEntry: ModelEntry? = null
            var visionEntry: ModelEntry? = null
            for ((file, isVision) in jobs) {
                val itemId = "$group:${file.path}"
                val safePath = file.path.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val target = File(dir, safePath)
                updateDownload(itemId) { it.copy(state = "下载中") }
                val result = runCatching {
                    downloadFile(source, repoId, file, target) { done, total ->
                        mainHandler.post {
                            updateDownload(itemId) { it.copy(doneBytes = done, totalBytes = if (total > 0) total else it.totalBytes) }
                        }
                    }
                }
                val ok = result.isSuccess && target.isFile && target.length() > 0
                if (!ok) {
                    val msg = result.exceptionOrNull()?.message ?: "下载失败"
                    withContext(Dispatchers.Main) {
                        updateDownload(itemId) { it.copy(state = "失败", error = msg) }
                    }
                    continue
                }
                val entry = withContext(Dispatchers.Main) {
                    updateDownload(itemId) {
                        it.copy(state = "完成", doneBytes = target.length(), totalBytes = target.length())
                    }
                    models.addFromPath(target.absolutePath)
                }
                if (entry != null) {
                    if (isVision) visionEntry = entry else ggufEntry = entry
                }
            }
            mainHandler.post {
                if (ggufEntry != null && settings.selectedModelId == null) selectModel(ggufEntry!!.id)
                if (ggufEntry != null && visionEntry != null) {
                    models.setVisionTower(ggufEntry!!.id, visionEntry!!.id)
                }
            }
        }
    }

    private fun updateDownload(id: String, transform: (DownloadItem) -> DownloadItem) {
        val idx = downloads.indexOfFirst { it.id == id }
        if (idx >= 0) downloads[idx] = transform(downloads[idx])
    }

    private fun downloadFile(
        source: ModelSource,
        repoId: String,
        file: RepoFile,
        target: File,
        onProgress: (Long, Long) -> Unit,
    ) {
        target.parentFile?.mkdirs()
        val existing = if (target.isFile) target.length() else 0L
        val url = URL(com.hornstudio.diskinfer.data.ModelCatalog.downloadUrl(source, repoId, file.path))
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            conn.setRequestProperty("User-Agent", "diskinfer-android/1.2.0")
            if (existing > 0) conn.setRequestProperty("Range", "bytes=$existing-")
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val total = if (conn.contentLengthLong > 0) conn.contentLengthLong + existing else file.size
            val append = code == 206 && existing > 0
            var done = if (append) existing else 0L
            if (!append && target.isFile) target.delete()
            conn.inputStream.use { input ->
                java.io.FileOutputStream(target, append).use { output ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - last > 512 * 1024) {
                            last = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            onProgress(done, total)
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    fun setVisionTower(id: String?) {
        val model = currentModel ?: return
        models.setVisionTower(model.id, id)
        // the mmproj is a process argument, so the current server must be reloaded
        controller.stop()
        engineLoaded = false
        loadUi = null
    }

    fun startCluster(groupName: String, port: String) {
        val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 3249
        cluster.startMaster(groupName, p)
    }

    fun joinCluster(host: String, port: String, code: String) {
        val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 3249
        cluster.joinMaster(host.trim(), p, code.trim())
    }

    fun discoverCluster() = cluster.discoverMasters()

    fun startClusterInference(host: String, port: String, split: String, totalLayers: String = "24") {
        val peers = cluster.state.value.peers.filter { it.online }
        if (peers.isEmpty()) {
            lastError = "没有在线从设备"
            clusterEngineMessage = "没有在线从设备，无法开始协同推理"
            return
        }
        val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 3249
        val total = totalLayers.toIntOrNull()?.coerceIn(4, 200) ?: 24
        val reserve = 3
        val available = (total - reserve).coerceAtLeast(peers.size)
        val weights = peers.map { peer ->
            ((peer.freeMemMiB + 256.0 * peer.cores).coerceAtLeast(1.0) /
                (1.0 + peer.load)).coerceAtLeast(1.0)
        }
        val sum = weights.sum().coerceAtLeast(1.0)
        val counts = IntArray(peers.size) { 1 }
        var left = available - peers.size
        while (left > 0) {
            var best = -1
            var bestNormalized = -1.0
            for (i in peers.indices) {
                val normalized = weights[i] / (counts[i] + 1)
                if (normalized > bestNormalized) {
                    bestNormalized = normalized
                    best = i
                }
            }
            if (best < 0) break
            counts[best]++
            left--
        }
        val plans = ArrayList<com.hornstudio.diskinfer.cluster.ClusterManager.WorkerPlan>()
        var cursor = 0
        for (i in peers.indices) {
            val start = cursor
            val end = (start + counts[i] - 1).coerceAtMost(total - reserve - 1)
            val next = peers.getOrNull(i + 1)
            plans.add(
                com.hornstudio.diskinfer.cluster.ClusterManager.WorkerPlan(
                    peerId = peers[i].id,
                    start = start,
                    end = end,
                    nextHost = next?.address ?: "",
                    nextPort = if (next != null) p else 0,
                )
            )
            cursor = end + 1
        }
        val masterSplit = cursor - 1
        val masterHost = peers.first().address
        clusterMasterHost = masterHost
        clusterMasterPort = p
        clusterMasterSplit = masterSplit
        clusterMasterArgs = listOf(
            "--cluster-master", "$masterHost:$p",
            "--cluster-split", masterSplit.toString(),
        )
        clusterEngineMessage = "已下发 ${peers.size} 台分层计划，主设备负责 ${masterSplit + 1}..${total - 1} 层"
        cluster.sendInferencePlan(plans, masterSplit)
        viewModelScope.launch {
            kotlinx.coroutines.delay(5000)
            clusterEngineMessage = "主设备加载模型…"
            loadModel()
        }
    }

    fun startClusterMaster(host: String, port: String, split: String) {
        val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 3249
        val s = split.toIntOrNull()?.coerceIn(0, 200) ?: 10
        clusterMasterHost = host
        clusterMasterPort = p
        clusterMasterSplit = s
        clusterMasterArgs = listOf(
            "--cluster-master", "$host:$p",
            "--cluster-split", s.toString(),
        )
        clusterEngineMessage = "主设备参数：$host:$p，分界 $s"
        loadModel()
    }

    fun startParallel(config: ParallelModelConfig) {
        startClusterMaster(config.host, config.port.toString(), config.split.toString())
    }

    fun saveParallelConfig(config: ParallelModelConfig) {
        val updated = parallelModels.map { if (it.id == config.id) config.copy(online = false) else it }
        parallelRepo.save(updated)
        parallelModels = updated
        clusterEngineMessage = "并行模型配置已保存，设备在线后可启动"
    }

    fun openParallelConfig(config: ParallelModelConfig) {
        clusterEngineMessage = "并行配置：${config.name}，分界 ${config.split}"
    }

    fun distributeShard(host: String, split: String) {
        val model = currentModel ?: run {
            lastError = "请先选择要分发的模型"
            return
        }
        val f = java.io.File(model.path)
        if (!f.isFile) {
            lastError = "模型文件不存在：${model.path}"
            return
        }
        val s = split.toIntOrNull()?.coerceIn(0, 200) ?: 10
        cluster.sendShardToPeer(f, s, host, model.arch)
    }

    fun distributeCurrentModel(host: String) {
        val model = currentModel ?: run {
            lastError = "请先选择要分发的模型"
            return
        }
        val f = java.io.File(model.path)
        if (!f.isFile) {
            lastError = "模型文件不存在：${model.path}"
            return
        }
        cluster.sendModelToPeer(f, host, model.arch)
    }

    fun startClusterWorker(
        port: String,
        split: String,
        startLayer: Int = 0,
        endLayer: Int = split.toIntOrNull() ?: 10,
        nextHost: String = "",
        nextPort: Int = 0,
    ) {
        val p = port.toIntOrNull()?.coerceIn(1024, 65535) ?: 3249
        val s = split.toIntOrNull()?.coerceIn(0, 200) ?: 10
        val model = currentModel ?: run {
            lastError = "请先选择副设备本地模型"
            return
        }
        clusterEngineMessage = "副设备引擎启动中…"
        ClusterForegroundService.start(getApplication<Application>())
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    controller.startClusterWorker(
                        engineSpec, model, registry, settings, p, s,
                        startLayer, endLayer, nextHost, nextPort,
                    )
                }
            }.onSuccess {
                clusterWorkerRunning = true
                ClusterForegroundService.start(getApplication<Application>())
                clusterEngineMessage = "副设备引擎已监听 $p，分界 $s，等待主设备"
                engineLoaded = false
                startClusterMonitor()
            }.onFailure {
                clusterWorkerRunning = false
                clusterMonitorJob?.cancel()
                clusterMonitorJob = null
                ClusterForegroundService.stop(getApplication<Application>())
                clusterEngineMessage = "副设备引擎失败：${it.message}"
                lastError = it.message
            }
        }
    }

    private fun startClusterMonitor() {
        clusterMonitorJob?.cancel()
        clusterMonitorJob = viewModelScope.launch {
            while (isActive) {
                val logs = controller.recentLogs(80)
                val tokenMatches = Regex("""\[cluster\] worker (?:hidden )?token #(\d+) layer=(\d+)""").findAll(logs).toList()
                val last = tokenMatches.lastOrNull()
                if (last != null) {
                    clusterWorkerTokens = last.groupValues[1].toIntOrNull() ?: clusterWorkerTokens
                    clusterWorkerLayer = last.groupValues[2].toIntOrNull() ?: -1
                }
                delay(500)
            }
        }
    }

    fun stopClusterEngine() {
        if (cluster.state.value.role == com.hornstudio.diskinfer.cluster.ClusterRole.MASTER) {
            cluster.sendInferenceCommand("stop", clusterMasterPort, clusterMasterSplit)
        }
        clusterMonitor = false
        clusterMonitorJob?.cancel()
        clusterMonitorJob = null
        clusterWorkerLayer = -1
        clusterWorkerTokens = 0
        controller.stop()
        ClusterForegroundService.stop(getApplication<Application>())
        clusterWorkerRunning = false
        clusterMasterArgs = emptyList()
        clusterEngineMessage = "协同引擎已停止"
        engineLoaded = false
        if (parallelModels.isNotEmpty()) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
            parallelModels = parallelRepo.load()
        }
    }

    fun stopCluster() {
        if (cluster.state.value.role == com.hornstudio.diskinfer.cluster.ClusterRole.MASTER) {
            cluster.sendInferenceCommand("stop", clusterMasterPort, clusterMasterSplit)
        }
        clusterMonitor = false
        cluster.stop()
    }

    fun rotateClusterCode() = cluster.updatePairingCode()

    fun requestRoot() {
        if (rootBusy) return
        rootBusy = true
        rootMessage = "正在请求 root…"
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { RootManager.request() }
            rootGranted = ok
            rootMessage = if (ok) {
                "root 已授权：可把内存池调到 8192 MiB，并会降低引擎被系统回收的概率"
            } else {
                "未获得 root；请确认设备已 root，并允许 su 请求"
            }
            rootBusy = false
        }
    }

    /** Scan the PC desktop app for shared models (「从 DiscInfer 桌面端获取」). */
    fun scanDesktopModels(host: String, token: String) {
        if (desktopScanBusy) return
        desktopScanBusy = true
        desktopScanError = ""
        desktopModels = emptyList()
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { com.hornstudio.diskinfer.data.DesktopModelClient.scan(host, token) }
            }
            result.onSuccess { list ->
                desktopModels = list
                if (list.isEmpty()) desktopScanError = "桌面上没有共享的模型"
            }.onFailure { e ->
                desktopScanError = "连接失败：${e.message ?: "未知错误"}"
            }
            desktopScanBusy = false
        }
    }

    /** Mount one of the scanned models as a sparse shard set and select it. */
    fun mountDesktopModel(host: String, modelId: String, token: String) {
        if (desktopScanBusy) return
        desktopScanBusy = true
        desktopScanError = ""
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    com.hornstudio.diskinfer.data.DesktopModelClient.mount(getApplication(), host, modelId, token)
                }
            }
            result.onSuccess { entry ->
                val existing = models.models.firstOrNull { it.id == entry.id }
                if (existing == null) models.addEntry(entry) else models.save()
                selectModel(entry.id)
                desktopMessage = "已添加 ${entry.displayName}"
                desktopModels = emptyList()
            }.onFailure { e ->
                android.util.Log.e("DesktopModelClient", "mount failed", e)
                desktopScanError = "添加失败：${e.message ?: "未知错误"}"
            }
            desktopScanBusy = false
        }
    }

    fun clearDesktopMessage() { desktopMessage = "" }

    fun clearDesktopScan() {
        desktopModels = emptyList()
        desktopScanError = ""
    }

    fun updateSettings(new: AppSettings) {
        val old = settings
        settings = new
        settingsStore.save(new)

        val serverRelevant = new.engineId != old.engineId ||
            new.selectedModelId != old.selectedModelId ||
            new.contextLength != old.contextLength ||
            new.prefillBatch != old.prefillBatch ||
            new.arenaAuto != old.arenaAuto ||
            new.arenaMiB != old.arenaMiB ||
            new.moe != old.moe ||
            new.diskCache != old.diskCache ||
            new.apiPort != old.apiPort ||
            new.apiLan != old.apiLan ||
            new.threads != old.threads ||
            new.kvCacheType != old.kvCacheType ||
            new.flashAttn != old.flashAttn

        if (serverRelevant) {
            engineLoaded = false
            loadUi = null
        }
        if (!new.apiEnabled && old.apiEnabled) {
            apiSyncJob?.cancel()
            controller.stop()
            return
        }
        if (serverRelevant && !new.apiEnabled) {
            controller.stop()
        }
        if (new.apiEnabled && (serverRelevant || old.apiEnabled != new.apiEnabled)) {
            scheduleApiSync()
        }
    }

    fun selectEngine(id: String) {
        if (settings.engineId == id) return
        updateSettings(settings.copy(engineId = id))
    }

    private fun refreshEngines() {
        registry.reload()
        engineList = registry.engines
        if (registry.engines.none { it.id == settings.engineId }) {
            updateSettings(settings.copy(engineId = registry.engines.first().id))
        }
    }

    fun importEnginePack(uri: Uri, onDone: (Result<EngineSpec>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val result = packInstaller.install(uri)
            mainHandler.post {
                when (result) {
                    is EnginePackInstaller.Result.Ok -> {
                        refreshEngines()
                        if (result.spec.available) {
                            updateSettings(settings.copy(engineId = result.spec.id))
                        }
                        onDone(Result.success(result.spec))
                    }
                    is EnginePackInstaller.Result.Err ->
                        onDone(Result.failure(IllegalStateException(result.message)))
                }
            }
        }
    }

    fun deleteImportedEngine(id: String) {
        if (packInstaller.uninstall(id)) {
            refreshEngines()
        }
    }

    // ----------------------------------------------- component update flow

    /**
     * Fetches the ModelScope manifest and keeps the engine/backend packages that
     * can run on this device (universal files or a supported ABI). Engine
     * entries are listed before backends, and the file matching the primary ABI
     * is put first so the UI can offer a single download per component.
     *
     * The manifest also publishes collection packs that are not engine packs;
     * those are still listed (they are what the release uploads) and the existing
     * [EnginePackInstaller] reports a readable error when they lack engine.json.
     */
    fun checkComponentUpdates() {
        if (componentCheckBusy) return
        componentCheckBusy = true
        componentCheckError = ""
        componentChecked = false
        componentUpdates = emptyList()
        componentDownloadState = ""
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.checkComponents() }
            }
            componentChecked = true
            result.onSuccess { list ->
                componentUpdates = compatibleComponents(list)
            }.onFailure { e ->
                componentCheckError = Tr.f("检查组件更新失败：%s", e.message ?: Tr.t("网络错误"))
            }
            componentCheckBusy = false
        }
    }

    /**
     * Downloads [file] (a zip in the manifest) to cacheDir/component-updates/,
     * checks its size and sha256, then hands a FileProvider content Uri to the
     * existing [importEnginePack] so the normal engine-pack installer validates
     * engine.json / the ELF binary and reports errors for non-engine zips.
     */
    fun installComponentUpdate(
        info: UpdateManager.ComponentInfo,
        file: UpdateManager.ComponentFile,
        onDone: (Result<EngineSpec>) -> Unit,
    ) {
        if (componentInstallBusy) {
            onDone(Result.failure(IllegalStateException("正在安装其他组件，请稍候")))
            return
        }
        val app = getApplication<Application>()
        val label = componentLabel(info)
        componentInstallBusy = true
        componentInstallKey = componentKey(info)
        componentDownloadState = Tr.f("正在下载 %s %s…", label, info.latest)
        viewModelScope.launch {
            val prepared = withContext(Dispatchers.IO) {
                runCatching {
                    val zip = downloadComponentFile(file) { done, total ->
                        val text = if (total > 0L) {
                            val pct = (done * 100L / total).toInt().coerceIn(0, 100)
                            Tr.f("正在下载 %s %s… %s%%", label, info.latest, pct)
                        } else {
                            Tr.f("正在下载 %s %s… %s MiB", label, info.latest, done / 1048576)
                        }
                        mainHandler.post {
                            if (componentInstallBusy) componentDownloadState = text
                        }
                    }
                    try {
                        verifyComponentFile(zip, file)
                    } catch (t: Throwable) {
                        // a corrupt / stale cached file must not be reused next time
                        runCatching { zip.delete() }
                        throw t
                    }
                    zip
                }
            }
            val zip = prepared.getOrElse { e ->
                componentInstallBusy = false
                componentInstallKey = ""
                componentDownloadState = Tr.f("下载失败：%s", e.message ?: Tr.t("网络错误"))
                onDone(Result.failure(e))
                return@launch
            }
            componentDownloadState = Tr.f("正在安装 %s %s…", label, info.latest)
            val uriResult = runCatching {
                // cache-path in res/xml/file_paths.xml already exposes cacheDir
                FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", zip)
            }
            val uri = uriResult.getOrElse { e ->
                runCatching { zip.delete() }
                componentInstallBusy = false
                componentInstallKey = ""
                componentDownloadState = Tr.f("安装失败：%s", e.message ?: Tr.t("无法读取下载的文件"))
                onDone(Result.failure(e))
                return@launch
            }
            importEnginePack(uri) { result ->
                runCatching { zip.delete() }
                componentInstallBusy = false
                componentInstallKey = ""
                result.onSuccess { spec ->
                    componentDownloadState =
                        Tr.f("已安装 %s %s（组件 %s %s）", spec.displayName, spec.version, info.name, info.latest)
                }.onFailure { e ->
                    componentDownloadState = Tr.f("安装失败：%s", e.message ?: Tr.t("不是有效的引擎包"))
                }
                onDone(result)
            }
        }
    }

    private fun componentKey(info: UpdateManager.ComponentInfo): String = "${info.kind}:${info.name}"

    /** manifest names are repo group names; keep the status text readable */
    private fun componentLabel(info: UpdateManager.ComponentInfo): String = when (info.name) {
        "llamacpp" -> "llama.cpp"
        "llamacpp-vulkan" -> "llama.cpp Vulkan"
        "llamacpp-npu" -> "llama.cpp NPU"
        "diskinfer-llamacpp" -> "diskinfer + llama.cpp"
        "optional-engines" -> "可选引擎合集"
        else -> info.name
    }

    private fun compatibleComponents(
        list: List<UpdateManager.ComponentInfo>,
    ): List<UpdateManager.ComponentInfo> {
        val supported = Build.SUPPORTED_ABIS.map { it.lowercase() }
        val primary = supported.firstOrNull().orEmpty()
        return list.mapNotNull { info ->
            // this app has no optional backend screens: only offer engine packs.
            // built-in engines (diskinfer / llamacpp) ship with the APK and may be
            // older than the fork in a component pack, so only offer optional ones.
            if (info.kind != "engine") return@mapNotNull null
            if (info.name.lowercase() in setOf("diskinfer", "llamacpp", "diskinfer-llamacpp", "optional-engines")) {
                return@mapNotNull null
            }
            val files = info.files
                .filter { f -> f.abi.isBlank() || supported.any { it == f.abi.lowercase() } }
                .sortedBy { f ->
                    when {
                        f.abi.isBlank() -> 2
                        f.abi.equals(primary, ignoreCase = true) -> 0
                        else -> 1
                    }
                }
            if (files.isEmpty()) null else info.copy(files = files)
        }.sortedBy { if (it.kind == "engine") 0 else 1 }
    }

    /**
     * Streams [file] into cacheDir/component-updates/. A complete file from a
     * previous attempt is reused; the caller still verifies it. Redirects are
     * left enabled because ModelScope answers with a 302 to its CDN.
     */
    private fun downloadComponentFile(
        file: UpdateManager.ComponentFile,
        onProgress: (Long, Long) -> Unit,
    ): File {
        val app = getApplication<Application>()
        val dir = File(app.cacheDir, "component-updates").apply { mkdirs() }
        val safeName = file.path.substringAfterLast('/')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "component.zip" }
        val target = File(dir, safeName)
        if (target.isFile && target.length() > 0L &&
            (file.size <= 0L || target.length() == file.size)
        ) {
            return target
        }
        target.delete()
        val conn = URL(file.url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 60_000
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", "diskinfer-android/$APP_VERSION")
            conn.setRequestProperty("Accept", "*/*")
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("下载服务器返回 HTTP $code")
            val total = if (conn.contentLengthLong > 0L) conn.contentLengthLong else file.size
            var done = 0L
            var reported = 0L
            conn.inputStream.use { input ->
                target.outputStream().buffered().use { output ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (done - reported >= 1024 * 1024) {
                            reported = done
                            onProgress(done, total)
                        }
                    }
                }
            }
            if (done <= 0L) throw IllegalStateException("下载到空文件")
            onProgress(done, total)
        } finally {
            runCatching { conn.disconnect() }
        }
        return target
    }

    private fun verifyComponentFile(zip: File, expected: UpdateManager.ComponentFile) {
        if (!zip.isFile || zip.length() <= 0L) throw IllegalStateException("下载的文件不存在")
        if (expected.size > 0L && zip.length() != expected.size) {
            throw IllegalStateException("文件大小校验失败（${zip.length()} / ${expected.size} 字节）")
        }
        if (expected.sha256.isNotBlank()) {
            val actual = UpdateManager.sha256(zip)
            if (!actual.equals(expected.sha256, ignoreCase = true)) {
                throw IllegalStateException("sha256 校验失败")
            }
        }
    }

    fun scheduleApiSync(immediate: Boolean = false) {
        apiSyncJob?.cancel()
        if (!settings.apiEnabled) {
            controller.stop()
            return
        }
        val model = currentModel ?: run {
            lastError = "请先添加模型"
            return
        }
        val engine = engineSpec
        apiSyncJob = viewModelScope.launch(Dispatchers.IO) {
            if (!immediate) delay(400)
            try {
                controller.ensureServer(engine, model, registry, settings)
                mainHandler.post { engineLoaded = true }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                mainHandler.post { lastError = "API 引擎启动失败：${t.message}" }
            }
        }
    }

    fun stopApiServer() {
        apiSyncJob?.cancel()
        controller.stop()
    }

    // ------------------------------------------------------------------ models
    fun addModelFromUri(uri: Uri, onDone: (Result<ModelEntry>) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            val ctx = getApplication<Application>()
            val display = ModelFiles.displayNameOf(ctx, uri)
            var path = ModelFiles.resolvePath(ctx, uri)
            var copied = false
            if (path == null) {
                path = ModelFiles.copyToAppModels(ctx, uri, display)
                copied = true
            }
            if (path == null) {
                mainHandler.post { onDone(Result.failure(IllegalStateException("无法读取文件，请检查存储权限"))) }
                return@launch
            }
            val added = models.addFromPath(path)
            if (added == null) {
                mainHandler.post { onDone(Result.failure(IllegalStateException("不是有效的 GGUF 文件（或无法读取）"))) }
                return@launch
            }
            mainHandler.post {
                if (settings.selectedModelId == null) {
                    selectModel(added.id)
                }
                onDone(Result.success(added))
            }
        }
    }

    fun renameModel(id: String, name: String) {
        models.rename(id, name)
    }

    fun removeModel(id: String) {
        models.remove(id)
        if (settings.selectedModelId == id) {
            selectModel(models.models.firstOrNull()?.id)
        }
        if (settings.estimateModelId == id) {
            updateSettings(settings.copy(estimateModelId = settings.selectedModelId))
        }
    }

    // ---------------------------------------------------------------- sessions
    fun saveCurrentMessages() {
        val id = sessions.currentId ?: return
        sessions.updateMessages(id, messages.toList())
    }

    fun newSession() {
        if (isGenerating) return
        saveCurrentMessages()
        val s = sessions.create()
        messages.clear()
        messages.addAll(s.messages)
    }

    fun switchSession(id: String) {
        if (isGenerating || sessions.currentId == id) return
        saveCurrentMessages()
        sessions.setCurrent(id)
        messages.clear()
        sessions.find(id)?.let { messages.addAll(it.messages) }
    }

    fun deleteSession(id: String) {
        if (isGenerating) return
        sessions.delete(id)
        if (sessions.currentId == id) {
            val next = sessions.sessions.firstOrNull()
            if (next != null) {
                sessions.setCurrent(next.id)
                messages.clear()
                messages.addAll(next.messages)
            } else {
                val s = sessions.create()
                messages.clear()
                messages.addAll(s.messages)
            }
        }
    }

    // --------------------------------------------------------------- inference
    fun sendMessage(
        text: String,
        imagePath: String? = null,
        imageName: String = "",
        fileName: String = "",
        fileText: String = "",
    ) {
        if (isGenerating || (text.isBlank() && imagePath.isNullOrBlank() && fileText.isBlank())) return
        val model = currentModel ?: run {
            lastError = "请先在「模型」里添加并选择一个 GGUF 模型"
            return
        }
        if (imagePath != null && model.visionTowerPath.isNullOrBlank()) {
            lastError = "当前模型没有加载视觉塔（mmproj）"
            return
        }
        if (imagePath != null && engineSpec.apiFlavor != "llamacpp") {
            lastError = "当前引擎不支持视觉输入（diskinfer 不支持）"
            return
        }
        if (imagePath != null && !settings.useChatTemplate) {
            lastError = "发送图片需要打开「使用聊天模板」"
            return
        }
        val engine = engineSpec
        if (!controller.readyFor(engine, model, settings) &&
            !(engineLoaded && clusterMasterArgs.isNotEmpty())) {
            // the model screen owns the load flow: send the user back there and
            // highlight the 加载模型 button instead of silently starting the engine
            requestLoadRedirect()
            return
        }
        if (sessions.currentId == null) {
            sessions.create()
        }
        val engineLabel = registry.displayLabel(engine)
        val userId = nextMsgId()
        val assistantId = userId + 1
        messages.add(
            StoredMessage(
                id = userId,
                role = "user",
                content = text,
                imagePath = imagePath ?: "",
                imageName = imageName,
                fileName = fileName,
                fileText = fileText,
            )
        )
        messages.add(StoredMessage(assistantId, "assistant", "", engineLabel = engineLabel))
        saveCurrentMessages()
        isGenerating = true
        generationStart = System.currentTimeMillis()
        generationUi = GenerationUi(tokens = 0, elapsedMs = 0)
        lastError = null
        var streamedTokens = 0
        val uiTicker = viewModelScope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(250)
                val elapsed = System.currentTimeMillis() - generationStart
                generationUi = generationUi?.copy(elapsedMs = elapsed, tokens = maxOf(generationUi?.tokens ?: 0, streamedTokens))
            }
        }

        val userText = text
        viewModelScope.launch(Dispatchers.IO) {
            try {
                controller.ensureServer(engine, model, registry, settings, clusterMasterArgs)
                val history = buildHistory(assistantId)
                // diskinfer emits the thinking block inline in the content stream;
                // split it on the model's end-of-thinking marker so the UI can fold it
                val rawStream = StringBuilder()
                val thinkingMarkers = listOf("<|end_of_thinking|>", "</think>")
                val stats = controller.streamChat(
                    engine = engine,
                    settings = settings,
                    history = history,
                    onStart = {
                        mainHandler.post {
                            generationUi = GenerationUi(
                                tokens = 0,
                                elapsedMs = System.currentTimeMillis() - generationStart,
                            )
                        }
                    },
                    onDelta = { delta ->
                        streamedTokens += 1
                        mainHandler.post {
                            generationUi = generationUi?.copy(
                                tokens = maxOf(generationUi?.tokens ?: 0, streamedTokens),
                                elapsedMs = System.currentTimeMillis() - generationStart,
                            )
                        }
                        val inlineThinking = engine.apiFlavor == "diskinfer" ||
                            (engine.apiFlavor == "llamacpp" && !settings.useChatTemplate)
                        if (inlineThinking) {
                            rawStream.append(delta)
                            val text = rawStream.toString()
                            val marker = thinkingMarkers.firstOrNull { text.contains(it) }
                            if (marker != null) {
                                val reasoning = text.substringBefore(marker).trim()
                                val content = text.substringAfter(marker).trimStart()
                                mainHandler.post {
                                    setAssistantSplit(assistantId, content, if (settings.thinking) reasoning else "")
                                }
                            } else {
                                // Stream immediately. Previously this branch only
                                // posted when thinking was enabled, so a model that
                                // never emitted a thinking marker showed nothing until
                                // the request finished (or until stop was pressed).
                                mainHandler.post { appendDelta(assistantId, delta) }
                            }
                        } else {
                            mainHandler.post { appendDelta(assistantId, delta) }
                        }
                    },
                    onReasoning = { reasoning ->
                        streamedTokens += 1
                        mainHandler.post {
                            appendReasoning(assistantId, reasoning)
                            generationUi = generationUi?.copy(
                                tokens = maxOf(generationUi?.tokens ?: 0, streamedTokens),
                                elapsedMs = System.currentTimeMillis() - generationStart,
                            )
                        }
                    },
                    onProgress = { p ->
                        mainHandler.post {
                            val elapsed = System.currentTimeMillis() - generationStart
                            generationUi = mapProgress(p, elapsed)
                            val idx = messages.indexOfFirst { it.id == assistantId }
                            if (idx >= 0) {
                                messages[idx] = messages[idx]
                            }
                        }
                    },
                )
                if (!settings.thinking) {
                    val raw = rawStream.toString()
                    val hasMarker = thinkingMarkers.any { raw.contains(it) }
                    val current = messages.firstOrNull { it.id == assistantId }?.content ?: ""
                    if (!hasMarker && current.isBlank() && raw.isNotBlank()) {
                        mainHandler.post { setAssistantSplit(assistantId, raw, "") }
                    }
                }
                mainHandler.post { finalizeAssistant(assistantId, stats) }
            } catch (t: Throwable) {
                android.util.Log.e("ChatGen", "generation failed", t)
                android.util.Log.e("ChatGen", "engine logs:\n" + controller.recentLogs(30))
                mainHandler.post { failAssistant(assistantId, t.message ?: "未知错误") }
            } finally {
                uiTicker.cancel()
                mainHandler.post {
                    isGenerating = false
                    generationUi = null
                    saveCurrentMessages()
                }
            }
        }
    }

    fun stopGeneration() {
        controller.cancelGeneration()
    }

    private fun nextMsgId(): Long = (messages.maxOfOrNull { it.id } ?: 0L) + 1L

    private fun buildHistory(untilAssistantId: Long): List<ChatTurn> {
        val out = ArrayList<ChatTurn>()
        if (settings.systemPrompt.isNotBlank()) {
            out.add(ChatTurn("system", settings.systemPrompt))
        }
        for (m in messages) {
            if (m.id == untilAssistantId) break
            if (m.content.isBlank() && m.fileText.isBlank()) continue
            if (m.role != "user" && m.role != "assistant") continue
            val body = if (m.fileText.isBlank()) m.content else {
                buildString {
                    append(m.content)
                    if (m.content.isNotBlank()) appendLine().appendLine()
                    append("[文件: ${m.fileName}]")
                    appendLine().appendLine()
                    append(m.fileText)
                }
            }
            out.add(ChatTurn(m.role, body))
        }
        return out
    }

    private fun appendDelta(id: Long, delta: String) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = messages[idx]
        messages[idx] = old.copy(content = old.content + delta)
    }

    private fun appendReasoning(id: Long, delta: String) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = messages[idx]
        messages[idx] = old.copy(reasoning = old.reasoning + delta)
    }

    private fun setAssistantSplit(id: Long, content: String, reasoning: String) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        messages[idx] = messages[idx].copy(content = content, reasoning = reasoning)
    }

    private fun mapProgress(p: EngineProgress, elapsed: Long): GenerationUi = GenerationUi(
        layer = p.layer,
        nLayer = p.nLayer,
        phase = p.phase,
        done = p.done,
        total = p.total,
        elapsedMs = elapsed,
        tokens = p.nGen,
        prefill = p.phase == 2,
    )

    private fun finalizeAssistant(id: Long, stats: GenerationStats) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = messages[idx]
        messages[idx] = old.copy(
            tokens = stats.tokens,
            elapsedMs = stats.elapsedMs,
            firstTokenMs = stats.firstTokenMs,
            sPerToken = stats.secondsPerToken,
            stopped = stats.stopped,
        )
        saveCurrentMessages()
    }

    private fun failAssistant(id: Long, message: String) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = messages[idx]
        if (old.content.isBlank()) {
            messages[idx] = old.copy(content = "⚠️ 生成失败：$message")
        }
        lastError = message
        saveCurrentMessages()
    }

    fun clearError() {
        lastError = null
    }

    override fun onCleared() {
        controller.stop()
        super.onCleared()
    }
}
