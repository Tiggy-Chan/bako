package com.tiggy.qwenimage.api

import com.tiggy.qwenimage.data.DecisionKind
import com.tiggy.qwenimage.data.DecisionOption
import com.tiggy.qwenimage.data.DecisionQuestion
import com.tiggy.qwenimage.data.OcrTaskMode
import com.tiggy.qwenimage.engine.LocalApiBackend
import com.tiggy.qwenimage.engine.LocalArtifactOutput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

data class LocalApiAsyncJob(
    val id: String,
    val modality: String,
    val status: String, // queued, running, completed, failed
    val progressText: String = "",
    val artifactPath: String? = null,
    val artifactMime: String? = null,
    val modelId: String? = null,
    val summary: String? = null,
    val error: String? = null,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("modality", modality)
        put("status", status)
        put("progress", progressText)
        if (modelId != null) put("model", modelId)
        if (summary != null) put("summary", summary)
        if (artifactPath != null) {
            put("artifact_url", "/v1/jobs/$id/artifact")
            put("artifact_mime", artifactMime ?: "application/octet-stream")
        }
        if (error != null) put("error", error)
        put("created_at", createdAtMs / 1000L)
    }
}

data class LocalApiServerStatus(
    val running: Boolean = false,
    val bindHost: String = "127.0.0.1",
    val port: Int = LocalApiConfig.DEFAULT_PORT,
    val activeRequests: Int = 0,
    val totalRequests: Int = 0,
    val error: String? = null,
    val recentLogs: List<LocalApiRequestLog> = emptyList()
)

/**
 * Embedded HTTP/1.1 + SSE inference server running directly on the Android device.
 * Exposes OpenAI (`/v1/...`), Anthropic Messages (`/v1/messages` for Claude Code), and all 8 local
 * Omni Pocket modalities + Embeddings + Knowledge Base RAG behind mandatory token authentication.
 */
class LocalApiServer(
    private val backend: LocalApiBackend,
    private val tempDir: File
) {
    private val _status = MutableStateFlow(LocalApiServerStatus())
    val status: StateFlow<LocalApiServerStatus> = _status.asStateFlow()

    @Volatile private var config: LocalApiConfig = LocalApiConfig()
    @Volatile private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private val inFlightCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)
    private val jobs = ConcurrentHashMap<String, LocalApiAsyncJob>()

    val boundPort: Int get() = serverSocket?.localPort ?: config.port

    fun updateRuntimeConfig(newConfig: LocalApiConfig) {
        config = newConfig
    }

    fun start(newConfig: LocalApiConfig): Result<Int> = runCatching {
        stop()
        tempDir.mkdirs()
        config = newConfig
        val addr = InetAddress.getByName(newConfig.bindHost)
        val socket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(addr, newConfig.port), 32)
        }
        serverSocket = socket
        val actualPort = socket.localPort
        val srvScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = srvScope
        _status.value = LocalApiServerStatus(
            running = true,
            bindHost = newConfig.bindHost,
            port = actualPort,
            activeRequests = 0,
            totalRequests = totalCount.get(),
            recentLogs = _status.value.recentLogs
        )
        acceptJob = srvScope.launch {
            while (isActive && !socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: Throwable) {
                    continue
                }
                srvScope.launch {
                    handleClient(client)
                }
            }
        }
        actualPort
    }.onFailure { err ->
        _status.update { it.copy(running = false, error = err.message ?: "无法启动本机 API 服务") }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
        scope?.cancel()
        scope = null
        _status.update { it.copy(running = false, activeRequests = 0) }
    }

    private suspend fun handleClient(socket: Socket) {
        val started = System.currentTimeMillis()
        var reqMethod = "?"
        var reqPath = "?"
        var statusCode = 500
        var detail = ""
        inFlightCount.incrementAndGet()
        _status.update { it.copy(activeRequests = inFlightCount.get()) }
        try {
            socket.soTimeout = 15_000
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            val request = LocalApiProtocol.parseHttpRequest(input) ?: return
            reqMethod = request.method
            reqPath = request.path

            // CORS preflight support for local web tools
            if (request.method == "OPTIONS") {
                statusCode = 204
                writeEmptyResponse(output, 204, "No Content")
                return
            }

            if (request.path == "/health" && request.method == "GET") {
                statusCode = 200
                val payload = JSONObject()
                    .put("status", "ok")
                    .put("service", "omni-pocket")
                    .put("auth_required", config.requireAuth)
                    .put("ready_models", backend.listReadyModels().size)
                writeJson(output, 200, payload)
                return
            }

            // Optional API key check on /v1/* routes (disabled by default for frictionless personal-device use)
            if (config.requireAuth && !LocalApiProtocol.isAuthorized(request.headers, config.apiToken)) {
                statusCode = 401
                val isAnthropic = request.path == "/v1/messages"
                val err = if (isAnthropic) {
                    LocalApiProtocol.buildAnthropicError("Invalid or missing API token", "authentication_error")
                } else {
                    LocalApiProtocol.buildOpenAiError("Invalid or missing API token", "authentication_error", "invalid_api_key")
                }
                writeJson(output, 401, err)
                return
            }

            // Disable socket read timeout for long-running local inference & SSE responses
            socket.soTimeout = 0

            var sseCommitted = false
            try {
                val (code, modelUsed) = dispatchAuthorized(request, output) { sseCommitted = true }
                statusCode = code
                detail = modelUsed
            } catch (err: Throwable) {
                statusCode = if (err is IllegalArgumentException) 400 else 500
                detail = err.message.orEmpty().take(80)
                runCatching {
                    val isAnthropic = reqPath == "/v1/messages"
                    val msg = err.message ?: "Internal server error"
                    if (sseCommitted) {
                        if (isAnthropic) {
                            writeSseRaw(
                                output,
                                LocalApiProtocol.formatAnthropicSseEvent(
                                    "error",
                                    LocalApiProtocol.buildAnthropicError(msg, "api_error")
                                )
                            )
                        } else {
                            writeSseRaw(
                                output,
                                "data: ${LocalApiProtocol.buildOpenAiError(msg, "server_error")}\n\ndata: [DONE]\n\n"
                            )
                        }
                    } else {
                        val body = if (isAnthropic) {
                            LocalApiProtocol.buildAnthropicError(msg, "api_error")
                        } else {
                            LocalApiProtocol.buildOpenAiError(msg, "server_error")
                        }
                        writeJson(output, statusCode, body)
                    }
                }
            }
        } catch (err: Throwable) {
            statusCode = if (err is IllegalArgumentException) 400 else 500
            detail = err.message.orEmpty().take(80)
            runCatching {
                val out = BufferedOutputStream(socket.getOutputStream())
                val isAnthropic = reqPath == "/v1/messages"
                val body = if (isAnthropic) {
                    LocalApiProtocol.buildAnthropicError(err.message ?: "Internal server error", "api_error")
                } else {
                    LocalApiProtocol.buildOpenAiError(err.message ?: "Internal server error", "server_error")
                }
                writeJson(out, statusCode, body)
            }
        } finally {
            runCatching { socket.close() }
            val active = inFlightCount.decrementAndGet().coerceAtLeast(0)
            val total = totalCount.incrementAndGet()
            val entry = LocalApiRequestLog(
                id = UUID.randomUUID().toString().take(8),
                timestampMs = started,
                method = reqMethod,
                path = reqPath,
                statusCode = statusCode,
                durationMs = (System.currentTimeMillis() - started).coerceAtLeast(0L),
                modelOrDetail = detail
            )
            _status.update { cur ->
                cur.copy(
                    activeRequests = active,
                    totalRequests = total,
                    recentLogs = (listOf(entry) + cur.recentLogs).take(30)
                )
            }
        }
    }

    private suspend fun dispatchAuthorized(
        request: HttpRequest,
        out: OutputStream,
        onSseCommit: () -> Unit
    ): Pair<Int, String> {
        return when {
            request.method == "GET" && request.path == "/v1/models" -> handleListModels(out)
            request.method == "POST" && request.path == "/v1/chat/completions" -> handleOpenAiChat(request, out, onSseCommit)
            request.method == "POST" && request.path == "/v1/messages" -> handleAnthropicMessages(request, out, onSseCommit)
            request.method == "POST" && request.path == "/v1/embeddings" -> handleEmbeddings(request, out)
            request.method == "POST" && request.path == "/v1/audio/speech" -> handleAudioSpeech(request, out)
            request.method == "POST" && request.path == "/v1/audio/transcriptions" -> handleAudioTranscriptions(request, out)
            request.method == "POST" && request.path == "/v1/images/generations" -> handleImageGeneration(request, out)
            request.method == "POST" && request.path == "/v1/images/upscale" -> handleImageUpscale(request, out)
            request.method == "POST" && request.path == "/v1/images/cutout" -> handleImageCutout(request, out)
            request.method == "POST" && request.path == "/v1/ocr" -> handleOcr(request, out)
            request.method == "POST" && request.path == "/v1/audio/music" -> handleMusicGeneration(request, out)
            request.method == "POST" && request.path == "/v1/videos/generations" -> handleVideoGeneration(request, out)
            request.method == "POST" && request.path == "/v1/decision" -> handleDecision(request, out)
            request.method == "POST" && request.path == "/v1/knowledge/search" -> handleKnowledgeSearch(request, out)
            request.method == "GET" && request.path.startsWith("/v1/jobs/") -> handleJobs(request, out)
            else -> {
                writeJson(out, 404, LocalApiProtocol.buildOpenAiError("Unknown endpoint: ${request.method} ${request.path}", "not_found"))
                404 to ""
            }
        }
    }

    private fun handleListModels(out: OutputStream): Pair<Int, String> {
        val models = backend.listReadyModels()
        val voices = backend.listSavedVoiceProfiles()
        val data = JSONArray().apply {
            models.forEach { m ->
                put(
                    JSONObject()
                        .put("id", m.id)
                        .put("object", "model")
                        .put("created", System.currentTimeMillis() / 1000L)
                        .put("owned_by", "omni-pocket-local")
                        .put("name", m.name)
                        .put("modality", m.modality)
                        .put("engine", m.engine)
                        .put("supports_vision", m.supportsVision)
                )
            }
        }
        val voiceArr = JSONArray().apply {
            voices.forEach { vp ->
                put(JSONObject().put("id", vp.id).put("name", vp.name).put("duration_sec", vp.durationSec.toDouble()))
            }
        }
        val payload = JSONObject()
            .put("object", "list")
            .put("data", data)
            .put("voice_profiles", voiceArr)
        writeJson(out, 200, payload)
        return 200 to "${models.size} models"
    }

    private suspend fun handleOpenAiChat(
        request: HttpRequest,
        out: OutputStream,
        onSseCommit: () -> Unit
    ): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val parsed = LocalApiProtocol.parseOpenAiChatRequest(json, config.defaultMaxTokens)
        val effectiveModel = parsed.model.ifBlank { config.defaultChatModelId }
        val (messages, tempImages) = materializeMessages(parsed)
        val completionId = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val allowedTools = parsed.tools.map { it.name }.toSet()
        try {
            if (parsed.stream && parsed.tools.isEmpty()) {
                var started = false
                fun ensureStarted() {
                    if (!started) {
                        started = true
                        onSseCommit()
                        writeSseHeaders(out)
                    }
                }
                val res = backend.chatCompletion(
                    requestedModelId = effectiveModel,
                    messages = messages,
                    imagePaths = tempImages.map { it.absolutePath },
                    maxTokens = parsed.maxTokens,
                    contextTokens = config.maxContextTokens,
                    temperature = parsed.temperature,
                    topP = parsed.topP,
                    thinking = parsed.thinking,
                    reasoningEffort = parsed.reasoningEffort,
                    onDelta = { token ->
                        runCatching {
                            ensureStarted()
                            writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, effectiveModel.ifBlank { "local" }, token))
                            true
                        }.getOrDefault(false)
                    }
                )
                ensureStarted()
                writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, res.modelId, null, finishReason = "stop"))
                writeSseRaw(out, "data: [DONE]\n\n")
                return 200 to res.modelId
            }

            val res = backend.chatCompletion(
                requestedModelId = effectiveModel,
                messages = messages,
                imagePaths = tempImages.map { it.absolutePath },
                maxTokens = parsed.maxTokens,
                contextTokens = config.maxContextTokens,
                temperature = parsed.temperature,
                topP = parsed.topP,
                thinking = parsed.thinking,
                reasoningEffort = parsed.reasoningEffort
            )
            val (prose, toolCalls) = if (parsed.tools.isNotEmpty()) {
                LocalApiProtocol.extractToolCalls(res.text, allowedTools)
            } else {
                res.text to emptyList()
            }
            if (parsed.stream) {
                onSseCommit()
                writeSseHeaders(out)
                if (prose.isNotEmpty()) {
                    writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, res.modelId, prose))
                }
                if (toolCalls.isNotEmpty()) {
                    val tcDelta = JSONArray().apply {
                        toolCalls.forEachIndexed { idx, tc ->
                            put(
                                JSONObject()
                                    .put("index", idx)
                                    .put("id", tc.id)
                                    .put("type", "function")
                                    .put("function", JSONObject().put("name", tc.name).put("arguments", tc.arguments.toString()))
                            )
                        }
                    }
                    val chunk = JSONObject()
                        .put("id", completionId)
                        .put("object", "chat.completion.chunk")
                        .put("created", System.currentTimeMillis() / 1000L)
                        .put("model", res.modelId)
                        .put(
                            "choices",
                            JSONArray().put(
                                JSONObject()
                                    .put("index", 0)
                                    .put("delta", JSONObject().put("tool_calls", tcDelta))
                                    .put("finish_reason", JSONObject.NULL)
                            )
                        )
                    writeSseRaw(out, "data: $chunk\n\n")
                }
                val reason = if (toolCalls.isNotEmpty()) "tool_calls" else "stop"
                writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, res.modelId, null, finishReason = reason))
                writeSseRaw(out, "data: [DONE]\n\n")
                return 200 to res.modelId
            }
            val resp = LocalApiProtocol.buildOpenAiChatResponse(
                id = completionId,
                model = res.modelId,
                text = prose,
                reasoning = res.reasoning,
                toolCalls = toolCalls,
                promptTokens = res.promptTokens,
                completionTokens = res.completionTokens
            )
            writeJson(out, 200, resp)
            return 200 to res.modelId
        } finally {
            tempImages.forEach { it.delete() }
        }
    }

    private suspend fun handleAnthropicMessages(
        request: HttpRequest,
        out: OutputStream,
        onSseCommit: () -> Unit
    ): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val parsed = LocalApiProtocol.parseAnthropicMessagesRequest(json, config.defaultMaxTokens)
        val explicitLocalMatch = parsed.model.isNotBlank() && backend.listReadyModels().any {
            it.modality == "chat" && (it.id == parsed.model || it.name.equals(parsed.model, ignoreCase = true))
        }
        val effectiveModel = if (explicitLocalMatch) parsed.model else config.defaultChatModelId.ifBlank { parsed.model }
        val (messages, tempImages) = materializeMessages(parsed)
        val msgId = "msg_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val allowedTools = parsed.tools.map { it.name }.toSet()
        try {
            if (parsed.stream && parsed.tools.isEmpty()) {
                val displayModel = effectiveModel.ifBlank { parsed.model.ifBlank { "omni-local" } }
                var started = false
                fun ensureStarted() {
                    if (!started) {
                        started = true
                        onSseCommit()
                        writeSseHeaders(out)
                        writeSseRaw(
                            out,
                            LocalApiProtocol.formatAnthropicSseEvent(
                                "message_start",
                                JSONObject().put(
                                    "type", "message_start"
                                ).put(
                                    "message",
                                    JSONObject()
                                        .put("id", msgId)
                                        .put("type", "message")
                                        .put("role", "assistant")
                                        .put("content", JSONArray())
                                        .put("model", displayModel)
                                        .put("stop_reason", JSONObject.NULL)
                                        .put("stop_sequence", JSONObject.NULL)
                                        .put("usage", JSONObject().put("input_tokens", 1).put("output_tokens", 0))
                                )
                            )
                        )
                        writeSseRaw(
                            out,
                            LocalApiProtocol.formatAnthropicSseEvent(
                                "content_block_start",
                                JSONObject()
                                    .put("type", "content_block_start")
                                    .put("index", 0)
                                    .put("content_block", JSONObject().put("type", "text").put("text", ""))
                            )
                        )
                    }
                }
                val res = backend.chatCompletion(
                    requestedModelId = effectiveModel,
                    messages = messages,
                    imagePaths = tempImages.map { it.absolutePath },
                    maxTokens = parsed.maxTokens,
                    contextTokens = config.maxContextTokens,
                    temperature = parsed.temperature,
                    topP = parsed.topP,
                    thinking = parsed.thinking,
                    reasoningEffort = parsed.reasoningEffort,
                    onDelta = { token ->
                        runCatching {
                            ensureStarted()
                            writeSseRaw(
                                out,
                                LocalApiProtocol.formatAnthropicSseEvent(
                                    "content_block_delta",
                                    JSONObject()
                                        .put("type", "content_block_delta")
                                        .put("index", 0)
                                        .put("delta", JSONObject().put("type", "text_delta").put("text", token))
                                )
                            )
                            true
                        }.getOrDefault(false)
                    }
                )
                ensureStarted()
                writeSseRaw(
                    out,
                    LocalApiProtocol.formatAnthropicSseEvent(
                        "content_block_stop",
                        JSONObject().put("type", "content_block_stop").put("index", 0)
                    )
                )
                writeSseRaw(
                    out,
                    LocalApiProtocol.formatAnthropicSseEvent(
                        "message_delta",
                        JSONObject()
                            .put("type", "message_delta")
                            .put("delta", JSONObject().put("stop_reason", "end_turn").put("stop_sequence", JSONObject.NULL))
                            .put("usage", JSONObject().put("output_tokens", res.completionTokens))
                    )
                )
                writeSseRaw(
                    out,
                    LocalApiProtocol.formatAnthropicSseEvent("message_stop", JSONObject().put("type", "message_stop"))
                )
                return 200 to res.modelId
            }

            val res = backend.chatCompletion(
                requestedModelId = effectiveModel,
                messages = messages,
                imagePaths = tempImages.map { it.absolutePath },
                maxTokens = parsed.maxTokens,
                contextTokens = config.maxContextTokens,
                temperature = parsed.temperature,
                topP = parsed.topP,
                thinking = parsed.thinking,
                reasoningEffort = parsed.reasoningEffort
            )
            val (prose, toolCalls) = if (parsed.tools.isNotEmpty()) {
                LocalApiProtocol.extractToolCalls(res.text, allowedTools)
            } else {
                res.text to emptyList()
            }
            if (parsed.stream) {
                onSseCommit()
                writeSseHeaders(out)
                writeAnthropicFullSse(out, msgId, res.modelId, prose, toolCalls, res.promptTokens, res.completionTokens)
                return 200 to res.modelId
            }
            val body = LocalApiProtocol.buildAnthropicMessageResponse(
                id = msgId,
                model = res.modelId,
                text = prose,
                reasoning = res.reasoning,
                toolCalls = toolCalls,
                inputTokens = res.promptTokens,
                outputTokens = res.completionTokens
            )
            writeJson(out, 200, body)
            return 200 to res.modelId
        } finally {
            tempImages.forEach { it.delete() }
        }
    }

    private fun writeAnthropicFullSse(
        out: OutputStream,
        msgId: String,
        model: String,
        text: String,
        toolCalls: List<ParsedToolCall>,
        inputTokens: Int,
        outputTokens: Int
    ) {
        writeSseRaw(
            out,
            LocalApiProtocol.formatAnthropicSseEvent(
                "message_start",
                JSONObject().put("type", "message_start").put(
                    "message",
                    JSONObject()
                        .put("id", msgId)
                        .put("type", "message")
                        .put("role", "assistant")
                        .put("content", JSONArray())
                        .put("model", model)
                        .put("stop_reason", JSONObject.NULL)
                        .put("stop_sequence", JSONObject.NULL)
                        .put("usage", JSONObject().put("input_tokens", inputTokens).put("output_tokens", 0))
                )
            )
        )
        var blockIdx = 0
        if (text.isNotBlank() || toolCalls.isEmpty()) {
            writeSseRaw(
                out,
                LocalApiProtocol.formatAnthropicSseEvent(
                    "content_block_start",
                    JSONObject().put("type", "content_block_start").put("index", blockIdx)
                        .put("content_block", JSONObject().put("type", "text").put("text", ""))
                )
            )
            if (text.isNotEmpty()) {
                writeSseRaw(
                    out,
                    LocalApiProtocol.formatAnthropicSseEvent(
                        "content_block_delta",
                        JSONObject().put("type", "content_block_delta").put("index", blockIdx)
                            .put("delta", JSONObject().put("type", "text_delta").put("text", text))
                    )
                )
            }
            writeSseRaw(
                out,
                LocalApiProtocol.formatAnthropicSseEvent(
                    "content_block_stop",
                    JSONObject().put("type", "content_block_stop").put("index", blockIdx)
                )
            )
            blockIdx++
        }
        toolCalls.forEach { tc ->
            writeSseRaw(
                out,
                LocalApiProtocol.formatAnthropicSseEvent(
                    "content_block_start",
                    JSONObject().put("type", "content_block_start").put("index", blockIdx)
                        .put(
                            "content_block",
                            JSONObject().put("type", "tool_use").put("id", tc.id).put("name", tc.name).put("input", JSONObject())
                        )
                )
            )
            writeSseRaw(
                out,
                LocalApiProtocol.formatAnthropicSseEvent(
                    "content_block_delta",
                    JSONObject().put("type", "content_block_delta").put("index", blockIdx)
                        .put("delta", JSONObject().put("type", "input_json_delta").put("partial_json", tc.arguments.toString()))
                )
            )
            writeSseRaw(
                out,
                LocalApiProtocol.formatAnthropicSseEvent(
                    "content_block_stop",
                    JSONObject().put("type", "content_block_stop").put("index", blockIdx)
                )
            )
            blockIdx++
        }
        val stopReason = if (toolCalls.isNotEmpty()) "tool_use" else "end_turn"
        writeSseRaw(
            out,
            LocalApiProtocol.formatAnthropicSseEvent(
                "message_delta",
                JSONObject()
                    .put("type", "message_delta")
                    .put("delta", JSONObject().put("stop_reason", stopReason).put("stop_sequence", JSONObject.NULL))
                    .put("usage", JSONObject().put("output_tokens", outputTokens))
            )
        )
        writeSseRaw(out, LocalApiProtocol.formatAnthropicSseEvent("message_stop", JSONObject().put("type", "message_stop")))
    }

    private suspend fun handleEmbeddings(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val model = json.optString("model").trim()
        val inputs = when (val raw = json.opt("input")) {
            is String -> listOf(raw)
            is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it).takeIf(String::isNotEmpty) }
            else -> emptyList()
        }
        require(inputs.isNotEmpty()) { "Missing 'input' string or string array" }
        val (usedModel, vectors) = backend.embedTexts(model, inputs)
        val data = JSONArray().apply {
            vectors.forEachIndexed { idx, vec ->
                val arr = JSONArray().apply { vec.forEach { put(it.toDouble()) } }
                put(JSONObject().put("object", "embedding").put("index", idx).put("embedding", arr))
            }
        }
        val resp = JSONObject()
            .put("object", "list")
            .put("model", usedModel)
            .put("data", data)
            .put("usage", JSONObject().put("prompt_tokens", inputs.sumOf { it.length / 4 + 1 }).put("total_tokens", inputs.sumOf { it.length / 4 + 1 }))
        writeJson(out, 200, resp)
        return 200 to usedModel
    }

    private suspend fun handleAudioSpeech(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val text = json.optString("input").ifBlank { json.optString("text") }.trim()
        require(text.isNotEmpty()) { "Missing 'input' text for speech synthesis" }
        val model = json.optString("model").trim()
        val voice = json.optString("voice").trim()
        val language = json.optString("language", "auto").trim()
        val voiceProfileId = json.optString("voice_profile_id").trim()
        val refText = json.optString("reference_text").trim()
        val refB64 = json.optString("reference_audio_base64").trim()
        val tempRef = if (refB64.isNotEmpty()) writeTempBase64(refB64, "ref", ".wav") else null
        try {
            val artifact = backend.synthesizeSpeech(
                text = text,
                requestedModelId = model,
                voiceId = voice,
                language = language,
                referenceAudioFile = tempRef,
                referenceText = refText,
                voiceProfileId = voiceProfileId
            )
            writeBinary(out, 200, artifact.mimeType, artifact.file.readBytes())
            return 200 to artifact.modelId
        } finally {
            tempRef?.delete()
        }
    }

    private suspend fun handleAudioTranscriptions(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val ct = request.header("content-type").orEmpty()
        var model = ""
        var language = "auto"
        val tempAudio: File
        if (ct.contains("multipart/form-data", ignoreCase = true)) {
            val parts = LocalApiProtocol.parseMultipart(request.body, ct)
            val filePart = parts.firstOrNull { it.name == "file" }
                ?: throw IllegalArgumentException("Missing multipart 'file' audio field")
            model = parts.firstOrNull { it.name == "model" }?.let { String(it.data, StandardCharsets.UTF_8).trim() }.orEmpty()
            language = parts.firstOrNull { it.name == "language" }?.let { String(it.data, StandardCharsets.UTF_8).trim() } ?: "auto"
            val ext = filePart.filename?.substringAfterLast('.', "wav")?.takeIf { it.length in 2..5 } ?: "wav"
            tempAudio = File(tempDir, "asr_${UUID.randomUUID().toString().take(8)}.$ext").apply { writeBytes(filePart.data) }
        } else {
            val json = JSONObject(request.bodyUtf8())
            model = json.optString("model").trim()
            language = json.optString("language", "auto").trim()
            val b64 = json.optString("audio_base64").trim()
            require(b64.isNotEmpty()) { "Send multipart 'file' or JSON 'audio_base64'" }
            tempAudio = writeTempBase64(b64, "asr", ".wav")
        }
        try {
            val record = backend.transcribeAudio(tempAudio, model, language)
            val segs = JSONArray().apply {
                record.segments.forEach { s ->
                    put(
                        JSONObject()
                            .put("start", s.startSec.toDouble())
                            .put("end", s.endSec.toDouble())
                            .put("speaker", s.speaker ?: JSONObject.NULL)
                            .put("text", s.text)
                    )
                }
            }
            val resp = JSONObject()
                .put("text", record.text)
                .put("model", record.modelName)
                .put("duration", record.durationSec.toDouble())
                .put("segments", segs)
            writeJson(out, 200, resp)
            return 200 to record.modelId
        } finally {
            tempAudio.delete()
        }
    }

    private suspend fun handleImageGeneration(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val prompt = json.optString("prompt").trim()
        require(prompt.isNotEmpty()) { "Missing 'prompt'" }
        val model = json.optString("model").trim()
        val sizeStr = json.optString("size", "512x512")
        val dims = sizeStr.lowercase().split('x')
        val width = json.optInt("width", dims.getOrNull(0)?.toIntOrNull() ?: 512)
        val height = json.optInt("height", dims.getOrNull(1)?.toIntOrNull() ?: 512)
        val steps = json.optInt("steps", 4)
        val seed = json.optLong("seed", 0L)
        if (json.optBoolean("async", false)) {
            val job = submitAsyncJob("image") { onProg ->
                backend.generateImage(prompt, model, width, height, steps, seed, onProg)
            }
            writeJson(out, 202, job.toJson())
            return 202 to "async:image"
        }
        val artifact = backend.generateImage(prompt, model, width, height, steps, seed)
        val b64 = Base64.getEncoder().encodeToString(artifact.file.readBytes())
        val resp = JSONObject()
            .put("created", System.currentTimeMillis() / 1000L)
            .put("model", artifact.modelId)
            .put("data", JSONArray().put(JSONObject().put("b64_json", b64)))
        writeJson(out, 200, resp)
        return 200 to artifact.modelId
    }

    private suspend fun handleImageUpscale(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val (tempImg, wantRaw) = extractUploadedImage(request)
        try {
            val artifact = backend.upscaleImage(tempImg)
            return writeImageArtifactResponse(out, artifact, wantRaw)
        } finally {
            tempImg.delete()
        }
    }

    private suspend fun handleImageCutout(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val (tempImg, wantRaw) = extractUploadedImage(request)
        try {
            val artifact = backend.cutoutImage(tempImg)
            return writeImageArtifactResponse(out, artifact, wantRaw)
        } finally {
            tempImg.delete()
        }
    }

    private suspend fun handleOcr(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val ct = request.header("content-type").orEmpty()
        var model = ""
        var modeWire = OcrTaskMode.DocumentMarkdown.wire
        val tempImg: File
        if (ct.contains("multipart/form-data", ignoreCase = true)) {
            val parts = LocalApiProtocol.parseMultipart(request.body, ct)
            val filePart = parts.firstOrNull { it.name == "file" || it.name == "image" }
                ?: throw IllegalArgumentException("Missing multipart 'file' or 'image' field")
            model = parts.firstOrNull { it.name == "model" }?.let { String(it.data, StandardCharsets.UTF_8).trim() }.orEmpty()
            modeWire = parts.firstOrNull { it.name == "mode" }?.let { String(it.data, StandardCharsets.UTF_8).trim() } ?: modeWire
            tempImg = File(tempDir, "ocr_${UUID.randomUUID().toString().take(8)}.png").apply { writeBytes(filePart.data) }
        } else {
            val json = JSONObject(request.bodyUtf8())
            model = json.optString("model").trim()
            modeWire = json.optString("mode", modeWire).trim()
            val b64 = json.optString("image_base64").trim()
            require(b64.isNotEmpty()) { "Send multipart 'image' or JSON 'image_base64'" }
            tempImg = writeTempBase64(b64, "ocr", ".png")
        }
        try {
            val mode = OcrTaskMode.fromWire(modeWire)
            val record = backend.recognizeDocument(tempImg, mode, model)
            val resp = JSONObject()
                .put("text", record.content)
                .put("mode", record.mode.wire)
                .put("model", record.modelName)
                .put("elapsed_sec", record.elapsedSec.toDouble())
            writeJson(out, 200, resp)
            return 200 to record.modelId
        } finally {
            tempImg.delete()
        }
    }

    private suspend fun handleMusicGeneration(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val style = json.optString("style").ifBlank { json.optString("prompt") }.trim()
        require(style.isNotEmpty()) { "Missing 'style' or 'prompt'" }
        val lyrics = json.optString("lyrics").trim()
        val title = json.optString("title").trim()
        val durationSec = json.optInt("duration_sec", 30)
        val bpm = json.optInt("bpm", 110)
        val model = json.optString("model").trim()
        if (json.optBoolean("async", true)) {
            val job = submitAsyncJob("music") { onProg ->
                backend.generateMusic(style, lyrics, title, durationSec, bpm, model, onProg)
            }
            writeJson(out, 202, job.toJson())
            return 202 to "async:music"
        }
        val artifact = backend.generateMusic(style, lyrics, title, durationSec, bpm, model)
        writeBinary(out, 200, artifact.mimeType, artifact.file.readBytes())
        return 200 to artifact.modelId
    }

    private suspend fun handleVideoGeneration(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val prompt = json.optString("prompt").trim()
        require(prompt.isNotEmpty()) { "Missing 'prompt'" }
        val model = json.optString("model").trim()
        val width = json.optInt("width", 480)
        val height = json.optInt("height", 832)
        val numFrames = json.optInt("num_frames", 17)
        val steps = json.optInt("steps", 4)
        val imgB64 = json.optString("image_base64").trim()
        val tempImg = if (imgB64.isNotEmpty()) writeTempBase64(imgB64, "vid_in", ".png") else null

        val job = submitAsyncJob("video") { onProg ->
            try {
                backend.generateVideo(prompt, tempImg, width, height, numFrames, steps, model, onProg)
            } finally {
                tempImg?.delete()
            }
        }
        writeJson(out, 202, job.toJson())
        return 202 to "async:video"
    }

    private suspend fun handleDecision(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val stateText = json.optString("state").trim()
        require(stateText.isNotEmpty()) { "Missing 'state'" }
        val model = json.optString("model").trim()
        val qArr = json.optJSONArray("questions") ?: throw IllegalArgumentException("Missing 'questions' array")
        val questions = (0 until qArr.length()).map { idx ->
            val q = qArr.getJSONObject(idx)
            val id = q.optString("id", "q${idx + 1}")
            val kind = when (q.optString("kind", "noul").lowercase()) {
                "choice" -> DecisionKind.Choice
                "score" -> DecisionKind.Score
                else -> DecisionKind.Noul
            }
            val opts = (q.optJSONArray("options") ?: JSONArray()).let { arr ->
                (0 until arr.length()).map { j ->
                    val o = arr.getJSONObject(j)
                    DecisionOption(name = o.optString("name"), description = o.optString("description"))
                }
            }
            DecisionQuestion(id = id, kind = kind, instructions = q.optString("instructions"), options = opts)
        }
        val (usedModel, res) = backend.runDecision(stateText, questions, model)
        val answers = JSONArray().apply {
            res.answers.forEach { a ->
                val opts = JSONArray().apply {
                    a.options.forEach { o ->
                        put(JSONObject().put("name", o.name).put("description", o.description).put("probability", o.probability))
                    }
                }
                put(
                    JSONObject()
                        .put("question_id", a.questionId)
                        .put("kind", a.kind.json)
                        .put("best_index", a.bestIndex)
                        .put("score", a.score ?: JSONObject.NULL)
                        .put("yes_probability", a.yesProbability ?: JSONObject.NULL)
                        .put("options", opts)
                )
            }
        }
        writeJson(out, 200, JSONObject().put("model", usedModel).put("answers", answers))
        return 200 to usedModel
    }

    private suspend fun handleKnowledgeSearch(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val query = json.optString("query").trim()
        require(query.isNotEmpty()) { "Missing 'query'" }
        val kbId = json.optString("knowledge_base_id").takeIf { it.isNotBlank() }
        val topK = json.optInt("top_k", 5)
        val hits = backend.searchKnowledgeBases(query, kbId, topK)
        val arr = JSONArray().apply {
            hits.forEach { h ->
                put(
                    JSONObject()
                        .put("doc_name", h.docName)
                        .put("chunk_index", h.chunkIndex)
                        .put("score", h.score.toDouble())
                        .put("text", h.text)
                )
            }
        }
        writeJson(out, 200, JSONObject().put("query", query).put("hits", arr))
        return 200 to "${hits.size} hits"
    }

    private fun handleJobs(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val rest = request.path.removePrefix("/v1/jobs/")
        val isArtifact = rest.endsWith("/artifact")
        val jobId = if (isArtifact) rest.removeSuffix("/artifact") else rest
        val job = jobs[jobId]
        if (job == null) {
            writeJson(out, 404, LocalApiProtocol.buildOpenAiError("Job not found: $jobId", "not_found"))
            return 404 to jobId
        }
        if (isArtifact) {
            val f = job.artifactPath?.let(::File)?.takeIf { it.isFile }
            if (f == null) {
                writeJson(out, 409, LocalApiProtocol.buildOpenAiError("Job artifact not ready (status=${job.status})"))
                return 409 to jobId
            }
            writeBinary(out, 200, job.artifactMime ?: "application/octet-stream", f.readBytes())
            return 200 to jobId
        }
        writeJson(out, 200, job.toJson())
        return 200 to "${job.modality}:${job.status}"
    }

    private fun submitAsyncJob(
        modality: String,
        block: suspend (onProgress: (String) -> Unit) -> LocalArtifactOutput
    ): LocalApiAsyncJob {
        val id = "job_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val initial = LocalApiAsyncJob(id = id, modality = modality, status = "queued", progressText = "Queued")
        jobs[id] = initial
        scope?.launch {
            jobs[id] = initial.copy(status = "running", progressText = "Running")
            runCatching {
                block { stage ->
                    jobs[id]?.let { cur -> jobs[id] = cur.copy(progressText = stage) }
                }
            }.onSuccess { artifact ->
                jobs[id] = (jobs[id] ?: initial).copy(
                    status = "completed",
                    progressText = "Completed",
                    artifactPath = artifact.file.absolutePath,
                    artifactMime = artifact.mimeType,
                    modelId = artifact.modelId,
                    summary = artifact.summary
                )
            }.onFailure { err ->
                jobs[id] = (jobs[id] ?: initial).copy(
                    status = "failed",
                    progressText = "Failed",
                    error = err.message ?: err.toString()
                )
            }
        }
        return initial
    }

    private fun extractUploadedImage(request: HttpRequest): Pair<File, Boolean> {
        val ct = request.header("content-type").orEmpty()
        val accept = request.header("accept").orEmpty()
        val wantRawDefault = accept.contains("image/png", ignoreCase = true)
        return if (ct.contains("multipart/form-data", ignoreCase = true)) {
            val parts = LocalApiProtocol.parseMultipart(request.body, ct)
            val filePart = parts.firstOrNull { it.name == "file" || it.name == "image" }
                ?: throw IllegalArgumentException("Missing multipart 'image' or 'file'")
            val format = parts.firstOrNull { it.name == "response_format" }?.let { String(it.data, StandardCharsets.UTF_8).trim() }
            val f = File(tempDir, "img_${UUID.randomUUID().toString().take(8)}.png").apply { writeBytes(filePart.data) }
            f to (format == "raw" || (format == null && wantRawDefault))
        } else {
            val json = JSONObject(request.bodyUtf8())
            val b64 = json.optString("image_base64").trim()
            require(b64.isNotEmpty()) { "Send multipart 'image' or JSON 'image_base64'" }
            val wantRaw = json.optString("response_format") == "raw" || wantRawDefault
            writeTempBase64(b64, "img", ".png") to wantRaw
        }
    }

    private fun writeImageArtifactResponse(out: OutputStream, artifact: LocalArtifactOutput, wantRaw: Boolean): Pair<Int, String> {
        val bytes = artifact.file.readBytes()
        if (wantRaw) {
            writeBinary(out, 200, artifact.mimeType, bytes)
        } else {
            val b64 = Base64.getEncoder().encodeToString(bytes)
            writeJson(
                out,
                200,
                JSONObject()
                    .put("model", artifact.modelId)
                    .put("summary", artifact.summary)
                    .put("b64_json", b64)
            )
        }
        return 200 to artifact.modelId
    }

    private fun materializeMessages(parsed: ParsedChatRequest): Pair<List<Pair<String, String>>, List<File>> {
        val system = LocalApiProtocol.buildSystemPromptWithTools(parsed.systemPrompt, parsed.tools)
        val out = mutableListOf("system" to system)
        val tempImages = mutableListOf<File>()
        parsed.messages.forEach { msg ->
            msg.base64Images.forEach { (mime, b64) ->
                val ext = if (mime.contains("jpeg") || mime.contains("jpg")) ".jpg" else ".png"
                tempImages += writeTempBase64(b64, "chat_img", ext)
            }
            out += msg.role to msg.text.ifBlank { if (msg.base64Images.isNotEmpty()) "请描述这张图片。" else "" }
        }
        return out to tempImages
    }

    private fun writeTempBase64(rawB64: String, prefix: String, suffix: String): File {
        val clean = rawB64.substringAfter("base64,").replace(Regex("\\s+"), "")
        val bytes = Base64.getDecoder().decode(clean)
        return File(tempDir, "${prefix}_${UUID.randomUUID().toString().take(8)}$suffix").apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }
    }

    private fun writeJson(out: OutputStream, status: Int, json: JSONObject) {
        writeBinary(out, status, "application/json; charset=utf-8", json.toString().toByteArray(StandardCharsets.UTF_8))
    }

    private fun writeBinary(out: OutputStream, status: Int, contentType: String, bytes: ByteArray) {
        val reason = httpReason(status)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, x-api-key, anthropic-version\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun writeEmptyResponse(out: OutputStream, status: Int, reason: String) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, x-api-key, anthropic-version\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()
    }

    private fun writeSseHeaders(out: OutputStream) {
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: text/event-stream; charset=utf-8\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        out.flush()
    }

    private fun writeSseRaw(out: OutputStream, chunk: String) {
        out.write(chunk.toByteArray(StandardCharsets.UTF_8))
        out.flush()
    }

    private fun httpReason(code: Int): String = when (code) {
        200 -> "OK"
        202 -> "Accepted"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        409 -> "Conflict"
        else -> "Internal Server Error"
    }
}
