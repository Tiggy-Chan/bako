package com.tiggy.bako.agent

import com.tiggy.bako.api.LocalApiProtocol
import com.tiggy.bako.api.ParsedToolCall
import com.tiggy.bako.api.ParsedToolSpec
import com.tiggy.bako.data.DecisionKind
import com.tiggy.bako.data.DecisionOption
import com.tiggy.bako.data.DecisionQuestion
import com.tiggy.bako.data.OcrTaskMode
import com.tiggy.bako.data.splitReasoning
import com.tiggy.bako.engine.LocalApiBackend
import com.tiggy.bako.engine.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

enum class AgentArtifactKind(val wire: String) {
    Image("image"),
    Audio("audio"),
    Video("video"),
    Document("document");

    companion object {
        fun fromWire(raw: String?): AgentArtifactKind =
            entries.firstOrNull { it.wire.equals(raw, ignoreCase = true) } ?: Document
    }
}

data class AgentArtifact(
    val kind: AgentArtifactKind,
    val filePath: String,
    val mimeType: String,
    val label: String,
    val summary: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("kind", kind.wire)
        put("filePath", filePath)
        put("mimeType", mimeType)
        put("label", label)
        if (summary.isNotBlank()) put("summary", summary)
    }

    companion object {
        fun fromJson(o: JSONObject): AgentArtifact? {
            val path = o.optString("filePath").trim()
            if (path.isEmpty()) return null
            return AgentArtifact(
                kind = AgentArtifactKind.fromWire(o.optString("kind")),
                filePath = path,
                mimeType = o.optString("mimeType", "application/octet-stream"),
                label = o.optString("label", File(path).name),
                summary = o.optString("summary")
            )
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
        put("toolName", toolName)
        put("argumentsSummary", argumentsSummary.take(400))
        put("status", status)
        put("resultSummary", resultSummary.take(600))
        put("elapsedMs", elapsedMs)
        if (diff.isNotBlank()) put("diff", diff.take(4000))
    }

    companion object {
        fun fromJson(o: JSONObject): AgentToolTrace = AgentToolTrace(
            toolName = o.optString("toolName"),
            argumentsSummary = o.optString("argumentsSummary"),
            status = o.optString("status", "success"),
            resultSummary = o.optString("resultSummary"),
            elapsedMs = o.optLong("elapsedMs", 0L),
            diff = o.optString("diff")
        )
    }
}

data class AgentApprovalRequest(
    val id: String,
    val toolName: String,
    val argumentsSummary: String,
    val riskSummary: String
)

data class AgentToolOutcome(
    val observationText: String,
    val artifact: AgentArtifact? = null,
    val isError: Boolean = false,
    val diff: String = ""
)

enum class AgentToolCategory {
    Multimodal,
    Knowledge,
    Decision,
    Workspace
}

/**
 * Unified Registry & local executor exposing all 8 Bako on-device modalities + RAG + Decision
 * + sandboxed Code Workspace tools. Shared by both the in-app [OmniAgentHarness] and the
 * Streamable HTTP MCP Server (`POST /mcp`).
 */
object OmniAgentTools {
    val MultimodalToolSpecs: List<ParsedToolSpec> = listOf(
        ParsedToolSpec(
            name = "list_local_capabilities",
            description = "Inspect which local AI models, modalities, and saved voice profiles are currently ready on this device.",
            inputSchemaJson = JSONObject().put("type", "object").put("properties", JSONObject())
        ),
        ParsedToolSpec(
            name = "generate_image",
            description = "Generate an image locally on the device using installed diffusion models (MOSS / Qwen-Image / SD / FLUX / Z-Image).",
            inputSchemaJson = schema(
                "prompt" to prop("string", "Detailed visual description of the image to generate"),
                "width" to prop("integer", "Image width in pixels (default 512)"),
                "height" to prop("integer", "Image height in pixels (default 512)"),
                "steps" to prop("integer", "Sampling steps (default 4)"),
                required = listOf("prompt")
            )
        ),
        ParsedToolSpec(
            name = "upscale_image",
            description = "Upscale an image 4x locally using Real-ESRGAN. Defaults to the attached chat image or last generated image.",
            inputSchemaJson = schema(
                "image_path" to prop("string", "Optional local image path; omit to use the current attached or generated image")
            )
        ),
        ParsedToolSpec(
            name = "remove_background",
            description = "Remove image background locally into a transparent PNG using BiRefNet-lite. Defaults to the attached or last generated image.",
            inputSchemaJson = schema(
                "image_path" to prop("string", "Optional local image path; omit to use the current attached or generated image")
            )
        ),
        ParsedToolSpec(
            name = "synthesize_speech",
            description = "Synthesize natural speech audio locally on the device (supports Ming-3.0-tts and saved cloned voice profiles).",
            inputSchemaJson = schema(
                "text" to prop("string", "Text to speak aloud"),
                "language" to prop("string", "Language hint: auto, zh, en, ja, ko"),
                "voice_profile" to prop("string", "Optional saved voice profile name or ID for voice cloning"),
                required = listOf("text")
            )
        ),
        ParsedToolSpec(
            name = "transcribe_audio",
            description = "Transcribe a local audio file (WAV/M4A/MP3) offline using SenseVoice ASR.",
            inputSchemaJson = schema(
                "audio_path" to prop("string", "Local path to the audio file to transcribe"),
                "language" to prop("string", "Language hint: auto, zh, en, ja, ko, yue (default auto)"),
                required = listOf("audio_path")
            )
        ),
        ParsedToolSpec(
            name = "scan_document_ocr",
            description = "Extract Markdown, tables, or formulas locally from an image using PaddleOCR-VL.",
            inputSchemaJson = schema(
                "mode" to prop("string", "Extraction mode: markdown, table, formula, chart, or plain"),
                "image_path" to prop("string", "Optional local image path; omit to scan the attached chat image")
            )
        ),
        ParsedToolSpec(
            name = "compose_music",
            description = "Compose an offline music track locally on the device using YuE2 / ACE-Step / HeartMuLa (takes minutes).",
            inputSchemaJson = schema(
                "style" to prop("string", "Musical style, mood, instruments, and vocal description"),
                "lyrics" to prop("string", "Optional song lyrics with [Verse] / [Chorus] tags"),
                "duration_sec" to prop("integer", "Target duration in seconds (15-60, default 30)"),
                required = listOf("style")
            )
        ),
        ParsedToolSpec(
            name = "generate_video",
            description = "Generate a short video locally on the device using Wan2.2 / MiniMax-H3 (takes several minutes).",
            inputSchemaJson = schema(
                "prompt" to prop("string", "Visual motion prompt for the video"),
                "num_frames" to prop("integer", "Frame count (9, 17, or 25; default 17)"),
                required = listOf("prompt")
            )
        ),
        ParsedToolSpec(
            name = "search_knowledge_base",
            description = "Search the user's local SQLite RAG Knowledge Bases for grounded document excerpts.",
            inputSchemaJson = schema(
                "query" to prop("string", "Search query"),
                "knowledge_base" to prop("string", "Optional knowledge base name or ID"),
                "top_k" to prop("integer", "Max results to return (default 5)"),
                required = listOf("query")
            )
        ),
        ParsedToolSpec(
            name = "run_decision_analysis",
            description = "Run structured probability/decision analysis locally using Elephant-1.",
            inputSchemaJson = schema(
                "state" to prop("string", "Situation or facts context"),
                "question" to prop("string", "Yes/No judgment or decision question"),
                required = listOf("state", "question")
            )
        )
    )

    val WorkspaceToolSpecs: List<ParsedToolSpec> = listOf(
        ParsedToolSpec(
            name = "list_files",
            description = "List files and directories inside the active sandboxed project workspace.",
            inputSchemaJson = schema(
                "path" to prop("string", "Optional relative subdirectory inside workspace (default root)"),
                "recursive" to prop("boolean", "List recursively (default false)"),
                "max_entries" to prop("integer", "Max entries to return (default 200)")
            )
        ),
        ParsedToolSpec(
            name = "read_file",
            description = "Read UTF-8 text lines from a file inside the active sandboxed workspace.",
            inputSchemaJson = schema(
                "path" to prop("string", "Relative file path inside workspace"),
                "start_line" to prop("integer", "1-based start line (default 1)"),
                "end_line" to prop("integer", "1-based inclusive end line (default 200)"),
                required = listOf("path")
            )
        ),
        ParsedToolSpec(
            name = "write_file",
            description = "Create or overwrite a UTF-8 file (code, HTML, SVG, Markdown, JSON) inside the active sandboxed workspace.",
            inputSchemaJson = schema(
                "path" to prop("string", "Relative file path inside workspace"),
                "content" to prop("string", "Full UTF-8 file contents"),
                "overwrite" to prop("boolean", "Overwrite existing file (default true)"),
                required = listOf("path", "content")
            )
        ),
        ParsedToolSpec(
            name = "edit_file",
            description = "Replace exact matching text inside an existing workspace file and return a compact unified diff.",
            inputSchemaJson = schema(
                "path" to prop("string", "Relative file path inside workspace"),
                "target" to prop("string", "Exact existing text to replace"),
                "replacement" to prop("string", "Replacement text"),
                "replace_all" to prop("boolean", "Replace all occurrences (default false)"),
                required = listOf("path", "target", "replacement")
            )
        ),
        ParsedToolSpec(
            name = "grep_search",
            description = "Search text or regex across files inside the active sandboxed workspace.",
            inputSchemaJson = schema(
                "pattern" to prop("string", "Search string or regular expression"),
                "path" to prop("string", "Optional relative file or subdirectory to search"),
                "is_regex" to prop("boolean", "Treat pattern as regular expression (default false)"),
                "case_sensitive" to prop("boolean", "Case-sensitive search (default true)"),
                required = listOf("pattern")
            )
        ),
        ParsedToolSpec(
            name = "delete_file",
            description = "Delete a file or directory inside the active sandboxed workspace (destructive).",
            inputSchemaJson = schema(
                "path" to prop("string", "Relative file or directory path inside workspace"),
                required = listOf("path")
            )
        )
    )

    val AllToolSpecs: List<ParsedToolSpec> = MultimodalToolSpecs + WorkspaceToolSpecs

    fun allToolSpecs(includeWorkspace: Boolean = true): List<ParsedToolSpec> =
        if (includeWorkspace) AllToolSpecs else MultimodalToolSpecs

    val AllowedToolNames: Set<String> = AllToolSpecs.map { it.name }.toSet()

    val ApprovalRequiredTools: Set<String> = setOf("delete_file", "generate_video", "compose_music")

    fun requiresApproval(toolName: String): Boolean = toolName in ApprovalRequiredTools

    fun categoryOf(toolName: String): AgentToolCategory = when (toolName) {
        "search_knowledge_base" -> AgentToolCategory.Knowledge
        "run_decision_analysis" -> AgentToolCategory.Decision
        "list_files", "read_file", "write_file", "edit_file", "grep_search", "delete_file" -> AgentToolCategory.Workspace
        else -> AgentToolCategory.Multimodal
    }

    suspend fun execute(
        backend: LocalApiBackend,
        call: ParsedToolCall,
        contextImagePath: String?,
        onProgress: (String) -> Unit = {},
        workspaceDir: File? = null
    ): AgentToolOutcome {
        val args = call.arguments
        return runCatching {
            when (call.name) {
                "list_local_capabilities" -> {
                    val models = backend.listReadyModels()
                    val voices = backend.listSavedVoiceProfiles()
                    val summary = buildString {
                        append("Ready local models (${models.size}):\n")
                        models.forEach { append("- [${it.modality}] ${it.id} (${it.name})\n") }
                        if (voices.isNotEmpty()) {
                            append("Saved voice clone profiles:\n")
                            voices.forEach { append("- ${it.name} (id=${it.id})\n") }
                        }
                        if (workspaceDir != null) {
                            append("Active sandboxed workspace: ${workspaceDir.name}\n")
                        }
                    }.trim()
                    AgentToolOutcome(summary)
                }

                "generate_image" -> {
                    val prompt = args.optString("prompt").trim()
                    require(prompt.isNotEmpty()) { "Missing prompt" }
                    val w = args.optInt("width", 512)
                    val h = args.optInt("height", 512)
                    val steps = args.optInt("steps", 4)
                    val out = backend.generateImage(prompt, width = w, height = h, steps = steps, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Generated local image successfully (${out.summary}) at ${out.file.name} using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, prompt.take(36), out.summary)
                    )
                }

                "upscale_image" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = File(path).takeIf { path.isNotBlank() && it.isFile }
                        ?: throw IllegalArgumentException("请先附加一张图片或先生成图片再进行 4× 超分")
                    val out = backend.upscaleImage(file, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Upscaled image 4x locally (${out.summary}).",
                        artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, "4× 超分结果", out.summary)
                    )
                }

                "remove_background" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = File(path).takeIf { path.isNotBlank() && it.isFile }
                        ?: throw IllegalArgumentException("请先附加一张图片或先生成图片再进行智能抠图")
                    val out = backend.cutoutImage(file, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Removed background locally into transparent PNG (${out.summary}).",
                        artifact = AgentArtifact(AgentArtifactKind.Image, out.file.absolutePath, out.mimeType, "透明抠图结果", out.summary)
                    )
                }

                "synthesize_speech" -> {
                    val text = args.optString("text").trim()
                    require(text.isNotEmpty()) { "Missing speech text" }
                    val lang = args.optString("language", "auto")
                    val profile = args.optString("voice_profile")
                    val out = backend.synthesizeSpeech(text = text, language = lang, voiceProfileId = profile, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Synthesized local speech audio (${out.summary}) using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Audio, out.file.absolutePath, out.mimeType, text.take(28), out.summary)
                    )
                }

                "transcribe_audio" -> {
                    val audioPath = args.optString("audio_path").trim()
                    require(audioPath.isNotEmpty()) { "Missing audio_path" }
                    val file = resolveReadableLocalFile(audioPath, workspaceDir)
                        ?: throw IllegalArgumentException("Audio file not found: $audioPath")
                    val lang = args.optString("language", "auto")
                    val rec = backend.transcribeAudio(file, language = lang, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "ASR (${rec.modelName}, ${String.format(Locale.US, "%.1fs", rec.elapsedSec)}):\n${rec.text.take(4000)}"
                    )
                }

                "scan_document_ocr" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = resolveReadableLocalFile(path, workspaceDir)
                        ?: throw IllegalArgumentException("请先在聊天输入框附带需要扫描的文档/表格图片")
                    val mode = OcrTaskMode.fromWire(args.optString("mode", OcrTaskMode.DocumentMarkdown.wire))
                    val rec = backend.recognizeDocument(file, mode = mode, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "OCR (${rec.modelName}, ${String.format(Locale.US, "%.1fs", rec.elapsedSec)}):\n${rec.content.take(4000)}"
                    )
                }

                "compose_music" -> {
                    val style = args.optString("style").trim()
                    require(style.isNotEmpty()) { "Missing music style" }
                    val lyrics = args.optString("lyrics")
                    val duration = args.optInt("duration_sec", 30)
                    val out = backend.generateMusic(style = style, lyrics = lyrics, durationSec = duration, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Composed local music track (${out.summary}) using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Audio, out.file.absolutePath, out.mimeType, style.take(28), out.summary)
                    )
                }

                "generate_video" -> {
                    val prompt = args.optString("prompt").trim()
                    require(prompt.isNotEmpty()) { "Missing video prompt" }
                    val frames = args.optInt("num_frames", 17)
                    val img = contextImagePath?.let(::File)?.takeIf { it.isFile }
                    val out = backend.generateVideo(prompt = prompt, inputImageFile = img, numFrames = frames, onProgress = onProgress)
                    AgentToolOutcome(
                        observationText = "Generated local video (${out.summary}) using ${out.modelId}.",
                        artifact = AgentArtifact(AgentArtifactKind.Video, out.file.absolutePath, out.mimeType, prompt.take(28), out.summary)
                    )
                }

                "search_knowledge_base" -> {
                    val query = args.optString("query").trim()
                    require(query.isNotEmpty()) { "Missing query" }
                    val kb = args.optString("knowledge_base").takeIf { it.isNotBlank() }
                    val topK = args.optInt("top_k", 5)
                    val hits = backend.searchKnowledgeBases(query, kb, topK)
                    if (hits.isEmpty()) {
                        AgentToolOutcome("No matching chunks found in local Knowledge Bases.")
                    } else {
                        val txt = hits.mapIndexed { idx, h ->
                            "[${idx + 1}] ${h.docName} #${h.chunkIndex} (score=${String.format(Locale.US, "%.2f", h.score)}):\n${h.text.take(500)}"
                        }.joinToString("\n\n")
                        AgentToolOutcome(txt)
                    }
                }

                "run_decision_analysis" -> {
                    val stateText = args.optString("state").trim()
                    val questionText = args.optString("question").trim()
                    require(stateText.isNotEmpty() && questionText.isNotEmpty()) { "Missing state or question" }
                    val q = DecisionQuestion(
                        id = "q1",
                        kind = DecisionKind.Noul,
                        instructions = questionText,
                        options = listOf(DecisionOption("Yes", "Yes"), DecisionOption("No", "No"))
                    )
                    val (modelId, res) = backend.runDecision(stateText, listOf(q))
                    val ans = res.answers.firstOrNull()
                    val yesPct = ((ans?.yesProbability ?: 0.5) * 100.0)
                    AgentToolOutcome("Decision model ($modelId): Yes probability = ${String.format(Locale.US, "%.1f%%", yesPct)}")
                }

                "list_files" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.listFiles(
                        workspaceRoot = root,
                        relativePath = args.optString("path"),
                        recursive = args.optBoolean("recursive", false),
                        maxEntries = args.optInt("max_entries", 200)
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                "read_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.readFile(
                        workspaceRoot = root,
                        relativePath = args.optString("path"),
                        startLine = args.optInt("start_line", 1),
                        endLine = args.optInt("end_line", 200)
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                "write_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.writeFile(
                        workspaceRoot = root,
                        relativePath = args.optString("path"),
                        content = args.optString("content"),
                        overwrite = args.optBoolean("overwrite", true)
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                "edit_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.editFile(
                        workspaceRoot = root,
                        relativePath = args.optString("path"),
                        target = args.optString("target"),
                        replacement = args.optString("replacement"),
                        replaceAll = args.optBoolean("replace_all", false)
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                "grep_search" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.grepSearch(
                        workspaceRoot = root,
                        pattern = args.optString("pattern"),
                        relativePath = args.optString("path"),
                        isRegex = args.optBoolean("is_regex", false),
                        caseSensitive = args.optBoolean("case_sensitive", true)
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                "delete_file" -> {
                    val root = requireWorkspaceDir(workspaceDir)
                    val res = WorkspaceFileOps.deleteFile(
                        workspaceRoot = root,
                        relativePath = args.optString("path")
                    )
                    AgentToolOutcome(res.text, res.artifact, res.isError, res.diff)
                }

                else -> AgentToolOutcome("Unknown local tool: ${call.name}", isError = true)
            }
        }.getOrElse { err ->
            AgentToolOutcome("Tool '${call.name}' failed: ${err.message ?: err.javaClass.simpleName}", isError = true)
        }
    }

    private fun requireWorkspaceDir(workspaceDir: File?): File =
        workspaceDir ?: throw IllegalStateException("Workspace tools are not enabled for this session.")

    private fun resolveReadableLocalFile(rawPath: String, workspaceDir: File?): File? {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty()) return null
        if (workspaceDir != null && !trimmed.startsWith("/")) {
            val wsFile = runCatching { WorkspaceFileOps.resolveSafe(workspaceDir, trimmed, allowRoot = false) }.getOrNull()
            if (wsFile != null && wsFile.isFile) return wsFile
        }
        return File(trimmed).takeIf { it.isFile }
    }

    private fun prop(type: String, description: String): JSONObject =
        JSONObject().put("type", type).put("description", description)

    private fun schema(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
        val pObj = JSONObject()
        props.forEach { (k, v) -> pObj.put(k, v) }
        return JSONObject().apply {
            put("type", "object")
            put("properties", pObj)
            if (required.isNotEmpty()) put("required", JSONArray(required))
        }
    }
}

sealed interface AgentBrain {
    data class LocalModel(
        val modelId: String,
        val contextTokens: Int = 4096,
        val maxTokens: Int = 1024,
        val temperature: Float = 0.6f,
        val topP: Float = 0.9f,
        val thinking: Boolean = false,
        val reasoningEffort: ReasoningEffort = if (thinking) ReasoningEffort.Medium else ReasoningEffort.Off
    ) : AgentBrain

    data class ExternalHttps(
        val profile: ExternalLlmProfile,
        val apiKey: String,
        val maxTokens: Int = 4096,
        val temperature: Float = 0.5f,
        val reasoningEffort: ReasoningEffort = ReasoningEffort.Off
    ) : AgentBrain
}

data class AgentRunResult(
    val finalText: String,
    val traces: List<AgentToolTrace>,
    val artifacts: List<AgentArtifact>,
    val totalInputTokens: Int,
    val totalOutputTokens: Int,
    val reasoning: String = ""
)

/**
 * Multi-step Code + Multimodal Agent Harness orchestrating all 8 local Bako modalities,
 * sandboxed project workspace code tools, open-standard `SKILL.md` workflows, and optional
 * external Streamable HTTP MCP servers via either an on-device LLM or an HTTPS cloud brain.
 */
class OmniAgentHarness(
    private val backend: LocalApiBackend,
    private val streamingExternalInvoker: suspend (
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float,
        reasoningEffort: ReasoningEffort,
        onTextDelta: (String) -> Unit,
        onReasoningDelta: (String) -> Unit
    ) -> AgentBrainTurnResult = { profile, apiKey, sys, hist, tools, maxTok, temp, effort, onTxt, onReason ->
        ExternalLlmClient.completeTurn(
            profile = profile,
            apiKey = apiKey,
            systemPrompt = sys,
            history = hist,
            tools = tools,
            maxTokens = maxTok,
            temperature = temp,
            reasoningEffort = effort,
            onTextDelta = onTxt,
            onReasoningDelta = onReason,
            stream = true
        )
    }
) {
    /** Secondary constructor preserving compatibility with existing 7-argument test fakes. */
    constructor(
        backend: LocalApiBackend,
        externalTurnInvoker: suspend (
            profile: ExternalLlmProfile,
            apiKey: String,
            systemPrompt: String,
            history: List<AgentBrainTurnMessage>,
            tools: List<ParsedToolSpec>,
            maxTokens: Int,
            temperature: Float
        ) -> AgentBrainTurnResult
    ) : this(
        backend = backend,
        streamingExternalInvoker = { profile, apiKey, sys, hist, tools, maxTok, temp, _, _, _ ->
            externalTurnInvoker(profile, apiKey, sys, hist, tools, maxTok, temp)
        }
    )

    suspend fun run(
        brain: AgentBrain,
        systemPrompt: String,
        conversationTurns: List<Pair<String, String>>,
        attachedImagePath: String? = null,
        maxSteps: Int = MAX_STEPS,
        workspaceDir: File? = null,
        skills: List<AgentSkillSummary> = emptyList(),
        externalMcpTools: List<ExternalMcpBoundTool> = emptyList(),
        onTracesUpdated: (List<AgentToolTrace>) -> Unit = {},
        onArtifactsUpdated: (List<AgentArtifact>) -> Unit = {},
        onStreamText: (String) -> Unit = {},
        onStreamReasoning: (String) -> Unit = {},
        onApprovalRequired: (suspend (AgentApprovalRequest) -> Boolean)? = null
    ): AgentRunResult {
        val skillMap = skills.associateBy { it.name }
        val mcpMap = externalMcpTools.associateBy { it.qualifiedName }
        val skillToolSpec = if (skills.isNotEmpty()) {
            listOf(
                ParsedToolSpec(
                    name = "read_skill",
                    description = "Load the full instructions of a discovered SKILL.md workflow by name.",
                    inputSchemaJson = JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject().put("name", JSONObject().put("type", "string").put("description", "Exact skill name"))
                        )
                        .put("required", JSONArray().put("name"))
                )
            )
        } else emptyList()

        val tools = OmniAgentTools.allToolSpecs(includeWorkspace = workspaceDir != null) +
            skillToolSpec +
            externalMcpTools.map { it.spec }
        val allowedNames = tools.map { it.name }.toSet()

        val harnessSystem = buildString {
            append(systemPrompt.trim().ifBlank { "You are Bako Agent. Answer in the user's language." })
            append("\n\nYou can orchestrate this device's offline multimodal AI engines (image generation, 4x upscale, background cutout, speech synthesis & voice cloning, SenseVoice ASR, PaddleOCR-VL document scan, YuE2 music, Wan2.2 video, SQLite RAG, and Elephant-1 decision analysis).")
            if (workspaceDir != null) {
                append("\nActive sandboxed code workspace: '${workspaceDir.name}'. Use list_files, read_file, write_file, edit_file, grep_search, and delete_file to build or edit code, HTML/SVG/JS previews, and notes strictly inside this workspace.")
            }
            if (skills.isNotEmpty()) {
                append(AgentSkillLoader.buildPromptIndex(skills))
            }
            if (externalMcpTools.isNotEmpty()) {
                append("\nExternal MCP tools connected: ").append(externalMcpTools.joinToString(", ") { it.qualifiedName }).append('.')
            }
            if (!attachedImagePath.isNullOrBlank()) {
                append("\nNote: The user has attached a local image on this turn; image/OCR tools can operate on it directly without needing a file path.")
            }
        }

        val filteredTurns = conversationTurns.filter { it.first == "user" || it.first == "assistant" }
        val lastUserIdx = filteredTurns.indexOfLast { it.first == "user" }
        val history = filteredTurns.mapIndexed { idx, pair ->
            AgentBrainTurnMessage(
                role = pair.first,
                text = pair.second,
                imagePath = if (idx == lastUserIdx) attachedImagePath else null
            )
        }.toMutableList()

        val traces = mutableListOf<AgentToolTrace>()
        val artifacts = mutableListOf<AgentArtifact>()
        var latestImagePath = attachedImagePath
        var totalIn = 0
        var totalOut = 0
        var finalText = ""
        val allReasoning = StringBuilder()

        for (step in 0 until maxSteps.coerceIn(1, MAX_STEPS)) {
            val stepText = StringBuilder()
            val stepReason = StringBuilder()
            val reasonPrefix = if (allReasoning.isNotEmpty()) allReasoning.toString() + "\n\n" else ""

            val turnRes: AgentBrainTurnResult = when (brain) {
                is AgentBrain.ExternalHttps -> streamingExternalInvoker(
                    brain.profile,
                    brain.apiKey,
                    harnessSystem,
                    history,
                    tools,
                    brain.maxTokens,
                    brain.temperature,
                    brain.reasoningEffort,
                    { delta ->
                        stepText.append(delta)
                        onStreamText(stepText.toString())
                    },
                    { rDelta ->
                        stepReason.append(rDelta)
                        onStreamReasoning((reasonPrefix + stepReason.toString()).trim())
                    }
                )
                is AgentBrain.LocalModel -> {
                    val promptWithTools = LocalApiProtocol.buildSystemPromptWithTools(harnessSystem, tools)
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
                        ReasoningEffort.Medium
                    } else ReasoningEffort.Off
                    val out = backend.chatCompletion(
                        requestedModelId = brain.modelId,
                        messages = flatMessages,
                        imagePaths = if (step == 0 && !attachedImagePath.isNullOrBlank()) listOf(attachedImagePath) else emptyList(),
                        maxTokens = brain.maxTokens,
                        contextTokens = brain.contextTokens,
                        temperature = brain.temperature,
                        topP = brain.topP,
                        thinking = effectiveEffort.isEnabled,
                        reasoningEffort = effectiveEffort,
                        onDelta = { delta ->
                            rawStream.append(delta)
                            val (cLive, rLive) = splitReasoning(rawStream.toString(), effectiveEffort.isEnabled)
                            if (rLive.isNotBlank()) onStreamReasoning((reasonPrefix + rLive).trim())
                            val cleanProse = cLive.substringBefore("<tool_call>").substringBefore("<function=").trim()
                            if (cleanProse.isNotEmpty()) onStreamText(cleanProse)
                            true
                        }
                    )
                    val (prose, calls) = LocalApiProtocol.extractToolCalls(out.text, allowedNames)
                    AgentBrainTurnResult(
                        text = prose,
                        toolCalls = calls,
                        inputTokens = out.promptTokens,
                        outputTokens = out.completionTokens,
                        reasoning = out.reasoning
                    )
                }
            }
            totalIn += turnRes.inputTokens
            totalOut += turnRes.outputTokens
            if (turnRes.reasoning.isNotBlank()) {
                if (allReasoning.isNotEmpty()) allReasoning.append("\n\n")
                allReasoning.append(turnRes.reasoning.trim())
                onStreamReasoning(allReasoning.toString())
            }

            if (turnRes.toolCalls.isEmpty()) {
                finalText = turnRes.text.ifBlank {
                    artifacts.joinToString("\n") { "${it.label}：${it.summary.ifBlank { "已完成" }}" }
                }
                onStreamText(finalText)
                break
            }

            if (turnRes.text.isNotBlank()) {
                onStreamText(turnRes.text)
            }
            history += AgentBrainTurnMessage(
                role = "assistant",
                text = turnRes.text,
                toolCalls = turnRes.toolCalls,
                reasoning = turnRes.reasoning,
                thinkingSignature = turnRes.thinkingSignature
            )

            for (tc in turnRes.toolCalls) {
                val argSummary = summarizeToolArgs(tc.name, tc.arguments)
                val traceIdx = traces.size

                if (OmniAgentTools.requiresApproval(tc.name) && onApprovalRequired != null) {
                    val riskSummary = when (tc.name) {
                        "delete_file" -> "将删除工作区文件：${tc.arguments.optString("path")}"
                        "generate_video" -> "本地 Wan2.2 视频生成耗时数分钟且占用较高内存"
                        "compose_music" -> "本地 YuE2 音乐生成耗时数分钟且占用较高内存"
                        else -> "高敏感/高耗时本地操作需要确认"
                    }
                    traces += AgentToolTrace(tc.name, argSummary, status = "running", resultSummary = "等待用户确认…")
                    onTracesUpdated(traces.toList())
                    val approved = onApprovalRequired(
                        AgentApprovalRequest(
                            id = tc.id,
                            toolName = tc.name,
                            argumentsSummary = argSummary,
                            riskSummary = riskSummary
                        )
                    )
                    if (!approved) {
                        traces[traceIdx] = traces[traceIdx].copy(
                            status = "denied",
                            resultSummary = "用户已取消执行"
                        )
                        onTracesUpdated(traces.toList())
                        history += AgentBrainTurnMessage(
                            role = "tool",
                            text = "User declined executing '${tc.name}' ($argSummary). Do not retry without explicit instruction.",
                            toolCallId = tc.id,
                            toolName = tc.name,
                            isError = true
                        )
                        continue
                    }
                    traces[traceIdx] = traces[traceIdx].copy(resultSummary = "执行中…")
                    onTracesUpdated(traces.toList())
                } else {
                    traces += AgentToolTrace(tc.name, argSummary, status = "running", resultSummary = "执行中…")
                    onTracesUpdated(traces.toList())
                }

                val t0 = System.currentTimeMillis()
                val outcome = when {
                    tc.name == "read_skill" -> {
                        val skName = tc.arguments.optString("name").trim()
                        val found = skillMap[skName]
                        if (found != null) {
                            AgentToolOutcome("# SKILL: ${found.name}\n\n${found.body}")
                        } else {
                            AgentToolOutcome("Skill '$skName' not found. Available: ${skillMap.keys.joinToString()}", isError = true)
                        }
                    }
                    mcpMap.containsKey(tc.name) -> ExternalMcpClient.callTool(mcpMap.getValue(tc.name), tc.arguments)
                    else -> OmniAgentTools.execute(
                        backend = backend,
                        call = tc,
                        contextImagePath = latestImagePath,
                        onProgress = { stage ->
                            traces[traceIdx] = traces[traceIdx].copy(resultSummary = stage.take(120))
                            onTracesUpdated(traces.toList())
                        },
                        workspaceDir = workspaceDir
                    )
                }
                val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                traces[traceIdx] = traces[traceIdx].copy(
                    status = if (outcome.isError) "error" else "success",
                    resultSummary = outcome.artifact?.summary?.ifBlank { outcome.observationText.take(140) }
                        ?: outcome.observationText.take(140),
                    elapsedMs = elapsed,
                    diff = outcome.diff
                )
                outcome.artifact?.let { art ->
                    artifacts += art
                    if (art.kind == AgentArtifactKind.Image) latestImagePath = art.filePath
                    onArtifactsUpdated(artifacts.toList())
                }
                onTracesUpdated(traces.toList())

                history += AgentBrainTurnMessage(
                    role = "tool",
                    text = outcome.observationText,
                    toolCallId = tc.id,
                    toolName = tc.name,
                    isError = outcome.isError
                )
            }

            if (step == maxSteps - 1) {
                finalText = buildString {
                    if (turnRes.text.isNotBlank()) append(turnRes.text).append("\n\n")
                    append(artifacts.joinToString("\n") { "- ${it.label}：${it.summary.ifBlank { "已生成" }}" })
                }.trim()
                onStreamText(finalText)
            }
        }

        return AgentRunResult(
            finalText = finalText,
            traces = traces.toList(),
            artifacts = artifacts.toList(),
            totalInputTokens = totalIn,
            totalOutputTokens = totalOut,
            reasoning = allReasoning.toString().trim()
        )
    }

    private fun summarizeToolArgs(name: String, args: JSONObject): String = when (name) {
        "read_file", "write_file", "edit_file", "delete_file", "list_files" ->
            args.optString("path").ifBlank { "." }
        "grep_search" -> args.optString("pattern").take(80)
        "generate_image", "generate_video" -> args.optString("prompt").take(100)
        "compose_music" -> args.optString("style").take(100)
        "synthesize_speech" -> args.optString("text").take(80)
        else -> args.toString().take(140)
    }

    companion object {
        const val MAX_STEPS = 10
    }
}
