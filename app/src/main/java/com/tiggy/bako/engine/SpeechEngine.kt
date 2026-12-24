package com.tiggy.bako.engine

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.OpenableColumns
import com.tiggy.bako.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Local on-device Text-to-Speech engine backed by unified `libyue2_jni.so` (`audio.cpp`)
 * executing inside the isolated `:engine` process. Supports built-in Ming-3.0-tts-0.5B plus
 * community Hub TTS GGUFs (MOSS-TTS-Nano, Breeze TTS 2, VoxCPM2, Qwen3-TTS, Phonon 31M, PocketTTS).
 */
class SpeechEngine(private val context: Context, private val hubModels: InstalledHubModelsRepository = InstalledHubModelsRepository.get(context)) : AutoCloseable {
    private var mediaPlayer: MediaPlayer? = null
    @Volatile private var activeLivePlayer: StreamingPcmPlayer? = null
    private var preparing = false
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var activeWorker: InferenceWorkerClient? = null
    @Volatile private var cancelRequested = false
    init {
        LocalInferenceCoordinator.shared.registerEvictor("speech:warm-tts") {
            NativeEngineBridge.unloadTtsSession()
        }
    }
    private val progressUpdater = object : Runnable {
        override fun run() {
            val player = mediaPlayer ?: return
            if (player.isPlaying) { _currentPositionMs.value = player.currentPosition; _durationMs.value = player.duration; handler.postDelayed(this, 200) }
        }
    }
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _currentPositionMs = MutableStateFlow(0)
    val currentPositionMs: StateFlow<Int> = _currentPositionMs.asStateFlow()
    private val _durationMs = MutableStateFlow(0)
    val durationMs: StateFlow<Int> = _durationMs.asStateFlow()
    private val _activeClip = MutableStateFlow<SpeechClip?>(null)
    val activeClip: StateFlow<SpeechClip?> = _activeClip.asStateFlow()
    private val _playbackError = MutableStateFlow<String?>(null)
    val playbackError: StateFlow<String?> = _playbackError.asStateFlow()
    private val speechDir = File(context.filesDir, "omni_speech").apply { mkdirs() }
    private val refDir = File(context.filesDir, "omni_speech_refs").apply { mkdirs() }
    fun createRecordedRefFile(): File { refDir.mkdirs(); return File(refDir, "rec_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.wav") }
    private val storageConfig = ModelStorageConfig.get(context)
    private val builtInModelDir: File get() = storageConfig.resolveModalityDirForRead("ming3_tts")
    private val builtInLfm3Dir: File get() = storageConfig.resolveModalityDirForRead("lfm3_audio")
    fun missingComponents(modelId: String = ""): List<String> = buildList {
        if (!NativeEngineBridge.isYue2EngineAvailable(context)) { add(NativeEngineBridge.YUE2_LIBRARY_FILE) }
        if (modelId == AsrSettings.BUILTIN_LFM3_AUDIO_ID) {
            val main = File(builtInLfm3Dir, LFM3_BUILT_IN_MODEL_FILE)
            val mmproj = File(builtInLfm3Dir, LFM3_BUILT_IN_MMPROJ_FILE)
            if (!main.isFile || main.length() != LFM3_BUILT_IN_MODEL_BYTES) add(LFM3_BUILT_IN_MODEL_FILE)
            if (!mmproj.isFile || mmproj.length() != LFM3_BUILT_IN_MMPROJ_BYTES) add(LFM3_BUILT_IN_MMPROJ_FILE)
            return@buildList
        }
        if (modelId.isNotBlank()) {
            val hubModel = hubModels.find(modelId)?.takeIf { isSupportedHubTts(it) }
            if (hubModel == null) {
                add("所选语音模型未安装")
            } else {
                if (!hubModels.isPresent(hubModel)) {
                    add(hubModel.entryFile.substringAfterLast('/'))
                }
                if (hubModel.type == HubModelType.SpeechS2S && resolveHubSpeechFamily(hubModel) == SpeechFamily.Lfm3Audio) {
                    val mm = hubModels.mmprojFile(hubModel)
                    if (mm == null || !mm.isFile) add(LFM3_BUILT_IN_MMPROJ_FILE)
                }
            }
            return@buildList
        }
        val builtInFile = File(builtInModelDir, MING3_BUILT_IN_MODEL_FILE)
        if (!builtInFile.isFile || builtInFile.length() != MING3_BUILT_IN_MODEL_BYTES) { add(MING3_BUILT_IN_MODEL_FILE) }
    }
    fun resolveFamily(modelId: String = ""): SpeechFamily {
        if (modelId.isBlank()) return SpeechFamily.Ming3Tts
        if (modelId == AsrSettings.BUILTIN_LFM3_AUDIO_ID) return SpeechFamily.Lfm3Audio
        val hubModel = hubModels.find(modelId)?.takeIf { isSupportedHubTts(it) } ?: return SpeechFamily.Ming3Tts
        return resolveHubSpeechFamily(hubModel)
    }
    private fun isSupportedHubTts(model: InstalledHubModel): Boolean =
        model.type == HubModelType.SpeechTts ||
            (model.type == HubModelType.SpeechS2S && (
                model.metadata["family"].equals(SpeechFamily.Lfm3Audio.wire, ignoreCase = true) ||
                    SpeechFamily.detectFromName("${model.name} ${model.repo} ${model.entryFile}") == SpeechFamily.Lfm3Audio
                ))
    fun resolveQwenVariant(modelId: String = ""): String? {
        if (modelId.isBlank()) return null
        val hubModel = hubModels.find(modelId)?.takeIf { it.type == HubModelType.SpeechTts } ?: return null
        return hubModel.metadata["qwenVariant"] ?: run {
            val low = hubModel.entryFile.lowercase(Locale.ROOT)
            when {
                low.contains("customvoice") -> "customvoice"
                low.contains("voicedesign") -> "voicedesign"
                else -> "base"
            }
        }
    }
    fun playClip(clip: SpeechClip, onCompletion: (() -> Unit)? = null) {
        val file = File(clip.audioPath)
        if (!file.isFile) {
            _playbackError.value = "语音文件不存在"
            return
        }
        releasePlayer(); _activeClip.value = clip; _currentPositionMs.value = 0; _durationMs.value = (clip.durationSec * 1000f).toInt()
        try {
            val player = MediaPlayer(); mediaPlayer = player; player.setAudioAttributes(AudioAttributes.Builder().setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).setUsage(AudioAttributes.USAGE_MEDIA).build())
            player.setDataSource(file.absolutePath)
            player.setOnPreparedListener { prepared ->
                if (mediaPlayer !== prepared) return@setOnPreparedListener
                try {
                    preparing = false; prepared.start(); _isPlaying.value = true; _durationMs.value = prepared.duration; handler.post(progressUpdater)
                    onCompletion?.let { completion -> prepared.setOnCompletionListener { _isPlaying.value = false; _currentPositionMs.value = 0; handler.removeCallbacks(progressUpdater); completion() } }
                } catch (error: RuntimeException) {
                    playbackFailed(error.message ?: "无法播放此语音")
                }
            }
            player.setOnCompletionListener { _isPlaying.value = false; _currentPositionMs.value = 0; handler.removeCallbacks(progressUpdater) }
            player.setOnErrorListener { failed, _, _ ->
                if (mediaPlayer === failed) playbackFailed("无法播放此语音")
                true
            }
            preparing = true; player.prepareAsync()
        } catch (error: Exception) {
            playbackFailed(error.message ?: "无法初始化语音播放器")
        }
    }
    fun togglePlayPause(clip: SpeechClip) {
        val player = mediaPlayer
        if (player == null || _activeClip.value?.id != clip.id) {
            playClip(clip)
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
        releaseLiveTrack()
    }
    private fun releaseLiveTrack() {
        val player = activeLivePlayer
        activeLivePlayer = null
        player?.stop()
    }
    private class PcmChunk(val samples: ShortArray, val sampleRate: Int, val isEnd: Boolean = false)
    private inner class StreamingPcmPlayer(
        private val onPlaybackStarted: (firstAudioLatencyMs: Long) -> Unit
    ) {
        private val queue = LinkedBlockingQueue<PcmChunk>()
        private val stopFlag = AtomicBoolean(false)
        private val playbackOutcome = StreamingPlaybackOutcome()
        private val queueLock = Any()
        private var acceptingChunks = true
        private val startedWallMs = SystemClock.elapsedRealtime()
        private val trackLock = Any()
        private var track: AudioTrack? = null
        @Volatile private var thread: Thread? = null
        val didStartPlayback: Boolean get() = playbackOutcome.didAcceptAudio
        val wasStopped: Boolean get() = playbackOutcome.wasStopped
        val shouldFallbackToSavedFile: Boolean get() = playbackOutcome.shouldFallbackToSavedFile
        val failedAfterAcceptingAudio: Boolean get() = playbackOutcome.failedAfterAcceptingAudio

        fun start() {
            val t = Thread({ runLoop() }, "bako-tts-player").apply { isDaemon = true }
            thread = t
            try {
                t.start()
            } catch (_: RuntimeException) {
                playbackOutcome.recordFailure()
                closeQueue()
            }
        }

        fun enqueue(samples: ShortArray, sampleRate: Int) {
            if (samples.isEmpty()) return
            synchronized(queueLock) {
                if (!acceptingChunks || stopFlag.get()) return
                queue.offer(PcmChunk(samples.copyOf(), sampleRate.coerceIn(8000, 96000)))
            }
        }

        fun finish() {
            synchronized(queueLock) {
                if (!acceptingChunks) return
                acceptingChunks = false
                queue.offer(PcmChunk(ShortArray(0), 24000, isEnd = true))
            }
        }

        private fun closeQueue() {
            synchronized(queueLock) {
                acceptingChunks = false
                queue.clear()
            }
        }

        private inline fun ignoreTrackRuntimeFailure(block: () -> Unit) {
            try { block() } catch (_: RuntimeException) { /* A released/failed track may reject cleanup. */ }
        }

        suspend fun awaitFinish() {
            val t = thread ?: return
            try {
                runInterruptible { t.join() }
            } catch (e: CancellationException) {
                stop()
                throw e
            }
        }

        fun stop(markPlaybackStopped: Boolean = true) {
            if (markPlaybackStopped) playbackOutcome.recordStop()
            stopFlag.set(true)
            closeQueue()
            // Wake the poll loop even if a stop races with its next receive.
            queue.offer(PcmChunk(ShortArray(0), 24000, isEnd = true))
            synchronized(trackLock) {
                track?.let { cur ->
                    ignoreTrackRuntimeFailure { cur.pause() }
                    ignoreTrackRuntimeFailure { cur.flush() }
                    ignoreTrackRuntimeFailure { cur.stop() }
                }
            }
            thread?.interrupt()
        }

        fun stopAndJoinSync(timeoutMs: Long = 2_000L): Boolean {
            // Internal accelerator retry is not a user request to suppress autoplay.
            stop(markPlaybackStopped = false)
            val t = thread ?: return true
            if (Thread.currentThread() !== t) {
                try { t.join(timeoutMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
            return !t.isAlive
        }

        private fun createTrack(sampleRate: Int): AudioTrack {
            val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(8192)
            // Keep at least ~2 seconds of PCM16 headroom in the hardware buffer to absorb minor jitter.
            val targetBuf = maxOf(minBuf * 4, sampleRate * 2 * 2)
            return AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(sampleRate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }

        private fun writeChunk(audioTrack: AudioTrack, chunk: PcmChunk): Boolean {
            val samples = chunk.samples
            var off = 0
            while (off < samples.size && !stopFlag.get()) {
                val n = minOf(2048, samples.size - off)
                val written = audioTrack.write(samples, off, n, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) {
                    if (stopFlag.get()) return false
                    throw IllegalStateException("AudioTrack write failed ($written)")
                }
                off += written
                if (playbackOutcome.recordWrite(written) && !stopFlag.get()) {
                    onPlaybackStarted((SystemClock.elapsedRealtime() - startedWallMs).coerceAtLeast(1L))
                }
            }
            return !stopFlag.get()
        }

        private fun runLoop() {
            val policy = StreamingPrebufferPolicy()
            val pending = ArrayDeque<PcmChunk>()
            var bufferedAudioMs = 0L
            var firstChunkAudioMs = 0L
            var chunkCount = 0
            var firstChunkWallMs = 0L
            var finished = false
            var audioTrack: AudioTrack? = null
            var activeRate = 0
            try {
                while (!stopFlag.get()) {
                    val item = queue.poll(120, TimeUnit.MILLISECONDS)
                    if (item != null) {
                        if (item.isEnd) {
                            finished = true
                        } else {
                            val chunkMs = (item.samples.size.toLong() * 1000L) / item.sampleRate.toLong()
                            if (chunkCount == 0) {
                                firstChunkWallMs = SystemClock.elapsedRealtime()
                                firstChunkAudioMs = chunkMs
                            }
                            chunkCount++
                            bufferedAudioMs += chunkMs
                            pending.addLast(item)
                        }
                    }
                    if (audioTrack == null) {
                        val decodeElapsedMs = if (firstChunkWallMs > 0L) (SystemClock.elapsedRealtime() - firstChunkWallMs).coerceAtLeast(0L) else 0L
                        val steadyAudioMs = (bufferedAudioMs - firstChunkAudioMs).coerceAtLeast(0L)
                        if (policy.shouldStartPlayback(chunkCount, bufferedAudioMs, steadyAudioMs, decodeElapsedMs, finished)) {
                            val first = pending.firstOrNull() ?: break
                            activeRate = first.sampleRate
                            val created = createTrack(activeRate)
                            var playStarted = false
                            synchronized(trackLock) {
                                if (!stopFlag.get()) {
                                    track = created
                                    audioTrack = created
                                    created.play()
                                    playStarted = true
                                }
                            }
                            if (!playStarted) {
                                ignoreTrackRuntimeFailure { created.release() }
                                break
                            }
                        }
                    }
                    val t = audioTrack
                    if (t != null) {
                        while (pending.isNotEmpty() && !stopFlag.get()) {
                            if (!writeChunk(t, pending.removeFirst())) break
                        }
                        if (stopFlag.get()) break
                    }
                    if (finished && pending.isEmpty()) break
                }
                val t = audioTrack
                if (t != null && !stopFlag.get() && bufferedAudioMs > 0L) {
                    val waitMs = bufferedAudioMs.coerceAtLeast(100L) + 1_000L
                    val endDeadline = SystemClock.elapsedRealtime() + waitMs
                    while (!stopFlag.get() && SystemClock.elapsedRealtime() < endDeadline) {
                        val playedFrames = t.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                        val playedMs = if (activeRate > 0) (playedFrames * 1000L) / activeRate.toLong() else 0L
                        if (playedMs >= bufferedAudioMs - 80L) break
                        Thread.sleep(60L)
                    }
                }
            } catch (_: InterruptedException) {
                // Explicit cancellation interrupts the player without turning synthesis into an error.
            } catch (_: RuntimeException) {
                // Android's AudioTrack builder/play/write/head-position can throw on this thread.
                // Keep synthesis alive; a zero-write failure can use the WAV, partial audio must not replay.
                if (!stopFlag.get()) {
                    playbackOutcome.recordFailure()
                    if (activeLivePlayer === this) _isPlaying.value = false
                }
            } finally {
                closeQueue()
                val toClose = synchronized(trackLock) {
                    val cur = track
                    track = null
                    cur ?: audioTrack
                }
                if (toClose != null) {
                    ignoreTrackRuntimeFailure { toClose.pause() }
                    ignoreTrackRuntimeFailure { toClose.flush() }
                    ignoreTrackRuntimeFailure { toClose.stop() }
                    ignoreTrackRuntimeFailure { toClose.release() }
                }
            }
        }
    }
    fun cancelGeneration() {
        cancelRequested = true
        NativeEngineBridge.cancelTts()
        releaseLiveTrack()
        activeWorker?.cancel()
    }
    /**
     * Decodes any Android-supported audio file (WAV, MP3, M4A, AAC, OGG, FLAC) into a clean
     * PCM16 mono WAV (capped at 30 seconds) so all `audio.cpp` voice-cloning models accept it reliably.
     */
    suspend fun prepareReferenceAudio(uri: Uri): Pair<File, String> = withContext(Dispatchers.IO) {
        val displayName = queryDisplayName(uri) ?: "reference.wav"; val tempIn = File(refDir, "in_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}")
        val outWav = File(refDir, "ref_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}.wav")
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(tempIn).use { output ->
                    val buf = ByteArray(64 * 1024); var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n; check(total <= MAX_REF_INPUT_BYTES) { "参考音频文件过大（上限 32 MB）" }; output.write(buf, 0, n)
                    }
                }
            } ?: throw IOException("无法读取所选音频文件")
            decodeToMonoPcm16Wav(tempIn, outWav, maxDurationSec = MAX_REF_SECONDS); require(outWav.isFile && outWav.length() > 44L) { "无法解析所选音频，请更换标准 WAV/MP3/M4A 录音" }
            outWav to displayName
        } catch (err: Throwable) {
            outWav.delete()
            throw err
        } finally {
            tempIn.delete()
        }
    }
    suspend fun executeSynthesis(
        settings: SpeechSettings,
        streamPlay: Boolean = false,
        onLivePlaybackStarted: () -> Unit = {},
        onSkipSavedPlayback: () -> Unit = {},
        onPartialPlaybackFailure: () -> Unit = {},
        onUpdate: (EngineUpdate) -> Unit
    ): SpeechClip = withContext(Dispatchers.IO) {
        cancelRequested = false; currentCoroutineContext().ensureActive(); settings.validate(); val missing = missingComponents(settings.modelId)
        if (missing.isNotEmpty()) { throw IOException("本机语音模型缺少：${missing.joinToString("、")}") }
        val resolved = resolveTarget(settings.modelId); val requiredRam = (resolved.modelBytes * 1.45).toLong().coerceIn(1_200_000_000L, 8_000_000_000L)
        val memCheck = MemoryGuardrails.checkBeforeRun(context = context, requiredTotalRamBytes = requiredRam,
            requiredAvailRamBytes = (requiredRam * 0.42).toLong().coerceAtLeast(800_000_000L), taskLabel = resolved.label)
        if (memCheck.warning && !memCheck.message.isNullOrBlank()) { onUpdate(EngineUpdate(null, memCheck.message)) }
        val clipId = "${resolved.family.wire}_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"; val outputFile = File(speechDir, "$clipId.wav")
        val partialFile = File(speechDir, "$clipId.part.wav"); val workDir = File(context.cacheDir, "speech-$clipId"); val startedMs = System.currentTimeMillis()
        if (streamPlay) { releasePlayer() }
        try {
            if (!workDir.mkdirs()) throw IOException("无法创建语音临时目录")
            NativeProcessEnv.ensureWritableTempEnv(context)
            if (resolved.family == SpeechFamily.Lfm3Audio) {
                ensureLfm3SpecStaged(resolved.modelPath)
            }
            val effectiveWorkDir = if (resolved.family == SpeechFamily.Lfm3Audio) {
                resolved.modelPath.parentFile ?: workDir
            } else workDir
            val refFile = settings.referenceAudioPath.takeIf { it.isNotBlank() }?.let(::File)?.takeIf { it.isFile }
            val effectiveUseVulkan = resolved.family != SpeechFamily.Lfm3Audio &&
                settings.useVulkan && !SdAccelFallbackGuard.hasFailed(SdAccelFallbackGuard.BACKEND_TTS_VULKAN)
            val baseOptions = AudioCppTtsOptions(family = resolved.family, modelPath = resolved.modelPath, output = partialFile, text = settings.text,
                mode = settings.mode, language = settings.language, voiceId = settings.voiceId, instruct = settings.instruct, emotion = settings.emotion, dialect = settings.dialect,
                speed = settings.speed, pitch = settings.pitch, referenceAudio = refFile, referenceText = settings.referenceText, seed = settings.seed,
                guidanceScale = settings.guidanceScale, threads = settings.threads, useVulkan = effectiveUseVulkan, qwenVariant = resolved.qwenVariant)
            val baseCmd = buildAudioCppTtsCommand(baseOptions)
            // Lfm3TtsSession uses audio.cpp's PullEvents driver (set_stream_event_sink is a no-op and
            // finalize() returns empty), so run LFM3-Audio via offline->run() inside the warm JNI bridge.
            val streamingArgs = when (resolved.family) {
                SpeechFamily.Ming3Tts -> listOf("--mode", "streaming", "--request-option", "stream_frames_per_event=16", "--request-option", "stream_chunk_policy=fixed")
                else -> emptyList()
            }
            val useStreamingMode = streamPlay && settings.text.trim().length > 28 && streamingArgs.isNotEmpty()
            val command = if (useStreamingMode) baseCmd + streamingArgs else baseCmd
            val accelLabel = if (effectiveUseVulkan) "Vulkan GPU" else "CPU 热会话"
            onUpdate(EngineUpdate(progress = 0.08f, stage = "正在准备 ${resolved.label}", log = "${resolved.label} · $accelLabel · ${settings.threads} 线程"))
            if (cancelRequested) throw CancellationException("已取消语音合成")

            val ttsTeleToken = com.tiggy.bako.telemetry.PerformanceTelemetryHub.beginStageWorkload(
                modality = "tts",
                backendLabel = accelLabel,
                phase = com.tiggy.bako.telemetry.InferencePhase.Audio,
                stageLabel = "准备"
            )
            var livePlayer: StreamingPcmPlayer? = null
            val firstChunkMs = AtomicLong(0L)
            val exitCode = try {
                val logLock = Any(); val errorLines = mutableListOf<String>()
                fun createAndStartPlayer(): StreamingPcmPlayer = StreamingPcmPlayer(
                    onPlaybackStarted = { latencyMs ->
                        firstChunkMs.compareAndSet(0L, latencyMs)
                        _isPlaying.value = true
                        onLivePlaybackStarted()
                        com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "播报", turnToken = ttsTeleToken)
                        onUpdate(EngineUpdate(0.7f, "正在实时播报", "首包延迟 ${String.format(Locale.US, "%.2f", latencyMs / 1000f)} 秒"))
                    }
                ).also {
                    activeLivePlayer = it
                    if (cancelRequested) {
                        it.stop()
                    } else {
                        it.start()
                    }
                }
                if (streamPlay) {
                    livePlayer = createAndStartPlayer()
                }
                val ttsCallback = object : TtsStreamCallback {
                    override fun onPcmChunk(pcm16: ShortArray, sampleRate: Int) {
                        if (pcm16.isEmpty() || !streamPlay || cancelRequested) return
                        // Non-blocking enqueue so C++ synthesis never stalls waiting on AudioTrack.write().
                        livePlayer?.enqueue(pcm16, sampleRate)
                    }
                    override fun onLog(message: String) {
                        when (message) {
                            "stage:loading" -> {
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "加载", turnToken = ttsTeleToken)
                                onUpdate(EngineUpdate(0.15f, "正在加载 ${resolved.label}"))
                            }
                            "stage:warm_hit" -> {
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "热命中", turnToken = ttsTeleToken)
                                onUpdate(EngineUpdate(0.25f, "模型已热驻留 · 正在合成"))
                            }
                            "stage:synthesizing" -> {
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "合成", turnToken = ttsTeleToken)
                                onUpdate(EngineUpdate(0.35f, "正在合成语音"))
                            }
                            "stage:done" -> {
                                com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(stageLabel = "完成", turnToken = ttsTeleToken)
                                onUpdate(EngineUpdate(0.95f, "语音已生成"))
                            }
                            else -> synchronized(logLock) { errorLines += message }
                        }
                    }
                }

                var code = NativeEngineBridge.runTtsStream(command.toTypedArray(), effectiveWorkDir.absolutePath, partialFile.absolutePath, ttsCallback)
                currentCoroutineContext().ensureActive()
                if (cancelRequested || code == 4) {
                    releaseLiveTrack()
                    throw CancellationException("已取消语音合成")
                }
                if (effectiveUseVulkan && !cancelRequested && (livePlayer?.didStartPlayback != true) && (code != 0 || partialFile.length() < 512L)) {
                    val firstDetail = synchronized(logLock) { errorLines.joinToString("\n").trim() }
                    if (SdAccelFallbackGuard.shouldFallbackToCpu(
                            usedAccelerator = true,
                            isCancelled = false,
                            workerCrashed = false,
                            exitCode = code,
                            outputValid = false,
                            outputTail = firstDetail
                        )
                    ) {
                        if (SdAccelFallbackGuard.isVulkanDeviceLostError(firstDetail)) {
                            SdAccelFallbackGuard.recordFailure(SdAccelFallbackGuard.BACKEND_TTS_VULKAN)
                        }
                        val previousPlayer = livePlayer
                        val playerStopped = previousPlayer?.stopAndJoinSync() ?: true
                        activeLivePlayer = null
                        // PCM writes race with synthesis finishing. Re-check after joining to avoid
                        // re-synthesizing/replaying a prefix already accepted by the audio device.
                        if (playerStopped && previousPlayer?.didStartPlayback != true) {
                            val playbackWasStopped = previousPlayer?.wasStopped == true
                            firstChunkMs.set(0L)
                            NativeEngineBridge.unloadTtsSession()
                            partialFile.delete()
                            synchronized(logLock) { errorLines.clear() }
                            currentCoroutineContext().ensureActive()
                            if (cancelRequested) throw CancellationException("已取消语音合成")
                            if (streamPlay && !playbackWasStopped) {
                                livePlayer = createAndStartPlayer()
                            }
                            if (cancelRequested) {
                                releaseLiveTrack()
                                throw CancellationException("已取消语音合成")
                            }
                            com.tiggy.bako.telemetry.PerformanceTelemetryHub.updateStageProgress(
                                stageLabel = "回退 CPU",
                                backendLabel = "CPU 热会话",
                                turnToken = ttsTeleToken
                            )
                            onUpdate(EngineUpdate(0.15f, "Vulkan GPU 异常，自动回退 CPU 稳定模式重试…", "切换 CPU 后端重试"))
                            val cpuBaseCmd = buildAudioCppTtsCommand(baseOptions.copy(useVulkan = false))
                            val cpuCmd = if (useStreamingMode) cpuBaseCmd + streamingArgs else cpuBaseCmd
                            currentCoroutineContext().ensureActive()
                            if (cancelRequested) throw CancellationException("已取消语音合成")
                            code = NativeEngineBridge.runTtsStream(cpuCmd.toTypedArray(), effectiveWorkDir.absolutePath, partialFile.absolutePath, ttsCallback)
                            if (code != 0 && synchronized(logLock) { errorLines.isEmpty() } && firstDetail.isNotBlank()) {
                                synchronized(logLock) { errorLines += firstDetail }
                            }
                            currentCoroutineContext().ensureActive()
                            if (cancelRequested || code == 4) {
                                releaseLiveTrack()
                                throw CancellationException("已取消语音合成")
                            }
                        }
                    }
                }
                Triple(code, errorLines to logLock, livePlayer)
            } finally {
                com.tiggy.bako.telemetry.PerformanceTelemetryHub.endStageWorkload(ttsTeleToken)
            }
            val code = exitCode.first
            val (errorLines, logLock) = exitCode.second
            val finishedPlayer = exitCode.third
            if (code != 0 || partialFile.length() < 512L) {
                releaseLiveTrack()
                val detail = synchronized(logLock) { errorLines.joinToString("\n").trim().takeLast(600) }
                if (detail.contains("missing model package file 'config'", ignoreCase = true)) {
                    throw IOException("该社区语音 GGUF 不是 audio.cpp 自包含格式（缺少内嵌 config.json 与声码器）。请在「模型」页删除后，从推荐的 audio-cpp/audio.cpp-gguf 下载对应模型。")
                }
                throw IOException("本机语音合成失败（退出码 $code）${if (detail.isEmpty()) "" else "\n$detail"}")
            }
            if (outputFile.exists() || !partialFile.renameTo(outputFile)) { throw IOException("无法保存生成的语音文件") }
            val info = readAudioInfo(outputFile); require(info.valid) { "生成的语音文件格式异常" }; val elapsedSec = ((System.currentTimeMillis() - startedMs).coerceAtLeast(1L)) / 1000f
            val voiceSummary = buildVoiceSummary(settings, resolved.family)
            val clip = SpeechClip(id = clipId, text = settings.text.trim(), modelLabel = resolved.label, familyWire = resolved.family.wire, mode = settings.mode,
                voiceSummary = voiceSummary, audioPath = outputFile.absolutePath, durationSec = info.durationSec, sampleRate = info.sampleRate.takeIf { it > 0 } ?: 44100,
                elapsedSec = elapsedSec, createdAt = System.currentTimeMillis())
            saveMetadata(clip)
            if (finishedPlayer != null && streamPlay) {
                finishedPlayer.finish()
                finishedPlayer.awaitFinish()
                currentCoroutineContext().ensureActive()
                if (cancelRequested) throw CancellationException("已取消语音合成")
                // Capture the outcome before releaseLiveTrack calls stop() as routine cleanup.
                if (!finishedPlayer.shouldFallbackToSavedFile) onSkipSavedPlayback()
                if (finishedPlayer.failedAfterAcceptingAudio) onPartialPlaybackFailure()
                releaseLiveTrack()
                _isPlaying.value = false
            }
            val measuredLatencyMs = firstChunkMs.get()
            val ttfaNote = if (measuredLatencyMs > 0L) " · 首包 ${String.format(Locale.US, "%.2f", measuredLatencyMs / 1000f)}s" else ""
            onUpdate(EngineUpdate(progress = 1f, stage = "语音已生成", log = "${String.format(Locale.US, "%.1f", info.durationSec)} 秒 · 总计 ${String.format(Locale.US, "%.1f", elapsedSec)} 秒$ttfaNote"))
            clip
        } catch (error: Throwable) {
            releaseLiveTrack()
            _isPlaying.value = false
            if (cancelRequested) throw CancellationException("已取消语音合成") else throw error
        } finally {
            activeWorker = null; partialFile.delete(); workDir.deleteRecursively()
        }
    }
    fun preloadClips(): List<SpeechClip> {
        val files = speechDir.listFiles { file -> file.isFile && file.extension.lowercase(Locale.ROOT) in AUDIO_EXTENSIONS }.orEmpty()
        return files.mapNotNull { file ->
            val restored = runCatching { SpeechClip.fromJson(JSONObject(metadataFile(file).readText())) }.getOrNull(); val info = readAudioInfo(file)
            if (!info.valid) return@mapNotNull null
            restored?.copy(audioPath = file.absolutePath, durationSec = info.durationSec.takeIf { it > 0f } ?: restored.durationSec,
                sampleRate = info.sampleRate.takeIf { it > 0 } ?: restored.sampleRate) ?: SpeechClip(id = file.nameWithoutExtension, text = file.nameWithoutExtension,
                modelLabel = "Ming-3.0-tts 0.5B", audioPath = file.absolutePath, durationSec = info.durationSec, sampleRate = info.sampleRate, createdAt = file.lastModified())
        }.sortedByDescending { it.createdAt }
    }
    fun deleteClip(clip: SpeechClip) {
        if (_activeClip.value?.id == clip.id) { stopPlayback(); _activeClip.value = null }
        val audio = File(clip.audioPath); audio.delete(); metadataFile(audio).delete()
    }
    private data class ResolvedSpeechTarget(val family: SpeechFamily, val modelPath: File, val label: String, val modelBytes: Long, val qwenVariant: String? = null)
    private fun resolveTarget(modelId: String): ResolvedSpeechTarget {
        if (modelId.isBlank()) {
            val file = File(builtInModelDir, MING3_BUILT_IN_MODEL_FILE)
            return ResolvedSpeechTarget(family = SpeechFamily.Ming3Tts, modelPath = file, label = "Ming-3.0-tts 0.5B", modelBytes = file.length().takeIf { it > 0L } ?: MING3_BUILT_IN_MODEL_BYTES)
        }
        if (modelId == AsrSettings.BUILTIN_LFM3_AUDIO_ID) {
            val file = File(builtInLfm3Dir, LFM3_BUILT_IN_MODEL_FILE)
            return ResolvedSpeechTarget(family = SpeechFamily.Lfm3Audio, modelPath = file, label = "LFM3-Audio 2B", modelBytes = file.length().takeIf { it > 0L } ?: LFM3_BUILT_IN_MODEL_BYTES)
        }
        val hubModel = hubModels.find(modelId)?.takeIf { isSupportedHubTts(it) }
            ?: throw IOException("所选语音模型不存在，请重新下载")
        val family = resolveHubSpeechFamily(hubModel); val entry = hubModels.entryFile(hubModel)
        return ResolvedSpeechTarget(family = family, modelPath = entry, label = hubModel.name, modelBytes = hubModel.totalBytes.coerceAtLeast(entry.length()), qwenVariant = hubModel.metadata["qwenVariant"])
    }
    private fun ensureLfm3SpecStaged(modelFile: File) {
        val parent = modelFile.parentFile ?: return
        val specBytes = context.assets.open("audio_specs/lfm3_audio.json").use { it.readBytes() }
        val candidates = listOf(File(File(parent, "model_specs").apply { mkdirs() }, "lfm3_audio.json"), File(parent, "lfm3_audio.json"))
        for (dest in candidates) {
            if (!dest.isFile || dest.length() != specBytes.size.toLong()) {
                val tmp = File(dest.parentFile, "${dest.name}.tmp")
                tmp.writeBytes(specBytes)
                if (dest.exists() && !dest.delete()) {
                    tmp.delete()
                    throw IOException("无法更新 LFM3-Audio 配置文件：${dest.name}")
                }
                if (!tmp.renameTo(dest)) {
                    tmp.delete()
                    throw IOException("无法写入 LFM3-Audio 配置文件：${dest.name}")
                }
            }
        }
    }
    private fun resolveHubSpeechFamily(model: InstalledHubModel): SpeechFamily {
        val explicit = model.metadata["family"]
        if (!explicit.isNullOrBlank()) return SpeechFamily.fromWire(explicit)
        return SpeechFamily.detectFromName("${model.repo}/${model.entryFile}") ?: SpeechFamily.Ming3Tts
    }
    private fun buildVoiceSummary(settings: SpeechSettings, family: SpeechFamily): String = buildList {
        when (settings.mode) {
            SpeechTaskMode.Clone -> { add(if (settings.referenceAudioLabel.isNotBlank()) "克隆 · ${settings.referenceAudioLabel}" else "声音克隆") }
            SpeechTaskMode.Design -> { val hint = settings.instruct.trim().take(24); add(if (hint.isNotEmpty()) "设计 · $hint" else "声音设计") }
            SpeechTaskMode.Speak -> {
                if (family == SpeechFamily.Ming3Tts) {
                    if (settings.dialect.isNotBlank()) add(settings.dialect)
                    else if (settings.emotion.isNotBlank()) add(settings.emotion)
                    else if (settings.voiceId.isNotBlank()) add(settings.voiceId)
                    else if (settings.speed.isNotBlank() || settings.pitch.isNotBlank()) { add(listOf(settings.speed, settings.pitch).filter { it.isNotBlank() }.joinToString(" / ")) }
                } else if (settings.voiceId.isNotBlank()) {
                    add(settings.voiceId)
                }
            }
        }
    }.joinToString(" · ")
    private fun dispatchSpeechEvent(event: SpeechProgressEvent, onUpdate: (EngineUpdate) -> Unit) {
        val sec = event.seconds?.let { " · ${String.format(Locale.US, "%.1f", it)} 秒" }.orEmpty()
        when (event.stage) {
            SpeechStage.Loading -> Unit; SpeechStage.Reference -> onUpdate(EngineUpdate(0.12f, "正在编码参考音色"))
            SpeechStage.Synthesizing -> {
                val count = event.chunkCount ?: 0; val idx = event.chunkIndex ?: 0; val p = if (count > 0 && idx > 0) (0.15f + 0.65f * ((idx - 1).toFloat() / count.toFloat())).coerceIn(0.15f, 0.80f) else null
                val label = if (count > 1 && idx > 0) "正在合成第 $idx/$count 段语音" else "正在合成语音"; onUpdate(EngineUpdate(p, label, if (sec.isNotEmpty()) "预处理完成$sec" else null))
            }
            SpeechStage.Decoding -> onUpdate(EngineUpdate(0.85f, "正在解码高保真波形", if (sec.isNotEmpty()) "声学生成完成$sec" else null))
            SpeechStage.Done -> onUpdate(EngineUpdate(0.97f, "正在写入音频", if (sec.isNotEmpty()) "合成完成$sec" else null))
        }
    }
    private fun queryDisplayName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0)?.takeIf { it.isNotBlank() } else null }
    }.getOrNull()
    /**
     * Decodes any Android-supported audio container via `MediaExtractor` + `MediaCodec` into a
     * standard PCM16 mono WAV file (preserving native sample rate, capped at [maxDurationSec]).
     */
    private fun decodeToMonoPcm16Wav(inputFile: File, outputWav: File, maxDurationSec: Int) {
        val extractor = MediaExtractor(); var codec: MediaCodec? = null
        try {
            extractor.setDataSource(inputFile.absolutePath); var audioTrack = -1; var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i); val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) { audioTrack = i; format = fmt; break }
            }
            val trackFormat = format ?: throw IOException("文件中不包含有效音轨"); val mime = trackFormat.getString(MediaFormat.KEY_MIME) ?: throw IOException("缺少音频编码类型")
            extractor.selectTrack(audioTrack); var sampleRate = trackFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = trackFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1); val maxMonoSamples = sampleRate.toLong() * maxDurationSec.toLong()
            codec = MediaCodec.createDecoderByType(mime); codec.configure(trackFormat, null, null, 0); codec.start(); val pcmOut = ByteArrayOutputStream()
            val bufferInfo = MediaCodec.BufferInfo(); var inputDone = false; var outputDone = false; var monoSamplesWritten = 0L
            while (!outputDone && monoSamplesWritten < maxMonoSamples) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val inBuf = codec.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            val read = extractor.readSampleData(inBuf, 0)
                            if (read < 0) {
                                codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else { val pts = extractor.sampleTime.coerceAtLeast(0L); codec.queueInputBuffer(inIdx, 0, read, pts, 0); extractor.advance() }
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFmt = codec.outputFormat
                        if (outFmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) { sampleRate = outFmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
                        if (outFmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) { channels = outFmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) }
                    }
                    outIdx >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIdx)
                        if (outBuf != null && bufferInfo.size > 0) {
                            outBuf.position(bufferInfo.offset); outBuf.limit(bufferInfo.offset + bufferInfo.size); val chunk = ByteArray(bufferInfo.size); outBuf.get(chunk)
                            val frames = chunk.size / (2 * channels); val remaining = (maxMonoSamples - monoSamplesWritten).coerceAtLeast(0L).toInt(); val takeFrames = minOf(frames, remaining)
                            if (channels == 1) {
                                pcmOut.write(chunk, 0, takeFrames * 2)
                            } else {
                                val src = ByteBuffer.wrap(chunk).order(ByteOrder.LITTLE_ENDIAN); val mono = ByteArray(takeFrames * 2); val dst = ByteBuffer.wrap(mono).order(ByteOrder.LITTLE_ENDIAN)
                                for (f in 0 until takeFrames) {
                                    var sum = 0
                                    for (c in 0 until channels) sum += src.short.toInt()
                                    dst.putShort((sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort())
                                }
                                pcmOut.write(mono)
                            }
                            monoSamplesWritten += takeFrames
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) { outputDone = true }
                    }
                }
            }
            val pcmBytes = pcmOut.toByteArray(); require(pcmBytes.size >= sampleRate / 2) { "参考音频过短（请提供至少 1 秒清晰人声）" }; writePcm16Wav(outputWav, pcmBytes, sampleRate = sampleRate, channels = 1)
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; runCatching { extractor.release() }
        }
    }
    private fun writePcm16Wav(dest: File, pcm16: ByteArray, sampleRate: Int, channels: Int) {
        val byteRate = sampleRate * channels * 2; val blockAlign = (channels * 2).toShort()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII)); putInt(36 + pcm16.size); put("WAVE".toByteArray(Charsets.US_ASCII)); put("fmt ".toByteArray(Charsets.US_ASCII)); putInt(16)
            putShort(1) // PCM
            putShort(channels.toShort()); putInt(sampleRate); putInt(byteRate); putShort(blockAlign); putShort(16); put("data".toByteArray(Charsets.US_ASCII)); putInt(pcm16.size)
        }.array()
        FileOutputStream(dest).use { out -> out.write(header); out.write(pcm16) }
    }
    private fun readAudioInfo(file: File): AudioInfo = runCatching {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(file.absolutePath); val mimeType = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE).orEmpty()
            val hasAudio = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == "yes"; require(mimeType.startsWith("audio/") || hasAudio) { "不是音频" }
            AudioInfo(
                valid = true,
                durationSec = (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toFloatOrNull() ?: 0f) / 1000f,
                sampleRate = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_SAMPLERATE)?.toIntOrNull() ?: 0
                } else 0
            )
        } finally {
            retriever.release()
        }
    }.getOrDefault(AudioInfo())
    private fun saveMetadata(clip: SpeechClip) {
        val audio = File(clip.audioPath); val target = metadataFile(audio); val partial = File(audio.parentFile, "${audio.nameWithoutExtension}.json.part"); partial.writeText(clip.toJson().toString())
        if (target.exists() && !target.delete()) throw IOException("无法更新语音元数据")
        if (!partial.renameTo(target)) throw IOException("无法保存语音元数据")
    }
    private fun metadataFile(audio: File) = File(audio.parentFile, "${audio.nameWithoutExtension}.json")
    /** Imports a speech WAV produced by a remote Bako peer into local persistent speech clips. */
    fun importRemoteClip(sourceFile: File, text: String, modelLabel: String, mode: SpeechTaskMode, voiceSummary: String, elapsedSec: Float): SpeechClip {
        speechDir.mkdirs(); val id = "speech_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val ext = sourceFile.extension.lowercase().takeIf { it in AUDIO_EXTENSIONS } ?: "wav"; val dest = File(speechDir, "$id.$ext"); sourceFile.copyTo(dest, overwrite = true); val info = readAudioInfo(dest)
        val clip = SpeechClip(id = id, text = text, modelLabel = modelLabel, mode = mode, voiceSummary = voiceSummary, audioPath = dest.absolutePath, durationSec = info.durationSec,
            sampleRate = info.sampleRate.takeIf { it > 0 } ?: 44100, elapsedSec = elapsedSec)
        runCatching { saveMetadata(clip) }; return clip
    }
    private data class AudioInfo(val valid: Boolean = false, val durationSec: Float = 0f, val sampleRate: Int = 0)
    override fun close() { releasePlayer(); handler.removeCallbacksAndMessages(null); cancelGeneration(); _activeClip.value = null }
    companion object {
        private val AUDIO_EXTENSIONS = setOf("wav", "mp3", "m4a", "flac", "ogg")
        private const val MAX_REF_INPUT_BYTES = 32L * 1024L * 1024L
        private const val MAX_REF_SECONDS = 30
    }
}
