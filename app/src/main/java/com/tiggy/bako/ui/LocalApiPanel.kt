package com.tiggy.bako.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.R
import com.tiggy.bako.api.LocalApiConfig
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.engine.LocalApiModelInfo
import com.tiggy.bako.engine.LocalMultimodalRuntime
import com.tiggy.bako.engine.ModelEffortOption
import com.tiggy.bako.engine.ReasoningEffort
import androidx.compose.foundation.background
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class ApiSnippetTab { Mcp, ClaudeCode, OpenAiCurl, MultimodalCurl }

/**
 * Settings section for configuring and running the on-device Local API Inference Server
 * (OpenAI + Anthropic `/v1/messages` + all local modalities behind mandatory Token auth).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LocalApiSettingsContent() {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    LaunchedEffect(Unit) {
        LocalApiServerController.ensureInitialized(context)
    }
    val config by LocalApiServerController.config.collectAsStateWithLifecycle()
    val status by LocalApiServerController.status.collectAsStateWithLifecycle()
    val lanIps by LocalApiServerController.lanIps.collectAsStateWithLifecycle()

    var readyModels by remember { mutableStateOf<List<LocalApiModelInfo>>(emptyList()) }
    LaunchedEffect(status.running) {
        readyModels = withContext(Dispatchers.IO) {
            runCatching { LocalMultimodalRuntime.get(context).listReadyModels() }.getOrDefault(emptyList())
        }
    }

    var portText by remember(config.port) { mutableStateOf(config.port.toString()) }
    var portError by remember { mutableStateOf<String?>(null) }
    var snippetTab by remember { mutableStateOf(ApiSnippetTab.Mcp) }

    val copiedMsg = tr(R.string.common_copied)
    fun copyText(label: String, text: String) {
        runCatching {
            val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cb.setPrimaryClip(ClipData.newPlainText(label, text))
            Toast.makeText(context, copiedMsg, Toast.LENGTH_SHORT).show()
        }
    }

    val displayHost = if (config.allowLan) lanIps.firstOrNull() ?: "127.0.0.1" else "127.0.0.1"
    val baseUrl = "http://$displayHost:${status.port}"
    val chatModels = readyModels.filter { it.modality == "chat" }
    val activeDefaultModel = config.defaultChatModelId.takeIf { id -> chatModels.any { it.id == id } }
        ?: chatModels.firstOrNull()?.id
        ?: "inkling2-mini"

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // Server power & status card
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = OmniColors.Surface,
            border = BorderStroke(0.5.dp, OmniColors.Line),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(if (status.running) OmniColors.Success else OmniColors.Dim)
                    )
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr(R.string.local_api_title),
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            if (status.running) {
                                tr(R.string.local_api_status_running, baseUrl, status.totalRequests)
                            } else {
                                tr(R.string.local_api_status_stopped)
                            },
                            color = if (status.running) OmniColors.Success else OmniColors.Muted,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = status.running,
                        onCheckedChange = { enable ->
                            if (enable) LocalApiServerController.start(context)
                            else LocalApiServerController.stop(context)
                        }
                    )
                }
                Text(
                    tr(R.string.local_api_subtitle),
                    color = OmniColors.Muted,
                    style = MaterialTheme.typography.bodySmall
                )
                status.error?.let { err ->
                    Text(err, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Network & Security controls
        SectionLabel(tr(R.string.local_api_sec_network))
        SettingRow(
            title = tr(R.string.local_api_allow_lan),
            detail = if (config.allowLan) {
                tr(R.string.local_api_lan_on_detail, lanIps.joinToString(", ").ifBlank { "0.0.0.0" })
            } else {
                tr(R.string.local_api_lan_off_detail)
            },
            trailing = {
                Switch(
                    checked = config.allowLan,
                    onCheckedChange = { allow ->
                        LocalApiServerController.updateConfig(context) { it.copy(allowLan = allow) }
                    }
                )
            }
        )
        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
        SettingRow(
            title = tr(R.string.local_api_require_auth),
            detail = if (config.requireAuth) {
                tr(R.string.local_api_require_auth_on_detail)
            } else {
                tr(R.string.local_api_require_auth_off_detail)
            },
            trailing = {
                Switch(
                    checked = config.requireAuth,
                    onCheckedChange = { require ->
                        LocalApiServerController.updateConfig(context) { it.copy(requireAuth = require) }
                    }
                )
            }
        )
        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)

        val portRangeErr = tr(R.string.settings_int_range_error, LocalApiConfig.MIN_PORT, LocalApiConfig.MAX_PORT)
        val applyPort = {
            val p = portText.trim().toIntOrNull()
            if (p == null || p !in LocalApiConfig.MIN_PORT..LocalApiConfig.MAX_PORT) {
                portError = portRangeErr
            } else {
                portError = null
                LocalApiServerController.updateConfig(context) { it.copy(port = p) }
                focusManager.clearFocus()
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OmniTextField(
                value = portText,
                onValueChange = {
                    portText = it.filter(Char::isDigit).take(5)
                    portError = null
                },
                label = tr(R.string.local_api_port_label),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { applyPort() }),
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = applyPort, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(tr(R.string.common_apply))
            }
        }
        portError?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall) }

        // Optional API Token (shown only when API key auth is enabled)
        if (config.requireAuth) {
            val maskedToken = remember(config.apiToken) {
                val t = config.apiToken
                if (t.length <= 12) "••••••••" else "${t.take(9)}••••••${t.takeLast(4)}"
            }
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OmniColors.Field,
                border = BorderStroke(0.5.dp, OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(tr(R.string.local_api_token_label), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                        Text(
                            maskedToken,
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    IconButton(onClick = { copyText("API Token", config.apiToken) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.ContentCopy, tr(R.string.common_copy), tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { LocalApiServerController.rotateToken(context) }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Outlined.Refresh, tr(R.string.local_api_rotate_token), tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        // Peer-to-peer Bako sharing (NFC HCE tap-to-pair + offline QR + revocable peer tokens)
        LocalApiPeerShareSection()

        // Default Chat Model selector for Anthropic / OpenAI clients
        val activeModelInfo = chatModels.firstOrNull { it.id == activeDefaultModel }
        val activeCaps = activeModelInfo?.capabilityProfile
        if (chatModels.isNotEmpty()) {
            SectionLabel(tr(R.string.local_api_default_model))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                chatModels.forEach { m ->
                    ComposerChip(
                        label = m.name,
                        onClick = { LocalApiServerController.updateConfig(context) { it.copy(defaultChatModelId = m.id) } },
                        selected = activeDefaultModel == m.id
                    )
                }
            }
            val modelMetaLine = buildList {
                activeCaps?.formatContextShort()?.let { add("$it ctx") }
                activeCaps?.effortOptions?.takeIf { it.isNotEmpty() }?.let { opts ->
                    add(opts.joinToString(" / ") { it.label })
                }
            }.joinToString(" · ")
            if (modelMetaLine.isNotBlank()) {
                Text(
                    modelMetaLine,
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }

        // Default Reasoning Effort selector driven by the active model's native English tier names
        SectionLabel(tr(R.string.local_api_default_effort))
        val effortOptions = activeCaps?.effortOptions?.takeIf { it.isNotEmpty() } ?: listOf(
            ModelEffortOption(ReasoningEffort.Off, "off"),
            ModelEffortOption(ReasoningEffort.Low, "low"),
            ModelEffortOption(ReasoningEffort.Medium, "medium"),
            ModelEffortOption(ReasoningEffort.High, "high"),
            ModelEffortOption(ReasoningEffort.XHigh, "xhigh")
        )
        val selectedEffort = activeCaps?.normalize(config.defaultReasoningEffort) ?: config.defaultReasoningEffort
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            effortOptions.forEach { opt ->
                ComposerChip(
                    label = opt.label,
                    onClick = {
                        LocalApiServerController.updateConfig(context) { it.copy(defaultReasoningEffort = opt.effort) }
                    },
                    selected = selectedEffort == opt.effort
                )
            }
        }
        Text(
            tr(R.string.local_api_default_effort_hint),
            color = OmniColors.Dim,
            style = MaterialTheme.typography.bodySmall
        )

        // Live available local modalities summary
        SectionLabel(tr(R.string.local_api_modalities_ready, readyModels.size))
        if (readyModels.isEmpty()) {
            Text(tr(R.string.local_api_no_models_hint), color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
        } else {
            val grouped = remember(readyModels) { readyModels.groupBy { it.modality } }
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                grouped.forEach { (modality, list) ->
                    val modLabel = when (modality) {
                        "chat" -> tr(R.string.nav_chat)
                        "embedding" -> tr(R.string.local_api_mod_embedding)
                        "tts" -> tr(R.string.nav_voice)
                        "asr" -> tr(R.string.nav_transcribe)
                        "ocr" -> tr(R.string.nav_ocr)
                        "image" -> tr(R.string.nav_image)
                        "upscaler" -> tr(R.string.local_api_mod_upscaler)
                        "matting" -> tr(R.string.local_api_mod_matting)
                        "music" -> tr(R.string.nav_music)
                        "video" -> tr(R.string.nav_video)
                        "decision" -> tr(R.string.nav_decision)
                        else -> modality
                    }
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line)
                    ) {
                        Text(
                            "$modLabel (${list.size})",
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }
        }

        // Copyable client connection snippets (Claude Code + OpenAI + All Modalities)
        SectionLabel(tr(R.string.local_api_connect_guide))
        val snippetLabels = mapOf(
            ApiSnippetTab.Mcp to "MCP",
            ApiSnippetTab.ClaudeCode to "Claude Code",
            ApiSnippetTab.OpenAiCurl to "OpenAI",
            ApiSnippetTab.MultimodalCurl to tr(R.string.local_api_tab_multimodal)
        )
        OmniTabs(
            items = ApiSnippetTab.entries,
            selected = snippetTab,
            label = { snippetLabels[it] ?: it.name },
            onSelect = { snippetTab = it }
        )
        val snippetText = when (snippetTab) {
            ApiSnippetTab.Mcp -> buildString {
                if (!config.allowLan) {
                    append("# USB forward:\n")
                    append("adb forward tcp:${status.port} tcp:${status.port}\n\n")
                }
                val authArg = if (config.requireAuth) " --header \"Authorization: Bearer ${config.apiToken}\"" else ""
                append("# Claude Code (Streamable HTTP MCP):\n")
                append("claude mcp add --transport http bako $baseUrl/mcp$authArg\n\n")
                append("# Codex CLI:\n")
                append("codex mcp add bako --url $baseUrl/mcp\n\n")
                append("# pi / dsh-Go:\n")
                append("{\"mcpServers\":{\"bako\":{\"type\":\"http\",\"url\":\"$baseUrl/mcp\"}}}")
            }
            ApiSnippetTab.ClaudeCode -> buildString {
                if (!config.allowLan) {
                    append("# USB port forward from Mac/PC:\n")
                    append("adb forward tcp:${status.port} tcp:${status.port}\n\n")
                }
                append("ANTHROPIC_BASE_URL=$baseUrl \\\n")
                append("ANTHROPIC_AUTH_TOKEN=${if (config.requireAuth) config.apiToken else "local"} \\\n")
                append("ANTHROPIC_MODEL=$activeDefaultModel \\\n")
                append("claude")
            }
            ApiSnippetTab.OpenAiCurl -> buildString {
                append("curl $baseUrl/v1/chat/completions \\\n")
                if (config.requireAuth) {
                    append("  -H \"Authorization: Bearer ${config.apiToken}\" \\\n")
                }
                append("  -H \"Content-Type: application/json\" \\\n")
                append("  -d '{\"model\":\"$activeDefaultModel\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"Hello\"}]}'")
            }
            ApiSnippetTab.MultimodalCurl -> buildString {
                append("# Models:  GET  $baseUrl/v1/models\n")
                append("# TTS:     POST $baseUrl/v1/audio/speech\n")
                append("# ASR:     POST $baseUrl/v1/audio/transcriptions\n")
                append("# OCR:     POST $baseUrl/v1/ocr\n")
                append("# Image:   POST $baseUrl/v1/images/generations\n")
                append("# Upscale: POST $baseUrl/v1/images/upscale\n")
                append("# Cutout:  POST $baseUrl/v1/images/cutout\n")
                append("# Music:   POST $baseUrl/v1/audio/music\n")
                append("# Video:   POST $baseUrl/v1/videos/generations\n")
                append("# RAG:     POST $baseUrl/v1/knowledge/search")
            }
        }
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = OmniColors.Field,
            border = BorderStroke(0.5.dp, OmniColors.Line),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    snippetText,
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { copyText("Local API Snippet", snippetText) }) {
                        Icon(Icons.Outlined.ContentCopy, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(tr(R.string.common_copy))
                    }
                }
            }
        }

        // Real live request log
        if (status.recentLogs.isNotEmpty()) {
            SectionLabel(tr(R.string.local_api_recent_requests))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = OmniColors.Surface,
                border = BorderStroke(0.5.dp, OmniColors.Line),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    status.recentLogs.take(12).forEach { log ->
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                "${log.statusCode}",
                                color = if (log.statusCode in 200..299) OmniColors.Success else OmniColors.Danger,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                "${log.method} ${log.path}",
                                color = OmniColors.Ink,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                "${log.durationMs}ms",
                                color = OmniColors.Dim,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
