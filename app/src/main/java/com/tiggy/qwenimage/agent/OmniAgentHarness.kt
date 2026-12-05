package com.tiggy.qwenimage.agent

import com.tiggy.qwenimage.api.LocalApiProtocol
import com.tiggy.qwenimage.api.ParsedToolCall
import com.tiggy.qwenimage.api.ParsedToolSpec
import com.tiggy.qwenimage.data.DecisionKind
import com.tiggy.qwenimage.data.DecisionOption
import com.tiggy.qwenimage.data.DecisionQuestion
import com.tiggy.qwenimage.data.OcrTaskMode
import com.tiggy.qwenimage.engine.LocalApiBackend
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
    val status: String, // running, success, error
    val resultSummary: String = "",
    val elapsedMs: Long = 0L
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("toolName", toolName)
        put("argumentsSummary", argumentsSummary.take(400))
        put("status", status)
        put("resultSummary", resultSummary.take(600))
        put("elapsedMs", elapsedMs)
    }

    companion object {
        fun fromJson(o: JSONObject): AgentToolTrace = AgentToolTrace(
            toolName = o.optString("toolName"),
            argumentsSummary = o.optString("argumentsSummary"),
            status = o.optString("status", "success"),
            resultSummary = o.optString("resultSummary"),
            elapsedMs = o.optLong("elapsedMs", 0L)
        )
    }
}

data class AgentToolOutcome(
    val observationText: String,
    val artifact: AgentArtifact? = null,
    val isError: Boolean = false
)

/**
 * Registry & local executor exposing all 8 Omni Pocket on-device modalities + RAG + Decision
 * as structured Agent Tools callable by either a local LLM or an optional HTTPS cloud LLM brain.
 */
object OmniAgentTools {
    val AllToolSpecs: List<ParsedToolSpec> = listOf(
        ParsedToolSpec(
            name = "list_local_capabilities",
            description = "Inspect which local AI models, modalities, and saved voice profiles are currently ready on this phone.",
            inputSchemaJson = JSONObject().put("type", "object").put("properties", JSONObject())
        ),
        ParsedToolSpec(
            name = "generate_image",
            description = "Generate an image locally on the phone using installed diffusion models (MOSS / SD / FLUX / Z-Image).",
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
            description = "Synthesize natural speech audio locally on the phone (supports Ming-3.0-tts and saved cloned voice profiles).",
            inputSchemaJson = schema(
                "text" to prop("string", "Text to speak aloud"),
                "language" to prop("string", "Language hint: auto, zh, en, ja, ko"),
                "voice_profile" to prop("string", "Optional saved voice profile name or ID for voice cloning"),
                required = listOf("text")
            )
        ),
        ParsedToolSpec(
            name = "scan_document_ocr",
            description = "Extract Markdown, tables, or formulas locally from an attached image using PaddleOCR-VL.",
            inputSchemaJson = schema(
                "mode" to prop("string", "Extraction mode: markdown, table, formula, chart, or plain"),
                "image_path" to prop("string", "Optional local image path; omit to scan the attached chat image")
            )
        ),
        ParsedToolSpec(
            name = "compose_music",
            description = "Compose an offline music track locally on the phone using YuE2 / ACE-Step / HeartMuLa.",
            inputSchemaJson = schema(
                "style" to prop("string", "Musical style, mood, instruments, and vocal description"),
                "lyrics" to prop("string", "Optional song lyrics with [Verse] / [Chorus] tags"),
                "duration_sec" to prop("integer", "Target duration in seconds (15-60, default 30)"),
                required = listOf("style")
            )
        ),
        ParsedToolSpec(
            name = "generate_video",
            description = "Generate a short video locally on the phone using Wan2.2 / MiniMax-H3 (takes several minutes).",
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

    val AllowedToolNames: Set<String> = AllToolSpecs.map { it.name }.toSet()

    suspend fun execute(
        backend: LocalApiBackend,
        call: ParsedToolCall,
        contextImagePath: String?,
        onProgress: (String) -> Unit = {}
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

                "scan_document_ocr" -> {
                    val path = args.optString("image_path").ifBlank { contextImagePath.orEmpty() }
                    val file = File(path).takeIf { path.isNotBlank() && it.isFile }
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

                else -> AgentToolOutcome("Unknown local tool: ${call.name}", isError = true)
            }
        }.getOrElse { err ->
            AgentToolOutcome("Tool '${call.name}' failed: ${err.message ?: err.javaClass.simpleName}", isError = true)
        }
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
        val thinking: Boolean = false
    ) : AgentBrain

    data class ExternalHttps(
        val profile: ExternalLlmProfile,
        val apiKey: String,
        val maxTokens: Int = 2048,
        val temperature: Float = 0.5f
    ) : AgentBrain
}

data class AgentRunResult(
    val finalText: String,
    val traces: List<AgentToolTrace>,
    val artifacts: List<AgentArtifact>,
    val totalInputTokens: Int,
    val totalOutputTokens: Int
)

/**
 * Multi-step Agent Harness orchestrating all local Omni Pocket multimodal engines via either
 * an on-device LLM or an optional user-configured HTTPS external cloud LLM API.
 */
class OmniAgentHarness(
    private val backend: LocalApiBackend,
    private val externalTurnInvoker: suspend (
        profile: ExternalLlmProfile,
        apiKey: String,
        systemPrompt: String,
        history: List<AgentBrainTurnMessage>,
        tools: List<ParsedToolSpec>,
        maxTokens: Int,
        temperature: Float
    ) -> AgentBrainTurnResult = ExternalLlmClient::completeTurn
) {
    suspend fun run(
        brain: AgentBrain,
        systemPrompt: String,
        conversationTurns: List<Pair<String, String>>,
        attachedImagePath: String? = null,
        maxSteps: Int = MAX_STEPS,
        onTracesUpdated: (List<AgentToolTrace>) -> Unit = {},
        onStreamText: (String) -> Unit = {}
    ): AgentRunResult {
        val tools = OmniAgentTools.AllToolSpecs
        val harnessSystem = buildString {
            append(systemPrompt.trim().ifBlank { "You are Omni Pocket Agent. Answer in the user's language." })
            append("\n\nYou can orchestrate this phone's local on-device AI modalities (image generation, 4x upscale, background cutout, speech synthesis & voice cloning, OCR scanning, music, video, knowledge base RAG, and Elephant-1 decision analysis). Use tools whenever the user asks to generate, scan, upscale, cutout, speak, compose, or search local docs, then summarize the result clearly.")
            if (!attachedImagePath.isNullOrBlank()) {
                append("\nNote: The user has attached a local image on this turn; image/OCR tools can operate on it directly without needing a file path.")
            }
        }

        val history = conversationTurns
            .filter { it.first == "user" || it.first == "assistant" }
            .map { AgentBrainTurnMessage(role = it.first, text = it.second) }
            .toMutableList()

        val traces = mutableListOf<AgentToolTrace>()
        val artifacts = mutableListOf<AgentArtifact>()
        var latestImagePath = attachedImagePath
        var totalIn = 0
        var totalOut = 0
        var finalText = ""

        for (step in 0 until maxSteps.coerceIn(1, MAX_STEPS)) {
            val turnRes: AgentBrainTurnResult = when (brain) {
                is AgentBrain.ExternalHttps -> externalTurnInvoker(
                    brain.profile,
                    brain.apiKey,
                    harnessSystem,
                    history,
                    tools,
                    brain.maxTokens,
                    brain.temperature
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
                    val out = backend.chatCompletion(
                        requestedModelId = brain.modelId,
                        messages = flatMessages,
                        imagePaths = if (step == 0 && !attachedImagePath.isNullOrBlank()) listOf(attachedImagePath) else emptyList(),
                        maxTokens = brain.maxTokens,
                        contextTokens = brain.contextTokens,
                        temperature = brain.temperature,
                        topP = brain.topP,
                        thinking = brain.thinking
                    )
                    val (prose, calls) = LocalApiProtocol.extractToolCalls(out.text, OmniAgentTools.AllowedToolNames)
                    AgentBrainTurnResult(
                        text = prose,
                        toolCalls = calls,
                        inputTokens = out.promptTokens,
                        outputTokens = out.completionTokens
                    )
                }
            }
            totalIn += turnRes.inputTokens
            totalOut += turnRes.outputTokens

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
            history += AgentBrainTurnMessage(role = "assistant", text = turnRes.text, toolCalls = turnRes.toolCalls)

            for (tc in turnRes.toolCalls) {
                val argSummary = tc.arguments.toString().take(160)
                val traceIdx = traces.size
                traces += AgentToolTrace(tc.name, argSummary, status = "running", resultSummary = "执行中…")
                onTracesUpdated(traces.toList())

                val t0 = System.currentTimeMillis()
                val outcome = OmniAgentTools.execute(
                    backend = backend,
                    call = tc,
                    contextImagePath = latestImagePath,
                    onProgress = { stage ->
                        traces[traceIdx] = traces[traceIdx].copy(resultSummary = stage.take(120))
                        onTracesUpdated(traces.toList())
                    }
                )
                val elapsed = (System.currentTimeMillis() - t0).coerceAtLeast(1L)
                traces[traceIdx] = traces[traceIdx].copy(
                    status = if (outcome.isError) "error" else "success",
                    resultSummary = outcome.artifact?.summary?.ifBlank { outcome.observationText.take(140) }
                        ?: outcome.observationText.take(140),
                    elapsedMs = elapsed
                )
                outcome.artifact?.let { art ->
                    artifacts += art
                    if (art.kind == AgentArtifactKind.Image) latestImagePath = art.filePath
                }
                onTracesUpdated(traces.toList())

                history += AgentBrainTurnMessage(
                    role = "tool",
                    text = outcome.observationText,
                    toolCallId = tc.id,
                    toolName = tc.name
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
            totalOutputTokens = totalOut
        )
    }

    companion object {
        const val MAX_STEPS = 5
    }
}
