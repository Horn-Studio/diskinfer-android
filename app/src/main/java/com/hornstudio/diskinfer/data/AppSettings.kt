package com.hornstudio.diskinfer.data

import android.content.Context
import org.json.JSONObject

data class AppSettings(
    val engineId: String = "diskinfer",
    val selectedModelId: String? = null,
    val estimateModelId: String? = null,
    val contextLength: Int = 1024,
    val maxTokens: Int = 512,
    val prefillBatch: Int = 4,
    val temperature: Float = 0.70f,
    val topK: Int = 40,
    val topP: Float = 0.95f,
    val greedy: Boolean = false,
    val useChatTemplate: Boolean = true,
    val systemPrompt: String = "",
    val arenaAuto: Boolean = true,
    val arenaMiB: Int = 512,
    val moe: Boolean = false,
    val apiEnabled: Boolean = false,
    val apiPort: Int = 4000,
    val apiLan: Boolean = false,
    val chatFontSp: Int = 16,
    val threads: Int = 4,
    val repeatPenalty: Float = 1.0f,
    val repeatLastN: Int = 64,
    val presencePenalty: Float = 0.0f,
    val frequencyPenalty: Float = 0.0f,
    val seed: Int = -1,
    val thinking: Boolean = true,
    val diskCache: Boolean = true,
    // KV cache element type: auto (by device RAM) | f16 | q8_0 | q4_0
    val kvCacheType: String = "auto",
    // flash attention: auto | on | off
    val flashAttn: String = "auto",
    val modelSource: String = "modelscope", // modelscope | hf-mirror | huggingface
    val themeMode: String = "system", // system | light | dark
    val dynamicColor: Boolean = true,
    val keepScreenOn: Boolean = false,
    // 极简模式：加载模型后进入只有输入/发送/状态的极简聊天界面
    val minimalMode: Boolean = false,
    // 省内存模式：上下文≤512、批≤2、内存池 4 MiB、单次输出≤256（重启引擎后生效）
    val lowMemoryMode: Boolean = false,
    // Qwen4 35B 实验性缓存（-1 = 按设备 RAM 自动）：热专家缓存 / 固定权重常驻缓存，单位 MiB
    val qwen4HotMb: Int = -1,
    val qwen4PinMb: Int = -1,
) {
    val effectiveContextLength: Int
        get() = if (lowMemoryMode) minOf(contextLength, 512) else contextLength
    val effectivePrefillBatch: Int
        get() = if (lowMemoryMode) minOf(prefillBatch, 2) else prefillBatch
    val effectiveMaxTokens: Int
        get() = if (lowMemoryMode) minOf(maxTokens, 256) else maxTokens

    fun toJson(): JSONObject = JSONObject().apply {
        put("engineId", engineId)
        put("selectedModelId", selectedModelId ?: JSONObject.NULL)
        put("estimateModelId", estimateModelId ?: JSONObject.NULL)
        put("contextLength", contextLength)
        put("maxTokens", maxTokens)
        put("prefillBatch", prefillBatch)
        put("temperature", temperature.toDouble())
        put("topK", topK)
        put("topP", topP.toDouble())
        put("greedy", greedy)
        put("useChatTemplate", useChatTemplate)
        put("systemPrompt", systemPrompt)
        put("arenaAuto", arenaAuto)
        put("arenaMiB", arenaMiB)
        put("moe", moe)
        put("apiEnabled", apiEnabled)
        put("apiPort", apiPort)
        put("apiLan", apiLan)
        put("chatFontSp", chatFontSp)
        put("threads", threads)
        put("repeatPenalty", repeatPenalty.toDouble())
        put("repeatLastN", repeatLastN)
        put("presencePenalty", presencePenalty.toDouble())
        put("frequencyPenalty", frequencyPenalty.toDouble())
        put("seed", seed)
        put("thinking", thinking)
        put("diskCache", diskCache)
        put("kvCacheType", kvCacheType)
        put("flashAttn", flashAttn)
        put("modelSource", modelSource)
        put("themeMode", themeMode)
        put("dynamicColor", dynamicColor)
        put("keepScreenOn", keepScreenOn)
        put("minimalMode", minimalMode)
        put("lowMemoryMode", lowMemoryMode)
        put("qwen4HotMb", qwen4HotMb)
        put("qwen4PinMb", qwen4PinMb)
    }

    companion object {
        fun fromJson(o: JSONObject): AppSettings = AppSettings(
            engineId = o.optString("engineId", "diskinfer"),
            selectedModelId = if (o.isNull("selectedModelId")) null else o.optString("selectedModelId").ifEmpty { null },
            estimateModelId = if (o.isNull("estimateModelId")) null else o.optString("estimateModelId").ifEmpty { null },
            contextLength = o.optInt("contextLength", 1024),
            maxTokens = o.optInt("maxTokens", 512),
            prefillBatch = o.optInt("prefillBatch", 4),
            temperature = o.optDouble("temperature", 0.70).toFloat(),
            topK = o.optInt("topK", 40),
            topP = o.optDouble("topP", 0.95).toFloat(),
            greedy = o.optBoolean("greedy", false),
            useChatTemplate = o.optBoolean("useChatTemplate", true),
            systemPrompt = o.optString("systemPrompt", ""),
            arenaAuto = o.optBoolean("arenaAuto", true),
            arenaMiB = o.optInt("arenaMiB", 512),
            moe = o.optBoolean("moe", false),
            apiEnabled = o.optBoolean("apiEnabled", false),
            apiPort = o.optInt("apiPort", 4000),
            apiLan = o.optBoolean("apiLan", false),
            chatFontSp = o.optInt("chatFontSp", 16),
            threads = o.optInt("threads", 4),
            repeatPenalty = o.optDouble("repeatPenalty", 1.0).toFloat(),
            repeatLastN = o.optInt("repeatLastN", 64),
            presencePenalty = o.optDouble("presencePenalty", 0.0).toFloat(),
            frequencyPenalty = o.optDouble("frequencyPenalty", 0.0).toFloat(),
            seed = o.optInt("seed", -1),
            thinking = o.optBoolean("thinking", true),
            diskCache = o.optBoolean("diskCache", true),
            kvCacheType = o.optString("kvCacheType", "auto").let {
                if (it in listOf("auto", "f16", "q8_0", "q4_0")) it else "auto"
            },
            flashAttn = o.optString("flashAttn", "auto").let {
                if (it in listOf("auto", "on", "off")) it else "auto"
            },
            modelSource = o.optString("modelSource", "modelscope"),
            themeMode = o.optString("themeMode", "system").let {
                if (it in listOf("system", "light", "dark")) it else "system"
            },
            dynamicColor = o.optBoolean("dynamicColor", true),
            keepScreenOn = o.optBoolean("keepScreenOn", false),
            lowMemoryMode = o.optBoolean("lowMemoryMode", false),
            qwen4HotMb = o.optInt("qwen4HotMb", -1),
            qwen4PinMb = o.optInt("qwen4PinMb", -1),
            minimalMode = o.optBoolean("minimalMode", false),
        )
    }
}

class SettingsStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("diskinfer_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        val raw = prefs.getString("settings", null) ?: return adaptiveDefaults(appContext)
        return runCatching { AppSettings.fromJson(JSONObject(raw)) }.getOrDefault(adaptiveDefaults(appContext))
    }

    companion object {
        /**
         * First-run defaults sized to the device: a 4 GB phone should not start
         * with a 2048-token window it can never keep resident, while an 8 GB+
         * phone should not be capped to the smallest profile either.
         */
        fun adaptiveDefaults(context: Context): AppSettings {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            val info = android.app.ActivityManager.MemoryInfo()
            am?.getMemoryInfo(info)
            val ramMiB = if (info.totalMem > 0) info.totalMem / (1024L * 1024L) else 4096L
            val ctx = when {
                ramMiB <= 3072 -> 512
                ramMiB <= 5120 -> 1024
                else -> 2048
            }
            return AppSettings(contextLength = ctx)
        }
    }

    fun save(settings: AppSettings) {
        prefs.edit().putString("settings", settings.toJson().toString()).apply()
    }
}
