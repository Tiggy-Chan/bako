package com.tiggy.bako.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.BuildConfig
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.agent.*
import com.tiggy.bako.gui.FlavorGuiBridge
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * Settings section for configuring the Omni Agent Harness and optional HTTPS external cloud LLM
 * orchestrators (keys encrypted via Android Keystore AES-256-GCM; all multimodal tools run locally).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable fun AgentSettingsContent(llmViewModel: LlmViewModel) {
    val context = LocalContext.current; val llmState by llmViewModel.state.collectAsStateWithLifecycle(); var editingProfile by remember { mutableStateOf<ExternalLlmProfile?>(null) }
    var editingMcp by remember { mutableStateOf<ExternalMcpServerConfig?>(null) }
    var remoteCodingCfg by remember { mutableStateOf(RemoteCodingBridge.loadConfig(context)) }
    var editingRemoteCoding by remember { mutableStateOf(false) }
    var guiEnabled by remember { mutableStateOf(BuildConfig.ENABLE_GUI_AUTOMATION && FlavorGuiBridge.isServiceEnabled(context)) }
    var guiPaused by remember { mutableStateOf(FlavorGuiBridge.isEmergencyStopped()) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(shape = RoundedCornerShape(14.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(tr(R.string.agent_harness_title), color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    Text(tr(R.string.agent_harness_subtitle), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                val fullToolList = OmniAgentTools.allToolSpecs(includeWorkspace = true, includeAppControl = true)
                Text(tr(R.string.agent_tools_count_fmt, fullToolList.size), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    fullToolList.forEach { tool ->
                        Surface(shape = RoundedCornerShape(8.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line)) {
                            Text(tool.name, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp))
                        }
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(tr(R.string.agent_external_providers_section), Modifier.weight(1f))
            TextButton(onClick = { editingProfile = ExternalLlmProfile(name = "", protocol = ExternalApiProtocol.Anthropic, baseUrl = "https://api.anthropic.com/v1", modelName = "claude-sonnet-4-5") }) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text(tr(R.string.agent_add_provider))
            }
        }
        Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, modifier = Modifier.fillMaxWidth()) {
            Text(tr(R.string.agent_external_privacy_note), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(12.dp))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            ExternalLlmProfile.Templates.forEach { tpl ->
                ComposerChip(label = "+ ${tpl.name}", onClick = { editingProfile = ExternalLlmProfile(name = tpl.name, protocol = tpl.protocol, baseUrl = tpl.baseUrl, modelName = tpl.modelName) })
            }
        }
        SectionLabel(tr(R.string.agent_active_brain_section))
        Surface(onClick = { llmViewModel.selectExternalProvider(null) }, shape = RoundedCornerShape(12.dp), color = if (llmState.activeExternalProviderId == null) OmniColors.AccentSoft else OmniColors.Surface,
            border = BorderStroke(width = if (llmState.activeExternalProviderId == null) 0.8.dp else 0.5.dp,
            color = if (llmState.activeExternalProviderId == null) OmniColors.Accent.copy(alpha = 0.45f) else OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(tr(R.string.agent_brain_local_title), color = if (llmState.activeExternalProviderId == null) OmniColors.Accent else OmniColors.Ink,
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                Text(tr(R.string.agent_brain_local_detail), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
            }
        }
        llmState.externalProviders.forEach { provider ->
            val selected = llmState.activeExternalProviderId == provider.id; val hasKey = EncryptedSecretStore.hasSecret(context, provider.id)
            Surface(onClick = { llmViewModel.selectExternalProvider(provider.id) }, shape = RoundedCornerShape(12.dp), color = if (selected) OmniColors.AccentSoft else OmniColors.Surface,
                border = BorderStroke(width = if (selected) 0.8.dp else 0.5.dp, color = if (selected) OmniColors.Accent.copy(alpha = 0.45f) else OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(provider.name, color = if (selected) OmniColors.Accent else OmniColors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${provider.protocol.displayName} · ${provider.modelName}", color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (hasKey) tr(R.string.agent_key_stored_encrypted) else tr(R.string.agent_key_missing), color = if (hasKey) OmniColors.Success else OmniColors.Warning,
                            style = MaterialTheme.typography.labelSmall)
                    }
                    IconButton(onClick = { editingProfile = provider }, modifier = Modifier.size(34.dp)) { Icon(Icons.Outlined.Key, tr(R.string.common_edit), tint = OmniColors.Muted, modifier = Modifier.size(18.dp)) }
                    IconButton(onClick = { llmViewModel.deleteExternalProvider(provider.id) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            SectionLabel("外部 HTTP MCP 服务 (${llmState.externalMcpServers.size})"); Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                editingMcp = ExternalMcpServerConfig(id = "mcp-${UUID.randomUUID().toString().take(8)}", name = "", url = "https://")
            }) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(4.dp)); Text("添加 MCP")
            }
        }
        if (llmState.externalMcpServers.isEmpty()) {
            Text("支持 Streamable HTTP MCP（远程需 https://）。", color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
        } else {
            llmState.externalMcpServers.forEach { srv ->
                Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(srv.name, color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(srv.url, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { editingMcp = srv }, modifier = Modifier.size(34.dp)) { Icon(Icons.Outlined.Key, tr(R.string.common_edit), tint = OmniColors.Muted, modifier = Modifier.size(18.dp)) }
                        IconButton(onClick = { llmViewModel.deleteExternalMcpServer(srv.id) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Danger, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
        SectionLabel("远程编码工作站（dsh / codex / pi）")
        Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(remoteCodingCfg.name.ifBlank { "工作站编码代理" }, color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
                        Text(
                            text = if (remoteCodingCfg.enabled && remoteCodingCfg.endpointUrl.isNotBlank()) {
                                "${remoteCodingCfg.protocol.uppercase()} · ${remoteCodingCfg.endpointUrl}"
                            } else {
                                "未连接 · 支持通过 HTTPS / 局域网 / Tailscale 桥接电脑端 dsh、codex 或 pi RPC"
                            },
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    OutlinedButton(onClick = { editingRemoteCoding = true }, shape = RoundedCornerShape(10.dp), contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp), modifier = Modifier.height(34.dp)) {
                        Text(if (remoteCodingCfg.endpointUrl.isNotBlank()) "配置" else "连接", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
        if (BuildConfig.ENABLE_GUI_AUTOMATION) {
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SectionLabel("手机 GUI 操控（可选无障碍）")
            Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = when {
                                    !guiEnabled -> "无障碍服务未开启（默认关闭）"
                                    guiPaused -> "无障碍操控已暂停"
                                    else -> "无障碍操控已就绪"
                                },
                                color = if (guiEnabled && !guiPaused) OmniColors.Success else OmniColors.Ink,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Medium
                            )
                            Text(
                                text = "仅本机模型可使用；每次读取与操作均需确认。恢复操控后使用的会话永久保留在本机，禁用外部工具；如需外部模型请新建对话。敏感或无法验证的界面整屏阻断，急停后须手动恢复（已提交的手势可能完成）。",
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                FlavorGuiBridge.openAccessibilitySettings(context)
                                guiEnabled = FlavorGuiBridge.isServiceEnabled(context)
                                guiPaused = FlavorGuiBridge.isEmergencyStopped()
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text(if (guiEnabled) "系统无障碍设置" else "前往授权开启", style = MaterialTheme.typography.labelMedium)
                        }
                        OutlinedButton(
                            onClick = {
                                guiEnabled = FlavorGuiBridge.isServiceEnabled(context)
                                guiPaused = FlavorGuiBridge.isEmergencyStopped()
                            },
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(34.dp)
                        ) {
                            Text("刷新状态", style = MaterialTheme.typography.labelMedium)
                        }
                        if (guiEnabled) {
                            OutlinedButton(
                                onClick = {
                                    if (guiPaused) FlavorGuiBridge.resumeAutomation() else FlavorGuiBridge.emergencyStop()
                                    guiPaused = FlavorGuiBridge.isEmergencyStopped()
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                                modifier = Modifier.height(34.dp)
                            ) {
                                Text(if (guiPaused) "恢复操控" else "急停", color = if (guiPaused) OmniColors.Ink else OmniColors.Danger,
                                    style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }
            }
        }
        if (llmState.discoveredSkills.isNotEmpty()) {
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line); SectionLabel("已加载 SKILL.md (${llmState.discoveredSkills.size})")
            llmState.discoveredSkills.forEach { sk ->
                Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(sk.name, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                        if (sk.description.isNotBlank()) { Text(sk.description, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
    }
    if (editingRemoteCoding) {
        RemoteCodingBridgeSheet(
            initial = remoteCodingCfg,
            hasExistingToken = RemoteCodingBridge.hasToken(context),
            onSave = { updated, token ->
                runCatching {
                    RemoteCodingBridge.saveConfig(context, updated, token)
                    remoteCodingCfg = RemoteCodingBridge.loadConfig(context)
                    editingRemoteCoding = false
                }.exceptionOrNull()?.message
            },
            onDismiss = { editingRemoteCoding = false }
        )
    }
    editingMcp?.let { initialMcp ->
        ExternalMcpEditorSheet(
            initial = initialMcp,
            onSave = { updated, token ->
                val err = llmViewModel.saveExternalMcpServer(updated, token)
                if (err == null) editingMcp = null
                err
            },
            onDismiss = { editingMcp = null }
        )
    }
    editingProfile?.let { initial ->
        ExternalProviderEditorSheet(
            initial = initial,
            hasExistingKey = EncryptedSecretStore.hasSecret(context, initial.id),
            onSave = { updated, rawKey ->
                val err = llmViewModel.saveExternalProvider(updated, rawKey)
                if (err == null) editingProfile = null
                err
            },
            onDismiss = { editingProfile = null }
        )
    }
}

@Composable private fun ExternalProviderEditorSheet(initial: ExternalLlmProfile, hasExistingKey: Boolean, onSave: (ExternalLlmProfile, String?) -> String?, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var protocol by remember(initial.id) { mutableStateOf(initial.protocol) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var modelName by remember(initial.id) { mutableStateOf(initial.modelName) }
    var apiKey by remember(initial.id) { mutableStateOf("") }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }
    var fetchedModels by remember(initial.id) { mutableStateOf<List<String>>(emptyList()) }
    var modelQuery by remember(initial.id) { mutableStateOf("") }
    var fetchingModels by remember(initial.id) { mutableStateOf(false) }
    var fetchInfo by remember(initial.id) { mutableStateOf<String?>(null) }

    fun fetchModelsNow() {
        val effectiveKey = apiKey.trim().ifBlank { if (hasExistingKey) EncryptedSecretStore.getSecret(context, initial.id) else "" }
        if (baseUrl.trim().isBlank()) { error = "请先填写 Base URL"; return }
        if (effectiveKey.isBlank()) { error = "请先填写 API Key 再拉取模型列表"; return }
        scope.launch {
            fetchingModels = true; error = null; fetchInfo = null
            runCatching { ExternalLlmClient.fetchAvailableModels(protocol, baseUrl.trim(), effectiveKey) }
                .onSuccess { list ->
                    fetchedModels = list
                    if (list.isEmpty()) {
                        fetchInfo = "接口未返回可用模型，可手动填写模型名称"
                    } else {
                        fetchInfo = "已获取 ${list.size} 个模型，点击即可选择"
                        if (modelName.isBlank()) modelName = list.first()
                    }
                }
                .onFailure { err ->
                    error = err.message ?: "获取模型列表失败"
                }
            fetchingModels = false
        }
    }

    OmniSheet(title = tr(R.string.agent_provider_sheet_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OmniTabs(
                items = ExternalApiProtocol.entries,
                selected = protocol,
                label = { when (it) { ExternalApiProtocol.Anthropic -> "Claude"; ExternalApiProtocol.OpenAiCompatible -> "OpenAI"; ExternalApiProtocol.Gemini -> "Gemini" } },
                onSelect = { next ->
                    protocol = next; fetchedModels = emptyList(); fetchInfo = null
                    if (baseUrl.isBlank() || baseUrl.contains("anthropic") || baseUrl.contains("openai") || baseUrl.contains("googleapis")) {
                        baseUrl = when (next) {
                            ExternalApiProtocol.Anthropic -> "https://api.anthropic.com/v1"; ExternalApiProtocol.OpenAiCompatible -> "https://api.openai.com/v1"
                            ExternalApiProtocol.Gemini -> "https://generativelanguage.googleapis.com/v1beta"
                        }
                    }
                }
            )
            OmniTextField(value = name, onValueChange = { name = it.take(48); error = null }, label = tr(R.string.agent_provider_name), placeholder = "DeepSeek / OpenAI / 中转站", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = baseUrl, onValueChange = { baseUrl = it.take(240); error = null }, label = tr(R.string.agent_provider_base_url),
                placeholder = "https://api.deepseek.com/v1", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = apiKey, onValueChange = { apiKey = it.take(256); error = null }, label = tr(R.string.agent_provider_api_key),
                placeholder = if (hasExistingKey) tr(R.string.agent_provider_key_keep_hint) else "sk-...", modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmniTextField(
                    value = modelName,
                    onValueChange = { modelName = it.take(120); error = null },
                    label = tr(R.string.agent_provider_model),
                    placeholder = "deepseek-chat / deepseek-reasoner",
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(
                    onClick = { fetchModelsNow() },
                    enabled = !fetchingModels,
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier.padding(top = 6.dp).height(46.dp)
                ) {
                    if (fetchingModels) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = OmniColors.Accent)
                    } else {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("获取模型", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            fetchInfo?.let { Text(it, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall) }
            if (fetchedModels.isNotEmpty()) {
                val filtered = remember(fetchedModels, modelQuery) {
                    val q = modelQuery.trim()
                    if (q.isEmpty()) fetchedModels else fetchedModels.filter { it.contains(q, ignoreCase = true) }
                }
                if (fetchedModels.size > 6) {
                    OmniTextField(
                        value = modelQuery,
                        onValueChange = { modelQuery = it.take(64) },
                        label = "筛选模型 (${filtered.size}/${fetchedModels.size})",
                        placeholder = "输入关键字如 deepseek / claude / gpt…",
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 180.dp)
                ) {
                    LazyColumn(Modifier.fillMaxWidth()) {
                        items(filtered, key = { it }) { id ->
                            val isSelected = modelName.equals(id, ignoreCase = false)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { modelName = id; error = null }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = id,
                                    color = if (isSelected) OmniColors.Accent else OmniColors.Ink,
                                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                if (isSelected) {
                                    Icon(Icons.Outlined.Check, contentDescription = null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp))
                                }
                            }
                            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line.copy(alpha = 0.6f))
                        }
                    }
                }
            }
            error?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall) }
            Button(
                onClick = {
                    val keyToSave = apiKey.trim().takeIf { it.isNotEmpty() }
                    val cleanUrl = ExternalLlmClient.normalizeBaseUrl(protocol, baseUrl.trim())
                    val err = onSave(initial.copy(name = name.trim(), protocol = protocol, baseUrl = cleanUrl, modelName = modelName.trim(), enabled = true), keyToSave); error = err
                },
                shape = RoundedCornerShape(12.dp),
                colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Accent, contentColor = OmniColors.OnAccent),
                modifier = Modifier.fillMaxWidth().heightIn(min = 46.dp)
            ) {
                Text(tr(R.string.common_save))
            }
        }
    }
}

@Composable private fun ExternalMcpEditorSheet(initial: ExternalMcpServerConfig, onSave: (ExternalMcpServerConfig, String?) -> String?, onDismiss: () -> Unit) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }; var url by remember(initial.id) { mutableStateOf(initial.url) }
    var token by remember(initial.id) { mutableStateOf("") }; var error by remember(initial.id) { mutableStateOf<String?>(null) }
    OmniSheet(title = "外部 MCP 服务配置", onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OmniTextField(value = name, onValueChange = { name = it }, label = "服务名称（如 github / local-tools）", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = url, onValueChange = { url = it }, label = "Streamable HTTP URL（https:// 或 127.0.0.1）", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = token, onValueChange = { token = it }, label = "Bearer Token（可选，Android Keystore 加密存储）", modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(tr(R.string.common_cancel)) }; Spacer(Modifier.width(8.dp))
                Button(onClick = { val updated = initial.copy(name = name.trim(), url = url.trim(), enabled = true); error = onSave(updated, token.takeIf { it.isNotBlank() }) },
                    colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Accent, contentColor = OmniColors.OnAccent)) {
                    Text(tr(R.string.common_save))
                }
            }
        }
    }
}

@Composable private fun RemoteCodingBridgeSheet(
    initial: RemoteCodingBridgeConfig,
    hasExistingToken: Boolean,
    onSave: (RemoteCodingBridgeConfig, String?) -> String?,
    onDismiss: () -> Unit
) {
    var enabled by remember { mutableStateOf(initial.enabled) }
    var name by remember { mutableStateOf(initial.name) }
    var endpointUrl by remember { mutableStateOf(initial.endpointUrl) }
    var protocol by remember { mutableStateOf(initial.protocol) }
    var defaultCwd by remember { mutableStateOf(initial.defaultCwd) }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    OmniSheet(title = "远程编码工作站桥接", onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("启用远程编码工具（remote_coding_exec）", color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                Switch(checked = enabled, onCheckedChange = { enabled = it })
            }
            OmniTabs(
                items = listOf("jsonrpc", "mcp"),
                selected = protocol,
                label = { if (it == "mcp") "MCP HTTP" else "JSON-RPC (dsh/codex/pi)" },
                onSelect = { protocol = it }
            )
            OmniTextField(value = name, onValueChange = { name = it.take(48) }, label = "工作站名称", placeholder = "Workstation Coding Agent", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = endpointUrl, onValueChange = { endpointUrl = it.take(256); error = null }, label = "服务地址（HTTPS / 局域网 / Tailscale）", placeholder = "http://100.x.y.z:8787/rpc", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = defaultCwd, onValueChange = { defaultCwd = it.take(200) }, label = "默认工作目录（可选）", placeholder = "~/projects/app", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = token, onValueChange = { token = it.take(256) }, label = "Bearer Token（Keystore 加密保存）", placeholder = if (hasExistingToken) "已加密保存，留空保持不变" else "可选认证令牌", modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(tr(R.string.common_cancel)) }; Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val updated = initial.copy(
                            enabled = enabled,
                            name = name.trim().ifBlank { "Workstation Coding Agent" },
                            endpointUrl = endpointUrl.trim(),
                            protocol = protocol,
                            defaultCwd = defaultCwd.trim()
                        )
                        error = onSave(updated, token.takeIf { it.isNotBlank() })
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Accent, contentColor = OmniColors.OnAccent)
                ) {
                    Text(tr(R.string.common_save))
                }
            }
        }
    }
}
