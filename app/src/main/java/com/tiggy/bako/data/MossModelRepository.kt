package com.tiggy.bako.data

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.coroutines.coroutineContext

data class MossModelStatus(val directory: File, val present: Int, val total: Int, val ready: Boolean, val message: String)

class MossModelRepository(
    private val context: Context,
    private val hubPreferences: HubPreferences = HubPreferences.get(context)
) {
    private val storageConfig: ModelStorageConfig = ModelStorageConfig.get(context)
    val modelDir: File get() = storageConfig.resolveModalityDirForRead("moss_image")
    private fun backupDir() = File(modelDir.parentFile, "${modelDir.name}.backup")
    private fun safe(root: File, path: String) = ModelRepoUtils.safeChild(root, path, MossModelManifest::validPath)

    fun status(): MossModelStatus {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        val manifest = readManifest() ?: return MossModelStatus(modelDir, 0, MossModelManifest.FILES.size, false, "请下载或导入经过校验的 MOSS 本地模型")
        val count = manifest.artifacts.count { a -> safe(modelDir, a.path).let { it.isFile && it.length() == a.size } }
        val manifestHash = runCatching { ResumableHttpDownloader.sha256(File(modelDir, "manifest.json")) }.getOrNull().orEmpty()
        val verified = ModelRepoUtils.isVerificationValid(modelDir, "manifestHash", manifestHash, manifest.artifacts.map { Triple(it.path, it.size, it.sha256) })
        val ready = count == manifest.artifacts.size && verified
        return MossModelStatus(modelDir, count, manifest.artifacts.size, ready, if (ready) "MOSS 模型已校验，可以本地生成" else "$count/${manifest.artifacts.size} 个文件；需要完整校验")
    }

    fun artifactPath(path: String): File {
        require(MossModelManifest.validPath(path) && MossModelManifest.contains(path)) { "路径不在 MOSS 模型清单中：$path" }
        return safe(modelDir, path)
    }

    suspend fun download(onProgress: (String, Long, Long) -> Unit) = withContext(Dispatchers.IO) {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        val manifestText = context.assets.open("moss_image.json").use { ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES) }
        val manifest = MossModelManifest.fromJson(JSONObject(manifestText))
        val staging = File(modelDir.parentFile, "${modelDir.name}.downloading").apply { check(isDirectory || mkdirs()) { "无法创建 MOSS 暂存目录" } }
        val op = coroutineContext; val hub = hubPreferences.current(); val valid = mutableSetOf<String>()
        val total = manifest.artifacts.sumOf { it.size }
        val remaining = manifest.artifacts.sumOf { a ->
            val t = safe(staging, a.path)
            if (ModelRepoUtils.matchesSha(t, a.size, a.sha256, op)) { valid += a.path; 0L } else ModelRepoUtils.remainingResumeBytes(t, a.size, a.sha256)
        }
        ModelRepoUtils.ensureSpace(staging, remaining)
        var completed = 0L
        for (a in manifest.artifacts) {
            op.ensureActive()
            val target = safe(staging, a.path)
            if (a.path !in valid) {
                ModelRepoUtils.downloadVerifiedArtifact(a.url, target, a.size, a.sha256, a.path, hub, op) { done -> onProgress(a.path, completed + done, total) }
            }
            completed += a.size
            onProgress(a.path, completed, total)
        }
        File(staging, "manifest.json").writeText(manifestText)
        verifyDirectory(staging, manifest) { onProgress("校验 $it", completed, total) }
        ModelRepoUtils.activateDirectory(staging, modelDir, backupDir(), "无法启用 MOSS 模型，已恢复原有模型")
    }

    suspend fun importTree(uri: Uri, onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        val root = DocumentFile.fromTreeUri(context, uri) ?: error("无法打开所选目录")
        val manifestDoc = root.findFile("manifest.json") ?: error("目录缺少 manifest.json")
        val manifestText = (context.contentResolver.openInputStream(manifestDoc.uri) ?: error("无法读取 ${manifestDoc.name}")).use { ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES) }
        val manifest = MossModelManifest.fromJson(JSONObject(manifestText))
        val staging = File(modelDir.parentFile, "${modelDir.name}.importing").apply { check(isDirectory || mkdirs()) { "无法创建 MOSS 导入目录" } }
        val op = coroutineContext; val valid = mutableSetOf<String>()
        val remaining = manifest.artifacts.sumOf { a ->
            val t = safe(staging, a.path)
            if (ModelRepoUtils.matchesSha(t, a.size, a.sha256, op)) { valid += a.path; 0L } else (a.size - File("${t.path}.part").length()).coerceAtLeast(0L)
        }
        ModelRepoUtils.ensureSpace(staging, remaining)
        manifest.artifacts.forEachIndexed { idx, a ->
            op.ensureActive()
            val src = ModelRepoUtils.findDocument(root, a.path) ?: error("本地目录缺少 ${a.path}")
            val target = safe(staging, a.path)
            if (a.path !in valid) {
                val part = File("${target.path}.part").apply { parentFile?.let { check(it.isDirectory || it.mkdirs()) { "无法创建导入目录" } } }
                (context.contentResolver.openInputStream(src.uri) ?: error("无法读取 ${src.name}")).use { inp ->
                    part.outputStream().use { out -> ModelRepoUtils.copyBounded(inp, out, a.size, op) }
                }
                if (!ModelRepoUtils.matchesSha(part, a.size, a.sha256, op)) { part.delete(); error("${a.path} 大小或 SHA-256 不匹配") }
                ModelRepoUtils.replaceWithPart(part, target)
            }
            onProgress("导入 ${idx + 1}/${manifest.artifacts.size}：${a.path}")
        }
        File(staging, "manifest.json").writeText(manifestText)
        recordVerification(staging, manifest)
        ModelRepoUtils.activateDirectory(staging, modelDir, backupDir(), "无法启用 MOSS 模型，已恢复原有模型")
    }

    suspend fun verify(onProgress: (String) -> Unit) = withContext(Dispatchers.IO) {
        ModelRepoUtils.recoverBackup(modelDir, backupDir())
        verifyDirectory(modelDir, readManifest() ?: error("没有有效的 MOSS 模型清单"), onProgress)
    }

    fun delete() {
        if (modelDir.exists()) check(modelDir.deleteRecursively()) { "无法删除 MOSS 模型" }
        listOf(".downloading", ".importing", ".backup").forEach { File(modelDir.parentFile, "${modelDir.name}$it").deleteRecursively() }
    }

    private fun readManifest(): MossModelManifest? = runCatching {
        File(modelDir, "manifest.json").inputStream().use { MossModelManifest.fromJson(JSONObject(ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES))) }
    }.getOrNull()

    private suspend fun verifyDirectory(root: File, manifest: MossModelManifest, onProgress: (String) -> Unit) {
        for (a in manifest.artifacts) {
            coroutineContext.ensureActive(); onProgress(a.path)
            check(ModelRepoUtils.matchesSha(safe(root, a.path), a.size, a.sha256, coroutineContext)) { "${a.path} 校验失败" }
        }
        recordVerification(root, manifest)
    }

    private fun recordVerification(root: File, manifest: MossModelManifest) =
        ModelRepoUtils.writeVerificationStamp(root, "manifestHash", ResumableHttpDownloader.sha256(File(root, "manifest.json")), manifest.artifacts.map { Triple(it.path, it.size, it.sha256) })

    companion object {
        const val SFT_FILE = "MOSS-Image-SFT-Q4_0.gguf"
        const val TEXT_ENCODER_FILE = "Qwen3.5-9B-Q4_K_M.gguf"
        const val VAE_FILE = "flux2-vae_small.safetensors"
        const val TOKENIZER_FILE = "tokenizer.json"
    }
}
