package com.hornstudio.diskinfer.data

/**
 * Live memory breakdown reported by the engine's /metrics endpoint.
 *
 * The engine process owns the model vocabulary (vocabMiB, measured as the RSS
 * delta while the vocab loaded), the disk arena (arenaMiB), and the KV cache
 * (kvMiB, measured by a throw-away context when probeOk, otherwise estimated).
 * The remaining RSS is the llama.cpp model structs, code pages and scratch.
 */
data class EngineMemory(
    val rssMiB: Double = 0.0,
    val peakMiB: Double = 0.0,
    val arenaMiB: Double = 0.0,
    val kvMiB: Double = 0.0,
    val kvEstimated: Boolean = true,
    val vocabMiB: Double = 0.0,
    val metaMiB: Double = 0.0,
    val tensorsMiB: Double = 0.0,
    val probeOk: Boolean = false,
    val recurrentMiB: Double = 0.0,
    val computeMiB: Double = 0.0,
    val scratchMiB: Double = 0.0,
    // 引擎磁盘流式读的累计字节数（/metrics 的 disk.read_bytes，用来算实时读速）
    val diskReadBytes: Long = 0,
    val diskReadOps: Long = 0,
    val diskIoUs: Long = 0,
    // true while the engine holds a llama_context (KV cache + compute buffers resident)
    val active: Boolean = false,
) {
    /** everything not explained by arena / KV / vocab (clamped at zero) */
    val otherMiB: Double
        get() {
            var known = arenaMiB + vocabMiB
            if (active) {
                known += kvMiB
                if (probeOk) known += runtimeMiB
            }
            return (rssMiB - known).coerceAtLeast(0.0)
        }

    /** recurrent state + graph compute buffer + batch scratch */
    val runtimeMiB: Double get() = recurrentMiB + computeMiB + scratchMiB
}
