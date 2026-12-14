package com.tiggy.bako.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

/** Only verified manifests become active. Failed imports/downloads retain the previous model. */
class ModelRepository(private val context: Context, private val hubPreferences: HubPreferences = HubPreferences.get(context)) {
    private val storageConfig: ModelStorageConfig = ModelStorageConfig.get(context)
    val modelDir: File get() = storageConfig.resolveModalityDirForRead("qwen_image21_uc_q4km")
    private val preferences = context.getSharedPreferences("model-source", Context.MODE_PRIVATE)
    var sourceRepo: String
        get() = preferences.getString("repo", "").orEmpty().trim().ifEmpty { DEFAULT_SOURCE_REPO }
        set(value) { preferences.edit().putString("repo", value.trim()).apply() }
    var revision: String
        get() = preferences.getString("revision", "main").orEmpty()
        set(value) { preferences.edit().putString("revision", value.trim().ifEmpty { "main" }).apply() }
    private fun backupDir() = File(modelDir.parentFile, "${modelDir.name}.backup")
    fun readManifest(): ModelManifest? = runCatching { ModelManifest.fromJson(JSONObject(File(modelDir, "manifest.json").readText())) }.getOrNull()
    fun status(): ModelStatus {
        ModelRepoUtils.recoverBackup(modelDir, backupDir()); val manifest = readManifest() ?: return ModelStatus(modelDir, ModelManifest.empty(), 0, 0, false, "请下载或导入经过校验的 MNN 转换包")
        val count = manifest.artifacts.count { File(modelDir, it.path).let { f -> f.isFile && f.length() == it.size } }
        val manifestHash = runCatching { ResumableHttpDownloader.sha256(File(modelDir, "manifest.json")) }.getOrNull().orEmpty()
        val verified = ModelRepoUtils.isVerificationValid(modelDir, "manifestHash", manifestHash, manifest.artifacts.map { Triple(it.path, it.size, it.sha256) }); val ready = count == manifest.artifacts.size && verified
        return ModelStatus(modelDir, manifest, count, manifest.artifacts.size, ready, if (ready) "模型已校验，可以生成" else "$count/${manifest.artifacts.size} 个文件；需要完整校验")
    }
    suspend fun download(onProgress: (String, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        val (repo, subpath) = parseRepoAndSubpath(sourceRepo); val rev = revision; val hub = hubPreferences.current()
        fun remotePath(rel: String): String = if (subpath.isEmpty()) rel else "$subpath/$rel"
        val json = JSONObject(ResumableHttpDownloader.fetchText(HubUrlRewriter.resolveFileUrl(repo, rev, remotePath("manifest.json"), hub), hub, maxBytes = ModelRepoUtils.MAX_MANIFEST_BYTES))
        val manifest = ModelManifest.fromJson(json); val staging = File(modelDir.parentFile, "${modelDir.name}.downloading").apply { mkdirs() }; val total = manifest.artifacts.sumOf { it.size }
        val remaining = manifest.artifacts.sumOf { a ->
            val t = File(staging, a.path)
            if (ModelRepoUtils.matchesSha(t, a.size, a.sha256, coroutineContext)) 0L else ModelRepoUtils.remainingResumeBytes(t, a.size, a.sha256)
        }
        ModelRepoUtils.ensureSpace(staging, remaining); var completed = 0L
        for (a in manifest.artifacts) {
            coroutineContext.ensureActive(); val target = ModelRepoUtils.safeChild(staging, a.path)
            if (!ModelRepoUtils.matchesSha(target, a.size, a.sha256, coroutineContext)) {
                ModelRepoUtils.downloadVerifiedArtifact(HubUrlRewriter.resolveFileUrl(repo, rev, remotePath(a.path), hub), target, a.size, a.sha256, a.path, hub, coroutineContext) { done ->
                    onProgress(a.path, completed + done, total)
                }
            }
            completed += a.size; onProgress(a.path, completed, total)
        }
        File(staging, "manifest.json").writeText(json.toString(2)); verifyDirectory(staging, manifest) { onProgress("校验 $it", completed, total) }
        ModelRepoUtils.activateDirectory(staging, modelDir, backupDir(), "无法激活模型，已恢复之前的模型")
    }
    suspend fun importTree(uri: Uri, onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        val root = DocumentFile.fromTreeUri(context, uri) ?: error("无法打开所选目录"); val manifestDoc = root.findFile("manifest.json") ?: error("目录缺少 manifest.json；请先在电脑完成转换")
        val manifestText = context.contentResolver.openInputStream(manifestDoc.uri)!!.use { ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES) }
        val manifest = ModelManifest.fromJson(JSONObject(manifestText)); val staging = File(modelDir.parentFile, "${modelDir.name}.importing").apply { deleteRecursively(); mkdirs() }
        ModelRepoUtils.ensureSpace(staging, manifest.artifacts.sumOf { it.size })
        manifest.artifacts.forEachIndexed { idx, a ->
            coroutineContext.ensureActive(); val src = ModelRepoUtils.findDocument(root, a.path) ?: error("本地目录缺少 ${a.path}"); val target = ModelRepoUtils.safeChild(staging, a.path).apply { parentFile!!.mkdirs() }
            context.contentResolver.openInputStream(src.uri)!!.use { inp -> target.outputStream().use { out -> ModelRepoUtils.copyBounded(inp, out, a.size, coroutineContext) } }
            onProgress("导入 ${idx + 1}/${manifest.artifacts.size}：${a.path}"); check(ModelRepoUtils.matchesSha(target, a.size, a.sha256, coroutineContext)) { "${a.path} 大小或 SHA-256 不匹配" }
        }
        File(staging, "manifest.json").writeText(manifestText); recordVerification(staging, manifest); ModelRepoUtils.activateDirectory(staging, modelDir, backupDir(), "无法激活模型，已恢复之前的模型")
    }
    suspend fun verify(onProgress: (String) -> Unit) = withContext(Dispatchers.IO) { verifyDirectory(modelDir, readManifest() ?: error("没有有效的模型清单"), onProgress) }
    fun delete() {
        if (modelDir.exists()) check(modelDir.deleteRecursively()) { "无法删除 Qwen 模型" }
        listOf(".downloading", ".importing", ".backup").forEach { File(modelDir.parentFile, "${modelDir.name}$it").deleteRecursively() }
    }
    private suspend fun verifyDirectory(root: File, manifest: ModelManifest, onProgress: (String) -> Unit) {
        for (a in manifest.artifacts) {
            coroutineContext.ensureActive(); onProgress(a.path); check(ModelRepoUtils.matchesSha(ModelRepoUtils.safeChild(root, a.path), a.size, a.sha256, coroutineContext)) { "${a.path} 校验失败" }
        }
        recordVerification(root, manifest)
    }
    private fun recordVerification(root: File, manifest: ModelManifest) =
        ModelRepoUtils.writeVerificationStamp(root, "manifestHash", ResumableHttpDownloader.sha256(File(root, "manifest.json")), manifest.artifacts.map { Triple(it.path, it.size, it.sha256) })
    companion object {
        const val DEFAULT_SOURCE_REPO = "tiggychan/Qwen-Image-2.1-MNN-Q4_K_M"
        val REPO_OR_SUBPATH_REGEX = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)*")
        fun parseRepoAndSubpath(raw: String): Pair<String, String> {
            val cleaned = raw.trim().trim('/').ifEmpty { DEFAULT_SOURCE_REPO }
            require(REPO_OR_SUBPATH_REGEX.matches(cleaned) && !cleaned.contains("..")) { "仓库格式为 owner/repo（可选 /子目录），必须是包含 manifest.json 的 MNN 仓库" }
            val parts = cleaned.split('/')
            val repo = "${parts[0]}/${parts[1]}"
            val subpath = if (parts.size > 2) parts.drop(2).joinToString("/") else ""
            return repo to subpath
        }
    }
}
