package com.tiggy.bako.pets

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import com.tiggy.bako.BuildConfig
import com.tiggy.bako.peer.ComputeTargetManager
import com.tiggy.bako.pets.room.CompanionRoomStore
import com.tiggy.bako.pets.widget.CompanionAppWidgetProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

data class PetManagerState(val packs: List<PetPack> = emptyList(), val settings: PetSettings = PetSettings(), val customizations: Map<String, PetCustomization> = emptyMap(),
    val liveStatus: PetLiveStatus = PetLiveStatus(), val importing: Boolean = false, val diyRunning: Boolean = false, val diyStage: String = "", val error: String? = null) {
    val activePet: PetPack? get() = packs.firstOrNull { it.id == settings.activePetId } ?: packs.firstOrNull()
    fun customizationFor(petId: String): PetCustomization = customizations[petId] ?: PetCustomization()
    fun effectivePersonaPrompt(pet: PetPack? = activePet): String {
        val p = pet ?: return ""; return customizations[p.id]?.personaPromptOverride?.takeIf { it.isNotBlank() }
            ?: p.defaultPersonaPrompt
    }
    fun effectiveVoiceBinding(pet: PetPack? = activePet): PetVoiceBinding {
        val p = pet; val c = p?.let { customizations[it.id] }
        return PetVoiceBinding(voiceId = c?.voiceIdOverride ?: p?.defaultVoiceId ?: "US_Emma",
            emotion = c?.emotionOverride?.takeIf { it.isNotBlank() } ?: p?.defaultEmotion ?: "温柔", voiceProfileId = c?.voiceProfileId.orEmpty())
    }
}

/**
 * Application-wide clean-room PetPack repository & live companion status hub.
 *
 * Dual-flavor asset boundary:
 * - `app/src/main/assets/pets/` contains official Bako-chan packs (`bako-chan` and seasonal outfits
 *   `bako-christmas-santa`, `bako-christmas-elf`, `bako-christmas-snow`) shipped in BOTH `community` and `playStore`.
 * - `app/src/community/assets/pets/` is shipped ONLY in `community` (and double-gated by
 *   `BuildConfig.ENABLE_COMMUNITY_PETS`).
 * - User `.zip` packs & DIY MOSS+BiRefNet generated pets live under `filesDir/custom_pets/` in both flavors.
 */
object PetRepository {
    private const val PREFS_NAME = "bako_pets_prefs"
    private const val KEY_SETTINGS = "pet_settings_json"
    private const val KEY_CUSTOMIZATIONS = "pet_customizations_json"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(PetManagerState())
    val state: StateFlow<PetManagerState> = _state.asStateFlow()
    @Volatile private var initialized = false
    @Volatile private var appContext: Context? = null
    @Volatile private var approvalResolver: ((Boolean) -> Unit)? = null
    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext; appContext = ctx
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE); val settings = PetSettings.fromJson(prefs.getString(KEY_SETTINGS, null))
                    val customizations = parseCustomizations(prefs.getString(KEY_CUSTOMIZATIONS, null))
                    val seedPack = loadSingleAssetPackSync(ctx, settings.activePetId)
                        ?: if (settings.activePetId != PetSettings.DEFAULT_PET_ID) loadSingleAssetPackSync(ctx, PetSettings.DEFAULT_PET_ID) else null
                    val initialPacks = if (seedPack != null) listOf(seedPack) else emptyList()
                    _state.update { it.copy(packs = initialPacks, settings = settings, customizations = customizations) }
                    initialized = true; scope.launch { reloadPacksInternal(ctx) }
                }
            }
        }
    }
    private fun loadSingleAssetPackSync(ctx: Context, petId: String): PetPack? {
        if (petId.isBlank() || petId.contains('/') || petId.contains("..")) return null
        val raw = runCatching { ctx.assets.open("pets/$petId/pet.json").bufferedReader().use { it.readText() } }.getOrNull() ?: return null
        val pack = PetPackParser.parseManifest(raw, isAssetBacked = true, basePath = "pets/$petId", fallbackId = petId) ?: return null
        if (pack.nonCommercialOnly && !BuildConfig.ENABLE_COMMUNITY_PETS) return null
        return pack
    }
    fun reloadPacks(context: Context) { ensureInitialized(context); scope.launch { reloadPacksInternal(context.applicationContext) } }
    private fun reloadPacksInternal(ctx: Context) {
        val loaded = mutableListOf<PetPack>()
        // 1. Bundled assets under assets/pets/<id>/pet.json
        val assetDirs = runCatching { ctx.assets.list("pets").orEmpty().sorted() }.getOrDefault(emptyList())
        for (dirName in assetDirs) {
            val manifestPath = "pets/$dirName/pet.json"; val raw = runCatching { ctx.assets.open(manifestPath).bufferedReader().use { it.readText() } }.getOrNull() ?: continue
            val pack = PetPackParser.parseManifest(raw, isAssetBacked = true, basePath = "pets/$dirName", fallbackId = dirName) ?: continue
            if (pack.nonCommercialOnly && !BuildConfig.ENABLE_COMMUNITY_PETS) continue
            loaded += pack
        }
        // 2. User imported / DIY packs under filesDir/custom_pets/<id>/pet.json
        val customRoot = File(ctx.filesDir, "custom_pets")
        if (customRoot.isDirectory) {
            customRoot.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { dir ->
                val manifestFile = File(dir, "pet.json")
                if (!manifestFile.isFile) return@forEach
                val raw = runCatching { manifestFile.readText() }.getOrNull() ?: return@forEach
                val parsed = PetPackParser.parseManifest(raw, isAssetBacked = false, basePath = dir.absolutePath, fallbackId = dir.name) ?: return@forEach
                val safeId = if (parsed.id in PetPackParser.RESERVED_PET_IDS) "user_${dir.name.take(32)}" else parsed.id
                val safeSource = if (parsed.packSource == "diy") "diy" else "imported"
                loaded += parsed.copy(id = safeId, packSource = safeSource, nonCommercialOnly = false)
            }
        }
        // Keep default seasonal Bako-chan pinned first, then other official outfits, then custom, then community alphabetical
        val ordered = loaded.sortedWith(
            compareBy<PetPack> {
                when {
                    it.id == PetSettings.DEFAULT_PET_ID -> 0
                    it.packSource == "official" -> 1
                    it.packSource == "diy" || it.packSource == "imported" -> 2
                    else -> 3
                }
            }.thenBy {
                when (it.id) {
                    PetSettings.CLASSIC_BAKO_ID -> 0
                    "bako-christmas-elf" -> 1
                    "bako-christmas-snow" -> 2
                    else -> 3
                }
            }.thenBy { it.name }
        )
        _state.update { cur ->
            val activeValid = ordered.any { it.id == cur.settings.activePetId }; val nextSettings = if (activeValid || ordered.isEmpty()) cur.settings else cur.settings.copy(activePetId = ordered.first().id)
            cur.copy(packs = ordered, settings = nextSettings)
        }
    }
    fun updateSettings(context: Context, transform: (PetSettings) -> PetSettings) {
        ensureInitialized(context); val ctx = context.applicationContext; var nextSnapshot: PetSettings? = null
        _state.update { cur ->
            val next = transform(cur.settings).let { it.copy(scale = it.scale.coerceIn(PetSettings.MIN_SCALE, PetSettings.MAX_SCALE), horizontalBias = it.horizontalBias.coerceIn(0.02f, 0.98f)) }
            nextSnapshot = next; cur.copy(settings = next)
        }
        nextSnapshot?.let { snap -> ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_SETTINGS, snap.toJson().toString()).apply() }
    }
    fun selectPet(context: Context, petId: String) { updateSettings(context) { it.copy(activePetId = petId, snoozeUntilMs = 0L) }; runCatching { CompanionAppWidgetProvider.requestRefresh(context) } }
    fun snoozeOneHour(context: Context) { updateSettings(context) { it.copy(snoozeUntilMs = System.currentTimeMillis() + 60L * 60L * 1000L) } }
    fun clearSnooze(context: Context) { updateSettings(context) { it.copy(snoozeUntilMs = 0L) } }
    fun updateCustomization(context: Context, petId: String, customization: PetCustomization) {
        ensureInitialized(context); val ctx = context.applicationContext; var mapSnapshot: Map<String, PetCustomization> = emptyMap()
        _state.update { cur -> val updated = cur.customizations + (petId to customization); mapSnapshot = updated; cur.copy(customizations = updated) }; persistCustomizations(ctx, mapSnapshot)
    }
    fun clearError() { _state.update { it.copy(error = null) } }
    /**
     * Returns an optional persona block appended cleanly to Bako's system prompt when enabled,
     * preserving the user's own system instructions.
     */
    fun effectiveSystemPromptSuffix(): String {
        val st = _state.value; val pet = st.activePet ?: return ""; val sb = StringBuilder()
        if (st.settings.personaPromptEnabled) {
            val persona = st.effectivePersonaPrompt(pet).trim()
            if (persona.isNotEmpty()) { sb.append("\n\n[Active Companion Persona: ${pet.name}]\n").append(persona) }
        }
        sb.append(CompanionRoomStore.formatMemoryPromptBlock(pet.id)); return sb.toString()
    }
    /** Publishes real-time chat/agent/background status so In-App Pet, Floating Overlay, and Widget stay synced. */
    fun publishLiveStatus(transform: (PetLiveStatus) -> PetLiveStatus) {
        _state.update { cur -> cur.copy(liveStatus = transform(cur.liveStatus).copy(updatedAtMs = System.currentTimeMillis())) }
        appContext?.let { ctx -> runCatching { CompanionAppWidgetProvider.requestRefresh(ctx) } }
    }
    fun registerApprovalResolver(handler: ((Boolean) -> Unit)?) { approvalResolver = handler }
    fun resolvePendingApproval(approved: Boolean): Boolean { val handler = approvalResolver ?: return false; handler(approved); return true }
    fun importZipPack(context: Context, uri: Uri, onComplete: (Result<PetPack>) -> Unit = {}) {
        ensureInitialized(context); val ctx = context.applicationContext; _state.update { it.copy(importing = true, error = null) }
        scope.launch {
            val displayName = resolveDisplayName(ctx, uri)
            val result = runCatching {
                val input = ctx.contentResolver.openInputStream(uri) ?: throw IllegalStateException("无法读取所选角色包文件")
                input.use { stream -> PetPackParser.extractZipPack(stream, File(ctx.filesDir, "custom_pets"), displayName).getOrThrow() }
            }
            result.onSuccess { pack ->
                reloadPacksInternal(ctx); selectPet(ctx, pack.id); _state.update { it.copy(importing = false, error = null) }
            }.onFailure { err ->
                _state.update { it.copy(importing = false, error = err.message ?: "导入角色包失败") }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }
    /**
     * One-click local (or connected remote Bako peer) DIY companion creator:
     * generates character art -> runs BiRefNet background cutout -> trims alpha bounds -> installs custom PetPack.
     */
    fun createDiyPet(context: Context, name: String, visualPrompt: String, personaPrompt: String, onComplete: (Result<PetPack>) -> Unit = {}) {
        ensureInitialized(context); val ctx = context.applicationContext; val cleanName = name.trim().ifEmpty { "自制伙伴" }.take(24); val cleanPrompt = visualPrompt.trim()
        if (cleanPrompt.isEmpty()) {
            _state.update { it.copy(error = "请输入角色外观描述") }
            return
        }
        _state.update { it.copy(diyRunning = true, diyStage = "正在生成角色原画…", error = null) }
        scope.launch {
            val result = runCatching {
                val backend = ComputeTargetManager.backendFor(ctx); val fullPrompt = "cute anime chibi character full body standing, clean solid pure white background, centered, crisp lineart, $cleanPrompt"
                val genOut = backend.generateImage(prompt = fullPrompt, width = 512, height = 512, steps = 4, onProgress = { stage -> _state.update { it.copy(diyStage = "生图：$stage") } })
                _state.update { it.copy(diyStage = "正在调用 BiRefNet 精细抠图…") }
                val cutOut = runCatching {
                    backend.cutoutImage(genOut.file) { stage -> _state.update { it.copy(diyStage = "抠图：$stage") } }
                }.getOrElse {
                    // Fallback: if BiRefNet isn't installed yet, keep generated image rather than failing completely
                    genOut
                }
                val petId = "diy_${UUID.randomUUID().toString().replace("-", "").take(8)}"; val destDir = File(ctx.filesDir, "custom_pets/$petId").apply { mkdirs() }
                val portraitFile = File(destDir, "portrait.png"); val idleFile = File(destDir, "idle.png"); saveTrimmedTransparentPng(cutOut.file, portraitFile, maxSide = 768)
                saveTrimmedTransparentPng(cutOut.file, idleFile, maxSide = 384)
                val manifestText = PetPackParser.buildManifestJson(id = petId, name = cleanName, subtitle = "Bako 本地自制角色", packSource = "diy",
                    artist = "Created with Bako On-Device Studio", license = "User Created", portraitFile = "portrait.png", sprites = mapOf("idle" to "idle.png"),
                    personaPrompt = personaPrompt.trim().ifEmpty { "你是「$cleanName」，用户用 Bako 本地生图亲手创造的专属伙伴。性格温和自然、回答简洁清晰。" })
                File(destDir, "pet.json").writeText(manifestText); PetPackParser.parseManifest(manifestText, isAssetBacked = false, basePath = destDir.absolutePath, fallbackId = petId)
                    ?: throw IllegalStateException("保存自制角色失败")
            }
            result.onSuccess { pack ->
                reloadPacksInternal(ctx); selectPet(ctx, pack.id); _state.update { it.copy(diyRunning = false, diyStage = "", error = null) }
            }.onFailure { err ->
                _state.update { it.copy(diyRunning = false, diyStage = "", error = err.message ?: "自制角色失败（请确认已就绪本机/远端生图与抠图模型）") }
            }
            withContext(Dispatchers.Main) { onComplete(result) }
        }
    }
    fun deleteCustomPet(context: Context, petId: String) {
        ensureInitialized(context); val ctx = context.applicationContext; val pack = _state.value.packs.firstOrNull { it.id == petId } ?: return
        if (!pack.isRemovable) return
        scope.launch { runCatching { File(pack.basePath).deleteRecursively() }; reloadPacksInternal(ctx) }
    }
    /** Imports and validates a user `.vrm` or `.glb` 3D avatar file for the given character. */
    fun importCustom3dAvatar(context: Context, petId: String, uri: Uri, onComplete: (Result<String>) -> Unit = {}) {
        ensureInitialized(context); val ctx = context.applicationContext
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(ctx.filesDir, "custom_3d").apply { mkdirs() }
                    val safeId = petId.replace(Regex("[^A-Za-z0-9_-]"), "_").ifBlank { "avatar" }
                    val tmp = File(dir, "$safeId.part.glb")
                    ctx.contentResolver.openInputStream(uri)?.use { inp ->
                        tmp.outputStream().use { out ->
                            val buf = ByteArray(64 * 1024); var total = 0L
                            while (true) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                total += n
                                require(total <= com.tiggy.bako.pets.stage3d.GlbVrmLoader.MAX_FILE_BYTES) { "3D 模型不能超过 40 MB" }
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: throw IllegalStateException("无法读取所选 3D 模型文件")
                    val parsed = com.tiggy.bako.pets.stage3d.GlbVrmLoader.loadFromFile(tmp).getOrThrow()
                    val dest = File(dir, "$safeId.glb")
                    if (dest.exists()) dest.delete()
                    check(tmp.renameTo(dest)) { "保存 3D 角色文件失败" }
                    val prev = _state.value.customizationFor(petId)
                    updateCustomization(ctx, petId, prev.copy(model3dPath = dest.absolutePath))
                    val tag = if (parsed.isVrm) "VRM" else "GLB"
                    "已绑定 $tag 3D 形象（${parsed.triangleCount} 面）"
                }
            }
            withContext(Dispatchers.Main) { onComplete(res) }
        }
    }
    /** Loads the active 3D `.glb`/`.vrm` scene for [pet], falling back to built-in Bako-chan 3D asset. */
    suspend fun loadAvatar3dScene(context: Context, pet: PetPack?): com.tiggy.bako.pets.stage3d.AvatarScene3d? = withContext(Dispatchers.IO) {
        val ctx = context.applicationContext
        val customPath = pet?.let { _state.value.customizationFor(it.id).model3dPath }?.takeIf { it.isNotBlank() }
        if (customPath != null) {
            val f = File(customPath)
            if (f.isFile) {
                com.tiggy.bako.pets.stage3d.GlbVrmLoader.loadFromFile(f).getOrNull()?.let { return@withContext it }
            }
        }
        val assetPath = if (pet?.id == PetSettings.CLASSIC_BAKO_ID) "pets/bako-chan/bako_chan_3d.glb" else null
        if (assetPath != null) {
            runCatching { ctx.assets.open(assetPath).use { com.tiggy.bako.pets.stage3d.GlbVrmLoader.loadFromStream(it).getOrNull() } }.getOrNull()
        } else null
    }
    private fun saveTrimmedTransparentPng(source: File, dest: File, maxSide: Int) {
        val raw = BitmapFactory.decodeFile(source.absolutePath) ?: run { source.copyTo(dest, overwrite = true); return }
        try {
            val w = raw.width; val h = raw.height; val pixels = IntArray(w * h); raw.getPixels(pixels, 0, w, 0, 0, w, h); var minX = w; var minY = h; var maxX = -1; var maxY = -1
            for (y in 0 until h) {
                val rowOff = y * w
                for (x in 0 until w) {
                    val alpha = (pixels[rowOff + x] ushr 24) and 0xFF
                    if (alpha > 16) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            val cropped = if (maxX >= minX && maxY >= minY) {
                val pad = 8; val x0 = (minX - pad).coerceAtLeast(0); val y0 = (minY - pad).coerceAtLeast(0); val cw = (maxX + pad - x0 + 1).coerceAtMost(w - x0)
                val ch = (maxY + pad - y0 + 1).coerceAtMost(h - y0); Bitmap.createBitmap(raw, x0, y0, cw, ch)
            } else { raw }
            val finalBmp = if (maxOf(cropped.width, cropped.height) > maxSide) {
                val scale = maxSide.toFloat() / maxOf(cropped.width, cropped.height)
                Bitmap.createScaledBitmap(cropped, (cropped.width * scale).toInt().coerceAtLeast(1), (cropped.height * scale).toInt().coerceAtLeast(1), true)
            } else { cropped }
            FileOutputStream(dest).use { out -> finalBmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
            if (finalBmp !== cropped && finalBmp !== raw) finalBmp.recycle()
            if (cropped !== raw) cropped.recycle()
        } finally {
            raw.recycle()
        }
    }
    private fun resolveDisplayName(ctx: Context, uri: Uri): String {
        runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx).orEmpty()
                }
            }
        }
        return uri.lastPathSegment.orEmpty().ifBlank { "custom-pet.zip" }
    }
    private fun persistCustomizations(ctx: Context, map: Map<String, PetCustomization>) {
        val obj = JSONObject(); map.forEach { (k, v) -> obj.put(k, v.toJson()) }; ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().putString(KEY_CUSTOMIZATIONS, obj.toString()).apply()
    }
    private fun parseCustomizations(raw: String?): Map<String, PetCustomization> {
        if (raw.isNullOrBlank()) return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap(); val out = mutableMapOf<String, PetCustomization>(); val keys = obj.keys()
        while (keys.hasNext()) { val k = keys.next(); out[k] = PetCustomization.fromJson(obj.optJSONObject(k)) }
        return out
    }
}
