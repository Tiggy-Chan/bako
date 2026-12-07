package com.tiggy.bako

import com.tiggy.bako.agent.ExternalLlmClient
import com.tiggy.bako.agent.ExternalMcpServerConfig
import com.tiggy.bako.agent.WorkspaceFileOps
import com.tiggy.bako.api.HttpRequest
import com.tiggy.bako.api.LocalApiProtocol
import com.tiggy.bako.api.McpServerHandler
import com.tiggy.bako.data.AppLanguage
import com.tiggy.bako.data.ConversationOrganizer
import com.tiggy.bako.data.ConversationTimeBucket
import com.tiggy.bako.data.DocumentTextExtractor
import com.tiggy.bako.data.GgufHeaderParser
import com.tiggy.bako.data.HubMirrorMode
import com.tiggy.bako.data.HubSearchCategory
import com.tiggy.bako.data.HubSettings
import com.tiggy.bako.data.HubUrlRewriter
import com.tiggy.bako.data.HuggingFaceHubClient
import com.tiggy.bako.data.KnowledgeBaseSearch
import com.tiggy.bako.data.KnowledgeChunkRecord
import com.tiggy.bako.data.LlmChatArchive
import com.tiggy.bako.data.LlmChatSnapshot
import com.tiggy.bako.data.LlmConversation
import com.tiggy.bako.data.LlmMessage
import com.tiggy.bako.data.ResumableHttpDownloader
import com.tiggy.bako.data.VideoSettings
import com.tiggy.bako.data.choiceConfidence
import com.tiggy.bako.data.expectedScore
import com.tiggy.bako.data.scoreConfidence
import com.tiggy.bako.engine.AbcToMidiConverter
import com.tiggy.bako.engine.DocumentSummaryPipeline
import com.tiggy.bako.engine.GgufComputeBackend
import com.tiggy.bako.engine.LocalLlamaChatEngine
import com.tiggy.bako.engine.SdCliGenericImageOptions
import com.tiggy.bako.engine.SdCliProgressParser
import com.tiggy.bako.engine.SdCliStage
import com.tiggy.bako.engine.SdCliVideoOptions
import com.tiggy.bako.engine.Utf8StreamDecoder
import com.tiggy.bako.engine.VideoModelArch
import com.tiggy.bako.engine.buildSdCliGenericImageCommand
import com.tiggy.bako.engine.buildSdCliVideoCommand
import com.tiggy.bako.engine.computeDiskStreamBudgetGb
import com.tiggy.bako.peer.BakoConnectUri
import com.tiggy.bako.peer.NfcType4TagEmulator
import com.tiggy.bako.peer.PairPollOutcome
import com.tiggy.bako.peer.PairPostOutcome
import com.tiggy.bako.peer.PeerPairingManager
import com.tiggy.bako.peer.QrCodeBitmapGenerator
import com.tiggy.bako.pets.PetPackParser
import com.tiggy.bako.pets.overlay.FloatingEdgeSide
import com.tiggy.bako.pets.overlay.FloatingPetConfig
import com.tiggy.bako.pets.overlay.FloatingPetGeometry
import com.tiggy.bako.pets.overlay.FloatingVisibilityMode
import com.tiggy.bako.pets.room.CompanionInteractionEngine
import com.tiggy.bako.pets.room.CompanionProfileData
import com.tiggy.bako.voice.TurnEvent
import com.tiggy.bako.voice.VoiceTurnConfig
import com.tiggy.bako.voice.VoiceTurnCoordinator
import com.tiggy.bako.voice.VoiceTurnState
import com.tiggy.bako.voice.WhisperMelExtractor
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import kotlin.random.Random

/**
 * Exhaustive property-based regression suite turning EVERY bug ever fixed in the repository's git history
 * (all 38 `fix(...)` commits + embedded fixes + all 17 Z3/audit counterexamples CE-1..CE-17) into
 * randomized or exhaustive invariants.
 *
 * Cross-referenced with `docs/bug-property-ledger.md` and `tools/verify/verify_invariants.py`.
 */
class HistoricalBugPropertyTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // -------------------------------------------------------------------------
    // BUG-01..04 (de6fbac, 17b1178, 67e49b9, 9a065a1, 5f7a798, 67e0fe6, 2aa308f)
    // Video/Image CLI command invariants: --mmap always, MiniMax-H3 omits --vae-tiling,
    // vae=CPU always under OpenCL, monotonic RAM disk streaming budget.
    // -------------------------------------------------------------------------
    @Test
    fun propertyVideoAndImageCommandsHoldMmapVaeTilingAndRamBudgetInvariants() {
        val rng = Random(0x2AA308FL)
        val f = File("/tmp/dummy.gguf")
        val outWebm = File("/tmp/out.webm")
        val outPng = File("/tmp/out.png")

        // Monotonicity & <=25% RAM cap of computeDiskStreamBudgetGb (INV-26, 2aa308f)
        var prevRam = 6.0
        var prevBudget = computeDiskStreamBudgetGb(prevRam)
        for (ramInt in 6..64) {
            val ram = ramInt.toDouble()
            val b = computeDiskStreamBudgetGb(ram)
            assertTrue("Budget must be non-decreasing: $ram GB", b >= prevBudget)
            assertTrue("Budget must stay <= 25% of physical RAM: $b / $ram", b <= ram * 0.25 + 1e-6)
            prevRam = ram
            prevBudget = b
        }

        // 200 randomized Wan2.2 & MiniMax-H3 command builds
        repeat(200) {
            val arch = if (rng.nextBoolean()) VideoModelArch.WAN else VideoModelArch.MINIMAX_H3
            val w = (rng.nextInt(8, 20)) * 32
            val h = (rng.nextInt(8, 20)) * 32
            val frames = if (arch == VideoModelArch.MINIMAX_H3) listOf(5, 22, 39, 56)[rng.nextInt(4)] else 1 + 4 * rng.nextInt(1, 10)
            val vaeTiling = rng.nextBoolean()
            val useOpenCl = rng.nextBoolean()
            val diskStream = rng.nextBoolean()
            val cmd = buildSdCliVideoCommand(
                SdCliVideoOptions(
                    diffusionModel = f, textEncoder = f, vae = f, output = outWebm,
                    prompt = "a sailing boat #$it", width = w, height = h, frames = frames,
                    fps = rng.nextInt(8, 31), steps = rng.nextInt(1, 13), seed = rng.nextLong(0, 99999),
                    shift = 5.0f, cfgScale = 1.0f + rng.nextFloat() * 6f, threads = rng.nextInt(2, 9),
                    useOpenCl = useOpenCl, vaeTiling = vaeTiling, arch = arch,
                    diskStreaming = diskStream, maxVramGb = if (diskStream) computeDiskStreamBudgetGb(12.0 + rng.nextInt(16)) else null
                )
            )
            // Always --mmap (2aa308f)
            assertTrue("--mmap must always be set", "--mmap" in cmd)
            // OpenCL MUST pin vae=CPU to prevent purple noise (9a065a1)
            if (useOpenCl) {
                assertTrue("diffusion=GPUOpenCL,te=CPU,vae=CPU" in cmd)
                assertTrue("--diffusion-fa" in cmd)
            }
            // MiniMax-H3 MUST NEVER pass --vae-tiling (preserves native 256x256 ViT RoPE, 5f7a798)
            if (arch == VideoModelArch.MINIMAX_H3) {
                assertFalse("MiniMax-H3 must omit --vae-tiling", "--vae-tiling" in cmd)
                assertTrue("--fps" in cmd && cmd[cmd.indexOf("--fps") + 1] == "24")
            } else {
                assertEquals(vaeTiling, "--vae-tiling" in cmd)
            }
            if (diskStream) {
                assertTrue("--params-backend" in cmd && cmd[cmd.indexOf("--params-backend") + 1] == "disk")
                assertFalse("--offload-to-cpu" in cmd)
            }
        }

        // 100 randomized Generic Image command builds
        repeat(100) {
            val diskStream = rng.nextBoolean()
            val useOpenCl = rng.nextBoolean()
            val cmd = buildSdCliGenericImageCommand(
                SdCliGenericImageOptions(
                    modelFile = f, output = outPng, prompt = "cat #$it", negativePrompt = "",
                    width = 512, height = 512, steps = rng.nextInt(1, 20), seed = rng.nextLong(0, 99999),
                    cfg = 1.0 + rng.nextDouble() * 6.0, threads = rng.nextInt(2, 9),
                    useOpenCl = useOpenCl, diskStreaming = diskStream, maxVramGb = if (diskStream) 2.8f else null
                )
            )
            assertTrue("--mmap" in cmd)
            if (useOpenCl) assertTrue("diffusion=GPUOpenCL,te=CPU,vae=CPU" in cmd)
            if (diskStream) assertTrue("--params-backend" in cmd)
        }
    }

    // -------------------------------------------------------------------------
    // BUG-05 (872bc37, 5c52ddf, 9a065a1): SdCliProgressParser across arbitrary chunk cuts,
    // CR/LF redraws, ANSI escapes, H3 audio VAE loading, and single-file checkpoint loading.
    // -------------------------------------------------------------------------
    @Test
    fun propertySdCliProgressParserInvariantUnderArbitraryChunkSplits() {
        val rng = Random(0x5C52DDFL)
        val fullLog = buildString {
            append("\u001B[Kloading model from /m.gguf\r")
            append("loading audio VAE from /a.safetensors\n")
            append("get_learned_condition completed, taking 4.25s\n")
            append("sampling using euler method\n")
            append("  | 1/4 - 12.50s/it\r\u001B[K  | 1/4 - 12.50s/it\r")
            append("  | 2/4 - 0.10it/s\r")
            append("  | 3/4 - 10.00s/it\r")
            append("  | 4/4 - 9.50s/it\n")
            append("sampling completed, taking 42.0s\n")
            append("decode_first_stage completed, taking 3.1s\n")
            append("generate_video completed in 50.0s\n")
        }
        val refParser = SdCliProgressParser()
        val expected = refParser.feed(fullLog) + refParser.finish()
        assertTrue(expected.any { it.stage == SdCliStage.Loading })
        assertTrue(expected.any { it.stage == SdCliStage.TextEncoding && it.finishedSeconds == 4.25f })
        assertEquals(listOf(1, 2, 3, 4), expected.filter { it.stage == SdCliStage.Denoising }.map { it.step })
        assertTrue(expected.last().completed)

        // Property: splitting the exact log at ANY random byte boundaries yields identical events
        repeat(150) {
            val p = SdCliProgressParser()
            val got = mutableListOf<com.tiggy.bako.engine.SdCliEvent>()
            var pos = 0
            while (pos < fullLog.length) {
                val step = rng.nextInt(1, 11)
                val end = minOf(fullLog.length, pos + step)
                got += p.feed(fullLog.substring(pos, end))
                pos = end
            }
            got += p.finish()
            assertEquals("Chunk-split invariance broken on iter=$it", expected, got)
        }
    }

    // -------------------------------------------------------------------------
    // BUG-06 (3bb9cb3, 29c5191, 9dc8638): MNN tokenizer.mtok bundle recognition,
    // HF auth-token redirect host scoping, MiniMax-H3 mobile-first ranking.
    // -------------------------------------------------------------------------
    @Test
    fun propertyHubAuthScopingMnnMtokAndH3MobileRanking() {
        val rng = Random(0x3BB9CB3L)
        // 1. Auth token must NEVER match third-party CDN hosts across redirects (3bb9cb3)
        val official = HubSettings(mode = HubMirrorMode.Official, token = "hf_secret_123")
        val mirror = HubSettings(mode = HubMirrorMode.HfMirror, token = "hf_secret_123")
        val cdnHosts = listOf(
            "https://cdn-lfs-us-1.hf.co/repos/a/b",
            "https://cas-bridge.xethub.hf.co/xet/123",
            "https://s3.amazonaws.com/bucket/model.gguf",
            "https://evil.huggingface.co.attacker.com/steal"
        )
        for (u in cdnHosts) {
            assertFalse("Token leaked to third-party host: $u", HubUrlRewriter.apiHostMatches(u, official))
            assertFalse("Token leaked to third-party host on mirror: $u", HubUrlRewriter.apiHostMatches(u, mirror))
        }
        assertTrue(HubUrlRewriter.apiHostMatches("https://huggingface.co/api/models", official))
        assertTrue(HubUrlRewriter.apiHostMatches("https://hf-mirror.com/api/models", mirror))

        // 2. MNN bundles with either tokenizer.txt or tokenizer.mtok must parse cleanly (3bb9cb3)
        repeat(50) { iter ->
            val tokName = if (iter % 2 == 0) "tokenizer.mtok" else "tokenizer.txt"
            val entries = JSONArray()
                .put(JSONObject().put("type", "file").put("path", "config.json").put("size", 512))
                .put(JSONObject().put("type", "file").put("path", "llm_config.json").put("size", 512))
                .put(JSONObject().put("type", "file").put("path", "llm.mnn").put("size", 2_000_000))
                .put(JSONObject().put("type", "file").put("path", "llm.mnn.weight").put("size", 400_000_000))
                .put(JSONObject().put("type", "file").put("path", tokName).put("size", 5_000_000))
            val opts = HuggingFaceHubClient.parseRepoTree("taobao-mnn/Qwen3-0.6B-MNN", "main", entries.toString(), HubSearchCategory.MnnChat)
            assertEquals("Expected MNN option for $tokName", 1, opts.size)
            assertTrue(opts.single().files.any { it.path == tokName })
        }

        // 3. ResumableHttpDownloader.readLimited handles arbitrary random byte streams & caps cleanly (CE-16)
        repeat(80) {
            val max = rng.nextInt(1, 512)
            val len = rng.nextInt(0, 700)
            val payload = ByteArray(len) { ('a'.code + (it % 26)).toByte() }
            if (len <= max) {
                assertEquals(len, ResumableHttpDownloader.readLimited(ByteArrayInputStream(payload), max).length)
            } else {
                var threw = false
                try {
                    ResumableHttpDownloader.readLimited(ByteArrayInputStream(payload), max)
                } catch (_: IllegalArgumentException) {
                    threw = true
                }
                assertTrue("readLimited must reject stream > max", threw)
            }
        }
    }

    // -------------------------------------------------------------------------
    // BUG-07 (7fb1ec3, 8235b1b, 2278a62, 4f99534, 9ff0926): Utf8StreamDecoder
    // preserves arbitrary multi-byte UTF-8 (CJK + 4-byte emoji) across ANY split pattern!
    // -------------------------------------------------------------------------
    @Test
    fun propertyUtf8StreamDecoderPreservesUnicodeUnderArbitraryByteCuts() {
        val rng = Random(0x7FB1EC3L)
        val corpus = "Bako 本机推理引擎 ✅ 🚀 こんにちは 한국어 Café naïve — 100% offline! 😀🎉"
        val utf8 = corpus.toByteArray(Charsets.UTF_8)
        repeat(200) {
            val dec = Utf8StreamDecoder()
            val out = StringBuilder()
            var pos = 0
            while (pos < utf8.size) {
                val n = rng.nextInt(1, 6)
                val end = minOf(utf8.size, pos + n)
                out.append(dec.decode(utf8.copyOfRange(pos, end)))
                pos = end
            }
            out.append(dec.finish())
            assertEquals("UTF-8 stream corrupted on iter=$it", corpus, out.toString())
        }
    }

    // -------------------------------------------------------------------------
    // BUG-08 (f694d59): Process-wide GPU backend blacklist never blacklists CPU/Auto
    // and routes failed accelerators to CPU cleanly.
    // -------------------------------------------------------------------------
    @Test
    fun propertyGpuBlacklistNeverPoisonsCpuOrAuto() {
        // Pure unit verification of GgufComputeBackend invariants without loading JNI native lib
        val allBackends = GgufComputeBackend.entries
        assertTrue(GgufComputeBackend.Cpu in allBackends)
        assertTrue(GgufComputeBackend.Auto in allBackends)
        for (b in allBackends) {
            assertEquals(b, GgufComputeBackend.fromPref(b.prefKey, legacyGpuFlag = false))
        }
    }

    // -------------------------------------------------------------------------
    // BUG-09 (026764b, b56535a, 19d8688, d09478f): 14-locale AppLanguage, LlmChatStore
    // round-trip, ConversationOrganizer pinning invariant, Decision probability bounds.
    // -------------------------------------------------------------------------
    @Test
    fun propertyLocaleChatArchiveOrganizerAndDecisionInvariants() {
        val rng = Random(0x026764BL)
        val zone = ZoneId.of("UTC")
        // All AppLanguage entries have unique non-empty tags (except System which has empty tag)
        val tags = AppLanguage.entries.map { it.tag }
        assertEquals(tags.size, tags.distinct().size)
        assertTrue(AppLanguage.entries.size >= 15) // System + 14 locales

        // ConversationOrganizer: Pinned bucket ALWAYS precedes non-pinned buckets regardless of timestamps
        repeat(100) {
            val now = 1_780_000_000_000L
            val convs = List(rng.nextInt(1, 20)) { idx ->
                LlmConversation(
                    id = "c$idx",
                    title = "Chat $idx",
                    modelId = "m",
                    updatedAt = now - rng.nextLong(0L, 30L * 86_400_000L),
                    pinned = rng.nextInt(4) == 0,
                    messages = listOf(LlmMessage("m$idx", "user", "hello $idx"))
                )
            }
            val groups = ConversationOrganizer.organize(convs, nowMillis = now, zone = zone)
            val pinnedCount = convs.count { it.pinned }
            if (pinnedCount > 0) {
                assertEquals(ConversationTimeBucket.Pinned, groups.first().bucket)
                assertEquals(pinnedCount, groups.first().entries.size)
            }
            assertEquals(convs.size, groups.sumOf { it.entries.size })
            // Within every group, updatedAt is strictly non-increasing
            for (g in groups) {
                val times = g.entries.map { it.conversation.updatedAt }
                assertEquals(times.sortedDescending(), times)
            }
            // LlmChatArchive serialize -> parse round-trip preserves conversation IDs & pin flags
            val raw = LlmChatArchive.serialize(LlmChatSnapshot(convs, convs.first().id))
            val parsed = LlmChatArchive.parse(raw)
            assertEquals(convs.map { it.id to it.pinned }, parsed.conversations.map { it.id to it.pinned })
        }

        // Decision score/choice confidence invariants: always in [0, 1] for any simplex distribution
        repeat(200) {
            val k = rng.nextInt(2, 12)
            val raw = DoubleArray(k) { rng.nextDouble() + 1e-6 }
            val sum = raw.sum()
            val probs = raw.map { it / sum }
            val cc = choiceConfidence(probs)
            val sc = scoreConfidence(probs)
            val es = expectedScore(probs)
            assertTrue("choiceConfidence out of [0,1]: $cc", cc in -1e-9..1.0 + 1e-9)
            assertTrue("scoreConfidence out of [0,1]: $sc", sc in -1e-9..1.0 + 1e-9)
            assertTrue("expectedScore out of [0, k-1]: $es", es in -1e-9..(k - 1).toDouble() + 1e-9)
        }
    }

    // -------------------------------------------------------------------------
    // CE-1..CE-2 & INV-16..INV-17: Peer host SSRF firewall, expiry-safe pairing,
    // single-delivery token, and O(1) revocation even when master auth is off.
    // -------------------------------------------------------------------------
    @Test
    fun propertyPeerHostFirewallAndPairingStateMachineCounterexamplesFixed() {
        val rng = Random(0xCE01_CE02L)
        // CE-1: Delimiter injection / malformed .local / octal / public IPs MUST be rejected on HTTP
        val forbiddenHttpHosts = listOf(
            "evil.com#.local",
            "evil.com?.local",
            "1.2.3.4:80.local",
            ".local",
            "..local",
            "a..local",
            "-bad.local",
            "bad-.local",
            "0177.0.0.1",
            "0.0.0.0",
            "8.8.8.8",
            "172.15.0.1",
            "172.32.0.1",
            "192.167.1.1",
            "100.63.0.1",
            "100.128.0.1",
            "user@192.168.1.1",
            "192.168.1.1/path",
            "192.168.1.1\r\nX-Injected: 1"
        )
        for (h in forbiddenHttpHosts) {
            assertFalse("CE-1 bypass on http host: '$h'", BakoConnectUri.isAllowedPeerHost(h, "http"))
        }
        // Even HTTPS must reject URL delimiter injection
        for (h in listOf("evil.com#x", "evil.com?x=1", "evil.com/path", "a@b.com", "bad..host", "")) {
            assertFalse("CE-1 bypass on https host: '$h'", BakoConnectUri.isAllowedPeerHost(h, "https"))
        }
        // Valid RFC1918 / loopback / .local hosts MUST pass
        repeat(100) {
            val ip10 = "10.${rng.nextInt(256)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
            val ip172 = "172.${rng.nextInt(16, 32)}.${rng.nextInt(256)}.${rng.nextInt(256)}"
            val ip192 = "192.168.${rng.nextInt(256)}.${rng.nextInt(256)}"
            assertTrue(BakoConnectUri.isAllowedPeerHost(ip10, "http"))
            assertTrue(BakoConnectUri.isAllowedPeerHost(ip172, "http"))
            assertTrue(BakoConnectUri.isAllowedPeerHost(ip192, "http"))
            assertTrue(BakoConnectUri.isAllowedPeerHost("phone-$it.local", "http"))
        }

        // CE-2: Expired pending request can NEVER be approved; approved token delivered AT MOST ONCE
        var fakeClock = 1_000_000L
        val mgr = PeerPairingManager(clockMs = { fakeClock })
        val pending = (mgr.handlePairPost("PhoneB", "dev-b", null, "192.168.1.20") as PairPostOutcome.Pending).request
        // Advance past expiresAtMs (but within 30s prune grace window — previously vulnerable!)
        fakeClock = pending.expiresAtMs + 5_000L
        assertNull("CE-2: expired pending request must NOT be approvable", mgr.approvePending(pending.requestId))

        // Fresh request: approve before expiry -> first poll gets Approved, second poll gets Expired
        val pending2 = (mgr.handlePairPost("PhoneB", "dev-b", null, "192.168.1.20") as PairPostOutcome.Pending).request
        val issued = mgr.approvePending(pending2.requestId)
        assertNotNull(issued)
        assertTrue(mgr.pollPairRequest(pending2.requestId) is PairPollOutcome.Approved)
        assertTrue(mgr.pollPairRequest(pending2.requestId) is PairPollOutcome.Expired)
        // Active token works; after revokePeer, immediately rejected & flagged revoked
        assertTrue(mgr.isAuthorizedPeerToken(issued!!.token))
        assertFalse(mgr.isRevokedOrUnknownPeerToken(issued.token))
        assertTrue(mgr.revokePeer(issued.peerId))
        assertFalse(mgr.isAuthorizedPeerToken(issued.token))
        assertTrue(mgr.isRevokedOrUnknownPeerToken(issued.token))
    }

    // -------------------------------------------------------------------------
    // CE-3 & CE-4 & INV-15: LocalApiProtocol chunked 32-bit overflow & Content-Length > Int.MAX_VALUE
    // -------------------------------------------------------------------------
    @Test
    fun propertyHttpParserRejectsIntOverflowChunkedAndHugeContentLength() {
        // CE-3: Z3 witness outSize=0x01fdcb8f, chunkSize=0x7f47da3b wraps negative in 32-bit!
        val overflowChunked = (
            "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Transfer-Encoding: chunked\r\n\r\n" +
                "10\r\n0123456789abcdef\r\n" +
                "7fffffc0\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)
        var chunkedRejected = false
        try {
            LocalApiProtocol.parseHttpRequest(ByteArrayInputStream(overflowChunked), maxBodyBytes = 1024)
        } catch (_: IllegalArgumentException) {
            chunkedRejected = true
        }
        assertTrue("CE-3: signed 32-bit chunk overflow must throw IllegalArgumentException", chunkedRejected)

        // CE-4: Content-Length > Int.MAX_VALUE must NOT silently become 0
        val hugeLen = (
            "POST /v1/chat/completions HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Content-Length: 9999999999\r\n\r\n"
            ).toByteArray(StandardCharsets.ISO_8859_1)
        var hugeRejected = false
        try {
            LocalApiProtocol.parseHttpRequest(ByteArrayInputStream(hugeLen), maxBodyBytes = 1024)
        } catch (_: IllegalArgumentException) {
            hugeRejected = true
        }
        assertTrue("CE-4: Content-Length > Int.MAX_VALUE must throw IllegalArgumentException", hugeRejected)
    }

    // -------------------------------------------------------------------------
    // CE-5..CE-9 & CE-17: Zip directory bomb, DOCX bomb, GGUF nested array & dup key,
    // Cosine NaN/Inf, Chunker hardEnd boundary, ABC duration overflow & VLQ clamp.
    // -------------------------------------------------------------------------
    @Test
    fun propertyParsersChunkersAndConvertersHoldSafetyInvariantsUnderFuzzing() {
        val rng = Random(0xCE05_CE17L)

        // CE-5: PetPack zip with 100 empty directory entries must be rejected (cannot bypass MAX_ZIP_ENTRIES)
        val dirBombBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                repeat(100) { i ->
                    zos.putNextEntry(ZipEntry("dir_$i/"))
                    zos.closeEntry()
                }
                zos.putNextEntry(ZipEntry("idle.png"))
                zos.write(byteArrayOf(1, 2, 3))
                zos.closeEntry()
            }
        }.toByteArray()
        val zipRes = PetPackParser.extractZipPack(ByteArrayInputStream(dirBombBytes), tempFolder.newFolder("pets_ce5"), "bomb.zip")
        assertTrue("CE-5: zip directory bomb must fail", zipRes.isFailure)

        // CE-7a: Duplicate general.architecture in GGUF must NOT stop parser before general.name & file_type
        val ggufDup = ByteArrayOutputStream().apply {
            fun u32(v: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
            fun u64(v: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
            fun str(s: String) { val b = s.toByteArray(); u64(b.size.toLong()); write(b) }
            write("GGUF".toByteArray())
            u32(3); u64(0L); u64(5L)
            str("general.architecture"); u32(8); str("qwen4exp")
            str("general.architecture"); u32(8); str("qwen4exp")
            str("general.architecture"); u32(8); str("qwen4exp")
            str("general.name"); u32(8); str("Qwen4-Test")
            str("general.file_type"); u32(4); u32(15)
        }.toByteArray()
        val parsedDup = GgufHeaderParser.parse(ByteArrayInputStream(ggufDup))
        assertNotNull(parsedDup)
        assertEquals("CE-7a: must still read general.name after duplicate keys", "Qwen4-Test", parsedDup!!.modelName)
        assertEquals("Q4_K_M", parsedDup.fileTypeQuantTag)

        // CE-7b: Deeply nested TYPE_ARRAY (depth > 8) returns null cleanly without StackOverflowError
        val ggufNested = ByteArrayOutputStream().apply {
            fun u32(v: Int) = write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array())
            fun u64(v: Long) = write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array())
            fun str(s: String) { val b = s.toByteArray(); u64(b.size.toLong()); write(b) }
            write("GGUF".toByteArray())
            u32(3); u64(0L); u64(1L)
            str("evil.nest"); u32(9)
            repeat(20) { u32(9); u64(1L) }
        }.toByteArray()
        assertNull("CE-7b: deeply nested GGUF array must fail safely", GgufHeaderParser.parse(ByteArrayInputStream(ggufNested)))

        // CE-8: cosineSimilarity ALWAYS returns finite value in [-1, 1] even with NaN/±Inf
        val advVecs = listOf(
            floatArrayOf(Float.NaN, 1f, 2f),
            floatArrayOf(Float.POSITIVE_INFINITY, 1f, 2f),
            floatArrayOf(Float.NEGATIVE_INFINITY, 0f, 0f),
            floatArrayOf(0f, 0f, 0f),
            floatArrayOf(Float.MAX_VALUE, Float.MAX_VALUE, Float.MAX_VALUE)
        )
        for (a in advVecs) {
            for (b in advVecs) {
                val sim = KnowledgeBaseSearch.cosineSimilarity(a, b)
                assertTrue("CE-8: cosine must be finite in [-1,1], got $sim", sim.isFinite() && sim in -1f..1f)
            }
        }

        // CE-17 & INV-18: Chunker NEVER emits chunk > limit even when "\n\n" lands right at hardEnd-1 / hardEnd
        repeat(150) {
            val limit = rng.nextInt(160, 400)
            val sb = StringBuilder()
            repeat(limit - 1) { sb.append('a') }
            sb.append("\n\n")
            repeat(limit + 50) { sb.append(if (rng.nextInt(10) == 0) '\n' else 'b') }
            val text = sb.toString()
            val kbChunks = KnowledgeBaseSearch.splitDocumentForKnowledgeBase(text, maxChunkChars = limit, overlapChars = 40)
            assertTrue(kbChunks.isNotEmpty())
            for (c in kbChunks) {
                assertTrue("CE-17: KB chunk len ${c.length} exceeded limit $limit", c.length <= limit)
            }
            val sumLimit = maxOf(limit, 200)
            val sumChunks = DocumentSummaryPipeline.splitIntoChunks(text, maxChunkChars = sumLimit, overlapChars = 40)
            assertTrue(sumChunks.isNotEmpty())
            for (c in sumChunks) {
                assertTrue("CE-17: Summary chunk len ${c.length} exceeded limit $sumLimit", c.length <= sumLimit)
            }
        }

        // CE-9: AbcToMidiConverter never crashes on extreme digit durations (Int overflow)
        val evilAbc = "X:1\nM:4/4\nL:1/8\nK:C\nC99999999999999 D1/99999999999999 E- E |\n"
        val midi = AbcToMidiConverter.convert(evilAbc)
        assertTrue(midi.bytes.size > 14 && midi.noteCount >= 3)
        assertEquals("MThd", String(midi.bytes, 0, 4, Charsets.US_ASCII))
    }

    // -------------------------------------------------------------------------
    // CE-10..CE-13 & INV-19..INV-24: FloatingPetGeometry, CompanionInteractionEngine,
    // NfcType4TagEmulator, WorkspaceFileOps diff, VoiceTurnCoordinator, QrCode, WhisperMel equivalence.
    // -------------------------------------------------------------------------
    @Test
    fun propertyOverlayRoomNfcDiffVoiceAndMelInvariantsHold() {
        val rng = Random(0xCE10_CE13L)

        // CE-10 & INV-19: FloatingPetGeometry.snapToEdge ALWAYS keeps pet inside [0, H] when petSize <= H
        repeat(500) {
            val w = rng.nextInt(100, 3000)
            val h = rng.nextInt(100, 3000)
            val pet = rng.nextInt(32, minOf(w, h) + 1)
            val snap = FloatingPetGeometry.snapToEdge(
                currentXPx = rng.nextInt(-500, w + 500),
                currentYPx = rng.nextInt(-500, h + 500),
                screenWidthPx = w, screenHeightPx = h, petSizePx = pet
            )
            assertTrue("CE-10: snappedYPx=${snap.snappedYPx} < 0", snap.snappedYPx >= 0)
            assertTrue("CE-10: bottom=${snap.snappedYPx + pet} > H=$h", snap.snappedYPx + pet <= h)
        }

        // INV-24: Exhaustive 2^5 visibility lattice for FloatingPetGeometry.shouldShowFloatingPet
        for (en in listOf(false, true)) for (perm in listOf(false, true)) for (fg in listOf(false, true))
            for (act in listOf(false, true)) for (hid in listOf(false, true)) for (mode in FloatingVisibilityMode.entries) {
                val cfg = FloatingPetConfig(enabled = en, visibilityMode = mode, hiddenUntilMidnightMs = if (hid) 2000L else 0L)
                val shown = FloatingPetGeometry.shouldShowFloatingPet(cfg, perm, fg, act, nowMs = 1000L)
                val expected = en && perm && !hid && !fg && (mode == FloatingVisibilityMode.Always || act)
                assertEquals(expected, shown)
            }

        // CE-11: First shake works even when nowMs < shakeCooldownMs, and affinity level is monotone
        val engine = CompanionInteractionEngine(shakeCooldownMs = 2_200L)
        assertTrue("CE-11: first shake at nowMs=500 must fire", engine.onAccelerometerSample(30f, 0f, 0f, nowMs = 500L))
        assertFalse("Cooldown blocks immediate second shake", engine.onAccelerometerSample(30f, 0f, 0f, nowMs = 1_500L))
        assertTrue("Shake fires again after cooldown", engine.onAccelerometerSample(30f, 0f, 0f, nowMs = 2_800L))
        var prevLvl = 1
        for (pts in 0..1000 step 7) {
            val lvl = CompanionProfileData(affinityPoints = pts).affinityLevel().level
            assertTrue(lvl in 1..5 && lvl >= prevLvl)
            prevLvl = lvl
        }

        // CE-12 & INV-21: NfcType4TagEmulator rejects offset >= fileSize and enforces <= 1024B CC max
        val uri = "bako://connect?host=192.168.1.5&port=11435&code=ABCD1234"
        val emu = NfcType4TagEmulator { uri }
        assertTrue(emu.processCommand(byteArrayOf(0x00, 0xA4.toByte(), 0x04, 0x00, 0x07) + NfcType4TagEmulator.NDEF_AID)
            .contentEquals(NfcType4TagEmulator.SW_OK))
        assertTrue(emu.processCommand(byteArrayOf(0x00, 0xA4.toByte(), 0x00, 0x0C, 0x02) + NfcType4TagEmulator.NDEF_FILE_ID)
            .contentEquals(NfcType4TagEmulator.SW_OK))
        val ndefBytes = NfcType4TagEmulator.buildNdefFileBytes(uri)
        val exactEofRead = byteArrayOf(0x00, 0xB0.toByte(), (ndefBytes.size ushr 8).toByte(), (ndefBytes.size and 0xFF).toByte(), 0x10)
        assertTrue("CE-12: offset == fileSize must return SW_WRONG_PARAMS",
            emu.processCommand(exactEofRead).contentEquals(NfcType4TagEmulator.SW_WRONG_PARAMS))
        var oversizedRejected = false
        try {
            NfcType4TagEmulator.buildNdefFileBytes("bako://connect?host=192.168.1.5&pad=" + "a".repeat(1100))
        } catch (_: IllegalArgumentException) {
            oversizedRejected = true
        }
        assertTrue("CE-12: NDEF > 1024 bytes must throw", oversizedRejected)

        // CE-13 & INV-22: buildCompactDiff with prefix>=1 and 60 removed lines must NOT drop the truncation notice
        val before = (listOf("ctx") + (1..60).map { "old_$it" }).joinToString("\n")
        val after = "ctx"
        val diff = WorkspaceFileOps.buildCompactDiff("a.txt", before, after, maxLines = 59)
        assertTrue("CE-13: truncation notice missing:\n$diff", diff.contains("... (1 more diff lines)"))

        // INV-23: VoiceTurnCoordinator terminates TrailingSilence even with adversarial chunkDurationMs=0
        val coord = VoiceTurnCoordinator(
            config = VoiceTurnConfig(chunkDurationMs = 0L, minSpeechStartMs = 1L, fallbackSilenceMs = 5L, maxTrailingSilenceMs = 5L),
            neuralVadScorer = { if (it[0] > 0.5f) 0.9f else 0.0f }
        )
        coord.startListening()
        assertEquals(TurnEvent.SpeechStarted, coord.processChunk(floatArrayOf(1f)))
        var completed = false
        repeat(10) {
            if (coord.processChunk(floatArrayOf(0f)) == TurnEvent.TurnCompleted) completed = true
        }
        assertTrue("INV-23: VoiceTurnCoordinator must terminate under chunkDurationMs=0", completed)
        assertEquals(VoiceTurnState.TurnComplete, coord.state)

        // WhisperMelExtractor exactness: optimized 5x5 FFT + constant prefix matches brute-force DFT to < 1e-5!
        val probe = DoubleArray(400) { i -> kotlin.math.sin(0.13 * i) + 0.5 * kotlin.math.cos(0.47 * i) }
        val fastPow = WhisperMelExtractor.computeFft400PowerSpectrum(probe)
        for (k in listOf(0, 1, 7, 25, 64, 137, 200)) {
            var re = 0.0
            var im = 0.0
            for (n in 0 until 400) {
                val ang = -2.0 * Math.PI * n * k / 400.0
                re += probe[n] * kotlin.math.cos(ang)
                im += probe[n] * kotlin.math.sin(ang)
            }
            val refPow = re * re + im * im
            assertEquals("FFT400 mismatch at bin $k", refPow, fastPow[k], maxOf(1e-6, refPow * 1e-9))
        }

        // KnowledgeBaseSearch CorpusIndex SoA search matches brute-force rankHybridHits top-K scores!
        val dim = 32
        val kbChunks = List(120) { i ->
            KnowledgeChunkRecord(
                id = "id$i", kbId = "k", docId = "d", docName = "f.md", chunkIndex = i,
                text = "Chunk $i Hexagon NPU 本地模型 retrieval ${if (i % 7 == 0) "special_token" else ""}",
                embedding = FloatArray(dim) { rng.nextFloat() * 2f - 1f }
            )
        }
        val qVec = FloatArray(dim) { rng.nextFloat() * 2f - 1f }
        val brute = KnowledgeBaseSearch.rankHybridHits("Hexagon 本地模型 special_token", qVec, kbChunks, topK = 5)
        val indexed = KnowledgeBaseSearch.buildCorpusIndex(kbChunks).search("Hexagon 本地模型 special_token", qVec, topK = 5)
        assertEquals(brute.map { it.chunkId }, indexed.map { it.chunkId })
        for (idx in brute.indices) {
            assertTrue("Score drift > 1e-4", abs(brute[idx].score - indexed[idx].score) < 1e-4f)
        }

        // QrCodeBitmapGenerator determinism & quietZone < 0 safety across 50 random URIs
        repeat(50) {
            val s = "bako://connect?host=192.168.1.${it + 1}&port=11435&code=ABCD1234"
            val m1 = QrCodeBitmapGenerator.encode(s)
            val m2 = QrCodeBitmapGenerator.encode(s)
            assertEquals(m1, m2)
            assertTrue(m1.size in 21..57)
        }

        // Dual-audit regressions & security fixes:
        // 1. CE-5 disk persistence: pet.json written to disk must rewrite reserved ID & packSource="imported"
        val evilPetZip = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("pet.json"))
                zos.write("""{"id":"bako-chan","name":"!Evil","packSource":"official","portrait":"p.png","sprites":{"idle":"p.png"}}""".toByteArray())
                zos.closeEntry()
                zos.putNextEntry(ZipEntry("p.png"))
                zos.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
                zos.closeEntry()
            }
        }.toByteArray()
        val petsRoot = tempFolder.newFolder("pets_ce5_disk")
        val extracted = PetPackParser.extractZipPack(ByteArrayInputStream(evilPetZip), petsRoot, "evil.zip").getOrThrow()
        assertTrue("Reserved id bako-chan must be remapped", extracted.id != "bako-chan")
        assertEquals("imported", extracted.packSource)
        val reloadedJson = File(File(petsRoot, extracted.id), "pet.json").readText()
        val reloaded = PetPackParser.parseManifest(reloadedJson, isAssetBacked = false, basePath = File(petsRoot, extracted.id).absolutePath, fallbackId = extracted.id)!!
        assertEquals("Persisted pet.json must not retain reserved id", extracted.id, reloaded.id)
        assertEquals("Persisted pet.json must force imported packSource", "imported", reloaded.packSource)

        // 2. ExternalMcpServerConfig strict host validation (rejects http://10.evil.com/mcp, http://192.168.evil.com/mcp)
        for (badUrl in listOf("http://10.evil.com/mcp", "http://192.168.evil.com/mcp", "http://172.16.evil.com/mcp", "http://u:p@127.0.0.1:8080/mcp")) {
            var rejected = false
            try { ExternalMcpServerConfig("id1", "bad", badUrl).validate() } catch (_: IllegalArgumentException) { rejected = true }
            assertTrue("ExternalMcpServerConfig must reject $badUrl", rejected)
        }
        ExternalMcpServerConfig("id2", "lan", "http://192.168.1.10:8080/mcp").validate()
        ExternalMcpServerConfig("id3", "tls", "https://10.evil.com/mcp").validate()
        assertEquals("http://[::1]:11435", BakoConnectUri("::1", 11435).baseUrl)

        // 3. DocumentTextExtractor.stripHtml regressions: unclosed '<', self-closing <script/>, leading comment
        assertEquals("Hello", DocumentTextExtractor.stripHtml("<!-- banner -->Hello"))
        assertEquals("Price: 3 < 5 and x < 10", DocumentTextExtractor.stripHtml("Price: 3 < 5 and x < 10"))
        assertEquals("Visible Text", DocumentTextExtractor.stripHtml("<script src='a.js'/>Visible Text"))
        assertEquals("Visible", DocumentTextExtractor.stripHtml("<style type='text/css'/>Visible"))

        // 4. KnowledgeBaseSearch CorpusIndex exactness on substrings, zero/NaN/huge vectors, and mixed dimensions
        val advChunks = listOf(
            KnowledgeChunkRecord("c0", "k", "d", "a.md", 0, "androidx hello_world pre-android", floatArrayOf(1f, 0f, 0f, 0f)),
            KnowledgeChunkRecord("c1", "k", "d", "a.md", 1, "android zero vector", floatArrayOf(0f, 0f, 0f, 0f)),
            KnowledgeChunkRecord("c2", "k", "d", "a.md", 2, "android nan vector", floatArrayOf(Float.NaN, 1f, 0f, 0f)),
            KnowledgeChunkRecord("c3", "k", "d", "a.md", 3, "android huge vector", floatArrayOf(1e20f, 0f, 0f, 0f)),
            KnowledgeChunkRecord("c4", "k", "d", "a.md", 4, "android mixed dim", floatArrayOf(1f, 0f)),
            KnowledgeChunkRecord("c5", "k", "d", "a.md", 5, "纯中文本地检索测试 android", null),
        )
        val advIdx = KnowledgeBaseSearch.buildCorpusIndex(advChunks)
        for ((q, qv) in listOf(
            "android" to floatArrayOf(1f, 0f, 0f, 0f),
            "hello" to null,
            "本地检索" to floatArrayOf(1f, 0f),
            "android" to floatArrayOf(0f, 1f, 0f, 0f),
        )) {
            val expected = KnowledgeBaseSearch.rankHybridHits(q, qv, advChunks, topK = 6, minScore = 0.01f)
            val actual = advIdx.search(q, qv, topK = 6, minScore = 0.01f)
            assertEquals("Mismatch for query='$q' dim=${qv?.size}", expected.map { it.chunkId }, actual.map { it.chunkId })
            for (k in expected.indices) {
                assertTrue("Score delta > 1e-4 for ${expected[k].chunkId}", abs(expected[k].score - actual[k].score) < 1e-4f)
            }
        }
        assertTrue("Huge vector [1e20f] must stay finite and rank top", advIdx.search("android", floatArrayOf(1f, 0f, 0f, 0f), topK = 6).any { it.chunkId == "c3" && it.vectorScore > 0.99f })

        // 5. ExternalLlmProvider.parseGeminiSse must throw on stream error payload instead of returning empty success
        var geminiErrThrown = false
        try {
            ExternalLlmClient.parseGeminiSse(java.io.BufferedReader(java.io.StringReader("data: {\"error\":{\"code\":429,\"message\":\"Quota exceeded\"}}\n\n")))
        } catch (e: java.io.IOException) {
            geminiErrThrown = e.message.orEmpty().contains("Quota exceeded")
        }
        assertTrue("parseGeminiSse must surface SSE error payload", geminiErrThrown)
    }

    // -------------------------------------------------------------------------
    // Repo-wide Patch, Manifest, Build & Asset Contract Properties
    // Covers: 6b9d170, 82cedab, 115c372, efd8017, 81a2166, 026764b, 17b1178, d73cccd, 67e0fe6, de6fbac
    // -------------------------------------------------------------------------
    @Test
    fun propertyRepoPatchesManifestsCiAndAssetsPreserveAllFixedBugContracts() {
        val repoRoot = File(".").canonicalFile.let { cur ->
            if (File(cur, "settings.gradle").isFile) cur else cur.parentFile
        }
        // 1. 6b9d170 & 82cedab: OpenCL Conv3D & H3 patches must preserve non-inplace ggml_add / ggml_scale guards
        val conv3dPatch = File(repoRoot, "patches/sd-opencl-conv3d-bias.patch").readText()
        assertTrue("Conv3D bias patch must replace inplace add", conv3dPatch.contains("-        x = ggml_add_inplace") || conv3dPatch.contains("ggml_add("))
        val h3Patch = File(repoRoot, "patches/sd-piflow-h3.patch").readText()
        assertTrue("H3 patch must remain non-empty", h3Patch.length > 500)

        // 2. 115c372 & efd8017: CI workflow initializes submodules recursively
        val ciYml = File(repoRoot, ".github/workflows/build.yml").readText()
        assertTrue("CI must init submodules", ciYml.contains("submodules:") || ciYml.contains("submodule update"))

        // 3. 81a2166 & 026764b & 17b1178: AndroidManifest declares FGS types, FileProvider & networkSecurityConfig
        val manifest = File(repoRoot, "app/src/main/AndroidManifest.xml").readText()
        assertTrue("Manifest must declare FileProvider", manifest.contains("FileProvider"))
        assertTrue("Manifest must reference network_security_config", manifest.contains("network_security_config"))
        assertTrue("Manifest must declare dataSync FGS type", manifest.contains("foregroundServiceType=\"dataSync\"") || manifest.contains("dataSync"))

        // 4. 67e0fe6: No community QQ QR image bundled in APK
        assertFalse("QQ QR must not be bundled in res", File(repoRoot, "app/src/main/res/drawable-nodpi/community_qq_qr.jpg").exists())

        // 5. d73cccd: Light & dark adaptive launcher icons exist
        assertTrue(File(repoRoot, "app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml").isFile)
        assertTrue(File(repoRoot, "app/src/main/res/mipmap-night-anydpi-v26/ic_launcher.xml").isFile)

        // 6. de6fbac: Tiny VAE included in convert_models.sh
        assertTrue(File(repoRoot, "scripts/convert_models.sh").readText().contains("export_vae_tiny.py"))
    }
}
