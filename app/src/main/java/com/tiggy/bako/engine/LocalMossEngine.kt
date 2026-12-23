package com.tiggy.bako.engine

import android.content.Context
import android.graphics.BitmapFactory
import com.tiggy.bako.data.*
import kotlinx.coroutines.*
import java.io.File
import java.io.IOException
import java.util.Locale

class LocalMossEngine(private val context: Context, private val repository: MossModelRepository) : AutoCloseable {
    private val outputDirectory = File(context.getExternalFilesDir(null) ?: context.filesDir, "outputs")
    @Volatile private var activeWorker: InferenceWorkerClient? = null
    @Volatile private var cancelRequested = false
    suspend fun executeGeneration(jobId: String, settings: MossSettings, threadsOverride: Int? = null, onUpdate: (EngineUpdate) -> Unit = {}): MossGenerationResult = withContext(Dispatchers.IO) {
        require(jobId.matches(Regex("[A-Za-z0-9_-]{1,128}"))) { "MOSS 任务 ID 无效" }; cancelRequested = false; currentCoroutineContext().ensureActive(); settings.validateLocal()
        val modelStatus = repository.status(); check(modelStatus.ready) { modelStatus.message }; ArmCpuCapabilities.requireArmv82DotprodFp16("MOSS 图像推理"); check(NativeEngineBridge.isSdEngineAvailable(context)) { "本机 MOSS 推理库未安装" }
        check(activeWorker == null) { "已有 MOSS 本机任务正在执行" }
        if (!outputDirectory.isDirectory && !outputDirectory.mkdirs()) throw IOException("无法创建 MOSS 输出目录")
        val outputFile = File(outputDirectory, "$jobId.png"); val partialFile = File(outputDirectory, "$jobId.part.png"); check(!outputFile.exists()) { "MOSS 输出文件已存在" }
        partialFile.delete(); val effectiveThreads = (threadsOverride ?: settings.local.threads).coerceIn(2, 8)
        LocalLlamaChatEngine.configureHexagonSkels(context, "burst")
        val sftFile = repository.artifactPath(MossModelRepository.SFT_FILE)
        val canUseHexagonNpu = settings.local.useOpenCl &&
            !SdAccelFallbackGuard.hasFailed(SdAccelFallbackGuard.BACKEND_SD_HEXAGON) &&
            runCatching { LocalLlamaChatEngine.probeBackends().hasHexagonRuntime }.getOrDefault(false)
        val effectiveUseOpenCl = settings.local.useOpenCl && !canUseHexagonNpu &&
            !SdAccelFallbackGuard.hasFailed(SdAccelFallbackGuard.BACKEND_SD_OPENCL)
        val effectiveDiskStreaming = canUseHexagonNpu && sftFile.length() > 2_650_000_000L
        val effectiveMaxVramGb = if (effectiveDiskStreaming) 2.2f else null
        val options = SdCliMossOptions(diffusionModel = sftFile,
            textEncoder = repository.artifactPath(MossModelRepository.TEXT_ENCODER_FILE), vae = repository.artifactPath(MossModelRepository.VAE_FILE),
            tokenizer = repository.artifactPath(MossModelRepository.TOKENIZER_FILE), output = partialFile, prompt = settings.localModelPrompt(),
            negativePrompt = settings.negativePrompt, width = settings.local.width, height = settings.local.height, steps = settings.local.steps, seed = settings.seed,
            cfg = settings.local.cfg, shift = settings.shift, threads = effectiveThreads, useOpenCl = effectiveUseOpenCl,
            useHexagonNpu = canUseHexagonNpu, vaeTiling = settings.local.vaeTiling, diskStreaming = effectiveDiskStreaming, maxVramGb = effectiveMaxVramGb)
        val worker = InferenceWorkerClient(context)
        try {
            val backendLabel = when { canUseHexagonNpu -> "Hexagon HTP0 NPU"; effectiveUseOpenCl -> "OpenCL"; else -> "CPU" }
            onUpdate(EngineUpdate(0f, "正在启动 MOSS 本机", "stable-diffusion.cpp · $backendLabel · ${settings.local.steps} 步")); activeWorker = worker
            if (cancelRequested) throw CancellationException("已取消 MOSS 本机生成")
            val mossTeleToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginStageWorkload(
                modality = "image",
                backendLabel = backendLabel,
                phase = com.tiggy.bako.telemetry.InferencePhase.Diffusion,
                stageLabel = "启动"
            )
            val openClCacheDir = File(context.cacheDir, "opencl-kernels").apply { mkdirs() }.absolutePath
            suspend fun runOnce(cmdOptions: SdCliMossOptions): Pair<Int, String> {
                val parser = SdCliProgressParser(); val tailLock = Any(); var tail = ""
                val code = worker.run(jobId = jobId, engine = InferenceWorkerProtocol.ENGINE_SD, args = buildSdCliMossCommand(cmdOptions), openClCacheDir = openClCacheDir) { chunk ->
                    synchronized(tailLock) { tail = (tail + chunk).takeLast(4_000); parser.feed(chunk).forEach { event -> dispatchEvent(event, mossTeleToken, onUpdate) } }
                }
                synchronized(tailLock) { parser.finish().forEach { event -> dispatchEvent(event, mossTeleToken, onUpdate) } }
                return code to tail
            }
            val usedAccel = canUseHexagonNpu || effectiveUseOpenCl
            var workerCrashed = false
            var crashError: InferenceWorkerClient.WorkerCrashedException? = null
            var exitCode = 1
            var outputTail = ""
            try {
                try {
                    val res = runOnce(options)
                    exitCode = res.first; outputTail = res.second
                } catch (crashed: InferenceWorkerClient.WorkerCrashedException) {
                    workerCrashed = true; crashError = crashed
                }
                currentCoroutineContext().ensureActive()
                if (cancelRequested) throw CancellationException("已取消 MOSS 本机生成")
                val shouldFallback = SdAccelFallbackGuard.shouldFallbackToCpu(
                    usedAccelerator = usedAccel,
                    isCancelled = cancelRequested,
                    workerCrashed = workerCrashed,
                    exitCode = exitCode,
                    outputValid = partialFile.length() >= 128L,
                    outputTail = outputTail
                )
                if (shouldFallback) {
                    SdAccelFallbackGuard.recordFailure(if (canUseHexagonNpu) SdAccelFallbackGuard.BACKEND_SD_HEXAGON else SdAccelFallbackGuard.BACKEND_SD_OPENCL)
                    partialFile.delete()
                    val fb = if (canUseHexagonNpu) "Hexagon NPU 异常或不可用，自动回退 CPU 稳定模式重试…" else "OpenCL GPU 异常，自动回退 CPU 稳定模式重试…"
                    onUpdate(EngineUpdate(0.02f, fb, "切换 CPU 后端重试"))
                    com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "回退 CPU", backendLabel = "CPU", turnToken = mossTeleToken)
                    val retry = runOnce(options.copy(useOpenCl = false, useHexagonNpu = false, diskStreaming = false, maxVramGb = null))
                    exitCode = retry.first; outputTail = retry.second; workerCrashed = false; crashError = null
                    currentCoroutineContext().ensureActive()
                    if (cancelRequested) throw CancellationException("已取消 MOSS 本机生成")
                } else if (workerCrashed && crashError != null) {
                    throw crashError
                }
            } finally {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.endStageWorkload(mossTeleToken)
            }
            if (exitCode != 0 || partialFile.length() < 128L) {
                val detail = outputTail.replace(ANSI, "").trim().takeLast(600)
                throw IOException("MOSS 本机生成失败（退出码 $exitCode）${if (detail.isEmpty()) "" else "\n$detail"}")
            }
            if (outputFile.exists() || !partialFile.renameTo(outputFile)) throw IOException("无法保存 MOSS 图像")
            val bitmap = BitmapFactory.decodeFile(outputFile.absolutePath) ?: throw IOException("本机输出不是可识别的图片")
            val dimensions = try {
                bitmap.width to bitmap.height
            } finally {
                bitmap.recycle()
            }
            if (dimensions != (settings.local.width to settings.local.height)) {
                outputFile.delete()
                throw IOException("MOSS 输出尺寸 ${dimensions.first}×${dimensions.second} 与请求 ${settings.local.width}×${settings.local.height} 不一致")
            }
            val result = MossGenerationResult(outputFile, dimensions.first, dimensions.second); onUpdate(EngineUpdate(1f, "MOSS 本机图像已保存", outputFile.name))
            result
        } catch (error: Throwable) {
            outputFile.delete()
            if (error is CancellationException || cancelRequested) throw CancellationException("已取消 MOSS 本机生成")
            throw error
        } finally {
            activeWorker = null; partialFile.delete(); cancelRequested = false
        }
    }
    fun cancelGeneration() {
        cancelRequested = true
        activeWorker?.cancel()
    }
    override fun close() = cancelGeneration()
    private fun dispatchEvent(event: SdCliEvent, teleToken: Long, onUpdate: (EngineUpdate) -> Unit) {
        val seconds = event.finishedSeconds?.let { " · ${it.formatSeconds()}" }.orEmpty()
        when (event.stage) {
            SdCliStage.Loading -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "加载", turnToken = teleToken)
                onUpdate(EngineUpdate(null, "正在加载 MOSS 模型"))
            }
            SdCliStage.TextEncoding -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "编码", turnToken = teleToken)
                onUpdate(EngineUpdate(0.05f, "文本编码完成$seconds"))
            }
            SdCliStage.Denoising -> if (event.step > 0) {
                val progress = 0.1f + 0.75f * event.step.toFloat() / event.totalSteps; val timing = event.secondsPerStep?.let { " · ${it.formatSeconds()}/步" }.orEmpty()
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "去噪", stepCurrent = event.step, stepTotal = event.totalSteps, secondsPerStep = event.secondsPerStep, turnToken = teleToken)
                onUpdate(EngineUpdate(progress, "去噪 ${event.step}/${event.totalSteps}", "采样 ${event.step}/${event.totalSteps}$timing"))
            }
            SdCliStage.Decoding -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "解码", turnToken = teleToken)
                onUpdate(EngineUpdate(0.88f, "正在解码图像", "采样完成$seconds"))
            }
            SdCliStage.Saving -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "保存", turnToken = teleToken)
                onUpdate(EngineUpdate(if (event.completed) 0.99f else 0.96f, "正在保存图像", if (event.completed) "推理完成$seconds" else "解码完成$seconds"))
            }
        }
    }
    private companion object { val ANSI = Regex("\u001B\\[[0-9;]*[A-Za-z]") }
}

private fun Float.formatSeconds(): String = if (this > 0) String.format(Locale.US, "%.2fs", this) else "耗时未知"
