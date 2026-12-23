package com.tiggy.bako.engine

import android.content.Context
import android.net.Uri
import com.tiggy.bako.data.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.util.UUID

data class LocalApiModelInfo(val id: String, val name: String, val modality: String, val engine: String, val supportsVision: Boolean = false, val contextLength: Int? = null,
    val effortOptions: List<ModelEffortOption> = emptyList()) {
    val capabilityProfile: ModelCapabilityProfile
        get() = ModelCapabilityProfile(nativeContextLength = contextLength, effortOptions = effortOptions.ifEmpty { listOf(ModelEffortOption(ReasoningEffort.Off, "off")) })
}

data class LocalChatCompletionOutput(val modelId: String, val text: String, val reasoning: String, val promptTokens: Int, val completionTokens: Int, val prefillMs: Long = 0L, val decodeMs: Long = 0L)

data class LocalArtifactOutput(val file: File, val mimeType: String, val modelId: String, val summary: String = "")

/**
 * Abstract execution contract shared by the Local API Server (for HTTP/SSE clients)
 * and the Omni Agent Harness (for in-app multimodal tool orchestration).
 */
interface LocalApiBackend {
    fun listReadyModels(): List<LocalApiModelInfo>
    fun listSavedVoiceProfiles(): List<SpeechVoiceProfile>
    suspend fun chatCompletion(requestedModelId: String, messages: List<Pair<String, String>>, imagePaths: List<String> = emptyList(), maxTokens: Int = 2048, contextTokens: Int = 4096,
        temperature: Float = 0.7f, topP: Float = 0.9f, repeatPenalty: Float = 1.1f, thinking: Boolean = false, reasoningEffort: ReasoningEffort = ReasoningEffort.fromLegacy(thinking),
        thinkingBudgetTokens: Int = 0, onDelta: (String) -> Boolean = { true }): LocalChatCompletionOutput
    /** Session-aware overload so multi-turn Agent loops retain isolated per-conversation disk KV caches across model eviction. */
    suspend fun chatCompletionWithSession(sessionKey: String, requestedModelId: String, messages: List<Pair<String, String>>, imagePaths: List<String> = emptyList(), maxTokens: Int = 2048,
        contextTokens: Int = 4096, temperature: Float = 0.7f, topP: Float = 0.9f, repeatPenalty: Float = 1.1f, thinking: Boolean = false,
        reasoningEffort: ReasoningEffort = ReasoningEffort.fromLegacy(thinking), thinkingBudgetTokens: Int = 0, onDelta: (String) -> Boolean = { true }): LocalChatCompletionOutput =
        chatCompletion(requestedModelId, messages, imagePaths, maxTokens, contextTokens, temperature, topP, repeatPenalty, thinking, reasoningEffort, thinkingBudgetTokens, onDelta)
    suspend fun embedTexts(requestedModelId: String, inputs: List<String>): Pair<String, List<FloatArray>>
    suspend fun synthesizeSpeech(text: String, requestedModelId: String = "", voiceId: String = "", language: String = "auto", referenceAudioFile: File? = null,
        referenceText: String = "", voiceProfileId: String = "", onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun transcribeAudio(audioFile: File, requestedModelId: String = "", language: String = "auto", onProgress: (String) -> Unit = {}): AsrRecord
    suspend fun recognizeDocument(imageFile: File, mode: OcrTaskMode = OcrTaskMode.DocumentMarkdown, requestedModelId: String = "", onProgress: (String) -> Unit = {}): OcrRecord
    suspend fun generateImage(prompt: String, requestedModelId: String = "", width: Int = 512, height: Int = 512, steps: Int = 4, seed: Long = 0L, onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun generateMusic(style: String, lyrics: String = "", title: String = "", durationSec: Int = 30, bpm: Int = 110, requestedModelId: String = "", onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun generateVideo(prompt: String, inputImageFile: File? = null, width: Int = 480, height: Int = 832, numFrames: Int = 17, steps: Int = 4, requestedModelId: String = "",
        onProgress: (String) -> Unit = {}): LocalArtifactOutput
    suspend fun runDecision(stateText: String, questions: List<DecisionQuestion>, requestedModelId: String = ""): Pair<String, DecisionResult>
    suspend fun searchKnowledgeBases(query: String, knowledgeBaseId: String? = null, topK: Int = 5): List<KnowledgeHit>
    fun cancelCurrent()
    suspend fun unloadAll()
}

/**
 * Unified, memory-safe on-device runtime bridging all 8 local Omni Pocket modalities + RAG + Embeddings.
 * Registers with [LocalInferenceCoordinator] so API requests, Agent tool calls, and UI screens share
 * mutually-exclusive heavy model memory cleanly without OOM.
 */
class LocalMultimodalRuntime private constructor(context: Context) : LocalApiBackend {
    private val appContext = context.applicationContext
    private val coordinator = LocalInferenceCoordinator.shared
    private val hubRepo = InstalledHubModelsRepository.get(appContext)
    private val llmRepo = LlmModelRepository(appContext)
    private val qwenImageRepo = ModelRepository(appContext)
    private val mossRepo = MossModelRepository(appContext)
    private val kbStore = KnowledgeBaseStore.get(appContext)
    private val asrBuiltInRepo = PackagedModelRepository(appContext, "sensevoice_asr.json", "models/sensevoice_asr", "SenseVoice-Small")
    private val ocrBuiltInRepo = PackagedModelRepository(appContext, "paddleocr_vl.json", "models/paddleocr_vl", "PaddleOCR-VL 1.5")
    private val upscalerRepo = PackagedModelRepository(appContext, "realesrgan_x4.json", "models/realesrgan_x4", "Real-ESRGAN 4×")
    private val mattingRepo = PackagedModelRepository(appContext, "birefnet_lite.json", "models/birefnet_lite", "BiRefNet-lite")
    private val llamaChatLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ArmCpuCapabilities.requireArmv82DotprodFp16("GGUF 对话")
        LocalLlamaChatEngine()
    }
    private val llamaChat: LocalLlamaChatEngine get() = llamaChatLazy.value
    private suspend fun unloadLlamaChatIfInitialized() { if (llamaChatLazy.isInitialized()) llamaChatLazy.value.unload() }
    private val mnnChat = LocalLlmEngine(File(appContext.cacheDir, "api-mnn-runtime"))
    private val embedEngine = LocalLlamaEmbeddingEngine()
    private val decisionEngine = LocalDecisionEngine(File(appContext.cacheDir, "api-decision-runtime"))
    private val speechEngine = SpeechEngine(appContext, hubRepo)
    private val asrEngine = AsrEngine(appContext)
    private val ocrEngine = OcrEngine(appContext)
    private val enhanceEngine = ImageEnhanceEngine(appContext)
    private val mossEngine = LocalMossEngine(appContext, mossRepo)
    private val sdImageEngine = LocalSdImageEngine(appContext, hubRepo)
    private val musicEngine = MusicEngine(appContext, hubRepo)
    private val videoEngine = VideoEngine(appContext, hubRepo)
    private val opMutex = Mutex()
    private val evictionKey = "local-api:runtime"
    private val speechPrefs = appContext.getSharedPreferences("omni_speech_settings", Context.MODE_PRIVATE)
    private val llmPrefs = appContext.getSharedPreferences("llm-settings", Context.MODE_PRIVATE)
    init { coordinator.registerEvictor(evictionKey) { unloadResidentEngines() } }
    private suspend fun unloadResidentEngines() {
        runCatching { unloadLlamaChatIfInitialized() }; runCatching { mnnChat.unload() }; runCatching { embedEngine.unload() }; runCatching { decisionEngine.unload() }; runCatching { ocrEngine.unload() }
    }
    override fun listSavedVoiceProfiles(): List<SpeechVoiceProfile> = SpeechVoiceProfile.parseList(speechPrefs.getString("voice_profiles_json", null)).filter { File(it.audioPath).isFile }
    override fun listReadyModels(): List<LocalApiModelInfo> {
        hubRepo.refresh(); val out = mutableListOf<LocalApiModelInfo>()
        llmRepo.catalog.forEach { spec ->
            val st = runCatching { llmRepo.status(spec.id) }.getOrNull() ?: return@forEach
            if (!st.ready) return@forEach
            when (spec.kind) {
                LlmModelKind.Chat -> {
                    val isGguf = spec.engine == LlmModelEngine.LlamaGguf; val entryFile = if (isGguf) spec.ggufEntryFile?.let { File(st.directory, it) } else null
                    val caps = GgufHeaderParser.inspectModelCapabilities(entryFile = entryFile, modelNameHint = spec.name, isMnn = !isGguf)
                    out += LocalApiModelInfo(id = spec.id, name = spec.name, modality = "chat", engine = if (isGguf) "llama.cpp" else "mnn",
                        supportsVision = spec.ggufMmprojFile != null || !isGguf, contextLength = caps.nativeContextLength, effortOptions = caps.effortOptions)
                }
                LlmModelKind.Decision -> out += LocalApiModelInfo(id = spec.id, name = spec.name, modality = "decision", engine = "llama.cpp")
            }
        }
        hubRepo.models.value.forEach { m ->
            val entry = hubRepo.entryFile(m)
            if (!entry.isFile && !entry.isDirectory) return@forEach
            val modality = when (m.type) {
                HubModelType.GgufChat, HubModelType.MnnChat -> "chat"; HubModelType.Embedding -> "embedding"; HubModelType.SpeechTts -> "tts"; HubModelType.SpeechAsr -> "asr"
                HubModelType.SpeechS2S -> "s2s"; HubModelType.DocumentOcr -> "ocr"; HubModelType.SdImage -> "image"; HubModelType.ImageUpscaler -> "upscaler"
                HubModelType.ImageMatting -> "matting"; HubModelType.MusicAudio -> "music"; HubModelType.VideoWan -> "video"; HubModelType.DecisionGguf -> "decision"
            }
            val caps = when (m.type) {
                HubModelType.GgufChat -> GgufHeaderParser.inspectModelCapabilities(entry, m.name, isMnn = false)
                HubModelType.MnnChat -> GgufHeaderParser.inspectModelCapabilities(null, m.name, isMnn = true); else -> null
            }
            out += LocalApiModelInfo(id = m.id, name = m.name, modality = modality, engine = m.type.wire,
                supportsVision = hubRepo.hasVisionSupport(m), contextLength = caps?.nativeContextLength, effortOptions = caps?.effortOptions ?: emptyList())
        }
        if (speechEngine.missingComponents("").isEmpty()) { out += LocalApiModelInfo("ming3_tts", "Ming-3.0-tts 0.5B", "tts", "audio.cpp") }
        if (asrBuiltInRepo.status().ready) { out += LocalApiModelInfo(AsrSettings.BUILTIN_SENSEVOICE_ID, "SenseVoice-Small", "asr", "audio.cpp") }
        if (ocrBuiltInRepo.status().ready) { out += LocalApiModelInfo(OcrRecord.BUILTIN_PADDLEOCR_ID, "PaddleOCR-VL 1.5", "ocr", "llama.cpp", supportsVision = true) }
        if (qwenImageRepo.status().ready) { out += LocalApiModelInfo("qwen_image21", "Qwen-Image 2.1", "image", "mnn") }
        if (mossRepo.status().ready) { out += LocalApiModelInfo("moss_image", "MOSS-Image", "image", "stable-diffusion.cpp") }
        if (upscalerRepo.status().ready) { out += LocalApiModelInfo("realesrgan_x4", "Real-ESRGAN 4×", "upscaler", "stable-diffusion.cpp") }
        if (mattingRepo.status().ready) { out += LocalApiModelInfo("birefnet_lite", "BiRefNet-lite", "matting", "onnxruntime") }
        if (musicEngine.missingComponents("").isEmpty()) { out += LocalApiModelInfo("yue2_music", "YuE2-3B Music", "music", "audio.cpp") }
        if (videoEngine.runtimeStatus("").localReady) { out += LocalApiModelInfo("wan22_video", "Wan2.2 Video", "video", "stable-diffusion.cpp") }
        return out.distinctBy { it.id }
    }
    override suspend fun chatCompletion(requestedModelId: String, messages: List<Pair<String, String>>, imagePaths: List<String>, maxTokens: Int, contextTokens: Int, temperature: Float, topP: Float, repeatPenalty: Float,
        thinking: Boolean, reasoningEffort: ReasoningEffort, thinkingBudgetTokens: Int, onDelta: (String) -> Boolean): LocalChatCompletionOutput =
        chatCompletionWithSession("", requestedModelId, messages, imagePaths, maxTokens, contextTokens, temperature, topP, repeatPenalty, thinking, reasoningEffort, thinkingBudgetTokens, onDelta)
    override suspend fun chatCompletionWithSession(sessionKey: String, requestedModelId: String, messages: List<Pair<String, String>>, imagePaths: List<String>, maxTokens: Int, contextTokens: Int,
        temperature: Float, topP: Float, repeatPenalty: Float, thinking: Boolean, reasoningEffort: ReasoningEffort, thinkingBudgetTokens: Int, onDelta: (String) -> Boolean): LocalChatCompletionOutput =
        withContext(Dispatchers.IO) { opMutex.withLock {
        val target = resolveChatTarget(requestedModelId); val threads = llmPrefs.getInt("threads", 4).coerceIn(2, 8)
        // Inherit the user's Chat context window and max-output settings when the API client omits them.
        val effectiveContextTokens = maxOf(contextTokens, llmPrefs.getInt("contextTokens", 8192)).coerceIn(1024, 1_048_576)
        val effectiveMaxTokens = if (maxTokens > 0) { maxTokens.coerceIn(16, 65_536) } else { llmPrefs.getInt("maxNewTokens", 8192).coerceAtLeast(128).coerceAtMost(65_536) }
        val kvPrecision = runCatching { KvCachePrecision.valueOf(llmPrefs.getString("ggufKvPrecision", KvCachePrecision.Q8_0.name).orEmpty()) }.getOrDefault(KvCachePrecision.Q8_0)
        val backend = GgufComputeBackend.fromPref(raw = llmPrefs.getString("ggufBackend", null), legacyGpuFlag = llmPrefs.getBoolean("ggufUseVulkanGpu", false)); val mnnOpenCl = llmPrefs.getBoolean("mnnUseOpenCl", false)
        // Reuse a stable per-session / per-model conversation key so LlamaChatSession's exact token-level
        // commonPrefix() and disk KV snapshot restore kick in across multi-turn tool loops & weight eviction.
        val convId = sessionKey.trim().ifBlank { "local-api-${target.id}" }
        val sampling = ChatSamplingParams(temperature = temperature, topP = topP, repeatPenalty = repeatPenalty); val normalizedMessages = ensureSystemMessage(messages)
        val result = coordinator.withInferenceWaiting("local-api:chat:${target.id}") {
            runCatching { embedEngine.unload() }; runCatching { decisionEngine.unload() }; runCatching { ocrEngine.unload() }
            if (target.isGguf) {
                ArmCpuCapabilities.requireArmv82DotprodFp16("GGUF 对话")
                mnnChat.unload(); LocalLlamaChatEngine.configureCacheDir(File(appContext.cacheDir, "llama-cl"))
                LocalLlamaChatEngine.configureKvCacheDir(File(appContext.cacheDir, "llama-kv")); LocalLlamaChatEngine.configureHexagonSkels(appContext, "burst")
                var activeBackend = LocalLlamaChatEngine.resolveEffectiveBackend(backend)
                com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(appContext, "agent", "gguf_load model=${target.id} backend=${activeBackend.prefKey} ctx=$effectiveContextTokens kv=${kvPrecision.name} vision=${target.mmprojFile != null}")
                var err = llamaChat.load(modelFile = target.entryFile, modelKey = target.id, threads = threads, contextTokens = effectiveContextTokens, kvPrecision = kvPrecision,
                    backend = activeBackend, mmprojFile = target.mmprojFile)
                if (err != null && activeBackend != GgufComputeBackend.Cpu) {
                    LocalLlamaChatEngine.recordFailedBackend(activeBackend); runCatching { llamaChat.unload() }; activeBackend = GgufComputeBackend.Cpu
                    err = llamaChat.load(modelFile = target.entryFile, modelKey = target.id, threads = threads, contextTokens = effectiveContextTokens, kvPrecision = kvPrecision,
                        backend = GgufComputeBackend.Cpu, mmprojFile = target.mmprojFile)
                }
                check(err == null) { err ?: "加载 GGUF 模型失败" }; var emittedAny = false
                val loadedCtx = llamaChat.effectiveContextTokens.takeIf { it > 0 } ?: effectiveContextTokens
                val safeMaxTokens = ChatEngineGuards.clampMaxNewTokens(effectiveMaxTokens, loadedCtx, maxOf(256, ChatEngineGuards.estimatePromptTokens(normalizedMessages) + 128))
                var nativeResult = try {
                    val teleToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginLlmTurn(modality = "agent", backendLabel = llamaChat.activeBackendLabel.ifBlank { activeBackend.name })
                    var teleEnded = false
                    try {
                        val r = llamaChat.generate(conversationId = convId, messages = normalizedMessages, maxNewTokens = safeMaxTokens, thinking = reasoningEffort.isEnabled, sampling = sampling, imagePaths = imagePaths,
                            reasoningEffort = reasoningEffort, thinkingBudgetTokens = thinkingBudgetTokens, callback = LlmStreamCallback { token ->
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.onLlmToken(token, teleToken)
                                emittedAny = true; onDelta(token)
                            })
                        com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, teleToken, completed = r.finish == 0 || r.finish == 2)
                        teleEnded = true
                        r
                    } finally {
                        if (!teleEnded) com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(turnToken = teleToken, completed = false)
                    }
                } catch (e: Throwable) {
                    runCatching { llamaChat.unload() }
                    throw e
                }
                // Auto-trim oldest middle turns if a multi-turn Agent prompt exceeds contextTokens,
                // instead of failing or falsely blacklisting the healthy Hexagon NPU / GPU backend.
                if (nativeResult.error.contains("超过上下文") && normalizedMessages.size > 2) {
                    val trimmed = buildList {
                        add(normalizedMessages.first())
                        addAll(normalizedMessages.takeLast(2))
                    }
                    emittedAny = false
                    val trimToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginLlmTurn(modality = "agent", backendLabel = llamaChat.activeBackendLabel.ifBlank { activeBackend.name })
                    var trimEnded = false
                    nativeResult = try {
                        val r = llamaChat.generate(conversationId = convId, messages = trimmed, maxNewTokens = safeMaxTokens, thinking = reasoningEffort.isEnabled, sampling = sampling,
                            imagePaths = imagePaths, reasoningEffort = reasoningEffort, thinkingBudgetTokens = thinkingBudgetTokens, callback = LlmStreamCallback { token ->
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.onLlmToken(token, trimToken)
                                emittedAny = true; onDelta(token)
                            })
                        com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, trimToken, completed = r.finish == 0 || r.finish == 2)
                        trimEnded = true
                        r
                    } finally {
                        if (!trimEnded) com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(turnToken = trimToken, completed = false)
                    }
                }
                // Mirror LlmViewModel's Adreno Vulkan/NPU fallback: if GPU/NPU fails before emitting any
                // token (e.g. vk::Device::createComputePipeline shader link error), destroy the broken
                // context immediately, blacklist that backend for this process, and retry cleanly on CPU.
                // Never treat logical context-budget or cancellation errors as GPU/NPU hardware faults.
                val isLogicalError = nativeResult.error.contains("超过上下文") || nativeResult.error.contains("已取消")
                val runningOnNonCpu = activeBackend != GgufComputeBackend.Cpu && !llamaChat.activeBackendLabel.startsWith("CPU", ignoreCase = true)
                if (nativeResult.finish == 3 && !emittedAny && runningOnNonCpu && !isLogicalError) {
                    LocalLlamaChatEngine.recordFailedBackend(activeBackend); runCatching { llamaChat.unload() }
                    val cpuErr = llamaChat.load(modelFile = target.entryFile, modelKey = target.id, threads = threads, contextTokens = effectiveContextTokens, kvPrecision = kvPrecision,
                        backend = GgufComputeBackend.Cpu, mmprojFile = target.mmprojFile)
                    if (cpuErr == null) {
                        val cpuCtx = llamaChat.effectiveContextTokens.takeIf { it > 0 } ?: effectiveContextTokens
                        val cpuMaxTokens = ChatEngineGuards.clampMaxNewTokens(effectiveMaxTokens, cpuCtx, maxOf(256, ChatEngineGuards.estimatePromptTokens(normalizedMessages) + 128))
                        nativeResult = try {
                            val cpuToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginLlmTurn(modality = "agent", backendLabel = llamaChat.activeBackendLabel.ifBlank { "CPU" })
                            var cpuEnded = false
                            try {
                                val r = llamaChat.generate(conversationId = convId, messages = normalizedMessages, maxNewTokens = cpuMaxTokens, thinking = reasoningEffort.isEnabled, sampling = sampling,
                                    imagePaths = imagePaths, reasoningEffort = reasoningEffort, thinkingBudgetTokens = thinkingBudgetTokens, callback = LlmStreamCallback { token ->
                                        com.tiggy.bako.telemetry.PerformanceTelemetryHub.onLlmToken(token, cpuToken)
                                        emittedAny = true; onDelta(token)
                                    })
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, cpuToken, completed = r.finish == 0 || r.finish == 2)
                                cpuEnded = true
                                r
                            } finally {
                                if (!cpuEnded) com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(turnToken = cpuToken, completed = false)
                            }
                        } catch (e: Throwable) {
                            runCatching { llamaChat.unload() }
                            throw e
                        }
                    }
                }
                if (nativeResult.error.isNotBlank() && !isLogicalError) {
                    // Never leave a failed/corrupted native Vulkan/GPU context cached for the next request.
                    runCatching { llamaChat.unload() }
                }
                nativeResult
            } else {
                unloadLlamaChatIfInitialized(); val mnnCtx = effectiveContextTokens.coerceAtMost(65_536)
                com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(appContext, "agent", "mnn_load model=${target.id} opencl=$mnnOpenCl ctx=$mnnCtx")
                val err = mnnChat.load(config = target.entryFile, modelKey = target.id, threads = threads, contextTokens = mnnCtx, useOpenCl = mnnOpenCl)
                check(err == null) { err ?: "加载 MNN 模型失败" }
                val mnnMaxTokens = ChatEngineGuards.clampMaxNewTokens(effectiveMaxTokens, mnnCtx, maxOf(256, ChatEngineGuards.estimatePromptTokens(normalizedMessages) + 128))
                val mnnLabel = if (mnnOpenCl) "MNN · OpenCL" else "MNN · CPU"
                val mnnToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginLlmTurn(modality = "agent", backendLabel = mnnLabel)
                var mnnEnded = false
                try {
                    val r = mnnChat.generate(conversationId = convId, messages = normalizedMessages, maxNewTokens = mnnMaxTokens, thinking = reasoningEffort.isEnabled, sampling = sampling,
                        callback = LlmStreamCallback { token ->
                            com.tiggy.bako.telemetry.PerformanceTelemetryHub.onLlmToken(token, mnnToken)
                            onDelta(token)
                        })
                    com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, mnnToken, completed = r.finish == 0 || r.finish == 2)
                    mnnEnded = true
                    r
                } finally {
                    if (!mnnEnded) com.tiggy.bako.telemetry.PerformanceTelemetryHub.endLlmTurn(turnToken = mnnToken, completed = false)
                }
            }
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        if (result.error.isNotBlank()) throw IOException(result.error)
        val (cleanText, reasoning) = splitReasoning(result.text, reasoningEffort.isEnabled)
        LocalChatCompletionOutput(modelId = target.id, text = cleanText, reasoning = reasoning, promptTokens = result.promptTokens.coerceAtLeast(1),
            completionTokens = result.generatedTokens.coerceAtLeast(1), prefillMs = result.prefillUs / 1000L, decodeMs = result.decodeUs / 1000L)
    } }
    override suspend fun embedTexts(requestedModelId: String, inputs: List<String>): Pair<String, List<FloatArray>> =
        withContext(Dispatchers.IO) { opMutex.withLock {
            require(inputs.isNotEmpty()) { "input 不能为空" }; hubRepo.refresh(); val embModels = hubRepo.listByType(HubModelType.Embedding)
            val chosen = embModels.firstOrNull { it.id == requestedModelId || it.name.equals(requestedModelId, true) }
                ?: embModels.firstOrNull() ?: throw IOException("本机未安装 Embedding GGUF 模型，请先在模型页下载")
            val entry = hubRepo.entryFile(chosen); check(entry.isFile) { "Embedding 模型文件缺失：${entry.name}" }
            val vectors = coordinator.withInferenceWaiting("local-api:embed:${chosen.id}") {
                val err = embedEngine.load(entry, chosen.id, threads = 4, contextTokens = 1024); check(err == null) { err ?: "加载 Embedding 模型失败" }
                inputs.map { text -> embedEngine.embed(text) ?: throw IOException("向量编码失败") }
            } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
            chosen.id to vectors
        } }
    override suspend fun synthesizeSpeech(text: String, requestedModelId: String, voiceId: String, language: String, referenceAudioFile: File?, referenceText: String, voiceProfileId: String, onProgress: (String) -> Unit
        ): LocalArtifactOutput = withContext(Dispatchers.IO) { opMutex.withLock {
        val profile = voiceProfileId.takeIf { it.isNotBlank() }?.let { id -> listSavedVoiceProfiles().firstOrNull { it.id == id || it.name.equals(id, ignoreCase = true) } }
        val refFile = referenceAudioFile?.takeIf { it.isFile }
            ?: profile?.audioPath?.let(::File)?.takeIf { it.isFile }
        val refTxt = referenceText.ifBlank { profile?.referenceText.orEmpty() }; val modelId = resolveTtsModelId(requestedModelId)
        val settings = SpeechSettings(text = text, modelId = modelId, mode = if (refFile != null) SpeechTaskMode.Clone else SpeechTaskMode.Speak, language = language.ifBlank { "auto" },
            voiceId = voiceId, referenceAudioPath = refFile?.absolutePath.orEmpty(), referenceAudioLabel = profile?.name ?: refFile?.name.orEmpty(), referenceText = refTxt)
        val clip = coordinator.withInferenceWaiting("local-api:tts:${modelId.ifBlank { "ming3_tts" }}") {
            unloadResidentEngines()
            speechEngine.executeSynthesis(settings) { upd -> upd.stage?.let(onProgress) }
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        MediaLibrarySync.notifyChanged()
        LocalArtifactOutput(file = File(clip.audioPath), mimeType = "audio/wav", modelId = modelId.ifBlank { "ming3_tts" }, summary = "已生成语音 (${String.format(java.util.Locale.US, "%.1fs", clip.durationSec)})")
    } }
    override suspend fun transcribeAudio(audioFile: File, requestedModelId: String, language: String, onProgress: (String) -> Unit): AsrRecord = withContext(Dispatchers.IO) { opMutex.withLock {
        val (modelId, modelName, modelFile, family) = resolveAsrTarget(requestedModelId); val lang = AsrLanguage.entries.firstOrNull { it.code.equals(language, true) } ?: AsrLanguage.Auto
        coordinator.withInferenceWaiting("local-api:asr:$modelId") {
            asrEngine.transcribe(audioFile = audioFile, title = audioFile.nameWithoutExtension, modelFile = modelFile, modelId = modelId, modelName = modelName, family = family,
                settings = AsrSettings(language = lang), onUpdate = { upd -> upd.stage?.let(onProgress) })
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
    } }
    override suspend fun recognizeDocument(imageFile: File, mode: OcrTaskMode, requestedModelId: String, onProgress: (String) -> Unit): OcrRecord = withContext(Dispatchers.IO) { opMutex.withLock {
        val (modelId, modelName, modelFile, mmprojFile, flavor) = resolveOcrTarget(requestedModelId)
        val ocrBackend = GgufComputeBackend.fromPref(appContext.getSharedPreferences("omni_ocr_prefs", Context.MODE_PRIVATE).getString("ocr_backend", "auto"), legacyGpuFlag = false)
        coordinator.withInferenceWaiting("local-api:ocr:$modelId") {
            runCatching { unloadLlamaChatIfInitialized() }; runCatching { mnnChat.unload() }; runCatching { embedEngine.unload() }; runCatching { decisionEngine.unload() }
            ocrEngine.recognize(imageFile = imageFile, title = imageFile.nameWithoutExtension, mode = mode, modelFile = modelFile, mmprojFile = mmprojFile, modelId = modelId,
                modelName = modelName, flavor = flavor, threads = 6, preferredBackend = ocrBackend, onStreamText = {}, onUpdate = { upd -> upd.stage?.let(onProgress) })
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
    } }
    override suspend fun generateImage(prompt: String, requestedModelId: String, width: Int, height: Int, steps: Int, seed: Long, onProgress: (String) -> Unit): LocalArtifactOutput = withContext(Dispatchers.IO) { opMutex.withLock {
        hubRepo.refresh(); val sdModels = hubRepo.listByType(HubModelType.SdImage)
        val qwenReady = qwenImageRepo.status().ready; val mossReady = mossRepo.status().ready
        val wantQwen = requestedModelId.equals("qwen_image21", true) || requestedModelId.contains("qwen-image", true)
        val wantMoss = requestedModelId.equals("moss_image", true)
        val pickedSd = if (requestedModelId.isNotBlank() && !wantQwen && !wantMoss) {
            sdModels.firstOrNull { it.id == requestedModelId || it.name.equals(requestedModelId, true) }
        } else if (!wantQwen && !wantMoss) {
            sdModels.firstOrNull()
        } else { null }
        val jobId = "api_img_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val effectiveSeed = if (seed > 0L) seed else (System.currentTimeMillis() and 0x7FFFFFFFL); val w = width.coerceIn(256, 1024).let { (it / 64) * 64 }.coerceAtLeast(256)
        val h = height.coerceIn(256, 1024).let { (it / 64) * 64 }.coerceAtLeast(256)
        val result = coordinator.withInferenceWaiting("local-api:image:$jobId") {
            unloadResidentEngines()
            when {
                pickedSd != null -> {
                    val base = CustomSdSettings.defaultsFor(pickedSd, CustomSdSettings())
                    val effectiveSteps = if (pickedSd.metadata["sigmas"]?.isNotBlank() == true) base.steps else steps.coerceIn(1, 30)
                    val settings = base.copy(modelId = pickedSd.id, prompt = prompt, width = w, height = h, steps = effectiveSteps, seed = effectiveSeed)
                    pickedSd.id to sdImageEngine.executeGeneration(jobId, settings, threads = 6) { upd -> upd.stage?.let(onProgress) }
                }
                qwenReady && !wantMoss -> {
                    val outDir = File(appContext.filesDir, "omni_images").apply { mkdirs() }
                    val outFile = File(outDir, "$jobId.png")
                    val manifest = qwenImageRepo.readManifest()
                    val useOfficialTurbo = manifest?.features?.contains("official-turbo") == true
                    val useTinyVae = manifest?.hasVae(true) == true
                    val qw = w.coerceIn(320, 512); val qh = h.coerceIn(320, 512)
                    val qSteps = if (useOfficialTurbo) 8 else steps.coerceIn(4, 20)
                    onProgress("正在加载 Qwen-Image 2.1…")
                    val eng = QwenEngine(qwenImageRepo.modelDir, EngineSettings(turbo = !useOfficialTurbo, officialTurbo = useOfficialTurbo, tinyVae = useTinyVae,
                        keepModelsLoaded = false, halfReference = false, cpuThreads = 6, crashMarker = File(appContext.filesDir, "generation.marker")))
                    eng.use { q ->
                        val bmp = q.generate(prompt, qw, qh, qSteps, (effectiveSeed and 0x7FFFFFFFL).toInt(), outFile) { pct -> onProgress("Qwen-Image 2.1 生成中 $pct%") }
                        bmp.recycle()
                    }
                    "qwen_image21" to MossGenerationResult(outFile, qw, qh)
                }
                mossReady -> {
                    val settings = MossSettings(prompt = prompt, seed = effectiveSeed, local = MossLocalSettings(width = w, height = h, steps = steps.coerceIn(1, 20)))
                    "moss_image" to mossEngine.executeGeneration(jobId, settings, threadsOverride = 6) { upd -> upd.stage?.let(onProgress) }
                }
                else -> error("本机未安装图像生成模型（请前往模型页下载 Qwen-Image 2.1 或 FLUX / Z-Image 模型）")
            }
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        val (usedModelId, genRes) = result
        MediaLibrarySync.registerImageArtifact(appContext, genRes.file, prompt, genRes.width, genRes.height, usedModelId)
        LocalArtifactOutput(file = genRes.file, mimeType = "image/png", modelId = usedModelId, summary = "已生成 ${genRes.width}×${genRes.height} 图像")
    } }
    override suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput =
        withContext(Dispatchers.IO) { opMutex.withLock {
            val status = upscalerRepo.status(); check(status.ready) { "请先在模型页下载 Real-ESRGAN 4× 超分模型" }; val modelFile = File(status.directory, "RealESRGAN_x4plus_6B.safetensors").takeIf { it.isFile }
                ?: status.directory.listFiles()?.firstOrNull { it.extension.equals("safetensors", true) }
                ?: throw IOException("未找到 Real-ESRGAN 权重文件")
            val staged = enhanceEngine.stageInputFilePng(inputImageFile, maxInputSide = 512)
            val res = coordinator.withInferenceWaiting("local-api:upscale") {
                enhanceEngine.upscaleEsrgan(staged, modelFile, tileSize = 128, threads = 6) { upd -> upd.stage?.let(onProgress) }
            } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
            MediaLibrarySync.registerImageArtifact(appContext, res.outputFile, "4× 超分 · ${inputImageFile.nameWithoutExtension}", res.width, res.height, "Real-ESRGAN 4×")
            LocalArtifactOutput(file = res.outputFile, mimeType = "image/png", modelId = "realesrgan_x4", summary = "已完成 4× 超分 (${res.width}×${res.height})")
        } }
    override suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput =
        withContext(Dispatchers.IO) { opMutex.withLock {
            val status = mattingRepo.status(); check(status.ready) { "请先在模型页下载 BiRefNet-lite 智能抠图模型" }; val modelFile = status.directory.listFiles()?.firstOrNull { it.extension.equals("onnx", true) }
                ?: throw IOException("未找到 BiRefNet ONNX 权重文件")
            val staged = enhanceEngine.stageInputFilePng(inputImageFile, maxInputSide = 1024)
            val res = coordinator.withInferenceWaiting("local-api:cutout") { enhanceEngine.removeBackground(staged, modelFile) { upd -> upd.stage?.let(onProgress) } } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
            MediaLibrarySync.registerImageArtifact(appContext, res.outputFile, "透明抠图 · ${inputImageFile.nameWithoutExtension}", res.width, res.height, "BiRefNet-lite")
            LocalArtifactOutput(file = res.outputFile, mimeType = "image/png", modelId = "birefnet_lite", summary = "已完成透明背景抠图 (${res.width}×${res.height})")
        } }
    override suspend fun generateMusic(style: String, lyrics: String, title: String, durationSec: Int, bpm: Int, requestedModelId: String, onProgress: (String) -> Unit): LocalArtifactOutput = withContext(Dispatchers.IO) { opMutex.withLock {
        val modelId = if (requestedModelId == "yue2_music") "" else requestedModelId
        val settings = MusicSettings(modelId = modelId, title = title.ifBlank { style.take(24) }, style = style, lyrics = lyrics, targetDurationSec = durationSec.coerceAtLeast(10), bpm = bpm.coerceIn(50, 220))
        val job = MusicJob(title = settings.title, settings = settings)
        val track = coordinator.withInferenceWaiting("local-api:music") { unloadResidentEngines(); musicEngine.executeGeneration(job) { upd -> upd.stage?.let(onProgress) } } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        MediaLibrarySync.notifyChanged()
        LocalArtifactOutput(file = File(track.audioPath), mimeType = "audio/wav", modelId = modelId.ifBlank { "yue2_music" }, summary = "已生成音乐 (${track.durationSec.toInt()}s)")
    } }
    override suspend fun generateVideo(prompt: String, inputImageFile: File?, width: Int, height: Int, numFrames: Int, steps: Int, requestedModelId: String, onProgress: (String) -> Unit
        ): LocalArtifactOutput = withContext(Dispatchers.IO) { opMutex.withLock {
        val modelId = if (requestedModelId == "wan22_video") "" else requestedModelId
        val settings = VideoSettings(modelId = modelId, prompt = prompt, inputImageUri = inputImageFile?.let { Uri.fromFile(it) }, width = width, height = height, numFrames = numFrames, steps = steps.coerceIn(2, 12))
        val job = VideoJob(settings = settings)
        val item = coordinator.withInferenceWaiting("local-api:video") { unloadResidentEngines(); videoEngine.executeGeneration(job) { upd -> upd.stage?.let(onProgress) } } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        MediaLibrarySync.notifyChanged()
        LocalArtifactOutput(file = File(item.videoPath), mimeType = "video/webm", modelId = modelId.ifBlank { "wan22_video" },
            summary = "已生成本地视频 (${item.resolution}, ${String.format(java.util.Locale.US, "%.1fs", item.durationSec)})")
    } }
    override suspend fun runDecision(stateText: String, questions: List<DecisionQuestion>, requestedModelId: String): Pair<String, DecisionResult> = withContext(Dispatchers.IO) { opMutex.withLock {
        hubRepo.refresh(); val decisionHub = hubRepo.listByType(HubModelType.DecisionGguf).firstOrNull { it.id == requestedModelId || it.name.equals(requestedModelId, true) }; val builtInId = "elephant-1"
        val res = coordinator.withInferenceWaiting("local-api:decision") {
            runCatching { unloadLlamaChatIfInitialized() }; runCatching { mnnChat.unload() }; runCatching { embedEngine.unload() }; runCatching { ocrEngine.unload() }; val usedId: String
            if (decisionHub != null) {
                val gguf = hubRepo.entryFile(decisionHub); check(gguf.isFile) { "决策模型文件缺失：${gguf.name}" }; val causal = decisionHub.metadata["attentionMode"] != "block_bidirectional"
                val err = decisionEngine.loadGguf(gguf, "hub:${decisionHub.id}", threads = 6, causalAttention = causal); check(err == null) { err ?: "加载决策模型失败" }; usedId = decisionHub.id
            } else {
                val st = llmRepo.status(builtInId); check(st.ready) { "请先在模型页下载 Elephant-1 决策模型" }; val weights = st.spec.artifacts.first { it.path == LlmModelSpec.DECISION_WEIGHTS }.sha256
                val err = decisionEngine.load(File(st.directory, "config.json"), "${st.spec.revision}:$weights:6", threads = 6); check(err == null) { err ?: "加载 Elephant-1 失败" }; usedId = builtInId
            }
            val slots = decisionEngine.slotLabels(); val plan = planDecisionRequest(stateText, questions, slots.size)
            val raw = decisionEngine.decide(plan.state, plan.suffixes, plan.optionCounts) { _, _ -> true }; check(raw.error.isBlank()) { raw.error }
            usedId to parseDecisionResult(raw.resultJson, plan)
        } ?: throw IOException("本机另一项推理任务正在运行，请稍后重试")
        res
    } }
    override suspend fun searchKnowledgeBases(query: String, knowledgeBaseId: String?, topK: Int): List<KnowledgeHit> = withContext(Dispatchers.IO) {
        val bases = kbStore.listBases(); val targets = if (!knowledgeBaseId.isNullOrBlank()) { bases.filter { it.id == knowledgeBaseId || it.name.equals(knowledgeBaseId, true) } } else { bases }
        val chunks = targets.flatMap { kbStore.loadChunksForBase(it.id) }
        if (chunks.isEmpty()) return@withContext emptyList()
        val queryVec: FloatArray? = runCatching {
            val embModels = hubRepo.listByType(HubModelType.Embedding); val emb = embModels.firstOrNull()
            if (emb != null && chunks.any { it.embedding != null }) {
                embedTexts(emb.id, listOf(query)).second.firstOrNull()
            } else null
        }.getOrNull()
        KnowledgeBaseSearch.rankHybridHits(chunks = chunks, query = query, queryEmbedding = queryVec, topK = topK.coerceIn(1, 20))
    }
    override fun cancelCurrent() {
        if (llamaChatLazy.isInitialized()) llamaChatLazy.value.cancel()
        mnnChat.cancel(); embedEngine.cancel(); decisionEngine.cancel(); speechEngine.cancelGeneration(); asrEngine.cancelActive(); ocrEngine.cancelActive()
        enhanceEngine.cancelActive(); mossEngine.cancelGeneration(); sdImageEngine.cancelGeneration(); musicEngine.cancelGeneration(); videoEngine.cancelGeneration()
    }
    override suspend fun unloadAll() { withContext(Dispatchers.IO) { opMutex.withLock { unloadResidentEngines() } } }
    private data class ResolvedChatTarget(val id: String, val isGguf: Boolean, val entryFile: File, val mmprojFile: File?)
    private fun resolveChatTarget(requestedId: String): ResolvedChatTarget {
        hubRepo.refresh(); val builtInChats = llmRepo.catalog.filter { it.kind == LlmModelKind.Chat }; val hubChats = hubRepo.listByType(HubModelType.GgufChat) + hubRepo.listByType(HubModelType.MnnChat)
        if (requestedId.isNotBlank()) {
            hubChats.firstOrNull { it.id == requestedId || it.name.equals(requestedId, true) }?.let { m ->
                val isGguf = m.type == HubModelType.GgufChat; val entry = if (isGguf) hubRepo.entryFile(m) else File(hubRepo.entryFile(m).parentFile ?: hubRepo.entryFile(m), "config.json")
                if (entry.isFile) return ResolvedChatTarget(m.id, isGguf, entry, hubRepo.mmprojFile(m))
            }
            builtInChats.firstOrNull { it.id == requestedId || it.name.equals(requestedId, true) }?.let { spec ->
                val st = llmRepo.status(spec.id)
                if (st.ready) {
                    val isGguf = spec.engine == LlmModelEngine.LlamaGguf; val entry = if (isGguf) File(st.directory, spec.ggufEntryFile!!) else File(st.directory, "config.json")
                    val mmproj = spec.ggufMmprojFile?.let { File(st.directory, it) }?.takeIf { it.isFile }; return ResolvedChatTarget(spec.id, isGguf, entry, mmproj)
                }
            }
        }
        builtInChats.forEach { spec ->
            val st = runCatching { llmRepo.status(spec.id) }.getOrNull()
            if (st?.ready == true) {
                val isGguf = spec.engine == LlmModelEngine.LlamaGguf; val entry = if (isGguf) File(st.directory, spec.ggufEntryFile!!) else File(st.directory, "config.json")
                val mmproj = spec.ggufMmprojFile?.let { File(st.directory, it) }?.takeIf { it.isFile }; return ResolvedChatTarget(spec.id, isGguf, entry, mmproj)
            }
        }
        hubChats.forEach { m ->
            val isGguf = m.type == HubModelType.GgufChat; val entry = if (isGguf) hubRepo.entryFile(m) else File(hubRepo.entryFile(m).parentFile ?: hubRepo.entryFile(m), "config.json")
            if (entry.isFile) return ResolvedChatTarget(m.id, isGguf, entry, hubRepo.mmprojFile(m))
        }
        throw IOException("本机尚未安装任何对话模型，请先前往模型页下载 GGUF 或 MNN 对话模型")
    }
    private fun resolveTtsModelId(requestedId: String): String {
        if (requestedId.isBlank() || requestedId == "ming3_tts" || requestedId == "tts-1" || requestedId == "tts-1-hd") { return "" }
        hubRepo.refresh(); val match = hubRepo.listByType(HubModelType.SpeechTts).firstOrNull { it.id == requestedId || it.name.equals(requestedId, true) }; return match?.id ?: ""
    }
    private data class ResolvedAsrTarget(val id: String, val name: String, val file: File, val family: AsrFamily)
    private fun resolveAsrTarget(requestedId: String): ResolvedAsrTarget {
        hubRepo.refresh(); val hubAsrs = hubRepo.listByType(HubModelType.SpeechAsr)
        if (requestedId.isNotBlank() && requestedId != AsrSettings.BUILTIN_SENSEVOICE_ID && requestedId != "whisper-1") {
            hubAsrs.firstOrNull { it.id == requestedId || it.name.equals(requestedId, true) }?.let { m ->
                val f = hubRepo.entryFile(m)
                if (f.isFile) { val fam = AsrFamily.fromWire(m.metadata["family"]) ?: AsrFamily.SenseVoice; return ResolvedAsrTarget(m.id, m.name, f, fam) }
            }
        }
        val builtIn = asrBuiltInRepo.status()
        if (builtIn.ready) {
            val f = builtIn.directory.listFiles()?.firstOrNull { it.extension.equals("gguf", true) }
            if (f != null) return ResolvedAsrTarget(AsrSettings.BUILTIN_SENSEVOICE_ID, "SenseVoice-Small", f, AsrFamily.SenseVoice)
        }
        hubAsrs.firstOrNull()?.let { m ->
            val f = hubRepo.entryFile(m)
            if (f.isFile) { val fam = AsrFamily.fromWire(m.metadata["family"]) ?: AsrFamily.SenseVoice; return ResolvedAsrTarget(m.id, m.name, f, fam) }
        }
        throw IOException("本机尚未下载离线转写模型（如 SenseVoice-Small），请先前往模型页下载")
    }
    private data class ResolvedOcrTarget(val id: String, val name: String, val modelFile: File, val mmprojFile: File, val flavor: OcrModelFlavor)
    private fun resolveOcrTarget(requestedId: String): ResolvedOcrTarget {
        hubRepo.refresh(); val hubOcrs = hubRepo.listByType(HubModelType.DocumentOcr)
        if (requestedId.isNotBlank() && requestedId != OcrRecord.BUILTIN_PADDLEOCR_ID) {
            hubOcrs.firstOrNull { it.id == requestedId || it.name.equals(requestedId, true) }?.let { m ->
                val entry = hubRepo.entryFile(m); val mm = hubRepo.mmprojFile(m)
                if (entry.isFile && mm != null && mm.isFile) {
                    val flavor = if (m.name.contains("deepseek", true)) OcrModelFlavor.DeepSeekOcr else OcrModelFlavor.PaddleOcrVl; return ResolvedOcrTarget(m.id, m.name, entry, mm, flavor)
                }
            }
        }
        val builtIn = ocrBuiltInRepo.status()
        if (builtIn.ready) {
            val ggufs = builtIn.directory.listFiles()?.filter { it.extension.equals("gguf", true) }.orEmpty(); val mm = ggufs.firstOrNull { it.name.contains("mmproj", true) }
            val main = ggufs.firstOrNull { !it.name.contains("mmproj", true) }
            if (main != null && mm != null) { return ResolvedOcrTarget(OcrRecord.BUILTIN_PADDLEOCR_ID, "PaddleOCR-VL 1.5", main, mm, OcrModelFlavor.PaddleOcrVl) }
        }
        hubOcrs.firstOrNull()?.let { m ->
            val entry = hubRepo.entryFile(m); val mm = hubRepo.mmprojFile(m)
            if (entry.isFile && mm != null && mm.isFile) { return ResolvedOcrTarget(m.id, m.name, entry, mm, OcrModelFlavor.PaddleOcrVl) }
        }
        throw IOException("本机尚未下载文档 OCR 模型（如 PaddleOCR-VL 1.5），请先前往模型页下载")
    }
    private fun ensureSystemMessage(messages: List<Pair<String, String>>): List<Pair<String, String>> {
        if (messages.firstOrNull()?.first == "system") return messages
        return listOf("system" to "You are a helpful local assistant running on Bako.") + messages
    }
    companion object {
        @Volatile private var instance: LocalMultimodalRuntime? = null
        fun get(context: Context): LocalMultimodalRuntime = instance ?: synchronized(this) { instance ?: LocalMultimodalRuntime(context.applicationContext).also { instance = it } }
    }
}
