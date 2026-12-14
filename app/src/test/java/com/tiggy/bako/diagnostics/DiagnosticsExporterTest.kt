package com.tiggy.bako.diagnostics

import com.tiggy.bako.engine.GgufBackendCapabilities
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.zip.ZipInputStream

class DiagnosticsExporterTest {

    @Test
    fun redactor_stripsAllSensitiveCredentialsPathsEmailsAndLanIpsWhileKeepingLoopback() {
        val raw = """
            openai=sk-proj1234567890abcdef123456
            anthropic=sk-ant-api03-abcdef1234567890xyz
            gemini=AIzaSyDummyKey1234567890abcdefghi
            hf=hf_AbCdEfGhIjKlMnOpQrStUvWx
            local=omni-0123456789abcdef0123456789abcdef
            bako=bako-fedcba9876543210fedcba9876543210
            Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.payload.sig
            x-api-key: super-secret-header-token
            {"apiKey": "my-secret-1", "api_key": "my-secret-2", "token": "tok-3", "password": "pw4", "secret": "sec5"}
            -----BEGIN PRIVATE KEY-----
            MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQCtestkeydata
            -----END PRIVATE KEY-----
            contact=alice.dev@example.com
            mac=/Users/alice/projects/bako/secret.txt
            linux=/home/bob/models/test.gguf
            win=C:\Users\charlie\AppData\bako.json
            lan1=192.168.1.42 lan2=10.0.0.15 lan3=172.16.4.9 loopback=127.0.0.1
        """.trimIndent()

        val redacted = DiagnosticsRedactor.redact(raw, maskLanIps = true)

        assertFalse(redacted.contains("sk-proj1234567890"))
        assertFalse(redacted.contains("sk-ant-api03-abcdef"))
        assertFalse(redacted.contains("AIzaSyDummyKey"))
        assertFalse(redacted.contains("hf_AbCdEfGhIjKl"))
        assertFalse(redacted.contains("omni-0123456789abcdef"))
        assertFalse(redacted.contains("bako-fedcba9876543210"))
        assertFalse(redacted.contains("eyJhbGciOiJIUzI1NiI"))
        assertFalse(redacted.contains("super-secret-header-token"))
        assertFalse(redacted.contains("my-secret-1"))
        assertFalse(redacted.contains("my-secret-2"))
        assertFalse(redacted.contains("tok-3"))
        assertFalse(redacted.contains("pw4"))
        assertFalse(redacted.contains("sec5"))
        assertFalse(redacted.contains("MIIEvQIBADANBgkqhkiG9w0"))
        assertFalse(redacted.contains("alice.dev@example.com"))
        assertFalse(redacted.contains("/Users/alice/"))
        assertFalse(redacted.contains("/home/bob/"))
        assertFalse(redacted.contains("C:\\Users\\charlie\\"))
        assertFalse(redacted.contains("192.168.1.42"))
        assertFalse(redacted.contains("10.0.0.15"))
        assertFalse(redacted.contains("172.16.4.9"))

        // Structure & loopback address must be preserved.
        assertTrue(redacted.contains("Authorization: Bearer [REDACTED_TOKEN]"))
        assertTrue(redacted.contains("x-api-key: [REDACTED_API_KEY]"))
        assertTrue(redacted.contains("[REDACTED_PRIVATE_KEY]"))
        assertTrue(redacted.contains("[REDACTED_EMAIL]"))
        assertTrue(redacted.contains("/Users/[REDACTED]/projects/bako/secret.txt"))
        assertTrue(redacted.contains("/home/[REDACTED]/models/test.gguf"))
        assertTrue(redacted.contains("C:\\Users\\[REDACTED]\\AppData\\bako.json"))
        assertTrue(redacted.contains("loopback=127.0.0.1"))

        // Optional maskLanIps = false leaves LAN IPs readable while still redacting secrets.
        val unmaskedLan = DiagnosticsRedactor.redact("lan=192.168.1.42 key=sk-1234567890abcdef", maskLanIps = false)
        assertTrue(unmaskedLan.contains("192.168.1.42"))
        assertFalse(unmaskedLan.contains("sk-1234567890abcdef"))
    }

    @Test
    fun redactor_truncateUtf8Tail_enforcesByteBudgetOnMultiByteChars() {
        val sample = "诊断日志条目-中文测试\n".repeat(500)
        val truncated = DiagnosticsRedactor.truncateUtf8Tail(sample, maxBytes = 256)
        val utf8Bytes = truncated.toByteArray(StandardCharsets.UTF_8)
        assertTrue("Expected <= 256 UTF-8 bytes, got ${utf8Bytes.size}", utf8Bytes.size <= 256)
        assertTrue(truncated.contains("[truncated to last 256 bytes]"))
        assertFalse(truncated.contains('\uFFFD'))
    }

    @Test
    fun writeBundleZip_packagesAllFourRedactedEntriesWithValidJsonAndSizeCap() {
        val tmpDir = Files.createTempDirectory("bako-diag-test").toFile()
        try {
            val zipFile = File(tmpDir, "bako-diagnostics-test.zip")
            val hugeLogcat = buildString {
                repeat(4000) { idx ->
                    appendLine("D/BakoEngine: frame=$idx status=ok user=/Users/privateuser/dev/file.kt")
                }
                appendLine("I/Bako: Authorization: Bearer sk-secret-token-1234567890abcdef")
                appendLine("I/Bako: client at 192.168.88.12 connected to 127.0.0.1:11435")
            }

            val data = DiagnosticsBundleData(
                generatedAtIso = "2026-04-12T10:00:00Z",
                appVersionName = "0.2.5",
                appVersionCode = 7L,
                androidSdkInt = 35,
                androidRelease = "15",
                deviceBrand = "Xiaomi",
                deviceModel = "24031PN0DC",
                socModel = "SM8650",
                primaryAbi = "arm64-v8a",
                totalRamMb = 16384L,
                availRamMb = 9200L,
                storageRootType = "private",
                ignoringBatteryOptimizations = true,
                isHyperOs = true,
                oemFamily = "Xiaomi",
                readyModels = listOf(
                    DiagnosticsModelEntry("qwen3-8b-q4", "chat", "llama.cpp", supportsVision = false, contextLength = 32768),
                    DiagnosticsModelEntry("wan22-ti2v-5b", "video", "stable-diffusion.cpp"),
                    DiagnosticsModelEntry("sensevoice-small", "asr", "sherpa-onnx")
                ),
                ggufCapabilities = GgufBackendCapabilities(
                    hasKleidiAi = true,
                    hasVulkan = true,
                    vulkanName = "Adreno 750",
                    hasOpenCl = true,
                    openClName = "QUALCOMM Adreno",
                    hasHexagonCompiled = true,
                    hasHexagonRuntime = true,
                    hasHexagonFastRpc = true,
                    recommendedThreads = 6
                ),
                activeComputeBackend = "auto",
                localApiRunning = true,
                localApiPort = 11435,
                localApiAuthRequired = true,
                apiRequestLogs = listOf(
                    DiagnosticsApiLogEntry(
                        timestampMs = 1_775_988_000_000L,
                        statusCode = 200,
                        method = "POST",
                        path = "/v1/messages?api_key=sk-leak1234567890abcdef",
                        durationMs = 420L
                    )
                ),
                rawLogcat = hugeLogcat
            )

            DiagnosticsExporter.writeBundleZip(data, zipFile, maxLogcatBytes = 8192)
            assertTrue(zipFile.isFile && zipFile.length() > 0L)

            val entries = linkedMapOf<String, String>()
            ZipInputStream(zipFile.inputStream()).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    entries[entry.name] = zis.readBytes().toString(StandardCharsets.UTF_8)
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }

            assertEquals(
                setOf(
                    DiagnosticsExporter.ENTRY_SUMMARY,
                    DiagnosticsExporter.ENTRY_ENGINES,
                    DiagnosticsExporter.ENTRY_API_REQUESTS,
                    DiagnosticsExporter.ENTRY_APP_LOGCAT
                ),
                entries.keys
            )

            val summary = JSONObject(entries[DiagnosticsExporter.ENTRY_SUMMARY]!!)
            assertEquals("0.2.5", summary.getString("app_version"))
            assertEquals(35, summary.getInt("android_sdk"))
            assertEquals("SM8650", summary.getString("soc_model"))
            assertTrue(summary.getBoolean("is_hyperos"))
            assertTrue(summary.getBoolean("ignoring_battery_optimizations"))
            assertEquals(3, summary.getInt("ready_model_total"))
            assertEquals(1, summary.getJSONObject("ready_model_count_by_modality").getInt("chat"))
            assertEquals(1, summary.getJSONObject("ready_model_count_by_modality").getInt("video"))

            val engines = JSONObject(entries[DiagnosticsExporter.ENTRY_ENGINES]!!)
            assertEquals(3, engines.getJSONArray("ready_models").length())
            assertTrue(engines.getJSONObject("gguf_capabilities").getBoolean("has_kleidiai"))
            assertEquals("auto", engines.getString("active_compute_backend"))
            val localApi = engines.getJSONObject("local_api")
            assertTrue(localApi.getBoolean("running"))
            assertEquals(11435, localApi.getInt("port"))
            assertTrue(localApi.getBoolean("auth_required"))
            assertFalse(localApi.has("api_token"))

            val apiLog = entries[DiagnosticsExporter.ENTRY_API_REQUESTS]!!
            assertTrue(apiLog.contains("200 POST /v1/messages"))
            assertFalse(apiLog.contains("sk-leak1234567890abcdef"))

            val logcat = entries[DiagnosticsExporter.ENTRY_APP_LOGCAT]!!
            assertTrue(logcat.toByteArray(StandardCharsets.UTF_8).size <= 8192)
            assertFalse(logcat.contains("privateuser"))
            assertFalse(logcat.contains("sk-secret-token"))
            assertFalse(logcat.contains("192.168.88.12"))
            assertTrue(logcat.contains("Authorization: Bearer [REDACTED_TOKEN]"))
            assertTrue(logcat.contains("127.0.0.1:11435"))
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun feedbackPreview_redactsSecretsIncludesExitReasonsAndBoundsGitHubUrl() {
        val data = DiagnosticsBundleData(
            generatedAtIso = "2026-12-15T00:00:00Z",
            appVersionName = "0.2.8",
            appVersionCode = 10L,
            androidSdkInt = 37,
            androidRelease = "17",
            deviceBrand = "Xiaomi",
            deviceModel = "24031PN0DC",
            socModel = "SM8650",
            primaryAbi = "arm64-v8a",
            totalRamMb = 15522L,
            availRamMb = 4900L,
            storageRootType = "private",
            ignoringBatteryOptimizations = true,
            isHyperOs = true,
            oemFamily = "Xiaomi",
            readyModels = listOf(DiagnosticsModelEntry("nanbeige4.3-3b", "chat", "llama.cpp")),
            ggufCapabilities = GgufBackendCapabilities(hasVulkan = true, hasOpenCl = true),
            activeComputeBackend = "auto",
            localApiRunning = false,
            localApiPort = 11435,
            localApiAuthRequired = false,
            apiRequestLogs = emptyList(),
            rawLogcat = "E/Bako: token=ghp_1234567890abcdefghijklmno path=/sdcard/Download/Bako/workspaces/private-proj/a.kt",
            recentExitReasons = listOf(
                DiagnosticsExitReasonEntry("2026-12-14T23:55:00Z", "LOW_MEMORY_LMK", 9, 5120L, 6400L, "killed by lmkd")
            )
        )
        val preview = DiagnosticsExporter.formatFeedbackPreview(
            data = data,
            errorSummary = "Crash with key sk-ant-api03-secret1234567890",
            category = "ocr"
        )
        assertTrue(preview.markdownSummary.contains("LOW_MEMORY_LMK"))
        assertFalse(preview.markdownSummary.contains("ghp_1234567890"))
        assertFalse(preview.markdownSummary.contains("private-proj"))
        assertFalse(preview.markdownSummary.contains("sk-ant-api03-secret"))
        val url = DiagnosticsExporter.buildGitHubIssueUrl(preview, userNote = "x".repeat(2000))
        assertTrue(url.startsWith(DiagnosticsExporter.GITHUB_NEW_ISSUE_URL))
        assertTrue("GitHub issue URL must stay bounded below HTTP 414 threshold", url.length < 8192)
    }
}
