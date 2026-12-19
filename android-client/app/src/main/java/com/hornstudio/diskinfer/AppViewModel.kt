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
import com.hornstudio.diskinfer.data.RemoteModelManager
import com.hornstudio.diskinfer.data.RootManager
import com.hornstudio.diskinfer.data.RepoFile
import com.hornstudio.diskinfer.data.ModelFiles
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.data.SessionStore
import com.hornstudio.diskinfer.data.SettingsStore
import com.hornstudio.diskinfer.data.SystemMonitor
import com.hornstudio.diskinfer.data.SystemStats
import com.hornstudio.diskinfer.data.StoredMessage
import com.hornstudio.diskinfer.data.iconKeyFor
import com.hornstudio.diskinfer.engine.ChatTurn
import com.hornstudio.diskinfer.engine.EngineController
import com.hornstudio.diskinfer.engine.EnginePackInstaller
import com.hornstudio.diskinfer.engine.EnginePhase
import com.hornstudio.diskinfer.engine.EngineProgress
import com.hornstudio.diskinfer.engine.EngineRegistry
import com.hornstudio.diskinfer.engine.EngineSpec
import com.hornstudio.diskinfer.engine.EngineStatus
import com.hornstudio.diskinfer.engine.GenerationStats
import com.hornstudio.diskinfer.optional.OptionalBackend
import com.hornstudio.diskinfer.optional.OptionalBackendManager
import com.hornstudio.diskinfer.update.UpdateManager
import com.hornstudio.diskinfer.i18n.Tr
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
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
    // A model/API-only launch never needs to parse the chat archive. Share the
    // first load across tab changes; publish it only after restoring the selection.
    private val history = viewModelScope.async(Dispatchers.IO, start = CoroutineStart.LAZY) { SessionStore(app) }
    lateinit var sessions: SessionStore
        private set
    var sessionsReady by mutableStateOf(false)
        private set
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

    /**
     * Optional backend packages imported as zips (finetune / creation / inference).
     * The fine-tune and creation bottom tabs are only shown while a package of
     * the matching kind is installed.
     */
    var optionalBackends by mutableStateOf<List<OptionalBackend>>(emptyList())
        private set

    var optionalBusy by mutableStateOf(false)
        private set

    val messages = mutableStateListOf<StoredMessage>()

    var systemStats by mutableStateOf(SystemStats())
        private set

    var loadUi by mutableStateOf<LoadUi?>(null)
        private set
    val downloads = mutableStateListOf<DownloadItem>()
    var remoteBusy by mutableStateOf(false)
        private set
    var remoteMessage by mutableStateOf("")
        private set
    var rootGranted by mutableStateOf(RootManager.granted)
        private set
    var rootBusy by mutableStateOf(false)
        private set
    var rootMessage by mutableStateOf("")
        private set
    var clusterMasterArgs by mutableStateOf<List<String>>(emptyList())
        private set
    /** extra environment for the cluster engine (PLE split etc.) */
    var clusterEngineEnv by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var pleSplitEnabled by mutableStateOf(false)
        private set
    var clusterPleMessage by mutableStateOf("")
        private set
    fun updatePleSplitEnabled(enabled: Boolean) {
        pleSplitEnabled = enabled
    }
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
    // engine/backend packages published in the ModelScope manifest; only files
    // that are ABI-compatible with this device are kept, engines sorted first.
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
    val currentSession: ChatSession? get() = if (sessionsReady) sessions.find(sessions.currentId) else null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            val installedOptional = OptionalBackendManager.list(getApplication())
            mainHandler.post { optionalBackends = installedOptional }
        }
        cluster.onCommand = { action, port, split, startLayer, endLayer, nextHost, nextPort, ple ->
            if (action == "start") {
                clusterMonitor = true
                if (ple != null) {
                    startPleWorker(port, split, startLayer, endLayer, nextHost, nextPort, ple)
                } else {
                    startClusterWorker(
                        port.toString(), split.toString(),
                        startLayer, endLayer, nextHost, nextPort,
                    )
                }
            } else if (action == "stop") {
                stopClusterEngine()
                clusterMonitor = false
            }
        }
        // a freshly launched process has no running cluster engine yet
        if (parallelModels.any { it.online }) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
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
                            val ple = runCatching {
                                if (snap.commandPleJson.isBlank()) null
                                else org.json.JSONObject(snap.commandPleJson)
                            }.getOrNull()
                            if (ple != null) {
                                startPleWorker(
                                    snap.commandPort, snap.commandSplit,
                                    snap.commandStart, snap.commandEnd,
                                    snap.commandNextHost, snap.commandNextPort, ple,
                                )
                            } else {
                                startClusterWorker(snap.commandPort.toString(), snap.commandSplit.toString())
                            }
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
                        clusterEngineMessage = "副设备已离线，并行模型卡置灰"
                    }
                }
            }
        }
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
    }

    suspend fun prepareChat() {
        val store = history.await()
        if (sessionsReady) return
        val current = store.find(store.currentId) ?: store.create()
        sessions = store
        messages.addAll(current.messages)
        sessionsReady = true
    }

    // The visible screen owns this coroutine; restart rate baselines after a pause.
    suspend fun monitorSystemStats() {
        val monitor = SystemMonitor(getApplication<Application>())
        while (true) {
            systemStats = withContext(Dispatchers.IO) {
                val pids = listOfNotNull(runCatching { controller.enginePid() }.getOrNull())
                runCatching { monitor.sample(pids) }.getOrDefault(SystemStats())
            }
            delay(1000)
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
        val engine = engineSpec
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
                    controller.ensureServer(engine, model, registry, settings, clusterMasterArgs, clusterEngineEnv)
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
        if (parallelModels.any { it.online }) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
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
        if (pleSplitEnabled) {
            preparePleCluster(plans, masterSplit, masterHost, p, peers, "${masterSplit + 1}..${total - 1}")
            return
        }
        clusterEngineEnv = emptyMap()
        clusterPleMessage = ""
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

    /**
     * PLE 词表多设备拆分：把 PLE-only GGUF 按行均分给集群里的每台设备。
     * 主设备保留自己的 slice 文件，副设备通过集群文件传输收到各自的 slice，
     * 引擎启动时用 LLAMA_DISK_PLE_* 环境变量启用行分片 + 局域网取行。
     */
    private fun preparePleCluster(
        plans: List<com.hornstudio.diskinfer.cluster.ClusterManager.WorkerPlan>,
        masterSplit: Int,
        workerHost: String,
        controlPort: Int,
        peers: List<com.hornstudio.diskinfer.cluster.ClusterPeer>,
        masterLayers: String,
    ) {
        val model = currentModel ?: run {
            lastError = "请先选择模型"
            return
        }
        if (model.remoteRangeUrl.isNotBlank() || model.remoteManifestUrl.isNotBlank()) {
            lastError = "远程模型不能做 PLE 词表拆分，请使用本地 GGUF"
            clusterEngineMessage = "远程模型不能做 PLE 词表拆分"
            return
        }
        if (engineSpec.imported || engineSpec.apiFlavor != "diskinfer") {
            lastError = "PLE 词表拆分需要内置磁盘流式引擎"
            clusterEngineMessage = "PLE 词表拆分需要内置磁盘流式引擎"
            return
        }
        // 完整版没有分片模型的 shardPaths 索引：直接在主模型同目录找 00002-of-0000N 的 PLE 分片
        val pleFile = File(model.path).let { first ->
            first.parentFile?.listFiles()?.firstOrNull { f ->
                f.isFile && f.name.contains("-00002-of-") && f.name.endsWith(".gguf")
            }
        }
        if (pleFile == null || !pleFile.isFile) {
            lastError = "当前模型没有单独的 PLE 分片文件，无法拆分"
            return
        }
        val count = peers.size + 1
        if (count > 8) {
            lastError = "PLE 拆分最多支持 8 台设备（当前 $count 台）"
            return
        }
        clusterEngineMessage = "正在准备 PLE 词表拆分（$count 台设备）…"
        clusterPleMessage = ""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val layout = com.hornstudio.diskinfer.data.PleSplit.layout(pleFile)
                        ?: throw IllegalStateException("PLE 分片文件解析失败：${pleFile.name}")
                    val selfIp = localIpv4() ?: throw IllegalStateException("找不到本机局域网 IP，请确认已连 Wi-Fi")
                    val portBase = 39800
                    val servers = buildList {
                        add("0@$selfIp:$portBase")
                        peers.forEachIndexed { i, peer ->
                            add("${i + 1}@${peer.address}:${portBase + i + 1}")
                        }
                    }
                    val selfRows = layout.rowsOf(0, count)
                    val app = getApplication<Application>()
                    val sliceDir = File(app.filesDir, "ple-slices").apply { mkdirs() }
                    val masterSlice = File(sliceDir, "ple-slice-0-of-$count.gguf")
                    clusterPleMessage = "正在生成本机 PLE 分片（行 ${selfRows.first}..${selfRows.last}）…"
                    com.hornstudio.diskinfer.data.PleSplit.createSlice(
                        pleFile, layout, masterSlice, selfRows.first, selfRows.last + 1,
                    )
                    peers.forEachIndexed { i, peer ->
                        clusterPleMessage = "正在向 ${peer.name} 发送 PLE 分片 ${i + 1}/${peers.size}…"
                        val res = cluster.sendPleSliceAwait(
                            pleFile, layout, i + 1, count, peer.id, model.arch,
                        )
                        res.exceptionOrNull()?.let {
                            throw IllegalStateException("向 ${peer.name} 发送 PLE 分片失败：${it.message}")
                        }
                    }
                    withContext(Dispatchers.Main) {
                        clusterEngineEnv = mapOf(
                            "LLAMA_DISK_EXTRA_SHARDS" to masterSlice.absolutePath,
                            "LLAMA_DISK_PLE_SPLIT" to "0/$count",
                            "LLAMA_DISK_PLE_SERVE" to portBase.toString(),
                            "LLAMA_DISK_PLE_SERVERS" to servers.joinToString(","),
                            "LLAMA_MODEL_EXPLICIT_SPLITS" to "1",
                        )
                        val plePlans = HashMap<String, org.json.JSONObject>()
                        peers.forEachIndexed { i, peer ->
                            val idx = i + 1
                            plePlans[peer.id] = org.json.JSONObject()
                                .put("index", idx)
                                .put("count", count)
                                .put("servePort", portBase + idx)
                                .put("servers", org.json.JSONArray(servers))
                                .put("slice", "ple-slice-$idx-of-$count.gguf")
                        }
                        clusterMasterArgs = listOf(
                            "--cluster-master", "$workerHost:$controlPort",
                            "--cluster-split", masterSplit.toString(),
                        )
                        clusterPleMessage = "PLE 词表已拆分到 $count 台设备，本机行 ${selfRows.first}..${selfRows.last}"
                        clusterEngineMessage = "已下发 ${peers.size} 台分层计划，主设备负责 $masterLayers 层；PLE 已拆分"
                        cluster.sendInferencePlan(plans, masterSplit, plePlans)
                        launch {
                            kotlinx.coroutines.delay(5000)
                            clusterEngineMessage = "主设备加载模型…"
                            loadModel()
                        }
                    }
                }
            } catch (e: Exception) {
                clusterEngineEnv = emptyMap()
                clusterPleMessage = ""
                clusterEngineMessage = "PLE 拆分失败：${e.message}"
                lastError = e.message
            }
        }
    }

    /** 副设备收到带 PLE 配置的启动命令：等 slice 文件落盘后带环境变量启动 worker。 */
    private fun startPleWorker(
        port: Int,
        split: Int,
        startLayer: Int,
        endLayer: Int,
        nextHost: String,
        nextPort: Int,
        ple: org.json.JSONObject,
    ) {
        viewModelScope.launch {
            try {
                val name = ple.optString("slice")
                if (name.isBlank()) throw IllegalStateException("PLE 分片名为空")
                val app = getApplication<Application>()
                val slice = File(File(app.filesDir, "cluster-models"), name)
                clusterEngineMessage = "等待 PLE 分片 $name …"
                var ok = false
                for (i in 0 until 600) {
                    if (slice.isFile && slice.length() > 0) {
                        ok = true
                        break
                    }
                    kotlinx.coroutines.delay(500)
                }
                if (!ok) throw IllegalStateException("PLE 分片未收到：$name")
                val servers = ple.optJSONArray("servers")?.let { arr ->
                    buildList { for (i in 0 until arr.length()) add(arr.optString(i)) }
                }?.joinToString(",") ?: ""
                val env = mapOf(
                    "LLAMA_DISK_EXTRA_SHARDS" to slice.absolutePath,
                    "LLAMA_DISK_PLE_SPLIT" to "${ple.optInt("index")}/${ple.optInt("count")}",
                    "LLAMA_DISK_PLE_SERVE" to ple.optInt("servePort").toString(),
                    "LLAMA_DISK_PLE_SERVERS" to servers,
                    "LLAMA_MODEL_EXPLICIT_SPLITS" to "1",
                )
                clusterPleMessage = "PLE 分片已就绪：${slice.name}"
                startClusterWorker(
                    port.toString(), split.toString(), startLayer, endLayer, nextHost, nextPort, env,
                )
            } catch (e: Exception) {
                clusterEngineMessage = "PLE worker 启动失败：${e.message}"
                lastError = e.message
            }
        }
    }

    /** first non-loopback IPv4 of this device (cluster LAN address) */
    private fun localIpv4(): String? {
        return runCatching {
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                for (addr in addrs) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        return addr.hostAddress
                    }
                }
            }
            null
        }.getOrNull()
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
        extraEnv: Map<String, String> = emptyMap(),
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
                        startLayer, endLayer, nextHost, nextPort, extraEnv,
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
        clusterEngineEnv = emptyMap()
        clusterPleMessage = ""
        clusterEngineMessage = "协同引擎已停止"
        engineLoaded = false
        if (parallelModels.any { it.online }) {
            parallelModels = parallelRepo.setOnline(parallelModels, false)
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

    fun mountRemoteModel(manifestUrl: String, username: String, password: String) {
        if (remoteBusy) return
        remoteBusy = true
        remoteMessage = "正在读取远程清单…"
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    RemoteModelManager.mount(getApplication(), manifestUrl, username, password)
                }
            }
            result.onSuccess { entry ->
                models.addEntry(entry)
                selectModel(entry.id)
                remoteMessage = "已挂载 ${entry.displayName}，仅下载 header + 按需分片"
            }.onFailure { e ->
                remoteMessage = "挂载失败：${e.message ?: "未知错误"}"
            }
            remoteBusy = false
        }
    }

    fun clearRemoteMessage() { remoteMessage = "" }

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
            new.threads != old.threads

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
     * Engine zips go through the normal engine-pack import; backend zips
     * (finetune / creation) go through [OptionalBackendManager].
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
     * checks its size and sha256, then installs it according to [info].kind:
     *
     *  - `engine`  → hands a FileProvider content Uri to the normal
     *    [importEnginePack] so the existing installer validates engine.json / the
     *    ELF binary and reports errors for non-engine zips.
     *  - `backend` → [OptionalBackendManager.installFromZip] (finetune / creation
     *    payload), then refreshes the installed list so the matching tab appears.
     *
     * [onDone] is delivered on the main thread; success carries a short
     * "name version" label of the installed component.
     */
    fun installComponentUpdate(
        info: UpdateManager.ComponentInfo,
        file: UpdateManager.ComponentFile,
        onDone: (Result<String>) -> Unit,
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
            if (info.kind == "backend") {
                val result = withContext(Dispatchers.IO) {
                    OptionalBackendManager.installFromZip(app, uri)
                }
                runCatching { zip.delete() }
                componentInstallBusy = false
                componentInstallKey = ""
                result.onSuccess { backend ->
                    refreshOptionalBackends()
                    componentDownloadState =
                        Tr.f("已安装 %s %s（组件 %s %s）", backend.name, backend.version, info.name, info.latest)
                    onDone(Result.success("${backend.name} ${backend.version}"))
                }.onFailure { e ->
                    componentDownloadState = Tr.f("安装失败：%s", e.message ?: Tr.t("不是有效的后端包"))
                    onDone(Result.failure(e))
                }
                return@launch
            }
            importEnginePack(uri) { result ->
                runCatching { zip.delete() }
                componentInstallBusy = false
                componentInstallKey = ""
                result.onSuccess { spec ->
                    componentDownloadState =
                        Tr.f("已安装 %s %s（组件 %s %s）", spec.displayName, spec.version, info.name, info.latest)
                    onDone(Result.success("${spec.displayName} ${spec.version}"))
                }.onFailure { e ->
                    componentDownloadState = Tr.f("安装失败：%s", e.message ?: Tr.t("不是有效的引擎包"))
                    onDone(Result.failure(e))
                }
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
        "finetune" -> "微调后端"
        "creation" -> "画图后端"
        else -> info.name
    }

    /**
     * Keeps only ABI-compatible files (universal or a supported ABI) and sorts
     * the primary-ABI file first. Both engines and backends are offered here:
     * the full client installs engines as engine packs and backends through
     * [OptionalBackendManager]. `sortedBy` is stable, so manifest order (engines
     * before backends) is preserved inside each kind.
     */
    private fun compatibleComponents(
        list: List<UpdateManager.ComponentInfo>,
    ): List<UpdateManager.ComponentInfo> {
        val supported = Build.SUPPORTED_ABIS.map { it.lowercase() }
        val primary = supported.firstOrNull().orEmpty()
        return list.mapNotNull { info ->
            // built-in engines ship with the APK; only offer optional components
            if (info.kind == "engine" && info.name.lowercase() in setOf("diskinfer", "llamacpp", "diskinfer-llamacpp", "optional-engines")) {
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

    // -------------------------------------------------------- optional backends

    fun isOptionalBackendInstalled(kind: String): Boolean =
        optionalBackends.any { it.kind == kind }

    fun optionalBackendOfKind(kind: String): OptionalBackend? =
        optionalBackends.firstOrNull { it.kind == kind }

    fun refreshOptionalBackends() {
        viewModelScope.launch(Dispatchers.IO) {
            val installed = OptionalBackendManager.list(getApplication())
            mainHandler.post { optionalBackends = installed }
        }
    }

    /**
     * Installs an optional backend zip (settings picker or a shared/opened zip).
     * [onDone] is delivered on the main thread after the installed list refreshed.
     */
    fun installOptionalBackend(uri: Uri, onDone: (Result<OptionalBackend>) -> Unit) {
        if (optionalBusy) return
        optionalBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val result = OptionalBackendManager.installFromZip(getApplication(), uri)
            val installed = OptionalBackendManager.list(getApplication())
            mainHandler.post {
                optionalBackends = installed
                optionalBusy = false
                onDone(result)
            }
        }
    }

    fun deleteOptionalBackend(id: String, onDone: (Boolean) -> Unit = {}) {
        if (optionalBusy) return
        optionalBusy = true
        viewModelScope.launch(Dispatchers.IO) {
            val removed = OptionalBackendManager.uninstall(getApplication(), id)
            val installed = OptionalBackendManager.list(getApplication())
            mainHandler.post {
                optionalBackends = installed
                optionalBusy = false
                onDone(removed)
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
        if (!sessionsReady) return
        val id = sessions.currentId ?: return
        sessions.updateMessages(id, messages.toList())
    }

    fun newSession() {
        if (!sessionsReady || isGenerating) return
        val s = sessions.create()
        messages.clear()
        messages.addAll(s.messages)
    }

    fun switchSession(id: String) {
        if (!sessionsReady || isGenerating || sessions.currentId == id) return
        sessions.setCurrent(id)
        messages.clear()
        sessions.find(id)?.let { messages.addAll(it.messages) }
    }

    fun deleteSession(id: String) {
        if (!sessionsReady || isGenerating) return
        val wasCurrent = sessions.currentId == id
        sessions.delete(id)
        if (wasCurrent) {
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
        if (!sessionsReady || isGenerating || (text.isBlank() && imagePath.isNullOrBlank() && fileText.isBlank())) return
        val model = currentModel ?: run {
            lastError = "请先在「模型」里添加并选择一个 GGUF 模型"
            return
        }
        val attachment = imagePath?.takeIf { it.isNotBlank() }
        val engine = engineSpec
        val requestSettings = settings
        if (attachment != null && model.visionTowerPath.isNullOrBlank()) {
            lastError = "当前模型没有加载视觉塔（mmproj）"
            return
        }
        if (attachment != null && engine.apiFlavor != "llamacpp") {
            lastError = "当前引擎不支持视觉输入（diskinfer 不支持）"
            return
        }
        if (attachment != null && !requestSettings.useChatTemplate) {
            lastError = "发送图片需要打开「使用聊天模板」"
            return
        }
        if (!controller.readyFor(engine, model, requestSettings) &&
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
                imagePath = attachment.orEmpty(),
                imageName = imageName,
                fileName = fileName,
                fileText = fileText,
            )
        )
        messages.add(StoredMessage(assistantId, "assistant", "", engineLabel = engineLabel))
        val requestMessages = messages.toList()
        saveCurrentMessages()
        isGenerating = true
        generationStart = System.currentTimeMillis()
        generationUi = GenerationUi(tokens = 0, elapsedMs = 0)
        lastError = null
        val streamedTokens = java.util.concurrent.atomic.AtomicInteger()
        val progress = java.util.concurrent.atomic.AtomicReference<EngineProgress?>()
        val stream = ChatStreamBuffer(
            engine.apiFlavor == "diskinfer" || (engine.apiFlavor == "llamacpp" && !requestSettings.useChatTemplate),
            requestSettings.thinking,
        )
        val flush = Runnable {
            val (content, reasoning) = stream.drain() ?: return@Runnable
            val idx = messages.lastIndex
            if (idx >= 0 && messages[idx].id == assistantId) {
                val old = messages[idx]
                messages[idx] = old.copy(content = content ?: old.content, reasoning = reasoning ?: old.reasoning)
            }
        }
        fun receive(text: String, reasoning: Boolean) {
            val first = streamedTokens.incrementAndGet() == 1
            if (stream.append(text, reasoning)) mainHandler.postDelayed(flush, if (first) 0L else 50L)
        }
        val uiTicker = viewModelScope.launch(Dispatchers.Main) {
            while (isActive) {
                delay(250)
                val elapsed = System.currentTimeMillis() - generationStart
                val ui = progress.getAndSet(null)?.let { mapProgress(it, elapsed) } ?: generationUi
                generationUi = ui?.copy(elapsedMs = elapsed, tokens = maxOf(ui.tokens, streamedTokens.get()))
            }
        }

        viewModelScope.launch(Dispatchers.IO) {
            try {
                controller.ensureServer(engine, model, registry, requestSettings, clusterMasterArgs, clusterEngineEnv)
                val history = buildChatHistory(requestMessages, userId, requestSettings.systemPrompt)
                val stats = controller.streamChat(
                    engine = engine,
                    settings = requestSettings,
                    history = history,
                    onStart = {
                        mainHandler.post {
                            generationUi = GenerationUi(
                                tokens = 0,
                                elapsedMs = System.currentTimeMillis() - generationStart,
                            )
                        }
                    },
                    onDelta = { receive(it, false) },
                    onReasoning = { receive(it, true) },
                    onProgress = { progress.set(it) },
                )
                mainHandler.post {
                    mainHandler.removeCallbacks(flush)
                    flush.run()
                    finalizeAssistant(assistantId, stats)
                }
            } catch (t: Throwable) {
                android.util.Log.e("ChatGen", "generation failed", t)
                android.util.Log.e("ChatGen", "engine logs:\n" + controller.recentLogs(30))
                mainHandler.post {
                    mainHandler.removeCallbacks(flush)
                    flush.run()
                    failAssistant(assistantId, t.message ?: "未知错误")
                }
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
    }

    private fun failAssistant(id: Long, message: String) {
        val idx = messages.indexOfFirst { it.id == id }
        if (idx < 0) return
        val old = messages[idx]
        if (old.content.isBlank()) {
            messages[idx] = old.copy(content = "⚠️ 生成失败：$message")
        }
        lastError = message
    }

    fun clearError() {
        lastError = null
    }

    override fun onCleared() {
        controller.stop()
        super.onCleared()
    }
}

internal fun buildChatHistory(messages: List<StoredMessage>, userId: Long, systemPrompt: String): List<ChatTurn> {
    val out = ArrayList<ChatTurn>()
    if (systemPrompt.isNotBlank()) out.add(ChatTurn("system", systemPrompt))
    for (m in messages) {
        if (m.role != "user" && m.role != "assistant") continue
        // Attach only the image selected for this send, never replay earlier attachments.
        val image = m.imagePath.takeIf { m.id == userId && m.role == "user" && it.isNotBlank() }
        if (m.content.isBlank() && m.fileText.isBlank() && image == null) continue
        val body = if (m.fileText.isBlank()) m.content else buildString {
            append(m.content)
            if (m.content.isNotBlank()) appendLine().appendLine()
            append("[文件: ${m.fileName}]")
            appendLine().appendLine()
            append(m.fileText)
        }
        out.add(ChatTurn(m.role, body, image))
        if (m.id == userId) break
    }
    return out
}
