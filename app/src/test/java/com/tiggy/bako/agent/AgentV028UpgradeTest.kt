package com.tiggy.bako.agent

import com.tiggy.bako.api.LocalApiProtocol
import com.tiggy.bako.data.HubSearchCategory
import com.tiggy.bako.data.RemoteCatalogManager
import com.tiggy.bako.diagnostics.DiagnosticsConsentStore
import com.tiggy.bako.diagnostics.DiagnosticsExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AgentV028UpgradeTest {
    @Test
    fun relaxedToolCallParserRepairsMarkdownFenceTrailingCommaUnclosedBraceAndHyphenName() {
        val allowed = setOf("generate_image", "update_app_settings")
        val raw = """
            好的，马上为您生成。<tool_call>
            ```json
            {"name": "generate-image", "arguments": {"prompt": "misty lake", "steps": 4,}}
            ```
            </tool_call>
        """.trimIndent()
        val (prose, calls) = LocalApiProtocol.extractToolCalls(raw, allowed)
        assertEquals("好的，马上为您生成。", prose)
        assertEquals(1, calls.size)
        assertEquals("generate_image", calls.single().name)
        assertEquals("misty lake", calls.single().arguments.getString("prompt"))
        assertEquals(4, calls.single().arguments.getInt("steps"))

        // Missing closing brace + missing closing tag
        val truncated = """<tool_call>{"name":"update_app_settings","arguments":{"ocr_backend":"cpu"}"""
        val (_, calls2) = LocalApiProtocol.extractToolCalls(truncated, allowed)
        assertEquals(1, calls2.size)
        assertEquals("update_app_settings", calls2.single().name)
        assertEquals("cpu", calls2.single().arguments.getString("ocr_backend"))
    }

    @Test
    fun agentToolRouterTrimsPromptForCompactLocalModelAndIncludesIntentDomains() {
        val all = OmniAgentTools.allToolSpecs(includeWorkspace = true, includeAppControl = true)
        assertTrue(all.size >= 20)

        // Plain chat on step 0 should stay compact for 3B models
        val plain = AgentToolRouter.selectToolsForTurn(all, isLocalBrain = true, userText = "你好，介绍一下你自己", hasAttachedImage = false, stepIndex = 0)
        assertTrue("Expected compact tool list for 3B model, got ${plain.size}", plain.size <= 8)
        assertFalse(plain.any { it.name == "delete_file" })
        assertFalse(plain.any { it.name == "generate_video" })

        // Coding intent brings in workspace tools
        val coding = AgentToolRouter.selectToolsForTurn(all, isLocalBrain = true, userText = "帮我在工作区新建一个 index.html 网页文件", hasAttachedImage = false, stepIndex = 0)
        assertTrue(coding.any { it.name == "write_file" })
        assertTrue(coding.any { it.name == "edit_file" })

        // Diagnostics + download intent brings in AppControl tools
        val diag = AgentToolRouter.selectToolsForTurn(all, isLocalBrain = true, userText = "刚刚扫描闪退报错了，帮我打包日志并看看有哪些模型可以下载", hasAttachedImage = false, stepIndex = 0)
        assertTrue(diag.any { it.name == "prepare_diagnostics_report" })
        assertTrue(diag.any { it.name == "download_model" })

        // External cloud brain or step > 0 keeps full catalog
        val cloud = AgentToolRouter.selectToolsForTurn(all, isLocalBrain = false, userText = "hi", hasAttachedImage = false, stepIndex = 0)
        assertEquals(all.size, cloud.size)
    }

    @Test
    fun remoteCatalogJsonParsesCleanlyAndMatchesBundledFeaturedSchema() {
        val repoRoot = File(System.getProperty("user.dir") ?: ".").let { if (File(it, "docs/catalog/featured_models_v1.json").isFile) it else it.parentFile }
        val file = File(repoRoot, "docs/catalog/featured_models_v1.json")
        assertTrue("Expected featured_models_v1.json at ${file.path}", file.isFile)
        val (updatedAt, map) = RemoteCatalogManager.parseCatalogJson(file.readText())
        assertTrue(updatedAt.isNotBlank())
        assertTrue(map[HubSearchCategory.GgufChat]?.any { it.id == "tiggychan/Nanbeige4.3-3B-Hexagon-NPU-GGUF" } == true)
        assertTrue(map[HubSearchCategory.SdImage]?.any { it.id == "unsloth/FLUX.2-klein-4B-GGUF" } == true)
        assertTrue(map[HubSearchCategory.SdImage]?.any { it.id == "unsloth/Z-Image-Turbo-GGUF" } == true)
        assertTrue(map[HubSearchCategory.MusicAudio]?.any { it.id == "audio-cpp/audio.cpp-gguf" } == true)
        assertTrue(map[HubSearchCategory.VideoWan]?.any { it.id == "lym00/Wan2.1_T2V_1.3B_SelfForcing_VACE-GGUF" } == true)
    }

    @Test
    fun diagnosticsConsentAndFingerprintEnforceHttpsAndStability() {
        assertEquals(DiagnosticsConsentStore.DEFAULT_ENDPOINT_URL, DiagnosticsConsentStore.sanitizeEndpoint("http://insecure.example.com"))
        assertEquals(DiagnosticsConsentStore.DEFAULT_ENDPOINT_URL, DiagnosticsConsentStore.sanitizeEndpoint(""))
        assertEquals("https://logs.bako.run/v1/diagnostics", DiagnosticsConsentStore.sanitizeEndpoint("https://logs.bako.run/v1/diagnostics"))
        assertEquals(DiagnosticsConsentStore.DEFAULT_ENDPOINT_URL, DiagnosticsConsentStore.sanitizeEndpoint("javascript:alert(1)"))

        val fp1 = DiagnosticsExporter.computeFingerprint("0.2.8", "ocr", "vk::DeviceLostError at 0x747d17f170 pid 29274", "CRASH_NATIVE")
        val fp2 = DiagnosticsExporter.computeFingerprint("0.2.8", "ocr", "vk::DeviceLostError at 0x89ab123456 pid 31002", "CRASH_NATIVE")
        val fp3 = DiagnosticsExporter.computeFingerprint("0.2.8", "chat", "OOM killed", "LOW_MEMORY_LMK")
        assertEquals(16, fp1.length)
        assertEquals("Normalized addresses/pids should produce identical fingerprint", fp1, fp2)
        assertNotEquals(fp1, fp3)
    }

    @Test
    fun extractToolCalls_repairsNanbeigeMissingLeadingAngleBracketOnFunctionTag() {
        val raw = """
            好呀，这就为你生成图片！
            <tool_call>
            function=generate_image>
            <parameter=prompt>
            赛博朋克雨夜东京霓虹街景
            </parameter>
            <parameter=aspect_ratio>
            1:1
            </parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val (prose, calls) = LocalApiProtocol.extractToolCalls(raw, setOf("generate_image"))
        assertEquals("好呀，这就为你生成图片！", prose)
        assertEquals(1, calls.size)
        assertEquals("generate_image", calls.single().name)
        assertEquals("赛博朋克雨夜东京霓虹街景", calls.single().arguments.getString("prompt"))
        assertEquals("1:1", calls.single().arguments.getString("aspect_ratio"))
    }

    @Test
    fun extractToolCalls_recoversPlaceholderFunctionToolNameAndJsonInsideXmlParam() {
        val raw = """
            我将先运行决策分析：
            <tool_call>
            <function=tool_name>
            run_decision_analysis
            </parameter>
            <parameter=state>
            端侧多模态 App 项目评估
            </parameter>
            <parameter=question>
            优先优化本地 NPU 性能？
            </parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val (prose, calls) = LocalApiProtocol.extractToolCalls(raw, setOf("run_decision_analysis"))
        assertEquals("我将先运行决策分析：", prose)
        assertEquals(1, calls.size)
        assertEquals("run_decision_analysis", calls.single().name)
        assertEquals("端侧多模态 App 项目评估", calls.single().arguments.getString("state"))
        assertEquals("优先优化本地 NPU 性能？", calls.single().arguments.getString("question"))

        val xmlWithJsonParam = """
            <tool_call>
            <function=update_app_settings>
            <parameter=payload>{"hub_mirror":"official"}</parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val (_, calls2) = LocalApiProtocol.extractToolCalls(xmlWithJsonParam, setOf("update_app_settings"))
        assertEquals(1, calls2.size)
        assertEquals("update_app_settings", calls2.single().name)
        assertEquals("official", calls2.single().arguments.getJSONObject("payload").getString("hub_mirror"))
    }

    @Test
    fun defaultConversationAndCapabilityProfileUseMaxThinkingIntensity() {
        val conv = com.tiggy.bako.data.LlmConversation(id = "c_default", title = "新对话", modelId = "nanbeige4.3-3b")
        assertTrue(conv.thinking)
        assertEquals(com.tiggy.bako.engine.ReasoningEffort.XHigh, conv.reasoningEffort)
        assertEquals(com.tiggy.bako.engine.ReasoningEffort.High, com.tiggy.bako.engine.ModelCapabilityProfile.BINARY_THINKING.maxEffort)
        assertEquals(com.tiggy.bako.engine.ReasoningEffort.High, com.tiggy.bako.engine.ModelCapabilityProfile.BINARY_THINKING.normalize(conv.reasoningEffort))
        assertEquals(com.tiggy.bako.engine.ReasoningEffort.Off, com.tiggy.bako.engine.ModelCapabilityProfile.OFF_ONLY.maxEffort)
        assertEquals(com.tiggy.bako.engine.ReasoningEffort.Off, com.tiggy.bako.engine.ModelCapabilityProfile.OFF_ONLY.normalize(conv.reasoningEffort))
    }

    @Test
    fun externalLlmNormalizesBaseUrlAndProtectsDeepSeekPayloadAndParsesModels() {
        assertEquals("https://relay.example.com/v1", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.OpenAiCompatible, "https://relay.example.com"))
        assertEquals("https://relay.example.com/v1", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.OpenAiCompatible, "https://relay.example.com/"))
        assertEquals("https://relay.example.com/v1", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.OpenAiCompatible, "https://relay.example.com/v1/chat/completions"))
        assertEquals("https://api.deepseek.com/v1", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.OpenAiCompatible, "https://api.deepseek.com"))
        assertEquals("https://api.anthropic.com/v1", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.Anthropic, "https://api.anthropic.com"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta", ExternalLlmClient.normalizeBaseUrl(ExternalApiProtocol.Gemini, "https://generativelanguage.googleapis.com"))

        val dsProfile = ExternalLlmProfile(name = "DeepSeek", protocol = ExternalApiProtocol.OpenAiCompatible, baseUrl = "https://api.deepseek.com", modelName = "deepseek-chat")
        val dsPayload = ExternalLlmClient.buildOpenAiPayload(
            profile = dsProfile,
            systemPrompt = "Hi",
            history = listOf(AgentBrainTurnMessage(role = "user", text = "hi")),
            tools = emptyList(),
            maxTokens = 16384,
            temperature = 0.7f,
            reasoningEffort = com.tiggy.bako.engine.ReasoningEffort.XHigh,
            stream = true
        )
        assertFalse("deepseek-chat must not receive unsupported reasoning_effort", dsPayload.has("reasoning_effort"))
        assertEquals(8192, dsPayload.getInt("max_tokens"))

        val parsed = ExternalLlmClient.parseModelIdsFromOpenAiOrAnthropic(
            org.json.JSONObject("""{"data":[{"id":"deepseek-reasoner"},{"id":"deepseek-chat"},{"id":"deepseek-chat"}]}""")
        )
        assertEquals(listOf("deepseek-chat", "deepseek-reasoner"), parsed)
    }

    @Test
    fun sdImageAndMossCommandsRouteToHexagonNpuWithQwen21TaeAndDiskStreaming() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"))
        val qwenCmd = com.tiggy.bako.engine.buildSdCliGenericImageCommand(
            com.tiggy.bako.engine.SdCliGenericImageOptions(
                modelFile = File(tmpDir, "qwen-image-2.1-turbo-Q4_K_S.gguf"),
                output = File(tmpDir, "out.png"),
                prompt = "a ceramic teacup on wooden desk",
                negativePrompt = "",
                width = 512,
                height = 512,
                steps = 8,
                seed = 42L,
                cfg = 1.0,
                useHexagonNpu = true,
                llmFile = File(tmpDir, "Qwen3VL-8B-Instruct-Q4_K_M.gguf"),
                taeFile = File(tmpDir, "taeqi2_1.safetensors"),
                sigmas = "qwen-image-2.1-turbo",
                modelArgs = "qwen_image_2_1_prefix_cache_type=q8_0",
                diskStreaming = true,
                maxVramGb = 2.2f
            )
        )
        assertTrue(qwenCmd.contains("diffusion=HTP0,te=CPU,vae=CPU"))
        assertTrue(qwenCmd.contains("--taesd"))
        assertFalse(qwenCmd.contains("--vae"))
        assertTrue(qwenCmd.contains("--sigmas"))
        assertTrue(qwenCmd.contains("qwen-image-2.1-turbo"))
        assertTrue(qwenCmd.contains("--model-args"))
        assertTrue(qwenCmd.contains("--params-backend"))
        assertTrue(qwenCmd.contains("2.2"))

        val mossCmd = com.tiggy.bako.engine.buildSdCliMossCommand(
            com.tiggy.bako.engine.SdCliMossOptions(
                diffusionModel = File(tmpDir, "MOSS-Image-SFT-Q4_0.gguf"),
                textEncoder = File(tmpDir, "Qwen3.5-9B-Q4_K_M.gguf"),
                vae = File(tmpDir, "flux2-vae_small.safetensors"),
                tokenizer = File(tmpDir, "tokenizer.json"),
                output = File(tmpDir, "moss.png"),
                prompt = "minimalist mountain sunrise",
                negativePrompt = "",
                width = 512,
                height = 512,
                steps = 8,
                seed = 7L,
                cfg = 1.0,
                shift = 3.0,
                useHexagonNpu = true,
                diskStreaming = true,
                maxVramGb = 2.2f
            )
        )
        assertTrue(mossCmd.contains("diffusion=HTP0,te=CPU,vae=CPU"))
        assertTrue(mossCmd.contains("--params-backend"))
        assertTrue(mossCmd.contains("disk"))
        assertTrue(mossCmd.contains("2.2"))
    }

    @Test
    fun ming3BuiltInVoiceIdTakesPrecedenceOverEmotionInSpeakMode() {
        val tmpDir = File(System.getProperty("java.io.tmpdir"))
        val cmdEmma = com.tiggy.bako.engine.buildAudioCppTtsCommand(
            com.tiggy.bako.engine.AudioCppTtsOptions(
                family = com.tiggy.bako.data.SpeechFamily.Ming3Tts,
                modelPath = File(tmpDir, "ming3.gguf"),
                output = File(tmpDir, "out.wav"),
                text = "你好，我是 Bako 酱。",
                mode = com.tiggy.bako.data.SpeechTaskMode.Speak,
                voiceId = "UK_Charlotte",
                emotion = "严肃"
            )
        )
        assertTrue("Selected built-in IP voice must use template_name=ip", cmdEmma.contains("template_name=ip"))
        assertTrue("Selected built-in IP voice must pass voice_id=UK_Charlotte", cmdEmma.contains("voice_id=UK_Charlotte"))
        assertFalse("Emotion must not silently override explicit built-in voice_id", cmdEmma.contains("template_name=emotion"))

        val cmdDesign = com.tiggy.bako.engine.buildAudioCppTtsCommand(
            com.tiggy.bako.engine.AudioCppTtsOptions(
                family = com.tiggy.bako.data.SpeechFamily.Ming3Tts,
                modelPath = File(tmpDir, "ming3.gguf"),
                output = File(tmpDir, "out2.wav"),
                text = "你好，我是 Bako 酱。",
                mode = com.tiggy.bako.data.SpeechTaskMode.Design,
                voiceId = "",
                emotion = "",
                instruct = "年轻清澈的少女女声，语气严肃，吐字自然清晰"
            )
        )
        assertTrue(cmdDesign.contains("template_name=voice_design"))
        assertTrue(cmdDesign.any { it.contains("年轻清澈的少女女声") })
    }
}
