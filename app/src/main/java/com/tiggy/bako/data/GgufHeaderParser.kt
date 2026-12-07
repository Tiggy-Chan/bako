package com.tiggy.bako.data

import com.tiggy.bako.engine.ModelCapabilityProfile
import com.tiggy.bako.engine.ModelEffortOption
import com.tiggy.bako.engine.ReasoningEffort
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** Metadata extracted from the binary header of a GGUF v2/v3 file without loading tensor weights. */
data class GgufHeaderInfo(
    val version: Int,
    val tensorCount: Long,
    val kvCount: Long,
    val architecture: String? = null,
    val modelName: String? = null,
    val fileType: Int? = null,
    val fileTypeQuantTag: String? = null,
    val contextLength: Int? = null,
    val chatTemplate: String? = null
)

enum class LocalImportConfidence { High, Medium, Low }

/** Automatic classification of a locally picked model file before copying into App storage. */
data class LocalModelClassification(
    val suggestedType: HubModelType,
    val confidence: LocalImportConfidence,
    val displayName: String,
    val quantTag: String?,
    val archHint: String?,
    val metadata: Map<String, String> = emptyMap(),
    val companionSharedKey: String? = null,
    val expectedCompanionKeys: List<String> = emptyList(),
    val isMmproj: Boolean = false
)

/**
 * Streaming GGUF v2/v3 header parser + modality classifier.
 * Only reads small metadata entries and skips large arrays (such as tokenizer vocabularies) in-place,
 * so multi-GB model files can be inspected in a few milliseconds with negligible RAM.
 */
object GgufHeaderParser {
    private const val GGUF_MAGIC_LE = 0x46554747 // "GGUF" little-endian
    private const val MAX_KV_ENTRIES = 4096
    private const val MAX_STRING_BYTES = 2 * 1024 * 1024 // 2 MB sanity cap per string
    private const val MAX_ARRAY_ELEMENTS = 4_000_000L

    private const val TYPE_UINT8 = 0
    private const val TYPE_INT8 = 1
    private const val TYPE_UINT16 = 2
    private const val TYPE_INT16 = 3
    private const val TYPE_UINT32 = 4
    private const val TYPE_INT32 = 5
    private const val TYPE_FLOAT32 = 6
    private const val TYPE_BOOL = 7
    private const val TYPE_STRING = 8
    private const val TYPE_ARRAY = 9
    private const val TYPE_UINT64 = 10
    private const val TYPE_INT64 = 11
    private const val TYPE_FLOAT64 = 12

    private val QUANT_REGEX = Regex(
        """(?i)(?:^|[._-])((?:UD-)?(?:IQ[1-4]_(?:XXS|XS|S|M|NL)|Q[2-8]_(?:0|1|K(?:_(?:XXS|XS|S|M|L|XL))?)|BF16|F16|F32|FP16|FP8|MXFP4))(?:[._-]|$)"""
    )

    private val LLM_ARCHS = setOf(
        "llama", "qwen", "qwen2", "qwen2moe", "qwen3", "qwen3moe", "qwen35", "qwen35moe",
        "qwen3next", "qwen4", "qwen4exp", "qwen4moe", "inkling2",
        "gemma", "gemma2", "gemma3", "gemma3n", "gemma4",
        "mistral", "mixtral", "mistral3", "ministral", "phi2", "phi3", "phi4",
        "deepseek", "deepseek2", "internlm2", "chatglm", "glm4", "baichuan",
        "starcoder", "starcoder2", "command-r", "cohere2", "smollm3", "lfm2",
        "granite", "gpt2", "olmo", "olmo2", "falcon", "mpt", "rwkv", "rwkv6",
        "mamba", "mamba2", "jamba", "nemotron", "exaone", "hunyuan-dense",
        "hunyuan-moe", "seed_oss", "apertus", "bailingmoe", "minicpm3", "bert", "nomic-bert"
    )

    private val VIDEO_ARCHS = setOf("wan", "wan2", "minimax_h3", "ltxv", "hunyuan_video", "cogvideox")
    private val EMBEDDING_ARCHS = setOf(
        "bert", "nomic-bert", "nomic-bert-moe", "jina-bert-v2", "roberta", "xlm-roberta", "modern-bert"
    )

    private val IMAGE_ARCHS = setOf("flux", "flux2", "flux3", "sd", "sdxl", "sd3", "z_image", "ernie_image", "chroma", "qwen_image")

    private val WANTED_KEYS = setOf("general.architecture", "general.name", "general.file_type")
    private val EFFORT_LOW_REGEX = Regex("""['"]low['"]""")
    private val EFFORT_MED_REGEX = Regex("""['"]medium['"]""")
    private val EFFORT_HIGH_REGEX = Regex("""['"]high['"]""")
    private val EFFORT_XHIGH_REGEX = Regex("""['"]xhigh['"]""")
    private val EFFORT_MAX_REGEX = Regex("""['"]max['"]""")
    private const val MAX_SKIP_DEPTH = 8
    private const val MAX_SKIP_OPS = 4_000_000L

    private const val MAX_CHAT_TEMPLATE_BYTES = 128 * 1024
    private val capabilityCache = ConcurrentHashMap<String, ModelCapabilityProfile>()

    fun parse(input: InputStream, readCapabilities: Boolean = false): GgufHeaderInfo? {
        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input, 32 * 1024)
        val dis = DataInputStream(buffered)
        return try {
            val magic = readIntLE(dis)
            if (magic != GGUF_MAGIC_LE) return null
            val version = readIntLE(dis)
            if (version !in 2..3) return null
            val tensorCount = readLongLE(dis)
            val kvCount = readLongLE(dis)
            if (tensorCount < 0L || kvCount < 0L || kvCount > MAX_KV_ENTRIES) {
                return GgufHeaderInfo(version = version, tensorCount = tensorCount, kvCount = kvCount)
            }

            var arch: String? = null
            var name: String? = null
            var fileType: Int? = null
            var contextLength: Int? = null
            var chatTemplate: String? = null
            var sawArch = false
            var sawName = false
            var sawFileType = false
            val skipBudget = longArrayOf(MAX_SKIP_OPS)

            for (i in 0L until kvCount) {
                val key = readKeyOrSkip(dis)
                val valueType = readIntLE(dis)
                val isContextKey = readCapabilities && key != null && key.endsWith(".context_length")
                val isTemplateKey = readCapabilities && key == "tokenizer.chat_template"
                if (key != null && (key in WANTED_KEYS || isContextKey || isTemplateKey)) {
                    when {
                        key == "general.architecture" -> {
                            if (valueType == TYPE_STRING) arch = readStringLE(dis) else skipValue(dis, valueType, 0, skipBudget)
                            sawArch = true
                        }
                        key == "general.name" -> {
                            if (valueType == TYPE_STRING) name = readStringLE(dis) else skipValue(dis, valueType, 0, skipBudget)
                            sawName = true
                        }
                        key == "general.file_type" -> {
                            fileType = readIntLike(dis, valueType, skipBudget)
                            sawFileType = true
                        }
                        isContextKey -> {
                            val parsedCtx = readIntLike(dis, valueType, skipBudget)
                            if (parsedCtx != null && parsedCtx > 0) {
                                if (contextLength == null || (arch != null && key == "$arch.context_length")) {
                                    contextLength = parsedCtx
                                }
                            }
                        }
                        isTemplateKey -> {
                            if (valueType == TYPE_STRING) {
                                chatTemplate = readStringLE(dis, maxBytes = MAX_CHAT_TEMPLATE_BYTES)
                            } else {
                                skipValue(dis, valueType, 0, skipBudget)
                            }
                        }
                    }
                    val coreDone = sawArch && sawName && sawFileType
                    if (!readCapabilities && coreDone) break
                    if (readCapabilities && coreDone && contextLength != null && chatTemplate != null) break
                } else {
                    skipValue(dis, valueType, 0, skipBudget)
                }
            }

            GgufHeaderInfo(
                version = version,
                tensorCount = tensorCount,
                kvCount = kvCount,
                architecture = arch?.trim()?.takeIf { it.isNotEmpty() },
                modelName = name?.trim()?.takeIf { it.isNotEmpty() },
                fileType = fileType,
                fileTypeQuantTag = fileType?.let(::fileTypeToQuantTag),
                contextLength = contextLength,
                chatTemplate = chatTemplate?.takeIf { it.isNotBlank() }
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun readIntLike(dis: DataInputStream, valueType: Int, skipBudget: LongArray): Int? = when (valueType) {
        TYPE_UINT32, TYPE_INT32 -> readIntLE(dis)
        TYPE_UINT64, TYPE_INT64 -> readLongLE(dis).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        TYPE_UINT16, TYPE_INT16 -> readShortLE(dis)
        TYPE_UINT8, TYPE_INT8 -> dis.readUnsignedByte()
        else -> {
            skipValue(dis, valueType, 0, skipBudget)
            null
        }
    }

    /**
     * Inspects a GGUF file (or MNN directory) for its exact native context window and supported
     * reasoning effort tiers, caching results by path + size + mtime so repeated UI reads are O(1).
     */
    fun inspectModelCapabilities(
        entryFile: File?,
        modelNameHint: String? = null,
        isMnn: Boolean = false
    ): ModelCapabilityProfile {
        if (isMnn || entryFile == null || !entryFile.isFile || !entryFile.name.endsWith(".gguf", ignoreCase = true)) {
            return inferModelCapabilities(
                architecture = null,
                contextLength = if (isMnn) 65_536 else null,
                chatTemplate = null,
                modelNameHint = modelNameHint,
                isMnn = isMnn
            )
        }
        val cacheKey = "${entryFile.absolutePath}|${entryFile.length()}|${entryFile.lastModified()}"
        capabilityCache[cacheKey]?.let { return it }
        val header = runCatching {
            FileInputStream(entryFile).use { fis -> parse(fis, readCapabilities = true) }
        }.getOrNull()
        val profile = inferModelCapabilities(
            architecture = header?.architecture,
            contextLength = header?.contextLength,
            chatTemplate = header?.chatTemplate,
            modelNameHint = modelNameHint ?: header?.modelName ?: entryFile.name,
            isMnn = false
        )
        if (capabilityCache.size > 64) capabilityCache.clear()
        capabilityCache[cacheKey] = profile
        return profile
    }

    /**
     * Pure capability resolver driven by each model's own GGUF architecture, context_length, and
     * tokenizer.chat_template — extracting exact native English effort tier names (off/on/low/medium/high/xhigh/max).
     */
    fun inferModelCapabilities(
        architecture: String?,
        contextLength: Int?,
        chatTemplate: String?,
        modelNameHint: String? = null,
        isMnn: Boolean = false
    ): ModelCapabilityProfile {
        val arch = architecture?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val name = modelNameHint?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val tpl = chatTemplate.orEmpty()
        val tplLower = tpl.lowercase(Locale.ROOT)

        val resolvedCtx = contextLength?.takeIf { it > 0 } ?: when {
            isMnn -> 65_536
            arch == "qwen4exp" || arch.startsWith("qwen4") || name.contains("qwen4") -> 1_048_576
            arch.startsWith("inkling2") || name.contains("inkling2") || name.contains("inkling-2") -> 1_048_576
            arch.startsWith("qwen35") || name.contains("qwen3.5") || name.contains("qwen35") -> 262_144
            arch == "qwen3" || name.contains("qwen3") -> 40_960
            else -> null
        }

        val options: List<ModelEffortOption> = if (tpl.isNotBlank()) {
            val hasEffortParam = tplLower.contains("reasoning_effort") ||
                tplLower.contains("effort_map") ||
                tplLower.contains("thinking_effort")
            if (hasEffortParam) {
                val list = mutableListOf(ModelEffortOption(ReasoningEffort.Off, "off"))
                if (EFFORT_LOW_REGEX.containsMatchIn(tplLower)) list += ModelEffortOption(ReasoningEffort.Low, "low")
                if (EFFORT_MED_REGEX.containsMatchIn(tplLower)) list += ModelEffortOption(ReasoningEffort.Medium, "medium")
                if (EFFORT_HIGH_REGEX.containsMatchIn(tplLower)) list += ModelEffortOption(ReasoningEffort.High, "high")
                if (EFFORT_XHIGH_REGEX.containsMatchIn(tplLower)) list += ModelEffortOption(ReasoningEffort.XHigh, "xhigh")
                else if (EFFORT_MAX_REGEX.containsMatchIn(tplLower)) list += ModelEffortOption(ReasoningEffort.XHigh, "max")
                if (list.size > 1) list else listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.Low, "low"),
                    ModelEffortOption(ReasoningEffort.High, "high")
                )
            } else if (
                tplLower.contains("enable_thinking") ||
                tplLower.contains("<think>") ||
                tplLower.contains("<|thought|>") ||
                tplLower.contains("<|content_thinking|>")
            ) {
                listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.High, "on")
                )
            } else {
                listOf(ModelEffortOption(ReasoningEffort.Off, "off"))
            }
        } else {
            when {
                arch == "qwen4exp" || arch.startsWith("qwen4") || name.contains("qwen4") -> listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.Low, "low"),
                    ModelEffortOption(ReasoningEffort.High, "high"),
                    ModelEffortOption(ReasoningEffort.XHigh, "xhigh")
                )
                arch.startsWith("inkling2") || name.contains("inkling2") || name.contains("inkling-2") -> listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.Low, "low"),
                    ModelEffortOption(ReasoningEffort.Medium, "medium"),
                    ModelEffortOption(ReasoningEffort.High, "high"),
                    ModelEffortOption(ReasoningEffort.XHigh, "xhigh")
                )
                arch.startsWith("qwen3") || name.contains("qwen3") || name.contains("deepseek-r1") || name.contains("qwq") -> listOf(
                    ModelEffortOption(ReasoningEffort.Off, "off"),
                    ModelEffortOption(ReasoningEffort.High, "on")
                )
                else -> listOf(ModelEffortOption(ReasoningEffort.Off, "off"))
            }
        }

        return ModelCapabilityProfile(
            nativeContextLength = resolvedCtx,
            effortOptions = options,
            architecture = arch.ifBlank { null }
        )
    }

    fun extractQuantTag(fileName: String, header: GgufHeaderInfo? = null): String? {
        val fromName = QUANT_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.uppercase(Locale.ROOT)
        return fromName ?: header?.fileTypeQuantTag
    }

    fun classifyFile(fileName: String, header: GgufHeaderInfo? = null): LocalModelClassification {
        val lower = fileName.lowercase(Locale.ROOT)
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val arch = header?.architecture?.lowercase(Locale.ROOT)
        val quant = extractQuantTag(fileName, header)
        val cleanStem = fileName.substringBeforeLast('.').take(64).ifBlank { fileName.take(64) }
        val baseTitle = header?.modelName?.takeIf { it.isNotBlank() }?.take(60) ?: cleanStem

        // 1. Recognized shared companion artifacts (VAE / TAE / TE / pi-H3 adapters)
        val companionKey = detectCompanionSharedKey(lower)
        if (companionKey != null && ext == "safetensors") {
            return LocalModelClassification(
                suggestedType = if (lower.contains("h3") || lower.contains("taew")) HubModelType.VideoWan else HubModelType.SdImage,
                confidence = LocalImportConfidence.High,
                displayName = companionKey,
                quantTag = quant,
                archHint = "companion",
                companionSharedKey = companionKey
            )
        }

        // 1.5 Multimodal vision projector GGUF (mmproj*.gguf / clip architecture)
        if (ext == "gguf" && (lower.contains("mmproj") || arch == "clip" || arch == "mmproj")) {
            return LocalModelClassification(
                suggestedType = HubModelType.GgufChat,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = "mmproj",
                metadata = mapOf("role" to "mmproj"),
                isMmproj = true
            )
        }

        // 2. MiniMax-H3 video diffusion GGUF
        if (lower.contains("minimax_h3") || lower.contains("minimax-h3") || arch == "minimax_h3") {
            // Distinguish Qwen3-VL text encoder companion vs DiT
            if (lower.contains("qwen3vl") || lower.contains("qwen3-vl")) {
                return LocalModelClassification(
                    suggestedType = HubModelType.VideoWan,
                    confidence = LocalImportConfidence.High,
                    displayName = HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K.sharedCompanionKey ?: cleanStem,
                    quantTag = quant,
                    archHint = "companion",
                    companionSharedKey = HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K.sharedCompanionKey
                )
            }
            val isRef2Va = lower.contains("ref2va")
            val meta = mapOf(
                "arch" to "minimax_h3",
                "h3Mode" to if (isRef2Va) "ref2va" else "fl2va",
                "llmCompanion" to HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K.sharedCompanionKey.orEmpty(),
                "vaeCompanion" to HubCompanionArtifacts.MINIMAX_H3_VIDEO_VAE.sharedCompanionKey.orEmpty(),
                "audioVaeCompanion" to HubCompanionArtifacts.MINIMAX_H3_AUDIO_VAE.sharedCompanionKey.orEmpty(),
                "piH3Adapter2Step" to HubCompanionArtifacts.PI_H3_2STEP_ADAPTER.sharedCompanionKey.orEmpty(),
                "piH3Adapter4Step" to HubCompanionArtifacts.PI_H3_4STEP_ADAPTER.sharedCompanionKey.orEmpty(),
                "defaultSteps" to "2",
                "defaultCfg" to "1.0",
                "defaultShift" to "12.0",
                "defaultFps" to "24",
                "defaultFrames" to "22",
                "defaultWidth" to "480",
                "defaultHeight" to "288"
            )
            return LocalModelClassification(
                suggestedType = HubModelType.VideoWan,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = "minimax_h3",
                metadata = meta,
                expectedCompanionKeys = listOfNotNull(
                    HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K.sharedCompanionKey,
                    HubCompanionArtifacts.MINIMAX_H3_VIDEO_VAE.sharedCompanionKey,
                    HubCompanionArtifacts.MINIMAX_H3_AUDIO_VAE.sharedCompanionKey,
                    HubCompanionArtifacts.PI_H3_2STEP_ADAPTER.sharedCompanionKey,
                    HubCompanionArtifacts.PI_H3_4STEP_ADAPTER.sharedCompanionKey
                )
            )
        }

        // 3. Wan2.2 / Wan2.1 video diffusion GGUF (and UMT5 text encoder companion)
        if (lower.contains("umt5") && lower.contains("encoder")) {
            return LocalModelClassification(
                suggestedType = HubModelType.VideoWan,
                confidence = LocalImportConfidence.High,
                displayName = HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey ?: cleanStem,
                quantTag = quant,
                archHint = "companion",
                companionSharedKey = HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey
            )
        }
        if (lower.contains("wan2.2") || lower.contains("wan2_2") || lower.contains("wan2.1") || lower.contains("wan2_1") || arch in VIDEO_ARCHS) {
            val isWan22 = lower.contains("wan2.2") || lower.contains("wan2_2")
            val isTurbo = lower.contains("turbo") || lower.contains("lightx2v") || lower.contains("fast")
            val tae = if (isWan22) HubCompanionArtifacts.TAE_WAN2_2 else HubCompanionArtifacts.TAE_WAN2_1
            val meta = mapOf(
                "arch" to if (isWan22) "wan22_ti2v" else "wan21_t2v",
                "t5Companion" to HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey.orEmpty(),
                "taeCompanion" to tae.sharedCompanionKey.orEmpty(),
                "defaultSteps" to if (isTurbo) "4" else "10",
                "defaultCfg" to if (isTurbo) "1.0" else "5.0",
                "defaultShift" to if (isWan22) "5.0" else "3.0"
            )
            return LocalModelClassification(
                suggestedType = HubModelType.VideoWan,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = meta["arch"],
                metadata = meta,
                expectedCompanionKeys = listOfNotNull(
                    HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey,
                    tae.sharedCompanionKey
                )
            )
        }

        // 4.05 ESRGAN / RealESRGAN super-resolution upscalers & ONNX matting models
        if ((ext == "safetensors" || ext == "pth") &&
            (lower.contains("esrgan") || lower.contains("ultrasharp") || lower.contains("realesrgan") || lower.contains("upscal"))
        ) {
            return LocalModelClassification(
                suggestedType = HubModelType.ImageUpscaler,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = "esrgan"
            )
        }
        if (ext == "onnx" && (lower.contains("birefnet") || lower.contains("rmbg") || lower.contains("modnet") || lower.contains("u2net") || lower.contains("matting"))) {
            return LocalModelClassification(
                suggestedType = HubModelType.ImageMatting,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = "onnx_matting"
            )
        }

        // 4. Modular & single-file image diffusion checkpoints
        val modularImage = detectModularImageMetadata(lower)
        if (modularImage != null) {
            return LocalModelClassification(
                suggestedType = HubModelType.SdImage,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = modularImage.first["arch"],
                metadata = modularImage.first,
                expectedCompanionKeys = modularImage.second
            )
        }
        if (ext == "safetensors" || ext == "ckpt" || arch in IMAGE_ARCHS ||
            lower.contains("sdxl") || lower.contains("sd15") || lower.contains("sd_1.5") ||
            lower.contains("sd3") || lower.contains("dreamshaper") || lower.contains("juggernaut") ||
            lower.contains("realvis") || lower.contains("illustrious") || lower.contains("chroma")
        ) {
            return LocalModelClassification(
                suggestedType = HubModelType.SdImage,
                confidence = if (ext == "safetensors" || ext == "ckpt" || arch in IMAGE_ARCHS) LocalImportConfidence.High else LocalImportConfidence.Medium,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = arch ?: ext
            )
        }

        // 5. Music / Audio GGUF
        if (lower.contains("ace-step") || lower.contains("acestep") || lower.contains("yue") ||
            lower.contains("heartmula") || lower.contains("stable-audio") || lower.contains("stable_audio")
        ) {
            return LocalModelClassification(
                suggestedType = HubModelType.MusicAudio,
                confidence = LocalImportConfidence.Medium,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = arch
            )
        }

        // 5.2 Speech / TTS GGUF (audio.cpp native families)
        val speechFamily = SpeechFamily.detectFromName(lower)
        if (ext == "gguf" && speechFamily != null) {
            val meta = buildMap {
                put("family", speechFamily.wire)
                if (speechFamily == SpeechFamily.Qwen3Tts) {
                    val qwenVariant = when {
                        lower.contains("customvoice") || lower.contains("custom_voice") -> "customvoice"
                        lower.contains("voicedesign") || lower.contains("voice_design") -> "voicedesign"
                        else -> "base"
                    }
                    put("qwenVariant", qwenVariant)
                }
            }
            return LocalModelClassification(
                suggestedType = HubModelType.SpeechTts,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = speechFamily.wire,
                metadata = meta
            )
        }

        // 5.3 Speech-to-Speech / Omni Audio GGUF (LFM3-Audio / Ming-3.0-Audio)
        if (ext == "gguf" && (lower.contains("lfm3-audio") || lower.contains("lfm3_audio") ||
                lower.contains("ming-3.0-audio") || lower.contains("ming3_audio") || lower.contains("ming3-audio"))
        ) {
            val s2sFamily = if (lower.contains("lfm3")) AsrFamily.Lfm3Audio else AsrFamily.Ming3Audio
            return LocalModelClassification(
                suggestedType = HubModelType.SpeechS2S,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = s2sFamily.wire,
                metadata = mapOf("family" to s2sFamily.wire)
            )
        }

        // 5.4 Speech Recognition / ASR GGUF (audio.cpp native ASR families)
        val asrFamily = AsrFamily.detectFromName(lower)
        if (ext == "gguf" && asrFamily != null) {
            return LocalModelClassification(
                suggestedType = HubModelType.SpeechAsr,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = asrFamily.wire,
                metadata = mapOf("family" to asrFamily.wire)
            )
        }

        // 5.45 Document OCR VLM GGUF (PaddleOCR-VL / DeepSeek-OCR / dots.ocr)
        if (ext == "gguf" && (lower.contains("paddleocr") || lower.contains("deepseek-ocr") ||
                lower.contains("deepseek_ocr") || lower.contains("dotsocr") || lower.contains("dots.ocr"))
        ) {
            val flavor = OcrModelFlavor.detect(lower)
            return LocalModelClassification(
                suggestedType = HubModelType.DocumentOcr,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = flavor.wire,
                metadata = mapOf("ocrFlavor" to flavor.wire)
            )
        }

        // 5.5 Embedding GGUF models (BERT / BGE / Nomic-BERT / Qwen3-Embedding / E5 / GTE / MiniLM)
        val combinedNameForEmb = (lower + " " + (header?.modelName?.lowercase(Locale.ROOT) ?: "")).trim()
        if (arch in EMBEDDING_ARCHS ||
            combinedNameForEmb.contains("embedding") ||
            combinedNameForEmb.contains("bge-") || combinedNameForEmb.contains("bge_") ||
            combinedNameForEmb.contains("nomic-embed") || combinedNameForEmb.contains("m3e-") ||
            combinedNameForEmb.contains("gte-") || combinedNameForEmb.contains("e5-") ||
            combinedNameForEmb.contains("minilm")
        ) {
            return LocalModelClassification(
                suggestedType = HubModelType.Embedding,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = arch ?: "embedding"
            )
        }

        // 6. Decision models (Elephant-1 / OneJev)
        val combinedName = (lower + " " + (header?.modelName?.lowercase(Locale.ROOT) ?: "")).trim()
        if (combinedName.contains("elephant") || combinedName.contains("onejev")) {
            return LocalModelClassification(
                suggestedType = HubModelType.DecisionGguf,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = arch
            )
        }

        // 7. Standard GGUF Chat LLM (confirmed by header general.architecture)
        if (arch != null && arch in LLM_ARCHS) {
            return LocalModelClassification(
                suggestedType = HubModelType.GgufChat,
                confidence = LocalImportConfidence.High,
                displayName = formatLocalDisplayName(baseTitle, quant),
                quantTag = quant,
                archHint = arch
            )
        }

        // 8. Fallback for unrecognized GGUF
        return LocalModelClassification(
            suggestedType = HubModelType.GgufChat,
            confidence = if (header != null) LocalImportConfidence.Medium else LocalImportConfidence.Low,
            displayName = formatLocalDisplayName(baseTitle, quant),
            quantTag = quant,
            archHint = arch
        )
    }

    private fun detectCompanionSharedKey(lower: String): String? = when {
        lower.contains("pi_h3_2step") || lower.contains("pi-h3-2step") -> HubCompanionArtifacts.PI_H3_2STEP_ADAPTER.sharedCompanionKey
        lower.contains("pi_h3_4step") || lower.contains("pi-h3-4step") -> HubCompanionArtifacts.PI_H3_4STEP_ADAPTER.sharedCompanionKey
        lower.contains("minimax_h3_video_vae") -> HubCompanionArtifacts.MINIMAX_H3_VIDEO_VAE.sharedCompanionKey
        lower.contains("minimax_h3_audio_vae") -> HubCompanionArtifacts.MINIMAX_H3_AUDIO_VAE.sharedCompanionKey
        lower.contains("taew2_2") -> HubCompanionArtifacts.TAE_WAN2_2.sharedCompanionKey
        lower.contains("taew2_1") -> HubCompanionArtifacts.TAE_WAN2_1.sharedCompanionKey
        lower.contains("flux2") && lower.contains("ae") -> HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey
        lower == "ae.safetensors" || lower.contains("flux1_ae") || lower.contains("flux_ae") -> HubCompanionArtifacts.FLUX1_AE_VAE.sharedCompanionKey
        else -> null
    }

    private fun detectModularImageMetadata(lower: String): Pair<Map<String, String>, List<String>>? {
        val isBase = lower.contains("base")
        val isTurbo = lower.contains("turbo")
        return when {
            lower.contains("flux-3") || lower.contains("flux3") || lower.contains("flux_3") -> {
                val llm = HubCompanionArtifacts.QWEN3_VL_4B_INSTRUCT.sharedCompanionKey.orEmpty()
                val vae = HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey.orEmpty()
                mapOf(
                    "arch" to "flux3_klein",
                    "llmCompanion" to llm,
                    "vaeCompanion" to vae,
                    "supportsEdit" to "true",
                    "defaultSteps" to if (isBase) "20" else "16",
                    "defaultCfg" to if (isBase) "3.5" else "1.0"
                ) to listOf(llm, vae).filter { it.isNotEmpty() }
            }
            lower.contains("ernie-image") || lower.contains("ernie_image") -> {
                val llm = HubCompanionArtifacts.MINISTRAL_3_3B_INSTRUCT.sharedCompanionKey.orEmpty()
                val vae = HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey.orEmpty()
                mapOf(
                    "arch" to "ernie_image",
                    "llmCompanion" to llm,
                    "vaeCompanion" to vae,
                    "defaultSteps" to if (isTurbo) "8" else "20",
                    "defaultCfg" to if (isTurbo) "1.0" else "5.0"
                ) to listOf(llm, vae).filter { it.isNotEmpty() }
            }
            lower.contains("z-image") || lower.contains("z_image") -> {
                val llm = HubCompanionArtifacts.QWEN3_4B_INSTRUCT_2507.sharedCompanionKey.orEmpty()
                val vae = HubCompanionArtifacts.FLUX1_AE_VAE.sharedCompanionKey.orEmpty()
                mapOf(
                    "arch" to "z_image",
                    "llmCompanion" to llm,
                    "vaeCompanion" to vae,
                    "defaultSteps" to if (isTurbo) "8" else "20",
                    "defaultCfg" to if (isTurbo) "1.0" else "4.5"
                ) to listOf(llm, vae).filter { it.isNotEmpty() }
            }
            (lower.contains("flux-2") || lower.contains("flux2") || lower.contains("flux_2")) && lower.contains("9b") -> {
                val llm = HubCompanionArtifacts.QWEN3_8B_BASE_TE.sharedCompanionKey.orEmpty()
                val vae = HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey.orEmpty()
                mapOf(
                    "arch" to "flux2_klein_9b",
                    "llmCompanion" to llm,
                    "vaeCompanion" to vae,
                    "supportsEdit" to "true",
                    "defaultSteps" to if (isBase) "20" else "4",
                    "defaultCfg" to if (isBase) "4.0" else "1.0"
                ) to listOf(llm, vae).filter { it.isNotEmpty() }
            }
            lower.contains("flux-2") || lower.contains("flux2") || lower.contains("flux_2") -> {
                val llm = HubCompanionArtifacts.QWEN3_4B_BASE_TE.sharedCompanionKey.orEmpty()
                val vae = HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey.orEmpty()
                mapOf(
                    "arch" to "flux2_klein",
                    "llmCompanion" to llm,
                    "vaeCompanion" to vae,
                    "supportsEdit" to "true",
                    "defaultSteps" to if (isBase) "20" else "4",
                    "defaultCfg" to if (isBase) "4.0" else "1.0"
                ) to listOf(llm, vae).filter { it.isNotEmpty() }
            }
            else -> null
        }
    }

    private fun formatLocalDisplayName(base: String, quant: String?): String {
        val trimmed = base.trim().take(64)
        return if (!quant.isNullOrBlank() && !trimmed.contains(quant, ignoreCase = true)) {
            "$trimmed · $quant".take(80)
        } else {
            trimmed.take(80)
        }
    }

    private fun fileTypeToQuantTag(ft: Int): String? = when (ft) {
        0 -> "F32"
        1 -> "F16"
        2 -> "Q4_0"
        3 -> "Q4_1"
        7 -> "Q8_0"
        8 -> "Q5_0"
        9 -> "Q5_1"
        10 -> "Q2_K"
        11 -> "Q3_K_S"
        12 -> "Q3_K_M"
        13 -> "Q3_K_L"
        14 -> "Q4_K_S"
        15 -> "Q4_K_M"
        16 -> "Q5_K_S"
        17 -> "Q5_K_M"
        18 -> "Q6_K"
        19 -> "IQ2_XXS"
        20 -> "IQ2_XS"
        21 -> "Q2_K_S"
        22 -> "IQ3_XS"
        23 -> "IQ3_XXS"
        24 -> "IQ1_S"
        25 -> "IQ4_NL"
        26 -> "IQ3_S"
        27 -> "IQ3_M"
        28 -> "IQ2_S"
        29 -> "IQ2_M"
        30 -> "IQ4_XS"
        31 -> "IQ1_M"
        32 -> "BF16"
        else -> null
    }

    private fun readKeyOrSkip(dis: DataInputStream): String? {
        val len = readLongLE(dis)
        if (len < 0L || len > MAX_STRING_BYTES) throw EOFException("Invalid GGUF key length: $len")
        if (len > 128L) {
            skipExactly(dis, len)
            return null
        }
        val bytes = ByteArray(len.toInt())
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun readStringLE(dis: DataInputStream, maxBytes: Int = MAX_STRING_BYTES): String {
        val len = readLongLE(dis)
        if (len < 0L || len > 64L * 1024 * 1024) throw EOFException("Invalid GGUF string length: $len")
        if (len > maxBytes.toLong()) {
            skipExactly(dis, len)
            return ""
        }
        val bytes = ByteArray(len.toInt())
        dis.readFully(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun skipValue(dis: DataInputStream, valueType: Int, depth: Int, skipBudget: LongArray) {
        if (depth > MAX_SKIP_DEPTH) throw EOFException("GGUF array nesting exceeds $MAX_SKIP_DEPTH")
        if (--skipBudget[0] < 0L) throw EOFException("GGUF metadata skip budget exceeded")
        when (valueType) {
            TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> skipExactly(dis, 1)
            TYPE_UINT16, TYPE_INT16 -> skipExactly(dis, 2)
            TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> skipExactly(dis, 4)
            TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> skipExactly(dis, 8)
            TYPE_STRING -> {
                val len = readLongLE(dis)
                if (len < 0L || len > 64L * 1024 * 1024) throw EOFException("Invalid string len: $len")
                skipExactly(dis, len)
            }
            TYPE_ARRAY -> {
                val elemType = readIntLE(dis)
                val count = readLongLE(dis)
                if (count < 0L || count > MAX_ARRAY_ELEMENTS) throw EOFException("Invalid array count: $count")
                val fixed = fixedTypeSize(elemType)
                if (fixed > 0) {
                    skipExactly(dis, count * fixed)
                } else {
                    for (j in 0L until count) skipValue(dis, elemType, depth + 1, skipBudget)
                }
            }
            else -> throw EOFException("Unknown GGUF value type: $valueType")
        }
    }

    private fun fixedTypeSize(type: Int): Int = when (type) {
        TYPE_UINT8, TYPE_INT8, TYPE_BOOL -> 1
        TYPE_UINT16, TYPE_INT16 -> 2
        TYPE_UINT32, TYPE_INT32, TYPE_FLOAT32 -> 4
        TYPE_UINT64, TYPE_INT64, TYPE_FLOAT64 -> 8
        else -> -1
    }

    private fun skipExactly(dis: DataInputStream, bytes: Long) {
        var rem = bytes
        while (rem > 0L) {
            val skipped = dis.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                if (dis.read() == -1) throw EOFException("Unexpected EOF while skipping $bytes bytes")
                rem--
            }
        }
    }

    private fun readShortLE(dis: DataInputStream): Int {
        val b0 = dis.readUnsignedByte()
        val b1 = dis.readUnsignedByte()
        return b0 or (b1 shl 8)
    }

    private fun readIntLE(dis: DataInputStream): Int {
        val b0 = dis.readUnsignedByte()
        val b1 = dis.readUnsignedByte()
        val b2 = dis.readUnsignedByte()
        val b3 = dis.readUnsignedByte()
        return b0 or (b1 shl 8) or (b2 shl 16) or (b3 shl 24)
    }

    private fun readLongLE(dis: DataInputStream): Long {
        val lo = readIntLE(dis).toLong() and 0xFFFF_FFFFL
        val hi = readIntLE(dis).toLong() and 0xFFFF_FFFFL
        return lo or (hi shl 32)
    }
}
