package com.tiggy.bako.api

import com.tiggy.bako.agent.OmniAgentTools
import com.tiggy.bako.engine.LocalApiBackend
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Standard Streamable HTTP Model Context Protocol (MCP) JSON-RPC 2.0 handler (`POST /mcp`).
 *
 * Implements MCP Streamable HTTP transport (`2025-03-26` & `2024-11-05`):
 * - `initialize`: negotiates protocol version, returns serverInfo + tools capability, issues `Mcp-Session-Id`.
 * - `notifications/initialized` (and any JSON-RPC notification): returns HTTP 202 Accepted with empty body.
 * - `ping`: returns empty result `{}`.
 * - `tools/list`: exposes Bako's unified tool registry (all 8 local modalities + RAG + Decision + sandboxed workspace tools).
 * - `tools/call`: invokes tools against [LocalApiBackend] and the active sandboxed workspace directory.
 */
data class McpHttpOutcome(
    val statusCode: Int,
    val jsonBody: String? = null,
    val extraHeaders: Map<String, String> = emptyMap(),
    val logDetail: String = ""
)

class McpServerHandler(
    private val backend: LocalApiBackend,
    private val workspaceDirProvider: () -> File?,
    private val serverVersion: String = "0.2.5"
) {
    private val sessions = ConcurrentHashMap<String, Long>()

    fun closeSession(sessionId: String?) {
        if (!sessionId.isNullOrBlank()) {
            sessions.remove(sessionId.trim())
        }
    }

    suspend fun handlePost(request: HttpRequest): McpHttpOutcome {
        val rawBody = String(request.body, Charsets.UTF_8).trim()
        if (rawBody.isEmpty()) {
            return McpHttpOutcome(
                statusCode = 400,
                jsonBody = jsonRpcError(JSONObject.NULL, -32700, "Empty JSON-RPC body").toString(),
                logDetail = "mcp:parse_error"
            )
        }

        // JSON-RPC 2.0 batch array support
        if (rawBody.startsWith("[")) {
            val batch = runCatching { JSONArray(rawBody) }.getOrElse {
                return McpHttpOutcome(
                    statusCode = 400,
                    jsonBody = jsonRpcError(JSONObject.NULL, -32700, "Invalid JSON batch: ${it.message}").toString(),
                    logDetail = "mcp:parse_error"
                )
            }
            if (batch.length() == 0) {
                return McpHttpOutcome(
                    statusCode = 400,
                    jsonBody = jsonRpcError(JSONObject.NULL, -32600, "Empty JSON-RPC batch").toString(),
                    logDetail = "mcp:invalid_batch"
                )
            }
            val responses = JSONArray()
            val extraHeaders = linkedMapOf<String, String>()
            val methods = mutableListOf<String>()
            for (i in 0 until batch.length()) {
                val item = batch.optJSONObject(i)
                if (item == null) {
                    responses.put(jsonRpcError(JSONObject.NULL, -32600, "Invalid Request in batch"))
                    continue
                }
                val (respObj, hdrs, label) = handleSingleMessage(item)
                extraHeaders.putAll(hdrs)
                if (label.isNotBlank()) methods += label
                if (respObj != null) responses.put(respObj)
            }
            return if (responses.length() == 0) {
                McpHttpOutcome(
                    statusCode = 202,
                    jsonBody = null,
                    extraHeaders = extraHeaders,
                    logDetail = methods.joinToString(",").ifBlank { "mcp:notification" }
                )
            } else {
                McpHttpOutcome(
                    statusCode = 200,
                    jsonBody = responses.toString(),
                    extraHeaders = extraHeaders,
                    logDetail = methods.joinToString(",")
                )
            }
        }

        val obj = runCatching { JSONObject(rawBody) }.getOrElse {
            return McpHttpOutcome(
                statusCode = 400,
                jsonBody = jsonRpcError(JSONObject.NULL, -32700, "Parse error: ${it.message}").toString(),
                logDetail = "mcp:parse_error"
            )
        }
        val (respObj, hdrs, label) = handleSingleMessage(obj)
        return if (respObj == null) {
            McpHttpOutcome(
                statusCode = 202,
                jsonBody = null,
                extraHeaders = hdrs,
                logDetail = label.ifBlank { "mcp:notification" }
            )
        } else {
            McpHttpOutcome(
                statusCode = 200,
                jsonBody = respObj.toString(),
                extraHeaders = hdrs,
                logDetail = label
            )
        }
    }

    private suspend fun handleSingleMessage(
        msg: JSONObject
    ): Triple<JSONObject?, Map<String, String>, String> {
        val hasId = msg.has("id") && !msg.isNull("id")
        val id: Any = if (hasId) msg.get("id") else JSONObject.NULL
        val method = msg.optString("method").trim()
        if (method.isEmpty()) {
            val err = if (hasId) jsonRpcError(id, -32600, "Missing JSON-RPC method") else null
            return Triple(err, emptyMap(), "mcp:invalid")
        }

        // Notifications have no `id` and expect HTTP 202 with no response body
        if (!hasId || method == "notifications/initialized" || method.startsWith("notifications/")) {
            return Triple(null, emptyMap(), "mcp:$method")
        }

        val params = msg.optJSONObject("params") ?: JSONObject()
        return when (method) {
            "initialize" -> {
                val requested = params.optString("protocolVersion").trim()
                val negotiated = if (requested in SUPPORTED_PROTOCOL_VERSIONS) requested else LATEST_PROTOCOL_VERSION
                val sessionId = "bako-mcp-${UUID.randomUUID().toString().replace("-", "").take(16)}"
                val nowMs = System.currentTimeMillis()
                if (sessions.size >= MAX_SESSIONS) {
                    val cutoff = nowMs - SESSION_TTL_MS
                    sessions.entries.removeIf { it.value < cutoff }
                    while (sessions.size >= MAX_SESSIONS) {
                        val oldest = sessions.entries.minByOrNull { it.value }?.key ?: break
                        sessions.remove(oldest)
                    }
                }
                sessions[sessionId] = nowMs
                val result = JSONObject()
                    .put("protocolVersion", negotiated)
                    .put(
                        "capabilities",
                        JSONObject()
                            .put("tools", JSONObject().put("listChanged", false))
                    )
                    .put(
                        "serverInfo",
                        JSONObject()
                            .put("name", "bako")
                            .put("title", "Bako On-Device Multimodal AI")
                            .put("version", serverVersion)
                    )
                    .put(
                        "instructions",
                        "Bako local on-device multimodal AI server. Call list_local_capabilities first to see installed offline models. Supports local image generation/upscale/cutout, music (YuE2), video (Wan2.2), speech TTS & voice cloning, SenseVoice ASR transcription, PaddleOCR-VL document scan, Elephant-1 decision analysis, local SQLite RAG search, and sandboxed workspace file tools."
                    )
                Triple(
                    jsonRpcResult(id, result),
                    mapOf(
                        HEADER_SESSION_ID to sessionId,
                        HEADER_PROTOCOL_VERSION to negotiated
                    ),
                    "mcp:initialize"
                )
            }

            "ping" -> Triple(jsonRpcResult(id, JSONObject()), emptyMap(), "mcp:ping")

            "tools/list" -> {
                val includeWorkspace = workspaceDirProvider() != null
                val specs = OmniAgentTools.allToolSpecs(includeWorkspace = includeWorkspace)
                val toolsArr = JSONArray().apply {
                    specs.forEach { spec ->
                        val toolObj = JSONObject()
                            .put("name", spec.name)
                            .put("description", spec.description)
                            .put("inputSchema", spec.inputSchemaJson)
                            .put("annotations", buildToolAnnotations(spec.name))
                        put(toolObj)
                    }
                }
                Triple(
                    jsonRpcResult(id, JSONObject().put("tools", toolsArr)),
                    emptyMap(),
                    "mcp:tools/list(${specs.size})"
                )
            }

            "tools/call" -> {
                val toolName = params.optString("name").trim()
                if (toolName.isEmpty()) {
                    return Triple(
                        jsonRpcError(id, -32602, "Missing required params.name for tools/call"),
                        emptyMap(),
                        "mcp:tools/call(invalid)"
                    )
                }
                val argsObj = when (val rawArgs = params.opt("arguments")) {
                    is JSONObject -> rawArgs
                    is String -> runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
                    null -> JSONObject()
                    else -> return Triple(
                        jsonRpcError(id, -32602, "params.arguments must be a JSON object"),
                        emptyMap(),
                        "mcp:tools/call($toolName)"
                    )
                }
                val call = ParsedToolCall(
                    id = "mcp_${UUID.randomUUID().toString().take(8)}",
                    name = toolName,
                    arguments = argsObj
                )
                val outcome = OmniAgentTools.execute(
                    backend = backend,
                    call = call,
                    contextImagePath = null,
                    workspaceDir = workspaceDirProvider()
                )
                val contentArr = JSONArray().put(
                    JSONObject()
                        .put("type", "text")
                        .put("text", outcome.observationText)
                )
                val callResult = JSONObject()
                    .put("content", contentArr)
                    .put("isError", outcome.isError)

                val structured = JSONObject()
                outcome.artifact?.let { art ->
                    structured.put(
                        "artifact",
                        JSONObject()
                            .put("kind", art.kind.wire)
                            .put("file_path", art.filePath)
                            .put("mime_type", art.mimeType)
                            .put("label", art.label)
                            .put("summary", art.summary)
                    )
                }
                if (outcome.diff.isNotBlank()) {
                    structured.put("diff", outcome.diff)
                }
                if (structured.length() > 0) {
                    callResult.put("structuredContent", structured)
                }

                Triple(
                    jsonRpcResult(id, callResult),
                    emptyMap(),
                    "mcp:call:$toolName"
                )
            }

            else -> Triple(
                jsonRpcError(id, -32601, "Method not found: $method"),
                emptyMap(),
                "mcp:unknown:$method"
            )
        }
    }

    private fun buildToolAnnotations(name: String): JSONObject {
        val readOnly = name in READ_ONLY_TOOLS
        val destructive = name == "delete_file"
        return JSONObject()
            .put("readOnlyHint", readOnly)
            .put("destructiveHint", destructive)
            .put("idempotentHint", readOnly)
            .put("openWorldHint", false)
    }

    companion object {
        const val LATEST_PROTOCOL_VERSION = "2025-03-26"
        val SUPPORTED_PROTOCOL_VERSIONS = setOf("2025-03-26", "2024-11-05")
        const val HEADER_SESSION_ID = "Mcp-Session-Id"
        const val HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version"
        private const val MAX_SESSIONS = 128
        private const val SESSION_TTL_MS = 24L * 60L * 60L * 1000L
        private val READ_ONLY_TOOLS = setOf(
            "list_local_capabilities", "search_knowledge_base", "run_decision_analysis",
            "scan_document_ocr", "transcribe_audio", "list_files", "read_file", "grep_search"
        )

        fun jsonRpcResult(id: Any, result: JSONObject): JSONObject = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put("result", result)

        fun jsonRpcError(id: Any, code: Int, message: String): JSONObject = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", id)
            .put(
                "error",
                JSONObject()
                    .put("code", code)
                    .put("message", message)
            )
    }
}
