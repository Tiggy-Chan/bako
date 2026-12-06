package com.tiggy.bako.peer

import com.tiggy.bako.data.AsrFamily
import com.tiggy.bako.data.AsrRecord
import com.tiggy.bako.data.AsrSegment
import com.tiggy.bako.data.DecisionAnswer
import com.tiggy.bako.data.DecisionKind
import com.tiggy.bako.data.DecisionOptionResult
import com.tiggy.bako.data.DecisionQuestion
import com.tiggy.bako.data.DecisionResult
import com.tiggy.bako.data.KnowledgeHit
import com.tiggy.bako.data.OcrRecord
import com.tiggy.bako.data.OcrTaskMode
import com.tiggy.bako.data.SpeechVoiceProfile
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.LocalApiModelInfo
import com.tiggy.bako.engine.LocalArtifactOutput
import com.tiggy.bako.engine.LocalChatCompletionOutput
import com.tiggy.bako.engine.ModelEffortOption
import com.tiggy.bako.engine.ReasoningEffort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

data class RemotePairResult(
    val peerId: String,
    val token: String,
    val deviceName: String,
    val serverId: String
)

data class RemoteJobProgress(
    val status: String,
    val progressText: String,
    val progressFraction: Float?,
    val modelId: String?,
    val summary: String?,
    val artifactUrl: String?,
    val artifactMime: String?,
    val error: String?
)

/**
 * Full-featured HTTP/SSE client implementing [LocalApiBackend] against another phone's
 * Bako [com.tiggy.bako.api.LocalApiServer].
 *
 * Enables a zero-model Phone B to transparently execute all 8 Bako modalities, Agent loops,
 * Embeddings, and Knowledge Base RAG on Phone A and land results locally on Phone B.
 */
class RemoteBakoClient(
    rawBaseUrl: String,
    private val apiToken: String,
    private val cacheDir: File
) : LocalApiBackend {
    val baseUrl: String = rawBaseUrl.trim().trimEnd('/')

    private val activeConnection = AtomicReference<HttpURLConnection?>(null)
    private val activeJobId = AtomicReference<String?>(null)
    @Volatile private var cachedModels: List<LocalApiModelInfo> = emptyList()
    @Volatile private var cachedVoiceProfiles: List<SpeechVoiceProfile> = emptyList()
    @Volatile private var lastCatalogFetchMs: Long = 0L

    init {
        validateBaseUrl(baseUrl)
    }

    /** Refreshes both `/v1/models` and `voice_profiles` from the remote Bako device. */
    suspend fun refreshCatalog(): Result<Pair<List<LocalApiModelInfo>, List<SpeechVoiceProfile>>> =
        withContext(Dispatchers.IO) {
            runCatching {
                val (code, body) = requestText("GET", "/v1/models", timeoutMs = 10_000)
                if (code !in 200..299) throw IOException("GET /v1/models failed ($code): ${extractErrorMessage(body)}")
                val json = JSONObject(body)
                val models = parseModels(json.optJSONArray("data"))
                val voices = parseVoiceProfiles(json.optJSONArray("voice_profiles"))
                cachedModels = models
                cachedVoiceProfiles = voices
                lastCatalogFetchMs = System.currentTimeMillis()
                models to voices
            }
        }

    override fun listReadyModels(): List<LocalApiModelInfo> {
        val now = System.currentTimeMillis()
        if (cachedModels.isEmpty() || now - lastCatalogFetchMs > 20_000L) {
            runCatching {
                val (code, body) = requestText("GET", "/v1/models", timeoutMs = 8_000)
                if (code in 200..299) {
                    val json = JSONObject(body)
                    cachedModels = parseModels(json.optJSONArray("data"))
                    cachedVoiceProfiles = parseVoiceProfiles(json.optJSONArray("voice_profiles"))
                    lastCatalogFetchMs = now
                }
            }
        }
        return cachedModels
    }

    override fun listSavedVoiceProfiles(): List<SpeechVoiceProfile> {
        if (cachedVoiceProfiles.isEmpty() && System.currentTimeMillis() - lastCatalogFetchMs > 20_000L) {
            listReadyModels()
        }
        return cachedVoiceProfiles
    }

    /**
     * Streams chat completions over SSE (`/v1/chat/completions`), forwarding both reasoning tokens
     * (`onThinking`) and answer tokens (`onDelta`) in real time.
     */
    suspend fun chatCompletionStreaming(
        requestedModelId: String,
        messages: List<Pair<String, String>>,
        imagePaths: List<String> = emptyList(),
        maxTokens: Int = 2048,
        temperature: Float = 0.7f,
        topP: Float = 0.9f,
        reasoningEffort: ReasoningEffort = ReasoningEffort.Off,
        thinkingBudgetTokens: Int = 0,
        onThinking: (String) -> Unit = {},
        onDelta: (String) -> Boolean = { true }
    ): LocalChatCompletionOutput = withContext(Dispatchers.IO) {
        val msgArray = buildOpenAiMessages(messages, imagePaths)
        val payload = JSONObject().apply {
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("messages", msgArray)
            put("stream", true)
            put("max_tokens", maxTokens.coerceIn(64, 65_536))
            put("temperature", temperature.toDouble())
            put("top_p", topP.toDouble())
            put("reasoning_effort", reasoningEffort.apiValue)
            if (thinkingBudgetTokens > 0) put("thinking_budget_tokens", thinkingBudgetTokens)
        }

        val startedMs = System.currentTimeMillis()
        var firstTokenMs = 0L
        val contentBuf = StringBuilder()
        val reasoningBuf = StringBuilder()
        var usedModel = requestedModelId.ifBlank { "remote-bako" }
        var approxCompletionTokens = 0

        val conn = openConnection("POST", "/v1/chat/completions", connectTimeoutMs = 15_000, readTimeoutMs = 0)
        activeConnection.set(conn)
        try {
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "text/event-stream")
            conn.doOutput = true
            conn.outputStream.use { it.write(payload.toString().toByteArray(StandardCharsets.UTF_8)) }

            val code = conn.responseCode
            if (code !in 200..299) {
                val errBody = readErrorBody(conn)
                throw IOException("Remote chat error ($code): ${extractErrorMessage(errBody)}")
            }

            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { reader ->
                while (currentCoroutineContext().isActive) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty() || line.startsWith(":")) continue
                    if (!line.startsWith("data:")) continue
                    val data = line.removePrefix("data:").trim()
                    if (data == "[DONE]") break
                    if (data.isEmpty()) continue

                    val obj = runCatching { JSONObject(data) }.getOrNull() ?: continue
                    val errObj = obj.optJSONObject("error")
                    if (errObj != null) {
                        throw IOException(errObj.optString("message").ifBlank { "Remote stream error" })
                    }
                    obj.optString("model").takeIf { it.isNotBlank() }?.let { usedModel = it }
                    val choice = obj.optJSONArray("choices")?.optJSONObject(0) ?: continue
                    val delta = choice.optJSONObject("delta") ?: continue

                    val rChunk = delta.optString("reasoning_content", "")
                    if (rChunk.isNotEmpty()) {
                        if (firstTokenMs == 0L) firstTokenMs = System.currentTimeMillis()
                        reasoningBuf.append(rChunk)
                        approxCompletionTokens += (rChunk.length / 3).coerceAtLeast(1)
                        onThinking(rChunk)
                    }
                    val cChunk = delta.optString("content", "")
                    if (cChunk.isNotEmpty()) {
                        if (firstTokenMs == 0L) firstTokenMs = System.currentTimeMillis()
                        contentBuf.append(cChunk)
                        approxCompletionTokens += (cChunk.length / 3).coerceAtLeast(1)
                        val keepGoing = onDelta(cChunk)
                        if (!keepGoing) {
                            conn.disconnect()
                            break
                        }
                    }
                }
            }
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }

        val endMs = System.currentTimeMillis()
        val prefill = if (firstTokenMs > 0L) (firstTokenMs - startedMs).coerceAtLeast(0L) else 0L
        val decode = if (firstTokenMs > 0L) (endMs - firstTokenMs).coerceAtLeast(1L) else (endMs - startedMs).coerceAtLeast(1L)
        LocalChatCompletionOutput(
            modelId = usedModel,
            text = contentBuf.toString(),
            reasoning = reasoningBuf.toString(),
            promptTokens = messages.sumOf { it.second.length / 4 }.coerceAtLeast(1),
            completionTokens = approxCompletionTokens,
            prefillMs = prefill,
            decodeMs = decode
        )
    }

    override suspend fun chatCompletion(
        requestedModelId: String,
        messages: List<Pair<String, String>>,
        imagePaths: List<String>,
        maxTokens: Int,
        contextTokens: Int,
        temperature: Float,
        topP: Float,
        repeatPenalty: Float,
        thinking: Boolean,
        reasoningEffort: ReasoningEffort,
        thinkingBudgetTokens: Int,
        onDelta: (String) -> Boolean
    ): LocalChatCompletionOutput = chatCompletionStreaming(
        requestedModelId = requestedModelId,
        messages = messages,
        imagePaths = imagePaths,
        maxTokens = maxTokens,
        temperature = temperature,
        topP = topP,
        reasoningEffort = reasoningEffort,
        thinkingBudgetTokens = thinkingBudgetTokens,
        onThinking = {},
        onDelta = onDelta
    )

    override suspend fun embedTexts(
        requestedModelId: String,
        inputs: List<String>
    ): Pair<String, List<FloatArray>> = withContext(Dispatchers.IO) {
        val body = JSONObject().apply {
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("input", JSONArray().apply { inputs.forEach { put(it) } })
        }
        val (code, respText) = requestText("POST", "/v1/embeddings", jsonBody = body, timeoutMs = 120_000)
        if (code !in 200..299) throw IOException("Remote embeddings error ($code): ${extractErrorMessage(respText)}")
        val json = JSONObject(respText)
        val model = json.optString("model").ifBlank { requestedModelId.ifBlank { "remote-embedding" } }
        val dataArr = json.optJSONArray("data") ?: JSONArray()
        val vectors = (0 until dataArr.length()).map { i ->
            val emb = dataArr.getJSONObject(i).optJSONArray("embedding") ?: JSONArray()
            FloatArray(emb.length()) { j -> emb.optDouble(j, 0.0).toFloat() }
        }
        model to vectors
    }

    override suspend fun synthesizeSpeech(
        text: String,
        requestedModelId: String,
        voiceId: String,
        language: String,
        referenceAudioFile: File?,
        referenceText: String,
        voiceProfileId: String,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在请求远端语音合成…")
        val payload = JSONObject().apply {
            put("input", text)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            if (voiceId.isNotBlank()) put("voice", voiceId)
            if (language.isNotBlank()) put("language", language)
            if (voiceProfileId.isNotBlank()) put("voice_profile_id", voiceProfileId)
            if (referenceText.isNotBlank()) put("reference_text", referenceText)
            if (referenceAudioFile != null && referenceAudioFile.isFile) {
                put("reference_audio_base64", Base64.getEncoder().encodeToString(referenceAudioFile.readBytes()))
            }
        }
        val (code, mime, bytes) = requestBinary("POST", "/v1/audio/speech", jsonBody = payload, readTimeoutMs = 300_000)
        if (code !in 200..299) {
            throw IOException("Remote TTS error ($code): ${extractErrorMessage(String(bytes, StandardCharsets.UTF_8))}")
        }
        cacheDir.mkdirs()
        val outFile = File(cacheDir, "remote_tts_${UUID.randomUUID().toString().take(10)}.wav")
        outFile.writeBytes(bytes)
        LocalArtifactOutput(
            file = outFile,
            mimeType = mime.ifBlank { "audio/wav" },
            modelId = requestedModelId.ifBlank { "remote-tts" },
            summary = "Remote TTS (${bytes.size} bytes)"
        )
    }

    override suspend fun transcribeAudio(
        audioFile: File,
        requestedModelId: String,
        language: String,
        onProgress: (String) -> Unit
    ): AsrRecord = withContext(Dispatchers.IO) {
        onProgress("正在上传音频至远端转写…")
        val payload = JSONObject().apply {
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("language", language.ifBlank { "auto" })
            put("audio_base64", Base64.getEncoder().encodeToString(audioFile.readBytes()))
        }
        val started = System.currentTimeMillis()
        val (code, respText) = requestText("POST", "/v1/audio/transcriptions", jsonBody = payload, timeoutMs = 240_000)
        if (code !in 200..299) throw IOException("Remote ASR error ($code): ${extractErrorMessage(respText)}")
        val json = JSONObject(respText)
        val segsArr = json.optJSONArray("segments")
        val segments = buildList {
            if (segsArr != null) {
                for (i in 0 until segsArr.length()) {
                    val s = segsArr.optJSONObject(i) ?: continue
                    add(
                        AsrSegment(
                            startSec = s.optDouble("start", 0.0).toFloat(),
                            endSec = s.optDouble("end", 0.0).toFloat(),
                            text = s.optString("text"),
                            speaker = s.optString("speaker").takeIf { it.isNotBlank() && it != "null" }
                        )
                    )
                }
            }
        }
        val modelName = json.optString("model").ifBlank { requestedModelId.ifBlank { "Remote ASR" } }
        val elapsedSec = ((System.currentTimeMillis() - started) / 1000f).coerceAtLeast(0.1f)
        AsrRecord(
            id = "asr_${UUID.randomUUID().toString().take(10)}",
            title = audioFile.nameWithoutExtension.ifBlank { "远端转写" },
            audioPath = audioFile.absolutePath,
            durationSec = json.optDouble("duration", 0.0).toFloat(),
            modelId = requestedModelId.ifBlank { "remote-asr" },
            modelName = modelName,
            family = AsrFamily.detectFromName(modelName) ?: AsrFamily.SenseVoice,
            language = language.ifBlank { "auto" },
            text = json.optString("text"),
            segments = segments,
            elapsedSec = elapsedSec
        )
    }

    override suspend fun recognizeDocument(
        imageFile: File,
        mode: OcrTaskMode,
        requestedModelId: String,
        onProgress: (String) -> Unit
    ): OcrRecord = withContext(Dispatchers.IO) {
        onProgress("正在上传文档至远端识别…")
        val payload = JSONObject().apply {
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("mode", mode.wire)
            put("image_base64", Base64.getEncoder().encodeToString(imageFile.readBytes()))
        }
        val (code, respText) = requestText("POST", "/v1/ocr", jsonBody = payload, timeoutMs = 240_000)
        if (code !in 200..299) throw IOException("Remote OCR error ($code): ${extractErrorMessage(respText)}")
        val json = JSONObject(respText)
        OcrRecord(
            id = "ocr_${UUID.randomUUID().toString().take(10)}",
            title = imageFile.nameWithoutExtension.ifBlank { "文档扫描" },
            sourceImagePath = imageFile.absolutePath,
            mode = OcrTaskMode.fromWire(json.optString("mode", mode.wire)),
            modelId = requestedModelId.ifBlank { "remote-ocr" },
            modelName = json.optString("model").ifBlank { "Remote OCR" },
            content = json.optString("text"),
            elapsedSec = json.optDouble("elapsed_sec", 0.0).toFloat()
        )
    }

    override suspend fun generateImage(
        prompt: String,
        requestedModelId: String,
        width: Int,
        height: Int,
        steps: Int,
        seed: Long,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在提交远端生图任务…")
        val payload = JSONObject().apply {
            put("prompt", prompt)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("width", width)
            put("height", height)
            put("steps", steps)
            if (seed != 0L) put("seed", seed)
            put("async", true)
        }
        submitAndPollAsyncArtifact(
            endpoint = "/v1/images/generations",
            payload = payload,
            defaultExt = ".png",
            defaultMime = "image/png",
            onProgress = { text, _ -> onProgress(text) }
        )
    }

    suspend fun generateImageWithFraction(
        prompt: String,
        requestedModelId: String = "",
        width: Int = 512,
        height: Int = 512,
        steps: Int = 4,
        seed: Long = 0L,
        onProgress: (String, Float?) -> Unit = { _, _ -> }
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在提交远端生图任务…", 0.05f)
        val payload = JSONObject().apply {
            put("prompt", prompt)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("width", width)
            put("height", height)
            put("steps", steps)
            if (seed != 0L) put("seed", seed)
            put("async", true)
        }
        submitAndPollAsyncArtifact(
            endpoint = "/v1/images/generations",
            payload = payload,
            defaultExt = ".png",
            defaultMime = "image/png",
            onProgress = onProgress
        )
    }

    override suspend fun upscaleImage(
        inputImageFile: File,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = runRemoteImageEnhance("/v1/images/upscale", "upscale4x", inputImageFile, onProgress)

    override suspend fun cutoutImage(
        inputImageFile: File,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = runRemoteImageEnhance("/v1/images/cutout", "cutout", inputImageFile, onProgress)

    private suspend fun runRemoteImageEnhance(
        path: String,
        prefix: String,
        inputImageFile: File,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在远端处理图片…")
        val payload = JSONObject().apply {
            put("image_base64", Base64.getEncoder().encodeToString(inputImageFile.readBytes()))
            put("response_format", "raw")
        }
        val (code, mime, bytes) = requestBinary("POST", path, jsonBody = payload, readTimeoutMs = 300_000)
        if (code !in 200..299) {
            throw IOException("Remote $prefix error ($code): ${extractErrorMessage(String(bytes, StandardCharsets.UTF_8))}")
        }
        cacheDir.mkdirs()
        val outFile = File(cacheDir, "${prefix}_${UUID.randomUUID().toString().take(10)}.png")
        outFile.writeBytes(bytes)
        LocalArtifactOutput(
            file = outFile,
            mimeType = mime.ifBlank { "image/png" },
            modelId = "remote-$prefix",
            summary = "Remote $prefix"
        )
    }

    override suspend fun generateMusic(
        style: String,
        lyrics: String,
        title: String,
        durationSec: Int,
        bpm: Int,
        requestedModelId: String,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = generateMusicWithFraction(
        style = style,
        lyrics = lyrics,
        title = title,
        durationSec = durationSec,
        bpm = bpm,
        requestedModelId = requestedModelId,
        onProgress = { text, _ -> onProgress(text) }
    )

    suspend fun generateMusicWithFraction(
        style: String,
        lyrics: String = "",
        title: String = "",
        durationSec: Int = 30,
        bpm: Int = 110,
        requestedModelId: String = "",
        onProgress: (String, Float?) -> Unit = { _, _ -> }
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在提交远端做歌任务…", 0.05f)
        val payload = JSONObject().apply {
            put("style", style)
            if (lyrics.isNotBlank()) put("lyrics", lyrics)
            if (title.isNotBlank()) put("title", title)
            put("duration_sec", durationSec)
            put("bpm", bpm)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("async", true)
        }
        submitAndPollAsyncArtifact(
            endpoint = "/v1/audio/music",
            payload = payload,
            defaultExt = ".wav",
            defaultMime = "audio/wav",
            onProgress = onProgress
        )
    }

    override suspend fun generateVideo(
        prompt: String,
        inputImageFile: File?,
        width: Int,
        height: Int,
        numFrames: Int,
        steps: Int,
        requestedModelId: String,
        onProgress: (String) -> Unit
    ): LocalArtifactOutput = generateVideoWithFraction(
        prompt = prompt,
        inputImageFile = inputImageFile,
        width = width,
        height = height,
        numFrames = numFrames,
        steps = steps,
        requestedModelId = requestedModelId,
        onProgress = { text, _ -> onProgress(text) }
    )

    suspend fun generateVideoWithFraction(
        prompt: String,
        inputImageFile: File? = null,
        width: Int = 480,
        height: Int = 832,
        numFrames: Int = 17,
        steps: Int = 4,
        requestedModelId: String = "",
        onProgress: (String, Float?) -> Unit = { _, _ -> }
    ): LocalArtifactOutput = withContext(Dispatchers.IO) {
        onProgress("正在提交远端视频任务…", 0.05f)
        val payload = JSONObject().apply {
            put("prompt", prompt)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("width", width)
            put("height", height)
            put("num_frames", numFrames)
            put("steps", steps)
            if (inputImageFile != null && inputImageFile.isFile) {
                put("image_base64", Base64.getEncoder().encodeToString(inputImageFile.readBytes()))
            }
        }
        submitAndPollAsyncArtifact(
            endpoint = "/v1/videos/generations",
            payload = payload,
            defaultExt = ".webm",
            defaultMime = "video/webm",
            onProgress = onProgress
        )
    }

    override suspend fun runDecision(
        stateText: String,
        questions: List<DecisionQuestion>,
        requestedModelId: String
    ): Pair<String, DecisionResult> = withContext(Dispatchers.IO) {
        val qArr = JSONArray().apply {
            questions.forEach { q ->
                val optsArr = JSONArray().apply {
                    q.options.forEach { o ->
                        put(JSONObject().put("name", o.name).put("description", o.description))
                    }
                }
                put(
                    JSONObject()
                        .put("id", q.id)
                        .put("kind", q.kind.json)
                        .put("instructions", q.instructions)
                        .put("options", optsArr)
                )
            }
        }
        val payload = JSONObject().apply {
            put("state", stateText)
            if (requestedModelId.isNotBlank()) put("model", requestedModelId)
            put("questions", qArr)
        }
        val (code, respText) = requestText("POST", "/v1/decision", jsonBody = payload, timeoutMs = 180_000)
        if (code !in 200..299) throw IOException("Remote decision error ($code): ${extractErrorMessage(respText)}")
        val json = JSONObject(respText)
        val model = json.optString("model").ifBlank { "elephant-1" }
        val ansArr = json.optJSONArray("answers") ?: JSONArray()
        val answers = (0 until ansArr.length()).map { i ->
            val a = ansArr.getJSONObject(i)
            val kind = when (a.optString("kind", "noul").lowercase()) {
                "choice" -> DecisionKind.Choice
                "score" -> DecisionKind.Score
                else -> DecisionKind.Noul
            }
            val optsArr = a.optJSONArray("options") ?: JSONArray()
            val opts = (0 until optsArr.length()).map { j ->
                val o = optsArr.getJSONObject(j)
                DecisionOptionResult(
                    name = o.optString("name"),
                    description = o.optString("description"),
                    probability = o.optDouble("probability", 0.0),
                    slot = ('A' + (j % 26)).toString()
                )
            }
            DecisionAnswer(
                questionId = a.optString("question_id", "q${i + 1}"),
                kind = kind,
                options = opts,
                bestIndex = a.optInt("best_index", 0),
                score = if (a.isNull("score")) null else a.optDouble("score"),
                confidence = null,
                allowedMass = opts.sumOf { it.probability }.coerceIn(0.0, 1.0),
                chunks = 1
            )
        }
        model to DecisionResult(
            answers = answers,
            prefixTokens = 0,
            prefixPrefillUs = 0L,
            branchPrefillUs = 0L
        )
    }

    override suspend fun searchKnowledgeBases(
        query: String,
        knowledgeBaseId: String?,
        topK: Int
    ): List<KnowledgeHit> = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("query", query)
            if (!knowledgeBaseId.isNullOrBlank()) put("knowledge_base_id", knowledgeBaseId)
            put("top_k", topK)
        }
        val (code, respText) = requestText("POST", "/v1/knowledge/search", jsonBody = payload, timeoutMs = 60_000)
        if (code !in 200..299) throw IOException("Remote RAG error ($code): ${extractErrorMessage(respText)}")
        val hitsArr = JSONObject(respText).optJSONArray("hits") ?: JSONArray()
        (0 until hitsArr.length()).map { i ->
            val h = hitsArr.getJSONObject(i)
            val score = h.optDouble("score", 0.0).toFloat()
            KnowledgeHit(
                chunkId = "remote_$i",
                docId = "remote_doc_$i",
                docName = h.optString("doc_name"),
                chunkIndex = h.optInt("chunk_index", 0),
                text = h.optString("text"),
                score = score,
                vectorScore = score,
                lexicalScore = 0f
            )
        }
    }

    override fun cancelCurrent() {
        val jobId = activeJobId.getAndSet(null)
        activeConnection.getAndSet(null)?.let { runCatching { it.disconnect() } }
        if (jobId != null) {
            Thread {
                runCatching { requestText("POST", "/v1/jobs/$jobId/cancel", timeoutMs = 5_000) }
            }.start()
        }
    }

    override suspend fun unloadAll() = Unit

    private suspend fun submitAndPollAsyncArtifact(
        endpoint: String,
        payload: JSONObject,
        defaultExt: String,
        defaultMime: String,
        onProgress: (String, Float?) -> Unit
    ): LocalArtifactOutput {
        val (submitCode, submitText) = requestText("POST", endpoint, jsonBody = payload, timeoutMs = 30_000)
        if (submitCode !in 200..299) {
            throw IOException("Remote job submit failed ($submitCode): ${extractErrorMessage(submitText)}")
        }
        val submitJson = JSONObject(submitText)
        val jobId = submitJson.optString("id").trim()
        if (jobId.isEmpty()) throw IOException("Remote job missing id")
        activeJobId.set(jobId)
        try {
            var pollIntervalMs = 600L
            while (currentCoroutineContext().isActive) {
                val (code, text) = requestText("GET", "/v1/jobs/$jobId", timeoutMs = 15_000)
                if (code !in 200..299) {
                    throw IOException("Remote job poll failed ($code): ${extractErrorMessage(text)}")
                }
                val j = JSONObject(text)
                val status = j.optString("status")
                val progText = j.optString("progress").ifBlank { status }
                val progFrac = if (j.has("progress_fraction") && !j.isNull("progress_fraction")) {
                    j.optDouble("progress_fraction").toFloat().coerceIn(0f, 1f)
                } else {
                    extractFractionFromStage(progText)
                }
                onProgress(progText, progFrac)
                when (status) {
                    "completed" -> {
                        val artifactUrl = j.optString("artifact_url").ifBlank { "/v1/jobs/$jobId/artifact" }
                        val (artCode, artMime, bytes) = requestBinary("GET", artifactUrl, readTimeoutMs = 180_000)
                        if (artCode !in 200..299) {
                            throw IOException("Failed to fetch remote artifact ($artCode)")
                        }
                        val resolvedMime = j.optString("artifact_mime").ifBlank { artMime.ifBlank { defaultMime } }
                        val ext = when {
                            resolvedMime.contains("webm", true) -> ".webm"
                            resolvedMime.contains("mp4", true) -> ".mp4"
                            resolvedMime.contains("wav", true) -> ".wav"
                            resolvedMime.contains("png", true) -> ".png"
                            resolvedMime.contains("jpeg", true) || resolvedMime.contains("jpg", true) -> ".jpg"
                            else -> defaultExt
                        }
                        cacheDir.mkdirs()
                        val outFile = File(cacheDir, "remote_${jobId}$ext")
                        outFile.writeBytes(bytes)
                        return LocalArtifactOutput(
                            file = outFile,
                            mimeType = resolvedMime,
                            modelId = j.optString("model").ifBlank { "remote-bako" },
                            summary = j.optString("summary").ifBlank { "Remote artifact" }
                        )
                    }
                    "failed", "cancelled" -> {
                        throw IOException(j.optString("error").ifBlank { "Remote job $status" })
                    }
                }
                delay(pollIntervalMs)
                if (pollIntervalMs < 1500L) pollIntervalMs += 150L
            }
            throw IOException("Remote job cancelled")
        } finally {
            activeJobId.compareAndSet(jobId, null)
        }
    }

    private fun openConnection(
        method: String,
        path: String,
        connectTimeoutMs: Int = 10_000,
        readTimeoutMs: Int = 60_000
    ): HttpURLConnection {
        val fullUrl = if (path.startsWith("http://") || path.startsWith("https://")) path else "$baseUrl$path"
        val conn = (URL(fullUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            useCaches = false
            setRequestProperty("Accept", "application/json")
            if (apiToken.isNotBlank()) {
                setRequestProperty("Authorization", "Bearer $apiToken")
            }
        }
        return conn
    }

    private fun requestText(
        method: String,
        path: String,
        jsonBody: JSONObject? = null,
        timeoutMs: Int = 30_000
    ): Pair<Int, String> {
        val conn = openConnection(method, path, connectTimeoutMs = 10_000, readTimeoutMs = timeoutMs)
        activeConnection.set(conn)
        try {
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                conn.outputStream.use { it.write(jsonBody.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val text = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
            return code to text
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }
    }

    private fun requestBinary(
        method: String,
        path: String,
        jsonBody: JSONObject? = null,
        readTimeoutMs: Int = 180_000
    ): Triple<Int, String, ByteArray> {
        val conn = openConnection(method, path, connectTimeoutMs = 10_000, readTimeoutMs = readTimeoutMs)
        activeConnection.set(conn)
        try {
            if (jsonBody != null) {
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Accept", "*/*")
                conn.doOutput = true
                conn.outputStream.use { it.write(jsonBody.toString().toByteArray(StandardCharsets.UTF_8)) }
            }
            val code = conn.responseCode
            val mime = conn.contentType?.substringBefore(';')?.trim().orEmpty()
            val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val bytes = stream?.use { it.readBytes() } ?: ByteArray(0)
            return Triple(code, mime, bytes)
        } finally {
            activeConnection.compareAndSet(conn, null)
            runCatching { conn.disconnect() }
        }
    }

    private fun buildOpenAiMessages(
        messages: List<Pair<String, String>>,
        imagePaths: List<String>
    ): JSONArray {
        val arr = JSONArray()
        val lastUserIdx = messages.indexOfLast { it.first == "user" }
        messages.forEachIndexed { idx, (role, content) ->
            val obj = JSONObject().put("role", role)
            if (idx == lastUserIdx && imagePaths.isNotEmpty()) {
                val parts = JSONArray()
                if (content.isNotBlank()) {
                    parts.put(JSONObject().put("type", "text").put("text", content))
                }
                imagePaths.forEach { path ->
                    val f = File(path)
                    if (f.isFile) {
                        val b64 = Base64.getEncoder().encodeToString(f.readBytes())
                        val mime = when (f.extension.lowercase()) {
                            "jpg", "jpeg" -> "image/jpeg"
                            "webp" -> "image/webp"
                            else -> "image/png"
                        }
                        parts.put(
                            JSONObject()
                                .put("type", "image_url")
                                .put("image_url", JSONObject().put("url", "data:$mime;base64,$b64"))
                        )
                    }
                }
                obj.put("content", parts)
            } else {
                obj.put("content", content)
            }
            arr.put(obj)
        }
        return arr
    }

    private fun parseModels(arr: JSONArray?): List<LocalApiModelInfo> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val m = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = m.optString("id").trim()
            if (id.isEmpty()) return@mapNotNull null
            val effortsArr = m.optJSONArray("reasoning_efforts")
            val efforts = buildList {
                if (effortsArr != null) {
                    for (j in 0 until effortsArr.length()) {
                        val raw = effortsArr.optString(j)
                        val eff = ReasoningEffort.fromRaw(raw, ReasoningEffort.Off)
                        add(ModelEffortOption(eff, eff.apiValue))
                    }
                }
            }
            LocalApiModelInfo(
                id = id,
                name = m.optString("name").ifBlank { id },
                modality = m.optString("modality", "chat"),
                engine = m.optString("engine", "remote"),
                supportsVision = m.optBoolean("supports_vision", false),
                contextLength = if (m.has("context_length") && !m.isNull("context_length")) m.optInt("context_length") else null,
                effortOptions = efforts
            )
        }
    }

    private fun parseVoiceProfiles(arr: JSONArray?): List<SpeechVoiceProfile> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val p = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = p.optString("id").trim()
            val name = p.optString("name").trim()
            if (id.isEmpty() || name.isEmpty()) return@mapNotNull null
            SpeechVoiceProfile(
                id = id,
                name = name,
                audioPath = "remote://$id",
                durationSec = p.optDouble("duration_sec", 0.0).toFloat()
            )
        }
    }

    private fun readErrorBody(conn: HttpURLConnection): String =
        runCatching { conn.errorStream?.use { it.readBytes().toString(StandardCharsets.UTF_8) } }.getOrNull().orEmpty()

    companion object {
        fun validateBaseUrl(raw: String) {
            val uri = runCatching { URI(raw) }.getOrNull()
                ?: throw IllegalArgumentException("Invalid remote Bako URL: $raw")
            val scheme = (uri.scheme ?: "").lowercase()
            require(scheme == "http" || scheme == "https") { "Unsupported scheme: $scheme" }
            val host = uri.host.orEmpty()
            require(BakoConnectUri.isAllowedPeerHost(host, scheme)) {
                "Plaintext HTTP is only allowed for local LAN/loopback Bako devices: $host"
            }
        }

        suspend fun probePeerInfo(rawBaseUrl: String, timeoutMs: Int = 5_000): Result<PeerDeviceInfo> =
            withContext(Dispatchers.IO) {
                runCatching {
                    val clean = rawBaseUrl.trim().trimEnd('/')
                    validateBaseUrl(clean)
                    val conn = (URL("$clean/v1/peer/info").openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = timeoutMs
                        readTimeout = timeoutMs
                        useCaches = false
                    }
                    try {
                        val code = conn.responseCode
                        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                            ?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
                        if (code in 200..299) {
                            PeerDeviceInfo.fromJson(JSONObject(body))
                        } else {
                            // Backward-compatible fallback to /health
                            val hConn = (URL("$clean/health").openConnection() as HttpURLConnection).apply {
                                requestMethod = "GET"
                                connectTimeout = timeoutMs
                                readTimeout = timeoutMs
                            }
                            try {
                                val hCode = hConn.responseCode
                                val hBody = hConn.inputStream.use { it.readBytes().toString(StandardCharsets.UTF_8) }
                                if (hCode !in 200..299) throw IOException("Peer unreachable ($hCode)")
                                val j = JSONObject(hBody)
                                PeerDeviceInfo(
                                    serverId = j.optString("server_id").ifBlank { clean },
                                    deviceName = j.optString("device_name").ifBlank { "Bako" },
                                    soc = j.optString("soc"),
                                    appVersion = j.optString("app_version"),
                                    port = URI(clean).port.takeIf { it > 0 } ?: 11435,
                                    readyModelsCount = j.optInt("ready_models", 0),
                                    modalities = emptyList(),
                                    authRequired = j.optBoolean("auth_required", false)
                                )
                            } finally {
                                hConn.disconnect()
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                }
            }

        suspend fun requestPairing(
            rawBaseUrl: String,
            clientName: String,
            clientDeviceId: String,
            pairCode: String? = null,
            onWaitingApproval: () -> Unit = {}
        ): Result<RemotePairResult> = withContext(Dispatchers.IO) {
            runCatching {
                val clean = rawBaseUrl.trim().trimEnd('/')
                validateBaseUrl(clean)
                val body = JSONObject().apply {
                    put("client_name", clientName.ifBlank { "Bako" })
                    put("client_device_id", clientDeviceId)
                    if (!pairCode.isNullOrBlank()) put("pair_code", pairCode.trim())
                }
                val (code, respText) = postJson(clean, "/v1/peer/pair", body, timeoutMs = 15_000)
                val json = runCatching { JSONObject(respText) }.getOrElse { JSONObject() }
                when {
                    code in 200..299 && json.optString("status") == "approved" -> {
                        RemotePairResult(
                            peerId = json.optString("peer_id"),
                            token = json.optString("token"),
                            deviceName = json.optString("device_name").ifBlank { "Bako" },
                            serverId = json.optString("server_id").ifBlank { clean }
                        )
                    }
                    code == 202 || json.optString("status") == "pending" -> {
                        val reqId = json.optString("request_id").ifBlank {
                            throw IOException("Missing pairing request_id")
                        }
                        onWaitingApproval()
                        val deadline = System.currentTimeMillis() + 92_000L
                        while (currentCoroutineContext().isActive && System.currentTimeMillis() < deadline) {
                            delay(800L)
                            val (pCode, pText) = getJson(clean, "/v1/peer/pair/$reqId", timeoutMs = 10_000)
                            val pj = runCatching { JSONObject(pText) }.getOrElse { JSONObject() }
                            val st = pj.optString("status")
                            if (pCode in 200..299 && st == "approved") {
                                return@runCatching RemotePairResult(
                                    peerId = pj.optString("peer_id"),
                                    token = pj.optString("token"),
                                    deviceName = pj.optString("device_name").ifBlank { "Bako" },
                                    serverId = pj.optString("server_id").ifBlank { clean }
                                )
                            }
                            if (pCode == 403 || st == "denied") {
                                throw IOException("对方已拒绝此次连接请求")
                            }
                            if (pCode == 410 || pCode == 404 || st == "expired") {
                                throw IOException("配对请求已超时，请重试")
                            }
                        }
                        throw IOException("等待对方确认超时")
                    }
                    else -> throw IOException(extractErrorMessage(respText).ifBlank { "配对失败 ($code)" })
                }
            }
        }

        private fun postJson(baseUrl: String, path: String, body: JSONObject, timeoutMs: Int): Pair<Int, String> {
            val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            return try {
                conn.outputStream.use { it.write(body.toString().toByteArray(StandardCharsets.UTF_8)) }
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                code to (stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty())
            } finally {
                conn.disconnect()
            }
        }

        private fun getJson(baseUrl: String, path: String, timeoutMs: Int): Pair<Int, String> {
            val conn = (URL("$baseUrl$path").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = timeoutMs
            }
            return try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
                code to (stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty())
            } finally {
                conn.disconnect()
            }
        }

        fun extractFractionFromStage(stage: String): Float? {
            val pct = Regex("""(\d{1,3})\s*%""").find(stage)?.groupValues?.getOrNull(1)?.toFloatOrNull()
            if (pct != null && pct in 0f..100f) return (pct / 100f).coerceIn(0f, 1f)
            val frac = Regex("""(\d+)\s*/\s*(\d+)""").find(stage)
            if (frac != null) {
                val a = frac.groupValues[1].toFloatOrNull()
                val b = frac.groupValues[2].toFloatOrNull()
                if (a != null && b != null && b > 0f) return (a / b).coerceIn(0f, 1f)
            }
            return null
        }

        private fun extractErrorMessage(body: String): String {
            val obj = runCatching { JSONObject(body) }.getOrNull() ?: return body.take(180)
            obj.optJSONObject("error")?.optString("message")?.takeIf { it.isNotBlank() }?.let { return it }
            obj.optString("message").takeIf { it.isNotBlank() }?.let { return it }
            obj.optString("reason").takeIf { it.isNotBlank() }?.let { return it }
            return body.take(180)
        }
    }
}
