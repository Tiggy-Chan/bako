package com.tiggy.bako.diagnostics

import android.content.Context
import android.os.Build
import com.tiggy.bako.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/**
 * A single diagnostics report or wish-wall submission made by THIS device.
 *
 * Each entry holds the unique server-issued `id` and `receiptToken` stored only on this phone.
 * When syncing progress from `logs.bako.run`, the server verifies `SHA-256(receiptToken)` against
 * that exact `id`, mathematically guaranteeing one user's status can never leak to another phone.
 */
data class TrackedSubmission(
    val kind: String, // "log" | "wish"
    val id: String,
    val receiptToken: String,
    val fingerprint: String = "",
    val category: String = "",
    val title: String = "",
    val submittedAtIso: String = "",
    val severity: String = "pending", // p0 | p1 | p2 | p3 | env | pending
    val status: String = "received",  // received | triaging | fixing | fixed | env_or_usage | wontfix | pending_review | evaluating | planned | shipped | declined
    val reply: String = "",
    val fixedVersion: String = "",
    val updatedAtIso: String = "",
    val hasUnreadUpdate: Boolean = false
)

/**
 * Pure-JVM lightweight Hashcash Proof-of-Work helper (16 leading zero bits = ~65K hashes,
 * ~30–80ms on mobile CPUs, zero user friction, blocks automated spam floods).
 */
object DiagnosticsPow {
    const val DIFFICULTY_BITS = 16
    private const val MAX_ITERATIONS = 2_000_000

    data class Proof(val timestampSec: Long, val nonce: Long, val digestHex: String)

    /** Canonical 16-hex-char digest of UTF-8 subject so Kotlin & Python never disagree on emoji/unicode slicing. */
    fun canonicalSubjectTag(subject: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(subject.trim().toByteArray(StandardCharsets.UTF_8))
        return bytes.take(8).joinToString("") { "%02x".format(it) }
    }

    fun solve(scope: String, subject: String, timestampSec: Long = System.currentTimeMillis() / 1000L): Proof {
        val md = MessageDigest.getInstance("SHA-256")
        val tag = canonicalSubjectTag(subject)
        val prefix = "bako-pow-v2:$scope:$timestampSec:$tag:"
        for (nonce in 0L until MAX_ITERATIONS) {
            md.reset()
            val bytes = md.digest((prefix + nonce).toByteArray(StandardCharsets.UTF_8))
            if (hasLeadingZeroBits(bytes, DIFFICULTY_BITS)) {
                return Proof(timestampSec, nonce, bytes.joinToString("") { "%02x".format(it) })
            }
        }
        return Proof(timestampSec, 0L, "")
    }

    fun verify(scope: String, subject: String, timestampSec: Long, nonce: Long, bits: Int = DIFFICULTY_BITS): Boolean {
        val tag = canonicalSubjectTag(subject)
        val prefix = "bako-pow-v2:$scope:$timestampSec:$tag:$nonce"
        val bytes = MessageDigest.getInstance("SHA-256").digest(prefix.toByteArray(StandardCharsets.UTF_8))
        return hasLeadingZeroBits(bytes, bits)
    }

    internal fun hasLeadingZeroBits(bytes: ByteArray, bits: Int): Boolean {
        var remaining = bits
        for (b in bytes) {
            if (remaining <= 0) return true
            val unsigned = b.toInt() and 0xFF
            if (remaining >= 8) {
                if (unsigned != 0) return false
                remaining -= 8
            } else {
                val mask = (0xFF shl (8 - remaining)) and 0xFF
                return (unsigned and mask) == 0
            }
        }
        return remaining <= 0
    }
}

/**
 * Persists this device's own submitted diagnostics logs & wish-wall items, syncs their developer
 * responses/status directly from `logs.bako.run`, and submits wish-wall ideas with anti-spam checks.
 */
object DiagnosticsSubmissionStore {
    private const val PREFS_NAME = "omni_diagnostics_submissions"
    private const val KEY_ITEMS_JSON = "items_json"
    private const val KEY_WISH_TIMESTAMPS = "wish_timestamps_ms"
    private const val KEY_FIRST_LAUNCH_MS = "first_launch_ms"
    private const val MAX_STORED_ITEMS = 50
    private const val MAX_WISHES_PER_24H = 2
    private const val DAY_MS = 24L * 60L * 60L * 1000L

    private val _items = MutableStateFlow<List<TrackedSubmission>>(emptyList())
    val items: StateFlow<List<TrackedSubmission>> = _items.asStateFlow()
    @Volatile private var loaded = false
    private val storeLock = Any()

    fun ensureLoaded(context: Context): List<TrackedSubmission> {
        if (loaded) return _items.value
        val appCtx = context.applicationContext
        synchronized(storeLock) {
            if (loaded) return _items.value
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            if (!prefs.contains(KEY_FIRST_LAUNCH_MS)) {
                prefs.edit().putLong(KEY_FIRST_LAUNCH_MS, System.currentTimeMillis()).apply()
            }
            val raw = prefs.getString(KEY_ITEMS_JSON, null).orEmpty()
            val parsed = parseItems(raw)
            _items.value = parsed
            loaded = true
            return parsed
        }
    }

    fun current(context: Context): List<TrackedSubmission> = if (loaded) _items.value else ensureLoaded(context)

    fun unreadCount(list: List<TrackedSubmission> = _items.value): Int = list.count { it.hasUnreadUpdate }

    /** Records a new receipt returned by `logs.bako.run` after this device uploads a log or wish. */
    fun recordSubmission(context: Context, submission: TrackedSubmission) {
        if (submission.id.isBlank() || submission.receiptToken.isBlank()) return
        synchronized(storeLock) {
            val existing = ensureLoaded(context).filterNot { it.kind == submission.kind && it.id == submission.id }
            val next = (listOf(submission) + existing).take(MAX_STORED_ITEMS)
            saveItemsLocked(context, next)
        }
    }

    fun markAllRead(context: Context) {
        synchronized(storeLock) {
            val cur = ensureLoaded(context)
            if (cur.none { it.hasUnreadUpdate }) return
            saveItemsLocked(context, cur.map { it.copy(hasUnreadUpdate = false) })
        }
    }

    /**
     * Derives the base origin (e.g. `https://logs.bako.run`) from the configured diagnostics URL.
     */
    fun relayBaseOrigin(endpointUrl: String): String {
        val trimmed = endpointUrl.trim().ifBlank { DiagnosticsConsentStore.DEFAULT_ENDPOINT_URL }
        val idx = trimmed.indexOf("/v1/")
        return if (idx > 8) trimmed.substring(0, idx) else "https://logs.bako.run"
    }

    /**
     * Polls `POST https://logs.bako.run/v1/status` with ONLY this phone's stored `(id, receipt_token)`
     * pairs. Returns the number of items whose status/reply changed since the last sync.
     */
    fun syncStatuses(context: Context): Result<Int> = runCatching {
        val appCtx = context.applicationContext
        val cur = current(appCtx)
        if (cur.isEmpty()) return@runCatching 0
        val endpoint = relayBaseOrigin(DiagnosticsConsentStore.endpointUrl(appCtx)) + "/v1/status"
        require(endpoint.startsWith("https://", ignoreCase = true)) { "状态查询仅允许使用 https://" }

        val reqItems = JSONArray().apply {
            cur.take(MAX_STORED_ITEMS).forEach { item ->
                put(JSONObject().apply {
                    put("kind", item.kind)
                    put("id", item.id)
                    put("receipt_token", item.receiptToken)
                })
            }
        }
        val payload = JSONObject().put("items", reqItems).toString().toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 12_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Bako-Diagnostics/2")
            setRequestProperty("X-Bako-Client-Ver", BuildConfig.VERSION_NAME)
        }
        val respText = try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText().take(65_536) }.orEmpty()
            }.getOrDefault("")
            check(code in 200..299) { "同步进度失败（HTTP $code）" }
            body
        } finally {
            conn.disconnect()
        }

        val respObj = JSONObject(respText)
        val updatesArr = respObj.optJSONArray("results") ?: return@runCatching 0
        val updateMap = LinkedHashMap<String, JSONObject>()
        for (i in 0 until updatesArr.length()) {
            val u = updatesArr.optJSONObject(i) ?: continue
            val key = "${u.optString("kind")}:${u.optString("id")}"
            updateMap[key] = u
        }

        var changedCount = 0
        synchronized(storeLock) {
            val latest = ensureLoaded(appCtx)
            val merged = latest.map { item ->
                val u = updateMap["${item.kind}:${item.id}"] ?: return@map item
                val nextSev = u.optString("severity", item.severity).ifBlank { item.severity }
                val nextStatus = u.optString("status", item.status).ifBlank { item.status }
                val nextReply = u.optString("reply", item.reply)
                val nextFixedVer = u.optString("fixed_version", item.fixedVersion)
                val nextUpdated = u.optString("updated_at", item.updatedAtIso)
                val changed = nextSev != item.severity || nextStatus != item.status || nextReply != item.reply || nextFixedVer != item.fixedVersion
                if (changed) changedCount++
                item.copy(
                    severity = nextSev,
                    status = nextStatus,
                    reply = nextReply,
                    fixedVersion = nextFixedVer,
                    updatedAtIso = nextUpdated,
                    hasUnreadUpdate = item.hasUnreadUpdate || changed
                )
            }
            saveItemsLocked(appCtx, merged)
        }
        changedCount
    }

    /**
     * Submits a redacted feature request to the Bako Wish Wall (`POST /v1/wishes`) with real-device
     * anti-spam checks (minimum length, 24h local quota, Hashcash PoW). Enters moderation queue first.
     */
    fun submitWish(context: Context, category: String, title: String, detail: String): Result<TrackedSubmission> = runCatching {
        val appCtx = context.applicationContext
        val cleanTitle = DiagnosticsRedactor.redact(title.trim()).take(80)
        val cleanDetail = DiagnosticsRedactor.redact(detail.trim()).take(600)
        require(cleanTitle.length >= 4) { "请填写至少 4 个字的许愿标题" }
        require((cleanTitle + cleanDetail).length >= 8) { "请再补充一点具体场景（至少 8 个字），方便我们评估" }

        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        val recentTs = prefs.getString(KEY_WISH_TIMESTAMPS, "")
            .orEmpty()
            .split(',')
            .mapNotNull { it.toLongOrNull() }
            .filter { now - it < DAY_MS }
        check(recentTs.size < MAX_WISHES_PER_24H) { "24 小时内最多提交 $MAX_WISHES_PER_24H 条许愿，请明天再来补充吧" }

        val cleanCategory = category.trim().replace(Regex("[^a-zA-Z0-9_-]"), "").take(24).ifBlank { "feature" }
        val pow = DiagnosticsPow.solve("wish", cleanTitle)
        val endpoint = relayBaseOrigin(DiagnosticsConsentStore.endpointUrl(appCtx)) + "/v1/wishes"
        require(endpoint.startsWith("https://", ignoreCase = true)) { "许愿接口仅允许使用 https://" }

        val payloadObj = JSONObject().apply {
            put("schema_version", 1)
            put("category", cleanCategory)
            put("title", cleanTitle)
            put("detail", cleanDetail)
            put("app_version", BuildConfig.VERSION_NAME)
            put("app_version_code", BuildConfig.VERSION_CODE)
            put("build_type", if (BuildConfig.DEBUG) "debug" else "release")
            put("android_sdk", Build.VERSION.SDK_INT)
            put("device_brand", Build.BRAND.orEmpty().take(32))
            put("device_model", Build.MODEL.orEmpty().take(48))
        }
        val payload = payloadObj.toString().toByteArray(StandardCharsets.UTF_8)
        val conn = (URL(endpoint).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Bako-Diagnostics/2")
            setRequestProperty("X-Bako-Schema", "1")
            setRequestProperty("X-Bako-Client-Ver", BuildConfig.VERSION_NAME)
            setRequestProperty("X-Bako-Pow-Ts", pow.timestampSec.toString())
            setRequestProperty("X-Bako-Pow-Nonce", pow.nonce.toString())
        }
        val respText = try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val body = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText().take(2048) }.orEmpty()
            }.getOrDefault("")
            check(code in 200..299) {
                val errObj = runCatching { JSONObject(body) }.getOrNull()
                val errCode = errObj?.optString("error").orEmpty()
                val errMsg = errObj?.optString("message").orEmpty().ifBlank { errCode }
                when {
                    code == 403 && errCode == "invalid_pow" -> "安全校验未通过，请确认手机系统时间准确后重试"
                    errMsg.isNotBlank() -> "提交失败：$errMsg"
                    else -> "提交失败（HTTP $code）"
                }
            }
            body
        } finally {
            conn.disconnect()
        }

        val respObj = JSONObject(respText)
        val wishId = respObj.optString("id").ifBlank { respObj.optString("wish_id") }
        val receiptToken = respObj.optString("receipt_token")
        check(wishId.isNotBlank() && receiptToken.isNotBlank()) { "服务器未返回有效凭据，请稍后重试" }

        val updatedTs = (recentTs + now).joinToString(",")
        prefs.edit().putString(KEY_WISH_TIMESTAMPS, updatedTs).apply()

        val tracked = TrackedSubmission(
            kind = "wish",
            id = wishId,
            receiptToken = receiptToken,
            category = cleanCategory,
            title = cleanTitle,
            submittedAtIso = respObj.optString("received_at"),
            severity = "wish",
            status = respObj.optString("status", "pending_review"),
            reply = respObj.optString("reply", "")
        )
        recordSubmission(appCtx, tracked)
        tracked
    }

    private fun saveItemsLocked(context: Context, list: List<TrackedSubmission>) {
        val arr = JSONArray().apply {
            list.forEach { item ->
                put(JSONObject().apply {
                    put("kind", item.kind)
                    put("id", item.id)
                    put("receipt_token", item.receiptToken)
                    put("fingerprint", item.fingerprint)
                    put("category", item.category)
                    put("title", item.title)
                    put("submitted_at", item.submittedAtIso)
                    put("severity", item.severity)
                    put("status", item.status)
                    put("reply", item.reply)
                    put("fixed_version", item.fixedVersion)
                    put("updated_at", item.updatedAtIso)
                    put("has_unread_update", item.hasUnreadUpdate)
                })
            }
        }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_ITEMS_JSON, arr.toString()).apply()
        _items.value = list
        loaded = true
    }

    internal fun parseItems(raw: String): List<TrackedSubmission> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id")
                    val token = o.optString("receipt_token")
                    if (id.isBlank() || token.isBlank()) continue
                    add(
                        TrackedSubmission(
                            kind = o.optString("kind", "log"),
                            id = id,
                            receiptToken = token,
                            fingerprint = o.optString("fingerprint"),
                            category = o.optString("category"),
                            title = o.optString("title"),
                            submittedAtIso = o.optString("submitted_at"),
                            severity = o.optString("severity", "pending"),
                            status = o.optString("status", "received"),
                            reply = o.optString("reply"),
                            fixedVersion = o.optString("fixed_version"),
                            updatedAtIso = o.optString("updated_at"),
                            hasUnreadUpdate = o.optBoolean("has_unread_update", false)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }
}
