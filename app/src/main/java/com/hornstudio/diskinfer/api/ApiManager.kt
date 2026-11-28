package com.hornstudio.diskinfer.api

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.hornstudio.diskinfer.data.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.BindException
import java.util.UUID

/**
 * State holder for the API relay.  Owns the persisted configuration, the
 * model probes, the running [RelayServer] and the Compose state consumed by
 * [com.hornstudio.diskinfer.ui.ApiManagerScreen].
 *
 * A single instance per process is shared with [ApiRelayService] so that the
 * UI and the foreground host always agree on the running server.
 */
class ApiManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val store = ApiManagerStore(appContext)
    private val settingsStore = SettingsStore(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val defaults: ApiRelayConfig = ApiRelayConfig.default(
        runCatching { settingsStore.load().apiPort }.getOrDefault(4000)
    )

    /** persisted sources / exposure / keys */
    var config: ApiRelayConfig by mutableStateOf(store.load(defaults))
        private set

    /** live server status */
    var status: ApiRelayStatus by mutableStateOf(
        ApiRelayStatus(
            port = config.port,
            lan = config.lan,
            modelCount = config.exposed.size,
            activeKeyCount = config.activeKeyCount,
            foregroundServiceDeclared = serviceDeclared(),
        )
    )
        private set

    var localProbe: ApiSourceProbe by mutableStateOf(ApiSourceProbe())
        private set

    var externalProbe: ApiSourceProbe by mutableStateOf(ApiSourceProbe())
        private set

    /** engine API port/enabled, used to prefill and validate the local source */
    var engineHint: ApiEngineHint by mutableStateOf(ApiEngineHint())
        private set

    /** transient message shown at the top of the screen */
    var banner: String? by mutableStateOf(null)
        private set

    private var relay: RelayServer? = null
    private var statusListener: ((ApiRelayStatus) -> Unit)? = null
    private var startToken = 0
    private var serviceWatchToken = 0
    private var lastUsagePersist = 0L

    init {
        refreshEngineHint()
    }

    // -------------------------------------------------------------- config ui

    fun setPort(port: Int) {
        if (port !in API_RELAY_MIN_PORT..API_RELAY_MAX_PORT) {
            banner = "端口需要在 $API_RELAY_MIN_PORT-$API_RELAY_MAX_PORT 之间"
            return
        }
        if (status.running || status.starting) {
            banner = "中继运行中，请先停止服务再修改端口"
            return
        }
        if (port == config.port) return
        applyConfig(config.copy(port = port))
    }

    fun setLan(enabled: Boolean) {
        if (status.running || status.starting) {
            banner = "中继运行中，请先停止服务再修改绑定地址"
            return
        }
        if (enabled == config.lan) return
        applyConfig(config.copy(lan = enabled))
    }

    fun setLocalBaseUrl(raw: String): Boolean {
        val normalized = ApiUrls.normalizeBaseUrl(raw)
        if (normalized == null) {
            banner = "接口地址无效：需要 http:// 或 https:// 开头，例如 http://127.0.0.1:4000/v1"
            return false
        }
        if (normalized != config.localBaseUrl) {
            applyConfig(config.copy(localBaseUrl = normalized))
            localProbe = ApiSourceProbe()
        }
        return true
    }

    /** save external base url + provider key together (empty url clears it) */
    fun saveExternal(baseUrl: String, apiKey: String): Boolean {
        val trimmedKey = apiKey.trim()
        if (baseUrl.isBlank()) {
            if (config.externalBaseUrl.isNotEmpty() || config.externalApiKey != trimmedKey) {
                applyConfig(config.copy(externalBaseUrl = "", externalApiKey = trimmedKey))
                externalProbe = ApiSourceProbe()
            }
            return true
        }
        val normalized = ApiUrls.normalizeBaseUrl(baseUrl)
        if (normalized == null) {
            banner = "外部接口地址无效：需要 http:// 或 https:// 开头，例如 https://api.openai.com"
            return false
        }
        if (normalized != config.externalBaseUrl || trimmedKey != config.externalApiKey) {
            applyConfig(config.copy(externalBaseUrl = normalized, externalApiKey = trimmedKey))
            externalProbe = ApiSourceProbe()
        }
        return true
    }

    fun syncLocalPort(): Boolean {
        refreshEngineHint()
        return setLocalBaseUrl(engineHint.baseUrl)
    }

    fun toggleExposed(kind: ApiSourceKind, modelId: String, displayName: String) {
        val id = modelId.trim()
        if (!ApiUrls.isValidModelId(id)) {
            banner = "模型 id 无效"
            return
        }
        val existing = config.exposed.firstOrNull { it.source == kind && it.id == id }
        if (existing != null) {
            applyConfig(config.copy(exposed = config.exposed - existing))
            return
        }
        val conflict = config.exposed.firstOrNull { it.id == id }
        if (conflict != null) {
            banner = "模型 id「$id」已经被${conflict.source.title}占用"
            return
        }
        val entry = ExposedModel(
            id = id,
            displayName = displayName.trim().ifBlank { id },
            source = kind,
            custom = false,
            addedAt = System.currentTimeMillis(),
        )
        applyConfig(config.copy(exposed = config.exposed + entry))
    }

    fun addCustomModel(kind: ApiSourceKind, modelId: String): Boolean {
        val id = modelId.trim()
        if (!ApiUrls.isValidModelId(id)) {
            banner = "请输入有效的模型 id（1-120 个字符）"
            return false
        }
        if (config.exposed.any { it.source == kind && it.id == id }) {
            banner = "模型 id「$id」已经添加"
            return false
        }
        val conflict = config.exposed.firstOrNull { it.id == id }
        if (conflict != null) {
            banner = "模型 id「$id」已经被${conflict.source.title}占用"
            return false
        }
        val entry = ExposedModel(
            id = id,
            displayName = id,
            source = kind,
            custom = true,
            addedAt = System.currentTimeMillis(),
        )
        applyConfig(config.copy(exposed = config.exposed + entry))
        return true
    }

    fun removeExposed(kind: ApiSourceKind, modelId: String) {
        val next = config.exposed.filterNot { it.source == kind && it.id == modelId }
        if (next.size != config.exposed.size) {
            applyConfig(config.copy(exposed = next))
        }
    }

    fun clearExposed(kind: ApiSourceKind) {
        val next = config.exposed.filterNot { it.source == kind }
        if (next.size != config.exposed.size) {
            applyConfig(config.copy(exposed = next))
        }
    }

    // ------------------------------------------------------------------- keys

    /** creates a GENERATING key immediately, then flips it to READY */
    fun generateKey(name: String): String {
        val cleanName = name.trim().ifBlank { "密钥 ${config.keys.size + 1}" }
        val entry = ApiKeyEntry(
            id = UUID.randomUUID().toString(),
            name = cleanName,
            secret = ApiTokens.newSecret(),
            status = ApiKeyStatus.GENERATING,
            createdAt = System.currentTimeMillis(),
        )
        applyConfig(config.copy(keys = config.keys + entry))
        scope.launch {
            delay(750)
            val keys = config.keys.map {
                if (it.id == entry.id && it.status == ApiKeyStatus.GENERATING) {
                    it.copy(status = ApiKeyStatus.READY)
                } else {
                    it
                }
            }
            applyConfig(config.copy(keys = keys))
        }
        return entry.id
    }

    fun revokeKey(id: String) {
        val keys = config.keys.map {
            if (it.id == id && it.status != ApiKeyStatus.REVOKED) {
                it.copy(status = ApiKeyStatus.REVOKED)
            } else {
                it
            }
        }
        applyConfig(config.copy(keys = keys))
    }

    fun deleteKey(id: String) {
        val keys = config.keys.filterNot { it.id == id }
        if (keys.size != config.keys.size) {
            applyConfig(config.copy(keys = keys))
        }
    }

    fun firstReadyKey(): ApiKeyEntry? =
        config.keys.firstOrNull { it.status == ApiKeyStatus.READY }

    // --------------------------------------------------------------- upstream

    fun refreshSource(kind: ApiSourceKind) {
        if (probeOf(kind).loading) return
        val source = sourceOf(config, kind)
        if (source.baseUrl.isBlank()) {
            setProbe(kind, ApiSourceProbe(error = "请先填写并保存接口地址"))
            return
        }
        setProbe(kind, probeOf(kind).copy(loading = true, error = null))
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { ApiUpstream.listModels(source) }
            }
            val error = result.exceptionOrNull()?.let { friendlyUpstreamError(it, kind) }
            setProbe(
                kind,
                ApiSourceProbe(
                    loading = false,
                    models = result.getOrDefault(emptyList()),
                    error = error,
                    checkedAt = System.currentTimeMillis(),
                ),
            )
            if (kind == ApiSourceKind.LOCAL) refreshEngineHint()
        }
    }

    fun refreshEngineHint() {
        engineHint = runCatching {
            val settings = settingsStore.load()
            ApiEngineHint(
                port = settings.apiPort,
                apiEnabled = settings.apiEnabled,
                baseUrl = "http://127.0.0.1:${settings.apiPort}/v1",
            )
        }.getOrDefault(ApiEngineHint())
    }

    // ------------------------------------------------------------ relay server

    fun startRelay() {
        if (status.running || status.starting) return
        refreshEngineHint()
        if (!serviceDeclared()) {
            startInternal(
                hostedByService = false,
                warning = "未在 AndroidManifest.xml 注册 ApiRelayService：当前使用应用内托管，" +
                    "退出应用后中继会停止。按 docs/api-manager-handoff.md 注册服务即可后台常驻。",
            )
            return
        }
        val token = ++serviceWatchToken
        publishStatus(
            status.copy(
                running = false,
                starting = true,
                port = config.port,
                lan = config.lan,
                lastError = null,
                warning = null,
                hostedByForegroundService = true,
                foregroundServiceDeclared = true,
                requests = 0,
                lastRequestAt = 0,
                startedAt = 0,
                modelCount = config.exposed.size,
                activeKeyCount = config.activeKeyCount,
            )
        )
        val launched = runCatching {
            ContextCompat.startForegroundService(
                appContext,
                Intent(appContext, ApiRelayService::class.java).setAction(ApiRelayService.ACTION_START),
            )
        }.isSuccess
        if (!launched) {
            startInternal(false, "前台服务启动失败，已改用应用内托管")
            return
        }
        scope.launch {
            delay(6_000)
            if (serviceWatchToken == token && relay == null && status.starting) {
                startInternal(
                    hostedByService = false,
                    warning = "前台服务 6 秒内没有启动中继，已改用应用内托管。" +
                        "请检查 Manifest 服务注册与 FOREGROUND_SERVICE 权限。",
                )
            }
        }
    }

    fun stopRelay() {
        serviceWatchToken++
        val hosted = status.hostedByForegroundService
        stopServerInternal()
        if (hosted) {
            runCatching { appContext.stopService(Intent(appContext, ApiRelayService::class.java)) }
        }
    }

    fun clearBanner() {
        banner = null
    }

    // ----------------------------------------------------------- service hooks

    fun setStatusListener(listener: ((ApiRelayStatus) -> Unit)?) {
        statusListener = listener
    }

    /** called by [ApiRelayService] after startForeground succeeded */
    fun startFromService() {
        main.post {
            if (relay == null) {
                // ignore a late service callback after the user pressed stop
                if (status.starting || status.hostedByForegroundService) {
                    startInternal(hostedByService = true)
                }
            } else {
                publishStatus(
                    status.copy(
                        running = true,
                        starting = false,
                        hostedByForegroundService = true,
                    )
                )
            }
        }
    }

    /** called by [ApiRelayService] when startForeground itself failed */
    fun onServiceFailure(message: String) {
        main.post {
            if (relay == null && status.starting) {
                serviceWatchToken++
                publishStatus(status.copy(starting = false, hostedByForegroundService = false))
                startInternal(
                    hostedByService = false,
                    warning = "$message；已改用应用内托管，退出应用后中继会停止",
                )
            }
        }
    }

    /** called from ApiRelayService.onDestroy */
    fun onServiceDestroyed() {
        main.post {
            if (status.hostedByForegroundService) {
                stopServerInternal()
            }
            statusListener = null
        }
    }

    // ---------------------------------------------------------------- internal

    private fun applyConfig(next: ApiRelayConfig) {
        config = next
        store.save(next)
        val busy = status.running || status.starting
        publishStatus(
            status.copy(
                port = if (busy) status.port else next.port,
                lan = if (busy) status.lan else next.lan,
                modelCount = next.exposed.size,
                activeKeyCount = next.activeKeyCount,
            )
        )
    }

    private fun publishStatus(next: ApiRelayStatus) {
        status = next
        statusListener?.let { listener -> runCatching { listener(next) } }
    }

    private fun startInternal(hostedByService: Boolean, warning: String? = null) {
        if (relay != null) {
            publishStatus(
                status.copy(
                    running = true,
                    starting = false,
                    hostedByForegroundService = hostedByService || status.hostedByForegroundService,
                )
            )
            return
        }
        val cfg = config
        val token = ++startToken
        publishStatus(
            status.copy(
                running = false,
                starting = true,
                port = cfg.port,
                lan = cfg.lan,
                lastError = null,
                warning = warning,
                hostedByForegroundService = hostedByService,
                foregroundServiceDeclared = serviceDeclared(),
                requests = 0,
                lastRequestAt = 0,
                startedAt = 0,
                modelCount = cfg.exposed.size,
                activeKeyCount = cfg.activeKeyCount,
            )
        )
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    RelayServer(
                        snapshotProvider = { store.snapshot() },
                        onEvent = { event -> onRelayEvent(event) },
                    ).also { it.start(cfg.port, cfg.lan) }
                }
            }
            if (token != startToken) {
                result.getOrNull()?.stop()
                return@launch
            }
            result.onSuccess { server ->
                relay = server
                publishStatus(
                    status.copy(
                        running = true,
                        starting = false,
                        port = cfg.port,
                        lan = cfg.lan,
                        startedAt = System.currentTimeMillis(),
                        lastError = null,
                    )
                )
            }.onFailure { t ->
                relay = null
                val wasServiceHosted = status.hostedByForegroundService
                publishStatus(
                    status.copy(
                        running = false,
                        starting = false,
                        hostedByForegroundService = false,
                        lastError = bindErrorMessage(t, cfg.port),
                    )
                )
                if (wasServiceHosted) {
                    runCatching {
                        appContext.stopService(Intent(appContext, ApiRelayService::class.java))
                    }
                }
            }
        }
    }

    private fun stopServerInternal() {
        val server = relay
        relay = null
        startToken++
        runCatching { server?.stop() }
        // flush key usage counters
        runCatching { store.save(config) }
        lastUsagePersist = System.currentTimeMillis()
        publishStatus(
            status.copy(
                running = false,
                starting = false,
                port = config.port,
                lan = config.lan,
                hostedByForegroundService = false,
                startedAt = 0L,
            )
        )
    }

    private fun onRelayEvent(event: RelayEvent) {
        main.post { handleRelayEvent(event) }
    }

    private fun handleRelayEvent(event: RelayEvent) {
        when (event) {
            is RelayEvent.RequestServed -> {
                publishStatus(
                    status.copy(
                        requests = status.requests + 1,
                        lastRequestAt = System.currentTimeMillis(),
                        lastModel = event.model ?: status.lastModel,
                    )
                )
                event.keyId?.let { recordKeyUse(it) }
            }

            is RelayEvent.Failure -> {
                publishStatus(status.copy(lastError = event.message))
            }

            RelayEvent.Started, RelayEvent.Stopped -> Unit
        }
    }

    private fun recordKeyUse(keyId: String) {
        val now = System.currentTimeMillis()
        val keys = config.keys.map {
            if (it.id == keyId) {
                it.copy(requests = it.requests + 1, lastUsedAt = now)
            } else {
                it
            }
        }
        config = config.copy(keys = keys)
        if (now - lastUsagePersist > 5_000L) {
            lastUsagePersist = now
            runCatching { store.save(config) }
        }
    }

    private fun serviceDeclared(): Boolean = runCatching {
        appContext.packageManager.resolveService(
            Intent(appContext, ApiRelayService::class.java),
            0,
        ) != null
    }.getOrDefault(false)

    private fun bindErrorMessage(t: Throwable, port: Int): String = when (t) {
        is BindException ->
            "端口 $port 已被占用，请换一个端口（本机引擎或另一个服务可能正在使用）"
        is SecurityException ->
            "没有绑定端口的权限：${t.message.orEmpty()}"
        else ->
            "中继启动失败：${t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName}"
    }

    private fun probeOf(kind: ApiSourceKind): ApiSourceProbe =
        if (kind == ApiSourceKind.LOCAL) localProbe else externalProbe

    private fun setProbe(kind: ApiSourceKind, probe: ApiSourceProbe) {
        if (kind == ApiSourceKind.LOCAL) {
            localProbe = probe
        } else {
            externalProbe = probe
        }
    }

    private fun sourceOf(config: ApiRelayConfig, kind: ApiSourceKind): RelaySource =
        when (kind) {
            ApiSourceKind.LOCAL -> RelaySource(
                baseUrl = ApiUrls.normalizeBaseUrl(config.localBaseUrl).orEmpty(),
                apiKey = "",
            )

            ApiSourceKind.EXTERNAL -> RelaySource(
                baseUrl = ApiUrls.normalizeBaseUrl(config.externalBaseUrl).orEmpty(),
                apiKey = config.externalApiKey.trim(),
            )
        }

    private fun friendlyUpstreamError(t: Throwable, kind: ApiSourceKind): String {
        val raw = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
        return when (t) {
            is java.net.ConnectException ->
                if (kind == ApiSourceKind.LOCAL) {
                    "连接被拒绝：本机引擎 API 未启动。请到「设置 → API 服务」开启，" +
                        "或先加载模型（引擎端口 ${engineHint.port}）"
                } else {
                    "连接被拒绝：请检查外部 API 地址与端口"
                }

            is java.net.SocketTimeoutException -> "请求超时：上游没有在限定时间内响应"
            is java.net.UnknownHostException -> "域名解析失败：${t.message.orEmpty()}"
            is SecurityException -> "网络权限被拒绝：${t.message.orEmpty()}"
            else -> raw
        }
    }

    companion object {
        @Volatile
        private var instance: ApiManager? = null

        fun get(context: Context): ApiManager = instance ?: synchronized(this) {
            instance ?: ApiManager(context.applicationContext).also { instance = it }
        }
    }
}
