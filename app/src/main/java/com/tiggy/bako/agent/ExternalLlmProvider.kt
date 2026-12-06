package com.tiggy.bako.agent

import android.content.Context
import com.tiggy.bako.api.ParsedToolCall
import com.tiggy.bako.api.ParsedToolSpec
import com.tiggy.bako.engine.ReasoningEffort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.Locale
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

enum class ExternalApiProtocol(val wire: String, val displayName: String) {
    Anthropic("anthropic", "Anthropic Messages"),
    OpenAiCompatible("openai", "OpenAI Compatible"),
    Gemini("gemini", "Google Gemini");

    companion object {
        fun fromWire(raw: String?): ExternalApiProtocol =
            entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: OpenAiCompatible
    }
}

data class ExternalLlmProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val protocol: ExternalApiProtocol,
    val baseUrl: String,
    val modelName: String,
    val enabled: Boolean = true
) {
    fun validate() {
        require(name.isNotBlank()) { "配置名称不能为空" }
        val trimmed = baseUrl.trim()
        require(trimmed.startsWith("https://", ignoreCase = true)) {
            "为保护 API 密钥与隐私，外部模型地址必须使用 https://"
        }
        require(modelName.isNotBlank()) { "模型名称不能为空" }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("protocol", protocol.wire)
        .put("baseUrl", baseUrl)
        .put("modelName", modelName)
        .put("enabled", enabled)

    companion object {
        fun fromJson(o: JSONObject): ExternalLlmProfile? {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            val baseUrl = o.optString("baseUrl").trim()
            val modelName = o.optString("modelName").trim()
            if (id.isEmpty() || name.isEmpty() || baseUrl.isEmpty() || modelName.isEmpty()) return null
            return ExternalLlmProfile(
                id = id,
                name = name,
                protocol = ExternalApiProtocol.fromWire(o.optString("protocol")),
                baseUrl = baseUrl,
                modelName = modelName,
                enabled = o.optBoolean("enabled", true)
            )
        }

        val Templates: List<ExternalLlmProfile> = listOf(
            ExternalLlmProfile(
                id = "preset-anthropic",
                name = "Anthropic Claude",
                protocol = ExternalApiProtocol.Anthropic,
                baseUrl = "https://api.anthropic.com/v1",
                modelName = "claude-sonnet-4-5"
            ),
            ExternalLlmProfile(
                id = "preset-openai",
                name = "OpenAI",
                protocol = ExternalApiProtocol.OpenAiCompatible,
                baseUrl = "https://api.openai.com/v1",
                modelName = "gpt-5"
            ),
            ExternalLlmProfile(
                id = "preset-gemini",
                name = "Google Gemini",
                protocol = ExternalApiProtocol.Gemini,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                modelName = "gemini-2.5-pro"
            ),
            ExternalLlmProfile(
                id = "preset-deepseek",
                name = "DeepSeek",
                protocol = ExternalApiProtocol.OpenAiCompatible,
                baseUrl = "https://api.deepseek.com/v1",
                modelName = "deepseek-reasoner"
            )
        )
    }
}

object ExternalProviderRepository {
    private const val PREFS_NAME = "omni_external_providers"
    private const val KEY_PROFILES_JSON = "profiles_json"
    private const val KEY_ACTIVE_ID = "active_provider_id"
    private const val KEY_AGENT_ENABLED = "agent_mode_enabled"

    fun listProfiles(context: Context): List<ExternalLlmProfile> {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(ExternalLlmProfile::fromJson)?.let(::add)
            }
        }
    }

    fun saveProfile(context: Context, profile: ExternalLlmProfile, apiKey: String?) {
        profile.validate()
        val current = listProfiles(context).filterNot { it.id == profile.id } + profile
        val arr = JSONArray().apply { current.forEach { put(it.toJson()) } }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILES_JSON, arr.toString())
            .apply()
        if (apiKey != null && apiKey.isNotBlank()) {
            EncryptedSecretStore.putSecret(context, profile.id, apiKey)
        }
    }

    fun deleteProfile(context: Context, id: String) {
        val current = listProfiles(context).filterNot { it.id == id }
        val arr = JSONArray().apply { current.forEach { put(it.toJson()) } }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putString(KEY_PROFILES_JSON, arr.toString())
        if (prefs.getString(KEY_ACTIVE_ID, null) == id) {
            editor.remove(KEY_ACTIVE_ID)
        }
        editor.apply()
        EncryptedSecretStore.deleteSecret(context, id)
    }

    fun activeProviderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_ID, null)?.takeIf { it.isNotBlank() }

    fun setActiveProviderId(context: Context, id: String?) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .apply { if (id.isNullOrBlank()) remove(KEY_ACTIVE_ID) else putString(KEY_ACTIVE_ID, id) }
            .apply()
    }

    fun isAgentModeEnabled(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AGENT_ENABLED, false)

    fun setAgentModeEnabled(context: Context, enabled: Boolean) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AGENT_ENABLED, enabled)
            .apply()
    }
}

data class AgentBrainTurnMessage(
    val role: String, // "user", "assistant", "tool"
    val text: String = "",
    val toolCalls: List<ParsedToolCall> = emptyList(),
    val toolCallId: String = "",
    val toolName: String = "",
    val reasoning: String = "",
    val thinkingSignature: String = "",
    val isError: Boolean = false,
    val imagePath: String? = null
)

data class AgentBrainTurnResult(
    val text: String,
    val toolCalls: List<ParsedToolCall>,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val reasoning: String = "",
    val thinkingSignature: String = ""
)

/**
 * Strictly HTTPS-only streaming client supporting Anthropic, OpenAI-compatible, and Google Gemini
 * APIs with live SSE streaming, thinking/reasoning_effort passthrough, and native multi-turn
 * coalesced tool_result handling for Bako's on-device Code + Multimodal Agent Harness.
 */
object ExternalLlmClient {
    suspend fun completeTurn(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int = 2048,
        temperature: Float = 0.5f,
        reasoningEffort: ReasoningEffort = ReasoningEffort.Off,
        onTextDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {},
        stream: Boolean = true
    ): AgentBrainTurnResult = withContext(Dispatchers.IO) {
        profile.validate()
        require(apiKey.isNotBlank()) { "请先为 ${profile.name} 配置加密 API Key" }
        when (profile.protocol) {
            ExternalApiProtocol.Anthropic -> callAnthropic(
                profile, apiKey, systemPrompt, history, tools, maxTokens, temperature, reasoningEffort, onTextDelta, onReasoningDelta, stream
            )
            ExternalApiProtocol.OpenAiCompatible -> callOpenAi(
                profile, apiKey, systemPrompt, history, tools, maxTokens, temperature, reasoningEffort, onTextDelta, onReasoningDelta, stream
            )
            ExternalApiProtocol.Gemini -> callGemini(
                profile, apiKey, systemPrompt, history, tools, maxTokens, temperature, reasoningEffort, onTextDelta, onReasoningDelta, stream
            )
        }
    }

    internal fun thinkingBudgetFor(effort: ReasoningEffort): Int = when (effort) {
        ReasoningEffort.Off -> 0
        ReasoningEffort.Low -> 2048
        ReasoningEffort.Medium -> 6144
        ReasoningEffort.High -> 12288
        ReasoningEffort.XHigh -> 24576
    }

    internal fun buildAnthropicPayload(
        profile: ExternalLlmProfile,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        stream: Boolean
    ): JSONObject {
        val messagesArr = JSONArray()
        var idx = 0
        while (idx < history.size) {
            val m = history[idx]
            when (m.role) {
                "assistant" -> {
                    val content = JSONArray()
                    if (m.reasoning.isNotBlank() && m.thinkingSignature.isNotBlank()) {
                        content.put(
                            JSONObject()
                                .put("type", "thinking")
                                .put("thinking", m.reasoning)
                                .put("signature", m.thinkingSignature)
                        )
                    }
                    if (m.text.isNotBlank()) content.put(JSONObject().put("type", "text").put("text", m.text))
                    m.toolCalls.forEach { tc ->
                        content.put(
                            JSONObject()
                                .put("type", "tool_use")
                                .put("id", tc.id)
                                .put("name", tc.name)
                                .put("input", tc.arguments)
                        )
                    }
                    if (content.length() > 0) {
                        messagesArr.put(JSONObject().put("role", "assistant").put("content", content))
                    }
                    idx++
                }
                "tool" -> {
                    // Coalesce consecutive tool_result blocks into a single user message (Anthropic requirement).
                    val content = JSONArray()
                    while (idx < history.size && history[idx].role == "tool") {
                        val tm = history[idx]
                        val block = JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", tm.toolCallId)
                            .put("content", tm.text)
                        if (tm.isError) block.put("is_error", true)
                        content.put(block)
                        idx++
                    }
                    messagesArr.put(JSONObject().put("role", "user").put("content", content))
                }
                else -> {
                    val img = encodeImageBase64(m.imagePath)
                    if (img != null) {
                        val content = JSONArray()
                            .put(
                                JSONObject()
                                    .put("type", "image")
                                    .put(
                                        "source",
                                        JSONObject()
                                            .put("type", "base64")
                                            .put("media_type", img.first)
                                            .put("data", img.second)
                                    )
                            )
                            .put(JSONObject().put("type", "text").put("text", m.text))
                        messagesArr.put(JSONObject().put("role", "user").put("content", content))
                    } else {
                        messagesArr.put(JSONObject().put("role", "user").put("content", m.text))
                    }
                    idx++
                }
            }
        }

        val budget = thinkingBudgetFor(reasoningEffort)
        val effectiveMax = if (budget > 0) {
            maxOf(maxTokens, budget + 4096).coerceIn(2048, 32768)
        } else {
            maxTokens.coerceIn(128, 16384)
        }
        val payload = JSONObject()
            .put("model", profile.modelName)
            .put("max_tokens", effectiveMax)
            .put("system", systemPrompt)
            .put("messages", messagesArr)
            .put("stream", stream)

        if (budget > 0) {
            payload.put(
                "thinking",
                JSONObject().put("type", "enabled").put("budget_tokens", budget)
            )
            // Anthropic prohibits non-1.0 temperature when extended thinking is enabled.
        } else {
            payload.put("temperature", temperature.toDouble())
        }

        if (tools.isNotEmpty()) {
            payload.put("tools", JSONArray().apply {
                tools.forEach { t ->
                    put(
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("input_schema", t.inputSchemaJson)
                    )
                }
            })
        }
        return payload
    }

    internal fun buildOpenAiPayload(
        profile: ExternalLlmProfile,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        stream: Boolean
    ): JSONObject {
        val messagesArr = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        history.forEach { m ->
            when (m.role) {
                "assistant" -> {
                    val obj = JSONObject().put("role", "assistant")
                    obj.put("content", if (m.text.isBlank()) JSONObject.NULL else m.text)
                    if (m.reasoning.isNotBlank()) {
                        // Preserved for DeepSeek-Reasoner / OpenAI-compat multi-turn tool calls.
                        obj.put("reasoning_content", m.reasoning)
                    }
                    if (m.toolCalls.isNotEmpty()) {
                        obj.put("tool_calls", JSONArray().apply {
                            m.toolCalls.forEach { tc ->
                                put(
                                    JSONObject()
                                        .put("id", tc.id)
                                        .put("type", "function")
                                        .put("function", JSONObject().put("name", tc.name).put("arguments", tc.arguments.toString()))
                                )
                            }
                        })
                    }
                    messagesArr.put(obj)
                }
                "tool" -> {
                    messagesArr.put(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", m.toolCallId)
                            .put("name", m.toolName)
                            .put("content", m.text)
                    )
                }
                else -> {
                    val img = encodeImageBase64(m.imagePath)
                    if (img != null) {
                        val content = JSONArray()
                            .put(JSONObject().put("type", "text").put("text", m.text))
                            .put(
                                JSONObject()
                                    .put("type", "image_url")
                                    .put("image_url", JSONObject().put("url", "data:${img.first};base64,${img.second}"))
                            )
                        messagesArr.put(JSONObject().put("role", "user").put("content", content))
                    } else {
                        messagesArr.put(JSONObject().put("role", "user").put("content", m.text))
                    }
                }
            }
        }

        val lowerModel = profile.modelName.lowercase(Locale.US)
        val isOpenAiReasoningSeries = lowerModel.startsWith("o1") || lowerModel.startsWith("o3") ||
            lowerModel.startsWith("o4") || lowerModel.startsWith("gpt-5")
        val clampedMax = maxTokens.coerceIn(128, 32768)

        val payload = JSONObject()
            .put("model", profile.modelName)
            .put("messages", messagesArr)
            .put("stream", stream)

        if (stream) {
            payload.put("stream_options", JSONObject().put("include_usage", true))
        }
        if (isOpenAiReasoningSeries) {
            payload.put("max_completion_tokens", clampedMax)
            if (reasoningEffort.isEnabled) {
                val effortWire = when (reasoningEffort) {
                    ReasoningEffort.Low -> "low"
                    ReasoningEffort.Medium -> "medium"
                    ReasoningEffort.High, ReasoningEffort.XHigh -> "high"
                    ReasoningEffort.Off -> "low"
                }
                payload.put("reasoning_effort", effortWire)
            }
        } else {
            payload.put("max_tokens", clampedMax)
            payload.put("temperature", temperature.toDouble())
            if (reasoningEffort.isEnabled) {
                payload.put("reasoning_effort", reasoningEffort.apiValue)
            }
        }

        if (tools.isNotEmpty()) {
            payload.put("tools", JSONArray().apply {
                tools.forEach { t ->
                    put(
                        JSONObject()
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", t.name)
                                    .put("description", t.description)
                                    .put("parameters", t.inputSchemaJson)
                            )
                    )
                }
            })
        }
        return payload
    }

    internal fun buildGeminiPayload(
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort
    ): JSONObject {
        val contents = JSONArray()
        var idx = 0
        while (idx < history.size) {
            val m = history[idx]
            when (m.role) {
                "assistant" -> {
                    val parts = JSONArray()
                    if (m.text.isNotBlank()) parts.put(JSONObject().put("text", m.text))
                    m.toolCalls.forEachIndexed { callIdx, tc ->
                        val part = JSONObject().put(
                            "functionCall",
                            JSONObject().put("name", tc.name).put("args", tc.arguments)
                        )
                        if (callIdx == 0 && m.thinkingSignature.isNotBlank()) {
                            part.put("thoughtSignature", m.thinkingSignature)
                        }
                        parts.put(part)
                    }
                    if (parts.length() > 0) contents.put(JSONObject().put("role", "model").put("parts", parts))
                    idx++
                }
                "tool" -> {
                    // Coalesce consecutive functionResponse parts into a single user turn.
                    val parts = JSONArray()
                    while (idx < history.size && history[idx].role == "tool") {
                        val tm = history[idx]
                        val respObj = JSONObject().put("result", tm.text)
                        if (tm.isError) respObj.put("error", true)
                        parts.put(
                            JSONObject().put(
                                "functionResponse",
                                JSONObject()
                                    .put("name", tm.toolName)
                                    .put("response", respObj)
                            )
                        )
                        idx++
                    }
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
                else -> {
                    val parts = JSONArray()
                    val img = encodeImageBase64(m.imagePath)
                    if (img != null) {
                        parts.put(
                            JSONObject().put(
                                "inlineData",
                                JSONObject().put("mimeType", img.first).put("data", img.second)
                            )
                        )
                    }
                    parts.put(JSONObject().put("text", m.text))
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                    idx++
                }
            }
        }

        val genCfg = JSONObject()
            .put("maxOutputTokens", maxTokens.coerceIn(128, 32768))
            .put("temperature", temperature.toDouble())
        val budget = thinkingBudgetFor(reasoningEffort)
        if (budget > 0) {
            genCfg.put(
                "thinkingConfig",
                JSONObject()
                    .put("includeThoughts", true)
                    .put("thinkingBudget", budget)
            )
        }

        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put("generationConfig", genCfg)
        if (tools.isNotEmpty()) {
            val decls = JSONArray().apply {
                tools.forEach { t ->
                    put(
                        JSONObject()
                            .put("name", t.name)
                            .put("description", t.description)
                            .put("parameters", t.inputSchemaJson)
                    )
                }
            }
            payload.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", decls)))
        }
        return payload
    }

    internal fun parseAnthropicSse(
        reader: BufferedReader,
        onTextDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {}
    ): AgentBrainTurnResult {
        val textBuf = StringBuilder()
        val reasonBuf = StringBuilder()
        val sigBuf = StringBuilder()
        var inputTokens = 0
        var outputTokens = 0

        data class ActiveTool(val id: String, val name: String, val argsJson: StringBuilder = StringBuilder())
        val activeTools = linkedMapOf<Int, ActiveTool>()
        val finishedTools = mutableListOf<ParsedToolCall>()

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val trimmed = line!!.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val evt = runCatching { JSONObject(data) }.getOrNull() ?: continue
            when (evt.optString("type")) {
                "message_start" -> {
                    val usage = evt.optJSONObject("message")?.optJSONObject("usage")
                    if (usage != null) inputTokens = usage.optInt("input_tokens", inputTokens)
                }
                "content_block_start" -> {
                    val index = evt.optInt("index", -1)
                    val block = evt.optJSONObject("content_block") ?: continue
                    if (block.optString("type") == "tool_use" && index >= 0) {
                        val name = block.optString("name").trim()
                        if (name.isNotEmpty()) {
                            val id = block.optString("id").ifBlank { "toolu_${UUID.randomUUID().toString().take(10)}" }
                            val initialInput = block.optJSONObject("input")
                            val holder = ActiveTool(id, name)
                            if (initialInput != null && initialInput.length() > 0) {
                                holder.argsJson.append(initialInput.toString())
                            }
                            activeTools[index] = holder
                        }
                    }
                }
                "content_block_delta" -> {
                    val index = evt.optInt("index", -1)
                    val delta = evt.optJSONObject("delta") ?: continue
                    when (delta.optString("type")) {
                        "text_delta" -> {
                            val chunk = delta.optString("text")
                            if (chunk.isNotEmpty()) {
                                textBuf.append(chunk)
                                onTextDelta(chunk)
                            }
                        }
                        "thinking_delta" -> {
                            val chunk = delta.optString("thinking")
                            if (chunk.isNotEmpty()) {
                                reasonBuf.append(chunk)
                                onReasoningDelta(chunk)
                            }
                        }
                        "signature_delta" -> {
                            val sig = delta.optString("signature")
                            if (sig.isNotEmpty()) sigBuf.append(sig)
                        }
                        "input_json_delta" -> {
                            val partial = delta.optString("partial_json")
                            activeTools[index]?.argsJson?.append(partial)
                        }
                    }
                }
                "content_block_stop" -> {
                    val index = evt.optInt("index", -1)
                    val holder = activeTools.remove(index)
                    if (holder != null) {
                        val rawArgs = holder.argsJson.toString().trim().ifEmpty { "{}" }
                        val parsedArgs = runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
                        finishedTools += ParsedToolCall(holder.id, holder.name, parsedArgs)
                    }
                }
                "message_delta" -> {
                    val usage = evt.optJSONObject("usage")
                    if (usage != null) outputTokens = usage.optInt("output_tokens", outputTokens)
                }
                "error" -> {
                    val errMsg = evt.optJSONObject("error")?.optString("message").orEmpty().ifBlank { data.take(200) }
                    throw IOException("Anthropic stream error: $errMsg")
                }
            }
        }
        activeTools.values.forEach { holder ->
            val rawArgs = holder.argsJson.toString().trim().ifEmpty { "{}" }
            finishedTools += ParsedToolCall(holder.id, holder.name, runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject()))
        }
        return AgentBrainTurnResult(
            text = textBuf.toString().trim(),
            toolCalls = finishedTools,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoning = reasonBuf.toString().trim(),
            thinkingSignature = sigBuf.toString()
        )
    }

    internal fun parseOpenAiSse(
        reader: BufferedReader,
        onTextDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {}
    ): AgentBrainTurnResult {
        val textBuf = StringBuilder()
        val reasonBuf = StringBuilder()
        var inputTokens = 0
        var outputTokens = 0

        data class AccTool(var id: String = "", var name: String = "", val args: StringBuilder = StringBuilder())
        val toolsByIndex = linkedMapOf<Int, AccTool>()

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val trimmed = line!!.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val evt = runCatching { JSONObject(data) }.getOrNull() ?: continue
            evt.optJSONObject("error")?.let { err ->
                throw IOException("OpenAI stream error: ${err.optString("message", data.take(200))}")
            }
            evt.optJSONObject("usage")?.let { usage ->
                inputTokens = usage.optInt("prompt_tokens", inputTokens)
                outputTokens = usage.optInt("completion_tokens", outputTokens)
            }
            val choice = evt.optJSONArray("choices")?.optJSONObject(0) ?: continue
            val delta = choice.optJSONObject("delta") ?: continue

            val reasonChunk = when {
                !delta.isNull("reasoning_content") -> delta.optString("reasoning_content")
                !delta.isNull("reasoning") -> delta.optString("reasoning")
                else -> ""
            }
            if (reasonChunk.isNotEmpty()) {
                reasonBuf.append(reasonChunk)
                onReasoningDelta(reasonChunk)
            }
            val contentChunk = if (delta.isNull("content")) "" else delta.optString("content")
            if (contentChunk.isNotEmpty()) {
                textBuf.append(contentChunk)
                onTextDelta(contentChunk)
            }
            val tcArr = delta.optJSONArray("tool_calls")
            if (tcArr != null) {
                for (i in 0 until tcArr.length()) {
                    val tc = tcArr.optJSONObject(i) ?: continue
                    val idx = tc.optInt("index", i)
                    val acc = toolsByIndex.getOrPut(idx) { AccTool() }
                    val id = tc.optString("id")
                    if (id.isNotBlank()) acc.id = id
                    val fn = tc.optJSONObject("function")
                    if (fn != null) {
                        val name = fn.optString("name")
                        if (name.isNotBlank()) acc.name += name
                        val argPiece = fn.optString("arguments")
                        if (argPiece.isNotEmpty()) acc.args.append(argPiece)
                    }
                }
            }
        }
        val calls = toolsByIndex.entries.sortedBy { it.key }.mapNotNull { (_, acc) ->
            val name = acc.name.trim()
            if (name.isEmpty()) return@mapNotNull null
            val rawArgs = acc.args.toString().trim().ifEmpty { "{}" }
            ParsedToolCall(
                id = acc.id.ifBlank { "call_${UUID.randomUUID().toString().take(10)}" },
                name = name,
                arguments = runCatching { JSONObject(rawArgs) }.getOrDefault(JSONObject())
            )
        }
        return AgentBrainTurnResult(
            text = textBuf.toString().trim(),
            toolCalls = calls,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoning = reasonBuf.toString().trim()
        )
    }

    internal fun parseGeminiSse(
        reader: BufferedReader,
        onTextDelta: (String) -> Unit = {},
        onReasoningDelta: (String) -> Unit = {}
    ): AgentBrainTurnResult {
        val textBuf = StringBuilder()
        val reasonBuf = StringBuilder()
        var thoughtSig = ""
        val calls = mutableListOf<ParsedToolCall>()
        var inputTokens = 0
        var outputTokens = 0

        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val trimmed = line!!.trim()
            if (!trimmed.startsWith("data:")) continue
            val data = trimmed.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val evt = runCatching { JSONObject(data) }.getOrNull() ?: continue
            evt.optJSONObject("usageMetadata")?.let { usage ->
                inputTokens = usage.optInt("promptTokenCount", inputTokens)
                outputTokens = usage.optInt("candidatesTokenCount", outputTokens)
            }
            val parts = evt.optJSONArray("candidates")
                ?.optJSONObject(0)
                ?.optJSONObject("content")
                ?.optJSONArray("parts")
                ?: continue
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                val sig = p.optString("thoughtSignature")
                if (sig.isNotBlank()) thoughtSig = sig
                val isThought = p.optBoolean("thought", false)
                val txt = p.optString("text")
                if (txt.isNotEmpty()) {
                    if (isThought) {
                        reasonBuf.append(txt)
                        onReasoningDelta(txt)
                    } else {
                        textBuf.append(txt)
                        onTextDelta(txt)
                    }
                }
                p.optJSONObject("functionCall")?.let { fc ->
                    val name = fc.optString("name").trim()
                    if (name.isNotEmpty()) {
                        calls += ParsedToolCall(
                            id = fc.optString("id").ifBlank { "gem_${UUID.randomUUID().toString().take(10)}" },
                            name = name,
                            arguments = fc.optJSONObject("args") ?: JSONObject()
                        )
                    }
                }
            }
        }
        return AgentBrainTurnResult(
            text = textBuf.toString().trim(),
            toolCalls = calls,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            reasoning = reasonBuf.toString().trim(),
            thinkingSignature = thoughtSig
        )
    }

    private suspend fun callAnthropic(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
        stream: Boolean
    ): AgentBrainTurnResult {
        val payload = buildAnthropicPayload(profile, systemPrompt, history, tools, maxTokens, temperature, reasoningEffort, stream)
        val url = "${profile.baseUrl.trimEnd('/')}/messages"
        val headers = mapOf(
            "x-api-key" to apiKey,
            "anthropic-version" to "2023-06-01"
        )
        return postHttpsStreamOrJson(
            url = url,
            headers = headers,
            body = payload,
            expectStream = stream,
            parseSse = { reader -> parseAnthropicSse(reader, onTextDelta, onReasoningDelta) },
            parseJson = { resp -> parseAnthropicJson(resp, onTextDelta, onReasoningDelta) }
        )
    }

    private fun parseAnthropicJson(
        resp: JSONObject,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit
    ): AgentBrainTurnResult {
        val contentArr = resp.optJSONArray("content") ?: JSONArray()
        val texts = mutableListOf<String>()
        val thoughts = mutableListOf<String>()
        var sig = ""
        val calls = mutableListOf<ParsedToolCall>()
        for (i in 0 until contentArr.length()) {
            val block = contentArr.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "thinking" -> {
                    val t = block.optString("thinking")
                    if (t.isNotBlank()) {
                        thoughts += t
                        onReasoningDelta(t)
                    }
                    val s = block.optString("signature")
                    if (s.isNotBlank()) sig = s
                }
                "text" -> {
                    val t = block.optString("text")
                    if (t.isNotBlank()) {
                        texts += t
                        onTextDelta(t)
                    }
                }
                "tool_use" -> {
                    val name = block.optString("name").trim()
                    if (name.isNotEmpty()) {
                        calls += ParsedToolCall(
                            id = block.optString("id").ifBlank { "toolu_${UUID.randomUUID().toString().take(10)}" },
                            name = name,
                            arguments = block.optJSONObject("input") ?: JSONObject()
                        )
                    }
                }
            }
        }
        val usage = resp.optJSONObject("usage")
        return AgentBrainTurnResult(
            text = texts.joinToString("\n").trim(),
            toolCalls = calls,
            inputTokens = usage?.optInt("input_tokens", 0) ?: 0,
            outputTokens = usage?.optInt("output_tokens", 0) ?: 0,
            reasoning = thoughts.joinToString("\n").trim(),
            thinkingSignature = sig
        )
    }

    private suspend fun callOpenAi(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
        stream: Boolean
    ): AgentBrainTurnResult {
        val payload = buildOpenAiPayload(profile, systemPrompt, history, tools, maxTokens, temperature, reasoningEffort, stream)
        val url = "${profile.baseUrl.trimEnd('/')}/chat/completions"
        return postHttpsStreamOrJson(
            url = url,
            headers = mapOf("Authorization" to "Bearer $apiKey"),
            body = payload,
            expectStream = stream,
            parseSse = { reader -> parseOpenAiSse(reader, onTextDelta, onReasoningDelta) },
            parseJson = { resp -> parseOpenAiJson(resp, onTextDelta, onReasoningDelta) }
        )
    }

    private fun parseOpenAiJson(
        resp: JSONObject,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit
    ): AgentBrainTurnResult {
        val choice = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw IOException("外部 OpenAI API 返回格式异常")
        val reasoning = when {
            !choice.isNull("reasoning_content") -> choice.optString("reasoning_content").trim()
            !choice.isNull("reasoning") -> choice.optString("reasoning").trim()
            else -> ""
        }
        if (reasoning.isNotEmpty()) onReasoningDelta(reasoning)
        val text = if (choice.isNull("content")) "" else choice.optString("content").trim()
        if (text.isNotEmpty()) onTextDelta(text)
        val calls = mutableListOf<ParsedToolCall>()
        val tcArr = choice.optJSONArray("tool_calls")
        if (tcArr != null) {
            for (i in 0 until tcArr.length()) {
                val tc = tcArr.optJSONObject(i) ?: continue
                val fn = tc.optJSONObject("function") ?: continue
                val name = fn.optString("name").trim()
                if (name.isNotEmpty()) {
                    val args = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                    calls += ParsedToolCall(
                        id = tc.optString("id").ifBlank { "call_${UUID.randomUUID().toString().take(10)}" },
                        name = name,
                        arguments = args
                    )
                }
            }
        }
        val usage = resp.optJSONObject("usage")
        return AgentBrainTurnResult(
            text = text,
            toolCalls = calls,
            inputTokens = usage?.optInt("prompt_tokens", 0) ?: 0,
            outputTokens = usage?.optInt("completion_tokens", 0) ?: 0,
            reasoning = reasoning
        )
    }

    private suspend fun callGemini(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit,
        stream: Boolean
    ): AgentBrainTurnResult {
        val payload = buildGeminiPayload(systemPrompt, history, tools, maxTokens, temperature, reasoningEffort)
        val url = if (stream) {
            "${profile.baseUrl.trimEnd('/')}/models/${profile.modelName}:streamGenerateContent?alt=sse"
        } else {
            "${profile.baseUrl.trimEnd('/')}/models/${profile.modelName}:generateContent"
        }
        return postHttpsStreamOrJson(
            url = url,
            headers = mapOf("x-goog-api-key" to apiKey),
            body = payload,
            expectStream = stream,
            parseSse = { reader -> parseGeminiSse(reader, onTextDelta, onReasoningDelta) },
            parseJson = { resp -> parseGeminiJson(resp, onTextDelta, onReasoningDelta) }
        )
    }

    private fun parseGeminiJson(
        resp: JSONObject,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit
    ): AgentBrainTurnResult {
        val parts = resp.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: JSONArray()
        val texts = mutableListOf<String>()
        val thoughts = mutableListOf<String>()
        var sig = ""
        val calls = mutableListOf<ParsedToolCall>()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            val s = p.optString("thoughtSignature")
            if (s.isNotBlank()) sig = s
            val txt = p.optString("text")
            if (txt.isNotBlank()) {
                if (p.optBoolean("thought", false)) {
                    thoughts += txt
                    onReasoningDelta(txt)
                } else {
                    texts += txt
                    onTextDelta(txt)
                }
            }
            p.optJSONObject("functionCall")?.let { fc ->
                val name = fc.optString("name").trim()
                if (name.isNotEmpty()) {
                    calls += ParsedToolCall(
                        id = fc.optString("id").ifBlank { "gem_${UUID.randomUUID().toString().take(10)}" },
                        name = name,
                        arguments = fc.optJSONObject("args") ?: JSONObject()
                    )
                }
            }
        }
        val usage = resp.optJSONObject("usageMetadata")
        return AgentBrainTurnResult(
            text = texts.joinToString("\n").trim(),
            toolCalls = calls,
            inputTokens = usage?.optInt("promptTokenCount", 0) ?: 0,
            outputTokens = usage?.optInt("candidatesTokenCount", 0) ?: 0,
            reasoning = thoughts.joinToString("\n").trim(),
            thinkingSignature = sig
        )
    }

    private suspend fun postHttpsStreamOrJson(
        url: String,
        headers: Map<String, String>,
        body: JSONObject,
        expectStream: Boolean,
        parseSse: (BufferedReader) -> AgentBrainTurnResult,
        parseJson: (JSONObject) -> AgentBrainTurnResult
    ): AgentBrainTurnResult {
        require(url.startsWith("https://", ignoreCase = true)) { "Refusing non-HTTPS external API request" }
        val conn = (URL(url).openConnection() as? HttpsURLConnection)
            ?: throw IOException("仅支持 HTTPS 连接")
        conn.requestMethod = "POST"
        conn.connectTimeout = 20_000
        conn.readTimeout = 180_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", if (expectStream) "text/event-stream, application/json" else "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }

        val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            runCatching { conn.disconnect() }
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            if (code !in 200..299) {
                val errText = conn.errorStream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
                throw IOException("外部 API 请求失败 (HTTP $code): ${errText.take(280)}")
            }
            val contentType = conn.contentType.orEmpty().lowercase(Locale.US)
            if (expectStream && contentType.contains("text/event-stream")) {
                BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use(parseSse)
            } else {
                val text = conn.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                parseJson(JSONObject(text))
            }
        } finally {
            cancelHandle?.dispose()
            conn.disconnect()
        }
    }

    private fun encodeImageBase64(path: String?): Pair<String, String>? {
        val file = path?.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile && it.length() <= 12L * 1024 * 1024 }
            ?: return null
        val mime = when (file.extension.lowercase(Locale.US)) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            else -> "image/jpeg"
        }
        return runCatching {
            mime to Base64.getEncoder().encodeToString(file.readBytes())
        }.getOrNull()
    }
}
