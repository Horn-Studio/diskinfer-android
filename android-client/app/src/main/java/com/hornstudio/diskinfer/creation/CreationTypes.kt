/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). See app/src/main/assets/creation/NOTICE.txt and
 * docs/creation-handoff.md. This port is distributed under the same
 * NonCommercial terms.
 */

package com.hornstudio.diskinfer.creation

import android.graphics.Bitmap
import android.os.Build
import java.security.SecureRandom
import java.util.Locale

/**
 * Backend formats understood by libstable_diffusion_core / libdit_engine from
 * Local Dream. [cliType] is the value passed to the native `--type` flag.
 */
enum class CreationBackendType(
    val cliType: String,
    val label: String,
    val isDit: Boolean = false,
    val qnn: Boolean = false,
    val mnn: Boolean = false,
    val lowRam: Boolean = false,
) {
    SD15_CPU("sd15cpu", "SD1.5 · MNN CPU", mnn = true),
    SD15_NPU("sd15npu", "SD1.5 · QNN NPU", qnn = true),
    SDXL_QNN("sdxl", "SDXL · QNN NPU", qnn = true, lowRam = true),
    SDXL_MNN("sdxlmnn", "SDXL · MNN CPU", mnn = true, lowRam = true),
    ANIMA("anima", "Anima · QNN NPU", qnn = true, lowRam = true),
    ZIMAGE("zimage", "Z-Image Turbo · DiT", isDit = true),
    KLEIN("klein", "FLUX.2 Klein · DiT", isDit = true),
    QWEN21("qwen21", "Qwen Image 2.1 · DiT", isDit = true),
    KREA2TURBO("krea2turbo", "Krea 2 Turbo · DiT", isDit = true);

    val needsDitEngine: Boolean get() = isDit
    val needsQnnRuntime: Boolean get() = qnn

    companion object {
        fun fromCli(value: String): CreationBackendType? =
            entries.firstOrNull { it.cliType == value }

        fun fromName(value: String): CreationBackendType? =
            entries.firstOrNull { it.name == value }

        fun ditTypes(): List<CreationBackendType> = entries.filter { it.isDit }
    }
}

/** Optional per-model generation defaults, ported from Local Dream's ModelConfig. */
data class CreationDefaults(
    val prompt: String? = null,
    val negativePrompt: String? = null,
    val steps: Float? = null,
    val cfg: Float? = null,
    val scheduler: String? = null,
    val denoiseStrength: Float? = null,
) {
    fun withFallback(other: CreationDefaults): CreationDefaults = CreationDefaults(
        prompt = prompt ?: other.prompt,
        negativePrompt = negativePrompt ?: other.negativePrompt,
        steps = steps ?: other.steps,
        cfg = cfg ?: other.cfg,
        scheduler = scheduler ?: other.scheduler,
        denoiseStrength = denoiseStrength ?: other.denoiseStrength,
    )

    /** Field-by-field resolution against the app-wide fallbacks. */
    fun resolve(): CreationResolvedDefaults = CreationResolvedDefaults(
        prompt = prompt ?: "",
        negativePrompt = negativePrompt ?: "",
        steps = (steps ?: 20f).toInt().coerceIn(1, 50),
        cfg = (cfg ?: 7f).coerceIn(1f, 30f),
        scheduler = scheduler?.takeIf { it in CreationSchedulers.ALL } ?: "dpm",
        denoiseStrength = denoiseStrength ?: 0.6f,
    )

    fun toJson(): String {
        val obj = org.json.JSONObject()
        obj.put("prompt", prompt ?: org.json.JSONObject.NULL)
        obj.put("negativePrompt", negativePrompt ?: org.json.JSONObject.NULL)
        obj.put("steps", steps?.toDouble() ?: org.json.JSONObject.NULL)
        obj.put("cfg", cfg?.toDouble() ?: org.json.JSONObject.NULL)
        obj.put("scheduler", scheduler ?: org.json.JSONObject.NULL)
        obj.put("denoiseStrength", denoiseStrength?.toDouble() ?: org.json.JSONObject.NULL)
        return obj.toString()
    }

    companion object {
        fun fromJson(raw: String?): CreationDefaults? {
            if (raw.isNullOrBlank()) return null
            return try {
                val o = org.json.JSONObject(raw)
                CreationDefaults(
                    prompt = o.optStringOrNull("prompt"),
                    negativePrompt = o.optStringOrNull("negativePrompt"),
                    steps = o.optFloatOrNull("steps"),
                    cfg = o.optFloatOrNull("cfg"),
                    scheduler = o.optStringOrNull("scheduler"),
                    denoiseStrength = o.optFloatOrNull("denoiseStrength"),
                )
            } catch (_: Exception) {
                null
            }
        }

        private fun org.json.JSONObject.optStringOrNull(key: String): String? =
            if (has(key) && !isNull(key)) optString(key).takeIf { it.isNotEmpty() } else null

        private fun org.json.JSONObject.optFloatOrNull(key: String): Float? {
            if (!has(key) || isNull(key)) return null
            val value = optDouble(key)
            return if (value.isNaN()) null else value.toFloat()
        }
    }
}

data class CreationResolvedDefaults(
    val prompt: String,
    val negativePrompt: String,
    val steps: Int,
    val cfg: Float,
    val scheduler: String,
    val denoiseStrength: Float,
)

object CreationSchedulers {
    val ALL: List<String> = listOf(
        "dpm", "dpm_karras", "dpm_sde", "dpm_sde_karras",
        "euler", "euler_karras", "euler_a", "euler_a_karras", "lcm",
    )

    fun label(id: String): String = when (id) {
        "dpm" -> "DPM++"
        "dpm_karras" -> "DPM++ Karras"
        "dpm_sde" -> "DPM++ SDE"
        "dpm_sde_karras" -> "DPM++ SDE Karras"
        "euler" -> "Euler"
        "euler_karras" -> "Euler Karras"
        "euler_a" -> "Euler Ancestral"
        "euler_a_karras" -> "Euler a Karras"
        "lcm" -> "LCM"
        else -> id
    }
}

/** A repo-relative file that makes up one model package. */
data class CreationSourceFile(val remotePath: String, val localName: String)

/**
 * Where a catalog entry comes from. Exactly one of [zipPath] / [files] is set.
 * Paths are relative to the download host so the mirror switch can reuse them.
 */
data class CreationSource(
    val zipPath: String? = null,
    val files: List<CreationSourceFile> = emptyList(),
)

data class CreationModelSpec(
    val id: String,
    val name: String,
    val description: String,
    val backend: CreationBackendType,
    val generationSize: Int,
    val approximateSize: String,
    val defaults: CreationDefaults = CreationDefaults(),
    val tags: List<String> = emptyList(),
    val recommended: Boolean = false,
    val source: CreationSource = CreationSource(),
) {
    val isPackage: Boolean get() = source.files.isNotEmpty()
    val hasDownload: Boolean get() = source.zipPath != null || source.files.isNotEmpty()
}

/** One model directory on disk. */
data class InstalledCreationModel(
    val id: String,
    val name: String,
    val backend: CreationBackendType,
    val dir: String,
    val sizeBytes: Long,
    val installedAt: Long,
    val specId: String? = null,
    val files: List<String> = emptyList(),
) {
    val directory get() = java.io.File(dir)
}

data class CreationParams(
    val prompt: String = "",
    val negativePrompt: String = "",
    val steps: Int = 20,
    val cfg: Float = 7f,
    val width: Int = 512,
    val height: Int = 512,
    val seed: Long = -1L,
    val scheduler: String = "dpm",
    /** MNN CPU models can optionally offload to the OpenCL backend. */
    val useOpenCl: Boolean = false,
) {
    /** -1 means "pick a fresh seed for this run". */
    fun resolvedSeed(): Long = if (seed >= 0L) seed else RANDOM.nextInt(Int.MAX_VALUE).toLong()
}

private val RANDOM = SecureRandom()

data class CreationProgress(
    val step: Int,
    val totalSteps: Int,
    val elapsedMs: Long,
    val phase: String = "正在采样",
) {
    val fraction: Float
        get() = if (totalSteps > 0) (step.toFloat() / totalSteps).coerceIn(0f, 1f) else 0f
}

/**
 * Result of inspecting the local native stack. When [ready] is false the
 * feature is genuinely unavailable: the UI must not offer fake generation.
 */
data class CreationEngineStatus(
    val coreInstalled: Boolean = false,
    val corePath: String = "",
    val abiSupported: Boolean = true,
    val ditEngineInstalled: Boolean = false,
    val qnnRuntimeReady: Boolean = false,
    val serverRunning: Boolean = false,
    val serverModelId: String? = null,
    val blockingReasons: List<String> = emptyList(),
    val modelMissingFiles: List<String> = emptyList(),
) {
    val ready: Boolean get() = blockingReasons.isEmpty() && modelMissingFiles.isEmpty()
}

sealed class CreationOutcome {
    data class Success(
        val bitmap: Bitmap,
        val seed: Long,
        val elapsedMs: Long,
        val width: Int,
        val height: Int,
    ) : CreationOutcome()

    data object Cancelled : CreationOutcome()

    data class Failure(val message: String, val detail: String = "") : CreationOutcome()

    data class Unavailable(val reasons: List<String>) : CreationOutcome()
}

enum class CreationFilter(val label: String) {
    ALL("全部"),
    RECOMMENDED("推荐"),
    SD15("SD1.5"),
    SDXL("SDXL"),
    DIT("DiT"),
    INSTALLED("已安装"),
}

object CreationFormat {
    fun bytes(size: Long): String {
        if (size <= 0L) return "—"
        val mib = size / 1024.0 / 1024.0
        return if (mib >= 1024.0) {
            String.format(Locale.US, "%.2f GiB", mib / 1024.0)
        } else {
            String.format(Locale.US, "%.0f MiB", mib)
        }
    }

    fun duration(ms: Long): String {
        if (ms <= 0L) return "0s"
        val seconds = ms / 1000.0
        return if (seconds < 60.0) {
            String.format(Locale.US, "%.1fs", seconds)
        } else {
            val minutes = (seconds / 60).toInt()
            val rest = (seconds - minutes * 60).toInt()
            "${minutes}m ${rest}s"
        }
    }

    fun slug(text: String): String {
        val cleaned = text.trim().replace(Regex("[^A-Za-z0-9._-]+"), "-").trim('-', '.')
        return cleaned.ifBlank { "model" }.take(48)
    }
}

/**
 * Device capability helpers mirrored from Local Dream (Model.getChipsetSuffix,
 * DitEngine.isSupportedDevice, Model.isSdxlCapableSoc).
 */
object CreationDevice {
    private const val FIRST_DIT_PART_NUMBER = 8750

    private val SDXL_SOCS = setOf(
        "SM8750", "SM8750P", "SM8850", "SM8850P", "SM8845", "SM8950", "SM8975", "SM8650",
    )

    private val QUALCOMM_PREFIXES = listOf(
        "SM", "QCS", "QCM", "CQ", "IPQ", "SXR", "AIC", "SSG",
        "SC", "SA", "SDM", "MSM", "QRB", "X1E", "X1P",
    )

    private val CHIPSET_SUFFIXES = mapOf(
        "SM8475" to "8gen1",
        "SM8450" to "8gen1",
        "SM8550" to "8gen2",
        "SM8550P" to "8gen2",
        "QCS8550" to "8gen2",
        "QCM8550" to "8gen2",
        "SM8650" to "8gen2",
        "SM8650P" to "8gen2",
        "SM8750" to "8gen2",
        "SM8750P" to "8gen2",
        "SM8850" to "8gen2",
        "SM8850P" to "8gen2",
        "SM8735" to "8gen2",
        "SM8845" to "8gen2",
        "SM8950" to "8gen2",
        "SM8975" to "8gen2",
    )

    fun socModel(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else ""

    fun isQualcomm(): Boolean {
        val soc = socModel().uppercase(Locale.US)
        return QUALCOMM_PREFIXES.any { soc.startsWith(it) }
    }

    /** Local Dream reuses one QNN package family for every listed chipset. */
    fun chipsetSuffix(): String {
        val soc = socModel().uppercase(Locale.US)
        CHIPSET_SUFFIXES[soc]?.let { return it }
        return if (soc.startsWith("SM")) "min" else "min"
    }

    fun ditSupported(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        val soc = socModel().uppercase(Locale.US)
        if (!soc.startsWith("SM")) return false
        val part = soc.dropWhile { !it.isDigit() }.takeWhile { it.isDigit() }.toIntOrNull()
        return part != null && part >= FIRST_DIT_PART_NUMBER
    }

    fun sdxlSupported(): Boolean = socModel().uppercase(Locale.US) in SDXL_SOCS

    fun abiSupported(): Boolean {
        // The native core is arm64-only. Do not treat an x86 device that merely
        // lists arm64 in SUPPORTED_ABIS via an emulation layer as supported:
        // ProcessBuilder still executes the arm64 ELF through the x86 linker and
        // it cannot start. The tab stays visible for testing, but the engine is
        // reported honestly as unavailable there.
        return Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
    }

    /** Whether a catalog entry can run on this device at all, ignoring downloads. */
    fun supports(spec: CreationModelSpec): Boolean = supports(spec.backend)

    fun supports(backend: CreationBackendType): Boolean = when (backend) {
        CreationBackendType.SD15_NPU -> isQualcomm()
        CreationBackendType.SDXL_QNN -> sdxlSupported()
        CreationBackendType.ANIMA -> isQualcomm()
        CreationBackendType.ZIMAGE,
        CreationBackendType.KLEIN,
        CreationBackendType.QWEN21,
        CreationBackendType.KREA2TURBO,
        -> ditSupported()

        CreationBackendType.SD15_CPU,
        CreationBackendType.SDXL_MNN,
        -> true
    }

    fun unsupportedReason(spec: CreationModelSpec): String = unsupportedReason(spec.backend)

    fun unsupportedReason(backend: CreationBackendType): String = when (backend) {
        CreationBackendType.SD15_NPU -> "需要 Qualcomm 骁龙设备（QNN NPU）"
        CreationBackendType.SDXL_QNN -> "需要 SM8650 / SM8750 / SM8850 等 SDXL NPU 机型"
        CreationBackendType.ANIMA -> "需要 Qualcomm 骁龙设备（QNN NPU）"
        CreationBackendType.ZIMAGE,
        CreationBackendType.KLEIN,
        CreationBackendType.QWEN21,
        CreationBackendType.KREA2TURBO,
        -> "需要 SM8750（骁龙 8 Elite）或更新机型"

        CreationBackendType.SD15_CPU,
        CreationBackendType.SDXL_MNN,
        -> ""
    }

    fun socLabel(): String {
        val soc = socModel()
        return if (soc.isBlank()) "Android ${Build.VERSION.RELEASE}" else "$soc · Android ${Build.VERSION.RELEASE}"
    }
}
