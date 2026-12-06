package com.tiggy.qwenimage

import com.tiggy.qwenimage.api.LocalApiProtocol
import com.tiggy.qwenimage.data.GgufHeaderParser
import com.tiggy.qwenimage.data.HubSearchCategory
import com.tiggy.qwenimage.data.HuggingFaceHubClient
import com.tiggy.qwenimage.data.LlmCatalog
import com.tiggy.qwenimage.data.LlmConversation
import com.tiggy.qwenimage.data.LlmModelEngine
import com.tiggy.qwenimage.data.splitReasoning
import com.tiggy.qwenimage.engine.AudioRecorderHelper
import com.tiggy.qwenimage.engine.GgufBackendCapabilities
import com.tiggy.qwenimage.engine.GgufComputeBackend
import com.tiggy.qwenimage.engine.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

/**
 * Property-based & regression invariant test suite turning every fixed bug across the
 * Qwen4-35B-A3B, Hexagon/Hetero backend, Hub split-GGUF, and WAV resampling stack
 * into randomized generative properties.
 */
class Qwen4AndBugRegressionPropertyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun treeJson(entries: List<Pair<String, Long>>): String =
        JSONArray().apply {
            entries.forEach { (path, size) ->
                put(JSONObject().put("type", "file").put("path", path).put("size", size))
            }
        }.toString()

    /**
     * Property 1 (Split-GGUF grouping completeness / incompleteness + MTP/engram filtering):
     * For arbitrary shard count N in [2..12], arbitrary shuffling, and optional missing/duplicated shards:
     *  - Complete [1..N] sets always collapse into exactly 1 downloadable option (splitWarning == null)
     *    whose files start with shards [1..N] in strict ascending order.
     *  - Any missing shard or duplicate index always sets splitWarning != null (blocked from download).
     *  - Standalone MTP/ and engram/ files are never exposed as runnable chat options.
     */
    @Test
    fun propertySplitGgufGroupingAndSidecarFiltering() {
        val rng = Random(0x517_660FL)
        val quants = listOf("UD-IQ2_XXS", "UD-IQ1_S", "Q4_K_M", "Q2_K", "Q3_K_S")
        repeat(250) { iter ->
            val total = rng.nextInt(2, 12)
            val quant = quants[rng.nextInt(quants.size)]
            val isQwen4 = iter % 2 == 0
            val repo = if (isQwen4) "unsloth/Qwen4-35B-A3B-GGUF" else "org/SomeModel-GGUF"
            val makeComplete = rng.nextBoolean()

            val indices = (1..total).toMutableList()
            if (!makeComplete) {
                if (rng.nextBoolean()) {
                    indices.removeAt(rng.nextInt(indices.size))
                } else {
                    indices[rng.nextInt(indices.size)] = indices.first()
                    if (indices.sorted() == (1..total).toList()) indices.removeAt(indices.lastIndex)
                }
            }
            val entries = indices.shuffled(rng).map { idx ->
                val sz = if (isQwen4 && total == 2 && idx == 2) 11_520_258_240L else 2_000_000_000L + idx * 1000L
                "$quant/Model-$quant-${idx.toString().padStart(5, '0')}-of-${total.toString().padStart(5, '0')}.gguf" to sz
            }.toMutableList()
            // Sidecars that must ALWAYS be filtered out
            entries += "MTP/mtp-Qwen4-Q8_0.gguf" to 500_000_000L
            entries += "sub/mtp/mtp-F16.gguf" to 500_000_000L
            entries += "engram/table.gguf" to 1_000_000_000L
            entries += "imatrix.gguf" to 100_000_000L

            val options = HuggingFaceHubClient.parseRepoTree(repo, "main", treeJson(entries), HubSearchCategory.GgufChat)
            assertEquals("Expected exactly 1 grouped option (iter=$iter)", 1, options.size)
            val opt = options.single()
            assertFalse(opt.entryFile.lowercase().contains("mtp"))
            assertFalse(opt.entryFile.lowercase().contains("engram"))
            if (makeComplete) {
                assertNull("Complete split must not warn (iter=$iter)", opt.splitWarning)
                assertEquals(total, opt.files.size)
                assertTrue(opt.entryFile.contains("-00001-of-"))
                if (isQwen4 && total == 2) {
                    // Property 3: Qwen4 lazy PLE runtime RAM strictly excludes the 11.52 GB PLE shard
                    assertNotNull(opt.runtimeRamBytesOverride)
                    assertTrue(opt.runtimeBytesForFit < opt.totalBytes)
                    assertEquals(opt.files[0].size, opt.runtimeBytesForFit)
                }
            } else {
                assertNotNull("Incomplete/duplicate split must warn (iter=$iter)", opt.splitWarning)
            }
        }
    }

    /**
     * Property 2 (mmproj-F16 vs mmproj-BF16 vs Q8_0 disambiguation, including adversarial dir names):
     * Regression for `"mmproj-bf16.gguf".contains("f16")` bug AND directory-name `"BF16/mmproj-F16.gguf"` counterexample.
     */
    @Test
    fun propertyMmprojPreferenceStrictlyOrdersQ8OverF16OverBf16() {
        val rng = Random(0xF16_BF16L)
        val dirs = listOf("", "mmproj/", "BF16/", "F16/", "weights/BF16/")
        repeat(200) {
            val hasQ8 = rng.nextBoolean()
            val entries = buildList {
                add("Q4_K_M/Model-Q4_K_M.gguf" to 4_000_000_000L)
                add("${dirs[rng.nextInt(dirs.size)]}mmproj-BF16.gguf" to 902_000_000L)
                add("${dirs[rng.nextInt(dirs.size)]}mmproj-F32.gguf" to 1_786_000_000L)
                add("${dirs[rng.nextInt(dirs.size)]}mmproj-F16.gguf" to 899_000_000L)
                if (hasQ8) add("${dirs[rng.nextInt(dirs.size)]}mmproj-Q8_0.gguf" to 510_000_000L)
            }.shuffled(rng)

            val opt = HuggingFaceHubClient.parseRepoTree(
                "unsloth/Qwen4-35B-A3B-GGUF", "main", treeJson(entries), HubSearchCategory.GgufChat
            ).single()
            val chosen = opt.metadata["mmprojFile"].orEmpty().lowercase()
            if (hasQ8) {
                assertTrue("Expected Q8_0 mmproj, got $chosen", chosen.endsWith("mmproj-q8_0.gguf"))
            } else {
                assertTrue("Expected F16 (not BF16) mmproj, got $chosen", chosen.endsWith("mmproj-f16.gguf"))
            }
        }
    }

    /**
     * Property 4 (Backend enum preference round-trip + exhaustive 2^3 capability selectability lattice):
     */
    @Test
    fun propertyBackendPrefBijectionAndCapabilityLattice() {
        val rng = Random(0xBACE_4D00L)
        for (b in GgufComputeBackend.entries) {
            assertEquals(b, GgufComputeBackend.fromPref(b.prefKey, legacyGpuFlag = false))
            assertEquals(b, GgufComputeBackend.fromPref(b.prefKey.uppercase(), legacyGpuFlag = true))
            assertEquals(b, GgufComputeBackend.fromPref(b.name, legacyGpuFlag = false))
        }
        repeat(300) {
            val len = rng.nextInt(0, 24)
            val s = (0 until len).map { ('a'..'z').random(rng) }.joinToString("")
            if (GgufComputeBackend.entries.none { it.prefKey.equals(s, true) || it.name.equals(s, true) }) {
                assertEquals(GgufComputeBackend.Auto, GgufComputeBackend.fromPref(s, legacyGpuFlag = false))
                assertEquals(GgufComputeBackend.OpenCl, GgufComputeBackend.fromPref(s, legacyGpuFlag = true))
            }
        }
        for (vk in listOf(false, true)) {
            for (cl in listOf(false, true)) {
                for (hx in listOf(false, true)) {
                    val caps = GgufBackendCapabilities(hasVulkan = vk, hasOpenCl = cl, hasHexagonRuntime = hx)
                    assertTrue(caps.isSelectable(GgufComputeBackend.Auto))
                    assertTrue(caps.isSelectable(GgufComputeBackend.Cpu))
                    assertEquals(vk, caps.isSelectable(GgufComputeBackend.Vulkan))
                    assertEquals(cl, caps.isSelectable(GgufComputeBackend.OpenCl))
                    assertEquals(hx, caps.isSelectable(GgufComputeBackend.HexagonNpu))
                    assertEquals(hx && cl, caps.isSelectable(GgufComputeBackend.HeteroNpuGpuCpu))
                }
            }
        }
    }

    /**
     * Property 5 (WAV PCM16 / IEEE-Float32 resampler invariants — SenseVoice 24kHz crash + all 4 counterexamples):
     */
    @Test
    fun propertyWavResamplerProducesValidMono16kUnderAdversarialInputs() {
        val rng = Random(0x16000_001L)
        val sampleRates = intArrayOf(8000, 11025, 16000, 22050, 24000, 32000, 44100, 48000)

        fun buildCustomWav(
            audioFormat: Int,
            channels: Int,
            sampleRate: Int,
            bitsPerSample: Int,
            payload: ByteArray,
            dataBeforeFmt: Boolean,
            includeZeroJunk: Boolean
        ): ByteArray {
            val fmtPayload = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
                putShort(audioFormat.toShort())
                putShort(channels.toShort())
                putInt(sampleRate)
                putInt(sampleRate * channels * (bitsPerSample / 8))
                putShort((channels * (bitsPerSample / 8)).toShort())
                putShort(bitsPerSample.toShort())
            }.array()
            fun chunk(tag: String, body: ByteArray): ByteArray {
                val out = ByteArrayOutputStream()
                out.write(tag.toByteArray(Charsets.US_ASCII))
                out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(body.size).array())
                out.write(body)
                if (body.size % 2 == 1) out.write(0)
                return out.toByteArray()
            }
            val body = ByteArrayOutputStream()
            if (includeZeroJunk) body.write(chunk("JUNK", ByteArray(0)))
            if (dataBeforeFmt) {
                body.write(chunk("data", payload))
                body.write(chunk("fmt ", fmtPayload))
            } else {
                body.write(chunk("fmt ", fmtPayload))
                body.write(chunk("data", payload))
            }
            val bodyBytes = body.toByteArray()
            val riff = ByteArrayOutputStream()
            riff.write("RIFF".toByteArray(Charsets.US_ASCII))
            riff.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(4 + bodyBytes.size).array())
            riff.write("WAVE".toByteArray(Charsets.US_ASCII))
            riff.write(bodyBytes)
            return riff.toByteArray()
        }

        repeat(80) { iter ->
            val sr = sampleRates[rng.nextInt(sampleRates.size)]
            val ch = rng.nextInt(1, 5)
            val isFloat = rng.nextBoolean()
            val frames = rng.nextInt(sr / 20, sr / 4)
            val bits = if (isFloat) 32 else 16
            val fmt = if (isFloat) 3 else 1
            val payload = ByteBuffer.allocate(frames * ch * (bits / 8)).order(ByteOrder.LITTLE_ENDIAN).apply {
                for (i in 0 until frames * ch) {
                    if (isFloat) {
                        val v = when {
                            iter % 7 == 0 && i == 0 -> Float.NaN
                            iter % 7 == 0 && i == 1 -> Float.POSITIVE_INFINITY
                            iter % 7 == 0 && i == 2 -> Float.NEGATIVE_INFINITY
                            else -> (rng.nextFloat() * 2.4f - 1.2f)
                        }
                        putFloat(v)
                    } else {
                        putShort(rng.nextInt(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt() + 1).toShort())
                    }
                }
            }.array()

            val src = File(tempFolder.root, "in_$iter.wav")
            val dst = File(tempFolder.root, "out_$iter.wav")
            src.writeBytes(buildCustomWav(fmt, ch, sr, bits, payload, dataBeforeFmt = iter % 5 == 0, includeZeroJunk = iter % 3 == 0))

            if (iter == 0) {
                assertFalse(AudioRecorderHelper.resamplePcmWavToMono16k(src, dst, maxDurationSec = 0))
                assertFalse(AudioRecorderHelper.resamplePcmWavToMono16k(src, dst, maxDurationSec = -5))
            }

            assertTrue("Resample failed for sr=$sr ch=$ch float=$isFloat", AudioRecorderHelper.resamplePcmWavToMono16k(src, dst))
            assertTrue("Output must be valid 16k mono PCM16 WAV", AudioRecorderHelper.isMono16kPcm16Wav(dst))

            val expectedDur = frames.toDouble() / sr.toDouble()
            val outSamples = (dst.length() - 44L) / 2L
            val actualDur = outSamples.toDouble() / 16_000.0
            assertTrue("Duration drift too high: expected=$expectedDur actual=$actualDur", abs(actualDur - expectedDur) < 0.01)
        }
    }

    /**
     * Property 6 (splitReasoning <think> parsing invariant):
     */
    @Test
    fun propertySplitReasoningHandlesBalancedAndStreamingThinkBlocks() {
        val rng = Random(0x7414C0L)
        repeat(200) {
            val thought = "step_${rng.nextInt(1000)}"
            val answer = "ans_${rng.nextInt(1000)}"
            val (a1, t1) = splitReasoning("<think>$thought</think>$answer")
            assertEquals(thought, t1)
            assertEquals(answer, a1)

            val (a2, t2) = splitReasoning("<think></think>$answer")
            assertEquals("", t2)
            assertEquals(answer, a2)

            val (a3, t3) = splitReasoning("<think>$thought")
            assertEquals(thought, t3)
            assertEquals("", a3)

            val (a4, t4) = splitReasoning(answer)
            assertEquals("", t4)
            assertEquals(answer, a4)
        }
    }

    /**
     * Property 7 (Built-in Qwen4-35B-A3B catalog manifest integrity):
     */
    @Test
    fun propertyBuiltInQwen4CatalogInvariantsHold() {
        val models = LlmCatalog.parse(File("src/main/assets/llm_models.json").readText())
        val q4 = models.firstOrNull { it.id == "qwen4-35b-a3b" }
        assertNotNull("Built-in qwen4-35b-a3b must exist", q4)
        q4!!
        assertEquals(LlmModelEngine.LlamaGguf, q4.engine)
        assertTrue(q4.artifacts.size >= 3)
        assertTrue(q4.artifacts.any { it.path.contains("-00001-of-00002.gguf") })
        assertTrue(q4.artifacts.any { it.path.contains("-00002-of-00002.gguf") })
        assertTrue(q4.artifacts.any { it.path == "mmproj-F16.gguf" })
        for (a in q4.artifacts) {
            assertTrue("Artifact size must be positive: ${a.path}", a.size > 0L)
            assertTrue("Artifact sha256 must be 64 hex chars: ${a.path}", a.sha256.matches(Regex("[0-9a-f]{64}")))
        }
    }

    /**
     * Property 8 (5-tier ReasoningEffort bijection, legacy JSON migration, and OpenAI/Anthropic parser invariants):
     */
    @Test
    fun propertyReasoningEffortRoundTripAndProtocolMapping() {
        for (e in ReasoningEffort.entries) {
            assertEquals(e, ReasoningEffort.fromRaw(e.apiValue))
            assertEquals(e, ReasoningEffort.fromRaw(e.apiValue.uppercase()))
            val conv = LlmConversation(id = "conv_${e.apiValue}", title = "T", modelId = "qwen4-35b-a3b", thinking = e.isEnabled, reasoningEffort = e)
            val restored = LlmConversation.fromJson(conv.toJson())
            assertEquals(e, restored.reasoningEffort)
            assertEquals(e.isEnabled, restored.thinking)
        }
        // Legacy JSON without reasoningEffort field migrates cleanly from boolean thinking
        val legacyOn = LlmConversation.fromJson(JSONObject().put("id", "c1").put("modelId", "m").put("thinking", true))
        assertEquals(ReasoningEffort.High, legacyOn.reasoningEffort)
        val legacyOff = LlmConversation.fromJson(JSONObject().put("id", "c2").put("modelId", "m").put("thinking", false))
        assertEquals(ReasoningEffort.Off, legacyOff.reasoningEffort)

        // OpenAI & Anthropic protocol effort parsing across all aliases
        val aliases = mapOf(
            "off" to ReasoningEffort.Off,
            "none" to ReasoningEffort.Off,
            "low" to ReasoningEffort.Low,
            "minimal" to ReasoningEffort.Low,
            "medium" to ReasoningEffort.Medium,
            "high" to ReasoningEffort.High,
            "xhigh" to ReasoningEffort.XHigh,
            "max" to ReasoningEffort.XHigh
        )
        aliases.forEach { (raw, expected) ->
            val oai = LocalApiProtocol.parseOpenAiChatRequest(
                JSONObject().put("model", "qwen4-35b-a3b").put("reasoning_effort", raw)
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            )
            assertEquals(expected, oai.reasoningEffort)
            assertEquals(expected.isEnabled, oai.thinking)

            val anth = LocalApiProtocol.parseAnthropicMessagesRequest(
                JSONObject().put("model", "qwen4-35b-a3b").put("output_config", JSONObject().put("effort", raw))
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "hi")))
            )
            assertEquals(expected, anth.reasoningEffort)
            assertEquals(expected.isEnabled, anth.thinking)
        }
    }

    /**
     * Property 9 (GGUF native capability extraction — model-specific English effort tiers & context window):
     */
    @Test
    fun propertyGgufModelCapabilityExtractionAndBinaryHeaderParsing() {
        // 1. Qwen4 native metadata (1M ctx, off/low/high/xhigh — no medium)
        val qwen4 = GgufHeaderParser.inferModelCapabilities(
            architecture = "qwen4exp",
            contextLength = 1_048_576,
            chatTemplate = "{%- if reasoning_effort not in ('xhigh', 'high', 'low', 'off') -%}"
        )
        assertEquals(1_048_576, qwen4.nativeContextLength)
        assertEquals("1M", qwen4.formatContextShort())
        assertEquals(listOf("off", "low", "high", "xhigh"), qwen4.effortOptions.map { it.label })
        assertTrue(qwen4.supportsThinking)

        // 2. Inkling-2-Mini native metadata (1M ctx, off/low/medium/high/xhigh)
        val inkling2 = GgufHeaderParser.inferModelCapabilities(
            architecture = "inkling2_loop",
            contextLength = 1_048_576,
            chatTemplate = """{%- set effort_map = {"none": 0.0, "minimal": 0.1, "low": 0.2, "medium": 0.7, "high": 0.9, "xhigh": 0.99, "max": 0.99} -%}"""
        )
        assertEquals(1_048_576, inkling2.nativeContextLength)
        assertEquals("1M", inkling2.formatContextShort())
        assertEquals(listOf("off", "low", "medium", "high", "xhigh"), inkling2.effortOptions.map { it.label })

        // 3. Qwen3-0.6B binary thinking model (40K ctx, off/on)
        val qwen3 = GgufHeaderParser.inferModelCapabilities(
            architecture = "qwen3",
            contextLength = 40_960,
            chatTemplate = "{%- if enable_thinking %}<think>\n</think>{% endif %}"
        )
        assertEquals(40_960, qwen3.nativeContextLength)
        assertEquals("40K", qwen3.formatContextShort())
        assertEquals(listOf("off", "on"), qwen3.effortOptions.map { it.label })
        assertEquals(ReasoningEffort.High, qwen3.normalize(ReasoningEffort.XHigh))
        assertEquals("on", qwen3.labelFor(ReasoningEffort.XHigh))

        // 4. GPT-OSS 3-tier effort model (off/low/medium/high)
        val gptOss = GgufHeaderParser.inferModelCapabilities(
            architecture = "gpt_oss",
            contextLength = 131_072,
            chatTemplate = "Reasoning: {{ reasoning_effort }} ('low', 'medium', 'high')"
        )
        assertEquals("128K", gptOss.formatContextShort())
        assertEquals(listOf("off", "low", "medium", "high"), gptOss.effortOptions.map { it.label })

        // 5. Max-tier model without xhigh (off/low/medium/high/max)
        val maxModel = GgufHeaderParser.inferModelCapabilities(
            architecture = "custom",
            contextLength = 200_000,
            chatTemplate = "reasoning_effort in ('low', 'medium', 'high', 'max')"
        )
        assertEquals("200K", maxModel.formatContextShort())
        assertEquals(listOf("off", "low", "medium", "high", "max"), maxModel.effortOptions.map { it.label })

        // 6. Pure instruct model (no thinking)
        val instruct = GgufHeaderParser.inferModelCapabilities(
            architecture = "llama",
            contextLength = 131_072,
            chatTemplate = "{% for m in messages %}{{ m.content }}{% endfor %}"
        )
        assertFalse(instruct.supportsThinking)
        assertEquals(listOf("off"), instruct.effortOptions.map { it.label })

        // 7. Real binary GGUF v3 header stream parsing with context_length & tokenizer.chat_template
        val baos = ByteArrayOutputStream()
        fun putU32(v: Int) = baos.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
        fun putU64(v: Long) = baos.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
        fun putStr(s: String) {
            val b = s.toByteArray(Charsets.UTF_8)
            putU64(b.size.toLong())
            baos.write(b)
        }
        baos.write("GGUF".toByteArray(Charsets.US_ASCII))
        putU32(3) // version
        putU64(0L) // tensor_count
        putU64(3L) // kv_count
        putStr("general.architecture"); putU32(8); putStr("qwen4exp")
        putStr("qwen4exp.context_length"); putU32(4); putU32(1_048_576)
        putStr("tokenizer.chat_template"); putU32(8); putStr("{% if reasoning_effort not in ('xhigh','high','low','off') %}")

        val parsed = GgufHeaderParser.parse(ByteArrayInputStream(baos.toByteArray()), readCapabilities = true)
        assertNotNull(parsed)
        assertEquals("qwen4exp", parsed!!.architecture)
        assertEquals(1_048_576, parsed.contextLength)
        assertTrue(parsed.chatTemplate!!.contains("xhigh"))
        val derived = GgufHeaderParser.inferModelCapabilities(parsed.architecture, parsed.contextLength, parsed.chatTemplate)
        assertEquals(listOf("off", "low", "high", "xhigh"), derived.effortOptions.map { it.label })
        assertEquals("1M", derived.formatContextShort())
    }
}
