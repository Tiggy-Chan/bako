package com.tiggy.bako.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.max
import kotlin.math.sqrt

data class KnowledgeChunkRecord(val id: String, val kbId: String, val docId: String, val docName: String, val chunkIndex: Int, val text: String, val embedding: FloatArray? = null, val embeddingModelId: String? = null)

data class KnowledgeHit(val chunkId: String, val docId: String, val docName: String, val chunkIndex: Int, val text: String, val score: Float, val vectorScore: Float, val lexicalScore: Float)

/**
 * Pure-Kotlin chunking, Float32 vector serialization, and hybrid cosine + lexical Top-K retrieval.
 * Designed for <10 ms recall over thousands of local chunks with zero native vector DB overhead.
 */
object KnowledgeBaseSearch {
    const val DEFAULT_CHUNK_CHARS = 650
    const val DEFAULT_OVERLAP_CHARS = 100
    const val MAX_CHUNKS_PER_DOC = 400
    private val LATIN_TOKEN_REGEX = Regex("[a-z0-9_+#.-]{2,}")
    fun splitDocumentForKnowledgeBase(text: String, maxChunkChars: Int = DEFAULT_CHUNK_CHARS, overlapChars: Int = DEFAULT_OVERLAP_CHARS
        ): List<String> = splitTextWithBoundaries(text, maxChunkChars.coerceAtLeast(160), overlapChars, 3, MAX_CHUNKS_PER_DOC)
    internal fun splitTextWithBoundaries(text: String, limit: Int, overlapChars: Int, overlapDivisor: Int, maxChunks: Int): List<String> {
        val normalized = text.trim()
        if (normalized.isEmpty()) return emptyList()
        if (normalized.length <= limit) return listOf(normalized)
        val overlap = overlapChars.coerceIn(0, limit / overlapDivisor); val out = ArrayList<String>(); var start = 0
        while (start < normalized.length && out.size < maxChunks) {
            val hardEnd = (start + limit).coerceAtMost(normalized.length); val end = if (hardEnd == normalized.length) hardEnd else findSplitBoundary(normalized, start, hardEnd)
            val piece = normalized.substring(start, end).trim()
            if (piece.isNotEmpty()) out.add(piece)
            if (end >= normalized.length) break
            start = (end - overlap).coerceAtLeast(start + 1)
        }
        return out
    }
    internal fun findSplitBoundary(text: String, start: Int, hardEnd: Int): Int {
        val minKeep = start + ((hardEnd - start) * 0.55).toInt()
        if (hardEnd >= 2) {
            val para = text.lastIndexOf("\n\n", hardEnd - 2)
            if (para >= minKeep) return para + 2
        }
        if (hardEnd >= 1) {
            val nl = text.lastIndexOf('\n', hardEnd - 1)
            if (nl >= minKeep) return nl + 1
            for (i in hardEnd - 1 downTo minKeep) { when (text[i]) { '。', '！', '？', '.', '!', '?' -> return i + 1 } }
            val sp = text.lastIndexOf(' ', hardEnd - 1)
            if (sp >= minKeep) return sp + 1
        }
        return hardEnd
    }
    fun encodeFloatArray(vec: FloatArray): ByteArray {
        val buf = ByteBuffer.allocate(vec.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in vec) buf.putFloat(v)
        return buf.array()
    }
    fun decodeFloatArray(bytes: ByteArray?): FloatArray? {
        if (bytes == null || bytes.size < 4 || bytes.size % 4 != 0) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN); val out = FloatArray(bytes.size / 4)
        for (i in out.indices) out[i] = buf.getFloat()
        return out
    }
    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0.0; var normA = 0.0; var normB = 0.0
        for (i in a.indices) {
            val av = a[i].toDouble(); val bv = b[i].toDouble()
            if (!av.isFinite() || !bv.isFinite()) return 0f
            dot += av * bv; normA += av * av; normB += bv * bv
        }
        val denom = sqrt(normA) * sqrt(normB)
        if (!denom.isFinite() || denom <= 1e-12) return 0f
        val res = (dot / denom).toFloat(); return if (res.isFinite()) res.coerceIn(-1f, 1f) else 0f
    }
    private class CompiledQuery(terms: Set<String>) {
        val tokens: Array<String> = terms.toTypedArray(); val weights: FloatArray = FloatArray(tokens.size) { if (tokens[it].length >= 2) 1.5f else 0.7f }
        val invTotalWeight: Float = weights.sum().let { if (it > 0f) 1f / it else 0f }
        fun score(passage: String): Float {
            if (tokens.isEmpty() || invTotalWeight == 0f || passage.isEmpty()) return 0f
            var hits = 0f
            for (i in tokens.indices) { if (containsLowerToken(passage, tokens[i])) hits += weights[i] }
            return (hits * invTotalWeight).coerceIn(0f, 1f)
        }
    }
    private fun containsLowerToken(haystack: String, lowerNeedle: String): Boolean {
        val nLen = lowerNeedle.length; val hLen = haystack.length
        if (nLen == 0 || nLen > hLen) return false
        val first = lowerNeedle[0]; val firstUpper = if (first in 'a'..'z') (first.code - 32).toChar() else first; val limit = hLen - nLen; var i = 0
        while (i <= limit) {
            val ch = haystack[i]
            if (ch == first || ch == firstUpper) {
                var matched = true
                for (j in 1 until nLen) {
                    val hc = haystack[i + j]; val nc = lowerNeedle[j]; val hLower = if (hc in 'A'..'Z') (hc.code + 32).toChar() else hc
                    if (hLower != nc) { matched = false; break }
                }
                if (matched) return true
            }
            i++
        }
        return false
    }
    /**
     * Language-agnostic lexical relevance combining Latin word tokens and CJK character bigrams/unigrams.
     */
    fun lexicalOverlapScore(query: String, passage: String): Float = CompiledQuery(extractSearchTerms(query)).score(passage)
    internal fun extractSearchTerms(text: String): Set<String> {
        val lower = text.lowercase(Locale.ROOT); val terms = LinkedHashSet<String>()
        LATIN_TOKEN_REGEX.findAll(lower).forEach { m ->
            val w = m.value.trim('.', '-', '+')
            if (w.length >= 2) terms.add(w)
        }
        val cjkRun = StringBuilder()
        fun flushCjk() {
            val s = cjkRun.toString(); cjkRun.setLength(0)
            if (s.isEmpty()) return
            for (ch in s) terms.add(ch.toString())
            for (i in 0 until s.length - 1) terms.add(s.substring(i, i + 2))
        }
        for (ch in lower) { if (isCjk(ch)) cjkRun.append(ch) else flushCjk() }
        flushCjk(); return terms
    }
    private fun isCjk(ch: Char): Boolean { val code = ch.code; return code in 0x4E00..0x9FFF || code in 0x3400..0x4DBF || code in 0x3040..0x30FF || code in 0xAC00..0xD7AF }
    private fun fastCosineWithUnitQuery(unitQ: FloatArray, b: FloatArray): Float {
        val n = unitQ.size; var dot0 = 0.0; var dot1 = 0.0; var dot2 = 0.0; var dot3 = 0.0; var nb0 = 0.0; var nb1 = 0.0; var nb2 = 0.0; var nb3 = 0.0; var i = 0; val limit4 = n - 3
        while (i < limit4) {
            val b0 = b[i].toDouble(); val b1 = b[i + 1].toDouble(); val b2 = b[i + 2].toDouble(); val b3 = b[i + 3].toDouble()
            dot0 += unitQ[i].toDouble() * b0; nb0 += b0 * b0; dot1 += unitQ[i + 1].toDouble() * b1; nb1 += b1 * b1
            dot2 += unitQ[i + 2].toDouble() * b2; nb2 += b2 * b2; dot3 += unitQ[i + 3].toDouble() * b3; nb3 += b3 * b3; i += 4
        }
        var dot = (dot0 + dot1) + (dot2 + dot3); var nb = (nb0 + nb1) + (nb2 + nb3)
        while (i < n) {
            val bv = b[i].toDouble(); dot += unitQ[i].toDouble() * bv; nb += bv * bv
            i++
        }
        if (!dot.isFinite() || !nb.isFinite() || nb <= 1e-24) return 0f
        val res = (dot / sqrt(nb)).toFloat(); return if (res.isFinite()) res.coerceIn(-1f, 1f) else 0f
    }
    private fun packBigram(a: Char, b: Char): Int = (a.code shl 16) or b.code
    /**
     * Exact pre-indexed Structure-of-Arrays (SoA) corpus for hybrid RAG search:
     * - Contiguous L2-normalized float matrix (`N * dim`) eliminates per-chunk `normB` & `sqrt()`
     * - Two-tier Latin vocabulary bigram index + CJK postings guarantees 100% substring equivalence with linear scan
     * - Per-chunk `embDim` matches zero/NaN and mixed-dimension semantics of [rankHybridHits]
     */
    class CorpusIndex internal constructor(
        internal val chunks: List<KnowledgeChunkRecord>,
        internal val dim: Int,
        internal val unitMatrix: FloatArray,
        internal val hasEmbedding: BooleanArray,
        internal val embDim: IntArray,
        internal val cjkPostings: HashMap<String, IntArray>,
        internal val latinVocab: Array<String>,
        internal val latinPostings: Array<IntArray>,
        internal val bigramToVocab: HashMap<Int, IntArray>,
    ) {
        fun search(query: String, queryEmbedding: FloatArray?, topK: Int = 4, minScore: Float = 0.08f): List<KnowledgeHit> {
            val n = chunks.size
            if (n == 0 || topK <= 0) return emptyList()
            val compiled = CompiledQuery(extractSearchTerms(query)); val unitQ = normalizeQuery(queryEmbedding, 0)
            // 1. Exact lexical scores (including Latin substrings) via two-tier bigram->vocab->postings & CJK postings.
            val lexHits = FloatArray(n)
            if (compiled.invTotalWeight > 0f) {
                val seenStamp = IntArray(n); var stamp = 0
                for (ti in compiled.tokens.indices) {
                    val tok = compiled.tokens[ti]; val w = compiled.weights[ti]
                    if (tok.isEmpty()) continue
                    if (isCjk(tok[0])) {
                        val posting = cjkPostings[tok] ?: continue
                        for (p in posting) lexHits[p] += w
                    } else if (tok.length >= 2) {
                        var rarest: IntArray? = null
                        for (bi in 0 until tok.length - 1) {
                            val cand = bigramToVocab[packBigram(tok[bi], tok[bi + 1])]
                            if (cand == null) { rarest = null; break }
                            if (rarest == null || cand.size < rarest.size) rarest = cand
                        }
                        val vocabCands = rarest ?: continue
                        stamp++
                        for (vi in vocabCands) {
                            if (latinVocab[vi].contains(tok)) {
                                for (p in latinPostings[vi]) {
                                    if (seenStamp[p] != stamp) { seenStamp[p] = stamp; lexHits[p] += w }
                                }
                            }
                        }
                    }
                }
            }
            val invLexTotal = compiled.invTotalWeight; val topHits = ArrayList<KnowledgeHit>(minOf(topK + 1, n)); var threshold = minScore
            if (unitQ != null) {
                val qDim = unitQ.size; val useFastMat = (dim > 0 && qDim == dim); val dLim4 = qDim - 3; val mat = unitMatrix
                for (ci in 0 until n) {
                    val lexRaw = lexHits[ci] * invLexTotal; val lex = if (lexRaw > 1f) 1f else lexRaw
                    val hasMatchingDim = embDim[ci] == qDim; val combined: Float; val vec: Float
                    if (hasMatchingDim) {
                        if (useFastMat) {
                            if (hasEmbedding[ci]) {
                                val base = ci * qDim; var s0 = 0f; var s1 = 0f; var s2 = 0f; var s3 = 0f; var k = 0
                                while (k < dLim4) { s0 += unitQ[k] * mat[base + k]; s1 += unitQ[k + 1] * mat[base + k + 1]; s2 += unitQ[k + 2] * mat[base + k + 2]; s3 += unitQ[k + 3] * mat[base + k + 3]; k += 4 }
                                var dot = (s0 + s1) + (s2 + s3)
                                while (k < qDim) { dot += unitQ[k] * mat[base + k]; k++ }
                                vec = if (dot > 0f) (if (dot > 1f) 1f else dot) else 0f
                            } else { vec = 0f }
                        } else {
                            vec = max(0f, fastCosineWithUnitQuery(unitQ, chunks[ci].embedding!!))
                        }
                        combined = 0.72f * vec + 0.28f * lex
                    } else { vec = 0f; combined = lex }
                    if (combined < minScore || (topHits.size == topK && combined <= threshold)) continue
                    val chunk = chunks[ci]; val hit = KnowledgeHit(chunk.id, chunk.docId, chunk.docName, chunk.chunkIndex, chunk.text, combined, vec, lex); var pos = topHits.size
                    while (pos > 0 && topHits[pos - 1].score < combined) pos--
                    topHits.add(pos, hit)
                    if (topHits.size > topK) topHits.removeAt(topK)
                    if (topHits.size == topK) threshold = topHits[topK - 1].score
                }
            } else {
                // Pure lexical mode: only visit chunks with lexHits > 0!
                for (ci in 0 until n) {
                    val raw = lexHits[ci]
                    if (raw <= 0f) continue
                    val lex = (raw * invLexTotal).coerceIn(0f, 1f)
                    if (lex < minScore || (topHits.size == topK && lex <= threshold)) continue
                    val chunk = chunks[ci]; val hit = KnowledgeHit(chunk.id, chunk.docId, chunk.docName, chunk.chunkIndex, chunk.text, lex, 0f, lex); var pos = topHits.size
                    while (pos > 0 && topHits[pos - 1].score < lex) pos--
                    topHits.add(pos, hit)
                    if (topHits.size > topK) topHits.removeAt(topK)
                    if (topHits.size == topK) threshold = topHits[topK - 1].score
                }
            }
            return topHits
        }
    }
    private fun normalizeQuery(queryEmbedding: FloatArray?, expectedDim: Int): FloatArray? {
        val q = queryEmbedding ?: return null
        if (q.isEmpty() || (expectedDim > 0 && q.size != expectedDim)) return null
        var normSq = 0.0
        for (v in q) {
            if (!v.isFinite()) return null
            normSq += v.toDouble() * v.toDouble()
        }
        val norm = sqrt(normSq)
        if (!norm.isFinite() || norm <= 1e-12) return null
        return FloatArray(q.size) { (q[it] / norm).toFloat() }
    }
    fun buildCorpusIndex(chunks: List<KnowledgeChunkRecord>): CorpusIndex {
        val n = chunks.size; val dim = chunks.firstOrNull { it.embedding != null && it.embedding.isNotEmpty() }?.embedding?.size ?: 0; val matrix = FloatArray(n * dim)
        val hasEmb = BooleanArray(n); val embDim = IntArray(n)
        val cjkLists = HashMap<String, MutableList<Int>>()
        val latinLists = HashMap<String, MutableList<Int>>()
        val seenLatin = HashSet<String>()
        val seenCjk = HashSet<String>()
        val cjkRun = StringBuilder()
        for (ci in 0 until n) {
            val chunk = chunks[ci]; val emb = chunk.embedding; embDim[ci] = emb?.size ?: 0
            if (dim > 0 && emb != null && emb.size == dim) {
                var normSq = 0.0; var finite = true
                for (v in emb) {
                    if (!v.isFinite()) { finite = false; break }
                    normSq += v.toDouble() * v.toDouble()
                }
                val norm = sqrt(normSq)
                if (finite && norm.isFinite() && norm > 1e-12) {
                    hasEmb[ci] = true; val inv = 1.0 / norm; val base = ci * dim
                    for (k in 0 until dim) matrix[base + k] = (emb[k].toDouble() * inv).toFloat()
                }
            }
            val lower = chunk.text.lowercase(Locale.ROOT)
            seenLatin.clear()
            LATIN_TOKEN_REGEX.findAll(lower).forEach { m ->
                val raw = m.value
                if (raw.length >= 2 && seenLatin.add(raw)) { latinLists.getOrPut(raw) { ArrayList() }.add(ci) }
            }
            seenCjk.clear(); cjkRun.setLength(0)
            fun flushCjk() {
                val s = cjkRun.toString(); cjkRun.setLength(0)
                if (s.isEmpty()) return
                for (ch in s) { val u = ch.toString(); if (seenCjk.add(u)) cjkLists.getOrPut(u) { ArrayList() }.add(ci) }
                for (i in 0 until s.length - 1) { val bi = s.substring(i, i + 2); if (seenCjk.add(bi)) cjkLists.getOrPut(bi) { ArrayList() }.add(ci) }
            }
            for (ch in lower) { if (isCjk(ch)) cjkRun.append(ch) else flushCjk() }
            flushCjk()
        }
        val compactCjk = HashMap<String, IntArray>(cjkLists.size * 2)
        cjkLists.forEach { (k, list) -> compactCjk[k] = IntArray(list.size) { list[it] } }
        val vocabSize = latinLists.size
        val latinVocab = Array(vocabSize) { "" }
        val latinPostings = Array(vocabSize) { IntArray(0) }
        val bigramTmp = HashMap<Int, MutableList<Int>>()
        val seenBi = HashSet<Int>()
        var vi = 0
        latinLists.forEach { (word, list) ->
            latinVocab[vi] = word; latinPostings[vi] = IntArray(list.size) { list[it] }
            seenBi.clear()
            for (bi in 0 until word.length - 1) {
                val packed = packBigram(word[bi], word[bi + 1])
                if (seenBi.add(packed)) bigramTmp.getOrPut(packed) { ArrayList() }.add(vi)
            }
            vi++
        }
        val bigramToVocab = HashMap<Int, IntArray>(bigramTmp.size * 2)
        bigramTmp.forEach { (k, list) -> bigramToVocab[k] = IntArray(list.size) { list[it] } }
        return CorpusIndex(chunks, dim, matrix, hasEmb, embDim, compactCjk, latinVocab, latinPostings, bigramToVocab)
    }
    fun rankHybridHits(query: String, queryEmbedding: FloatArray?, chunks: List<KnowledgeChunkRecord>, topK: Int = 4, minScore: Float = 0.08f): List<KnowledgeHit> {
        if (chunks.isEmpty() || topK <= 0) return emptyList()
        val compiledQuery = CompiledQuery(extractSearchTerms(query)); val unitQuery: FloatArray? = normalizeQuery(queryEmbedding, 0)
        // Maintain bounded top-K array in descending score order (zero full-list allocation/sort).
        val topHits = ArrayList<KnowledgeHit>(minOf(topK + 1, chunks.size)); var threshold = minScore
        for (i in chunks.indices) {
            val chunk = chunks[i]; val emb = chunk.embedding; val hasVec = unitQuery != null && emb != null && emb.size == unitQuery.size
            val vec = if (hasVec) max(0f, fastCosineWithUnitQuery(unitQuery!!, emb!!)) else -1f
            // Fast upper-bound prune when topK is full and even lexical=1.0 cannot beat threshold.
            if (hasVec && topHits.size == topK && 0.72f * vec + 0.28f < threshold) continue
            val lex = compiledQuery.score(chunk.text); val combined = if (hasVec) 0.72f * vec + 0.28f * lex else lex
            if (combined < minScore) continue
            if (topHits.size == topK && combined <= threshold) continue
            val hit = KnowledgeHit(chunkId = chunk.id, docId = chunk.docId, docName = chunk.docName, chunkIndex = chunk.chunkIndex, text = chunk.text, score = combined,
                vectorScore = if (hasVec) vec else 0f, lexicalScore = lex)
            var pos = topHits.size
            while (pos > 0 && topHits[pos - 1].score < combined) pos--
            topHits.add(pos, hit)
            if (topHits.size > topK) topHits.removeAt(topK)
            if (topHits.size == topK) threshold = topHits[topK - 1].score
        }
        return topHits
    }
    fun buildRagPrompt(hits: List<KnowledgeHit>, userQuestion: String): String {
        if (hits.isEmpty()) return userQuestion
        return buildString {
            append("Use the local knowledge base excerpts below to answer the user's question accurately in the user's language. ")
            append("Cite sources inline like [1], [2]. If the excerpts do not contain the answer, state that clearly.\n\n")
            hits.forEachIndexed { idx, hit -> append("[").append(idx + 1).append("] ").append(hit.docName).append(" (#").append(hit.chunkIndex + 1).append(")\n"); append(hit.text.trim()).append("\n\n") }
            append("Question:\n").append(userQuestion.trim())
        }
    }
}
