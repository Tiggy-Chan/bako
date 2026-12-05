package com.tiggy.qwenimage.agent

import android.content.Context
import com.tiggy.qwenimage.api.ParsedToolCall
import com.tiggy.qwenimage.api.ParsedToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.UUID
import javax.net.ssl.HttpsURLConnection

enum class ExternalApiProtocol(val wire: String, val displayName: String) {
    Anthropic("anthropic", "Anthropic (Claude)"),
    OpenAiCompatible("openai", "OpenAI Compatible"),
    Gemini("gemini", "Google Gemini");

    companion object {
        fun fromWire(raw: String?): ExternalApiProtocol =
            entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: OpenAiCompatible
    }
}

data class ExternalLlmProfile(
    val id: String = "ext_" + UUID.randomUUID().toString().replace("-", "").take(10),
    val name: String,
    val protocol: ExternalApiProtocol,
    val baseUrl: String,
    val modelName: String,
    val enabled: Boolean = true
) {
    fun validate() {
        require(name.trim().isNotEmpty()) { "请输入服务名称" }
        require(modelName.trim().isNotEmpty()) { "请输入模型 ID" }
        val url = baseUrl.trim()
        require(url.startsWith("https://", ignoreCase = true) && url.length > 10) {
            "出于隐私与密钥安全要求，外部大模型 API 仅允许使用 HTTPS 地址"
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("protocol", protocol.wire)
        put("baseUrl", baseUrl)
        put("modelName", modelName)
        put("enabled", enabled)
    }

    companion object {
        val Templates: List<ExternalLlmProfile> = listOf(
            ExternalLlmProfile(
                id = "tpl_claude",
                name = "Anthropic Claude",
                protocol = ExternalApiProtocol.Anthropic,
                baseUrl = "https://api.anthropic.com/v1",
                modelName = "claude-sonnet-4-5"
            ),
            ExternalLlmProfile(
                id = "tpl_openai",
                name = "OpenAI",
                protocol = ExternalApiProtocol.OpenAiCompatible,
                baseUrl = "https://api.openai.com/v1",
                modelName = "gpt-4.1"
            ),
            ExternalLlmProfile(
                id = "tpl_gemini",
                name = "Google Gemini",
                protocol = ExternalApiProtocol.Gemini,
                baseUrl = "https://generativelanguage.googleapis.com/v1beta",
                modelName = "gemini-2.5-pro"
            ),
            ExternalLlmProfile(
                id = "tpl_deepseek",
                name = "DeepSeek",
                protocol = ExternalApiProtocol.OpenAiCompatible,
                baseUrl = "https://api.deepseek.com/v1",
                modelName = "deepseek-chat"
            )
        )

        fun fromJson(json: JSONObject): ExternalLlmProfile? {
            val id = json.optString("id").trim()
            val name = json.optString("name").trim()
            val baseUrl = json.optString("baseUrl").trim()
            val modelName = json.optString("modelName").trim()
            if (id.isEmpty() || name.isEmpty() || !baseUrl.startsWith("https://", ignoreCase = true) || modelName.isEmpty()) {
                return null
            }
            return ExternalLlmProfile(
                id = id,
                name = name.take(48),
                protocol = ExternalApiProtocol.fromWire(json.optString("protocol")),
                baseUrl = baseUrl.trimEnd('/'),
                modelName = modelName.take(120),
                enabled = json.optBoolean("enabled", true)
            )
        }

        fun parseList(raw: String?): List<ExternalLlmProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(::fromJson) }
        }

        fun serializeList(list: List<ExternalLlmProfile>): String =
            JSONArray().apply { list.forEach { put(it.toJson()) } }.toString()
    }
}

object ExternalProviderRepository {
    private const val PREFS_NAME = "omni_external_providers"
    private const val KEY_PROFILES = "profiles_json"
    private const val KEY_ACTIVE_ID = "active_provider_id"
    private const val KEY_AGENT_ENABLED = "agent_mode_enabled"

    fun listProfiles(context: Context): List<ExternalLlmProfile> {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PROFILES, null)
        return ExternalLlmProfile.parseList(raw)
    }

    fun saveProfile(context: Context, profile: ExternalLlmProfile, apiKey: String?) {
        profile.validate()
        val existing = listProfiles(context).filterNot { it.id == profile.id }
        val next = listOf(profile.copy(baseUrl = profile.baseUrl.trim().trimEnd('/'))) + existing
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_PROFILES, ExternalLlmProfile.serializeList(next))
            .apply()
        if (apiKey != null) {
            EncryptedSecretStore.putSecret(context, profile.id, apiKey)
        }
    }

    fun deleteProfile(context: Context, id: String) {
        val next = listProfiles(context).filterNot { it.id == id }
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val editor = prefs.edit().putString(KEY_PROFILES, ExternalLlmProfile.serializeList(next))
        if (prefs.getString(KEY_ACTIVE_ID, null) == id) editor.remove(KEY_ACTIVE_ID)
        editor.apply()
        EncryptedSecretStore.deleteSecret(context, id)
    }

    fun activeProviderId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_ID, null)
            ?.takeIf { id -> listProfiles(context).any { it.id == id && it.enabled } }

    fun setActiveProviderId(context: Context, id: String?) {
        val editor = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        if (id.isNullOrBlank()) editor.remove(KEY_ACTIVE_ID) else editor.putString(KEY_ACTIVE_ID, id)
        editor.apply()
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
    val toolName: String = ""
)

data class AgentBrainTurnResult(
    val text: String,
    val toolCalls: List<ParsedToolCall>,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0
)

/**
 * Strictly HTTPS-only client supporting Anthropic, OpenAI-compatible, and Google Gemini tool-calling
 * APIs so users can optionally plug frontier cloud LLMs into Omni Pocket's local multimodal Agent Harness.
 */
object ExternalLlmClient {
    suspend fun completeTurn(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int = 2048,
        temperature: Float = 0.5f
    ): AgentBrainTurnResult = withContext(Dispatchers.IO) {
        profile.validate()
        require(apiKey.isNotBlank()) { "请先为 ${profile.name} 配置加密 API Key" }
        when (profile.protocol) {
            ExternalApiProtocol.Anthropic -> callAnthropic(profile, apiKey, systemPrompt, history, tools, maxTokens, temperature)
            ExternalApiProtocol.OpenAiCompatible -> callOpenAi(profile, apiKey, systemPrompt, history, tools, maxTokens, temperature)
            ExternalApiProtocol.Gemini -> callGemini(profile, apiKey, systemPrompt, history, tools, maxTokens, temperature)
        }
    }

    private fun callAnthropic(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float
    ): AgentBrainTurnResult {
        val messagesArr = JSONArray()
        history.forEach { m ->
            when (m.role) {
                "assistant" -> {
                    val content = JSONArray()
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
                }
                "tool" -> {
                    val content = JSONArray().put(
                        JSONObject()
                            .put("type", "tool_result")
                            .put("tool_use_id", m.toolCallId)
                            .put("content", m.text)
                    )
                    messagesArr.put(JSONObject().put("role", "user").put("content", content))
                }
                else -> {
                    messagesArr.put(JSONObject().put("role", "user").put("content", m.text))
                }
            }
        }
        val payload = JSONObject()
            .put("model", profile.modelName)
            .put("max_tokens", maxTokens.coerceIn(128, 8192))
            .put("temperature", temperature.toDouble())
            .put("system", systemPrompt)
            .put("messages", messagesArr)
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
        val url = "${profile.baseUrl.trimEnd('/')}/messages"
        val resp = postHttpsJson(
            url = url,
            headers = mapOf(
                "x-api-key" to apiKey,
                "anthropic-version" to "2023-06-01"
            ),
            body = payload
        )
        val contentArr = resp.optJSONArray("content") ?: JSONArray()
        val texts = mutableListOf<String>()
        val calls = mutableListOf<ParsedToolCall>()
        for (i in 0 until contentArr.length()) {
            val block = contentArr.optJSONObject(i) ?: continue
            when (block.optString("type")) {
                "text" -> block.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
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
            outputTokens = usage?.optInt("output_tokens", 0) ?: 0
        )
    }

    private fun callOpenAi(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float
    ): AgentBrainTurnResult {
        val messagesArr = JSONArray().put(JSONObject().put("role", "system").put("content", systemPrompt))
        history.forEach { m ->
            when (m.role) {
                "assistant" -> {
                    val obj = JSONObject().put("role", "assistant")
                    obj.put("content", if (m.text.isBlank()) JSONObject.NULL else m.text)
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
                else -> messagesArr.put(JSONObject().put("role", "user").put("content", m.text))
            }
        }
        val payload = JSONObject()
            .put("model", profile.modelName)
            .put("max_tokens", maxTokens.coerceIn(128, 8192))
            .put("temperature", temperature.toDouble())
            .put("messages", messagesArr)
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
        val url = "${profile.baseUrl.trimEnd('/')}/chat/completions"
        val resp = postHttpsJson(
            url = url,
            headers = mapOf("Authorization" to "Bearer $apiKey"),
            body = payload
        )
        val choice = resp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
            ?: throw IOException("外部 OpenAI API 返回格式异常")
        val text = if (choice.isNull("content")) "" else choice.optString("content").trim()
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
            outputTokens = usage?.optInt("completion_tokens", 0) ?: 0
        )
    }

    private fun callGemini(
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float
    ): AgentBrainTurnResult {
        val contents = JSONArray()
        history.forEach { m ->
            when (m.role) {
                "assistant" -> {
                    val parts = JSONArray()
                    if (m.text.isNotBlank()) parts.put(JSONObject().put("text", m.text))
                    m.toolCalls.forEach { tc ->
                        parts.put(
                            JSONObject().put(
                                "functionCall",
                                JSONObject().put("name", tc.name).put("args", tc.arguments)
                            )
                        )
                    }
                    if (parts.length() > 0) contents.put(JSONObject().put("role", "model").put("parts", parts))
                }
                "tool" -> {
                    val parts = JSONArray().put(
                        JSONObject().put(
                            "functionResponse",
                            JSONObject()
                                .put("name", m.toolName)
                                .put("response", JSONObject().put("result", m.text))
                        )
                    )
                    contents.put(JSONObject().put("role", "user").put("parts", parts))
                }
                else -> {
                    contents.put(
                        JSONObject()
                            .put("role", "user")
                            .put("parts", JSONArray().put(JSONObject().put("text", m.text)))
                    )
                }
            }
        }
        val payload = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt))))
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject().put("maxOutputTokens", maxTokens.coerceIn(128, 8192)).put("temperature", temperature.toDouble())
            )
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
        val url = "${profile.baseUrl.trimEnd('/')}/models/${profile.modelName}:generateContent"
        val resp = postHttpsJson(
            url = url,
            headers = mapOf("x-goog-api-key" to apiKey),
            body = payload
        )
        val parts = resp.optJSONArray("candidates")
            ?.optJSONObject(0)
            ?.optJSONObject("content")
            ?.optJSONArray("parts")
            ?: JSONArray()
        val texts = mutableListOf<String>()
        val calls = mutableListOf<ParsedToolCall>()
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            p.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
            p.optJSONObject("functionCall")?.let { fc ->
                val name = fc.optString("name").trim()
                if (name.isNotEmpty()) {
                    calls += ParsedToolCall(
                        id = "gem_${UUID.randomUUID().toString().take(10)}",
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
            outputTokens = usage?.optInt("candidatesTokenCount", 0) ?: 0
        )
    }

    private fun postHttpsJson(url: String, headers: Map<String, String>, body: JSONObject): JSONObject {
        require(url.startsWith("https://", ignoreCase = true)) { "Refusing non-HTTPS external API request" }
        val conn = (URL(url).openConnection() as? HttpsURLConnection)
            ?: throw IOException("仅支持 HTTPS 连接")
        conn.requestMethod = "POST"
        conn.connectTimeout = 20_000
        conn.readTimeout = 120_000
        conn.doOutput = true
        conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
        conn.setRequestProperty("Accept", "application/json")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
            if (code !in 200..299) {
                throw IOException("外部 API 请求失败 (HTTP $code): ${text.take(240)}")
            }
            JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }
}
