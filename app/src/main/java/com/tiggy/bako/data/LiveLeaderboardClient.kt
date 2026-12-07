package com.tiggy.bako.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

enum class LiveBoardSource(val displayName: String, val homeUrl: String) {
    ArtificialAnalysis("Artificial Analysis", "https://artificialanalysis.ai"),
    JevDecisionIndex("Decision Index (Jev)", "https://huggingface.co/spaces/multimodalart/jev-decision-index"),
    HfOpenLlm("HF Open LLM (≤10B)", "https://huggingface.co/spaces/open-llm-leaderboard/open_llm_leaderboard")
}

enum class LiveChatTier(val pathSuffix: String) { Tiny("/models/open-source/tiny"), Small("/models/open-source/small"), AllOpen("/models/open-source") }
enum class LiveImageTrack(val pathSuffix: String) { TextToImage("/image/leaderboard/text-to-image"), ImageEditing("/image/leaderboard/editing") }
enum class LiveMusicTrack(val pathSuffix: String) { Vocals("/music/leaderboard/vocals"), Instrumental("/music/leaderboard/instrumental") }
enum class LiveSpeechTrack(val pathSuffix: String) { ProviderVoice("/text-to-speech/leaderboard/provider-voice"), ControlledVoice("/text-to-speech/leaderboard/controlled-voice"), SpeechToSpeech("/speech-to-speech") }

data class LiveLeaderboardEntry(
    val rank: Int,
    val name: String,
    val creator: String,
    val primaryMetricLabel: String,
    val secondaryMetricLabel: String = "",
    val openWeights: Boolean = false,
    val paramsBillions: Double? = null,
    val estimatedBytes: Long? = null,
    val huggingFaceRepo: String? = null,
    val searchQuery: String? = null,
    val searchCategory: HubSearchCategory? = null,
    val upstreamUrl: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("rank", rank); put("name", name); put("creator", creator)
        put("primary", primaryMetricLabel); put("secondary", secondaryMetricLabel); put("openWeights", openWeights)
        paramsBillions?.let { put("paramsB", it) }
        estimatedBytes?.let { put("estBytes", it) }
        huggingFaceRepo?.takeIf(String::isNotBlank)?.let { put("hfRepo", it) }
        searchQuery?.takeIf(String::isNotBlank)?.let { put("searchQuery", it) }
        searchCategory?.let { put("searchCat", it.name) }
        upstreamUrl?.takeIf(String::isNotBlank)?.let { put("url", it) }
    }

    companion object {
        fun fromJson(o: JSONObject): LiveLeaderboardEntry = LiveLeaderboardEntry(
            rank = o.optInt("rank", 0), name = o.optString("name"), creator = o.optString("creator"),
            primaryMetricLabel = o.optString("primary"), secondaryMetricLabel = o.optString("secondary"),
            openWeights = o.optBoolean("openWeights", false),
            paramsBillions = if (o.has("paramsB")) o.optDouble("paramsB").takeIf(Double::isFinite) else null,
            estimatedBytes = if (o.has("estBytes")) o.optLong("estBytes").takeIf { it > 0L } else null,
            huggingFaceRepo = o.optString("hfRepo").takeIf(String::isNotBlank),
            searchQuery = o.optString("searchQuery").takeIf(String::isNotBlank),
            searchCategory = o.optString("searchCat").takeIf(String::isNotBlank)?.let { runCatching { HubSearchCategory.valueOf(it) }.getOrNull() },
            upstreamUrl = o.optString("url").takeIf(String::isNotBlank)
        )
    }
}

data class LiveLeaderboardSnapshot(
    val boardId: String,
    val source: LiveBoardSource,
    val modality: BenchmarkModality,
    val sourceUrl: String,
    val fetchedAtMs: Long,
    val entries: List<LiveLeaderboardEntry>,
    val fromCache: Boolean = false,
    val stale: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("schemaVersion", 1); put("boardId", boardId); put("source", source.name)
        put("modality", modality.name); put("sourceUrl", sourceUrl); put("fetchedAtMs", fetchedAtMs)
        put("entries", JSONArray().apply { entries.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): LiveLeaderboardSnapshot? {
            if (o.optInt("schemaVersion") != 1) return null
            val source = runCatching { LiveBoardSource.valueOf(o.getString("source")) }.getOrNull() ?: return null
            val modality = runCatching { BenchmarkModality.valueOf(o.getString("modality")) }.getOrNull() ?: return null
            val arr = o.optJSONArray("entries") ?: return null
            val entries = (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.let(LiveLeaderboardEntry::fromJson) }
            if (entries.isEmpty()) return null
            return LiveLeaderboardSnapshot(o.getString("boardId"), source, modality, o.optString("sourceUrl", source.homeUrl), o.optLong("fetchedAtMs", 0L), entries, fromCache = true)
        }
    }
}

/** Fetches and caches live public model leaderboards (Artificial Analysis, Jev Decision Index, HF Open LLM). */
object LiveLeaderboardClient {
    private const val AA_BASE = "https://artificialanalysis.ai"
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L
    private const val MAX_RESPONSE_BYTES = 6 * 1024 * 1024
    private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/131.0"
    private val SAFE_CACHE_ID = Regex("[^a-z0-9_-]")
    private val PAREN_REGEX = Regex("""\s*\([^)]*\)""")
    private val PARAMS_REGEX = Regex("""(?i)\b(\d+(?:\.\d+)?)\s*B\b""")

    fun boardId(
        source: LiveBoardSource, modality: BenchmarkModality,
        chatTier: LiveChatTier = LiveChatTier.Tiny, musicTrack: LiveMusicTrack = LiveMusicTrack.Vocals,
        speechTrack: LiveSpeechTrack = LiveSpeechTrack.ControlledVoice, imageTrack: LiveImageTrack = LiveImageTrack.TextToImage
    ): String = when (source) {
        LiveBoardSource.ArtificialAnalysis -> when (modality) {
            BenchmarkModality.Chat -> "aa_chat_${chatTier.name.lowercase(Locale.ROOT)}"
            BenchmarkModality.Decision -> "aa_decision"
            BenchmarkModality.Image -> "aa_image_${imageTrack.name.lowercase(Locale.ROOT)}"
            BenchmarkModality.Video -> "aa_video_t2v"
            BenchmarkModality.Music -> "aa_music_${musicTrack.name.lowercase(Locale.ROOT)}"
            BenchmarkModality.Speech -> "aa_speech_${speechTrack.name.lowercase(Locale.ROOT)}"
            BenchmarkModality.Transcribe -> "aa_stt"
        }
        LiveBoardSource.JevDecisionIndex -> "jev_decision_v04"
        LiveBoardSource.HfOpenLlm -> "hf_open_llm_10b"
    }

    fun sourcePageUrl(
        source: LiveBoardSource, modality: BenchmarkModality,
        chatTier: LiveChatTier = LiveChatTier.Tiny, musicTrack: LiveMusicTrack = LiveMusicTrack.Vocals,
        speechTrack: LiveSpeechTrack = LiveSpeechTrack.ControlledVoice, imageTrack: LiveImageTrack = LiveImageTrack.TextToImage
    ): String = when (source) {
        LiveBoardSource.ArtificialAnalysis -> when (modality) {
            BenchmarkModality.Chat -> "$AA_BASE${chatTier.pathSuffix}"
            BenchmarkModality.Decision -> "$AA_BASE/evaluations/artificial-analysis-decision-index"
            BenchmarkModality.Image -> "$AA_BASE${imageTrack.pathSuffix}"
            BenchmarkModality.Video -> "$AA_BASE/video/leaderboard/text-to-video"
            BenchmarkModality.Music -> "$AA_BASE${musicTrack.pathSuffix}"
            BenchmarkModality.Speech -> "$AA_BASE${speechTrack.pathSuffix}"
            BenchmarkModality.Transcribe -> "$AA_BASE/speech-to-text"
        }
        LiveBoardSource.JevDecisionIndex -> "https://huggingface.co/spaces/multimodalart/jev-decision-index"
        LiveBoardSource.HfOpenLlm -> "https://huggingface.co/spaces/open-llm-leaderboard/open_llm_leaderboard"
    }

    fun readCached(context: Context, boardId: String): LiveLeaderboardSnapshot? {
        val file = cacheFile(context, boardId)
        return if (file.isFile) runCatching { LiveLeaderboardSnapshot.fromJson(JSONObject(file.readText())) }.getOrNull() else null
    }

    suspend fun loadBoard(
        context: Context, source: LiveBoardSource, modality: BenchmarkModality, hubSettings: HubSettings,
        chatTier: LiveChatTier = LiveChatTier.Tiny, musicTrack: LiveMusicTrack = LiveMusicTrack.Vocals,
        speechTrack: LiveSpeechTrack = LiveSpeechTrack.ControlledVoice, imageTrack: LiveImageTrack = LiveImageTrack.TextToImage,
        forceRefresh: Boolean = false
    ): Result<LiveLeaderboardSnapshot> = withContext(Dispatchers.IO) {
        val id = boardId(source, modality, chatTier, musicTrack, speechTrack, imageTrack)
        val cached = readCached(context, id)
        val now = System.currentTimeMillis()
        if (!forceRefresh && cached != null && now - cached.fetchedAtMs in 0..CACHE_TTL_MS) {
            return@withContext Result.success(cached.copy(fromCache = true, stale = false))
        }
        val fetched = runCatching {
            val pageUrl = sourcePageUrl(source, modality, chatTier, musicTrack, speechTrack, imageTrack)
            val entries = when (source) {
                LiveBoardSource.ArtificialAnalysis -> when (modality) {
                    BenchmarkModality.Chat -> parseAaOpenSourceModels(httpGet(pageUrl), chatTier)
                    BenchmarkModality.Decision -> parseAaDecisionIndex(httpGet(pageUrl))
                    BenchmarkModality.Image, BenchmarkModality.Video, BenchmarkModality.Music -> parseAaArenaLeaderboard(httpGet(pageUrl), modality)
                    BenchmarkModality.Speech -> if (speechTrack == LiveSpeechTrack.SpeechToSpeech) parseAaS2sLeaderboard(httpGet(pageUrl)) else parseAaArenaLeaderboard(httpGet(pageUrl), BenchmarkModality.Speech)
                    BenchmarkModality.Transcribe -> parseAaSttLeaderboard(httpGet(pageUrl))
                }
                LiveBoardSource.JevDecisionIndex -> parseJevDecisionIndex(httpGet("${hubSettings.effectiveBaseUrl}/spaces/multimodalart/jev-decision-index/resolve/main/data/v03.json"))
                LiveBoardSource.HfOpenLlm -> parseHfOpenLlmLeaderboard(
                    httpGet("https://datasets-server.huggingface.co/filter?dataset=open-llm-leaderboard/contents&config=default&split=train&where=%22%23Params+(B)%22+%3C%3D+10+AND+%22%23Params+(B)%22+%3E+0.3&orderby=%22Average+%E2%AC%86%EF%B8%8F%22+DESC&offset=0&length=40")
                )
            }
            if (entries.isEmpty()) throw IOException("No leaderboard entries parsed")
            LiveLeaderboardSnapshot(id, source, modality, pageUrl, System.currentTimeMillis(), entries).also { writeCache(context, it) }
        }
        when {
            fetched.isSuccess -> fetched
            cached != null -> Result.success(cached.copy(fromCache = true, stale = true))
            else -> fetched
        }
    }

    private fun cacheFile(context: Context, boardId: String): File =
        File(File(context.cacheDir, "live_leaderboards"), "${boardId.replace(SAFE_CACHE_ID, "_")}.json")

    private fun writeCache(context: Context, snapshot: LiveLeaderboardSnapshot) {
        runCatching {
            val target = cacheFile(context, snapshot.boardId)
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(snapshot.toJson().toString())
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        }
    }

    private fun httpGet(urlString: String): String {
        var lastError: IOException? = null
        for (attempt in 1..3) {
            try { return httpGetOnce(urlString) } catch (e: IOException) {
                lastError = e
                if (attempt < 3) runCatching { Thread.sleep(450L * attempt) }
            }
        }
        throw lastError ?: IOException("Network request failed")
    }

    private fun httpGetOnce(urlString: String): String {
        var currentUrl = urlString
        for (redirects in 0 until 5) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false; connectTimeout = 20_000; readTimeout = 25_000; requestMethod = "GET"
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "text/html,application/json;q=0.9,*/*;q=0.8")
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Connection", "close")
            }
            try {
                val code = conn.responseCode
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    val loc = conn.getHeaderField("Location") ?: throw IOException("Redirect missing location")
                    currentUrl = URL(URL(currentUrl), loc).toString()
                    continue
                }
                if (code !in 200..299) throw IOException("HTTP $code")
                return conn.inputStream.use { ResumableHttpDownloader.readLimited(it, MAX_RESPONSE_BYTES) }
            } finally { conn.disconnect() }
        }
        throw IOException("Too many redirects")
    }

    /** Unescapes Next.js App Router RSC payload strings (`self.__next_f.push([1,"..."])`). */
    internal fun extractNextRscText(html: String): String {
        val sb = StringBuilder(html.length / 2)
        val needle = "self.__next_f.push([1,\""
        var pos = 0
        while (true) {
            val start = html.indexOf(needle, pos)
            if (start < 0) break
            var i = start + needle.length
            val rawStart = i
            var escaped = false
            while (i < html.length) {
                val c = html[i]
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') break
                i++
            }
            if (i >= html.length) break
            runCatching { sb.append(JSONArray("[\"${html.substring(rawStart, i)}\"]").getString(0)) }
            pos = i + 1
        }
        return sb.toString()
    }

    private fun extractBalanced(text: String, start: Int, open: Char, close: Char): String? {
        if (start !in text.indices || text[start] != open) return null
        var depth = 0; var inString = false; var escaped = false
        for (i in start until text.length) {
            val c = text[i]
            if (inString) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                open -> depth++
                close -> if (--depth == 0) return text.substring(start, i + 1)
            }
        }
        return null
    }

    internal fun extractBalancedJsonArray(text: String, openBracketIndex: Int): String? = extractBalanced(text, openBracketIndex, '[', ']')
    internal fun extractBalancedJsonObject(text: String, openBraceIndex: Int): String? = extractBalanced(text, openBraceIndex, '{', '}')

    private fun scanEnclosingObjects(rsc: String, needle: String, findStart: (Int) -> Int, onObject: (JSONObject) -> Boolean) {
        var pos = 0
        while (true) {
            val hit = rsc.indexOf(needle, pos)
            if (hit < 0) break
            val objStart = findStart(hit)
            val objText = if (objStart >= 0) extractBalancedJsonObject(rsc, objStart) else null
            if (objText != null) {
                val parsed = runCatching { JSONObject(objText) }.getOrNull()
                pos = objStart + objText.length
                if (parsed != null && !onObject(parsed)) break
            } else {
                pos = hit + needle.length
            }
        }
    }

    private fun JSONObject.optFiniteDouble(key: String, positiveOnly: Boolean = false): Double? =
        if (has(key) && !isNull(key)) optDouble(key, Double.NaN).takeIf { it.isFinite() && (!positiveOnly || it > 0.0) } else null

    private fun JSONObject.optNonNullString(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)

    private fun fmtB(b: Double): String = String.format(Locale.US, if (b >= 10.0) "%.0fB" else "%.1fB", b)

    internal fun parseAaOpenSourceModels(html: String, tier: LiveChatTier): List<LiveLeaderboardEntry> {
        val rsc = extractNextRscText(html).ifBlank { html }
        val marker = "\"initialModels\":["
        val idx = rsc.indexOf(marker).takeIf { it >= 0 } ?: return emptyList()
        val array = extractBalancedJsonArray(rsc, idx + marker.length - 1)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptyList()

        data class RawLlm(val slug: String, val name: String, val creator: String, val paramsB: Double?, val activeB: Double?, val ctxTokens: Long, val index: Double?, val score: Double?, val reasoning: Boolean, val weightsUrl: String?)
        val seen = HashSet<String>()
        val items = ArrayList<RawLlm>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val slug = obj.optString("slug").ifBlank { obj.optString("id") }
            val name = obj.optString("shortName").ifBlank { obj.optString("name") }
            if (name.isBlank() || !seen.add(slug.ifBlank { name })) continue
            val creator = obj.optJSONObject("modelCreator")?.optString("name").orEmpty().ifBlank { obj.optJSONObject("creator")?.optString("name").orEmpty() }
            items += RawLlm(slug, name, creator, obj.optFiniteDouble("parameters", true), obj.optFiniteDouble("inferenceParametersActiveBillions", true), obj.optLong("contextWindowTokens", 0L), obj.optFiniteDouble("intelligenceIndex"), obj.optFiniteDouble("score"), obj.optBoolean("isReasoning", false), obj.optNonNullString("modelWeightsSourceUrl"))
        }

        return items.sortedWith(
            compareByDescending<RawLlm> { it.score != null }.thenByDescending { it.score ?: -1.0 }
                .thenByDescending { it.index != null }.thenByDescending { it.index ?: -1.0 }
        ).take(40).mapIndexed { pos, item ->
            val primary = when {
                item.score != null && item.index != null -> String.format(Locale.US, "AA Score %.0f · Intel %.1f", item.score, item.index)
                item.score != null -> String.format(Locale.US, "AA Score %.0f", item.score)
                item.index != null -> String.format(Locale.US, "Intelligence %.1f", item.index)
                else -> "Open Weights"
            }
            val secondary = buildList {
                item.paramsB?.let { add(fmtB(it) + item.activeB?.let { a -> " (${fmtB(a)} active)" }.orEmpty()) }
                if (item.ctxTokens >= 1024L) { val k = item.ctxTokens / 1024L; add(if (k >= 1000L) "${k / 1000}M ctx" else "${k}K ctx") }
                if (item.reasoning) add("Reasoning")
            }.joinToString(" · ")
            val matched = ModelBenchmarkCatalog.matchRepoOrName(item.name) ?: ModelBenchmarkCatalog.matchRepoOrName(item.slug) ?: item.weightsUrl?.let(ModelBenchmarkCatalog::matchRepoOrName)
            LiveLeaderboardEntry(pos + 1, item.name, item.creator, primary, secondary, true, item.paramsB, item.paramsB?.let { (it * 650_000_000.0).toLong() }, matched?.recommendedRepo, cleanSearchQuery(item.name), matched?.searchCategory ?: HubSearchCategory.GgufChat, if (item.slug.isNotBlank()) "$AA_BASE/models/${item.slug}" else "$AA_BASE${tier.pathSuffix}")
        }
    }

    internal fun parseAaDecisionIndex(html: String): List<LiveLeaderboardEntry> {
        val rsc = extractNextRscText(html).ifBlank { html }
        data class RawDec(val slug: String, val name: String, val creator: String, val indexScore: Double, val acc: Double?, val ms: Double?)
        val seen = HashSet<String>(); val rows = ArrayList<RawDec>()
        scanEnclosingObjects(rsc, "\"kind\":\"decisionModel\"", { rsc.lastIndexOf('{', it) }) { obj ->
            val slug = obj.optString("slug"); val name = obj.optString("name"); val score = obj.optDouble("indexScore", Double.NaN)
            if (name.isNotBlank() && score.isFinite() && seen.add(slug.ifBlank { name })) {
                rows += RawDec(slug, name, obj.optString("creatorName").ifBlank { obj.optString("hostName") }, score, obj.optFiniteDouble("accuracyIndexScore"), obj.optFiniteDouble("timePerTaskMs", true))
            }
            true
        }
        return rows.sortedByDescending { it.indexScore }.mapIndexed { idx, row ->
            val low = "${row.slug} ${row.name}".lowercase(Locale.ROOT)
            val isOpen = listOf("elephant", "mammoth", "bison", "glide", "onejev", "groundhog").any { it in low }
            val paramsB = parseParamsFromName(row.name)
            val hfRepo = decisionRepoFor(low)
            val sec = listOfNotNull(row.acc?.let { String.format(Locale.US, "Accuracy %.1f", it) }, row.ms?.let { String.format(Locale.US, "%.0f ms", it) }).joinToString(" · ")
            LiveLeaderboardEntry(idx + 1, row.name, row.creator, String.format(Locale.US, "Decision Index %.1f", row.indexScore), sec, isOpen, paramsB, paramsB?.let { (it * 650_000_000.0).toLong() }, hfRepo, if (isOpen) cleanSearchQuery(row.name) else null, if (isOpen) HubSearchCategory.DecisionGguf else null, "$AA_BASE/evaluations/artificial-analysis-decision-index")
        }
    }

    internal fun parseAaArenaLeaderboard(html: String, modality: BenchmarkModality): List<LiveLeaderboardEntry> {
        val rsc = extractNextRscText(html).ifBlank { html }
        data class RawArena(val id: String, val name: String, val creator: String, val rank: Int, val elo: Double, val appearances: Int, val owFlag: Boolean, val owUrl: String?, val modelUrl: String?)
        val seen = HashSet<String>(); val rows = ArrayList<RawArena>(); var prevRank = -1
        scanEnclosingObjects(rsc, "\"values\":{\"id\":\"", { it + "\"values\":".length }) { parsed ->
            val rank = parsed.optInt("rank", -1); val elo = parsed.optDouble("elo", Double.NaN); val name = parsed.optString("name")
            if (rank < 0 || !elo.isFinite() || name.isBlank()) return@scanEnclosingObjects true
            if (rows.size >= 5 && rank < prevRank) return@scanEnclosingObjects false
            prevRank = rank
            val id = parsed.optString("id").ifBlank { name }
            if (seen.add(id)) {
                rows += RawArena(id, name, parsed.optJSONObject("creator")?.optString("name").orEmpty(), rank, elo, parsed.optInt("appearances", 0), parsed.optBoolean("openWeights", false) || parsed.optBoolean("isOpenWeights", false), parsed.optNonNullString("openWeightsUrl"), parsed.optNonNullString("url"))
            }
            true
        }
        val defaultCat = when (modality) {
            BenchmarkModality.Image -> HubSearchCategory.SdImage; BenchmarkModality.Video -> HubSearchCategory.VideoWan
            BenchmarkModality.Music -> HubSearchCategory.MusicAudio; BenchmarkModality.Speech -> HubSearchCategory.SpeechTts
            else -> HubSearchCategory.GgufChat
        }
        return rows.sortedWith(compareBy<RawArena> { it.rank }.thenByDescending { it.elo }).mapIndexed { idx, row ->
            val isOpen = row.owFlag || row.owUrl != null
            val matched = if (isOpen) ModelBenchmarkCatalog.matchRepoOrName(row.name) ?: row.owUrl?.let(ModelBenchmarkCatalog::matchRepoOrName) else null
            val paramsB = parseParamsFromName(row.name)
            val sec = if (row.appearances > 0) String.format(Locale.US, "%,d votes", row.appearances) else ""
            LiveLeaderboardEntry(idx + 1, row.name, row.creator, String.format(Locale.US, "ELO %.0f", row.elo), sec, isOpen, paramsB, paramsB?.let { (it * 650_000_000.0).toLong() }, matched?.recommendedRepo, if (isOpen) cleanSearchQuery(row.name) else null, if (isOpen) (matched?.searchCategory ?: defaultCat) else null, row.modelUrl?.let { if (it.startsWith("http")) it else "$AA_BASE$it" } ?: sourcePageUrl(LiveBoardSource.ArtificialAnalysis, modality))
        }
    }

    internal fun parseAaSttLeaderboard(html: String): List<LiveLeaderboardEntry> {
        val rsc = extractNextRscText(html).ifBlank { html }
        data class RawStt(val id: String, val name: String, val creator: String, val wer: Double, val speed: Double?, val ow: Boolean, val hostsUrl: String?)
        val seen = HashSet<String>(); val rows = ArrayList<RawStt>()
        scanEnclosingObjects(rsc, "\"aaWerIndex\":", { hit ->
            var brace = hit; var depth = 0
            while (brace >= 0 && hit - brace < 16_000) {
                when (rsc[brace]) { '}' -> depth++; '{' -> if (depth == 0) return@scanEnclosingObjects brace else depth-- }
                brace--
            }
            -1
        }) { obj ->
            val wer = obj.optDouble("aaWerIndex", Double.NaN)
            val modelObj = obj.optJSONObject("model")
            val name = modelObj?.optString("name")?.takeIf(String::isNotBlank) ?: obj.optString("name")
            val id = modelObj?.optString("id")?.takeIf(String::isNotBlank) ?: name
            if (name.isNotBlank() && wer.isFinite() && wer > 0.0 && wer < 1.0 && seen.add(id)) {
                val creator = modelObj?.optJSONObject("creator")?.optString("name")?.takeIf(String::isNotBlank) ?: obj.optJSONObject("host")?.optString("name").orEmpty()
                val speed = obj.optJSONObject("performance")?.optFiniteDouble("medianSpeedFactor", true)
                val owVal = modelObj?.opt("openWeights")
                val ow = (when (owVal) { is Boolean -> owVal; is String -> owVal.isNotBlank() && !owVal.equals("false", true) && !owVal.equals("null", true); else -> false }) ||
                    listOf("Whisper", "Qwen", "Parakeet", "Canary", "Voxtral", "SenseVoice").any { name.contains(it, true) }
                rows += RawStt(id, name, creator, wer, speed, ow, obj.optString("hostsUrl").takeIf(String::isNotBlank))
            }
            true
        }
        return rows.sortedBy { it.wer }.take(50).mapIndexed { idx, row ->
            val matched = if (row.ow) ModelBenchmarkCatalog.matchRepoOrName(row.name) else null
            val paramsB = parseParamsFromName(row.name)
            val sec = row.speed?.let { String.format(Locale.US, "%.0fx speed", it) }.orEmpty()
            LiveLeaderboardEntry(idx + 1, row.name, row.creator, String.format(Locale.US, "WER %.2f%%", row.wer * 100.0), sec, row.ow, paramsB, paramsB?.let { (it * 900_000_000.0).toLong() }, matched?.recommendedRepo, if (row.ow) cleanSearchQuery(row.name) else null, if (row.ow) HubSearchCategory.SpeechAsr else null, row.hostsUrl?.let { if (it.startsWith("http")) it else "$AA_BASE$it" } ?: "$AA_BASE/speech-to-text")
        }
    }

    internal fun parseAaS2sLeaderboard(html: String): List<LiveLeaderboardEntry> {
        val rsc = extractNextRscText(html).ifBlank { html }
        data class RawS2s(val id: String, val name: String, val creator: String, val rank: Int, val elo: Double, val taskRate: Double?, val appearances: Int)
        val seen = HashSet<String>(); val rows = ArrayList<RawS2s>()
        scanEnclosingObjects(rsc, "\"sliceKey\":\"overall\"", { rsc.lastIndexOf('{', it) }) { obj ->
            val name = obj.optString("name"); val elo = obj.optDouble("elo", Double.NaN)
            val id = obj.optString("modelKey").ifBlank { obj.optString("id").ifBlank { name } }
            if (name.isNotBlank() && elo.isFinite() && seen.add(id)) {
                val rate = obj.optDouble("taskCompletionRate", Double.NaN).takeIf { it.isFinite() && it in 0.0..1.0 }
                rows += RawS2s(id, name, obj.optString("creatorName"), obj.optInt("rank", Int.MAX_VALUE), elo, rate, obj.optInt("appearances", 0))
            }
            true
        }
        return rows.sortedWith(compareBy<RawS2s> { it.rank }.thenByDescending { it.elo }).mapIndexed { idx, row ->
            val low = row.name.lowercase(Locale.ROOT)
            val isOpen = listOf("qwen", "lfm", "ming", "personaplex", "moshi").any { it in low }
            val matched = if (isOpen) ModelBenchmarkCatalog.matchRepoOrName(row.name) else null
            val sec = buildList {
                row.taskRate?.let { add(String.format(Locale.US, "Task %.0f%%", it * 100.0)) }
                if (row.appearances > 0) add(String.format(Locale.US, "%,d votes", row.appearances))
            }.joinToString(" · ")
            LiveLeaderboardEntry(idx + 1, row.name, row.creator, String.format(Locale.US, "ELO %.0f", row.elo), sec, isOpen, huggingFaceRepo = matched?.recommendedRepo, searchQuery = if (isOpen) cleanSearchQuery(row.name) else null, searchCategory = if (isOpen) HubSearchCategory.SpeechS2S else null, upstreamUrl = "$AA_BASE/speech-to-speech")
        }
    }

    internal fun parseJevDecisionIndex(jsonText: String): List<LiveLeaderboardEntry> {
        val arr = runCatching { JSONObject(jsonText) }.getOrNull()?.optJSONArray("models") ?: return emptyList()
        data class RawJev(val engine: String, val name: String, val score: Double, val pubScore: Double?, val rankTie: Int)
        val rows = ArrayList<RawJev>(arr.length())
        for (i in 0 until arr.length()) {
            val m = arr.optJSONObject(i) ?: continue
            val score = m.optDouble("v", Double.NaN); val name = m.optString("name")
            if (score.isFinite() && name.isNotBlank()) rows += RawJev(m.optString("engine"), name, score, m.optFiniteDouble("pub"), m.optInt("rank_tie", 0))
        }
        val sorted = rows.sortedByDescending { it.score }
        val topIds = sorted.take(45).mapTo(HashSet()) { it.engine }
        val indexed = buildList {
            for (i in 0 until minOf(45, sorted.size)) add(i + 1 to sorted[i])
            for (i in 45 until sorted.size) {
                val r = sorted[i]; val low = "${r.name} ${r.engine}".lowercase(Locale.ROOT)
                if ((low.contains("onejev1.6-4b") || low.contains("onejev1.6-0.8b") || low.contains("onejev1.6-9b") || low.contains("elephant")) && topIds.add(r.engine)) {
                    add(i + 1 to r)
                }
            }
        }
        return indexed.map { (fullRank, row) ->
            val low = "${row.name} ${row.engine}".lowercase(Locale.ROOT)
            val hfRepo = decisionRepoFor(low)
            val isOpen = hfRepo != null || listOf("onejev", "glide", "qwen", "gemma", "llama", "mammoth", "bison").any { it in low }
            val paramsB = parseParamsFromName(row.name) ?: parseParamsFromName(row.engine)
            val sec = listOfNotNull(row.pubScore?.let { String.format(Locale.US, "Public %.1f", it) }, paramsB?.let(::fmtB)).joinToString(" · ")
            LiveLeaderboardEntry(fullRank, row.name, if (row.rankTie > 0) "Rank #${row.rankTie} (tied)" else "", String.format(Locale.US, "DI v0.4 %.1f", row.score), sec, isOpen, paramsB, paramsB?.let { (it * 650_000_000.0).toLong() }, hfRepo, if (isOpen) cleanSearchQuery(row.name) else null, if (isOpen) HubSearchCategory.DecisionGguf else null, "https://huggingface.co/spaces/multimodalart/jev-decision-index")
        }
    }

    internal fun parseHfOpenLlmLeaderboard(jsonText: String): List<LiveLeaderboardEntry> {
        val rows = runCatching { JSONObject(jsonText) }.getOrNull()?.optJSONArray("rows") ?: return emptyList()
        val seen = HashSet<String>(); val results = ArrayList<LiveLeaderboardEntry>()
        for (i in 0 until rows.length()) {
            val rowObj = rows.optJSONObject(i)?.optJSONObject("row") ?: continue
            if (!rowObj.optBoolean("Available on the hub", true)) continue
            val fullName = rowObj.optString("fullname").trim()
            val avg = rowObj.optDouble("Average ⬆️", Double.NaN)
            val paramsB = rowObj.optFiniteDouble("#Params (B)", true)
            if (fullName.isBlank() || !avg.isFinite() || !seen.add(fullName.lowercase(Locale.ROOT))) continue
            val shortName = fullName.substringAfter('/', fullName)
            val sec = listOfNotNull(paramsB?.let { String.format(Locale.US, "%.1fB", it) }, rowObj.optString("Hub License").takeIf { it.isNotBlank() && it != "?" }).joinToString(" · ")
            results += LiveLeaderboardEntry(results.size + 1, shortName, fullName.substringBefore('/', ""), String.format(Locale.US, "Open LLM Avg %.1f", avg), sec, true, paramsB, paramsB?.let { (it * 650_000_000.0).toLong() }, null, cleanSearchQuery(shortName), HubSearchCategory.GgufChat, "https://huggingface.co/$fullName")
            if (results.size >= 30) break
        }
        return results
    }

    private fun decisionRepoFor(low: String): String? = when {
        "onejev1.6-0.8b" in low || ("onejev" in low && "0.8b" in low) -> "mradermacher/OneJev1.6-0.8B-GGUF"
        "onejev1.6-4b" in low || ("onejev" in low && "4b" in low) -> "mradermacher/OneJev1.6-4B-GGUF"
        "onejev1.6-9b" in low || ("onejev" in low && "9b" in low) -> "mradermacher/OneJev1.6-9B-GGUF"
        "elephant" in low -> "mradermacher/elephant-1-GGUF"
        else -> null
    }

    private fun parseParamsFromName(name: String): Double? =
        PARAMS_REGEX.find(name)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it in 0.1..5000.0 }

    private fun cleanSearchQuery(name: String): String =
        name.replace(PAREN_REGEX, "").replace("[", "").replace("]", "").trim()
}
