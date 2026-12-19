package com.hornstudio.diskinfer.finetune

import com.hornstudio.diskinfer.data.ModelEntry

/**
 * qvac's documented LoRA training support:
 *   Qwen3, Gemma-3, LLaMA family, TinyLlama
 * and F32/F16/Q8_0/Q4_0 quantization.
 *
 * The main model library keeps every GGUF for inference; this allow-list is
 * applied only to the fine-tune model picker.
 */
object FineTuneModelSupport {

    val ARCHITECTURES = setOf("qwen3", "gemma3", "llama", "tinyllama")

    val QUANTIZATIONS = listOf("F32", "F16", "Q8_0", "Q4_0")

    private val quantRegex = Regex("(?i)(?:^|[^a-z0-9])(q8_0|q4_0|f16|f32)(?:[^a-z0-9]|$)")

    fun isSupported(model: ModelEntry): Boolean = reason(model) == null

    fun reason(model: ModelEntry): String? {
        if (model.isVision) return "视觉塔不能作为训练基座"
        val arch = model.arch.trim().lowercase()
        if (arch !in ARCHITECTURES) {
            return "架构 ${model.arch.ifBlank { "未知" }} 不在 qvac 支持列表"
        }
        if (quantOf(model) == null) {
            return "量化不在 qvac 支持列表（仅 F32/F16/Q8_0/Q4_0）"
        }
        return null
    }

    fun quantOf(model: ModelEntry): String? {
        val haystack = model.displayName + " " + model.path.substringAfterLast('/')
        val match = quantRegex.find(haystack) ?: return null
        return match.groupValues[1].uppercase()
    }

    fun summary(model: ModelEntry): String =
        "${model.arch.ifBlank { "?" }} · ${quantOf(model) ?: "?"}"
}
