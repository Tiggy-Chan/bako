package com.tiggy.bako.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import com.tiggy.bako.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

class MusicEngine(private val context: Context, private val hubModels: InstalledHubModelsRepository = InstalledHubModelsRepository.get(context)) : AutoCloseable {
    private var mediaPlayer: MediaPlayer? = null
    private var preparing = false
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var activeWorker: InferenceWorkerClient? = null
    @Volatile private var cancelRequested = false
    private val progressUpdater = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            if (player.isPlaying) { _currentPositionMs.value = player.currentPosition; _durationMs.value = player.duration; handler.postDelayed(this, 250) }
        }
    }
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _currentPositionMs = MutableStateFlow(0)
    val currentPositionMs: StateFlow<Int> = _currentPositionMs.asStateFlow()
    private val _durationMs = MutableStateFlow(0)
    val durationMs: StateFlow<Int> = _durationMs.asStateFlow()
    private val _activeTrack = MutableStateFlow<MusicTrack?>(null)
    val activeTrack: StateFlow<MusicTrack?> = _activeTrack.asStateFlow()
    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()
    private val musicDir = File(context.filesDir, "omni_music").apply { mkdirs() }
    private val storageConfig = com.tiggy.bako.data.ModelStorageConfig.get(context)
    private val modelDir: File get() = storageConfig.resolveModalityDirForRead("yue2")
    /** Missing or incomplete audio model files; empty when local generation can run. */
    fun missingComponents(modelId: String = ""): List<String> = buildList {
        if (!NativeEngineBridge.isYue2EngineAvailable(context)) add(NativeEngineBridge.YUE2_LIBRARY_FILE)
        if (modelId.isNotBlank()) {
            val hubModel = hubModels.find(modelId)?.takeIf { it.type == HubModelType.MusicAudio }
            if (hubModel == null) {
                add("所选音乐模型未安装")
            } else if (!hubModels.isPresent(hubModel)) {
                add(hubModel.entryFile.substringAfterLast('/'))
            }
            return@buildList
        }
        REQUIRED_FILES.forEach { (name, size) ->
            val file = File(modelDir, name)
            if (!file.isFile || file.length() != size) add(name)
        }
    }
    fun playTrack(track: MusicTrack, onCompletion: (() -> Unit)? = null) {
        val file = File(track.audioPath)
        if (!file.isFile) {
            _playbackError.value = "音频文件不存在"
            return
        }
        releasePlayer(); _activeTrack.value = track; _currentPositionMs.value = 0; _durationMs.value = (track.durationSec * 1000).toInt()
        try {
            val player = MediaPlayer(); mediaPlayer = player; player.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).setUsage(AudioAttributes.USAGE_MEDIA).build())
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { prepared ->
                if (mediaPlayer !== prepared) return@setOnPreparedListener
                preparing = false; prepared.start(); _isPlaying.value = true; _durationMs.value = prepared.duration; handler.post(progressUpdater)
                onCompletion?.let { completion -> prepared.setOnCompletionListener { _isPlaying.value = false; _currentPositionMs.value = 0; handler.removeCallbacks(progressUpdater); completion() } }
            }
            player.setOnCompletionListener { _isPlaying.value = false; _currentPositionMs.value = 0; handler.removeCallbacks(progressUpdater) }
            player.setOnErrorListener { failed, _, _ ->
                if (mediaPlayer === failed) playbackFailed("无法播放此音频")
                true
            }
            preparing = true; player.prepareAsync()
        } catch (error: Exception) {
            playbackFailed(error.message ?: "无法初始化播放器")
        }
    }
    fun togglePlayPause(track: MusicTrack) {
        val player = mediaPlayer
        if (player == null || _activeTrack.value?.id != track.id) {
            playTrack(track)
            return
        }
        if (preparing) return
        try {
            if (player.isPlaying) {
                pausePlayback()
            } else {
                if (_durationMs.value > 0 && _currentPositionMs.value >= _durationMs.value) player.seekTo(0)
                player.start(); _isPlaying.value = true; handler.post(progressUpdater)
            }
        } catch (error: Exception) {
            playbackFailed(error.message ?: "播放器状态异常")
        }
    }
    fun pausePlayback() {
        val player = mediaPlayer ?: return
        try {
            if (player.isPlaying) player.pause()
        } catch (error: Exception) {
            playbackFailed(error.message ?: "无法暂停播放")
            return
        }
        _isPlaying.value = false; handler.removeCallbacks(progressUpdater)
    }
    fun seekTo(positionMs: Int) {
        val player = mediaPlayer ?: return
        if (preparing) return
        try {
            player.seekTo(positionMs.coerceAtLeast(0)); _currentPositionMs.value = positionMs.coerceAtLeast(0)
        } catch (error: Exception) {
            playbackFailed(error.message ?: "无法调整播放位置")
        }
    }
    fun stopPlayback() { releasePlayer(); _currentPositionMs.value = 0 }
    fun clearPlaybackError() { _playbackError.value = null }
    private fun playbackFailed(message: String) { _playbackError.value = message; releasePlayer() }
    private fun releasePlayer() {
        preparing = false; handler.removeCallbacks(progressUpdater)
        mediaPlayer?.release()
        mediaPlayer = null; _isPlaying.value = false
    }
    fun cancelGeneration() {
        cancelRequested = true
        activeWorker?.cancel()
    }
    suspend fun executeGeneration(job: MusicJob, onUpdate: (EngineUpdate) -> Unit): MusicTrack = withContext(Dispatchers.IO) {
        cancelRequested = false; currentCoroutineContext().ensureActive(); job.settings.validate(); val settings = job.settings; val missing = missingComponents(settings.modelId)
        if (missing.isNotEmpty()) throw IOException("本机音乐模型缺少：${missing.joinToString("、")}")
        val resolved = resolveMusicTarget(settings.modelId); val trackId = "${resolved.family.wire}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
        val outputFile = File(musicDir, "$trackId.wav"); val partialFile = File(musicDir, "$trackId.part.wav"); val workDir = File(context.cacheDir, "music-$trackId"); val worker = InferenceWorkerClient(context)
        try {
            if (!workDir.mkdirs()) throw IOException("无法创建音乐临时目录")
            val effectiveUseVulkan = settings.useVulkan && !SdAccelFallbackGuard.hasFailed(SdAccelFallbackGuard.BACKEND_MUSIC_VULKAN)
            val baseOptions = AudioCppMusicOptions(family = resolved.family, modelPath = resolved.modelPath, output = partialFile, outputDir = workDir,
                style = settings.style, bpm = settings.bpm, lyrics = settings.lyrics, cot = settings.cotMode, seed = settings.seed, durationSec = settings.targetDurationSec,
                odeSteps = settings.odeSteps, guidanceScale = settings.guidanceScale.takeIf { it != DEFAULT_GUIDANCE }, threads = settings.threads, useVulkan = effectiveUseVulkan,
                yueModelFile = resolved.yueModelFile, yueVaeFile = resolved.yueVaeFile, aceStepDitVariant = resolved.aceStepDitVariant)
            val accelLabel = if (effectiveUseVulkan) "Vulkan GPU" else "CPU"
            onUpdate(EngineUpdate(0f, "正在加载 ${resolved.label}", "${resolved.label} · $accelLabel · seed=${settings.seed} · ${settings.targetDurationSec} 秒 · ${settings.odeSteps} 步")); activeWorker = worker
            if (cancelRequested) throw CancellationException("已取消音乐生成")
            val musicTeleToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginStageWorkload(
                modality = "music",
                backendLabel = accelLabel,
                phase = com.tiggy.bako.telemetry.InferencePhase.Audio,
                stageLabel = "准备"
            )
            suspend fun runOnce(cmdOptions: AudioCppMusicOptions): Pair<Int, String> {
                val parser = Yue2ProgressParser(); val tailLock = Any(); var tail = ""
                val code = worker.run(jobId = trackId, engine = InferenceWorkerProtocol.ENGINE_YUE2, args = buildAudioCppMusicCommand(cmdOptions), workDir = workDir.absolutePath) { chunk ->
                    synchronized(tailLock) { tail = (tail + chunk).takeLast(4_000); parser.feed(chunk).forEach { dispatchYue2Event(it, settings.cotMode, musicTeleToken, onUpdate) } }
                }
                synchronized(tailLock) { parser.finish().forEach { dispatchYue2Event(it, settings.cotMode, musicTeleToken, onUpdate) } }
                return code to tail
            }
            var workerCrashed = false
            var crashError: InferenceWorkerClient.WorkerCrashedException? = null
            var exitCode = 1
            var outputTail = ""
            try {
                try {
                    val res = runOnce(baseOptions)
                    exitCode = res.first; outputTail = res.second
                } catch (crashed: InferenceWorkerClient.WorkerCrashedException) {
                    workerCrashed = true; crashError = crashed
                }
                currentCoroutineContext().ensureActive()
                if (cancelRequested) throw CancellationException("已取消音乐生成")
                val shouldFallbackCpu = SdAccelFallbackGuard.shouldFallbackToCpu(
                    usedAccelerator = effectiveUseVulkan,
                    isCancelled = cancelRequested,
                    workerCrashed = workerCrashed,
                    exitCode = exitCode,
                    outputValid = partialFile.length() >= 1024L,
                    outputTail = outputTail
                )
                if (shouldFallbackCpu) {
                    if (SdAccelFallbackGuard.isVulkanDeviceLostError(outputTail)) {
                        SdAccelFallbackGuard.recordFailure(SdAccelFallbackGuard.BACKEND_MUSIC_VULKAN)
                    }
                    partialFile.delete(); workDir.listFiles()?.forEach { it.deleteRecursively() }
                    onUpdate(EngineUpdate(0.02f, "Vulkan GPU 异常，自动回退 CPU 稳定模式重试…", "切换 CPU 后端重试"))
                    com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "回退 CPU", backendLabel = "CPU", turnToken = musicTeleToken)
                    val retry = runOnce(baseOptions.copy(useVulkan = false))
                    exitCode = retry.first; outputTail = retry.second; workerCrashed = false; crashError = null
                    currentCoroutineContext().ensureActive()
                    if (cancelRequested) throw CancellationException("已取消音乐生成")
                } else if (workerCrashed && crashError != null) {
                    throw crashError
                }
            } finally {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.endStageWorkload(musicTeleToken)
            }
            if (exitCode != 0 || partialFile.length() < 1024L) {
                val detail = outputTail.lines().filterNot { it.startsWith("[TRACE") || it.startsWith("[TIMING") }
                    .joinToString("\n").trim().takeLast(600)
                throw IOException("本机音乐生成失败（退出码 $exitCode）${if (detail.isEmpty()) "" else "\n$detail"}")
            }
            if (outputFile.exists() || !partialFile.renameTo(outputFile)) throw IOException("无法保存生成的音频")
            val info = readAudioInfo(outputFile); require(info.valid) { "生成结果不是可识别的音频" }; val score = File(workDir, "score.abc").takeIf { it.isFile }?.readText()?.takeIf { it.isNotBlank() }
            val track = MusicTrack(id = trackId, title = settings.title.ifBlank { "未命名曲目" }, style = settings.style, lyrics = settings.lyrics, cotMode = settings.cotMode,
                abcScore = score, audioPath = outputFile.absolutePath, durationSec = info.durationSec, sampleRate = info.sampleRate, bpm = settings.bpm, createdAt = System.currentTimeMillis())
            saveMetadata(track); onUpdate(EngineUpdate(1f, "音频已保存", "${outputFile.name} · ${String.format(Locale.US, "%.1f", info.durationSec)} 秒"))
            track
        } catch (error: Throwable) {
            if (cancelRequested) throw CancellationException("已取消音乐生成") else throw error
        } finally {
            activeWorker = null; partialFile.delete(); workDir.deleteRecursively()
        }
    }
    private data class ResolvedMusicTarget(val family: AudioCppFamily, val modelPath: File, val label: String, val yueModelFile: String = YUE2_MODEL_FILE,
        val yueVaeFile: String = YUE2_VAE_FILE, val aceStepDitVariant: String? = null)
    private fun resolveMusicTarget(modelId: String): ResolvedMusicTarget {
        if (modelId.isBlank()) { return ResolvedMusicTarget(family = AudioCppFamily.Yue2, modelPath = modelDir, label = "YuE2-3B Q4_0") }
        val hubModel = hubModels.find(modelId)?.takeIf { it.type == HubModelType.MusicAudio }
            ?: throw IOException("所选音乐模型不存在，请重新下载")
        val family = AudioCppFamily.fromWire(hubModel.metadata["family"]); val path = if (family == AudioCppFamily.Yue2) { hubModels.modelDir(hubModel.id) } else { hubModels.entryFile(hubModel) }
        return ResolvedMusicTarget(family = family, modelPath = path, label = hubModel.name, yueModelFile = hubModel.metadata["modelGguf"] ?: hubModel.entryFile,
            yueVaeFile = hubModel.metadata["vaeGguf"] ?: YUE2_VAE_FILE, aceStepDitVariant = hubModel.metadata["ditVariant"])
    }
    private fun dispatchYue2Event(event: Yue2Event, cot: CoTMode, teleToken: Long, onUpdate: (EngineUpdate) -> Unit) {
        val seconds = event.seconds?.let { " · ${String.format(Locale.US, "%.1f", it)} 秒" }.orEmpty()
        when (event.stage) {
            Yue2Stage.Loading -> com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "加载", turnToken = teleToken)
            Yue2Stage.Planning -> {
                val label = if (cot == CoTMode.Off) "语义" else "规划"
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = label, turnToken = teleToken)
                onUpdate(EngineUpdate(0.05f, if (cot == CoTMode.Off) "正在生成语义" else "正在规划乐谱", "模型已加载$seconds"))
            }
            Yue2Stage.Semantic -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "语义", turnToken = teleToken)
                onUpdate(EngineUpdate(0.1f, "正在生成语义"))
            }
            Yue2Stage.Acoustic -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "声学", turnToken = teleToken)
                onUpdate(EngineUpdate(0.45f, "正在合成声学", "语义 ${event.tokens ?: 0} 帧 · 约 ${(event.tokens ?: 0) / YUE2_FRAMES_PER_SECOND} 秒"))
            }
            Yue2Stage.Decoding -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "解码", turnToken = teleToken)
                onUpdate(EngineUpdate(0.85f, "正在解码音频", "声学合成完成$seconds"))
            }
            Yue2Stage.Done -> {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "保存", turnToken = teleToken)
                onUpdate(EngineUpdate(0.97f, "正在保存音频", "解码完成$seconds"))
            }
        }
    }
    private fun readAudioInfo(file: File): AudioInfo = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath); val mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"; require(mimeType.startsWith("audio/") || hasAudio) { "不是音频" }
            AudioInfo(
                valid = true,
                durationSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toFloatOrNull() ?: 0f) / 1000,
                sampleRate = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
                } else 0
            )
        } finally {
            retriever.release()
        }
    }.getOrDefault(AudioInfo())
    private fun saveMetadata(track: MusicTrack) {
        val audio = File(track.audioPath); val target = metadataFile(audio); val partial = File(audio.parentFile, "${audio.nameWithoutExtension}.json.part"); partial.writeText(track.toJson().toString())
        if (target.exists() && !target.delete()) throw IOException("无法更新音频元数据")
        if (!partial.renameTo(target)) throw IOException("无法保存音频元数据")
    }
    private fun metadataFile(audio: File) = File(audio.parentFile, "${audio.nameWithoutExtension}.json")
    /** Imports an audio artifact produced by a remote Bako peer into local persistent music storage. */
    fun importRemoteTrack(sourceFile: File, title: String, style: String, lyrics: String, bpm: Int, cotMode: CoTMode = CoTMode.Off): MusicTrack {
        musicDir.mkdirs(); val id = "track_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val ext = sourceFile.extension.lowercase().takeIf { it in AUDIO_EXTENSIONS } ?: "wav"; val dest = File(musicDir, "$id.$ext"); sourceFile.copyTo(dest, overwrite = true); val info = readAudioInfo(dest)
        val track = MusicTrack(id = id, title = title.ifBlank { "未命名曲目" }, style = style, lyrics = lyrics, cotMode = cotMode, audioPath = dest.absolutePath,
            durationSec = info.durationSec, sampleRate = info.sampleRate, bpm = bpm)
        runCatching { saveMetadata(track) }; return track
    }
    private data class AudioInfo(val valid: Boolean = false, val durationSec: Float = 0f, val sampleRate: Int = 0)
    /** Restores generated tracks saved in the app's music directory. */
    fun preloadInitialTracks(): List<MusicTrack> {
        val generated = musicDir.listFiles { file ->
            file.isFile && file.extension.lowercase() in AUDIO_EXTENSIONS
        }.orEmpty().mapNotNull { file ->
            val restored = runCatching { MusicTrack.fromJson(JSONObject(metadataFile(file).readText())) }.getOrNull(); val info = readAudioInfo(file)
            if (!info.valid) return@mapNotNull null
            restored?.copy(audioPath = file.absolutePath, durationSec = info.durationSec.takeIf { it > 0 } ?: restored.durationSec,
                sampleRate = info.sampleRate.takeIf { it > 0 } ?: restored.sampleRate) ?: MusicTrack(id = file.nameWithoutExtension, title = file.nameWithoutExtension, style = "",
                lyrics = "", cotMode = CoTMode.Off, audioPath = file.absolutePath, durationSec = info.durationSec, sampleRate = info.sampleRate, createdAt = file.lastModified())
        }
        return generated.sortedByDescending { it.createdAt }
    }
    override fun close() { releasePlayer(); handler.removeCallbacksAndMessages(null); cancelGeneration(); _activeTrack.value = null }
    companion object {
        private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "flac", "ogg", "m4a")
        private const val DEFAULT_GUIDANCE = 1.0f
        // Exact sizes of the audio-cpp/Yue2-3B-GGUF files pushed by scripts/push_music_models.sh.
        private val REQUIRED_FILES = mapOf(YUE2_MODEL_FILE to 2_665_641_504L, YUE2_VAE_FILE to 265_218_656L, "sidecars/yue2-generation-config.json" to 466L,
            "sidecars/yue2-model-config.json" to 959L, "sidecars/yue2-qwen.tiktoken" to 2_561_218L, "sidecars/yue2-vae-config.json" to 1_378L)
    }
}
