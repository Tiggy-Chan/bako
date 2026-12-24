package com.tiggy.bako.agent

import android.content.Context
import com.tiggy.bako.data.*
import com.tiggy.bako.diagnostics.DiagnosticsExporter
import com.tiggy.bako.engine.GgufComputeBackend
import com.tiggy.bako.engine.KvCachePrecision
import com.tiggy.bako.engine.LocalLlamaChatEngine
import com.tiggy.bako.engine.ThermalPowerProfile
import com.tiggy.bako.gui.FlavorGuiBridge
import com.tiggy.bako.gui.GuiAction
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Abstract app-control surface invoked by [OmniAgentTools] when the Agent needs to inspect or
 * adjust Bako settings, inspect/queue curated model downloads, or package redacted diagnostics.
 * Kept Android-free so pure-JVM unit tests can verify every tool path deterministically.
 */
interface AgentAppController {
    fun inspectSettings(): String
    fun updateSettings(args: JSONObject): AgentToolOutcome
    fun listDownloadableModels(): String
    fun startModelDownload(modelId: String): AgentToolOutcome
    fun prepareDiagnosticsReport(errorSummary: String, category: String): AgentToolOutcome
    suspend fun invokeRemoteCodingTask(prompt: String, cwd: String): AgentToolOutcome =
        AgentToolOutcome("Remote coding workstation bridge is not configured.", isError = true)
    fun guiInspectScreen(maxNodes: Int = 70): AgentToolOutcome =
        AgentToolOutcome("Phone GUI automation is not available in this build.", isError = true)
    suspend fun guiPerformAction(action: GuiAction): AgentToolOutcome =
        AgentToolOutcome("Phone GUI automation is not available in this build.", isError = true)
}

/**
 * Production Android implementation giving Bako's Agent Harness first-class operability over
 * app preferences, verified background model downloads, and privacy-safe diagnostic bundles.
 */
class AndroidAgentAppController(
    context: Context,
    private val onSettingsMutated: () -> Unit = {}
) : AgentAppController {
    private val appContext = context.applicationContext
    private val llmPrefs = appContext.getSharedPreferences("llm-settings", Context.MODE_PRIVATE)
    private val qwenPrefs = appContext.getSharedPreferences("qwen-pocket", Context.MODE_PRIVATE)
    private val ocrPrefs = appContext.getSharedPreferences("omni_ocr_prefs", Context.MODE_PRIVATE)
    private val speechPrefs = appContext.getSharedPreferences("omni_speech_settings", Context.MODE_PRIVATE)

    override fun inspectSettings(): String {
        val hub = HubPreferences.get(appContext).current()
        val storage = ModelStorageConfig.get(appContext).current()
        val hw = runCatching { DeviceHardwareProbe.read(appContext) }.getOrNull()
        val caps = if (com.tiggy.bako.engine.ArmCpuCapabilities.current().supportsArmv82DotprodFp16) {
            runCatching { LocalLlamaChatEngine.probeBackends() }.getOrNull()
        } else null
        val theme = qwenPrefs.getString("themeMode", ThemeMode.System.name) ?: ThemeMode.System.name
        val ggufBackend = GgufComputeBackend.fromPref(llmPrefs.getString("ggufBackend", null), llmPrefs.getBoolean("ggufUseVulkanGpu", false)).prefKey
        val kvPrec = llmPrefs.getString("ggufKvPrecision", KvCachePrecision.Q8_0.name) ?: KvCachePrecision.Q8_0.name
        val ocrBackend = ocrPrefs.getString("ocr_backend", "auto") ?: "auto"
        val thermal = ThermalPowerProfile.fromPref(llmPrefs.getString("thermalProfile", null)).name
        val ctx = llmPrefs.getInt("contextTokens", 8192)
        val maxNew = llmPrefs.getInt("maxNewTokens", 2048)
        val threads = llmPrefs.getInt("threads", 4)
        val temp = llmPrefs.getFloat("temperature", 0.7f)
        val agentEnabled = ExternalProviderRepository.isAgentModeEnabled(appContext)
        return buildString {
            append("Current Bako App Settings:\n")
            hw?.let { append("- hardware: ${it.summaryLine()} (${it.socLabel})\n") }
            caps?.let { append("- backends_available: vulkan=${it.hasVulkan}, opencl=${it.hasOpenCl}, hexagon_npu=${it.hasHexagonRuntime}, kleidiai=${it.hasKleidiAi}\n") }
            append("- theme_mode: $theme\n")
            append("- agent_mode_enabled: $agentEnabled\n")
            append("- hub_mirror: ${hub.mode.name} (${hub.effectiveBaseUrl})\n")
            append("- storage_mode: ${storage.mode.wire}\n")
            append("- gguf_backend: $ggufBackend\n")
            append("- gguf_kv_precision: $kvPrec\n")
            append("- ocr_backend: $ocrBackend\n")
            append("- context_tokens: $ctx\n")
            append("- max_new_tokens: $maxNew\n")
            append("- threads: $threads\n")
            append("- temperature: ${String.format(Locale.US, "%.2f", temp)}\n")
            append("- thermal_profile: $thermal\n")
            append("- speech_use_vulkan: ${speechPrefs.getBoolean("use_vulkan", false)}\n")
        }.trim()
    }

    override fun updateSettings(args: JSONObject): AgentToolOutcome {
        val applied = mutableListOf<String>()
        val llmEd = llmPrefs.edit()
        val qwenEd = qwenPrefs.edit()
        val ocrEd = ocrPrefs.edit()
        val speechEd = speechPrefs.edit()
        var touchedLlm = false; var touchedQwen = false; var touchedOcr = false; var touchedSpeech = false

        args.optString("theme_mode").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val mode = ThemeMode.entries.firstOrNull { it.name.equals(raw, ignoreCase = true) }
                ?: return AgentToolOutcome("Invalid theme_mode '$raw'. Allowed: system, light, dark.", isError = true)
            qwenEd.putString("themeMode", mode.name); touchedQwen = true; applied += "theme_mode=${mode.name}"
        }
        args.optString("gguf_backend").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val backend = GgufComputeBackend.entries.firstOrNull { it.prefKey.equals(raw, true) || it.name.equals(raw, true) }
                ?: return AgentToolOutcome("Invalid gguf_backend '$raw'. Allowed: auto, cpu, vulkan, opencl, hexagon, hetero.", isError = true)
            llmEd.putString("ggufBackend", backend.prefKey); touchedLlm = true; applied += "gguf_backend=${backend.prefKey}"
        }
        args.optString("gguf_kv_precision").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val kv = KvCachePrecision.entries.firstOrNull { it.name.equals(raw, true) || it.label.equals(raw, true) }
                ?: return AgentToolOutcome("Invalid gguf_kv_precision '$raw'. Allowed: Fp16, Q8_0, Q4_0.", isError = true)
            llmEd.putString("ggufKvPrecision", kv.name); touchedLlm = true; applied += "gguf_kv_precision=${kv.name}"
        }
        args.optString("ocr_backend").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val low = raw.lowercase(Locale.ROOT)
            if (low !in setOf("auto", "cpu", "vulkan", "opencl")) {
                return AgentToolOutcome("Invalid ocr_backend '$raw'. Allowed: auto, cpu, vulkan, opencl.", isError = true)
            }
            ocrEd.putString("ocr_backend", low); touchedOcr = true; applied += "ocr_backend=$low"
        }
        if (args.has("context_tokens")) {
            val ctx = args.optInt("context_tokens", -1)
            if (ctx !in 512..1_048_576) return AgentToolOutcome("context_tokens must be in 512..1048576.", isError = true)
            llmEd.putInt("contextTokens", ctx); touchedLlm = true; applied += "context_tokens=$ctx"
        }
        if (args.has("max_new_tokens")) {
            val maxNew = args.optInt("max_new_tokens", -1)
            if (maxNew !in 128..65_536) return AgentToolOutcome("max_new_tokens must be in 128..65536.", isError = true)
            llmEd.putInt("maxNewTokens", maxNew); touchedLlm = true; applied += "max_new_tokens=$maxNew"
        }
        if (args.has("threads")) {
            val t = args.optInt("threads", -1)
            if (t !in 2..10) return AgentToolOutcome("threads must be in 2..10.", isError = true)
            llmEd.putInt("threads", t); touchedLlm = true; applied += "threads=$t"
        }
        if (args.has("temperature")) {
            val temp = args.optDouble("temperature", -1.0).toFloat()
            if (!temp.isFinite() || temp !in 0f..1.5f) return AgentToolOutcome("temperature must be in 0.0..1.5.", isError = true)
            llmEd.putFloat("temperature", temp); touchedLlm = true; applied += "temperature=${String.format(Locale.US, "%.2f", temp)}"
        }
        args.optString("thermal_profile").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val p = ThermalPowerProfile.entries.firstOrNull { it.name.equals(raw, true) }
                ?: return AgentToolOutcome("Invalid thermal_profile '$raw'. Allowed: eco, balanced, performance.", isError = true)
            llmEd.putString("thermalProfile", p.name); touchedLlm = true; applied += "thermal_profile=${p.name}"
        }
        args.optString("hub_mirror").trim().takeIf { it.isNotEmpty() }?.let { raw ->
            val low = raw.lowercase(Locale.ROOT)
            val mode = when (low) {
                "official", "huggingface" -> HubMirrorMode.Official
                "hf_mirror", "hfmirror", "mirror", "china" -> HubMirrorMode.HfMirror
                else -> return AgentToolOutcome("Invalid hub_mirror '$raw'. Allowed: official, hf_mirror.", isError = true)
            }
            HubPreferences.get(appContext).update { it.copy(mode = mode) }
            applied += "hub_mirror=${mode.name}"
        }
        if (args.has("speech_use_vulkan")) {
            val v = args.optBoolean("speech_use_vulkan", false)
            speechEd.putBoolean("use_vulkan", v); touchedSpeech = true; applied += "speech_use_vulkan=$v"
        }

        if (applied.isEmpty()) {
            return AgentToolOutcome("No recognized setting keys provided. Call inspect_app_settings to see available keys.", isError = true)
        }
        if (touchedLlm) llmEd.apply()
        if (touchedQwen) qwenEd.apply()
        if (touchedOcr) ocrEd.apply()
        if (touchedSpeech) speechEd.apply()
        runCatching { onSettingsMutated() }
        return AgentToolOutcome("Updated settings successfully: ${applied.joinToString(", ")}.")
    }

    override fun listDownloadableModels(): String {
        val llmRepo = LlmModelRepository(appContext)
        val qwenRepo = ModelRepository(appContext)
        val wanRepo = PackagedModelRepository(appContext, "wan_video.json", "models/wan22_turbo", "Wan2.2 5B Turbo")
        val yue2Repo = PackagedModelRepository(appContext, "yue2_music.json", "models/yue2", "YuE2-3B")
        val mingTtsRepo = PackagedModelRepository(appContext, "ming3_tts.json", "models/ming3_tts", "Ming-3.0-tts 0.5B")
        val asrRepo = PackagedModelRepository(appContext, "sensevoice_asr.json", "models/sensevoice_asr", "SenseVoice-Small")
        val ocrRepo = PackagedModelRepository(appContext, "paddleocr_vl.json", "models/paddleocr_vl", "PaddleOCR-VL 1.5")
        val esrganRepo = PackagedModelRepository(appContext, "realesrgan_x4.json", "models/realesrgan_x4", "Real-ESRGAN 4×")
        val birefRepo = PackagedModelRepository(appContext, "birefnet_lite.json", "models/birefnet_lite", "BiRefNet-lite")
        return buildString {
            append("Curated downloadable models on Bako:\n")
            llmRepo.catalog.forEach { spec ->
                val st = runCatching { llmRepo.status(spec.id) }.getOrNull()
                append("- id=`${spec.id}` [${spec.kind.json}] ${spec.name} | ready=${st?.ready == true} | size=${formatMb(spec.totalBytes)}\n")
            }
            val qSt = qwenRepo.status()
            append("- id=`qwen_image21` [image] Qwen-Image 2.1 (MNN) | ready=${qSt.ready} | repo=${qwenRepo.sourceRepo}\n")
            listOf(
                Triple("ming3_tts", "tts", mingTtsRepo),
                Triple("sensevoice_asr", "asr", asrRepo),
                Triple("paddleocr_vl", "ocr", ocrRepo),
                Triple("realesrgan_x4", "upscaler", esrganRepo),
                Triple("birefnet_lite", "matting", birefRepo),
                Triple("yue2_music", "music", yue2Repo),
                Triple("wan22_video", "video", wanRepo)
            ).forEach { (id, mod, repo) ->
                val st = runCatching { repo.status() }.getOrNull()
                append("- id=`$id` [$mod] ${st?.modelId ?: id} | ready=${st?.ready == true} | size=${formatMb(st?.totalBytes ?: 0L)}\n")
            }
        }.trim()
    }

    override fun startModelDownload(modelId: String): AgentToolOutcome {
        val cleanId = modelId.trim().lowercase(Locale.ROOT)
        val llmRepo = LlmModelRepository(appContext)
        llmRepo.catalog.firstOrNull { it.id.equals(cleanId, ignoreCase = true) }?.let { spec ->
            if (runCatching { llmRepo.status(spec.id).ready }.getOrDefault(false)) {
                return AgentToolOutcome("Model '${spec.name}' (${spec.id}) is already installed and verified.")
            }
            ModelDownloadManager.enqueue(context = appContext, id = "builtin-llm:${spec.id}", title = spec.name, onSuccess = onSettingsMutated) { onProgress ->
                llmRepo.download(spec.id) { p -> onProgress(p.file, p.completed, p.total) }
            }
            return AgentToolOutcome("Queued background verified download for ${spec.name} (${formatMb(spec.totalBytes)}).")
        }
        return when (cleanId) {
            "qwen_image21", "qwen-image-2.1", "qwen_image" -> {
                val repo = ModelRepository(appContext)
                if (repo.status().ready) return AgentToolOutcome("Qwen-Image 2.1 is already installed and verified.")
                val src = repo.sourceRepo
                ModelDownloadManager.enqueue(context = appContext, id = "builtin-image:qwen", title = "Qwen-Image 2.1 ($src)", onSuccess = onSettingsMutated) { onProgress ->
                    repo.download { f, done, total -> onProgress(f, done, total) }
                }
                AgentToolOutcome("Queued background verified download for Qwen-Image 2.1 from $src.")
            }
            "ming3_tts", "sensevoice_asr", "paddleocr_vl", "realesrgan_x4", "birefnet_lite", "yue2_music", "wan22_video" -> {
                val (dlId, asset, dir, label) = when (cleanId) {
                    "ming3_tts" -> listOf("builtin:ming3_tts", "ming3_tts.json", "models/ming3_tts", "Ming-3.0-tts 0.5B")
                    "sensevoice_asr" -> listOf("builtin:sensevoice_asr", "sensevoice_asr.json", "models/sensevoice_asr", "SenseVoice-Small")
                    "paddleocr_vl" -> listOf("builtin:paddleocr_vl", "paddleocr_vl.json", "models/paddleocr_vl", "PaddleOCR-VL 1.5")
                    "realesrgan_x4" -> listOf("builtin:realesrgan_x4", "realesrgan_x4.json", "models/realesrgan_x4", "Real-ESRGAN 4×")
                    "birefnet_lite" -> listOf("builtin:birefnet_lite", "birefnet_lite.json", "models/birefnet_lite", "BiRefNet-lite")
                    "yue2_music" -> listOf("builtin-music:yue2", "yue2_music.json", "models/yue2", "YuE2-3B")
                    else -> listOf("builtin-video:wan22", "wan_video.json", "models/wan22_turbo", "Wan2.2 5B Turbo")
                }
                val repo = PackagedModelRepository(appContext, asset, dir, label)
                if (repo.status().ready) return AgentToolOutcome("Model '$label' ($cleanId) is already installed and verified.")
                ModelDownloadManager.enqueue(context = appContext, id = dlId, title = label, onSuccess = onSettingsMutated) { onProgress ->
                    repo.download { f, done, total -> onProgress(f, done, total) }
                }
                AgentToolOutcome("Queued background verified download for $label.")
            }
            else -> AgentToolOutcome("Unknown built-in model_id '$modelId'. Call list_downloadable_models to inspect valid IDs.", isError = true)
        }
    }

    override fun prepareDiagnosticsReport(errorSummary: String, category: String): AgentToolOutcome {
        val preview = DiagnosticsExporter.buildFeedbackPreview(appContext, errorSummary = errorSummary, category = category)
        val zipPath = preview.zipFile?.absolutePath.orEmpty()
        val artifact = preview.zipFile?.takeIf(File::isFile)?.let {
            AgentArtifact(AgentArtifactKind.Document, it.absolutePath, "application/zip", it.name, "已生成脱敏诊断包（待用户确认后提交/分享）")
        }
        val obs = buildString {
            append("Prepared privacy-safe redacted diagnostics report (NOT uploaded automatically; user must review and confirm before submitting or sharing).\n")
            if (zipPath.isNotBlank()) append("Archive: $zipPath\n")
            append("\n").append(preview.markdownSummary.take(1800))
        }
        return AgentToolOutcome(observationText = obs, artifact = artifact)
    }

    override suspend fun invokeRemoteCodingTask(prompt: String, cwd: String): AgentToolOutcome {
        val res = RemoteCodingBridge.invokeRemoteTask(appContext, instruction = prompt, cwdOverride = cwd)
        return res.fold(
            onSuccess = { out -> AgentToolOutcome(out.ifBlank { "远程编码任务已完成（无标准输出）。" }) },
            onFailure = { err -> AgentToolOutcome(err.message ?: "远程编码任务执行失败", isError = true) }
        )
    }

    override fun guiInspectScreen(maxNodes: Int): AgentToolOutcome {
        val res = FlavorGuiBridge.captureScreen(maxNodes)
        return res.fold(
            onSuccess = { snap -> AgentToolOutcome(snap.toCompactJson()) },
            onFailure = { err -> AgentToolOutcome(err.message ?: "读取当前屏幕节点失败", isError = true) }
        )
    }

    override suspend fun guiPerformAction(action: GuiAction): AgentToolOutcome {
        val res = FlavorGuiBridge.performAction(appContext, action)
        return res.fold(
            onSuccess = { msg -> AgentToolOutcome(msg) },
            onFailure = { err -> AgentToolOutcome(err.message ?: "执行手机界面操作失败", isError = true) }
        )
    }

    private fun formatMb(bytes: Long): String = when {
        bytes <= 0L -> "unknown"
        bytes >= 1_073_741_824L -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
        else -> String.format(Locale.US, "%.0f MB", bytes / 1_048_576.0)
    }
}
