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
        assertEquals(255, ChatEngineGuards.clampMaxNewTokens(512, 256))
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
}
