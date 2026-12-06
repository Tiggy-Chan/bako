package com.tiggy.bako.peer

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

data class DiscoveredBakoPeer(
    val serviceName: String,
    val host: String,
    val port: Int,
    val serverId: String,
    val deviceName: String,
    val soc: String = "",
    val readyModelsCount: Int = 0,
    val modalities: List<String> = emptyList(),
    val authRequired: Boolean = false,
    val discoveredAtMs: Long = System.currentTimeMillis()
)

/**
 * Broadcasts `_bako._tcp.` on the local LAN via Android's built-in [NsdManager] when Phone A
 * enables LAN sharing, enabling zero-config auto-discovery from nearby Bako devices.
 */
class NsdPeerAdvertiser(context: Context) {
    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? = appContext.getSystemService(NsdManager::class.java)
    private var activeListener: NsdManager.RegistrationListener? = null
    private val registered = AtomicBoolean(false)

    fun start(port: Int, metadata: PeerHostMetadata, modalities: List<String>) {
        stop()
        val mgr = nsdManager ?: return
        val safeName = "Bako-${metadata.deviceName.replace(Regex("[^A-Za-z0-9\\-_ ]"), "").trim().take(24).ifEmpty { "Device" }}"
        val info = NsdServiceInfo().apply {
            serviceName = safeName
            serviceType = SERVICE_TYPE
            setPort(port)
            setAttribute("v", "1")
            setAttribute("id", metadata.serverId.take(32))
            setAttribute("name", metadata.deviceName.take(32))
            setAttribute("mods", modalities.take(12).joinToString(","))
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                registered.set(true)
            }

            override fun onRegistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registered.set(false)
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) {
                registered.set(false)
            }

            override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                registered.set(false)
            }
        }
        activeListener = listener
        runCatching {
            mgr.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            activeListener = null
        }
    }

    fun stop() {
        val listener = activeListener ?: return
        activeListener = null
        registered.set(false)
        runCatching { nsdManager?.unregisterService(listener) }
    }

    companion object {
        const val SERVICE_TYPE = "_bako._tcp."
    }
}

/**
 * Discovers nearby `_bako._tcp.` devices on the LAN using Android [NsdManager], resolves IPv4/port,
 * and probes `GET /v1/peer/info` so users see live device name, SoC, and ready modalities.
 */
class NsdPeerDiscoverer(
    context: Context,
    private val localServerIdProvider: () -> String
) {
    private val appContext = context.applicationContext
    private val nsdManager: NsdManager? = appContext.getSystemService(NsdManager::class.java)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    private val peersByKey = ConcurrentHashMap<String, DiscoveredBakoPeer>()
    private val _peers = MutableStateFlow<List<DiscoveredBakoPeer>>(emptyList())
    val peers: StateFlow<List<DiscoveredBakoPeer>> = _peers.asStateFlow()

    private val _scanning = MutableStateFlow(false)
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    private var discoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    fun startDiscovery() {
        val mgr = nsdManager ?: return
        if (discoveryListener != null) return
        acquireMulticastLock()
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _scanning.value = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                if (!service.serviceType.contains("_bako._tcp")) return
                resolvePeer(mgr, service)
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                val removed = peersByKey.entries.removeIf { it.value.serviceName == service.serviceName }
                if (removed) publish()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _scanning.value = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _scanning.value = false
                stopDiscovery()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _scanning.value = false
            }
        }
        discoveryListener = listener
        runCatching {
            mgr.discoverServices(NsdPeerAdvertiser.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure {
            discoveryListener = null
            _scanning.value = false
            releaseMulticastLock()
        }
    }

    fun stopDiscovery() {
        val listener = discoveryListener
        discoveryListener = null
        _scanning.value = false
        if (listener != null) {
            runCatching { nsdManager?.stopServiceDiscovery(listener) }
        }
        releaseMulticastLock()
    }

    fun clear() {
        peersByKey.clear()
        publish()
    }

    private fun resolvePeer(mgr: NsdManager, service: NsdServiceInfo) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            runCatching {
                val cb = object : NsdManager.ServiceInfoCallback {
                    override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) = Unit
                    override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
                        val ipv4 = serviceInfo.hostAddresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                            ?.hostAddress ?: return
                        val port = serviceInfo.port
                        if (port <= 0) return
                        onResolved(serviceInfo.serviceName, ipv4, port, serviceInfo.attributes)
                        runCatching { mgr.unregisterServiceInfoCallback(this) }
                    }
                    override fun onServiceLost() = Unit
                    override fun onServiceInfoCallbackUnregistered() = Unit
                }
                mgr.registerServiceInfoCallback(service, resolveExecutor, cb)
            }
        } else {
            resolveExecutor.execute {
                runCatching {
                    @Suppress("DEPRECATION")
                    mgr.resolveService(service, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                        override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                            @Suppress("DEPRECATION")
                            val host = serviceInfo.host?.hostAddress ?: return
                            val port = serviceInfo.port
                            if (port <= 0) return
                            onResolved(serviceInfo.serviceName, host, port, serviceInfo.attributes)
                        }
                    })
                }
            }
        }
    }

    private fun onResolved(
        serviceName: String,
        host: String,
        port: Int,
        attributes: Map<String, ByteArray?>?
    ) {
        if (!BakoConnectUri.isAllowedPeerHost(host, "http")) return
        val txtId = attributes?.get("id")?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val selfId = localServerIdProvider()
        if (txtId.isNotEmpty() && txtId == selfId) return

        val txtName = attributes?.get("name")?.let { String(it, Charsets.UTF_8) }.orEmpty()
        val txtMods = attributes?.get("mods")?.let { String(it, Charsets.UTF_8) }
            ?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()

        scope.launch {
            val probed = RemoteBakoClient.probePeerInfo("http://$host:$port").getOrNull()
            val resolvedServerId = probed?.serverId?.takeIf { it.isNotBlank() } ?: txtId.ifBlank { "$host:$port" }
            if (resolvedServerId == selfId) return@launch
            val peer = DiscoveredBakoPeer(
                serviceName = serviceName,
                host = host,
                port = port,
                serverId = resolvedServerId,
                deviceName = probed?.deviceName?.takeIf { it.isNotBlank() }
                    ?: txtName.ifBlank { serviceName.removePrefix("Bako-") },
                soc = probed?.soc.orEmpty(),
                readyModelsCount = probed?.readyModelsCount ?: 0,
                modalities = probed?.modalities?.takeIf { it.isNotEmpty() } ?: txtMods,
                authRequired = probed?.authRequired ?: false
            )
            peersByKey[resolvedServerId] = peer
            publish()
        }
    }

    private fun publish() {
        _peers.value = peersByKey.values.sortedByDescending { it.discoveredAtMs }
    }

    private fun acquireMulticastLock() {
        runCatching {
            val wifi = appContext.getSystemService(WifiManager::class.java) ?: return
            val lock = multicastLock ?: wifi.createMulticastLock("Bako:NsdDiscovery").apply {
                setReferenceCounted(false)
                multicastLock = this
            }
            if (!lock.isHeld) lock.acquire()
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { if (it.isHeld) it.release() }
        }
    }
}
