package com.hornstudio.diskinfer.finetune

import java.io.File

/**
 * Fully resolved invocation of the training binary.
 *
 * `argv[0]` is the executable; the rest is exactly what the process receives. The
 * `display` form is only for showing / copying the command in the UI.
 */
data class TrainCommand(
    val argv: List<String>,
    val env: Map<String, String>,
    val workingDir: File,
    val libDirs: List<File>,
    val outputDir: File,
    val adapterFile: File,
    val checkpointDir: File,
    val notes: List<String>,
) {
    val display: String
        get() = argv.joinToString(" ") { shellQuote(it) }

    companion object {
        fun shellQuote(arg: String): String {
            val needsQuote = arg.isEmpty() || arg.any {
                it.isWhitespace() || it == '"' || it == '\'' || it == '$' || it == '`' || it == '\\'
            }
            return if (!needsQuote) arg else "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
        }
    }
}

/**
 * Maps [FineTuneConfig] onto the CLI of the detected backend.
 *
 * Only flags that the backend actually documents are emitted. The qvac fork's LoRA
 * binary (`llama-finetune-lora`) is long-epoch oriented (`--num-epochs`), while the
 * removed upstream example counted iterations (`--n-iter`); both are supported and
 * the difference is surfaced as a note instead of being papered over.
 */
object FineTuneCommandBuilder {

    const val ADAPTER_NAME = "adapter-lora.gguf"
    const val CHECKPOINT_DIR_NAME = "checkpoints"

    fun build(
        binary: BackendBinary,
        config: FineTuneConfig,
        dataset: DatasetInfo,
        outputDir: File,
    ): TrainCommand {
        val adapter = File(outputDir, ADAPTER_NAME)
        val checkpointDir = File(outputDir, CHECKPOINT_DIR_NAME)
        val notes = ArrayList<String>()
        val argv = ArrayList<String>()
        argv.add(binary.path)
        val lr = FineTuneConfig.formatLearningRate(config.learningRate)
        val modules = config.moduleList().joinToString(",")

        when (binary.dialect) {
            TrainDialect.QVAC_LORA -> {
                argv.addAll(
                    listOf(
                        "-m", config.modelPath,
                        "-f", dataset.path,
                        "-c", config.contextLength.toString(),
                        "-b", config.batchSize.toString(),
                        "-ub", config.batchSize.toString(),
                        "-t", config.threads.toString(),
                        "-ngl", config.gpuLayers.toString(),
                        "-fa", "off",
                        "--learning-rate", lr,
                        "--lora-rank", config.loraRank.toString(),
                        "--lora-alpha", config.loraAlpha.toString(),
                        "--num-epochs", config.epochs.toString(),
                        "--output-adapter", adapter.absolutePath,
                    )
                )
                if (modules.isNotBlank()) argv.addAll(listOf("--lora-modules", modules))
                if (config.assistantLossOnly && dataset.format == DatasetFormat.CHAT_JSONL) {
                    argv.add("--assistant-loss-only")
                } else if (dataset.format == DatasetFormat.PLAIN_TEXT) {
                    notes.add("纯文本数据集不使用 --assistant-loss-only；qvac 会按普通文本训练。")
                }
                if (config.checkpointEvery > 0) {
                    argv.addAll(
                        listOf(
                            "--checkpoint-save-steps", config.checkpointEvery.toString(),
                            "--checkpoint-save-dir", checkpointDir.absolutePath,
                        )
                    )
                }
                notes.add("qvac 后端用 --num-epochs 控制训练长度；「步数」用于进度参考，曲线只画引擎真实上报的 step/loss。")
                notes.add("--fa off 是 qvac Android/Vulkan 构建的要求（Vulkan 暂不支持 flash attention）。")
            }

            TrainDialect.LEGACY_FINETUNE -> {
                argv.addAll(
                    listOf(
                        "-m", config.modelPath,
                        "--train-data", dataset.path,
                        "--lora-out", adapter.absolutePath,
                        "--lora-r", config.loraRank.toString(),
                        "--lora-alpha", config.loraAlpha.toString(),
                        "--lr", lr,
                        "--n-iter", config.steps.toString(),
                        "-c", config.contextLength.toString(),
                        "-b", config.batchSize.toString(),
                        "-t", config.threads.toString(),
                    )
                )
                if (config.checkpointEvery > 0) {
                    argv.addAll(listOf("--save-every", config.checkpointEvery.toString()))
                }
                notes.add("旧版 llama-finetune 通过 --n-iter 控制步数，不支持 --lora-modules / --output-adapter。")
                if (dataset.format == DatasetFormat.CHAT_JSONL) {
                    notes.add("旧版 llama-finetune 只接受纯文本训练集；Chat JSONL 需要先转换成 txt。")
                }
            }
        }

        if (binary.fullFineTune) {
            notes.add("当前二进制是 llama-finetune（全量微调），内存占用远高于 LoRA；手机建议改用 llama-finetune-lora。")
        }

        val libDirs = binary.libDirs.map { File(it) }.filter { it.isDirectory }
        val env = HashMap<String, String>()
        if (libDirs.isNotEmpty()) {
            env["LD_LIBRARY_PATH"] = libDirs.joinToString(File.pathSeparator) { it.absolutePath }
        }

        return TrainCommand(
            argv = argv,
            env = env,
            workingDir = outputDir,
            libDirs = libDirs,
            outputDir = outputDir,
            adapterFile = adapter,
            checkpointDir = checkpointDir,
            notes = notes,
        )
    }

    /** Text shown when no backend is installed yet, so users can still see the mapping. */
    fun previewNotes(config: FineTuneConfig, dialect: TrainDialect): List<String> {
        val out = ArrayList<String>()
        out.add("学习率 ${FineTuneConfig.formatLearningRate(config.learningRate)} · rank ${config.loraRank} · alpha ${config.loraAlpha} · ctx ${config.contextLength}")
        when (dialect) {
            TrainDialect.QVAC_LORA -> {
                out.add("qvac：--num-epochs ${config.epochs}（步数 ${config.steps} 仅作进度参考）")
                out.add("--lora-modules ${config.moduleList().joinToString(",")}")
            }
            TrainDialect.LEGACY_FINETUNE -> {
                out.add("legacy：--n-iter ${config.steps}")
            }
        }
        return out
    }
}
