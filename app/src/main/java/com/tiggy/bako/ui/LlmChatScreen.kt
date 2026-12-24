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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.LibraryBooks
import androidx.compose.material.icons.automirrored.outlined.VolumeUp
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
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
import androidx.compose.ui.unit.sp
import java.io.File
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tiggy.bako.KnowledgeBaseViewModel
import com.tiggy.bako.LlmPhase
import com.tiggy.bako.LlmUiState
import com.tiggy.bako.LlmViewModel
import com.tiggy.bako.R
import com.tiggy.bako.SpeechViewModel
import com.tiggy.bako.TranscribeViewModel
import com.tiggy.bako.agent.*
import com.tiggy.bako.data.*
import com.tiggy.bako.engine.*
import kotlinx.coroutines.*
import java.util.Locale

@Composable fun LlmChatScreen(viewModel: LlmViewModel, kbViewModel: KnowledgeBaseViewModel, speechViewModel: SpeechViewModel? = null, transcribeViewModel: TranscribeViewModel? = null, onMenu: (() -> Unit)?,
    onModels: () -> Unit, onManageKnowledgeBases: () -> Unit, onPreviewImage: (String) -> Unit = {}, onOpenSettings: () -> Unit = {}) {
    val state by viewModel.state.collectAsStateWithLifecycle(); val kbState by kbViewModel.state.collectAsStateWithLifecycle()
    val speechState = speechViewModel?.state?.collectAsStateWithLifecycle()?.value; val asrState = transcribeViewModel?.state?.collectAsStateWithLifecycle()?.value
    var picking by remember { mutableStateOf(false) }; var pickingKb by remember { mutableStateOf(false) }; var pickingAgent by remember { mutableStateOf(false) }
    var editingSystemPrompt by remember { mutableStateOf(false) }; var showPlusSheet by remember { mutableStateOf(false) }; var showLiveCall by remember { mutableStateOf(false) }
    var dictatingBusy by remember { mutableStateOf(false) }; var audioImportBusy by remember { mutableStateOf(false) }; var previewingArtifact by remember { mutableStateOf<AgentArtifact?>(null) }
    var showPetPicker by remember { mutableStateOf(false) }; var showPetSettings by remember { mutableStateOf(false) }; var feedbackError by remember { mutableStateOf<String?>(null) }; val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope(); val exportShareTitle = tr(R.string.export_share_title); val exportFailedFmt = tr(R.string.export_failed_fmt, "%s")
    val conversation = state.conversation; val selectedModel = state.selectedModelChoice
    val localModelName = selectedModel?.name ?: if (conversation?.modelId.isNullOrBlank()) tr(R.string.chat_models_sheet_title) else tr(R.string.chat_no_model); val activeExternal = state.activeExternalProvider
    val modelName = when {
        activeExternal != null -> "云端 · ${activeExternal.name} (${activeExternal.modelName})"
        state.agentModeEnabled -> tr(R.string.agent_local_header_fmt, localModelName); else -> localModelName
    }
    val headerModelTitle = when {
        activeExternal != null -> compactChatModelTitle(
            activeExternal.modelName.trim().substringAfterLast('/').ifBlank { activeExternal.name }
        )
        else -> compactChatModelTitle(localModelName)
    }
    val activeCaps = if (activeExternal != null) ModelCapabilityProfile.MULTI_TIER_THINKING else (selectedModel?.capabilities ?: ModelCapabilityProfile.BINARY_THINKING)
    val rawReasoningEffort = conversation?.reasoningEffort ?: ReasoningEffort.XHigh
    val effectiveEffort = activeCaps.normalize(rawReasoningEffort); val thinking = effectiveEffort.isEnabled; val activeEffortLabel = activeCaps.labelFor(effectiveEffort)
    val loading = state.phase == LlmPhase.Loading; val running = loading || state.phase == LlmPhase.Generating
    val anyFilePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            viewModel.attachFile(uri) { audioUri, fileName ->
                val tvm = transcribeViewModel
                if (tvm == null) {
                    Toast.makeText(context, "当前暂不支持音频转写", Toast.LENGTH_SHORT).show()
                } else {
                    scope.launch {
                        audioImportBusy = true
                        try {
                            val res = tvm.transcribeAudioUriDirect(audioUri)
                            res.onSuccess { (name, text) ->
                                viewModel.attachTranscriptAsDocument(name.ifBlank { fileName }, text)
                            }.onFailure { err ->
                                Toast.makeText(context, err.message ?: "音频识别失败", Toast.LENGTH_LONG).show()
                            }
                        } finally {
                            audioImportBusy = false
                        }
                    }
                }
            }
        }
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
                val captured = tvm.recorder.stop() ?: return@launch; dictatingBusy = true
                try {
                    val res = tvm.transcribeAudioDirect(captured.first)
                    res.onSuccess { text ->
                        val clean = text.trim()
                        if (clean.isNotEmpty() && !clean.startsWith("（未检测到")) { val current = viewModel.state.value.draft; val next = if (current.isBlank()) clean else "$current $clean"; viewModel.updateDraft(next) }
                    }.onFailure { err ->
                        Toast.makeText(context, err.message ?: "语音转写失败", Toast.LENGTH_LONG).show()
                    }
                } finally {
                    dictatingBusy = false; captured.first.delete()
                }
            }
        } else {
            val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (granted) tvm.startRecording() else micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }
    val summarizeActionLabel = tr(R.string.chat_doc_summarize); val keyPointsActionLabel = tr(R.string.chat_doc_keypoints)
    state.alert?.let { message ->
        OmniGlassDialog(
            onDismissRequest = viewModel::clearAlert,
            title = { Text(tr(R.string.common_action_needed)) },
            text = { Text(message) },
            confirmButton = {
                LiquidGlassPill(selected = true, onClick = viewModel::clearAlert) {
                    Text(tr(R.string.common_got_it), color = liquidGlassAccentInk(LocalOmniPalette.current), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
                }
            }
        )
    }
    if (picking) {
        ModelPicker(
            state = state,
            selectedId = conversation?.modelId,
            activeExternalId = state.activeExternalProvider?.id,
            onSelectLocal = { id -> viewModel.selectExternalProvider(null); viewModel.selectModel(id); picking = false },
            onSelectExternal = { id -> viewModel.selectExternalProvider(id); picking = false },
            onManage = { picking = false; onModels() },
            onConfigureExternal = { picking = false; onOpenSettings() },
            onDismiss = { picking = false }
        )
    }
    if (pickingKb) {
        KnowledgeBasePickerSheet(bases = kbState.bases, selectedId = state.selectedKnowledgeBaseId, onSelect = { base -> viewModel.selectKnowledgeBase(base?.id, base?.name); pickingKb = false },
            onManage = { pickingKb = false; onManageKnowledgeBases() }, onDismiss = { pickingKb = false })
    }
    if (pickingAgent) {
        AgentQuickSheet(state = state, onSelectExternal = { id -> viewModel.selectExternalProvider(id); pickingAgent = false },
            onSelectWorkspace = { name -> viewModel.selectOrCreateWorkspace(name) }, onConfigureProviders = { pickingAgent = false; onOpenSettings() }, onDismiss = { pickingAgent = false })
    }
    previewingArtifact?.let { art -> OfflineArtifactPreviewSheet(artifact = art, onDismiss = { previewingArtifact = null }) }
    if (showLiveCall && transcribeViewModel != null && speechViewModel != null) {
        LiveVoiceCallSheet(llmViewModel = viewModel, transcribeViewModel = transcribeViewModel, speechViewModel = speechViewModel, onDismiss = { showLiveCall = false }, onModels = onModels)
    }
    if (editingSystemPrompt) {
        ChatSystemPromptSheet(conversationPrompt = conversation?.systemPrompt, globalPrompt = state.systemPrompt,
            onApplyConversation = { prompt -> viewModel.setConversationSystemPrompt(prompt); editingSystemPrompt = false },
            onSaveGlobal = { prompt -> viewModel.setSystemPrompt(prompt); viewModel.setConversationSystemPrompt(null); editingSystemPrompt = false },
            onResetToGlobal = { viewModel.setConversationSystemPrompt(null); editingSystemPrompt = false }, onDismiss = { editingSystemPrompt = false })
    }
    feedbackError?.let { err -> DiagnosticsFeedbackDialog(errorSummary = err, category = "chat", onDismiss = { feedbackError = null }) }
    val conversationTitle = when (val t = conversation?.title) {
        null -> tr(R.string.nav_chat)
        "新对话" -> tr(R.string.sidebar_new_chat)
        else -> t
    }
    if (showPlusSheet) {
        ChatPlusMenuSheet(
            state = state,
            modelName = modelName,
            activeCaps = activeCaps,
            effectiveEffort = effectiveEffort,
            hasCustomPrompt = !conversation?.systemPrompt.isNullOrBlank(),
            canVoiceInput = transcribeViewModel != null,
            canVoiceCall = transcribeViewModel != null && speechViewModel != null,
            canExport = conversation != null && conversation.messages.isNotEmpty(),
            isRecording = asrState?.isRecording == true,
            onPickFile = { showPlusSheet = false; anyFilePicker.launch(arrayOf("*/*")) },
            onToggleVoiceInput = { showPlusSheet = false; toggleVoiceDictation() },
            onOpenVoiceCall = { showPlusSheet = false; showLiveCall = true },
            onNewChat = { showPlusSheet = false; viewModel.createConversation() },
            onSelectEffort = { effort -> viewModel.setReasoningEffort(effort) },
            onOpenSystemPrompt = { showPlusSheet = false; editingSystemPrompt = true },
            onOpenKnowledgeBase = { showPlusSheet = false; pickingKb = true },
            onOpenAgent = { showPlusSheet = false; pickingAgent = true },
            onOpenModels = { showPlusSheet = false; picking = true },
            onExportMarkdown = {
                showPlusSheet = false
                if (conversation != null) {
                    val md = ExportFormatters.formatConversationMarkdown(conversation, modelName)
                    scope.launch {
                        runCatching {
                            val file = MediaExportBridge.exportTextToMarkdown(context, conversationTitle, md); shareMediaFile(context, file, "text/markdown", exportShareTitle)
                        }.onFailure { err ->
                            Toast.makeText(context, String.format(exportFailedFmt, err.message ?: ""), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onExportPdf = {
                showPlusSheet = false
                if (conversation != null) {
                    val md = ExportFormatters.formatConversationMarkdown(conversation, modelName)
                    scope.launch {
                        runCatching {
                            val file = MediaExportBridge.exportTextToPdf(context, conversationTitle, md); shareMediaFile(context, file, "application/pdf", exportShareTitle)
                        }.onFailure { err ->
                            Toast.makeText(context, String.format(exportFailedFmt, err.message ?: ""), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            },
            onDismiss = { showPlusSheet = false }
        )
    }
    val emptyChat = state.ready && conversation?.messages.isNullOrEmpty()
    WorkspaceScaffold(
        title = when {
            !state.ready -> ""
            !state.modelReady -> tr(R.string.common_open_models)
            else -> headerModelTitle
        },
        subtitle = null,
        titleFontSize = 12.5.sp,
        onMenu = onMenu,
        onTitleClick = {
            if (state.ready && !state.busy) {
                if (!state.modelReady) onModels() else picking = true
            }
        },
        titleDropdownCue = state.ready,
        menuAnchor = SpotlightAnchor.MenuButton,
        headerAnchor = SpotlightAnchor.ChatModelHeader,
        blurContent = !emptyChat,
        composer = { haze ->
            val attachedDoc = state.attachedDocument; val attachedImg = state.attachedImagePath; val docProgress = state.documentProgress; val pendingApproval = state.pendingApproval
            val queuedFollowUp = state.queuedFollowUp; val showMidGenControls = state.busy && state.draft.isNotBlank(); val isRecording = asrState?.isRecording == true
            val hasStatus = loading || state.documentLoading || audioImportBusy || dictatingBusy || isRecording || attachedImg != null || attachedDoc != null || docProgress != null || pendingApproval != null || queuedFollowUp != null || showMidGenControls || !state.agentStatusMessage.isNullOrBlank() || state.error != null
            val status: (@Composable () -> Unit)? = if (hasStatus) ({
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (pendingApproval != null) { AgentApprovalInlineCard(request = pendingApproval, onApprove = { viewModel.resolvePendingApproval(true) }, onDecline = { viewModel.resolvePendingApproval(false) }) }
                    if (queuedFollowUp != null) {
                        LiquidGlassControl(kind = GlassSurfaceKind.Frosted, shape = RoundedCornerShape(12.dp), radiusDp = 12.dp, modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text("已排队：${queuedFollowUp.take(36)}", color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                TextButton(onClick = { viewModel.steerNow(queuedFollowUp) }, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
                                    Text("立即插话", style = MaterialTheme.typography.labelSmall)
                                }
                                IconButton(onClick = viewModel::clearQueuedFollowUp, modifier = Modifier.size(24.dp)) {
                                    Icon(Icons.Outlined.Close, tr(R.string.common_cancel), tint = OmniColors.Dim, modifier = Modifier.size(15.dp))
                                }
                            }
                        }
                    }
                    if (showMidGenControls) {
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { viewModel.queueFollowUp(state.draft) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                                Text("排队发送", style = MaterialTheme.typography.labelSmall, color = OmniColors.Ink)
                            }
                            Spacer(Modifier.width(4.dp))
                            TextButton(onClick = { viewModel.steerNow(state.draft) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)) {
                                Text("打断并立即发送", style = MaterialTheme.typography.labelSmall, color = OmniColors.Accent)
                            }
                        }
                    }
                    if (isRecording) {
                        LiquidGlassControl(kind = GlassSurfaceKind.Tinted, shape = RoundedCornerShape(14.dp), radiusDp = 14.dp, tintColor = OmniColors.AccentSoft.copy(alpha = if (LocalOmniPalette.current.dark) 0.85f else 0.92f), alertRimColor = OmniColors.Accent.copy(alpha = 0.4f), modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Icon(Icons.Outlined.Mic, null, tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                                Text("${tr(R.string.chat_voice_input)} · ${asrState?.recordingSec ?: 0}s", color = OmniColors.Accent, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                                TextButton(onClick = { toggleVoiceDictation() }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp)) {
                                    Text(tr(R.string.common_stop), color = OmniColors.Accent, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                    } else if (dictatingBusy || audioImportBusy) {
                        Text(if (audioImportBusy) "正在识别音频内容…" else "正在转写语音…", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.documentLoading) { Text(tr(R.string.chat_doc_reading), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall) }
                    if (attachedImg != null) { AttachedImageBar(imagePath = attachedImg, visionReady = activeExternal != null || selectedModel?.supportsVision == true, busy = state.busy, onClear = viewModel::clearAttachedImage) }
                    if (attachedDoc != null) {
                        AttachedDocumentBar(doc = attachedDoc, busy = state.busy, onSummarize = { viewModel.runDocumentAction(DocumentQuickAction.Summarize, summarizeActionLabel) },
                            onKeyPoints = { viewModel.runDocumentAction(DocumentQuickAction.KeyPoints, keyPointsActionLabel) }, onClear = viewModel::clearAttachedDocument)
                    }
                    if (docProgress != null) {
                        val stageText = when (docProgress.stage) {
                            DocumentSummaryStage.SinglePass -> tr(R.string.chat_doc_stage_single); DocumentSummaryStage.MapChunk -> tr(R.string.chat_doc_stage_chunk, docProgress.currentChunk, docProgress.totalChunks)
                            DocumentSummaryStage.ReduceFinal -> tr(R.string.chat_doc_stage_reduce)
                        }
                        Text(stageText, color = OmniColors.Accent, style = MaterialTheme.typography.bodySmall)
                    } else if (!state.agentStatusMessage.isNullOrBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CircularProgressIndicator(Modifier.size(12.dp), strokeWidth = 1.6.dp, color = OmniColors.Accent)
                            Text(state.agentStatusMessage.orEmpty(), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                        }
                    } else if (loading) {
                        Text(tr(R.string.chat_loading_model), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
                    }
                    state.error?.let { errMsg ->
                        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(errMsg, color = OmniColors.Danger, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            TextButton(onClick = { feedbackError = errMsg }, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                                Text("反馈日志", style = MaterialTheme.typography.labelSmall, color = OmniColors.Accent)
                            }
                            if (activeExternal != null) { TextButton(onClick = viewModel::fallbackToLocalBrain) { Text("切回本地模型", style = MaterialTheme.typography.labelSmall) } }
                        }
                    }
                }
            }) else null
            Column(Modifier.fillMaxWidth()) {
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    // Give the actual approval controls priority over the companion in short windows.
                    if (maxHeight >= 350.dp && pendingApproval == null) {
                        InAppPetBar(llmState = state, speechViewModel = speechViewModel,
                            onOpenPicker = { showPetPicker = true }, onOpenSettings = { showPetSettings = true })
                    }
                }
                OmniComposer(
                    hazeState = haze.takeUnless { emptyChat },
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
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.horizontalScroll(rememberScrollState())
                        ) {
                            LiquidGlassControl(
                                kind = GlassSurfaceKind.Clear,
                                onClick = { showPlusSheet = true },
                                enabled = !state.busy,
                                shape = androidx.compose.foundation.shape.CircleShape,
                                radiusDp = 999.dp,
                                modifier = Modifier.size(40.dp).spotlightAnchor(SpotlightAnchor.ChatComposerTools)
                                    .liquidGlassInteractive(enabled = !state.busy, swellAmount = 0.06f)
                            ) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(Icons.Outlined.Add, contentDescription = tr(R.string.common_more_actions), tint = if (state.busy) OmniColors.Dim else OmniColors.Ink, modifier = Modifier.size(22.dp))
                                }
                            }
                            // Only surface compact active-mode pills when the user explicitly enabled a mode
                            if (thinking) {
                                ComposerChip(label = if (activeEffortLabel == "on") tr(R.string.chat_deep_thinking) else activeEffortLabel, onClick = { showPlusSheet = true }, icon = Icons.Outlined.Psychology, enabled = !state.busy, selected = true,
                                    contentDescription = tr(R.string.chat_deep_thinking))
                            }
                            if (state.selectedKnowledgeBaseId != null) {
                                ComposerChip(label = state.selectedKnowledgeBaseName?.take(10).orEmpty(), onClick = { pickingKb = true }, icon = Icons.AutoMirrored.Outlined.LibraryBooks,
                                    enabled = !state.busy, selected = true, contentDescription = tr(R.string.nav_knowledge_base))
                            }
                            if (state.agentModeEnabled || activeExternal != null) {
                                ComposerChip(
                                    label = when {
                                        activeExternal != null -> activeExternal.name.take(10)
                                        state.activeWorkspaceName == AgentWorkspaceManager.DEFAULT_WORKSPACE -> "Agent"
                                        else -> state.activeWorkspaceName.take(10)
                                    },
                                    onClick = { pickingAgent = true },
                                    icon = Icons.Outlined.Hub,
                                    enabled = !state.busy,
                                    selected = true,
                                    contentDescription = tr(R.string.agent_harness_title)
                                )
                            }
                        }
                    }
                )
            }
        }
    ) { padding ->
        val readAloudNeedModel = tr(R.string.chat_read_aloud_need_model); val isDarkCanvas = OmniColors.Surface.red < 0.5f
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val showAgentSidePane = !emptyChat && maxWidth >= 840.dp && (state.agentModeEnabled || activeExternal != null)
            Row(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    Transcript(
                        state = state,
                        padding = padding,
                        onRegenerate = viewModel::regenerateLast,
                        onQuickPrompt = { prompt -> viewModel.updateDraft(prompt) },
                        activeReadAloudId = speechState?.chatReadAloudMessageId,
                        readAloudSynthesizing = speechState?.running == true,
                        readAloudPlaying = speechState?.isPlaying == true,
                        onReadAloud = if (speechViewModel != null) { msg ->
                            val voiceBinding = com.tiggy.bako.pets.PetRepository.state.value.effectiveVoiceBinding()
                            speechViewModel.speakWithPetVoice(messageId = msg.id, markdownContent = msg.content, voiceId = voiceBinding.voiceId, emotion = voiceBinding.emotion,
                                voiceProfileId = voiceBinding.voiceProfileId, forceLocal = conversation?.requiresLocalGuiIsolation == true) {
                                Toast.makeText(context, readAloudNeedModel, Toast.LENGTH_SHORT).show()
                            }
                        } else null,
                        onShareCard = { msg, promptText ->
                            scope.launch {
                                runCatching {
                                    val png = withContext(Dispatchers.IO) {
                                        renderReplyShareCardToPng(context = context, replyMarkdown = msg.content, promptText = promptText, modelName = modelName, darkTheme = isDarkCanvas)
                                    }
                                    context.startActivity(android.content.Intent.createChooser(ShareCardRenderer.buildShareIntent(context, png), exportShareTitle))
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
                    TabletWorkspaceInspectorPane(state = state, padding = padding, onOpenArtifact = { previewingArtifact = it }, onOpenAgentSheet = { pickingAgent = true })
                }
            }
        }
    }
    if (showPetPicker) { PetPickerSheet(onDismiss = { showPetPicker = false }, onOpenSettings = { showPetSettings = true }) }
    if (showPetSettings) { PetSettingsSheet(speechViewModel = speechViewModel, onDismiss = { showPetSettings = false }, onOpenPicker = { showPetPicker = true }) }
}

@Composable private fun TabletWorkspaceInspectorPane(state: LlmUiState, padding: PaddingValues, onOpenArtifact: (AgentArtifact) -> Unit, onOpenAgentSheet: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val files = remember(state.activeWorkspaceName, state.workspaces, state.phase) {
        runCatching {
            val dir = AgentWorkspaceManager.get(context).activeWorkspaceDir(); dir.listFiles()?.filter { it.isFile }
                ?.sortedByDescending { it.lastModified() }
                ?.take(30).orEmpty()
        }.getOrDefault(emptyList())
    }
    Column(modifier = Modifier.width(268.dp).fillMaxHeight().background(OmniColors.Surface)
        .padding(start = 12.dp, end = 12.dp, top = padding.calculateTopPadding() + 12.dp, bottom = padding.calculateBottomPadding() + 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            SectionLabel("工作区 · ${state.activeWorkspaceName}", Modifier.weight(1f))
            TextButton(onClick = onOpenAgentSheet, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) { Text("切换", style = MaterialTheme.typography.labelSmall) }
        }
        if (files.isEmpty()) {
            Text("暂无文件，可让 Agent 生成 HTML / SVG / 代码并预览。", color = OmniColors.Dim, style = MaterialTheme.typography.bodySmall)
        } else {
            LazyColumn(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(files, key = { it.absolutePath }) { f ->
                    val mime = WorkspaceFileOps.guessMimeType(f.name); val previewable = WorkspaceFileOps.isPreviewableWebArtifact(mime, f.absolutePath)
                    Surface(onClick = { onOpenArtifact(AgentArtifact(kind = AgentArtifactKind.Document, filePath = f.absolutePath, mimeType = mime, label = f.name, summary = "${f.length()}B")) },
                        shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Icon(if (previewable) Icons.Outlined.Visibility else Icons.Outlined.Code, null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp))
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
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line); Text("已加载 ${state.discoveredSkills.size} 个 SKILL.md", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable private fun Transcript(state: LlmUiState, padding: PaddingValues, onRegenerate: () -> Unit, onQuickPrompt: (String) -> Unit = {}, activeReadAloudId: String? = null, readAloudSynthesizing: Boolean = false,
    readAloudPlaying: Boolean = false, onReadAloud: ((LlmMessage) -> Unit)? = null, onShareCard: ((LlmMessage, String?) -> Unit)? = null, onPreviewImage: (String) -> Unit = {},
    onPreviewArtifact: (AgentArtifact) -> Unit = {}, previewingAudioPath: String? = null, onTogglePlayAudio: ((String) -> Unit)? = null) {
    val conversation = state.conversation; val messages = conversation?.messages.orEmpty()
    if (!state.ready) {
        return
    }
    if (messages.isEmpty()) {
        Box(
            modifier = Modifier.fillMaxSize().padding(padding).padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                StarBakoLink()
                if (state.modelReady && (state.agentModeEnabled || state.activeExternalProvider != null)) {
                    ChatShortcuts(onQuickPrompt = onQuickPrompt)
                }
            }
        }
        return
    }
    val listState = key(conversation?.id) {
        rememberLazyListState(initialFirstVisibleItemIndex = (messages.size - 1).coerceAtLeast(0))
    }
    val atBottom by remember { derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index == listState.layoutInfo.totalItemsCount - 1 } }
    LaunchedEffect(conversation?.id, messages.size) { if (messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex, 100_000) }
    val tail = messages.lastOrNull()?.let { it.content.length + it.reasoning.length + it.toolTraces.size * 100 + it.artifacts.size * 100 + it.timeline.sumOf { e -> e.text.length + (e.trace?.resultSummary?.length ?: 0) + 20 } }
    LaunchedEffect(tail, messages.lastOrNull()?.usage) { if (atBottom && messages.isNotEmpty()) listState.scrollToItem(messages.lastIndex, 100_000) }
    LazyColumn(state = listState, modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = padding.calculateTopPadding() + 12.dp, bottom = padding.calculateBottomPadding() + 12.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
        val lastId = messages.last().id
        items(messages.size, key = { messages[it].id }) { idx ->
            val message = messages[idx]
            val prevUserPrompt = if (message.role == "assistant") {
                (idx - 1 downTo 0).firstOrNull { messages[it].role == "user" }?.let { messages[it].content }
            } else null
            ReadingColumn {
                val isLast = message.id == lastId
                MessageItem(message = message, canRegenerate = isLast && !state.busy && message.role == "assistant",
                    onRegenerate = onRegenerate, readAloudBusy = activeReadAloudId == message.id && readAloudSynthesizing, readAloudPlaying = activeReadAloudId == message.id && readAloudPlaying,
                    onReadAloud = if (onReadAloud != null && !state.busy && message.role == "assistant") ({ onReadAloud(message) }) else null,
                    onShareCard = if (onShareCard != null && message.role == "assistant") ({ onShareCard(message, prevUserPrompt) }) else null, onPreviewImage = onPreviewImage,
                    onPreviewArtifact = onPreviewArtifact, previewingAudioPath = previewingAudioPath, onTogglePlayAudio = onTogglePlayAudio)
            }
        }
    }
}

@Composable private fun MessageItem(message: LlmMessage, canRegenerate: Boolean = false, onRegenerate: () -> Unit = {}, readAloudBusy: Boolean = false, readAloudPlaying: Boolean = false,
    onReadAloud: ((() -> Unit))? = null, onShareCard: (() -> Unit)? = null, onPreviewImage: (String) -> Unit = {}, onPreviewArtifact: (AgentArtifact) -> Unit = {}, previewingAudioPath: String? = null,
    onTogglePlayAudio: ((String) -> Unit)? = null) {
    val context = androidx.compose.ui.platform.LocalContext.current; val copiedToast = tr(R.string.common_copied); val copyLabel = tr(R.string.chat_copy_reply)
    if (message.role == "user") {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            message.imagePath?.let { path ->
                val bmp = remember(path) { runCatching { File(path).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) } }.getOrNull() }
                if (bmp != null) { Image(bitmap = bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(160.dp).clip(RoundedCornerShape(14.dp))) }
            }
            SelectionContainer { RequestBubble(message.content) }
        }
        return
    }
    Column(Modifier.fillMaxWidth()) {
        if (message.timeline.isNotEmpty()) {
            AgentTimelineContent(messageId = message.id, timeline = message.timeline, isStreaming = message.status == LlmMessageStatus.Streaming)
        } else {
            if (message.reasoning.isNotBlank()) {
                ThinkingDisclosureBlock(
                    blockKey = "${message.id}:legacy_reasoning",
                    reasoning = message.reasoning,
                    thinkingNow = message.status == LlmMessageStatus.Streaming && message.content.isBlank()
                )
            }
            if (message.toolTraces.isNotEmpty()) { AgentToolTracesBlock(message.id, message.toolTraces) }
            if (message.content.isNotBlank()) {
                LlmMarkdown(message.content)
            } else if (message.status == LlmMessageStatus.Streaming && message.reasoning.isBlank() && message.toolTraces.isEmpty()) {
                CircularProgressIndicator(Modifier.size(18.dp), color = OmniColors.Accent, strokeWidth = 2.dp)
            }
        }
        if (message.artifacts.isNotEmpty()) {
            AgentArtifactsBlock(artifacts = message.artifacts, onPreviewImage = onPreviewImage, onPreviewArtifact = onPreviewArtifact, previewingAudioPath = previewingAudioPath, onTogglePlayAudio = onTogglePlayAudio)
        }
        if (message.citations.isNotEmpty()) { CitationsDisclosure(message.id, message.citations) }
        val status = when (message.status) {
            LlmMessageStatus.Complete, LlmMessageStatus.Streaming -> null; LlmMessageStatus.Cancelled -> tr(R.string.chat_stopped); LlmMessageStatus.Interrupted -> tr(R.string.chat_interrupted)
            LlmMessageStatus.MaxTokens -> if (message.reasoning.isNotBlank() && message.content.isBlank()) {
                tr(R.string.chat_think_limit)
            } else tr(R.string.chat_limit_reached)
            LlmMessageStatus.Failed -> tr(R.string.chat_failed)
        }
        status?.let { Text(it, color = if (message.status == LlmMessageStatus.Failed) OmniColors.Danger else OmniColors.Dim, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp)) }
        message.usage?.let { ReplyUsage(it) }
        if (message.status != LlmMessageStatus.Streaming && (message.content.isNotBlank() || canRegenerate)) {
            Row(Modifier.offset(x = (-10).dp), verticalAlignment = Alignment.CenterVertically) {
                if (message.content.isNotBlank()) {
                    IconButton(
                        onClick = {
                            runCatching {
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                clipboard.setPrimaryClip(ClipData.newPlainText(copyLabel, message.content)); Toast.makeText(context, copiedToast, Toast.LENGTH_SHORT).show()
                            }
                        },
                        modifier = Modifier.size(40.dp)
                    ) {
                        Icon(Icons.Outlined.ContentCopy, copyLabel, tint = OmniColors.Dim, modifier = Modifier.size(17.dp))
                    }
                    if (onShareCard != null) { IconButton(onClick = onShareCard, modifier = Modifier.size(40.dp)) { Icon(Icons.Outlined.Share, "生成分享卡", tint = OmniColors.Dim, modifier = Modifier.size(17.dp)) } }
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
                    IconButton(onClick = onRegenerate, modifier = Modifier.size(40.dp)) { Icon(Icons.Outlined.Refresh, tr(R.string.chat_regenerate), tint = OmniColors.Dim, modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

@Composable private fun AgentApprovalInlineCard(request: AgentApprovalRequest, onApprove: () -> Unit, onDecline: () -> Unit) {
    Surface(shape = RoundedCornerShape(14.dp), color = OmniColors.Surface, border = BorderStroke(0.8.dp, OmniColors.Warning.copy(alpha = 0.55f)), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(Icons.Outlined.WarningAmber, null, tint = OmniColors.Warning, modifier = Modifier.size(16.dp))
                Text("确认执行 ${request.toolName}", color = OmniColors.Ink, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            }
            Text(request.riskSummary, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
            if (request.argumentsSummary.isNotBlank()) {
                Text(request.argumentsSummary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onDecline) { Text("取消", color = OmniColors.Muted) }; Spacer(Modifier.width(6.dp))
                Button(onClick = onApprove, shape = RoundedCornerShape(10.dp), colors = ButtonDefaults.buttonColors(containerColor = OmniColors.Accent), contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                    Text("允许执行", style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

@Composable private fun ThinkingDisclosureBlock(blockKey: String, reasoning: String, thinkingNow: Boolean) {
    var expanded by remember(blockKey) { mutableStateOf(false) }
    Row(Modifier.heightIn(min = 38.dp).clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
        Text(if (thinkingNow) tr(R.string.chat_thinking_now) else tr(R.string.chat_thinking_process), color = OmniColors.Muted, style = MaterialTheme.typography.labelMedium)
        Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = OmniColors.Muted, modifier = Modifier.padding(start = 2.dp).size(17.dp))
    }
    if (expanded) {
        Row(Modifier.height(IntrinsicSize.Min).padding(bottom = 8.dp)) {
            Box(Modifier.width(2.dp).fillMaxHeight().background(OmniColors.Line))
            Text(reasoning, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 12.dp))
        }
    }
}

@Composable private fun AgentTimelineContent(messageId: String, timeline: List<AgentTimelineEntry>, isStreaming: Boolean) {
    var idx = 0
    while (idx < timeline.size) {
        val entry = timeline[idx]
        when (entry.kind) {
            AgentTimelineKind.Reasoning -> {
                if (entry.text.isNotBlank()) {
                    val thinkingNow = isStreaming && idx == timeline.lastIndex
                    ThinkingDisclosureBlock(blockKey = "$messageId:${entry.id}", reasoning = entry.text, thinkingNow = thinkingNow)
                }
                idx++
            }
            AgentTimelineKind.Text -> {
                if (entry.text.isNotBlank()) {
                    LlmMarkdown(entry.text)
                    if (idx < timeline.lastIndex) Spacer(Modifier.height(6.dp))
                }
                idx++
            }
            AgentTimelineKind.ToolCall -> {
                val startIdx = idx
                val groupedTraces = buildList {
                    while (idx < timeline.size && timeline[idx].kind == AgentTimelineKind.ToolCall) {
                        timeline[idx].trace?.let(::add)
                        idx++
                    }
                }
                if (groupedTraces.isNotEmpty()) {
                    AgentToolTracesBlock(messageId = "$messageId:tools_$startIdx", traces = groupedTraces)
                }
            }
        }
    }
}

@Composable private fun AgentToolTracesBlock(messageId: String, traces: List<AgentToolTrace>) {
    var expanded by remember(messageId) { mutableStateOf(traces.any { it.status == "running" || it.diff.isNotBlank() }) }; val anyRunning = traces.any { it.status == "running" }
    Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (anyRunning) {
                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 1.8.dp, color = OmniColors.Accent)
                } else { Icon(Icons.Outlined.Hub, null, tint = OmniColors.Accent, modifier = Modifier.size(15.dp)) }
                Text(tr(R.string.agent_trace_header_fmt, traces.size), color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = OmniColors.Dim, modifier = Modifier.size(16.dp))
            }
            if (expanded) {
                traces.forEach { trItem ->
                    val statusColor = when (trItem.status) { "error" -> OmniColors.Danger; "denied" -> OmniColors.Warning; "running" -> OmniColors.Accent; else -> OmniColors.Success }
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(trItem.toolName, color = statusColor, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium)
                            if (trItem.argumentsSummary.isNotBlank()) {
                                Text(trItem.argumentsSummary, color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace), maxLines = 1,
                                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                            }
                            if (trItem.elapsedMs > 0L) { Text(String.format(Locale.US, "%.1fs", trItem.elapsedMs / 1000f), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall) }
                        }
                        if (trItem.resultSummary.isNotBlank()) { Text(trItem.resultSummary, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                        if (trItem.diff.isNotBlank()) { AgentCodeDiffCard(trItem.diff) }
                    }
                }
            }
        }
    }
}

@Composable private fun AgentCodeDiffCard(diff: String) {
    val lines = remember(diff) { diff.lines().take(24) }
    Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Surface, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth().padding(top = 2.dp)) {
        Column(modifier = Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
            lines.forEach { line ->
                val lineColor = when {
                    line.startsWith("+") && !line.startsWith("+++") -> OmniColors.Success
                    line.startsWith("-") && !line.startsWith("---") -> OmniColors.Danger
                    line.startsWith("@@") -> OmniColors.Accent
                    else -> OmniColors.Muted
                }
                Text(text = line, color = lineColor, style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace))
            }
        }
    }
}

@Composable private fun AgentArtifactsBlock(artifacts: List<AgentArtifact>, onPreviewImage: (String) -> Unit, onPreviewArtifact: (AgentArtifact) -> Unit, previewingAudioPath: String?,
    onTogglePlayAudio: ((String) -> Unit)?) {
    @Suppress("UNUSED_VARIABLE") val ignoredPreviewAudio = previewingAudioPath
    @Suppress("UNUSED_VARIABLE") val ignoredToggleAudio = onTogglePlayAudio
    Column(Modifier.fillMaxWidth().padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        artifacts.forEach { art ->
            when (art.kind) {
                AgentArtifactKind.Image -> ChatInlineImageCard(artifact = art, onPreviewImage = onPreviewImage)
                AgentArtifactKind.Audio -> ChatInlineAudioCard(artifact = art)
                AgentArtifactKind.Video -> ChatInlineVideoCard(artifact = art)
                AgentArtifactKind.Document -> {
                    val isWebPreview = WorkspaceFileOps.isPreviewableWebArtifact(art.mimeType, art.filePath)
                    Surface(onClick = { onPreviewArtifact(art) }, shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(if (isWebPreview) Icons.Outlined.Visibility else Icons.Outlined.Code, null, tint = OmniColors.Accent, modifier = Modifier.size(18.dp))
                            Column(Modifier.weight(1f)) {
                                Text(art.label, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(if (isWebPreview) "点击离线沙盒预览 / 导出 · ${art.summary.ifBlank { art.mimeType }}" else "${art.summary.ifBlank { File(art.filePath).name }} · 点击查看源码 / 导出",
                                    color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
                else -> {
                    Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                        Text("${art.label} · ${art.summary.ifBlank { File(art.filePath).name }}", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(10.dp))
                    }
                }
            }
        }
    }
}

@Composable private fun AgentQuickSheet(state: LlmUiState, onSelectExternal: (String?) -> Unit, onSelectWorkspace: (String) -> String?, onConfigureProviders: () -> Unit,
    onDismiss: () -> Unit) {
    var newWorkspaceName by remember { mutableStateOf("") }; var workspaceError by remember { mutableStateOf<String?>(null) }
    OmniSheet(title = tr(R.string.agent_harness_title), onDismiss = onDismiss) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr(R.string.agent_harness_subtitle), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall)
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line); SectionLabel("代码工作区 (${state.activeWorkspaceName})")
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val names = (listOf(state.activeWorkspaceName) + state.workspaces.map { it.name }).distinct()
                items(names) { wsName ->
                    val info = state.workspaces.firstOrNull { it.name == wsName }; val label = if (info != null && info.fileCount > 0) "$wsName (${info.fileCount})" else wsName
                    ComposerChip(label = label, icon = Icons.Outlined.FolderOpen, selected = wsName == state.activeWorkspaceName, onClick = { onSelectWorkspace(wsName) })
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OmniTextField(value = newWorkspaceName, onValueChange = { newWorkspaceName = it; workspaceError = null }, label = "新建/切换项目工作区（如 demo-web）", modifier = Modifier.weight(1f))
                TextButton(
                    onClick = {
                        val err = onSelectWorkspace(newWorkspaceName)
                        if (err == null) {
                            newWorkspaceName = ""; workspaceError = null
                        } else { workspaceError = err }
                    },
                    enabled = newWorkspaceName.isNotBlank()
                ) {
                    Text("切换")
                }
            }
            workspaceError?.let { Text(it, color = OmniColors.Danger, style = MaterialTheme.typography.labelSmall) }
            if (state.discoveredSkills.isNotEmpty() || state.externalMcpServers.isNotEmpty()) {
                Text("已发现 ${state.discoveredSkills.size} 个 SKILL.md · 已配置 ${state.externalMcpServers.count { it.enabled }} 个外部 MCP", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
            }
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line); SectionLabel(tr(R.string.agent_active_brain_section))
            Surface(onClick = { onSelectExternal(null) }, shape = RoundedCornerShape(12.dp), color = if (state.activeExternalProviderId == null) OmniColors.AccentSoft else OmniColors.Field,
                modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = state.activeExternalProviderId == null, onClick = { onSelectExternal(null) }, colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent))
                    Column(Modifier.padding(start = 4.dp)) {
                        Text(tr(R.string.agent_brain_local_title), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium)
                        Text(tr(R.string.agent_brain_local_detail), color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            state.externalProviders.filter { it.enabled }.forEach { provider ->
                val sel = state.activeExternalProviderId == provider.id
                Surface(onClick = { onSelectExternal(provider.id) }, shape = RoundedCornerShape(12.dp), color = if (sel) OmniColors.AccentSoft else OmniColors.Field, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = sel, onClick = { onSelectExternal(provider.id) }, colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent))
                        Column(Modifier.padding(start = 4.dp)) {
                            Text(provider.name, color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium)
                            Text("${provider.protocol.displayName} · ${provider.modelName}", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
            TextButton(onClick = onConfigureProviders, modifier = Modifier.align(Alignment.End)) { Text(tr(R.string.agent_manage_providers)) }
        }
    }
}

@Composable private fun CitationsDisclosure(messageId: String, citations: List<LlmCitation>) {
    var expanded by remember(messageId) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp)) {
        Row(Modifier.heightIn(min = 34.dp).clip(RoundedCornerShape(8.dp)).clickable { expanded = !expanded }, verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Outlined.LibraryBooks, null, tint = OmniColors.Accent, modifier = Modifier.size(15.dp)); Spacer(Modifier.width(5.dp))
            Text(tr(R.string.kb_citations_fmt, citations.size), color = OmniColors.Muted, style = MaterialTheme.typography.labelMedium)
            Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null, tint = OmniColors.Muted, modifier = Modifier.padding(start = 2.dp).size(16.dp))
        }
        if (expanded) {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                citations.forEachIndexed { idx, cite ->
                    Surface(shape = RoundedCornerShape(10.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text("[${idx + 1}] ${cite.docName} · #${cite.chunkIndex + 1}", color = OmniColors.Ink, style = MaterialTheme.typography.labelSmall)
                            Text(cite.snippet, color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun ChatSystemPromptSheet(conversationPrompt: String?, globalPrompt: String, onApplyConversation: (String) -> Unit, onSaveGlobal: (String) -> Unit, onResetToGlobal: () -> Unit, onDismiss: () -> Unit
    ) {
    val isPerChat = !conversationPrompt.isNullOrBlank(); var draft by remember(conversationPrompt, globalPrompt) { mutableStateOf(conversationPrompt?.takeIf { it.isNotBlank() } ?: globalPrompt) }
    val presetLabels = mapOf("default" to tr(R.string.chat_sys_preset_default), "concise" to tr(R.string.chat_sys_preset_concise),
        "translator" to tr(R.string.chat_sys_preset_translator), "coding" to tr(R.string.chat_sys_preset_coding), "analyst" to tr(R.string.chat_sys_preset_analyst))
    OmniSheet(tr(R.string.settings_system_prompt), onDismiss) {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(tr(if (isPerChat) R.string.chat_sys_scope_session else R.string.chat_sys_scope_global), color = if (isPerChat) OmniColors.Accent else OmniColors.Muted, style = MaterialTheme.typography.labelSmall)
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(LlmConversation.PRESETS, key = { it.id }) { preset ->
                    ComposerChip(label = presetLabels[preset.id] ?: preset.id, onClick = { draft = preset.prompt }, selected = draft.trim() == preset.prompt.trim())
                }
            }
            OmniTextField(value = draft, onValueChange = { draft = it.take(LlmConversation.MAX_SYSTEM_PROMPT_CHARS) }, label = tr(R.string.settings_system_prompt),
                placeholder = LlmConversation.SYSTEM_PROMPT, minLines = 4, maxLines = 8, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (isPerChat) { TextButton(onClick = onResetToGlobal) { Text(tr(R.string.chat_sys_use_global), color = OmniColors.Muted) } }
                Spacer(Modifier.weight(1f)); TextButton(onClick = { onSaveGlobal(draft.trim().ifBlank { LlmConversation.SYSTEM_PROMPT }) }) { Text(tr(R.string.chat_sys_save_global), color = OmniColors.Muted) }
                TextButton(onClick = { onApplyConversation(draft) }) { Text(tr(R.string.chat_sys_apply_session), color = OmniColors.Accent) }
            }
        }
    }
}

@Composable private fun KnowledgeBasePickerSheet(bases: List<KnowledgeBaseSummary>, selectedId: String?, onSelect: (KnowledgeBaseSummary?) -> Unit, onManage: () -> Unit, onDismiss: () -> Unit) {
    OmniSheet(tr(R.string.kb_picker_title), onDismiss) {
        Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
            SettingRow(title = tr(R.string.kb_picker_none), onClick = { onSelect(null) },
                trailing = { RadioButton(selected = selectedId == null, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim)) })
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            bases.forEach { base ->
                SettingRow(title = base.name, detail = tr(R.string.kb_stats_fmt, base.documentCount, base.chunkCount, base.embeddedChunkCount), onClick = { onSelect(base) },
                    trailing = { RadioButton(selected = base.id == selectedId, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim)) })
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SettingRow(title = tr(R.string.kb_manage_action), detail = tr(R.string.kb_empty_subtitle), onClick = onManage,
                trailing = { Icon(Icons.AutoMirrored.Outlined.LibraryBooks, null, tint = OmniColors.Muted, modifier = Modifier.size(20.dp)) })
        }
    }
}

@Composable private fun AttachedImageBar(imagePath: String, visionReady: Boolean, busy: Boolean, onClear: () -> Unit) {
    val bmp = remember(imagePath) { runCatching { File(imagePath).takeIf { it.isFile }?.let { BitmapFactory.decodeFile(it.absolutePath) } }.getOrNull() }
    Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (bmp != null) {
                Image(bitmap = bmp.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)))
            } else { Icon(Icons.Outlined.AddPhotoAlternate, null, tint = OmniColors.Accent, modifier = Modifier.size(22.dp)) }
            Column(Modifier.weight(1f)) {
                Text(tr(R.string.chat_image_attached_title), color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (visionReady) tr(R.string.chat_image_vision_ready) else tr(R.string.chat_image_missing_mmproj),
                    color = if (visionReady) OmniColors.Muted else OmniColors.Warning, style = MaterialTheme.typography.labelSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            IconButton(onClick = onClear, enabled = !busy, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, tr(R.string.chat_doc_remove), tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
        }
    }
}

@Composable private fun AttachedDocumentBar(doc: ExtractedDocument, busy: Boolean, onSummarize: () -> Unit, onKeyPoints: () -> Unit, onClear: () -> Unit) {
    Surface(shape = RoundedCornerShape(12.dp), color = OmniColors.Field, border = BorderStroke(0.5.dp, OmniColors.Line), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Description, null, tint = OmniColors.Accent, modifier = Modifier.size(16.dp)); Spacer(Modifier.width(6.dp))
                Column(Modifier.weight(1f)) {
                    Text(doc.fileName, color = OmniColors.Ink, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val meta = if (doc.isLikelyScannedPdf) { tr(R.string.chat_doc_scanned_pdf_warn) } else { tr(R.string.chat_doc_chars_fmt, doc.text.length) }
                    Text(meta, color = if (doc.isLikelyScannedPdf) OmniColors.Warning else OmniColors.Muted, style = MaterialTheme.typography.labelSmall)
                }
                IconButton(onClick = onClear, enabled = !busy, modifier = Modifier.size(32.dp)) { Icon(Icons.Outlined.Close, tr(R.string.chat_doc_remove), tint = OmniColors.Muted, modifier = Modifier.size(16.dp)) }
            }
            if (!busy && doc.text.isNotBlank()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ComposerChip(label = tr(R.string.chat_doc_summarize), onClick = onSummarize); ComposerChip(label = tr(R.string.chat_doc_keypoints), onClick = onKeyPoints)
                }
            }
        }
    }
}

@Composable private fun ChatPlusMenuSheet(
    state: LlmUiState,
    modelName: String,
    activeCaps: ModelCapabilityProfile,
    effectiveEffort: ReasoningEffort,
    hasCustomPrompt: Boolean,
    canVoiceInput: Boolean,
    canVoiceCall: Boolean,
    canExport: Boolean,
    isRecording: Boolean,
    onPickFile: () -> Unit,
    onToggleVoiceInput: () -> Unit,
    onOpenVoiceCall: () -> Unit,
    onNewChat: () -> Unit,
    onSelectEffort: (ReasoningEffort) -> Unit,
    onOpenSystemPrompt: () -> Unit,
    onOpenKnowledgeBase: () -> Unit,
    onOpenAgent: () -> Unit,
    onOpenModels: () -> Unit,
    onExportMarkdown: () -> Unit,
    onExportPdf: () -> Unit,
    onDismiss: () -> Unit
) {
    val activeExternal = state.activeExternalProvider
    OmniSheet(tr(R.string.nav_chat), onDismiss) {
        Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PlusQuickTile(
                    icon = Icons.Outlined.AttachFile,
                    label = "上传文件",
                    onClick = onPickFile,
                    modifier = Modifier.weight(1f)
                )
                if (canVoiceInput) {
                    PlusQuickTile(
                        icon = if (isRecording) Icons.Outlined.Stop else Icons.Outlined.Mic,
                        label = if (isRecording) tr(R.string.common_stop) else tr(R.string.chat_voice_input),
                        selected = isRecording,
                        onClick = onToggleVoiceInput,
                        modifier = Modifier.weight(1f)
                    )
                }
                if (canVoiceCall) {
                    PlusQuickTile(
                        icon = Icons.Outlined.Call,
                        label = tr(R.string.live_call_title),
                        onClick = onOpenVoiceCall,
                        modifier = Modifier.weight(1f)
                    )
                }
                PlusQuickTile(
                    icon = Icons.Outlined.EditNote,
                    label = tr(R.string.sidebar_new_chat),
                    onClick = onNewChat,
                    modifier = Modifier.weight(1f)
                )
            }
            Text("自动识别图片、PDF / Word / 代码文档与音频文件", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall)
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            if (activeCaps.effortOptions.size > 1) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Outlined.Psychology, null, tint = if (effectiveEffort.isEnabled) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(18.dp))
                    Text(tr(R.string.chat_deep_thinking), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    activeCaps.formatContextShort()?.let { ctx -> Text("$ctx ctx", color = OmniColors.Dim, style = MaterialTheme.typography.labelSmall) }
                }
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(activeCaps.effortOptions, key = { it.effort.name }) { opt ->
                        ComposerChip(label = opt.label, onClick = { onSelectEffort(opt.effort) }, selected = effectiveEffort == opt.effort)
                    }
                }
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SettingRow(
                title = tr(R.string.chat_choose_model),
                detail = modelName,
                onClick = onOpenModels,
                trailing = { Icon(Icons.Outlined.Memory, null, tint = OmniColors.Muted, modifier = Modifier.size(18.dp)) }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SettingRow(
                title = tr(R.string.settings_system_prompt),
                detail = if (hasCustomPrompt) tr(R.string.common_customized) else tr(R.string.common_default),
                onClick = onOpenSystemPrompt,
                trailing = { Icon(Icons.Outlined.Tune, null, tint = if (hasCustomPrompt) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(18.dp)) }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SettingRow(
                title = tr(R.string.nav_knowledge_base),
                detail = state.selectedKnowledgeBaseName ?: tr(R.string.kb_picker_none),
                onClick = onOpenKnowledgeBase,
                trailing = { Icon(Icons.AutoMirrored.Outlined.LibraryBooks, null, tint = if (state.selectedKnowledgeBaseId != null) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(18.dp)) }
            )
            HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            SettingRow(
                title = tr(R.string.agent_harness_title),
                detail = when {
                    activeExternal != null -> "${tr(R.string.agent_chip_cloud)} · ${activeExternal.name} · ${state.activeWorkspaceName}"
                    state.agentModeEnabled -> "${tr(R.string.agent_brain_local_title)} · ${state.activeWorkspaceName}"
                    else -> tr(R.string.common_default)
                },
                onClick = onOpenAgent,
                trailing = { Icon(Icons.Outlined.Hub, null, tint = if (state.agentModeEnabled || activeExternal != null) OmniColors.Accent else OmniColors.Muted, modifier = Modifier.size(18.dp)) }
            )
            if (canExport) {
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Share, null, tint = OmniColors.Muted, modifier = Modifier.size(18.dp))
                    Text(tr(R.string.export_action), color = OmniColors.Ink, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    TextButton(onClick = onExportMarkdown) { Text(tr(R.string.export_markdown)) }
                    TextButton(onClick = onExportPdf) { Text(tr(R.string.export_pdf)) }
                }
            }
        }
    }
}

@Composable private fun PlusQuickTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    selected: Boolean = false,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(14.dp),
        color = if (selected) OmniColors.AccentSoft else OmniColors.Field,
        border = BorderStroke(0.5.dp, if (selected) OmniColors.Accent.copy(alpha = 0.4f) else OmniColors.Line),
        modifier = modifier.heightIn(min = 68.dp)
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Icon(icon, contentDescription = label, tint = if (selected) OmniColors.Accent else OmniColors.Ink, modifier = Modifier.size(20.dp))
            Text(label, color = if (selected) OmniColors.Accent else OmniColors.Ink, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable private fun ModelPicker(
    state: LlmUiState,
    selectedId: String?,
    activeExternalId: String?,
    onSelectLocal: (String) -> Unit,
    onSelectExternal: (String) -> Unit,
    onManage: () -> Unit,
    onConfigureExternal: () -> Unit,
    onDismiss: () -> Unit
) {
    val orderedChoices = remember(state.chatModels) {
        state.chatModels.sortedByDescending { it.ready }
    }
    val enabledExternal = remember(state.externalProviders) { state.externalProviders.filter { it.enabled } }
    OmniSheet(tr(R.string.chat_choose_model), onDismiss) {
        Column(Modifier.heightIn(max = 500.dp).verticalScroll(rememberScrollState())) {
            if (enabledExternal.isNotEmpty()) {
                SectionLabel("云端 API 大模型（本地工具执行）")
                enabledExternal.forEach { provider ->
                    val sel = provider.id == activeExternalId
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectExternal(provider.id) }
                            .padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(provider.name, color = if (sel) OmniColors.Accent else OmniColors.Ink, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("云端 · ${provider.protocol.displayName} · ${provider.modelName}", color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        RadioButton(
                            selected = sel,
                            onClick = null,
                            colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim)
                        )
                    }
                    HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
                }
                SectionLabel("本地离线模型")
            }
            orderedChoices.forEach { choice ->
                val isLocalActive = activeExternalId == null && choice.id == selectedId
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .alpha(if (choice.ready) 1f else 0.55f)
                        .then(if (choice.ready) Modifier.clickable { onSelectLocal(choice.id) } else Modifier)
                        .padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(choice.name, color = if (isLocalActive) OmniColors.Accent else OmniColors.Ink, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(choice.localizedDetail(), color = OmniColors.Muted, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    RadioButton(
                        selected = isLocalActive,
                        onClick = null,
                        enabled = choice.ready,
                        colors = RadioButtonDefaults.colors(selectedColor = OmniColors.Accent, unselectedColor = OmniColors.Dim, disabledSelectedColor = OmniColors.Dim, disabledUnselectedColor = OmniColors.Dim)
                    )
                }
                HorizontalDivider(thickness = 0.5.dp, color = OmniColors.Line)
            }
            SettingRow(title = tr(R.string.chat_manage_models), detail = tr(R.string.chat_manage_models_sub), onClick = onManage,
                trailing = { Icon(Icons.Outlined.Memory, null, tint = OmniColors.Muted, modifier = Modifier.size(20.dp)) })
            SettingRow(title = tr(R.string.agent_manage_providers), detail = "配置或切换云端 HTTPS API（DeepSeek / Claude / OpenAI / Gemini）", onClick = onConfigureExternal,
                trailing = { Icon(Icons.Outlined.Hub, null, tint = OmniColors.Muted, modifier = Modifier.size(20.dp)) })
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReplyUsage(usage: LlmUsage) {
    val locale = LocalLocalizedContext.current.resources.configuration.locales[0]
    val dropped = if (usage.droppedMessages > 0) tr(R.string.chat_dropped_messages, usage.droppedMessages) else ""
    val fields = remember(usage, locale) { usageFields(usage, locale) }
    // Wrap a metric as a unit. Keep the two rates together if they fit on a second line.
    val style = MaterialTheme.typography.labelSmall.copy(color = OmniColors.Dim, fontFeatureSettings = "tnum", letterSpacing = 0.sp)
    FlowRow(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(dropped + fields.first(), style = style)
        if (fields.size > 1) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (index in 1 until fields.size) Text(fields[index], style = style)
            }
        }
    }
}

internal fun usageFields(usage: LlmUsage, locale: Locale): List<String> = buildList {
    val prefix = if (usage.estimated) "≈" else ""
    add("$prefix${usage.promptTokens} → ${usage.generatedTokens} tokens")
    if (!usage.estimated) {
        usage.prefillRate?.let { add(String.format(locale, "Prefill %.2f tok/s", it)) }
        usage.decodeRate?.let { add(String.format(locale, "Decode %.2f tok/s", it)) }
    }
}

private fun modelSize(bytes: Long): String = String.format(Locale.getDefault(), "%.1f GB", bytes / 1_000_000_000.0)

private val PARENS_META_REGEX = Regex("""\s*[(\uFF08][^()\uFF08\uFF09]*[)\uFF09]""")
private val DOT_SUFFIX_REGEX = Regex("""\s+·.*$""")
private val GGUF_EXT_REGEX = Regex("""\.gguf$""", RegexOption.IGNORE_CASE)
private val SHARD_SUFFIX_REGEX = Regex("""-\d{5}-of-\d{5}$""", RegexOption.IGNORE_CASE)
private val TRAILING_MODEL_META_REGEX = Regex(
    """[-_.\s]+(?:HEX[-_]?I?Q\d[\w.]*|UD[-_]?I?Q\d[\w.]*|I?Q\d_[A-Z0-9_]+|BF16|FP16|F16|FP32|F32|FP8|INT4|INT8|W4A16|W8A8|AWQ|GPTQ|EXL2|GGUF|MNN|HEX|NPU|Instruct|IT)$""",
    RegexOption.IGNORE_CASE
)

internal fun compactChatModelTitle(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return trimmed
    var text = trimmed
    while (true) {
        val next = text.replace(PARENS_META_REGEX, "")
        if (next == text) break
        text = next
    }
    text = text
        .replace(DOT_SUFFIX_REGEX, "")
        .replace(GGUF_EXT_REGEX, "")
        .replace(SHARD_SUFFIX_REGEX, "")
        .trim()
    while (true) {
        val m = TRAILING_MODEL_META_REGEX.find(text) ?: break
        val candidate = text.substring(0, m.range.first).trimEnd('-', '_', '·', '.', ' ')
        if (candidate.count { !it.isWhitespace() } < 3) break
        text = candidate
    }
    text = text.replace(Regex("""\s+"""), " ").trim().trimEnd('-', '_', '·', '.', ' ')
    return text.ifEmpty { trimmed }
}
