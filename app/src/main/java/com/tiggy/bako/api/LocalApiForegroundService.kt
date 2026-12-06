package com.tiggy.bako.api

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.tiggy.bako.MainActivity
import com.tiggy.bako.R
import com.tiggy.bako.agent.AgentWorkspaceManager
import com.tiggy.bako.agent.EncryptedSecretStore
import com.tiggy.bako.data.AppUpdateManager
import com.tiggy.bako.engine.LocalMultimodalRuntime
import com.tiggy.bako.oem.XiaomiFocusHelper
import com.tiggy.bako.peer.BakoConnectUri
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.peer.NfcPairingPayloadHolder
import com.tiggy.bako.peer.NsdPeerAdvertiser
import com.tiggy.bako.peer.OneTimePairCode
import com.tiggy.bako.peer.PairedPeerToken
import com.tiggy.bako.peer.PeerHostMetadata
import com.tiggy.bako.peer.PeerPairingManager
import com.tiggy.bako.peer.PendingPairRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Application-wide coordinator for the on-device Local API Inference Server.
 */
object LocalApiServerController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _config = MutableStateFlow(LocalApiConfig())
    val config: StateFlow<LocalApiConfig> = _config.asStateFlow()

    private val _status = MutableStateFlow(LocalApiServerStatus())
    val status: StateFlow<LocalApiServerStatus> = _status.asStateFlow()

    private val _lanIps = MutableStateFlow<List<String>>(emptyList())
    val lanIps: StateFlow<List<String>> = _lanIps.asStateFlow()

    private val _pairedPeers = MutableStateFlow<List<PairedPeerToken>>(emptyList())
    val pairedPeers: StateFlow<List<PairedPeerToken>> = _pairedPeers.asStateFlow()

    private val _pendingPairRequests = MutableStateFlow<List<PendingPairRequest>>(emptyList())
    val pendingPairRequests: StateFlow<List<PendingPairRequest>> = _pendingPairRequests.asStateFlow()

    private val _activePairCode = MutableStateFlow<OneTimePairCode?>(null)
    val activePairCode: StateFlow<OneTimePairCode?> = _activePairCode.asStateFlow()

    @Volatile private var initialized = false
    @Volatile private var server: LocalApiServer? = null
    @Volatile private var pairingManager: PeerPairingManager? = null
    @Volatile private var nsdAdvertiser: NsdPeerAdvertiser? = null
    @Volatile private var appContextRef: Context? = null
    private var statusCollectorJob: Job? = null
    private var pairingCollectorJob: Job? = null
    private var pendingCollectorJob: Job? = null
    private var pairCodeCollectorJob: Job? = null

    private const val SECRET_HOST_PAIRED_PEERS = "bako_host_paired_peers_v1"

    fun ensureInitialized(context: Context) {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    _config.value = LocalApiPreferences.load(appCtx)
                    val meta = PeerHostMetadata(
                        serverId = ComputeTargetManager.localDeviceId(appCtx),
                        deviceName = ComputeTargetManager.localDeviceDisplayName(),
                        soc = detectDeviceSoc(),
                        appVersion = AppUpdateManager.currentAppVersion(appCtx)
                    )
                    val savedTokens = PeerPairingManager.deserializeTokens(
                        EncryptedSecretStore.getSecret(appCtx, SECRET_HOST_PAIRED_PEERS)
                    )
                    val pm = PeerPairingManager(
                        initialMetadata = meta,
                        initialTokens = savedTokens,
                        onTokensChanged = { list ->
                            EncryptedSecretStore.putSecret(
                                appCtx,
                                SECRET_HOST_PAIRED_PEERS,
                                PeerPairingManager.serializeTokens(list)
                            )
                        }
                    )
                    pairingManager = pm
                    nsdAdvertiser = NsdPeerAdvertiser(appCtx)
                    val srv = LocalApiServer(
                        backend = LocalMultimodalRuntime.get(appCtx),
                        tempDir = java.io.File(appCtx.cacheDir, "local-api-tmp"),
                        workspaceDirProvider = { AgentWorkspaceManager.get(appCtx).activeWorkspaceDir() },
                        pairingManager = pm
                    )
                    server = srv
                    statusCollectorJob?.cancel()
                    statusCollectorJob = scope.launch {
                        srv.status.collect { st -> _status.value = st }
                    }
                    pairingCollectorJob?.cancel()
                    pairingCollectorJob = scope.launch {
                        pm.pairedTokens.collect { _pairedPeers.value = it }
                    }
                    pendingCollectorJob?.cancel()
                    pendingCollectorJob = scope.launch {
                        pm.pendingRequests.collect { _pendingPairRequests.value = it }
                    }
                    pairCodeCollectorJob?.cancel()
                    pairCodeCollectorJob = scope.launch {
                        pm.activePairCode.collect { code ->
                            _activePairCode.value = code
                            syncNfcPairingPayload()
                        }
                    }
                    initialized = true
                }
            }
        }
        refreshLanIps()
    }

    fun localServerId(): String = pairingManager?.metadata()?.serverId.orEmpty()

    fun approvePendingPeer(requestId: String) {
        pairingManager?.approvePending(requestId)
    }

    fun denyPendingPeer(requestId: String) {
        pairingManager?.denyPending(requestId)
    }

    fun revokePeer(peerId: String) {
        pairingManager?.revokePeer(peerId)
    }

    fun removePeerRecord(peerId: String) {
        pairingManager?.removePeer(peerId)
    }

    fun refreshPairCode(context: Context): OneTimePairCode? {
        ensureInitialized(context)
        val code = pairingManager?.generateOneTimePairCode()
        syncNfcPairingPayload()
        return code
    }

    fun ensurePairCode(context: Context): OneTimePairCode? {
        ensureInitialized(context)
        val code = pairingManager?.currentOrNewPairCode()
        syncNfcPairingPayload()
        return code
    }

    fun buildActiveConnectUri(): BakoConnectUri? {
        val st = _status.value
        val cfg = _config.value
        if (!st.running) return null
        val host = if (cfg.allowLan) {
            _lanIps.value.firstOrNull() ?: return null
        } else {
            "127.0.0.1"
        }
        val pm = pairingManager ?: return null
        val code = pm.currentOrNewPairCode().code
        val meta = pm.metadata()
        return BakoConnectUri(
            host = host,
            port = st.port,
            pairCode = code,
            deviceName = meta.deviceName,
            serverId = meta.serverId
        )
    }

    private fun syncDiscoveryAndNfc() {
        val st = _status.value
        val cfg = _config.value
        val pm = pairingManager
        val ctx = appContextRef
        if (st.running && cfg.allowLan && pm != null && ctx != null) {
            val modalities = runCatching {
                LocalMultimodalRuntime.get(ctx).listReadyModels().map { it.modality }.distinct()
            }.getOrDefault(emptyList())
            nsdAdvertiser?.start(st.port, pm.metadata(), modalities)
            syncNfcPairingPayload()
        } else {
            nsdAdvertiser?.stop()
            NfcPairingPayloadHolder.clear()
        }
    }

    private fun syncNfcPairingPayload() {
        val st = _status.value
        val cfg = _config.value
        if (st.running && cfg.allowLan) {
            val uri = buildActiveConnectUri()?.toUriString()
            NfcPairingPayloadHolder.setActiveConnectUri(uri)
        } else {
            NfcPairingPayloadHolder.clear()
        }
    }

    private fun detectDeviceSoc(): String {
        val soc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL?.takeIf { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
        } else {
            null
        }
        return soc ?: Build.HARDWARE?.takeIf { it.isNotBlank() } ?: Build.BOARD.orEmpty()
    }

    fun refreshLanIps() {
        _lanIps.value = LocalApiPreferences.detectLanIpv4Addresses()
    }

    fun updateConfig(context: Context, transform: (LocalApiConfig) -> LocalApiConfig) {
        ensureInitialized(context)
        val prev = _config.value
        val next = transform(prev)
        _config.value = next
        LocalApiPreferences.save(context, next)
        refreshLanIps()
        if (_status.value.running) {
            val needsSocketRestart = prev.bindHost != next.bindHost || prev.port != next.port
            if (needsSocketRestart) {
                start(context)
            } else {
                server?.updateRuntimeConfig(next)
            }
        }
    }

    fun rotateToken(context: Context) {
        updateConfig(context) { it.copy(apiToken = LocalApiPreferences.generateToken()) }
    }

    fun start(context: Context) {
        ensureInitialized(context)
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, LocalApiForegroundService::class.java).apply {
            action = LocalApiForegroundService.ACTION_START
        }
        runCatching {
            ContextCompat.startForegroundService(appCtx, intent)
        }.onFailure {
            // Fallback when background foreground-service start is restricted: start socket directly in-process.
            startServerInternal()
        }
    }

    fun stop(context: Context) {
        stopServerInternal()
        val appCtx = context.applicationContext
        val stopIntent = Intent(appCtx, LocalApiForegroundService::class.java).apply { action = LocalApiForegroundService.ACTION_STOP }
        runCatching { appCtx.startService(stopIntent) }
            .onFailure { runCatching { appCtx.stopService(Intent(appCtx, LocalApiForegroundService::class.java)) } }
    }

    internal fun startServerInternal(): Result<Int> {
        val srv = server ?: return Result.failure(IllegalStateException("Local API server not initialized"))
        refreshLanIps()
        val res = srv.start(_config.value)
        if (res.isSuccess) {
            syncDiscoveryAndNfc()
        }
        return res
    }

    internal fun stopServerInternal() {
        nsdAdvertiser?.stop()
        NfcPairingPayloadHolder.clear()
        server?.stop()
    }
}

/**
 * Foreground service keeping the on-device Local API Server alive while backgrounded so external
 * clients (Claude Code, scripts, LAN devices) can reliably reach local phone inference.
 */
class LocalApiForegroundService : Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var notificationJob: Job? = null
    private var inferenceWakeLock: PowerManager.WakeLock? = null

    private fun syncInferenceWakeLock(active: Boolean) {
        runCatching {
            if (active) {
                val wl = inferenceWakeLock ?: getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Bako:LocalApiInference")
                    ?.apply { setReferenceCounted(false) }
                    ?.also { inferenceWakeLock = it }
                if (wl != null && !wl.isHeld) wl.acquire(30L * 60L * 1000L)
            } else {
                inferenceWakeLock?.let { if (it.isHeld) it.release() }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        LocalApiServerController.ensureInitialized(this)
        if (intent?.action == ACTION_STOP) {
            LocalApiServerController.stopServerInternal()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val initialNote = buildNotification(LocalApiServerController.status.value, LocalApiServerController.config.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, initialNote, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, initialNote)
        }

        val startRes = LocalApiServerController.startServerInternal()
        if (startRes.isFailure) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        notificationJob?.cancel()
        notificationJob = serviceScope.launch {
            LocalApiServerController.status.collect { st ->
                syncInferenceWakeLock(st.running && st.activeRequests > 0)
                if (!st.running) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                } else {
                    val nm = getSystemService(NotificationManager::class.java)
                    nm?.notify(NOTIFICATION_ID, buildNotification(st, LocalApiServerController.config.value))
                }
            }
        }
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        // Android 15+ dataSync FGS timeout contract: release wake lock and stop gracefully without crash.
        syncInferenceWakeLock(false)
        notificationJob?.cancel()
        LocalApiServerController.stopServerInternal()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        syncInferenceWakeLock(false)
        notificationJob?.cancel()
        LocalApiServerController.stopServerInternal()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Bako Local API",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the local on-device AI API server running in the background"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: LocalApiServerStatus, config: LocalApiConfig): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, LocalApiForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val displayHost = if (config.allowLan) {
            LocalApiServerController.lanIps.value.firstOrNull() ?: "0.0.0.0"
        } else {
            "127.0.0.1"
        }
        val title = getString(R.string.local_api_notif_title)
        val detail = getString(
            R.string.local_api_notif_detail,
            "$displayHost:${status.port}",
            status.totalRequests
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        builder
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(detail)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    null,
                    getString(R.string.common_stop),
                    stopIntent
                ).build()
            )
        XiaomiFocusHelper.applyToBuilder(
            builder = builder,
            title = title,
            content = detail,
            shortChipText = ":${status.port}",
            business = "bako_local_api"
        )
        return builder.build()
    }

    companion object {
        const val ACTION_START = "com.tiggy.bako.api.START"
        const val ACTION_STOP = "com.tiggy.bako.api.STOP"
        private const val CHANNEL_ID = "omni_local_api_channel"
        private const val NOTIFICATION_ID = 4301
    }
}
