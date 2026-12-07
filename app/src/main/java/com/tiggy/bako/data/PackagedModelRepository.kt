package com.tiggy.bako.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

data class PackagedModelArtifact(val path: String, val size: Long, val sha256: String, val url: String)

data class PackagedModelManifest(val modelId: String, val artifacts: List<PackagedModelArtifact>) {
    val totalBytes: Long get() = artifacts.sumOf { it.size }
    companion object {
        private val SHA_REGEX = Regex("[0-9a-f]{64}")
        fun fromJson(json: JSONObject): PackagedModelManifest {
            require(json.getInt("schemaVersion") == 1) { "不支持的模型清单版本" }
            val modelId = json.getString("modelId").also { require(it.isNotBlank()) { "缺少 modelId" } }
            val files = json.getJSONArray("files").also { require(it.length() in 1..64) { "清单文件数量异常" } }
            val artifacts = (0 until files.length()).map { i ->
                val o = files.getJSONObject(i)
                val p = o.getString("path"); val sz = o.getLong("size"); val sha = o.getString("sha256").lowercase(); val url = o.getString("url")
                require(ModelManifest.validPath(p)) { "非法路径：$p" }
                require(sz > 0L && SHA_REGEX.matches(sha)) { "缺少有效大小或 SHA-256" }
                require(url.startsWith("https://")) { "来源必须为 HTTPS" }
                PackagedModelArtifact(p, sz, sha, url)
            }
            require(artifacts.map { it.path }.distinct().size == artifacts.size) { "清单出现重复文件" }
            return PackagedModelManifest(modelId, artifacts)
        }
    }
}

data class PackagedModelStatus(
    val modelId: String, val directory: File, val present: Int, val total: Int,
    val totalBytes: Long, val ready: Boolean, val verified: Boolean, val missing: List<String>, val message: String
)

/** Generic pinned-manifest repository for bundled modalities (Wan2.2 video, YuE2 music, TTS/ASR/OCR/Enhance). */
class PackagedModelRepository(
    private val context: Context,
    private val assetName: String,
    dirRelativePath: String,
    private val displayName: String,
    private val hubPreferences: HubPreferences = HubPreferences.get(context)
) {
    private val storageConfig: ModelStorageConfig = ModelStorageConfig.get(context)
    private val subPath: String = dirRelativePath.removePrefix("models/").trim('/')
    val modelDir: File get() = storageConfig.resolveModalityDirForRead(subPath)
    val manifest: PackagedModelManifest by lazy {
        PackagedModelManifest.fromJson(JSONObject(context.assets.open(assetName).use { ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES) }))
    }
    private fun backupDir() = File(modelDir.parentFile, "${modelDir.name}.backup")
    private fun items() = manifest.artifacts.map { Triple(it.path, it.size, it.sha256) }

    fun status(): PackagedModelStatus {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        val missing = mutableListOf<String>()
        var present = 0
        for (a in manifest.artifacts) {
            if (ModelRepoUtils.safeChild(modelDir, a.path).let { it.isFile && it.length() == a.size }) present++ else missing += a.path
        }
        val ready = present == manifest.artifacts.size
        val verified = ready && ModelRepoUtils.isVerificationValid(modelDir, "modelId", manifest.modelId, items())
        val msg = when { verified -> "已校验"; ready -> "文件完整（可运行，建议校验）"; present > 0 -> "$present/${manifest.artifacts.size} 个文件"; else -> "未下载" }
        return PackagedModelStatus(manifest.modelId, modelDir, present, manifest.artifacts.size, manifest.totalBytes, ready, verified, missing, msg)
    }

    suspend fun download(onProgress: (file: String, done: Long, total: Long) -> Unit) = withContext(Dispatchers.IO) {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        val staging = File(modelDir.parentFile, "${modelDir.name}.downloading").apply { check(isDirectory || mkdirs()) { "无法创建 $displayName 暂存目录" } }
        val op = coroutineContext; val hub = hubPreferences.current()
        onProgress("检查本地已有文件…", 0L, manifest.totalBytes)
        val validPaths = mutableSetOf<String>(); val reusable = mutableListOf<PackagedModelArtifact>()
        val remaining = manifest.artifacts.sumOf { a ->
            val staged = ModelRepoUtils.safeChild(staging, a.path); val existing = ModelRepoUtils.safeChild(modelDir, a.path)
            when {
                ModelRepoUtils.matchesSha(staged, a.size, a.sha256, op) -> { validPaths += a.path; 0L }
                ModelRepoUtils.matchesSha(existing, a.size, a.sha256, op) -> { reusable += a; a.size }
                else -> ModelRepoUtils.remainingResumeBytes(staged, a.size, a.sha256)
            }
        }
        ModelRepoUtils.ensureSpace(staging, remaining)
        for (a in reusable) {
            op.ensureActive()
            val dst = ModelRepoUtils.safeChild(staging, a.path).apply { parentFile?.mkdirs() }
            ModelRepoUtils.safeChild(modelDir, a.path).copyTo(dst, overwrite = true)
            validPaths += a.path
        }
        val total = manifest.totalBytes; var completed = 0L
        for (a in manifest.artifacts) {
            op.ensureActive()
            if (a.path !in validPaths) {
                ModelRepoUtils.downloadVerifiedArtifact(a.url, ModelRepoUtils.safeChild(staging, a.path), a.size, a.sha256, a.path, hub, op) { done ->
                    onProgress(a.path.substringAfterLast('/'), completed + done, total)
                }
            }
            completed += a.size
            onProgress(a.path.substringAfterLast('/'), completed, total)
        }
        onProgress("校验完整性", total, total)
        for (a in manifest.artifacts) { op.ensureActive(); check(ModelRepoUtils.matchesSha(ModelRepoUtils.safeChild(staging, a.path), a.size, a.sha256, op)) { "${a.path} 校验失败" } }
        ModelRepoUtils.writeVerificationStamp(staging, "modelId", manifest.modelId, items())
        ModelRepoUtils.activateDirectory(staging, modelDir, backupDir(), "无法启用 $displayName 模型")
    }

    suspend fun verify(onProgress: (String) -> Unit = {}) = withContext(Dispatchers.IO) {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        for (a in manifest.artifacts) {
            coroutineContext.ensureActive(); onProgress(a.path.substringAfterLast('/'))
            check(ModelRepoUtils.matchesSha(ModelRepoUtils.safeChild(modelDir, a.path), a.size, a.sha256, coroutineContext)) { "${a.path} 大小或 SHA-256 校验失败" }
        }
        ModelRepoUtils.writeVerificationStamp(modelDir, "modelId", manifest.modelId, items())
    }

    fun delete() {
        if (modelDir.exists()) check(modelDir.deleteRecursively()) { "无法删除 $displayName 模型" }
        listOf(".downloading", ".backup").forEach { File(modelDir.parentFile, "${modelDir.name}$it").deleteRecursively() }
    }

    companion object {
        fun wanVideo(context: Context) = PackagedModelRepository(context, "wan_video.json", "models/wan22_turbo", "Wan2.2 视频")
        fun yue2Music(context: Context) = PackagedModelRepository(context, "yue2_music.json", "models/yue2", "YuE2 音乐")
    }
}
