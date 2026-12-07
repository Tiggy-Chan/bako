package com.tiggy.bako.data

import android.os.StatFs
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import kotlin.coroutines.CoroutineContext

/**
 * Shared atomic staging, SHA-256 verification, resumable download, and backup-recovery helpers
 * reused across ModelRepository, MossModelRepository, PackagedModelRepository, and LlmModelRepository.
 */
internal object ModelRepoUtils {
    const val RESERVE_BYTES = 512L * 1024L * 1024L
    const val MAX_MANIFEST_BYTES = 256 * 1024

    fun safeChild(root: File, path: String, validator: (String) -> Boolean = ModelManifest::validPath): File {
        require(validator(path)) { "非法路径：$path" }
        val target = File(root, path).canonicalFile
        require(target.path.startsWith(root.canonicalPath + File.separator)) { "路径越界：$path" }
        return target
    }

    fun matchesSha(file: File, expectedSize: Long, expectedSha256: String, op: CoroutineContext? = null): Boolean =
        file.isFile && file.length() == expectedSize && ResumableHttpDownloader.sha256(file, op) == expectedSha256

    fun remainingResumeBytes(target: File, size: Long, sha256: String): Long {
        val part = File("${target.path}.part")
        val id = File("${target.path}.resume")
        val done = if (part.isFile && part.length() <= size && runCatching { id.readText() }.getOrNull() == sha256) part.length() else 0L
        return (size - done).coerceAtLeast(0L)
    }

    fun ensureSpace(dir: File, neededBytes: Long, reserveBytes: Long = RESERVE_BYTES) {
        val avail = StatFs(dir.path).availableBytes
        check(avail >= neededBytes + reserveBytes) {
            "空间不足，还需 ${String.format(Locale.US, "%.2f", (neededBytes + reserveBytes) / 1_000_000_000.0)} GB 可用空间"
        }
    }

    fun downloadVerifiedArtifact(
        url: String,
        target: File,
        expectedSize: Long,
        expectedSha256: String,
        label: String,
        hubSettings: HubSettings,
        op: CoroutineContext,
        maxAttempts: Int = 5,
        onDone: (Long) -> Unit
    ) {
        target.parentFile?.let { check(it.isDirectory || it.mkdirs()) { "无法创建模型目录" } }
        val part = File("${target.path}.part")
        val id = File("${target.path}.resume")
        if (part.length() > expectedSize || (part.isFile && runCatching { id.readText() }.getOrNull() != expectedSha256)) {
            if (part.exists()) check(part.delete()) { "无法清理失效续传文件" }
        }
        id.writeText(expectedSha256)
        if (part.length() == expectedSize && matchesSha(part, expectedSize, expectedSha256, op)) {
            replaceWithPart(part, target, id)
            return
        }
        ResumableHttpDownloader.download(url, part, expectedSize, op, hubSettings, maxAttempts) { done, _ -> onDone(done) }
        if (!matchesSha(part, expectedSize, expectedSha256, op)) {
            part.delete(); id.delete()
            error("$label 大小或 SHA-256 校验失败，请重新下载")
        }
        replaceWithPart(part, target, id)
    }

    fun replaceWithPart(part: File, target: File, identity: File? = null) {
        if (target.exists()) check(target.delete()) { "无法覆盖旧文件" }
        check(part.renameTo(target)) { "无法保存 ${target.name}" }
        identity?.delete()
    }

    fun writeVerificationStamp(root: File, headerKey: String, headerValue: String, items: List<Triple<String, Long, String>>) {
        val json = JSONObject().put(headerKey, headerValue)
        for ((path, _, sha) in items) {
            val f = File(root, path)
            json.put(path, JSONObject().put("size", f.length()).put("modified", f.lastModified()).put("sha256", sha))
        }
        val target = File(root, ".verified.json")
        val tmp = File(root, ".verified.json.tmp")
        tmp.writeText(json.toString())
        if (target.exists()) target.delete()
        check(tmp.renameTo(target)) { "无法保存校验记录" }
    }

    fun isVerificationValid(root: File, headerKey: String, expectedHeader: String, items: List<Triple<String, Long, String>>): Boolean =
        runCatching {
            val v = JSONObject(File(root, ".verified.json").readText())
            v.optString(headerKey) == expectedHeader && items.all { (path, _, sha) ->
                val f = File(root, path)
                val r = v.optJSONObject(path) ?: return@all false
                f.isFile && r.optLong("size") == f.length() && r.optLong("modified") == f.lastModified() && r.optString("sha256") == sha
            }
        }.getOrDefault(false)

    fun activateDirectory(staging: File, target: File, backup: File, failMsg: String = "无法启用模型，已恢复原有文件") {
        if (backup.exists()) check(backup.deleteRecursively()) { "无法清理旧备份" }
        if (target.exists()) check(target.renameTo(backup)) { "无法备份现有模型" }
        if (!staging.renameTo(target)) {
            if (backup.exists()) backup.renameTo(target)
            error(failMsg)
        }
        backup.deleteRecursively()
    }

    fun recoverBackup(target: File, backup: File) {
        if (!target.exists() && backup.exists()) backup.renameTo(target)
    }

    fun copyBounded(input: InputStream, output: OutputStream, maxBytes: Long, op: CoroutineContext) {
        val buf = ByteArray(1 shl 20)
        var total = 0L
        while (true) {
            op.ensureActive()
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            check(total <= maxBytes) { "导入文件超过预期大小" }
            output.write(buf, 0, n)
        }
    }

    fun findDocument(root: DocumentFile, path: String): DocumentFile? {
        var cur = root
        for (name in path.split('/')) cur = cur.findFile(name) ?: return null
        return cur
    }
}
