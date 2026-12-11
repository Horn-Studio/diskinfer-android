package com.hornstudio.diskinfer.minimal

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.hornstudio.diskinfer.R
import com.hornstudio.diskinfer.data.AppSettings
import com.hornstudio.diskinfer.data.EngineMemory
import com.hornstudio.diskinfer.data.ModelEntry
import com.hornstudio.diskinfer.data.SettingsStore
import com.hornstudio.diskinfer.data.SystemMonitor
import com.hornstudio.diskinfer.data.SystemStats
import com.hornstudio.diskinfer.engine.ChatTurn
import com.hornstudio.diskinfer.engine.EngineController
import com.hornstudio.diskinfer.engine.EngineMetrics
import com.hornstudio.diskinfer.engine.EnginePhase
import com.hornstudio.diskinfer.engine.EngineProgress
import com.hornstudio.diskinfer.engine.EngineRegistry
import com.hornstudio.diskinfer.engine.EngineSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 极简聊天界面：运行在独立的 :minimal 进程里，只用 framework View（没有
 * Compose / Material3），自己启动并持有推理引擎进程。主 Activity 在把模型
 * 信息传进来之后会被关闭并杀掉，只留下这个轻量进程和引擎。
 *
 * 功能：流式聊天、层进度、生成速度、CPU/磁盘读速/内存状态、历史持久化。
 */
class MinimalChatActivity : Activity() {
    companion object {
        const val EXTRA_MODEL_JSON = "model_json"
        const val EXTRA_ENGINE_ID = "engine_id"
        private const val HISTORY_FILE = "minimal_chat.json"
        private const val MAX_HISTORY_TURNS = 60
    }

    private data class Msg(val role: String, val text: String)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())

    private lateinit var settingsStore: SettingsStore
    private lateinit var settings: AppSettings
    private lateinit var registry: EngineRegistry
    private lateinit var engine: EngineSpec
    private lateinit var model: ModelEntry
    private lateinit var controller: EngineController
    private lateinit var systemMonitor: SystemMonitor

    private lateinit var tvModel: TextView
    private lateinit var tvEngine: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvMessages: TextView
    private lateinit var scrollMessages: ScrollView
    private lateinit var etInput: EditText
    private lateinit var btnSend: Button

    private var port = 0
    private var engineReady = false
    private var engineStarting = false
    private var engineError: String? = null
    private var engineStatusText = "引擎未启动"

    private var generating = false
    private var progress: EngineProgress? = null
    private var genStartedAt = 0L
    private var genTokens = 0
    private var assistantBuf: StringBuilder? = null
    private var lastError: String? = null

    private var liveStats: SystemStats = SystemStats()
    private var liveMemory: EngineMemory? = null
    private var liveReadMiBs: Double? = null
    private var lastDiskBytes = -1L
    private var lastDiskAt = 0L

    private val history = mutableListOf<ChatTurn>()
    private val messages = mutableListOf<Msg>()

    override fun onCreate(savedInstanceState: Bundle?) {
        android.util.Log.i("MinimalChat", "onCreate: model=${intent.getStringExtra(EXTRA_MODEL_JSON)?.take(80)}")
        settingsStore = SettingsStore(this)
        settings = settingsStore.load()

        val engineId = intent.getStringExtra(EXTRA_ENGINE_ID) ?: settings.engineId
        val modelJson = intent.getStringExtra(EXTRA_MODEL_JSON)
        if (modelJson.isNullOrBlank()) {
            Toast.makeText(this, "缺少模型信息", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        model = runCatching { ModelEntry.fromJson(JSONObject(modelJson)) }.getOrNull() ?: run {
            Toast.makeText(this, "模型信息解析失败", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        registry = EngineRegistry(this)
        engine = registry.engines.firstOrNull { it.id == engineId }
            ?: registry.engines.firstOrNull { it.available }
            ?: run {
                Toast.makeText(this, "没有可用的推理引擎", Toast.LENGTH_LONG).show()
                finish()
                return
            }

        setTheme(if (isDarkTheme()) R.style.Theme_Diskinfer_Minimal_Dark else R.style.Theme_Diskinfer_Minimal)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_minimal_chat)

        tvModel = findViewById(R.id.tvModel)
        tvEngine = findViewById(R.id.tvEngine)
        tvStatus = findViewById(R.id.tvStatus)
        tvMessages = findViewById(R.id.tvMessages)
        scrollMessages = findViewById(R.id.scrollMessages)
        etInput = findViewById(R.id.etInput)
        btnSend = findViewById(R.id.btnSend)

        tvModel.text = model.displayName
        tvEngine.text = "${engine.displayName} ${engine.version}"

        if (settings.keepScreenOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        controller = EngineController(applicationContext, scope)
        systemMonitor = SystemMonitor(this)

        findViewById<Button>(R.id.btnExit).setOnClickListener { exitToPrevious() }
        btnSend.setOnClickListener {
            if (generating) {
                controller.cancelGeneration()
            } else {
                sendMessage()
            }
        }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendMessage()
                true
            } else {
                false
            }
        }
        tvStatus.setOnClickListener {
            if (!engineReady && !engineStarting) startEngine()
        }
        etInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = updateButtons()
        })

        loadHistory()
        renderMessages()
        renderStatus()
        updateButtons()
        startEngine()
        startTicker()
    }

    private fun isDarkTheme(): Boolean = when (settings.themeMode) {
        "dark" -> true
        "light" -> false
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun startEngine() {
        if (engineStarting || engineReady) return
        engineStarting = true
        android.util.Log.i("MinimalChat", "startEngine: engine=${engine.id} binary=${engine.binaryPath} path=${model.path} ctx=${settings.effectiveContextLength} port=${settings.apiPort}")
        engineError = null
        engineStatusText = "启动引擎…"
        renderStatus()
        updateButtons()
        scope.launch {
            try {
                val p = withContext(Dispatchers.IO) {
                    controller.ensureServer(engine, model, registry, settings)
                }
                port = p
                engineReady = true
                engineStatusText = "就绪"
                android.util.Log.i("MinimalChat", "engine ready port=$p pid=${controller.enginePid()} alive=${controller.status.value.phase}")
                tvEngine.text = "${engine.displayName} ${engine.version}"
            } catch (t: Throwable) {
                android.util.Log.e("MinimalChat", "ensureServer failed: ${t.message}", t)
                android.util.Log.e("MinimalChat", "engine logs:\n" + controller.recentLogs(40))
                engineError = (t.message ?: "引擎启动失败") + "\n" + controller.recentLogs(6)
                engineStatusText = "引擎未启动"
            } finally {
                engineStarting = false
                renderStatus()
                renderMessages()
                updateButtons()
            }
        }
    }

    private fun startTicker() {
        scope.launch {
            while (isActive) {
                delay(1000)
                val pid = runCatching { controller.enginePid() }.getOrNull()
                val p = port
                val (stats, mem) = withContext(Dispatchers.IO) {
                    val s = runCatching { systemMonitor.sample(listOfNotNull(pid)) }.getOrDefault(SystemStats())
                    val m = if (engineReady && p > 0) {
                        runCatching { EngineMetrics.fetch(p) }.getOrNull()
                    } else {
                        null
                    }
                    s to m
                }
                liveStats = stats
                liveMemory = mem
                if (mem != null) {
                    val now = System.currentTimeMillis()
                    if (lastDiskBytes >= 0 && mem.diskReadBytes >= lastDiskBytes && now > lastDiskAt) {
                        val dt = (now - lastDiskAt).coerceAtLeast(200L)
                        liveReadMiBs = (mem.diskReadBytes - lastDiskBytes) / 1048576.0 / (dt / 1000.0)
                    } else {
                        liveReadMiBs = 0.0
                    }
                    lastDiskBytes = mem.diskReadBytes
                    lastDiskAt = now
                } else {
                    liveReadMiBs = null
                    lastDiskBytes = -1L
                }
                if (!engineReady) {
                    engineStatusText = controller.status.value.message
                } else {
                    val pid = runCatching { controller.enginePid() }.getOrNull()
                    if (pid == null) {
                        android.util.Log.w("MinimalChat", "engineReady but no engine process; status=${controller.status.value.phase} logs=${controller.recentLogs(8)}")
                    }
                }
                renderStatus()
            }
        }
    }

    private fun sendMessage() {
        val text = etInput.text.toString().trim()
        if (text.isEmpty() || generating || !engineReady) return
        hideKeyboard()
        etInput.setText("")

        history.add(ChatTurn("user", text))
        messages.add(Msg("user", text))
        assistantBuf = StringBuilder()
        generating = true
        progress = null
        genStartedAt = 0L
        genTokens = 0
        lastError = null
        renderMessages()
        renderStatus()
        updateButtons()

        val sent = history.toList()
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    controller.streamChat(
                        engine = engine,
                        settings = settings,
                        history = sent,
                        onDelta = { delta -> main.post { assistantBuf?.append(delta); renderMessages() } },
                        onReasoning = { delta -> main.post { assistantBuf?.append(delta); renderMessages() } },
                        onProgress = { p ->
                            main.post {
                                progress = p
                                genTokens = p.nGen
                                renderStatus()
                            }
                        },
                        onStart = { main.post { genStartedAt = System.currentTimeMillis() } },
                    )
                }
                main.post { finishGeneration(null) }
            } catch (t: Throwable) {
                main.post { finishGeneration(t) }
            }
        }
    }

    private fun finishGeneration(error: Throwable?) {
        if (!generating) return
        generating = false
        val buf = assistantBuf?.toString().orEmpty()
        if (buf.isNotEmpty()) {
            history.add(ChatTurn("assistant", buf))
            messages.add(Msg("assistant", buf))
        }
        assistantBuf = null
        progress = null
        if (error != null) {
            lastError = error.message ?: "生成失败"
        }
        saveHistory()
        renderMessages()
        renderStatus()
        updateButtons()
    }

    private fun renderMessages() {
        val sb = StringBuilder()
        for (m in messages) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append(if (m.role == "user") "你：" else "AI：")
            sb.append(m.text)
        }
        val live = assistantBuf?.toString().orEmpty()
        if (live.isNotEmpty()) {
            if (sb.isNotEmpty()) sb.append("\n\n")
            sb.append("AI：").append(live)
        }
        if (sb.isEmpty()) {
            sb.append(if (engineReady) "输入文字开始对话" else "正在启动引擎…")
        }
        tvMessages.text = sb.toString()
        scrollMessages.post { scrollMessages.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderStatus() {
        val lines = ArrayList<String>(3)
        val state = when {
            lastError != null -> lastError!!
            engineError != null -> engineError!!
            !engineReady -> engineStatusText
            generating -> {
                val p = progress
                val layer = if (p != null && p.layer >= 0 && p.nLayer > 0) {
                    "第 ${(p.layer + 1).coerceAtMost(p.nLayer)}/${p.nLayer} 层 · "
                } else {
                    ""
                }
                val elapsed = if (genStartedAt > 0) (System.currentTimeMillis() - genStartedAt) / 1000.0 else 0.0
                val tps = if (elapsed > 0.5 && genTokens > 0) genTokens / elapsed else 0.0
                String.format(
                    Locale.US, "%s生成中 · %d tok · %.0fs · %.1f t/s",
                    layer, genTokens, elapsed, tps,
                )
            }
            else -> "就绪"
        }
        lines.add(state)

        val s = liveStats
        val cpu = s.cpuPercent?.let { String.format(Locale.US, "%.0f%%", it) } ?: "—"
        val read = liveReadMiBs?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
        val app = s.appPssMiB?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
        val eng = s.engineRssMiB?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
        lines.add(
            String.format(
                Locale.US, "CPU %s · 读 %s MB/s · 应用 %sM · 引擎 %sM · 可用 %.0fM",
                cpu, read, app, eng, s.memAvailMiB,
            )
        )

        val m = liveMemory
        if (m != null) {
            val detail = StringBuilder()
            detail.append("池 ").append(String.format(Locale.US, "%.1f", m.arenaMiB))
            detail.append(" · 词表 ").append(String.format(Locale.US, "%.1f", m.vocabMiB))
            if (m.active) {
                detail.append(" · KV ").append(String.format(Locale.US, "%.1f", m.kvMiB))
                if (m.probeOk) {
                    detail.append(" · 运行 ").append(String.format(Locale.US, "%.1f", m.runtimeMiB))
                }
            }
            detail.append(" · 峰值 ").append(String.format(Locale.US, "%.1f", m.peakMiB)).append(" MiB")
            lines.add(detail.toString())
        }
        tvStatus.text = lines.joinToString("\n")
    }

    private fun updateButtons() {
        btnSend.text = if (generating) "停止" else "发送"
        btnSend.isEnabled = generating || (engineReady && etInput.text.toString().isNotBlank())
        etInput.isEnabled = engineReady && !generating
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(etInput.windowToken, 0)
    }

    private fun exitToPrevious() {
        // 退出时先停引擎，再回到正常主界面；最后把 :minimal 进程也释放掉。
        runCatching { controller.stop() }
        runCatching {
            startActivity(
                Intent(this, com.hornstudio.diskinfer.MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            )
        }
        finish()
        main.postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 800)
    }

    override fun onBackPressed() {
        exitToPrevious()
    }

    private fun historyFile(): File = File(filesDir, HISTORY_FILE)

    private fun loadHistory() {
        val file = historyFile()
        if (!file.isFile) return
        runCatching {
            val arr = JSONArray(file.readText())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val role = o.optString("role")
                val content = o.optString("content")
                if (role != "user" && role != "assistant") continue
                if (content.isBlank()) continue
                history.add(ChatTurn(role, content))
                messages.add(Msg(role, content))
            }
        }
        while (history.size > MAX_HISTORY_TURNS) history.removeAt(0)
        while (messages.size > MAX_HISTORY_TURNS) messages.removeAt(0)
    }

    private fun saveHistory() {
        runCatching {
            val arr = JSONArray()
            for (turn in history.takeLast(MAX_HISTORY_TURNS)) {
                arr.put(JSONObject().put("role", turn.role).put("content", turn.content))
            }
            historyFile().writeText(arr.toString())
        }
    }

    override fun onPause() {
        super.onPause()
        saveHistory()
    }

    override fun onDestroy() {
        android.util.Log.i("MinimalChat", "onDestroy: isFinishing=$isFinishing")
        saveHistory()
        scope.cancel()
        runCatching { controller.stop() }
        super.onDestroy()
    }
}
