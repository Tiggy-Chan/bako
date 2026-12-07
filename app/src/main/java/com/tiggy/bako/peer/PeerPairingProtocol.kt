package com.tiggy.bako.peer

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PeerHostMetadata(
    val serverId: String = "bako-local",
    val deviceName: String = "Bako",
    val soc: String = "",
    val appVersion: String = "0.2.5"
)

data class PeerDeviceInfo(
    val serverId: String,
    val deviceName: String,
    val soc: String,
    val appVersion: String,
    val port: Int,
    val readyModelsCount: Int,
    val modalities: List<String>,
    val authRequired: Boolean,
    val pairingEnabled: Boolean = true,
    val apiVersion: Int = 1
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("server_id", serverId)
        put("device_name", deviceName)
        put("soc", soc)
        put("app_version", appVersion)
        put("port", port)
        put("ready_models", readyModelsCount)
        put("modalities", JSONArray().apply { modalities.forEach { put(it) } })
        put("auth_required", authRequired)
        put("pairing_enabled", pairingEnabled)
        put("api_version", apiVersion)
    }

    companion object {
        fun fromJson(json: JSONObject): PeerDeviceInfo {
            val mods = mutableListOf<String>()
            val arr = json.optJSONArray("modalities")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val m = arr.optString(i).trim()
                    if (m.isNotEmpty()) mods += m
                }
            }
            return PeerDeviceInfo(
                serverId = json.optString("server_id").ifBlank { "bako-peer" },
                deviceName = json.optString("device_name").ifBlank { "Bako" },
                soc = json.optString("soc").trim(),
                appVersion = json.optString("app_version").trim(),
                port = json.optInt("port", 11435),
                readyModelsCount = json.optInt("ready_models", 0),
                modalities = mods.distinct(),
                authRequired = json.optBoolean("auth_required", false),
                pairingEnabled = json.optBoolean("pairing_enabled", true),
                apiVersion = json.optInt("api_version", 1)
            )
        }
    }
}

data class PairedPeerToken(
    val peerId: String,
    val clientName: String,
    val token: String,
    val issuedAtMs: Long,
    val lastSeenMs: Long = issuedAtMs,
    val revoked: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("peer_id", peerId)
        put("client_name", clientName)
        put("token", token)
        put("issued_at_ms", issuedAtMs)
        put("last_seen_ms", lastSeenMs)
        put("revoked", revoked)
    }

    companion object {
        fun fromJson(json: JSONObject): PairedPeerToken? {
            val peerId = json.optString("peer_id").trim()
            val token = json.optString("token").trim()
            if (peerId.isEmpty() || token.isEmpty()) return null
            return PairedPeerToken(
                peerId = peerId,
                clientName = json.optString("client_name").ifBlank { "Bako Peer" },
                token = token,
                issuedAtMs = json.optLong("issued_at_ms", System.currentTimeMillis()),
                lastSeenMs = json.optLong("last_seen_ms", System.currentTimeMillis()),
                revoked = json.optBoolean("revoked", false)
            )
        }
    }
}

data class PendingPairRequest(
    val requestId: String,
    val clientName: String,
    val clientDeviceId: String,
    val remoteIp: String,
    val requestedAtMs: Long,
    val expiresAtMs: Long
)

data class OneTimePairCode(
    val code: String,
    val createdAtMs: Long,
    val expiresAtMs: Long,
    val used: Boolean = false
)

sealed interface PairPostOutcome {
    data class Approved(
        val peerToken: PairedPeerToken,
        val deviceName: String,
        val serverId: String
    ) : PairPostOutcome

    data class Pending(
        val request: PendingPairRequest
    ) : PairPostOutcome

    data class Rejected(
        val statusCode: Int,
        val reason: String
    ) : PairPostOutcome
}

sealed interface PairPollOutcome {
    data class Pending(val request: PendingPairRequest) : PairPollOutcome
    data class Approved(
        val peerToken: PairedPeerToken,
        val deviceName: String,
        val serverId: String
    ) : PairPollOutcome
    data object Denied : PairPollOutcome
    data object Expired : PairPollOutcome
    data object NotFound : PairPollOutcome
}

data class BakoConnectUri(
    val host: String,
    val port: Int,
    val pairCode: String? = null,
    val deviceName: String? = null,
    val serverId: String? = null,
    val scheme: String = "http"
) {
    val baseUrl: String get() = "$scheme://$host:$port"

    fun toUriString(): String {
        val params = mutableListOf(
            "host=${encode(host)}",
            "port=$port"
        )
        if (!pairCode.isNullOrBlank()) params += "code=${encode(pairCode)}"
        if (!deviceName.isNullOrBlank()) params += "name=${encode(deviceName.take(32))}"
        if (!serverId.isNullOrBlank()) params += "id=${encode(serverId)}"
        if (scheme == "https") params += "tls=1"
        return "bako://connect?${params.joinToString("&")}"
    }

    companion object {
        private fun encode(v: String): String = URLEncoder.encode(v, StandardCharsets.UTF_8.name())
        private fun decode(v: String): String = URLDecoder.decode(v, StandardCharsets.UTF_8.name())

        fun parse(raw: String): BakoConnectUri? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.startsWith("bako://", ignoreCase = true)) {
                val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
                if (!uri.host.equals("connect", ignoreCase = true)) return null
                val query = uri.rawQuery.orEmpty()
                val map = mutableMapOf<String, String>()
                query.split('&').forEach { part ->
                    val idx = part.indexOf('=')
                    if (idx > 0) {
                        val k = runCatching { decode(part.substring(0, idx)) }.getOrNull()?.lowercase() ?: return@forEach
                        val v = runCatching { decode(part.substring(idx + 1)) }.getOrNull().orEmpty()
                        map[k] = v
                    }
                }
                val host = map["host"]?.trim().orEmpty()
                val port = map["port"]?.trim()?.toIntOrNull() ?: 11435
                val scheme = if (map["tls"] == "1" || map["tls"].equals("true", ignoreCase = true)) "https" else "http"
                if (host.isEmpty() || port !in 1024..65535) return null
                if (!isAllowedPeerHost(host, scheme)) return null
                return BakoConnectUri(
                    host = host,
                    port = port,
                    pairCode = map["code"]?.trim()?.takeIf { it.isNotEmpty() },
                    deviceName = map["name"]?.trim()?.takeIf { it.isNotEmpty() },
                    serverId = map["id"]?.trim()?.takeIf { it.isNotEmpty() },
                    scheme = scheme
                )
            }
            // Fallback: accept "http://192.168.1.5:11435" or "192.168.1.5:11435" or "192.168.1.5"
            val normalized = if (trimmed.contains("://")) trimmed else "http://$trimmed"
            val uri = runCatching { URI(normalized) }.getOrNull() ?: return null
            val scheme = (uri.scheme ?: "http").lowercase()
            if (scheme != "http" && scheme != "https") return null
            val host = uri.host?.trim().orEmpty()
            val port = if (uri.port > 0) uri.port else if (scheme == "https") 443 else 11435
            if (host.isEmpty() || port !in 1..65535) return null
            if (!isAllowedPeerHost(host, scheme)) return null
            return BakoConnectUri(host = host, port = port, scheme = scheme)
        }

        private val HOST_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
        private val IPV6_CHARS_REGEX = Regex("^[0-9a-f:]+$")

        /**
         * Plaintext HTTP is strictly confined to loopback, RFC1918 LAN, link-local, or valid `.local` mDNS hosts
         * so credentials and media payloads never leave the local network unencrypted.
         * Strictly rejects URL delimiter injection (`#`, `?`, `@`, `/`, whitespace, control chars, ports).
         */
        fun isAllowedPeerHost(host: String, scheme: String = "http"): Boolean {
            val trimmed = host.trim().lowercase()
            if (trimmed.isEmpty()) return false
            val isBracketedV6 = trimmed.startsWith("[") && trimmed.endsWith("]")
            val h = if (isBracketedV6) trimmed.substring(1, trimmed.length - 1) else trimmed
            if (h.isEmpty() || h.length > 253) return false
            if (h.any { it.code < 0x21 || it.code == 0x7F || it in "/@#?\\[] \t\r\n" }) return false
            val looksIpv6 = h.contains(':')
            if (looksIpv6) {
                if (!IPV6_CHARS_REGEX.matches(h)) return false
                if (scheme.equals("https", ignoreCase = true)) return true
                if (h == "::1") return true
                return runCatching {
                    val addr = InetAddress.getByName(h)
                    addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
                }.getOrDefault(false)
            }
            if (isBracketedV6) return false
            val labels = h.split('.')
            if (labels.any { !HOST_LABEL_REGEX.matches(it) }) return false
            if (scheme.equals("https", ignoreCase = true)) return true
            if (h == "localhost") return true
            if (labels.size >= 2 && labels.last() == "local") return true
            if (labels.size == 4 && labels.all { it.all(Char::isDigit) }) {
                // Reject octal/leading-zero ambiguity (e.g. "0177.0.0.1")
                if (labels.any { it.length > 1 && it[0] == '0' }) return false
                val octets = labels.map { it.toIntOrNull() ?: return false }
                if (octets.any { it !in 0..255 }) return false
                val (a, b) = octets[0] to octets[1]
                return a == 127 ||
                    a == 10 ||
                    (a == 172 && b in 16..31) ||
                    (a == 192 && b == 168) ||
                    (a == 169 && b == 254) ||
                    (a == 100 && b in 64..127)
            }
            return false
        }
    }
}

/**
 * Pure-Kotlin pairing & revocable peer-token manager shared by [com.tiggy.bako.api.LocalApiServer]
 * and unit/integration tests.
 */
class PeerPairingManager(
    initialMetadata: PeerHostMetadata = PeerHostMetadata(),
    initialTokens: List<PairedPeerToken> = emptyList(),
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onTokensChanged: (List<PairedPeerToken>) -> Unit = {}
) {
    private val random = SecureRandom()
    @Volatile private var hostMetadata: PeerHostMetadata = initialMetadata

    private val tokensById = ConcurrentHashMap<String, PairedPeerToken>()
    private val peerIdByToken = ConcurrentHashMap<String, String>()
    private val pendingEntries = ConcurrentHashMap<String, PendingEntry>()
    private val pairCodes = ConcurrentHashMap<String, OneTimePairCode>()

    private val _pairedTokens = MutableStateFlow<List<PairedPeerToken>>(emptyList())
    val pairedTokens: StateFlow<List<PairedPeerToken>> = _pairedTokens.asStateFlow()

    private val _pendingRequests = MutableStateFlow<List<PendingPairRequest>>(emptyList())
    val pendingRequests: StateFlow<List<PendingPairRequest>> = _pendingRequests.asStateFlow()

    private val _activePairCode = MutableStateFlow<OneTimePairCode?>(null)
    val activePairCode: StateFlow<OneTimePairCode?> = _activePairCode.asStateFlow()

    private data class PendingEntry(
        val request: PendingPairRequest,
        val status: PendingStatus = PendingStatus.Pending,
        val issuedToken: PairedPeerToken? = null,
        val delivered: Boolean = false
    )

    private enum class PendingStatus { Pending, Approved, Denied }

    init {
        initialTokens.forEach {
            tokensById[it.peerId] = it
            if (!it.revoked) peerIdByToken[it.token] = it.peerId
        }
        publishTokens()
    }

    fun metadata(): PeerHostMetadata = hostMetadata

    fun updateMetadata(meta: PeerHostMetadata) {
        hostMetadata = meta
    }

    /** Generates a fresh single-use 8-character pairing code valid for 3 minutes (for NFC / QR). */
    fun generateOneTimePairCode(ttlMs: Long = PAIR_CODE_TTL_MS): OneTimePairCode {
        pruneExpired()
        val now = clockMs()
        val alphabet = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ"
        val sb = StringBuilder(8)
        repeat(8) { sb.append(alphabet[random.nextInt(alphabet.length)]) }
        val codeObj = OneTimePairCode(
            code = sb.toString(),
            createdAtMs = now,
            expiresAtMs = now + ttlMs,
            used = false
        )
        pairCodes[codeObj.code] = codeObj
        _activePairCode.value = codeObj
        return codeObj
    }

    fun currentOrNewPairCode(): OneTimePairCode {
        val now = clockMs()
        val existing = _activePairCode.value
        if (existing != null && !existing.used && existing.expiresAtMs - now > 20_000L) {
            return existing
        }
        return generateOneTimePairCode()
    }

    fun handlePairPost(
        clientName: String,
        clientDeviceId: String,
        pairCode: String?,
        remoteIp: String
    ): PairPostOutcome {
        pruneExpired()
        val cleanName = clientName.trim().ifEmpty { "Bako Peer" }.take(48)
        val cleanDeviceId = clientDeviceId.trim().take(64)
        val now = clockMs()

        // Mode B: Instant one-time pair code (NFC tap / QR scan)
        val normalizedCode = pairCode?.trim()?.uppercase()?.takeIf { it.isNotEmpty() }
        if (normalizedCode != null) {
            synchronized(pairCodes) {
                val entry = pairCodes[normalizedCode]
                if (entry == null || entry.used || now > entry.expiresAtMs) {
                    return PairPostOutcome.Rejected(403, "Pairing code is invalid or expired")
                }
                pairCodes[normalizedCode] = entry.copy(used = true)
                if (_activePairCode.value?.code == normalizedCode) {
                    _activePairCode.value = entry.copy(used = true)
                }
            }
            val token = issuePeerToken(cleanName)
            return PairPostOutcome.Approved(
                peerToken = token,
                deviceName = hostMetadata.deviceName,
                serverId = hostMetadata.serverId
            )
        }

        // Mode A: Zero-config LAN owner-approval flow
        if (pendingEntries.values.count { it.status == PendingStatus.Pending } >= MAX_PENDING_REQUESTS) {
            return PairPostOutcome.Rejected(429, "Too many pending pairing requests")
        }
        val req = PendingPairRequest(
            requestId = "pair_${UUID.randomUUID().toString().replace("-", "").take(12)}",
            clientName = cleanName,
            clientDeviceId = cleanDeviceId,
            remoteIp = remoteIp.ifBlank { "lan" },
            requestedAtMs = now,
            expiresAtMs = now + PENDING_APPROVAL_TTL_MS
        )
        pendingEntries[req.requestId] = PendingEntry(request = req)
        publishPending()
        return PairPostOutcome.Pending(req)
    }

    fun pollPairRequest(requestId: String): PairPollOutcome {
        pruneExpired()
        val now = clockMs()
        synchronized(pendingEntries) {
            val entry = pendingEntries[requestId] ?: return PairPollOutcome.NotFound
            if (now > entry.request.expiresAtMs && entry.status == PendingStatus.Pending) {
                pendingEntries.remove(requestId)
                publishPending()
                return PairPollOutcome.Expired
            }
            return when (entry.status) {
                PendingStatus.Pending -> PairPollOutcome.Pending(entry.request)
                PendingStatus.Denied -> {
                    pendingEntries.remove(requestId)
                    PairPollOutcome.Denied
                }
                PendingStatus.Approved -> {
                    val token = entry.issuedToken
                    if (token == null || entry.delivered) {
                        pendingEntries.remove(requestId)
                        PairPollOutcome.Expired
                    } else {
                        pendingEntries[requestId] = entry.copy(delivered = true)
                        PairPollOutcome.Approved(
                            peerToken = token,
                            deviceName = hostMetadata.deviceName,
                            serverId = hostMetadata.serverId
                        )
                    }
                }
            }
        }
    }

    fun approvePending(requestId: String): PairedPeerToken? {
        val now = clockMs()
        synchronized(pendingEntries) {
            val entry = pendingEntries[requestId] ?: return null
            if (entry.status != PendingStatus.Pending) return entry.issuedToken
            if (now > entry.request.expiresAtMs) {
                pendingEntries.remove(requestId)
                publishPending()
                return null
            }
            val token = issuePeerToken(entry.request.clientName)
            pendingEntries[requestId] = entry.copy(status = PendingStatus.Approved, issuedToken = token)
            publishPending()
            return token
        }
    }

    fun denyPending(requestId: String) {
        synchronized(pendingEntries) {
            val entry = pendingEntries[requestId] ?: return
            if (entry.status != PendingStatus.Pending) return
            pendingEntries[requestId] = entry.copy(status = PendingStatus.Denied)
            publishPending()
        }
    }

    fun revokePeer(peerId: String): Boolean {
        val existing = tokensById[peerId] ?: return false
        tokensById[peerId] = existing.copy(revoked = true)
        peerIdByToken.remove(existing.token)
        publishTokens()
        return true
    }

    fun removePeer(peerId: String): Boolean {
        val removed = tokensById.remove(peerId) ?: return false
        peerIdByToken.remove(removed.token)
        publishTokens()
        return true
    }

    fun isAuthorizedPeerToken(candidate: String?): Boolean {
        if (candidate.isNullOrBlank() || !candidate.startsWith(PEER_TOKEN_PREFIX)) return false
        val peerId = peerIdByToken[candidate] ?: return false
        val entry = tokensById[peerId] ?: return false
        if (entry.revoked) return false
        if (!MessageDigest.isEqual(candidate.toByteArray(StandardCharsets.UTF_8), entry.token.toByteArray(StandardCharsets.UTF_8))) {
            return false
        }
        val now = clockMs()
        if (now - entry.lastSeenMs > 5_000L) {
            tokensById[entry.peerId] = entry.copy(lastSeenMs = now)
            publishTokens(persist = false)
        }
        return true
    }

    /**
     * Returns true when a request presents a `bako-peer-*` token that is either explicitly revoked
     * or unknown (e.g. deleted by the host), so revocation immediately disconnects the peer even
     * if master `requireAuth` is off.
     */
    fun isRevokedOrUnknownPeerToken(candidate: String?): Boolean {
        if (candidate.isNullOrBlank() || !candidate.startsWith(PEER_TOKEN_PREFIX)) return false
        return !isAuthorizedPeerToken(candidate)
    }

    private fun issuePeerToken(clientName: String): PairedPeerToken {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        val hex = bytes.joinToString("") { "%02x".format(it) }
        val now = clockMs()
        val token = PairedPeerToken(
            peerId = "peer_${UUID.randomUUID().toString().replace("-", "").take(10)}",
            clientName = clientName,
            token = "$PEER_TOKEN_PREFIX$hex",
            issuedAtMs = now,
            lastSeenMs = now,
            revoked = false
        )
        tokensById[token.peerId] = token
        peerIdByToken[token.token] = token.peerId
        publishTokens()
        return token
    }

    private fun pruneExpired() {
        val now = clockMs()
        var pendingChanged = false
        val pendingIter = pendingEntries.entries.iterator()
        while (pendingIter.hasNext()) {
            val e = pendingIter.next()
            val expired = now > e.value.request.expiresAtMs + 30_000L
            if (expired) {
                pendingIter.remove()
                pendingChanged = true
            }
        }
        val codeIter = pairCodes.entries.iterator()
        while (codeIter.hasNext()) {
            val e = codeIter.next()
            if (now > e.value.expiresAtMs + 60_000L) {
                codeIter.remove()
            }
        }
        if (pendingChanged) publishPending()
    }

    private fun publishTokens(persist: Boolean = true) {
        val snapshot = tokensById.values.sortedByDescending { it.issuedAtMs }
        _pairedTokens.value = snapshot
        if (persist) onTokensChanged(snapshot)
    }

    private fun publishPending() {
        val now = clockMs()
        _pendingRequests.value = pendingEntries.values
            .filter { it.status == PendingStatus.Pending && now <= it.request.expiresAtMs }
            .map { it.request }
            .sortedBy { it.requestedAtMs }
    }

    companion object {
        const val PEER_TOKEN_PREFIX = "bako-peer-"
        const val PAIR_CODE_TTL_MS = 3L * 60L * 1000L
        const val PENDING_APPROVAL_TTL_MS = 90L * 1000L
        private const val MAX_PENDING_REQUESTS = 12

        fun serializeTokens(tokens: List<PairedPeerToken>): String =
            JSONArray().apply { tokens.forEach { put(it.toJson()) } }.toString()

        fun deserializeTokens(raw: String?): List<PairedPeerToken> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            val out = mutableListOf<PairedPeerToken>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                PairedPeerToken.fromJson(obj)?.let(out::add)
            }
            return out
        }
    }
}
