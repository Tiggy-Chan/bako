package com.tiggy.bako.diagnostics

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import com.tiggy.bako.api.LocalApiPreferences
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.data.ModelStorageConfig
import com.tiggy.bako.engine.*
import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.oem.XiaomiFocusHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.*
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.net.ssl.HttpsURLConnection

/**
 * Pure-Kotlin secret & PII redactor for exported diagnostics logs and summaries.
 * Zero Android dependencies — 100% JVM unit-testable.
 */
object DiagnosticsRedactor {
    private val PEM_PRIVATE_KEY_REGEX = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----")
    private val BEARER_HEADER_REGEX = Regex("(?i)(Authorization\\s*[:=]\\s*(?:Bearer|Basic)\\s+)([^\\s\"'`,;]+)")
    private val X_API_KEY_HEADER_REGEX = Regex("(?i)(x-api-key\\s*[:=]\\s*)([^\\s\"'`,;]+)")
    private val JSON_SECRET_REGEX = Regex("(?i)(\"(?:apiKey|api_key|token|access_token|refresh_token|receipt_token|password|passwd|secret|client_secret|private_key)\"\\s*:\\s*\")([^\"]*)(\")")
    private val QUERY_SECRET_REGEX = Regex("(?i)([?&](?:api_key|apikey|token|access_token|key|secret)=)([^&\\s\"'<>`]+)")
    // Provider and local API token shapes (order matters: sk-ant- before generic sk-).
    private val ANTHROPIC_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])sk-ant-[A-Za-z0-9_-]{12,}")
    private val OPENAI_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{12,}")
    private val HF_TOKEN_REGEX = Regex("(?<![A-Za-z0-9_])hf_[A-Za-z0-9]{12,}")
    private val GITHUB_TOKEN_REGEX = Regex("(?<![A-Za-z0-9_])(?:ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,})")
    private val GOOGLE_API_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{20,}")
    private val GROQ_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])gsk_[A-Za-z0-9_-]{16,}")
    private val LOCAL_API_TOKEN_REGEX = Regex("(?<![A-Za-z0-9_-])(?:omni|bako)-[a-fA-F0-9]{16,}")
    private val EMAIL_REGEX = Regex("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b")
    private val MAC_HOME_REGEX = Regex("/Users/[^/\\s\"'<>`]+/")
    private val LINUX_HOME_REGEX = Regex("/home/[^/\\s\"'<>`]+/")
    private val WIN_HOME_REGEX = Regex("(?i)([A-Z]:\\\\Users\\\\)([^\\\\\\s\"'<>`]+)(\\\\)")
    private val ANDROID_WORKSPACE_FILE_REGEX = Regex("/(?:sdcard|storage/emulated/\\d+)/Download/Bako/workspaces/[^/\\s\"'<>`]+/")
    private val ANDROID_DOWNLOAD_DOC_REGEX = Regex("/(?:sdcard|storage/emulated/\\d+)/Download/(?!Bako/(?:models|outputs)/)[^\\s\"'<>`]+")
    private val IPV4_REGEX = Regex("(?<![\\d.])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![\\d.])")
    private val SOCKET_HOST_REGEX = Regex("(?i)(Unable to resolve host \"|failed to connect to |UnknownHostException:\\s*|Hostname\\s+)([A-Za-z0-9](?:[A-Za-z0-9-]*\\.)+[A-Za-z]{2,})([\"/\\s:]|$)")
    private val PUBLIC_HOST_ALLOWLIST = setOf(
        "bako.run", "logs.bako.run", "huggingface.co", "hf-mirror.com", "github.com", "api.github.com",
        "api.openai.com", "api.anthropic.com", "generativelanguage.googleapis.com", "openrouter.ai",
        "api.deepseek.com", "api.groq.com", "dashscope.aliyuncs.com", "ark.cn-beijing.volces.com"
    )
    private fun isPublicAllowedHost(host: String): Boolean {
        val lower = host.lowercase(Locale.US)
        return PUBLIC_HOST_ALLOWLIST.any { allowed -> lower == allowed || lower.endsWith(".$allowed") }
    }
    /**
     * Redacts API keys, auth headers, JSON secret fields, PEM private key blocks, email addresses,
     * local user home paths, and (optionally) private LAN IPv4 addresses while preserving `127.0.0.1`.
     */
    fun redact(input: String, maskLanIps: Boolean = true): String {
        if (input.isEmpty()) return input
        var out = input; out = PEM_PRIVATE_KEY_REGEX.replace(out, "[REDACTED_PRIVATE_KEY]"); out = BEARER_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]" }
        out = X_API_KEY_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED_API_KEY]" }
        out = JSON_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        out = QUERY_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]" }
        out = ANTHROPIC_KEY_REGEX.replace(out, "[REDACTED_ANTHROPIC_KEY]")
        out = OPENAI_KEY_REGEX.replace(out, "[REDACTED_API_KEY]"); out = HF_TOKEN_REGEX.replace(out, "[REDACTED_HF_TOKEN]")
        out = GITHUB_TOKEN_REGEX.replace(out, "[REDACTED_GH_TOKEN]"); out = GOOGLE_API_KEY_REGEX.replace(out, "[REDACTED_GOOGLE_KEY]")
        out = GROQ_KEY_REGEX.replace(out, "[REDACTED_API_KEY]"); out = LOCAL_API_TOKEN_REGEX.replace(out, "[REDACTED_LOCAL_TOKEN]")
        out = EMAIL_REGEX.replace(out, "[REDACTED_EMAIL]"); out = MAC_HOME_REGEX.replace(out, "/Users/[REDACTED]/"); out = LINUX_HOME_REGEX.replace(out, "/home/[REDACTED]/")
        out = WIN_HOME_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }
        out = ANDROID_WORKSPACE_FILE_REGEX.replace(out, "/sdcard/Download/Bako/workspaces/[REDACTED]/")
        out = ANDROID_DOWNLOAD_DOC_REGEX.replace(out, "/sdcard/Download/[REDACTED_FILE]")
        out = SOCKET_HOST_REGEX.replace(out) { m ->
            val host = m.groupValues[2]
            if (isPublicAllowedHost(host)) m.value else "${m.groupValues[1]}[REDACTED_HOST]${m.groupValues[3]}"
        }
        if (maskLanIps) {
            out = IPV4_REGEX.replace(out) { m ->
                val a = m.groupValues[1].toIntOrNull() ?: return@replace m.value; val b = m.groupValues[2].toIntOrNull() ?: return@replace m.value
                val c = m.groupValues[3].toIntOrNull() ?: return@replace m.value; val d = m.groupValues[4].toIntOrNull() ?: return@replace m.value
                if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) { return@replace m.value }
                // Always preserve loopback (127.0.0.1) and unspecified bind address (0.0.0.0).
                if (a == 127 || (a == 0 && b == 0 && c == 0 && d == 0)) { return@replace m.value }
                // Include RFC 1918, link-local, CGNAT (100.64/10), and RFC 2544 / proxy Fake-IP (198.18/15).
                val isPrivateLan = a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31) ||
                    (a == 169 && b == 254) || (a == 100 && b in 64..127) || (a == 198 && b in 18..19)
                if (isPrivateLan) "[REDACTED_LAN_IP]" else m.value
            }
        }
        return out
    }
    /**
     * Safely truncates [text] to at most [maxBytes] UTF-8 bytes, keeping the most recent tail
     * and never splitting a multi-byte UTF-8 sequence.
     */
    fun truncateUtf8Tail(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        val prefix = "... [truncated to last $maxBytes bytes]\n"; val prefixBytes = prefix.toByteArray(StandardCharsets.UTF_8)
        if (prefixBytes.size >= maxBytes) { return String(bytes, bytes.size - maxBytes, maxBytes, StandardCharsets.UTF_8) }
        val tailBudget = maxBytes - prefixBytes.size; var start = bytes.size - tailBudget
        // Advance past UTF-8 continuation bytes (10xxxxxx) so decoding starts on a valid boundary.
        while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) { start++ }
        val tail = String(bytes, start, bytes.size - start, StandardCharsets.UTF_8); return prefix + tail
    }
    /**
     * Safely truncates [text] to at most [maxBytes] UTF-8 bytes, keeping the leading head
     * (e.g., `"main"` thread frames in ANR traces) and never splitting a multi-byte UTF-8 sequence.
     */
    fun truncateUtf8Head(text: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        val bytes = text.toByteArray(StandardCharsets.UTF_8)
        if (bytes.size <= maxBytes) return text
        val suffix = "\n... [truncated to first $maxBytes bytes]"; val suffixBytes = suffix.toByteArray(StandardCharsets.UTF_8)
        if (suffixBytes.size >= maxBytes) {
            var end = maxBytes
            while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) { end-- }
            return String(bytes, 0, end, StandardCharsets.UTF_8)
        }
        var end = maxBytes - suffixBytes.size
        // Back up off UTF-8 continuation bytes (10xxxxxx) so decoding stops on a valid character boundary.
        while (end > 0 && (bytes[end].toInt() and 0xC0) == 0x80) { end-- }
        return String(bytes, 0, end, StandardCharsets.UTF_8) + suffix
    }
}

data class DiagnosticsModelEntry(val id: String, val modality: String, val engine: String, val supportsVision: Boolean = false, val contextLength: Int? = null)

data class DiagnosticsApiLogEntry(val timestampMs: Long, val statusCode: Int, val method: String, val path: String, val durationMs: Long)

data class DiagnosticsExitReasonEntry(val timestampIso: String, val reasonName: String, val status: Int, val pssMb: Long, val rssMb: Long, val description: String, val timestampMs: Long = 0L, val traceExcerpt: String = "")

data class DiagnosticsFeedbackPreview(
    val title: String,
    val category: String,
    val redactedError: String,
    val markdownSummary: String,
    val zipFile: File? = null,
    val fingerprint: String = "",
    val structuredPayloadJson: String = ""
)

/**
 * Privacy-safe snapshot of runtime telemetry exported into a diagnostic ZIP archive.
 * Strictly excludes serial numbers, chat transcripts, prompts, workspace contents, and secrets.
 */
data class DiagnosticsBundleData(val generatedAtIso: String, val appVersionName: String, val appVersionCode: Long, val androidSdkInt: Int, val androidRelease: String,
    val deviceBrand: String, val deviceModel: String, val socModel: String, val primaryAbi: String, val totalRamMb: Long, val availRamMb: Long, val storageRootType: String,
    val ignoringBatteryOptimizations: Boolean, val isHyperOs: Boolean, val oemFamily: String, val readyModels: List<DiagnosticsModelEntry>,
    val ggufCapabilities: GgufBackendCapabilities, val activeComputeBackend: String, val localApiRunning: Boolean, val localApiPort: Int, val localApiAuthRequired: Boolean,
    val apiRequestLogs: List<DiagnosticsApiLogEntry>, val rawLogcat: String, val recentExitReasons: List<DiagnosticsExitReasonEntry> = emptyList(),
    val buildType: String = "release", val breadcrumbs: String = "", val lastJavaCrash: String = "")

/**
 * Collects redacted device/runtime diagnostics and packages them into a shareable `.zip` archive
 * under `<cacheDir>/diagnostics/bako-diagnostics-<timestamp>.zip`.
 */
object DiagnosticsExporter {
    const val ENTRY_SUMMARY = "summary.json"
    const val ENTRY_ENGINES = "engines.json"
    const val ENTRY_API_REQUESTS = "api_requests.log"
    const val ENTRY_APP_LOGCAT = "app_logcat.txt"
    const val MAX_LOGCAT_BYTES = 128 * 1024
    const val MAX_FEEDBACK_URL_BODY_CHARS = 2800
    const val MAX_UPLOAD_BYTES = 128 * 1024
    const val GITHUB_NEW_ISSUE_URL = "https://github.com/Tiggy-Chan/bako/issues/new"
    private const val LOGCAT_MAX_LINES = 600
    private const val MAX_LOG_TAIL_BYTES = 4096
    private const val MAX_TRACE_EXCERPT_BYTES = 3200
    private const val MIN_SIGNALED_KILL_RSS_KB = 1_536_000L // 1.5 GiB: ignore low-RSS swipe/background kills
    private const val DIAGNOSTICS_CACHE_DIR = "diagnostics"
    private const val MAX_RETAINED_ZIPS = 5
    private const val MANUAL_UPLOAD_DEDUP_PREFS = "omni_diagnostics_upload_dedup"
    private const val KEY_UPLOADED_SIGS = "uploaded_sigs"
    private const val MAX_UPLOADED_SIGS = 100
    private const val AUTO_REPORT_DEDUP_WINDOW_MS = 5L * 60L * 1000L
    private val recentAutoReportedFingerprints = ConcurrentHashMap<String, Long>()

    private val manualDedupLock = Any()

    /** Stable content signature for deduplicating identical manual diagnostic uploads. */
    internal fun computeUploadDedupKey(preview: DiagnosticsFeedbackPreview, userNote: String = ""): String {
        val normNote = userNote.trim().replace(Regex("\\s+"), " ")
        val exitHead = runCatching {
            val arr = JSONObject(preview.structuredPayloadJson).optJSONArray("exit_reasons")
            if (arr != null && arr.length() > 0) {
                val first = arr.optJSONObject(0)
                "${first?.optString("reason")}:${first?.optString("timestamp")}:${first?.optInt("status")}"
            } else ""
        }.getOrDefault("")
        val raw = "${preview.fingerprint}|${preview.redactedError.trim()}|$exitHead|$normNote"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun readUploadedSignaturesLocked(context: Context): MutableList<String> {
        val prefs = context.applicationContext.getSharedPreferences(MANUAL_UPLOAD_DEDUP_PREFS, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY_UPLOADED_SIGS, null).orEmpty()
        if (json.isBlank()) return mutableListOf()
        return runCatching {
            val arr = JSONArray(json)
            MutableList(arr.length()) { idx -> arr.optString(idx) }.filter { it.isNotBlank() }.toMutableList()
        }.getOrDefault(mutableListOf())
    }

    fun hasUploadedIdentical(context: Context, preview: DiagnosticsFeedbackPreview, userNote: String = ""): Boolean {
        val key = computeUploadDedupKey(preview, userNote)
        synchronized(manualDedupLock) {
            return key in readUploadedSignaturesLocked(context)
        }
    }

    internal fun recordUploadedSignature(context: Context, preview: DiagnosticsFeedbackPreview, userNote: String = "") {
        val key = computeUploadDedupKey(preview, userNote)
        synchronized(manualDedupLock) {
            val list = readUploadedSignaturesLocked(context)
            list.remove(key)
            list.add(key)
            val trimmed = if (list.size > MAX_UPLOADED_SIGS) list.takeLast(MAX_UPLOADED_SIGS) else list
            val arr = JSONArray().apply { trimmed.forEach { put(it) } }
            context.applicationContext.getSharedPreferences(MANUAL_UPLOAD_DEDUP_PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_UPLOADED_SIGS, arr.toString()).apply()
        }
    }
    private val HIGH_SIGNAL_LOG_TAGS = listOf(
        "BakoDiag", "OmniLlama", "OmniLlm", "OmniDecision", "OmniOcr", "OmniAudio", "OmniSd", "OmniMnn",
        "AndroidRuntime", "DEBUG", "libc", "FATAL", "vulkan", "OpenCL", "Adreno", "Mali", "adsprpc",
        "dsp-client", "fastrpc", "llama", "ggml", "MNN", "sd_cli", "audio_cpp", "ort", "OOM"
    )
    private val NOISY_UI_LOG_TAGS = listOf(
        "ImeTracker", "InsetsController", "HandWritingStubImpl", "HWUI", "Quality", "Choreographer",
        "WindowOnBackDispatcher", "BufferQueueConsumer", "BufferQueueProducer", "BLASTBufferQueue",
        "SurfaceComposerClient", "VRI[MainActivity]", "DecorView", "OplusZoomWindow", "FixedFlowFrameManager",
        "uniperf client", "RtgSchedManager", "RtgSchedIpcFile", "InputMethodManager", "MIUIInput", "MirrorManager"
    )
    /** Keeps high-signal Bako/engine/crash logcat lines ahead of noisy Android UI framework spam. */
    internal fun filterHighSignalLogcat(rawLogcat: String): String {
        if (rawLogcat.isBlank()) return ""
        val lines = rawLogcat.lineSequence().map { it.trimEnd() }.filter { it.isNotBlank() }.toList()
        val highSignal = lines.filter { line ->
            HIGH_SIGNAL_LOG_TAGS.any { tag -> line.contains(tag, ignoreCase = true) } ||
                line.contains(" E ") || line.contains(" F ") ||
                (NOISY_UI_LOG_TAGS.none { noisy -> line.contains(noisy) } && line.contains("com.tiggy.bako"))
        }
        return if (highSignal.size >= 6) highSignal.takeLast(80).joinToString("\n") else lines.takeLast(60).joinToString("\n")
    }
    /**
     * Collects sanitized runtime telemetry on Android and writes a redacted diagnostics `.zip`
     * file into `<cacheDir>/diagnostics/`, ready to share via [FileProvider].
     */
    fun export(context: Context): File {
        val appCtx = context.applicationContext; val data = collectBundleData(appCtx); val outDir = File(appCtx.cacheDir, DIAGNOSTICS_CACHE_DIR).apply { mkdirs() }
        val stamp = utcFilenameTimestamp(); val zipFile = File(outDir, "bako-diagnostics-$stamp.zip"); writeBundleZip(data, zipFile); pruneOldArchives(outDir, keep = zipFile); return zipFile
    }
    /**
     * Builds a transparent, user-reviewable redacted feedback preview together with a local `.zip`
     * diagnostics bundle. Never transmits any network traffic automatically.
     */
    fun buildFeedbackPreview(context: Context, errorSummary: String = "", category: String = "runtime"): DiagnosticsFeedbackPreview {
        val appCtx = context.applicationContext
        val data = collectBundleData(appCtx)
        val outDir = File(appCtx.cacheDir, DIAGNOSTICS_CACHE_DIR).apply { mkdirs() }
        val zipFile = File(outDir, "bako-diagnostics-${utcFilenameTimestamp()}.zip")
        writeBundleZip(data, zipFile)
        pruneOldArchives(outDir, keep = zipFile)
        return formatFeedbackPreview(data, errorSummary, category, zipFile)
    }
    /** Pure-JVM formatter so redacted GitHub / relay feedback formatting is 100% unit-testable. */
    fun formatFeedbackPreview(data: DiagnosticsBundleData, errorSummary: String = "", category: String = "runtime", zipFile: File? = null): DiagnosticsFeedbackPreview {
        val cleanCategory = category.trim().ifBlank { "runtime" }.take(32)
        val cleanErr = DiagnosticsRedactor.redact(errorSummary.trim()).take(400)
        val titleSuffix = cleanErr.lineSequence().firstOrNull()?.take(72).orEmpty().ifBlank { "Runtime error feedback" }
        val title = "[$cleanCategory] $titleSuffix"
        val primaryExit = if (cleanCategory.equals("crash_exit", ignoreCase = true)) data.recentExitReasons.firstOrNull()?.reasonName.orEmpty() else ""
        val fingerprint = computeFingerprint(data.appVersionName, cleanCategory, cleanErr, primaryExit)
        val filteredLogcat = filterHighSignalLogcat(data.rawLogcat)
        val logTail = DiagnosticsRedactor.truncateUtf8Tail(
            DiagnosticsRedactor.redact(filteredLogcat),
            maxBytes = MAX_LOG_TAIL_BYTES
        ).trim()
        val cleanBreadcrumbs = DiagnosticsRedactor.truncateUtf8Tail(DiagnosticsRedactor.redact(data.breadcrumbs), maxBytes = 2400).trim()
        val cleanJavaCrash = DiagnosticsRedactor.truncateUtf8Tail(DiagnosticsRedactor.redact(data.lastJavaCrash), maxBytes = 2400).trim()
        val md = buildString {
            append("### Environment (Auto-Redacted)\n")
            append("- **App**: Bako v${data.appVersionName} (${data.appVersionCode}, `${data.buildType}`)\n")
            append("- **Device**: ${data.deviceBrand} ${data.deviceModel} · SoC `${data.socModel}` · ABI `${data.primaryAbi}`\n")
            append("- **OS**: Android ${data.androidRelease} (API ${data.androidSdkInt}) · OEM `${data.oemFamily}`\n")
            append("- **RAM**: ${data.totalRamMb} MB total / ${data.availRamMb} MB avail\n")
            append("- **Backend**: `${data.activeComputeBackend}` · Vulkan=${data.ggufCapabilities.hasVulkan} · OpenCL=${data.ggufCapabilities.hasOpenCl} · Hexagon=${data.ggufCapabilities.hasHexagonRuntime}\n")
            append("- **Ready Models**: ${data.readyModels.size} (${data.readyModels.take(8).joinToString(", ") { DiagnosticsRedactor.redact(it.id) }})\n")
            if (data.recentExitReasons.isNotEmpty()) {
                append("\n### Recent Process Exits (ApplicationExitInfo)\n")
                data.recentExitReasons.take(3).forEach { ex ->
                    append("- `${ex.timestampIso}` **${ex.reasonName}** (status=${ex.status}, PSS=${ex.pssMb}MB, RSS=${ex.rssMb}MB)")
                    if (ex.description.isNotBlank()) append(": ${ex.description.take(160)}")
                    append('\n')
                    if (ex.traceExcerpt.isNotBlank()) {
                        append("```\n").append(ex.traceExcerpt.take(1200)).append("\n```\n")
                    }
                }
            }
            if (cleanErr.isNotBlank()) {
                append("\n### Error Summary\n```\n").append(cleanErr).append("\n```\n")
            }
            if (cleanBreadcrumbs.isNotBlank()) {
                append("\n### Runtime Breadcrumbs (No Chat Content)\n```\n").append(cleanBreadcrumbs).append("\n```\n")
            }
            if (cleanJavaCrash.isNotBlank()) {
                append("\n### Last Java Crash Trace\n```\n").append(cleanJavaCrash).append("\n```\n")
            }
            if (logTail.isNotBlank()) {
                append("\n### Redacted Log Tail\n```\n").append(logTail).append("\n```\n")
            }
            append("\n> Generated by Bako Privacy-Safe Diagnostics (chat transcripts, prompts, API keys, and device serials are excluded).")
        }.trim()
        val structured = JSONObject().apply {
            put("schema_version", 1)
            put("fingerprint", fingerprint)
            put("generated_at", data.generatedAtIso)
            put("app_version", data.appVersionName)
            put("app_version_code", data.appVersionCode)
            put("build_type", data.buildType)
            put("android_sdk", data.androidSdkInt)
            put("android_release", data.androidRelease)
            put("device_brand", data.deviceBrand)
            put("device_model", data.deviceModel)
            put("soc_model", data.socModel)
            put("primary_abi", data.primaryAbi)
            put("total_ram_mb", data.totalRamMb)
            put("avail_ram_mb", data.availRamMb)
            put("oem_family", data.oemFamily)
            put("active_backend", data.activeComputeBackend)
            put("vulkan_available", data.ggufCapabilities.hasVulkan)
            put("opencl_available", data.ggufCapabilities.hasOpenCl)
            put("hexagon_available", data.ggufCapabilities.hasHexagonRuntime)
            put("ready_model_ids", JSONArray(data.readyModels.take(16).map { DiagnosticsRedactor.redact(it.id) }))
            put("category", cleanCategory)
            put("title", title)
            put("error", cleanErr)
            put("summary_markdown", md)
            put("log_tail", logTail)
            if (cleanBreadcrumbs.isNotBlank()) put("breadcrumbs", cleanBreadcrumbs)
            if (cleanJavaCrash.isNotBlank()) put("last_java_crash", cleanJavaCrash)
            if (data.recentExitReasons.isNotEmpty()) {
                put("exit_reasons", JSONArray().apply {
                    data.recentExitReasons.take(3).forEach { ex ->
                        put(JSONObject().apply {
                            put("timestamp", ex.timestampIso); put("reason", ex.reasonName); put("status", ex.status)
                            put("pss_mb", ex.pssMb); put("rss_mb", ex.rssMb)
                            if (ex.description.isNotBlank()) put("description", ex.description)
                            if (ex.traceExcerpt.isNotBlank()) put("trace_excerpt", ex.traceExcerpt)
                        })
                    }
                })
            }
        }.toString()
        return DiagnosticsFeedbackPreview(title = title, category = cleanCategory, redactedError = cleanErr, markdownSummary = md, zipFile = zipFile,
            fingerprint = fingerprint, structuredPayloadJson = structured)
    }
    /** Stable 16-hex-char fingerprint for server-side crash/error deduplication. */
    fun computeFingerprint(appVersion: String, category: String, errorSummary: String, primaryExitReason: String = ""): String {
        val normalizedHead = errorSummary.lineSequence().firstOrNull().orEmpty()
            .replace(Regex("0x[0-9a-fA-F]+"), "0xADDR")
            .replace(Regex("request_id\\s*[:=]\\s*[0-9a-fA-F-]+", RegexOption.IGNORE_CASE), "request_id:ID")
            .replace(Regex("api key:\\s*\\*{2,}[A-Za-z0-9_-]+", RegexOption.IGNORE_CASE), "api key:****MASKED")
            .replace(Regex("（当前可用内存\\s*\\d+(?:\\.\\d+)?\\s*/\\s*\\d+(?:\\.\\d+)?\\s*GB）"), "（当前可用内存 MEM）")
            .replace(Regex("exit_self_\\d+_\\d+", RegexOption.IGNORE_CASE), "exit_self_PID_UID")
            .replace(Regex("\\bWaited\\s+\\d+ms\\b", RegexOption.IGNORE_CASE), "Waited Nms")
            .replace(Regex("(?:Window:)?[0-9a-fA-F]{6,8}(?=\\s+(?:type=\\d+\\s+)?com\\.tiggy\\.bako)"), "WIN")
            .replace(Regex("\\b\\d+ms\\b", RegexOption.IGNORE_CASE), "Nms")
            .replace(Regex("\\b\\d{3,}\\b"), "N")
            .trim()
            .take(120)
        val raw = "$appVersion|$category|$primaryExitReason|$normalizedHead"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(StandardCharsets.UTF_8))
        return digest.take(8).joinToString("") { "%02x".format(it) }
    }
    /** Filters out user-configuration, upstream rate-limit, and document validation messages from auto-reporting. */
    internal fun shouldSkipAutoRuntimeReport(category: String, errorSummary: String): Boolean {
        val cleanCategory = category.trim().lowercase(Locale.ROOT)
        val trimmed = errorSummary.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower.contains("http 401") || lower.contains("authentication fails") || lower.contains("http 429")) return true
        if (cleanCategory == "kb" && (
                trimmed.contains("图片文件不支持作为文档解析") ||
                    trimmed.contains("文档大小超过") ||
                    lower.contains("file exceeds")
                )
        ) return true
        // Skip transient single-flight contention warnings from auto-reporting (not crashes).
        if (trimmed.contains("本机另一项推理任务正在运行")) return true
        return false
    }
    /** Builds a length-bounded pre-filled GitHub Issue URL (avoids HTTP 414 URI Too Long). */
    fun buildGitHubIssueUrl(preview: DiagnosticsFeedbackPreview, userNote: String = ""): String {
        val cleanNote = DiagnosticsRedactor.redact(userNote.trim()).take(500)
        val combinedBody = buildString {
            if (cleanNote.isNotBlank()) {
                append("### Reproduction / Note\n").append(cleanNote).append("\n\n")
            }
            append(preview.markdownSummary)
        }.take(MAX_FEEDBACK_URL_BODY_CHARS)
        val encodedTitle = URLEncoder.encode(preview.title.take(120), "UTF-8")
        val encodedBody = URLEncoder.encode(combinedBody, "UTF-8")
        return "$GITHUB_NEW_ISSUE_URL?title=$encodedTitle&body=$encodedBody"
    }
    fun buildGitHubIssueIntent(preview: DiagnosticsFeedbackPreview, userNote: String = ""): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse(buildGitHubIssueUrl(preview, userNote))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    /**
     * HTTPS-only structured submission to Bako's diagnostics relay endpoint (`https://logs.bako.run/v1/diagnostics`).
     * Enforces HTTPS + <= 256 KB payload cap and never transmits without user consent or explicit manual upload.
     */
    fun submitToRelayEndpoint(endpointUrl: String, preview: DiagnosticsFeedbackPreview, userNote: String = "", trigger: String = "manual", context: Context? = null): Result<String> = runCatching {
        val trimmed = endpointUrl.trim()
        require(trimmed.startsWith("https://", ignoreCase = true)) { "脱敏日志上报接口仅允许使用 https://" }
        val payloadObj = if (preview.structuredPayloadJson.isNotBlank()) {
            runCatching { JSONObject(preview.structuredPayloadJson) }.getOrElse { JSONObject() }
        } else {
            JSONObject().apply {
                put("schema_version", 1)
                put("fingerprint", preview.fingerprint)
                put("title", preview.title)
                put("category", preview.category)
                put("error", preview.redactedError)
                put("summary_markdown", preview.markdownSummary)
            }
        }
        payloadObj.put("trigger", trigger)
        val cleanNote = DiagnosticsRedactor.redact(userNote.trim()).take(800)
        if (cleanNote.isNotBlank()) payloadObj.put("note", cleanNote)
        val payload = payloadObj.toString().toByteArray(StandardCharsets.UTF_8)
        require(payload.size <= MAX_UPLOAD_BYTES) { "诊断载荷超过 128 KB 上限" }
        if (context != null && trigger == "manual") {
            if (hasUploadedIdentical(context, preview, userNote)) {
                return@runCatching "already_uploaded:${preview.fingerprint}"
            }
        }
        val pow = DiagnosticsPow.solve("diag", preview.fingerprint.ifBlank { "unknown" })
        val conn = (URL(trimmed).openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 12_000
            readTimeout = 15_000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("User-Agent", "Bako-Diagnostics/2")
            setRequestProperty("X-Bako-Schema", "1")
            setRequestProperty("X-Bako-Client-Ver", payloadObj.optString("app_version", "unknown"))
            setRequestProperty("X-Bako-Pow-Ts", pow.timestampSec.toString())
            setRequestProperty("X-Bako-Pow-Nonce", pow.nonce.toString())
        }
        try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val resp = runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText().take(1024) }.orEmpty()
            }.getOrDefault("")
            check(code in 200..299) { "上报失败（HTTP $code）${if (resp.isNotBlank()) "：$resp" else ""}" }
            if (context != null) {
                recordUploadedSignature(context, preview, userNote)
            }
            if (context != null && resp.isNotBlank()) {
                runCatching {
                    val obj = JSONObject(resp)
                    val reportId = obj.optString("id")
                    val receiptToken = obj.optString("receipt_token")
                    if (reportId.isNotBlank() && receiptToken.isNotBlank()) {
                        DiagnosticsSubmissionStore.recordSubmission(
                            context,
                            TrackedSubmission(
                                kind = "log",
                                id = reportId,
                                receiptToken = receiptToken,
                                fingerprint = obj.optString("fingerprint", preview.fingerprint),
                                category = preview.category,
                                title = preview.title,
                                submittedAtIso = obj.optString("received_at"),
                                severity = obj.optString("severity", "pending"),
                                status = obj.optString("status", "received"),
                                reply = obj.optString("reply"),
                                fixedVersion = obj.optString("fixed_version")
                            )
                        )
                    }
                }
            }
            resp.ifBlank { "HTTP $code" }
        } finally {
            conn.disconnect()
        }
    }
    /**
     * Cold-start crash/LMK reporter: strictly no-op unless the user explicitly granted consent
     * and the build is a release build (debug dev builds never pollute production telemetry).
     * Reports at most once per unique `ApplicationExitInfo` timestamp.
     */
    fun reportPendingCrashIfConsented(context: Context): Boolean {
        if (com.tiggy.bako.BuildConfig.DEBUG) return false
        val appCtx = context.applicationContext
        val consent = DiagnosticsConsentStore.ensureLoaded(appCtx)
        if (!consent.autoUploadEnabled) return false
        val exits = collectRecentExitReasons(appCtx)
        val latest = exits.firstOrNull { it.timestampMs > consent.lastReportedExitTimestampMs }
        val pendingJavaCrash = DiagnosticsBreadcrumbs.peekLastJavaCrash(appCtx)
        if (latest == null && pendingJavaCrash.isBlank()) return false
        val data = collectBundleData(appCtx)
        val summary = if (latest != null) {
            "Previous process exit: ${latest.reasonName} (status=${latest.status}) ${latest.description}".trim()
        } else {
            val firstLine = pendingJavaCrash.lineSequence().firstOrNull { it.contains("Exception") || it.contains("Error") }?.take(140).orEmpty()
            "Uncaught Java crash: ${firstLine.ifBlank { "unexpected exception" }}"
        }
        val preview = formatFeedbackPreview(data, errorSummary = summary, category = "crash_exit")
        val res = submitToRelayEndpoint(consent.endpointUrl, preview, trigger = "auto_exit", context = appCtx)
        if (res.isSuccess) {
            if (latest != null) DiagnosticsConsentStore.markExitReported(appCtx, latest.timestampMs)
            DiagnosticsBreadcrumbs.clearLastJavaCrash(appCtx)
            return true
        }
        return false
    }
    /**
     * Runtime error auto-reporter: strictly no-op unless the user explicitly granted consent
     * and the build is a release build. Deduplicates identical fingerprints within a 5-minute window.
     */
    fun reportRuntimeErrorIfConsented(context: Context, errorSummary: String, category: String): Boolean {
        DiagnosticsBreadcrumbs.record(context, category, "error: ${errorSummary.take(160)}")
        if (com.tiggy.bako.BuildConfig.DEBUG) return false
        val appCtx = context.applicationContext
        val consent = DiagnosticsConsentStore.current(appCtx)
        if (!consent.autoUploadEnabled || shouldSkipAutoRuntimeReport(category, errorSummary)) return false
        val data = collectBundleData(appCtx)
        val preview = formatFeedbackPreview(data, errorSummary = errorSummary, category = category)
        val now = System.currentTimeMillis()
        val prev = recentAutoReportedFingerprints[preview.fingerprint]
        if (prev != null && now - prev < AUTO_REPORT_DEDUP_WINDOW_MS) return false
        recentAutoReportedFingerprints[preview.fingerprint] = now
        return submitToRelayEndpoint(consent.endpointUrl, preview, trigger = "auto_runtime", context = appCtx).isSuccess
    }
    /** Builds a `FileProvider` share [Intent] for the exported diagnostics ZIP archive. */
    fun buildShareIntent(context: Context, zipFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
        return Intent(Intent.ACTION_SEND).apply { type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri); putExtra(Intent.EXTRA_SUBJECT, zipFile.name); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
    /**
     * Pure-JVM ZIP packager writing all four redacted diagnostic entries into [outputFile].
     */
    fun writeBundleZip(data: DiagnosticsBundleData, outputFile: File, maxLogcatBytes: Int = MAX_LOGCAT_BYTES, maskLanIps: Boolean = true): File {
        outputFile.parentFile?.mkdirs()
        val summaryJson = buildSummaryJson(data).toString(2); val enginesJson = buildEnginesJson(data).toString(2); val apiLogText = buildApiRequestLogText(data.apiRequestLogs, maskLanIps)
        val redactedLogcat = DiagnosticsRedactor.truncateUtf8Tail(DiagnosticsRedactor.redact(data.rawLogcat, maskLanIps = maskLanIps), maxBytes = maxLogcatBytes)
        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            writeZipTextEntry(zos, ENTRY_SUMMARY, summaryJson); writeZipTextEntry(zos, ENTRY_ENGINES, enginesJson); writeZipTextEntry(zos, ENTRY_API_REQUESTS, apiLogText)
            writeZipTextEntry(zos, ENTRY_APP_LOGCAT, redactedLogcat)
        }
        return outputFile
    }
    internal fun buildSummaryJson(data: DiagnosticsBundleData): JSONObject {
        val byModality = linkedMapOf<String, Int>()
        for (model in data.readyModels) { val key = model.modality.trim().ifBlank { "unknown" }; byModality[key] = (byModality[key] ?: 0) + 1 }
        val modalityCounts = JSONObject().apply { byModality.forEach { (k, v) -> put(k, v) } }
        return JSONObject().apply {
            put("generated_at", data.generatedAtIso); put("app_version", data.appVersionName); put("app_version_code", data.appVersionCode); put("android_sdk", data.androidSdkInt)
            put("android_release", data.androidRelease); put("device_brand", data.deviceBrand); put("device_model", data.deviceModel); put("soc_model", data.socModel)
            put("primary_abi", data.primaryAbi); put("total_ram_mb", data.totalRamMb); put("avail_ram_mb", data.availRamMb); put("storage_root_type", data.storageRootType)
            put("ignoring_battery_optimizations", data.ignoringBatteryOptimizations); put("is_hyperos", data.isHyperOs); put("oem_family", data.oemFamily)
            put("ready_model_total", data.readyModels.size); put("ready_model_count_by_modality", modalityCounts)
            if (data.recentExitReasons.isNotEmpty()) {
                put("recent_exit_reasons", JSONArray().apply {
                    data.recentExitReasons.forEach { ex ->
                        put(JSONObject().apply {
                            put("timestamp", ex.timestampIso); put("reason", ex.reasonName); put("status", ex.status)
                            put("pss_mb", ex.pssMb); put("rss_mb", ex.rssMb)
                            if (ex.description.isNotBlank()) put("description", ex.description)
                        })
                    }
                })
            }
        }
    }
    internal fun buildEnginesJson(data: DiagnosticsBundleData): JSONObject {
        val modelsArray = JSONArray().apply {
            for (m in data.readyModels) {
                put(
                    JSONObject().apply {
                        put("id", DiagnosticsRedactor.redact(m.id)); put("modality", m.modality); put("engine", m.engine); put("supports_vision", m.supportsVision)
                        if (m.contextLength != null) put("context_length", m.contextLength)
                    }
                )
            }
        }
        val caps = data.ggufCapabilities
        val capsJson = JSONObject().apply {
            put("has_kleidiai", caps.hasKleidiAi); put("has_vulkan", caps.hasVulkan); put("vulkan_name", caps.vulkanName); put("has_opencl", caps.hasOpenCl)
            put("opencl_name", caps.openClName); put("has_hexagon_compiled", caps.hasHexagonCompiled); put("has_hexagon_runtime", caps.hasHexagonRuntime)
            put("has_hexagon_fastrpc", caps.hasHexagonFastRpc); put("recommended_threads", caps.recommendedThreads)
        }
        val localApiJson = JSONObject().apply { put("running", data.localApiRunning); put("port", data.localApiPort); put("auth_required", data.localApiAuthRequired) }
        return JSONObject().apply { put("ready_models", modelsArray); put("gguf_capabilities", capsJson); put("active_compute_backend", data.activeComputeBackend); put("local_api", localApiJson) }
    }
    internal fun buildApiRequestLogText(entries: List<DiagnosticsApiLogEntry>, maskLanIps: Boolean = true): String {
        if (entries.isEmpty()) { return "# No recent Local API requests recorded.\n" }
        val sb = StringBuilder()
        for (entry in entries) {
            val ts = formatIsoUtc(entry.timestampMs); val safeMethod = entry.method.trim().uppercase(Locale.US).take(16)
            val safePath = DiagnosticsRedactor.redact(entry.path.trim().take(256), maskLanIps = maskLanIps).replace('\n', ' ').replace('\r', ' ')
            sb.append(ts).append(' ').append(entry.statusCode).append(' ').append(safeMethod).append(' ').append(safePath).append(' ').append(entry.durationMs).append("ms\n")
        }
        return sb.toString()
    }
    private fun collectBundleData(context: Context): DiagnosticsBundleData {
        val (versionName, versionCode) = readPackageVersion(context); val (totalRamMb, availRamMb) = readMemoryMb(context)
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) { Build.SOC_MODEL.orEmpty().ifBlank { Build.HARDWARE.orEmpty() } } else { Build.HARDWARE.orEmpty() }
        val storageRootType = runCatching { ModelStorageConfig.get(context).current().mode.wire }.getOrDefault("private")
        val readyModels = runCatching {
            LocalMultimodalRuntime.get(context).listReadyModels().map { m ->
                DiagnosticsModelEntry(id = m.id, modality = m.modality, engine = m.engine, supportsVision = m.supportsVision, contextLength = m.contextLength)
            }
        }.getOrDefault(emptyList())
        val ggufCaps = if (com.tiggy.bako.engine.ArmCpuCapabilities.current().supportsArmv82DotprodFp16) {
            runCatching { LocalLlamaChatEngine.probeBackends() }.getOrDefault(GgufBackendCapabilities())
        } else GgufBackendCapabilities()
        val llmPrefs = context.getSharedPreferences("llm-settings", Context.MODE_PRIVATE)
        val activeBackend = GgufComputeBackend.fromPref(raw = llmPrefs.getString("ggufBackend", null), legacyGpuFlag = llmPrefs.getBoolean("ggufUseVulkanGpu", false)).prefKey
        val apiStatus = LocalApiServerController.status.value; val apiConfig = runCatching { LocalApiPreferences.load(context) }.getOrNull()
        val apiLogs = apiStatus.recentLogs.map { log -> DiagnosticsApiLogEntry(timestampMs = log.timestampMs, statusCode = log.statusCode, method = log.method, path = log.path, durationMs = log.durationMs) }
        return DiagnosticsBundleData(generatedAtIso = formatIsoUtc(System.currentTimeMillis()), appVersionName = versionName, appVersionCode = versionCode,
            androidSdkInt = Build.VERSION.SDK_INT, androidRelease = Build.VERSION.RELEASE.orEmpty(), deviceBrand = Build.BRAND.orEmpty(), deviceModel = Build.MODEL.orEmpty(),
            socModel = socModel, primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(), totalRamMb = totalRamMb, availRamMb = availRamMb, storageRootType = storageRootType,
            ignoringBatteryOptimizations = OemBackgroundGuide.isIgnoringBatteryOptimizations(context), isHyperOs = XiaomiFocusHelper.isHyperOsDevice(),
            oemFamily = OemBackgroundGuide.detectCurrentOem().name, readyModels = readyModels, ggufCapabilities = ggufCaps, activeComputeBackend = activeBackend,
            localApiRunning = apiStatus.running, localApiPort = if (apiStatus.running) apiStatus.port else (apiConfig?.port ?: apiStatus.port),
            localApiAuthRequired = apiConfig?.requireAuth ?: false, apiRequestLogs = apiLogs, rawLogcat = captureAppLogcat(), recentExitReasons = collectRecentExitReasons(context),
            buildType = if (com.tiggy.bako.BuildConfig.DEBUG) "debug" else "release", breadcrumbs = DiagnosticsBreadcrumbs.readRecent(context), lastJavaCrash = DiagnosticsBreadcrumbs.peekLastJavaCrash(context))
    }
    private val BENIGN_EXIT_SELF_REGEX = Regex("^exit_self_\\d+_\\d+$", RegexOption.IGNORE_CASE)
    internal fun isBenignProcessExit(reason: Int, status: Int, rssKb: Long, description: String): Boolean {
        val desc = description.trim()
        if (desc.contains("installPackageLI", ignoreCase = true) ||
            desc.contains("force-stop", ignoreCase = true) ||
            desc.contains("StartBgAppCleanup", ignoreCase = true) ||
            desc.contains("GameMode", ignoreCase = true)
        ) return true
        // ColorOS / OxygenOS emit benign exit_self_<pid>_<uid> SIGKILL notices on clean teardown/recycle.
        if (reason == ApplicationExitInfo.REASON_SIGNALED && status == 9 && BENIGN_EXIT_SELF_REGEX.matches(desc)) {
            return true
        }
        // Ignore routine low-RSS SIGKILL (user swiped away or OEM background killer).
        if (reason == ApplicationExitInfo.REASON_SIGNALED && status == 9 && rssKb < MIN_SIGNALED_KILL_RSS_KB) {
            return true
        }
        return false
    }
    private fun collectRecentExitReasons(context: Context): List<DiagnosticsExitReasonEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return emptyList()
        return runCatching {
            val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
            val reportableReasons = setOf(
                ApplicationExitInfo.REASON_CRASH,
                ApplicationExitInfo.REASON_CRASH_NATIVE,
                ApplicationExitInfo.REASON_ANR,
                ApplicationExitInfo.REASON_LOW_MEMORY,
                ApplicationExitInfo.REASON_SIGNALED,
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE,
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE
            )
            am.getHistoricalProcessExitReasons(context.packageName, 0, 5)
                .filter { info ->
                    if (info.reason !in reportableReasons) return@filter false
                    !isBenignProcessExit(info.reason, info.status, info.rss, info.description.orEmpty())
                }
                .map { info ->
                    val reasonName = when (info.reason) {
                        ApplicationExitInfo.REASON_CRASH -> "CRASH_JAVA"
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                        ApplicationExitInfo.REASON_ANR -> "ANR"
                        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY_LMK"
                        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE"
                        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INIT_FAILURE"
                        else -> "REASON_${info.reason}"
                    }
                    val traceExcerpt = when (info.reason) {
                        ApplicationExitInfo.REASON_ANR,
                        ApplicationExitInfo.REASON_CRASH_NATIVE -> readExitTraceExcerpt(info, isNativeBinaryTombstone = info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE)
                        else -> ""
                    }
                    DiagnosticsExitReasonEntry(
                        timestampIso = formatIsoUtc(info.timestamp),
                        reasonName = reasonName,
                        status = info.status,
                        pssMb = info.pss / 1024L,
                        rssMb = info.rss / 1024L,
                        description = DiagnosticsRedactor.redact(info.description.orEmpty().trim()).take(200),
                        timestampMs = info.timestamp,
                        traceExcerpt = traceExcerpt
                    )
                }
        }.getOrDefault(emptyList())
    }
    /**
     * Extracts a compact, redacted trace excerpt from [ApplicationExitInfo].
     * Note: On Android 11+, `REASON_ANR` streams are plain UTF-8 text while `REASON_CRASH_NATIVE`
     * streams are binary Protobuf (`Tombstone`). For binary streams we strictly extract printable
     * diagnostic symbols/strings (never raw binary bytes).
     */
    private fun readExitTraceExcerpt(info: ApplicationExitInfo, isNativeBinaryTombstone: Boolean): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return ""
        return runCatching {
            info.traceInputStream?.use { stream ->
                val rawBytes = readBoundedBytes(stream, maxBytes = 64 * 1024)
                if (rawBytes.isEmpty()) return@use ""
                val extracted = if (isNativeBinaryTombstone && looksLikeBinaryBytes(rawBytes)) {
                    extractPrintableTombstoneStrings(rawBytes)
                } else {
                    extractRelevantTraceLines(String(rawBytes, StandardCharsets.UTF_8), prioritizeMainThread = !isNativeBinaryTombstone)
                }
                val redacted = DiagnosticsRedactor.redact(extracted)
                if (isNativeBinaryTombstone) {
                    DiagnosticsRedactor.truncateUtf8Tail(redacted, maxBytes = MAX_TRACE_EXCERPT_BYTES).trim()
                } else {
                    DiagnosticsRedactor.truncateUtf8Head(redacted, maxBytes = MAX_TRACE_EXCERPT_BYTES).trim()
                }
            }.orEmpty()
        }.getOrDefault("")
    }
    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        var remaining = maxBytes
        while (remaining > 0) {
            val n = stream.read(buf, 0, minOf(buf.size, remaining))
            if (n <= 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        return out.toByteArray()
    }
    internal fun looksLikeBinaryBytes(bytes: ByteArray): Boolean {
        val sampleLen = minOf(bytes.size, 512)
        if (sampleLen == 0) return false
        var nonPrintable = 0
        for (i in 0 until sampleLen) {
            val b = bytes[i].toInt() and 0xFF
            if (b == 0) return true
            if (b < 0x09 || (b in 0x0E..0x1F) || b == 0x7F) nonPrintable++
        }
        return nonPrintable * 10 > sampleLen
    }
    internal fun extractPrintableTombstoneStrings(bytes: ByteArray): String {
        val keepKeywords = listOf(
            "SIG", "abort", "fatal", "fault", "libomni_", "libggml", "libMNN", "libyue2", "libsd_",
            "vulkan", "adreno", "mali", "opencl", "fastrpc", "hexagon", "llama", "com.tiggy.bako",
            "libc.so", "libc++", "std::", "ggml_", "mnn"
        )
        val strings = LinkedHashSet<String>()
        val cur = StringBuilder()
        fun flush() {
            if (cur.length in 5..160) {
                val s = cur.toString().trim()
                if (s.length >= 5 && keepKeywords.any { kw -> s.contains(kw, ignoreCase = true) }) {
                    strings.add(s)
                }
            }
            cur.setLength(0)
        }
        for (byte in bytes) {
            val ch = byte.toInt() and 0xFF
            if (ch in 0x20..0x7E) {
                if (cur.length < 180) cur.append(ch.toChar())
            } else {
                flush()
                if (strings.size >= 40) break
            }
        }
        flush()
        return if (strings.isEmpty()) "" else "[Tombstone symbols]\n" + strings.joinToString("\n")
    }
    internal fun extractRelevantTraceLines(text: String, prioritizeMainThread: Boolean = true): String {
        val sb = StringBuilder()
        var kept = 0
        val lines = text.lineSequence().toList()
        val mainHeaderIdx = if (prioritizeMainThread) lines.indexOfFirst { it.trimStart().startsWith("\"main\" ") || it.trim() == "\"main\"" } else -1
        if (mainHeaderIdx >= 0) {
            var inMain = false
            for (idx in mainHeaderIdx until lines.size) {
                if (sb.length >= MAX_TRACE_EXCERPT_BYTES * 2 || kept >= 80) break
                val line = lines[idx]
                val trimmed = line.trim()
                if (idx == mainHeaderIdx) {
                    inMain = true
                    sb.append(line).append('\n')
                    kept++
                    continue
                }
                if (inMain) {
                    // Stop capturing body of main thread once the next thread header starts,
                    // then keep scanning later lines for signal/Abort/Cause/native frames.
                    if (trimmed.startsWith("\"") && (trimmed.contains("prio=") || trimmed.contains("tid=") || trimmed.contains("sysTid="))) {
                        inMain = false
                        continue
                    }
                    sb.append(line).append('\n')
                    kept++
                    continue
                }
                val relevant = trimmed.startsWith("signal ") ||
                    trimmed.startsWith("Abort message:") ||
                    trimmed.startsWith("Cause:") ||
                    trimmed.startsWith("Caused by:") ||
                    trimmed.contains("libomni_") ||
                    trimmed.contains("libggml") ||
                    trimmed.contains("libMNN") ||
                    trimmed.contains("com.tiggy.bako")
                if (relevant) {
                    sb.append(line).append('\n')
                    kept++
                }
            }
            if (sb.isNotEmpty()) return sb.toString()
        }
        for (line in lines) {
            if (sb.length >= MAX_TRACE_EXCERPT_BYTES * 2 || kept >= 80) break
            val trimmed = line.trim()
            val relevant = trimmed.startsWith("signal ") ||
                trimmed.startsWith("Abort message:") ||
                trimmed.startsWith("Cause:") ||
                trimmed.startsWith("#") ||
                trimmed.startsWith("backtrace:") ||
                trimmed.startsWith("at ") ||
                trimmed.startsWith("Caused by:") ||
                trimmed.startsWith("\"main\" ") ||
                trimmed.contains("Exception") ||
                trimmed.contains("Error") ||
                trimmed.contains("libomni_") ||
                trimmed.contains("libggml") ||
                trimmed.contains("libMNN") ||
                trimmed.contains("com.tiggy.bako")
            if (relevant || kept < 12) {
                sb.append(line).append('\n')
                kept++
            }
        }
        return sb.toString()
    }
    private fun readPackageVersion(context: Context): Pair<String, Long> = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        val name = info.versionName.orEmpty().ifBlank { "unknown" }; val code = info.longVersionCode
        name to code
    }.getOrDefault("unknown" to 0L)
    private fun readMemoryMb(context: Context): Pair<Long, Long> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 0L to 0L; val mi = ActivityManager.MemoryInfo(); am.getMemoryInfo(mi)
        (mi.totalMem / (1024L * 1024L)) to (mi.availMem / (1024L * 1024L))
    }.getOrDefault(0L to 0L)
    private fun captureAppLogcat(): String = runCatching {
        val pid = Process.myPid(); val proc = ProcessBuilder("logcat", "-d", "-t", LOGCAT_MAX_LINES.toString(), "--pid=$pid").redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            val sb = StringBuilder(); val buf = CharArray(4096); var read = reader.read(buf)
            while (read > 0 && sb.length < MAX_LOGCAT_BYTES * 2) { sb.append(buf, 0, read); read = reader.read(buf) }
            sb.toString()
        }
        if (!proc.waitFor(3, TimeUnit.SECONDS)) { proc.destroyForcibly() }
        output
    }.getOrElse { err ->
        "# Unable to capture logcat: ${err.javaClass.simpleName}\n"
    }
    private fun writeZipTextEntry(zos: ZipOutputStream, name: String, content: String) { val entry = ZipEntry(name); zos.putNextEntry(entry); zos.write(content.toByteArray(StandardCharsets.UTF_8)); zos.closeEntry() }
    private fun pruneOldArchives(dir: File, keep: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.extension.equals("zip", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            for (stale in files.drop(MAX_RETAINED_ZIPS)) { if (stale.absolutePath != keep.absolutePath) { stale.delete() } }
        }
    }
    private fun formatIsoUtc(epochMs: Long): String { val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US); sdf.timeZone = TimeZone.getTimeZone("UTC"); return sdf.format(Date(epochMs)) }
    private fun utcFilenameTimestamp(): String { val sdf = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US); sdf.timeZone = TimeZone.getTimeZone("UTC"); return sdf.format(Date()) }
}
