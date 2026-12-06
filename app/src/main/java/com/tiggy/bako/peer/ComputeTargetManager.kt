package com.tiggy.bako.peer

import android.content.Context
import android.os.Build
import com.tiggy.bako.agent.EncryptedSecretStore
import com.tiggy.bako.data.SpeechVoiceProfile
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.LocalApiModelInfo
import com.tiggy.bako.engine.LocalMultimodalRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class SavedRemotePeer(
    val id: String,
    val serverId: String,
    val deviceName: String,
    val baseUrl: String,
    val soc: String = "",
    val modalities: List<String> = emptyList(),
    val addedAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("serverId", serverId)
        put("deviceName", deviceName)
        put("baseUrl", baseUrl)
        put("soc", soc)
        put("modalities", JSONArray().apply { modalities.forEach { put(it) } })
        put("addedAtMs", addedAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject): SavedRemotePeer? {
            val id = o.optString("id").trim()
            val baseUrl = o.optString("baseUrl").trim()
            if (id.isEmpty() || baseUrl.isEmpty()) return null
            val mods = mutableListOf<String>()
            val arr = o.optJSONArray("modalities")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).trim().takeIf { it.isNotEmpty() }?.let(mods::add)
                }
            }
            return SavedRemotePeer(
                id = id,
                serverId = o.optString("serverId").ifBlank { id },
                deviceName = o.optString("deviceName").ifBlank { "Bako" },
                baseUrl = baseUrl,
                soc = o.optString("soc"),
                modalities = mods.distinct(),
                addedAtMs = o.optLong("addedAtMs", System.currentTimeMillis())
            )
        }
    }
}

sealed interface ComputeTarget {
    data object Local : ComputeTarget
    data class Remote(val peerId: String) : ComputeTarget
}

sealed interface PeerPairingPhase {
    data object Idle : PeerPairingPhase
    data class Requesting(val targetName: String) : PeerPairingPhase
    data class WaitingOwnerApproval(val targetName: String) : PeerPairingPhase
    data class Connected(val peer: SavedRemotePeer) : PeerPairingPhase
    data class Error(val message: String) : PeerPairingPhase
}

data class ComputeTargetUiState(
    val target: ComputeTarget = ComputeTarget.Local,
    val savedPeers: List<SavedRemotePeer> = emptyList(),
    val discoveredPeers: List<DiscoveredBakoPeer> = emptyList(),
    val scanningNearby: Boolean = false,
    val activeRemoteModels: List<LocalApiModelInfo> = emptyList(),
    val activeRemoteVoiceProfiles: List<SpeechVoiceProfile> = emptyList(),
    val activeRemoteOnline: Boolean = false,
    val activeRemoteLatencyMs: Long? = null,
    val activeRemoteError: String? = null,
    val pairingPhase: PeerPairingPhase = PeerPairingPhase.Idle,
    val pendingConnectUri: BakoConnectUri? = null
) {
    val activeRemotePeer: SavedRemotePeer?
        get() = (target as? ComputeTarget.Remote)?.let { t -> savedPeers.firstOrNull { it.id == t.peerId } }

    val isRemoteActive: Boolean get() = activeRemotePeer != null

    val remoteModalities: Set<String>
        get() = buildSet {
            activeRemoteModels.forEach { add(it.modality.lowercase()) }
            activeRemotePeer?.modalities?.forEach { add(it.lowercase()) }
        }

    fun remoteHasModality(vararg modalities: String): Boolean {
        if (!isRemoteActive) return false
        val available = remoteModalities
        return modalities.any { it.lowercase() in available }
    }

    fun remoteModelsFor(vararg modalities: String): List<LocalApiModelInfo> {
        if (!isRemoteActive) return emptyList()
        val wanted = modalities.map { it.lowercase() }.toSet()
        return activeRemoteModels.filter { it.modality.lowercase() in wanted }
    }
}

/**
 * Application-wide coordinator for Phone B's zero-config remote Bako device connection,
 * mDNS discovery, NFC/QR deep-link intake, and transparent execution-target routing.
 */
object ComputeTargetManager {
    private const val PREFS_NAME = "bako_remote_peers"
    private const val KEY_PEERS = "saved_peers_json"
    private const val KEY_ACTIVE_PEER_ID = "active_peer_id"
    private const val KEY_LOCAL_DEVICE_ID = "local_device_id"
    private const val SECRET_PREFIX = "bako_peer_tok_"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(ComputeTargetUiState())
    val state: StateFlow<ComputeTargetUiState> = _state.asStateFlow()

    @Volatile private var initialized = false
    @Volatile private var appContext: Context? = null
    @Volatile private var activeClientInstance: RemoteBakoClient? = null
    @Volatile private var activeClientPeerId: String? = null
    private var discoverer: NsdPeerDiscoverer? = null
    private var discoveryCollector: Job? = null
    private var scanningCollector: Job? = null
    private var pairingJob: Job? = null

    fun ensureInitialized(context: Context, localServerIdProvider: () -> String = { "" }) {
        val ctx = context.applicationContext
        appContext = ctx
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    val saved = parseSavedPeers(prefs.getString(KEY_PEERS, null))
                    val activeId = prefs.getString(KEY_ACTIVE_PEER_ID, null)?.takeIf { id -> saved.any { it.id == id } }
                    val target = if (activeId != null) ComputeTarget.Remote(activeId) else ComputeTarget.Local
                    _state.update { it.copy(target = target, savedPeers = saved) }
                    val nsd = NsdPeerDiscoverer(ctx, localServerIdProvider)
                    discoverer = nsd
                    discoveryCollector = scope.launch {
                        nsd.peers.collect { list -> _state.update { it.copy(discoveredPeers = list) } }
                    }
                    scanningCollector = scope.launch {
                        nsd.scanning.collect { flag -> _state.update { it.copy(scanningNearby = flag) } }
                    }
                    initialized = true
                    if (activeId != null) {
                        refreshActivePeer(ctx)
                    }
                }
            }
        }
    }

    fun localDeviceId(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_LOCAL_DEVICE_ID, null).orEmpty().trim()
        if (existing.isNotEmpty()) return existing
        val created = "bako-${UUID.randomUUID().toString().replace("-", "").take(10)}"
        prefs.edit().putString(KEY_LOCAL_DEVICE_ID, created).apply()
        return created
    }

    fun localDeviceDisplayName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val brand = Build.BRAND?.trim().orEmpty()
        return when {
            model.isEmpty() -> "Bako Device"
            brand.isNotEmpty() && !model.startsWith(brand, ignoreCase = true) -> "$brand $model"
            else -> model
        }.take(36)
    }

    fun startNearbyDiscovery(context: Context) {
        ensureInitialized(context)
        discoverer?.startDiscovery()
    }

    fun stopNearbyDiscovery() {
        discoverer?.stopDiscovery()
    }

    fun handleIncomingConnectUri(context: Context, rawUri: String): Boolean {
        ensureInitialized(context)
        val parsed = BakoConnectUri.parse(rawUri) ?: return false
        _state.update { it.copy(pendingConnectUri = parsed, pairingPhase = PeerPairingPhase.Idle) }
        return true
    }

    fun dismissPendingConnectUri() {
        _state.update { it.copy(pendingConnectUri = null) }
    }

    fun clearPairingStatus() {
        _state.update { it.copy(pairingPhase = PeerPairingPhase.Idle) }
    }

    fun selectLocal(context: Context) {
        ensureInitialized(context)
        activeClientInstance?.cancelCurrent()
        activeClientInstance = null
        activeClientPeerId = null
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(KEY_ACTIVE_PEER_ID).apply()
        _state.update {
            it.copy(
                target = ComputeTarget.Local,
                activeRemoteModels = emptyList(),
                activeRemoteVoiceProfiles = emptyList(),
                activeRemoteOnline = false,
                activeRemoteLatencyMs = null,
                activeRemoteError = null
            )
        }
    }

    fun selectRemotePeer(context: Context, peerId: String) {
        ensureInitialized(context)
        if (_state.value.savedPeers.none { it.id == peerId }) return
        activeClientInstance = null
        activeClientPeerId = null
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ACTIVE_PEER_ID, peerId).apply()
        _state.update {
            it.copy(
                target = ComputeTarget.Remote(peerId),
                activeRemoteError = null
            )
        }
        refreshActivePeer(context)
    }

    fun removeSavedPeer(context: Context, peerId: String) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        EncryptedSecretStore.deleteSecret(ctx, "$SECRET_PREFIX$peerId")
        val remaining = _state.value.savedPeers.filterNot { it.id == peerId }
        persistSavedPeers(ctx, remaining)
        val wasActive = (_state.value.target as? ComputeTarget.Remote)?.peerId == peerId
        if (wasActive) {
            selectLocal(ctx)
        }
        _state.update { it.copy(savedPeers = remaining) }
    }

    fun connectAndPair(
        context: Context,
        connectUri: BakoConnectUri,
        manualApiToken: String? = null
    ) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        pairingJob?.cancel()
        pairingJob = scope.launch {
            val label = connectUri.deviceName ?: "${connectUri.host}:${connectUri.port}"
            _state.update {
                it.copy(
                    pendingConnectUri = null,
                    pairingPhase = PeerPairingPhase.Requesting(label)
                )
            }
            val infoRes = RemoteBakoClient.probePeerInfo(connectUri.baseUrl)
            val info = infoRes.getOrElse { err ->
                _state.update { it.copy(pairingPhase = PeerPairingPhase.Error(err.message ?: "无法连接到目标 Bako 设备")) }
                return@launch
            }

            val resolvedToken: String
            val resolvedPeerId: String
            val resolvedName: String
            val resolvedServerId: String

            if (!manualApiToken.isNullOrBlank()) {
                resolvedToken = manualApiToken.trim()
                resolvedPeerId = info.serverId.ifBlank { "peer_${UUID.randomUUID().toString().take(8)}" }
                resolvedName = info.deviceName
                resolvedServerId = info.serverId
            } else {
                val pairRes = RemoteBakoClient.requestPairing(
                    rawBaseUrl = connectUri.baseUrl,
                    clientName = localDeviceDisplayName(),
                    clientDeviceId = localDeviceId(ctx),
                    pairCode = connectUri.pairCode,
                    onWaitingApproval = {
                        _state.update { it.copy(pairingPhase = PeerPairingPhase.WaitingOwnerApproval(info.deviceName)) }
                    }
                )
                val paired = pairRes.getOrElse { err ->
                    // Fallback when peer does not require auth and doesn't support pairing
                    if (!info.authRequired && !info.pairingEnabled) {
                        RemotePairResult(
                            peerId = info.serverId.ifBlank { "peer_${UUID.randomUUID().toString().take(8)}" },
                            token = "",
                            deviceName = info.deviceName,
                            serverId = info.serverId
                        )
                    } else {
                        _state.update { it.copy(pairingPhase = PeerPairingPhase.Error(err.message ?: "配对失败")) }
                        return@launch
                    }
                }
                resolvedToken = paired.token
                resolvedPeerId = paired.peerId.ifBlank { "peer_${UUID.randomUUID().toString().take(8)}" }
                resolvedName = paired.deviceName.ifBlank { info.deviceName }
                resolvedServerId = paired.serverId.ifBlank { info.serverId }
            }

            val peer = SavedRemotePeer(
                id = resolvedPeerId,
                serverId = resolvedServerId,
                deviceName = resolvedName,
                baseUrl = connectUri.baseUrl,
                soc = info.soc,
                modalities = info.modalities
            )
            if (resolvedToken.isNotBlank()) {
                EncryptedSecretStore.putSecret(ctx, "$SECRET_PREFIX${peer.id}", resolvedToken)
            } else {
                EncryptedSecretStore.deleteSecret(ctx, "$SECRET_PREFIX${peer.id}")
            }
            val updated = listOf(peer) + _state.value.savedPeers.filterNot {
                it.id == peer.id || (it.serverId == peer.serverId && it.baseUrl == peer.baseUrl)
            }
            persistSavedPeers(ctx, updated)
            _state.update {
                it.copy(
                    savedPeers = updated,
                    pairingPhase = PeerPairingPhase.Connected(peer)
                )
            }
            selectRemotePeer(ctx, peer.id)
        }
    }

    fun refreshActivePeer(context: Context) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val peer = _state.value.activeRemotePeer ?: return
        scope.launch {
            val t0 = System.currentTimeMillis()
            val infoRes = RemoteBakoClient.probePeerInfo(peer.baseUrl)
            val latency = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
            val info = infoRes.getOrNull()
            if (info == null) {
                _state.update {
                    it.copy(
                        activeRemoteOnline = false,
                        activeRemoteLatencyMs = null,
                        activeRemoteError = infoRes.exceptionOrNull()?.message ?: "远端设备离线"
                    )
                }
                return@launch
            }
            val client = activeClient(ctx) ?: return@launch
            val catRes = client.refreshCatalog()
            val (models, voices) = catRes.getOrElse { err ->
                _state.update {
                    it.copy(
                        activeRemoteOnline = false,
                        activeRemoteLatencyMs = latency,
                        activeRemoteError = err.message ?: "无法读取远端模型列表（Token 可能已撤销）"
                    )
                }
                return@launch
            }
            val updatedPeer = peer.copy(
                deviceName = info.deviceName.ifBlank { peer.deviceName },
                soc = info.soc.ifBlank { peer.soc },
                modalities = (models.map { it.modality } + info.modalities).distinct()
            )
            val peers = _state.value.savedPeers.map { if (it.id == peer.id) updatedPeer else it }
            persistSavedPeers(ctx, peers)
            _state.update {
                it.copy(
                    savedPeers = peers,
                    activeRemoteModels = models,
                    activeRemoteVoiceProfiles = voices,
                    activeRemoteOnline = true,
                    activeRemoteLatencyMs = latency,
                    activeRemoteError = null
                )
            }
        }
    }

    fun activeClient(context: Context? = appContext): RemoteBakoClient? {
        val ctx = context?.applicationContext ?: appContext ?: return null
        val peer = _state.value.activeRemotePeer ?: return null
        val cached = activeClientInstance
        if (cached != null && activeClientPeerId == peer.id) return cached
        val token = EncryptedSecretStore.getSecret(ctx, "$SECRET_PREFIX${peer.id}").orEmpty()
        val client = RemoteBakoClient(
            rawBaseUrl = peer.baseUrl,
            apiToken = token,
            cacheDir = File(ctx.cacheDir, "remote-peer-cache")
        )
        activeClientInstance = client
        activeClientPeerId = peer.id
        return client
    }

    fun backendFor(context: Context): LocalApiBackend {
        return activeClient(context) ?: LocalMultimodalRuntime.get(context)
    }

    private fun persistSavedPeers(context: Context, peers: List<SavedRemotePeer>) {
        val raw = JSONArray().apply { peers.forEach { put(it.toJson()) } }.toString()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PEERS, raw).apply()
    }

    private fun parseSavedPeers(raw: String?): List<SavedRemotePeer> {
        if (raw.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            arr.optJSONObject(i)?.let(SavedRemotePeer::fromJson)
        }
    }
}
