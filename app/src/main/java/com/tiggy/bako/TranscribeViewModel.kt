package com.tiggy.bako

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tiggy.bako.data.*
import com.tiggy.bako.engine.*
import com.tiggy.bako.peer.ComputeTargetManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

data class AsrModelOption(val id: String, val name: String, val family: AsrFamily, val modelFile: File?, val ready: Boolean, val isBuiltIn: Boolean)

data class TranscribeUiState(val settings: AsrSettings = AsrSettings(), val builtInAsrStatus: PackagedModelStatus? = null, val builtInS2sStatus: PackagedModelStatus? = null,
    val availableModels: List<AsrModelOption> = emptyList(), val s2sModels: List<AsrModelOption> = emptyList(), val downloadingAsr: Boolean = false, val asrDownloadProgress: Float = 0f,
    val asrDownloadMessage: String = "", val downloadingS2s: Boolean = false, val s2sDownloadProgress: Float = 0f, val s2sDownloadMessage: String = "", val isRecording: Boolean = false, val isVoiceCallRecording: Boolean = false, val micAmplitude: Float = 0f,
    val recordingSec: Int = 0, val activeJob: AsrJob? = null, val records: List<AsrRecord> = emptyList(), val error: String? = null) {
    val activeModel: AsrModelOption? get() = availableModels.firstOrNull { it.id == settings.selectedModelId }
            ?: availableModels.firstOrNull { it.ready }
            ?: availableModels.firstOrNull()
    val activeS2sModel: AsrModelOption? get() = s2sModels.firstOrNull { it.ready }
}

class TranscribeViewModel(application: Application) : AndroidViewModel(application) {
    private val prefs = application.getSharedPreferences("omni_asr_prefs", Application.MODE_PRIVATE)
    private val hubRepo = InstalledHubModelsRepository.get(application)
    private val coordinator = LocalInferenceCoordinator.shared
    private val builtInAsrRepo = PackagedModelRepository(context = application, assetName = "sensevoice_asr.json", dirRelativePath = "models/sensevoice_asr", displayName = "SenseVoice-Small")
    private val builtInS2sRepo = PackagedModelRepository(context = application, assetName = "lfm3_audio.json", dirRelativePath = "models/lfm3_audio", displayName = "LFM3-Audio 2B")
    private val engine = AsrEngine(application)
    val recorder = AudioRecorderHelper(viewModelScope)
    private val _state = MutableStateFlow(TranscribeUiState(settings = loadSettings(), records = engine.loadHistory()))
    val state: StateFlow<TranscribeUiState> = _state.asStateFlow()
    private var activeTranscribeJob: Job? = null
    init {
        refreshModels(); viewModelScope.launch { hubRepo.models.collect { refreshModels() } }; viewModelScope.launch { ComputeTargetManager.state.collect { refreshModels() } }
        viewModelScope.launch {
            var lastRev = ModelDownloadManager.state.value.revision
            var lastErrTs = 0L
            ModelDownloadManager.state.collect { dl ->
                if (dl.revision != lastRev) { lastRev = dl.revision; viewModelScope.launch(Dispatchers.IO) { refreshModels() } }
                val active = dl.active
                val asrPending = dl.isPendingOrActive(DL_ID_SENSEVOICE)
                val asrActive = active?.id == DL_ID_SENSEVOICE
                val s2sPending = dl.isPendingOrActive(DL_ID_LFM3)
                val s2sActive = active?.id == DL_ID_LFM3
                val failed = dl.history.firstOrNull {
                    (it.id == DL_ID_SENSEVOICE || it.id == DL_ID_LFM3) &&
                        it.status == DownloadHistoryStatus.Failed && it.timestampMs > lastErrTs
                }
                if (failed != null) lastErrTs = failed.timestampMs
                _state.update {
                    it.copy(
                        downloadingAsr = asrPending,
                        asrDownloadProgress = if (asrActive) active.fraction else 0f,
                        asrDownloadMessage = when { asrActive -> active.file; asrPending -> "排队等待下载…"; else -> "" },
                        downloadingS2s = s2sPending,
                        s2sDownloadProgress = if (s2sActive) active.fraction else 0f,
                        s2sDownloadMessage = when { s2sActive -> active.file; s2sPending -> "排队等待下载…"; else -> "" },
                        error = failed?.detail?.takeIf { msg -> msg.isNotBlank() } ?: it.error
                    )
                }
            }
        }
        viewModelScope.launch { recorder.isRecording.collect { rec -> _state.update { it.copy(isRecording = rec, isVoiceCallRecording = if (rec) it.isVoiceCallRecording else false) } } }
        viewModelScope.launch { recorder.amplitude.collect { amp -> _state.update { it.copy(micAmplitude = amp) } } }
        viewModelScope.launch { recorder.elapsedSec.collect { sec -> _state.update { it.copy(recordingSec = sec) } } }
    }
    fun refreshModels() {
        val asrStatus = builtInAsrRepo.status(); val s2sStatus = builtInS2sRepo.status(); val installed = hubRepo.models.value
        val asrOptions = buildList {
            val remoteState = ComputeTargetManager.state.value
            if (remoteState.remoteHasModality("asr")) {
                val peerName = remoteState.activeRemotePeer?.deviceName ?: "远端设备"; val remoteAsr = remoteState.remoteModelsFor("asr").firstOrNull()
                add(AsrModelOption(id = "remote:${remoteAsr?.id ?: "asr"}", name = "$peerName · ${remoteAsr?.name ?: "远端转写"}",
                    family = AsrFamily.detectFromName(remoteAsr?.name.orEmpty()) ?: AsrFamily.SenseVoice, modelFile = null, ready = true, isBuiltIn = false))
            }
            val builtInFile = File(builtInAsrRepo.modelDir, "sensevoice-small-q8-audiocpp-v1.gguf").takeIf { it.isFile && asrStatus.ready }
            add(AsrModelOption(id = AsrSettings.BUILTIN_SENSEVOICE_ID, name = "SenseVoice-Small (242 MB)", family = AsrFamily.SenseVoice, modelFile = builtInFile, ready = builtInFile != null, isBuiltIn = true))
            installed.filter { it.type == HubModelType.SpeechAsr }.forEach { model ->
                val f = hubRepo.entryFile(model).takeIf { it.isFile }; val fam = AsrFamily.fromWire(model.metadata["family"]) ?: AsrFamily.detectFromName(model.name + " " + model.entryFile) ?: AsrFamily.Qwen3Asr
                add(AsrModelOption(id = model.id, name = model.name, family = fam, modelFile = f, ready = f != null, isBuiltIn = false))
            }
        }
        val s2sOptions = buildList {
            val builtInS2sFile = File(builtInS2sRepo.modelDir, "LFM3-Audio-2B-Q4_K_M.gguf").takeIf { it.isFile && s2sStatus.ready }
            add(AsrModelOption(id = AsrSettings.BUILTIN_LFM3_AUDIO_ID, name = "LFM3-Audio 2B (1.31 GB)", family = AsrFamily.Lfm3Audio, modelFile = builtInS2sFile, ready = builtInS2sFile != null, isBuiltIn = true))
            installed.filter { it.type == HubModelType.SpeechS2S }.forEach { model ->
                val f = hubRepo.entryFile(model).takeIf { it.isFile }; val fam = AsrFamily.fromWire(model.metadata["family"]) ?: AsrFamily.detectFromName(model.name + " " + model.entryFile) ?: AsrFamily.Lfm3Audio
                add(AsrModelOption(id = model.id, name = model.name, family = fam, modelFile = f, ready = f != null, isBuiltIn = false))
            }
        }
        _state.update { it.copy(builtInAsrStatus = asrStatus, builtInS2sStatus = s2sStatus, availableModels = asrOptions, s2sModels = s2sOptions) }
    }
    fun updateSettings(transform: (AsrSettings) -> AsrSettings) {
        val next = transform(_state.value.settings); prefs.edit().putString("settings_json", next.toJson().toString()).apply(); _state.update { it.copy(settings = next, error = null) }
    }
    fun selectModel(modelId: String) = updateSettings { it.copy(selectedModelId = modelId) }
    fun setLanguage(lang: AsrLanguage) = updateSettings { it.copy(language = lang) }
    fun setBackend(backend: SpeechComputeBackend) = updateSettings { it.copy(backend = backend) }
    fun setThreads(threads: Int) = updateSettings { it.copy(threads = threads.coerceIn(2, 8)) }
    fun setEnableItn(enable: Boolean) = updateSettings { it.copy(enableItn = enable) }
    fun clearError() { _state.update { it.copy(error = null) } }
    fun downloadBuiltInAsr() {
        ModelDownloadManager.enqueue(context = getApplication(), id = DL_ID_SENSEVOICE, title = "SenseVoice-Small (242 MB)", onSuccess = { refreshModels() }) { onProgress ->
            builtInAsrRepo.download { file, done, total -> onProgress(file, done, total) }
        }
    }
    fun deleteBuiltInAsr() {
        ModelDownloadManager.cancelQueued(DL_ID_SENSEVOICE)
        viewModelScope.launch(Dispatchers.IO) { builtInAsrRepo.delete(); refreshModels() }
    }
    fun downloadBuiltInS2s() {
        ModelDownloadManager.enqueue(context = getApplication(), id = DL_ID_LFM3, title = "LFM3-Audio 2B", onSuccess = { refreshModels() }) { onProgress ->
            builtInS2sRepo.download { file, done, total -> onProgress(file, done, total) }
        }
    }
    fun cancelBuiltInAsrDownload() { ModelDownloadManager.cancelQueued(DL_ID_SENSEVOICE) }
    fun deleteBuiltInS2s() {
        ModelDownloadManager.cancelQueued(DL_ID_LFM3)
        viewModelScope.launch(Dispatchers.IO) { builtInS2sRepo.delete(); refreshModels() }
    }
    fun startRecording() { _state.update { it.copy(isVoiceCallRecording = false) }; val out = engine.newRecordingFile(); val res = recorder.start(out); res.onFailure { err -> _state.update { it.copy(error = err.message ?: "无法启动录音") } } }
    fun startVoiceCallRecording(onPcmChunk: (ShortArray, Int) -> Unit) {
        _state.update { it.copy(isVoiceCallRecording = true) }
        val out = engine.newRecordingFile(); val res = recorder.start(outputWav = out, sampleRate = AudioRecorderHelper.SAMPLE_RATE, chunkSamples = 512, enableVoiceEffects = true, onPcmChunk = onPcmChunk)
        res.onFailure { err -> _state.update { it.copy(isVoiceCallRecording = false, error = err.message ?: "无法启动语音通话录音") } }
    }
    fun newTempVoiceWavFile(): File = engine.newRecordingFile()
    fun cancelRecording() { _state.update { it.copy(isVoiceCallRecording = false) }; viewModelScope.launch { recorder.cancel() } }
    fun stopRecordingAndTranscribe() {
        _state.update { it.copy(isVoiceCallRecording = false) }
        viewModelScope.launch {
            val captured = recorder.stop()
            if (captured == null) {
                _state.update { it.copy(error = "录音时长过短，请重试") }
                return@launch
            }
            val (wavFile, _) = captured; launchTranscription(wavFile, title = "离线录音 ${java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date())}")
        }
    }
    fun importAndTranscribe(uri: Uri) {
        viewModelScope.launch {
            val displayName = resolveUriDisplayName(uri) ?: "导入音频"; _state.update { it.copy(activeJob = AsrJob(UUID.randomUUID().toString(), displayName, 0.04f, "正在解码音频文件…"), error = null) }
            val destWav = engine.newRecordingFile(); val decoded = runCatching { AudioRecorderHelper.decodeAudioUriToMono16kWav(getApplication(), uri, destWav) }
            decoded.onFailure { err ->
                destWav.delete(); _state.update { it.copy(activeJob = null, error = "音频解码失败：${err.message}") }
            }.onSuccess {
                launchTranscription(destWav, title = displayName.substringBeforeLast('.'))
            }
        }
    }
    fun launchTranscription(audioWav: File, title: String) {
        val remoteState = ComputeTargetManager.state.value; val remoteClient = if (remoteState.remoteHasModality("asr")) ComputeTargetManager.activeClient(getApplication()) else null; val model = _state.value.activeModel
        if (remoteClient == null && (model == null || !model.ready || model.modelFile == null)) {
            _state.update { it.copy(activeJob = null, error = "请先在「模型」页下载 SenseVoice-Small 或其他转写模型") }
            return
        }
        activeTranscribeJob?.cancel()
        val jobId = UUID.randomUUID().toString(); val initialStage = if (remoteClient != null) "正在上传至 ${remoteState.activeRemotePeer?.deviceName ?: "远端设备"} 转写…" else "等待推理队列…"
        _state.update { it.copy(activeJob = AsrJob(jobId, title, 0.06f, initialStage), error = null) }
        activeTranscribeJob = viewModelScope.launch {
            val app = getApplication<Application>(); InferenceKeepAliveManager.begin(app, "语音转写", title, onCancel = ::cancelActive)
            try {
                val record = if (remoteClient != null) {
                    val remoteAsrId = remoteState.remoteModelsFor("asr").firstOrNull()?.id.orEmpty()
                    remoteClient.transcribeAudio(audioFile = audioWav, requestedModelId = remoteAsrId, language = _state.value.settings.language.code) { stage ->
                        _state.update { s -> s.copy(activeJob = s.activeJob?.copy(progress = 0.5f, stage = stage)) }; InferenceKeepAliveManager.update(stage, 0.5f)
                    }.copy(title = title)
                } else {
                    coordinator.withInference("asr:$jobId") {
                        engine.transcribe(audioFile = audioWav, title = title, modelFile = requireNotNull(model?.modelFile), modelId = model.id, modelName = model.name, family = model.family,
                            settings = _state.value.settings) { upd ->
                            _state.update { s -> s.copy(activeJob = s.activeJob?.copy(progress = upd.progress ?: s.activeJob.progress, stage = upd.stage ?: s.activeJob.stage)) }
                            InferenceKeepAliveManager.update(upd.stage ?: title, upd.progress)
                        }
                    }
                }
                if (record == null) {
                    _state.update { it.copy(activeJob = null, error = "当前有其他本地推理任务正在执行，请稍后再试") }
                    return@launch
                }
                val updated = listOf(record) + _state.value.records.take(59); engine.saveHistory(updated); _state.update { it.copy(activeJob = null, records = updated, error = null) }
            } catch (e: CancellationException) {
                _state.update { it.copy(activeJob = null) }
            } catch (t: Throwable) {
                val errMsg = t.message ?: "转写失败"
                _state.update { it.copy(activeJob = null, error = errMsg) }
                viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), errMsg, "asr") } }
            } finally {
                InferenceKeepAliveManager.end()
            }
        }
    }
    /** Direct suspend helper used by Chat Voice Input and Cascaded Live Voice Call. */
    suspend fun transcribeAudioDirect(audioWav: File): Result<String> {
        val remoteState = ComputeTargetManager.state.value; val remoteClient = if (remoteState.remoteHasModality("asr")) ComputeTargetManager.activeClient(getApplication()) else null
        if (remoteClient != null) {
            return runCatching { val remoteAsrId = remoteState.remoteModelsFor("asr").firstOrNull()?.id.orEmpty(); remoteClient.transcribeAudio(audioWav, remoteAsrId, _state.value.settings.language.code).text }
        }
        refreshModels(); val model = _state.value.activeModel
        if (model == null || !model.ready || model.modelFile == null) { return Result.failure(IllegalStateException("请先在「模型」页下载 SenseVoice-Small (242 MB) 离线语音转写模型")) }
        return runCatching {
            val rec = coordinator.withInference("asr-quick") {
                engine.transcribe(audioFile = audioWav, title = "语音输入", modelFile = model.modelFile, modelId = model.id, modelName = model.name, family = model.family, settings = _state.value.settings) {}
            } ?: throw IllegalStateException("本地推理忙，请稍候重试")
            rec.text
        }
    }
    /** Decodes any user-picked audio file URI into mono 16k WAV and runs offline ASR for Chat auto-attachments. */
    suspend fun transcribeAudioUriDirect(uri: Uri): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val displayName = resolveUriDisplayName(uri) ?: "audio"
        val tempWav = engine.newRecordingFile()
        try {
            AudioRecorderHelper.decodeAudioUriToMono16kWav(getApplication(), uri, tempWav)
            transcribeAudioDirect(tempWav).map { text -> displayName to text }
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            tempWav.delete()
        }
    }
    /** Direct suspend helper used by Native S2S Live Voice Call (LFM3-Audio / Ming-3.0-Audio). */
    suspend fun runNativeS2sDirect(inputWav: File, onStage: (String) -> Unit): Result<NativeS2sTurnResult> {
        refreshModels(); val model = _state.value.activeS2sModel
        if (model == null || !model.ready || model.modelFile == null) { return Result.failure(IllegalStateException("请先在「模型」页下载 LFM3-Audio 2B 端到端语音通话模型")) }
        return runCatching {
            coordinator.withInference("s2s-live") {
                engine.runNativeS2sTurn(inputWav = inputWav, modelFile = model.modelFile, family = model.family, backend = _state.value.settings.backend,
                    threads = _state.value.settings.threads) { upd -> upd.stage?.let(onStage) }
            } ?: throw IllegalStateException("本地推理忙，请稍候重试")
        }
    }
    fun cancelActive() {
        engine.cancelActive(); ComputeTargetManager.activeClient(getApplication())?.cancelCurrent()
        activeTranscribeJob?.cancel()
        _state.update { it.copy(activeJob = null) }
    }
    fun deleteRecord(record: AsrRecord) { engine.deleteRecord(record); val updated = _state.value.records.filterNot { it.id == record.id }; engine.saveHistory(updated); _state.update { it.copy(records = updated) } }
    private fun resolveUriDisplayName(uri: Uri): String? = runCatching {
        getApplication<Application>().contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull()
    private fun loadSettings(): AsrSettings = runCatching { prefs.getString("settings_json", null)?.let { AsrSettings.fromJson(JSONObject(it)) } }.getOrNull() ?: AsrSettings()
    companion object {
        const val DL_ID_SENSEVOICE = "builtin:sensevoice_asr"
        const val DL_ID_LFM3 = "builtin:lfm3_audio"
    }
}
