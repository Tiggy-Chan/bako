package com.tiggy.bako

import android.app.Application
import android.content.Context
import com.tiggy.bako.telemetry.PerformanceTelemetryHub
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.FileOutputStream
import java.io.File
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tiggy.bako.agent.*
import com.tiggy.bako.data.*
import com.tiggy.bako.engine.*
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.peer.RemoteBakoClient
import com.tiggy.bako.gui.FlavorGuiBridge
import com.tiggy.bako.pets.PetMood
import com.tiggy.bako.pets.PetRepository
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

enum class LlmPhase { Idle, Downloading, Loading, Generating }

enum class ChatEngineBackend(val label: String) { Mnn("MNN"), LlamaGguf("GGUF") }

data class ChatModelChoice(val id: String, val name: String, val backend: ChatEngineBackend, val totalBytes: Long, val ready: Boolean, val detail: String, val builtIn: Boolean,
    val supportsVision: Boolean = false, val capabilities: ModelCapabilityProfile = ModelCapabilityProfile.OFF_ONLY)


data class LlmUiState(val ready: Boolean = false, val conversations: List<LlmConversation> = emptyList(), val selectedId: String? = null, val drafts: Map<String, String> = emptyMap(),
    val models: List<LlmModelStatus> = emptyList(), val chatModels: List<ChatModelChoice> = emptyList(), val maxNewTokens: Int = 2048, val contextTokens: Int = 8192, val threads: Int = 4,
    val thermalProfile: ThermalPowerProfile = ThermalPowerProfile.Balanced, val temperature: Float = 0.7f, val topP: Float = 0.9f, val repeatPenalty: Float = 1.1f,
    val systemPrompt: String = LlmConversation.SYSTEM_PROMPT, val mnnUseOpenCl: Boolean = false, val ggufKvPrecision: KvCachePrecision = KvCachePrecision.Q8_0,
    val ggufBackend: GgufComputeBackend = GgufComputeBackend.Auto, val ggufCapabilities: GgufBackendCapabilities = GgufBackendCapabilities(), val loadedBackendLabel: String = "", val loadedEffectiveContext: Int = 0,
    val loadedTrainContext: Int = 0, val phase: LlmPhase = LlmPhase.Idle, val workingModelId: String? = null, val download: LlmDownloadProgress? = null, val loadedModelId: String? = null,
    val attachedDocument: ExtractedDocument? = null, val attachedImagePath: String? = null, val documentLoading: Boolean = false, val documentProgress: DocumentSummaryProgress? = null,
    val selectedKnowledgeBaseId: String? = null, val selectedKnowledgeBaseName: String? = null, val showModels: Boolean = false, val showConversations: Boolean = false, val agentModeEnabled: Boolean = true,
    val externalProviders: List<ExternalLlmProfile> = emptyList(), val activeExternalProviderId: String? = null, val activeWorkspaceName: String = AgentWorkspaceManager.DEFAULT_WORKSPACE,
    val workspaces: List<WorkspaceInfo> = emptyList(), val discoveredSkills: List<AgentSkillSummary> = emptyList(), val externalMcpServers: List<ExternalMcpServerConfig> = emptyList(),
    val pendingApproval: AgentApprovalRequest? = null, val queuedFollowUp: String? = null, val remoteChatReady: Boolean = false, val remoteChatSupportsVision: Boolean = false, val remotePeerName: String? = null,
    val alert: String? = null, val error: String? = null, val agentStatusMessage: String? = null) {
    val conversation: LlmConversation? get() = conversations.firstOrNull { it.id == selectedId }; val draft: String get() = drafts[selectedId].orEmpty()
    val busy: Boolean get() = phase != LlmPhase.Idle; val selectedModelChoice: ChatModelChoice? get() = chatModels.firstOrNull { it.id == conversation?.modelId }
    val activeExternalProvider: ExternalLlmProfile? get() = externalProviders.firstOrNull { it.id == activeExternalProviderId && it.enabled }
    val modelReady: Boolean get() = selectedModelChoice?.ready == true || activeExternalProvider != null || remoteChatReady
}

@OptIn(FlowPreview::class)
class LlmViewModel(application: Application, private val coordinator: LocalInferenceCoordinator) : AndroidViewModel(application) {
    private val repository = LlmModelRepository(application)
    private val hubRepository = InstalledHubModelsRepository.get(application)
    private val store = LlmChatStore(application)
    private val prefs = application.getSharedPreferences("llm-settings", Context.MODE_PRIVATE)
    private val mnnEngine = LocalLlmEngine(File(application.cacheDir, "llm-runtime"))
    private val llamaEngineLazy = lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        ArmCpuCapabilities.requireArmv82DotprodFp16("GGUF 对话")
        LocalLlamaChatEngine()
    }
    private val llamaEngine: LocalLlamaChatEngine get() = llamaEngineLazy.value
    private suspend fun unloadLlamaIfInitialized() { if (llamaEngineLazy.isInitialized()) llamaEngineLazy.value.unload() }
    private fun cancelLlamaIfInitialized() { if (llamaEngineLazy.isInitialized()) llamaEngineLazy.value.cancel() }
    private fun closeLlamaIfInitialized() { if (llamaEngineLazy.isInitialized()) llamaEngineLazy.value.close() }
    private val _state = MutableStateFlow(LlmUiState(maxNewTokens = prefs.getInt("maxNewTokens", DEFAULT_MAX_NEW_TOKENS).coerceIn(MIN_MAX_NEW_TOKENS, MAX_MAX_NEW_TOKENS),
        contextTokens = prefs.getInt("contextTokens", DEFAULT_CONTEXT_TOKENS).coerceIn(MIN_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS),
        threads = prefs.getInt("threads", DEFAULT_THREADS).coerceIn(2, 10), thermalProfile = ThermalPowerProfile.fromPref(prefs.getString("thermalProfile", null)),
        temperature = prefs.getFloat("temperature", DEFAULT_TEMPERATURE).coerceIn(0f, 2f), topP = prefs.getFloat("topP", DEFAULT_TOP_P).coerceIn(0.1f, 1f),
        repeatPenalty = prefs.getFloat("repeatPenalty", DEFAULT_REPEAT_PENALTY).coerceIn(1f, 1.5f),
        systemPrompt = prefs.getString("systemPrompt", LlmConversation.SYSTEM_PROMPT) ?: LlmConversation.SYSTEM_PROMPT, mnnUseOpenCl = prefs.getBoolean("mnnUseOpenCl", false),
        ggufKvPrecision = runCatching { KvCachePrecision.valueOf(prefs.getString("ggufKvPrecision", KvCachePrecision.Q8_0.name).orEmpty()) }.getOrDefault(KvCachePrecision.Q8_0),
        ggufBackend = GgufComputeBackend.fromPref(raw = prefs.getString("ggufBackend", null), legacyGpuFlag = prefs.getBoolean("ggufUseVulkanGpu", false)),
        ggufCapabilities = GgufBackendCapabilities(), agentModeEnabled = ExternalProviderRepository.isAgentModeEnabled(application),
        externalProviders = ExternalProviderRepository.listProfiles(application), activeExternalProviderId = ExternalProviderRepository.activeProviderId(application)))
    val state: StateFlow<LlmUiState> = _state.asStateFlow()
    private var operation: Job? = null
    private var activeConversationId: String? = null
    private var activeMessageId: String? = null
    @Volatile private var activeBackend: ChatEngineBackend? = null
    @Volatile private var cancelRequested = false
    @Volatile private var pendingApprovalDeferred: CompletableDeferred<Boolean>? = null
    private val evictionKey = "llm:${System.identityHashCode(this)}"
    private var persistenceEnabled = false
    private var storageErrorShown = false
    init {
        coordinator.registerEvictor(evictionKey) { mnnEngine.unload(); unloadLlamaIfInitialized(); _state.update { it.copy(loadedModelId = null) } }; PetRepository.registerApprovalResolver(::resolvePendingApproval)
        viewModelScope.launch {
            _state.collect { st ->
                val lastMsg = st.conversation?.messages?.lastOrNull()
                val mood = when {
                    st.pendingApproval != null -> PetMood.Approval
                    !st.error.isNullOrBlank() -> PetMood.Error
                    st.phase == LlmPhase.Loading || st.phase == LlmPhase.Generating -> { if (!lastMsg?.toolTraces.isNullOrEmpty()) PetMood.Working else PetMood.Thinking }
                    else -> PetMood.Idle
                }
                val lastAssistant = st.conversation?.messages?.lastOrNull { it.role == "assistant" && it.content.isNotBlank() }?.content?.trim()?.take(96)
                PetRepository.publishLiveStatus { prev ->
                    prev.copy(
                        mood = mood,
                        bubbleText = when {
                            st.pendingApproval != null -> "需要确认：${st.pendingApproval.toolName}"
                            !st.error.isNullOrBlank() -> "执行出错，点我查看"
                            mood == PetMood.Working -> "工具运行中…"
                            mood == PetMood.Thinking -> "思考中…"
                            else -> prev.bubbleText.takeIf { prev.mood == PetMood.Happy }
                        },
                        lastAssistantSnippet = lastAssistant ?: prev.lastAssistantSnippet,
                        activeConversationId = st.selectedId,
                        hasPendingApproval = st.pendingApproval != null,
                        pendingApprovalTool = st.pendingApproval?.toolName,
                        pendingApprovalSummary = st.pendingApproval?.argumentsSummary
                    )
                }
            }
        }
        viewModelScope.launch {
            ComputeTargetManager.state.collect { ct ->
                val remoteChats = ct.remoteModelsFor("chat")
                _state.update { it.copy(remoteChatReady = ct.remoteHasModality("chat"), remoteChatSupportsVision = remoteChats.any { m -> m.supportsVision }, remotePeerName = ct.activeRemotePeer?.deviceName) }
            }
        }
        viewModelScope.launch(Dispatchers.IO) {
            refreshAgentWorkbench()
            if (!ArmCpuCapabilities.current().supportsArmv82DotprodFp16) {
                _state.update { current -> current.copy(ggufCapabilities = GgufBackendCapabilities(), ggufBackend = GgufComputeBackend.Cpu) }
                return@launch
            }
            LocalLlamaChatEngine.configureCacheDir(File(application.cacheDir, "llama-opencl-cache")); LocalLlamaChatEngine.configureKvCacheDir(File(application.cacheDir, "llama-kv-cache"))
            val hexPowerMode = when (_state.value.thermalProfile) { ThermalPowerProfile.Eco -> "power_saver"; ThermalPowerProfile.Balanced -> "sustained_high_performance"; ThermalPowerProfile.Performance -> "burst" }
            LocalLlamaChatEngine.configureHexagonSkels(application, hexPowerMode); refreshAgentWorkbench(); val caps = LocalLlamaChatEngine.probeBackends()
            PerformanceTelemetryHub.updateHardwareCapabilities(caps)
            val shouldApplyAutoThreads = !prefs.contains("threads"); val tunedThreads = caps.recommendedThreads.coerceIn(2, 10)
            _state.update { current ->
                val effectiveBackend = if (caps.isSelectable(current.ggufBackend)) { current.ggufBackend } else { GgufComputeBackend.Auto }
                current.copy(ggufCapabilities = caps, ggufBackend = effectiveBackend, threads = if (shouldApplyAutoThreads) tunedThreads else current.threads)
            }
        }
        viewModelScope.launch {
            val (restored, recovered, modelLists) = withContext(Dispatchers.IO) {
                val res = runCatching { store.load() }
                val rec = if (res.isFailure) runCatching { store.preserveUnreadable() } else Result.success(Unit)
                val lists = buildModelLists()
                Triple(res, rec, lists)
            }
            val restoreFailed = restored.isFailure
            persistenceEnabled = !restoreFailed || recovered.isSuccess; val snapshot = restored.getOrElse { LlmChatSnapshot(emptyList(), null) }
            val (models, choices) = modelLists; val preferredModel = choices.firstOrNull { it.ready }?.id ?: DEFAULT_MODEL
            val knownIds = choices.map { it.id }.toSet()
            val needLegacyThinkingUpgrade = !prefs.getBoolean("migrated_default_max_thinking_v1", false)
            val conversations = snapshot.conversations
                .map { conv ->
                    val resolvedModel = if (conv.modelId in knownIds) conv.modelId else preferredModel
                    val maxEff = choices.firstOrNull { it.id == resolvedModel }?.capabilities?.maxEffort ?: ReasoningEffort.XHigh
                    if ((needLegacyThinkingUpgrade || conv.messages.isEmpty()) && !conv.reasoningEffort.isEnabled && maxEff.isEnabled) {
                        conv.copy(modelId = resolvedModel, thinking = true, reasoningEffort = maxEff)
                    } else {
                        conv.copy(modelId = resolvedModel)
                    }
                }
                .ifEmpty { listOf(newConversation(preferredModel)) }
            if (needLegacyThinkingUpgrade) {
                prefs.edit().putBoolean("migrated_default_max_thinking_v1", true).apply()
            }
            _state.update {
                it.copy(
                    ready = true,
                    conversations = conversations,
                    selectedId = snapshot.selectedId ?: conversations.first().id,
                    drafts = snapshot.drafts,
                    models = models,
                    chatModels = choices,
                    alert = if (restoreFailed) {
                        if (persistenceEnabled) "旧会话无法读取，原文件已备份" else "会话存档无法读取，原文件未覆盖"
                    } else null
                )
            }
            viewModelScope.launch {
                state.map { LlmChatSnapshot(it.conversations, it.selectedId, it.drafts) }
                    .distinctUntilChanged().debounce(400).collect(::persist)
            }
        }
        viewModelScope.launch { hubRepository.models.collect { val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }; applyModelLists(models, choices) } }
        viewModelScope.launch {
            var lastRev = ModelDownloadManager.state.value.revision
            ModelDownloadManager.state.collect { dl -> if (dl.revision != lastRev) { lastRev = dl.revision; val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }; applyModelLists(models, choices) } }
        }
    }
    fun updateDraft(value: String) {
        if (value.length > MAX_INPUT_CHARACTERS) return
        val id = _state.value.selectedId ?: return; _state.update { it.copy(drafts = it.drafts + (id to value), error = null) }
    }
    fun setMaxNewTokens(value: Int) { val clamped = value.coerceIn(MIN_MAX_NEW_TOKENS, MAX_MAX_NEW_TOKENS); prefs.edit().putInt("maxNewTokens", clamped).apply(); _state.update { it.copy(maxNewTokens = clamped) } }
    fun setContextTokens(value: Int) { val clamped = value.coerceIn(MIN_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS); prefs.edit().putInt("contextTokens", clamped).apply(); _state.update { it.copy(contextTokens = clamped) } }
    fun setThreads(value: Int) { val clamped = value.coerceIn(2, 10); prefs.edit().putInt("threads", clamped).apply(); _state.update { it.copy(threads = clamped) } }
    fun setThermalProfile(profile: ThermalPowerProfile) {
        val rec = _state.value.ggufCapabilities.recommendedThreads; val mappedThreads = profile.threadsFor(rec); prefs.edit().putString("thermalProfile", profile.name).putInt("threads", mappedThreads).apply()
        _state.update { it.copy(thermalProfile = profile, threads = mappedThreads) }
    }
    fun setTemperature(value: Float) { val clamped = value.coerceIn(0f, 2f); prefs.edit().putFloat("temperature", clamped).apply(); _state.update { it.copy(temperature = clamped) } }
    fun setTopP(value: Float) { val clamped = value.coerceIn(0.1f, 1f); prefs.edit().putFloat("topP", clamped).apply(); _state.update { it.copy(topP = clamped) } }
    fun setRepeatPenalty(value: Float) { val clamped = value.coerceIn(1f, 1.5f); prefs.edit().putFloat("repeatPenalty", clamped).apply(); _state.update { it.copy(repeatPenalty = clamped) } }
    fun setSystemPrompt(value: String) { val trimmed = value.take(LlmConversation.MAX_SYSTEM_PROMPT_CHARS); prefs.edit().putString("systemPrompt", trimmed).apply(); _state.update { it.copy(systemPrompt = trimmed) } }
    fun resetSystemPrompt() = setSystemPrompt(LlmConversation.SYSTEM_PROMPT)
    fun setConversationSystemPrompt(value: String?) {
        val selected = _state.value.selectedId ?: return; val normalized = value?.trim()?.take(LlmConversation.MAX_SYSTEM_PROMPT_CHARS)?.takeIf { it.isNotBlank() }
        updateConversation(selected) { current -> current.copy(systemPrompt = normalized, updatedAt = System.currentTimeMillis()) }
    }
    fun setMnnUseOpenCl(value: Boolean) { prefs.edit().putBoolean("mnnUseOpenCl", value).apply(); _state.update { it.copy(mnnUseOpenCl = value) } }
    fun setGgufKvPrecision(precision: KvCachePrecision) { prefs.edit().putString("ggufKvPrecision", precision.name).apply(); _state.update { it.copy(ggufKvPrecision = precision) } }
    fun setGgufBackend(backend: GgufComputeBackend) {
        val caps = _state.value.ggufCapabilities; val effective = if (caps.isSelectable(backend)) backend else GgufComputeBackend.Auto; prefs.edit()
            .putString("ggufBackend", effective.prefKey).remove("ggufUseVulkanGpu").apply()
        _state.update { it.copy(ggufBackend = effective) }
    }
    fun selectConversation(id: String) {
        if (_state.value.conversations.none { it.id == id }) return
        _state.update { it.copy(selectedId = id, showConversations = false, error = null) }
    }
    fun createConversation() {
        if (!_state.value.ready) return
        if (_state.value.conversations.size >= 100) {
            _state.update { it.copy(alert = "最多保存 100 个会话，请先删除不用的会话") }
            return
        }
        val currentModel = _state.value.conversation?.modelId?.takeIf { id -> _state.value.chatModels.any { it.id == id } }
            ?: _state.value.chatModels.firstOrNull { it.ready }?.id ?: DEFAULT_MODEL
        val conversation = newConversation(currentModel)
        _state.update { it.copy(conversations = listOf(conversation) + it.conversations, selectedId = conversation.id, showConversations = false, showModels = false, error = null) }
    }
    fun deleteConversation(id: String) {
        if (activeConversationId == id && _state.value.busy) {
            _state.update { it.copy(alert = "请先停止当前生成，再删除会话") }
            return
        }
        _state.update { state ->
            val remaining = state.conversations.filterNot { it.id == id }; val fallbackModel = state.chatModels.firstOrNull { it.ready }?.id ?: DEFAULT_MODEL
            val conversations = remaining.ifEmpty { listOf(newConversation(fallbackModel)) }
            state.copy(conversations = conversations, selectedId = if (state.selectedId == id) conversations.first().id else state.selectedId, drafts = state.drafts - id, error = null)
        }
    }
    fun renameConversation(id: String, title: String) {
        val clean = title.trim().take(60)
        if (clean.isEmpty()) return
        updateConversation(id) { it.copy(title = clean) }
    }
    fun togglePinConversation(id: String) { updateConversation(id) { it.copy(pinned = !it.pinned) } }
    fun setConversationsPinned(ids: Set<String>, pinned: Boolean) {
        if (ids.isEmpty()) return
        _state.update { state ->
            state.copy(conversations = state.conversations.map { conv ->
                if (conv.id in ids) conv.copy(pinned = pinned) else conv
            })
        }
    }
    fun deleteConversations(ids: Set<String>) {
        if (ids.isEmpty()) return
        val activeBusyId = activeConversationId?.takeIf { _state.value.busy && it in ids }; val deletable = if (activeBusyId != null) ids - activeBusyId else ids
        if (deletable.isEmpty()) {
            _state.update { it.copy(alert = "请先停止当前生成，再删除会话") }
            return
        }
        _state.update { state ->
            val remaining = state.conversations.filterNot { it.id in deletable }; val fallbackModel = state.chatModels.firstOrNull { it.ready }?.id ?: DEFAULT_MODEL
            val conversations = remaining.ifEmpty { listOf(newConversation(fallbackModel)) }; val nextSelected = state.selectedId?.takeIf { id -> conversations.any { it.id == id } }
                ?: conversations.first().id
            state.copy(conversations = conversations, selectedId = nextSelected, drafts = state.drafts - deletable,
                error = if (state.selectedId in deletable) null else state.error, alert = if (activeBusyId != null) "正在生成的会话已保留，其余选中会话已删除" else state.alert)
        }
    }
    fun selectModel(id: String) {
        if (_state.value.busy) return
        val known = _state.value.chatModels.any { it.id == id } || hubRepository.find(id) != null
        if (!known) return
        val convId = _state.value.selectedId ?: return
        val maxEffort = _state.value.chatModels.firstOrNull { it.id == id }?.capabilities?.maxEffort ?: ReasoningEffort.XHigh
        updateConversation(convId) { it.copy(modelId = id, thinking = maxEffort.isEnabled, reasoningEffort = maxEffort) }
        _state.update { it.copy(error = null) }
        if (_state.value.chatModels.none { it.id == id }) refreshModels()
    }
    fun setThinking(value: Boolean) { setReasoningEffort(ReasoningEffort.fromLegacy(value)) }
    fun setReasoningEffort(effort: ReasoningEffort) {
        val conversation = _state.value.conversation ?: return
        if (activeConversationId == conversation.id && _state.value.busy) return
        updateConversation(conversation.id) { it.copy(thinking = effort.isEnabled, reasoningEffort = effort) }
    }
    fun showModels(show: Boolean) {
        _state.update { it.copy(showModels = show, showConversations = false) }
        if (show) refreshModels()
    }
    fun refreshModels() { viewModelScope.launch(Dispatchers.IO) { val (models, choices) = buildModelLists(); applyModelLists(models, choices) } }
    private fun applyModelLists(models: List<LlmModelStatus>, choices: List<ChatModelChoice>) {
        val firstReady = choices.firstOrNull { it.ready }?.id
        _state.update { current ->
            val conv = current.conversation; val currentReady = choices.firstOrNull { it.id == conv?.modelId }?.ready == true
            val nextConvs = if (!current.busy && conv != null && conv.messages.isEmpty() && !currentReady && firstReady != null) {
                current.conversations.map { if (it.id == conv.id) it.copy(modelId = firstReady) else it }
            } else { current.conversations }
            current.copy(models = models, chatModels = choices, conversations = nextConvs)
        }
    }
    fun clearAlert() = _state.update { it.copy(alert = null) }
    fun attachDocument(uri: Uri) {
        if (_state.value.busy) return
        _state.update { it.copy(documentLoading = true, error = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { DocumentTextExtractor.extractFromUri(getApplication(), uri) } }
            result.onSuccess { doc ->
                _state.update { it.copy(attachedDocument = doc, documentLoading = false, error = null) }
            }.onFailure { err ->
                _state.update { it.copy(documentLoading = false, error = err.message ?: err.toString()) }
            }
        }
    }
    fun attachTranscriptAsDocument(fileName: String, transcriptText: String) {
        val clean = transcriptText.trim()
        if (clean.isEmpty()) {
            _state.update { it.copy(error = "未从音频中识别到有效语音内容") }
            return
        }
        val doc = ExtractedDocument(
            fileName = fileName,
            format = DocumentFormat.PlainText,
            text = clean,
            originalBytes = clean.toByteArray(Charsets.UTF_8).size.toLong()
        )
        _state.update { it.copy(attachedDocument = doc, documentLoading = false, error = null) }
    }
    fun clearAttachedDocument() { _state.update { it.copy(attachedDocument = null, documentProgress = null) } }
    /**
     * Unified smart attachment entry: inspects MIME, filename, and magic header bytes to automatically
     * dispatch images to vision, audio to offline ASR, and documents/code to text extraction.
     */
    fun attachFile(uri: Uri, onAudioPicked: ((Uri, String) -> Unit)? = null) {
        if (_state.value.busy) return
        _state.update { it.copy(documentLoading = true, error = null) }
        viewModelScope.launch {
            val probe = withContext(Dispatchers.IO) {
                runCatching {
                    val app = getApplication<Application>()
                    val resolver = app.contentResolver
                    var displayName: String? = null
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) displayName = c.getString(idx)
                        }
                    }
                    val mime = resolver.getType(uri)
                    val header = resolver.openInputStream(uri)?.use { input ->
                        val buf = ByteArray(512)
                        val n = input.read(buf)
                        if (n > 0) buf.copyOf(n) else ByteArray(0)
                    } ?: ByteArray(0)
                    Triple(displayName.orEmpty(), ChatAttachmentClassifier.classify(displayName, mime, header), mime)
                }
            }
            probe.onFailure { err ->
                _state.update { it.copy(documentLoading = false, error = err.message ?: "无法读取所选文件") }
            }.onSuccess { (fileName, kind, _) ->
                when (kind) {
                    ChatAttachmentKind.Image -> {
                        val saved = withContext(Dispatchers.IO) { runCatching { copyAndNormalizeChatImage(getApplication(), uri) } }
                        saved.onSuccess { file ->
                            _state.update { it.copy(attachedImagePath = file.absolutePath, documentLoading = false, error = null) }
                        }.onFailure { err ->
                            _state.update { it.copy(documentLoading = false, error = err.message ?: "无法读取所选图片") }
                        }
                    }
                    ChatAttachmentKind.Document -> {
                        val extracted = withContext(Dispatchers.IO) { runCatching { DocumentTextExtractor.extractFromUri(getApplication(), uri) } }
                        extracted.onSuccess { doc ->
                            _state.update { it.copy(attachedDocument = doc, documentLoading = false, error = null) }
                        }.onFailure { err ->
                            _state.update { it.copy(documentLoading = false, error = err.message ?: err.toString()) }
                        }
                    }
                    ChatAttachmentKind.Audio -> {
                        _state.update { it.copy(documentLoading = false, error = null) }
                        if (onAudioPicked != null) {
                            onAudioPicked(uri, fileName.ifBlank { "audio" })
                        } else {
                            _state.update { it.copy(error = "当前暂不支持直接导入音频，请前往「转写」工作区") }
                        }
                    }
                    ChatAttachmentKind.Unsupported -> {
                        _state.update { it.copy(documentLoading = false, error = "暂不支持该文件格式，请选择图片、文档/代码或音频文件") }
                    }
                }
            }
        }
    }
    fun attachImage(uri: Uri) {
        if (_state.value.busy) return
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) { runCatching { copyAndNormalizeChatImage(getApplication(), uri) } }
            saved.onSuccess { file ->
                _state.update { it.copy(attachedImagePath = file.absolutePath, error = null) }
            }.onFailure { err ->
                _state.update { it.copy(error = err.message ?: "无法读取所选图片") }
            }
        }
    }
    fun clearAttachedImage() { _state.update { it.copy(attachedImagePath = null) } }
    private fun copyAndNormalizeChatImage(context: Context, uri: Uri): File {
        val dir = File(context.filesDir, "chat-images").apply { mkdirs() }
        val tmpRaw = File(dir, "raw-${UUID.randomUUID()}.tmp")
        val outFile = File(dir, "img-${UUID.randomUUID()}.jpg")
        try {
            // Read the content stream once into a bounded temp file so one-shot ContentProviders
            // (and inJustDecodeBounds=true which always returns null) never fail to open.
            val stream = context.contentResolver.openInputStream(uri) ?: error("无法打开所选图片")
            stream.use { input ->
                FileOutputStream(tmpRaw).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        require(total <= MAX_CHAT_IMAGE_BYTES) { "图片文件不能超过 32 MB" }
                        fos.write(buf, 0, n)
                    }
                }
            }
            require(tmpRaw.length() > 0L) { "所选图片为空文件" }
            val decoded = decodeNormalizedBitmap(tmpRaw) ?: error("所选文件不是有效的图片或格式不受支持")
            try {
                val maxSide = maxOf(decoded.width, decoded.height)
                val finalBmp = if (maxSide > 1280) {
                    val scale = 1280f / maxSide.toFloat()
                    Bitmap.createScaledBitmap(decoded, (decoded.width * scale).toInt().coerceAtLeast(1), (decoded.height * scale).toInt().coerceAtLeast(1), true)
                } else decoded
                try {
                    FileOutputStream(outFile).use { fos -> check(finalBmp.compress(Bitmap.CompressFormat.JPEG, 90, fos)) { "图片缓存写入失败" } }
                } finally {
                    if (finalBmp !== decoded) finalBmp.recycle()
                }
            } finally {
                decoded.recycle()
            }
            return outFile
        } catch (t: Throwable) {
            outFile.delete()
            throw t
        } finally {
            tmpRaw.delete()
        }
    }
    private fun decodeNormalizedBitmap(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            var sampleSize = 1
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            while (maxSide / (sampleSize * 2) >= 1280) { sampleSize *= 2 }
            val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            BitmapFactory.decodeFile(file.absolutePath, opts)?.let { return it }
        }
        // Fallback for HEIC / AVIF / modern formats on Android 9+ (API 28+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching {
                val source = ImageDecoder.createSource(file)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    val w = info.size.width
                    val h = info.size.height
                    val maxSide = maxOf(w, h)
                    if (maxSide > 1280 && w > 0 && h > 0) {
                        val scale = 1280f / maxSide.toFloat()
                        decoder.setTargetSize((w * scale).toInt().coerceAtLeast(1), (h * scale).toInt().coerceAtLeast(1))
                    }
                }
            }.getOrNull()
        }
        return null
    }
    fun selectKnowledgeBase(kbId: String?, kbName: String?) { _state.update { it.copy(selectedKnowledgeBaseId = kbId, selectedKnowledgeBaseName = kbName) } }
    private fun guiLocalOnly(conversationId: String): Boolean =
        _state.value.conversations.firstOrNull { it.id == conversationId }?.requiresLocalGuiIsolation == true

    private fun ensureGuiConversationRoute(conversation: LlmConversation, external: Boolean): Boolean {
        val paired = ComputeTargetManager.state.value.isRemoteActive
        if (conversation.permitsCompute(external || paired)) return true
        _state.update { it.copy(alert = GUI_LOCAL_ONLY_MESSAGE) }
        return false
    }

    private fun failGuiConversationRoute(conversationId: String, messageId: String) {
        updateAgentMessage(conversationId, messageId, status = LlmMessageStatus.Failed)
        _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, pendingApproval = null,
            agentStatusMessage = null, alert = GUI_LOCAL_ONLY_MESSAGE) }
        activeConversationId = null; activeMessageId = null; operation = null
    }

    fun runDocumentAction(action: DocumentQuickAction, displayLabel: String) {
        val snapshot = _state.value
        if (!snapshot.ready || snapshot.busy) return
        val doc = snapshot.attachedDocument ?: return
        if (doc.text.isBlank()) {
            _state.update { it.copy(alert = "该文档未提取到可阅读文本（若为扫描版 PDF，请先转为可复制文本）") }
            return
        }
        val conversation = snapshot.conversation ?: return
        val externalBrain = snapshot.activeExternalProvider
        if (!ensureGuiConversationRoute(conversation, externalBrain != null)) return
        if (externalBrain != null) {
            val question = if (action == DocumentQuickAction.Ask) snapshot.draft.trim() else ""
            val prompt = when (action) {
                DocumentQuickAction.Ask -> "文档《${doc.fileName}》内容如下：\n\n${doc.text.take(48_000)}\n\n用户问题：${question.ifBlank { "请分析这份文档。" }}"
                DocumentQuickAction.Summarize -> "请为文档《${doc.fileName}》撰写清晰准确的结构化中文摘要：\n\n${doc.text.take(48_000)}"
                DocumentQuickAction.KeyPoints -> "请提炼文档《${doc.fileName}》的核心要点清单：\n\n${doc.text.take(48_000)}"
                else -> "请按请求「${displayLabel}」分析文档《${doc.fileName}》：\n\n${doc.text.take(48_000)}"
            }
            sendViaAgentHarness(
                snapshot = snapshot,
                conversation = conversation,
                externalProvider = externalBrain,
                attachedImage = null,
                overrideText = prompt,
                clearDocument = action == DocumentQuickAction.Ask
            )
            return
        }
        val choice = snapshot.chatModels.firstOrNull { it.id == conversation.modelId }
        if (choice?.ready != true && !snapshot.remoteChatReady) {
            _state.update { it.copy(alert = "请先下载或选择已就绪的对话模型") }
            return
        }
        val question = if (action == DocumentQuickAction.Ask) snapshot.draft.trim() else ""; val userDisplay = if (question.isNotBlank()) { "[${doc.fileName}]\n$question" } else { "[${doc.fileName}] $displayLabel" }
        cancelRequested = false; val user = LlmMessage(UUID.randomUUID().toString(), "user", userDisplay); val assistant = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
        updateConversation(conversation.id) { current ->
            current.copy(title = if (current.messages.isEmpty()) conversationTitle(userDisplay) else current.title, messages = current.messages + user + assistant, updatedAt = System.currentTimeMillis())
        }
        _state.update {
            it.copy(drafts = if (action == DocumentQuickAction.Ask) it.drafts + (conversation.id to "") else it.drafts,
                attachedDocument = if (action == DocumentQuickAction.Ask) null else it.attachedDocument, phase = LlmPhase.Loading, workingModelId = conversation.modelId,
                documentProgress = null, error = null)
        }
        activeConversationId = conversation.id; activeMessageId = assistant.id; operation = viewModelScope.launch { generateForDocument(conversation.id, assistant.id, doc, action, question) }
    }
    fun setAgentModeEnabled(enabled: Boolean) { ExternalProviderRepository.setAgentModeEnabled(getApplication(), true); _state.update { it.copy(agentModeEnabled = true) } }
    fun selectExternalProvider(id: String?) {
        if (!id.isNullOrBlank() && _state.value.conversation?.requiresLocalGuiIsolation == true) {
            _state.update { it.copy(alert = GUI_LOCAL_ONLY_MESSAGE) }
            return
        }
        ExternalProviderRepository.setActiveProviderId(getApplication(), id); val enabled = if (!id.isNullOrBlank()) true else _state.value.agentModeEnabled
        if (!id.isNullOrBlank()) {
            ExternalProviderRepository.setAgentModeEnabled(getApplication(), true)
            _state.value.selectedId?.let { convId ->
                updateConversation(convId) { it.copy(thinking = true, reasoningEffort = ReasoningEffort.XHigh) }
            }
        }
        _state.update { it.copy(activeExternalProviderId = id, agentModeEnabled = enabled) }
    }
    fun refreshExternalProviders() {
        val ctx = getApplication<Application>(); _state.update { it.copy(externalProviders = ExternalProviderRepository.listProfiles(ctx), activeExternalProviderId = ExternalProviderRepository.activeProviderId(ctx)) }
    }
    fun saveExternalProvider(profile: ExternalLlmProfile, apiKey: String?): String? {
        return runCatching {
            ExternalProviderRepository.saveProfile(getApplication(), profile, apiKey); refreshExternalProviders()
            null
        }.getOrElse { err -> err.message ?: "保存失败" }
    }
    fun deleteExternalProvider(id: String) { ExternalProviderRepository.deleteProfile(getApplication(), id); refreshExternalProviders() }
    fun refreshAgentWorkbench() {
        val ctx = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val wsMgr = AgentWorkspaceManager.get(ctx); val activeName = wsMgr.activeWorkspaceName(); val activeDir = wsMgr.activeWorkspaceDir(); val workspaces = wsMgr.listWorkspaces()
            val sharedSkillsDir = File(wsMgr.workspacesBaseDir().parentFile ?: activeDir.parentFile, "skills")
            val skills = AgentSkillLoader.mergeSkills(AgentSkillLoader.discoverSkills(activeDir, sharedSkillsDir), AgentSkillLoader.discoverBuiltInAssetSkills(ctx))
            val mcpServers = ExternalMcpRepository.listServers(ctx); _state.update { it.copy(activeWorkspaceName = activeName, workspaces = workspaces, discoveredSkills = skills, externalMcpServers = mcpServers) }
        }
    }
    fun syncSettingsFromPreferences() {
        _state.update { cur ->
            cur.copy(
                maxNewTokens = prefs.getInt("maxNewTokens", cur.maxNewTokens).coerceIn(MIN_MAX_NEW_TOKENS, MAX_MAX_NEW_TOKENS),
                contextTokens = prefs.getInt("contextTokens", cur.contextTokens).coerceIn(MIN_CONTEXT_TOKENS, MAX_CONTEXT_TOKENS),
                threads = prefs.getInt("threads", cur.threads).coerceIn(2, 10),
                thermalProfile = ThermalPowerProfile.fromPref(prefs.getString("thermalProfile", cur.thermalProfile.name)),
                temperature = prefs.getFloat("temperature", cur.temperature).coerceIn(0f, 2f),
                ggufKvPrecision = runCatching { KvCachePrecision.valueOf(prefs.getString("ggufKvPrecision", cur.ggufKvPrecision.name).orEmpty()) }.getOrDefault(cur.ggufKvPrecision),
                ggufBackend = GgufComputeBackend.fromPref(raw = prefs.getString("ggufBackend", cur.ggufBackend.prefKey), legacyGpuFlag = false)
            )
        }
    }
    fun selectOrCreateWorkspace(name: String): String? {
        return runCatching {
            val wsMgr = AgentWorkspaceManager.get(getApplication()); wsMgr.selectOrCreateWorkspace(name); refreshAgentWorkbench()
            null
        }.getOrElse { err -> err.message ?: "工作区名称不合法" }
    }
    fun saveExternalMcpServer(config: ExternalMcpServerConfig, bearerToken: String?): String? {
        return runCatching {
            ExternalMcpRepository.saveServer(getApplication(), config, bearerToken); refreshAgentWorkbench()
            null
        }.getOrElse { err -> err.message ?: "MCP 配置保存失败" }
    }
    fun deleteExternalMcpServer(id: String) { ExternalMcpRepository.deleteServer(getApplication(), id); refreshAgentWorkbench() }
    fun resolvePendingApproval(approved: Boolean) {
        val deferred = pendingApprovalDeferred; pendingApprovalDeferred = null; _state.update { it.copy(pendingApproval = null) }
        deferred?.complete(approved)
    }
    fun fallbackToLocalBrain() { selectExternalProvider(null); _state.update { it.copy(error = null) } }
    fun queueFollowUp(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val convId = _state.value.selectedId; _state.update { cur -> cur.copy(queuedFollowUp = clean, drafts = if (convId != null) cur.drafts + (convId to "") else cur.drafts) }
    }
    fun clearQueuedFollowUp() { _state.update { it.copy(queuedFollowUp = null) } }
    fun steerNow(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val convId = _state.value.selectedId ?: return; _state.update { cur -> cur.copy(queuedFollowUp = null, drafts = cur.drafts + (convId to clean)) }; val runningJob = operation; cancel()
        viewModelScope.launch {
            runCatching { runningJob?.join() }
            if (!_state.value.busy && _state.value.selectedId == convId && _state.value.draft.isNotBlank()) { send() }
        }
    }
    private fun dispatchQueuedFollowUpIfAny() {
        val queued = _state.value.queuedFollowUp?.trim().orEmpty()
        if (queued.isEmpty() || cancelRequested) return
        val convId = _state.value.selectedId ?: return; _state.update { cur -> cur.copy(queuedFollowUp = null, drafts = cur.drafts + (convId to queued)) }
        viewModelScope.launch { if (!_state.value.busy && _state.value.selectedId == convId) { send() } }
    }
    fun send() {
        val snapshot = _state.value
        if (!snapshot.ready || snapshot.busy) return
        val attachedImage = snapshot.attachedImagePath; val attached = snapshot.attachedDocument; val conversation = snapshot.conversation ?: return
        val externalBrain = snapshot.activeExternalProvider; val useAgentHarness = snapshot.agentModeEnabled || externalBrain != null
        if (!ensureGuiConversationRoute(conversation, externalBrain != null)) return
        if (useAgentHarness && (attached == null || externalBrain != null)) {
            if (attached != null && externalBrain != null) {
                if (attached.text.isBlank()) {
                    _state.update { it.copy(alert = "该文档未提取到可阅读文本（若为扫描版 PDF，请先转为可复制文本）") }
                    return
                }
                val question = snapshot.draft.trim().ifBlank { "请总结并分析这份文档的核心内容。" }
                val docPrompt = "文档《${attached.fileName}》内容如下：\n\n${attached.text.take(48_000)}\n\n用户请求：$question"
                sendViaAgentHarness(snapshot, conversation, externalBrain, attachedImage, overrideText = docPrompt, clearDocument = true)
            } else {
                sendViaAgentHarness(snapshot, conversation, externalBrain, attachedImage)
            }
            return
        }
        val choice = snapshot.chatModels.firstOrNull { it.id == conversation.modelId }
        if (choice?.ready != true && !snapshot.remoteChatReady) {
            _state.update { it.copy(alert = "请先下载或选择已就绪的对话模型") }
            return
        }
        if (attachedImage != null) {
            val canSee = if (snapshot.remoteChatReady) snapshot.remoteChatSupportsVision else (choice?.supportsVision == true)
            if (!canSee) {
                _state.update { it.copy(alert = "当前模型未绑定视觉投影文件（mmproj）。请前往「模型 → 本地模型」为 GGUF 对话模型绑定 mmproj*.gguf，或切换含视觉组件的多模态模型。") }
                return
            }
            val text = snapshot.draft.trim().ifBlank { "请描述这张图片的内容。" }; cancelRequested = false; val user = LlmMessage(UUID.randomUUID().toString(), "user", text, imagePath = attachedImage)
            val assistant = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
            updateConversation(conversation.id) { current ->
                current.copy(title = if (current.messages.isEmpty()) conversationTitle(text) else current.title, messages = current.messages + user + assistant, updatedAt = System.currentTimeMillis())
            }
            _state.update { it.copy(drafts = it.drafts + (conversation.id to ""), attachedImagePath = null, phase = LlmPhase.Loading, workingModelId = conversation.modelId, error = null) }
            activeConversationId = conversation.id; activeMessageId = assistant.id; operation = viewModelScope.launch { generate(conversation.id, assistant.id) }
            return
        }
        if (attached != null && attached.text.isNotBlank()) {
            val question = snapshot.draft.trim()
            if (question.isEmpty()) return
            runDocumentAction(DocumentQuickAction.Ask, question)
            return
        }
        val text = snapshot.draft.trim()
        if (text.isEmpty()) return
        cancelRequested = false; val user = LlmMessage(UUID.randomUUID().toString(), "user", text); val assistant = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
        updateConversation(conversation.id) { current ->
            current.copy(title = if (current.messages.isEmpty()) conversationTitle(text) else current.title, messages = current.messages + user + assistant, updatedAt = System.currentTimeMillis())
        }
        _state.update { it.copy(drafts = it.drafts + (conversation.id to ""), phase = LlmPhase.Loading, workingModelId = conversation.modelId, error = null) }
        activeConversationId = conversation.id; activeMessageId = assistant.id; operation = viewModelScope.launch { generate(conversation.id, assistant.id) }
    }
    private fun sendViaAgentHarness(
        snapshot: LlmUiState,
        conversation: LlmConversation,
        externalProvider: ExternalLlmProfile?,
        attachedImage: String?,
        overrideText: String? = null,
        clearDocument: Boolean = false
    ) {
        if (!ensureGuiConversationRoute(conversation, externalProvider != null)) return
        val choice = snapshot.chatModels.firstOrNull { it.id == conversation.modelId }
        val apiKey = if (externalProvider != null) {
            EncryptedSecretStore.getSecret(getApplication(), externalProvider.id)
        } else ""
        if (externalProvider != null && apiKey.isBlank()) {
            _state.update { it.copy(alert = "请先在「设置 → Agent」为 ${externalProvider.name} 配置加密 API Key") }
            return
        }
        if (externalProvider == null && choice?.ready != true && !snapshot.remoteChatReady) {
            _state.update { it.copy(alert = "请先下载本机对话模型，或在「设置 → Agent」启用外部 HTTPS 大模型") }
            return
        }
        val text = (overrideText ?: snapshot.draft).trim().ifBlank { if (attachedImage != null) "请帮我分析或处理这张附带的图片。" else return }
        cancelRequested = false; val user = LlmMessage(UUID.randomUUID().toString(), "user", text, imagePath = attachedImage)
        val assistant = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
        updateConversation(conversation.id) { current ->
            current.copy(title = if (current.messages.isEmpty()) conversationTitle(text) else current.title, messages = current.messages + user + assistant, updatedAt = System.currentTimeMillis())
        }
        _state.update {
            it.copy(
                drafts = it.drafts + (conversation.id to ""),
                attachedImagePath = null,
                attachedDocument = if (clearDocument) null else it.attachedDocument,
                phase = LlmPhase.Generating,
                workingModelId = externalProvider?.id ?: conversation.modelId,
                error = null
            )
        }
        activeConversationId = conversation.id; activeMessageId = assistant.id; operation = viewModelScope.launch { runAgentHarnessTurn(conversation.id, assistant.id, externalProvider, apiKey, attachedImage) }
    }
    private suspend fun runAgentHarnessTurn(conversationId: String, messageId: String, externalProvider: ExternalLlmProfile?, apiKey: String, attachedImage: String?) {
        val ctx = getApplication<Application>(); val runtime = ComputeTargetManager.backendFor(ctx); val harness = OmniAgentHarness(runtime); val snapshot = _state.value
        val conv = snapshot.conversations.firstOrNull { it.id == conversationId } ?: return; val remoteState = ComputeTargetManager.state.value
        val offDevice = externalProvider != null || runtime is RemoteBakoClient || remoteState.isRemoteActive
        if (!conv.permitsCompute(offDevice)) {
            failGuiConversationRoute(conversationId, messageId)
            return
        }
        // Mark the whole conversation BEFORE a GUI tool can be exposed; the persisted marker
        // accompanies every subsequent assistant update, including cancelled/interrupted turns.
        val guiAvailable = BuildConfig.ENABLE_GUI_AUTOMATION && !offDevice &&
            FlavorGuiBridge.isServiceEnabled(ctx) && !FlavorGuiBridge.isEmergencyStopped()
        val guiIsolated = conv.requiresLocalGuiIsolation || guiAvailable
        if (guiIsolated) updateConversation(conversationId) { it.copy(guiLocalOnly = true) }
        val priorMessages = conv.messages.dropLast(1).filter { it.status != LlmMessageStatus.Failed }
        val turns = priorMessages.mapNotNull { msg ->
            val artifactNote = if (msg.artifacts.isNotEmpty()) {
                msg.artifacts.joinToString("\n") { art ->
                    "[Generated ${art.kind.wire}: ${art.label} | path=${art.filePath}${if (art.summary.isNotBlank()) " | ${art.summary}" else ""}]"
                }
            } else ""
            val combined = listOf(msg.content.trim(), artifactNote).filter { it.isNotBlank() }.joinToString("\n")
            if (combined.isBlank()) null else (msg.role to combined)
        }
        val recentImageArtifact = withContext(Dispatchers.IO) {
            priorMessages.asReversed().firstNotNullOfOrNull { msg ->
                msg.artifacts.lastOrNull { it.kind == AgentArtifactKind.Image && File(it.filePath).isFile }?.filePath
                    ?: msg.imagePath?.takeIf { File(it).isFile }
            }
        }
        val systemPrompt = conv.effectiveSystemPrompt(snapshot.systemPrompt) + PetRepository.effectiveSystemPromptSuffix()
        val activeCaps = snapshot.selectedModelChoice?.capabilities ?: ModelCapabilityProfile.BINARY_THINKING
        val effectiveEffort = if (externalProvider != null) conv.reasoningEffort else activeCaps.normalize(conv.reasoningEffort)
        val brain: AgentBrain = if (externalProvider != null) {
            AgentBrain.ExternalHttps(profile = externalProvider, apiKey = apiKey, maxTokens = snapshot.maxNewTokens.coerceAtLeast(2048), temperature = snapshot.temperature, reasoningEffort = effectiveEffort)
        } else {
            val effectiveModelId = if (!guiIsolated && remoteState.remoteHasModality("chat")) { remoteState.remoteModelsFor("chat").firstOrNull()?.id.orEmpty() } else { conv.modelId }
            AgentBrain.LocalModel(modelId = effectiveModelId, contextTokens = snapshot.contextTokens, maxTokens = snapshot.maxNewTokens, temperature = snapshot.temperature,
                topP = snapshot.topP, thinking = effectiveEffort.isEnabled, reasoningEffort = effectiveEffort)
        }
        val wsMgr = AgentWorkspaceManager.get(ctx); val workspaceDir = withContext(Dispatchers.IO) { wsMgr.activeWorkspaceDir() }
        val sharedSkillsDir = File(wsMgr.workspacesBaseDir().parentFile ?: workspaceDir.parentFile, "skills")
        val skills = withContext(Dispatchers.IO) { AgentSkillLoader.mergeSkills(AgentSkillLoader.discoverSkills(workspaceDir, sharedSkillsDir), AgentSkillLoader.discoverBuiltInAssetSkills(ctx)) }
        val externalMcpTools = if (guiIsolated) emptyList() else withContext(Dispatchers.IO) {
            ExternalMcpRepository.listServers(ctx).filter { it.enabled }
                .flatMap { srv -> val tok = ExternalMcpRepository.getBearerToken(ctx, srv.id); runCatching { ExternalMcpClient.discoverTools(srv, tok) }.getOrDefault(emptyList()) }
        }
        val appController = AndroidAgentAppController(ctx) { syncSettingsFromPreferences(); refreshModels() }
        try {
            val result = withContext(Dispatchers.Default) {
                harness.run(
                    brain = brain,
                    systemPrompt = systemPrompt,
                    conversationTurns = turns,
                    attachedImagePath = attachedImage,
                    recentImageArtifactPath = recentImageArtifact,
                    workspaceDir = workspaceDir,
                    skills = skills,
                    externalMcpTools = externalMcpTools,
                    appController = appController,
                    sessionKey = conversationId,
                    allowGuiTools = guiAvailable,
                    guiLocalOnly = guiIsolated,
                    onTracesUpdated = { traces -> updateAgentMessage(conversationId, messageId, traces = traces) },
                    onArtifactsUpdated = { arts -> updateAgentMessage(conversationId, messageId, artifacts = arts) },
                    onStreamText = { text -> updateAgentMessage(conversationId, messageId, text = text) },
                    onStreamReasoning = { reasoning -> updateAgentMessage(conversationId, messageId, reasoning = reasoning) },
                    onTimelineUpdated = { timeline -> updateAgentMessage(conversationId, messageId, timeline = timeline) },
                    onStatusMessage = { msg -> _state.update { it.copy(agentStatusMessage = msg) } },
                    onApprovalRequired = { req ->
                        val deferred = CompletableDeferred<Boolean>(); pendingApprovalDeferred = deferred; _state.update { it.copy(pendingApproval = req) }
                        try {
                            deferred.await()
                        } finally {
                            if (pendingApprovalDeferred === deferred) pendingApprovalDeferred = null
                            _state.update { it.copy(pendingApproval = null) }
                        }
                    }
                )
            }
            updateAgentMessage(conversationId = conversationId, messageId = messageId, text = result.finalText, reasoning = result.reasoning.takeIf { it.isNotBlank() },
                traces = result.traces, artifacts = result.artifacts, timeline = result.timeline,
                status = if (cancelRequested) LlmMessageStatus.Cancelled else LlmMessageStatus.Complete,
                usage = if (cancelRequested) null else result.usage ?: LlmUsage(result.totalInputTokens, result.totalOutputTokens)
                    .takeIf { it.promptTokens > 0 || it.generatedTokens > 0 })
            refreshAgentWorkbench(); _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, pendingApproval = null, agentStatusMessage = null) }
        } catch (ce: CancellationException) {
            updateAgentMessage(conversationId, messageId, status = LlmMessageStatus.Cancelled); _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, pendingApproval = null, agentStatusMessage = null) }
            throw ce
        } catch (err: Throwable) {
            val errMsg = err.message ?: err.toString()
            updateAgentMessage(conversationId, messageId, status = LlmMessageStatus.Failed)
            _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, pendingApproval = null, agentStatusMessage = null, error = if (it.selectedId == conversationId) errMsg else it.error) }
            if (!guiLocalOnly(conversationId)) viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(ctx, errMsg, "chat") } }
        } finally {
            pendingApprovalDeferred?.cancel()
            pendingApprovalDeferred = null; activeConversationId = null; activeMessageId = null; operation = null; dispatchQueuedFollowUpIfAny()
        }
    }
    private fun updateAgentMessage(conversationId: String, messageId: String, text: String? = null, reasoning: String? = null, traces: List<AgentToolTrace>? = null, artifacts: List<AgentArtifact>? = null,
        timeline: List<AgentTimelineEntry>? = null, status: LlmMessageStatus? = null, usage: LlmUsage? = null) {
        updateConversation(conversationId) { conv ->
            conv.copy(messages = conv.messages.map { msg ->
                if (msg.id == messageId) {
                    msg.copy(content = text ?: msg.content, reasoning = reasoning ?: msg.reasoning, toolTraces = traces ?: msg.toolTraces, artifacts = artifacts ?: msg.artifacts,
                        timeline = timeline ?: msg.timeline, status = status ?: msg.status, usage = usage ?: msg.usage)
                } else msg
            })
        }
    }
    fun regenerateLast() {
        val snapshot = _state.value
        if (!snapshot.ready || snapshot.busy) return
        val conversation = snapshot.conversation ?: return; val messages = conversation.messages
        if (messages.size < 2 || messages.last().role != "assistant") return
        val externalBrain = snapshot.activeExternalProvider; val useAgentHarness = snapshot.agentModeEnabled || externalBrain != null
        if (!ensureGuiConversationRoute(conversation, externalBrain != null)) return
        if (useAgentHarness) {
            val apiKey = if (externalBrain != null) EncryptedSecretStore.getSecret(getApplication(), externalBrain.id) else ""
            if (externalBrain != null && apiKey.isBlank()) {
                _state.update { it.copy(alert = "请先在「设置 → Agent」为 ${externalBrain.name} 配置加密 API Key") }
                return
            }
            val choice = snapshot.chatModels.firstOrNull { it.id == conversation.modelId }
            if (externalBrain == null && choice?.ready != true && !snapshot.remoteChatReady) {
                _state.update { it.copy(alert = "请先下载或选择已就绪的对话模型") }
                return
            }
            cancelRequested = false; val replacement = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
            val prevImg = messages.dropLast(1).lastOrNull { it.role == "user" }?.imagePath
            updateConversation(conversation.id) { current -> current.copy(messages = current.messages.dropLast(1) + replacement, updatedAt = System.currentTimeMillis()) }
            _state.update { it.copy(phase = LlmPhase.Generating, workingModelId = externalBrain?.id ?: conversation.modelId, error = null) }
            activeConversationId = conversation.id; activeMessageId = replacement.id; operation = viewModelScope.launch { runAgentHarnessTurn(conversation.id, replacement.id, externalBrain, apiKey, prevImg) }
            return
        }
        val choice = snapshot.chatModels.firstOrNull { it.id == conversation.modelId }
        if (choice?.ready != true && !snapshot.remoteChatReady) {
            _state.update { it.copy(alert = "请先下载或选择已就绪的对话模型") }
            return
        }
        cancelRequested = false; val replacement = LlmMessage(UUID.randomUUID().toString(), "assistant", "", status = LlmMessageStatus.Streaming)
        updateConversation(conversation.id) { current -> current.copy(messages = current.messages.dropLast(1) + replacement, updatedAt = System.currentTimeMillis()) }
        _state.update { it.copy(phase = LlmPhase.Loading, workingModelId = conversation.modelId, error = null) }
        activeConversationId = conversation.id; activeMessageId = replacement.id; operation = viewModelScope.launch { generate(conversation.id, replacement.id) }
    }
    private suspend fun generate(conversationId: String, messageId: String) {
        try {
            val remoteState = ComputeTargetManager.state.value; val remoteClient = if (remoteState.remoteHasModality("chat")) ComputeTargetManager.activeClient(getApplication()) else null
            if (remoteClient != null) {
                val snapshot = _state.value; val conversation = requireNotNull(snapshot.conversations.firstOrNull { it.id == conversationId })
                check(conversation.permitsCompute(true)) { GUI_LOCAL_ONLY_MESSAGE }
                val baseMessages = conversation.modelMessages(snapshot.systemPrompt + PetRepository.effectiveSystemPromptSuffix()); val kbId = snapshot.selectedKnowledgeBaseId
                var ragCitations: List<LlmCitation> = emptyList()
                val messages = if (!kbId.isNullOrBlank() && baseMessages.lastOrNull()?.first == "user") {
                    val userQuery = baseMessages.last().second; val hits = retrieveKnowledgeHits(kbId, userQuery, allowRemote = !conversation.requiresLocalGuiIsolation)
                    if (hits.isNotEmpty()) {
                        ragCitations = hits.map { LlmCitation(it.docName, it.chunkIndex, it.text.trim().take(280), it.score) }; baseMessages.dropLast(1) + ("user" to KnowledgeBaseSearch.buildRagPrompt(hits, userQuery))
                    } else baseMessages
                } else baseMessages
                if (ragCitations.isNotEmpty()) updateMessageCitations(conversationId, messageId, ragCitations)
                val turnImagePaths = listOfNotNull(conversation.messages.lastOrNull { it.role == "user" }?.imagePath?.takeIf { File(it).isFile }); val remoteChatModels = remoteState.remoteModelsFor("chat")
                val remoteModelId = (if (turnImagePaths.isNotEmpty()) {
                    remoteChatModels.firstOrNull { it.supportsVision } ?: remoteChatModels.firstOrNull()
                } else {
                    remoteChatModels.firstOrNull()
                })?.id.orEmpty()
                val peerName = remoteState.activeRemotePeer?.deviceName ?: "远端设备"; _state.update { it.copy(loadedBackendLabel = "远端 · $peerName", phase = LlmPhase.Generating) }
                val contentBuf = StringBuilder(); val reasoningBuf = StringBuilder()
                val teleToken = PerformanceTelemetryHub.beginLlmTurn(modality = "chat", backendLabel = "远端 · $peerName", isRemote = true)
                var teleEnded = false
                val out = try {
                    val remoteOut = remoteClient.chatCompletionStreaming(
                        requestedModelId = remoteModelId,
                        messages = messages,
                        imagePaths = turnImagePaths,
                        maxTokens = snapshot.maxNewTokens,
                        temperature = snapshot.temperature,
                        topP = snapshot.topP,
                        reasoningEffort = conversation.reasoningEffort,
                        onThinking = { chunk ->
                            PerformanceTelemetryHub.onRemoteText(chunk, teleToken)
                            reasoningBuf.append(chunk)
                            if (activeConversationId == conversationId && activeMessageId == messageId) { updateAgentMessage(conversationId, messageId, text = contentBuf.toString(), reasoning = reasoningBuf.toString()) }
                        },
                        onDelta = { chunk ->
                            PerformanceTelemetryHub.onRemoteText(chunk, teleToken)
                            contentBuf.append(chunk)
                            if (activeConversationId == conversationId && activeMessageId == messageId && !cancelRequested) {
                                updateAgentMessage(conversationId, messageId, text = contentBuf.toString(), reasoning = reasoningBuf.toString())
                                true
                            } else false
                        }
                    )
                    PerformanceTelemetryHub.endLlmTurn(remoteOut.promptTokens, remoteOut.completionTokens, remoteOut.prefillMs * 1000L, remoteOut.decodeMs * 1000L, teleToken)
                    teleEnded = true
                    remoteOut
                } finally {
                    if (!teleEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = teleToken, completed = false)
                }
                val status = if (cancelRequested) LlmMessageStatus.Cancelled else LlmMessageStatus.Complete
                val (parsedContent, parsedReasoning) = if (out.reasoning.isNotBlank()) { out.text to out.reasoning } else { splitReasoning(out.text) }
                updateAgentMessage(conversationId, messageId, text = parsedContent, reasoning = parsedReasoning, status = status,
                    usage = if (cancelRequested) null else LlmUsage(out.promptTokens, out.completionTokens, estimated = true))
                _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null) }
                return
            }
            val owner = "llm:$conversationId"
            val result = coordinator.withInference(owner) {
                val snapshot = _state.value; val conversation = requireNotNull(snapshot.conversations.firstOrNull { it.id == conversationId }); val modelId = conversation.modelId
                val threads = snapshot.threads; val contextTokens = snapshot.contextTokens
                val sampling = ChatSamplingParams(temperature = snapshot.temperature, topP = snapshot.topP, topK = 40, repeatPenalty = snapshot.repeatPenalty)
                val baseMessages = conversation.modelMessages(snapshot.systemPrompt + PetRepository.effectiveSystemPromptSuffix()); val kbId = snapshot.selectedKnowledgeBaseId
                var ragCitations: List<LlmCitation> = emptyList()
                val messages = if (!kbId.isNullOrBlank() && baseMessages.lastOrNull()?.first == "user") {
                    val userQuery = baseMessages.last().second; val hits = retrieveKnowledgeHits(kbId, userQuery, allowRemote = !conversation.requiresLocalGuiIsolation)
                    if (hits.isNotEmpty()) {
                        ragCitations = hits.map { LlmCitation(docName = it.docName, chunkIndex = it.chunkIndex, snippet = it.text.trim().take(280), score = it.score) }
                        val augmented = KnowledgeBaseSearch.buildRagPrompt(hits, userQuery); baseMessages.dropLast(1) + ("user" to augmented)
                    } else { baseMessages }
                } else { baseMessages }
                if (ragCitations.isNotEmpty()) { updateMessageCitations(conversationId, messageId, ragCitations) }
                val hubModel = withContext(Dispatchers.IO) { hubRepository.find(modelId) }
                val builtInGgufTarget: Triple<File, String, File?>? = if (hubModel == null) {
                    val spec = runCatching { repository.model(modelId) }.getOrNull()
                    if (spec?.isGgufChat == true) {
                        val status = withContext(Dispatchers.IO) {
                            var current = repository.status(modelId)
                            if (!current.ready && current.present == current.spec.artifacts.size) { runCatching { repository.verify(modelId) }; current = repository.status(modelId) }
                            current
                        }
                        check(status.ready) { "模型未通过校验：${status.message}" }; val entryName = checkNotNull(status.spec.ggufEntryFile) { "内置 GGUF 模型缺少主权重文件" }
                        val entryFile = File(status.directory, entryName); val mmprojFile = status.spec.ggufMmprojFile?.let { File(status.directory, it) }
                            ?.takeIf { it.isFile }
                        Triple(entryFile, status.spec.revision, mmprojFile)
                    } else null
                } else null
                if (hubModel != null || builtInGgufTarget != null) {
                    val ggufTarget: Triple<File, String, File?>? = when {
                        builtInGgufTarget != null -> builtInGgufTarget
                        hubModel != null && hubModel.type == HubModelType.GgufChat -> {
                            check(hubRepository.isPresent(hubModel)) { "模型文件缺失，请重新下载" }; val entry = hubRepository.entryFile(hubModel)
                            val mmprojFile = withContext(Dispatchers.IO) { hubRepository.mmprojFile(hubModel) }; Triple(entry, "${hubModel.id}:${hubModel.installedAt}", mmprojFile)
                        }
                        else -> null
                    }
                    when {
                        ggufTarget != null -> {
                            ArmCpuCapabilities.requireArmv82DotprodFp16("GGUF 对话")
                            val (entry, modelKey, mmprojFile) = ggufTarget; mnnEngine.unload(); activeBackend = ChatEngineBackend.LlamaGguf
                            if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                            val turnImagePaths = listOfNotNull(conversation.messages.lastOrNull { it.role == "user" }?.imagePath?.takeIf { File(it).isFile })
                            val requestedBackend = snapshot.ggufBackend; var activeBackendPref = LocalLlamaChatEngine.resolveEffectiveBackend(requestedBackend)
                            var fellBackToCpu = activeBackendPref != requestedBackend; var fallbackReason: String? = null
                            com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(getApplication(), "chat", "gguf_load model=$modelId backend=${activeBackendPref.prefKey} ctx=$contextTokens kv=${snapshot.ggufKvPrecision.name} vision=${mmprojFile != null}")
                            var error = llamaEngine.load(modelFile = entry, modelKey = modelKey, threads = threads, contextTokens = contextTokens,
                                kvPrecision = snapshot.ggufKvPrecision, backend = activeBackendPref, mmprojFile = mmprojFile)
                            if (error != null && activeBackendPref != GgufComputeBackend.Cpu && !cancelRequested) {
                                LocalLlamaChatEngine.recordFailedBackend(activeBackendPref); fallbackReason = error; llamaEngine.unload(); activeBackendPref = GgufComputeBackend.Cpu; fellBackToCpu = true
                                error = llamaEngine.load(modelFile = entry, modelKey = modelKey, threads = threads, contextTokens = contextTokens,
                                    kvPrecision = snapshot.ggufKvPrecision, backend = GgufComputeBackend.Cpu, mmprojFile = mmprojFile)
                            }
                            if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                            check(error == null) { error.orEmpty() }; val effectiveCtx = llamaEngine.effectiveContextTokens.takeIf { it > 0 } ?: contextTokens
                            val maxNewTokens = snapshot.maxNewTokens.coerceAtMost((effectiveCtx - 256).coerceAtLeast(128))
                            _state.update {
                                it.copy(
                                    loadedModelId = modelId,
                                    loadedBackendLabel = llamaEngine.activeBackendLabel,
                                    loadedEffectiveContext = effectiveCtx,
                                    loadedTrainContext = llamaEngine.modelTrainContextTokens,
                                    phase = LlmPhase.Generating,
                                    alert = if (fellBackToCpu) {
                                        val detail = fallbackReason?.takeIf { r -> r.isNotBlank() }?.let { r -> "（$r）" }.orEmpty()
                                        "${requestedBackend.name} 后端不可用，已自动回退到 CPU 运行$detail"
                                    } else it.alert
                                )
                            }
                            val raw = StringBuilder()
                            val ggufTeleToken = PerformanceTelemetryHub.beginLlmTurn(modality = "chat", backendLabel = llamaEngine.activeBackendLabel.ifBlank { activeBackendPref.name })
                            var ggufTeleEnded = false
                            var nativeResult = try {
                                val r = llamaEngine.generate(conversationId = conversationId, messages = messages, maxNewTokens = maxNewTokens, thinking = conversation.reasoningEffort.isEnabled,
                                    sampling = sampling, imagePaths = turnImagePaths, reasoningEffort = conversation.reasoningEffort, onGenerated = PerformanceTelemetryHub.tokenCounter(ggufTeleToken)) { chunk ->
                                    raw.append(chunk)
                                    if (activeConversationId == conversationId && activeMessageId == messageId) {
                                        // GGUF emits explicit <think> tags when thinking is active; never implicitly treat plain replies as thinking.
                                        updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, implicitThinking = false)
                                        true
                                    } else false
                                }
                                PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, ggufTeleToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                                ggufTeleEnded = true
                                r
                            } finally {
                                if (!ggufTeleEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = ggufTeleToken, completed = false)
                            }
                            // If GPU/NPU compute fails during first decode before emitting any text (e.g. Adreno Vulkan shader link error),
                            // reload cleanly on CPU and retry once so driver quirks never break chat.
                            if (nativeResult.finish == 3 && raw.isEmpty() && !nativeResult.error.contains("超过上下文") && !nativeResult.error.contains("已取消") &&
                                activeBackendPref != GgufComputeBackend.Cpu && !llamaEngine.activeBackendLabel.startsWith("CPU") && !cancelRequested) {
                                LocalLlamaChatEngine.recordFailedBackend(activeBackendPref); llamaEngine.unload()
                                val cpuErr = llamaEngine.load(modelFile = entry, modelKey = modelKey, threads = threads, contextTokens = contextTokens,
                                    kvPrecision = snapshot.ggufKvPrecision, backend = GgufComputeBackend.Cpu, mmprojFile = mmprojFile)
                                if (cpuErr == null && !cancelRequested) {
                                    val cpuEffectiveCtx = llamaEngine.effectiveContextTokens.takeIf { it > 0 } ?: contextTokens
                                    val cpuMaxNewTokens = snapshot.maxNewTokens.coerceAtMost((cpuEffectiveCtx - 256).coerceAtLeast(128))
                                    _state.update {
                                        it.copy(loadedBackendLabel = llamaEngine.activeBackendLabel, loadedEffectiveContext = cpuEffectiveCtx,
                                            loadedTrainContext = llamaEngine.modelTrainContextTokens, alert = "${requestedBackend.name} 后端推理失败，已自动回退到 CPU 运行")
                                    }
                                    val retryToken = PerformanceTelemetryHub.beginLlmTurn(modality = "chat", backendLabel = llamaEngine.activeBackendLabel.ifBlank { "CPU" })
                                    var retryEnded = false
                                    nativeResult = try {
                                        val r = llamaEngine.generate(conversationId = conversationId, messages = messages, maxNewTokens = cpuMaxNewTokens, thinking = conversation.reasoningEffort.isEnabled,
                                            sampling = sampling, imagePaths = turnImagePaths, reasoningEffort = conversation.reasoningEffort, onGenerated = PerformanceTelemetryHub.tokenCounter(retryToken)) { chunk ->
                                            raw.append(chunk)
                                            if (activeConversationId == conversationId && activeMessageId == messageId) {
                                                updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, implicitThinking = false)
                                                true
                                            } else false
                                        }
                                        PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, retryToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                                        retryEnded = true
                                        r
                                    } finally {
                                        if (!retryEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = retryToken, completed = false)
                                    }
                                }
                            }
                            nativeResult
                        }
                        hubModel?.type == HubModelType.MnnChat -> {
                            check(hubRepository.isPresent(hubModel)) { "模型文件缺失，请重新下载" }; val entry = hubRepository.entryFile(hubModel); unloadLlamaIfInitialized(); activeBackend = ChatEngineBackend.Mnn
                            if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                            val mnnCtx = contextTokens.coerceAtMost(65536); val maxNewTokens = snapshot.maxNewTokens.coerceAtMost((mnnCtx - 256).coerceAtLeast(128))
                            com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(getApplication(), "chat", "mnn_load model=$modelId opencl=${snapshot.mnnUseOpenCl} ctx=$mnnCtx")
                            val error = mnnEngine.load(config = entry, modelKey = "${hubModel.id}:${hubModel.installedAt}", threads = threads, contextTokens = mnnCtx, useOpenCl = snapshot.mnnUseOpenCl)
                            if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                            check(error == null) { error.orEmpty() }; _state.update { it.copy(loadedModelId = modelId, loadedEffectiveContext = mnnCtx, loadedTrainContext = 0, phase = LlmPhase.Generating) }; val raw = StringBuilder()
                            val mnnLabel = if (snapshot.mnnUseOpenCl) "MNN · OpenCL" else "MNN · CPU"
                            val mnnToken = PerformanceTelemetryHub.beginLlmTurn(modality = "chat", backendLabel = mnnLabel)
                            var mnnEnded = false
                            try {
                                val r = mnnEngine.generate(conversationId, messages, maxNewTokens, conversation.thinking, sampling, onGenerated = PerformanceTelemetryHub.tokenCounter(mnnToken)) { chunk ->
                                    raw.append(chunk)
                                    if (activeConversationId == conversationId && activeMessageId == messageId) {
                                        updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, conversation.thinking)
                                        true
                                    } else false
                                }
                                PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, mnnToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                                mnnEnded = true
                                r
                            } finally {
                                if (!mnnEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = mnnToken, completed = false)
                            }
                        }
                        else -> error("Selected model type cannot be used for chat")
                    }
                } else {
                    unloadLlamaIfInitialized(); activeBackend = ChatEngineBackend.Mnn
                    val status = withContext(Dispatchers.IO) {
                        var current = repository.status(modelId)
                        if (!current.ready && current.present == current.spec.artifacts.size) { runCatching { repository.verify(modelId) }; current = repository.status(modelId) }
                        current
                    }
                    check(status.ready) { "模型未通过校验：${status.message}" }
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    val mnnCtx = contextTokens.coerceAtMost(65536); val maxNewTokens = snapshot.maxNewTokens.coerceAtMost((mnnCtx - 256).coerceAtLeast(128))
                    com.tiggy.bako.diagnostics.DiagnosticsBreadcrumbs.record(getApplication(), "chat", "mnn_builtin_load model=$modelId opencl=${snapshot.mnnUseOpenCl} ctx=$mnnCtx")
                    val error = mnnEngine.load(config = File(status.directory, "config.json"), modelKey = status.spec.revision, threads = threads, contextTokens = mnnCtx, useOpenCl = snapshot.mnnUseOpenCl)
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    check(error == null) { error.orEmpty() }; _state.update { it.copy(loadedModelId = modelId, loadedEffectiveContext = mnnCtx, loadedTrainContext = 0, phase = LlmPhase.Generating) }; val raw = StringBuilder()
                    val mnnLabel = if (snapshot.mnnUseOpenCl) "MNN · OpenCL" else "MNN · CPU"
                    val mnnToken = PerformanceTelemetryHub.beginLlmTurn(modality = "chat", backendLabel = mnnLabel)
                    var mnnEnded = false
                    try {
                        val r = mnnEngine.generate(conversationId, messages, maxNewTokens, conversation.thinking, sampling, onGenerated = PerformanceTelemetryHub.tokenCounter(mnnToken)) { chunk ->
                            raw.append(chunk)
                            if (activeConversationId == conversationId && activeMessageId == messageId) {
                                updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, conversation.thinking)
                                true
                            } else false
                        }
                        PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, mnnToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                        mnnEnded = true
                        r
                    } finally {
                        if (!mnnEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = mnnToken, completed = false)
                    }
                }
            }
            checkNotNull(result) { "另一个任务正在运行，请稍后重试" }; applyResult(conversationId, messageId, result)
        } catch (error: CancellationException) {
            if (_state.value.ready) { updateActiveMessage(LlmMessageStatus.Interrupted); _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null) } }
            throw error
        } catch (error: Throwable) {
            val errMsg = error.message ?: error.toString()
            updateActiveMessage(LlmMessageStatus.Failed)
            _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, error = if (it.selectedId == conversationId) errMsg else it.error) }
            if (!guiLocalOnly(conversationId)) viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), errMsg, "chat") } }
        } finally {
            activeConversationId = null; activeMessageId = null; activeBackend = null; operation = null; dispatchQueuedFollowUpIfAny()
        }
    }
    private suspend fun generateForDocument(conversationId: String, messageId: String, doc: ExtractedDocument, action: DocumentQuickAction, userQuestion: String) {
        try {
            val remoteState = ComputeTargetManager.state.value; val remoteClient = if (remoteState.remoteHasModality("chat")) ComputeTargetManager.activeClient(getApplication()) else null
            if (remoteClient != null) {
                val snapshot = _state.value; val conversation = requireNotNull(snapshot.conversations.firstOrNull { it.id == conversationId })
                check(conversation.permitsCompute(true)) { GUI_LOCAL_ONLY_MESSAGE }
                val systemPrompt = conversation.effectiveSystemPrompt(snapshot.systemPrompt) + PetRepository.effectiveSystemPromptSuffix(); val docText = doc.text.take(48_000)
                val prompt = when (action) {
                    DocumentQuickAction.Ask -> "文档《${doc.fileName}》内容如下：\n\n$docText\n\n请基于以上文档准确回答：$userQuestion"
                    DocumentQuickAction.Summarize -> "请为文档《${doc.fileName}》撰写清晰准确的结构化中文摘要：\n\n$docText"
                    DocumentQuickAction.KeyPoints -> "请提炼文档《${doc.fileName}》的核心要点清单：\n\n$docText"
                    else -> "请按请求「${action.name}」分析文档《${doc.fileName}》并给出清晰结论：\n\n$docText"
                }
                val remoteModelId = remoteState.remoteModelsFor("chat").firstOrNull()?.id.orEmpty()
                val docPeerName = remoteState.activeRemotePeer?.deviceName ?: "Bako"
                _state.update { it.copy(phase = LlmPhase.Generating, loadedBackendLabel = "远端 · $docPeerName") }
                val contentBuf = StringBuilder(); val reasoningBuf = StringBuilder()
                val docRemoteToken = PerformanceTelemetryHub.beginLlmTurn(modality = "doc", backendLabel = "远端 · $docPeerName", isRemote = true)
                var docRemoteEnded = false
                val out = try {
                    val remoteOut = remoteClient.chatCompletionStreaming(
                        requestedModelId = remoteModelId,
                        messages = listOf("system" to systemPrompt, "user" to prompt),
                        maxTokens = snapshot.maxNewTokens,
                        temperature = snapshot.temperature.coerceAtMost(0.5f),
                        topP = snapshot.topP,
                        reasoningEffort = conversation.reasoningEffort,
                        onThinking = { chunk ->
                            PerformanceTelemetryHub.onRemoteText(chunk, docRemoteToken)
                            reasoningBuf.append(chunk); updateAgentMessage(conversationId, messageId, text = contentBuf.toString(), reasoning = reasoningBuf.toString())
                        },
                        onDelta = { chunk ->
                            PerformanceTelemetryHub.onRemoteText(chunk, docRemoteToken)
                            contentBuf.append(chunk)
                            if (!cancelRequested) {
                                updateAgentMessage(conversationId, messageId, text = contentBuf.toString(), reasoning = reasoningBuf.toString())
                                true
                            } else false
                        }
                    )
                    PerformanceTelemetryHub.endLlmTurn(remoteOut.promptTokens, remoteOut.completionTokens, remoteOut.prefillMs * 1000L, remoteOut.decodeMs * 1000L, docRemoteToken)
                    docRemoteEnded = true
                    remoteOut
                } finally {
                    if (!docRemoteEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = docRemoteToken, completed = false)
                }
                updateAgentMessage(conversationId, messageId, text = out.text, reasoning = out.reasoning,
                    status = if (cancelRequested) LlmMessageStatus.Cancelled else LlmMessageStatus.Complete,
                    usage = if (cancelRequested) null else LlmUsage(out.promptTokens, out.completionTokens, estimated = true))
                _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, documentProgress = null) }
                return
            }
            val owner = "llm:$conversationId"
            val result = coordinator.withInference(owner) {
                val snapshot = _state.value; val conversation = requireNotNull(snapshot.conversations.firstOrNull { it.id == conversationId }); val modelId = conversation.modelId
                val threads = snapshot.threads; val contextTokens = snapshot.contextTokens
                val sampling = ChatSamplingParams(temperature = snapshot.temperature.coerceAtMost(0.5f), topP = snapshot.topP, topK = 40, repeatPenalty = snapshot.repeatPenalty)
                val systemPrompt = conversation.effectiveSystemPrompt(snapshot.systemPrompt) + PetRepository.effectiveSystemPromptSuffix()
                val hubModel = withContext(Dispatchers.IO) { hubRepository.find(modelId) }; val effectiveCtx: Int
                val runner: suspend (String, Int, Boolean) -> NativeLlmResult
                val builtInDocGguf: Pair<File, String>? = if (hubModel == null) {
                    val spec = runCatching { repository.model(modelId) }.getOrNull()
                    if (spec?.isGgufChat == true) {
                        val status = withContext(Dispatchers.IO) {
                            var current = repository.status(modelId)
                            if (!current.ready && current.present == current.spec.artifacts.size) { runCatching { repository.verify(modelId) }; current = repository.status(modelId) }
                            current
                        }
                        check(status.ready) { "模型未通过校验：${status.message}" }; val entryName = checkNotNull(status.spec.ggufEntryFile) { "内置 GGUF 模型缺少主权重文件" }; File(status.directory, entryName) to status.spec.revision
                    } else null
                } else null
                val docGguf: Pair<File, String>? = when {
                    builtInDocGguf != null -> builtInDocGguf
                    hubModel != null && hubModel.type == HubModelType.GgufChat -> {
                        check(hubRepository.isPresent(hubModel)) { "模型文件缺失，请重新下载" }; hubRepository.entryFile(hubModel) to "${hubModel.id}:${hubModel.installedAt}"
                    }
                    else -> null
                }
                if (docGguf != null) {
                    ArmCpuCapabilities.requireArmv82DotprodFp16("GGUF 对话")
                    val (entry, modelKey) = docGguf; mnnEngine.unload(); activeBackend = ChatEngineBackend.LlamaGguf
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    var activeBackendPref = LocalLlamaChatEngine.resolveEffectiveBackend(snapshot.ggufBackend)
                    var error = llamaEngine.load(modelFile = entry, modelKey = modelKey, threads = threads, contextTokens = contextTokens, kvPrecision = snapshot.ggufKvPrecision, backend = activeBackendPref)
                    if (error != null && activeBackendPref != GgufComputeBackend.Cpu && !cancelRequested) {
                        LocalLlamaChatEngine.recordFailedBackend(activeBackendPref); llamaEngine.unload(); activeBackendPref = GgufComputeBackend.Cpu
                        error = llamaEngine.load(modelFile = entry, modelKey = modelKey, threads = threads, contextTokens = contextTokens, kvPrecision = snapshot.ggufKvPrecision, backend = GgufComputeBackend.Cpu)
                    }
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    check(error == null) { error.orEmpty() }; effectiveCtx = llamaEngine.effectiveContextTokens.takeIf { it > 0 } ?: contextTokens
                    _state.update {
                        it.copy(loadedModelId = modelId, loadedBackendLabel = llamaEngine.activeBackendLabel, loadedEffectiveContext = effectiveCtx,
                            loadedTrainContext = llamaEngine.modelTrainContextTokens, phase = LlmPhase.Generating)
                    }
                    var stepCounter = 0
                    runner = { prompt, stepMaxTokens, streamToUser ->
                        stepCounter++
                        val stepConvId = "doc-$conversationId-$messageId-$stepCounter"; val msgs = listOf("system" to systemPrompt, "user" to prompt); val raw = StringBuilder()
                        val docToken = PerformanceTelemetryHub.beginLlmTurn(modality = "doc", backendLabel = llamaEngine.activeBackendLabel.ifBlank { activeBackendPref.name })
                        var docEnded = false
                        try {
                            val r = llamaEngine.generate(stepConvId, msgs, stepMaxTokens, false, sampling, onGenerated = PerformanceTelemetryHub.tokenCounter(docToken)) { chunk ->
                                raw.append(chunk)
                                if (streamToUser && activeConversationId == conversationId && activeMessageId == messageId) {
                                    updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, implicitThinking = false)
                                }
                                !cancelRequested && activeConversationId == conversationId && activeMessageId == messageId
                            }
                            PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, docToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                            docEnded = true
                            r
                        } finally {
                            if (!docEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = docToken, completed = false)
                        }
                    }
                } else {
                    unloadLlamaIfInitialized(); activeBackend = ChatEngineBackend.Mnn; val configFile: File; val modelKey: String
                    if (hubModel != null && hubModel.type == HubModelType.MnnChat) {
                        check(hubRepository.isPresent(hubModel)) { "模型文件缺失，请重新下载" }; configFile = hubRepository.entryFile(hubModel); modelKey = "${hubModel.id}:${hubModel.installedAt}"
                    } else {
                        val status = withContext(Dispatchers.IO) {
                            var current = repository.status(modelId)
                            if (!current.ready && current.present == current.spec.artifacts.size) { runCatching { repository.verify(modelId) }; current = repository.status(modelId) }
                            current
                        }
                        check(status.ready) { "模型未通过校验：${status.message}" }; configFile = File(status.directory, "config.json"); modelKey = status.spec.revision
                    }
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    effectiveCtx = contextTokens.coerceAtMost(65536)
                    val error = mnnEngine.load(config = configFile, modelKey = modelKey, threads = threads, contextTokens = effectiveCtx, useOpenCl = snapshot.mnnUseOpenCl)
                    if (cancelRequested) return@withInference NativeLlmResult(1, "", "", 0, 0, 0, 0, 0)
                    check(error == null) { error.orEmpty() }
                    _state.update { it.copy(loadedModelId = modelId, loadedEffectiveContext = effectiveCtx, loadedTrainContext = 0, phase = LlmPhase.Generating) }; var stepCounter = 0
                    runner = { prompt, stepMaxTokens, streamToUser ->
                        stepCounter++
                        val stepConvId = "doc-$conversationId-$messageId-$stepCounter"; val msgs = listOf("system" to systemPrompt, "user" to prompt); val raw = StringBuilder()
                        val mnnLabel = if (snapshot.mnnUseOpenCl) "MNN · OpenCL" else "MNN · CPU"
                        val docToken = PerformanceTelemetryHub.beginLlmTurn(modality = "doc", backendLabel = mnnLabel)
                        var docEnded = false
                        try {
                            val r = mnnEngine.generate(stepConvId, msgs, stepMaxTokens, false, sampling, onGenerated = PerformanceTelemetryHub.tokenCounter(docToken)) { chunk ->
                                raw.append(chunk)
                                if (streamToUser && activeConversationId == conversationId && activeMessageId == messageId) {
                                    updateMessage(conversationId, messageId, raw.toString(), LlmMessageStatus.Streaming, implicitThinking = false)
                                }
                                !cancelRequested && activeConversationId == conversationId && activeMessageId == messageId
                            }
                            PerformanceTelemetryHub.endLlmTurn(r.promptTokens, r.generatedTokens, r.prefillUs, r.decodeUs, docToken, completed = r.finish == 0 || r.finish == 2, prefilledTokens = r.prefilledTokens, decodedTokens = r.decodedTokens)
                            docEnded = true
                            r
                        } finally {
                            if (!docEnded) PerformanceTelemetryHub.endLlmTurn(turnToken = docToken, completed = false)
                        }
                    }
                }
                val maxNew = snapshot.maxNewTokens.coerceAtMost((effectiveCtx - 256).coerceAtLeast(128))
                DocumentSummaryPipeline.execute(doc = doc, action = action, userQuestion = userQuestion, contextTokens = effectiveCtx, maxNewTokens = maxNew, isCancelled = { cancelRequested },
                    onProgress = { progress -> _state.update { it.copy(documentProgress = progress) } }, runInference = runner)
            }
            checkNotNull(result) { "另一个任务正在运行，请稍后重试" }; applyResult(conversationId, messageId, result)
        } catch (error: CancellationException) {
            if (_state.value.ready) { updateActiveMessage(LlmMessageStatus.Interrupted); _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, documentProgress = null) } }
            throw error
        } catch (error: Throwable) {
            val errMsg = error.message ?: error.toString()
            updateActiveMessage(LlmMessageStatus.Failed)
            _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, documentProgress = null, error = if (it.selectedId == conversationId) errMsg else it.error) }
            if (!guiLocalOnly(conversationId)) viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), errMsg, "chat") } }
        } finally {
            _state.update { it.copy(documentProgress = null) }; activeConversationId = null; activeMessageId = null; activeBackend = null; operation = null
        }
    }
    private fun applyResult(conversationId: String, messageId: String, result: NativeLlmResult) {
        val status = when (result.finish) { 0 -> LlmMessageStatus.Complete; 1 -> LlmMessageStatus.Cancelled; 2 -> LlmMessageStatus.MaxTokens; else -> LlmMessageStatus.Failed }
        val thinking = _state.value.conversations.firstOrNull { it.id == conversationId }?.thinking == true; val implicitThinking = activeBackend == ChatEngineBackend.Mnn && thinking
        val usage = result.usage().takeIf { (result.finish == 0 || result.finish == 2) && (it.promptTokens > 0 || it.generatedTokens > 0) }
        updateMessage(conversationId, messageId, result.text, status, implicitThinking, usage)
        _state.update {
            it.copy(
                phase = LlmPhase.Idle,
                workingModelId = null,
                error = if (it.selectedId == conversationId) result.error.ifBlank { null } else it.error
            )
        }
        if (result.error.isNotBlank() && result.finish != 1) {
            if (!guiLocalOnly(conversationId)) viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), result.error, "chat") } }
        }
    }
    fun cancel() {
        pendingApprovalDeferred?.complete(false)
        pendingApprovalDeferred = null; _state.update { it.copy(pendingApproval = null) }
        if (_state.value.phase == LlmPhase.Loading || _state.value.phase == LlmPhase.Generating) { cancelRequested = true }
        when (_state.value.phase) {
            LlmPhase.Downloading -> operation?.cancel()
            LlmPhase.Loading, LlmPhase.Generating -> {
                ComputeTargetManager.activeClient(getApplication())?.cancelCurrent()
                when (activeBackend) {
                    ChatEngineBackend.LlamaGguf -> cancelLlamaIfInitialized(); ChatEngineBackend.Mnn -> mnnEngine.cancel()
                    null -> {
                        mnnEngine.cancel(); cancelLlamaIfInitialized(); LocalMultimodalRuntime.get(getApplication()).cancelCurrent()
                        operation?.cancel()
                    }
                }
            }
            LlmPhase.Idle -> Unit
        }
    }
    fun downloadModel(id: String) {
        val spec = repository.catalog.firstOrNull { it.id == id } ?: return
        ModelDownloadManager.enqueue(context = getApplication(), id = "builtin-llm:$id", title = spec.name, onSuccess = { refreshModels() }) { onProgress ->
            repository.download(id) { progress -> onProgress(progress.file, progress.completed, progress.total) }
        }
    }
    fun verifyModel(id: String) = runModelTask(id) { modelId -> _state.update { it.copy(download = null) }; withContext(Dispatchers.IO) { repository.verify(modelId) } }
    private fun runModelTask(id: String, action: suspend (String) -> Unit) {
        if (_state.value.busy || repository.catalog.none { it.id == id }) return
        _state.update { it.copy(phase = LlmPhase.Downloading, workingModelId = id, error = null, alert = null) }
        operation = viewModelScope.launch {
            try {
                val completed = coordinator.withInference("llm-models:$id") { withContext(Dispatchers.IO) { action(id) } }
                checkNotNull(completed) { "另一个任务正在运行，请稍后重试" }; val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }
                _state.update { it.copy(models = models, chatModels = choices, phase = LlmPhase.Idle, workingModelId = null, download = null) }
            } catch (error: CancellationException) {
                _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, download = null) }
                throw error
            } catch (error: Throwable) {
                val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }
                _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, alert = error.message ?: error.toString(), models = models, chatModels = choices) }
            } finally {
                operation = null
            }
        }
    }
    fun deleteModel(id: String) {
        if (_state.value.busy) return
        operation = viewModelScope.launch {
            _state.update { it.copy(phase = LlmPhase.Downloading, workingModelId = id) }
            try {
                val deleted = coordinator.withInference("llm-delete:$id") {
                    if (_state.value.loadedModelId == id) { mnnEngine.unload(); unloadLlamaIfInitialized(); _state.update { it.copy(loadedModelId = null) } }
                    withContext(Dispatchers.IO) { repository.delete(id) }
                }
                checkNotNull(deleted) { "另一个任务正在运行，请稍后重试" }; val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }
                _state.update { it.copy(models = models, chatModels = choices, phase = LlmPhase.Idle, workingModelId = null) }
            } catch (error: Throwable) {
                val (models, choices) = withContext(Dispatchers.IO) { buildModelLists() }
                _state.update { it.copy(phase = LlmPhase.Idle, workingModelId = null, alert = error.message ?: error.toString(), models = models, chatModels = choices) }
            } finally {
                operation = null
            }
        }
    }
    suspend fun unloadIfLoadedSync(modelId: String) {
        if (_state.value.loadedModelId == modelId) { mnnEngine.unload(); unloadLlamaIfInitialized(); _state.update { it.copy(loadedModelId = null, loadedEffectiveContext = 0, loadedTrainContext = 0) } }
    }
    fun unloadIfLoaded(modelId: String) { if (_state.value.loadedModelId == modelId) { viewModelScope.launch { unloadIfLoadedSync(modelId) } } }
    private fun buildModelLists(): Pair<List<LlmModelStatus>, List<ChatModelChoice>> {
        val builtIn = repository.catalog.filter { it.kind == LlmModelKind.Chat }.map { spec ->
            runCatching { repository.status(spec.id) }.getOrElse { LlmModelStatus(spec, repository.directory(spec.id), 0, false, "无法读取模型目录") }
        }
        val hubInstalled = hubRepository.refresh().filter { it.type == HubModelType.GgufChat || it.type == HubModelType.MnnChat }
        val choices = buildList {
            builtIn.forEach { status ->
                val isGguf = status.spec.isGgufChat; val backend = if (isGguf) ChatEngineBackend.LlamaGguf else ChatEngineBackend.Mnn
                val hasVision = isGguf && status.ready && status.spec.ggufMmprojFile != null; val visionTag = if (hasVision) " · 识图" else ""
                val entryFile = if (isGguf && status.ready) status.spec.ggufEntryFile?.let { File(status.directory, it) } else null
                val caps = GgufHeaderParser.inspectModelCapabilities(entryFile = entryFile, modelNameHint = status.spec.name, isMnn = !isGguf); val ctxTag = caps.formatContextShort()?.let { " · $it" }.orEmpty()
                add(ChatModelChoice(id = status.spec.id, name = status.spec.name, backend = backend, totalBytes = status.spec.totalBytes, ready = status.ready,
                    detail = if (status.ready) "已就绪 · ${backend.label}$visionTag$ctxTag · ${formatBytesCompact(status.spec.totalBytes)}"
                    else "${status.message}$ctxTag · ${formatBytesCompact(status.spec.totalBytes)}", builtIn = true, supportsVision = hasVision, capabilities = caps))
            }
            hubInstalled.forEach { model ->
                val backend = if (model.type == HubModelType.GgufChat) ChatEngineBackend.LlamaGguf else ChatEngineBackend.Mnn; val present = hubRepository.isPresent(model)
                val hasVision = present && hubRepository.hasVisionSupport(model); val visionTag = if (hasVision) " · 识图" else ""
                val linkedTag = if (model.isLinkedExternal) " · 已挂载" else ""
                val entryFile = if (model.type == HubModelType.GgufChat && present) hubRepository.entryFile(model) else null
                val caps = GgufHeaderParser.inspectModelCapabilities(entryFile = entryFile, modelNameHint = model.name, isMnn = model.type == HubModelType.MnnChat)
                val ctxTag = caps.formatContextShort()?.let { " · $it" }.orEmpty()
                add(ChatModelChoice(id = model.id, name = model.name, backend = backend, totalBytes = model.totalBytes, ready = present,
                    detail = if (present) "已就绪 · ${backend.label}$visionTag$ctxTag$linkedTag · ${formatBytesCompact(model.totalBytes)}" else "文件缺失", builtIn = false, supportsVision = hasVision, capabilities = caps))
            }
        }
        return builtIn to choices
    }
    private suspend fun retrieveKnowledgeHits(kbId: String, query: String, allowRemote: Boolean): List<com.tiggy.bako.data.KnowledgeHit> = withContext(Dispatchers.IO) {
        val kbStore = KnowledgeBaseStore.get(getApplication()); val chunks = kbStore.loadChunksForBase(kbId); val remoteState = ComputeTargetManager.state.value
        val remoteClient = if (allowRemote) ComputeTargetManager.activeClient(getApplication()) else null
        if (chunks.isEmpty()) {
            if (remoteClient != null) { return@withContext runCatching { remoteClient.searchKnowledgeBases(query, knowledgeBaseId = null, topK = 4) }.getOrDefault(emptyList()) }
            return@withContext emptyList()
        }
        val embModelId = chunks.firstOrNull { !it.embeddingModelId.isNullOrBlank() }?.embeddingModelId; val embModel = embModelId?.let { hubRepository.find(it) }
            ?.takeIf { it.type == HubModelType.Embedding && hubRepository.isPresent(it) }
        var queryVec: FloatArray? = null
        if (embModel != null && chunks.any { it.embedding != null }) {
            val engine = LocalLlamaEmbeddingEngine()
            try {
                val err = engine.load(modelFile = hubRepository.entryFile(embModel), modelKey = "${embModel.id}:${embModel.installedAt}", threads = 4, contextTokens = 1024)
                if (err == null) { queryVec = engine.embed(query) }
            } finally {
                engine.close()
            }
        } else if (remoteClient != null && remoteState.remoteHasModality("embedding") && chunks.any { it.embedding != null }) {
            queryVec = runCatching { remoteClient.embedTexts(embModelId.orEmpty(), listOf(query)).second.firstOrNull() }.getOrNull()
        }
        KnowledgeBaseSearch.rankHybridHits(query, queryVec, chunks, topK = 4)
    }
    private fun updateMessageCitations(conversationId: String, messageId: String, citations: List<LlmCitation>) {
        updateConversation(conversationId) { conversation ->
            conversation.copy(messages = conversation.messages.map { message ->
                if (message.id == messageId) message.copy(citations = citations) else message
            })
        }
    }
    private fun updateActiveMessage(status: LlmMessageStatus) {
        val conversationId = activeConversationId ?: return; val messageId = activeMessageId ?: return
        updateConversation(conversationId) { conversation ->
            conversation.copy(messages = conversation.messages.map {
                if (it.id == messageId) it.copy(status = status) else it
            })
        }
    }
    private fun updateMessage(conversationId: String, messageId: String, raw: String, status: LlmMessageStatus, implicitThinking: Boolean = false, usage: LlmUsage? = null) {
        val (content, reasoning) = splitReasoning(raw, implicitThinking)
        updateConversation(conversationId) { conversation ->
            conversation.copy(messages = conversation.messages.map { message ->
                if (message.id == messageId) message.copy(content = content, reasoning = reasoning, status = status, usage = usage)
                else message
            })
        }
    }
    private fun updateConversation(id: String, transform: (LlmConversation) -> LlmConversation) {
        _state.update { state -> state.copy(conversations = state.conversations.map { if (it.id == id) transform(it) else it }) }
    }
    private suspend fun persist(snapshot: LlmChatSnapshot) {
        if (!persistenceEnabled) return
        val saved = withContext(Dispatchers.IO) { runCatching { store.save(snapshot) } }
        if (saved.isSuccess) {
            storageErrorShown = false
        } else if (!storageErrorShown) {
            storageErrorShown = true; _state.update { it.copy(alert = "会话保存失败：${saved.exceptionOrNull()?.message ?: "存储不可用"}") }
        }
    }
    override fun onCleared() {
        mnnEngine.cancel(); cancelLlamaIfInitialized()
        val snapshotToSave = if (_state.value.ready && persistenceEnabled) {
            LlmChatSnapshot(_state.value.conversations, _state.value.selectedId, _state.value.drafts)
        } else null
        Thread({
            if (snapshotToSave != null) { runCatching { store.save(snapshotToSave) } }
            mnnEngine.close(); closeLlamaIfInitialized(); coordinator.unregisterEvictor(evictionKey)
        }, "llm-engine-close").start()
        super.onCleared()
    }
    companion object {
        private const val GUI_LOCAL_ONLY_MESSAGE = "本会话可能包含手机 GUI 内容，仅允许本机模型处理；如需外部模型或配对设备，请先新建对话。"
        const val MIN_CONTEXT_TOKENS = 512
        const val MAX_CONTEXT_TOKENS = 1_048_576
        const val MIN_MAX_NEW_TOKENS = 128
        const val MAX_MAX_NEW_TOKENS = 65_536
        private const val DEFAULT_MODEL = "nanbeige4.3-3b"
        private const val DEFAULT_CONTEXT_TOKENS = 8192
        private const val DEFAULT_MAX_NEW_TOKENS = 4096
        private const val DEFAULT_THREADS = 4
        private const val DEFAULT_TEMPERATURE = 0.7f
        private const val DEFAULT_TOP_P = 0.9f
        private const val DEFAULT_REPEAT_PENALTY = 1.1f
        private const val MAX_INPUT_CHARACTERS = 512_000
        private const val MAX_CHAT_IMAGE_BYTES = 32L * 1024L * 1024L
        fun newConversation(modelId: String = DEFAULT_MODEL) = LlmConversation(id = UUID.randomUUID().toString(), title = "新对话", modelId = modelId, thinking = true, reasoningEffort = ReasoningEffort.XHigh)
        fun conversationTitle(text: String) = text.replace(Regex("\\s+"), " ").trim().take(42)
    }
}
