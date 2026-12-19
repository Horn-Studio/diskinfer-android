package com.hornstudio.diskinfer.finetune

import org.json.JSONObject

/**
 * Which command line dialect the installed training binary expects.
 *
 * QVAC_LORA: the `llama-finetune-lora` binary built by the qvac fork of llama.cpp
 *            (tether-ai-research/qvac-fabric-llm-finetune, branch `lora-finetuning-*`).
 *            Documented flags: -m, -f, -c, -b, -ub, -ngl, -fa off, --num-epochs,
 *            --lora-rank, --lora-alpha, --lora-modules, --learning-rate, --lr-min,
 *            --lr-scheduler, --warmup-ratio, --assistant-loss-only, --chat-template,
 *            --checkpoint-save-steps, --checkpoint-save-dir, --resume-from,
 *            --output-adapter.
 *
 * LEGACY_FINETUNE: the `llama-finetune` example that upstream llama.cpp removed in
 *            Jan 2024 (ggml-org/llama.cpp#8669). Old third-party Android builds of
 *            llama.cpp still contain it.
 */
enum class TrainDialect(val label: String, val description: String) {
    QVAC_LORA(
        "qvac llama-finetune-lora",
        "qvac-fabric-llm-finetune / llama.cpp LoRA 分支",
    ),
    LEGACY_FINETUNE(
        "llama.cpp legacy finetune",
        "2024 年前的 llama-finetune 示例（已从上游移除）",
    ),
}

/**
 * Everything the user can tune on the fine-tune screen.
 *
 * The values are deliberately stored in the same units the binaries consume so the
 * command builder never has to guess (LR as a double, lengths in tokens, epochs as
 * an integer count).
 */
data class FineTuneConfig(
    val modelPath: String = "",
    val modelName: String = "",
    val datasetPath: String = "",
    val datasetName: String = "",
    val learningRate: Double = 1.0e-4,
    val steps: Int = 120,
    val contextLength: Int = 128,
    val loraRank: Int = 8,
    val loraAlpha: Int = 16,
    val batchSize: Int = 128,
    val epochs: Int = 1,
    val threads: Int = 4,
    val gpuLayers: Int = 99,
    val loraModules: String = DEFAULT_LORA_MODULES,
    val assistantLossOnly: Boolean = true,
    val checkpointEvery: Int = 50,
    val seed: Int = -1,
) {
    /** Modules actually requested, already trimmed and de-duplicated. */
    fun moduleList(): List<String> {
        val out = LinkedHashSet<String>()
        loraModules.split(',', ';', ' ', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { out.add(it) }
        return out.toList()
    }

    /**
     * Human readable problems; empty when the configuration can be launched.
     * [cpuCores] is used to bound the thread count.
     */
    fun validationErrors(cpuCores: Int): List<String> {
        val out = ArrayList<String>()
        val maxThreads = maxOf(1, if (cpuCores > 0) cpuCores * 2 else 8)
        if (modelPath.isBlank()) out.add("请选择一个 GGUF 模型")
        if (datasetPath.isBlank()) out.add("请选择训练数据集")
        if (!(learningRate > 0.0 && learningRate <= 1.0)) out.add("学习率需在 (0, 1] 之间")
        if (steps < 1 || steps > 200_000) out.add("步数需在 1–200000 之间")
        if (contextLength < 32 || contextLength > 32_768) out.add("上下文长度需在 32–32768 之间")
        if (loraRank < 1 || loraRank > 256) out.add("LoRA rank 需在 1–256 之间")
        if (loraAlpha < 1 || loraAlpha > 512) out.add("LoRA alpha 需在 1–512 之间")
        if (batchSize < 1 || batchSize > 4096) out.add("批大小需在 1–4096 之间")
        if (epochs < 1 || epochs > 200) out.add("训练轮数需在 1–200 之间")
        if (threads < 1 || threads > maxThreads) out.add("线程数需在 1–$maxThreads 之间")
        if (gpuLayers < 0 || gpuLayers > 999) out.add("GPU 层数需在 0–999 之间")
        if (checkpointEvery < 0 || checkpointEvery > 100_000) out.add("检查点间隔需在 0–100000 之间")
        if (moduleList().isEmpty()) out.add("LoRA 目标模块不能为空")
        if (moduleList().any { !MODULE_REGEX.matches(it) }) out.add("LoRA 目标模块只能包含 a-z 0-9 _")
        return out
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("modelPath", modelPath)
        put("modelName", modelName)
        put("datasetPath", datasetPath)
        put("datasetName", datasetName)
        put("learningRate", learningRate)
        put("steps", steps)
        put("contextLength", contextLength)
        put("loraRank", loraRank)
        put("loraAlpha", loraAlpha)
        put("batchSize", batchSize)
        put("epochs", epochs)
        put("threads", threads)
        put("gpuLayers", gpuLayers)
        put("loraModules", loraModules)
        put("assistantLossOnly", assistantLossOnly)
        put("checkpointEvery", checkpointEvery)
        put("seed", seed)
    }

    companion object {
        const val DEFAULT_LORA_MODULES = "attn_q,attn_k,attn_v,attn_o,ffn_gate,ffn_up,ffn_down"

        val KNOWN_MODULES = listOf(
            "attn_q", "attn_k", "attn_v", "attn_o", "attn_qkv",
            "ffn_gate", "ffn_up", "ffn_down", "ffn_gate_inp",
            "output",
        )

        private val MODULE_REGEX = Regex("^[a-z0-9_]{1,32}$")

        fun fromJson(o: JSONObject): FineTuneConfig = FineTuneConfig(
            modelPath = o.optString("modelPath", ""),
            modelName = o.optString("modelName", ""),
            datasetPath = o.optString("datasetPath", ""),
            datasetName = o.optString("datasetName", ""),
            learningRate = o.optDouble("learningRate", 1.0e-4).takeIf { it.isFinite() } ?: 1.0e-4,
            steps = o.optInt("steps", 120),
            contextLength = o.optInt("contextLength", 128),
            loraRank = o.optInt("loraRank", 8),
            loraAlpha = o.optInt("loraAlpha", 16),
            batchSize = o.optInt("batchSize", 128),
            epochs = o.optInt("epochs", 1),
            threads = o.optInt("threads", 4),
            gpuLayers = o.optInt("gpuLayers", 0),
            loraModules = o.optString("loraModules", DEFAULT_LORA_MODULES),
            assistantLossOnly = o.optBoolean("assistantLossOnly", true),
            checkpointEvery = o.optInt("checkpointEvery", 50),
            seed = o.optInt("seed", -1),
        )

        /** Shortest decimal form of a learning rate ("0.0001" instead of "1.0E-4"). */
        fun formatLearningRate(value: Double): String {
            if (!value.isFinite() || value <= 0.0) return "0.0001"
            return runCatching {
                java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()
            }.getOrDefault(value.toString())
        }
    }
}
