package com.tiggy.qwenimage.api

import com.tiggy.qwenimage.data.AsrFamily
import com.tiggy.qwenimage.data.AsrRecord
import com.tiggy.qwenimage.data.DecisionAnswer
import com.tiggy.qwenimage.data.DecisionKind
import com.tiggy.qwenimage.data.DecisionOptionResult
import com.tiggy.qwenimage.data.DecisionQuestion
import com.tiggy.qwenimage.data.DecisionResult
import com.tiggy.qwenimage.data.KnowledgeChunkRecord
import com.tiggy.qwenimage.data.KnowledgeHit
import com.tiggy.qwenimage.data.OcrRecord
import com.tiggy.qwenimage.data.OcrTaskMode
import com.tiggy.qwenimage.data.SpeechVoiceProfile
import com.tiggy.qwenimage.engine.LocalApiBackend
import com.tiggy.qwenimage.engine.LocalApiModelInfo
import com.tiggy.qwenimage.engine.ModelEffortOption
import com.tiggy.qwenimage.engine.ReasoningEffort
import com.tiggy.qwenimage.engine.LocalArtifactOutput
import com.tiggy.qwenimage.engine.LocalChatCompletionOutput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Base64

class LocalApiServerIntegrationTest {
    private class FakeBackend(
        private val workDir: File,
        private val failChatWith: String? = null,
        private val customStreamChunks: List<String>? = null,
        private val customText: String? = null,
        private val customReasoning: String = ""
    ) : LocalApiBackend {
        @Volatile var lastReasoningEffort: ReasoningEffort = ReasoningEffort.Off
        override fun listReadyModels(): List<LocalApiModelInfo> = listOf(
            LocalApiModelInfo(
                id = "inkling2-mini",
                name = "Inkling-2-Mini",
                modality = "chat",
                engine = "llama.cpp",
                supportsVision = true,
                contextLength = 1_048_576,
                effortOptions = listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.Low, "low"),
                    ModelEffortOption(ReasoningEffort.Medium, "medium"),
                    ModelEffortOption(ReasoningEffort.High, "high"),
                    ModelEffortOption(ReasoningEffort.XHigh, "xhigh")
                )
            ),
            LocalApiModelInfo("ming3_tts", "Ming-3.0-tts 0.5B", "tts", "audio.cpp"),
            LocalApiModelInfo("builtin-paddleocr-vl", "PaddleOCR-VL 1.5", "ocr", "llama.cpp", true),
            LocalApiModelInfo("wan22_video", "Wan2.2 Video", "video", "stable-diffusion.cpp")
        )

        override fun listSavedVoiceProfiles(): List<SpeechVoiceProfile> = emptyList()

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
        ): LocalChatCompletionOutput {
            lastReasoningEffort = reasoningEffort
            failChatWith?.let { throw java.io.IOException(it) }
            val chunks = customStreamChunks ?: listOf("Hello ", "from phone!")
            chunks.forEach { onDelta(it) }
            return LocalChatCompletionOutput(
                modelId = requestedModelId.ifBlank { "inkling2-mini" },
                text = customText ?: "Hello from phone!",
                reasoning = customReasoning,
                promptTokens = 10,
                completionTokens = chunks.size
            )
        }

        override suspend fun embedTexts(requestedModelId: String, inputs: List<String>): Pair<String, List<FloatArray>> =
            "bge-m3" to inputs.map { floatArrayOf(0.5f, 0.5f) }

        override suspend fun synthesizeSpeech(
            text: String,
            requestedModelId: String,
            voiceId: String,
            language: String,
            referenceAudioFile: File?,
            referenceText: String,
            voiceProfileId: String,
            onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val wav = File(workDir, "tts.wav").apply { writeBytes("RIFFFAKEWAV".toByteArray()) }
            return LocalArtifactOutput(wav, "audio/wav", "ming3_tts", "ok")
        }

        override suspend fun transcribeAudio(
            audioFile: File,
            requestedModelId: String,
            language: String,
            onProgress: (String) -> Unit
        ): AsrRecord = AsrRecord(
            id = "asr-1",
            title = "clip",
            audioPath = audioFile.absolutePath,
            durationSec = 2.0f,
            modelId = "builtin:sensevoice_small",
            modelName = "SenseVoice-Small",
            family = AsrFamily.SenseVoice,
            language = language,
            text = "离线转写成功",
            elapsedSec = 0.12f
        )

        override suspend fun recognizeDocument(
            imageFile: File,
            mode: OcrTaskMode,
            requestedModelId: String,
            onProgress: (String) -> Unit
        ): OcrRecord = OcrRecord(
            id = "ocr-1",
            title = "doc",
            sourceImagePath = imageFile.absolutePath,
            mode = mode,
            modelId = "builtin:paddleocr_vl",
            modelName = "PaddleOCR-VL 1.5",
            content = "# 发票标题\n| 项目 | 金额 |",
            elapsedSec = 0.4f
        )

        override suspend fun generateImage(
            prompt: String,
            requestedModelId: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val png = File(workDir, "gen.png").apply { writeBytes("PNGDATA".toByteArray()) }
            return LocalArtifactOutput(png, "image/png", "moss_image", "ok")
        }

        override suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val png = File(workDir, "up.png").apply { writeBytes("UPDATA".toByteArray()) }
            return LocalArtifactOutput(png, "image/png", "realesrgan_x4", "4x")
        }

        override suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val png = File(workDir, "cut.png").apply { writeBytes("CUTDATA".toByteArray()) }
            return LocalArtifactOutput(png, "image/png", "birefnet_lite", "rgba")
        }

        override suspend fun generateMusic(
            style: String,
            lyrics: String,
            title: String,
            durationSec: Int,
            bpm: Int,
            requestedModelId: String,
            onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val wav = File(workDir, "music.wav").apply { writeBytes("MUSICWAV".toByteArray()) }
            return LocalArtifactOutput(wav, "audio/wav", "yue2_music", "ok")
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
        ): LocalArtifactOutput {
            val webm = File(workDir, "vid.webm").apply { writeBytes("WEBMVID".toByteArray()) }
            return LocalArtifactOutput(webm, "video/webm", "wan22_video", "ok")
        }

        override suspend fun runDecision(
            stateText: String,
            questions: List<DecisionQuestion>,
            requestedModelId: String
        ): Pair<String, DecisionResult> = "elephant-1" to DecisionResult(
            answers = listOf(
                DecisionAnswer(
                    questionId = "q1",
                    kind = DecisionKind.Noul,
                    options = listOf(
                        DecisionOptionResult("Yes", "Yes", 0.85, "A"),
                        DecisionOptionResult("No", "No", 0.15, "B")
                    ),
                    bestIndex = 0,
                    allowedMass = 0.99,
                    chunks = 1
                )
            ),
            prefixTokens = 12,
            prefixPrefillUs = 1000L,
            branchPrefillUs = 500L
        )

        override suspend fun searchKnowledgeBases(query: String, knowledgeBaseId: String?, topK: Int): List<KnowledgeHit> =
            listOf(KnowledgeHit("c1", "d1", "manual.pdf", 0, "Omni Pocket runs locally.", 0.92f, 0.9f, 0.95f))

        override fun cancelCurrent() = Unit
        override suspend fun unloadAll() = Unit
    }

    private fun http(
        port: Int,
        method: String,
        path: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null
    ): Pair<Int, String> {
        val conn = (URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 5_000
            readTimeout = 5_000
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val resp = stream?.use { it.readBytes().toString(StandardCharsets.UTF_8) }.orEmpty()
        conn.disconnect()
        return code to resp
    }

    @Test
    fun servesOpenAiAnthropicMultimodalAndEnforcesAuth() {
        val tmpDir = createTempDir("local-api-test")
        val token = "omni-test-token-999"
        val server = LocalApiServer(FakeBackend(tmpDir), tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0, allowLan = false, requireAuth = true, apiToken = token)).getOrThrow()

            // 1. Health & unauthorized 401
            val (hCode, hBody) = http(port, "GET", "/health")
            assertEquals(200, hCode)
            assertEquals("ok", JSONObject(hBody).getString("status"))

            val (unauthCode, _) = http(port, "GET", "/v1/models")
            assertEquals(401, unauthCode)

            // 2. Authorized /v1/models (includes native context_length & reasoning_efforts)
            val (mCode, mBody) = http(port, "GET", "/v1/models", mapOf("Authorization" to "Bearer $token"))
            assertEquals(200, mCode)
            val mData = JSONObject(mBody).getJSONArray("data")
            assertEquals(4, mData.length())
            val firstModel = mData.getJSONObject(0)
            assertEquals(1_048_576, firstModel.getInt("context_length"))
            val efforts = firstModel.getJSONArray("reasoning_efforts")
            assertEquals(listOf("off", "low", "medium", "high", "xhigh"), (0 until efforts.length()).map { efforts.getString(it) })

            // 3. Anthropic /v1/messages (Claude Code SSE streaming with x-api-key!)
            val anthReq = JSONObject()
                .put("model", "claude-sonnet-4-5")
                .put("max_tokens", 128)
                .put("stream", true)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val (aCode, aSse) = http(port, "POST", "/v1/messages", mapOf("x-api-key" to token), anthReq)
            assertEquals(200, aCode)
            assertTrue(aSse.contains("event: message_start"))
            assertTrue(aSse.contains("Hello "))
            assertTrue(aSse.contains("event: message_stop"))

            // 4. OpenAI /v1/chat/completions (non-stream)
            val oaiReq = JSONObject()
                .put("model", "inkling2-mini")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val (cCode, cBody) = http(port, "POST", "/v1/chat/completions", mapOf("Authorization" to "Bearer $token"), oaiReq)
            assertEquals(200, cCode)
            assertEquals("Hello from phone!", JSONObject(cBody).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))

            // 5. TTS /v1/audio/speech + OCR /v1/ocr + RAG /v1/knowledge/search
            val (ttsCode, ttsBody) = http(port, "POST", "/v1/audio/speech", mapOf("Authorization" to "Bearer $token"), """{"input":"测试"}""")
            assertEquals(200, ttsCode)
            assertEquals("RIFFFAKEWAV", ttsBody)

            val fakeImg = Base64.getEncoder().encodeToString("PNG".toByteArray())
            val (ocrCode, ocrBody) = http(port, "POST", "/v1/ocr", mapOf("Authorization" to "Bearer $token"), """{"image_base64":"$fakeImg"}""")
            assertEquals(200, ocrCode)
            assertTrue(JSONObject(ocrBody).getString("text").contains("发票标题"))

            val (ragCode, ragBody) = http(port, "POST", "/v1/knowledge/search", mapOf("Authorization" to "Bearer $token"), """{"query":"offline"}""")
            assertEquals(200, ragCode)
            assertEquals(1, JSONObject(ragBody).getJSONArray("hits").length())

            // 6. Async Video job polling + artifact download
            val (vidCode, vidBody) = http(port, "POST", "/v1/videos/generations", mapOf("Authorization" to "Bearer $token"), """{"prompt":"sunset ocean"}""")
            assertEquals(202, vidCode)
            val jobId = JSONObject(vidBody).getString("id")
            var jobDone = false
            for (attempt in 0..20) {
                val (_, jBody) = http(port, "GET", "/v1/jobs/$jobId", mapOf("Authorization" to "Bearer $token"))
                if (JSONObject(jBody).getString("status") == "completed") {
                    jobDone = true
                    break
                }
                Thread.sleep(50)
            }
            assertTrue(jobDone)
            val (artCode, artBody) = http(port, "GET", "/v1/jobs/$jobId/artifact", mapOf("Authorization" to "Bearer $token"))
            assertEquals(200, artCode)
            assertEquals("WEBMVID", artBody)
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun streamingPrefillFailureReturnsCleanJson500WithoutCorruptingSse() {
        val tmpDir = createTempDir("local-api-err-test")
        val token = "omni-test-token-err"
        val server = LocalApiServer(FakeBackend(tmpDir, failChatWith = "simulated gpu shader failure"), tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0, allowLan = false, requireAuth = true, apiToken = token)).getOrThrow()
            val anthReq = JSONObject()
                .put("model", "claude-sonnet-4-5")
                .put("max_tokens", 64)
                .put("stream", true)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val (code, body) = http(port, "POST", "/v1/messages", mapOf("x-api-key" to token), anthReq)
            assertEquals(500, code)
            val errObj = JSONObject(body)
            assertEquals("error", errObj.getString("type"))
            assertTrue(errObj.getJSONObject("error").getString("message").contains("simulated gpu shader failure"))
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun defaultConfigAllowsPasswordlessAccessAndHotToggleEnforcesAuth() {
        val tmpDir = createTempDir("local-api-noauth-test")
        val token = "omni-optional-secret"
        val defaultCfg = LocalApiConfig(port = 0, apiToken = token)
        assertEquals(false, defaultCfg.requireAuth)
        val server = LocalApiServer(FakeBackend(tmpDir), tmpDir)
        try {
            val port = server.start(defaultCfg).getOrThrow()

            // Health reports auth_required=false
            val (hCode, hBody) = http(port, "GET", "/health")
            assertEquals(200, hCode)
            assertEquals(false, JSONObject(hBody).getBoolean("auth_required"))

            // /v1/models and /v1/chat/completions succeed with ZERO auth headers
            val (mCode, mBody) = http(port, "GET", "/v1/models")
            assertEquals(200, mCode)
            assertEquals(4, JSONObject(mBody).getJSONArray("data").length())

            val oaiReq = JSONObject()
                .put("model", "inkling2-mini")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val (cCode, cBody) = http(port, "POST", "/v1/chat/completions", emptyMap(), oaiReq)
            assertEquals(200, cCode)
            assertEquals("Hello from phone!", JSONObject(cBody).getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content"))

            // Dummy Authorization header (e.g. from OpenAI/Anthropic SDKs) is also accepted when passwordless
            val (dCode, _) = http(port, "GET", "/v1/models", mapOf("Authorization" to "Bearer local"))
            assertEquals(200, dCode)

            // Hot-toggle requireAuth=true enforces 401 without restarting socket
            server.updateRuntimeConfig(defaultCfg.copy(requireAuth = true))
            val (blockedCode, _) = http(port, "GET", "/v1/models")
            assertEquals(401, blockedCode)
            val (okCode, _) = http(port, "GET", "/v1/models", mapOf("Authorization" to "Bearer $token"))
            assertEquals(200, okCode)

            // Hot-toggle back to requireAuth=false immediately restores passwordless access
            server.updateRuntimeConfig(defaultCfg.copy(requireAuth = false))
            val (reopenCode, _) = http(port, "GET", "/v1/models")
            assertEquals(200, reopenCode)
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun forwardsFourTierReasoningEffortFromOpenAiAndAnthropicRequests() {
        val tmpDir = createTempDir("local-api-effort-test")
        val backend = FakeBackend(tmpDir)
        val server = LocalApiServer(backend, tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0)).getOrThrow()

            // OpenAI top-level reasoning_effort = "xhigh"
            val oaiXhigh = JSONObject()
                .put("model", "qwen4-35b-a3b")
                .put("reasoning_effort", "xhigh")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Solve")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/chat/completions", emptyMap(), oaiXhigh).first)
            assertEquals(ReasoningEffort.XHigh, backend.lastReasoningEffort)

            // OpenAI nested reasoning.effort = "low"
            val oaiLow = JSONObject()
                .put("model", "qwen4-35b-a3b")
                .put("reasoning", JSONObject().put("effort", "low"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/chat/completions", emptyMap(), oaiLow).first)
            assertEquals(ReasoningEffort.Low, backend.lastReasoningEffort)

            // Anthropic output_config.effort = "max" -> XHigh
            val anthMax = JSONObject()
                .put("model", "qwen4-35b-a3b")
                .put("max_tokens", 128)
                .put("output_config", JSONObject().put("effort", "max"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Prove")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/messages", emptyMap(), anthMax).first)
            assertEquals(ReasoningEffort.XHigh, backend.lastReasoningEffort)

            // Anthropic thinking.type = "disabled" overrides to Off
            val anthOff = JSONObject()
                .put("model", "qwen4-35b-a3b")
                .put("max_tokens", 128)
                .put("thinking", JSONObject().put("type", "disabled"))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/messages", emptyMap(), anthOff).first)
            assertEquals(ReasoningEffort.Off, backend.lastReasoningEffort)

            // Anthropic /v1/messages/count_tokens (used by Claude Code)
            val countReq = JSONObject()
                .put("model", "inkling2-mini[1M]")
                .put("system", "You are Claude Code.")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Draw a pelican riding a bicycle")))
                .toString()
            val (cntCode, cntBody) = http(port, "POST", "/v1/messages/count_tokens", emptyMap(), countReq)
            assertEquals(200, cntCode)
            assertTrue(JSONObject(cntBody).getInt("input_tokens") > 10)

            // Anthropic streaming with [1M] model suffix + tools + xhigh effort
            val anthTools = JSONObject()
                .put("model", "inkling2-mini[1M]")
                .put("max_tokens", 512)
                .put("stream", true)
                .put("output_config", JSONObject().put("effort", "xhigh"))
                .put("tools", JSONArray().put(JSONObject().put("name", "Write").put("input_schema", JSONObject().put("type", "object"))))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            val (tCode, tSse) = http(port, "POST", "/v1/messages", emptyMap(), anthTools)
            assertEquals(200, tCode)
            assertEquals(ReasoningEffort.XHigh, backend.lastReasoningEffort)
            assertTrue(tSse.contains("event: message_start"))
            assertTrue(tSse.contains("event: message_stop"))
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun streamsLiveAnthropicThinkingDeltasAndToolUseBlocks() {
        val tmpDir = createTempDir("local-api-think-sse")
        val backend = FakeBackend(
            workDir = tmpDir,
            customStreamChunks = listOf(
                "<think>\n",
                "Step 1: plan SVG coordinates. ",
                "Step 2: invoke Bash.</th",
                "ink>\n<tool_call>{\"name\":\"Bash\",\"arguments\":{\"command\":\"echo ok\"}}</tool_call>"
            ),
            customText = "<tool_call>{\"name\":\"Bash\",\"arguments\":{\"command\":\"echo ok\"}}</tool_call>",
            customReasoning = "Step 1: plan SVG coordinates. Step 2: invoke Bash."
        )
        val server = LocalApiServer(backend, tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0)).getOrThrow()
            val req = JSONObject()
                .put("model", "inkling2-mini[1M]")
                .put("max_tokens", 1024)
                .put("stream", true)
                .put("output_config", JSONObject().put("effort", "xhigh"))
                .put("tools", JSONArray().put(JSONObject().put("name", "Bash").put("input_schema", JSONObject().put("type", "object"))))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Run echo ok")))
                .toString()
            val (code, sse) = http(port, "POST", "/v1/messages", emptyMap(), req)
            assertEquals(200, code)
            assertTrue(sse.contains("\"type\":\"thinking\""))
            assertTrue(sse.contains("\"type\":\"thinking_delta\""))
            val joinedThinking = sse.lines()
                .filter { it.startsWith("data: ") }
                .mapNotNull { runCatching { JSONObject(it.removePrefix("data: ")) }.getOrNull() }
                .filter { it.optString("type") == "content_block_delta" && it.optJSONObject("delta")?.optString("type") == "thinking_delta" }
                .joinToString("") { it.getJSONObject("delta").getString("thinking") }
            assertEquals("Step 1: plan SVG coordinates. Step 2: invoke Bash.", joinedThinking)
            assertTrue(sse.contains("\"type\":\"signature_delta\""))
            assertTrue(sse.contains("\"type\":\"tool_use\""))
            assertTrue(sse.contains("\"name\":\"Bash\""))
            assertTrue(sse.contains("\"stop_reason\":\"tool_use\""))
            assertTrue(sse.contains("event: message_stop"))
            val joinedJson = sse.lines()
                .filter { it.startsWith("data: ") }
                .mapNotNull { runCatching { JSONObject(it.removePrefix("data: ")) }.getOrNull() }
                .filter { it.optString("type") == "content_block_delta" && it.optJSONObject("delta")?.optString("type") == "input_json_delta" }
                .joinToString("") { it.getJSONObject("delta").getString("partial_json") }
            assertEquals("echo ok", JSONObject(joinedJson).getString("command"))
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun streamsLiveQwenXmlToolCallWithHtmlQuotesIntoValidAnthropicInputJson() {
        val tmpDir = createTempDir("local-api-xml-tool-sse")
        val xmlChunks = listOf(
            "<think>\nPlan SVG.</think>\n<tool_",
            "call>\n<function=Bash>\n<parameter=command>\ncat <<'EOF' > pelican.html\n",
            "<svg viewBox=\"0 0 800 560\"><circle cx=\"50\" cy=\"50\" r=\"20\"/></svg>\nEOF\n",
            "</parameter>\n</function>\n</tool_call>"
        )
        val backend = FakeBackend(
            workDir = tmpDir,
            customStreamChunks = xmlChunks,
            customText = xmlChunks.joinToString("").substringAfter("</think>\n"),
            customReasoning = "Plan SVG."
        )
        val server = LocalApiServer(backend, tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0)).getOrThrow()
            val req = JSONObject()
                .put("model", "inkling2-mini[1M]")
                .put("max_tokens", 2048)
                .put("stream", true)
                .put("output_config", JSONObject().put("effort", "xhigh"))
                .put("tools", JSONArray().put(JSONObject().put("name", "Bash").put("input_schema", JSONObject().put("type", "object"))))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Write pelican.html")))
                .toString()
            val (code, sse) = http(port, "POST", "/v1/messages", emptyMap(), req)
            assertEquals(200, code)
            assertTrue(sse.contains("\"type\":\"thinking_delta\""))
            assertTrue(sse.contains("\"type\":\"tool_use\""))
            assertTrue(sse.contains("\"name\":\"Bash\""))
            assertTrue(sse.contains("\"stop_reason\":\"tool_use\""))
            val joinedJson = sse.lines()
                .filter { it.startsWith("data: ") }
                .mapNotNull { runCatching { JSONObject(it.removePrefix("data: ")) }.getOrNull() }
                .filter { it.optString("type") == "content_block_delta" && it.optJSONObject("delta")?.optString("type") == "input_json_delta" }
                .joinToString("") { it.getJSONObject("delta").getString("partial_json") }
            val parsedCmd = JSONObject(joinedJson).getString("command")
            assertTrue(parsedCmd.contains("viewBox=\"0 0 800 560\""))
            assertTrue(parsedCmd.contains("cat <<'EOF' > pelican.html"))
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun streamsBareQwenFunctionXmlWithoutToolCallWrapper() {
        val tmpDir = createTempDir("local-api-bare-fn-sse")
        val bareChunks = listOf(
            "<think>\nQuick plan.</think>\n<func",
            "tion=Bash>\n<parameter=command>\necho \"bare ok\"\n</parameter>\n</function>\n"
        )
        val backend = FakeBackend(
            workDir = tmpDir,
            customStreamChunks = bareChunks,
            customText = bareChunks.joinToString("").substringAfter("</think>\n"),
            customReasoning = "Quick plan."
        )
        val server = LocalApiServer(backend, tmpDir)
        try {
            val port = server.start(LocalApiConfig(port = 0)).getOrThrow()
            val req = JSONObject()
                .put("model", "inkling2-mini[1M]")
                .put("max_tokens", 1024)
                .put("stream", true)
                .put("output_config", JSONObject().put("effort", "xhigh"))
                .put("tools", JSONArray().put(JSONObject().put("name", "Bash").put("input_schema", JSONObject().put("type", "object"))))
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Echo")))
                .toString()
            val (code, sse) = http(port, "POST", "/v1/messages", emptyMap(), req)
            assertEquals(200, code)
            assertTrue(sse.contains("\"type\":\"tool_use\""))
            assertTrue(sse.contains("\"name\":\"Bash\""))
            assertTrue(sse.contains("\"stop_reason\":\"tool_use\""))
            val joinedJson = sse.lines()
                .filter { it.startsWith("data: ") }
                .mapNotNull { runCatching { JSONObject(it.removePrefix("data: ")) }.getOrNull() }
                .filter { it.optString("type") == "content_block_delta" && it.optJSONObject("delta")?.optString("type") == "input_json_delta" }
                .joinToString("") { it.getJSONObject("delta").getString("partial_json") }
            assertEquals("echo \"bare ok\"", JSONObject(joinedJson).getString("command"))
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun appliesDefaultReasoningEffortAndStreamsOpenAiReasoningAndToolCallsLive() {
        val tmpDir = createTempDir("local-api-openai-stream-reasoning")
        val streamChunks = listOf(
            "<think>\nStep 1: plan ",
            "pelican SVG.</th",
            "ink>\nHere is your drawing.\n<func",
            "tion=draw_svg>\n<parameter=title>\nPelican\n</parameter>\n</function>\n"
        )
        val backend = FakeBackend(
            workDir = tmpDir,
            customStreamChunks = streamChunks,
            customText = streamChunks.joinToString("").substringAfter("</think>\n"),
            customReasoning = "Step 1: plan pelican SVG."
        )
        val server = LocalApiServer(backend, tmpDir)
        try {
            val port = server.start(
                LocalApiConfig(port = 0, defaultReasoningEffort = ReasoningEffort.XHigh)
            ).getOrThrow()

            val (hCode, hBody) = http(port, "GET", "/health")
            assertEquals(200, hCode)
            assertEquals("xhigh", JSONObject(hBody).getString("default_reasoning_effort"))

            val req = JSONObject()
                .put("model", "inkling2-mini")
                .put("stream", true)
                .put(
                    "tools",
                    JSONArray().put(
                        JSONObject().put("type", "function").put(
                            "function",
                            JSONObject().put("name", "draw_svg").put("parameters", JSONObject().put("type", "object"))
                        )
                    )
                )
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Draw a pelican")))
                .toString()
            val (code, sse) = http(port, "POST", "/v1/chat/completions", emptyMap(), req)
            assertEquals(200, code)
            assertEquals(ReasoningEffort.XHigh, backend.lastReasoningEffort)
            val reasoningBuf = StringBuilder()
            val contentBuf = StringBuilder()
            val toolArgsBuf = StringBuilder()
            var seenToolName = ""
            var finishReason = ""
            sse.lines()
                .filter { it.startsWith("data: ") && !it.contains("[DONE]") }
                .mapNotNull { runCatching { JSONObject(it.removePrefix("data: ")) }.getOrNull() }
                .forEach { chunk ->
                    val choice = chunk.optJSONArray("choices")?.optJSONObject(0) ?: return@forEach
                    val delta = choice.optJSONObject("delta")
                    delta?.optString("reasoning_content")?.takeIf { it.isNotEmpty() }?.let(reasoningBuf::append)
                    delta?.optString("content")?.takeIf { it.isNotEmpty() }?.let(contentBuf::append)
                    val tcs = delta?.optJSONArray("tool_calls")
                    if (tcs != null && tcs.length() > 0) {
                        val fn = tcs.getJSONObject(0).optJSONObject("function")
                        fn?.optString("name")?.takeIf { it.isNotBlank() }?.let { seenToolName = it }
                        fn?.optString("arguments")?.let(toolArgsBuf::append)
                    }
                    choice.optString("finish_reason").takeIf { it.isNotBlank() && it != "null" }?.let { finishReason = it }
                }
            assertEquals("Step 1: plan pelican SVG.", reasoningBuf.toString())
            assertEquals("Here is your drawing.", contentBuf.toString().trim())
            assertEquals("draw_svg", seenToolName)
            assertEquals("Pelican", JSONObject(toolArgsBuf.toString()).getString("title"))
            assertEquals("tool_calls", finishReason)

            val medReq = JSONObject()
                .put("model", "inkling2-mini")
                .put("reasoning_effort", "medium")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/chat/completions", emptyMap(), medReq).first)
            assertEquals(ReasoningEffort.Medium, backend.lastReasoningEffort)

            val offReq = JSONObject()
                .put("model", "inkling2-mini")
                .put("reasoning_effort", "off")
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "Hi")))
                .toString()
            assertEquals(200, http(port, "POST", "/v1/chat/completions", emptyMap(), offReq).first)
            assertEquals(ReasoningEffort.Off, backend.lastReasoningEffort)
        } finally {
            server.stop()
            tmpDir.deleteRecursively()
        }
    }
}
