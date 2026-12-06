package com.tiggy.qwenimage.agent

import com.tiggy.qwenimage.api.ParsedToolCall
import com.tiggy.qwenimage.data.AsrFamily
import com.tiggy.qwenimage.data.AsrRecord
import com.tiggy.qwenimage.data.DecisionQuestion
import com.tiggy.qwenimage.data.DecisionResult
import com.tiggy.qwenimage.data.KnowledgeHit
import com.tiggy.qwenimage.data.LlmChatArchive
import com.tiggy.qwenimage.data.LlmChatSnapshot
import com.tiggy.qwenimage.data.LlmConversation
import com.tiggy.qwenimage.data.LlmMessage
import com.tiggy.qwenimage.data.OcrRecord
import com.tiggy.qwenimage.data.OcrTaskMode
import com.tiggy.qwenimage.data.SpeechVoiceProfile
import com.tiggy.qwenimage.engine.LocalApiBackend
import com.tiggy.qwenimage.engine.LocalApiModelInfo
import com.tiggy.qwenimage.engine.ReasoningEffort
import com.tiggy.qwenimage.engine.LocalArtifactOutput
import com.tiggy.qwenimage.engine.LocalChatCompletionOutput
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class OmniAgentHarnessTest {
    private class StubBackend(private val dir: File) : LocalApiBackend {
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
            val text = if (chatTurn == 1) {
                """好的，先为您本地生图。<tool_call>{"name":"generate_image","arguments":{"prompt":"mountain lake at sunrise"}}</tool_call>"""
            } else {
                "图片已在手机本地生成完成！"
            }
            return LocalChatCompletionOutput("inkling2-mini", text, "", 20, 15)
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
            val harness = OmniAgentHarness(StubBackend(dir))
            val res = harness.run(
                brain = AgentBrain.LocalModel("inkling2-mini"),
                systemPrompt = "Test",
                conversationTurns = listOf("user" to "画一张日出湖泊")
            )
            assertEquals("图片已在手机本地生成完成！", res.finalText)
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
}
