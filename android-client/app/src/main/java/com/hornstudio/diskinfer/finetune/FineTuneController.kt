package com.hornstudio.diskinfer.finetune

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.ModelsRepository
import com.hornstudio.diskinfer.data.SystemMonitor
import com.hornstudio.diskinfer.data.SystemStats
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.PrintWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class FineTunePhase { IDLE, RUNNING, STOPPING, COMPLETED, FAILED, STOPPED }

data class LogLine(val seq: Long, val text: String, val level: FineTuneLogLevel)

data class TrainPoint(val step: Int, val loss: Double, val elapsedMs: Long)

/**
 * One immutable snapshot of everything the screen draws.
 *
 * Progress, step, loss, elapsed time and the terminal buffer live in the same object
 * and are replaced together on the main thread, so the progress bar, the metrics
 * strip and the log can never disagree about which step they describe.
 */
data class FineTuneUiState(
    val phase: FineTunePhase = FineTunePhase.IDLE,
    val statusText: String = "未开始",
    val step: Int = 0,
    val totalSteps: Int = 0,
    val loss: Double? = null,
    val learningRate: Double? = null,
    val epoch: Int = 0,
    val epochTotal: Int = 0,
    val elapsedMs: Long = 0L,
    val log: List<LogLine> = emptyList(),
    val samples: List<TrainPoint> = emptyList(),
    val backend: BackendAvailability? = null,
    val backendChecking: Boolean = false,
    val backendInstalling: Boolean = false,
    val datasetImporting: Boolean = false,
    val model: ModelEntry? = null,
    val dataset: DatasetInfo? = null,
    val gguf: GgufDims? = null,
    val stats: SystemStats = SystemStats(),
    val diskFreeMiB: Double = 0.0,
    val error: String? = null,
    val adapterPath: String? = null,
    val runDir: String? = null,
) {
    val running: Boolean get() = phase == FineTunePhase.RUNNING || phase == FineTunePhase.STOPPING

    /** Determinate only when the binary reported a real total; otherwise null. */
    val progressFraction: Float?
        get() = when {
            totalSteps > 0 && step > 0 -> (step.toFloat() / totalSteps).coerceIn(0f, 1f)
            epochTotal > 0 && epoch > 0 -> (epoch.toFloat() / epochTotal).coerceIn(0f, 1f)
            else -> null
        }
}

/**
 * Owns the whole fine-tune feature: model/dataset selection, backend probing,
 * preflight validation, the training child process, log/progress aggregation and
 * the live device stats.
 *
 * It is intentionally independent of AppViewModel (a shared file) and is kept alive
 * process-wide by [FineTuneHolder] so switching tabs does not lose a running job.
 */
class FineTuneController(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = FineTunePrefs(appContext)
    private val backend = FineTuneBackend(appContext)
    private val runner = FineTuneRunner()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    var config by mutableStateOf(prefs.loadConfig())
        private set

    var state by mutableStateOf(FineTuneUiState())
        private set

    private val cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val availableMemMiB = readAvailableMemMiB()
    private val logSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var logWriter: PrintWriter? = null
    private val logLock = Any()
    private var runStartedAt = 0L
    private var elapsedJob: Job? = null
    private var backendJob: Job? = null
    private var lastBackendLogKey: String? = null

    @Volatile
    private var currentCommand: TrainCommand? = null

    @Volatile
    private var currentRunDir: File? = null

    var models by mutableStateOf<List<ModelEntry>>(emptyList())
        private set

    val dialect: TrainDialect
        get() = state.backend?.binary?.dialect ?: TrainDialect.QVAC_LORA

    val estimate: TrainingEstimate?
        get() = state.gguf?.let { TrainingEstimator.estimate(it, config, availableMemMiB) }

    val validationIssues: List<String>
        get() {
            val out = ArrayList<String>()
            out.addAll(config.validationErrors(cpuCores))
            val dataset = state.dataset
            if (dataset == null) {
                out.add("请选择训练数据集")
            } else if (!dataset.isValid) {
                out.add(dataset.error ?: "数据集不可用")
            }
            if (state.backend?.available != true) out.add("训练后端未安装")
            return out
        }

    val commandPreview: String
        get() {
            val binary = state.backend?.binary
            val dataset = state.dataset
            if (binary == null || dataset == null || !dataset.isValid) {
                return "安装训练后端并选择数据集后显示完整命令。\n" +
                    FineTuneCommandBuilder.previewNotes(config, dialect).joinToString("\n")
            }
            val previewDir = File(appContext.filesDir, "finetune/runs/preview")
            return FineTuneCommandBuilder.build(binary, config, dataset, previewDir).display
        }

    init {
        killStaleTrainers()
    }

    // Only UI metrics follow the screen lifetime. The trainer and log reader
    // remain attached to the controller's process-wide scope across tab changes.
    suspend fun monitorSystemStats() {
        val monitor = SystemMonitor(appContext)
        while (true) {
            val (stats, freeMiB) = withContext(Dispatchers.IO) {
                val sample = runCatching { monitor.sample(listOfNotNull(runner.childPid())) }.getOrDefault(SystemStats())
                sample to (appContext.filesDir.usableSpace / 1048576.0)
            }
            state = state.copy(stats = stats, diskFreeMiB = freeMiB)
            delay(1200)
        }
    }

    // ------------------------------------------------------------------ selection

    fun refresh() {
        models = ModelsRepository(appContext).models.filter { !it.isVision && FineTuneModelSupport.isSupported(it) }
        val model = models.firstOrNull { it.path == config.modelPath }
        state = state.copy(model = model)
        if (model == null && config.modelPath.isNotBlank()) {
            // The selected GGUF is outside qvac's architecture/quant allow-list.
            config = config.copy(modelPath = "", modelName = "")
        }
        if (model == null && config.modelPath.isBlank() && models.isNotEmpty()) {
            selectModel(models.first()) // selectModel also schedules the GGUF probe.
        } else {
            loadGgufInfo()
        }
        loadDatasetInfo()
        refreshBackend()
    }

    fun selectModel(model: ModelEntry?) {
        config = config.copy(
            modelPath = model?.path ?: "",
            modelName = model?.displayName ?: "",
        )
        prefs.saveConfig(config)
        state = state.copy(model = model, gguf = null, error = null)
        loadGgufInfo()
    }

    fun setDataset(info: DatasetInfo?) {
        config = config.copy(
            datasetPath = info?.path ?: "",
            datasetName = info?.name ?: "",
        )
        prefs.saveConfig(config)
        state = state.copy(dataset = info, error = null)
    }

    fun importDataset(uri: Uri) {
        if (state.datasetImporting) return
        state = state.copy(datasetImporting = true, error = null)
        appendLog("正在导入数据集…")
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                FineTuneDatasetStore.importFromUri(appContext, uri)
            }
            mainHandler.post {
                state = state.copy(datasetImporting = false)
                result.onSuccess { info ->
                    setDataset(info)
                    appendLog("数据集已导入：${info.name} · ${info.summary}", FineTuneLogLevel.SUCCESS)
                }.onFailure { t ->
                    val message = t.message ?: "导入数据集失败"
                    state = state.copy(error = message)
                    appendLog(message, FineTuneLogLevel.ERROR)
                }
            }
        }
    }

    fun useSampleDataset() {
        scope.launch {
            val info = withContext(Dispatchers.IO) { FineTuneDatasetStore.ensureSample(appContext) }
            mainHandler.post {
                if (info.isValid) {
                    setDataset(info)
                    appendLog("已载入示例数据集：$info.name · $info.summary", FineTuneLogLevel.SUCCESS)
                } else {
                    state = state.copy(error = info.error ?: "示例数据集不可用")
                }
            }
        }
    }

    fun updateConfig(transform: (FineTuneConfig) -> FineTuneConfig) {
        config = transform(config)
        prefs.saveConfig(config)
        if (state.error != null) state = state.copy(error = null)
    }

    fun resetConfig() {
        config = FineTuneConfig(
            modelPath = config.modelPath,
            modelName = config.modelName,
            datasetPath = config.datasetPath,
            datasetName = config.datasetName,
        )
        prefs.saveConfig(config)
        state = state.copy(error = null)
    }

    // -------------------------------------------------------------------- backend

    fun refreshBackend(force: Boolean = false) {
        if (backendJob?.isActive == true) return
        state = state.copy(backendChecking = true)
        backendJob = scope.launch {
            val availability = withContext(Dispatchers.IO) {
                runCatching { backend.probe(force) }.getOrElse { t ->
                    BackendAvailability(
                        available = false,
                        binary = null,
                        checked = emptyList(),
                        reason = "检查训练后端时出错：${t.message ?: "未知错误"}",
                        hint = "",
                    )
                }
            }
            mainHandler.post {
                state = state.copy(backend = availability, backendChecking = false)
                val binary = availability.binary
                if (availability.available && binary != null) {
                    val key = binary.path + "|" + binary.versionLine
                    if (key != lastBackendLogKey) {
                        lastBackendLogKey = key
                        appendLog(
                            "训练后端已就绪：${binary.label}" +
                                if (binary.versionLine.isNotBlank()) "（${binary.versionLine}）" else "",
                            FineTuneLogLevel.SUCCESS,
                        )
                    }
                } else {
                    lastBackendLogKey = null
                }
            }
        }
    }

    fun installBackend(uri: Uri) {
        if (state.backendInstalling) return
        state = state.copy(backendInstalling = true, error = null)
        appendLog("正在导入训练后端…")
        scope.launch {
            val result = withContext(Dispatchers.IO) { backend.installZip(uri) }
            mainHandler.post {
                state = state.copy(backendInstalling = false)
                result.onSuccess { binary ->
                    state = state.copy(backend = BackendAvailability(true, binary, emptyList(), "已安装", ""))
                    appendLog("训练后端已安装：${binary.label}", FineTuneLogLevel.SUCCESS)
                    refreshBackend(force = true)
                }.onFailure { t ->
                    val message = t.message ?: "导入训练后端失败"
                    state = state.copy(error = message)
                    appendLog(message, FineTuneLogLevel.ERROR)
                }
            }
        }
    }

    fun removeBackend() {
        scope.launch {
            withContext(Dispatchers.IO) { backend.removeInstalled() }
            mainHandler.post {
                appendLog("已删除导入的训练后端", FineTuneLogLevel.WARN)
                refreshBackend(force = true)
            }
        }
    }

    // ---------------------------------------------------------------- run control

    fun start() {
        if (state.running) return
        val binary = state.backend?.binary
        if (binary == null) {
            reject("训练后端未安装：请先导入 llama-finetune-lora（见下方安装说明）")
            return
        }
        val dataset = state.dataset
        if (dataset == null || !dataset.isValid) {
            reject("数据集不可用：${dataset?.error ?: "请选择数据集"}")
            return
        }
        val model = models.firstOrNull { it.path == config.modelPath }
        if (model == null) {
            reject("请选择一个 GGUF 模型")
            return
        }
        if (!File(config.modelPath).isFile) {
            reject("模型文件不存在：${config.modelPath}")
            return
        }
        val issues = config.validationErrors(cpuCores)
        if (issues.isNotEmpty()) {
            reject(issues.joinToString("；"))
            return
        }
        if (binary.dialect == TrainDialect.LEGACY_FINETUNE && dataset.format.jsonLines) {
            appendLog("警告：旧版 finetune 只接受纯文本；JSONL 可能无法解析。", FineTuneLogLevel.WARN)
        }

        val runDir = File(
            File(appContext.filesDir, "finetune/runs"),
            "run-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()),
        )
        if (!runDir.exists() && !runDir.mkdirs()) {
            reject("无法创建输出目录：${runDir.absolutePath}")
            return
        }
        // ShareGPT/Alpaca must be converted to ChatML for the qvac trainer.
        val trainingDataset = if (binary.dialect == TrainDialect.QVAC_LORA) {
            val prepared = FineTuneDatasetStore.prepareForTraining(dataset, runDir).getOrElse { t ->
                runDir.deleteRecursively()
                reject("准备训练数据失败：${t.message ?: "无法转换数据集"}")
                return
            }
            if (prepared.absolutePath != dataset.path) {
                appendLog("数据集已转换：${dataset.format.label} → ChatML（${prepared.name}）", FineTuneLogLevel.SUCCESS)
                dataset.copy(
                    path = prepared.absolutePath,
                    name = prepared.name,
                    format = DatasetFormat.CHAT_JSONL,
                )
            } else {
                dataset
            }
        } else {
            dataset
        }
        val command = FineTuneCommandBuilder.build(binary, config, trainingDataset, runDir)
        currentCommand = command
        currentRunDir = runDir
        runStartedAt = System.currentTimeMillis()
        openLog(runDir)

        val header = buildString {
            appendLine("diskinfer LoRA 微调")
            appendLine("时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            appendLine("模型：${config.modelPath}")
            appendLine("数据集：${dataset.path}（${dataset.summary}）")
            appendLine("后端：${binary.path}（${binary.dialect.label}${if (binary.fullFineTune) " · 全量微调" else ""}）")
            appendLine("输出：$runDir")
            appendLine("命令：${command.display}")
            command.notes.forEach { appendLine("说明：$it") }
        }
        header.lineSequence().filter { it.isNotBlank() }.forEach { line ->
            appendLog(line)
            mirrorLog(line)
        }
        writeManifest(command, dataset, binary, null)

        state = state.copy(
            phase = FineTunePhase.RUNNING,
            statusText = "启动训练进程…",
            step = 0,
            totalSteps = 0,
            loss = null,
            learningRate = null,
            epoch = 0,
            epochTotal = 0,
            elapsedMs = 0L,
            samples = emptyList(),
            error = null,
            adapterPath = null,
            runDir = runDir.absolutePath,
        )
        val started = runner.start(
            command = command,
            onLine = { line -> handleLine(line) },
            onExit = { code -> handleExit(code) },
        )
        if (started.isFailure) {
            val message = started.exceptionOrNull()?.message ?: "无法启动训练进程"
            closeLog()
            state = state.copy(phase = FineTunePhase.FAILED, statusText = "训练进程启动失败", error = message)
            appendLog(message, FineTuneLogLevel.ERROR)
            return
        }
        startElapsedTicker()
    }

    fun stop() {
        if (state.phase != FineTunePhase.RUNNING) return
        state = state.copy(phase = FineTunePhase.STOPPING, statusText = "正在停止…")
        appendLog("收到停止请求，正在结束训练进程…", FineTuneLogLevel.WARN)
        runner.stop()
    }

    fun clearLog() {
        state = state.copy(log = emptyList())
    }

    fun clearError() {
        state = state.copy(error = null)
    }

    /** Stop the tickers and the child process (used when the host wants to reset). */
    fun release() {
        elapsedJob?.cancel()
        elapsedJob = null
        runner.stop()
        closeLog()
        scope.cancel()
    }

    // --------------------------------------------------------------------- internals

    private fun startElapsedTicker() {
        elapsedJob?.cancel()
        elapsedJob = scope.launch {
            while (isActive) {
                delay(250)
                mainHandler.post {
                    if (state.phase == FineTunePhase.RUNNING || state.phase == FineTunePhase.STOPPING) {
                        state = state.copy(elapsedMs = System.currentTimeMillis() - runStartedAt)
                    }
                }
            }
        }
    }

    private fun handleLine(line: String) {
        val sample = FineTuneLogParser.parse(line)
        val level = FineTuneLogParser.levelOf(line)
        val seq = logSeq.getAndIncrement()
        mirrorLog(line)
        val display = if (line.length > MAX_LINE_CHARS) {
            line.take(MAX_LINE_CHARS) + " …"
        } else {
            line
        }
        mainHandler.post {
            var next = state.copy(log = appendBounded(state.log, LogLine(seq, display, level)))
            if (sample != null) {
                val step = sample.step
                val total = sample.totalSteps
                val loss = sample.loss
                val lr = sample.learningRate
                val epoch = sample.epoch
                val epochTotal = sample.epochTotal
                if (step != null && step > next.step) next = next.copy(step = step)
                if (total != null) next = next.copy(totalSteps = total)
                if (loss != null) next = next.copy(loss = loss)
                if (lr != null) next = next.copy(learningRate = lr)
                if (epoch != null && epoch > next.epoch) next = next.copy(epoch = epoch)
                if (epochTotal != null) next = next.copy(epochTotal = epochTotal)
                if (loss != null && step != null) {
                    next = next.copy(samples = addPoint(next.samples, TrainPoint(step, loss, next.elapsedMs)))
                }
                if (sample.savedAdapter != null) {
                    next = next.copy(adapterPath = sample.savedAdapter)
                }
            }
            if (next.phase == FineTunePhase.RUNNING && next.statusText.startsWith("启动")) {
                next = next.copy(statusText = "训练中")
            }
            state = next
        }
    }

    private fun handleExit(code: Int) {
        val runDir = currentRunDir
        val command = currentCommand
        val stopping = runner.stopping
        mainHandler.post {
            elapsedJob?.cancel()
            elapsedJob = null
            val elapsed = if (runStartedAt > 0) System.currentTimeMillis() - runStartedAt else state.elapsedMs
            val adapter = command?.adapterFile
            val adapterOk = adapter != null && adapter.isFile && adapter.length() > 0L
            val phase = when {
                stopping -> FineTunePhase.STOPPED
                code == 0 -> FineTunePhase.COMPLETED
                else -> FineTunePhase.FAILED
            }
            val sigill = phase == FineTunePhase.FAILED && CpuFeatures.isIllegalInstructionExit(code)
            val status = when (phase) {
                FineTunePhase.COMPLETED ->
                    if (adapterOk) "训练完成 · 适配器已写出" else "训练完成（未发现适配器文件）"
                FineTunePhase.STOPPED -> "已停止（检查点可能已保存）"
                else -> if (sigill) "训练后端非法指令退出（SIGILL / code $code）" else "训练进程退出（code $code）"
            }
            state = state.copy(
                phase = phase,
                statusText = status,
                elapsedMs = elapsed,
                adapterPath = if (adapterOk) adapter?.absolutePath else state.adapterPath,
                error = if (sigill) {
                    CpuFeatures.illegalInstructionMessage()
                } else if (phase == FineTunePhase.FAILED) {
                    "训练进程退出码 $code，详见终端日志"
                } else {
                    null
                },
            )
            appendLog(
                "── 训练结束：exit=$code · $status ──",
                if (phase == FineTunePhase.FAILED) FineTuneLogLevel.ERROR else FineTuneLogLevel.SUCCESS,
            )
            if (sigill) {
                appendLog(CpuFeatures.illegalInstructionMessage(), FineTuneLogLevel.ERROR)
            }
            closeLog()
            if (runDir != null) {
                writeManifest(command, state.dataset, state.backend?.binary, code)
                prefs.saveLastRun(runDir.absolutePath, code, state.adapterPath)
            }
        }
    }

    private fun reject(message: String) {
        state = state.copy(error = message, statusText = "参数未就绪")
        appendLog(message, FineTuneLogLevel.ERROR)
    }

    private fun appendLog(text: String, level: FineTuneLogLevel = FineTuneLogParser.levelOf(text)) {
        val seq = logSeq.getAndIncrement()
        mainHandler.post {
            state = state.copy(log = appendBounded(state.log, LogLine(seq, text, level)))
        }
    }

    private fun appendBounded(current: List<LogLine>, line: LogLine): List<LogLine> {
        val next = ArrayList<LogLine>(current.size + 1)
        next.addAll(current)
        next.add(line)
        return if (next.size > MAX_LOG_LINES) next.subList(next.size - MAX_LOG_LINES, next.size).toList() else next
    }

    private fun addPoint(current: List<TrainPoint>, point: TrainPoint): List<TrainPoint> {
        val next = ArrayList<TrainPoint>(current.size + 1)
        if (current.isNotEmpty() && current.last().step == point.step) {
            next.addAll(current.subList(0, current.size - 1))
        } else {
            next.addAll(current)
        }
        next.add(point)
        return if (next.size > MAX_POINTS) next.subList(next.size - MAX_POINTS, next.size).toList() else next
    }

    private fun loadGgufInfo() {
        val path = config.modelPath
        if (path.isBlank()) {
            state = state.copy(gguf = null)
            return
        }
        scope.launch {
            val dims = withContext(Dispatchers.IO) { GgufTrainingProbe.read(File(path)) }
            mainHandler.post { state = state.copy(gguf = dims) }
        }
    }

    private fun loadDatasetInfo() {
        val path = config.datasetPath
        if (path.isBlank()) {
            state = state.copy(dataset = null)
            return
        }
        scope.launch {
            val info = withContext(Dispatchers.IO) {
                File(path).takeIf { it.isFile }?.let { FineTuneDatasetStore.inspect(it) }
            }
            mainHandler.post { state = state.copy(dataset = info) }
        }
    }

    private fun openLog(runDir: File) {
        closeLog()
        synchronized(logLock) {
            runCatching {
                logWriter = PrintWriter(File(runDir, "train.log").bufferedWriter(), true)
            }
        }
    }

    private fun closeLog() {
        synchronized(logLock) {
            runCatching { logWriter?.flush() }
            runCatching { logWriter?.close() }
            logWriter = null
        }
    }

    private fun mirrorLog(line: String) {
        synchronized(logLock) {
            val writer = logWriter ?: return
            runCatching {
                writer.println(line)
                if (writer.checkError()) logWriter = null
            }
        }
    }

    private fun writeManifest(
        command: TrainCommand?,
        dataset: DatasetInfo?,
        binary: BackendBinary?,
        exitCode: Int?,
    ) {
        val runDir = currentRunDir ?: return
        runCatching {
            val manifest = JSONObject().apply {
                put("app", "diskinfer-android")
                put("createdAt", System.currentTimeMillis())
                put("command", command?.display ?: "")
                put("argv", command?.argv?.joinToString("\n") ?: "")
                put("config", config.toJson())
                put(
                    "dataset",
                    JSONObject()
                        .put("path", dataset?.path ?: "")
                        .put("examples", dataset?.examples ?: 0)
                        .put("format", dataset?.format?.name ?: ""),
                )
                put(
                    "backend",
                    JSONObject()
                        .put("path", binary?.path ?: "")
                        .put("dialect", binary?.dialect?.name ?: ""),
                )
                put("exitCode", exitCode ?: -999)
                put("adapter", state.adapterPath ?: "")
            }
            File(runDir, "run.json").writeText(manifest.toString(2))
        }
    }

    private fun readAvailableMemMiB(): Double = runCatching {
        val activityManager = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        activityManager?.getMemoryInfo(info)
        info.availMem / 1048576.0
    }.getOrDefault(0.0)

    /**
     * A training process may outlive the app process (no foreground service in this
     * build). Kill leftovers that belong to our own uid and our own run directory
     * before starting a new session.
     */
    private fun killStaleTrainers() {
        val myPid = android.os.Process.myPid()
        val myUid = android.os.Process.myUid()
        runCatching {
            File("/proc").listFiles { f -> f.name.all { it.isDigit() } }?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmdline = runCatching {
                    File(dir, "cmdline").readText().replace('\u0000', ' ')
                }.getOrNull() ?: return@forEach
                if (!cmdline.contains("finetune")) return@forEach
                if (!cmdline.contains("finetune/runs")) return@forEach
                val status = runCatching { File(dir, "status").readText() }.getOrNull() ?: return@forEach
                val uidLine = status.lineSequence().firstOrNull { it.startsWith("Uid:") } ?: return@forEach
                val uid = uidLine.removePrefix("Uid:").trim().split(Regex("\\s+"))
                    .firstOrNull()?.toIntOrNull() ?: return@forEach
                if (uid == myUid) {
                    runCatching { android.os.Process.killProcess(pid) }
                }
            }
        }
    }

    companion object {
        const val MAX_LOG_LINES = 400
        const val MAX_POINTS = 3000
        const val MAX_LINE_CHARS = 4000
    }
}

/**
 * Process-wide holder so a running training job and its terminal buffer survive tab
 * switches (the Compose content is recreated when the bottom navigation changes).
 */
object FineTuneHolder {
    @Volatile
    private var instance: FineTuneController? = null

    fun get(context: Context): FineTuneController =
        instance ?: synchronized(this) {
            instance ?: FineTuneController(context.applicationContext).also { instance = it }
        }
}
