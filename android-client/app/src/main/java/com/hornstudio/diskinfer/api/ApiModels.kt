package com.hornstudio.diskinfer.api

import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.SecureRandom

/*
 * diskinfer - diskinfer-android API relay
 *
 * Self-contained OpenAI compatible relay: local LLM engine endpoint and
 * external OpenAI compatible providers are exposed behind one port with
 * sk- API keys.  No third party HTTP/JSON dependency is used.
 */

internal const val API_RELAY_DEFAULT_PORT = 8787
internal const val API_RELAY_MIN_PORT = 1024
internal const val API_RELAY_MAX_PORT = 65535
internal const val API_LOCAL_FALLBACK_URL = "http://127.0.0.1:4000/v1"

/** where an exposed model is served from */
enum class ApiSourceKind(val wire: String, val title: String) {
    LOCAL("local", "本机 LLM API"),
    EXTERNAL("external", "外部 OpenAI 兼容 API");

    companion object {
        fun fromWire(value: String?): ApiSourceKind =
            entries.firstOrNull { it.wire == value } ?: LOCAL
    }
}

/** lifecycle of a relay API key; GENERATING is transient and becomes READY */
enum class ApiKeyStatus(val wire: String) {
    GENERATING("generating"),
    READY("ready"),
    REVOKED("revoked");

    companion object {
        fun fromWire(value: String?): ApiKeyStatus =
            entries.firstOrNull { it.wire == value } ?: READY
    }
}

/** one model id exposed by the relay's /v1/models */
data class ExposedModel(
    val id: String,
    val displayName: String = id,
    val source: ApiSourceKind = ApiSourceKind.LOCAL,
    val custom: Boolean = false,
    val addedAt: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("displayName", displayName)
        put("source", source.wire)
        put("custom", custom)
        put("addedAt", addedAt)
    }

    companion object {
        fun fromJson(o: JSONObject): ExposedModel? {
            val id = o.optString("id", "").trim()
            if (!ApiUrls.isValidModelId(id)) return null
            return ExposedModel(
                id = id,
                displayName = o.optString("displayName", "").ifBlank { id },
                source = ApiSourceKind.fromWire(o.optString("source", "")),
                custom = o.optBoolean("custom", false),
                addedAt = o.optLong("addedAt", 0L),
            )
        }
    }
}

/** a generated sk- key. The secret is stored in the app private directory. */
data class ApiKeyEntry(
    val id: String,
    val name: String,
    val secret: String,
    val status: ApiKeyStatus = ApiKeyStatus.READY,
    val createdAt: Long = 0L,
    val lastUsedAt: Long = 0L,
    val requests: Int = 0,
) {
    val maskedSecret: String get() = ApiTokens.mask(secret)

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("secret", secret)
        put("status", status.wire)
        put("createdAt", createdAt)
        put("lastUsedAt", lastUsedAt)
        put("requests", requests)
    }

    companion object {
        fun fromJson(o: JSONObject): ApiKeyEntry? {
            val id = o.optString("id", "").trim()
            val secret = o.optString("secret", "").trim()
            if (id.isEmpty() || secret.isEmpty()) return null
            return ApiKeyEntry(
                id = id,
                name = o.optString("name", "").ifBlank { "密钥" },
                secret = secret,
                status = ApiKeyStatus.fromWire(o.optString("status", "")),
                createdAt = o.optLong("createdAt", 0L),
                lastUsedAt = o.optLong("lastUsedAt", 0L),
                requests = o.optInt("requests", 0),
            )
        }
    }
}

/** persisted API manager configuration (model sources, exposure and keys) */
data class ApiRelayConfig(
    val port: Int = API_RELAY_DEFAULT_PORT,
    val lan: Boolean = false,
    val localBaseUrl: String = API_LOCAL_FALLBACK_URL,
    val externalBaseUrl: String = "",
    val externalApiKey: String = "",
    val exposed: List<ExposedModel> = emptyList(),
    val keys: List<ApiKeyEntry> = emptyList(),
) {
    val activeKeyCount: Int
        get() = keys.count { it.status == ApiKeyStatus.READY && it.secret.isNotBlank() }

    fun exposedFor(source: ApiSourceKind): List<ExposedModel> =
        exposed.filter { it.source == source }

    fun toJson(): JSONObject = JSONObject().apply {
        put("version", 1)
        put("port", port)
        put("lan", lan)
        put("localBaseUrl", localBaseUrl)
        put("externalBaseUrl", externalBaseUrl)
        put("externalApiKey", externalApiKey)
        val modelArray = JSONArray()
        for (model in exposed) modelArray.put(model.toJson())
        put("exposed", modelArray)
        val keyArray = JSONArray()
        for (key in keys) keyArray.put(key.toJson())
        put("keys", keyArray)
    }

    /** repair values coming from disk (invalid ports, half generated keys, dupes) */
    fun sanitized(): ApiRelayConfig {
        val safePort = if (port in API_RELAY_MIN_PORT..API_RELAY_MAX_PORT) port else API_RELAY_DEFAULT_PORT
        val safeLocal = ApiUrls.normalizeBaseUrl(localBaseUrl) ?: API_LOCAL_FALLBACK_URL
        val safeExternal = if (externalBaseUrl.isBlank()) "" else {
            ApiUrls.normalizeBaseUrl(externalBaseUrl).orEmpty()
        }
        val seen = HashSet<String>()
        val safeModels = exposed.filter { model ->
            model.id.isNotBlank() && seen.add(model.source.wire + "\u0000" + model.id)
        }
        val safeKeys = keys
            .filter { it.id.isNotBlank() && it.secret.isNotBlank() }
            .distinctBy { it.id }
            .map { if (it.status == ApiKeyStatus.GENERATING) it.copy(status = ApiKeyStatus.READY) else it }
        return copy(
            port = safePort,
            localBaseUrl = safeLocal,
            externalBaseUrl = safeExternal,
            exposed = safeModels,
            keys = safeKeys,
        )
    }

    companion object {
        fun default(engineApiPort: Int): ApiRelayConfig {
            val port = if (engineApiPort in 1..65535) engineApiPort else 4000
            return ApiRelayConfig(localBaseUrl = "http://127.0.0.1:$port/v1")
        }

        fun fromJson(o: JSONObject): ApiRelayConfig {
            val exposed = ArrayList<ExposedModel>()
            o.optJSONArray("exposed")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { item ->
                        ExposedModel.fromJson(item)?.let(exposed::add)
                    }
                }
            }
            val keys = ArrayList<ApiKeyEntry>()
            o.optJSONArray("keys")?.let { arr ->
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let { item ->
                        ApiKeyEntry.fromJson(item)?.let(keys::add)
                    }
                }
            }
            return ApiRelayConfig(
                port = o.optInt("port", API_RELAY_DEFAULT_PORT),
                lan = o.optBoolean("lan", false),
                localBaseUrl = o.optString("localBaseUrl", API_LOCAL_FALLBACK_URL),
                externalBaseUrl = o.optString("externalBaseUrl", ""),
                externalApiKey = o.optString("externalApiKey", ""),
                exposed = exposed,
                keys = keys,
            )
        }
    }
}

/** immutable view used by the HTTP server threads while handling a request */
internal data class RelaySource(
    val baseUrl: String,
    val apiKey: String,
)

internal data class RelaySnapshot(
    val port: Int,
    val lan: Boolean,
    val keys: Map<String, String>, // secret -> key id (READY keys only)
    val exposed: List<ExposedModel>,
    val sources: Map<ApiSourceKind, RelaySource>,
)

/** live relay status shown by the API manager screen and the notification */
data class ApiRelayStatus(
    val running: Boolean = false,
    val starting: Boolean = false,
    val port: Int = API_RELAY_DEFAULT_PORT,
    val lan: Boolean = false,
    val hostedByForegroundService: Boolean = false,
    val foregroundServiceDeclared: Boolean = false,
    val requests: Long = 0L,
    val lastRequestAt: Long = 0L,
    val startedAt: Long = 0L,
    val lastModel: String? = null,
    val modelCount: Int = 0,
    val activeKeyCount: Int = 0,
    val lastError: String? = null,
    val warning: String? = null,
)

/** result of a /v1/models fetch for one source */
data class ApiSourceProbe(
    val loading: Boolean = false,
    val models: List<ApiModelInfo> = emptyList(),
    val error: String? = null,
    val checkedAt: Long = 0L,
)

data class ApiModelInfo(
    val id: String,
    val ownedBy: String = "",
    val created: Long = 0L,
)

/** current engine API settings, used to prefill / validate the local source */
data class ApiEngineHint(
    val port: Int = 4000,
    val apiEnabled: Boolean = false,
    val baseUrl: String = "http://127.0.0.1:4000/v1",
)

internal sealed interface RelayEvent {
    data object Started : RelayEvent
    data object Stopped : RelayEvent

    data class RequestServed(
        val method: String,
        val path: String,
        val status: Int,
        val model: String?,
        val keyId: String?,
    ) : RelayEvent

    data class Failure(val message: String) : RelayEvent
}

/** sk- token generation and masking (SecureRandom, hex, no external deps) */
internal object ApiTokens {
    private val random = SecureRandom()
    private val hex = "0123456789abcdef".toCharArray()

    fun newSecret(): String {
        val bytes = ByteArray(24)
        random.nextBytes(bytes)
        val out = StringBuilder(3 + bytes.size * 2)
        out.append("sk-")
        for (b in bytes) {
            val v = b.toInt() and 0xff
            out.append(hex[v ushr 4])
            out.append(hex[v and 0x0f])
        }
        return out.toString()
    }

    fun mask(secret: String): String =
        if (secret.length <= 12) secret else secret.take(7) + "…" + secret.takeLast(4)
}

/** endpoint / model id validation and normalization */
internal object ApiUrls {

    /** accepts host[:port][/path], forces a trailing /v1; returns null when invalid */
    fun normalizeBaseUrl(raw: String): String? {
        var value = raw.trim()
        if (value.isEmpty()) return null
        if (value.any { it.isWhitespace() }) return null
        if (value.contains('?') || value.contains('#')) return null
        if (!value.startsWith("http://", ignoreCase = true) &&
            !value.startsWith("https://", ignoreCase = true)
        ) {
            return null
        }
        value = value.trimEnd('/')
        val removable = listOf("/chat/completions", "/completions", "/models")
        for (suffix in removable) {
            if (value.endsWith(suffix, ignoreCase = true)) {
                value = value.substring(0, value.length - suffix.length).trimEnd('/')
                break
            }
        }
        if (value.isEmpty()) return null
        if (!value.endsWith("/v1", ignoreCase = true)) value += "/v1"
        val hostPart = value.substringAfter("://", "")
        if (hostPart.isEmpty() || hostPart.startsWith("/")) return null
        if (runCatching { URL(value) }.isFailure) return null
        return value
    }

    fun isValidModelId(id: String): Boolean {
        val value = id.trim()
        if (value.isEmpty() || value.length > 120) return false
        return value.none { it.isISOControl() }
    }
}
