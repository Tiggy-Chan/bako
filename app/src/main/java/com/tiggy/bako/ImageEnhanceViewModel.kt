package com.tiggy.bako

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.tiggy.bako.data.*
import android.graphics.BitmapFactory
import com.tiggy.bako.engine.*
import com.tiggy.bako.peer.ComputeTargetManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

data class ImageEnhanceUiState(val upscalerStatus: PackagedModelStatus? = null, val mattingStatus: PackagedModelStatus? = null, val downloadingUpscaler: Boolean = false, val upscalerDownloadProgress: Float = 0f,
    val upscalerDownloadMessage: String = "", val downloadingMatting: Boolean = false, val mattingDownloadProgress: Float = 0f, val mattingDownloadMessage: String = "", val processing: Boolean = false,
    val progress: Float = 0f, val stage: String = "", val lastResult: ImageEnhanceResult? = null, val remoteUpscalerReady: Boolean = false, val remoteMattingReady: Boolean = false, val error: String? = null) {
    val upscalerReady: Boolean get() = upscalerStatus?.ready == true || remoteUpscalerReady; val mattingReady: Boolean get() = mattingStatus?.ready == true || remoteMattingReady
}

class ImageEnhanceViewModel(application: Application) : AndroidViewModel(application) {
    private val coordinator = LocalInferenceCoordinator.shared
    private val hubRepo = InstalledHubModelsRepository.get(application)
    private val upscalerRepo = PackagedModelRepository(context = application, assetName = "realesrgan_x4.json", dirRelativePath = "models/realesrgan_x4", displayName = "Real-ESRGAN 4×")
    private val mattingRepo = PackagedModelRepository(context = application, assetName = "birefnet_lite.json", dirRelativePath = "models/birefnet_lite", displayName = "BiRefNet-lite 抠图")
    private val engine = ImageEnhanceEngine(application)
    private val _state = MutableStateFlow(ImageEnhanceUiState())
    val state: StateFlow<ImageEnhanceUiState> = _state.asStateFlow()
    private var activeJob: Job? = null
    init {
        refreshModels(); viewModelScope.launch { hubRepo.models.collect { refreshModels() } }
        viewModelScope.launch { ComputeTargetManager.state.collect { ct -> _state.update { it.copy(remoteUpscalerReady = ct.remoteHasModality("upscaler"), remoteMattingReady = ct.remoteHasModality("matting")) } } }
        viewModelScope.launch {
            var lastRev = ModelDownloadManager.state.value.revision
            var lastErrTs = 0L
            ModelDownloadManager.state.collect { dl ->
                if (dl.revision != lastRev) { lastRev = dl.revision; viewModelScope.launch(Dispatchers.IO) { refreshModels() } }
                val active = dl.active
                val upPending = dl.isPendingOrActive(DL_ID_ESRGAN)
                val upCurrent = active?.id == DL_ID_ESRGAN
                val matPending = dl.isPendingOrActive(DL_ID_BIREFNET)
                val matCurrent = active?.id == DL_ID_BIREFNET
                val failed = dl.history.firstOrNull {
                    (it.id == DL_ID_ESRGAN || it.id == DL_ID_BIREFNET) &&
                        it.status == DownloadHistoryStatus.Failed && it.timestampMs > lastErrTs
                }
                if (failed != null) lastErrTs = failed.timestampMs
                _state.update {
                    it.copy(
                        downloadingUpscaler = upPending,
                        upscalerDownloadProgress = if (upCurrent) active.fraction else 0f,
                        upscalerDownloadMessage = when { upCurrent -> active.file; upPending -> "排队等待下载…"; else -> "" },
                        downloadingMatting = matPending,
                        mattingDownloadProgress = if (matCurrent) active.fraction else 0f,
                        mattingDownloadMessage = when { matCurrent -> active.file; matPending -> "排队等待下载…"; else -> "" },
                        error = failed?.detail?.takeIf { msg -> msg.isNotBlank() } ?: it.error
                    )
                }
            }
        }
    }
    fun refreshModels() { val up = runCatching { upscalerRepo.status() }.getOrNull(); val mat = runCatching { mattingRepo.status() }.getOrNull(); _state.update { it.copy(upscalerStatus = up, mattingStatus = mat) } }
    fun clearError() = _state.update { it.copy(error = null) }
    fun clearLastResult() = _state.update { it.copy(lastResult = null) }
    private fun resolveUpscalerFile(): File? {
        val builtIn = File(upscalerRepo.modelDir, "RealESRGAN_x4plus_6B.safetensors")
        if (builtIn.isFile && builtIn.length() > 1_000_000L) return builtIn
        val legacy = File(upscalerRepo.modelDir, "RealESRGAN_x4plus.safetensors")
        if (legacy.isFile && legacy.length() > 1_000_000L) return legacy
        return hubRepo.models.value.firstOrNull { it.type == HubModelType.ImageUpscaler }
            ?.let { hubRepo.entryFile(it) }
            ?.takeIf { it.isFile }
    }
    private fun resolveMattingFile(): File? {
        val builtIn = File(mattingRepo.modelDir, "birefnet_lite_fp16.onnx")
        if (builtIn.isFile && builtIn.length() > 1_000_000L) return builtIn
        return hubRepo.models.value.firstOrNull { it.type == HubModelType.ImageMatting }
            ?.let { hubRepo.entryFile(it) }
            ?.takeIf { it.isFile }
    }
    fun downloadUpscaler() {
        ModelDownloadManager.enqueue(context = getApplication(), id = DL_ID_ESRGAN, title = "Real-ESRGAN 4×", onSuccess = { refreshModels() }) { onProgress ->
            upscalerRepo.download { file, done, total -> onProgress(file, done, total) }
        }
    }
    fun cancelUpscalerDownload() { ModelDownloadManager.cancelQueued(DL_ID_ESRGAN) }
    fun deleteUpscaler() {
        ModelDownloadManager.cancelQueued(DL_ID_ESRGAN)
        viewModelScope.launch(Dispatchers.IO) { upscalerRepo.delete(); refreshModels() }
    }
    fun downloadMatting() {
        ModelDownloadManager.enqueue(context = getApplication(), id = DL_ID_BIREFNET, title = "BiRefNet-lite", onSuccess = { refreshModels() }) { onProgress ->
            mattingRepo.download { file, done, total -> onProgress(file, done, total) }
        }
    }
    fun cancelMattingDownload() { ModelDownloadManager.cancelQueued(DL_ID_BIREFNET) }
    fun deleteMatting() {
        ModelDownloadManager.cancelQueued(DL_ID_BIREFNET)
        viewModelScope.launch(Dispatchers.IO) { mattingRepo.delete(); refreshModels() }
    }
    fun upscaleImageUri(uri: Uri, onResult: ((ImageEnhanceResult) -> Unit)? = null) {
        if (maybeRunRemoteEnhance(isCutout = false, uri = uri, file = null, onResult = onResult)) return
        runEnhance(
            title = "Real-ESRGAN 4× 超分",
            modelMissingMsg = "请先在「模型」页下载 Real-ESRGAN 4× 超分模型（64 MB）",
            modelProvider = ::resolveUpscalerFile,
            runner = { modelFile, onStage ->
                val staged = engine.stageInputPng(uri, maxInputSide = 768)
                try {
                    engine.upscaleEsrgan(staged, modelFile, onUpdate = onStage)
                } finally {
                    staged.delete()
                }
            },
            onResult = onResult
        )
    }
    fun upscaleImageFile(file: File, onResult: ((ImageEnhanceResult) -> Unit)? = null) {
        if (maybeRunRemoteEnhance(isCutout = false, uri = null, file = file, onResult = onResult)) return
        runEnhance(
            title = "Real-ESRGAN 4× 超分",
            modelMissingMsg = "请先在「模型」页下载 Real-ESRGAN 4× 超分模型（64 MB）",
            modelProvider = ::resolveUpscalerFile,
            runner = { modelFile, onStage ->
                val staged = engine.stageInputFilePng(file, maxInputSide = 768)
                try {
                    engine.upscaleEsrgan(staged, modelFile, onUpdate = onStage)
                } finally {
                    staged.delete()
                }
            },
            onResult = onResult
        )
    }
    fun removeBackgroundUri(uri: Uri, onResult: ((ImageEnhanceResult) -> Unit)? = null) {
        if (maybeRunRemoteEnhance(isCutout = true, uri = uri, file = null, onResult = onResult)) return
        runEnhance(
            title = "BiRefNet 智能抠图",
            modelMissingMsg = "请先在「模型」页下载 BiRefNet-lite 抠图模型（109 MB）",
            modelProvider = ::resolveMattingFile,
            runner = { modelFile, onStage ->
                val staged = engine.stageInputPng(uri, maxInputSide = 2048)
                try {
                    engine.removeBackground(staged, modelFile, onUpdate = onStage)
                } finally {
                    staged.delete()
                }
            },
            onResult = onResult
        )
    }
    fun removeBackgroundFile(file: File, onResult: ((ImageEnhanceResult) -> Unit)? = null) {
        if (maybeRunRemoteEnhance(isCutout = true, uri = null, file = file, onResult = onResult)) return
        runEnhance(title = "BiRefNet 智能抠图", modelMissingMsg = "请先在「模型」页下载 BiRefNet-lite 抠图模型（109 MB）", modelProvider = ::resolveMattingFile,
            runner = { modelFile, onStage -> engine.removeBackground(file, modelFile, onUpdate = onStage) }, onResult = onResult)
    }
    private fun maybeRunRemoteEnhance(isCutout: Boolean, uri: Uri?, file: File?, onResult: ((ImageEnhanceResult) -> Unit)?): Boolean {
        val modality = if (isCutout) "matting" else "upscaler"; val ct = ComputeTargetManager.state.value
        if (!ct.remoteHasModality(modality)) return false
        val client = ComputeTargetManager.activeClient(getApplication()) ?: return false; val peerName = ct.activeRemotePeer?.deviceName ?: "远端设备"
        val title = if (isCutout) "远端智能抠图 ($peerName)" else "远端 4× 超分 ($peerName)"
        activeJob?.cancel()
        _state.update { it.copy(processing = true, progress = 0.1f, stage = "正在发送至 $peerName…", error = null) }
        activeJob = viewModelScope.launch {
            val app = getApplication<Application>(); InferenceKeepAliveManager.begin(app, title, "准备中…", onCancel = ::cancelActive); val started = System.currentTimeMillis(); var staged: File? = null
            try {
                val inputFile = if (file != null) { file } else { engine.stageInputPng(requireNotNull(uri), maxInputSide = if (isCutout) 1024 else 768).also { staged = it } }
                val artifact = if (isCutout) {
                    client.cutoutImage(inputFile) { st -> _state.update { it.copy(progress = 0.55f, stage = st) } }
                } else { client.upscaleImage(inputFile) { st -> _state.update { it.copy(progress = 0.55f, stage = st) } } }
                val outputsDir = File(app.getExternalFilesDir(null) ?: app.filesDir, "outputs").apply { mkdirs() }; val prefix = if (isCutout) "cutout" else "upscale4x"
                val dest = File(outputsDir, "${prefix}_${System.currentTimeMillis()}.png"); artifact.file.copyTo(dest, overwrite = true)
                val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }; BitmapFactory.decodeFile(dest.absolutePath, opts)
                val elapsed = ((System.currentTimeMillis() - started) / 1000f).coerceAtLeast(0.1f)
                val res = ImageEnhanceResult(outputFile = dest, width = opts.outWidth.coerceAtLeast(0), height = opts.outHeight.coerceAtLeast(0), elapsedSec = elapsed,
                    summary = "${if (isCutout) "远端抠图完成" else "远端 4× 超分完成"} · $peerName")
                _state.update { it.copy(processing = false, progress = 1f, stage = res.summary, lastResult = res, error = null) }
                onResult?.invoke(res)
            } catch (_: CancellationException) {
                _state.update { it.copy(processing = false, stage = "") }
            } catch (t: Throwable) {
                val errMsg = t.message ?: "$title 失败"
                _state.update { it.copy(processing = false, error = errMsg) }
                viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), errMsg, "enhance") } }
            } finally {
                staged?.delete()
                InferenceKeepAliveManager.end()
            }
        }
        return true
    }
    fun renderInpaintMask(width: Int, height: Int, strokes: List<MaskStroke>, invert: Boolean): File {
        val dir = File(getApplication<Application>().cacheDir, "omni_inpaint_masks").apply { mkdirs() }
        return ImageEnhanceEngine.renderInpaintMaskPng(width = width, height = height, strokes = strokes, invert = invert, destFile = File(dir, "mask_${System.currentTimeMillis()}.png"))
    }
    private fun runEnhance(title: String, modelMissingMsg: String, modelProvider: () -> File?, runner: suspend (File, (com.tiggy.bako.engine.EngineUpdate) -> Unit) -> ImageEnhanceResult,
        onResult: ((ImageEnhanceResult) -> Unit)?) {
        val modelFile = modelProvider()
        if (modelFile == null) {
            _state.update { it.copy(error = modelMissingMsg) }
            return
        }
        activeJob?.cancel()
        _state.update { it.copy(processing = true, progress = 0.05f, stage = "等待推理队列…", error = null) }
        activeJob = viewModelScope.launch {
            val app = getApplication<Application>(); InferenceKeepAliveManager.begin(app, title, "准备中…", onCancel = ::cancelActive)
            try {
                val res = coordinator.withInference("enhance:$title") {
                    runner(modelFile) { upd -> _state.update { s -> s.copy(progress = upd.progress ?: s.progress, stage = upd.stage ?: s.stage) }; InferenceKeepAliveManager.update(upd.stage ?: title, upd.progress) }
                }
                if (res == null) {
                    _state.update { it.copy(processing = false, error = "当前有其他本地推理任务正在执行，请稍后再试") }
                    return@launch
                }
                _state.update { it.copy(processing = false, progress = 1f, stage = res.summary, lastResult = res, error = null) }
                onResult?.invoke(res)
            } catch (_: CancellationException) {
                _state.update { it.copy(processing = false, stage = "") }
            } catch (t: Throwable) {
                val errMsg = t.message ?: "$title 失败"
                _state.update { it.copy(processing = false, error = errMsg) }
                viewModelScope.launch(Dispatchers.IO) { runCatching { com.tiggy.bako.diagnostics.DiagnosticsExporter.reportRuntimeErrorIfConsented(getApplication(), errMsg, "enhance") } }
            } finally {
                InferenceKeepAliveManager.end()
            }
        }
    }
    fun cancelActive() {
        engine.cancelActive(); ComputeTargetManager.activeClient(getApplication())?.cancelCurrent()
        activeJob?.cancel()
        _state.update { it.copy(processing = false, stage = "") }
    }
    companion object {
        const val DL_ID_ESRGAN = "builtin:realesrgan_x4"
        const val DL_ID_BIREFNET = "builtin:birefnet_lite"
    }
}
