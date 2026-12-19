/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). Model ids, package layouts, download paths and default
 * prompts come from Local Dream's data/Model.kt and data/GenerationDefaults.kt.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 * This port is distributed under the same NonCommercial terms.
 */

package com.hornstudio.diskinfer.creation

/**
 * Fixed offline catalog of the image models Local Dream ships by default.
 * Nothing here needs the network to be listed; the download URLs are only
 * consulted when the user explicitly taps 下载.
 */
object CreationCatalog {

    const val DEFAULT_BASE = "https://huggingface.co/"
    const val MIRROR_BASE = "https://hf-mirror.com/"

    // Default prompts copied from Local Dream's per-model code defaults.
    private const val ANIME_NEGATIVE =
        "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, " +
            "missing legs, missing arms, poorly drawn face, bad face, fused face, " +
            "cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, " +
            "horn, realistic photo, huge eyes, worst face, 2girl, long fingers, " +
            "disconnected limbs,"

    private const val PHOTO_NEGATIVE =
        "lowres, bad anatomy, bad hands, text, error, missing fingers, extra digit, " +
            "fewer digits, cropped, worst quality, low quality, normal quality, " +
            "jpeg artifacts, signature, watermark, username, blurry,"

    private const val PHOTO_PROMPT =
        "masterpiece, best quality, a majestic cat sitting on a windowsill at sunset,"

    private const val ILLUSTRIOUS_PROMPT =
        "1girl, solo, blue twintails, very long hair, bangs, blue eyes, jewelry, " +
            "necklace, hair bow, off-shoulder white frilled dress, bare shoulders, " +
            "collarbone, underwater, floating hair, reaching towards viewer, " +
            "air bubbles, blue theme, blurry foreground, masterpiece"

    private const val ILLUSTRIOUS_NEGATIVE =
        "lowres, bad anatomy, bad hands, missing fingers, extra fingers, bad arms, " +
            "missing legs, missing arms, poorly drawn face, bad face, fused face, " +
            "cloned face, three crus, fused feet, fused thigh, extra crus, ugly fingers, " +
            "horn, realistic photo, huge eyes, worst face, 2girl, long fingers, " +
            "disconnected limbs,"

    private const val ANYTHING_PROMPT = "masterpiece, best quality, 1girl, solo, cute, white hair,"
    private const val QTEA_PROMPT = "chibi, best quality, 1girl, solo, cute, pink hair,"

    // ------------------------------------------------------------------ DiT ---
    private fun zImageTurbo() = CreationModelSpec(
        id = "z_image_turbo",
        name = "Z-Image Turbo",
        description = "6B 级 DiT，8 步、CFG 1 出图，1024 原生分辨率，包体约 8.8 GB。",
        backend = CreationBackendType.ZIMAGE,
        generationSize = 1024,
        approximateSize = "8.8 GB",
        defaults = CreationDefaults(
            prompt = "a lovely cat wearing black sunglasses, studio photo,",
            negativePrompt = "",
            steps = 8f,
            cfg = 1f,
            scheduler = "euler",
        ),
        tags = listOf("DiT", "快速", "推荐"),
        recommended = true,
        source = CreationSource(
            files = listOf(
                CreationSourceFile(
                    "Kijai/Z-Image_comfy_fp8_scaled/resolve/main/z-image-turbo_fp8_scaled_e4m3fn_KJ.safetensors",
                    "dit.safetensors",
                ),
                CreationSourceFile("zhiyuanasad/z_image_turbo_adreno/resolve/main/llm.gguf", "llm.gguf"),
                CreationSourceFile("zhiyuanasad/z_image_turbo_adreno/resolve/main/vae.safetensors", "vae.safetensors"),
                CreationSourceFile("Tongyi-MAI/Z-Image-Turbo/resolve/main/tokenizer/tokenizer.json", "tokenizer.json"),
            ),
        ),
    )

    private fun flux2Klein(nineB: Boolean) = CreationModelSpec(
        id = if (nineB) "flux2_klein_9b" else "flux2_klein_4b",
        name = if (nineB) "FLUX.2 Klein 9B" else "FLUX.2 Klein 4B",
        description = if (nineB) {
            "Klein 9B 版本，画质更好、内存占用更高，4 步出图，包体约 10.8 GB。"
        } else {
            "FLUX.2 蒸馏 4B DiT，4 步、CFG 1 出图，包体约 6.7 GB。"
        },
        backend = CreationBackendType.KLEIN,
        generationSize = 1024,
        approximateSize = if (nineB) "10.8 GB" else "6.7 GB",
        defaults = CreationDefaults(
            prompt = "a lovely cat wearing black sunglasses, studio photo,",
            negativePrompt = "",
            steps = 4f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        tags = listOf("DiT", "写实", "推荐"),
        recommended = !nineB,
        source = CreationSource(
            files = if (nineB) {
                listOf(
                    CreationSourceFile(
                        "leejet/FLUX.2-klein-9B-GGUF/resolve/main/flux-2-klein-9b-Q4_0.gguf",
                        "dit.gguf",
                    ),
                    CreationSourceFile(
                        "bartowski/Qwen_Qwen3-8B-GGUF/resolve/main/Qwen_Qwen3-8B-Q4_0.gguf",
                        "llm.gguf",
                    ),
                    CreationSourceFile(
                        "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors",
                        "vae.safetensors",
                    ),
                    CreationSourceFile(
                        "Qwen/Qwen3-8B/resolve/main/tokenizer.json",
                        "tokenizer.json",
                    ),
                )
            } else {
                listOf(
                    CreationSourceFile(
                        "black-forest-labs/FLUX.2-klein-4b-fp8/resolve/main/flux-2-klein-4b-fp8.safetensors",
                        "dit.safetensors",
                    ),
                    CreationSourceFile("zhiyuanasad/flux2_klein_adreno/resolve/main/llm.gguf", "llm.gguf"),
                    CreationSourceFile(
                        "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors",
                        "vae.safetensors",
                    ),
                    CreationSourceFile("Qwen/Qwen3-4B/resolve/main/tokenizer.json", "tokenizer.json"),
                )
            },
        ),
    )

    private fun flux3() = CreationModelSpec(
        id = "flux3_image_klein",
        name = "FLUX.3 Image Klein",
        description = "FLUX.3 图像模型，16 步出图，需要 Qwen3-VL 文本编码器，包体约 9.0 GB。",
        backend = CreationBackendType.KLEIN,
        generationSize = 1024,
        approximateSize = "9.0 GB",
        defaults = CreationDefaults(
            prompt = "a lovely cat wearing black sunglasses, studio photo,",
            negativePrompt = "",
            steps = 16f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        tags = listOf("DiT", "写实"),
        source = CreationSource(
            files = listOf(
                CreationSourceFile(
                    "unsloth/flux-3-image-klein/resolve/main/variants/fp8r/model.safetensors",
                    "dit.safetensors",
                ),
                CreationSourceFile(
                    "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
                    "llm.gguf",
                ),
                CreationSourceFile(
                    "zhiyuanasad/flux2_klein_adreno/resolve/main/vae.safetensors",
                    "vae.safetensors",
                ),
                CreationSourceFile(
                    "Qwen/Qwen3-VL-4B-Instruct/resolve/main/tokenizer.json",
                    "tokenizer.json",
                ),
            ),
        ),
    )

    private fun qwenImage21(turbo: Boolean) = CreationModelSpec(
        id = if (turbo) "qwen_image_2_1_turbo" else "qwen_image_2_1",
        name = if (turbo) "Qwen Image 2.1 Turbo" else "Qwen Image 2.1",
        description = if (turbo) {
            "Qwen 图像蒸馏版，8 步出图，包体约 13.7 GB。"
        } else {
            "Qwen 图像模型，20 步出图，包体约 13.7 GB。"
        },
        backend = CreationBackendType.QWEN21,
        generationSize = 1024,
        approximateSize = "13.7 GB",
        defaults = CreationDefaults(
            prompt = "a lovely cat holding a sign that says 'Qwen Image 2.1',",
            negativePrompt = "",
            steps = if (turbo) 8f else 20f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        tags = listOf("DiT", "写实", if (turbo) "快速" else "高质量"),
        recommended = turbo,
        source = CreationSource(
            files = listOf(
                CreationSourceFile(
                    if (turbo) {
                        "unsloth/Qwen-Image-2.1-Turbo-FP8/resolve/main/Qwen-Image-2.1-Turbo-FP8.safetensors"
                    } else {
                        "unsloth/Qwen-Image-2.1-FP8/resolve/main/Qwen-Image-2.1-FP8.safetensors"
                    },
                    "dit.safetensors",
                ),
                CreationSourceFile(
                    "bartowski/Qwen_Qwen3-VL-8B-Instruct-GGUF/resolve/main/Qwen_Qwen3-VL-8B-Instruct-Q4_0.gguf",
                    "llm.gguf",
                ),
                CreationSourceFile(
                    "bartowski/Qwen_Qwen3-VL-8B-Instruct-GGUF/resolve/main/mmproj-Qwen_Qwen3-VL-8B-Instruct-f16.gguf",
                    "llm_vision.gguf",
                ),
                CreationSourceFile(
                    "Qwen/Qwen3-VL-8B-Instruct/resolve/main/tokenizer.json",
                    "tokenizer.json",
                ),
                CreationSourceFile(
                    "Comfy-Org/Qwen-Image-2.1/resolve/main/vae/qwen_image_2.1_vae_bf16.safetensors",
                    "vae.safetensors",
                ),
            ),
        ),
    )

    private fun krea2Turbo() = CreationModelSpec(
        id = "krea_2_turbo",
        name = "Krea 2 Turbo",
        description = "Krea 2 蒸馏 DiT，8 步出图，包体约 9.6 GB。",
        backend = CreationBackendType.KREA2TURBO,
        generationSize = 1024,
        approximateSize = "9.6 GB",
        defaults = CreationDefaults(
            prompt = "a lovely cat wearing black sunglasses, studio photo,",
            negativePrompt = "",
            steps = 8f,
            cfg = 1f,
            scheduler = "euler",
            denoiseStrength = 1f,
        ),
        tags = listOf("DiT", "快速"),
        source = CreationSource(
            files = listOf(
                CreationSourceFile(
                    "gguf-org/krea-2-gguf/resolve/main/krea2_turbo-mxfp4_moe.gguf",
                    "dit.gguf",
                ),
                CreationSourceFile(
                    "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/Qwen_Qwen3-VL-4B-Instruct-Q4_0.gguf",
                    "llm.gguf",
                ),
                CreationSourceFile(
                    "bartowski/Qwen_Qwen3-VL-4B-Instruct-GGUF/resolve/main/mmproj-Qwen_Qwen3-VL-4B-Instruct-f16.gguf",
                    "llm_vision.gguf",
                ),
                CreationSourceFile(
                    "Qwen/Qwen3-VL-4B-Instruct/resolve/main/tokenizer.json",
                    "tokenizer.json",
                ),
                CreationSourceFile(
                    "Osrivers/wan_2.1_vae.safetensors/resolve/main/wan_2.1_vae.safetensors",
                    "vae.safetensors",
                ),
            ),
        ),
    )

    // ----------------------------------------------------------------- SDXL ---
    private fun sdxl(
        id: String,
        name: String,
        description: String,
        zip: String,
        prompt: String,
        negative: String,
        dmd2: Boolean,
    ) = CreationModelSpec(
        id = id,
        name = name,
        description = description,
        backend = CreationBackendType.SDXL_QNN,
        generationSize = 1024,
        approximateSize = "4.2 GB",
        defaults = CreationDefaults(
            prompt = prompt,
            negativePrompt = negative,
            // DMD2 ships its own config.json inside the zip; leave steps/cfg
            // unset so the model-config layer can override the global defaults.
            steps = if (dmd2) null else 20f,
            cfg = if (dmd2) null else 7f,
            scheduler = null,
        ),
        tags = listOf("SDXL", "1024", if (dmd2) "快速" else "高质量"),
        recommended = dmd2,
        source = CreationSource(zipPath = zip),
    )

    // ---------------------------------------------------------------- SD1.5 ---
    private fun sd15Npu(
        id: String,
        name: String,
        description: String,
        zipStem: String,
        prompt: String,
        negative: String,
        recommended: Boolean = false,
    ) = CreationModelSpec(
        id = id,
        name = name,
        description = description,
        backend = CreationBackendType.SD15_NPU,
        generationSize = 512,
        approximateSize = "1.1 GB",
        defaults = CreationDefaults(prompt = prompt, negativePrompt = negative),
        tags = listOf("SD1.5", "512", "NPU"),
        recommended = recommended,
        source = CreationSource(zipPath = "xororz/sd-qnn/resolve/main/${zipStem}_qnn2.28_{suffix}.zip"),
    )

    private fun sd15Cpu(
        id: String,
        name: String,
        description: String,
        zipStem: String,
        prompt: String,
        negative: String,
        recommended: Boolean = false,
    ) = CreationModelSpec(
        id = id,
        name = name,
        description = description,
        backend = CreationBackendType.SD15_CPU,
        generationSize = 512,
        approximateSize = "1.2 GB",
        defaults = CreationDefaults(prompt = prompt, negativePrompt = negative),
        tags = listOf("SD1.5", "512", "CPU"),
        recommended = recommended,
        source = CreationSource(zipPath = "xororz/sd-mnn/resolve/main/$zipStem.zip"),
    )

    val models: List<CreationModelSpec> = listOf(
        // Recommended first so the default list reads well without scrolling.
        zImageTurbo(),
        flux2Klein(nineB = false),
        qwenImage21(turbo = true),
        krea2Turbo(),
        flux2Klein(nineB = true),
        flux3(),
        qwenImage21(turbo = false),
        sdxl(
            id = "illustrious_v16_dmd2",
            name = "Illustrious v16 DMD2",
            description = "二次元插画 SDXL 的蒸馏加速版，4~8 步出图，1024 固定画布。",
            zip = "xororz/sdxl-qnn/resolve/main/illustrious_v16_dmd2_qnn2.28_8gen3.zip",
            prompt = ILLUSTRIOUS_PROMPT,
            negative = ILLUSTRIOUS_NEGATIVE,
            dmd2 = true,
        ),
        sdxl(
            id = "cyber_realistic_v10_dmd2",
            name = "CyberRealistic v10 DMD2",
            description = "写实摄影风 SDXL 的蒸馏加速版，4~8 步出图，1024 固定画布。",
            zip = "xororz/sdxl-qnn/resolve/main/cyber_realistic_v10_dmd2_qnn2.28_8gen3.zip",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
            dmd2 = true,
        ),
        sdxl(
            id = "illustrious_v16",
            name = "Illustrious v16",
            description = "二次元插画 SDXL，20 步出图，1024 固定画布。",
            zip = "xororz/sdxl-qnn/resolve/main/illustrious_v16_qnn2.28_8gen3.zip",
            prompt = ILLUSTRIOUS_PROMPT,
            negative = ILLUSTRIOUS_NEGATIVE,
            dmd2 = false,
        ),
        sdxl(
            id = "cyber_realistic_v10",
            name = "CyberRealistic v10",
            description = "写实摄影风 SDXL，20 步出图，1024 固定画布。",
            zip = "xororz/sdxl-qnn/resolve/main/cyber_realistic_v10_qnn2.28_8gen3.zip",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
            dmd2 = false,
        ),
        sd15Npu(
            id = "anythingv5",
            name = "Anything V5.0",
            description = "经典二次元 SD1.5 混合模型，1.1 GB，512 分辨率，QNN NPU 加速。",
            zipStem = "AnythingV5",
            prompt = ANYTHING_PROMPT,
            negative = ANIME_NEGATIVE,
        ),
        sd15Npu(
            id = "qteamix",
            name = "QteaMix",
            description = "Q 版可爱风 SD1.5 模型，512 分辨率，QNN NPU 加速。",
            zipStem = "QteaMix",
            prompt = QTEA_PROMPT,
            negative = ANIME_NEGATIVE,
        ),
        sd15Npu(
            id = "cuteyukimix",
            name = "CuteYukiMix",
            description = "日系插画风 SD1.5 模型，512 分辨率，QNN NPU 加速。",
            zipStem = "CuteYukiMix",
            prompt = ANYTHING_PROMPT,
            negative = ANIME_NEGATIVE,
        ),
        sd15Npu(
            id = "absolutereality",
            name = "AbsoluteReality",
            description = "写实人像 SD1.5 模型，512 分辨率，QNN NPU 加速。",
            zipStem = "AbsoluteReality",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
        ),
        sd15Npu(
            id = "chilloutmix",
            name = "ChilloutMix",
            description = "经典写实人像 SD1.5 模型，512 分辨率，QNN NPU 加速。",
            zipStem = "ChilloutMix",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
        ),
        sd15Cpu(
            id = "anythingv5cpu",
            name = "Anything V5.0 (CPU)",
            description = "Anything V5 的 MNN CPU 版本，不依赖 NPU，兼容性最好，1.2 GB。",
            zipStem = "AnythingV5",
            prompt = ANYTHING_PROMPT,
            negative = ANIME_NEGATIVE,
            recommended = true,
        ),
        sd15Cpu(
            id = "qteamixcpu",
            name = "QteaMix (CPU)",
            description = "QteaMix 的 MNN CPU 版本，不依赖 NPU，兼容性最好。",
            zipStem = "QteaMix",
            prompt = QTEA_PROMPT,
            negative = ANIME_NEGATIVE,
            recommended = true,
        ),
        sd15Cpu(
            id = "cuteyukimixcpu",
            name = "CuteYukiMix (CPU)",
            description = "CuteYukiMix 的 MNN CPU 版本，不依赖 NPU。",
            zipStem = "CuteYukiMix",
            prompt = ANYTHING_PROMPT,
            negative = ANIME_NEGATIVE,
        ),
        sd15Cpu(
            id = "absoluterealitycpu",
            name = "AbsoluteReality (CPU)",
            description = "AbsoluteReality 的 MNN CPU 版本，不依赖 NPU。",
            zipStem = "AbsoluteReality",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
        ),
        sd15Cpu(
            id = "chilloutmixcpu",
            name = "ChilloutMix (CPU)",
            description = "ChilloutMix 的 MNN CPU 版本，不依赖 NPU。",
            zipStem = "ChilloutMix",
            prompt = PHOTO_PROMPT,
            negative = PHOTO_NEGATIVE,
        ),
    )

    fun byId(id: String?): CreationModelSpec? = models.firstOrNull { it.id == id }

    fun recommended(): List<CreationModelSpec> = models.filter { it.recommended }

    fun search(query: String): List<CreationModelSpec> {
        val q = query.trim()
        if (q.isEmpty()) return models
        val terms = q.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return models.filter { spec ->
            val haystack = buildString {
                append(spec.name).append(' ')
                append(spec.id).append(' ')
                append(spec.description).append(' ')
                append(spec.backend.label).append(' ')
                append(spec.tags.joinToString(" "))
            }.lowercase()
            terms.all { haystack.contains(it) }
        }
    }

    fun filter(spec: CreationModelSpec, filter: CreationFilter, installedIds: Set<String>): Boolean =
        when (filter) {
            CreationFilter.ALL -> true
            CreationFilter.RECOMMENDED -> spec.recommended
            CreationFilter.SD15 -> spec.backend == CreationBackendType.SD15_NPU ||
                spec.backend == CreationBackendType.SD15_CPU

            CreationFilter.SDXL -> spec.backend == CreationBackendType.SDXL_QNN ||
                spec.backend == CreationBackendType.SDXL_MNN

            CreationFilter.DIT -> spec.backend.isDit
            CreationFilter.INSTALLED -> installedIds.contains(spec.id)
        }

    /** Sizes offered by the UI for one backend; the engine may narrow this list. */
    fun sizesFor(backend: CreationBackendType): List<Int> = when {
        backend.isDit -> listOf(512, 640, 768, 896, 1024, 1152, 1280, 1536)
        backend == CreationBackendType.SDXL_QNN || backend == CreationBackendType.SDXL_MNN ->
            listOf(1024)

        else -> listOf(512)
    }

    fun downloadBase(preferMirror: Boolean): String = if (preferMirror) MIRROR_BASE else DEFAULT_BASE

    fun downloadBaseLabel(preferMirror: Boolean): String =
        if (preferMirror) "hf-mirror.com" else "huggingface.co"

    /** Resolve `{suffix}` in a zip path for this device. */
    fun resolveZipPath(spec: CreationModelSpec, suffix: String): String? =
        spec.source.zipPath?.replace("{suffix}", suffix)

    fun zipsForOnlineInstall(): List<String> = models.mapNotNull { it.source.zipPath }
}
