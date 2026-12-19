/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). File layouts come from app/src/main/cpp/src/main.cpp
 * (createPipeline) and data/ModelConfig.kt.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.creation

import org.json.JSONObject
import java.io.File

data class CreationValidation(
    val complete: Boolean,
    val missing: List<String>,
    val present: List<String>,
    val totalBytes: Long,
) {
    val message: String
        get() = if (complete) {
            "布局完整"
        } else {
            "缺少文件：" + missing.joinToString("、")
        }
}

/**
 * The fixed per-backend file layouts the Local Dream native core verifies
 * before it starts serving. Keep this in sync with
 * app/src/main/cpp/src/main.cpp:createPipeline().
 */
object CreationLayout {

    private val DIT_COMMON = listOf("tokenizer.json", "llm.gguf", "vae.safetensors")
    private val DIT_VISION = listOf("llm_vision.gguf")

    private val SD15_CPU = listOf(
        "tokenizer.json", "clip_v2.mnn", "unet.mnn", "vae_decoder.mnn",
        "pos_emb.bin", "token_emb.bin",
    )

    private val SD15_NPU = listOf(
        "tokenizer.json", "clip_v2.mnn", "unet.bin", "vae_decoder.bin",
        "pos_emb.bin", "token_emb.bin",
    )

    private val SDXL_MNN = listOf(
        "tokenizer.json", "clip.mnn", "clip_2.mnn", "unet.mnn", "vae_decoder.mnn",
        "pos_emb.bin", "token_emb.bin", "pos_emb_2.bin", "token_emb_2.bin",
    )

    private val SDXL_QNN = listOf(
        "tokenizer.json", "clip.mnn", "clip_2.mnn", "unet.bin", "vae_decoder.bin",
        "pos_emb.bin", "token_emb.bin", "pos_emb_2.bin", "token_emb_2.bin",
    )

    private val ANIMA = listOf(
        "tokenizer.json", "tokenizer_t5.json", "clip.bin", "unet_part1.bin",
        "unet_part2.bin", "vae_decoder.bin", "token_emb.bin",
    )

    fun requiredFiles(type: CreationBackendType): List<String> = when (type) {
        CreationBackendType.SD15_CPU -> SD15_CPU
        CreationBackendType.SD15_NPU -> SD15_NPU
        CreationBackendType.SDXL_MNN -> SDXL_MNN
        CreationBackendType.SDXL_QNN -> SDXL_QNN
        CreationBackendType.ANIMA -> ANIMA
        CreationBackendType.ZIMAGE,
        CreationBackendType.KLEIN,
        CreationBackendType.QWEN21,
        CreationBackendType.KREA2TURBO,
        -> DIT_COMMON + if (type == CreationBackendType.QWEN21 ||
            type == CreationBackendType.KREA2TURBO
        ) {
            DIT_VISION
        } else {
            emptyList()
        }
    }

    /** Optional in txt2img-only mode; the engine is started with --no_img2img. */
    fun optionalFiles(type: CreationBackendType): List<String> = when (type) {
        CreationBackendType.SD15_CPU -> listOf("vae_encoder.mnn", "config.json")
        CreationBackendType.SD15_NPU -> listOf("vae_encoder.bin", "config.json")
        CreationBackendType.SDXL_MNN -> listOf("vae_encoder.mnn", "config.json")
        CreationBackendType.SDXL_QNN -> listOf("vae_encoder.bin", "config.json")
        CreationBackendType.ANIMA -> listOf("vae_encoder.bin", "config.json")
        else -> listOf("config.json")
    }

    fun missingFiles(dir: File, type: CreationBackendType): List<String> {
        val missing = requiredFiles(type).filter { !File(dir, it).isFile }.toMutableList()
        if (type.isDit) {
            val hasDit = File(dir, "dit.safetensors").isFile || File(dir, "dit.gguf").isFile
            if (!hasDit) missing.add(0, "dit.safetensors 或 dit.gguf")
        }
        return missing
    }

    fun validate(dir: File, type: CreationBackendType): CreationValidation {
        val names = dir.listFiles()?.filter { it.isFile }?.map { it.name }.orEmpty()
        val missing = missingFiles(dir, type)
        val total = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        return CreationValidation(
            complete = missing.isEmpty(),
            missing = missing,
            present = names,
            totalBytes = total,
        )
    }

    /** A user-facing reminder of the fixed layout for import errors. */
    fun requiredListText(type: CreationBackendType): String = buildString {
        if (type.isDit) append("dit.safetensors 或 dit.gguf、")
        append(requiredFiles(type).joinToString("、"))
    }

    /**
     * Guess the backend type from the extracted file names. DiT sub-types need
     * the Local Dream marker files; when they are absent the importer asks the
     * user to pick the type instead of guessing.
     */
    fun detect(files: Collection<String>): CreationBackendType? {
        val names = files.map { it.lowercase() }.toSet()
        return when {
            "unet_part1.bin" in names && "tokenizer_t5.json" in names ->
                CreationBackendType.ANIMA

            "dit.safetensors" in names || "dit.gguf" in names ->
                detectDitKind(files)

            // SDXL keeps two CLIP encoders; SD1.5 has one. The UNet/VAE
            // extension then decides QNN (.bin) vs MNN (.mnn): Local Dream's
            // SD1.5 NPU package uses clip_v2.mnn together with unet.bin.
            "clip_2.mnn" in names && "unet.mnn" in names -> CreationBackendType.SDXL_MNN
            "clip_2.mnn" in names && "unet.bin" in names -> CreationBackendType.SDXL_QNN
            "clip_2.bin" in names -> CreationBackendType.SDXL_QNN
            "clip_v2.mnn" in names && "unet.bin" in names -> CreationBackendType.SD15_NPU
            "clip_v2.mnn" in names && "unet.mnn" in names -> CreationBackendType.SD15_CPU
            "clip_v2.bin" in names -> CreationBackendType.SD15_NPU
            else -> null
        }
    }

    /** Marker file Local Dream writes into installed DiT package directories. */
    fun ditMarkerName(type: CreationBackendType): String? = when (type) {
        CreationBackendType.ZIMAGE -> "ZIMAGE"
        CreationBackendType.KLEIN -> "KLEIN"
        CreationBackendType.QWEN21 -> "QWEN_IMAGE_2_1"
        CreationBackendType.KREA2TURBO -> "KREA_2_TURBO"
        else -> null
    }

    fun detectDitKind(files: Collection<String>): CreationBackendType? {
        val upper = files.map { it.uppercase() }.toSet()
        return when {
            upper.contains("ZIMAGE") -> CreationBackendType.ZIMAGE
            upper.contains("KLEIN") -> CreationBackendType.KLEIN
            upper.contains("QWEN_IMAGE_2_1") -> CreationBackendType.QWEN21
            upper.contains("KREA_2_TURBO") -> CreationBackendType.KREA2TURBO
            else -> null
        }
    }

    /** Read the optional config.json shipped inside a model directory. */
    fun readConfigDefaults(dir: File): CreationDefaults? {
        val file = File(dir, "config.json")
        if (!file.isFile) return null
        return try {
            val json = JSONObject(file.readText())
            CreationDefaults(
                prompt = json.optStringOrNull("default_prompt"),
                negativePrompt = json.optStringOrNull("default_negative_prompt"),
                steps = json.optFloatOrNull("default_steps")?.toInt()?.toFloat()?.coerceIn(1f, 50f),
                cfg = json.optFloatOrNull("default_cfg")?.coerceIn(1f, 30f),
                scheduler = json.optStringOrNull("default_scheduler")?.takeIf { it in CreationSchedulers.ALL },
            )
        } catch (_: Exception) {
            null
        }
    }

    /** Resolution patches shipped next to a SD1.5 NPU unet.bin (e.g. 768.patch). */
    fun patchSizes(dir: File): List<Int> {
        val patches = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".patch") }.orEmpty()
        return patches.mapNotNull { file ->
            val square = Regex("""^(\d+)\.patch$""").matchEntire(file.name)
            if (square != null) square.groupValues[1].toIntOrNull()?.takeIf { it > 0 } else null
        }.distinct().sorted()
    }

    fun configDefaultsFor(dir: File, type: CreationBackendType): CreationDefaults {
        val code = CreationCatalog.models.firstOrNull { model ->
            model.id == dir.name && model.backend == type
        }?.defaults ?: CreationDefaults()
        val config = readConfigDefaults(dir) ?: CreationDefaults()
        return code.withFallback(config)
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null

    private fun JSONObject.optFloatOrNull(key: String): Float? {
        if (!has(key) || isNull(key)) return null
        val value = optDouble(key)
        return if (value.isNaN()) null else value.toFloat()
    }
}
