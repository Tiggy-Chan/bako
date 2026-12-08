package com.tiggy.bako.agent

import com.tiggy.bako.api.LocalApiConfig
import com.tiggy.bako.api.LocalApiServer
import com.tiggy.bako.api.ParsedToolCall
import com.tiggy.bako.api.ParsedToolSpec
import com.tiggy.bako.data.AsrFamily
import com.tiggy.bako.data.AsrRecord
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
import com.tiggy.bako.engine.ReasoningEffort
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.nio.file.Files

class ExternalLlmProviderTest {

    @Test
    fun anthropicPayloadCoalescesParallelToolResultsAndPassesThinkingBudget() {
        val profile = ExternalLlmProfile(
            id = "anth",
            name = "Claude",
            protocol = ExternalApiProtocol.Anthropic,
            baseUrl = "https://api.anthropic.com/v1",
            modelName = "claude-sonnet-4-5"
        )
        val history = listOf(
            AgentBrainTurnMessage(role = "user", text = "List and read"),
            AgentBrainTurnMessage(
                role = "assistant",
                text = "Checking files",
                reasoning = "Need to inspect workspace first",
                thinkingSignature = "sig_abc123",
                toolCalls = listOf(
                    ParsedToolCall("toolu_1", "list_files", JSONObject()),
                    ParsedToolCall("toolu_2", "read_file", JSONObject().put("path", "index.html"))
                )
            ),
            AgentBrainTurnMessage(role = "tool", text = "index.html", toolCallId = "toolu_1", toolName = "list_files"),
            AgentBrainTurnMessage(role = "tool", text = "File missing", toolCallId = "toolu_2", toolName = "read_file", isError = true)
        )
        val payload = ExternalLlmClient.buildAnthropicPayload(
            profile = profile,
            systemPrompt = "You are Bako.",
            history = history,
            tools = OmniAgentTools.WorkspaceToolSpecs,
            maxTokens = 2048,
            temperature = 0.5f,
            reasoningEffort = ReasoningEffort.Medium,
            stream = true
        )

        assertEquals(true, payload.getBoolean("stream"))
        assertFalse("temperature must be omitted when Anthropic thinking is enabled", payload.has("temperature"))
        assertEquals("enabled", payload.getJSONObject("thinking").getString("type"))
        assertEquals(6144, payload.getJSONObject("thinking").getInt("budget_tokens"))
        assertTrue(payload.getInt("max_tokens") >= 6144 + 4096)

        val msgs = payload.getJSONArray("messages")
        // 3 messages total (user, assistant, coalesced single user with 2 tool_result blocks)
        assertEquals(3, msgs.length())
        val assistantBlocks = msgs.getJSONObject(1).getJSONArray("content")
        assertEquals("thinking", assistantBlocks.getJSONObject(0).getString("type"))
        assertEquals("sig_abc123", assistantBlocks.getJSONObject(0).getString("signature"))
        val coalescedToolUser = msgs.getJSONObject(2)
        assertEquals("user", coalescedToolUser.getString("role"))
        val trBlocks = coalescedToolUser.getJSONArray("content")
        assertEquals(2, trBlocks.length())
        assertEquals("tool_result", trBlocks.getJSONObject(0).getString("type"))
        assertEquals("toolu_1", trBlocks.getJSONObject(0).getString("tool_use_id"))
        assertEquals(true, trBlocks.getJSONObject(1).getBoolean("is_error"))
    }

    @Test
    fun anthropicSseStreamsThinkingSignatureTextAndToolCallIncrementally() {
        val sse = """
            event: message_start
            data: {"type":"message_start","message":{"usage":{"input_tokens":42}}}

            event: content_block_start
            data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"Plan: "}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"write HTML"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"signature_delta","signature":"sig_xyz"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":0}

            event: content_block_start
            data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"Creating "}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"page."}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":1}

            event: content_block_start
            data: {"type":"content_block_start","index":2,"content_block":{"type":"tool_use","id":"toolu_99","name":"write_file","input":{}}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"{\"path\":\"demo.html\","}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":2,"delta":{"type":"input_json_delta","partial_json":"\"content\":\"<h1>Hi</h1>\"}"}}

            event: content_block_stop
            data: {"type":"content_block_stop","index":2}

            event: message_delta
            data: {"type":"message_delta","usage":{"output_tokens":31}}
        """.trimIndent()

        val textDeltas = mutableListOf<String>()
        val reasonDeltas = mutableListOf<String>()
        val result = ExternalLlmClient.parseAnthropicSse(
            BufferedReader(StringReader(sse)),
            onTextDelta = textDeltas::add,
            onReasoningDelta = reasonDeltas::add
        )
        assertEquals(listOf("Plan: ", "write HTML"), reasonDeltas)
        assertEquals(listOf("Creating ", "page."), textDeltas)
        assertEquals("Plan: write HTML", result.reasoning)
        assertEquals("sig_xyz", result.thinkingSignature)
        assertEquals("Creating page.", result.text)
        assertEquals(42, result.inputTokens)
        assertEquals(31, result.outputTokens)
        assertEquals(1, result.toolCalls.size)
        assertEquals("write_file", result.toolCalls[0].name)
        assertEquals("demo.html", result.toolCalls[0].arguments.getString("path"))
    }

    @Test
    fun openAiPayloadAndSseHandleReasoningModelsAndStreamingToolCalls() {
        val profile = ExternalLlmProfile(
            id = "oai",
            name = "OpenAI",
            protocol = ExternalApiProtocol.OpenAiCompatible,
            baseUrl = "https://api.openai.com/v1",
            modelName = "gpt-5"
        )
        val payload = ExternalLlmClient.buildOpenAiPayload(
            profile = profile,
            systemPrompt = "System",
            history = listOf(AgentBrainTurnMessage("user", "Build SVG")),
            tools = listOf(ParsedToolSpec("write_file", "write", JSONObject().put("type", "object"))),
            maxTokens = 4096,
            temperature = 0.4f,
            reasoningEffort = ReasoningEffort.High,
            stream = true
        )
        assertTrue(payload.has("max_completion_tokens"))
        assertFalse(payload.has("max_tokens"))
        assertEquals("high", payload.getString("reasoning_effort"))

        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"Step 1"}}]}
            data: {"choices":[{"delta":{"content":"Done."}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call_1","function":{"name":"write_file","arguments":"{\"path\":\"a.svg\""}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":",\"content\":\"<svg/>\"}"}}]}}]}
            data: {"choices":[],"usage":{"prompt_tokens":15,"completion_tokens":20}}
            data: [DONE]
        """.trimIndent()
        val parsed = ExternalLlmClient.parseOpenAiSse(BufferedReader(StringReader(sse)))
        assertEquals("Step 1", parsed.reasoning)
        assertEquals("Done.", parsed.text)
        assertEquals(1, parsed.toolCalls.size)
        assertEquals("a.svg", parsed.toolCalls[0].arguments.getString("path"))
        assertEquals(15, parsed.inputTokens)
        assertEquals(20, parsed.outputTokens)
    }

    @Test
    fun geminiPayloadCoalescesFunctionResponsesAndSseSeparatesThoughts() {
        val history = listOf(
            AgentBrainTurnMessage("user", "Analyze"),
            AgentBrainTurnMessage(
                role = "assistant",
                thinkingSignature = "gem_sig_1",
                toolCalls = listOf(
                    ParsedToolCall("g1", "list_files", JSONObject()),
                    ParsedToolCall("g2", "grep_search", JSONObject().put("pattern", "TODO"))
                )
            ),
            AgentBrainTurnMessage("tool", text = "a.kt", toolCallId = "g1", toolName = "list_files"),
            AgentBrainTurnMessage("tool", text = "a.kt:1: TODO", toolCallId = "g2", toolName = "grep_search")
        )
        val payload = ExternalLlmClient.buildGeminiPayload(
            systemPrompt = "System",
            history = history,
            tools = emptyList(),
            maxTokens = 2048,
            temperature = 0.5f,
            reasoningEffort = ReasoningEffort.Low
        )
        assertEquals(2048, payload.getJSONObject("generationConfig").getJSONObject("thinkingConfig").getInt("thinkingBudget"))
        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals(2, contents.getJSONObject(2).getJSONArray("parts").length())

        val sse = """
            data: {"candidates":[{"content":{"parts":[{"text":"Thinking silently...","thought":true,"thoughtSignature":"sig_g"}]}}]}
            data: {"candidates":[{"content":{"parts":[{"text":"Final answer."}]}}],"usageMetadata":{"promptTokenCount":10,"candidatesTokenCount":5}}
        """.trimIndent()
        val parsed = ExternalLlmClient.parseGeminiSse(BufferedReader(StringReader(sse)))
        assertEquals("Thinking silently...", parsed.reasoning)
        assertEquals("Final answer.", parsed.text)
        assertEquals("sig_g", parsed.thinkingSignature)
    }

    @Test
    fun skillLoaderDiscoversFrontmatterAndHarnessSupportsApprovalAndExternalMcp() = runBlocking {
        val tmp = Files.createTempDirectory("bako-m2-harness").toFile()
        val wsDir = File(tmp, "ws").apply { mkdirs() }
        val remoteWsDir = File(tmp, "remote-ws").apply { mkdirs() }
        val skillDir = File(wsDir, ".skills/web-polish").apply { mkdirs() }
        File(skillDir, "SKILL.md").writeText(
            """
            ---
            name: web-polish
            description: Build crisp offline single-file HTML demos.
            ---
            # Web Polish
            Always write clean semantic HTML with inline CSS.
            """.trimIndent()
        )
        val discovered = AgentSkillLoader.discoverSkills(wsDir)
        assertEquals(1, discovered.size)
        assertEquals("web-polish", discovered[0].name)
        assertTrue(discovered[0].body.contains("Always write clean semantic HTML"))

        // Spin up our own LocalApiServer as a real Streamable HTTP MCP server and connect ExternalMcpClient to it!
        val stubBackend = object : LocalApiBackend {
            override fun listReadyModels(): List<LocalApiModelInfo> = listOf(
                LocalApiModelInfo("demo-chat", "Demo", "chat", "llama.cpp")
            )
            override fun listSavedVoiceProfiles(): List<SpeechVoiceProfile> = emptyList()
            override suspend fun chatCompletion(
                requestedModelId: String, messages: List<Pair<String, String>>, imagePaths: List<String>,
                maxTokens: Int, contextTokens: Int, temperature: Float, topP: Float, repeatPenalty: Float,
                thinking: Boolean, reasoningEffort: ReasoningEffort, thinkingBudgetTokens: Int, onDelta: (String) -> Boolean
            ): LocalChatCompletionOutput = LocalChatCompletionOutput("demo-chat", "ok", "", 1, 1)
            override suspend fun embedTexts(requestedModelId: String, inputs: List<String>) = "emb" to emptyList<FloatArray>()
            override suspend fun synthesizeSpeech(text: String, requestedModelId: String, voiceId: String, language: String, referenceAudioFile: File?, referenceText: String, voiceProfileId: String, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun transcribeAudio(audioFile: File, requestedModelId: String, language: String, onProgress: (String) -> Unit): AsrRecord = AsrRecord(id = "1", title = "t", audioPath = "", durationSec = 1f, modelId = "m", modelName = "m", family = AsrFamily.SenseVoice, language = "auto", text = "", elapsedSec = 0.1f)
            override suspend fun recognizeDocument(imageFile: File, mode: OcrTaskMode, requestedModelId: String, onProgress: (String) -> Unit): OcrRecord = error("unused")
            override suspend fun generateImage(prompt: String, requestedModelId: String, width: Int, height: Int, steps: Int, seed: Long, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun generateMusic(style: String, lyrics: String, title: String, durationSec: Int, bpm: Int, requestedModelId: String, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun generateVideo(prompt: String, inputImageFile: File?, width: Int, height: Int, numFrames: Int, steps: Int, requestedModelId: String, onProgress: (String) -> Unit): LocalArtifactOutput = error("unused")
            override suspend fun runDecision(stateText: String, questions: List<DecisionQuestion>, requestedModelId: String): Pair<String, DecisionResult> = error("unused")
            override suspend fun searchKnowledgeBases(query: String, knowledgeBaseId: String?, topK: Int): List<KnowledgeHit> = emptyList()
            override fun cancelCurrent() = Unit
            override suspend fun unloadAll() = Unit
        }
        val mcpServer = LocalApiServer(stubBackend, tmp, workspaceDirProvider = { remoteWsDir })
        try {
            val port = mcpServer.start(LocalApiConfig(port = 0, requireAuth = false)).getOrThrow()
            val cfg = ExternalMcpServerConfig("local-self", "SelfMCP", "http://127.0.0.1:$port/mcp")
            val boundTools = ExternalMcpClient.discoverTools(cfg)
            assertTrue(boundTools.any { it.qualifiedName == "mcp__selfmcp__list_local_capabilities" })

            // Drive OmniAgentHarness: step 0 reads skill + writes HTML + attempts delete_file (declined by approval gate) + calls external MCP
            var step = 0
            val approvalLog = mutableListOf<String>()
            val harness = OmniAgentHarness(
                backend = stubBackend,
                streamingExternalInvoker = { _, _, _, hist, _, _, _, _, onTxt, onReason ->
                    when (step++) {
                        0 -> {
                            onReason("Checking skill and creating page")
                            AgentBrainTurnResult(
                                text = "",
                                reasoning = "Checking skill and creating page",
                                toolCalls = listOf(
                                    ParsedToolCall("t1", "read_skill", JSONObject().put("name", "web-polish")),
                                    ParsedToolCall("t2", "write_file", JSONObject().put("path", "index.html").put("content", "<h1>Hello</h1>\n")),
                                    ParsedToolCall("t3", "delete_file", JSONObject().put("path", "index.html")),
                                    ParsedToolCall("t4", "mcp__selfmcp__list_local_capabilities", JSONObject())
                                )
                            )
                        }
                        else -> {
                            // Verify decline observation was passed back
                            assertTrue(hist.any { it.role == "tool" && it.toolName == "delete_file" && it.isError })
                            onTxt("Page created and kept safe.")
                            AgentBrainTurnResult(text = "Page created and kept safe.", toolCalls = emptyList())
                        }
                    }
                }
            )
            val result = harness.run(
                brain = AgentBrain.ExternalHttps(
                    profile = ExternalLlmProfile("p", "Test", ExternalApiProtocol.Anthropic, "https://example.com/v1", "claude"),
                    apiKey = "sk-test",
                    reasoningEffort = ReasoningEffort.Medium
                ),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "Build index.html"),
                workspaceDir = wsDir,
                skills = discovered,
                externalMcpTools = boundTools,
                onApprovalRequired = { req ->
                    approvalLog += req.toolName
                    false // Decline delete_file!
                }
            )
            assertEquals(listOf("delete_file"), approvalLog)
            assertEquals("Page created and kept safe.", result.finalText)
            assertTrue("index.html should survive declined delete_file", File(wsDir, "index.html").isFile)
            assertEquals("denied", result.traces.first { it.toolName == "delete_file" }.status)
            assertTrue(result.traces.first { it.toolName == "write_file" }.diff.contains("+<h1>Hello</h1>"))
            assertEquals("success", result.traces.first { it.toolName == "mcp__selfmcp__list_local_capabilities" }.status)
            assertEquals(1, result.artifacts.size)
            assertEquals("text/html", result.artifacts[0].mimeType)
        } finally {
            mcpServer.stop()
            tmp.deleteRecursively()
        }
    }
}
