package com.tiggy.bako.agent

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale

data class RemoteCodingBridgeConfig(
    val enabled: Boolean = false,
    val name: String = "Workstation Coding Agent",
    val endpointUrl: String = "",
    val protocol: String = "jsonrpc", // "jsonrpc" (dsh / codex app-server / pi RPC) or "mcp"
    val defaultCwd: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("name", name)
        put("endpointUrl", endpointUrl)
        put("protocol", protocol)
        put("defaultCwd", defaultCwd)
    }
    companion object {
        fun fromJson(raw: String?): RemoteCodingBridgeConfig {
            if (raw.isNullOrBlank()) return RemoteCodingBridgeConfig()
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return RemoteCodingBridgeConfig()
            return RemoteCodingBridgeConfig(
                enabled = o.optBoolean("enabled", false),
                name = o.optString("name", "Workstation Coding Agent").ifBlank { "Workstation Coding Agent" },
                endpointUrl = o.optString("endpointUrl", "").trim(),
                protocol = o.optString("protocol", "jsonrpc").ifBlank { "jsonrpc" },
                defaultCwd = o.optString("defaultCwd", "").trim()
            )
        }
    }
}

/**
 * L3 Productivity Coding Agent Bridge:
 * Connects Bako on Android to a user's workstation coding agent (`dsh`, `codex app-server`, `pi` RPC,
 * or Streamable HTTP MCP coding server) over HTTPS, LAN, or Tailscale (`100.64.0.0/10`) with
 * Android Keystore-encrypted auth tokens and mandatory per-call user approval.
 */
object RemoteCodingBridge {
    private const val PREFS_NAME = "omni_remote_coding_bridge"
    private const val KEY_CONFIG = "bridge_config_json"
    private const val SECRET_KEY = "remote_coding_bridge_token"
    internal const val MAX_RESPONSE_CHARS = 16_000

    fun loadConfig(context: Context): RemoteCodingBridgeConfig {
        val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_CONFIG, null)
        return RemoteCodingBridgeConfig.fromJson(raw)
    }

    fun saveConfig(context: Context, config: RemoteCodingBridgeConfig, bearerToken: String? = null) {
        if (config.endpointUrl.isNotBlank()) {
            validateEndpointUrl(config.endpointUrl)
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_CONFIG, config.toJson().toString())
            .apply()
        if (bearerToken != null) {
            if (bearerToken.isBlank()) EncryptedSecretStore.deleteSecret(context, SECRET_KEY)
            else EncryptedSecretStore.putSecret(context, SECRET_KEY, bearerToken.trim())
        }
    }

    fun hasToken(context: Context): Boolean = EncryptedSecretStore.hasSecret(context, SECRET_KEY)

    /**
     * Enforces HTTPS for public hosts while allowing plaintext HTTP strictly for loopback,
     * RFC1918 LAN, `.local`, and Tailscale CGNAT (`100.64.0.0/10`) developer workstations.
     */
    fun validateEndpointUrl(raw: String): String {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty() && trimmed.length <= 256) { "远程编码服务地址不能为空" }
        val uri = URI(trimmed)
        val scheme = uri.scheme?.lowercase(Locale.ROOT).orEmpty()
        val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
        require(host.isNotEmpty()) { "远程编码服务地址缺少有效主机名" }
        if (scheme == "https") return trimmed
        require(scheme == "http" && isPrivateDevHost(host)) {
            "公网远程编码服务必须使用 HTTPS；仅本机、局域网或 Tailscale（100.64.0.0/10）允许 HTTP"
        }
        return trimmed
    }

    internal fun isPrivateDevHost(host: String): Boolean {
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host.endsWith(".local") || host.endsWith(".ts.net")) return true
        val parts = host.split('.')
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            val a = parts[0].toInt(); val b = parts[1].toInt()
            if (a == 10) return true
            if (a == 192 && b == 168) return true
            if (a == 172 && b in 16..31) return true
            if (a == 100 && b in 64..127) return true // Tailscale CGNAT
        }
        return false
    }

    internal fun configureTaskConnection(conn: HttpURLConnection, bearerToken: String): HttpURLConnection = conn.apply {
        requestMethod = "POST"
        connectTimeout = 10_000
        readTimeout = 120_000
        doOutput = true
        // The approved endpoint is the only recipient of the task payload and credentials.
        instanceFollowRedirects = false
        setRequestProperty("Content-Type", "application/json; charset=utf-8")
        setRequestProperty("Accept", "application/json")
        if (bearerToken.isNotBlank()) setRequestProperty("Authorization", "Bearer $bearerToken")
    }

    /** Stop reading at the advertised response cap rather than allocating an unbounded body. */
    internal fun readBoundedResponse(reader: Reader): String {
        val body = StringBuilder(MAX_RESPONSE_CHARS)
        val chunk = CharArray(4096)
        while (body.length < MAX_RESPONSE_CHARS) {
            val count = reader.read(chunk, 0, minOf(chunk.size, MAX_RESPONSE_CHARS - body.length))
            if (count <= 0) break
            body.append(chunk, 0, count)
        }
        return body.toString()
    }

    internal fun readTaskResponse(conn: HttpURLConnection): String {
        val code = conn.responseCode
        if (code in 300..399) error("远程编码工作站返回 HTTP $code：拒绝重定向，请检查已配置的工作站地址")
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.let { BufferedReader(InputStreamReader(it, Charsets.UTF_8)).use(::readBoundedResponse) }.orEmpty()
        if (code !in 200..299) error("远程编码工作站返回 HTTP $code：${body.take(400)}")
        return body
    }

    suspend fun invokeRemoteTask(
        context: Context,
        instruction: String,
        cwdOverride: String = ""
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig(context)
            require(cfg.enabled && cfg.endpointUrl.isNotBlank()) {
                "尚未配置远程编码工作站（dsh / codex / pi）。请前往「设置 → Agent」填写工作站地址与 Token。"
            }
            val urlStr = validateEndpointUrl(cfg.endpointUrl)
            val token = EncryptedSecretStore.getSecret(context, SECRET_KEY).orEmpty()
            val cwd = cwdOverride.trim().ifEmpty { cfg.defaultCwd }
            val payload = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", System.currentTimeMillis())
                if (cfg.protocol.equals("mcp", ignoreCase = true)) {
                    put("method", "tools/call")
                    put("params", JSONObject().put("name", "run_coding_task").put("arguments", JSONObject().apply {
                        put("prompt", instruction)
                        if (cwd.isNotEmpty()) put("cwd", cwd)
                    }))
                } else {
                    put("method", "task/execute")
                    put("params", JSONObject().apply {
                        put("prompt", instruction)
                        if (cwd.isNotEmpty()) put("cwd", cwd)
                    })
                }
            }
            val conn = configureTaskConnection(URL(urlStr).openConnection() as HttpURLConnection, token)
            try {
                conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val body = readTaskResponse(conn)
                val parsed = runCatching { JSONObject(body) }.getOrNull()
                val errObj = parsed?.optJSONObject("error")
                if (errObj != null) error("远程编码工作站报错：${errObj.optString("message", errObj.toString())}")
                val res = parsed?.opt("result")
                when (res) {
                    is JSONObject -> res.optString("output").ifBlank { res.optString("text").ifBlank { res.toString(2) } }
                    is String -> res
                    else -> body
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
