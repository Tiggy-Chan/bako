package com.tiggy.bako.pets

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.zip.ZipInputStream

enum class PetMood(val spriteKey: String) {
    Idle("idle"),
    Thinking("thinking"),
    Working("working"),
    Approval("approval"),
    Happy("happy"),
    Sleepy("sleepy"),
    Error("approval")
}

data class PetQuotes(
    val idle: List<String> = emptyList(),
    val tapHead: List<String> = emptyList(),
    val tapFace: List<String> = emptyList(),
    val tapBody: List<String> = emptyList(),
    val dizzy: List<String> = emptyList(),
    val shake: List<String> = emptyList(),
    val thinking: List<String> = emptyList(),
    val working: List<String> = emptyList(),
    val approval: List<String> = emptyList(),
    val happy: List<String> = emptyList(),
    val sleepy: List<String> = emptyList()
) {
    fun pick(bucket: List<String>, fallback: String = ""): String =
        bucket.randomOrNull()?.takeIf { it.isNotBlank() } ?: fallback

    fun quoteForMood(mood: PetMood): String = when (mood) {
        PetMood.Idle -> pick(idle, "随时待命。")
        PetMood.Thinking -> pick(thinking, "思考中…")
        PetMood.Working -> pick(working, "工具运行中…")
        PetMood.Approval -> pick(approval, "需要你确认一下哦。")
        PetMood.Happy -> pick(happy, "完成啦！")
        PetMood.Sleepy -> pick(sleepy, "小憩一会儿…")
        PetMood.Error -> "刚刚遇到了一点状况，点我看看。"
    }

    companion object {
        private fun readList(obj: JSONObject?, key: String): List<String> {
            val arr = obj?.optJSONArray(key) ?: return emptyList()
            return (0 until arr.length()).mapNotNull { arr.optString(it).trim().takeIf(String::isNotEmpty) }
        }

        fun fromJson(obj: JSONObject?): PetQuotes = PetQuotes(
            idle = readList(obj, "idle"),
            tapHead = readList(obj, "tapHead"),
            tapFace = readList(obj, "tapFace"),
            tapBody = readList(obj, "tapBody"),
            dizzy = readList(obj, "dizzy"),
            shake = readList(obj, "shake"),
            thinking = readList(obj, "thinking"),
            working = readList(obj, "working"),
            approval = readList(obj, "approval"),
            happy = readList(obj, "happy"),
            sleepy = readList(obj, "sleepy")
        )
    }
}

data class PetPack(
    val id: String,
    val name: String,
    val nameEn: String,
    val subtitle: String,
    val subtitleEn: String,
    val packSource: String, // "official", "community", "imported", "diy"
    val nonCommercialOnly: Boolean,
    val accentHex: String,
    val artist: String,
    val license: String,
    val sourceUrl: String,
    val portraitFile: String,
    val sprites: Map<String, String>,
    val defaultVoiceId: String,
    val defaultEmotion: String,
    val defaultPersonaPrompt: String,
    val quotes: PetQuotes,
    val isAssetBacked: Boolean,
    val basePath: String // "pets/bako-chan" when asset-backed, or absolute dir path when file-backed
) {
    val isRemovable: Boolean get() = !isAssetBacked && (packSource == "imported" || packSource == "diy")

    fun resolvePortraitRef(): String = "$basePath/$portraitFile"

    fun resolveSpriteRef(mood: PetMood): String {
        val file = sprites[mood.spriteKey]
            ?: sprites["idle"]
            ?: sprites.values.firstOrNull()
            ?: portraitFile
        return "$basePath/$file"
    }
}

data class PetCustomization(
    val personaPromptOverride: String? = null,
    val voiceIdOverride: String? = null,
    val emotionOverride: String? = null,
    val voiceProfileId: String? = null
) {
    fun toJson(): JSONObject = JSONObject().apply {
        if (personaPromptOverride != null) put("personaPromptOverride", personaPromptOverride)
        if (voiceIdOverride != null) put("voiceIdOverride", voiceIdOverride)
        if (emotionOverride != null) put("emotionOverride", emotionOverride)
        if (voiceProfileId != null) put("voiceProfileId", voiceProfileId)
    }

    companion object {
        fun fromJson(o: JSONObject?): PetCustomization {
            if (o == null) return PetCustomization()
            return PetCustomization(
                personaPromptOverride = if (o.has("personaPromptOverride") && !o.isNull("personaPromptOverride")) o.optString("personaPromptOverride") else null,
                voiceIdOverride = if (o.has("voiceIdOverride") && !o.isNull("voiceIdOverride")) o.optString("voiceIdOverride") else null,
                emotionOverride = if (o.has("emotionOverride") && !o.isNull("emotionOverride")) o.optString("emotionOverride") else null,
                voiceProfileId = if (o.has("voiceProfileId") && !o.isNull("voiceProfileId")) o.optString("voiceProfileId") else null
            )
        }
    }
}

data class PetVoiceBinding(
    val voiceId: String,
    val emotion: String,
    val voiceProfileId: String
)

data class PetSettings(
    val enabledInApp: Boolean = true,
    val activePetId: String = DEFAULT_PET_ID,
    val scale: Float = 1.0f,
    val horizontalBias: Float = 0.84f,
    val quietMode: Boolean = false,
    val personaPromptEnabled: Boolean = true,
    val snoozeUntilMs: Long = 0L,
    val autoSpeakInRoom: Boolean = false
) {
    fun isSnoozed(nowMs: Long = System.currentTimeMillis()): Boolean = snoozeUntilMs > nowMs

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabledInApp", enabledInApp)
        put("activePetId", activePetId)
        put("scale", scale.toDouble())
        put("horizontalBias", horizontalBias.toDouble())
        put("quietMode", quietMode)
        put("personaPromptEnabled", personaPromptEnabled)
        put("snoozeUntilMs", snoozeUntilMs)
        put("autoSpeakInRoom", autoSpeakInRoom)
    }

    companion object {
        const val DEFAULT_PET_ID = "bako-chan"
        const val MIN_SCALE = 0.5f
        const val MAX_SCALE = 3.0f

        fun fromJson(raw: String?): PetSettings {
            if (raw.isNullOrBlank()) return PetSettings()
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return PetSettings()
            return PetSettings(
                enabledInApp = o.optBoolean("enabledInApp", true),
                activePetId = o.optString("activePetId", DEFAULT_PET_ID).ifBlank { DEFAULT_PET_ID },
                scale = o.optDouble("scale", 1.0).toFloat().coerceIn(MIN_SCALE, MAX_SCALE),
                horizontalBias = o.optDouble("horizontalBias", 0.84).toFloat().coerceIn(0.02f, 0.98f),
                quietMode = o.optBoolean("quietMode", false),
                personaPromptEnabled = o.optBoolean("personaPromptEnabled", true),
                snoozeUntilMs = o.optLong("snoozeUntilMs", 0L),
                autoSpeakInRoom = o.optBoolean("autoSpeakInRoom", false)
            )
        }
    }
}

/**
 * Process-wide live companion status snapshot shared across In-App Pet (M6),
 * Android System Floating Overlay Pet (M7), Companion Room & Home Screen Widget (M8).
 */
data class PetLiveStatus(
    val mood: PetMood = PetMood.Idle,
    val bubbleText: String? = null,
    val lastAssistantSnippet: String? = null,
    val activeConversationId: String? = null,
    val hasPendingApproval: Boolean = false,
    val pendingApprovalTool: String? = null,
    val pendingApprovalSummary: String? = null,
    val backgroundTaskLabel: String? = null,
    val backgroundTaskProgress: Float? = null,
    val updatedAtMs: Long = System.currentTimeMillis()
)

object PetPackParser {
    private const val MAX_ZIP_ENTRIES = 32
    private const val MAX_ZIP_TOTAL_ENTRIES = 64
    private const val MAX_ZIP_TOTAL_BYTES = 25L * 1024L * 1024L
    private val ALLOWED_IMAGE_EXTS = setOf("webp", "png", "jpg", "jpeg")
    private val SANITIZE_ID_REGEX = Regex("[^a-z0-9\\-_]")
    private val RESERVED_PET_IDS = setOf(
        PetSettings.DEFAULT_PET_ID, "gemini-chan", "deepseek-chan", "claude-chan", "gpt-chan",
        "kimi-chan", "glm-chan", "minimax-chan", "qwen-chan", "jev-chan"
    )

    fun parseManifest(
        jsonText: String,
        isAssetBacked: Boolean,
        basePath: String,
        fallbackId: String
    ): PetPack? {
        val o = runCatching { JSONObject(jsonText) }.getOrNull() ?: return null
        val id = sanitizeId(o.optString("id").ifBlank { fallbackId })
        if (id.isEmpty()) return null
        val spritesObj = o.optJSONObject("sprites")
        val sprites = linkedMapOf<String, String>()
        if (spritesObj != null) {
            val keys = spritesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next().trim().lowercase()
                val v = sanitizeRelativeFilename(spritesObj.optString(k))
                if (k.isNotEmpty() && v != null) sprites[k] = v
            }
        }
        val portrait = sanitizeRelativeFilename(o.optString("portrait"))
            ?: sprites["idle"]
            ?: sprites.values.firstOrNull()
            ?: return null
        if (sprites.isEmpty()) sprites["idle"] = portrait

        return PetPack(
            id = id,
            name = o.optString("name").ifBlank { id }.take(32),
            nameEn = o.optString("nameEn").ifBlank { o.optString("name").ifBlank { id } }.take(32),
            subtitle = o.optString("subtitle").take(80),
            subtitleEn = o.optString("subtitleEn").ifBlank { o.optString("subtitle") }.take(80),
            packSource = o.optString("packSource", if (isAssetBacked) "official" else "imported"),
            nonCommercialOnly = o.optBoolean("nonCommercialOnly", false),
            accentHex = o.optString("accentHex", "#3A6FE0").take(9),
            artist = o.optString("artist", "Unknown").take(120),
            license = o.optString("license", "User Imported").take(240),
            sourceUrl = o.optString("sourceUrl").take(240),
            portraitFile = portrait,
            sprites = sprites,
            defaultVoiceId = o.optString("defaultVoiceId", "US_Emma").ifBlank { "US_Emma" },
            defaultEmotion = o.optString("defaultEmotion", "温柔"),
            defaultPersonaPrompt = o.optString("defaultPersonaPrompt").take(1200),
            quotes = PetQuotes.fromJson(o.optJSONObject("quotes")),
            isAssetBacked = isAssetBacked,
            basePath = basePath
        )
    }

    fun buildManifestJson(
        id: String,
        name: String,
        subtitle: String,
        packSource: String,
        artist: String,
        license: String,
        portraitFile: String,
        sprites: Map<String, String>,
        personaPrompt: String,
        voiceId: String = "US_Emma",
        emotion: String = "温柔"
    ): String = JSONObject().apply {
        put("id", sanitizeId(id))
        put("name", name.take(32))
        put("nameEn", name.take(32))
        put("subtitle", subtitle.take(80))
        put("subtitleEn", subtitle.take(80))
        put("packSource", packSource)
        put("nonCommercialOnly", false)
        put("accentHex", "#3A6FE0")
        put("artist", artist)
        put("license", license)
        put("sourceUrl", "")
        put("portrait", portraitFile)
        put("sprites", JSONObject().apply { sprites.forEach { (k, v) -> put(k, v) } })
        put("defaultVoiceId", voiceId)
        put("defaultEmotion", emotion)
        put("defaultPersonaPrompt", personaPrompt.take(1200))
        put(
            "quotes",
            JSONObject().apply {
                put("idle", JSONArray(listOf("我准备好了，今天想做什么？", "随时可以开始。")))
                put("tapHead", JSONArray(listOf("嘿嘿，轻一点哦。", "收到你的拍拍啦。")))
                put("tapFace", JSONArray(listOf("别戳脸啦～", "怎么了？")))
                put("tapBody", JSONArray(listOf("有什么任务直接交给我吧。")))
                put("dizzy", JSONArray(listOf("呜哇，转晕了……")))
                put("shake", JSONArray(listOf("好晃呀，稳住稳住！")))
                put("thinking", JSONArray(listOf("正在思考中…")))
                put("working", JSONArray(listOf("工具处理中…")))
                put("approval", JSONArray(listOf("这个操作需要你确认哦。")))
                put("happy", JSONArray(listOf("完成啦！")))
                put("sleepy", JSONArray(listOf("先休息一会儿…")))
            }
        )
    }.toString(2)

    /**
     * Extracts and validates a user-provided `.zip` PetPack safely against Zip-Slip traversal
     * and decompression bombs, auto-synthesizing `pet.json` when a pack contains raw images only.
     */
    fun extractZipPack(zipInput: InputStream, customPetsRoot: File, fallbackDisplayName: String): Result<PetPack> =
        runCatching {
            customPetsRoot.mkdirs()
            val stagingDir = File(customPetsRoot, "tmp_${UUID.randomUUID().toString().take(8)}").apply { mkdirs() }
            try {
                var totalEntryCount = 0
                var entryCount = 0
                var totalBytes = 0L
                val extractedImages = mutableListOf<String>()
                var manifestJson: String? = null

                ZipInputStream(zipInput).use { zis ->
                    val buf = ByteArray(8192)
                    while (true) {
                        val entry = zis.nextEntry ?: break
                        totalEntryCount++
                        require(totalEntryCount <= MAX_ZIP_TOTAL_ENTRIES) { "角色包条目数量超过限制（最多 $MAX_ZIP_TOTAL_ENTRIES 项）" }
                        val rawName = entry.name.replace('\\', '/')
                        val segs = rawName.split('/')
                        require(!rawName.startsWith("/") && segs.none { it == ".." || it == "." }) { "角色包包含非法路径：$rawName" }
                        if (entry.isDirectory) {
                            zis.closeEntry()
                            continue
                        }
                        entryCount++
                        require(entryCount <= MAX_ZIP_ENTRIES) { "角色包文件数量超过限制（最多 $MAX_ZIP_ENTRIES 个）" }
                        val leafName = rawName.substringAfterLast('/').trim()
                        if (leafName.isEmpty() || leafName.startsWith(".") || rawName.startsWith("__MACOSX/")) {
                            zis.closeEntry()
                            continue
                        }
                        val ext = leafName.substringAfterLast('.', "").lowercase()
                        val isManifest = leafName.equals("pet.json", ignoreCase = true)
                        if (!isManifest && ext !in ALLOWED_IMAGE_EXTS) {
                            zis.closeEntry()
                            continue
                        }

                        val baos = ByteArrayOutputStream()
                        while (true) {
                            val n = zis.read(buf)
                            if (n <= 0) break
                            totalBytes += n
                            require(totalBytes <= MAX_ZIP_TOTAL_BYTES) { "角色包解压体积超过 25 MB 限制" }
                            baos.write(buf, 0, n)
                        }
                        val bytes = baos.toByteArray()
                        if (isManifest) {
                            manifestJson = String(bytes, StandardCharsets.UTF_8)
                        } else {
                            val safeFile = sanitizeRelativeFilename(leafName)
                                ?: throw IllegalArgumentException("非法图片文件名：$leafName")
                            val target = File(stagingDir, safeFile)
                            require(target.canonicalPath.startsWith(stagingDir.canonicalPath + File.separator)) {
                                "路径越界"
                            }
                            target.writeBytes(bytes)
                            extractedImages += safeFile
                        }
                        zis.closeEntry()
                    }
                }

                require(extractedImages.isNotEmpty()) { "角色包中未找到有效图片（支持 WebP/PNG/JPG）" }
                val fallbackId = "user_${UUID.randomUUID().toString().replace("-", "").take(8)}"
                val finalManifestText = manifestJson ?: run {
                    val portrait = extractedImages.firstOrNull { it.startsWith("portrait", true) } ?: extractedImages.first()
                    val idle = extractedImages.firstOrNull { it.startsWith("idle", true) } ?: portrait
                    val sprites = linkedMapOf("idle" to idle)
                    for (state in listOf("thinking", "working", "happy", "approval", "sleepy")) {
                        extractedImages.firstOrNull { it.startsWith(state, true) }?.let { sprites[state] = it }
                    }
                    buildManifestJson(
                        id = fallbackId,
                        name = fallbackDisplayName.substringBeforeLast('.').ifBlank { "自定义角色" },
                        subtitle = "用户导入角色包",
                        packSource = "imported",
                        artist = "User Imported",
                        license = "User Imported",
                        portraitFile = portrait,
                        sprites = sprites,
                        personaPrompt = "你是用户导入的桌面伙伴，说话自然简洁、真诚可靠。"
                    )
                }

                val parsedPreview = parseManifest(finalManifestText, false, stagingDir.absolutePath, fallbackId)
                    ?: throw IllegalArgumentException("pet.json 格式无效")
                // Verify referenced files exist
                require(File(stagingDir, parsedPreview.portraitFile).isFile) {
                    "角色包缺少立绘文件：${parsedPreview.portraitFile}"
                }

                val targetId = if (parsedPreview.id in RESERVED_PET_IDS) fallbackId else parsedPreview.id
                val finalDir = File(customPetsRoot, targetId)
                if (finalDir.exists()) finalDir.deleteRecursively()
                File(stagingDir, "pet.json").writeText(finalManifestText)
                check(stagingDir.renameTo(finalDir)) { "无法保存角色包目录" }

                parseManifest(
                    jsonText = File(finalDir, "pet.json").readText(),
                    isAssetBacked = false,
                    basePath = finalDir.absolutePath,
                    fallbackId = targetId
                )?.copy(id = targetId, packSource = "imported")
                    ?: throw IllegalStateException("角色包保存后解析失败")
            } catch (t: Throwable) {
                stagingDir.deleteRecursively()
                throw t
            }
        }

    fun sanitizeId(raw: String): String =
        raw.trim().lowercase().replace(SANITIZE_ID_REGEX, "-").trim('-').take(40)

    fun sanitizeRelativeFilename(raw: String?): String? {
        val clean = raw?.trim()?.replace('\\', '/') ?: return null
        if (clean.isEmpty() || clean.contains('/') || clean.contains("..")) return null
        val ext = clean.substringAfterLast('.', "").lowercase()
        if (ext !in ALLOWED_IMAGE_EXTS) return null
        return clean
    }
}
