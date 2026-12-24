package com.tiggy.bako.engine

import com.tiggy.bako.data.BenchmarkModality
import com.tiggy.bako.data.GgufHeaderParser
import com.tiggy.bako.data.HubModelType
import com.tiggy.bako.data.HubSearchCategory
import com.tiggy.bako.data.HuggingFaceHubClient
import com.tiggy.bako.data.LiveBoardSource
import com.tiggy.bako.data.LiveLeaderboardClient
import com.tiggy.bako.data.LiveSpeechTrack
import com.tiggy.bako.data.ModelBenchmarkCatalog
import com.tiggy.bako.data.PackagedModelManifest
import com.tiggy.bako.data.SpeechFamily
import com.tiggy.bako.data.SpeechSettings
import com.tiggy.bako.data.SpeechTaskMode
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SpeechCommandTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun ming3ChineseSpeakCommandUsesTtsTemplateAndZeroExternalDeps() {
        val model = tempFolder.newFile("ming-3.0-tts-0.5b-q8_0.gguf")
        val out = File(tempFolder.root, "out.wav")
        val cmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Ming3Tts,
                modelPath = model,
                output = out,
                text = "傍晚的风从山口吹过来。",
                mode = SpeechTaskMode.Speak,
                language = "auto",
                seed = 1895L,
                guidanceScale = 2.0f,
                threads = 6,
                useVulkan = false
            )
        )
        assertEquals("audiocpp-jni", cmd.first())
        assertTrue(cmd.contains("--family") && cmd[cmd.indexOf("--family") + 1] == "ming3_tts")
        assertTrue(cmd.contains("--task") && cmd[cmd.indexOf("--task") + 1] == "tts")
        assertTrue(cmd.contains("--backend") && cmd[cmd.indexOf("--backend") + 1] == "cpu")
        assertTrue(cmd.contains("template_name=tts"))
        assertTrue(cmd.contains("language=zh"))
        assertTrue(cmd.contains("guidance_scale=2"))
        assertTrue(cmd.contains("seed=1895"))
    }

    @Test
    fun ming3EnglishAutoDefaultsToBuiltInIpVoiceForReliability() {
        val model = tempFolder.newFile("ming-3.0-tts-0.5b-q8_0.gguf")
        val out = File(tempFolder.root, "out_en.wav")
        val cmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Ming3Tts,
                modelPath = model,
                output = out,
                text = "Good evening. The harbor is quiet tonight.",
                mode = SpeechTaskMode.Speak,
                language = "auto"
            )
        )
        assertTrue(cmd.contains("template_name=ip"))
        assertTrue(cmd.contains("voice_id=US_Emma"))
        assertTrue(cmd.contains("language=en"))
    }

    @Test
    fun ming3DialectOmitsLanguageAndNeverMixesInstruct() {
        val model = tempFolder.newFile("ming-3.0-tts-0.5b-q8_0.gguf")
        val out = File(tempFolder.root, "out_yue.wav")
        val cmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Ming3Tts,
                modelPath = model,
                output = out,
                text = "今日天气真系好好。",
                mode = SpeechTaskMode.Speak,
                language = "zh",
                dialect = "cantonese",
                instruct = "should be ignored in dialect mode"
            )
        )
        assertTrue(cmd.contains("template_name=dialect"))
        assertTrue(cmd.contains("dialect=cantonese"))
        assertFalse(cmd.any { it.startsWith("language=") })
        assertFalse(cmd.any { it.startsWith("instruct=") })
    }

    @Test
    fun ming3VoiceCloneAndVoiceDesignCommands() {
        val model = tempFolder.newFile("ming-3.0-tts-0.5b-q8_0.gguf")
        val ref = tempFolder.newFile("ref.wav")
        val out = File(tempFolder.root, "out_clone.wav")

        val cloneCmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Ming3Tts,
                modelPath = model,
                output = out,
                text = "Hello cloned world.",
                mode = SpeechTaskMode.Clone,
                referenceAudio = ref,
                referenceText = "Original reference line."
            )
        )
        assertEquals("clon", cloneCmd[cloneCmd.indexOf("--task") + 1])
        assertEquals(ref.absolutePath, cloneCmd[cloneCmd.indexOf("--voice-ref") + 1])
        assertTrue(cloneCmd.contains("reference_text=Original reference line."))

        val designCmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Ming3Tts,
                modelPath = model,
                output = out,
                text = "Hello designed voice.",
                mode = SpeechTaskMode.Design,
                instruct = "A calm adult narrator with warm resonance."
            )
        )
        assertEquals("vdes", designCmd[designCmd.indexOf("--task") + 1])
        assertTrue(designCmd.contains("template_name=voice_design"))
        assertTrue(designCmd.contains("instruct=A calm adult narrator with warm resonance."))
    }

    @Test
    fun voxCpm2DesignAndUltimateCloneFormatting() {
        val model = tempFolder.newFile("voxcpm2-q8_0.gguf")
        val ref = tempFolder.newFile("ref2.wav")
        val out = File(tempFolder.root, "out_vox.wav")

        val designCmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.VoxCpm2,
                modelPath = model,
                output = out,
                text = "你好世界",
                mode = SpeechTaskMode.Design,
                instruct = "温柔女声"
            )
        )
        assertEquals("(温柔女声)你好世界", designCmd[designCmd.indexOf("--text") + 1])
        assertTrue(designCmd.contains("voxcpm2.mem_saver=true"))

        val cloneCmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.VoxCpm2,
                modelPath = model,
                output = out,
                text = "你好世界",
                mode = SpeechTaskMode.Clone,
                referenceAudio = ref,
                referenceText = "参考字幕"
            )
        )
        assertTrue(cloneCmd.contains("ultimate_clone=true"))
        assertEquals("参考字幕", cloneCmd[cloneCmd.indexOf("--reference-text") + 1])
    }

    @Test
    fun qwen3TtsBaseFallsBackToXVectorOnlyWhenTranscriptOmitted() {
        val model = tempFolder.newFile("qwen3-tts-12hz-0.6b-base-q8_0.gguf")
        val ref = tempFolder.newFile("ref3.wav")
        val out = File(tempFolder.root, "out_qwen.wav")

        val cmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Qwen3Tts,
                modelPath = model,
                output = out,
                text = "测试千问语音克隆",
                mode = SpeechTaskMode.Clone,
                referenceAudio = ref,
                qwenVariant = "base"
            )
        )
        assertEquals("clon", cmd[cmd.indexOf("--task") + 1])
        assertTrue(cmd.contains("x_vector_only_mode=true"))
        assertTrue(cmd.contains("qwen3_tts.mem_saver=true"))
    }

    @Test
    fun gradiumPhononResolvesParentDirWhenDefaultVoicePresent() {
        val dir = tempFolder.newFolder("phonon")
        val model = File(dir, "phonon-31m-en-q8_0.gguf").apply { writeText("stub") }
        File(dir, "default-voice.safetensors").writeText("stub")
        val out = File(tempFolder.root, "out_phonon.wav")

        val cmd = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.GradiumPhonon,
                modelPath = model,
                output = out,
                text = "Hello from Phonon."
            )
        )
        assertEquals(dir.absolutePath, cmd[cmd.indexOf("--model") + 1])
        assertEquals("gradium_phonon", cmd[cmd.indexOf("--family") + 1])
    }

    @Test
    fun progressParserTracksRealChunksAndWallTime() {
        val parser = SpeechProgressParser()
        val events = parser.feed(
            "[TRACE] ming3_tts.text.chunk_count 3\n" +
                "[TRACE] ming3_tts.text.chunk \"第一句\"\n" +
                "[TRACE] ming3_tts.text.chunk \"第二句\"\n" +
                "[TIMING] session.wall_ms 4200.5\n"
        ) + parser.finish()
        assertEquals(4, events.size)
        assertEquals(SpeechStage.Synthesizing, events[0].stage)
        assertEquals(3, events[0].chunkCount)
        assertEquals(1, events[1].chunkIndex)
        assertEquals(2, events[2].chunkIndex)
        assertEquals(SpeechStage.Done, events[3].stage)
        assertEquals(4.2005, events[3].seconds ?: 0.0, 0.001)
    }

    @Test
    fun stripMarkdownAndDetectLanguageWorkCleanly() {
        assertEquals("zh", detectDominantSpeechLanguage("你好，Omni Pocket 2026!"))
        assertEquals("en", detectDominantSpeechLanguage("Hello, Omni Pocket on Android."))
        assertEquals("ja", detectDominantSpeechLanguage("こんにちは、世界！"))
        assertEquals("ko", detectDominantSpeechLanguage("안녕하세요, 반갑습니다."))
        val plain = stripMarkdownForSpeech("## Title\n- **Bold** `code` [link](https://example.com)\n```kotlin\nval x = 1\n```")
        assertEquals("Title Bold code link", plain)
    }

    @Test
    fun builtInMingManifestAndHubExtractionAndLeaderboardParsing() {
        val manifestFile = File("src/main/assets/ming3_tts.json")
        val manifest = PackagedModelManifest.fromJson(JSONObject(manifestFile.readText()))
        assertEquals("ming3-tts-0.5b-q8_0-v1", manifest.modelId)
        assertEquals(MING3_BUILT_IN_MODEL_BYTES, manifest.totalBytes)

        val classified = GgufHeaderParser.classifyFile("ming-3.0-tts-0.5b-q8_0.gguf", null)
        assertEquals(HubModelType.SpeechTts, classified.suggestedType)
        assertEquals(SpeechFamily.Ming3Tts.wire, classified.metadata["family"])

        val treeJson = """
            [
              {"type":"file","path":"ming-3.0-tts-0.5b-bf16.gguf","size":2998284288,"lfs":{"size":2998284288,"oid":"43f108a4e6bb54af13071d0cb345a094e0b011b3b8318d8fb2c61753733f5312"}},
              {"type":"file","path":"ming-3.0-tts-0.5b-q8_0.gguf","size":1742280896,"lfs":{"size":1742280896,"oid":"fcf2aa25e8e9cf2065a936e506581735c64d6255fb7869f09fbb61a2dde09aa1"}}
            ]
        """.trimIndent()
        val opts = HuggingFaceHubClient.parseRepoTree("audio-cpp/Ming-3.0-TTS-0.5B-GGUF", "main", treeJson, HubSearchCategory.SpeechTts)
        assertEquals(2, opts.size)
        assertEquals("Q8_0", opts.first().quantTag)
        assertEquals(HubModelType.SpeechTts, opts.first().type)

        val fakeAaHtml = """
            "values":{"id":"m1","name":"Ming-3.0-tts","url":"/text-to-speech/models/ming-3-0-tts","rank":19,"elo":1075.17,"appearances":1200,"creator":{"name":"Ant Group"},"openWeights":true,"openWeightsUrl":null}
            "values":{"id":"m2","name":"Eleven v4","url":"/text-to-speech/models/eleven-v4","rank":7,"elo":1157.91,"appearances":2400,"creator":{"name":"ElevenLabs"},"openWeights":false,"openWeightsUrl":null}
        """.trimIndent()
        val entries = LiveLeaderboardClient.parseAaArenaLeaderboard(fakeAaHtml, BenchmarkModality.Speech)
        assertEquals(2, entries.size)
        val ming = entries.first { it.name == "Ming-3.0-tts" }
        assertTrue(ming.openWeights)
        assertEquals("audio-cpp/Ming-3.0-TTS-0.5B-GGUF", ming.huggingFaceRepo)
        assertEquals(HubSearchCategory.SpeechTts, ming.searchCategory)
        assertEquals(
            "https://artificialanalysis.ai/text-to-speech/leaderboard/controlled-voice",
            LiveLeaderboardClient.sourcePageUrl(LiveBoardSource.ArtificialAnalysis, BenchmarkModality.Speech, speechTrack = LiveSpeechTrack.ControlledVoice)
        )
        assertNotNull(ModelBenchmarkCatalog.matchRepoOrName("Ming-3.0-tts"))
        assertTrue(ModelBenchmarkCatalog.byModality(BenchmarkModality.Speech).size >= 6)

        val roundTrip = SpeechSettings.fromJson(
            SpeechSettings(modelId = "test-id", mode = SpeechTaskMode.Clone, dialect = "cantonese", seed = 42L).toJson()
        )
        assertEquals("test-id", roundTrip.modelId)
        assertEquals(SpeechTaskMode.Clone, roundTrip.mode)
        assertEquals("cantonese", roundTrip.dialect)
        assertEquals(42L, roundTrip.seed)
    }

    @Test
    fun lfm3AudioTtsCommandForcesCpuAndSupportsVoiceOrLanguageFallback() {
        val model = tempFolder.newFile("LFM3-Audio-2B-Q4_K_M.gguf")
        val out = File(tempFolder.root, "out_lfm3.wav")
        assertEquals(SpeechFamily.Lfm3Audio, SpeechFamily.detectFromName(model.name))

        val zhAuto = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Lfm3Audio,
                modelPath = model,
                output = out,
                text = "你好，这是一个测试。",
                mode = SpeechTaskMode.Speak,
                voiceId = "US_Emma", // incompatible Ming voice must be ignored
                useVulkan = true // LFM3 must force CPU
            )
        )
        assertEquals("lfm3_audio", zhAuto[zhAuto.indexOf("--family") + 1])
        assertEquals("tts", zhAuto[zhAuto.indexOf("--task") + 1])
        assertEquals("cpu", zhAuto[zhAuto.indexOf("--backend") + 1])
        assertFalse(zhAuto.contains("--voice-id"))
        assertTrue(zhAuto.contains("language=zh"))

        val explicitVoice = buildAudioCppTtsCommand(
            AudioCppTtsOptions(
                family = SpeechFamily.Lfm3Audio,
                modelPath = model,
                output = out,
                text = "Hello world",
                voiceId = "chinese_female"
            )
        )
        assertEquals("chinese_female", explicitVoice[explicitVoice.indexOf("--voice-id") + 1])
    }

    @Test
    fun streamingPlaybackFallsBackWhenBuilderPlayOrFirstWriteFails() {
        val outcome = StreamingPlaybackOutcome()
        assertFalse(outcome.recordWrite(0))
        assertFalse(outcome.recordWrite(-1))
        outcome.recordFailure()
        assertTrue(outcome.shouldFallbackToSavedFile)
        assertFalse(outcome.didAcceptAudio)
        assertFalse(outcome.failedAfterAcceptingAudio)
    }

    @Test
    fun streamingPlaybackNeverReplaysPartialAudioAfterFailure() {
        val outcome = StreamingPlaybackOutcome()
        assertTrue(outcome.recordWrite(1))
        assertFalse(outcome.recordWrite(2048)) // notify first write only
        outcome.recordFailure()
        assertFalse(outcome.shouldFallbackToSavedFile)
        assertTrue(outcome.failedAfterAcceptingAudio)
    }

    @Test
    fun stoppedStreamingPlaybackDoesNotReplaySavedFile() {
        val stoppedBeforeStart = StreamingPlaybackOutcome()
        stoppedBeforeStart.recordStop()
        assertFalse(stoppedBeforeStart.shouldFallbackToSavedFile)
        val stoppedAfterStart = StreamingPlaybackOutcome()
        stoppedAfterStart.recordWrite(2048)
        stoppedAfterStart.recordFailure()
        stoppedAfterStart.recordStop()
        assertFalse(stoppedAfterStart.shouldFallbackToSavedFile)
        assertFalse(stoppedAfterStart.failedAfterAcceptingAudio)
    }

    @Test
    fun streamingPrebufferPolicyWaitsOnSlowRtfAndStartsEarlyWhenFast() {
        val policy = StreamingPrebufferPolicy()
        assertFalse(policy.shouldStartPlayback(chunkCount = 2, bufferedAudioMs = 1_500L, steadyAudioMs = 750L, decodeElapsedMs = 300L, finished = false))
        assertFalse(policy.shouldStartPlayback(chunkCount = 3, bufferedAudioMs = 900L, steadyAudioMs = 600L, decodeElapsedMs = 200L, finished = false))
        // Bursty chunk 2 immediately after slow chunk 1 must NOT trigger early start (needs >= 3 chunks)
        assertFalse(policy.shouldStartPlayback(chunkCount = 2, bufferedAudioMs = 2_400L, steadyAudioMs = 1_200L, decodeElapsedMs = 200L, finished = false))
        // Fast steady-state decode (RTF 0.5 <= 0.8) across >= 3 chunks -> start streaming immediately
        assertTrue(policy.shouldStartPlayback(chunkCount = 3, bufferedAudioMs = 1_800L, steadyAudioMs = 1_200L, decodeElapsedMs = 600L, finished = false))
        // Slow decode (RTF 1.4 > 0.8) -> hold back to prevent stutter every two words
        assertFalse(policy.shouldStartPlayback(chunkCount = 4, bufferedAudioMs = 2_400L, steadyAudioMs = 1_800L, decodeElapsedMs = 2_520L, finished = false))
        // Finished -> always flush remaining audio
        assertTrue(policy.shouldStartPlayback(chunkCount = 1, bufferedAudioMs = 400L, steadyAudioMs = 0L, decodeElapsedMs = 900L, finished = true))
    }
}
