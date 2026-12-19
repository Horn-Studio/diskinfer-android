/*
 * Portions of this file are adapted from Local Dream
 * (https://github.com/xororz/local-dream), Copyright (c) xororz and
 * contributors, licensed under Attribution-NonCommercial 4.0 International
 * (CC BY-NC 4.0). The process launch, environment and /generate SSE protocol
 * are ported from service/BackendService.kt, service/BackgroundGenerationService.kt
 * and app/src/main/cpp/src/main.cpp.
 * See app/src/main/assets/creation/NOTICE.txt and docs/creation-handoff.md.
 */

package com.hornstudio.diskinfer.creation

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Facade over Local Dream's real native pipeline.
 *
 * The native pieces are two artifacts: the executable core (shipped as
 * libcreation_core.so in jniLibs so Android extracts it into nativeLibraryDir)
 * and, for DiT models, libdit_engine.so. This class never fabricates images:
 * when either artifact or the QNN runtime is missing, [inspect] reports
 * unavailable and [generate] returns [CreationOutcome.Unavailable].
 */
class CreationEngine(
    context: Context,
    private val store: CreationStore,
) {
    private val appContext = context.applicationContext

    private val processLock = Any()
    private var process: Process? = null
    private var servingKey: String? = null
    private val logLines = ArrayDeque<String>()

    @Volatile
    private var activeConnection: HttpURLConnection? = null

    private val cancelRequested = AtomicBoolean(false)

    fun coreFile(): File =
        File(appContext.applicationInfo.nativeLibraryDir, CORE_LIB)

    fun ditEngineFile(): File = File(store.ditDir, DIT_LIB)

    fun inspect(model: InstalledCreationModel?): CreationEngineStatus {
        val reasons = ArrayList<String>()
        val core = coreFile()
        // MuMu (and some ARM-translation environments) report x86_64 as the
        // primary ABI but still install/execute the arm64 native directory.
        // Trust the actual core location as well, so the x86 test tab can run
        // the arm64 core when the translation layer really supports it.
        val coreInArm64Dir = core.parentFile?.name == "arm64"
        if (!CreationDevice.abiSupported() && !coreInArm64Dir) {
            reasons.add("创造引擎仅支持 arm64 设备；当前设备没有可执行的 arm64 原生核心")
        }
        if (!core.isFile) {
            reasons.add("缺少原生可执行引擎 libcreation_core.so（arm64-v8a）")
        }
        if (model != null) {
            if (!CreationDevice.supports(model.backend)) {
                reasons.add(CreationDevice.unsupportedReason(model.backend))
            }
            if (model.backend.needsQnnRuntime && !qnnRuntimeReady()) {
                reasons.add("缺少 QNN 运行库 libQnnHtp.so / libQnnSystem.so（需在 设置 → 可选引擎 导入 creation 包）")
            }
            if (model.backend.needsDitEngine && !ditEngineFile().isFile) {
                reasons.add("缺少 DiT 引擎 libdit_engine.so（需在 设置 → 可选引擎 导入 creation 包）")
            }
        }
        val missing = model?.let { CreationLayout.missingFiles(File(it.dir), it.backend) }.orEmpty()
        return CreationEngineStatus(
            coreInstalled = core.isFile,
            corePath = core.absolutePath,
            abiSupported = CreationDevice.abiSupported() || coreInArm64Dir,
            ditEngineInstalled = ditEngineFile().isFile,
            qnnRuntimeReady = qnnRuntimeReady(),
            serverRunning = process?.isAlive == true,
            serverModelId = servingKey?.substringBefore(':'),
            blockingReasons = reasons,
            modelMissingFiles = missing,
        )
    }

    fun isServerRunning(): Boolean = process?.isAlive == true

    fun qnnRuntimeReady(): Boolean =
        File(store.runtimeDir, "libQnnHtp.so").isFile &&
            File(store.runtimeDir, "libQnnSystem.so").isFile

    fun serverLogTail(lines: Int = 24): String = synchronized(logLines) {
        logLines.toList().takeLast(lines).joinToString("\n")
    }

    /**
     * Starts the native server and loads [model] without generating an image.
     * CreationScreen calls this on its model-load step; generation then runs
     * against the already-warm process.
     */
    fun loadModel(model: InstalledCreationModel, width: Int, height: Int): Result<Unit> {
        cancelRequested.set(false)
        return try {
            ensureServer(model, width, height)
            Result.success(Unit)
        } catch (t: Throwable) {
            Result.failure(IllegalStateException(t.message ?: "加载创作模型失败", t))
        }
    }

    // -------------------------------------------------------------- generate
    fun generate(
        model: InstalledCreationModel,
        params: CreationParams,
        onProgress: (CreationProgress) -> Unit,
        onPreview: (Bitmap) -> Unit,
    ): CreationOutcome {
        cancelRequested.set(false)
        val safety = inspect(model)
        if (!safety.ready) {
            return CreationOutcome.Unavailable(
                safety.blockingReasons + safety.modelMissingFiles.map { "缺少模型文件：$it" }
            )
        }
        val width = snapWidth(model, params.width)
        val height = snapWidth(model, params.height)
        val resolved = params.copy(width = width, height = height)
        return try {
            ensureServer(model, width, height)
            postGenerate(resolved, onProgress, onPreview)
        } catch (c: CreationCancelledException) {
            CreationOutcome.Cancelled
        } catch (t: Throwable) {
            if (cancelRequested.get()) {
                CreationOutcome.Cancelled
            } else {
                CreationOutcome.Failure(
                    t.message ?: t.javaClass.simpleName,
                    serverLogTail(),
                )
            }
        }
    }

    fun cancel() {
        cancelRequested.set(true)
        runCatching { activeConnection?.disconnect() }
    }

    fun stop() {
        cancelRequested.set(true)
        synchronized(processLock) {
            stopLocked()
        }
    }

    // ------------------------------------------------------------ internals
    private fun stopLocked() {
        val current = process
        process = null
        servingKey = null
        if (current != null) {
            runCatching { current.destroy() }
            runCatching {
                val exited = current.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                if (!exited) current.destroyForcibly()
            }
        }
    }

    private fun snapWidth(model: InstalledCreationModel, value: Int): Int {
        if (!model.backend.isDit) return value
        val snapped = ((value + 32) / 64) * 64
        return snapped.coerceIn(512, 2048)
    }

    private fun ensureServer(model: InstalledCreationModel, width: Int, height: Int) {
        synchronized(processLock) {
            val key = buildString {
                append(model.id).append(':')
                append(width).append('x').append(height).append(':')
                append(File(model.dir).lastModified())
            }
            val current = process
            if (current != null && current.isAlive && servingKey == key) {
                waitHealthy(current)
                return
            }
            stopLocked()
            logLines.clear()
            val core = coreFile()
            if (!core.isFile) {
                throw IllegalStateException("缺少原生可执行引擎 libcreation_core.so")
            }
            val modelDir = File(model.dir)
            val missing = CreationLayout.missingFiles(modelDir, model.backend)
            if (missing.isNotEmpty()) {
                throw IllegalStateException("模型文件不完整：" + missing.joinToString("、"))
            }
            if (model.backend.needsQnnRuntime && !qnnRuntimeReady()) {
                throw IllegalStateException("缺少 QNN 运行库（请到 设置 → 可选引擎 导入 creation 包）")
            }
            if (model.backend.needsDitEngine && !ditEngineFile().isFile) {
                throw IllegalStateException("缺少 DiT 引擎 libdit_engine.so（请到 设置 → 可选引擎 导入 creation 包）")
            }

            val command = mutableListOf(
                core.absolutePath,
                "--type", model.backend.cliType,
                "--model_dir", modelDir.absolutePath,
                "--port", PORT.toString(),
                "--no_img2img",
            )
            when {
                model.backend.needsDitEngine -> command.addAll(
                    listOf("--lib_dir", store.ditDir.absolutePath)
                )

                model.backend.needsQnnRuntime -> command.addAll(
                    listOf("--lib_dir", store.runtimeDir.absolutePath)
                )
            }
            if (model.backend.lowRam) {
                command.add("--lowram")
            }
            if (model.backend == CreationBackendType.SD15_NPU && width != 512) {
                val patch = findPatch(modelDir, width, height)
                    ?: throw IllegalStateException(
                        "该 SD1.5 模型没有 ${width}x$height.patch，无法在 ${width}px 生成；请用 512 或导入对应 patch"
                    )
                command.addAll(listOf("--patch", patch.absolutePath))
            }
            appendLog("COMMAND: " + command.joinToString(" "))
            appendLog("MODEL: ${model.name} (${model.backend.cliType}) ${modelDir.absolutePath}")

            val builder = ProcessBuilder(command).apply {
                directory(File(appContext.applicationInfo.nativeLibraryDir))
                redirectErrorStream(true)
            }
            val env = builder.environment()
            // Do not prepend /system/lib64 or /vendor/lib64: on x86 MuMu those
            // are x86_64 libraries, and an arm64 translated child process then
            // fails in the linker with EM_X86_64 instead of EM_AARCH64.
            // The dynamic linker already knows the platform library path.
            if (model.backend.needsQnnRuntime || model.backend.needsDitEngine) {
                env["LD_LIBRARY_PATH"] = store.runtimeDir.absolutePath
                env["DSP_LIBRARY_PATH"] = store.runtimeDir.absolutePath
            }
            if (model.backend.isDit) {
                val dsp = listOf(
                    store.runtimeDir.absolutePath,
                    "/vendor/lib/rfsa/adsp",
                    "/vendor/dsp/cdsp",
                    "/dsp",
                ).joinToString(";")
                env["ADSP_LIBRARY_PATH"] = dsp
                env["DSP_LIBRARY_PATH"] = dsp
            }
            val started = builder.start()
            process = started
            servingKey = key
            drainLogs(started)
            waitHealthy(started)
        }
    }

    private fun findPatch(dir: File, width: Int, height: Int): File? {
        val square = File(dir, "$width.patch")
        if (width == height && square.isFile) return square
        val rect = File(dir, "${width}x$height.patch")
        return if (rect.isFile) rect else null
    }

    private fun drainLogs(target: Process) {
        Thread {
            try {
                BufferedReader(InputStreamReader(target.inputStream)).use { reader ->
                    var line = reader.readLine()
                    while (line != null) {
                        appendLog(line)
                        line = reader.readLine()
                    }
                }
            } catch (_: Exception) {
                // Process gone; health checks surface the exit code elsewhere.
            }
        }.apply {
            isDaemon = true
            name = "creation-engine-log"
            start()
        }
    }

    private fun appendLog(line: String) {
        synchronized(logLines) {
            while (logLines.size >= 120) logLines.pollFirst()
            logLines.addLast(line)
        }
    }

    private fun waitHealthy(target: Process) {
        val startedAt = System.currentTimeMillis()
        var lastError = ""
        while (System.currentTimeMillis() - startedAt < STARTUP_TIMEOUT_MS) {
            if (cancelRequested.get()) {
                stopLocked()
                throw CreationCancelledException()
            }
            if (!target.isAlive) {
                throw IllegalStateException(
                    "创造引擎启动失败（退出码 ${runCatching { target.exitValue() }.getOrDefault(-1)}）：" +
                        lastError.ifBlank { serverLogTail(8) }
                )
            }
            try {
                val code = httpGet("$BASE_URL/health", 1_500)
                if (code in 200..299) {
                    appendLog("Server ready after ${System.currentTimeMillis() - startedAt} ms")
                    return
                }
                lastError = "HTTP $code"
            } catch (t: Throwable) {
                lastError = t.message ?: t.javaClass.simpleName
            }
            try {
                Thread.sleep(250)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                throw IllegalStateException("等待引擎启动被中断")
            }
        }
        throw IllegalStateException(
            "创造引擎启动超时（${STARTUP_TIMEOUT_MS / 1000}s）：" +
                lastError.ifBlank { serverLogTail(8) }
        )
    }

    private fun postGenerate(
        params: CreationParams,
        onProgress: (CreationProgress) -> Unit,
        onPreview: (Bitmap) -> Unit,
    ): CreationOutcome {
        val seed = params.resolvedSeed()
        val payload = JSONObject().apply {
            put("prompt", params.prompt)
            put("negative_prompt", params.negativePrompt)
            put("steps", params.steps)
            put("cfg", params.cfg.toDouble())
            put("seed", seed)
            put("width", params.width)
            put("height", params.height)
            put("scheduler", params.scheduler)
            put("denoise_strength", 0.6)
            put("use_opencl", params.useOpenCl)
            put("preview_format", "jpeg")
            put("output_format", "png")
            put("show_diffusion_process", true)
            // Target at most ten intermediate images; final PNG is independent.
            put("show_diffusion_stride", ((params.steps + 9) / 10).coerceAtLeast(1))
        }
        val startedAt = System.currentTimeMillis()
        var connection: HttpURLConnection? = null
        try {
            connection = openLocal("$BASE_URL/generate").apply {
                requestMethod = "POST"
                connectTimeout = 20_000
                readTimeout = 0
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
            }
            activeConnection = connection
            connection.outputStream.use { out ->
                out.write(payload.toString().toByteArray(Charsets.UTF_8))
            }
            val code = connection.responseCode
            if (code !in 200..299) {
                val body = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText() }
                }.getOrNull().orEmpty()
                throw IOException("生成请求失败（HTTP $code）：${extractError(body)}")
            }
            return connection.inputStream.use { stream ->
                val reader = BufferedReader(InputStreamReader(stream))
                var finalImage: Bitmap? = null
                var finalFormat = "png"
                var imageWidth = params.width
                var imageHeight = params.height
                var channels = 4
                var responseSeed = seed
                var generationMs = 0L
                var nextPreviewAt = 0L
                var line = reader.readLine()
                while (line != null) {
                    if (cancelRequested.get()) throw CreationCancelledException()
                    if (line.startsWith("data:")) {
                        val data = line.substring(5).trim()
                        if (data.isNotEmpty() && data != "[DONE]") {
                            val message = runCatching { JSONObject(data) }.getOrNull()
                            if (message != null) {
                                when (message.optString("type")) {
                                    "progress" -> {
                                        val step = message.optInt("step")
                                        val total = message.optInt("total_steps")
                                        val encoded = message.optString("image")
                                        // Some backends ignore stride or deliver progress in bursts.
                                        val now = android.os.SystemClock.elapsedRealtime()
                                        if (encoded.isNotEmpty() && now >= nextPreviewAt) {
                                            nextPreviewAt = now + 200L
                                            val preview = decodeImage(
                                                encoded,
                                                message.optString("format", "jpeg"),
                                                0, 0, 4,
                                                preview = true,
                                            )
                                            if (preview != null) onPreview(preview)
                                        }
                                        onProgress(
                                            CreationProgress(
                                                step = step,
                                                totalSteps = total,
                                                elapsedMs = System.currentTimeMillis() - startedAt,
                                            )
                                        )
                                    }

                                    "complete" -> {
                                        finalFormat = message.optString("format", "png")
                                        imageWidth = message.optInt("width", params.width)
                                        imageHeight = message.optInt("height", params.height)
                                        channels = message.optInt("channels", 4)
                                        responseSeed = message.optLong("seed", seed)
                                        generationMs = message.optLong(
                                            "generation_time_ms",
                                            System.currentTimeMillis() - startedAt,
                                        )
                                        finalImage = decodeImage(
                                            message.optString("image"),
                                            finalFormat,
                                            imageWidth,
                                            imageHeight,
                                            channels,
                                        )
                                    }

                                    "error" -> throw IOException(
                                        "生成失败：" + message.optString("message").ifBlank { "未知错误" }
                                    )
                                }
                            }
                        }
                    }
                    line = reader.readLine()
                }
                val bitmap = finalImage
                    ?: throw IOException("引擎没有返回生成结果：" + serverLogTail(8))
                CreationOutcome.Success(
                    bitmap = bitmap,
                    seed = responseSeed,
                    elapsedMs = generationMs,
                    width = imageWidth,
                    height = imageHeight,
                )
            }
        } finally {
            runCatching { connection?.disconnect() }
            if (activeConnection === connection) activeConnection = null
        }
    }

    private fun decodeImage(
        encoded: String,
        format: String,
        width: Int,
        height: Int,
        channels: Int,
        preview: Boolean = false,
    ): Bitmap? {
        if (encoded.isEmpty()) return null
        val bytes = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        if (format == "png" || format == "jpeg") {
            val options = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                // Progress previews are thrown away every step; decoding them at
                // half resolution keeps the per-step garbage small.
                if (preview) inSampleSize = 2
            }
            return runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) }.getOrNull()
        }
        if (width <= 0 || height <= 0) return null
        val pixelCount = width * height
        if (channels != 3 && channels != 4) return null
        if (bytes.size < pixelCount * channels) return null
        val pixels = IntArray(pixelCount)
        var index = 0
        for (i in 0 until pixelCount) {
            val r = bytes[index].toInt() and 0xFF
            val g = bytes[index + 1].toInt() and 0xFF
            val b = bytes[index + 2].toInt() and 0xFF
            val a = if (channels == 4) bytes[index + 3].toInt() and 0xFF else 0xFF
            pixels[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
            index += channels
        }
        return runCatching {
            Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        }.getOrNull()
    }

    private fun httpGet(url: String, timeoutMs: Int): Int {
        val connection = openLocal(url).apply {
            connectTimeout = timeoutMs
            readTimeout = timeoutMs
            requestMethod = "GET"
        }
        return try {
            connection.responseCode
        } finally {
            runCatching { connection.disconnect() }
        }
    }

    private fun openLocal(url: String): HttpURLConnection =
        (URL(url).openConnection(Proxy.NO_PROXY) as HttpURLConnection)

    private fun extractError(body: String): String {
        if (body.isBlank()) return "无响应内容"
        return runCatching {
            val o = JSONObject(body)
            o.optJSONObject("error")?.optString("message")
                ?: o.optString("error")
        }.getOrNull()?.takeIf { it.isNotBlank() } ?: body.take(300)
    }

    companion object {
        const val CORE_LIB = "libcreation_core.so"
        const val DIT_LIB = "libdit_engine.so"
        const val PORT = 18087
        const val BASE_URL = "http://127.0.0.1:$PORT"
        private const val STARTUP_TIMEOUT_MS = 120_000L

        /**
         * Exact remaining work before generation can run. Shown verbatim in the
         * UI and repeated in docs/creation-handoff.md.
         */
        val BUILD_STEPS: List<String> = listOf(
            "1. 准备 Local Dream 源码与子模块：git clone --recurse-submodules https://github.com/xororz/local-dream.git F:\\work\\gh\\local-dream",
            "2. 安装 NDK r28（CMakePresets 默认 /data/android-ndk-r28，可改 ANDROID_NDK_ROOT）与 Qualcomm AI Runtime SDK 2.51.0.260929，导出 QNN_SDK_ROOT。",
            "3. 在 app/src/main/cpp 执行 bash build.sh（CMake 预设 android-release，Ninja，arm64-v8a，android-21，c++_static）。",
            "4. 把 build/android/bin/arm64-v8a/libstable_diffusion_core.so 复制为 app/src/main/jniLibs/arm64-v8a/libcreation_core.so。",
            "5. 把 libdit_engine.so 放进可选引擎包的 dit/ 目录，FastRPC skel 与 QNN 运行库放进 runtime_libs/。",
            "6. QNN 运行库（libQnnHtp.so、libQnnSystem.so、libQnnHtpV68..V85*.so 含 skel）同样放进可选引擎包的 runtime_libs/。",
            "7. 在包根目录放 engine.json（kind=creation、abi=arm64-v8a、entry=dit/libdit_engine.so），压成 zip；App 内从 设置 → 可选引擎 导入。",
            "8. 没有 QNN SDK 时，可拆 LocalDream_armv8a_*.apk：lib/arm64-v8a/libstable_diffusion_core.so → libcreation_core.so（jniLibs），lib/arm64-v8a/libdit_engine.so → 可选引擎包 dit/。",
            "9. Lead 按 docs/creation-handoff.md 第 3 节添加 Manifest 权限（EXECUTE_PRIVATE_BINARY 等），然后在同一 checkout 上串行编译。",
            "10. 下载任一内置模型（创造页 → 模型库 → 下载），或把 Local Dream 模型目录打成 zip 再本地导入。",
            "11. 重新打开创造页，引擎状态应显示「就绪」，再点生成。",
        )
    }
}
