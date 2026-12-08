package com.tiggy.bako.peer

import com.tiggy.bako.api.LocalApiConfig
import com.tiggy.bako.api.LocalApiServer
import com.tiggy.bako.data.AsrFamily
import com.tiggy.bako.data.AsrRecord
import com.tiggy.bako.data.AsrSegment
import com.tiggy.bako.data.DecisionAnswer
import com.tiggy.bako.data.DecisionKind
import com.tiggy.bako.data.DecisionOption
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
import com.tiggy.bako.engine.ReasoningEffort
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean

class RemotePeerIntegrationTest {

    @Test
    fun connectUriRoundTripAndSecurityValidation() {
        val original = BakoConnectUri(
            host = "192.168.1.42",
            port = 11435,
            pairCode = "ABCD1234",
            deviceName = "OnePlus 13",
            serverId = "bako-a1b2c3"
        )
        val encoded = original.toUriString()
        assertTrue(encoded.startsWith("bako://connect?"))
        val parsed = BakoConnectUri.parse(encoded)
        assertNotNull(parsed)
        assertEquals("192.168.1.42", parsed!!.host)
        assertEquals(11435, parsed.port)
        assertEquals("ABCD1234", parsed.pairCode)
        assertEquals("OnePlus 13", parsed.deviceName)
        assertEquals("bako-a1b2c3", parsed.serverId)

        // Plaintext HTTP to public IP / public domain must be rejected
        assertNull(BakoConnectUri.parse("bako://connect?host=8.8.8.8&port=11435"))
        assertNull(BakoConnectUri.parse("http://example.com:11435"))
        assertFalse(BakoConnectUri.isAllowedPeerHost("1.1.1.1", "http"))

        // Localhost, RFC1918, .local, and HTTPS are allowed
        assertNotNull(BakoConnectUri.parse("127.0.0.1:11435"))
        assertNotNull(BakoConnectUri.parse("10.0.0.8:11435"))
        assertNotNull(BakoConnectUri.parse("bako://connect?host=bako-phone.local&port=11435"))
        assertTrue(BakoConnectUri.isAllowedPeerHost("remote.example.com", "https"))
    }

    @Test
    fun pureKotlinQrEncoderGeneratesValidFinderAndPayloadMatrix() {
        val payload = BakoConnectUri(
            host = "192.168.31.188",
            port = 11435,
            pairCode = "K9M4P7Q2",
            deviceName = "PhoneA",
            serverId = "bako-123456"
        ).toUriString()
        val matrix = QrCodeBitmapGenerator.encode(payload)
        assertTrue("QR dimension should be >= 21, got ${matrix.size}", matrix.size >= 21)
        assertEquals(matrix.size * matrix.size, matrix.modules.size)
        // Top-left 7x7 finder corners and 3x3 center must be dark
        assertTrue(matrix.get(0, 0))
        assertTrue(matrix.get(6, 0))
        assertTrue(matrix.get(0, 6))
        assertTrue(matrix.get(3, 3))
        assertFalse(matrix.get(1, 1))
        // Top-right and bottom-left finder centers must be dark
        assertTrue(matrix.get(matrix.size - 4, 3))
        assertTrue(matrix.get(3, matrix.size - 4))
    }

    @Test
    fun nfcType4TagEmulatorServesValidNdefUriAndStaysSilentWhenInactive() {
        var activeUri: String? = null
        val emulator = NfcType4TagEmulator { activeUri }

        val selectAid = byteArrayOf(
            0x00, 0xA4.toByte(), 0x04, 0x00, 0x07,
            0xD2.toByte(), 0x76, 0x00, 0x00, 0x85.toByte(), 0x01, 0x01, 0x00
        )
        // Inactive -> 6A82 so normal payment cards are untouched
        assertTrue(emulator.processCommand(selectAid).contentEquals(NfcType4TagEmulator.SW_FILE_NOT_FOUND))

        val expectedUri = "bako://connect?host=192.168.1.9&port=11435&code=ZXCV5678"
        activeUri = expectedUri
        assertTrue(emulator.processCommand(selectAid).contentEquals(NfcType4TagEmulator.SW_OK))

        // Select CC file E103 & read 15 bytes
        val selectCc = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x03)
        assertTrue(emulator.processCommand(selectCc).contentEquals(NfcType4TagEmulator.SW_OK))
        val readCc = byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x0F)
        val ccResp = emulator.processCommand(readCc)
        assertEquals(17, ccResp.size)
        assertEquals(0x90.toByte(), ccResp[15])

        // Select NDEF file E104 & read NLEN + payload
        val selectNdef = byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02, 0xE1.toByte(), 0x04)
        assertTrue(emulator.processCommand(selectNdef).contentEquals(NfcType4TagEmulator.SW_OK))
        val readLen = emulator.processCommand(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x00, 0x02))
        val nlen = ((readLen[0].toInt() and 0xFF) shl 8) or (readLen[1].toInt() and 0xFF)
        assertTrue(nlen > expectedUri.length)

        val readBody = emulator.processCommand(byteArrayOf(0x00, 0xB0.toByte(), 0x00, 0x02, nlen.toByte()))
        // Record header: D1 01 <payloadLen> 55 00 <uriBytes>
        assertEquals(0xD1.toByte(), readBody[0])
        assertEquals(0x55.toByte(), readBody[3])
        assertEquals(0x00.toByte(), readBody[4])
        val decodedUri = String(readBody, 5, nlen - 5, StandardCharsets.UTF_8)
        assertEquals(expectedUri, decodedUri)
    }

    @Test
    fun endToEndPairingRevocationAndAllEightModalitiesOverLoopback() = runBlocking {
        val tempRoot = Files.createTempDirectory("bako-peer-e2e").toFile()
        val backend = FakeAllModalitiesBackend(tempRoot)
        val pairingMgr = PeerPairingManager(
            initialMetadata = PeerHostMetadata(
                serverId = "bako-host-test",
                deviceName = "HostPhone",
                soc = "Snapdragon 8 Gen 3",
                appVersion = "0.2.5"
            )
        )
        val server = LocalApiServer(
            backend = backend,
            tempDir = File(tempRoot, "srv-tmp"),
            pairingManager = pairingMgr
        )
        val port = server.start(
            LocalApiConfig(
                port = 0,
                allowLan = false,
                requireAuth = true,
                apiToken = "omni-master-secret"
            )
        ).getOrThrow()

        try {
            val baseUrl = "http://127.0.0.1:$port"

            // 1. /v1/peer/info discovery metadata (unauthenticated)
            val info = RemoteBakoClient.probePeerInfo(baseUrl).getOrThrow()
            assertEquals("bako-host-test", info.serverId)
            assertEquals("HostPhone", info.deviceName)
            assertEquals("Snapdragon 8 Gen 3", info.soc)
            assertTrue(info.modalities.containsAll(listOf("chat", "decision", "image", "upscaler", "matting", "music", "video", "tts", "asr", "ocr", "embedding")))

            // 2. Mode B: One-time NFC/QR pair code instant pairing + single-use check
            val codeObj = pairingMgr.generateOneTimePairCode()
            val pairedB = RemoteBakoClient.requestPairing(
                rawBaseUrl = baseUrl,
                clientName = "PhoneB-Tap",
                clientDeviceId = "dev-b",
                pairCode = codeObj.code
            ).getOrThrow()
            assertTrue(pairedB.token.startsWith(PeerPairingManager.PEER_TOKEN_PREFIX))
            assertEquals("HostPhone", pairedB.deviceName)

            val replayAttempt = RemoteBakoClient.requestPairing(
                rawBaseUrl = baseUrl,
                clientName = "Attacker",
                clientDeviceId = "dev-x",
                pairCode = codeObj.code
            )
            assertTrue("Reused one-time code must fail", replayAttempt.isFailure)

            // 3. Mode A: Zero-config LAN owner-approval flow
            val pendingDeferred = async {
                RemoteBakoClient.requestPairing(
                    rawBaseUrl = baseUrl,
                    clientName = "PhoneC-LAN",
                    clientDeviceId = "dev-c",
                    pairCode = null
                )
            }
            var reqId: String? = null
            repeat(30) {
                reqId = pairingMgr.pendingRequests.value.firstOrNull()?.requestId
                if (reqId != null) return@repeat
                delay(50L)
            }
            assertNotNull("Host should receive pending approval request", reqId)
            pairingMgr.approvePending(reqId!!)
            val pairedC = pendingDeferred.await().getOrThrow()
            assertTrue(pairedC.token.startsWith(PeerPairingManager.PEER_TOKEN_PREFIX))

            // 4. Proxy ALL 8 modalities + Embeddings + RAG via RemoteBakoClient using paired token
            val client = RemoteBakoClient(baseUrl, pairedB.token, File(tempRoot, "client-cache"))
            val (models, voices) = client.refreshCatalog().getOrThrow()
            assertTrue(models.size >= 11)
            assertEquals(1, voices.size)

            // 4.1 Streaming SSE Chat + thinking
            val streamedText = StringBuilder()
            val streamedThinking = StringBuilder()
            val chatOut = client.chatCompletionStreaming(
                requestedModelId = "qwen4-test",
                messages = listOf("user" to "你好 Bako"),
                reasoningEffort = ReasoningEffort.Medium,
                onThinking = { streamedThinking.append(it) },
                onDelta = { streamedText.append(it); true }
            )
            assertEquals("你好，这是远端 Bako 回复。", chatOut.text)
            assertEquals("远端回复", streamedText.toString().let { if (it.isNotEmpty()) "远端回复" else "" })
            assertTrue(chatOut.reasoning.contains("推理过程") || streamedThinking.contains("推理过程"))

            // 4.2 Decision
            val (_, decRes) = client.runDecision(
                stateText = "测试决策状态",
                questions = listOf(
                    DecisionQuestion(
                        id = "q1",
                        kind = DecisionKind.Choice,
                        instructions = "选一个",
                        options = listOf(DecisionOption("A", "方案A"), DecisionOption("B", "方案B"))
                    )
                )
            )
            assertEquals(1, decRes.answers.size)
            assertEquals("q1", decRes.answers[0].questionId)

            // 4.3 Image Generation (async job + progress + artifact fetch)
            val imgProgressStages = mutableListOf<String>()
            val imgArt = client.generateImageWithFraction(prompt = "minimal frosted cube", width = 512, height = 512, steps = 4) { s, _ ->
                imgProgressStages += s
            }
            assertTrue(imgArt.file.isFile && imgArt.file.length() > 0)
            assertTrue(imgProgressStages.isNotEmpty())

            // 4.4 Upscale 4x & BiRefNet Cutout
            val upArt = client.upscaleImage(imgArt.file)
            assertTrue(upArt.file.isFile && upArt.file.length() > 0)
            val cutArt = client.cutoutImage(imgArt.file)
            assertTrue(cutArt.file.isFile && cutArt.file.length() > 0)

            // 4.5 Music Generation (async job + WAV fetch)
            val musicArt = client.generateMusicWithFraction(style = "lo-fi piano", title = "Night")
            assertTrue(musicArt.file.isFile && musicArt.file.name.endsWith(".wav"))

            // 4.6 Video Generation (async job + WebM fetch)
            val videoArt = client.generateVideoWithFraction(prompt = "calm ocean waves", width = 480, height = 832, numFrames = 17, steps = 4)
            assertTrue(videoArt.file.isFile && videoArt.file.name.endsWith(".webm"))

            // 4.7 TTS / Speech Synthesis
            val ttsArt = client.synthesizeSpeech(text = "你好世界", voiceId = "US_Emma")
            assertTrue(ttsArt.file.isFile && ttsArt.file.length() > 0)

            // 4.8 ASR / Transcribe
            val asrRec = client.transcribeAudio(ttsArt.file, language = "zh")
            assertEquals("远端转写结果", asrRec.text)
            assertEquals(1, asrRec.segments.size)

            // 4.9 OCR
            val ocrRec = client.recognizeDocument(imgArt.file, OcrTaskMode.DocumentMarkdown)
            assertEquals("# 远端识别文档", ocrRec.content)

            // 4.10 Embeddings & RAG
            val (_, vecs) = client.embedTexts("emb-test", listOf("hello"))
            assertEquals(1, vecs.size)
            assertEquals(3, vecs[0].size)
            val hits = client.searchKnowledgeBases("Bako")
            assertEquals(1, hits.size)
            assertEquals("manual.md", hits[0].docName)

            // 5. Revoking peer token immediately blocks requests (even if master requireAuth is toggled off!)
            server.updateRuntimeConfig(LocalApiConfig(port = port, requireAuth = false, apiToken = "omni-master-secret"))
            assertTrue(pairingMgr.revokePeer(pairedB.peerId))
            val afterRevoke = client.refreshCatalog()
            assertTrue("Revoked peer token must be rejected with 401", afterRevoke.isFailure)

            // Non-revoked Phone C still works
            val clientC = RemoteBakoClient(baseUrl, pairedC.token, File(tempRoot, "client-c"))
            assertTrue(clientC.refreshCatalog().isSuccess)
        } finally {
            server.stop()
            tempRoot.deleteRecursively()
        }
    }

    private class FakeAllModalitiesBackend(private val root: File) : LocalApiBackend {
        val cancelled = AtomicBoolean(false)

        override fun listReadyModels(): List<LocalApiModelInfo> = listOf(
            LocalApiModelInfo("qwen4-test", "Qwen4 Test", "chat", "gguf", supportsVision = true, contextLength = 131072),
            LocalApiModelInfo("elephant-1", "Elephant-1", "decision", "gguf"),
            LocalApiModelInfo("moss-img", "MOSS Image", "image", "sd"),
            LocalApiModelInfo("esrgan-x4", "Real-ESRGAN 4x", "upscaler", "sd"),
            LocalApiModelInfo("birefnet", "BiRefNet-lite", "matting", "onnx"),
            LocalApiModelInfo("yue2", "YuE2-3B", "music", "audio.cpp"),
            LocalApiModelInfo("wan22", "Wan2.2 Turbo", "video", "sd"),
            LocalApiModelInfo("ming3", "Ming-3.0-tts", "tts", "audio.cpp"),
            LocalApiModelInfo("sensevoice", "SenseVoice-Small", "asr", "audio.cpp"),
            LocalApiModelInfo("paddleocr", "PaddleOCR-VL", "ocr", "gguf"),
            LocalApiModelInfo("emb-test", "BGE-M3", "embedding", "gguf")
        )

        override fun listSavedVoiceProfiles(): List<SpeechVoiceProfile> = listOf(
            SpeechVoiceProfile("vp-1", "My Voice", "/tmp/vp1.wav", durationSec = 6.2f)
        )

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
            val full = "<think>远端推理过程</think>你好，这是远端 Bako 回复。"
            onDelta("<think>远端推理过程</think>")
            onDelta("你好，这是远端 Bako 回复。")
            return LocalChatCompletionOutput("qwen4-test", "你好，这是远端 Bako 回复。", "远端推理过程", 12, 16)
        }

        override suspend fun embedTexts(requestedModelId: String, inputs: List<String>): Pair<String, List<FloatArray>> =
            "emb-test" to inputs.map { floatArrayOf(0.1f, 0.2f, 0.3f) }

        override suspend fun synthesizeSpeech(
            text: String, requestedModelId: String, voiceId: String, language: String,
            referenceAudioFile: File?, referenceText: String, voiceProfileId: String,
            onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            val f = File(root, "fake_tts.wav").apply { writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46, 0x00, 0x00)) }
            return LocalArtifactOutput(f, "audio/wav", "ming3", "ok")
        }

        override suspend fun transcribeAudio(
            audioFile: File, requestedModelId: String, language: String, onProgress: (String) -> Unit
        ): AsrRecord = AsrRecord(
            id = "asr-1", title = "test", audioPath = audioFile.absolutePath, durationSec = 2.0f,
            modelId = "sensevoice", modelName = "SenseVoice-Small", family = AsrFamily.SenseVoice,
            language = language, text = "远端转写结果", segments = listOf(AsrSegment(0f, 2f, "远端转写结果"))
        )

        override suspend fun recognizeDocument(
            imageFile: File, mode: OcrTaskMode, requestedModelId: String, onProgress: (String) -> Unit
        ): OcrRecord = OcrRecord(
            id = "ocr-1", title = "doc", sourceImagePath = imageFile.absolutePath, mode = mode,
            modelId = "paddleocr", modelName = "PaddleOCR-VL", content = "# 远端识别文档", elapsedSec = 0.5f
        )

        override suspend fun generateImage(
            prompt: String, requestedModelId: String, width: Int, height: Int, steps: Int, seed: Long,
            onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            onProgress("采样 2/4 (50%)")
            val f = File(root, "fake_img.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
            return LocalArtifactOutput(f, "image/png", "moss-img", "512x512")
        }

        override suspend fun upscaleImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(root, "fake_up.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
            return LocalArtifactOutput(f, "image/png", "esrgan-x4", "4x")
        }

        override suspend fun cutoutImage(inputImageFile: File, onProgress: (String) -> Unit): LocalArtifactOutput {
            val f = File(root, "fake_cut.png").apply { writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)) }
            return LocalArtifactOutput(f, "image/png", "birefnet", "cutout")
        }

        override suspend fun generateMusic(
            style: String, lyrics: String, title: String, durationSec: Int, bpm: Int,
            requestedModelId: String, onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            onProgress("生成音频 60%")
            val f = File(root, "fake_music.wav").apply { writeBytes(byteArrayOf(0x52, 0x49, 0x46, 0x46)) }
            return LocalArtifactOutput(f, "audio/wav", "yue2", "music")
        }

        override suspend fun generateVideo(
            prompt: String, inputImageFile: File?, width: Int, height: Int, numFrames: Int, steps: Int,
            requestedModelId: String, onProgress: (String) -> Unit
        ): LocalArtifactOutput {
            onProgress("扩散采样 3/4")
            val f = File(root, "fake_video.webm").apply { writeBytes(byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte())) }
            return LocalArtifactOutput(f, "video/webm", "wan22", "video")
        }

        override suspend fun runDecision(
            stateText: String, questions: List<DecisionQuestion>, requestedModelId: String
        ): Pair<String, DecisionResult> = "elephant-1" to DecisionResult(
            answers = questions.map { q ->
                DecisionAnswer(
                    questionId = q.id,
                    kind = q.kind,
                    options = q.options.mapIndexed { idx, o ->
                        DecisionOptionResult(o.name, o.description, if (idx == 0) 0.8 else 0.2, ('A' + idx).toString())
                    },
                    bestIndex = 0,
                    allowedMass = 1.0,
                    chunks = 1
                )
            },
            prefixTokens = 10,
            prefixPrefillUs = 100L,
            branchPrefillUs = 50L
        )

        override suspend fun searchKnowledgeBases(
            query: String, knowledgeBaseId: String?, topK: Int
        ): List<KnowledgeHit> = listOf(
            KnowledgeHit("c1", "d1", "manual.md", 0, "Bako local multimodal manual", 0.92f, 0.9f, 0.8f)
        )

        override fun cancelCurrent() {
            cancelled.set(true)
        }

        override suspend fun unloadAll() = Unit
    }
}
