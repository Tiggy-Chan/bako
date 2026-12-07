package com.tiggy.bako.api

import com.tiggy.bako.data.DecisionKind
import com.tiggy.bako.data.DecisionOption
import com.tiggy.bako.data.DecisionQuestion
import com.tiggy.bako.data.OcrTaskMode
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.LocalArtifactOutput
import com.tiggy.bako.peer.PairPollOutcome
import com.tiggy.bako.peer.PairPostOutcome
import com.tiggy.bako.peer.PeerDeviceInfo
import com.tiggy.bako.peer.PeerHostMetadata
import com.tiggy.bako.peer.PeerPairingManager
import com.tiggy.bako.peer.RemoteBakoClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    val status: String, // queued, running, completed, failed, cancelled
    val progressText: String = "",
    val progressFraction: Float? = null,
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
        if (progressFraction != null) put("progress_fraction", progressFraction.toDouble())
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
 * Embedded HTTP/1.1 + SSE inference & Streamable HTTP MCP server running directly on the Android device.
 * Exposes OpenAI (`/v1/...`), Anthropic Messages (`/v1/messages` for Claude Code), Streamable HTTP MCP (`/mcp`),
 * and all 8 local Bako modalities + Embeddings + Knowledge Base RAG + sandboxed workspace tools.
 */
class LocalApiServer(
    private val backend: LocalApiBackend,
    private val tempDir: File,
    private val workspaceDirProvider: () -> File? = { null },
    private val pairingManager: PeerPairingManager? = null
) {
    private val _status = MutableStateFlow(LocalApiServerStatus())
    val status: StateFlow<LocalApiServerStatus> = _status.asStateFlow()

    private val mcpHandler = McpServerHandler(backend, workspaceDirProvider)

    @Volatile private var config: LocalApiConfig = LocalApiConfig()
    @Volatile private var serverSocket: ServerSocket? = null
    private var scope: CoroutineScope? = null
    private var acceptJob: Job? = null
    private val inFlightCount = AtomicInteger(0)
    private val totalCount = AtomicInteger(0)
    private val jobs = ConcurrentHashMap<String, LocalApiAsyncJob>()
    private val activeJobHandles = ConcurrentHashMap<String, Job>()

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
                val readyModels = backend.listReadyModels()
                val meta = pairingManager?.metadata() ?: PeerHostMetadata()
                val modalitiesArr = JSONArray().apply {
                    readyModels.map { it.modality }.distinct().forEach { put(it) }
                }
                val payload = JSONObject()
                    .put("status", "ok")
                    .put("service", "bako")
                    .put("server_id", meta.serverId)
                    .put("device_name", meta.deviceName)
                    .put("soc", meta.soc)
                    .put("app_version", meta.appVersion)
                    .put("auth_required", config.requireAuth)
                    .put("default_reasoning_effort", config.defaultReasoningEffort.apiValue)
                    .put("active_requests", inFlightCount.get())
                    .put("ready_models", readyModels.size)
                    .put("modalities", modalitiesArr)
                writeJson(output, 200, payload)
                return
            }

            if (request.path == "/v1/peer/info" && request.method == "GET") {
                val (code, infoDetail) = handlePeerInfo(output)
                statusCode = code
                detail = infoDetail
                return
            }

            if (request.path == "/v1/peer/pair" && request.method == "POST") {
                val remoteIp = socket.inetAddress?.hostAddress.orEmpty()
                val (code, pairDetail) = handlePeerPairPost(request, remoteIp, output)
                statusCode = code
                detail = pairDetail
                return
            }

            if (request.path.startsWith("/v1/peer/pair/") && request.method == "GET") {
                val reqId = request.path.removePrefix("/v1/peer/pair/").trim()
                val (code, pollDetail) = handlePeerPairPoll(reqId, output)
                statusCode = code
                detail = pollDetail
                return
            }

            // Revocable peer-token check & optional master API key check
            val presentedToken = LocalApiProtocol.extractPresentedToken(request.headers)
            val revokedPeer = pairingManager?.isRevokedOrUnknownPeerToken(presentedToken) == true
            val authorizedByMaster = LocalApiProtocol.isAuthorized(request.headers, config.apiToken)
            val authorizedByPeer = pairingManager?.isAuthorizedPeerToken(presentedToken) == true
            if (revokedPeer || (config.requireAuth && !authorizedByMaster && !authorizedByPeer)) {
                statusCode = 401
                val isAnthropic = request.path == "/v1/messages"
                val msg = if (revokedPeer) "Peer token has been revoked" else "Invalid or missing API token"
                val err = if (isAnthropic) {
                    LocalApiProtocol.buildAnthropicError(msg, "authentication_error")
                } else {
                    LocalApiProtocol.buildOpenAiError(msg, "authentication_error", "invalid_api_key")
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
            request.method == "POST" && request.path == "/v1/messages/count_tokens" -> handleAnthropicCountTokens(request, out)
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
            (request.method == "POST" || request.method == "DELETE") && request.path.startsWith("/v1/jobs/") -> handleCancelJob(request, out)
            request.method == "POST" && request.path == "/mcp" -> handleMcpPost(request, out)
            request.method == "DELETE" && request.path == "/mcp" -> {
                mcpHandler.closeSession(request.headers["mcp-session-id"])
                writeEmptyResponse(out, 204, "No Content")
                204 to "mcp:close"
            }
            request.method == "GET" && request.path == "/mcp" -> {
                writeJson(
                    out,
                    405,
                    McpServerHandler.jsonRpcError(JSONObject.NULL, -32600, "Use POST /mcp for Streamable HTTP MCP requests"),
                    extraHeaders = mapOf("Allow" to "POST, DELETE, OPTIONS")
                )
                405 to "mcp:method_not_allowed"
            }
            else -> {
                writeJson(out, 404, LocalApiProtocol.buildOpenAiError("Unknown endpoint: ${request.method} ${request.path}", "not_found"))
                404 to ""
            }
        }
    }

    private suspend fun handleMcpPost(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val outcome = mcpHandler.handlePost(request)
        if (outcome.jsonBody == null) {
            writeEmptyResponse(out, outcome.statusCode, httpReason(outcome.statusCode), outcome.extraHeaders)
        } else {
            writeBinary(
                out = out,
                status = outcome.statusCode,
                contentType = "application/json; charset=utf-8",
                bytes = outcome.jsonBody.toByteArray(StandardCharsets.UTF_8),
                extraHeaders = outcome.extraHeaders
            )
        }
        return outcome.statusCode to outcome.logDetail
    }

    private fun handleListModels(out: OutputStream): Pair<Int, String> {
        val models = backend.listReadyModels()
        val voices = backend.listSavedVoiceProfiles()
        val data = JSONArray().apply {
            models.forEach { m ->
                val obj = JSONObject()
                    .put("id", m.id)
                    .put("object", "model")
                    .put("created", System.currentTimeMillis() / 1000L)
                    .put("owned_by", "bako-local")
                    .put("name", m.name)
                    .put("modality", m.modality)
                    .put("engine", m.engine)
                    .put("supports_vision", m.supportsVision)
                if (m.contextLength != null && m.contextLength > 0) {
                    obj.put("context_length", m.contextLength)
                }
                if (m.modality == "chat" && m.effortOptions.isNotEmpty()) {
                    obj.put("reasoning_efforts", JSONArray(m.effortOptions.map { it.label }))
                }
                put(obj)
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

    private fun handleAnthropicCountTokens(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val estimated = LocalApiProtocol.estimateAnthropicInputTokens(json)
        writeJson(out, 200, JSONObject().put("input_tokens", estimated))
        return 200 to "count_tokens:$estimated"
    }

    /**
     * Unified live streaming parser shared by both OpenAI `/v1/chat/completions` and Anthropic `/v1/messages` SSE:
     * handles `<think>...</think>` plus prose + JSON `<tool_call>` + wrapped XML + bare `<function=...>`.
     */
    private class LiveSseTagParser(
        thinkingEnabled: Boolean,
        private val parseTools: Boolean,
        private val allowedTools: Set<String>,
        private val onThinkStart: () -> Unit = {},
        private val onThinkDelta: (String) -> Unit,
        private val onThinkClose: () -> Unit = {},
        private val onProseDelta: (String) -> Unit,
        private val onBeforeToolOpen: () -> Unit = {},
        private val onToolOpen: (name: String, initialArgs: String) -> Unit,
        private val onToolArgsDelta: (String) -> Unit,
        private val onToolClose: () -> Unit,
        private val onToolComplete: (name: String, argsJson: String) -> Unit
    ) {
        var thinkStarted = false; private set
        var thinkClosed = !thinkingEnabled; private set
        var emittedProse = false; private set
        var emittedToolCalls = 0; private set

        private val thinkPending = StringBuilder()
        private var postState = 0 // 0=PROSE, 1=TOOL_HEADER, 2=XML_BETWEEN, 3=XML_VAL, 4=JSON_ARGS, 5=WAIT_CLOSE
        private val postBuf = StringBuilder()
        private var xmlParamCount = 0
        private var xmlLeadingNlStripped = false
        private var jsonBraceDepth = 0
        private var jsonInString = false
        private var jsonEscape = false

        fun feed(token: String) {
            if (!thinkClosed) {
                thinkPending.append(token)
                var s = thinkPending.toString()
                if (!thinkStarted) {
                    if (s.startsWith("<think>")) {
                        s = s.removePrefix("<think>").removePrefix("\n")
                        thinkPending.setLength(0); thinkPending.append(s)
                        thinkStarted = true; onThinkStart()
                    } else if (s.length >= 7 || (s.isNotEmpty() && !"<think>".startsWith(s))) {
                        thinkClosed = true; thinkPending.setLength(0); feedPostThink(s)
                    }
                }
                if (thinkStarted && !thinkClosed) {
                    val cur = thinkPending.toString()
                    val closeIdx = cur.indexOf("</think>")
                    if (closeIdx >= 0) {
                        onThinkDelta(cur.substring(0, closeIdx))
                        onThinkClose(); thinkClosed = true
                        val after = cur.substring(closeIdx + "</think>".length).trimStart('\n')
                        thinkPending.setLength(0)
                        if (after.isNotEmpty()) feedPostThink(after)
                    } else if (cur.length > 8) {
                        val safeLen = cur.length - 8
                        onThinkDelta(cur.substring(0, safeLen)); thinkPending.delete(0, safeLen)
                    }
                }
            } else {
                feedPostThink(token)
            }
        }

        fun finish() {
            if (!thinkClosed) {
                val rem = thinkPending.toString()
                if (thinkStarted && rem.isNotEmpty()) onThinkDelta(rem)
                onThinkClose(); thinkClosed = true
            }
            if (parseTools) drainPostThink(eof = true)
        }

        private fun feedPostThink(chunk: String) {
            if (chunk.isEmpty()) return
            if (!parseTools) { emittedProse = true; onProseDelta(chunk) } else { postBuf.append(chunk); drainPostThink(false) }
        }

        private fun drainPostThink(eof: Boolean) {
            var progress = true
            while (progress) {
                progress = false
                when (postState) {
                    0 -> {
                        val s = postBuf.toString()
                        val tcIdx = s.indexOf("<tool_call>", ignoreCase = true)
                        val fnIdx = s.indexOf("<function=", ignoreCase = true)
                        val openIdx = when { tcIdx >= 0 && fnIdx >= 0 -> minOf(tcIdx, fnIdx); tcIdx >= 0 -> tcIdx; else -> fnIdx }
                        if (openIdx >= 0) {
                            val before = s.substring(0, openIdx)
                            if (emittedProse) { if (before.isNotEmpty()) onProseDelta(before); onBeforeToolOpen() }
                            else if (before.isNotBlank()) { emittedProse = true; onProseDelta(before.trimStart()); onBeforeToolOpen() }
                            postBuf.delete(0, if (openIdx == tcIdx) openIdx + "<tool_call>".length else openIdx)
                            postState = 1; progress = true
                        } else if (eof) {
                            val rem = if (emittedProse) s else s.trim()
                            if (rem.isNotEmpty()) { emittedProse = true; onProseDelta(rem) }
                            postBuf.setLength(0)
                        } else if (s.length > 11) {
                            val safeLen = s.length - 11; val chunk = s.substring(0, safeLen)
                            if (emittedProse || chunk.isNotBlank()) {
                                val outChunk = if (emittedProse) chunk else chunk.trimStart()
                                emittedProse = true; onProseDelta(outChunk); postBuf.delete(0, safeLen)
                            } else if (s.length > 64) postBuf.delete(0, safeLen)
                        }
                    }
                    1 -> {
                        while (postBuf.isNotEmpty() && postBuf[0].isWhitespace()) postBuf.deleteCharAt(0)
                        val s = postBuf.toString()
                        val xmlMatch = SSE_XML_FN_HEADER.find(s)
                        val jsonMatch = if (xmlMatch == null) SSE_JSON_HEADER.find(s) else null
                        val closeIdx = s.indexOf("</tool_call>", ignoreCase = true)
                        if (xmlMatch != null) {
                            val name = xmlMatch.groupValues[1].trim(); postBuf.delete(0, xmlMatch.range.last + 1)
                            if (allowedTools.isEmpty() || name in allowedTools) {
                                emittedToolCalls++; onToolOpen(name, "{"); xmlParamCount = 0; postState = 2
                            } else postState = 5
                            progress = true
                        } else if (jsonMatch != null) {
                            val name = jsonMatch.groupValues[1].trim(); postBuf.delete(0, jsonMatch.range.last + 1)
                            if (allowedTools.isEmpty() || name in allowedTools) {
                                emittedToolCalls++; onToolOpen(name, "{"); jsonBraceDepth = 1; jsonInString = false; jsonEscape = false; postState = 4
                            } else postState = 5
                            progress = true
                        } else if (closeIdx >= 0 || eof) {
                            val end = if (closeIdx >= 0) closeIdx else s.length
                            val (_, parsedCalls) = LocalApiProtocol.extractToolCalls("<tool_call>${s.substring(0, end)}</tool_call>", allowedTools)
                            parsedCalls.forEach { tc -> emittedToolCalls++; onToolComplete(tc.name, tc.arguments.toString()) }
                            postBuf.delete(0, if (closeIdx >= 0) closeIdx + "</tool_call>".length else s.length)
                            postState = 0
                            if (postBuf.isNotEmpty() && !eof) progress = true
                        }
                    }
                    2 -> {
                        while (postBuf.isNotEmpty() && postBuf[0].isWhitespace()) postBuf.deleteCharAt(0)
                        val s = postBuf.toString(); val pm = SSE_XML_PARAM_START.find(s)
                        if (pm != null) {
                            val key = pm.groupValues[1].trim(); postBuf.delete(0, pm.range.last + 1)
                            onToolArgsDelta("${if (xmlParamCount > 0) "," else ""}\"${LocalApiProtocol.jsonEscapeFragment(key)}\":\"")
                            xmlParamCount++; xmlLeadingNlStripped = false; postState = 3; progress = true
                        } else if (s.startsWith("</function>", ignoreCase = true)) {
                            postBuf.delete(0, "</function>".length); onToolArgsDelta("}"); onToolClose(); postState = 5; progress = true
                        } else if (s.startsWith("</tool_call>", ignoreCase = true)) {
                            postBuf.delete(0, "</tool_call>".length); onToolArgsDelta("}"); onToolClose(); postState = 0; progress = true
                        } else if (eof) {
                            onToolArgsDelta("}"); onToolClose(); postBuf.setLength(0); postState = 0
                        }
                    }
                    3 -> {
                        if (!xmlLeadingNlStripped && postBuf.isNotEmpty()) { if (postBuf[0] == '\n') postBuf.deleteCharAt(0); xmlLeadingNlStripped = true }
                        val s = postBuf.toString(); val endIdx = s.indexOf("</parameter>", ignoreCase = true)
                        if (endIdx >= 0) {
                            val rawVal = s.substring(0, endIdx).removeSuffix("\n")
                            if (rawVal.isNotEmpty()) onToolArgsDelta(LocalApiProtocol.jsonEscapeFragment(rawVal))
                            onToolArgsDelta("\""); postBuf.delete(0, endIdx + "</parameter>".length); postState = 2; progress = true
                        } else if (eof) {
                            val rawVal = s.removeSuffix("\n")
                            if (rawVal.isNotEmpty()) onToolArgsDelta(LocalApiProtocol.jsonEscapeFragment(rawVal))
                            onToolArgsDelta("\"}"); onToolClose(); postBuf.setLength(0); postState = 0
                        } else if (s.length > 13) {
                            val safeLen = s.length - 13; onToolArgsDelta(LocalApiProtocol.jsonEscapeFragment(s.substring(0, safeLen))); postBuf.delete(0, safeLen)
                        }
                    }
                    4 -> {
                        val s = postBuf.toString(); var consumed = 0; var finished = false
                        while (consumed < s.length) {
                            val ch = s[consumed++]
                            if (jsonInString) {
                                if (jsonEscape) jsonEscape = false else if (ch == '\\') jsonEscape = true else if (ch == '"') jsonInString = false
                            } else when (ch) {
                                '"' -> jsonInString = true
                                '{' -> jsonBraceDepth++
                                '}' -> if (--jsonBraceDepth == 0) { finished = true; break }
                            }
                        }
                        if (consumed > 0) { onToolArgsDelta(s.substring(0, consumed)); postBuf.delete(0, consumed) }
                        if (finished) { onToolClose(); postState = 5; progress = true } else if (eof) { onToolClose(); postBuf.setLength(0); postState = 0 }
                    }
                    5 -> {
                        while (postBuf.isNotEmpty() && postBuf[0].isWhitespace()) postBuf.deleteCharAt(0)
                        val s = postBuf.toString(); val closeIdx = s.indexOf("</tool_call>", ignoreCase = true)
                        if (closeIdx >= 0) { postBuf.delete(0, closeIdx + "</tool_call>".length); postState = 0; progress = true }
                        else if (eof || (s.length >= 12 && !"</tool_call>".startsWith(s, ignoreCase = true))) {
                            postState = 0; if (postBuf.isNotEmpty() && !eof) progress = true
                        }
                    }
                }
            }
        }
    }

    private suspend fun handleOpenAiChat(request: HttpRequest, out: OutputStream, onSseCommit: () -> Unit): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val parsed = LocalApiProtocol.parseOpenAiChatRequest(json, config.defaultMaxTokens, config.defaultReasoningEffort)
        val effectiveModel = LocalApiProtocol.stripModelContextSuffix(parsed.model).ifBlank { config.defaultChatModelId }
        val (messages, tempImages) = materializeMessages(parsed)
        val completionId = "chatcmpl-${UUID.randomUUID().toString().replace("-", "").take(16)}"
        val allowedTools = parsed.tools.map { it.name }.toSet()
        val requestMaxTokens = if (parsed.hasExplicitMaxTokens) parsed.maxTokens else 0
        try {
            if (parsed.stream) {
                val displayModel = effectiveModel.ifBlank { "local" }
                val sseLock = Any(); var started = false; var clientClosed = false; var activeToolIdx = -1; var nextToolIdx = 0
                fun ensureStartedLocked() { if (!started) { started = true; onSseCommit(); writeSseHeaders(out) } }
                fun emitToolDeltaLocked(toolIdx: Int, id: String?, name: String?, argsChunk: String) {
                    ensureStartedLocked()
                    val fnObj = JSONObject().apply { if (name != null) put("name", name); put("arguments", argsChunk) }
                    val tcObj = JSONObject().put("index", toolIdx).put("function", fnObj).apply { if (id != null) { put("id", id); put("type", "function") } }
                    val chunk = JSONObject().put("id", completionId).put("object", "chat.completion.chunk").put("created", System.currentTimeMillis() / 1000L).put("model", displayModel)
                        .put("choices", JSONArray().put(JSONObject().put("index", 0).put("delta", JSONObject().put("tool_calls", JSONArray().put(tcObj))).put("finish_reason", JSONObject.NULL)))
                    writeSseRaw(out, "data: $chunk\n\n")
                }
                val router = LiveSseTagParser(
                    thinkingEnabled = parsed.thinking, parseTools = parsed.tools.isNotEmpty(), allowedTools = allowedTools,
                    onThinkDelta = { c -> if (c.isNotEmpty()) { ensureStartedLocked(); writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, displayModel, null, reasoningDelta = c)) } },
                    onProseDelta = { c -> if (c.isNotEmpty()) { ensureStartedLocked(); writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, displayModel, c)) } },
                    onToolOpen = { name, initArgs -> activeToolIdx = nextToolIdx++; emitToolDeltaLocked(activeToolIdx, "call_${UUID.randomUUID().toString().replace("-", "").take(16)}", name, initArgs) },
                    onToolArgsDelta = { p -> if (p.isNotEmpty() && activeToolIdx >= 0) emitToolDeltaLocked(activeToolIdx, null, null, p) },
                    onToolClose = { activeToolIdx = -1 },
                    onToolComplete = { name, args -> val idx = nextToolIdx++; emitToolDeltaLocked(idx, "call_${UUID.randomUUID().toString().replace("-", "").take(16)}", name, args); activeToolIdx = -1 }
                )
                val keepaliveJob: Job? = scope?.launch {
                    delay(3_000L)
                    while (isActive && !clientClosed) {
                        synchronized(sseLock) {
                            if (!clientClosed) runCatching { ensureStartedLocked(); writeSseRaw(out, ": keepalive\n\n") }.onFailure { clientClosed = true; backend.cancelCurrent() }
                        }
                        delay(8_000L)
                    }
                }
                val res = try {
                    backend.chatCompletion(effectiveModel, messages, tempImages.map { it.absolutePath }, requestMaxTokens, config.maxContextTokens, parsed.temperature, parsed.topP, thinking = parsed.thinking, reasoningEffort = parsed.reasoningEffort, thinkingBudgetTokens = parsed.thinkingBudgetTokens) { token ->
                        synchronized(sseLock) {
                            if (clientClosed) return@synchronized false
                            runCatching { router.feed(token); true }.getOrElse { clientClosed = true; backend.cancelCurrent(); false }
                        }
                    }
                } finally { keepaliveJob?.cancel() }
                synchronized(sseLock) {
                    if (!clientClosed) {
                        ensureStartedLocked(); router.finish()
                        val reason = when { router.emittedToolCalls > 0 -> "tool_calls"; parsed.hasExplicitMaxTokens && res.completionTokens >= parsed.maxTokens -> "length"; else -> "stop" }
                        writeSseRaw(out, LocalApiProtocol.formatOpenAiSseDelta(completionId, res.modelId, null, finishReason = reason))
                        writeSseRaw(out, "data: [DONE]\n\n")
                    }
                }
                return 200 to res.modelId
            }
            val res = backend.chatCompletion(effectiveModel, messages, tempImages.map { it.absolutePath }, requestMaxTokens, config.maxContextTokens, parsed.temperature, parsed.topP, thinking = parsed.thinking, reasoningEffort = parsed.reasoningEffort, thinkingBudgetTokens = parsed.thinkingBudgetTokens)
            val (prose, toolCalls) = if (parsed.tools.isNotEmpty()) LocalApiProtocol.extractToolCalls(res.text, allowedTools) else res.text to emptyList()
            writeJson(out, 200, LocalApiProtocol.buildOpenAiChatResponse(completionId, res.modelId, prose, res.reasoning, toolCalls, res.promptTokens, res.completionTokens))
            return 200 to res.modelId
        } finally { tempImages.forEach { it.delete() } }
    }

    private suspend fun handleAnthropicMessages(request: HttpRequest, out: OutputStream, onSseCommit: () -> Unit): Pair<Int, String> {
        val json = JSONObject(request.bodyUtf8())
        val parsed = LocalApiProtocol.parseAnthropicMessagesRequest(json, config.defaultMaxTokens, config.defaultReasoningEffort)
        val cleanModel = LocalApiProtocol.stripModelContextSuffix(parsed.model)
        val explicitLocalMatch = cleanModel.isNotBlank() && backend.listReadyModels().any { it.modality == "chat" && (it.id == cleanModel || it.name.equals(cleanModel, ignoreCase = true)) }
        val effectiveModel = if (explicitLocalMatch) cleanModel else config.defaultChatModelId.ifBlank { cleanModel }
        val (messages, tempImages) = materializeMessages(parsed)
        val msgId = "msg_${UUID.randomUUID().toString().replace("-", "").take(20)}"
        val allowedTools = parsed.tools.map { it.name }.toSet()
        try {
            if (parsed.stream) {
                val displayModel = effectiveModel.ifBlank { cleanModel.ifBlank { "omni-local" } }
                val sseLock = Any(); var sseStarted = false; var clientClosed = false; var blockIdx = 0
                var thinkBlockOpen = false; var textStarted = false; var toolBlockOpen = false
                fun sendEvt(ev: String, body: JSONObject) = writeSseRaw(out, LocalApiProtocol.formatAnthropicSseEvent(ev, body))
                fun ensureStartedLocked(inputTokens: Int = 1) {
                    if (!sseStarted) { sseStarted = true; onSseCommit(); writeSseHeaders(out); writeAnthropicMessageStart(out, msgId, displayModel, inputTokens) }
                }
                fun openThinkLocked() {
                    if (!thinkBlockOpen) {
                        ensureStartedLocked(); thinkBlockOpen = true
                        sendEvt("content_block_start", JSONObject().put("type", "content_block_start").put("index", blockIdx).put("content_block", JSONObject().put("type", "thinking").put("thinking", "")))
                    }
                }
                fun emitThinkLocked(c: String) {
                    if (c.isEmpty()) return
                    openThinkLocked()
                    sendEvt("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", blockIdx).put("delta", JSONObject().put("type", "thinking_delta").put("thinking", c)))
                }
                fun closeThinkLocked() {
                    if (thinkBlockOpen) {
                        sendEvt("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", blockIdx).put("delta", JSONObject().put("type", "signature_delta").put("signature", "omni_local")))
                        sendEvt("content_block_stop", JSONObject().put("type", "content_block_stop").put("index", blockIdx))
                        thinkBlockOpen = false; blockIdx++
                    }
                }
                fun emitTextLocked(c: String) {
                    if (c.isEmpty()) return
                    ensureStartedLocked()
                    if (!textStarted) {
                        textStarted = true
                        sendEvt("content_block_start", JSONObject().put("type", "content_block_start").put("index", blockIdx).put("content_block", JSONObject().put("type", "text").put("text", "")))
                    }
                    sendEvt("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", blockIdx).put("delta", JSONObject().put("type", "text_delta").put("text", c)))
                }
                fun closeTextLocked() {
                    if (textStarted) { sendEvt("content_block_stop", JSONObject().put("type", "content_block_stop").put("index", blockIdx)); textStarted = false; blockIdx++ }
                }
                fun openToolLocked(name: String, initArgs: String) {
                    closeTextLocked(); ensureStartedLocked()
                    val toolId = "toolu_${UUID.randomUUID().toString().replace("-", "").take(16)}"
                    sendEvt("content_block_start", JSONObject().put("type", "content_block_start").put("index", blockIdx).put("content_block", JSONObject().put("type", "tool_use").put("id", toolId).put("name", name).put("input", JSONObject())))
                    toolBlockOpen = true
                    if (initArgs.isNotEmpty()) sendEvt("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", blockIdx).put("delta", JSONObject().put("type", "input_json_delta").put("partial_json", initArgs)))
                }
                fun emitToolArgsLocked(p: String) {
                    if (p.isNotEmpty() && toolBlockOpen) sendEvt("content_block_delta", JSONObject().put("type", "content_block_delta").put("index", blockIdx).put("delta", JSONObject().put("type", "input_json_delta").put("partial_json", p)))
                }
                fun closeToolLocked() {
                    if (toolBlockOpen) { sendEvt("content_block_stop", JSONObject().put("type", "content_block_stop").put("index", blockIdx)); toolBlockOpen = false; blockIdx++ }
                }
                fun finishAnthropicSse(stopReason: String, outputTokens: Int) {
                    sendEvt("message_delta", JSONObject().put("type", "message_delta").put("delta", JSONObject().put("stop_reason", stopReason).put("stop_sequence", JSONObject.NULL)).put("usage", JSONObject().put("output_tokens", outputTokens)))
                    sendEvt("message_stop", JSONObject().put("type", "message_stop"))
                }
                val router = LiveSseTagParser(
                    thinkingEnabled = parsed.thinking, parseTools = parsed.tools.isNotEmpty(), allowedTools = allowedTools,
                    onThinkStart = ::openThinkLocked, onThinkDelta = ::emitThinkLocked, onThinkClose = ::closeThinkLocked,
                    onProseDelta = ::emitTextLocked, onBeforeToolOpen = ::closeTextLocked,
                    onToolOpen = ::openToolLocked, onToolArgsDelta = ::emitToolArgsLocked, onToolClose = ::closeToolLocked,
                    onToolComplete = { name, args -> openToolLocked(name, args); closeToolLocked() }
                )
                val keepaliveJob: Job? = scope?.launch {
                    delay(3_000L)
                    while (isActive && !clientClosed) {
                        synchronized(sseLock) {
                            if (!clientClosed) runCatching {
                                if (!sseStarted) ensureStartedLocked() else sendEvt("ping", JSONObject().put("type", "ping"))
                            }.onFailure { clientClosed = true; backend.cancelCurrent() }
                        }
                        delay(8_000L)
                    }
                }
                val res = try {
                    backend.chatCompletion(effectiveModel, messages, tempImages.map { it.absolutePath }, parsed.maxTokens, config.maxContextTokens, parsed.temperature, parsed.topP, thinking = parsed.thinking, reasoningEffort = parsed.reasoningEffort, thinkingBudgetTokens = parsed.thinkingBudgetTokens) { token ->
                        synchronized(sseLock) {
                            if (clientClosed) return@synchronized false
                            runCatching { router.feed(token); true }.getOrElse { clientClosed = true; backend.cancelCurrent(); false }
                        }
                    }
                } finally { keepaliveJob?.cancel() }
                val (prose, toolCalls) = if (parsed.tools.isNotEmpty()) LocalApiProtocol.extractToolCalls(res.text, allowedTools) else res.text to emptyList()
                synchronized(sseLock) {
                    if (!clientClosed) {
                        ensureStartedLocked(res.promptTokens)
                        if (!router.thinkClosed) router.finish()
                        else {
                            if (!router.thinkStarted && res.reasoning.isNotBlank() && parsed.tools.isNotEmpty()) { emitThinkLocked(res.reasoning); closeThinkLocked() }
                            if (parsed.tools.isNotEmpty()) router.finish()
                        }
                        if (parsed.tools.isEmpty()) {
                            if (!textStarted && prose.isNotEmpty()) emitTextLocked(prose)
                            closeTextLocked()
                            finishAnthropicSse(if (res.completionTokens >= parsed.maxTokens) "max_tokens" else "end_turn", res.completionTokens)
                        } else {
                            closeTextLocked(); closeToolLocked()
                            if (router.emittedToolCalls == 0 && !textStarted && blockIdx == 0) {
                                writeAnthropicPostThinkSseBody(out, blockIdx, prose, toolCalls, res.completionTokens, parsed.maxTokens)
                            } else {
                                val reason = when { router.emittedToolCalls > 0 -> "tool_use"; res.completionTokens >= parsed.maxTokens -> "max_tokens"; else -> "end_turn" }
                                finishAnthropicSse(reason, res.completionTokens)
                            }
                        }
                    }
                }
                return 200 to res.modelId
            }
            val res = backend.chatCompletion(effectiveModel, messages, tempImages.map { it.absolutePath }, parsed.maxTokens, config.maxContextTokens, parsed.temperature, parsed.topP, thinking = parsed.thinking, reasoningEffort = parsed.reasoningEffort, thinkingBudgetTokens = parsed.thinkingBudgetTokens)
            val (prose, toolCalls) = if (parsed.tools.isNotEmpty()) LocalApiProtocol.extractToolCalls(res.text, allowedTools) else res.text to emptyList()
            writeJson(out, 200, LocalApiProtocol.buildAnthropicMessageResponse(msgId, res.modelId, prose, res.reasoning, toolCalls, res.promptTokens, res.completionTokens))
            return 200 to res.modelId
        } finally { tempImages.forEach { it.delete() } }
    }

    private fun writeAnthropicMessageStart(
        out: OutputStream,
        msgId: String,
        model: String,
        inputTokens: Int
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
    }

    private fun writeAnthropicPostThinkSseBody(
        out: OutputStream,
        startBlockIdx: Int,
        text: String,
        toolCalls: List<ParsedToolCall>,
        outputTokens: Int,
        maxTokens: Int = Int.MAX_VALUE
    ) {
        var blockIdx = startBlockIdx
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
        val stopReason = when {
            toolCalls.isNotEmpty() -> "tool_use"
            outputTokens >= maxTokens -> "max_tokens"
            else -> "end_turn"
        }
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

    private fun handlePeerInfo(out: OutputStream): Pair<Int, String> {
        val ready = backend.listReadyModels()
        val meta = pairingManager?.metadata() ?: PeerHostMetadata()
        val info = PeerDeviceInfo(
            serverId = meta.serverId,
            deviceName = meta.deviceName,
            soc = meta.soc,
            appVersion = meta.appVersion,
            port = boundPort,
            readyModelsCount = ready.size,
            modalities = ready.map { it.modality }.distinct(),
            authRequired = config.requireAuth,
            pairingEnabled = pairingManager != null
        )
        writeJson(out, 200, info.toJson())
        return 200 to "peer:info"
    }

    private fun handlePeerPairPost(request: HttpRequest, remoteIp: String, out: OutputStream): Pair<Int, String> {
        val mgr = pairingManager
        if (mgr == null) {
            writeJson(out, 501, LocalApiProtocol.buildOpenAiError("Peer pairing is not enabled on this host", "not_implemented"))
            return 501 to "peer:disabled"
        }
        val json = runCatching { JSONObject(request.bodyUtf8()) }.getOrElse { JSONObject() }
        val clientName = json.optString("client_name").ifBlank { "Bako Peer" }
        val clientDeviceId = json.optString("client_device_id")
        val pairCode = json.optString("pair_code").takeIf { it.isNotBlank() }
        return when (val outcome = mgr.handlePairPost(clientName, clientDeviceId, pairCode, remoteIp)) {
            is PairPostOutcome.Approved -> {
                val resp = JSONObject()
                    .put("status", "approved")
                    .put("peer_id", outcome.peerToken.peerId)
                    .put("token", outcome.peerToken.token)
                    .put("device_name", outcome.deviceName)
                    .put("server_id", outcome.serverId)
                writeJson(out, 200, resp)
                200 to "peer:paired:${outcome.peerToken.clientName}"
            }
            is PairPostOutcome.Pending -> {
                val resp = JSONObject()
                    .put("status", "pending")
                    .put("request_id", outcome.request.requestId)
                    .put("poll_url", "/v1/peer/pair/${outcome.request.requestId}")
                    .put("expires_in", ((outcome.request.expiresAtMs - outcome.request.requestedAtMs) / 1000L).coerceAtLeast(1L))
                writeJson(out, 202, resp)
                202 to "peer:pending:${outcome.request.clientName}"
            }
            is PairPostOutcome.Rejected -> {
                writeJson(out, outcome.statusCode, LocalApiProtocol.buildOpenAiError(outcome.reason, "pairing_error"))
                outcome.statusCode to "peer:rejected"
            }
        }
    }

    private fun handlePeerPairPoll(requestId: String, out: OutputStream): Pair<Int, String> {
        val mgr = pairingManager
        if (mgr == null) {
            writeJson(out, 501, LocalApiProtocol.buildOpenAiError("Peer pairing is not enabled", "not_implemented"))
            return 501 to "peer:disabled"
        }
        return when (val outcome = mgr.pollPairRequest(requestId)) {
            is PairPollOutcome.Pending -> {
                writeJson(out, 202, JSONObject().put("status", "pending").put("request_id", requestId))
                202 to "peer:pending"
            }
            is PairPollOutcome.Approved -> {
                val resp = JSONObject()
                    .put("status", "approved")
                    .put("peer_id", outcome.peerToken.peerId)
                    .put("token", outcome.peerToken.token)
                    .put("device_name", outcome.deviceName)
                    .put("server_id", outcome.serverId)
                writeJson(out, 200, resp)
                200 to "peer:approved:${outcome.peerToken.clientName}"
            }
            PairPollOutcome.Denied -> {
                writeJson(out, 403, JSONObject().put("status", "denied").put("message", "Pairing denied by host owner"))
                403 to "peer:denied"
            }
            PairPollOutcome.Expired -> {
                writeJson(out, 410, JSONObject().put("status", "expired").put("message", "Pairing request expired"))
                410 to "peer:expired"
            }
            PairPollOutcome.NotFound -> {
                writeJson(out, 404, LocalApiProtocol.buildOpenAiError("Pairing request not found", "not_found"))
                404 to "peer:not_found"
            }
        }
    }

    private fun handleCancelJob(request: HttpRequest, out: OutputStream): Pair<Int, String> {
        val rest = request.path.removePrefix("/v1/jobs/")
        val jobId = rest.removeSuffix("/cancel").trim()
        val job = jobs[jobId]
        if (job == null) {
            writeJson(out, 404, LocalApiProtocol.buildOpenAiError("Job not found: $jobId", "not_found"))
            return 404 to jobId
        }
        activeJobHandles.remove(jobId)?.cancel()
        if (job.status == "queued" || job.status == "running") {
            backend.cancelCurrent()
            val updated = job.copy(status = "cancelled", progressText = "Cancelled", error = "Cancelled by client")
            jobs[jobId] = updated
            writeJson(out, 200, updated.toJson())
        } else {
            writeJson(out, 200, job.toJson())
        }
        return 200 to "cancel:$jobId"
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
        pruneOldJobs()
        val id = "job_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val initial = LocalApiAsyncJob(id = id, modality = modality, status = "queued", progressText = "Queued", progressFraction = 0.02f)
        jobs[id] = initial
        val handle = scope?.launch {
            jobs[id] = initial.copy(status = "running", progressText = "Running", progressFraction = 0.05f)
            runCatching {
                block { stage ->
                    val frac = RemoteBakoClient.extractFractionFromStage(stage)
                    jobs[id]?.let { cur ->
                        if (cur.status != "cancelled") {
                            jobs[id] = cur.copy(
                                progressText = stage,
                                progressFraction = frac ?: cur.progressFraction
                            )
                        }
                    }
                }
            }.onSuccess { artifact ->
                jobs[id] = (jobs[id] ?: initial).copy(
                    status = "completed",
                    progressText = "Completed",
                    progressFraction = 1f,
                    artifactPath = artifact.file.absolutePath,
                    artifactMime = artifact.mimeType,
                    modelId = artifact.modelId,
                    summary = artifact.summary
                )
            }.onFailure { err ->
                val cur = jobs[id]
                if (cur == null || cur.status != "cancelled") {
                    jobs[id] = (cur ?: initial).copy(
                        status = "failed",
                        progressText = "Failed",
                        error = err.message ?: err.toString()
                    )
                }
            }
            activeJobHandles.remove(id)
        }
        if (handle != null) activeJobHandles[id] = handle
        return initial
    }

    private fun pruneOldJobs() {
        if (jobs.size < 60) return
        val toRemove = jobs.values
            .filter { it.status == "completed" || it.status == "failed" || it.status == "cancelled" }
            .sortedBy { it.createdAtMs }
            .take((jobs.size - 40).coerceAtLeast(1))
        toRemove.forEach { jobs.remove(it.id) }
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

    private fun writeJson(
        out: OutputStream,
        status: Int,
        json: JSONObject,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        writeBinary(
            out = out,
            status = status,
            contentType = "application/json; charset=utf-8",
            bytes = json.toString().toByteArray(StandardCharsets.UTF_8),
            extraHeaders = extraHeaders
        )
    }

    private fun writeBinary(
        out: OutputStream,
        status: Int,
        contentType: String,
        bytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val reason = httpReason(status)
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Content-Type: ").append(contentType).append("\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, x-api-key, anthropic-version, Mcp-Session-Id, MCP-Protocol-Version\r\n")
            append("Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n")
            append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
            extraHeaders.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
            append("Connection: close\r\n\r\n")
        }
        out.write(header.toByteArray(StandardCharsets.ISO_8859_1))
        out.write(bytes)
        out.flush()
    }

    private fun writeEmptyResponse(
        out: OutputStream,
        status: Int,
        reason: String,
        extraHeaders: Map<String, String> = emptyMap()
    ) {
        val header = buildString {
            append("HTTP/1.1 ").append(status).append(' ').append(reason).append("\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Headers: Authorization, Content-Type, x-api-key, anthropic-version, Mcp-Session-Id, MCP-Protocol-Version\r\n")
            append("Access-Control-Expose-Headers: Mcp-Session-Id, MCP-Protocol-Version\r\n")
            append("Access-Control-Allow-Methods: GET, POST, DELETE, OPTIONS\r\n")
            extraHeaders.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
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
        200 -> "OK"; 202 -> "Accepted"; 204 -> "No Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"
        404 -> "Not Found"; 405 -> "Method Not Allowed"; 409 -> "Conflict"; else -> "Internal Server Error"
    }

    private companion object {
        val SSE_XML_FN_HEADER = Regex("""^<function=([^>\s]+)>""", RegexOption.IGNORE_CASE)
        val SSE_XML_PARAM_START = Regex("""^<parameter=([^>\s]+)>""", RegexOption.IGNORE_CASE)
        val SSE_JSON_HEADER = Regex("""^\{\s*"name"\s*:\s*"([^"]+)"[\s\S]*?"(?:arguments|input)"\s*:\s*\{""")
    }
}
