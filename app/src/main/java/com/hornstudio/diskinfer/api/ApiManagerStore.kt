package com.hornstudio.diskinfer.api

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * Persists the API manager configuration as JSON in the app private directory
 * (filesDir/api_manager.json).  The same singleton instance is shared by the
 * UI and the relay service, so [snapshot] is safe to call from server threads.
 */
internal class ApiManagerStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, "api_manager.json")

    @Volatile
    private var cached: ApiRelayConfig? = null

    @Synchronized
    fun load(defaults: ApiRelayConfig): ApiRelayConfig {
        cached?.let { return it }
        val loaded = runCatching {
            if (!file.isFile) null else ApiRelayConfig.fromJson(JSONObject(file.readText()))
        }.getOrNull()
        val config = (loaded ?: defaults).sanitized()
        cached = config
        return config
    }

    @Synchronized
    fun save(config: ApiRelayConfig) {
        // publish to serving threads before touching the disk
        cached = config
        runCatching {
            val parent = file.parentFile ?: return@runCatching
            if (!parent.isDirectory) parent.mkdirs()
            val json = config.toJson().toString(2)
            val tmp = File(parent, file.name + ".tmp")
            if (tmp.exists()) tmp.delete()
            tmp.writeText(json)
            if (!tmp.renameTo(file)) {
                file.writeText(json)
                tmp.delete()
            }
        }
    }

    /**
     * Immutable per-request view.  Never throws: a broken/missing config just
     * yields an empty relay that rejects every key.
     */
    fun snapshot(): RelaySnapshot {
        val config = cached
        if (config == null) {
            val emptySources = ApiSourceKind.entries.associateWith { RelaySource("", "") }
            return RelaySnapshot(
                port = API_RELAY_DEFAULT_PORT,
                lan = false,
                keys = emptyMap(),
                exposed = emptyList(),
                sources = emptySources,
            )
        }
        val keys = LinkedHashMap<String, String>()
        for (key in config.keys) {
            if (key.status == ApiKeyStatus.READY && key.secret.isNotBlank()) {
                keys[key.secret] = key.id
            }
        }
        val sources = mapOf(
            ApiSourceKind.LOCAL to RelaySource(
                baseUrl = ApiUrls.normalizeBaseUrl(config.localBaseUrl).orEmpty(),
                apiKey = "",
            ),
            ApiSourceKind.EXTERNAL to RelaySource(
                baseUrl = ApiUrls.normalizeBaseUrl(config.externalBaseUrl).orEmpty(),
                apiKey = config.externalApiKey.trim(),
            ),
        )
        return RelaySnapshot(
            port = config.port,
            lan = config.lan,
            keys = keys,
            exposed = config.exposed,
            sources = sources,
        )
    }
}
