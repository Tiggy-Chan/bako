package com.tiggy.bako.data

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

class LlmModelRepository(
    private val context: Context,
    private val hubPreferences: HubPreferences = HubPreferences.get(context)
) {
    private val storageConfig: ModelStorageConfig = ModelStorageConfig.get(context)
    val root: File get() = storageConfig.resolveModalityDirForWrite("llm")
    val catalog: List<LlmModelSpec> by lazy {
        context.assets.open("llm_models.json").use { LlmCatalog.parse(ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES)) }
    }

    fun model(id: String): LlmModelSpec = catalog.firstOrNull { it.id == id } ?: throw IllegalArgumentException("未知 LLM 模型：$id")

    fun directory(id: String): File {
        model(id)
        val active = File(root, id)
        if (active.isDirectory) return active
        val legacy = File(storageConfig.defaultModelsRoot(), "llm/$id")
        return if (legacy.isDirectory) legacy else active
    }

    private fun backupDir(spec: LlmModelSpec) = File(root, ".${spec.id}.backup")
    private fun items(spec: LlmModelSpec) = spec.artifacts.map { Triple(it.path, it.size, it.sha256) }

    fun status(id: String): LlmModelStatus {
        val spec = model(id); val dir = directory(id)
        ModelRepoUtils.recoverBackup(dir, backupDir(spec))
        val manifest = readManifest(spec)
        val present = spec.artifacts.count { File(dir, it.path).let { f -> f.isFile && f.length() == it.size } }
        val manifestHash = runCatching { ResumableHttpDownloader.sha256(File(dir, "manifest.json")) }.getOrNull().orEmpty()
        val verified = manifest != null && ModelRepoUtils.isVerificationValid(dir, "manifestHash", manifestHash, items(spec))
        val msg = when { verified -> "本机可用"; present == spec.artifacts.size -> "需要校验"; present > 0 -> "$present/${spec.artifacts.size} 个文件"; else -> "未下载" }
        return LlmModelStatus(spec, dir, present, verified, msg)
    }

    suspend fun download(id: String, onProgress: (LlmDownloadProgress) -> Unit) = withContext(Dispatchers.IO) {
        val spec = model(id); val isDecision = spec.kind == LlmModelKind.Decision
        ModelRepoUtils.recoverBackup(directory(spec.id), backupDir(spec))
        val staging = File(root, ".${spec.id}.downloading").apply { check(isDirectory || mkdirs()) { "无法创建模型暂存目录" } }
        val op = coroutineContext; val hub = hubPreferences.current()
        val netArtifacts = if (isDecision) spec.artifacts.filter { it.path == LlmModelSpec.DECISION_WEIGHTS } else spec.artifacts
        val remaining = netArtifacts.sumOf { a ->
            val t = File(staging, a.path)
            if (ModelRepoUtils.matchesSha(t, a.size, a.sha256, op)) 0L else ModelRepoUtils.remainingResumeBytes(t, a.size, a.sha256)
        }
        ModelRepoUtils.ensureSpace(staging, remaining)
        val total = spec.totalBytes; var completed = 0L
        for (a in spec.artifacts) {
            op.ensureActive()
            val target = File(staging, a.path)
            if (isDecision && a.path != LlmModelSpec.DECISION_WEIGHTS) {
                context.assets.open("elephant-1/${a.path}").use { inp -> target.outputStream().use { inp.copyTo(it) } }
                check(ModelRepoUtils.matchesSha(target, a.size, a.sha256, op)) { "内置决策元数据 ${a.path} 校验失败" }
            } else {
                onProgress(LlmDownloadProgress(spec.id, a.path, completed, total, false))
                if (!ModelRepoUtils.matchesSha(target, a.size, a.sha256, op)) {
                    val url = if (isDecision) ELEPHANT_GGUF_URL else a.url
                    val maxAttempts = if (url.startsWith("http://127.0.0.1")) 1 else 3
                    ModelRepoUtils.downloadVerifiedArtifact(url, target, a.size, a.sha256, a.path, hub, op, maxAttempts) { done ->
                        onProgress(LlmDownloadProgress(spec.id, a.path, completed + done, total, false))
                    }
                }
            }
            completed += a.size
            onProgress(LlmDownloadProgress(spec.id, a.path, completed, total, false))
        }
        val tmpManifest = File(staging, "manifest.json.tmp").apply { writeText(LlmCatalog.manifest(spec)) }
        check(tmpManifest.renameTo(File(staging, "manifest.json"))) { "无法保存模型清单" }
        verifyDirectory(staging, spec, op)
        ModelRepoUtils.activateDirectory(staging, directory(spec.id), backupDir(spec))
        onProgress(LlmDownloadProgress(spec.id, "校验完成", total, total, true))
    }

    suspend fun verify(id: String, onProgress: (String) -> Unit = {}) = withContext(Dispatchers.IO) {
        val spec = model(id); val dir = directory(id)
        ModelRepoUtils.recoverBackup(dir, backupDir(spec))
        readManifest(spec) ?: error("目录缺少有效的固定版本 manifest.json")
        onProgress("正在校验 ${spec.name}")
        verifyDirectory(dir, spec, coroutineContext)
    }

    fun delete(id: String) {
        val dir = directory(id)
        check(!File(dir, ".verified.json.tmp").exists()) { "模型校验尚未结束" }
        if (dir.exists()) check(dir.deleteRecursively()) { "无法删除模型" }
        File(root, ".${model(id).id}.downloading").deleteRecursively()
    }

    private fun readManifest(spec: LlmModelSpec): LlmModelSpec? = runCatching {
        val text = File(directory(spec.id), "manifest.json").inputStream().use { ResumableHttpDownloader.readLimited(it, ModelRepoUtils.MAX_MANIFEST_BYTES) }
        val restored = LlmCatalog.parse(text).single()
        require(restored.id == spec.id && restored.toJson().toString() == spec.toJson().toString()) { "模型清单与内置固定版本不一致" }
        restored
    }.getOrNull()

    private fun verifyDirectory(dir: File, spec: LlmModelSpec, op: CoroutineContext) {
        spec.artifacts.forEach { a -> op.ensureActive(); check(ModelRepoUtils.matchesSha(File(dir, a.path), a.size, a.sha256, op)) { "${a.path} 校验失败" } }
        ModelRepoUtils.writeVerificationStamp(dir, "manifestHash", ResumableHttpDownloader.sha256(File(dir, "manifest.json")), items(spec))
    }

    private companion object {
        const val ELEPHANT_GGUF_URL = "https://huggingface.co/prithivMLmods/elephant-1-GGUF/resolve/77d938a13309d7b3da168d87abf5589f9329b122/elephant-1.Q4_K_M.gguf"
    }
}

data class LlmDownloadProgress(val modelId: String, val file: String, val completed: Long, val total: Long, val verified: Boolean)

internal object LlmHttp {
    fun download(url: String, part: File, size: Long, operation: CoroutineContext, hubSettings: HubSettings = HubSettings(mode = HubMirrorMode.Official), progress: (Long) -> Unit) {
        ResumableHttpDownloader.download(url, part, size, operation, hubSettings, maxAttempts = if (url.startsWith("http://127.0.0.1")) 1 else 3) { done, _ -> progress(done) }
    }
}
