package com.tiggy.bako.agent

import android.content.Context
import com.tiggy.bako.api.ParsedToolSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.UUID

data class ExternalMcpServerConfig(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean = true
) {
    fun slug(): String = name.lowercase(Locale.US)
        .replace(Regex("[^a-z0-9]+"), "_")
        .trim('_')
        .ifBlank { id.take(8).lowercase(Locale.US) }
        .take(24)

    fun validate() {
        require(name.isNotBlank()) { "MCP server name cannot be empty" }
        val u = url.trim()
        val parsed = runCatching { URI(u) }.getOrNull() ?: throw IllegalArgumentException("Invalid MCP URL: $u")
        val scheme = parsed.scheme?.lowercase(Locale.US).orEmpty()
        val host = parsed.host?.lowercase(Locale.US).orEmpty()
        require(host.isNotBlank()) { "MCP URL must include a host" }
        val isLocal = host == "127.0.0.1" || host == "localhost" || host.startsWith("192.168.") ||
            host.startsWith("10.") || Regex("^172\\.(1[6-9]|2[0-9]|3[0-1])\\.").containsMatchIn(host)
        require(scheme == "https" || (scheme == "http" && isLocal)) {
            "Remote MCP servers must use https:// (plain http:// is allowed only for loopback or LAN addresses)."
        }
    }

    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("name", name)
        .put("url", url)
        .put("enabled", enabled)

    companion object {
        fun fromJson(o: JSONObject): ExternalMcpServerConfig? {
            val id = o.optString("id").trim()
            val name = o.optString("name").trim()
            val url = o.optString("url").trim()
            if (id.isEmpty() || name.isEmpty() || url.isEmpty()) return null
            return ExternalMcpServerConfig(
                id = id,
                name = name,
                url = url,
                enabled = o.optBoolean("enabled", true)
            )
        }
    }
}

object ExternalMcpRepository {
    private const val PREFS_NAME = "omni_external_mcp"
    private const val KEY_SERVERS_JSON = "servers_json"

    fun listServers(context: Context): List<ExternalMcpServerConfig> {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_SERVERS_JSON, null) ?: return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(ExternalMcpServerConfig::fromJson)?.let(::add)
            }
        }
    }

    fun saveServer(context: Context, config: ExternalMcpServerConfig, bearerToken: String?) {
        config.validate()
        val current = listServers(context).filterNot { it.id == config.id } + config
        val arr = JSONArray().apply { current.forEach { put(it.toJson()) } }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVERS_JSON, arr.toString())
            .apply()
        if (bearerToken != null) {
            if (bearerToken.isBlank()) {
                EncryptedSecretStore.deleteSecret(context, secretKey(config.id))
            } else {
                EncryptedSecretStore.putSecret(context, secretKey(config.id), bearerToken)
            }
        }
    }

    fun deleteServer(context: Context, id: String) {
        val current = listServers(context).filterNot { it.id == id }
        val arr = JSONArray().apply { current.forEach { put(it.toJson()) } }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVERS_JSON, arr.toString())
            .apply()
        EncryptedSecretStore.deleteSecret(context, secretKey(id))
    }

    fun getBearerToken(context: Context, id: String): String =
        EncryptedSecretStore.getSecret(context, secretKey(id))

    private fun secretKey(id: String): String = "mcp_token_$id"
}

data class ExternalMcpBoundTool(
    val qualifiedName: String,
    val remoteName: String,
    val server: ExternalMcpServerConfig,
    val bearerToken: String,
    val spec: ParsedToolSpec
)

/**
 * Lightweight Streamable HTTP MCP Client allowing Bako's native Agent Harness to discover and
 * invoke tools from external MCP servers (without Node.js or PRoot).
 */
object ExternalMcpClient {
    private const val CLIENT_PROTOCOL = "2025-03-26"

    suspend fun discoverTools(
        server: ExternalMcpServerConfig,
        bearerToken: String = ""
    ): List<ExternalMcpBoundTool> = withContext(Dispatchers.IO) {
        server.validate()
        val sessionId = initializeSession(server, bearerToken)
        sendInitializedNotification(server, bearerToken, sessionId)
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 2)
            .put("method", "tools/list")
        val (_, resp) = postJsonRpc(server.url, bearerToken, sessionId, req)
        val result = resp?.optJSONObject("result") ?: return@withContext emptyList()
        val toolsArr = result.optJSONArray("tools") ?: return@withContext emptyList()
        val prefix = "mcp__${server.slug()}__"
        buildList {
            for (i in 0 until toolsArr.length()) {
                val t = toolsArr.optJSONObject(i) ?: continue
                val remoteName = t.optString("name").trim()
                if (remoteName.isEmpty()) continue
                val qualified = prefix + remoteName.replace(Regex("[^A-Za-z0-9_.-]"), "_")
                val desc = "[MCP:${server.name}] " + t.optString("description").trim()
                val schema = t.optJSONObject("inputSchema")
                    ?: JSONObject().put("type", "object").put("properties", JSONObject())
                add(
                    ExternalMcpBoundTool(
                        qualifiedName = qualified,
                        remoteName = remoteName,
                        server = server,
                        bearerToken = bearerToken,
                        spec = ParsedToolSpec(qualified, desc, schema)
                    )
                )
            }
        }
    }

    suspend fun callTool(
        bound: ExternalMcpBoundTool,
        arguments: JSONObject
    ): AgentToolOutcome = withContext(Dispatchers.IO) {
        runCatching {
            bound.server.validate()
            val sessionId = initializeSession(bound.server, bound.bearerToken)
            sendInitializedNotification(bound.server, bound.bearerToken, sessionId)
            val req = JSONObject()
                .put("jsonrpc", "2.0")
                .put("id", UUID.randomUUID().toString().take(8))
                .put("method", "tools/call")
                .put(
                    "params",
                    JSONObject()
                        .put("name", bound.remoteName)
                        .put("arguments", arguments)
                )
            val (_, resp) = postJsonRpc(bound.server.url, bound.bearerToken, sessionId, req)
                ?: return@runCatching AgentToolOutcome("Empty MCP response from ${bound.server.name}", isError = true)
            if (resp == null) {
                return@runCatching AgentToolOutcome("Empty MCP response from ${bound.server.name}", isError = true)
            }
            resp.optJSONObject("error")?.let { err ->
                return@runCatching AgentToolOutcome(
                    "MCP error (${err.optInt("code")}): ${err.optString("message")}",
                    isError = true
                )
            }
            val result = resp.optJSONObject("result") ?: JSONObject()
            val isErr = result.optBoolean("isError", false)
            val contentArr = result.optJSONArray("content")
            val textParts = mutableListOf<String>()
            if (contentArr != null) {
                for (i in 0 until contentArr.length()) {
                    val item = contentArr.optJSONObject(i) ?: continue
                    val txt = item.optString("text")
                    if (txt.isNotBlank()) textParts += txt
                }
            }
            val observation = textParts.joinToString("\n").ifBlank { result.toString().take(4000) }
            AgentToolOutcome(observationText = observation.take(8000), isError = isErr)
        }.getOrElse { err ->
            AgentToolOutcome("MCP call '${bound.remoteName}' failed: ${err.message ?: err.javaClass.simpleName}", isError = true)
        }
    }

    private fun initializeSession(server: ExternalMcpServerConfig, bearerToken: String): String? {
        val req = JSONObject()
            .put("jsonrpc", "2.0")
            .put("id", 1)
            .put("method", "initialize")
            .put(
                "params",
                JSONObject()
                    .put("protocolVersion", CLIENT_PROTOCOL)
                    .put("capabilities", JSONObject())
                    .put("clientInfo", JSONObject().put("name", "bako-agent").put("version", "0.2.5"))
            )
        val (hdrs, _) = postJsonRpc(server.url, bearerToken, null, req)
        return hdrs["mcp-session-id"]
    }

    private fun sendInitializedNotification(server: ExternalMcpServerConfig, bearerToken: String, sessionId: String?) {
        val notif = JSONObject()
            .put("jsonrpc", "2.0")
            .put("method", "notifications/initialized")
        runCatching { postJsonRpc(server.url, bearerToken, sessionId, notif) }
    }

    private fun postJsonRpc(
        url: String,
        bearerToken: String,
        sessionId: String?,
        body: JSONObject
    ): Pair<Map<String, String>, JSONObject?> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 45_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json, text/event-stream")
            if (bearerToken.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
            if (!sessionId.isNullOrBlank()) setRequestProperty("Mcp-Session-Id", sessionId)
        }
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
            val code = conn.responseCode
            val respHeaders = mutableMapOf<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v != null && v.isNotEmpty()) respHeaders[k.lowercase(Locale.US)] = v.first()
            }
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val raw = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty().trim()
            if (code !in 200..299) {
                throw IOException("MCP HTTP $code: ${raw.take(240)}")
            }
            if (raw.isEmpty() || code == 202 || code == 204) {
                return respHeaders to null
            }
            // Handle either direct application/json or text/event-stream response framing
            val jsonText = if (raw.startsWith("event:") || raw.startsWith("data:")) {
                raw.lines()
                    .filter { it.startsWith("data:") }
                    .map { it.removePrefix("data:").trim() }
                    .lastOrNull { it.startsWith("{") }
                    .orEmpty()
            } else raw
            val parsed = if (jsonText.isBlank()) null else JSONObject(jsonText)
            respHeaders to parsed
        } finally {
            conn.disconnect()
        }
    }
}
