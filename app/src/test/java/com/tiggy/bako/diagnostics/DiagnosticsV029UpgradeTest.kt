package com.tiggy.bako.diagnostics

import com.tiggy.bako.engine.ChatEngineGuards
import org.junit.Assert.*
import org.junit.Test

class DiagnosticsV029UpgradeTest {

    @Test
    fun clampMaxNewTokensPreventsContextBudgetFailure() {
        assertEquals(3840, ChatEngineGuards.clampMaxNewTokens(4096, 4096))
        assertEquals(65280, ChatEngineGuards.clampMaxNewTokens(65536, 65536))
        assertEquals(2048, ChatEngineGuards.clampMaxNewTokens(2048, 8192))
        assertEquals(1, ChatEngineGuards.clampMaxNewTokens(512, 256))
        assertEquals(1, ChatEngineGuards.clampMaxNewTokens(0, 4096))
    }

    @Test
    fun friendlyLoadErrorsExplainArchAndSplitIssues() {
        val archErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_load: error loading model: unknown model architecture: 'minicpm5_moe'")
        assertTrue(archErr.contains("暂不支持该模型架构"))
        assertTrue(archErr.contains("minicpm5_moe"))

        val splitErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_loader: failed to load GGUF split from foo-00002-of-00002.gguf")
        assertTrue(splitErr.contains("缺少分片文件"))
    }

    @Test
    fun mnnNormalizeAlternatingMessagesFixesBlanksAndDuplicates() {
        val dirty = listOf(
            "assistant" to "stray leading reply",
            "user" to "hello",
            "user" to "second user msg",
            "assistant" to "   ",
            "assistant" to "reply part 1",
            "assistant" to "reply part 2",
            "tool" to "tool result"
        )
        val clean = ChatEngineGuards.normalizeAlternatingMessages(dirty)
        assertEquals("system", clean.first().first)
        assertEquals("user", clean.last().first)
        assertEquals(4, clean.size) // system, user, assistant, user
        assertEquals("user", clean[1].first)
        assertTrue(clean[1].second.contains("hello") && clean[1].second.contains("second user msg"))
        assertEquals("assistant", clean[2].first)
        assertTrue(clean[2].second.contains("reply part 1") && clean[2].second.contains("reply part 2"))
        assertEquals("user", clean[3].first)
        assertEquals("tool result", clean[3].second)
    }

    @Test
    fun redactorMasksFakeIpAndCustomPrivateHostWhileKeepingPublicHosts() {
        val sample = "failed to connect to internal-gw.corp.example.com/198.18.0.45 (port 443) from /10.0.1.5 and Unable to resolve host \"my-nas.home.lan\": err; ok https://huggingface.co/model 127.0.0.1"
        val redacted = DiagnosticsRedactor.redact(sample)
        assertFalse(redacted.contains("internal-gw.corp.example.com"))
        assertFalse(redacted.contains("my-nas.home.lan"))
        assertFalse(redacted.contains("198.18.0.45"))
        assertFalse(redacted.contains("10.0.1.5"))
        assertTrue(redacted.contains("[REDACTED_HOST]"))
        assertTrue(redacted.contains("[REDACTED_LAN_IP]"))
        assertTrue(redacted.contains("huggingface.co"))
        assertTrue(redacted.contains("127.0.0.1"))
    }

    @Test
    fun powSolveAndVerifyRoundTrip() {
        val ts = 1_797_430_000L
        val emojiTitle = "希望支持更长音乐时长🎵🎶✨以及批量导出全部对话记录到 Markdown 和 PDF 文档，方便整理备份🚀".take(80)
        val proof = DiagnosticsPow.solve("wish", emojiTitle, ts)
        assertTrue(DiagnosticsPow.verify("wish", emojiTitle, proof.timestampSec, proof.nonce))
        assertFalse(DiagnosticsPow.verify("wish", "篡改后的标题", proof.timestampSec, proof.nonce))
    }

    @Test
    fun binaryTombstoneExtractorFiltersNonPrintableBytesAndKeepsSymbols() {
        val fakeProto = byteArrayOf(0x0A, 0x00, 0x12, 0x1F, 0x00, 0xFF.toByte()) +
            "SIGSEGV fault in libomni_decision.so ggml_vulkan_compute".toByteArray() +
            byteArrayOf(0x00, 0x01, 0x02, 0x80.toByte()) +
            "random noise without keywords".toByteArray() +
            byteArrayOf(0x00) +
            "Abort message: libMNN.so assertion failed".toByteArray()
        assertTrue(DiagnosticsExporter.looksLikeBinaryBytes(fakeProto))
        val extracted = DiagnosticsExporter.extractPrintableTombstoneStrings(fakeProto)
        assertTrue(extracted.contains("libomni_decision.so"))
        assertTrue(extracted.contains("libMNN.so"))
        assertFalse(extracted.contains("random noise"))
        assertTrue(extracted.all { it == '\n' || it.code in 0x20..0x7E })
    }

    @Test
    fun musicSettingsAllowUnrestrictedPositiveDuration() {
        val threeMin = com.tiggy.bako.data.MusicSettings(style = "pop", targetDurationSec = 180)
        threeMin.validate()
        val sixMin = com.tiggy.bako.data.MusicSettings(style = "orchestral", targetDurationSec = 360)
        sixMin.validate()
        val cmd = com.tiggy.bako.engine.buildYue2Command(
            com.tiggy.bako.engine.Yue2Options(
                modelDir = java.io.File("/tmp/yue2"),
                output = java.io.File("/tmp/out.wav"),
                outputDir = java.io.File("/tmp"),
                style = "orchestral",
                bpm = 110,
                lyrics = "",
                cot = com.tiggy.bako.data.CoTMode.Off,
                seed = 1L,
                durationSec = 360,
                odeSteps = 8,
                guidanceScale = null
            )
        )
        assertTrue(cmd.contains("semantic_max_tokens=9000"))
        var overflowThrew = false
        try {
            com.tiggy.bako.engine.buildYue2Command(
                com.tiggy.bako.engine.Yue2Options(
                    modelDir = java.io.File("/tmp/yue2"),
                    output = java.io.File("/tmp/out.wav"),
                    outputDir = java.io.File("/tmp"),
                    style = "orchestral",
                    bpm = 110,
                    lyrics = "",
                    cot = com.tiggy.bako.data.CoTMode.Off,
                    seed = 1L,
                    durationSec = 100_000_000,
                    odeSteps = 8,
                    guidanceScale = null
                )
            )
        } catch (_: IllegalArgumentException) {
            overflowThrew = true
        }
        assertTrue(overflowThrew)
        var threw = false
        try {
            com.tiggy.bako.data.MusicSettings(style = "pop", targetDurationSec = 2).validate()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
    }

    @Test
    fun mnnNormalizeCapsMessageCountBelowNativeLimit() {
        val huge = (0 until 600).flatMap { i -> listOf("user" to "u$i", "assistant" to "a$i") } + ("user" to "last")
        val clean = ChatEngineGuards.normalizeAlternatingMessages(huge)
        assertTrue(clean.size <= 1002)
        assertEquals("system", clean.first().first)
        assertEquals("user", clean.last().first)
    }

    @Test
    fun filterHighSignalLogcatPrioritizesEngineAndErrorsOverUiSpam() {
        val raw = buildString {
            repeat(15) { appendLine("12-16 12:00:00.000 100 100 I ImeTracker: noisy ui line $it") }
            repeat(6) { appendLine("12-16 12:00:01.000 100 101 I OmniLlamaChat: engine line $it") }
            appendLine("12-16 12:00:02.000 100 101 E OmniLlamaChat: fatal decode failure")
            repeat(10) { appendLine("12-16 12:00:03.000 100 100 W HWUI: Image decoding logging dropped!") }
        }
        val filtered = DiagnosticsExporter.filterHighSignalLogcat(raw)
        assertTrue(filtered.contains("fatal decode failure"))
        assertFalse(filtered.contains("ImeTracker"))
        assertFalse(filtered.contains("HWUI"))
    }

    @Test
    fun submissionStoreBaseOriginAndJsonParsing() {
        assertEquals("https://logs.bako.run", DiagnosticsSubmissionStore.relayBaseOrigin("https://logs.bako.run/v1/diagnostics"))
        val json = """[{"kind":"log","id":"r1","receipt_token":"tok123","fingerprint":"009f9b2bd965e4b6","severity":"p0","status":"fixed","reply":"已修复","has_unread_update":true}]"""
        val items = DiagnosticsSubmissionStore.parseItems(json)
        assertEquals(1, items.size)
        assertEquals("p0", items[0].severity)
        assertEquals("fixed", items[0].status)
        assertEquals(1, DiagnosticsSubmissionStore.unreadCount(items))
    }

    @Test
    fun fingerprintNormalizesDynamicRequestIdsAndMemoryMetrics() {
        val fpA = DiagnosticsExporter.computeFingerprint(
            "0.2.9",
            "chat",
            """外部 API 请求失败 (HTTP 401): {"error":{"message":"Authentication Fails, Your api key: ****abcd is invalid (request_id: 11111111-2222-3333-4444-555555555555)","type":"authentication_error"}}"""
        )
        val fpB = DiagnosticsExporter.computeFingerprint(
            "0.2.9",
            "chat",
            """外部 API 请求失败 (HTTP 401): {"error":{"message":"Authentication Fails, Your api key: ****wxyz is invalid (request_id: aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee)","type":"authentication_error"}}"""
        )
        assertEquals(fpA, fpB)

        val vidA = DiagnosticsExporter.computeFingerprint("0.2.9", "video", "推理失败（退出码 1）（当前可用内存 5.5 / 15.9 GB）")
        val vidB = DiagnosticsExporter.computeFingerprint("0.2.9", "video", "推理失败（退出码 1）（当前可用内存 7.7 / 15.9 GB）")
        assertEquals(vidA, vidB)
    }

    @Test
    fun autoRuntimeReportSkipsUserMisuseAndUpstreamAuthErrors() {
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("chat", "外部 API 请求失败 (HTTP 401): invalid api key"))
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("chat", "外部 API 请求失败 (HTTP 429): rate limit"))
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("kb", "图片文件不支持作为文档解析，请点击图片按钮上传图片"))
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("kb", "文档大小超过 24 MB 上限，请拆分或压缩后再上传"))
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("KB", "File exceeds 24 MB limit"))
        assertTrue(DiagnosticsExporter.shouldSkipAutoRuntimeReport("settings", "   "))
        assertFalse(DiagnosticsExporter.shouldSkipAutoRuntimeReport("image", "OpenCL GPU 驱动执行异常"))
        assertFalse(DiagnosticsExporter.shouldSkipAutoRuntimeReport("music", "audiocpp_cli failed: vk::Queue::submit: ErrorDeviceLost"))
    }

    @Test
    fun friendlyLoadErrorIdentifiesWrongModalityAndMissingMetadata() {
        val asrErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_load: error loading model: unknown model architecture: 'qwen3_asr'")
        assertTrue(asrErr.contains("语音识别（ASR）"))
        val parakeetErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_load: error loading model: unknown model architecture: 'parakeet'")
        assertTrue(parakeetErr.contains("语音识别（ASR）"))
        val imgErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_load: error loading model: unknown model architecture: 'moss_image'")
        assertTrue(imgErr.contains("非对话模态"))
        val unrelatedErr = ChatEngineGuards.formatFriendlyGgufLoadError("llama_model_load: error loading model: unknown model architecture: 'sdwan_llm'")
        assertTrue(unrelatedErr.contains("暂不支持该模型架构"))
        val metaErr = ChatEngineGuards.formatFriendlyGgufLoadError("error loading model hyperparameters: key not found in model: qwen4exp.context_length")
        assertTrue(metaErr.contains("缺少必需元数据字段"))
    }

    @Test
    fun sdAccelFallbackGuardTriggersOnDriverErrorsAndAvoidsFalsePositives() {
        val guard = com.tiggy.bako.engine.SdAccelFallbackGuard
        guard.resetForTest()
        assertFalse(guard.hasFailed(guard.BACKEND_SD_OPENCL))
        assertTrue(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = true, exitCode = 1, outputValid = false))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = true, workerCrashed = true, exitCode = 1, outputValid = false))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = false, isCancelled = false, workerCrashed = true, exitCode = 1, outputValid = false))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false,
            outputTail = "[E] VAE tensor 'first_stage_model.quant_conv.weight' not in model metadata"))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 137, outputValid = false,
            outputTail = "opencl"))
        assertTrue(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false,
            outputTail = "ggml-opencl error -54"))
        assertTrue(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false,
            outputTail = "ggml-hex: HTP0 synchronize failed : dsp-error VTCM-TOO-SMALL"))
        assertTrue(guard.isVulkanDeviceLostError("audiocpp_cli failed: vk::Queue::submit: ErrorDeviceLost"))
        assertFalse(guard.isVulkanDeviceLostError("ggml_vulkan: Found 1 Vulkan devices"))
        assertFalse(guard.isVulkanDeviceLostError("invalid prompt"))
        assertFalse(guard.hasFailed(guard.BACKEND_TTS_VULKAN))
        guard.recordFailure(guard.BACKEND_TTS_VULKAN)
        assertTrue(guard.hasFailed(guard.BACKEND_TTS_VULKAN))
        assertTrue(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false,
            outputTail = "audiocpp_cli failed: vk::Queue::submit: ErrorDeviceLost"))
        guard.recordFailure(guard.BACKEND_SD_OPENCL)
        assertTrue(guard.hasFailed(guard.BACKEND_SD_OPENCL))
        guard.resetForTest()
    }

    @Test
    fun clampMaxNewTokensReservesDynamicPromptHeadroom() {
        val toolPrompt = listOf("system" to "You are Bako. " + "tool_schema ".repeat(120), "user" to "你好")
        val est = ChatEngineGuards.estimatePromptTokens(toolPrompt)
        assertTrue(est > 300)
        // Even if user sets maxNewTokens == contextTokens (e.g. 64K/64K or 8K/8K), leave prompt headroom!
        assertEquals(65_536 - (est + 128), ChatEngineGuards.clampMaxNewTokens(65_536, 65_536, est + 128))
        assertEquals(8_192 - (est + 128), ChatEngineGuards.clampMaxNewTokens(8_192, 8_192, est + 128))
        assertEquals(1_024 - (est + 128), ChatEngineGuards.clampMaxNewTokens(4_096, 1_024, est + 128))
    }

    @Test
    fun manualUploadDedupKeyStableAndDistinguishesNotesAndExits() {
        val p1 = DiagnosticsFeedbackPreview(
            title = "t", category = "chat", redactedError = "err", markdownSummary = "md",
            fingerprint = "abcd1234",
            structuredPayloadJson = """{"exit_reasons":[{"reason":"CRASH_NATIVE","timestamp":"2026-12-19T00:00:00Z","status":11}]}"""
        )
        val pSame = p1.copy(markdownSummary = "different timestamps in md")
        val pOtherExit = p1.copy(structuredPayloadJson = """{"exit_reasons":[{"reason":"CRASH_NATIVE","timestamp":"2026-12-19T01:00:00Z","status":11}]}""")
        assertEquals(DiagnosticsExporter.computeUploadDedupKey(p1, "  hello   world "), DiagnosticsExporter.computeUploadDedupKey(pSame, "hello world"))
        assertNotEquals(DiagnosticsExporter.computeUploadDedupKey(p1, ""), DiagnosticsExporter.computeUploadDedupKey(p1, "new note"))
        assertNotEquals(DiagnosticsExporter.computeUploadDedupKey(p1, ""), DiagnosticsExporter.computeUploadDedupKey(pOtherExit, ""))
    }

    @Test
    fun memoryGuardrailsClassifiesWanTaeMismatchAndConvrot() {
        val wanMsg = com.tiggy.bako.engine.MemoryGuardrails.diagnoseNativeFailure(
            1, "[E] VAE tensor 'first_stage_model.quant_conv.weight' not in model metadata"
        )
        assertTrue(wanMsg.contains("TAE/VAE"))
        val convrotMsg = com.tiggy.bako.engine.MemoryGuardrails.diagnoseNativeFailure(
            1, "INT8 tensorwise/convrot is not supported by this ggml build"
        )
        assertTrue(convrotMsg.contains("int8_convrot"))
    }

    @Test
    fun proguardRulesKeepTtsStreamCallback() {
        var dir = java.io.File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (java.io.File(dir, "app/proguard-rules.pro").isFile) return@repeat
            dir = dir.parentFile ?: return@repeat
        }
        val rules = java.io.File(dir, "app/proguard-rules.pro").readText()
        assertTrue(rules.contains("com.tiggy.bako.engine.TtsStreamCallback"))
        assertTrue(rules.contains("void onPcmChunk(short[], int);"))
        assertTrue(rules.contains("void onLog(java.lang.String);"))
    }

    @Test
    fun openClKernelCompileErrorTriggersFallbackAndFriendlyMessage() {
        val guard = com.tiggy.bako.engine.SdAccelFallbackGuard
        guard.resetForTest()
        val detail = "ggml_opencl: kernel compile error (err=-11): implicit declaration of function 'sub_group_shuffle_xor' is invalid in OpenCL"
        assertTrue(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false, outputTail = detail))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false, outputTail = "socket read failed: err=-11"))
        assertFalse(guard.shouldFallbackToCpu(usedAccelerator = true, isCancelled = false, workerCrashed = false, exitCode = 1, outputValid = false, outputTail = "ggml_opencl: device Adreno 750 initialized\nfailed to open model file"))
        val msg = com.tiggy.bako.engine.MemoryGuardrails.diagnoseNativeFailure(1, detail)
        assertTrue(msg.contains("OpenCL"))
        assertFalse(com.tiggy.bako.engine.MemoryGuardrails.diagnoseNativeFailure(1, "vulkan kernel compile error").contains("OpenCL"))
        guard.resetForTest()
    }

    @Test
    fun truncateUtf8HeadPreservesMainThreadHeaderAndValidUtf8() {
        val trace = "\"main\" prio=5 tid=1 Runnable\n  at com.tiggy.bako.ModelHubViewModel.<init>(ModelHubViewModel.kt:58)\n" + "中文帧".repeat(80)
        val head = DiagnosticsRedactor.truncateUtf8Head(trace, 140)
        assertTrue(head.startsWith("\"main\" prio=5 tid=1 Runnable"))
        assertTrue(head.contains("ModelHubViewModel"))
        assertTrue(head.contains("[truncated to first 140 bytes]"))
        assertTrue(head.toByteArray(Charsets.UTF_8).size <= 140)
        assertFalse(head.contains('\uFFFD'))
    }

    @Test
    fun extractRelevantTraceLinesPrioritizesMainThreadOverDaemons() {
        val raw = buildString {
            appendLine("\"Signal Catcher\" prio=10 tid=2 Waiting")
            appendLine("  at art::SignalCatcher::Run()")
            appendLine("\"main\" prio=5 tid=1 Native")
            appendLine("  at java.lang.Runtime.nativeLoad(Native method)")
            appendLine("  at com.tiggy.bako.engine.LocalLlamaChatEngine.probeBackends(LocalLlamaChatEngine.kt:105)")
            appendLine("\"ReferenceQueueDaemon\" prio=5 tid=3 Waiting")
            appendLine("  at java.lang.Object.wait(Native method)")
            repeat(30) { appendLine("  at java.lang.Daemons\$ReferenceQueueDaemon.runInternal(Daemons.java:$it)") }
            appendLine("Abort message: fatal native assertion")
        }
        val extracted = DiagnosticsExporter.extractRelevantTraceLines(raw)
        assertTrue(extracted.contains("\"main\""))
        assertTrue(extracted.contains("LocalLlamaChatEngine.probeBackends"))
        assertTrue(extracted.contains("Abort message: fatal native assertion"))
        assertFalse(extracted.contains("ReferenceQueueDaemon"))
    }

    @Test
    fun fingerprintMergesDynamicExitSelfAnrAndNonCrashExitReasons() {
        val exitA = DiagnosticsExporter.computeFingerprint("0.2.9", "crash_exit", "Previous process exit: SIGNALED (status=9) exit_self_18054_10628", "SIGNALED")
        val exitB = DiagnosticsExporter.computeFingerprint("0.2.9", "crash_exit", "Previous process exit: SIGNALED (status=9) exit_self_30237_12478", "SIGNALED")
        assertEquals(exitA, exitB)

        val anrA = DiagnosticsExporter.computeFingerprint("0.2.9", "crash_exit", "Previous process exit: ANR (status=0) user request after error: Input dispatching timed out (a3af5ed com.tiggy.bako/com.tiggy.bako.MainActivity is not responding. Waited 5001ms for MotionEvent(action=DOWN)).", "ANR")
        val anrB = DiagnosticsExporter.computeFingerprint("0.2.9", "crash_exit", "Previous process exit: ANR (status=0) user request after error: Input dispatching timed out (c1e9ace com.tiggy.bako/com.tiggy.bako.MainActivity is not responding. Waited 5000ms for MotionEvent(action=MOVE)).", "ANR")
        assertEquals(anrA, anrB)

        val baseData = DiagnosticsBundleData(
            generatedAtIso = "2026-12-20T00:00:00Z", appVersionName = "0.2.9", appVersionCode = 11,
            androidSdkInt = 36, androidRelease = "16", deviceBrand = "Test", deviceModel = "Phone",
            socModel = "SM8550", primaryAbi = "arm64-v8a", totalRamMb = 12000, availRamMb = 6000,
            storageRootType = "private", ignoringBatteryOptimizations = true, isHyperOs = false, oemFamily = "GENERIC",
            readyModels = emptyList(), ggufCapabilities = com.tiggy.bako.engine.GgufBackendCapabilities(),
            activeComputeBackend = "auto", localApiRunning = false, localApiPort = 8080, localApiAuthRequired = false,
            apiRequestLogs = emptyList(), rawLogcat = ""
        )
        val pNoExit = DiagnosticsExporter.formatFeedbackPreview(baseData, "当前输入超过上下文预算，请缩短输入或新建会话", "chat")
        val pWithExit = DiagnosticsExporter.formatFeedbackPreview(
            baseData.copy(recentExitReasons = listOf(DiagnosticsExitReasonEntry("2026-12-20T00:00:00Z", "SIGNALED", 9, 100, 2000, "exit_self_1_2"))),
            "当前输入超过上下文预算，请缩短输入或新建会话",
            "chat"
        )
        assertEquals(pNoExit.fingerprint, pWithExit.fingerprint)

        val crashSig = DiagnosticsExporter.formatFeedbackPreview(
            baseData.copy(recentExitReasons = listOf(DiagnosticsExitReasonEntry("2026-12-20T00:00:00Z", "CRASH_NATIVE", 6, 100, 2000, "crash"))),
            "Previous process exit: crash",
            "crash_exit"
        )
        val crashSegv = DiagnosticsExporter.formatFeedbackPreview(
            baseData.copy(recentExitReasons = listOf(DiagnosticsExitReasonEntry("2026-12-20T00:00:00Z", "CRASH_NATIVE", 11, 100, 2000, "crash"))),
            "Previous process exit: crash",
            "crash_exit"
        )
        assertEquals(crashSig.fingerprint, crashSegv.fingerprint)
        val crashAnr = DiagnosticsExporter.formatFeedbackPreview(
            baseData.copy(recentExitReasons = listOf(DiagnosticsExitReasonEntry("2026-12-20T00:00:00Z", "ANR", 0, 100, 2000, "anr"))),
            "Previous process exit: crash",
            "crash_exit"
        )
        assertNotEquals(crashSig.fingerprint, crashAnr.fingerprint)
    }

    @Test
    fun localApiNotificationDedupAndBenignExitSelfFilter() {
        val sig1 = com.tiggy.bako.api.localApiNotificationSignature("127.0.0.1", 8080, 0)
        val sig2 = com.tiggy.bako.api.localApiNotificationSignature("127.0.0.1", 8080, 1)
        assertFalse(com.tiggy.bako.api.shouldPostLocalApiNotificationUpdate(sig1, sig1))
        assertTrue(com.tiggy.bako.api.shouldPostLocalApiNotificationUpdate(sig1, sig2))
        assertTrue(com.tiggy.bako.api.shouldPostLocalApiNotificationUpdate(null, sig1))

        assertTrue(DiagnosticsExporter.isBenignProcessExit(android.app.ApplicationExitInfo.REASON_SIGNALED, 9, 3_000_000L, "exit_self_18054_10628"))
        assertFalse(DiagnosticsExporter.isBenignProcessExit(android.app.ApplicationExitInfo.REASON_SIGNALED, 9, 3_000_000L, "exit_self_corrupted_reason"))
        assertFalse(DiagnosticsExporter.isBenignProcessExit(android.app.ApplicationExitInfo.REASON_CRASH_NATIVE, 6, 3_000_000L, "crash"))
    }
}
