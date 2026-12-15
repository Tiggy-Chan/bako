package com.tiggy.bako.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection

/**
 * Lightweight hot-updatable curated frontier model catalog hosted in Bako's public GitHub repo
 * (`docs/catalog/featured_models_v1.json`) with strict HTTPS, 256 KB size cap, 6-hour local cache,
 * and seamless offline fallback to the APK's built-in recommendations.
 */
object RemoteCatalogManager {
    const val DEFAULT_CATALOG_URL = "https://raw.githubusercontent.com/Tiggy-Chan/bako/main/docs/catalog/featured_models_v1.json"
    private const val CACHE_FILE_NAME = "remote_featured_catalog_v1.json"
    private const val MAX_CATALOG_BYTES = 256 * 1024
    private const val CACHE_TTL_MS = 6L * 60L * 60L * 1000L

    private val cachedByCategory = ConcurrentHashMap<HubSearchCategory, List<HfRepoSummary>>()
    @Volatile private var lastUpdatedAt: String = ""

    fun remoteRecommendations(category: HubSearchCategory): List<HfRepoSummary> = cachedByCategory[category].orEmpty()

    fun updatedAtLabel(): String = lastUpdatedAt

    /** Loads any locally cached remote catalog synchronously (non-blocking disk read). */
    fun loadCached(context: Context) {
        val file = File(context.applicationContext.filesDir, CACHE_FILE_NAME)
        if (!file.isFile || file.length() > MAX_CATALOG_BYTES) return
        runCatching { applyParsed(parseCatalogJson(file.readText(StandardCharsets.UTF_8))) }
    }

    /** Refreshes the curated frontier model list if cache is older than 6 hours (or when forced). */
    suspend fun refreshIfStale(context: Context, force: Boolean = false, url: String = DEFAULT_CATALOG_URL): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val cacheFile = File(appCtx.filesDir, CACHE_FILE_NAME)
        if (cacheFile.isFile && cachedByCategory.isEmpty()) {
            runCatching { applyParsed(parseCatalogJson(cacheFile.readText(StandardCharsets.UTF_8))) }
        }
        val ageMs = if (cacheFile.isFile) System.currentTimeMillis() - cacheFile.lastModified() else Long.MAX_VALUE
        if (!force && ageMs < CACHE_TTL_MS && cachedByCategory.isNotEmpty()) return@withContext false
        if (!url.startsWith("https://", ignoreCase = true)) return@withContext false
        runCatching {
            val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "Bako-Catalog/1")
            }
            try {
                if (conn.responseCode !in 200..299) return@runCatching false
                val raw = ResumableHttpDownloader.readLimited(conn.inputStream, MAX_CATALOG_BYTES)
                val parsed = parseCatalogJson(raw)
                if (parsed.second.isEmpty()) return@runCatching false
                applyParsed(parsed)
                val tmp = File(appCtx.filesDir, "$CACHE_FILE_NAME.tmp")
                tmp.writeText(raw, StandardCharsets.UTF_8)
                if (cacheFile.exists()) cacheFile.delete()
                tmp.renameTo(cacheFile)
                true
            } finally {
                conn.disconnect()
            }
        }.getOrDefault(false)
    }

    /** Pure-JVM parser for `featured_models_v1.json` (strictly schema-validated, rejects malformed repos). */
    fun parseCatalogJson(raw: String): Pair<String, Map<HubSearchCategory, List<HfRepoSummary>>> {
        val root = JSONObject(raw)
        require(root.optInt("schemaVersion", 0) == 1) { "Unsupported remote catalog schemaVersion" }
        val updatedAt = root.optString("updatedAt").trim().take(32)
        val catsObj = root.optJSONObject("categories") ?: return updatedAt to emptyMap()
        val out = linkedMapOf<HubSearchCategory, List<HfRepoSummary>>()
        val catKeys = mapOf(
            "gguf_chat" to HubSearchCategory.GgufChat,
            "mnn_chat" to HubSearchCategory.MnnChat,
            "decision_gguf" to HubSearchCategory.DecisionGguf,
            "sd_image" to HubSearchCategory.SdImage,
            "video_wan" to HubSearchCategory.VideoWan,
            "music_audio" to HubSearchCategory.MusicAudio,
            "speech_tts" to HubSearchCategory.SpeechTts,
            "speech_asr" to HubSearchCategory.SpeechAsr,
            "speech_s2s" to HubSearchCategory.SpeechS2S,
            "document_ocr" to HubSearchCategory.DocumentOcr,
            "embedding" to HubSearchCategory.Embedding
        )
        val repoRegex = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
        for ((key, category) in catKeys) {
            val arr = catsObj.optJSONArray(key) ?: continue
            val list = buildList {
                for (i in 0 until arr.length().coerceAtMost(24)) {
                    val o = arr.optJSONObject(i) ?: continue
                    val repo = o.optString("repo").trim()
                    if (!repoRegex.matches(repo)) continue
                    val parts = repo.split('/')
                    val tagsArr = o.optJSONArray("tags")
                    val tags = buildList {
                        if (tagsArr != null) {
                            for (j in 0 until tagsArr.length().coerceAtMost(10)) {
                                tagsArr.optString(j).trim().takeIf { it.isNotEmpty() }?.let(::add)
                            }
                        }
                    }
                    val desc = o.optString("description").trim().take(220)
                    add(HfRepoSummary(id = repo, author = parts[0], name = parts[1], downloads = 0, likes = 0, pipelineTag = "", tags = tags, gated = false, summary = desc))
                }
            }
            if (list.isNotEmpty()) out[category] = list
        }
        return updatedAt to out
    }

    private fun applyParsed(parsed: Pair<String, Map<HubSearchCategory, List<HfRepoSummary>>>) {
        lastUpdatedAt = parsed.first
        parsed.second.forEach { (cat, list) -> cachedByCategory[cat] = list }
    }
}
