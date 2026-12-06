package com.tiggy.bako.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Call
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.io.File
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.KnowledgeBaseViewModel
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmUiState
import com.tiggy.bako.LlmUsage
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.TranscribeViewModel
import com.tiggy.bako.agent.AgentApprovalRequest
import com.tiggy.bako.agent.AgentArtifact
import com.tiggy.bako.agent.AgentArtifactKind
import com.tiggy.bako.agent.AgentToolTrace
import com.tiggy.bako.agent.AgentWorkspaceManager
import com.tiggy.bako.agent.WorkspaceFileOps
import com.tiggy.bako.data.ExtractedDocument
import com.tiggy.bako.data.KnowledgeBaseSummary
import com.tiggy.bako.data.LlmCitation
import com.tiggy.bako.data.LlmConversation
import com.tiggy.bako.data.LlmMessage
import com.tiggy.bako.data.LlmMessageStatus
import com.tiggy.bako.engine.DocumentQuickAction
import com.tiggy.bako.engine.ModelCapabilityProfile
import com.tiggy.bako.engine.ReasoningEffort
import com.tiggy.bako.engine.DocumentSummaryStage
import com.tiggy.bako.engine.ExportFormatters
import com.tiggy.bako.engine.MediaExportBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@Composable
fun LlmChatScreen(
    viewModel: LlmViewModel,
    kbViewModel: KnowledgeBaseViewModel,
    speechViewModel: SpeechViewModel? = null,
    transcribeViewModel: TranscribeViewModel? = null,
    onMenu: (() -> Unit)?,
    onModels: () -> Unit,
    onManageKnowledgeBases: () -> Unit,
    onPreviewImage: (String) -> Unit = {},
    onOpenSettings: () -> Unit = {}
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val kbState by kbViewModel.state.collectAsStateWithLifecycle()
    val speechState = speechViewModel?.state?.collectAsStateWithLifecycle()?.value
    val asrState = transcribeViewModel?.state?.collectAsStateWithLifecycle()?.value
    var picking by remember { mutableStateOf(false) }
    var pickingKb by remember { mutableStateOf(false) }
    var pickingAgent by remember { mutableStateOf(false) }
    var editingSystemPrompt by remember { mutableStateOf(false) }
    var showExportMenu by remember { mutableStateOf(false) }
    var showLiveCall by remember { mutableStateOf(false) }
    var dictatingBusy by remember { mutableStateOf(false) }
    var previewingArtifact by remember { mutableStateOf<AgentArtifact?>(null) }
    var showPetPicker by remember { mutableStateOf(false) }
    var showPetSettings by remember { mutableStateOf(false) }
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val exportShareTitle = tr(R.string.export_share_title)
    val exportFailedFmt = tr(R.string.export_failed_fmt, "%s")
    val conversation = state.conversation
    val selectedModel = state.selectedModelChoice
    val localModelName = selectedModel?.name ?: if (conversation?.modelId.isNullOrBlank()) tr(R.string.chat_models_sheet_title) else tr(R.string.chat_no_model)
    val activeExternal = state.activeExternalProvider
    val modelName = when {
        activeExternal != null -> tr(R.string.agent_cloud_header_fmt, activeExternal.name)
        state.agentModeEnabled -> tr(R.string.agent_local_header_fmt, localModelName)
        else -> localModelName
    }
    val activeCaps = selectedModel?.capabilities ?: ModelCapabilityProfile.BINARY_THINKING
    val rawReasoningEffort = conversation?.reasoningEffort ?: ReasoningEffort.Off
    val effectiveEffort = activeCaps.normalize(rawReasoningEffort)
    val thinking = effectiveEffort.isEnabled
    val activeEffortLabel = activeCaps.labelFor(effectiveEffort)
    var showEffortMenu by remember { mutableStateOf(false) }
    val loading = state.phase == LlmPhase.Loading
    val running = loading || state.phase == LlmPhase.Generating
    val docPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.attachDocument(uri)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.attachImage(uri)
    }
    val micDeniedMsg = tr(R.string.asr_mic_permission_denied)
    val micPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && transcribeViewModel != null) {
            transcribeViewModel.startRecording()
        } else if (!granted) {
            Toast.makeText(context, micDeniedMsg, Toast.LENGTH_SHORT).show()
        }
    }
    fun toggleVoiceDictation() {
        val tvm = transcribeViewModel ?: return
        if (asrState?.isRecording == true) {
            scope.launch {
                val captured = tvm.recorder.stop() ?: return@launch
                dictatingBusy = true
                try {
                    val res = tvm.transcribeAudioDirect(captured.first)
                    res.onSuccess { text ->
                        val clean = text.trim()
                        if (clean.isNotEmpty() && !clean.startsWith("（未检测到")) {
                            val current = viewModel.state.value.draft
                            val next = if (current.isBlank()) clean else "$current $clean"
                            viewModel.updateDraft(next)
                        }
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "语音转写失败", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    dictatingBusy = false
                    captured.first.delete()
                }
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) tvm.startRecording() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val summarizeActionLabel = tr(R.string.chat_doc_summarize)
    val keyPointsActionLabel = tr(R.string.chat_doc_keypoints)

    state.alert?.let { message ->
        AlertDialog(
            onDismissRequest = viewModel::clearAlert,
            title = { Text(tr(R.string.common_action_needed)) },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = viewModel::clearAlert) { Text(tr(R.string.common_got_it)) } },
            containerColor = OmniColors.Raised
        )
    }
    if (picking) {
        ModelPicker(
            state = state,
            selectedId = conversation?.modelId,
            onSelect = { id -> viewModel.selectModel(id); picking = false },
            onManage = { picking = false; onModels() },
            onDismiss = { picking = false }
        )
    }
    if (pickingKb) {
        KnowledgeBasePickerSheet(
            bases = kbState.bases,
            selectedId = state.selectedKnowledgeBaseId,
            onSelect = { base ->
                viewModel.selectKnowledgeBase(base?.id, base?.name)
                pickingKb = false
            },
            onManage = {
                pickingKb = false
                onManageKnowledgeBases()
            },
            onDismiss = { pickingKb = false }
        )
    }
    if (pickingAgent) {
        AgentQuickSheet(
            state = state,
            onToggleAgent = viewModel::setAgentModeEnabled,
            onSelectExternal = { id ->
                viewModel.selectExternalProvider(id)
                pickingAgent = false
            },
            onSelectWorkspace = { name -> viewModel.selectOrCreateWorkspace(name) },
            onConfigureProviders = {
                pickingAgent = false
                onOpenSettings()
            },
            onDismiss = { pickingAgent = false }
        )
    }
    previewingArtifact?.let { art ->
        OfflineArtifactPreviewSheet(
            artifact = art,
            onDismiss = { previewingArtifact = null }
        )
    }
    if (showLiveCall && transcribeViewModel != null && speechViewModel != null) {
        LiveVoiceCallSheet(
            llmViewModel = viewModel,
            transcribeViewModel = transcribeViewModel,
            speechViewModel = speechViewModel,
            onDismiss = { showLiveCall = false },
            onModels = onModels
        )
    }
    if (editingSystemPrompt) {
        ChatSystemPromptSheet(
            conversationPrompt = conversation?.systemPrompt,
            globalPrompt = state.systemPrompt,
            onApplyConversation = { prompt ->
                viewModel.setConversationSystemPrompt(prompt)
                editingSystemPrompt = false
            },
            onSaveGlobal = { prompt ->
                viewModel.setSystemPrompt(prompt)
                viewModel.setConversationSystemPrompt(null)
                editingSystemPrompt = false
            },
            onResetToGlobal = {
                viewModel.setConversationSystemPrompt(null)
                editingSystemPrompt = false
            },
            onDismiss = { editingSystemPrompt = false }
        )
    }

    val conversationTitle = when (val t = conversation?.title) {
        null -> tr(R.string.nav_chat)
        "新对话" -> tr(R.string.sidebar_new_chat)
        else -> t
    }

    WorkspaceScaffold(
        title = conversationTitle,
        subtitle = modelName,
        onMenu = onMenu,
        onSubtitleClick = { if (!state.busy) picking = true },
        subtitleDropdownCue = true,
        menuAnchor = SpotlightAnchor.MenuButton,
        headerAnchor = SpotlightAnchor.ChatModelHeader,
        actions = {
            if (conversation != null && conversation.messages.isNotEmpty() && !state.busy) {
                Box {
                    IconButton(onClick = { showExportMenu = true }, modifier = Modifier.width(42.dp).height(48.dp)) {
                        Icon(
                            Icons.Outlined.Share,
                            tr(R.string.export_action),
                            tint = OmniColors.Muted,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    DropdownMenu(expanded = showExportMenu, onDismissRequest = { showExportMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(tr(R.string.export_markdown)) },
                            onClick = {
                                showExportMenu = false
                                val md = ExportFormatters.formatConversationMarkdown(conversation, modelName)
                                scope.launch {
                                    runCatching {
                                        val file = MediaExportBridge.exportTextToMarkdown(context, conversationTitle, md)
                                        shareMediaFile(context, file, "text/markdown", exportShareTitle)
                                    }.onFailure { err ->
                                        Toast.makeText(context, String.format(exportFailedFmt, err.message ?: ""), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(tr(R.string.export_pdf)) },
                            onClick = {
                                showExportMenu = false
                                val md = ExportFormatters.formatConversationMarkdown(conversation, modelName)
                                scope.launch {
                                    runCatching {
                                        val file = MediaExportBridge.exportTextToPdf(context, conversationTitle, md)
                                        shareMediaFile(context, file, "application/pdf", exportShareTitle)
                                    }.onFailure { err ->
                                        Toast.makeText(context, String.format(exportFailedFmt, err.message ?: ""), Toast.LENGTH_SHORT).show()
                                    }
                                }
                            }
                        )
                    }
                }
            }
            if (transcribeViewModel != null && speechViewModel != null) {
                IconButton(
                    onClick = { showLiveCall = true },
                    enabled = !state.busy,
                    modifier = Modifier.width(42.dp).height(48.dp).spotlightAnchor(SpotlightAnchor.ChatVoiceCall)
                ) {
                    Icon(
                        Icons.Outlined.Call,
                        tr(R.string.live_call_title),
                        tint = OmniColors.Muted.copy(alpha = if (state.busy) 0.5f else 1f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            val hasCustomPrompt = !conversation?.systemPrompt.isNullOrBlank()
            IconButton(
                onClick = { editingSystemPrompt = true },
                enabled = !state.busy,
                modifier = Modifier.width(42.dp).height(48.dp).spotlightAnchor(SpotlightAnchor.ChatSystemPrompt)
            ) {
                Box(
                    Modifier.size(36.dp).clip(RoundedCornerShape(10.dp))
                        .background(if (hasCustomPrompt) OmniColors.AccentSoft else Color.Transparent),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        Icons.Outlined.Tune, tr(R.string.settings_system_prompt),
                        tint = (if (hasCustomPrompt) OmniColors.Accent else OmniColors.Muted).copy(alpha = if (state.busy) 0.5f else 1f),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Box {
                if (thinking) {
                    Surface(
                        onClick = { if (!state.busy) showEffortMenu = true },
                        enabled = !state.busy,
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.AccentSoft,
                        modifier = Modifier
                            .padding(end = 6.dp)
                            .height(34.dp)
                            .spotlightAnchor(SpotlightAnchor.ChatDeepThinking)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                Icons.Outlined.Psychology,
                                tr(R.string.chat_deep_thinking),
                                tint = OmniColors.Accent.copy(alpha = if (state.busy) 0.5f else 1f),
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                activeEffortLabel,
                                color = OmniColors.Accent.copy(alpha = if (state.busy) 0.5f else 1f),
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1
                            )
                        }
                    }
                } else {
                    IconButton(
                        onClick = { showEffortMenu = true },
                        enabled = !state.busy,
                        modifier = Modifier.width(42.dp).height(48.dp).spotlightAnchor(SpotlightAnchor.ChatDeepThinking)
                    ) {
                        Box(
                            Modifier.size(36.dp).clip(RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Outlined.Psychology, tr(R.string.chat_deep_thinking),
                                tint = OmniColors.Muted.copy(alpha = if (state.busy) 0.5f else 1f),
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
                DropdownMenu(
                    expanded = showEffortMenu,
                    onDismissRequest = { showEffortMenu = false },
                    containerColor = OmniColors.Surface
                ) {
                    val headerMeta = buildList {
                        activeCaps.formatContextShort()?.let { add("$it ctx") }
                        add(activeCaps.effortOptions.joinToString(" / ") { it.label })
                    }.joinToString(" · ")
                    Text(
                        text = headerMeta,
                        color = OmniColors.Dim,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                    )
                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                    activeCaps.effortOptions.forEach { opt ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    opt.label,
                                    color = if (effectiveEffort == opt.effort) OmniColors.Accent else OmniColors.Ink,
                                    style = MaterialTheme.typography.bodyMedium
                                )
                            },
                            trailingIcon = {
                                RadioButton(
                                    selected = effectiveEffort == opt.effort,
                                    onClick = null,
                                    colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent)
                                )
                            },
                            onClick = {
                                showEffortMenu = false
                                viewModel.setReasoningEffort(opt.effort)
                            }
                        )
                    }
                }
            }
        },
        composer = { haze ->
            val attachedDoc = state.attachedDocument
            val attachedImg = state.attachedImagePath
            val docProgress = state.documentProgress
            val pendingApproval = state.pendingApproval
            val queuedFollowUp = state.queuedFollowUp
            val showMidGenControls = state.busy && state.draft.isNotBlank()
            val hasStatus = loading || state.documentLoading || attachedImg != null || attachedDoc != null || docProgress != null || pendingApproval != null || queuedFollowUp != null || showMidGenControls || state.error != null
            val status: (@Composable () -> Unit)? = if (hasStatus) ({
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (pendingApproval != null) {
                        AgentApprovalInlineCard(
                            request = pendingApproval,
                            onApprove = { viewModel.resolvePendingApproval(true) },
                            onDecline = { viewModel.resolvePendingApproval(false) }
                        )
                    }
                    if (queuedFollowUp != null) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = OmniColors.Field,
                            border = BorderStroke(0.5.dp, OmniColors.Line),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    "已排队：${queuedFollowUp.take(36)}",
                                    color = OmniColors.Ink,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(
                                    onClick = { viewModel.steerNow(queuedFollowUp) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text("立即插话", style = MaterialTheme.typography.labelSmall)
                                }
                                IconButton(
                                    onClick = viewModel::clearQueuedFollowUp,
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(Icons.Outlined.Close, tr(R.string.common_cancel), tint = OmniColors.Dim, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                    if (showMidGenControls) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = { viewModel.queueFollowUp(state.draft) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Text("排队发送", style = MaterialTheme.typography.labelSmall, color = OmniColors.Ink)
                            }
                            Spacer(Modifier.width(4.dp))
                            TextButton(
                                onClick = { viewModel.steerNow(state.draft) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                            ) {
                                Text("打断并立即发送", style = MaterialTheme.typography.labelSmall, color = OmniColors.Accent)
                            }
                        }
                    }
                    if (state.documentLoading) {
                        Text(tr(R.string.chat_doc_reading), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    if (attachedImg != null) {
                        AttachedImageBar(
                            imagePath = attachedImg,
                            visionReady = selectedModel?.supportsVision == true,
                            busy = state.busy,
                            onClear = viewModel::clearAttachedImage
                        )
                    }
                    if (attachedDoc != null) {
                        AttachedDocumentBar(
                            doc = attachedDoc,
                            busy = state.busy,
                            onSummarize = { viewModel.runDocumentAction(DocumentQuickAction.Summarize, summarizeActionLabel) },
                            onKeyPoints = { viewModel.runDocumentAction(DocumentQuickAction.KeyPoints, keyPointsActionLabel) },
                            onClear = viewModel::clearAttachedDocument
                        )
                    }
                    if (docProgress != null) {
                        val stageText = when (docProgress.stage) {
                            DocumentSummaryStage.SinglePass -> tr(R.string.chat_doc_stage_single)
                            DocumentSummaryStage.MapChunk -> tr(R.string.chat_doc_stage_chunk, docProgress.currentChunk, docProgress.totalChunks)
                            DocumentSummaryStage.ReduceFinal -> tr(R.string.chat_doc_stage_reduce)
                        }
                        Text(stageText, color = OmniColors.Accent, style = MaterialTheme.typography.bodySmall)
                    } else if (loading) {
                        Text(tr(R.string.chat_loading_model), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    state.error?.let { errMsg ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(errMsg, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            if (activeExternal != null) {
                                TextButton(onClick = viewModel::fallbackToLocalBrain) {
                                    Text("切回本地模型", style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
            }) else null
            Column(Modifier.fillMaxWidth()) {
                InAppPetBar(
                    llmState = state,
                    speechViewModel = speechViewModel,
                    onOpenPicker = { showPetPicker = true },
                    onOpenSettings = { showPetSettings = true }
                )
                OmniComposer(
                    hazeState = haze,
                    value = state.draft,
                    onValueChange = viewModel::updateDraft,
                    placeholder = tr(R.string.chat_input_placeholder),
                    onSend = viewModel::send,
                    modifier = Modifier.spotlightAnchor(SpotlightAnchor.ChatComposer),
                    sendEnabled = !state.busy && (state.draft.isNotBlank() || attachedImg != null),
                    running = running,
                    onStop = viewModel::cancel,
                    enabled = state.ready,
                    status = status,
                    tools = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.spotlightAnchor(SpotlightAnchor.ChatComposerTools)
                        ) {
                            ComposerChip(
                                label = "",
                                onClick = { imagePicker.launch(arrayOf("image/*")) },
                                icon = Icons.Outlined.AddPhotoAlternate,
                                enabled = !state.busy,
                                selected = attachedImg != null,
                                contentDescription = tr(R.string.chat_attach_image)
                            )
                            ComposerChip(
                                label = "",
                                onClick = {
                                    docPicker.launch(
                                        arrayOf(
                                            "text/plain",
                                            "text/markdown",
                                            "text/html",
                                            "text/csv",
                                            "application/pdf",
                                            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                                        "application/json"
                                    )
                                )
                            },
                            icon = Icons.Outlined.Description,
                            enabled = !state.busy && !state.documentLoading,
                            selected = attachedDoc != null,
                            contentDescription = tr(R.string.chat_attach_doc)
                        )
                        ComposerChip(
                            label = state.selectedKnowledgeBaseName?.take(10).orEmpty(),
                            onClick = { pickingKb = true },
                            icon = Icons.AutoMirrored.Outlined.LibraryBooks,
                            enabled = !state.busy,
                            selected = state.selectedKnowledgeBaseId != null,
                            contentDescription = tr(R.string.nav_knowledge_base)
                        )
                        if (transcribeViewModel != null) {
                            val isRec = asrState?.isRecording == true
                            ComposerChip(
                                label = if (isRec) "${asrState?.recordingSec ?: 0}s" else if (dictatingBusy) "…" else "",
                                onClick = { toggleVoiceDictation() },
                                icon = if (isRec) Icons.Outlined.Stop else Icons.Outlined.Mic,
                                enabled = !state.busy && !dictatingBusy,
                                selected = isRec,
                                contentDescription = tr(R.string.chat_voice_input)
                            )
                        }
                        ComposerChip(
                            label = when {
                                activeExternal != null -> "${tr(R.string.agent_chip_cloud)} · ${state.activeWorkspaceName.take(8)}"
                                state.agentModeEnabled -> state.activeWorkspaceName.take(10)
                                else -> ""
                            },
                            onClick = { pickingAgent = true },
                            icon = Icons.Outlined.Hub,
                            enabled = !state.busy,
                            selected = state.agentModeEnabled || activeExternal != null,
                            contentDescription = tr(R.string.agent_harness_title)
                        )
                    }
                    ModelChip(
                        name = modelName,
                        enabled = !state.busy,
                        modifier = Modifier.spotlightAnchor(SpotlightAnchor.ChatComposerModelChip)
                    ) { picking = true }
                }
            )
            }
        }
    ) { padding ->
        val readAloudNeedModel = tr(R.string.chat_read_aloud_need_model)
        val isDarkCanvas = OmniColors.Surface.red < 0.5f
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val showAgentSidePane = maxWidth >= 840.dp && (state.agentModeEnabled || activeExternal != null)
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Transcript(
                        state = state,
                        padding = padding,
                        onModels = onModels,
                        onRegenerate = viewModel::regenerateLast,
                        activeReadAloudId = speechState?.chatReadAloudMessageId,
                        readAloudSynthesizing = speechState?.running == true,
                        readAloudPlaying = speechState?.isPlaying == true,
                        onReadAloud = if (speechViewModel != null) { msg ->
                            val voiceBinding = com.tiggy.bako.pets.PetRepository.state.value.effectiveVoiceBinding()
                            speechViewModel.speakWithPetVoice(
                                messageId = msg.id,
                                markdownContent = msg.content,
                                voiceId = voiceBinding.voiceId,
                                emotion = voiceBinding.emotion,
                                voiceProfileId = voiceBinding.voiceProfileId
                            ) {
                                Toast.makeText(context, readAloudNeedModel, Toast.LENGTH_SHORT).show()
                            }
                        } else null,
                        onShareCard = { msg, promptText ->
                            scope.launch {
                                runCatching {
                                    val png = withContext(Dispatchers.IO) {
                                        renderReplyShareCardToPng(
                                            context = context,
                                            replyMarkdown = msg.content,
                                            promptText = promptText,
                                            modelName = modelName,
                                            darkTheme = isDarkCanvas
                                        )
                                    }
                                    context.startActivity(
                                        android.content.Intent.createChooser(
                                            ShareCardRenderer.buildShareIntent(context, png),
                                            exportShareTitle
                                        )
                                    )
                                }.onFailure { err ->
                                    Toast.makeText(context, err.message ?: "分享卡生成失败", Toast.LENGTH_SHORT).show()
                                }
                            }
                        },
                        onPreviewImage = onPreviewImage,
                        onPreviewArtifact = { previewingArtifact = it },
                        previewingAudioPath = speechState?.previewingRefPath,
                        onTogglePlayAudio = if (speechViewModel != null) ({ path -> speechViewModel.togglePreviewReferenceAudio(path) }) else null
                    )
                }
                if (showAgentSidePane) {
                    VerticalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                    TabletWorkspaceInspectorPane(
                        state = state,
                        padding = padding,
                        onOpenArtifact = { previewingArtifact = it },
                        onOpenAgentSheet = { pickingAgent = true }
                    )
                }
            }
        }
    }

    if (showPetPicker) {
        PetPickerSheet(
            onDismiss = { showPetPicker = false },
            onOpenSettings = { showPetSettings = true }
        )
    }

    if (showPetSettings) {
        PetSettingsSheet(
            speechViewModel = speechViewModel,
            onDismiss = { showPetSettings = false },
            onOpenPicker = { showPetPicker = true }
        )
    }
}

@Composable
private fun TabletWorkspaceInspectorPane(
    state: LlmUiState,
    padding: PaddingValues,
    onOpenArtifact: (AgentArtifact) -> Unit,
    onOpenAgentSheet: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val files = remember(state.activeWorkspaceName, state.workspaces, state.phase) {
        runCatching {
            val dir = AgentWorkspaceManager.get(context).activeWorkspaceDir()
            dir.listFiles()
                ?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?.take(30)
                .orEmpty()
        }.getOrDefault(emptyList())
    }
    Column(
        modifier = Modifier
            .width(268.dp)
            .fillMaxHeight()
            .background(OmniColors.Surface)
            .padding(
                start = 12.dp,
                end = 12.dp,
                top = padding.calculateTopPadding() + 12.dp,
                bottom = padding.calculateBottomPadding() + 12.dp
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            SectionLabel("工作区 · ${state.activeWorkspaceName}", Modifier.weight(1f))
            TextButton(
                onClick = onOpenAgentSheet,
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
            ) {
                Text("切换", style = MaterialTheme.typography.labelSmall)
            }
        }
        if (files.isEmpty()) {
            Text("当前工作区暂无文件，可让 Agent 创建 HTML / SVG / 代码文件并在此预览。", color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
        } else {
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(files, key = { it.absolutePath }) { f ->
                    val mime = WorkspaceFileOps.guessMimeType(f.name)
                    val previewable = WorkspaceFileOps.isPreviewableWebArtifact(mime, f.absolutePath)
                    Surface(
                        onClick = {
                            onOpenArtifact(
                                AgentArtifact(
                                    kind = AgentArtifactKind.Document,
                                    filePath = f.absolutePath,
                                    mimeType = mime,
                                    label = f.name,
                                    summary = "${f.length()}B"
                                )
                            )
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(
                                if (previewable) Icons.Outlined.Visibility else Icons.Outlined.Code,
                                null,
                                tint = OmniColors.Accent,
                                modifier = Modifier.size(16.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text(f.name, color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (previewable) "离线预览" else "${f.length()}B", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }
                }
            }
        }
        if (state.discoveredSkills.isNotEmpty()) {
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            Text("已加载 ${state.discoveredSkills.size} 个 SKILL.md", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun Transcript(
    state: LlmUiState,
    padding: PaddingValues,
    onModels: () -> Unit,
    onRegenerate: () -> Unit,
    activeReadAloudId: String? = null,
    readAloudSynthesizing: Boolean = false,
    readAloudPlaying: Boolean = false,
    onReadAloud: ((LlmMessage) -> Unit)? = null,
    onShareCard: ((LlmMessage, String?) -> Unit)? = null,
    onPreviewImage: (String) -> Unit = {},
    onPreviewArtifact: (AgentArtifact) -> Unit = {},
    previewingAudioPath: String? = null,
    onTogglePlayAudio: ((String) -> Unit)? = null
) {
    val listState = rememberLazyListState()
    val conversation = state.conversation
    val messages = conversation?.messages.orEmpty()
    val atBottom by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index == listState.layoutInfo.totalItemsCount - 1 }
    }
    LaunchedEffect(conversation?.id, messages.size) {
        if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex, 100_000)
    }
    val tail = messages.lastOrNull()?.let { it.content.length + it.reasoning.length + it.toolTraces.size * 100 + it.artifacts.size * 100 }
    LaunchedEffect(tail) {
        if (atBottom && messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex, 100_000)
    }
    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp, end = 16.dp,
            top = padding.calculateTopPadding() + 12.dp,
            bottom = padding.calculateBottomPadding() + 12.dp
        ),
        verticalArrangement = Arrangement.spacedBy(20.dp)
    ) {
        if (messages.isEmpty()) {
            item {
                Box(Modifier.fillParentMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        OmniBrandMark(modifier = Modifier.size(40.dp), cornerRadius = 11.dp)
                        Text(tr(R.string.chat_start_title), color = OmniColors.Ink, style = MaterialTheme.typography.titleMedium)
                        if (state.ready && !state.modelReady) {
                            Text(tr(R.string.chat_start_subtitle), color = OmniColors.Muted, style = MaterialTheme.typography.bodyMedium)
                            TextButton(onClick = onModels) { Text(tr(R.string.common_open_models)) }
                        }
                    }
                }
            }
        } else {
            val lastId = messages.last().id
            items(messages.size, key = { messages[it].id }) { idx ->
                val message = messages[idx]
                val prevUserPrompt = if (message.role == "assistant") {
                    (idx - 1 downTo 0).firstOrNull { messages[it].role == "user" }?.let { messages[it].content }
                } else null
                ReadingColumn {
                    val isLast = message.id == lastId
                    MessageItem(
                        message = message,
                        usage = if (isLast && !state.busy) state.usage else null,
                        canRegenerate = isLast && !state.busy && message.role == "assistant",
                        onRegenerate = onRegenerate,
                        readAloudBusy = activeReadAloudId == message.id && readAloudSynthesizing,
                        readAloudPlaying = activeReadAloudId == message.id && readAloudPlaying,
                        onReadAloud = if (onReadAloud != null && !state.busy && message.role == "assistant") ({ onReadAloud(message) }) else null,
                        onShareCard = if (onShareCard != null && message.role == "assistant") ({ onShareCard(message, prevUserPrompt) }) else null,
                        onPreviewImage = onPreviewImage,
                        onPreviewArtifact = onPreviewArtifact,
                        previewingAudioPath = previewingAudioPath,
                        onTogglePlayAudio = onTogglePlayAudio
                    )
                }
            }
        }
    }
}

@Composable
private fun MessageItem(
    message: LlmMessage,
    usage: LlmUsage?,
    canRegenerate: Boolean = false,
    onRegenerate: () -> Unit = {},
    readAloudBusy: Boolean = false,
    readAloudPlaying: Boolean = false,
    onReadAloud: ((() -> Unit))? = null,
    onShareCard: (() -> Unit)? = null,
    onPreviewImage: (String) -> Unit = {},
    onPreviewArtifact: (AgentArtifact) -> Unit = {},
    previewingAudioPath: String? = null,
    onTogglePlayAudio: ((String) -> Unit)? = null
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val copiedToast = tr(R.string.common_copied)
    val copyLabel = tr(R.string.chat_copy_reply)
    if (message.role == "user") {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            message.imagePath?.let { path ->
                val bmp = remember(path) {
                    runCatching { File(path).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) } }.getOrNull()
                }
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(160.dp)
                            .clip(RoundedCornerShape(14.dp))
                    )
                }
            }
            SelectionContainer { RequestBubble(message.content) }
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        if (message.reasoning.isNotBlank()) {
            var expanded by remember(message.id) { mutableStateOf(false) }
            val thinkingNow = message.status == LlmMessageStatus.Streaming && message.content.isBlank()
            Row(
                Modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(if (thinkingNow) tr(R.string.chat_thinking_now) else tr(R.string.chat_thinking_process), color = OmniColors.Muted,
                    style = MaterialTheme.typography.labelMedium)
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null,
                    tint = OmniColors.Muted, modifier = Modifier.padding(start = 2.dp).size(17.dp))
            }
            if (expanded) {
                Row(Modifier.height(IntrinsicSize.Min).padding(bottom = 8.dp)) {
                    Box(Modifier.width(2.dp).fillMaxHeight().background(OmniColors.Line))
                    Text(message.reasoning, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = 12.dp))
                }
            }
        }
        if (message.toolTraces.isNotEmpty()) {
            AgentToolTracesBlock(message.id, message.toolTraces)
        }
        if (message.content.isNotBlank()) {
            LlmMarkdown(message.content)
        } else if (message.status == LlmMessageStatus.Streaming && message.reasoning.isBlank() && message.toolTraces.isEmpty()) {
            CircularProgressIndicator(Modifier.size(18.dp), color = OmniColors.Accent, strokeWidth = 2.dp)
        }
        if (message.artifacts.isNotEmpty()) {
            AgentArtifactsBlock(
                artifacts = message.artifacts,
                onPreviewImage = onPreviewImage,
                onPreviewArtifact = onPreviewArtifact,
                previewingAudioPath = previewingAudioPath,
                onTogglePlayAudio = onTogglePlayAudio
            )
        }
        if (message.citations.isNotEmpty()) {
            CitationsDisclosure(message.id, message.citations)
        }
        val status = when (message.status) {
            LlmMessageStatus.Complete, LlmMessageStatus.Streaming -> null
            LlmMessageStatus.Cancelled -> tr(R.string.chat_stopped)
            LlmMessageStatus.Interrupted -> tr(R.string.chat_interrupted)
            LlmMessageStatus.MaxTokens -> if (message.reasoning.isNotBlank() && message.content.isBlank()) {
                tr(R.string.chat_think_limit)
            } else tr(R.string.chat_limit_reached)
            LlmMessageStatus.Failed -> tr(R.string.chat_failed)
        }
        status?.let {
            Text(it, color = if (message.status == LlmMessageStatus.Failed) OmniColors.Danger else OmniColors.Dim,
                style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp))
        }
        usage?.let {
            Text(usageCaption(it), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = 6.dp))
        }
        if (message.status != LlmMessageStatus.Streaming && (message.content.isNotBlank() || canRegenerate)) {
            Row(Modifier.offset(x = (-10).dp), verticalAlignment = Alignment.CenterVertically) {
                if (message.content.isNotBlank()) {
                    IconButton(
                        onClick = {
                            runCatching {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText(copyLabel, message.content))
                                Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(Icons.Outlined.ContentCopy, copyLabel, tint = OmniColors.Dim, modifier = Modifier.size(17.dp))
                    }
                    if (onShareCard != null) {
                        IconButton(onClick = onShareCard, modifier = Modifier.size(40.dp)) {
                            Icon(Icons.Outlined.Share, "生成分享卡", tint = OmniColors.Dim, modifier = Modifier.size(17.dp))
                        }
                    }
                    if (onReadAloud != null) {
                        IconButton(onClick = onReadAloud, modifier = Modifier.size(40.dp)) {
                            when {
                                readAloudBusy -> CircularProgressIndicator(Modifier.size(16.dp), color = OmniColors.Accent, strokeWidth = 1.8.dp)
                                readAloudPlaying -> Icon(Icons.Outlined.Stop, tr(R.string.chat_stop_read_aloud), tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                                else -> Icon(Icons.AutoMirrored.Outlined.VolumeUp, tr(R.string.chat_read_aloud), tint = OmniColors.Dim, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
                if (canRegenerate) {
                    IconButton(onClick = onRegenerate, modifier = Modifier.size(40.dp)) {
                        Icon(Icons.Outlined.Refresh, tr(R.string.chat_regenerate), tint = OmniColors.Dim, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentApprovalInlineCard(
    request: AgentApprovalRequest,
    onApprove: () -> Unit,
    onDecline: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.8.dp, OmniColors.Warning.copy(alpha = 0.55f)),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, null, tint = OmniColors.Warning, modifier = Modifier.size(16.dp))
                Text(
                    "确认执行 ${request.toolName}",
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
            }
            Text(
                request.riskSummary,
                color = OmniColors.Muted,
                style = MaterialTheme.typography.bodySmall
            )
            if (request.argumentsSummary.isNotBlank()) {
                Text(
                    request.argumentsSummary,
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDecline) {
                    Text("取消", color = OmniColors.Muted)
                }
                Spacer(Modifier.width(6.dp))
                Button(
                    onClick = onApprove,
                    shape = RoundedCornerShape(10.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Accent),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text("允许执行", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable
private fun AgentToolTracesBlock(messageId: String, traces: List<AgentToolTrace>) {
    var expanded by remember(messageId) { mutableStateOf(traces.any { it.status == "running" || it.diff.isNotBlank() }) }
    val anyRunning = traces.any { it.status == "running" }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                if (anyRunning) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = OmniColors.Accent)
                } else {
                    Icon(Icons.Outlined.Hub, null, tint = OmniColors.Accent, modifier = Modifier.size(15.dp))
                }
                Text(
                    tr(R.string.agent_trace_header_fmt, traces.size),
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.weight(1f)
                )
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    null,
                    tint = OmniColors.Dim,
                    modifier = Modifier.size(16.dp)
                )
            }
            if (expanded) {
                traces.forEach { trItem ->
                    val statusColor = when (trItem.status) {
                        "error" -> OmniColors.Danger
                        "denied" -> OmniColors.Warning
                        "running" -> OmniColors.Accent
                        else -> OmniColors.Success
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(trItem.toolName, color = statusColor, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                            if (trItem.argumentsSummary.isNotBlank()) {
                                Text(
                                    trItem.argumentsSummary,
                                    color = OmniColors.Dim,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                            }
                            if (trItem.elapsedMs > 0L) {
                                Text(
                                    String.format(Locale.US, "%.1fs", trItem.elapsedMs / 1000f),
                                    color = OmniColors.Dim,
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                        if (trItem.resultSummary.isNotBlank()) {
                            Text(
                                trItem.resultSummary,
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (trItem.diff.isNotBlank()) {
                            AgentCodeDiffCard(trItem.diff)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentCodeDiffCard(diff: String) {
    val lines = remember(diff) { diff.lines().take(24) }
    Surface(
        shape = RoundedCornerShape(10.dp),
        color = OmniColors.Surface,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(1.dp)
        ) {
            lines.forEach { line ->
                val lineColor = when {
                    line.startsWith("+") && !line.startsWith("+++") -> OmniColors.Success
                    line.startsWith("-") && !line.startsWith("---") -> OmniColors.Danger
                    line.startsWith("@@") -> OmniColors.Accent
                    else -> OmniColors.Muted
                }
                Text(
                    text = line,
                    color = lineColor,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace)
                )
            }
        }
    }
}

@Composable
private fun AgentArtifactsBlock(
    artifacts: List<AgentArtifact>,
    onPreviewImage: (String) -> Unit,
    onPreviewArtifact: (AgentArtifact) -> Unit,
    previewingAudioPath: String?,
    onTogglePlayAudio: ((String) -> Unit)?
) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        artifacts.forEach { art ->
            when (art.kind) {
                AgentArtifactKind.Image -> {
                    val bmp = remember(art.filePath) {
                        runCatching { File(art.filePath).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) } }.getOrNull()
                    }
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = art.label,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(200.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { onPreviewImage(art.filePath) }
                        )
                    }
                }
                AgentArtifactKind.Audio -> {
                    val playing = previewingAudioPath == art.filePath
                    Surface(
                        onClick = { onTogglePlayAudio?.invoke(art.filePath) },
                        shape = RoundedCornerShape(12.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                if (playing) Icons.Outlined.Stop else Icons.Outlined.PlayArrow,
                                null,
                                tint = OmniColors.Accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text(art.label, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (art.summary.isNotBlank()) {
                                    Text(art.summary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                }
                AgentArtifactKind.Document -> {
                    val isWebPreview = WorkspaceFileOps.isPreviewableWebArtifact(art.mimeType, art.filePath)
                    Surface(
                        onClick = { onPreviewArtifact(art) },
                        shape = RoundedCornerShape(12.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                if (isWebPreview) Icons.Outlined.Visibility else Icons.Outlined.Code,
                                null,
                                tint = OmniColors.Accent,
                                modifier = Modifier.size(18.dp)
                            )
                            Column(Modifier.weight(1f)) {
                                Text(art.label, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    if (isWebPreview) "点击离线沙盒预览 / 导出 · ${art.summary.ifBlank { art.mimeType }}"
                                    else "${art.summary.ifBlank { File(art.filePath).name }} · 点击查看源码 / 导出",
                                    color = OmniColors.Dim,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                else -> {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            "${art.label} · ${art.summary.ifBlank { File(art.filePath).name }}",
                            color = OmniColors.Muted,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun AgentQuickSheet(
    state: LlmUiState,
    onToggleAgent: (Boolean) -> Unit,
    onSelectExternal: (String?) -> Unit,
    onSelectWorkspace: (String) -> String?,
    onConfigureProviders: () -> Unit,
    onDismiss: () -> Unit
) {
    var newWorkspaceName by remember { mutableStateOf("") }
    var workspaceError by remember { mutableStateOf<String?>(null) }

    OmniSheet(title = tr(R.string.agent_harness_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            SettingRow(
                title = tr(R.string.agent_enable_tools_toggle),
                detail = tr(R.string.agent_harness_subtitle),
                trailing = {
                    androidx.compose.material3.Switch(
                        checked = state.agentModeEnabled,
                        onCheckedChange = onToggleAgent
                    )
                }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SectionLabel("代码工作区 (${state.activeWorkspaceName})")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val names = (listOf(state.activeWorkspaceName) + state.workspaces.map { it.name }).distinct()
                items(names) { wsName ->
                    val info = state.workspaces.firstOrNull { it.name == wsName }
                    val label = if (info != null && info.fileCount > 0) "$wsName (${info.fileCount})" else wsName
                    ComposerChip(
                        label = label,
                        icon = Icons.Outlined.FolderOpen,
                        selected = wsName == state.activeWorkspaceName,
                        onClick = { onSelectWorkspace(wsName) }
                    )
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmniTextField(
                    value = newWorkspaceName,
                    onValueChange = { newWorkspaceName = it; workspaceError = null },
                    label = "新建/切换项目工作区（如 demo-web）",
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = {
                        val err = onSelectWorkspace(newWorkspaceName)
                        if (err == null) {
                            newWorkspaceName = ""
                            workspaceError = null
                        } else {
                            workspaceError = err
                        }
                    },
                    enabled = newWorkspaceName.isNotBlank()
                ) {
                    Text("切换")
                }
            }
            workspaceError?.let {
                Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall)
            }
            if (state.discoveredSkills.isNotEmpty() || state.externalMcpServers.isNotEmpty()) {
                Text(
                    "已发现 ${state.discoveredSkills.size} 个 SKILL.md · 已配置 ${state.externalMcpServers.count { it.enabled }} 个外部 MCP",
                    color = OmniColors.Dim,
                    style = MaterialTheme.typography.labelSmall
                )
            }
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SectionLabel(tr(R.string.agent_active_brain_section))
            Surface(
                onClick = { onSelectExternal(null) },
                shape = RoundedCornerShape(12.dp),
                color = if (state.activeExternalProviderId == null) OmniColors.AccentSoft else OmniColors.Field,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(
                        selected = state.activeExternalProviderId == null,
                        onClick = { onSelectExternal(null) },
                        colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent)
                    )
                    Column(Modifier.padding(start = 4.dp)) {
                        Text(tr(R.string.agent_brain_local_title), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium)
                        Text(tr(R.string.agent_brain_local_detail), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            state.externalProviders.filter { it.enabled }.forEach { provider ->
                val sel = state.activeExternalProviderId == provider.id
                Surface(
                    onClick = { onSelectExternal(provider.id) },
                    shape = RoundedCornerShape(12.dp),
                    color = if (sel) OmniColors.AccentSoft else OmniColors.Field,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(
                            selected = sel,
                            onClick = { onSelectExternal(provider.id) },
                            colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent)
                        )
                        Column(Modifier.padding(start = 4.dp)) {
                            Text(provider.name, color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium)
                            Text("${provider.protocol.displayName} · ${provider.modelName}", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            TextButton(onClick = onConfigureProviders, modifier = Modifier.align(Alignment.End)) {
                Text(tr(R.string.agent_manage_providers))
            }
        }
    }
}

@Composable
private fun CitationsDisclosure(messageId: String, citations: List<LlmCitation>) {
    var expanded by remember(messageId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(
            Modifier.heightIn(min = 34.dp).clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(Icons.AutoMirrored.Outlined.LibraryBooks, null, tint = OmniColors.Accent, modifier = Modifier.size(15.dp))
            Spacer(Modifier.width(5.dp))
            Text(
                tr(R.string.kb_citations_fmt, citations.size),
                color = OmniColors.Muted,
                style = MaterialTheme.typography.labelMedium
            )
            Icon(
                if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                null,
                tint = OmniColors.Muted,
                modifier = Modifier.padding(start = 2.dp).size(16.dp)
            )
        }
        if (expanded) {
            Column(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                citations.forEachIndexed { idx, cite ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = OmniColors.Field,
                        border = BorderStroke(0.5.dp, OmniColors.Line),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(
                                "[${idx + 1}] ${cite.docName} · #${cite.chunkIndex + 1}",
                                color = OmniColors.Ink,
                                style = MaterialTheme.typography.labelSmall
                            )
                            Text(
                                cite.snippet,
                                color = OmniColors.Muted,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 4,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatSystemPromptSheet(
    conversationPrompt: String?,
    globalPrompt: String,
    onApplyConversation: (String) -> Unit,
    onSaveGlobal: (String) -> Unit,
    onResetToGlobal: () -> Unit,
    onDismiss: () -> Unit
) {
    val isPerChat = !conversationPrompt.isNullOrBlank()
    var draft by remember(conversationPrompt, globalPrompt) {
        mutableStateOf(conversationPrompt?.takeIf { it.isNotBlank() } ?: globalPrompt)
    }
    val presetLabels = mapOf(
        "default" to tr(R.string.chat_sys_preset_default),
        "concise" to tr(R.string.chat_sys_preset_concise),
        "translator" to tr(R.string.chat_sys_preset_translator),
        "coding" to tr(R.string.chat_sys_preset_coding),
        "analyst" to tr(R.string.chat_sys_preset_analyst)
    )
    OmniSheet(tr(R.string.settings_system_prompt), onDismiss) {
        Column(
            Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                tr(if (isPerChat) R.string.chat_sys_scope_session else R.string.chat_sys_scope_global),
                color = if (isPerChat) OmniColors.Accent else OmniColors.Muted,
                style = MaterialTheme.typography.labelSmall
            )
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(LlmConversation.PRESETS, key = { it.id }) { preset ->
                    ComposerChip(
                        label = presetLabels[preset.id] ?: preset.id,
                        onClick = { draft = preset.prompt },
                        selected = draft.trim() == preset.prompt.trim()
                    )
                }
            }
            OmniTextField(
                value = draft,
                onValueChange = { draft = it.take(LlmConversation.MAX_SYSTEM_PROMPT_CHARS) },
                label = tr(R.string.settings_system_prompt),
                placeholder = LlmConversation.SYSTEM_PROMPT,
                minLines = 4,
                maxLines = 8,
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isPerChat) {
                    TextButton(onClick = onResetToGlobal) {
                        Text(tr(R.string.chat_sys_use_global), color = OmniColors.Muted)
                    }
                }
                Spacer(Modifier.weight(1f))
                TextButton(
                    onClick = { onSaveGlobal(draft.trim().ifBlank { LlmConversation.SYSTEM_PROMPT }) }
                ) {
                    Text(tr(R.string.chat_sys_save_global), color = OmniColors.Muted)
                }
                TextButton(
                    onClick = { onApplyConversation(draft) }
                ) {
                    Text(tr(R.string.chat_sys_apply_session), color = OmniColors.Accent)
                }
            }
        }
    }
}

@Composable
private fun KnowledgeBasePickerSheet(
    bases: List<KnowledgeBaseSummary>,
    selectedId: String?,
    onSelect: (KnowledgeBaseSummary?) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    OmniSheet(tr(R.string.kb_picker_title), onDismiss) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            SettingRow(
                title = tr(R.string.kb_picker_none),
                onClick = { onSelect(null) },
                trailing = {
                    RadioButton(
                        selected = selectedId == null,
                        onClick = null,
                        colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim)
                    )
                }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            bases.forEach { base ->
                SettingRow(
                    title = base.name,
                    detail = tr(R.string.kb_stats_fmt, base.documentCount, base.chunkCount, base.embeddedChunkCount),
                    onClick = { onSelect(base) },
                    trailing = {
                        RadioButton(
                            selected = base.id == selectedId,
                            onClick = null,
                            colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim)
                        )
                    }
                )
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SettingRow(
                title = tr(R.string.kb_manage_action),
                detail = tr(R.string.kb_empty_subtitle),
                onClick = onManage,
                trailing = { Icon(Icons.AutoMirrored.Outlined.LibraryBooks, null, tint = OmniColors.Muted, modifier = Modifier.size(20.dp)) }
            )
        }
    }
}

@Composable
private fun AttachedImageBar(
    imagePath: String,
    visionReady: Boolean,
    busy: Boolean,
    onClear: () -> Unit
) {
    val bmp = remember(imagePath) {
        runCatching { File(imagePath).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) } }.getOrNull()
    }
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp))
                )
            } else {
                Icon(Icons.Outlined.AddPhotoAlternate, null, tint = OmniColors.Accent, modifier = Modifier.size(22.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    tr(R.string.chat_image_attached_title),
                    color = OmniColors.Ink,
                    style = MaterialTheme.typography.labelMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    if (visionReady) tr(R.string.chat_image_vision_ready) else tr(R.string.chat_image_missing_mmproj),
                    color = if (visionReady) OmniColors.Muted else OmniColors.Warning,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onClear, enabled = !busy, modifier = Modifier.size(32.dp)) {
                Icon(Icons.Outlined.Close, tr(R.string.chat_doc_remove), tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
private fun AttachedDocumentBar(
    doc: ExtractedDocument,
    busy: Boolean,
    onSummarize: () -> Unit,
    onKeyPoints: () -> Unit,
    onClear: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(12.dp),
        color = OmniColors.Field,
        border = BorderStroke(0.5.dp, OmniColors.Line),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Description, null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        doc.fileName,
                        color = OmniColors.Ink,
                        style = MaterialTheme.typography.labelMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    val meta = if (doc.isLikelyScannedPdf) {
                        tr(R.string.chat_doc_scanned_pdf_warn)
                    } else {
                        tr(R.string.chat_doc_chars_fmt, doc.text.length)
                    }
                    Text(
                        meta,
                        color = if (doc.isLikelyScannedPdf) OmniColors.Warning else OmniColors.Muted,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                IconButton(onClick = onClear, enabled = !busy, modifier = Modifier.size(32.dp)) {
                    Icon(Icons.Outlined.Close, tr(R.string.chat_doc_remove), tint = OmniColors.Muted, modifier = Modifier.size(16.dp))
                }
            }
            if (!busy && doc.text.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ComposerChip(
                        label = tr(R.string.chat_doc_summarize),
                        onClick = onSummarize
                    )
                    ComposerChip(
                        label = tr(R.string.chat_doc_keypoints),
                        onClick = onKeyPoints
                    )
                }
            }
        }
    }
}

@Composable
private fun ModelChip(name: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(10.dp),
        color = Color.Transparent,
        modifier = modifier.heightIn(min = 40.dp)
    ) {
        Row(Modifier.padding(start = 10.dp, end = 6.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                color = OmniColors.Muted,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            Icon(Icons.Outlined.ExpandMore, tr(R.string.chat_choose_model), tint = OmniColors.Muted,
                modifier = Modifier.padding(start = 2.dp).size(18.dp))
        }
    }
}

@Composable
private fun ModelPicker(
    state: LlmUiState,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    OmniSheet(tr(R.string.chat_choose_model), onDismiss) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            state.chatModels.forEach { choice ->
                SettingRow(
                    title = choice.name,
                    detail = choice.localizedDetail(),
                    modifier = Modifier.alpha(if (choice.ready) 1f else 0.55f),
                    onClick = if (choice.ready) ({ onSelect(choice.id) }) else null,
                    trailing = {
                        RadioButton(
                            selected = choice.id == selectedId,
                            onClick = null,
                            enabled = choice.ready,
                            colors = RadioButtonDefaults.colors(
                                selectedColor = OmniColors.Accent,
                                unselectedColor = OmniColors.Dim,
                                disabledSelectedColor = OmniColors.Dim,
                                disabledUnselectedColor = OmniColors.Dim
                            )
                        )
                    }
                )
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SettingRow(
                title = tr(R.string.chat_manage_models),
                detail = tr(R.string.chat_manage_models_sub),
                onClick = onManage,
                trailing = { Icon(Icons.Outlined.Memory, null, tint = OmniColors.Muted, modifier = Modifier.size(20.dp)) }
            )
        }
    }
}

@Composable
private fun usageCaption(usage: LlmUsage): String {
    val rate = if (usage.decodeUs > 0) {
        String.format(Locale.getDefault(), " · %.1f tok/s", usage.generatedTokens * 1_000_000.0 / usage.decodeUs)
    } else ""
    val dropped = if (usage.droppedMessages > 0) tr(R.string.chat_dropped_messages, usage.droppedMessages) else ""
    return "$dropped${usage.promptTokens} → ${usage.generatedTokens} tokens$rate"
}

private fun modelSize(bytes: Long): String = String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)
