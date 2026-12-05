package com.tiggy.qwenimage.data

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * Zero-dependency local TTS families compiled into unified `libyue2_jni.so` (`audio.cpp`).
 */
enum class SpeechFamily(
    val wire: String,
    val displayName: String,
    val supportsClone: Boolean,
    val supportsDesign: Boolean,
    val requiresReferenceForTts: Boolean = false,
    val supportsEmotionControls: Boolean = false,
    val supportsDialectControls: Boolean = false,
    val supportsBasicControls: Boolean = false,
    val defaultLanguages: List<String> = listOf("auto"),
    val builtInVoices: List<String> = emptyList()
) {
    Ming3Tts(
        wire = "ming3_tts",
        displayName = "Ming-3.0-tts 0.5B",
        supportsClone = true,
        supportsDesign = true,
        supportsEmotionControls = true,
        supportsDialectControls = true,
        supportsBasicControls = true,
        defaultLanguages = listOf("auto", "zh", "en", "ja", "ko", "de", "fr", "es"),
        builtInVoices = listOf("US_Emma", "US_James", "UK_George", "UK_Charlotte")
    ),
    MossTtsNano(
        wire = "moss_tts_nano",
        displayName = "MOSS-TTS-Nano 100M",
        supportsClone = true,
        supportsDesign = false,
        defaultLanguages = listOf("auto")
    ),
    MossTtsLocal(
        wire = "moss_tts_local",
        displayName = "MOSS-TTS-Local v1.5",
        supportsClone = true,
        supportsDesign = false,
        defaultLanguages = listOf("auto")
    ),
    BreezeTts(
        wire = "breeze_tts",
        displayName = "Breeze TTS 2",
        supportsClone = true,
        supportsDesign = true,
        defaultLanguages = listOf("auto", "zh", "en")
    ),
    VoxCpm2(
        wire = "voxcpm2",
        displayName = "VoxCPM2",
        supportsClone = true,
        supportsDesign = true,
        defaultLanguages = listOf("auto")
    ),
    Qwen3Tts(
        wire = "qwen3_tts",
        displayName = "Qwen3-TTS 12Hz",
        supportsClone = true,
        supportsDesign = true,
        defaultLanguages = listOf("auto", "zh", "en", "ja", "ko", "de", "fr", "ru", "pt", "es", "it"),
        builtInVoices = listOf("vivian", "serena", "ryan", "aiden", "dylan", "eric", "uncle_fu", "ono_anna", "sohee")
    ),
    GradiumPhonon(
        wire = "gradium_phonon",
        displayName = "Phonon 31M",
        supportsClone = false,
        supportsDesign = false,
        defaultLanguages = listOf("en"),
        builtInVoices = listOf("default")
    ),
    PocketTts(
        wire = "pocket_tts",
        displayName = "PocketTTS",
        supportsClone = true,
        supportsDesign = false,
        defaultLanguages = listOf("en", "fr", "de", "it", "pt", "es")
    );

    companion object {
        fun fromWire(value: String?): SpeechFamily =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) } ?: Ming3Tts

        fun detectFromName(nameOrPath: String): SpeechFamily? {
            val lower = nameOrPath.lowercase(Locale.ROOT)
            return when {
                lower.contains("ming-3") || lower.contains("ming3") || lower.contains("ming_3") -> Ming3Tts
                lower.contains("breeze-tts") || lower.contains("breeze_tts") -> BreezeTts
                lower.contains("moss-tts-nano") || lower.contains("moss_tts_nano") -> MossTtsNano
                lower.contains("moss-tts-local") || lower.contains("moss_tts_local") -> MossTtsLocal
                lower.contains("voxcpm2") || lower.contains("voxcpm-2") || lower.contains("voxcpm_2") -> VoxCpm2
                lower.contains("qwen3-tts") || lower.contains("qwen3_tts") -> Qwen3Tts
                lower.contains("phonon-31m") || lower.contains("phonon_31m") || lower.contains("gradium_phonon") -> GradiumPhonon
                lower.contains("pocket-tts") || lower.contains("pocket_tts") -> PocketTts
                else -> null
            }
        }
    }
}

enum class SpeechTaskMode(val wire: String) {
    Speak("tts"),
    Clone("clon"),
    Design("vdes");

    companion object {
        fun fromWire(value: String?): SpeechTaskMode =
            entries.firstOrNull { it.wire.equals(value, ignoreCase = true) || it.name.equals(value, ignoreCase = true) }
                ?: Speak
    }
}

data class SpeechSettings(
    val text: String = "",
    /** Empty selects built-in Ming-3.0-tts-0.5B Q8_0; otherwise a Hub SpeechTts model ID. */
    val modelId: String = "",
    val mode: SpeechTaskMode = SpeechTaskMode.Speak,
    /** Language hint (`auto`, `zh`, `en`, `ja`, `ko`, `de`, `fr`, `es`, ...). */
    val language: String = "auto",
    /** Built-in voice preset ID when supported (e.g. Ming `US_Emma`, Qwen3 `vivian`). */
    val voiceId: String = "",
    /** Natural-language voice design or style delivery instruction. */
    val instruct: String = "",
    /** Optional emotion label (Ming emotion template). */
    val emotion: String = "",
    /** Optional dialect (Ming dialect template: `cantonese`, `chuanyu dialect`). */
    val dialect: String = "",
    /** Optional categorical speed (Ming basic template: `慢速`, `中速`, `快速`). */
    val speed: String = "",
    /** Optional categorical pitch (Ming basic template: `低`, `中`, `高`). */
    val pitch: String = "",
    /** Normalized local WAV path prepared from user-picked reference audio. */
    val referenceAudioPath: String = "",
    /** User-visible label of the chosen reference audio clip. */
    val referenceAudioLabel: String = "",
    /** Optional transcript of the reference audio (improves acoustic prefix cloning). */
    val referenceText: String = "",
    val seed: Long = 1895L,
    val guidanceScale: Float = 2.0f,
    val useVulkan: Boolean = false,
    val threads: Int = 6
) {
    fun validate() {
        require(text.isNotBlank()) { "请输入要合成的文本" }
        require(text.length <= MAX_TEXT_CHARS) { "单次合成文本不能超过 $MAX_TEXT_CHARS 字" }
        require(threads in 2..8) { "线程数必须在 2 至 8 之间" }
        require(seed >= 0L) { "随机种子不能为负数" }
        require(guidanceScale.isFinite() && guidanceScale in 0f..10f) { "引导强度必须在 0 到 10 之间" }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("modelId", modelId)
        put("mode", mode.name)
        put("language", language)
        put("voiceId", voiceId)
        put("instruct", instruct)
        put("emotion", emotion)
        put("dialect", dialect)
        put("speed", speed)
        put("pitch", pitch)
        put("referenceAudioPath", referenceAudioPath)
        put("referenceAudioLabel", referenceAudioLabel)
        put("referenceText", referenceText)
        put("seed", seed)
        put("guidanceScale", guidanceScale.toDouble())
        put("useVulkan", useVulkan)
        put("threads", threads)
    }

    companion object {
        const val MAX_TEXT_CHARS = 4_000

        /** Ming-3.0-tts supported inline paralinguistic tags. */
        val MING_PARALINGUISTIC_TAGS = listOf(
            "[laughter]", "[sigh]", "[gasp]", "[cough]", "[clear_throat]",
            "[yawn]", "[snicker]", "[chuckle]", "[hmm]", "[uh]"
        )

        val MING_EMOTION_PRESETS = listOf("开心", "悲伤", "惊讶", "愤怒", "温柔", "严肃")

        fun fromJson(o: JSONObject): SpeechSettings = SpeechSettings(
            modelId = o.optString("modelId", ""),
            mode = SpeechTaskMode.fromWire(o.optString("mode")),
            language = o.optString("language", "auto").ifBlank { "auto" },
            voiceId = o.optString("voiceId", ""),
            instruct = o.optString("instruct", ""),
            emotion = o.optString("emotion", ""),
            dialect = o.optString("dialect", ""),
            speed = o.optString("speed", ""),
            pitch = o.optString("pitch", ""),
            referenceAudioPath = o.optString("referenceAudioPath", ""),
            referenceAudioLabel = o.optString("referenceAudioLabel", ""),
            referenceText = o.optString("referenceText", ""),
            seed = o.optLong("seed", 1895L).coerceAtLeast(0L),
            guidanceScale = o.optDouble("guidanceScale", 2.0).toFloat().coerceIn(0f, 10f),
            useVulkan = o.optBoolean("useVulkan", false),
            threads = o.optInt("threads", 6).coerceIn(2, 8)
        )
    }
}

data class SpeechClip(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val modelLabel: String,
    val familyWire: String = SpeechFamily.Ming3Tts.wire,
    val mode: SpeechTaskMode = SpeechTaskMode.Speak,
    val voiceSummary: String = "",
    val audioPath: String,
    val durationSec: Float,
    val sampleRate: Int = 44100,
    val elapsedSec: Float = 0f,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("text", text)
        put("modelLabel", modelLabel)
        put("familyWire", familyWire)
        put("mode", mode.name)
        put("voiceSummary", voiceSummary)
        put("audioPath", audioPath)
        put("durationSec", durationSec.toDouble())
        put("sampleRate", sampleRate)
        put("elapsedSec", elapsedSec.toDouble())
        put("createdAt", createdAt)
    }

    companion object {
        fun fromJson(o: JSONObject): SpeechClip = SpeechClip(
            id = o.optString("id", UUID.randomUUID().toString()),
            text = o.optString("text", ""),
            modelLabel = o.optString("modelLabel", "Ming-3.0-tts 0.5B"),
            familyWire = o.optString("familyWire", SpeechFamily.Ming3Tts.wire),
            mode = SpeechTaskMode.fromWire(o.optString("mode")),
            voiceSummary = o.optString("voiceSummary", ""),
            audioPath = o.optString("audioPath", ""),
            durationSec = o.optDouble("durationSec", 0.0).toFloat(),
            sampleRate = o.optInt("sampleRate", 44100),
            elapsedSec = o.optDouble("elapsedSec", 0.0).toFloat(),
            createdAt = o.optLong("createdAt", System.currentTimeMillis())
        )
    }
}

data class SpeechJob(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val modelLabel: String,
    val mode: SpeechTaskMode,
    val state: String = "running", // running, completed, failed, cancelled
    val progress: Float? = null,
    val stageDescription: String = "",
    val liveLogs: List<String> = emptyList(),
    val error: String? = null,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("text", text)
        put("modelLabel", modelLabel)
        put("mode", mode.name)
        put("state", state)
        if (progress != null) put("progress", progress.toDouble())
        put("stageDescription", stageDescription)
        put("liveLogs", JSONArray(liveLogs))
        put("error", error ?: "")
        put("createdAt", createdAt)
    }
}

/** A locally saved voice-cloning reference sample (live recorded or imported) for 1-tap reuse. */
data class SpeechVoiceProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val audioPath: String,
    val referenceText: String = "",
    val durationSec: Float = 0f,
    val createdAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("audioPath", audioPath)
        put("referenceText", referenceText)
        put("durationSec", durationSec.toDouble())
        put("createdAt", createdAt)
    }

    companion object {
        const val MAX_PROFILES = 32

        fun fromJson(json: JSONObject): SpeechVoiceProfile? {
            val path = json.optString("audioPath").trim()
            val name = json.optString("name").trim()
            if (path.isEmpty() || name.isEmpty()) return null
            return SpeechVoiceProfile(
                id = json.optString("id").ifBlank { UUID.randomUUID().toString() },
                name = name.take(40),
                audioPath = path,
                referenceText = json.optString("referenceText").take(800),
                durationSec = json.optDouble("durationSec", 0.0).toFloat().coerceAtLeast(0f),
                createdAt = json.optLong("createdAt", System.currentTimeMillis())
            )
        }

        fun parseList(raw: String?): List<SpeechVoiceProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
            return (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.let(::fromJson)
            }.take(MAX_PROFILES)
        }

        fun serializeList(profiles: List<SpeechVoiceProfile>): String =
            JSONArray().apply { profiles.take(MAX_PROFILES).forEach { put(it.toJson()) } }.toString()
    }
}

/** Curated short reading prompts for live microphone voice cloning (5-8 seconds each). */
data class VoiceClonePrompt(
    val id: String,
    val script: String,
    val sampleCloneText: String
)

object VoiceClonePrompts {
    val Presets: List<VoiceClonePrompt> = listOf(
        VoiceClonePrompt(
            id = "zh_natural",
            script = "今天的微风很舒服，我刚刚泡了一杯热茶，窗外的光线柔和地洒在桌面上，一切都很安静。",
            sampleCloneText = "你好，这是我在手机本地刚刚克隆出来的声音，全程离线完成，听起来自然吗？"
        ),
        VoiceClonePrompt(
            id = "zh_broadcast",
            script = "欢迎使用离线语音克隆功能，声音特征完全在手机本地实时提取，不需要上传任何个人录音。",
            sampleCloneText = "各位听众大家好，现在由我的本地克隆音色为你播报今日要点，清晰稳定且零延迟上传。"
        ),
        VoiceClonePrompt(
            id = "en_balanced",
            script = "The morning light felt calm and crisp as I read a few clear sentences to capture my natural voice.",
            sampleCloneText = "Hello! This voice was cloned locally right on my phone in seconds, completely offline."
        ),
        VoiceClonePrompt(
            id = "free",
            script = "",
            sampleCloneText = ""
        )
    )
}
