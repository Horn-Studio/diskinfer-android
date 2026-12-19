package com.hornstudio.diskinfer.finetune

import android.os.Build
import java.io.File

/**
 * ARM64 CPU feature probe.
 *
 * The bundled qvac `llama-finetune-lora` backend is compiled with i8mm / dotprod /
 * fp16 / LSE code paths. On devices whose CPU does not implement those optional
 * ARMv8.x features the kernel delivers SIGILL, which surfaces as process exit code
 * 132 (128 + 4) and looked like an unexplained "微调 132 报错" in the field.
 *
 * This helper reads the same features the kernel exposes in /proc/cpuinfo so the UI
 * can refuse to start an incompatible backend and explain the crash instead of
 * letting users hit a silent SIGILL.
 */
object CpuFeatures {

    /** Optional ISA features the bundled qvac arm64 backend is built against. */
    private val QVAC_REQUIRED = linkedMapOf(
        "asimddp" to "dotprod（ARMv8.2）",
        "i8mm" to "i8mm（ARMv8.6）",
        "asimdhp" to "fp16（ARMv8.2）",
        "fphp" to "fp16 运算（ARMv8.2）",
        "lse" to "LSE 原子指令（ARMv8.1）",
    )

    data class Report(
        val abi: String,
        val arm64: Boolean,
        val features: Set<String>,
        /** human readable names of the qvac requirements missing on this CPU */
        val missingForQvac: List<String>,
    ) {
        val qvacCompatible: Boolean get() = !arm64 || missingForQvac.isEmpty()

        fun describe(): String {
            val base = "ABI $abi · CPU 特性：" + if (features.isEmpty()) "未知" else {
                listOf("asimd", "asimddp", "i8mm", "asimdhp", "fphp", "lse")
                    .filter { features.contains(it) }
                    .joinToString(",")
                    .ifBlank { "armv8 基础" }
            }
            return if (arm64 && missingForQvac.isNotEmpty()) {
                "$base · 缺少 ${missingForQvac.joinToString("、")}"
            } else {
                base
            }
        }
    }

    fun read(): Report {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: Build.CPU_ABI ?: ""
        val arm64 = abi == "arm64-v8a" || Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a")
        val features = readFeatures()
        val missing = if (arm64) {
            QVAC_REQUIRED.filterKeys { !features.contains(it) }.values.toList()
        } else {
            emptyList()
        }
        return Report(abi = abi, arm64 = arm64, features = features, missingForQvac = missing)
    }

    private fun readFeatures(): Set<String> {
        val text = runCatching { File("/proc/cpuinfo").readText() }.getOrNull() ?: return emptySet()
        val out = LinkedHashSet<String>()
        for (line in text.lineSequence()) {
            val idx = line.indexOf(':')
            if (idx < 0) continue
            val key = line.substring(0, idx).trim().lowercase()
            if (key != "features" && key != "flags") continue
            line.substring(idx + 1).trim().split(Regex("\\s+")).forEach { f ->
                if (f.isNotBlank()) out.add(f.lowercase())
            }
        }
        return out
    }

    /** Exit code produced by a SIGILL (128 + signal 4). */
    fun isIllegalInstructionExit(code: Int): Boolean = code == 132 || code == 128 + 4

    fun illegalInstructionMessage(): String {
        val report = read()
        return buildString {
            append("训练后端非法指令退出（exit 132 / SIGILL）。")
            append("这是设备 CPU 缺少训练后端所需指令集的典型表现（qvac 训练后端需要 i8mm/dotprod/fp16/LSE）。\n")
            append(report.describe())
            append("\n处理办法：换用较新的 arm64 设备，或在「训练后端」里导入兼容当前 CPU 的后端包（例如 CPU 兼容版）。")
        }
    }
}
