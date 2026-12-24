package com.tiggy.bako.agent

import com.tiggy.bako.BuildConfig
import com.tiggy.bako.api.*
import com.tiggy.bako.data.*
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.ReasoningEffort
import com.tiggy.bako.gui.GuiAction
import com.tiggy.bako.peer.RemoteBakoClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class AgentArtifactKind(val wire: String) {
    Image("image"),
    Audio("audio"),
    Video("video"),
    Document("document");
    companion object { fun fromWire(raw: String?): AgentArtifactKind = entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: Document }
}

data class AgentArtifact(val kind: AgentArtifactKind, val filePath: String, val mimeType: String, val label: String, val summary: String = "") {
    fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind.wire); put("filePath", filePath); put("mimeType", mimeType); put("label", label)
        if (summary.isNotBlank()) put("summary", summary)
    }
    companion object {
        fun fromJson(o: JSONObject): AgentArtifact? {
            val path = o.optString("filePath").trim()
            if (path.isEmpty()) return null
            return AgentArtifact(kind = AgentArtifactKind.fromWire(o.optString("kind")), filePath = path, mimeType = o.optString("mimeType", "application/octet-stream"),
                label = o.optString("label", File(path).name), summary = o.optString("summary"))
        }
    }
}

data class AgentToolTrace(
    val toolName: String,
    val argumentsSummary: String,
    val status: String, // running, success, error, denied
    val resultSummary: String = "",
    val elapsedMs: Long = 0L,
    val diff: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("toolName", toolName); put("argumentsSummary", argumentsSummary.take(400)); put("status", status); put("resultSummary", resultSummary.take(600)); put("elapsedMs", elapsedMs)
        if (diff.isNotBlank()) put("diff", diff.take(4000))
    }
    companion object {
        fun fromJson(o: JSONObject): AgentToolTrace = AgentToolTrace(toolName = o.optString("toolName"), argumentsSummary = o.optString("argumentsSummary"),
            status = o.optString("status", "success"), resultSummary = o.optString("resultSummary"), elapsedMs = o.optLong("elapsedMs", 0L), diff = o.optString("diff"))
    }
}

enum class AgentTimelineKind(val wire: String) {
    Reasoning("reasoning"),
    Text("text"),
    ToolCall("tool_call");
    companion object { fun fromWire(raw: String?): AgentTimelineKind = entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: Text }
}

/**
 * Chronological segment emitted during a multi-step agent turn so post-tool thinking, prose, and
 * subsequent tool calls render strictly in execution order instead of collapsing into round 1.
 */
data class AgentTimelineEntry(
    val id: String,
    val kind: AgentTimelineKind,
    val text: String = "",
    val trace: AgentToolTrace? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("kind", kind.wire)
        if (text.isNotBlank()) put("text", text)
        trace?.let { put("trace", it.toJson()) }
    }
    companion object {
        fun fromJson(o: JSONObject): AgentTimelineEntry? {
            val kind = AgentTimelineKind.fromWire(o.optString("kind"))
            val id = o.optString("id").trim().ifBlank { "${kind.wire}_${System.nanoTime()}" }
            val text = o.optString("text")
            val trace = o.optJSONObject("trace")?.let(AgentToolTrace::fromJson)
            if (kind == AgentTimelineKind.ToolCall && trace == null) return null
            if (kind != AgentTimelineKind.ToolCall && text.isBlank()) return null
            return AgentTimelineEntry(id = id, kind = kind, text = text, trace = trace)
        }
    }
}

data class AgentApprovalRequest(val id: String, val toolName: String, val argumentsSummary: String, val riskSummary: String)

data class AgentToolOutcome(val observationText: String, val artifact: AgentArtifact? = null, val isError: Boolean = false, val diff: String = "")

enum class AgentToolCategory { Multimodal, Knowledge, Decision, Workspace, AppControl, GuiAutomation }

/**
 * Unified Registry & local executor exposing all 8 Bako on-device modalities + RAG + Decision
 * + sandboxed Code Workspace tools. Shared by both the in-app [OmniAgentHarness] and the
 * Streamable HTTP MCP Server (`POST /mcp`).
 */
object OmniAgentTools {
    val MultimodalToolSpecs: List<ParsedToolSpec> = listOf(ParsedToolSpec(name = "list_local_capabilities",
        description = "Inspect which local AI models, modalities, and saved voice profiles are currently ready on this device.",
        inputSchemaJson = JSONObject().put("type", "object").put("properties", JSONObject())), ParsedToolSpec(name = "generate_image",
        description = "Generate an image locally on the device using installed diffusion models (MOSS / Qwen-Image / SD / FLUX / Z-Image).", inputSchemaJson = schema(
        "prompt" to prop("string", "Detailed visual description of the image to generate"), "width" to prop("integer", "Image width in pixels (default 512)"),
        "height" to prop("integer", "Image height in pixels (default 512)"), "steps" to prop("integer", "Sampling steps (default 4)"), required = listOf("prompt"))), ParsedToolSpec(
        name = "upscale_image", description = "Upscale an image 4x locally using Real-ESRGAN. Defaults to the attached chat image or last generated image.", inputSchemaJson = schema(
        "image_path" to prop("string", "Optional local image path; omit to use the current attached or generated image"))), ParsedToolSpec(name = "remove_background",
        description = "Remove image background locally into a transparent PNG using BiRefNet-lite. Defaults to the attached or last generated image.", inputSchemaJson = schema(
        "image_path" to prop("string", "Optional local image path; omit to use the current attached or generated image"))), ParsedToolSpec(name = "synthesize_speech",
        description = "Synthesize natural speech audio locally on the device (supports Ming-3.0-tts and saved cloned voice profiles).", inputSchemaJson = schema(
        "text" to prop("string", "Text to speak aloud"), "language" to prop("string", "Language hint: auto, zh, en, ja, ko"),
        "voice_profile" to prop("string", "Optional saved voice profile name or ID for voice cloning"), required = listOf("text"))), ParsedToolSpec(name = "transcribe_audio",
        description = "Transcribe a local audio file (WAV/M4A/MP3) offline using SenseVoice ASR.", inputSchemaJson = schema(
        "audio_path" to prop("string", "Local path to the audio file to transcribe"), "language" to prop("string", "Language hint: auto, zh, en, ja, ko, yue (default auto)"),
        required = listOf("audio_path"))), ParsedToolSpec(name = "scan_document_ocr", description = "Extract Markdown, tables, or formulas locally from an image using PaddleOCR-VL.",
        inputSchemaJson = schema("mode" to prop("string", "Extraction mode: markdown, table, formula, chart, or plain"),
        "image_path" to prop("string", "Optional local image path; omit to scan the attached chat image"))), ParsedToolSpec(name = "compose_music",
        description = "Compose an offline music track locally on the device using YuE2 / ACE-Step / HeartMuLa (takes minutes).", inputSchemaJson = schema(
        "style" to prop("string", "Musical style, mood, instruments, and vocal description"), "lyrics" to prop("string", "Optional song lyrics with [Verse] / [Chorus] tags"),
        "duration_sec" to prop("integer", "Target duration in seconds (any duration >= 10, e.g. 30, 120, 180, 240; default 30. No artificial software upper cap — real max depends on the local music model and RAM; longer tracks take proportionally longer)"), required = listOf("style"))), ParsedToolSpec(name = "generate_video",
        description = "Generate a short video locally on the device using Wan2.2 / MiniMax-H3 (takes several minutes).", inputSchemaJson = schema(
        "prompt" to prop("string", "Visual motion prompt for the video"), "num_frames" to prop("integer", "Frame count (9, 17, or 25; default 17)"), required = listOf("prompt"))),
        ParsedToolSpec(name = "search_knowledge_base", description = "Search the user's local SQLite RAG Knowledge Bases for grounded document excerpts.", inputSchemaJson = schema(
        "query" to prop("string", "Search query"), "knowledge_base" to prop("string", "Optional knowledge base name or ID"),
        "top_k" to prop("integer", "Max results to return (default 5)"), required = listOf("query"))), ParsedToolSpec(name = "run_decision_analysis",
        description = "Run structured probability/decision analysis locally using Elephant-1.", inputSchemaJson = schema("state" to prop("string", "Situation or facts context"),
        "question" to prop("string", "Yes/No judgment or decision question"), required = listOf("state", "question"))))
    val WorkspaceToolSpecs: List<ParsedToolSpec> = listOf(ParsedToolSpec(name = "list_files", description = "List files and directories inside the active sandboxed project workspace.",
        inputSchemaJson = schema("path" to prop("string", "Optional relative subdirectory inside workspace (default root)"),
        "recursive" to prop("boolean", "List recursively (default false)"), "max_entries" to prop("integer", "Max entries to return (default 200)"))), ParsedToolSpec(name = "read_file",
        description = "Read UTF-8 text lines from a file inside the active sandboxed workspace.", inputSchemaJson = schema(
        "path" to prop("string", "Relative file path inside workspace"), "start_line" to prop("integer", "1-based start line (default 1)"),
        "end_line" to prop("integer", "1-based inclusive end line (default 200)"), required = listOf("path"))), ParsedToolSpec(name = "write_file",
        description = "Create or overwrite a UTF-8 file (code, HTML, SVG, Markdown, JSON) inside the active sandboxed workspace.", inputSchemaJson = schema(
        "path" to prop("string", "Relative file path inside workspace"), "content" to prop("string", "Full UTF-8 file contents"),
        "overwrite" to prop("boolean", "Overwrite existing file (default true)"), required = listOf("path", "content"))), ParsedToolSpec(name = "edit_file",
        description = "Replace exact matching text inside an existing workspace file and return a compact unified diff.", inputSchemaJson = schema(
        "path" to prop("string", "Relative file path inside workspace"), "target" to prop("string", "Exact existing text to replace"),
        "replacement" to prop("string", "Replacement text"), "replace_all" to prop("boolean", "Replace all occurrences (default false)"),
        required = listOf("path", "target", "replacement"))), ParsedToolSpec(name = "grep_search", description = "Search text or regex across files inside the active sandboxed workspace.", inputSchemaJson = schema(
        "pattern" to prop("string", "Search string or regular expression"), "path" to prop("string", "Optional relative file or subdirectory to search"),
        "is_regex" to prop("boolean", "Treat pattern as regular expression (default false)"), "case_sensitive" to prop("boolean", "Case-sensitive search (default true)"),
        required = listOf("pattern"))), ParsedToolSpec(name = "delete_file", description = "Delete a file or directory inside the active sandboxed workspace (destructive).",
        inputSchemaJson = schema("path" to prop("string", "Relative file or directory path inside workspace"), required = listOf("path"))),
        ParsedToolSpec(name = "workspace_plan", description = "Read, update, or clear the structured multi-step coding plan (.bako_plan.json) inside the active workspace.",
            inputSchemaJson = schema(
                "action" to prop("string", "read, set, or clear"),
                "steps" to JSONObject().put("type", "array").put("description", "Ordered list of {title, status(pending|in_progress|done|blocked)} steps when action=set"),
                required = listOf("action")
            )),
        ParsedToolSpec(name = "workspace_symbols", description = "Extract top-level classes, functions, methods, or Markdown headings from a workspace file without reading the entire file.",
            inputSchemaJson = schema("path" to prop("string", "Relative file path inside workspace"), required = listOf("path"))),
        ParsedToolSpec(name = "workspace_check", description = "Run deterministic static syntax and structural checks (JSON parsing, balanced braces/parens, XML/HTML/SVG tag balance) on a workspace file.",
            inputSchemaJson = schema("path" to prop("string", "Relative file path inside workspace"), required = listOf("path"))),
        ParsedToolSpec(name = "remote_coding_exec", description = "Delegate a heavy build/test/coding command to the user's configured workstation coding agent (dsh / codex app-server / pi RPC / MCP) over HTTPS, LAN, or Tailscale (requires user approval).",
            inputSchemaJson = schema(
                "prompt" to prop("string", "Clear coding or verification instruction for the remote workstation agent"),
                "cwd" to prop("string", "Optional working directory override on the workstation"),
                required = listOf("prompt")
            )))
    val GuiToolSpecs: List<ParsedToolSpec> = listOf(
        ParsedToolSpec(
            name = "gui_inspect_screen",
            description = "Read a non-sensitive active Android screen after user approval (on-device only). Sensitive or unverified screens are blocked in full. Requires opt-in Accessibility Service and explicit resume.",
            inputSchemaJson = schema("max_nodes" to prop("integer", "Maximum UI nodes to return (10..120, default 70)"))
        ),
        ParsedToolSpec(
            name = "gui_tap",
            description = "Tap a UI element by node_id from gui_inspect_screen or by screen coordinates (x, y). Always requires user confirmation.",
            inputSchemaJson = schema(
                "node_id" to prop("integer", "Optional node ID from the latest gui_inspect_screen snapshot"),
                "x" to prop("integer", "Screen X coordinate in pixels when node_id is omitted"),
                "y" to prop("integer", "Screen Y coordinate in pixels when node_id is omitted")
            )
        ),
        ParsedToolSpec(
            name = "gui_input_text",
            description = "Type non-sensitive text into an editable field (by node_id or current focus). Password fields are strictly blocked. Requires user confirmation.",
            inputSchemaJson = schema(
                "text" to prop("string", "Text to enter"),
                "node_id" to prop("integer", "Optional editable node ID from gui_inspect_screen"),
                required = listOf("text")
            )
        ),
        ParsedToolSpec(
            name = "gui_navigate",
            description = "Perform a global Android navigation action (back, home, recents), scroll gesture (scroll_up, scroll_down, scroll_left, scroll_right), or launch an installed app (launch_app). Requires user confirmation.",
            inputSchemaJson = schema(
                "action" to prop("string", "back, home, recents, scroll_up, scroll_down, scroll_left, scroll_right, or launch_app"),
                "app" to prop("string", "App name or package name when action=launch_app"),
                required = listOf("action")
            )
        )
    )
    val AppControlToolSpecs: List<ParsedToolSpec> = listOf(
        ParsedToolSpec(
            name = "inspect_app_settings",
            description = "Inspect Bako's current configuration (compute backends, KV precision, context length, threads, OCR backend, mirror source, theme, and hardware capabilities).",
            inputSchemaJson = JSONObject().put("type", "object").put("properties", JSONObject())
        ),
        ParsedToolSpec(
            name = "update_app_settings",
            description = "Update Bako app settings directly (theme_mode, gguf_backend, gguf_kv_precision, ocr_backend, context_tokens, max_new_tokens, threads, temperature, thermal_profile, hub_mirror, speech_use_vulkan).",
            inputSchemaJson = schema(
                "theme_mode" to prop("string", "system, light, or dark"),
                "gguf_backend" to prop("string", "auto, cpu, vulkan, opencl, hexagon, or hetero"),
                "gguf_kv_precision" to prop("string", "Fp16, Q8_0, or Q4_0"),
                "ocr_backend" to prop("string", "auto, cpu, vulkan, or opencl"),
                "context_tokens" to prop("integer", "Context window tokens (512..1048576)"),
                "max_new_tokens" to prop("integer", "Max output tokens (128..65536)"),
                "threads" to prop("integer", "CPU threads (2..10)"),
                "temperature" to prop("number", "Sampling temperature (0.0..1.5)"),
                "thermal_profile" to prop("string", "eco, balanced, or performance"),
                "hub_mirror" to prop("string", "official or hf_mirror"),
                "speech_use_vulkan" to prop("boolean", "Enable Vulkan GPU for TTS")
            )
        ),
        ParsedToolSpec(
            name = "list_downloadable_models",
            description = "List curated built-in models (LLM, image, TTS, ASR, OCR, music, video, decision) with installation status and size.",
            inputSchemaJson = JSONObject().put("type", "object").put("properties", JSONObject())
        ),
        ParsedToolSpec(
            name = "download_model",
            description = "Start a verified background download for a curated built-in model by model_id (requires user confirmation).",
            inputSchemaJson = schema("model_id" to prop("string", "Built-in model ID from list_downloadable_models, e.g. nanbeige4.3-3b, qwen_image21, ming3_tts, paddleocr_vl"), required = listOf("model_id"))
        ),
        ParsedToolSpec(
            name = "prepare_diagnostics_report",
            description = "Generate a strictly redacted local diagnostics summary and .zip bundle (hardware, backend, recent crash/LMK exit reason, redacted logcat; excludes prompts/keys/serials) for user review before submitting feedback.",
            inputSchemaJson = schema(
                "error_summary" to prop("string", "Short description of the error or failure"),
                "category" to prop("string", "Category tag: chat, ocr, image, speech, music, video, or runtime")
            )
        )
    )
    val AllToolSpecs: List<ParsedToolSpec> = MultimodalToolSpecs + WorkspaceToolSpecs
    fun allToolSpecs(
        includeWorkspace: Boolean = true,
        includeAppControl: Boolean = false,
        includeGui: Boolean = BuildConfig.ENABLE_GUI_AUTOMATION
    ): List<ParsedToolSpec> = buildList {
        addAll(MultimodalToolSpecs)
        if (includeWorkspace) addAll(WorkspaceToolSpecs)
        if (includeAppControl) addAll(AppControlToolSpecs)
        if (includeGui && BuildConfig.ENABLE_GUI_AUTOMATION) addAll(GuiToolSpecs)
    }
    val AllowedToolNames: Set<String> = (AllToolSpecs + AppControlToolSpecs + if (BuildConfig.ENABLE_GUI_AUTOMATION) GuiToolSpecs else emptyList()).map { it.name }.toSet()
    val ApprovalRequiredTools: Set<String> = setOf(
        "delete_file", "generate_video", "compose_music", "download_model",
        "remote_coding_exec", "gui_inspect_screen", "gui_tap", "gui_input_text", "gui_navigate"
    )
    fun requiresApproval(toolName: String): Boolean = toolName in ApprovalRequiredTools
    fun isGuiTool(toolName: String): Boolean = GuiToolSpecs.any { it.name == toolName }
    fun categoryOf(toolName: String): AgentToolCategory = when (toolName) {
        "search_knowledge_base" -> AgentToolCategory.Knowledge; "run_decision_analysis" -> AgentToolCategory.Decision
        "list_files", "read_file", "write_file", "edit_file", "grep_search", "delete_file",
        "workspace_plan", "workspace_symbols", "workspace_check", "remote_coding_exec" -> AgentToolCategory.Workspace
        "inspect_app_settings", "update_app_settings", "list_downloadable_models", "download_model", "prepare_diagnostics_report" -> AgentToolCategory.AppControl
        "gui_inspect_screen", "gui_tap", "gui_input_text", "gui_navigate" -> AgentToolCategory.GuiAutomation
        else -> AgentToolCategory.Multimodal
    }
    suspend fun execute(backend: LocalApiBackend, call: ParsedToolCall, contextImagePath: String?, onProgress: (String) -> Unit = {}, workspaceDir: File? = null,
        restrictPathsToWorkspace: Boolean = false, appController: AgentAppController? = null, guiAuthorized: Boolean = false): AgentToolOutcome {
        if (isGuiTool(call.name) && !guiAuthorized) return AgentToolOutcome("GUI automation requires an approved on-device session.", isError = true)
        val args = call.arguments
        return runCatching {
            when (call.name) {
                "list_local_capabilities" -> {
                    val models = backend.listReadyModels(); val voices = backend.listSavedVoiceProfiles()
                    val summary = buildString {
                        append("Ready local models (${models.size}):\n"); models.forEach { append("- [${it.modality}] ${it.id} (${it.name})\n") }
                        if (voices.isNotEmpty()) { append("Saved voice clone profiles:\n"); voices.forEach { append("- ${it.name} (id=${it.id})\n") } }
                        if (workspaceDir != null) { append("Active sandboxed workspace: ${workspaceDir.name}\n") }
                    }.trim()
                    AgentToolOutcome(summary)
                }
                "generate_image" -> {
                    val prompt = args.optString("prompt").trim(); require(prompt.isNotEmpty()) { "Missing prompt" }; val w = args.optInt("width", 512)
                    val h = args.optInt("height", 512); val steps = args.optInt("steps", 4); val out = backend.generateImage(prompt, width = w, height = h, steps = steps, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Generated local image successfully (${out.summary}) at ${out.file.absolutePath} using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, prompt.take(36), out.summary))
                }
                "upscale_image" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = resolveReadableLocalFile(path, workspaceDir, restrictPathsToWorkspace, contextImagePath)
                        ?: throw IllegalArgumentException("请先附加一张图片或先生成图片再进行 4× 超分")
                    val out = backend.upscaleImage(file, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Upscaled image 4x locally (${out.summary}) at ${out.file.absolutePath}.", artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, "4× 超分结果", out.summary))
                }
                "remove_background" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = resolveReadableLocalFile(path, workspaceDir, restrictPathsToWorkspace, contextImagePath)
                        ?: throw IllegalArgumentException("请先附加一张图片或先生成图片再进行智能抠图")
                    val out = backend.cutoutImage(file, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Removed background locally into transparent PNG (${out.summary}) at ${out.file.absolutePath}.",
                        artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, "透明抠图结果", out.summary))
                }
                "synthesize_speech" -> {
                    val text = args.optString("text").trim(); require(text.isNotEmpty()) { "Missing speech text" }; val lang = args.optString("language", "auto")
                    val profile = args.optString("voice_profile"); val out = backend.synthesizeSpeech(text = text, language = lang, voiceProfileId = profile, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Synthesized local speech audio (${out.summary}) at ${out.file.absolutePath} using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Audio, out.file.absolutePath, out.mimeType, text.take(28), out.summary))
                }
                "transcribe_audio" -> {
                    val audioPath = args.optString("audio_path").trim(); require(audioPath.isNotEmpty()) { "Missing audio_path" }
                    val file = resolveReadableLocalFile(audioPath, workspaceDir, restrictPathsToWorkspace, fallbackContextPath = null) ?: throw IllegalArgumentException("Audio file not found: $audioPath")
                    val lang = args.optString("language", "auto"); val rec = backend.transcribeAudio(file, language = lang, onProgress = onProgress)
                    AgentToolOutcome(observationText = "ASR (${rec.modelName}, ${String.format(Locale.US, "%.1fs", rec.elapsedSec)}):\n${rec.text.take(4000)}")
                }
                "scan_document_ocr" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }; val file = resolveReadableLocalFile(path, workspaceDir, restrictPathsToWorkspace, contextImagePath) ?: throw IllegalArgumentException("请先在聊天输入框附带需要扫描的文档/表格图片")
                    val mode = OcrTaskMode.fromWire(args.optString("mode", OcrTaskMode.DocumentMarkdown.wire)); val rec = backend.recognizeDocument(file, mode = mode, onProgress = onProgress)
                    AgentToolOutcome(observationText = "OCR (${rec.modelName}, ${String.format(Locale.US, "%.1fs", rec.elapsedSec)}):\n${rec.content.take(4000)}")
                }
                "compose_music" -> {
                    val style = args.optString("style").trim(); require(style.isNotEmpty()) { "Missing music style" }; val lyrics = args.optString("lyrics")
                    val duration = args.optInt("duration_sec", 30); val out = backend.generateMusic(style = style, lyrics = lyrics, durationSec = duration, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Composed local music track (${out.summary}) at ${out.file.absolutePath} using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Audio, out.file.absolutePath, out.mimeType, style.take(28), out.summary))
                }
                "generate_video" -> {
                    val prompt = args.optString("prompt").trim(); require(prompt.isNotEmpty()) { "Missing video prompt" }; val frames = args.optInt("num_frames", 17)
                    val explicitImgPath = args.optString("image_path").trim()
                    val img = if (explicitImgPath.isNotEmpty()) {
                        resolveReadableLocalFile(explicitImgPath, workspaceDir, restrictPathsToWorkspace, contextImagePath)
                    } else {
                        contextImagePath?.let(::File)?.takeIf { it.isFile }
                    }
                    val out = backend.generateVideo(prompt = prompt, inputImageFile = img, numFrames = frames, onProgress = onProgress)
                    AgentToolOutcome(observationText = "Generated local video (${out.summary}) at ${out.file.absolutePath} using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Video, out.file.absolutePath, out.mimeType, prompt.take(28), out.summary))
                }
                "search_knowledge_base" -> {
                    val query = args.optString("query").trim(); require(query.isNotEmpty()) { "Missing query" }; val kb = args.optString("knowledge_base").takeIf { it.isNotBlank() }
                    val topK = args.optInt("top_k", 5); val hits = backend.searchKnowledgeBases(query, kb, topK)
                    if (hits.isEmpty()) {
                        AgentToolOutcome("No matching chunks found in local Knowledge Bases.")
                    } else {
                        val txt = hits.mapIndexed { idx, h -> "[${idx + 1}] ${h.docName} #${h.chunkIndex} (score=${String.format(Locale.US, "%.2f", h.score)}):\n${h.text.take(500)}" }.joinToString("\n\n")
                        AgentToolOutcome(txt)
                    }
                }
                "run_decision_analysis" -> {
                    val stateText = args.optString("state").trim(); val questionText = args.optString("question").trim(); require(stateText.isNotEmpty() && questionText.isNotEmpty()) { "Missing state or question" }
                    val q = DecisionQuestion(id = "q1", kind = DecisionKind.Noul, instructions = questionText, options = listOf(DecisionOption("Yes", "Yes"), DecisionOption("No", "No")))
                    val (modelId, res) = backend.runDecision(stateText, listOf(q)); val ans = res.answers.firstOrNull(); val yesPct = ((ans?.yesProbability ?: 0.5) * 100.0)
                    AgentToolOutcome("Decision model ($modelId): Yes probability = ${String.format(Locale.US, "%.1f%%", yesPct)}")
                }
                "list_files" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.listFiles(workspaceRoot = root, relativePath = args.optString("path"), recursive = args.optBoolean("recursive", false), maxEntries = args.optInt("max_entries", 200))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "read_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.readFile(workspaceRoot = root, relativePath = args.optString("path"), startLine = args.optInt("start_line", 1), endLine = args.optInt("end_line", 200))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "write_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.writeFile(workspaceRoot = root, relativePath = args.optString("path"), content = args.optString("content"), overwrite = args.optBoolean("overwrite", true))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "edit_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.editFile(workspaceRoot = root, relativePath = args.optString("path"), target = args.optString("target"),
                        replacement = args.optString("replacement"), replaceAll = args.optBoolean("replace_all", false))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "grep_search" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.grepSearch(workspaceRoot = root, pattern = args.optString("pattern"), relativePath = args.optString("path"),
                        isRegex = args.optBoolean("is_regex", false), caseSensitive = args.optBoolean("case_sensitive", true))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "delete_file" -> {
                    val root = requireWorkspaceDir(workspaceDir); val res = WorkspaceFileOps.deleteFile(workspaceRoot = root, relativePath = args.optString("path"))
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }
                "workspace_plan" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val out = CodingAgentToolkit.updateOrReadPlan(root, args.optString("action", "read"), args.optJSONArray("steps"))
                    AgentToolOutcome(out)
                }
                "workspace_symbols" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    AgentToolOutcome(CodingAgentToolkit.extractSymbols(root, args.optString("path")))
                }
                "workspace_check" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val report = CodingAgentToolkit.checkWorkspaceFile(root, args.optString("path"))
                    AgentToolOutcome(report, isError = report.startsWith("[FAIL]") || report.startsWith("路径非法") || report.startsWith("文件不存在"))
                }
                "remote_coding_exec" -> {
                    val ctrl = appController ?: return AgentToolOutcome("Remote coding bridge is not enabled for this session.", isError = true)
                    val prompt = args.optString("prompt").trim(); require(prompt.isNotEmpty()) { "Missing prompt" }
                    ctrl.invokeRemoteCodingTask(prompt = prompt, cwd = args.optString("cwd"))
                }
                "gui_inspect_screen" -> {
                    if (!BuildConfig.ENABLE_GUI_AUTOMATION) return AgentToolOutcome("Phone GUI automation is disabled in this distribution flavor.", isError = true)
                    val ctrl = appController ?: return AgentToolOutcome("GUI tools are not enabled for this session.", isError = true)
                    ctrl.guiInspectScreen(args.optInt("max_nodes", 70))
                }
                "gui_tap" -> {
                    if (!BuildConfig.ENABLE_GUI_AUTOMATION) return AgentToolOutcome("Phone GUI automation is disabled in this distribution flavor.", isError = true)
                    val ctrl = appController ?: return AgentToolOutcome("GUI tools are not enabled for this session.", isError = true)
                    val nodeId = args.optInt("node_id", -1)
                    val action = if (nodeId > 0) GuiAction.ClickNode(nodeId) else {
                        val x = args.optInt("x", -1); val y = args.optInt("y", -1)
                        require(x >= 0 && y >= 0) { "Provide either node_id (>0) or screen coordinates (x, y)" }
                        GuiAction.TapPoint(x, y)
                    }
                    ctrl.guiPerformAction(action)
                }
                "gui_input_text" -> {
                    if (!BuildConfig.ENABLE_GUI_AUTOMATION) return AgentToolOutcome("Phone GUI automation is disabled in this distribution flavor.", isError = true)
                    val ctrl = appController ?: return AgentToolOutcome("GUI tools are not enabled for this session.", isError = true)
                    val text = args.optString("text"); require(text.isNotEmpty()) { "Missing text" }
                    val nodeId = args.optInt("node_id", -1).takeIf { it > 0 }
                    ctrl.guiPerformAction(GuiAction.InputText(nodeId, text))
                }
                "gui_navigate" -> {
                    if (!BuildConfig.ENABLE_GUI_AUTOMATION) return AgentToolOutcome("Phone GUI automation is disabled in this distribution flavor.", isError = true)
                    val ctrl = appController ?: return AgentToolOutcome("GUI tools are not enabled for this session.", isError = true)
                    val rawAct = args.optString("action").trim().lowercase(Locale.ROOT)
                    val action: GuiAction = when (rawAct) {
                        "back", "home", "recents" -> GuiAction.GlobalNav(rawAct)
                        "scroll_up" -> GuiAction.Scroll("up")
                        "scroll_down" -> GuiAction.Scroll("down")
                        "scroll_left" -> GuiAction.Scroll("left")
                        "scroll_right" -> GuiAction.Scroll("right")
                        "launch_app" -> {
                            val app = args.optString("app").trim(); require(app.isNotEmpty()) { "Missing app name or package" }
                            GuiAction.LaunchApp(app)
                        }
                        else -> throw IllegalArgumentException("Unsupported gui_navigate action: $rawAct")
                    }
                    ctrl.guiPerformAction(action)
                }
                "inspect_app_settings" -> {
                    val ctrl = appController ?: return AgentToolOutcome("App control tools are not enabled for this session.", isError = true)
                    AgentToolOutcome(ctrl.inspectSettings())
                }
                "update_app_settings" -> {
                    val ctrl = appController ?: return AgentToolOutcome("App control tools are not enabled for this session.", isError = true)
                    ctrl.updateSettings(args)
                }
                "list_downloadable_models" -> {
                    val ctrl = appController ?: return AgentToolOutcome("App control tools are not enabled for this session.", isError = true)
                    AgentToolOutcome(ctrl.listDownloadableModels())
                }
                "download_model" -> {
                    val ctrl = appController ?: return AgentToolOutcome("App control tools are not enabled for this session.", isError = true)
                    val id = args.optString("model_id").trim(); require(id.isNotEmpty()) { "Missing model_id" }
                    ctrl.startModelDownload(id)
                }
                "prepare_diagnostics_report" -> {
                    val ctrl = appController ?: return AgentToolOutcome("App control tools are not enabled for this session.", isError = true)
                    ctrl.prepareDiagnosticsReport(errorSummary = args.optString("error_summary"), category = args.optString("category", "runtime"))
                }
                else -> AgentToolOutcome("Unknown local tool: ${call.name}", isError = true)
            }
        }.getOrElse { err ->
            AgentToolOutcome("Tool '${call.name}' failed: ${err.message ?: err.javaClass.simpleName}", isError = true)
        }
    }
    private fun requireWorkspaceDir(workspaceDir: File?): File = workspaceDir ?: throw IllegalStateException("Workspace tools are not enabled for this session.")
    private fun resolveReadableLocalFile(rawPath: String, workspaceDir: File?, restrictToWorkspace: Boolean = false, fallbackContextPath: String? = null): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (restrictToWorkspace) {
            val root = workspaceDir ?: return null
            val wsFile = runCatching { WorkspaceFileOps.resolveSafe(root, trimmed, allowRoot = false) }.getOrNull() ?: return null
            return wsFile.takeIf { it.isFile }
        }
        val direct = File(trimmed)
        if (direct.isFile) return direct
        if (workspaceDir != null && !trimmed.startsWith("/")) {
            val wsFile = runCatching { WorkspaceFileOps.resolveSafe(workspaceDir, trimmed, allowRoot = false) }.getOrNull()
            if (wsFile != null && wsFile.isFile) return wsFile
        }
        val ctxFile = fallbackContextPath?.takeIf { it.isNotBlank() }?.let(::File)
        if (ctxFile != null && !trimmed.contains('/')) {
            if (ctxFile.isFile && (ctxFile.name == trimmed || trimmed.equals("latest", ignoreCase = true))) return ctxFile
            val sibling = ctxFile.parentFile?.let { File(it, trimmed) }
            if (sibling != null && sibling.isFile) return sibling
        }
        return null
    }
    private fun prop(type: String, description: String): JSONObject = JSONObject().put("type", type).put("description", description)
    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val pObj = JSONObject(); props.forEach { (k, v) -> pObj.put(k, v) }
        return JSONObject().apply {
            put("type", "object"); put("properties", pObj)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
    }
}

sealed interface AgentBrain {
    data class LocalModel(val modelId: String, val contextTokens: Int = 8192, val maxTokens: Int = 4096, val temperature: Float = 0.6f, val topP: Float = 0.9f,
        val thinking: Boolean = true, val reasoningEffort: ReasoningEffort = if (thinking) ReasoningEffort.XHigh else ReasoningEffort.Off) : AgentBrain
    data class ExternalHttps(val profile: ExternalLlmProfile, val apiKey: String, val maxTokens: Int = 4096, val temperature: Float = 0.5f, val reasoningEffort: ReasoningEffort = ReasoningEffort.XHigh) : AgentBrain
}

data class AgentRunResult(val finalText: String, val traces: List<AgentToolTrace>, val artifacts: List<AgentArtifact>, val totalInputTokens: Int, val totalOutputTokens: Int, val reasoning: String = "",
    val timeline: List<AgentTimelineEntry> = emptyList(), val usage: LlmUsage? = null)

/**
 * Multi-step Code + Multimodal Agent Harness orchestrating all 8 local Bako modalities,
 * sandboxed project workspace code tools, open-standard `SKILL.md` workflows, and optional
 * external Streamable HTTP MCP servers via either an on-device LLM or an HTTPS cloud brain.
 */
class OmniAgentHarness(
    private val backend: LocalApiBackend,
    private val streamingExternalInvoker: suspend (profile: ExternalLlmProfile, apiKey: String, systemPrompt: String, history: List<AgentBrainTurnMessage>, tools: List<ParsedToolSpec>, maxTokens: Int, temperature: Float,
        reasoningEffort: ReasoningEffort, onTextDelta: (String) -> Unit, onReasoningDelta: (String) -> Unit) -> AgentBrainTurnResult = { profile, apiKey, sys, hist, tools, maxTok, temp, effort, onTxt, onReason ->
        ExternalLlmClient.completeTurn(profile = profile, apiKey = apiKey, systemPrompt = sys, history = hist, tools = tools, maxTokens = maxTok, temperature = temp,
            reasoningEffort = effort, onTextDelta = onTxt, onReasoningDelta = onReason, stream = true)
    },
    private val mcpToolInvoker: suspend (ExternalMcpBoundTool, JSONObject) -> AgentToolOutcome = ExternalMcpClient::callTool
) {
    /** Secondary constructor preserving compatibility with existing 7-argument test fakes. */
    constructor(backend: LocalApiBackend, externalTurnInvoker: suspend (profile: ExternalLlmProfile, apiKey: String, systemPrompt: String, history: List<AgentBrainTurnMessage>, tools: List<ParsedToolSpec>,
        maxTokens: Int, temperature: Float) -> AgentBrainTurnResult) : this(backend = backend,
        streamingExternalInvoker = { profile, apiKey, sys, hist, tools, maxTok, temp, _, _, _ -> externalTurnInvoker(profile, apiKey, sys, hist, tools, maxTok, temp) })
    suspend fun run(brain: AgentBrain, systemPrompt: String, conversationTurns: List<Pair<String, String>>, attachedImagePath: String? = null, recentImageArtifactPath: String? = null, maxSteps: Int = MAX_STEPS, workspaceDir: File? = null,
        skills: List<AgentSkillSummary> = emptyList(), externalMcpTools: List<ExternalMcpBoundTool> = emptyList(), appController: AgentAppController? = null, sessionKey: String = "",
        onTracesUpdated: (List<AgentToolTrace>) -> Unit = {}, onArtifactsUpdated: (List<AgentArtifact>) -> Unit = {}, onStreamText: (String) -> Unit = {}, onStreamReasoning: (String) -> Unit = {},
        onTimelineUpdated: (List<AgentTimelineEntry>) -> Unit = {}, onStatusMessage: (String?) -> Unit = {}, onApprovalRequired: (suspend (AgentApprovalRequest) -> Boolean)? = null,
        allowGuiTools: Boolean = false, guiLocalOnly: Boolean = false
        ): AgentRunResult {
        // This flag is supplied only after the conversation has been locked to local compute.
        val guiToolsEnabled = allowGuiTools && BuildConfig.ENABLE_GUI_AUTOMATION && appController != null &&
            brain is AgentBrain.LocalModel && backend !is RemoteBakoClient && onApprovalRequired != null
        val isolated = guiLocalOnly || guiToolsEnabled
        require(!isolated || brain is AgentBrain.LocalModel && backend !is RemoteBakoClient) {
            "本会话仅限本机模型，请新建对话后再使用外部或配对设备。"
        }
        val visibleSkills = if (isolated) emptyList() else skills
        val visibleMcp = if (isolated) emptyList() else externalMcpTools
        val skillMap = visibleSkills.associateBy { it.name }; val mcpMap = visibleMcp.associateBy { it.qualifiedName }
        val skillToolSpec = if (visibleSkills.isNotEmpty()) {
            listOf(ParsedToolSpec(name = "read_skill", description = "Load the full instructions of a discovered SKILL.md workflow by name.", inputSchemaJson = JSONObject()
                .put("type", "object") .put("properties", JSONObject().put("name", JSONObject().put("type", "string").put("description", "Exact skill name"))) .put("required", JSONArray().put("name"))))
        } else emptyList()
        // Do not let a GUI-capable or previously GUI-tainted run write into shared workspaces
        // or send GUI observations through a remote coding, external MCP, or app-control route.
        val allTools = OmniAgentTools.allToolSpecs(
            includeWorkspace = workspaceDir != null && !isolated,
            includeAppControl = appController != null && !isolated,
            includeGui = guiToolsEnabled
        ) + skillToolSpec + visibleMcp.map { it.spec }
        val allowedNames = allTools.map { it.name }.toSet()
        // Local parser can acknowledge attempted blocked routes, but only allowedNames grants
        // execution. Disabled names are never advertised, and their arguments are not echoed.
        val parseNames = if (isolated) allowedNames + OmniAgentTools.AllowedToolNames +
            externalMcpTools.map { it.qualifiedName } + "read_skill" else allowedNames
        val lastUserText = conversationTurns.lastOrNull { it.first == "user" }?.second.orEmpty()
        val harnessSystem = buildString {
            when (brain) {
                is AgentBrain.ExternalHttps -> {
                    append("Active Brain Identity: You are the cloud LLM '${brain.profile.modelName}' (provider: '${brain.profile.name}'), orchestrating local tools on the user's Bako phone. ")
                    append("Any models returned by list_local_capabilities (such as Nanbeige, Qwen, Gemma, YuE2, Wan2.2) are ONLY local worker engines installed on the device — they are NOT your own model identity. If asked which model you are, answer truthfully as '${brain.profile.modelName}'.\n\n")
                }
                is AgentBrain.LocalModel -> {
                    append("Active Brain Identity: You are running locally on-device via Bako (local model_id: '${brain.modelId}').\n\n")
                }
            }
            append(systemPrompt.trim().ifBlank { "You are Bako Agent. Answer in the user's language." })
            append("\n\nYou operate inside Bako's Agent-First on-device harness: decide autonomously whether to answer directly or invoke tools (local multimodal engines: image/upscale/cutout, speech/clone, ASR, OCR, music, video, SQLite RAG, Elephant-1 decision).")
            if (brain is AgentBrain.LocalModel) {
                append("\nDrawing trigger rule: Whenever the user provides a visual scene/character description, drawing prompt, or asks to draw/paint/generate an image, immediately call generate_image with a clean visual prompt instead of long reasoning or text-only replies.")
            }
            append("\nOutput discipline: Be direct and concise. Never output raw <tool_call>/<function>/<parameter> tags outside actual tool calls. Never repeat internal file paths (/data/...) or add filler tips/outros. When a tool has already produced an image/audio/video card, keep your final reply under 20 characters (or simply confirm completion).")
            if (appController != null && !isolated) {
                append("\nApp self-control tools are enabled: you can inspect/update Bako settings (inspect_app_settings, update_app_settings), inspect/queue verified model downloads (list_downloadable_models, download_model), and prepare privacy-safe redacted diagnostics (prepare_diagnostics_report) when troubleshooting errors.")
            }
            if (workspaceDir != null && !isolated) {
                append("\nActive sandboxed code workspace: '${workspaceDir.name}'. Use list_files, read_file, write_file, edit_file, grep_search, delete_file, workspace_plan, workspace_symbols, and workspace_check to plan, edit, and verify code/HTML/SVG/JS strictly inside this workspace; use remote_coding_exec when the user asks to run tasks on their paired workstation coding agent.")
            }
            if (guiToolsEnabled) {
                append("\nOptional Android GUI tools are available only on device after explicit service resume and user approval for each read or action. Inspect again before each action; sensitive and unverifiable screens are blocked entirely, even if requested. Respect emergency stop.")
            }
            if (visibleSkills.isNotEmpty()) { append(AgentSkillLoader.buildPromptIndex(visibleSkills)) }
            if (visibleMcp.isNotEmpty()) { append("\nExternal MCP tools connected: ").append(visibleMcp.joinToString(", ") { it.qualifiedName }).append('.') }
            val effectiveContextImg = attachedImagePath?.takeIf { it.isNotBlank() } ?: recentImageArtifactPath?.takeIf { it.isNotBlank() }
            if (!effectiveContextImg.isNullOrBlank()) { append("\nNote: An active local image is available in this conversation context (${File(effectiveContextImg).name} at $effectiveContextImg); image tools (upscale_image, remove_background, scan_document_ocr, generate_video) can operate on it directly without needing a file path.") }
        }
        val filteredTurns = conversationTurns.filter { it.first == "user" || it.first == "assistant" }; val lastUserIdx = filteredTurns.indexOfLast { it.first == "user" }
        val history = filteredTurns.mapIndexed { idx, pair -> AgentBrainTurnMessage(role = pair.first, text = pair.second, imagePath = if (idx == lastUserIdx) attachedImagePath else null) }.toMutableList()
        val traces = mutableListOf<AgentToolTrace>(); val artifacts = mutableListOf<AgentArtifact>(); val timeline = mutableListOf<AgentTimelineEntry>()
        var localUsage: LlmUsage? = null
        var latestImagePath = attachedImagePath?.takeIf { it.isNotBlank() } ?: recentImageArtifactPath?.takeIf { it.isNotBlank() }; var totalIn = 0; var totalOut = 0
        var finalText = ""; val allReasoning = StringBuilder(); var evictedLocalLlmLastStep = false
        for (step in 0 until maxSteps.coerceIn(1, MAX_STEPS)) {
            val stepTools = AgentToolRouter.selectToolsForTurn(
                allTools = allTools,
                isLocalBrain = brain is AgentBrain.LocalModel,
                userText = lastUserText,
                hasAttachedImage = !latestImagePath.isNullOrBlank(),
                stepIndex = step,
                externalMcpNames = mcpMap.keys
            )
            if (brain is AgentBrain.LocalModel && evictedLocalLlmLastStep) {
                onStatusMessage("正在重载本地对话模型并恢复 KV 上下文…")
                evictedLocalLlmLastStep = false
            }
            val stepText = StringBuilder(); val stepReason = StringBuilder(); val reasonPrefix = if (allReasoning.isNotEmpty()) allReasoning.toString() + "\n\n" else ""
            var stepReasonTimelineIdx: Int? = null
            var stepTextTimelineIdx: Int? = null
            fun upsertStepReasoning(raw: String) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                val idx = stepReasonTimelineIdx
                if (idx == null) {
                    stepReasonTimelineIdx = timeline.size
                    timeline += AgentTimelineEntry(id = "step_${step}_reasoning", kind = AgentTimelineKind.Reasoning, text = trimmed)
                } else {
                    timeline[idx] = timeline[idx].copy(text = trimmed)
                }
                onTimelineUpdated(timeline.toList())
            }
            fun upsertStepText(raw: String) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                val idx = stepTextTimelineIdx
                if (idx == null) {
                    stepTextTimelineIdx = timeline.size
                    timeline += AgentTimelineEntry(id = "step_${step}_text", kind = AgentTimelineKind.Text, text = trimmed)
                } else {
                    timeline[idx] = timeline[idx].copy(text = trimmed)
                }
                onTimelineUpdated(timeline.toList())
            }
            val turnRes: AgentBrainTurnResult = when (brain) {
                is AgentBrain.ExternalHttps -> streamingExternalInvoker(brain.profile, brain.apiKey, harnessSystem, history, stepTools, brain.maxTokens, brain.temperature, brain.reasoningEffort,
                    { delta -> stepText.append(delta); val live = stepText.toString(); onStreamText(live); upsertStepText(live) },
                    { rDelta -> stepReason.append(rDelta); val liveReason = stepReason.toString(); onStreamReasoning((reasonPrefix + liveReason).trim()); upsertStepReasoning(liveReason) })
                is AgentBrain.LocalModel -> {
                    val promptWithTools = LocalApiProtocol.buildSystemPromptWithTools(harnessSystem, stepTools)
                    val flatMessages = buildList {
                        add("system" to promptWithTools)
                        history.forEach { m ->
                            when (m.role) {
                                "tool" -> add("user" to "[Tool Result (${m.toolName})]\n${m.text}")
                                else -> add(m.role to m.text)
                            }
                        }
                    }
                    val rawStream = StringBuilder()
                    val effectiveEffort = if (brain.reasoningEffort != ReasoningEffort.Off) {
                        brain.reasoningEffort
                    } else if (brain.thinking) {
                        ReasoningEffort.XHigh
                    } else ReasoningEffort.Off
                    val stepMaxTokens = if (step > 0 && artifacts.isNotEmpty() && !asksForLongFormReply(lastUserText)) {
                        minOf(brain.maxTokens, 512)
                    } else brain.maxTokens
                    val out = backend.chatCompletionWithSession(
                        sessionKey = if (sessionKey.isNotBlank()) "agent-$sessionKey" else "",
                        requestedModelId = brain.modelId,
                        messages = flatMessages,
                        imagePaths = if (step == 0 && !attachedImagePath.isNullOrBlank()) listOf(attachedImagePath) else emptyList(),
                        maxTokens = stepMaxTokens,
                        contextTokens = brain.contextTokens,
                        temperature = brain.temperature,
                        topP = brain.topP,
                        thinking = effectiveEffort.isEnabled,
                        reasoningEffort = effectiveEffort,
                        thinkingBudgetTokens = 0,
                        onDelta = { delta ->
                            onStatusMessage(null)
                            rawStream.append(delta); val (cLive, rLive) = splitReasoning(rawStream.toString(), effectiveEffort.isEnabled)
                            if (rLive.isNotBlank()) { onStreamReasoning((reasonPrefix + rLive).trim()); upsertStepReasoning(rLive) }
                            val cleanProse = sanitizeStreamingProse(cLive)
                            if (cleanProse.isNotEmpty()) { onStreamText(cleanProse); upsertStepText(cleanProse) }
                            true
                        }
                    )
                    val stepUsage = out.localUsage ?: LlmUsage(out.promptTokens, out.completionTokens,
                        prefillUs = out.prefillMs * 1000L, decodeUs = out.decodeMs * 1000L, estimated = true)
                    localUsage = localUsage?.plus(stepUsage) ?: stepUsage
                    val (prose, calls) = LocalApiProtocol.extractToolCalls(out.text, parseNames)
                    AgentBrainTurnResult(text = prose, toolCalls = calls, inputTokens = out.promptTokens, outputTokens = out.completionTokens, reasoning = out.reasoning)
                }
            }
            totalIn += turnRes.inputTokens; totalOut += turnRes.outputTokens
            if (turnRes.reasoning.isNotBlank()) {
                val trimmedReason = turnRes.reasoning.trim()
                if (allReasoning.isNotEmpty()) allReasoning.append("\n\n")
                allReasoning.append(trimmedReason); onStreamReasoning(allReasoning.toString())
                upsertStepReasoning(trimmedReason)
            }
            if (turnRes.toolCalls.isEmpty()) {
                finalText = turnRes.text.ifBlank { artifacts.joinToString("\n") { "${it.label}：${it.summary.ifBlank { "已完成" }}" } }
                onStreamText(finalText); upsertStepText(finalText); break
            }
            if (turnRes.text.isNotBlank()) {
                onStreamText(turnRes.text); upsertStepText(turnRes.text)
            } else {
                stepTextTimelineIdx?.let { idx ->
                    if (idx in timeline.indices) {
                        timeline.removeAt(idx)
                        stepTextTimelineIdx = null
                        onTimelineUpdated(timeline.toList())
                    }
                }
            }
            history += AgentBrainTurnMessage(role = "assistant", text = turnRes.text, toolCalls = turnRes.toolCalls, reasoning = turnRes.reasoning, thinkingSignature = turnRes.thinkingSignature)
            val stepMediaArtifacts = mutableListOf<AgentArtifact>()
            var stepHadToolError = false
            for (tc in turnRes.toolCalls) {
                val argSummary = if (isolated && tc.name !in allowedNames) "" else summarizeToolArgs(tc.name, tc.arguments); val traceIdx = traces.size
                val timelineEntryId = "step_${step}_tool_${traceIdx}_${tc.name}"
                fun syncToolTrace(updated: AgentToolTrace, tlIdx: Int) {
                    traces[traceIdx] = updated
                    timeline[tlIdx] = timeline[tlIdx].copy(trace = updated)
                    onTracesUpdated(traces.toList())
                    onTimelineUpdated(timeline.toList())
                }
                val initialTrace = if (OmniAgentTools.requiresApproval(tc.name) && onApprovalRequired != null) {
                    AgentToolTrace(tc.name, argSummary, status = "running", resultSummary = "等待用户确认…")
                } else {
                    AgentToolTrace(tc.name, argSummary, status = "running", resultSummary = "执行中…")
                }
                traces += initialTrace
                val tlIdx = timeline.size
                timeline += AgentTimelineEntry(id = timelineEntryId, kind = AgentTimelineKind.ToolCall, trace = initialTrace)
                onTracesUpdated(traces.toList()); onTimelineUpdated(timeline.toList())
                if (isolated && tc.name !in allowedNames) {
                    stepHadToolError = true
                    syncToolTrace(traces[traceIdx].copy(status = "denied", resultSummary = "本机隐私会话已禁用该工具"), tlIdx)
                    history += AgentBrainTurnMessage(role = "tool", text = "Tool denied in this local-only privacy session.",
                        toolCallId = tc.id, toolName = tc.name, isError = true)
                    continue
                }
                if (OmniAgentTools.isGuiTool(tc.name) && !guiToolsEnabled) {
                    stepHadToolError = true
                    syncToolTrace(traces[traceIdx].copy(status = "denied", resultSummary = "GUI 操控仅限经用户批准的本机模型会话"), tlIdx)
                    history += AgentBrainTurnMessage(role = "tool", text = "GUI automation is unavailable: it requires a user-approved, on-device model session.",
                        toolCallId = tc.id, toolName = tc.name, isError = true)
                    continue
                }
                if (OmniAgentTools.requiresApproval(tc.name) && onApprovalRequired != null) {
                    val riskSummary = when (tc.name) {
                        "delete_file" -> "将删除工作区文件：${tc.arguments.optString("path")}"
                        "download_model" -> "将在后台下载并校验模型：${tc.arguments.optString("model_id")}"
                        "remote_coding_exec" -> "将向远程编码工作站发送指令：${tc.arguments.optString("prompt").take(80)}"
                        "gui_inspect_screen" -> "将读取当前非敏感界面的结构化内容，并仅交给本机模型；敏感或无法验证的界面不会被读取或操控"
                        "gui_tap" -> "将执行手机屏幕点击操作（${if (tc.arguments.optInt("node_id", -1) > 0) "节点 #${tc.arguments.optInt("node_id")}" else "坐标 ${tc.arguments.optInt("x")},${tc.arguments.optInt("y")}"}）"
                        "gui_input_text" -> "将向当前界面输入框写入文本（${tc.arguments.optString("text").take(40)}）"
                        "gui_navigate" -> "将执行系统导航/滑动/启动应用：${tc.arguments.optString("action")} ${tc.arguments.optString("app")}".trim()
                        "generate_video" -> "本地 Wan2.2 视频生成耗时数分钟且占用较高内存"; "compose_music" -> "本地 YuE2 音乐生成耗时数分钟且占用较高内存"; else -> "高敏感/高耗时本地操作需要确认"
                    }
                    val approved = onApprovalRequired(AgentApprovalRequest(id = tc.id, toolName = tc.name, argumentsSummary = argSummary, riskSummary = riskSummary))
                    if (!approved) {
                        stepHadToolError = true
                        syncToolTrace(traces[traceIdx].copy(status = "denied", resultSummary = "用户已取消执行"), tlIdx)
                        history += AgentBrainTurnMessage(role = "tool", text = "User declined executing '${tc.name}' ($argSummary). Do not retry without explicit instruction.",
                            toolCallId = tc.id, toolName = tc.name, isError = true)
                        continue
                    }
                    syncToolTrace(traces[traceIdx].copy(resultSummary = "执行中…"), tlIdx)
                }
                val t0 = System.currentTimeMillis()
                if (brain is AgentBrain.LocalModel && tc.name in AgentToolRouter.HEAVY_EVICTING_TOOLS) {
                    evictedLocalLlmLastStep = true
                    onStatusMessage("已保存对话 KV 缓存，释放内存运行 ${AgentToolRouter.toolDisplayLabel(tc.name)}…")
                }
                val outcome = when {
                    tc.name == "read_skill" -> {
                        val skName = tc.arguments.optString("name").trim(); val found = skillMap[skName]
                        if (found != null) {
                            AgentToolOutcome("# SKILL: ${found.name}\n\n${found.body}")
                        } else { AgentToolOutcome("Skill '$skName' not found. Available: ${skillMap.keys.joinToString()}", isError = true) }
                    }
                    mcpMap.containsKey(tc.name) -> mcpToolInvoker(mcpMap.getValue(tc.name), tc.arguments)
                    else -> OmniAgentTools.execute(
                        backend = backend,
                        call = tc,
                        contextImagePath = if (tc.name == "generate_video") attachedImagePath?.takeIf { it.isNotBlank() } else latestImagePath,
                        onProgress = { stage -> syncToolTrace(traces[traceIdx].copy(resultSummary = stage.take(120)), tlIdx) },
                        workspaceDir = workspaceDir.takeUnless { isolated },
                        appController = appController,
                        guiAuthorized = guiToolsEnabled && OmniAgentTools.isGuiTool(tc.name)
                    )
                }
                val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                if (outcome.isError) stepHadToolError = true
                syncToolTrace(traces[traceIdx].copy(status = if (outcome.isError) "error" else "success",
                    resultSummary = outcome.artifact?.summary?.ifBlank { outcome.observationText.take(140) } ?: outcome.observationText.take(140), elapsedMs = elapsed, diff = outcome.diff), tlIdx)
                outcome.artifact?.let { art ->
                    artifacts += art
                    if (art.kind == AgentArtifactKind.Image || art.kind == AgentArtifactKind.Audio || art.kind == AgentArtifactKind.Video) {
                        stepMediaArtifacts += art
                    }
                    if (art.kind == AgentArtifactKind.Image) latestImagePath = art.filePath
                    onArtifactsUpdated(artifacts.toList())
                }
                history += AgentBrainTurnMessage(role = "tool", text = outcome.observationText, toolCallId = tc.id, toolName = tc.name, isError = outcome.isError)
            }
            // Direct deliverable fast-path for local brains: when the user asked for a single image/audio/video
            // deliverable and it succeeded, deliver the inline media card immediately without spending 20-60s
            // reloading the local LLM weights just to write verbose filler.
            if (brain is AgentBrain.LocalModel &&
                !stepHadToolError &&
                shouldShortCircuitMediaDelivery(lastUserText, turnRes.toolCalls.map { it.name }, stepMediaArtifacts)
            ) {
                stepTextTimelineIdx?.let { idx ->
                    if (idx in timeline.indices) {
                        timeline.removeAt(idx)
                        onTimelineUpdated(timeline.toList())
                    }
                }
                finalText = ""
                onStreamText("")
                break
            }
            if (step == maxSteps - 1) {
                finalText = buildString {
                    if (turnRes.text.isNotBlank()) append(turnRes.text).append("\n\n")
                    append(artifacts.joinToString("\n") { "- ${it.label}：${it.summary.ifBlank { "已生成" }}" })
                }.trim()
                onStreamText(finalText); upsertStepText(finalText)
            }
        }
        onStatusMessage(null)
        return AgentRunResult(finalText = finalText, traces = traces.toList(), artifacts = artifacts.toList(), totalInputTokens = totalIn, totalOutputTokens = totalOut,
            reasoning = allReasoning.toString().trim(), timeline = timeline.toList(), usage = localUsage)
    }
    private fun summarizeToolArgs(name: String, args: JSONObject): String = when (name) {
        "read_file", "write_file", "edit_file", "delete_file", "list_files", "workspace_symbols", "workspace_check" -> args.optString("path").ifBlank { "." }
        "workspace_plan" -> args.optString("action", "read")
        "remote_coding_exec" -> args.optString("prompt").take(100)
        "gui_inspect_screen" -> "max=${args.optInt("max_nodes", 70)}"
        "gui_tap" -> if (args.optInt("node_id", -1) > 0) "node #${args.optInt("node_id")}" else "(${args.optInt("x")}, ${args.optInt("y")})"
        "gui_input_text" -> args.optString("text").take(60)
        "gui_navigate" -> listOf(args.optString("action"), args.optString("app")).filter { it.isNotBlank() }.joinToString(" ")
        "grep_search" -> args.optString("pattern").take(80); "generate_image", "generate_video" -> args.optString("prompt").take(100)
        "compose_music" -> args.optString("style").take(100); "synthesize_speech" -> args.optString("text").take(80)
        "download_model" -> args.optString("model_id").take(80); else -> args.toString().take(140)
    }
    companion object {
        const val MAX_STEPS = 10
        internal val DIRECT_DELIVERY_MEDIA_TOOLS: Set<String> = setOf(
            "generate_image", "upscale_image", "remove_background",
            "synthesize_speech", "compose_music", "generate_video"
        )
        private val STREAM_CUTOFF_MARKERS = listOf("<tool_call", "<function=", "<parameter=", "</tool_call", "</function", "</parameter")
        private val BARE_FUNCTION_REGEX = Regex("(?i)(?:^|[\\s\\n])function=[A-Za-z0-9_.-]*")
        private val CHAINED_TASK_CUES = listOf(
            "然后", "接着", "再把", "再去", "再调用", "并且", "同时", "依次", "分别", "第一步", "第二步",
            "1)", "2)", "①", "②", "转写", "核对", "识别", "ocr", "transcribe", "决策", "诊断", "设置", "下载",
            "and then", "after that", "then "
        )
        private val LONG_FORM_CUES = listOf("html", "svg", "代码", "脚本", "文章", "报告", "详细", "表格", "方案")

        internal fun sanitizeStreamingProse(raw: String): String {
            var cut = raw.length
            for (marker in STREAM_CUTOFF_MARKERS) {
                val idx = raw.indexOf(marker, ignoreCase = true)
                if (idx in 0 until cut) cut = idx
            }
            BARE_FUNCTION_REGEX.find(raw)?.let { m ->
                if (m.range.first < cut) cut = m.range.first
            }
            return stripTrailingToolTagPrefix(raw.substring(0, cut)).trim()
        }

        internal fun stripTrailingToolTagPrefix(text: String): String {
            val lastLt = text.lastIndexOf('<')
            if (lastLt >= 0) {
                val tail = text.substring(lastLt).lowercase(Locale.ROOT)
                if ("<tool_call>".startsWith(tail) || "<function=".startsWith(tail) || "<parameter=".startsWith(tail) ||
                    "</tool_call>".startsWith(tail) || "</function>".startsWith(tail) || "</parameter>".startsWith(tail)
                ) {
                    return text.substring(0, lastLt)
                }
            }
            val lastWs = text.lastIndexOfAny(charArrayOf(' ', '\n', '\r', '\t'))
            val tailWord = text.substring(lastWs + 1).lowercase(Locale.ROOT)
            if (tailWord.length >= 4 && "function=".startsWith(tailWord)) {
                return text.substring(0, (lastWs + 1).coerceAtLeast(0))
            }
            return text
        }

        internal fun shouldShortCircuitMediaDelivery(
            userText: String,
            executedTools: List<String>,
            producedMediaArtifacts: List<AgentArtifact>
        ): Boolean {
            if (executedTools.isEmpty() || producedMediaArtifacts.isEmpty()) return false
            if (!executedTools.all { it in DIRECT_DELIVERY_MEDIA_TOOLS }) return false
            val low = userText.lowercase(Locale.ROOT)
            if (CHAINED_TASK_CUES.any { low.contains(it) }) return false
            return true
        }

        private fun asksForLongFormReply(userText: String): Boolean {
            val low = userText.lowercase(Locale.ROOT)
            return LONG_FORM_CUES.any { low.contains(it) }
        }
    }
}
