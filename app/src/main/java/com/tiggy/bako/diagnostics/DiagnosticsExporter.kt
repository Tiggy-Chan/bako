package com.tiggy.bako.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Process
import androidx.core.content.FileProvider
import com.tiggy.bako.api.LocalApiPreferences
import com.tiggy.bako.api.LocalApiServerController
import com.tiggy.bako.data.ModelStorageConfig
import com.tiggy.bako.engine.GgufBackendCapabilities
import com.tiggy.bako.engine.GgufComputeBackend
import com.tiggy.bako.engine.LocalLlamaChatEngine
import com.tiggy.bako.engine.LocalMultimodalRuntime
import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.oem.XiaomiFocusHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Pure-Kotlin secret & PII redactor for exported diagnostics logs and summaries.
 * Zero Android dependencies — 100% JVM unit-testable.
 */
object DiagnosticsRedactor {
    private val PEM_PRIVATE_KEY_REGEX =
        Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----")

    private val BEARER_HEADER_REGEX =
        Regex("(?i)(Authorization\\s*[:=]\\s*Bearer\\s+)([^\\s\"'`,;]+)")

    private val X_API_KEY_HEADER_REGEX =
        Regex("(?i)(x-api-key\\s*[:=]\\s*)([^\\s\"'`,;]+)")

    private val JSON_SECRET_REGEX =
        Regex("(?i)(\"(?:apiKey|api_key|token|access_token|refresh_token|password|passwd|secret|client_secret|private_key)\"\\s*:\\s*\")([^\"]*)(\")")

    // Provider and local API token shapes (order matters: sk-ant- before generic sk-).
    private val ANTHROPIC_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])sk-ant-[A-Za-z0-9_-]{12,}")
    private val OPENAI_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])sk-[A-Za-z0-9_-]{12,}")
    private val HF_TOKEN_REGEX = Regex("(?<![A-Za-z0-9_])hf_[A-Za-z0-9]{12,}")
    private val GOOGLE_API_KEY_REGEX = Regex("(?<![A-Za-z0-9_-])AIza[A-Za-z0-9_-]{20,}")
    private val LOCAL_API_TOKEN_REGEX = Regex("(?<![A-Za-z0-9_-])(?:omni|bako)-[a-fA-F0-9]{16,}")

    private val EMAIL_REGEX =
        Regex("\\b[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}\\b")

    private val MAC_HOME_REGEX = Regex("/Users/[^/\\s\"'<>`]+/")
    private val LINUX_HOME_REGEX = Regex("/home/[^/\\s\"'<>`]+/")
    private val WIN_HOME_REGEX = Regex("(?i)([A-Z]:\\\\Users\\\\)([^\\\\\\s\"'<>`]+)(\\\\)")

    private val IPV4_REGEX =
        Regex("(?<![\\d.])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})(?![\\d.])")

    /**
     * Redacts API keys, auth headers, JSON secret fields, PEM private key blocks, email addresses,
     * local user home paths, and (optionally) private LAN IPv4 addresses while preserving `127.0.0.1`.
     */
    fun redact(input: String, maskLanIps: Boolean = true): String {
        if (input.isEmpty()) return input
        var out = input

        out = PEM_PRIVATE_KEY_REGEX.replace(out, "[REDACTED_PRIVATE_KEY]")
        out = BEARER_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED_TOKEN]" }
        out = X_API_KEY_HEADER_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED_API_KEY]" }
        out = JSON_SECRET_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }

        out = ANTHROPIC_KEY_REGEX.replace(out, "[REDACTED_ANTHROPIC_KEY]")
        out = OPENAI_KEY_REGEX.replace(out, "[REDACTED_API_KEY]")
        out = HF_TOKEN_REGEX.replace(out, "[REDACTED_HF_TOKEN]")
        out = GOOGLE_API_KEY_REGEX.replace(out, "[REDACTED_GOOGLE_KEY]")
        out = LOCAL_API_TOKEN_REGEX.replace(out, "[REDACTED_LOCAL_TOKEN]")

        out = EMAIL_REGEX.replace(out, "[REDACTED_EMAIL]")
        out = MAC_HOME_REGEX.replace(out, "/Users/[REDACTED]/")
        out = LINUX_HOME_REGEX.replace(out, "/home/[REDACTED]/")
        out = WIN_HOME_REGEX.replace(out) { m -> "${m.groupValues[1]}[REDACTED]${m.groupValues[3]}" }

        if (maskLanIps) {
            out = IPV4_REGEX.replace(out) { m ->
                val a = m.groupValues[1].toIntOrNull() ?: return@replace m.value
                val b = m.groupValues[2].toIntOrNull() ?: return@replace m.value
                val c = m.groupValues[3].toIntOrNull() ?: return@replace m.value
                val d = m.groupValues[4].toIntOrNull() ?: return@replace m.value
                if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) {
                    return@replace m.value
                }
                // Always preserve loopback (127.0.0.1) and unspecified bind address (0.0.0.0).
                if (a == 127 || (a == 0 && b == 0 && c == 0 && d == 0)) {
                    return@replace m.value
                }
                val isPrivateLan = a == 10 ||
                    (a == 192 && b == 168) ||
                    (a == 172 && b in 16..31) ||
                    (a == 169 && b == 254) ||
                    (a == 100 && b in 64..127)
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

        val prefix = "... [truncated to last $maxBytes bytes]\n"
        val prefixBytes = prefix.toByteArray(StandardCharsets.UTF_8)
        if (prefixBytes.size >= maxBytes) {
            return String(bytes, bytes.size - maxBytes, maxBytes, StandardCharsets.UTF_8)
        }
        val tailBudget = maxBytes - prefixBytes.size
        var start = bytes.size - tailBudget
        // Advance past UTF-8 continuation bytes (10xxxxxx) so decoding starts on a valid boundary.
        while (start < bytes.size && (bytes[start].toInt() and 0xC0) == 0x80) {
            start++
        }
        val tail = String(bytes, start, bytes.size - start, StandardCharsets.UTF_8)
        return prefix + tail
    }
}

data class DiagnosticsModelEntry(
    val id: String,
    val modality: String,
    val engine: String,
    val supportsVision: Boolean = false,
    val contextLength: Int? = null
)

data class DiagnosticsApiLogEntry(
    val timestampMs: Long,
    val statusCode: Int,
    val method: String,
    val path: String,
    val durationMs: Long
)

/**
 * Privacy-safe snapshot of runtime telemetry exported into a diagnostic ZIP archive.
 * Strictly excludes serial numbers, chat transcripts, prompts, workspace contents, and secrets.
 */
data class DiagnosticsBundleData(
    val generatedAtIso: String,
    val appVersionName: String,
    val appVersionCode: Long,
    val androidSdkInt: Int,
    val androidRelease: String,
    val deviceBrand: String,
    val deviceModel: String,
    val socModel: String,
    val primaryAbi: String,
    val totalRamMb: Long,
    val availRamMb: Long,
    val storageRootType: String,
    val ignoringBatteryOptimizations: Boolean,
    val isHyperOs: Boolean,
    val oemFamily: String,
    val readyModels: List<DiagnosticsModelEntry>,
    val ggufCapabilities: GgufBackendCapabilities,
    val activeComputeBackend: String,
    val localApiRunning: Boolean,
    val localApiPort: Int,
    val localApiAuthRequired: Boolean,
    val apiRequestLogs: List<DiagnosticsApiLogEntry>,
    val rawLogcat: String
)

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
    private const val LOGCAT_MAX_LINES = 400
    private const val DIAGNOSTICS_CACHE_DIR = "diagnostics"
    private const val MAX_RETAINED_ZIPS = 5

    /**
     * Collects sanitized runtime telemetry on Android and writes a redacted diagnostics `.zip`
     * file into `<cacheDir>/diagnostics/`, ready to share via [FileProvider].
     */
    fun export(context: Context): File {
        val appCtx = context.applicationContext
        val data = collectBundleData(appCtx)
        val outDir = File(appCtx.cacheDir, DIAGNOSTICS_CACHE_DIR).apply { mkdirs() }
        val stamp = utcFilenameTimestamp()
        val zipFile = File(outDir, "bako-diagnostics-$stamp.zip")
        writeBundleZip(data, zipFile)
        pruneOldArchives(outDir, keep = zipFile)
        return zipFile
    }

    /** Builds a `FileProvider` share [Intent] for the exported diagnostics ZIP archive. */
    fun buildShareIntent(context: Context, zipFile: File): Intent {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", zipFile)
        return Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, zipFile.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    /**
     * Pure-JVM ZIP packager writing all four redacted diagnostic entries into [outputFile].
     */
    fun writeBundleZip(
        data: DiagnosticsBundleData,
        outputFile: File,
        maxLogcatBytes: Int = MAX_LOGCAT_BYTES,
        maskLanIps: Boolean = true
    ): File {
        outputFile.parentFile?.mkdirs()
        val summaryJson = buildSummaryJson(data).toString(2)
        val enginesJson = buildEnginesJson(data).toString(2)
        val apiLogText = buildApiRequestLogText(data.apiRequestLogs, maskLanIps)
        val redactedLogcat = DiagnosticsRedactor.truncateUtf8Tail(
            DiagnosticsRedactor.redact(data.rawLogcat, maskLanIps = maskLanIps),
            maxBytes = maxLogcatBytes
        )

        ZipOutputStream(BufferedOutputStream(FileOutputStream(outputFile))).use { zos ->
            writeZipTextEntry(zos, ENTRY_SUMMARY, summaryJson)
            writeZipTextEntry(zos, ENTRY_ENGINES, enginesJson)
            writeZipTextEntry(zos, ENTRY_API_REQUESTS, apiLogText)
            writeZipTextEntry(zos, ENTRY_APP_LOGCAT, redactedLogcat)
        }
        return outputFile
    }

    internal fun buildSummaryJson(data: DiagnosticsBundleData): JSONObject {
        val byModality = linkedMapOf<String, Int>()
        for (model in data.readyModels) {
            val key = model.modality.trim().ifBlank { "unknown" }
            byModality[key] = (byModality[key] ?: 0) + 1
        }
        val modalityCounts = JSONObject().apply {
            byModality.forEach { (k, v) -> put(k, v) }
        }
        return JSONObject().apply {
            put("generated_at", data.generatedAtIso)
            put("app_version", data.appVersionName)
            put("app_version_code", data.appVersionCode)
            put("android_sdk", data.androidSdkInt)
            put("android_release", data.androidRelease)
            put("device_brand", data.deviceBrand)
            put("device_model", data.deviceModel)
            put("soc_model", data.socModel)
            put("primary_abi", data.primaryAbi)
            put("total_ram_mb", data.totalRamMb)
            put("avail_ram_mb", data.availRamMb)
            put("storage_root_type", data.storageRootType)
            put("ignoring_battery_optimizations", data.ignoringBatteryOptimizations)
            put("is_hyperos", data.isHyperOs)
            put("oem_family", data.oemFamily)
            put("ready_model_total", data.readyModels.size)
            put("ready_model_count_by_modality", modalityCounts)
        }
    }

    internal fun buildEnginesJson(data: DiagnosticsBundleData): JSONObject {
        val modelsArray = JSONArray().apply {
            for (m in data.readyModels) {
                put(
                    JSONObject().apply {
                        put("id", DiagnosticsRedactor.redact(m.id))
                        put("modality", m.modality)
                        put("engine", m.engine)
                        put("supports_vision", m.supportsVision)
                        if (m.contextLength != null) put("context_length", m.contextLength)
                    }
                )
            }
        }
        val caps = data.ggufCapabilities
        val capsJson = JSONObject().apply {
            put("has_kleidiai", caps.hasKleidiAi)
            put("has_vulkan", caps.hasVulkan)
            put("vulkan_name", caps.vulkanName)
            put("has_opencl", caps.hasOpenCl)
            put("opencl_name", caps.openClName)
            put("has_hexagon_compiled", caps.hasHexagonCompiled)
            put("has_hexagon_runtime", caps.hasHexagonRuntime)
            put("has_hexagon_fastrpc", caps.hasHexagonFastRpc)
            put("recommended_threads", caps.recommendedThreads)
        }
        val localApiJson = JSONObject().apply {
            put("running", data.localApiRunning)
            put("port", data.localApiPort)
            put("auth_required", data.localApiAuthRequired)
        }
        return JSONObject().apply {
            put("ready_models", modelsArray)
            put("gguf_capabilities", capsJson)
            put("active_compute_backend", data.activeComputeBackend)
            put("local_api", localApiJson)
        }
    }

    internal fun buildApiRequestLogText(
        entries: List<DiagnosticsApiLogEntry>,
        maskLanIps: Boolean = true
    ): String {
        if (entries.isEmpty()) {
            return "# No recent Local API requests recorded.\n"
        }
        val sb = StringBuilder()
        for (entry in entries) {
            val ts = formatIsoUtc(entry.timestampMs)
            val safeMethod = entry.method.trim().uppercase(Locale.US).take(16)
            val safePath = DiagnosticsRedactor.redact(entry.path.trim().take(256), maskLanIps = maskLanIps)
                .replace('\n', ' ')
                .replace('\r', ' ')
            sb.append(ts)
                .append(' ')
                .append(entry.statusCode)
                .append(' ')
                .append(safeMethod)
                .append(' ')
                .append(safePath)
                .append(' ')
                .append(entry.durationMs)
                .append("ms\n")
        }
        return sb.toString()
    }

    private fun collectBundleData(context: Context): DiagnosticsBundleData {
        val (versionName, versionCode) = readPackageVersion(context)
        val (totalRamMb, availRamMb) = readMemoryMb(context)
        val socModel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.SOC_MODEL.orEmpty().ifBlank { Build.HARDWARE.orEmpty() }
        } else {
            Build.HARDWARE.orEmpty()
        }
        val storageRootType = runCatching {
            ModelStorageConfig.get(context).current().mode.wire
        }.getOrDefault("private")

        val readyModels = runCatching {
            LocalMultimodalRuntime.get(context).listReadyModels().map { m ->
                DiagnosticsModelEntry(
                    id = m.id,
                    modality = m.modality,
                    engine = m.engine,
                    supportsVision = m.supportsVision,
                    contextLength = m.contextLength
                )
            }
        }.getOrDefault(emptyList())

        val ggufCaps = runCatching { LocalLlamaChatEngine.probeBackends() }
            .getOrDefault(GgufBackendCapabilities())

        val llmPrefs = context.getSharedPreferences("llm-settings", Context.MODE_PRIVATE)
        val activeBackend = GgufComputeBackend.fromPref(
            raw = llmPrefs.getString("ggufBackend", null),
            legacyGpuFlag = llmPrefs.getBoolean("ggufUseVulkanGpu", false)
        ).prefKey

        val apiStatus = LocalApiServerController.status.value
        val apiConfig = runCatching { LocalApiPreferences.load(context) }.getOrNull()
        val apiLogs = apiStatus.recentLogs.map { log ->
            DiagnosticsApiLogEntry(
                timestampMs = log.timestampMs,
                statusCode = log.statusCode,
                method = log.method,
                path = log.path,
                durationMs = log.durationMs
            )
        }

        return DiagnosticsBundleData(
            generatedAtIso = formatIsoUtc(System.currentTimeMillis()),
            appVersionName = versionName,
            appVersionCode = versionCode,
            androidSdkInt = Build.VERSION.SDK_INT,
            androidRelease = Build.VERSION.RELEASE.orEmpty(),
            deviceBrand = Build.BRAND.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            socModel = socModel,
            primaryAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty(),
            totalRamMb = totalRamMb,
            availRamMb = availRamMb,
            storageRootType = storageRootType,
            ignoringBatteryOptimizations = OemBackgroundGuide.isIgnoringBatteryOptimizations(context),
            isHyperOs = XiaomiFocusHelper.isHyperOsDevice(),
            oemFamily = OemBackgroundGuide.detectCurrentOem().name,
            readyModels = readyModels,
            ggufCapabilities = ggufCaps,
            activeComputeBackend = activeBackend,
            localApiRunning = apiStatus.running,
            localApiPort = if (apiStatus.running) apiStatus.port else (apiConfig?.port ?: apiStatus.port),
            localApiAuthRequired = apiConfig?.requireAuth ?: false,
            apiRequestLogs = apiLogs,
            rawLogcat = captureAppLogcat()
        )
    }

    private fun readPackageVersion(context: Context): Pair<String, Long> = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getPackageInfo(context.packageName, PackageManager.PackageInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, 0)
        }
        val name = info.versionName.orEmpty().ifBlank { "unknown" }
        val code = info.longVersionCode
        name to code
    }.getOrDefault("unknown" to 0L)

    private fun readMemoryMb(context: Context): Pair<Long, Long> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return 0L to 0L
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        (mi.totalMem / (1024L * 1024L)) to (mi.availMem / (1024L * 1024L))
    }.getOrDefault(0L to 0L)

    private fun captureAppLogcat(): String = runCatching {
        val pid = Process.myPid()
        val proc = ProcessBuilder("logcat", "-d", "-t", LOGCAT_MAX_LINES.toString(), "--pid=$pid")
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
            val sb = StringBuilder()
            val buf = CharArray(4096)
            var read = reader.read(buf)
            while (read > 0 && sb.length < MAX_LOGCAT_BYTES * 2) {
                sb.append(buf, 0, read)
                read = reader.read(buf)
            }
            sb.toString()
        }
        if (!proc.waitFor(3, TimeUnit.SECONDS)) {
            proc.destroyForcibly()
        }
        output
    }.getOrElse { err ->
        "# Unable to capture logcat: ${err.javaClass.simpleName}\n"
    }

    private fun writeZipTextEntry(zos: ZipOutputStream, name: String, content: String) {
        val entry = ZipEntry(name)
        zos.putNextEntry(entry)
        zos.write(content.toByteArray(StandardCharsets.UTF_8))
        zos.closeEntry()
    }

    private fun pruneOldArchives(dir: File, keep: File) {
        runCatching {
            val files = dir.listFiles { f -> f.isFile && f.extension.equals("zip", ignoreCase = true) }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
            for (stale in files.drop(MAX_RETAINED_ZIPS)) {
                if (stale.absolutePath != keep.absolutePath) {
                    stale.delete()
                }
            }
        }
    }

    private fun formatIsoUtc(epochMs: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(epochMs))
    }

    private fun utcFilenameTimestamp(): String {
        val sdf = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
