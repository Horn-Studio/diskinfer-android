package com.hornstudio.diskinfer.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.RemoteRangeProxy
import com.hornstudio.diskinfer.data.RootManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

data class EngineSpec(
    val id: String,
    val displayName: String,
    val version: String,
    val binaryName: String,            // file name in nativeLibraryDir (builtin) or bin/<abi>/ (imported)
    val apiFlavor: String,             // "diskinfer" | "llamacpp"
    val supportsArena: Boolean,
    val supportsMoe: Boolean,
    val supportsLayerProgress: Boolean,
    val supportsChatTemplateToggle: Boolean,
    val imported: Boolean = false,
    val available: Boolean = true,   // binary exists for this device
    val abi: String = "",             // ABI this variant is built for
    val binaryPath: String = "",       // resolved at load time
    val extraArgs: List<String> = emptyList(),
    val extraEnv: Map<String, String> = emptyMap(),
) {
    fun label(): String = "$displayName - $abi - $version"
    fun displayLabel(ignored: String = ""): String = label()
}

class EngineRegistry(context: Context) {
    private val appContext = context.applicationContext

    val abi: String = pickAbi()
    private val nativeDir: String = appContext.applicationInfo.nativeLibraryDir


    private val importedDir: File = File(appContext.filesDir, "engines")

    @Volatile
    var engines: List<EngineSpec> = loadAllEngines()
        private set

    /** reload builtin + imported engines (after a zip import or delete) */
    fun reload() {
        engines = loadAllEngines()
    }

    fun byId(id: String?): EngineSpec =
        engines.firstOrNull { it.id == id }
            ?: engines.firstOrNull { it.available }
            ?: engines.first()

    fun binaryPath(spec: EngineSpec): String = spec.binaryPath

    fun hasBinary(spec: EngineSpec): Boolean = File(spec.binaryPath).isFile

    fun displayLabel(spec: EngineSpec): String = spec.displayLabel(abi)

    fun importedList(): List<EngineSpec> = engines.filter { it.imported }

    private fun loadAllEngines(): List<EngineSpec> {
        val builtin = loadBuiltinEngines().flatMap { base ->
            ABIS.map { a ->
                val isCurrent = a == abi
                val bin = File(nativeDir, base.binaryName)
                val available = isCurrent && bin.isFile
                base.copy(
                    id = if (isCurrent) base.id else "${base.id}@$a",
                    abi = a,
                    available = available,
                    binaryPath = if (available) bin.absolutePath else "",
                )
            }
        }
        val imported = loadImportedEngines()
        val all = (builtin + imported).distinctBy { it.id }
        return all.sortedWith(
            compareBy<EngineSpec> { familyRank(it) }
                .thenBy { if (it.available) 0 else 1 }
                .thenBy { if (it.abi == abi) 0 else 1 }
                .thenBy { it.displayName.lowercase() }
                .thenBy { it.abi }
        )
    }

    private fun familyRank(spec: EngineSpec): Int = when {
        spec.id.startsWith("diskinfer") || spec.displayName.contains("diskinfer", true) -> 0
        spec.id.startsWith("llamacpp") || spec.displayName.contains("llama.cpp", true) -> 1
        else -> 2
    }

    private fun loadImportedEngines(): List<EngineSpec> {
        val out = ArrayList<EngineSpec>()
        val dirs = importedDir.listFiles { f -> f.isDirectory } ?: return out
        for (dir in dirs.sortedBy { it.name }) {
            val json = File(dir, "engine.json")
            if (!json.isFile) continue
            try {
                val o = JSONObject(json.readText())
                val baseId = o.optString("id", dir.name)
                if (baseId.isBlank()) continue
                val caps = o.optJSONObject("capabilities") ?: JSONObject()
                val binName = o.optString("binary", "engine")
                val extraArgs = o.optJSONArray("extraArgs")?.let { arr ->
                    (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
                } ?: emptyList()
                val extraEnv = o.optJSONObject("env")?.let { obj ->
                    obj.keys().asSequence().associateWith { key -> obj.optString(key) }
                } ?: emptyMap()

                val binRoot = File(dir, "bin")
                val packAbis = binRoot.listFiles { f -> f.isDirectory }?.map { it.name } ?: emptyList()
                val variants = if (packAbis.isEmpty()) listOf(abi) else packAbis
                for (a in variants) {
                    val bin = File(File(binRoot, a), binName)
                    val isCurrent = a == abi
                    val available = isCurrent && bin.isFile
                    out.add(
                        EngineSpec(
                            id = if (isCurrent) baseId else "$baseId@$a",
                            displayName = o.optString("displayName", o.optString("name", baseId)),
                            version = o.optString("version", ""),
                            binaryName = binName,
                            apiFlavor = o.optString("apiFlavor", "diskinfer"),
                            supportsArena = caps.optBoolean("arena", false),
                            supportsMoe = caps.optBoolean("moe", false),
                            supportsLayerProgress = caps.optBoolean("layerProgress", false),
                            supportsChatTemplateToggle = caps.optBoolean("chatTemplateToggle", false),
                            imported = true,
                            available = available,
                            abi = a,
                            binaryPath = if (available) bin.absolutePath else "",
                            extraArgs = extraArgs,
                            extraEnv = extraEnv,
                        )
                    )
                }
            } catch (_: Exception) {
            }
        }
        return out
    }
    private fun loadBuiltinEngines(): List<EngineSpec> {
        val out = ArrayList<EngineSpec>()
        try {
            val names = appContext.assets.list("engines") ?: emptyArray()
            for (name in names.sorted()) {
                // an engine is a folder with an engine.json (future zip packages use the
                // same layout); plain .json files are still accepted
                val jsonPath = when {
                    name.endsWith(".json") -> "engines/$name"
                    else -> "engines/$name/engine.json"
                }
                try {
                    val text = appContext.assets.open(jsonPath).bufferedReader().use { it.readText() }
                    val o = JSONObject(text)
                    val caps = o.optJSONObject("capabilities") ?: JSONObject()
                    val extraArgs = o.optJSONArray("extraArgs")?.let { arr ->
                        (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
                    } ?: emptyList()
                    val extraEnv = o.optJSONObject("env")?.let { obj ->
                        obj.keys().asSequence().associateWith { key -> obj.optString(key) }
                    } ?: emptyMap()
                    out.add(
                        EngineSpec(
                            id = o.optString("id", name.removeSuffix(".json")),
                            displayName = o.optString("displayName", o.optString("id")),
                            version = o.optString("version", ""),
                            binaryName = o.optString("binary"),
                            apiFlavor = o.optString("apiFlavor", "diskinfer"),
                            supportsArena = caps.optBoolean("arena", true),
                            supportsMoe = caps.optBoolean("moe", true),
                            supportsLayerProgress = caps.optBoolean("layerProgress", true),
                            supportsChatTemplateToggle = caps.optBoolean("chatTemplateToggle", true),
                            extraArgs = extraArgs,
                            extraEnv = extraEnv,
                        )
                    )
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        // diskinfer first, llama.cpp second
        return out.sortedBy { if (it.id == "diskinfer") 0 else 1 }
    }

    companion object {
        val ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

        private fun pickAbi(): String {
            val supported = Build.SUPPORTED_ABIS.map { it.lowercase() }
            for (candidate in supported) {
                if (candidate == "x86_64" || candidate == "arm64-v8a" || candidate == "armeabi-v7a") {
                    return candidate
                }
            }
            return supported.firstOrNull() ?: "unknown"
        }
    }
}

enum class EnginePhase { IDLE, STARTING, READY, ERROR }

data class EngineStatus(
    val phase: EnginePhase = EnginePhase.IDLE,
    val message: String = "引擎未启动",
    val port: Int = 0,
    val engineId: String = "",
    val modelName: String = "",
)

data class EngineProgress(
    val layer: Int = -1,
    val nLayer: Int = 0,
    val phase: Int = 0,
    val done: Int = 0,
    val total: Int = 0,
    val nGen: Int = 0,
    val ppS: Double = 0.0,
    val genS: Double = 0.0,
) {
    val layerText: String
        get() = if (layer >= 0 && nLayer > 0) "第 ${(layer + 1).coerceAtMost(nLayer)}/$nLayer 层" else ""
}

data class GenerationStats(
    val tokens: Int,
    val elapsedMs: Long,
    val firstTokenMs: Long,
    val stopped: Boolean,
) {
    val secondsPerToken: Double
        get() {
            if (tokens <= 1) return elapsedMs / 1000.0
            val decodeMs = (elapsedMs - firstTokenMs).coerceAtLeast(0)
            return decodeMs / 1000.0 / (tokens - 1).coerceAtLeast(1)
        }
}

data class ChatTurn(val role: String, val content: String)

class EngineController(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val appContext = context.applicationContext

    /** VirtualBox-based Android emulators (MuMu etc.) hang on mmap of shared-folder models */
    private val virtualBoxLike: Boolean by lazy {
        runCatching {
            val props = Class.forName("android.os.SystemProperties")
            val get = props.getMethod("get", String::class.java, String::class.java)
            val hv = get.invoke(null, "ro.build.hv.platform", "") as? String ?: ""
            val qemu = get.invoke(null, "ro.kernel.qemu", "") as? String ?: ""
            val bootQemu = get.invoke(null, "ro.boot.qemu", "") as? String ?: ""
            hv.contains("vbox", true) || qemu == "1" || bootQemu == "1"
        }.getOrDefault(false)
    }
    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private var process: Process? = null
    private var readerJob: Job? = null
    private var runningKey: String? = null
    private var remoteProxy: RemoteRangeProxy? = null
    private var readinessPort: Int = 0

    private val logs = Collections.synchronizedList(ArrayList<String>())
    private val serverMutex = Mutex()

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    @Volatile
    private var cancelGenerationFlag = false

    /** pid of the running engine child process (for the phone monitor), or null */
    fun enginePid(): Int? = runCatching {
        val my = android.os.Process.myPid()
        File("/proc").listFiles { f -> f.name.all { it.isDigit() } }?.firstNotNullOfOrNull { dir ->
            val pid = dir.name.toIntOrNull() ?: return@firstNotNullOfOrNull null
            if (pid == my) return@firstNotNullOfOrNull null
            val cmd = runCatching { File(dir, "cmdline").readText().replace('\u0000', ' ') }.getOrNull()
                ?: return@firstNotNullOfOrNull null
            val isEngine = cmd.contains("libdiskinfer-engine.so") ||
                cmd.contains("libllamacpp-engine.so") ||
                cmd.contains("/files/engines/")
            if (!isEngine) return@firstNotNullOfOrNull null
            val stat = runCatching { File(dir, "stat").readText() }.getOrNull()
                ?: return@firstNotNullOfOrNull null
            val close = stat.lastIndexOf(')')
            if (close < 0) return@firstNotNullOfOrNull null
            val ppid = stat.substring(close + 1).trim().split(Regex("\\s+"))
                .getOrNull(1)?.toIntOrNull()
            if (ppid == my) pid else null
        }
    }.getOrNull()

    fun readyFor(engine: EngineSpec, model: ModelEntry, settings: AppSettings): Boolean {
        return readinessPort > 0 &&
            _status.value.phase == EnginePhase.READY &&
            runningKey == keyOf(engine, model, settings) &&
            process?.isAlive == true
    }

    fun recentLogs(limit: Int = 40): String {
        synchronized(logs) {
            return logs.takeLast(limit).joinToString("\n")
        }
    }

    fun stop() {
        cancelGeneration()
        readerJob?.cancel()
        readerJob = null
        runCatching { remoteProxy?.close() }
        remoteProxy = null
        process?.let { p ->
            runCatching { p.destroy() }
            runCatching { p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
            if (p.isAlive) runCatching { p.destroyForcibly() }
            runCatching { p.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS) }
        }
        process = null
        runningKey = null
        readinessPort = 0
        killStaleEngineProcesses()
        _status.value = EngineStatus(EnginePhase.IDLE, "引擎未启动")
    }

    /** kill engine processes left over from a previous app process (same uid only) */
    private fun killStaleEngineProcesses() {
        val myPid = android.os.Process.myPid()
        val markers = listOf("libdiskinfer-engine.so", "libllamacpp-engine.so", "/files/engines/")
        runCatching {
            File("/proc").listFiles { f -> f.name.all { it.isDigit() } }?.forEach { dir ->
                val pid = dir.name.toIntOrNull() ?: return@forEach
                if (pid == myPid) return@forEach
                val cmdline = runCatching { File(dir, "cmdline").readText().replace('\u0000', ' ') }.getOrNull() ?: return@forEach
                if (!markers.any { cmdline.contains(it) }) return@forEach
                // Only kill engines that belong to this process or are orphaned
                // (parent == init). Engines owned by another live process of the
                // same app (e.g. the :minimal chat process) must not be touched:
                // AppViewModel.onCleared() runs in the main process when the user
                // enters minimal mode and used to kill the lightweight process's
                // engine by accident.
                val ppid = runCatching {
                    val stat = File(dir, "stat").readText()
                    val close = stat.lastIndexOf(')')
                    stat.substring(close + 2).trim().split(Regex("\\s+")).getOrNull(1)?.toIntOrNull()
                }.getOrNull()
                if (ppid != null && ppid != 1 && ppid != myPid) return@forEach
                runCatching { android.os.Process.killProcess(pid) }
            }
        }
    }

    fun cancelGeneration() {
        cancelGenerationFlag = true
        runCatching { activeConnection?.disconnect() }
        activeConnection = null
    }

    private fun keyOf(engine: EngineSpec, model: ModelEntry, settings: AppSettings): String {
        val host = if (settings.apiLan) "0.0.0.0" else "127.0.0.1"
        return listOf(
            engine.id, engine.version, engine.binaryPath, model.path,
            settings.contextLength, settings.prefillBatch,
            if (settings.arenaAuto) "auto" else settings.arenaMiB.toString(),
            settings.moe, settings.diskCache, settings.apiPort, host, settings.threads,
            settings.kvCacheType, settings.flashAttn, settings.qwen4PinMb, settings.qwen4HotMb,
        ).joinToString("|")
    }

    suspend fun ensureServer(
        engine: EngineSpec,
        model: ModelEntry,
        registry: EngineRegistry,
        settings: AppSettings,
        clusterArgs: List<String> = emptyList(),
        extraEnv: Map<String, String> = emptyMap(),
    ): Int = serverMutex.withLock { withContext(Dispatchers.IO) {
        val key = keyOf(engine, model, settings) + clusterArgs.joinToString("|") +
            extraEnv.entries.joinToString("|") { "${it.key}=${it.value}" }
        if (runningKey == key && process?.isAlive == true && readinessPort > 0) {
            return@withContext readinessPort
        }
        stop()
        if (engine.binaryPath.isBlank()) {
            _status.value = EngineStatus(
                EnginePhase.ERROR,
                "当前设备（${registry.abi}）没有该引擎的二进制",
                engineId = engine.id,
            )
            throw IllegalStateException("该引擎包不含 ${registry.abi} 架构的二进制")
        }
        val binary = File(registry.binaryPath(engine))
        if (!binary.isFile) {
            _status.value = EngineStatus(EnginePhase.ERROR, "找不到引擎二进制：${binary.name}", engineId = engine.id)
            throw IllegalStateException("missing engine binary ${binary.name}")
        }
        if (engine.imported && !binary.canExecute()) {
            binary.setExecutable(true, false)
        }
        if (!binary.canExecute()) {
            _status.value = EngineStatus(EnginePhase.ERROR, "引擎二进制没有执行权限", engineId = engine.id)
            throw IllegalStateException("engine binary is not executable")
        }
        val port = settings.apiPort
        val host = if (settings.apiLan) "0.0.0.0" else "127.0.0.1"
        _status.value = EngineStatus(
            EnginePhase.STARTING,
            "正在启动 ${engine.displayName}…",
            port = port,
            engineId = engine.id,
            modelName = model.displayName,
        )

        if (model.remoteRangeUrl.isNotBlank() || model.remoteShardUrls.isNotEmpty()) {
            val upstreams = if (model.remoteShardUrls.isNotEmpty()) {
                model.remoteShardUrls
            } else {
                listOf(model.remoteRangeUrl)
            }
            val proxy = RemoteRangeProxy(upstreams, model.remoteAuth)
            proxy.start()
            remoteProxy = proxy
            synchronized(logs) {
                logs.add("[engine] 远程模型：本地代理 ${proxy.urlPattern}（${upstreams.size} 个分片）")
            }
        }

        val directLoad = engine.apiFlavor == "llamacpp" && !engine.imported && virtualBoxLike
        if (directLoad) {
            synchronized(logs) {
                logs.add("[engine] 检测到 VirtualBox 环境，使用 --load-mode none 直接读取模型")
            }
        }
        var (args, env) = buildEngineArgs(engine, model, settings, host, port, if (directLoad) "none" else null, clusterArgs)
        env.putAll(extraEnv)
        applyRemoteEnv(env, model, settings)
        var p = startEngineProcess(binary, args, env, key)
        var ready = waitReady(
            p, port, host,
            if (engine.apiFlavor != "llamacpp" || engine.imported) 300_000
            else if (directLoad) 180_000
            else 25_000,
        )
        if (!ready && engine.apiFlavor == "llamacpp" && !engine.imported && !directLoad) {
            // MuMu / VirtualBox style disks can hang on mmap of /storage models:
            // llama.cpp reads forever and Android RSS stays flat. Retry once with
            // regular reads (--load-mode none); slower but reliable.
            synchronized(logs) {
                logs.add("[engine] mmap 加载超时，改用 --load-mode none 直接读取重试…")
            }
            runCatching { p.destroyForcibly() }
            readerJob?.cancel()
            process = null
            runningKey = null
            val retry = buildEngineArgs(engine, model, settings, host, port, loadMode = "none", clusterArgs = clusterArgs)
            args = retry.first
            env = retry.second
            env.putAll(extraEnv)
            applyRemoteEnv(env, model, settings)
            p = startEngineProcess(binary, args, env, key)
            ready = waitReady(p, port, host, 180_000)
        }
        if (!ready) {
            val tail = recentLogs(12)
            android.util.Log.e("DiskEngine", "engine did not become ready\n$tail")
            stop()
            _status.value = EngineStatus(
                EnginePhase.ERROR,
                "引擎启动失败",
                port = port,
                engineId = engine.id,
                modelName = model.displayName,
            )
            throw IllegalStateException("engine did not become ready\n$tail")
        }
        readinessPort = port
        _status.value = EngineStatus(
            EnginePhase.READY,
            "${engine.displayName} 已就绪",
            port = port,
            engineId = engine.id,
            modelName = model.displayName,
        )
        port
    } }

    /**
     * Auto arena window, tuned for the smallest RSS that still streams at full
     * speed. Measurements on a 4 GB emulator (0.8B Q4, ctx 512):
     *   64 MiB -> peak RSS 183.6 MB, gen 1.07 s
     *    8 MiB -> peak RSS 129.2 MB, gen 1.11 s   (sweet spot)
     *    2 MiB -> peak RSS 126.8 MB, gen 2.15 s
     *    1 MiB -> peak RSS 130.7 MB, gen 3.48 s
     * Going below 8 MiB only buys noise-level RSS and costs 2-3x speed, so 8 MiB
     * is the floor for auto; bigger phones get a slightly larger window so a
     * small model can still fit entirely. The manual slider goes down to 1 MiB.
     */
    private fun autoArenaMiB(): Int {
        val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val info = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(info)
        val ramMiB = if (info.totalMem > 0) info.totalMem / (1024L * 1024L) else 4096L
        return when {
            ramMiB <= 6144 -> 8
            ramMiB <= 8192 -> 16
            ramMiB <= 12288 -> 32
            else -> 64
        }
    }

    /**
     * Resolve the KV cache type. "auto" picks by device RAM: f16 on 8 GB+,
     * q8_0 on 6 GB, q4_0 below that. Explicit f16/q8_0/q4_0 always wins.
     */
    private fun resolvedKvType(settings: AppSettings): String? {
        return when (settings.kvCacheType) {
            "f16", "q8_0", "q4_0" -> settings.kvCacheType
            else -> {
                val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                val info = ActivityManager.MemoryInfo()
                am?.getMemoryInfo(info)
                val ramMiB = if (info.totalMem > 0) info.totalMem / (1024L * 1024L) else 4096L
                when {
                    ramMiB >= 8192 -> "f16"
                    ramMiB >= 6144 -> "q8_0"
                    else -> "q4_0"
                }
            }
        }
    }

    private fun buildEngineArgs(
        engine: EngineSpec,
        model: ModelEntry,
        settings: AppSettings,
        host: String,
        port: Int,
        loadMode: String? = null,
        clusterArgs: List<String> = emptyList(),
    ): Pair<ArrayList<String>, HashMap<String, String>> {
        val args = ArrayList<String>()
        val env = HashMap<String, String>()
        when (engine.apiFlavor) {
            "llamacpp" -> {
                args += listOf(
                    "-m", model.path,
                    "-c", settings.effectiveContextLength.toString(),
                    "-t", settings.threads.toString(),
                    "-ub", settings.effectivePrefillBatch.toString(),
                    "--host", host,
                    "--port", port.toString(),
                    "--no-webui",
                )
                if (loadMode != null) args += listOf("--load-mode", loadMode)
                resolvedKvType(settings)?.let { args += listOf("-ctk", it, "-ctv", it) }
                if (settings.flashAttn != "auto") args += listOf("-fa", settings.flashAttn)
                model.visionTowerPath?.takeIf { it.isNotBlank() }?.let { tower ->
                    args += listOf("--mmproj", tower)
                }
                // Stock llama.cpp is built from a clean upstream checkout. It uses
                // normal mmap / full-model loading and has no diskinfer environment knobs.
            }
            else -> {
                args += listOf(
                    "--api-only",
                    "-m", model.path,
                    "-c", settings.effectiveContextLength.toString(),
                    "-ub", settings.effectivePrefillBatch.toString(),
                    "-t", settings.threads.toString(),
                    "--host", host,
                    "--port", port.toString(),
                )
                // Qwen4 35B (qwen4exp) needs the MoE fast path: without it the tiny
                // arena has to hold a whole 98-189 MiB expert tensor and the engine
                // aborts on the first MUL_MAT_ID node.
                val qwen4exp = model.arch.equals("qwen4exp", ignoreCase = true)
                if (settings.moe || qwen4exp) args += "--moe"
                val kvType = resolvedKvType(settings)
                kvType?.let { args += listOf("--kv-type", it) }
                // quantized V needs flash attention; never send "off" in that case
                val flash = when {
                    settings.flashAttn == "off" && kvType != null && kvType != "f16" -> "auto"
                    else -> settings.flashAttn
                }
                if (flash != "auto") args += listOf("--flash-attn", flash)
                var arenaMiB = when {
                    settings.lowMemoryMode -> 4
                    !settings.arenaAuto -> settings.arenaMiB
                    // Auto arena is deliberately small: tiny-chunked streaming keeps
                    // RSS low, and a larger window mostly buys prefetch, not speed,
                    // once the model no longer fits. Power users can still raise it.
                    else -> autoArenaMiB()
                }
                if (qwen4exp) {
                    // Qwen4 35B experimental caches (chosen in the load wizard):
                    // fixed dense weights pinned in the arena + per-layer hot experts
                    val pinMb = if (settings.qwen4PinMb > 0) settings.qwen4PinMb else 0
                    val hotMb = if (settings.qwen4HotMb > 0) settings.qwen4HotMb else 0
                    if (pinMb > 0) env["LLAMA_DISK_PIN_MB"] = pinMb.toString()
                    if (hotMb > 0) env["LLAMA_DISK_HOT_MB"] = hotMb.toString()
                    // the MoE fast path needs >= 32 MiB; pinned weights need their own room
                    arenaMiB = maxOf(arenaMiB, 32, if (pinMb > 0) pinMb + 128 else 0)
                }
                env["LLAMA_DISK_STREAM_MB"] = arenaMiB.toString()
                env["LLAMA_DISK_TINY_ARENA"] = "1"
                // explicit user control: 0 = buffered reads (page cache), 1 = O_DIRECT
                env["LLAMA_DISK_ODIRECT"] = if (settings.diskCache) "0" else "1"
            }
        }
        if (clusterArgs.isNotEmpty()) args += clusterArgs
        if (engine.extraArgs.isNotEmpty()) args += engine.extraArgs
        if (engine.extraEnv.isNotEmpty()) env.putAll(engine.extraEnv)
        return args to env
    }

    suspend fun startClusterWorker(
        engine: EngineSpec,
        model: ModelEntry,
        registry: EngineRegistry,
        settings: AppSettings,
        port: Int,
        split: Int,
        startLayer: Int = 0,
        endLayer: Int = split,
        nextHost: String = "",
        nextPort: Int = 0,
        extraEnv: Map<String, String> = emptyMap(),
    ): Int = serverMutex.withLock { withContext(Dispatchers.IO) {
        stop()
        val binary = File(registry.binaryPath(engine))
        if (!binary.isFile) throw IllegalStateException("missing engine binary ${binary.name}")
        val (args, env) = buildEngineArgs(
            engine, model, settings,
            host = "127.0.0.1",
            port = port,
            clusterArgs = buildList {
                add("--cluster-worker"); add(port.toString())
                add("--cluster-start"); add(startLayer.toString())
                add("--cluster-end"); add(endLayer.toString())
                add("--cluster-split"); add(split.toString())
                if (nextHost.isNotBlank() && nextPort > 0) {
                    add("--cluster-next"); add("$nextHost:$nextPort")
                }
            },
        )
        env.putAll(extraEnv)
        applyRemoteEnv(env, model, settings)
        val p = startEngineProcess(binary, args, env, "cluster-worker|${engine.id}|${model.id}|$port|$split|$startLayer|$endLayer|$nextHost:$nextPort")
        process = p
        runningKey = "cluster-worker"
        _status.value = EngineStatus(
            EnginePhase.STARTING,
            "副设备引擎启动中…",
            port = port,
            engineId = engine.id,
            modelName = model.displayName,
        )
        var ready = false
        for (i in 0 until 120) {
            if (!p.isAlive) break
            val tail = recentLogs(8)
            if (tail.contains("worker listening") || tail.contains("master connected")) {
                ready = true
                break
            }
            Thread.sleep(250)
        }
        if (!ready) {
            stop()
            throw IllegalStateException("副设备引擎没有进入监听状态\n" + recentLogs(12))
        }
        _status.value = EngineStatus(
            EnginePhase.READY,
            "副设备引擎已就绪，等待主设备",
            port = port,
            engineId = engine.id,
            modelName = model.displayName,
        )
        port
    } }

    private fun applyRemoteEnv(
        env: HashMap<String, String>,
        model: ModelEntry,
        settings: AppSettings,
    ) {
        val proxy = remoteProxy
        val remoteUrl = when {
            proxy != null && model.remoteShardUrls.isNotEmpty() -> proxy.urlPattern
            proxy != null -> proxy.url
            else -> model.remoteRangeUrl.takeIf { it.startsWith("http://", ignoreCase = true) }
                ?: return
        }
        env["LLAMA_DISK_REMOTE_URL"] = remoteUrl
        // Remote mode should actually stream instead of auto-allocating an arena
        // that fits the whole model; the sparse local file has no weights anyway.
        if (settings.arenaAuto) env["LLAMA_DISK_STREAM_MB"] = "32"
        android.util.Log.i("DiskEngine", "remote env $remoteUrl stream=${env["LLAMA_DISK_STREAM_MB"]}")
    }

    private fun startEngineProcess(
        binary: File,
        args: List<String>,
        env: Map<String, String>,
        key: String,
    ): Process {
        val pb = ProcessBuilder(listOf(binary.absolutePath) + args)
        pb.directory(binary.parentFile ?: appContext.filesDir)
        pb.environment().putAll(env)
        if (binary.absolutePath.contains("/files/engines/")) {
            // imported engines may ship shared libraries next to the binary
            pb.environment()["LD_LIBRARY_PATH"] = binary.parentFile?.absolutePath ?: ""
        }
        pb.redirectErrorStream(true)
        val p = pb.start()
        process = p
        if (RootManager.granted) {
            val childPid = runCatching {
                p.javaClass.getMethod("pid").invoke(p) as? Int
            }.getOrNull()
            if (childPid != null && childPid > 0) RootManager.protect(childPid)
            RootManager.protect(android.os.Process.myPid())
        }
        runningKey = key
        readerJob = scope.launch(Dispatchers.IO) {
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        synchronized(logs) {
                            logs.add(line)
                            if (logs.size > 400) logs.removeAt(0)
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return p
    }

    private suspend fun waitReady(process: Process, port: Int, host: String, timeoutMs: Long = 300_000): Boolean {
        val probeHost = if (host == "0.0.0.0") "127.0.0.1" else host
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!process.isAlive) return false
            val ok = runCatching { httpGet("http://$probeHost:$port/health", 1500) }.getOrDefault(false)
            if (ok) return true
            delay(250)
        }
        return false
    }

    private fun httpGet(url: String, timeoutMs: Int): Boolean {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            conn.inputStream.use { it.readBytes() }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            runCatching { conn.disconnect() }
        }
    }

    suspend fun streamChat(
        engine: EngineSpec,
        settings: AppSettings,
        history: List<ChatTurn>,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit = {},
        onProgress: (EngineProgress) -> Unit,
        onStart: () -> Unit = {},
        imageDataUrl: String? = null,
    ): GenerationStats = withContext(Dispatchers.IO) {
        cancelGenerationFlag = false
        val port = readinessPort
        if (port <= 0) throw IllegalStateException("engine is not ready")
        val startedAt = System.currentTimeMillis()
        var firstTokenAt = 0L
        val tokens = intArrayOf(0)
        var usageTokens = -1
        var stopped = false

        val requestBody: String
        val endpoint: String
        when {
            engine.apiFlavor == "llamacpp" && !settings.useChatTemplate -> {
                val prompt = buildString {
                    for (turn in history) {
                        append(turn.role)
                        append(": ")
                        append(turn.content)
                        append('\n')
                    }
                    if (!settings.thinking) append("/no_think")
                    append("assistant: ")
                }
                val body = JSONObject().apply {
                    put("prompt", prompt)
                    put("stream", true)
                    put("max_tokens", settings.effectiveMaxTokens)
                    put("temperature", if (settings.greedy) 0.0 else settings.temperature.toDouble())
                    put("top_k", settings.topK)
                    put("top_p", settings.topP.toDouble())
                    put("repeat_penalty", settings.repeatPenalty.toDouble())
                    put("repeat_last_n", settings.repeatLastN)
                    put("presence_penalty", settings.presencePenalty.toDouble())
                    put("frequency_penalty", settings.frequencyPenalty.toDouble())
                    put("seed", settings.seed)
                    put("stream_options", JSONObject().put("include_usage", true))
                }
                requestBody = body.toString()
                endpoint = "/completion"
            }
            else -> {
                val arr = JSONArray()
                val lastUserIndex = history.indexOfLast { it.role == "user" }
                history.forEachIndexed { idx, turn ->
                    val item = JSONObject().put("role", turn.role)
                    if (imageDataUrl != null && idx == lastUserIndex && turn.role == "user") {
                        val blocks = JSONArray()
                        blocks.put(JSONObject().put("type", "text").put("text", turn.content))
                        blocks.put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", imageDataUrl),
                            )
                        )
                        item.put("content", blocks)
                    } else {
                        item.put("content", turn.content)
                    }
                    arr.put(item)
                }
                val body = JSONObject().apply {
                    put("messages", arr)
                    put("stream", true)
                    put("max_tokens", settings.effectiveMaxTokens)
                    put("temperature", if (settings.greedy) 0.0 else settings.temperature.toDouble())
                    put("top_k", settings.topK)
                    put("top_p", settings.topP.toDouble())
                    put("repeat_penalty", settings.repeatPenalty.toDouble())
                    put("repeat_last_n", settings.repeatLastN)
                    put("presence_penalty", settings.presencePenalty.toDouble())
                    put("frequency_penalty", settings.frequencyPenalty.toDouble())
                    put("seed", settings.seed)
                    put("stream_options", JSONObject().put("include_usage", true))
                    if (engine.apiFlavor == "diskinfer") {
                        put("chat_template", settings.useChatTemplate)
                        put("enable_thinking", settings.thinking)
                    } else if (!settings.thinking) {
                        // llama-server forwards this to the model's jinja chat template
                        put("chat_template_kwargs", JSONObject().put("enable_thinking", false))
                    }
                }
                requestBody = body.toString()
                endpoint = "/v1/chat/completions"
            }
        }

        val conn = URL("http://127.0.0.1:$port$endpoint").openConnection() as HttpURLConnection
        activeConnection = conn
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 15_000
            conn.readTimeout = 0
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.outputStream.use { out: OutputStream ->
                out.write(requestBody.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.readBytes()?.toString(Charsets.UTF_8) }.getOrNull()
                throw IllegalStateException("HTTP $code ${err ?: ""}".trim())
            }
            onStart()
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (cancelGenerationFlag) {
                        stopped = true
                        break
                    }
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty()) continue
                    if (payload == "[DONE]") break
                    val obj = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        continue
                    }
                    if (obj.has("error")) {
                        throw IllegalStateException(obj.optJSONObject("error")?.optString("message") ?: "engine error")
                    }
                    val progressObj = obj.optJSONObject("x_diskinfer")
                    if (progressObj != null) {
                        onProgress(
                            EngineProgress(
                                layer = progressObj.optInt("layer", -1),
                                nLayer = progressObj.optInt("n_layer", 0),
                                phase = progressObj.optInt("phase", 0),
                                done = progressObj.optInt("done", 0),
                                total = progressObj.optInt("total", 0),
                                nGen = progressObj.optInt("n_gen", 0),
                                ppS = progressObj.optDouble("pp_s", 0.0),
                                genS = progressObj.optDouble("gen_s", 0.0),
                            )
                        )
                    }
                    val usage = obj.optJSONObject("usage")
                    if (usage != null) {
                        usageTokens = usage.optInt("completion_tokens", usageTokens)
                    }
                    val reasoning = extractReasoning(obj)
                    if (!reasoning.isNullOrEmpty()) {
                        if (firstTokenAt == 0L) firstTokenAt = System.currentTimeMillis()
                        tokens[0] += 1
                        onReasoning(reasoning)
                    }
                    val delta = extractDelta(obj)
                    if (!delta.isNullOrEmpty()) {
                        if (firstTokenAt == 0L) firstTokenAt = System.currentTimeMillis()
                        tokens[0] += 1
                        onDelta(delta)
                    }
                }
            }
            conn.inputStream?.close()
        } catch (e: Exception) {
            if (cancelGenerationFlag) {
                stopped = true
            } else {
                throw e
            }
        } finally {
            activeConnection = null
            activeConnection = null
            runCatching { conn.disconnect() }
        }
        stopped = stopped || cancelGenerationFlag
        val elapsed = System.currentTimeMillis() - startedAt
        val totalTokens = if (usageTokens > 0) usageTokens else tokens[0]
        GenerationStats(
            tokens = totalTokens,
            elapsedMs = elapsed,
            firstTokenMs = if (firstTokenAt > 0) firstTokenAt - startedAt else elapsed,
            stopped = stopped,
        )
    }

    private fun extractReasoning(obj: JSONObject): String? {
        val choices = obj.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val choice = choices.optJSONObject(0) ?: return null
        val d = choice.optJSONObject("delta") ?: return null
        (d.opt("reasoning_content") as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        (d.opt("reasoning") as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }

    private fun extractDelta(obj: JSONObject): String? {
        // llama-server's /completion stream puts the token at the top level
        // ("content"), unlike the /v1/chat/completions choices[].delta shape.
        (obj.opt("content") as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        val choices = obj.optJSONArray("choices") ?: return null
        if (choices.length() == 0) return null
        val choice = choices.optJSONObject(0) ?: return null
        choice.optJSONObject("delta")?.let { d ->
            // JSON null turns into the literal "null" with optString, which some
            // llama-server builds put into the first delta chunk
            (d.opt("content") as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        (choice.opt("text") as? String)?.takeIf { it.isNotEmpty() }?.let { return it }
        return null
    }
}
