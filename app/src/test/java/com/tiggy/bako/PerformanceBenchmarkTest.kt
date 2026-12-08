package com.tiggy.bako

import com.tiggy.bako.agent.WorkspaceFileOps
import com.tiggy.bako.api.LocalApiProtocol
import com.tiggy.bako.data.DocumentTextExtractor
import com.tiggy.bako.data.KnowledgeBaseSearch
import com.tiggy.bako.data.KnowledgeChunkRecord
import com.tiggy.bako.engine.AbcToMidiConverter
import com.tiggy.bako.peer.QrCodeBitmapGenerator
import com.tiggy.bako.voice.WhisperMelExtractor
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.sin
import kotlin.random.Random

/**
 * Reproducible JVM micro/macro benchmark suite measuring real production hot paths across Bako.
 * Run with: `./gradlew :app:testCommunityDebugUnitTest --tests com.tiggy.bako.PerformanceBenchmarkTest --rerun-tasks --info`
 */
class PerformanceBenchmarkTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private inline fun measureMs(warmup: Int, iters: Int, block: () -> Unit): Double {
        repeat(warmup) { block() }
        val t0 = System.nanoTime()
        repeat(iters) { block() }
        return (System.nanoTime() - t0) / 1_000_000.0 / iters
    }

    @Test
    fun benchmarkAllHotPaths() {
        val rng = Random(0xBA40_BEEFL)

        // 1. KnowledgeBaseSearch.rankHybridHits (4,000 chunks x 384-dim + CJK/EN query)
        val dim = 384
        val queryEmb = FloatArray(dim) { rng.nextFloat() * 2f - 1f }
        val chunks = List(4_000) { idx ->
            KnowledgeChunkRecord(
                id = "c$idx",
                kbId = "kb1",
                docId = "d${idx / 40}",
                docName = "doc_${idx / 40}.md",
                chunkIndex = idx % 40,
                text = "Section #$idx about Hexagon HTP NPU quantization, 本地知识库检索优化, and Qwen4 1M context window streaming performance with OpenCL vision.",
                embedding = FloatArray(dim) { rng.nextFloat() * 2f - 1f },
                embeddingModelId = "bge-small"
            )
        }
        var ragSink = 0
        val ragMs = measureMs(warmup = 3, iters = 10) {
            ragSink += KnowledgeBaseSearch.rankHybridHits(
                query = "Hexagon NPU 本地知识库 Qwen4 streaming",
                queryEmbedding = queryEmb,
                chunks = chunks,
                topK = 5
            ).size
        }
        val corpusIdx = KnowledgeBaseSearch.buildCorpusIndex(chunks)
        var ragIdxSink = 0
        val ragIdxMs = measureMs(warmup = 5, iters = 30) {
            ragIdxSink += corpusIdx.search(
                query = "Hexagon NPU 本地知识库 Qwen4 streaming",
                queryEmbedding = queryEmb,
                topK = 5
            ).size
        }
        val ragLexIdxMs = measureMs(warmup = 5, iters = 50) {
            ragIdxSink += corpusIdx.search(
                query = "Hexagon NPU 本地知识库 Qwen4 streaming",
                queryEmbedding = null,
                topK = 5
            ).size
        }
        assertTrue(ragSink > 0 && ragIdxSink > 0)

        // 2. DocumentTextExtractor.stripHtml (8,000-line realistic HTML document)
        val htmlDoc = buildString {
            append("<html><head><style>.x{color:red}</style><script>var a=1<2;</script></head><body>\n")
            repeat(8_000) { i ->
                append("<div class=\"row\"><h3>Title &amp; Item #$i</h3><p>Body   with\t\tspaces &nbsp; &#x4E2D;&#25991; &lt;tag&gt; line $i</p></div>\n")
            }
            append("</body></html>")
        }
        var htmlSink = 0
        val htmlMs = measureMs(warmup = 1, iters = 5) {
            htmlSink += DocumentTextExtractor.stripHtml(htmlDoc).length
        }
        assertTrue(htmlSink > 0)

        // 3. WhisperMelExtractor.extract (1.5s typical utterance + 8.0s full window)
        val pcm15 = FloatArray(24_000) { i -> (0.25 * sin(2.0 * Math.PI * 440.0 * i / 16000.0)).toFloat() }
        val pcm80 = FloatArray(128_000) { i -> (0.25 * sin(2.0 * Math.PI * 330.0 * i / 16000.0)).toFloat() }
        var melSink = 0f
        val mel15Ms = measureMs(warmup = 2, iters = 8) {
            melSink += WhisperMelExtractor.extract(pcm15)[0]
        }
        val mel80Ms = measureMs(warmup = 2, iters = 5) {
            melSink += WhisperMelExtractor.extract(pcm80)[0]
        }
        assertTrue(melSink.isFinite())

        // 4. AbcToMidiConverter.convert (3,000-note tied polyphonic score)
        val abcScore = buildString {
            append("X:1\nT:Benchmark\nM:4/4\nL:1/8\nQ:1/4=128\nK:G\n")
            repeat(500) {
                append("C- C D- D E- E | [CEG]- [CEG] F G A B |\n")
            }
        }
        var midiSink = 0
        val abcMs = measureMs(warmup = 2, iters = 8) {
            midiSink += AbcToMidiConverter.convert(abcScore).noteCount
        }
        assertTrue(midiSink > 0)

        // 5a. LocalApiProtocol.parseMultipart (4 MB upload with adversarial prefix bytes)
        val boundary = "----BakoBoundary9876543210"
        val advPayload = ByteArray(4 * 1024 * 1024) { i ->
            if (i % 16 < 10) "----BakoBo"[i % 16].code.toByte() else (i and 0x7F).toByte()
        }
        val mpBody = ByteArrayOutputStream().apply {
            write("--$boundary\r\nContent-Disposition: form-data; name=\"model\"\r\n\r\nsensevoice\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"a.wav\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray(StandardCharsets.ISO_8859_1))
            write(advPayload)
            write("\r\n--$boundary--\r\n".toByteArray(StandardCharsets.ISO_8859_1))
        }.toByteArray()
        var mpSink = 0
        val mpMs = measureMs(warmup = 2, iters = 8) {
            mpSink += LocalApiProtocol.parseMultipart(mpBody, "multipart/form-data; boundary=$boundary").size
        }
        assertTrue(mpSink > 0)

        // 5b. LocalApiProtocol.extractToolCalls (200 parses)
        val toolOutput = """
            Let me check the files first.
            <tool_call><function=read_file><parameter=path>src/Main.kt</parameter><parameter=start_line>1</parameter></function></tool_call>
            <tool_call>{"name":"grep_search","arguments":{"pattern":"Hexagon","case_sensitive":true}}</tool_call>
            <function=list_files><parameter=recursive>true</parameter></function>
        """.trimIndent()
        var tcSink = 0
        val tcMs = measureMs(warmup = 3, iters = 10) {
            repeat(200) { tcSink += LocalApiProtocol.extractToolCalls(toolOutput).second.size }
        }
        assertTrue(tcSink > 0)

        // 6. QrCodeBitmapGenerator.encode (100 encodes)
        val qrPayload = "bako://connect?host=192.168.31.108&port=11435&code=8K4M9P2Q&name=OnePlus+13&id=bako-9f8e7d6c"
        var qrSink = 0
        val qrMs = measureMs(warmup = 2, iters = 10) {
            repeat(50) { qrSink += QrCodeBitmapGenerator.encode(qrPayload).size }
        }
        assertTrue(qrSink > 0)

        // 7. WorkspaceFileOps.readFile (small slice of 4,000-line file) + grepSearch (60 files x 500 lines)
        val wsRoot = tempFolder.newFolder("bench_ws")
        val bigFile = File(wsRoot, "big.kt")
        bigFile.writeText((1..4_000).joinToString("\n") { "val line_$it = \"value $it\"" })
        repeat(60) { f ->
            File(wsRoot, "mod_$f.kt").writeText((1..500).joinToString("\n") { l ->
                if (f == 45 && l == 250) "fun targetHexagonMatch() = true" else "val v_${f}_$l = $l"
            })
        }
        var wsSink = 0
        val wsReadMs = measureMs(warmup = 2, iters = 20) {
            wsSink += WorkspaceFileOps.readFile(wsRoot, "big.kt", startLine = 10, endLine = 40).text.length
        }
        val wsGrepMs = measureMs(warmup = 2, iters = 10) {
            wsSink += WorkspaceFileOps.grepSearch(wsRoot, "targetHexagonMatch").text.length
        }
        assertTrue(wsSink > 0)

        println(
            String.format(
                Locale.US,
                "BENCH_RESULT | rag_4k=%.3f ms | rag_4k_soa=%.3f ms | rag_4k_lex_soa=%.3f ms | html_8k=%.3f ms | mel_1.5s=%.3f ms | mel_8s=%.3f ms | abc_3k=%.3f ms | multipart_4mb=%.3f ms | toolcalls_200=%.3f ms | qr_50=%.3f ms | ws_read=%.3f ms | ws_grep=%.3f ms",
                ragMs, ragIdxMs, ragLexIdxMs, htmlMs, mel15Ms, mel80Ms, abcMs, mpMs, tcMs, qrMs, wsReadMs, wsGrepMs
            )
        )
    }
}
