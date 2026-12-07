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
        val display = formatLocalDisplayName(baseTitle, quant)
        fun mk(
            type: HubModelType,
            conf: LocalImportConfidence = LocalImportConfidence.High,
            name: String = display,
            hint: String? = arch,
            meta: Map<String, String> = emptyMap(),
            compKey: String? = null,
            expectedComps: List<String> = emptyList(),
            mmproj: Boolean = false
        ) = LocalModelClassification(type, conf, name, quant, hint, meta, compKey, expectedComps, mmproj)

        val companionKey = detectCompanionSharedKey(lower)
        if (companionKey != null && ext == "safetensors") {
            return mk(if ("h3" in lower || "taew" in lower) HubModelType.VideoWan else HubModelType.SdImage, name = companionKey, hint = "companion", compKey = companionKey)
        }
        if (ext == "gguf" && ("mmproj" in lower || arch == "clip" || arch == "mmproj")) {
            return mk(HubModelType.GgufChat, hint = "mmproj", meta = mapOf("role" to "mmproj"), mmproj = true)
        }
        if ("minimax_h3" in lower || "minimax-h3" in lower || arch == "minimax_h3") {
            if ("qwen3vl" in lower || "qwen3-vl" in lower) {
                val ck = HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K.sharedCompanionKey
                return mk(HubModelType.VideoWan, name = ck ?: cleanStem, hint = "companion", compKey = ck)
            }
            val comps = listOf(HubCompanionArtifacts.MINIMAX_H3_TE_Q2_K, HubCompanionArtifacts.MINIMAX_H3_VIDEO_VAE, HubCompanionArtifacts.MINIMAX_H3_AUDIO_VAE, HubCompanionArtifacts.PI_H3_2STEP_ADAPTER, HubCompanionArtifacts.PI_H3_4STEP_ADAPTER)
            val meta = mapOf(
                "arch" to "minimax_h3", "h3Mode" to if ("ref2va" in lower) "ref2va" else "fl2va",
                "llmCompanion" to comps[0].sharedCompanionKey.orEmpty(), "vaeCompanion" to comps[1].sharedCompanionKey.orEmpty(),
                "audioVaeCompanion" to comps[2].sharedCompanionKey.orEmpty(), "piH3Adapter2Step" to comps[3].sharedCompanionKey.orEmpty(),
                "piH3Adapter4Step" to comps[4].sharedCompanionKey.orEmpty(),
                "defaultSteps" to "2", "defaultCfg" to "1.0", "defaultShift" to "12.0", "defaultFps" to "24", "defaultFrames" to "22", "defaultWidth" to "480", "defaultHeight" to "288"
            )
            return mk(HubModelType.VideoWan, hint = "minimax_h3", meta = meta, expectedComps = comps.mapNotNull { it.sharedCompanionKey })
        }
        if ("umt5" in lower && "encoder" in lower) {
            val ck = HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey
            return mk(HubModelType.VideoWan, name = ck ?: cleanStem, hint = "companion", compKey = ck)
        }
        if (listOf("wan2.2", "wan2_2", "wan2.1", "wan2_1").any { it in lower } || arch in VIDEO_ARCHS) {
            val isWan22 = "wan2.2" in lower || "wan2_2" in lower
            val isTurbo = "turbo" in lower || "lightx2v" in lower || "fast" in lower
            val tae = if (isWan22) HubCompanionArtifacts.TAE_WAN2_2 else HubCompanionArtifacts.TAE_WAN2_1
            val meta = mapOf(
                "arch" to if (isWan22) "wan22_ti2v" else "wan21_t2v",
                "t5Companion" to HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey.orEmpty(),
                "taeCompanion" to tae.sharedCompanionKey.orEmpty(),
                "defaultSteps" to if (isTurbo) "4" else "10", "defaultCfg" to if (isTurbo) "1.0" else "5.0", "defaultShift" to if (isWan22) "5.0" else "3.0"
            )
            return mk(HubModelType.VideoWan, hint = meta["arch"], meta = meta, expectedComps = listOfNotNull(HubCompanionArtifacts.UMT5_XXL_Q3_K_S.sharedCompanionKey, tae.sharedCompanionKey))
        }
        if ((ext == "safetensors" || ext == "pth") && listOf("esrgan", "ultrasharp", "realesrgan", "upscal").any { it in lower }) {
            return mk(HubModelType.ImageUpscaler, hint = "esrgan")
        }
        if (ext == "onnx" && listOf("birefnet", "rmbg", "modnet", "u2net", "matting").any { it in lower }) {
            return mk(HubModelType.ImageMatting, hint = "onnx_matting")
        }
        detectModularImageMetadata(lower)?.let { (meta, comps) ->
            return mk(HubModelType.SdImage, hint = meta["arch"], meta = meta, expectedComps = comps)
        }
        if (ext == "safetensors" || ext == "ckpt" || arch in IMAGE_ARCHS ||
            listOf("sdxl", "sd15", "sd_1.5", "sd3", "dreamshaper", "juggernaut", "realvis", "illustrious", "chroma").any { it in lower }
        ) {
            return mk(HubModelType.SdImage, conf = if (ext == "safetensors" || ext == "ckpt" || arch in IMAGE_ARCHS) LocalImportConfidence.High else LocalImportConfidence.Medium, hint = arch ?: ext)
        }
        if (listOf("ace-step", "acestep", "yue", "heartmula", "stable-audio", "stable_audio").any { it in lower }) {
            return mk(HubModelType.MusicAudio, conf = LocalImportConfidence.Medium)
        }
        if (ext == "gguf") {
            SpeechFamily.detectFromName(lower)?.let { sf ->
                val meta = buildMap {
                    put("family", sf.wire)
                    if (sf == SpeechFamily.Qwen3Tts) put("qwenVariant", when { "customvoice" in lower || "custom_voice" in lower -> "customvoice"; "voicedesign" in lower || "voice_design" in lower -> "voicedesign"; else -> "base" })
                }
                return mk(HubModelType.SpeechTts, hint = sf.wire, meta = meta)
            }
            if (listOf("lfm3-audio", "lfm3_audio", "ming-3.0-audio", "ming3_audio", "ming3-audio").any { it in lower }) {
                val sf = if ("lfm3" in lower) AsrFamily.Lfm3Audio else AsrFamily.Ming3Audio
                return mk(HubModelType.SpeechS2S, hint = sf.wire, meta = mapOf("family" to sf.wire))
            }
            AsrFamily.detectFromName(lower)?.let { af ->
                return mk(HubModelType.SpeechAsr, hint = af.wire, meta = mapOf("family" to af.wire))
            }
            if (listOf("paddleocr", "deepseek-ocr", "deepseek_ocr", "dotsocr", "dots.ocr").any { it in lower }) {
                val fl = OcrModelFlavor.detect(lower)
                return mk(HubModelType.DocumentOcr, hint = fl.wire, meta = mapOf("ocrFlavor" to fl.wire))
            }
        }
        val combinedName = "$lower ${header?.modelName?.lowercase(Locale.ROOT).orEmpty()}".trim()
        if (arch in EMBEDDING_ARCHS || listOf("embedding", "bge-", "bge_", "nomic-embed", "m3e-", "gte-", "e5-", "minilm").any { it in combinedName }) {
            return mk(HubModelType.Embedding, hint = arch ?: "embedding")
        }
        if ("elephant" in combinedName || "onejev" in combinedName) return mk(HubModelType.DecisionGguf)
        if (arch != null && arch in LLM_ARCHS) return mk(HubModelType.GgufChat)
        return mk(HubModelType.GgufChat, conf = if (header != null) LocalImportConfidence.Medium else LocalImportConfidence.Low)
    }

    private fun detectCompanionSharedKey(lower: String): String? = when {
        "pi_h3_2step" in lower || "pi-h3-2step" in lower -> HubCompanionArtifacts.PI_H3_2STEP_ADAPTER.sharedCompanionKey
        "pi_h3_4step" in lower || "pi-h3-4step" in lower -> HubCompanionArtifacts.PI_H3_4STEP_ADAPTER.sharedCompanionKey
        "minimax_h3_video_vae" in lower -> HubCompanionArtifacts.MINIMAX_H3_VIDEO_VAE.sharedCompanionKey
        "minimax_h3_audio_vae" in lower -> HubCompanionArtifacts.MINIMAX_H3_AUDIO_VAE.sharedCompanionKey
        "taew2_2" in lower -> HubCompanionArtifacts.TAE_WAN2_2.sharedCompanionKey
        "taew2_1" in lower -> HubCompanionArtifacts.TAE_WAN2_1.sharedCompanionKey
        "flux2" in lower && "ae" in lower -> HubCompanionArtifacts.FLUX2_AE_VAE.sharedCompanionKey
        lower == "ae.safetensors" || "flux1_ae" in lower || "flux_ae" in lower -> HubCompanionArtifacts.FLUX1_AE_VAE.sharedCompanionKey
        else -> null
    }

    private fun detectModularImageMetadata(lower: String): Pair<Map<String, String>, List<String>>? {
        val isBase = "base" in lower; val isTurbo = "turbo" in lower
        fun pair(arch: String, llmFile: HfDownloadFile, vaeFile: HfDownloadFile, steps: String, cfg: String, edit: Boolean = false): Pair<Map<String, String>, List<String>> {
            val llm = llmFile.sharedCompanionKey.orEmpty(); val vae = vaeFile.sharedCompanionKey.orEmpty()
            val meta = buildMap {
                put("arch", arch); put("llmCompanion", llm); put("vaeCompanion", vae)
                if (edit) put("supportsEdit", "true")
                put("defaultSteps", steps); put("defaultCfg", cfg)
            }
            return meta to listOf(llm, vae).filter(String::isNotEmpty)
        }
        return when {
            "flux-3" in lower || "flux3" in lower || "flux_3" in lower -> pair("flux3_klein", HubCompanionArtifacts.QWEN3_VL_4B_INSTRUCT, HubCompanionArtifacts.FLUX2_AE_VAE, if (isBase) "20" else "16", if (isBase) "3.5" else "1.0", edit = true)
            "ernie-image" in lower || "ernie_image" in lower -> pair("ernie_image", HubCompanionArtifacts.MINISTRAL_3_3B_INSTRUCT, HubCompanionArtifacts.FLUX2_AE_VAE, if (isTurbo) "8" else "20", if (isTurbo) "1.0" else "5.0")
            "z-image" in lower || "z_image" in lower -> pair("z_image", HubCompanionArtifacts.QWEN3_4B_INSTRUCT_2507, HubCompanionArtifacts.FLUX1_AE_VAE, if (isTurbo) "8" else "20", if (isTurbo) "1.0" else "4.5")
            ("flux-2" in lower || "flux2" in lower || "flux_2" in lower) && "9b" in lower -> pair("flux2_klein_9b", HubCompanionArtifacts.QWEN3_8B_BASE_TE, HubCompanionArtifacts.FLUX2_AE_VAE, if (isBase) "20" else "4", if (isBase) "4.0" else "1.0", edit = true)
            "flux-2" in lower || "flux2" in lower || "flux_2" in lower -> pair("flux2_klein", HubCompanionArtifacts.QWEN3_4B_BASE_TE, HubCompanionArtifacts.FLUX2_AE_VAE, if (isBase) "20" else "4", if (isBase) "4.0" else "1.0", edit = true)
            else -> null
        }
    }

    private fun formatLocalDisplayName(base: String, quant: String?): String =
        base.trim().take(64).let { if (!quant.isNullOrBlank() && !it.contains(quant, true)) "$it · $quant".take(80) else it.take(80) }

    private val FILE_TYPE_QUANT = mapOf(
        0 to "F32", 1 to "F16", 2 to "Q4_0", 3 to "Q4_1", 7 to "Q8_0", 8 to "Q5_0", 9 to "Q5_1",
        10 to "Q2_K", 11 to "Q3_K_S", 12 to "Q3_K_M", 13 to "Q3_K_L", 14 to "Q4_K_S", 15 to "Q4_K_M",
        16 to "Q5_K_S", 17 to "Q5_K_M", 18 to "Q6_K", 19 to "IQ2_XXS", 20 to "IQ2_XS", 21 to "Q2_K_S",
        22 to "IQ3_XS", 23 to "IQ3_XXS", 24 to "IQ1_S", 25 to "IQ4_NL", 26 to "IQ3_S", 27 to "IQ3_M",
        28 to "IQ2_S", 29 to "IQ2_M", 30 to "IQ4_XS", 31 to "IQ1_M", 32 to "BF16"
    )
    private fun fileTypeToQuantTag(ft: Int): String? = FILE_TYPE_QUANT[ft]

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
