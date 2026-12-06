package com.tiggy.bako.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.Nfc
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Smartphone
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.R
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.peer.BakoConnectUri
import com.tiggy.bako.peer.ComputeTarget
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.peer.DiscoveredBakoPeer
import com.tiggy.bako.peer.PeerPairingPhase
import com.tiggy.bako.peer.QrCodeBitmapGenerator
import com.tiggy.bako.peer.SavedRemotePeer

/** CompositionLocal allowing WorkspaceTopBar and Sidebar to open the Compute Target switcher sheet. */
val LocalOpenComputeTargetSheet = compositionLocalOf<(() -> Unit)?> { null }

/**
 * Quiet iOS-style bottom sheet letting Phone B switch between Local execution and any paired
 * remote Bako phone, discover nearby `_bako._tcp.` devices over mDNS with 1 tap, or paste a
 * `bako://connect?...` link / LAN address.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComputeTargetSheet(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val state by ComputeTargetManager.state.collectAsStateWithLifecycle()
    var manualInput by remember { mutableStateOf("") }
    var manualError by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        ComputeTargetManager.startNearbyDiscovery(context)
        onDispose { ComputeTargetManager.stopNearbyDiscovery() }
    }

    OmniSheet(onDismiss = onDismiss, title = tr(R.string.peer_sheet_title)) {
        Column(
            Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                tr(R.string.peer_sheet_subtitle),
                color = OmniColors.Muted,
                style = MaterialTheme.typography.bodySmall
            )

            // Active pairing progress / feedback banner
            when (val phase = state.pairingPhase) {
                is PeerPairingPhase.Requesting -> PairingStatusBanner(
                    busy = true,
                    text = tr(R.string.peer_pairing_requesting, phase.targetName)
                )
                is PeerPairingPhase.WaitingOwnerApproval -> PairingStatusBanner(
                    busy = true,
                    text = tr(R.string.peer_pairing_waiting_approval, phase.targetName)
                )
                is PeerPairingPhase.Connected -> PairingStatusBanner(
                    busy = false,
                    text = tr(R.string.peer_pairing_connected, phase.peer.deviceName),
                    positive = true
                )
                is PeerPairingPhase.Error -> PairingStatusBanner(
                    busy = false,
                    text = phase.message,
                    error = true
                )
                PeerPairingPhase.Idle -> Unit
            }

            // 1. Local device option
            SectionLabel(tr(R.string.peer_section_active))
            val isLocal = state.target is ComputeTarget.Local
            Surface(
                onClick = { ComputeTargetManager.selectLocal(context) },
                shape = RoundedCornerShape(14.dp),
                color = if (isLocal) OmniColors.Selected else OmniColors.Surface,
                border = BorderStroke(0.5.dp, if (isLocal) OmniColors.Accent else OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Icon(
                        Icons.Outlined.Smartphone,
                        contentDescription = null,
                        tint = if (isLocal) OmniColors.Accent else OmniColors.Muted,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr(R.string.peer_local_device),
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            tr(R.string.peer_local_device_desc),
                            color = OmniColors.Dim,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    if (isLocal) {
                        Icon(Icons.Outlined.Check, null, tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                    }
                }
            }

            // 2. Paired remote devices
            if (state.savedPeers.isNotEmpty()) {
                SectionLabel(tr(R.string.peer_section_saved))
                state.savedPeers.forEach { peer ->
                    val selected = (state.target as? ComputeTarget.Remote)?.peerId == peer.id
                    SavedPeerRow(
                        peer = peer,
                        selected = selected,
                        online = if (selected) state.activeRemoteOnline else null,
                        latencyMs = if (selected) state.activeRemoteLatencyMs else null,
                        error = if (selected) state.activeRemoteError else null,
                        onSelect = { ComputeTargetManager.selectRemotePeer(context, peer.id) },
                        onRefresh = { ComputeTargetManager.refreshActivePeer(context) },
                        onDelete = { ComputeTargetManager.removeSavedPeer(context, peer.id) }
                    )
                }
            }

            // 3. Nearby auto-discovered devices (mDNS _bako._tcp.)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel(tr(R.string.peer_section_nearby))
                if (state.scanningNearby) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(12.dp),
                        strokeWidth = 1.5.dp,
                        color = OmniColors.Muted
                    )
                }
            }
            if (state.discoveredPeers.isEmpty()) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        tr(R.string.peer_nearby_empty),
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            } else {
                state.discoveredPeers.forEach { nearby ->
                    NearbyPeerRow(
                        peer = nearby,
                        onConnect = {
                            ComputeTargetManager.connectAndPair(
                                context = context,
                                connectUri = BakoConnectUri(
                                    host = nearby.host,
                                    port = nearby.port,
                                    deviceName = nearby.deviceName,
                                    serverId = nearby.serverId
                                )
                            )
                        }
                    )
                }
            }

            // 4. Tap-to-pair / QR / Paste connect link
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SectionLabel(tr(R.string.peer_section_manual))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(Icons.Outlined.Nfc, null, tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                Text(
                    tr(R.string.peer_nfc_qr_hint),
                    color = OmniColors.Muted,
                    style = MaterialTheme.typography.bodySmall
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OmniTextField(
                    value = manualInput,
                    onValueChange = {
                        manualInput = it
                        manualError = null
                    },
                    label = tr(R.string.peer_manual_input_label),
                    placeholder = "bako://connect?... 或 192.168.1.x:11435",
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        val parsed = BakoConnectUri.parse(manualInput)
                        if (parsed == null) {
                            manualError = "无法解析地址（仅支持局域网 IP / bako://connect 口令）"
                        } else {
                            manualError = null
                            ComputeTargetManager.connectAndPair(context, parsed)
                            manualInput = ""
                        }
                    },
                    modifier = Modifier.heightIn(min = 48.dp)
                ) {
                    Text(tr(R.string.peer_connect_action))
                }
            }
            manualError?.let {
                Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall)
            }
            Spacer(Modifier.height(6.dp))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedPeerRow(
    peer: SavedRemotePeer,
    selected: Boolean,
    online: Boolean?,
    latencyMs: Long?,
    error: String?,
    onSelect: () -> Unit,
    onRefresh: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        onClick = onSelect,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) OmniColors.Selected else OmniColors.Surface,
        border = BorderStroke(0.5.dp, if (selected) OmniColors.Accent else OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            when {
                                online == true -> OmniColors.Success
                                online == false -> OmniColors.Danger
                                else -> OmniColors.Dim
                            }
                        )
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        peer.deviceName,
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val meta = buildList {
                        add(peer.baseUrl.removePrefix("http://").removePrefix("https://"))
                        if (peer.soc.isNotBlank()) add(peer.soc)
                        if (latencyMs != null) add("${latencyMs}ms")
                    }.joinToString(" · ")
                    Text(meta, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                }
                if (selected) {
                    IconButton(onClick = onRefresh, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Refresh, null, tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                    }
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Dim, modifier = Modifier.size(16.dp))
                }
            }
            if (peer.modalities.isNotEmpty()) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    peer.modalities.forEach { mod ->
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = OmniColors.Field,
                            border = BorderStroke(0.5.dp, OmniColors.Line)
                        ) {
                            Text(
                                localizedModalityChip(mod),
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
            }
            if (!error.isNullOrBlank()) {
                Text(error, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
private fun NearbyPeerRow(
    peer: DiscoveredBakoPeer,
    onConnect: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(Icons.Outlined.Devices, null, tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
            Column(Modifier.weight(1f)) {
                Text(peer.deviceName, color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                val info = buildList {
                    add("${peer.host}:${peer.port}")
                    if (peer.readyModelsCount > 0) add("${peer.readyModelsCount} 个就绪模型")
                }.joinToString(" · ")
                Text(info, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = onConnect) {
                Text(tr(R.string.peer_connect_action))
            }
        }
    }
}

@Composable
private fun PairingStatusBanner(
    busy: Boolean,
    text: String,
    positive: Boolean = false,
    error: Boolean = false
) {
    val tint = when {
        error -> OmniColors.Danger
        positive -> OmniColors.Success
        else -> OmniColors.Accent
    }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, tint.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = tint)
            }
            Text(text, color = tint, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/**
 * Host-side pairing section rendered inside LocalApiPanel when LAN API is running:
 * shows a crisp offline QR code (`bako://connect?...`), NFC HCE tap-to-pair status,
 * 1-tap pair-code refresh, and revocable authorized peers list.
 */
@Composable
fun LocalApiPeerShareSection() {
    val context = LocalContext.current
    val config by LocalApiServerController.config.collectAsStateWithLifecycle()
    val status by LocalApiServerController.status.collectAsStateWithLifecycle()
    val lanIps by LocalApiServerController.lanIps.collectAsStateWithLifecycle()
    val pairedPeers by LocalApiServerController.pairedPeers.collectAsStateWithLifecycle()
    val activeCode by LocalApiServerController.activePairCode.collectAsStateWithLifecycle()

    LaunchedEffect(status.running, config.allowLan) {
        if (status.running && config.allowLan) {
            LocalApiServerController.ensurePairCode(context)
        }
    }

    val connectUri = remember(status.running, status.port, config.allowLan, lanIps, activeCode) {
        LocalApiServerController.buildActiveConnectUri()
    }
    val qrBitmap = remember(connectUri) {
        connectUri?.let { QrCodeBitmapGenerator.renderImageBitmap(it.toUriString(), targetSizePx = 420) }
    }

    val copiedMsg = tr(R.string.common_copied)
    fun copyUri(text: String) {
        runCatching {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText("Bako Connect URI", text))
            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        SectionLabel(tr(R.string.peer_host_section_title))
        if (!status.running || !config.allowLan) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OmniColors.Field,
                border = BorderStroke(0.5.dp, OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    tr(R.string.peer_host_enable_lan_hint),
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(12.dp)
                )
            }
        } else {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = OmniColors.Surface,
                border = BorderStroke(0.5.dp, OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Outlined.Nfc, null, tint = OmniColors.Success, modifier = Modifier.size(16.dp))
                        Text(
                            tr(R.string.peer_host_ready_hint),
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    if (qrBitmap != null) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color.White,
                            border = BorderStroke(0.5.dp, OmniColors.Line)
                        ) {
                            Image(
                                bitmap = qrBitmap,
                                contentDescription = tr(R.string.peer_host_section_title),
                                contentScale = ContentScale.Fit,
                                modifier = Modifier.size(188.dp).padding(10.dp)
                            )
                        }
                    }
                    activeCode?.let { c ->
                        Text(
                            tr(R.string.peer_host_code_fmt, c.code),
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { LocalApiServerController.refreshPairCode(context) }) {
                            Icon(Icons.Outlined.Refresh, null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(tr(R.string.peer_host_refresh_code))
                        }
                        connectUri?.let { uri ->
                            TextButton(onClick = { copyUri(uri.toUriString()) }) {
                                Icon(Icons.Outlined.ContentCopy, null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(tr(R.string.peer_host_copy_link))
                            }
                        }
                    }
                }
            }
        }

        val activeAuthorized = pairedPeers.filterNot { it.revoked }
        if (activeAuthorized.isNotEmpty()) {
            SectionLabel(tr(R.string.peer_host_authorized_list, activeAuthorized.size))
            activeAuthorized.forEach { peer ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(peer.clientName, color = OmniColors.Ink, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
                            Text(
                                "${peer.token.take(14)}••••",
                                color = OmniColors.Dim,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                            )
                        }
                        TextButton(onClick = { LocalApiServerController.revokePeer(peer.peerId) }) {
                            Text(tr(R.string.peer_host_revoke), color = OmniColors.Danger)
                        }
                    }
                }
            }
        }
    }
}

private fun localizedModalityChip(modality: String): String = when (modality.lowercase()) {
    "chat" -> "对话"
    "decision" -> "决策"
    "image" -> "生图"
    "upscaler" -> "4×超分"
    "matting" -> "抠图"
    "music" -> "做歌"
    "video" -> "视频"
    "tts" -> "语音"
    "asr" -> "转写"
    "ocr" -> "扫描"
    "embedding" -> "向量"
    else -> modality
}
