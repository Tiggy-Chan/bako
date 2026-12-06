package com.tiggy.bako.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.agent.EncryptedSecretStore
import com.tiggy.bako.agent.ExternalApiProtocol
import com.tiggy.bako.agent.ExternalLlmProfile
import com.tiggy.bako.agent.ExternalMcpServerConfig
import com.tiggy.bako.agent.OmniAgentTools
import java.util.UUID

/**
 * Settings section for configuring the Omni Agent Harness and optional HTTPS external cloud LLM
 * orchestrators (keys encrypted via Android Keystore AES-256-GCM; all multimodal tools run locally).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AgentSettingsContent(llmViewModel: LlmViewModel) {
    val context = LocalContext.current
    val llmState by llmViewModel.state.collectAsStateWithLifecycle()
    var editingProfile by remember { mutableStateOf<ExternalLlmProfile?>(null) }
    var editingMcp by remember { mutableStateOf<ExternalMcpServerConfig?>(null) }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = OmniColors.Surface,
            border = BorderStroke(0.5.dp, OmniColors.Line),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            tr(R.string.agent_harness_title),
                            color = OmniColors.Ink,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(
                            tr(R.string.agent_harness_subtitle),
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                    Switch(
                        checked = llmState.agentModeEnabled,
                        onCheckedChange = llmViewModel::setAgentModeEnabled
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                Text(
                    tr(R.string.agent_tools_count_fmt, OmniAgentTools.AllToolSpecs.size),
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OmniAgentTools.AllToolSpecs.forEach { tool ->
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = OmniColors.Field,
                            border = BorderStroke(0.5.dp, OmniColors.Line)
                        ) {
                            Text(
                                tool.name,
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                            )
                        }
                    }
                }
            }
        }

        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            SectionLabel(tr(R.string.agent_external_providers_section), Modifier.weight(1f))
            TextButton(
                onClick = {
                    editingProfile = ExternalLlmProfile(
                        name = "",
                        protocol = ExternalApiProtocol.Anthropic,
                        baseUrl = "https://api.anthropic.com/v1",
                        modelName = "claude-sonnet-4-5"
                    )
                }
            ) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(tr(R.string.agent_add_provider))
            }
        }

        Surface(
            shape = RoundedCornerShape(12.dp),
            color = OmniColors.Field,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                tr(R.string.agent_external_privacy_note),
                color = OmniColors.Muted,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp)
            )
        }

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            ExternalLlmProfile.Templates.forEach { tpl ->
                ComposerChip(
                    label = "+ ${tpl.name}",
                    onClick = {
                        editingProfile = ExternalLlmProfile(
                            name = tpl.name,
                            protocol = tpl.protocol,
                            baseUrl = tpl.baseUrl,
                            modelName = tpl.modelName
                        )
                    }
                )
            }
        }

        SectionLabel(tr(R.string.agent_active_brain_section))
        Surface(
            onClick = { llmViewModel.selectExternalProvider(null) },
            shape = RoundedCornerShape(12.dp),
            color = if (llmState.activeExternalProviderId == null) OmniColors.AccentSoft else OmniColors.Surface,
            border = BorderStroke(
                width = if (llmState.activeExternalProviderId == null) 0.8.dp else 0.5.dp,
                color = if (llmState.activeExternalProviderId == null) OmniColors.Accent.copy(alpha = 0.45f) else OmniColors.Line
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    tr(R.string.agent_brain_local_title),
                    color = if (llmState.activeExternalProviderId == null) OmniColors.Accent else OmniColors.Ink,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium
                )
                Text(
                    tr(R.string.agent_brain_local_detail),
                    color = OmniColors.Muted,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        llmState.externalProviders.forEach { provider ->
            val selected = llmState.activeExternalProviderId == provider.id
            val hasKey = EncryptedSecretStore.hasSecret(context, provider.id)
            Surface(
                onClick = { llmViewModel.selectExternalProvider(provider.id) },
                shape = RoundedCornerShape(12.dp),
                color = if (selected) OmniColors.AccentSoft else OmniColors.Surface,
                border = BorderStroke(
                    width = if (selected) 0.8.dp else 0.5.dp,
                    color = if (selected) OmniColors.Accent.copy(alpha = 0.45f) else OmniColors.Line
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            provider.name,
                            color = if (selected) OmniColors.Accent else OmniColors.Ink,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            "${provider.protocol.displayName} · ${provider.modelName}",
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            if (hasKey) tr(R.string.agent_key_stored_encrypted) else tr(R.string.agent_key_missing),
                            color = if (hasKey) OmniColors.Success else OmniColors.Warning,
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                    IconButton(onClick = { editingProfile = provider }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.Key, tr(R.string.common_edit), tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = { llmViewModel.deleteExternalProvider(provider.id) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Danger, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }

        HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            SectionLabel("外部 HTTP MCP 服务 (${llmState.externalMcpServers.size})")
            Spacer(Modifier.weight(1f))
            TextButton(onClick = {
                editingMcp = ExternalMcpServerConfig(
                    id = "mcp-${UUID.randomUUID().toString().take(8)}",
                    name = "",
                    url = "https://"
                )
            }) {
                Icon(Icons.Outlined.Add, null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("添加 MCP")
            }
        }
        if (llmState.externalMcpServers.isEmpty()) {
            Text(
                "支持连接标准 Streamable HTTP MCP 服务（远程须 https://，局域网/回环支持 http://），自动合并到 Agent 工具链。",
                color = OmniColors.Dim,
                style = MaterialTheme.typography.bodySmall
            )
        } else {
            llmState.externalMcpServers.forEach { srv ->
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = OmniColors.Surface,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(srv.name, color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(srv.url, color = OmniColors.Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        IconButton(onClick = { editingMcp = srv }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Outlined.Key, tr(R.string.common_edit), tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                        }
                        IconButton(onClick = { llmViewModel.deleteExternalMcpServer(srv.id) }, modifier = Modifier.size(34.dp)) {
                            Icon(Icons.Outlined.DeleteOutline, tr(R.string.common_delete), tint = OmniColors.Danger, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        if (llmState.discoveredSkills.isNotEmpty()) {
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SectionLabel("已加载 SKILL.md (${llmState.discoveredSkills.size})")
            llmState.discoveredSkills.forEach { sk ->
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = OmniColors.Field,
                    border = BorderStroke(0.5.dp, OmniColors.Line),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(sk.name, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Medium)
                        if (sk.description.isNotBlank()) {
                            Text(sk.description, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(8.dp))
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

@Composable
private fun ExternalProviderEditorSheet(
    initial: ExternalLlmProfile,
    hasExistingKey: Boolean,
    onSave: (ExternalLlmProfile, String?) -> String?,
    onDismiss: () -> Unit
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var protocol by remember(initial.id) { mutableStateOf(initial.protocol) }
    var baseUrl by remember(initial.id) { mutableStateOf(initial.baseUrl) }
    var modelName by remember(initial.id) { mutableStateOf(initial.modelName) }
    var apiKey by remember(initial.id) { mutableStateOf("") }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }

    OmniSheet(title = tr(R.string.agent_provider_sheet_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OmniTabs(
                items = ExternalApiProtocol.entries,
                selected = protocol,
                label = {
                    when (it) {
                        ExternalApiProtocol.Anthropic -> "Claude"
                        ExternalApiProtocol.OpenAiCompatible -> "OpenAI"
                        ExternalApiProtocol.Gemini -> "Gemini"
                    }
                },
                onSelect = { next ->
                    protocol = next
                    if (baseUrl.isBlank() || baseUrl.contains("anthropic") || baseUrl.contains("openai") || baseUrl.contains("googleapis")) {
                        baseUrl = when (next) {
                            ExternalApiProtocol.Anthropic -> "https://api.anthropic.com/v1"
                            ExternalApiProtocol.OpenAiCompatible -> "https://api.openai.com/v1"
                            ExternalApiProtocol.Gemini -> "https://generativelanguage.googleapis.com/v1beta"
                        }
                    }
                }
            )
            OmniTextField(
                value = name,
                onValueChange = { name = it.take(48); error = null },
                label = tr(R.string.agent_provider_name),
                placeholder = "Anthropic Claude",
                modifier = Modifier.fillMaxWidth()
            )
            OmniTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it.take(240); error = null },
                label = tr(R.string.agent_provider_base_url),
                placeholder = "https://api.anthropic.com/v1",
                modifier = Modifier.fillMaxWidth()
            )
            OmniTextField(
                value = modelName,
                onValueChange = { modelName = it.take(120); error = null },
                label = tr(R.string.agent_provider_model),
                placeholder = "claude-sonnet-4-5",
                modifier = Modifier.fillMaxWidth()
            )
            OmniTextField(
                value = apiKey,
                onValueChange = { apiKey = it.take(256); error = null },
                label = tr(R.string.agent_provider_api_key),
                placeholder = if (hasExistingKey) tr(R.string.agent_provider_key_keep_hint) else "sk-...",
                modifier = Modifier.fillMaxWidth()
            )
            error?.let {
                Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = {
                    val keyToSave = apiKey.trim().takeIf { it.isNotEmpty() }
                    val err = onSave(
                        initial.copy(
                            name = name.trim(),
                            protocol = protocol,
                            baseUrl = baseUrl.trim(),
                            modelName = modelName.trim(),
                            enabled = true
                        ),
                        keyToSave
                    )
                    error = err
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

@Composable
private fun ExternalMcpEditorSheet(
    initial: ExternalMcpServerConfig,
    onSave: (ExternalMcpServerConfig, String?) -> String?,
    onDismiss: () -> Unit
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var url by remember(initial.id) { mutableStateOf(initial.url) }
    var token by remember(initial.id) { mutableStateOf("") }
    var error by remember(initial.id) { mutableStateOf<String?>(null) }

    OmniSheet(title = "外部 MCP 服务配置", onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            OmniTextField(value = name, onValueChange = { name = it }, label = "服务名称（如 github / local-tools）", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = url, onValueChange = { url = it }, label = "Streamable HTTP URL（https:// 或 127.0.0.1）", modifier = Modifier.fillMaxWidth())
            OmniTextField(value = token, onValueChange = { token = it }, label = "Bearer Token（可选，Android Keystore 加密存储）", modifier = Modifier.fillMaxWidth())
            error?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall) }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(tr(R.string.common_cancel)) }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        val updated = initial.copy(name = name.trim(), url = url.trim(), enabled = true)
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
