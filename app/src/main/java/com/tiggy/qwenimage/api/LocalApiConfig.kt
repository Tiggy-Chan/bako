package com.tiggy.qwenimage.api

import android.content.Context
import com.tiggy.qwenimage.engine.ReasoningEffort
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom

data class LocalApiConfig(
    val port: Int = DEFAULT_PORT,
    val allowLan: Boolean = false,
    val requireAuth: Boolean = false,
    val apiToken: String = "",
    val keepModelLoaded: Boolean = true,
    val defaultChatModelId: String = "",
    val defaultReasoningEffort: ReasoningEffort = ReasoningEffort.Off,
    val maxContextTokens: Int = 4096,
    val defaultMaxTokens: Int = 8192
) {
    val bindHost: String get() = if (allowLan) "0.0.0.0" else "127.0.0.1"

    companion object {
        const val DEFAULT_PORT = 11435
        const val MIN_PORT = 1024
        const val MAX_PORT = 65535
    }
}

data class LocalApiRequestLog(
    val id: String,
    val timestampMs: Long,
    val method: String,
    val path: String,
    val statusCode: Int,
    val durationMs: Long,
    val modelOrDetail: String = ""
)

object LocalApiPreferences {
    private const val PREFS_NAME = "omni_local_api"
    private const val KEY_PORT = "port"
    private const val KEY_ALLOW_LAN = "allow_lan"
    private const val KEY_REQUIRE_AUTH = "require_auth"
    private const val KEY_TOKEN = "api_token"
    private const val KEY_KEEP_LOADED = "keep_loaded"
    private const val KEY_DEFAULT_MODEL = "default_chat_model"
    private const val KEY_DEFAULT_EFFORT = "default_reasoning_effort"
    private const val KEY_MAX_CONTEXT = "max_context"
    private const val KEY_DEFAULT_MAX_TOKENS = "default_max_tokens"

    fun load(context: Context): LocalApiConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var token = prefs.getString(KEY_TOKEN, null).orEmpty().trim()
        if (token.isEmpty()) {
            token = generateToken()
            prefs.edit().putString(KEY_TOKEN, token).apply()
        }
        return LocalApiConfig(
            port = prefs.getInt(KEY_PORT, LocalApiConfig.DEFAULT_PORT)
                .coerceIn(LocalApiConfig.MIN_PORT, LocalApiConfig.MAX_PORT),
            allowLan = prefs.getBoolean(KEY_ALLOW_LAN, false),
            requireAuth = prefs.getBoolean(KEY_REQUIRE_AUTH, false),
            apiToken = token,
            keepModelLoaded = prefs.getBoolean(KEY_KEEP_LOADED, true),
            defaultChatModelId = prefs.getString(KEY_DEFAULT_MODEL, "").orEmpty(),
            defaultReasoningEffort = ReasoningEffort.fromRaw(
                prefs.getString(KEY_DEFAULT_EFFORT, null),
                fallback = ReasoningEffort.Off
            ),
            maxContextTokens = prefs.getInt(KEY_MAX_CONTEXT, 4096).coerceIn(1024, 1_048_576),
            defaultMaxTokens = prefs.getInt(KEY_DEFAULT_MAX_TOKENS, 8192).coerceIn(128, 65_536)
        )
    }

    fun save(context: Context, config: LocalApiConfig) {
        val cleanToken = config.apiToken.trim().ifEmpty { generateToken() }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_PORT, config.port.coerceIn(LocalApiConfig.MIN_PORT, LocalApiConfig.MAX_PORT))
            .putBoolean(KEY_ALLOW_LAN, config.allowLan)
            .putBoolean(KEY_REQUIRE_AUTH, config.requireAuth)
            .putString(KEY_TOKEN, cleanToken)
            .putBoolean(KEY_KEEP_LOADED, config.keepModelLoaded)
            .putString(KEY_DEFAULT_MODEL, config.defaultChatModelId)
            .putString(KEY_DEFAULT_EFFORT, config.defaultReasoningEffort.apiValue)
            .putInt(KEY_MAX_CONTEXT, config.maxContextTokens.coerceIn(1024, 1_048_576))
            .putInt(KEY_DEFAULT_MAX_TOKENS, config.defaultMaxTokens.coerceIn(128, 65_536))
            .apply()
    }

    fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "omni-$hex"
    }

    /** Returns non-loopback local IPv4 addresses (Wi-Fi / hotspot) for LAN connection display. */
    fun detectLanIpv4Addresses(): List<String> = runCatching {
        val out = mutableListOf<String>()
        val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        while (ifaces.hasMoreElements()) {
            val iface = ifaces.nextElement()
            if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
            val addrs = iface.inetAddresses
            while (addrs.hasMoreElements()) {
                val addr = addrs.nextElement()
                if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                    val host = addr.hostAddress
                    if (!host.isNullOrBlank()) out += host
                }
            }
        }
        out.distinct()
    }.getOrDefault(emptyList())
}
