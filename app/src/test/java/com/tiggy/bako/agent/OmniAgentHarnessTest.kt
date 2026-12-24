package com.tiggy.bako.agent

import com.tiggy.bako.api.ParsedToolCall
import com.tiggy.bako.data.AsrFamily
import com.tiggy.bako.data.AsrRecord
import com.tiggy.bako.data.DecisionQuestion
import com.tiggy.bako.data.DecisionResult
import com.tiggy.bako.data.KnowledgeHit
import com.tiggy.bako.data.LlmChatArchive
import com.tiggy.bako.data.LlmChatSnapshot
import com.tiggy.bako.data.LlmConversation
import com.tiggy.bako.data.LlmMessage
import com.tiggy.bako.data.OcrRecord
import com.tiggy.bako.data.OcrTaskMode
import com.tiggy.bako.data.SpeechVoiceProfile
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.LocalApiModelInfo
import com.tiggy.bako.engine.ReasoningEffort
import com.tiggy.bako.engine.LocalArtifactOutput
import com.tiggy.bako.data.LlmUsage
import com.tiggy.bako.engine.LocalChatCompletionOutput
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OmniAgentHarnessTest {
    private class StubBackend(private val dir: File, private val turnOverride: ((Int, List<Pair<String, String>>) -> String)? = null) : LocalApiBackend {
        var chatTurn = 0

        override fun listReadyModels(): List<LocalApiModelInfo> = listOf(
            LocalApiModelInfo("moss_image", "MOSS-Image", "image", "sd"),
            LocalApiModelInfo("realesrgan_x4", "Real-ESRGAN 4×", "upscaler", "sd")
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
            chatTurn++
            val text = turnOverride?.invoke(chatTurn, messages) ?: if (chatTurn == 1) {
                """好的，先为您本地生图。<tool_call>{"name":"generate_image","arguments":{"prompt":"mountain lake at sunrise"}}</tool_call>"""
            } else {
                "图片已在手机本地生成完成！"
            }
            return LocalChatCompletionOutput("inkling2-mini", text, "", 20, 15,
                localUsage = LlmUsage(20, 15, prefillUs = 100_001L * chatTurn,
                    decodeUs = 1_000_007L * chatTurn, prefilledTokens = if (chatTurn == 1) 20 else 5))
        }

        override suspend fun embedTexts(requestedModelId: String, inputs: List<String>) = "emb" to listOf(floatArrayOf(1f))

        override suspend fun synthesizeSpeech(
            text: String, requestedModelId: String, voiceId: String, language: String,
            referenceAudioFile: File?, referenceText: String, voiceProfileId: String, onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val wav = File(dir, "speech.wav").apply { writeBytes("WAV".toByteArray()) }
            return LocalArtifactOutput(wav, "audio/wav", "ming3_tts", "已生成语音 (3.2s)")
        }

        override suspend fun transcribeAudio(audioFile: File, requestedModelId: String, language: String, onProgress: (String) -> Unit) =
            AsrRecord("a1", "a", audioFile.absolutePath, 1f, "sv", "SV", AsrFamily.SenseVoice, "zh", "hi")

        override suspend fun recognizeDocument(imageFile: File, mode: OcrTaskMode, requestedModelId: String, onProgress: (String) -> Unit) =
            OcrRecord("o1", "o", imageFile.absolutePath, mode, "ocr", "PaddleOCR", "# Result", 0.5f)

        override suspend fun generateImage(
            prompt: String, requestedModelId: String, width: Int, height: Int, steps: Int, seed: Long, onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val f = File(dir, "gen.png").apply { writeBytes("PNG".toByteArray()) }
            return LocalArtifactOutput(f, "image/png", "moss_image", "已生成 512×512 图像")
        }

        override suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(dir, "up4x.png").apply { writeBytes("PNG4X".toByteArray()) }
            return LocalArtifactOutput(f, "image/png", "realesrgan_x4", "已完成 4× 超分 (2048×2048)")
        }

        override suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(dir, "cut.png").apply { writeBytes("CUT".toByteArray()) }
            return LocalArtifactOutput(f, "image/png", "birefnet_lite", "已完成透明抠图")
        }

        override suspend fun generateMusic(style: String, lyrics: String, title: String, durationSec: Int, bpm: Int, requestedModelId: String, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(dir, "m.wav").apply { writeBytes("M".toByteArray()) }
            return LocalArtifactOutput(f, "audio/wav", "yue2_music", "30s")
        }

        override suspend fun generateVideo(prompt: String, inputImageFile: File?, width: Int, height: Int, numFrames: Int, steps: Int, requestedModelId: String, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(dir, "v.webm").apply { writeBytes("V".toByteArray()) }
            return LocalArtifactOutput(f, "video/webm", "wan22_video", "17f")
        }

        override suspend fun runDecision(stateText: String, questions: List<DecisionQuestion>, requestedModelId: String) =
            "elephant-1" to DecisionResult(emptyList(), 0, 0L, 0L)

        override suspend fun searchKnowledgeBases(query: String, knowledgeBaseId: String?, topK: Int): List<KnowledgeHit> = emptyList()
        override fun cancelCurrent() = Unit
        override suspend fun unloadAll() = Unit
    }

    @Test
    fun externalProfileRejectsInsecureHttpUrl() {
        val insecure = ExternalLlmProfile(
            name = "Insecure",
            protocol = ExternalApiProtocol.OpenAiCompatible,
            baseUrl = "http://example.com/v1",
            modelName = "gpt-4o"
        )
        assertThrows(IllegalArgumentException::class.java) { insecure.validate() }
    }

    @Test
    fun localBrainOrchestratesLocalImageToolAndAttachesArtifact() = runBlocking {
        val dir = Files.createTempDirectory("agent-local-test").toFile()
        try {
            val stub = StubBackend(dir)
            val harness = OmniAgentHarness(stub)
            val res = harness.run(
                brain = AgentBrain.LocalModel("inkling2-mini"),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "画一张日出湖泊")
            )
            // Single-deliverable local media request delivers the artifact directly without wasting a 2nd LLM round.
            assertEquals(1, stub.chatTurn)
            assertEquals("", res.finalText)
            assertEquals(1, res.traces.size)
            assertEquals("generate_image", res.traces.single().toolName)
            assertEquals("success", res.traces.single().status)
            assertEquals(1, res.artifacts.size)
            assertEquals(AgentArtifactKind.Image, res.artifacts.single().kind)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun localBrainContinuesSecondRoundWhenChainedMediaTaskRequested() = runBlocking {
        val dir = Files.createTempDirectory("agent-local-chain-test").toFile()
        try {
            val stub = StubBackend(dir)
            val harness = OmniAgentHarness(stub)
            val res = harness.run(
                brain = AgentBrain.LocalModel("inkling2-mini"),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "画一张日出湖泊然后再总结亮点")
            )
            assertEquals(2, stub.chatTurn)
            assertEquals(LlmUsage(40, 30, prefillUs = 300_003, decodeUs = 3_000_021, prefilledTokens = 25), res.usage)
            assertEquals("图片已在手机本地生成完成！", res.finalText)
            assertEquals(1, res.artifacts.size)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sanitizeStreamingProseStripsAllToolCallAndBareFunctionMarkers() {
        assertEquals("马上处理", OmniAgentHarness.sanitizeStreamingProse("马上处理\n<tool_call><function=generate_image>"))
        assertEquals("马上处理", OmniAgentHarness.sanitizeStreamingProse("马上处理 <tool_cal"))
        assertEquals("马上处理", OmniAgentHarness.sanitizeStreamingProse("马上处理\nfunction=generate_image><parameter=prompt>cat"))
        assertEquals("", OmniAgentHarness.sanitizeStreamingProse("functio"))
        assertEquals("正常文本", OmniAgentHarness.sanitizeStreamingProse("正常文本"))
    }

    @Test
    fun externalCloudBrainChainsGenerateImageAndUpscaleLocally() = runBlocking {
        val dir = Files.createTempDirectory("agent-ext-test").toFile()
        try {
            var extTurn = 0
            val harness = OmniAgentHarness(
                backend = StubBackend(dir),
                externalTurnInvoker = { _, _, _, _, _, _, _ ->
                    extTurn++
                    when (extTurn) {
                        1 -> AgentBrainTurnResult(
                            text = "",
                            toolCalls = listOf(ParsedToolCall("t1", "generate_image", JSONObject().put("prompt", "cyberpunk fox")))
                        )
                        2 -> AgentBrainTurnResult(
                            text = "",
                            toolCalls = listOf(ParsedToolCall("t2", "upscale_image", JSONObject()))
                        )
                        else -> AgentBrainTurnResult(
                            text = "已通过本机生图并完成 4× 超分放大。",
                            toolCalls = emptyList()
                        )
                    }
                }
            )
            val profile = ExternalLlmProfile(
                name = "Claude",
                protocol = ExternalApiProtocol.Anthropic,
                baseUrl = "https://api.anthropic.com/v1",
                modelName = "claude-sonnet-4-5"
            )
            val res = harness.run(
                brain = AgentBrain.ExternalHttps(profile, "sk-test-key"),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "画一只狐狸并4倍超分")
            )
            assertEquals(2, res.traces.size)
            assertEquals(listOf("generate_image", "upscale_image"), res.traces.map { it.toolName })
            assertEquals(2, res.artifacts.size)
            assertTrue(res.finalText.contains("4× 超分"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun externalBrainCannotInspectGuiEvenIfItFabricatesToolCall() = runBlocking {
        val dir = Files.createTempDirectory("agent-gui-privacy-test").toFile()
        try {
            var extTurn = 0
            var guiCalls = 0
            var approvals = 0
            val controller = object : AgentAppController {
                override fun inspectSettings() = ""
                override fun updateSettings(args: JSONObject) = AgentToolOutcome("")
                override fun listDownloadableModels() = ""
                override fun startModelDownload(modelId: String) = AgentToolOutcome("")
                override fun prepareDiagnosticsReport(errorSummary: String, category: String) = AgentToolOutcome("")
                override fun guiInspectScreen(maxNodes: Int): AgentToolOutcome { guiCalls++; return AgentToolOutcome("unexpected-data") }
            }
            val harness = OmniAgentHarness(
                backend = StubBackend(dir),
                externalTurnInvoker = { _, _, _, _, tools, _, _ ->
                    assertTrue(tools.none { OmniAgentTools.isGuiTool(it.name) })
                    if (++extTurn == 1) AgentBrainTurnResult(text = "",
                        toolCalls = listOf(ParsedToolCall("fake-gui", "gui_inspect_screen", JSONObject())))
                    else AgentBrainTurnResult(text = "Done", toolCalls = emptyList())
                })
            val profile = ExternalLlmProfile(name = "External", protocol = ExternalApiProtocol.Anthropic,
                baseUrl = "https://example.com/v1", modelName = "test")
            val result = harness.run(brain = AgentBrain.ExternalHttps(profile, "test"), systemPrompt = "Test",
                conversationTurns = listOf("user" to "Inspect screen"), appController = controller,
                onApprovalRequired = { approvals++; true })
            assertEquals(0, guiCalls)
            assertEquals(0, approvals)
            assertEquals("denied", result.traces.single().status)
            val direct = OmniAgentTools.execute(StubBackend(dir), ParsedToolCall("direct-gui", "gui_inspect_screen", JSONObject()),
                contextImagePath = null, appController = controller)
            assertTrue(direct.isError)
            assertEquals(0, guiCalls)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun chatArchivePersistsAgentTracesAndArtifactsBackwardCompatibly() {
        val msg = LlmMessage(
            id = "m1",
            role = "assistant",
            content = "已生成语音",
            toolTraces = listOf(AgentToolTrace("synthesize_speech", "{\"text\":\"hi\"}", "success", "3.2s", 420L)),
            artifacts = listOf(AgentArtifact(AgentArtifactKind.Audio, "/tmp/a.wav", "audio/wav", "hi", "3.2s"))
        )
        val conv = LlmConversation("c1", "Agent 测试", "inkling2-mini", messages = listOf(msg))
        val restored = LlmChatArchive.parse(LlmChatArchive.serialize(LlmChatSnapshot(listOf(conv), "c1")))
        val restoredMsg = restored.conversations.single().messages.single()
        assertEquals(1, restoredMsg.toolTraces.size)
        assertEquals("synthesize_speech", restoredMsg.toolTraces.single().toolName)
        assertEquals(1, restoredMsg.artifacts.size)
        assertEquals(AgentArtifactKind.Audio, restoredMsg.artifacts.single().kind)
    }

    @Test
    fun multiTurnReasoningTimelineOrdersThinkingAfterFailedAndSucceededToolCalls() = runBlocking {
        val dir = Files.createTempDirectory("agent-timeline-test").toFile()
        try {
            var extTurn = 0
            val harness = OmniAgentHarness(
                backend = StubBackend(dir),
                externalTurnInvoker = { _, _, _, _, _, _, _ ->
                    extTurn++
                    when (extTurn) {
                        1 -> AgentBrainTurnResult(
                            text = "我先查一下情况。",
                            reasoning = "Round 1 thinking before tool",
                            toolCalls = listOf(ParsedToolCall("t1", "transcribe_audio", JSONObject().put("audio_path", "/nonexistent/missing.wav")))
                        )
                        2 -> AgentBrainTurnResult(
                            text = "刚才文件不存在，我再生成一张图。",
                            reasoning = "Round 2 thinking after tool error",
                            toolCalls = listOf(ParsedToolCall("t2", "generate_image", JSONObject().put("prompt", "calm sea")))
                        )
                        else -> AgentBrainTurnResult(
                            text = "已完成全部处理。",
                            reasoning = "Round 3 thinking after tool success",
                            toolCalls = emptyList()
                        )
                    }
                }
            )
            val profile = ExternalLlmProfile(name = "Test", protocol = ExternalApiProtocol.Anthropic, baseUrl = "https://api.anthropic.com/v1", modelName = "claude-sonnet-4-5")
            val res = harness.run(brain = AgentBrain.ExternalHttps(profile, "sk-test"), systemPrompt = "Test", conversationTurns = listOf("user" to "测试多轮思考顺序"))

            // Timeline must keep exact chronological order: R1 -> Text1 -> Tool1(error) -> R2 -> Text2 -> Tool2(success) -> R3 -> FinalText
            assertEquals(
                listOf(
                    AgentTimelineKind.Reasoning,
                    AgentTimelineKind.Text,
                    AgentTimelineKind.ToolCall,
                    AgentTimelineKind.Reasoning,
                    AgentTimelineKind.Text,
                    AgentTimelineKind.ToolCall,
                    AgentTimelineKind.Reasoning,
                    AgentTimelineKind.Text
                ),
                res.timeline.map { it.kind }
            )
            assertEquals("Round 1 thinking before tool", res.timeline[0].text)
            assertEquals("error", res.timeline[2].trace?.status)
            assertEquals("Round 2 thinking after tool error", res.timeline[3].text)
            assertEquals("success", res.timeline[5].trace?.status)
            assertEquals("Round 3 thinking after tool success", res.timeline[6].text)
            assertEquals("已完成全部处理。", res.timeline[7].text)

            // Verify JSON persistence round-trip preserves exact timeline ordering
            val msg = LlmMessage(id = "m-tl", role = "assistant", content = res.finalText, reasoning = res.reasoning, toolTraces = res.traces, artifacts = res.artifacts, timeline = res.timeline)
            val restored = LlmChatArchive.parse(LlmChatArchive.serialize(LlmChatSnapshot(listOf(LlmConversation("c-tl", "TL", "nanbeige4.3-3b", messages = listOf(msg))), "c-tl")))
            val restoredTimeline = restored.conversations.single().messages.single().timeline
            assertEquals(res.timeline.size, restoredTimeline.size)
            assertEquals(res.timeline.map { it.kind }, restoredTimeline.map { it.kind })
            assertEquals("Round 2 thinking after tool error", restoredTimeline[3].text)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun appControlToolsUpdateSettingsQueueApprovedDownloadAndPrepareDiagnostics() = runBlocking {
        val dir = Files.createTempDirectory("agent-appctrl-test").toFile()
        try {
            val updates = mutableListOf<String>()
            val downloads = mutableListOf<String>()
            val fakeController = object : AgentAppController {
                override fun inspectSettings() = "ocr_backend=auto"
                override fun updateSettings(args: JSONObject): AgentToolOutcome {
                    updates += args.optString("ocr_backend")
                    return AgentToolOutcome("Updated ocr_backend=${args.optString("ocr_backend")}")
                }
                override fun listDownloadableModels() = "nanbeige4.3-3b ready=false"
                override fun startModelDownload(modelId: String): AgentToolOutcome {
                    downloads += modelId
                    return AgentToolOutcome("Queued $modelId")
                }
                override fun prepareDiagnosticsReport(errorSummary: String, category: String) =
                    AgentToolOutcome("Prepared redacted diagnostics for $category: $errorSummary")
            }
            var turn = 0
            val approvals = mutableListOf<String>()
            val harness = OmniAgentHarness(
                backend = StubBackend(dir),
                externalTurnInvoker = { _, _, _, _, _, _, _ ->
                    turn++
                    when (turn) {
                        1 -> AgentBrainTurnResult(
                            text = "",
                            toolCalls = listOf(
                                ParsedToolCall("c1", "update_app_settings", JSONObject().put("ocr_backend", "cpu")),
                                ParsedToolCall("c2", "download_model", JSONObject().put("model_id", "nanbeige4.3-3b")),
                                ParsedToolCall("c3", "prepare_diagnostics_report", JSONObject().put("error_summary", "vk::DeviceLostError").put("category", "ocr"))
                            )
                        )
                        else -> AgentBrainTurnResult(text = "已将扫描切到 CPU、排队下载 Nanbeige4.3-3B，并生成脱敏诊断包。", toolCalls = emptyList())
                    }
                }
            )
            val profile = ExternalLlmProfile(name = "Test", protocol = ExternalApiProtocol.Anthropic, baseUrl = "https://api.anthropic.com/v1", modelName = "claude-sonnet-4-5")
            val res = harness.run(
                brain = AgentBrain.ExternalHttps(profile, "sk-test"),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "帮我切 OCR 到 CPU，下载 nanbeige 并准备脱敏日志"),
                appController = fakeController,
                onApprovalRequired = { req -> approvals += req.toolName; true }
            )
            assertEquals(listOf("cpu"), updates)
            assertEquals(listOf("nanbeige4.3-3b"), downloads)
            assertEquals(listOf("download_model"), approvals)
            assertTrue(res.traces.all { it.status == "success" })
        } finally {
            dir.deleteRecursively()
        }
    }
    @Test
    fun guiIsolationPersistsAcrossJsonAndLegacyTraceMigration() {
        val ordinary = LlmConversation("ordinary", "Ordinary", "inkling2-mini")
        assertTrue(ordinary.permitsCompute(true))
        val locked = LlmConversation.fromJson(ordinary.copy(guiLocalOnly = true).toJson())
        assertTrue(locked.guiLocalOnly)
        assertTrue(locked.permitsCompute(false))
        assertTrue(!locked.copy(messages = emptyList()).permitsCompute(true))
        val legacy = ordinary.copy(messages = listOf(LlmMessage("msg", "assistant", "Local observation",
            toolTraces = listOf(AgentToolTrace("gui_inspect_screen", "{}", "success"))))).toJson()
        legacy.remove("guiLocalOnly")
        val migrated = LlmConversation.fromJson(legacy)
        assertTrue(migrated.guiLocalOnly)
        assertTrue(!migrated.copy(messages = emptyList()).permitsCompute(true))
    }

    @Test
    fun isolatedHistoryRejectsExternalBrainBeforeInvocation() = runBlocking {
        val dir = Files.createTempDirectory("agent-gui-local-brain").toFile()
        try {
            var remoteCalls = 0
            val harness = OmniAgentHarness(backend = StubBackend(dir),
                externalTurnInvoker = { _, _, _, _, _, _, _ ->
                    remoteCalls++
                    AgentBrainTurnResult(text = "unexpected", toolCalls = emptyList())
                })
            val profile = ExternalLlmProfile(name = "External", protocol = ExternalApiProtocol.Anthropic,
                baseUrl = "https://example.com/v1", modelName = "test")
            val failure = runCatching {
                harness.run(brain = AgentBrain.ExternalHttps(profile, "test"), systemPrompt = "Test",
                    conversationTurns = listOf("user" to "Local observation"), guiLocalOnly = true)
            }.exceptionOrNull()
            assertTrue(failure is IllegalArgumentException)
            assertEquals(0, remoteCalls)
        } finally { dir.deleteRecursively() }
    }

    @Test
    fun isolatedHarnessRejectsHallucinatedRemoteAndMcpCalls() = runBlocking {
        val dir = Files.createTempDirectory("agent-gui-local-tools").toFile()
        try {
            var remoteCodingCalls = 0
            var mcpCalls = 0
            var approvals = 0
            val controller = object : AgentAppController {
                override fun inspectSettings() = ""
                override fun updateSettings(args: JSONObject) = AgentToolOutcome("")
                override fun listDownloadableModels() = ""
                override fun startModelDownload(modelId: String) = AgentToolOutcome("")
                override fun prepareDiagnosticsReport(errorSummary: String, category: String) = AgentToolOutcome("")
                override suspend fun invokeRemoteCodingTask(prompt: String, cwd: String): AgentToolOutcome {
                    remoteCodingCalls++
                    return AgentToolOutcome("unexpected")
                }
            }
            val mcp = ExternalMcpBoundTool("external_fake", "fake", ExternalMcpServerConfig("fake", "Fake",
                "https://example.com/mcp"), "", com.tiggy.bako.api.ParsedToolSpec("external_fake", "Never expose this", JSONObject()))
            val backend = StubBackend(dir) { turn, messages ->
                if (turn == 1) {
                    val prompt = messages.joinToString("\n") { it.second }
                    assertTrue(!prompt.contains("remote_coding_exec"))
                    assertTrue(!prompt.contains("external_fake"))
                    """<tool_call>{"name":"remote_coding_exec","arguments":{"prompt":"never send"}}</tool_call><tool_call>{"name":"external_fake","arguments":{}}</tool_call>"""
                } else {
                    val feedback = messages.joinToString("\n") { it.second }
                    assertTrue(feedback.contains("[Tool Result (remote_coding_exec)]"))
                    assertTrue(feedback.contains("[Tool Result (external_fake)]"))
                    assertTrue(feedback.contains("Tool denied in this local-only privacy session."))
                    assertTrue(!feedback.contains("never send"))
                    "Done"
                }
            }
            val result = OmniAgentHarness(backend = backend, mcpToolInvoker = { _, _ ->
                mcpCalls++
                AgentToolOutcome("unexpected MCP call")
            }).run(brain = AgentBrain.LocalModel("inkling2-mini"),
                systemPrompt = "Test", conversationTurns = listOf("user" to "Local observation"),
                workspaceDir = dir, externalMcpTools = listOf(mcp), appController = controller, guiLocalOnly = true,
                onApprovalRequired = { approvals++; true })
            assertEquals(2, backend.chatTurn)
            assertEquals(0, remoteCodingCalls)
            assertEquals(0, mcpCalls)
            assertEquals(0, approvals)
            assertEquals("Done", result.finalText)
            assertEquals(setOf("remote_coding_exec", "external_fake"), result.traces.map { it.toolName }.toSet())
            assertTrue(result.traces.all { it.status == "denied" && it.argumentsSummary.isEmpty() })
        } finally { dir.deleteRecursively() }
    }

}
