package com.tiggy.bako.agent

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File
import java.util.Locale

data class WorkspaceFileResult(
    val text: String,
    val diff: String = "",
    val artifact: AgentArtifact? = null,
    val isError: Boolean = false
)

data class WorkspaceInfo(
    val name: String,
    val directory: File,
    val fileCount: Int,
    val lastModifiedMs: Long
)

/**
 * Strictly sandboxed project workspace manager for Bako's Code + Multimodal Agent and MCP Server.
 *
 * Workspace location policy:
 * - Prefers `/sdcard/Download/Bako/workspaces/<project>` when All Files Access is granted and writable,
 *   so users can inspect generated files directly in Android's Files app.
 * - Falls back seamlessly to `<appExternalFilesDir ?: filesDir>/workspaces/<project>` without requiring
 *   any runtime storage permission.
 *
 * All file operations enforce canonical-path + symlink containment inside the active workspace root.
 */
object WorkspaceFileOps {
    const val MAX_READ_BYTES = 128 * 1024
    const val MAX_WRITE_BYTES = 512 * 1024
    const val MAX_LIST_ENTRIES = 250
    const val MAX_GREP_MATCHES = 100
    private val PROJECT_NAME_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")
    private val WIN_DRIVE_REGEX = Regex("^[A-Za-z]:")

    fun sanitizeProjectName(raw: String): String {
        val cleaned = raw.trim()
        require(cleaned.isNotEmpty()) { "Workspace name cannot be empty" }
        require(cleaned != "." && cleaned != ".." && !cleaned.contains('/') && !cleaned.contains('\\')) {
            "Invalid workspace name: $raw"
        }
        require(PROJECT_NAME_REGEX.matches(cleaned)) {
            "Workspace name must match [A-Za-z0-9._-] (1-64 chars, starting with letter or digit)"
        }
        return cleaned
    }

    /**
     * Resolves [relativePath] strictly within [workspaceRoot], rejecting absolute paths,
     * `..` escapes, null bytes, and symlink escapes outside [workspaceRoot].
     */
    fun resolveSafe(workspaceRoot: File, relativePath: String, allowRoot: Boolean = false): File {
        val raw = relativePath.trim()
        require(!raw.contains('\u0000')) { "Invalid null byte in path" }
        val normalized = raw.replace('\\', '/').trimStart('/')
        if (raw.startsWith("/") || raw.startsWith("\\") || WIN_DRIVE_REGEX.containsMatchIn(raw)) {
            throw SecurityException("Absolute paths are forbidden outside workspace: $relativePath")
        }
        if (normalized.isEmpty()) {
            if (allowRoot) {
                workspaceRoot.mkdirs()
                return workspaceRoot.canonicalFile
            }
            throw IllegalArgumentException("Path must not be empty")
        }
        val segments = normalized.split('/').filter { it.isNotEmpty() }
        if (segments.any { it == ".." || it == "." }) {
            throw SecurityException("Path traversal segments ('.' or '..') are forbidden: $relativePath")
        }

        workspaceRoot.mkdirs()
        val canonicalRoot = workspaceRoot.canonicalFile
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator

        // Walk each path segment to catch existing symlink escapes even before creating new subdirs.
        var cursor = canonicalRoot
        for (seg in segments) {
            cursor = File(cursor, seg)
            val resolved = cursor.canonicalFile
            val path = resolved.path
            if (path != canonicalRoot.path && !path.startsWith(rootPrefix)) {
                throw SecurityException("Path escapes workspace sandbox: $relativePath")
            }
        }
        return cursor.canonicalFile
    }

    fun listFiles(
        workspaceRoot: File,
        relativePath: String = "",
        recursive: Boolean = false,
        maxEntries: Int = 200
    ): WorkspaceFileResult {
        val dir = resolveSafe(workspaceRoot, relativePath, allowRoot = true)
        if (!dir.exists()) {
            return WorkspaceFileResult("Directory not found: ${relativePath.ifBlank { "." }}", isError = true)
        }
        if (!dir.isDirectory) {
            return WorkspaceFileResult("Not a directory: $relativePath", isError = true)
        }
        val canonicalRoot = workspaceRoot.canonicalFile
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
        val limit = maxEntries.coerceIn(1, MAX_LIST_ENTRIES)
        val entries = mutableListOf<String>()

        fun walk(current: File, depth: Int) {
            if (entries.size >= limit) return
            val children = current.listFiles()?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase(Locale.US) }))
                ?: return
            for (child in children) {
                if (entries.size >= limit) break
                val canonicalChild = runCatching { child.canonicalFile }.getOrNull() ?: continue
                if (!canonicalChild.path.startsWith(rootPrefix)) continue
                val rel = canonicalChild.path.removePrefix(rootPrefix).replace(File.separatorChar, '/')
                if (child.isDirectory) {
                    entries += "$rel/"
                    if (recursive && depth < 6 && child.name != ".git") {
                        walk(canonicalChild, depth + 1)
                    }
                } else {
                    entries += "$rel (${formatBytes(child.length())})"
                }
            }
        }
        walk(dir, 0)

        val header = "Workspace '${canonicalRoot.name}' (${relativePath.ifBlank { "." }}): ${entries.size} item(s)"
        val body = if (entries.isEmpty()) "$header\n(empty)" else "$header\n" + entries.joinToString("\n")
        return WorkspaceFileResult(body)
    }

    fun readFile(
        workspaceRoot: File,
        relativePath: String,
        startLine: Int = 1,
        endLine: Int = 200
    ): WorkspaceFileResult {
        val file = resolveSafe(workspaceRoot, relativePath, allowRoot = false)
        if (!file.exists() || !file.isFile) {
            return WorkspaceFileResult("File not found: $relativePath", isError = true)
        }
        val len = file.length()
        if (len > MAX_READ_BYTES * 8L) {
            return WorkspaceFileResult(
                "File '$relativePath' is too large (${formatBytes(len)}) to read directly.",
                isError = true
            )
        }
        if (len == 0L) return WorkspaceFileResult("$relativePath (0 lines, empty)")
        val bytes = file.readBytes()
        if (looksBinary(bytes)) {
            return WorkspaceFileResult(
                "File '$relativePath' appears to be binary (${formatBytes(len)}, mime=${guessMimeType(file.name)}).",
                isError = true
            )
        }
        // Zero-allocation byte-level newline scan: decode UTF-8 ONLY for the requested line window!
        val reqStart = startLine.coerceAtLeast(1)
        val reqEnd = endLine.coerceIn(reqStart, reqStart + 400)
        var totalLines = 1
        var lineStartByte = 0
        var winStartByte = -1
        var winEndByte = -1
        var lastLineStart = 0
        val nBytes = bytes.size
        for (i in 0 until nBytes) {
            if (bytes[i] == '\n'.code.toByte()) {
                if (totalLines == reqStart) winStartByte = lineStartByte
                if (totalLines == reqEnd) winEndByte = i
                totalLines++
                lineStartByte = i + 1
                lastLineStart = lineStartByte
            }
        }
        if (totalLines == reqStart) winStartByte = lineStartByte
        if (winEndByte < 0) winEndByte = nBytes
        val s = reqStart.coerceAtMost(totalLines)
        val e = reqEnd.coerceIn(s, totalLines)
        if (winStartByte < 0) {
            winStartByte = lastLineStart
            winEndByte = nBytes
        }
        val sliceText = String(bytes, winStartByte, (winEndByte - winStartByte).coerceAtLeast(0), Charsets.UTF_8)
        val sliceLines = sliceText.split('\n')
        val slice = buildString(sliceText.length + 128) {
            append("$relativePath (lines $s-$e of $totalLines):\n")
            val count = minOf(sliceLines.size, e - s + 1)
            for (idx in 0 until count) {
                append(s + idx).append(": ").append(sliceLines[idx]).append('\n')
            }
        }.trimEnd()
        return WorkspaceFileResult(slice.take(MAX_READ_BYTES))
    }

    fun writeFile(
        workspaceRoot: File,
        relativePath: String,
        content: String,
        overwrite: Boolean = true
    ): WorkspaceFileResult {
        val bytes = content.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_WRITE_BYTES) {
            return WorkspaceFileResult(
                "Content exceeds workspace write limit (${formatBytes(bytes.size.toLong())} > ${formatBytes(MAX_WRITE_BYTES.toLong())}).",
                isError = true
            )
        }
        val file = resolveSafe(workspaceRoot, relativePath, allowRoot = false)
        if (file.exists() && !overwrite) {
            return WorkspaceFileResult("File already exists and overwrite=false: $relativePath", isError = true)
        }
        val before = if (file.exists() && file.isFile && file.length() <= MAX_READ_BYTES) {
            runCatching { file.readText(Charsets.UTF_8) }.getOrNull()
        } else null

        file.parentFile?.mkdirs()
        file.writeBytes(bytes)

        val diff = buildCompactDiff(relativePath, before, content)
        val mime = guessMimeType(file.name)
        val artifact = AgentArtifact(
            kind = AgentArtifactKind.Document,
            filePath = file.absolutePath,
            mimeType = mime,
            label = relativePath,
            summary = if (before == null) "Created ${formatBytes(bytes.size.toLong())}" else "Updated ${formatBytes(bytes.size.toLong())}"
        )
        val msg = buildString {
            append(if (before == null) "Created " else "Updated ")
            append(relativePath)
            append(" (${bytes.size} bytes, ${content.lines().size} lines).")
            if (diff.isNotBlank()) {
                append("\n\n").append(diff)
            }
        }
        return WorkspaceFileResult(text = msg, diff = diff, artifact = artifact)
    }

    fun editFile(
        workspaceRoot: File,
        relativePath: String,
        target: String,
        replacement: String,
        replaceAll: Boolean = false
    ): WorkspaceFileResult {
        if (target.isEmpty()) {
            return WorkspaceFileResult("Target text must not be empty.", isError = true)
        }
        val file = resolveSafe(workspaceRoot, relativePath, allowRoot = false)
        if (!file.exists() || !file.isFile) {
            return WorkspaceFileResult("File not found: $relativePath", isError = true)
        }
        val before = file.readText(Charsets.UTF_8)
        val occurrences = countOccurrences(before, target)
        if (occurrences == 0) {
            return WorkspaceFileResult(
                "Target text not found in '$relativePath'. Read the file first and copy exact matching text.",
                isError = true
            )
        }
        if (occurrences > 1 && !replaceAll) {
            return WorkspaceFileResult(
                "Target text matched $occurrences places in '$relativePath'. Include more surrounding context or pass replace_all=true.",
                isError = true
            )
        }
        val after = if (replaceAll) before.replace(target, replacement) else before.replaceFirst(target, replacement)
        val bytes = after.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_WRITE_BYTES) {
            return WorkspaceFileResult("Edited file exceeds workspace write limit.", isError = true)
        }
        file.writeBytes(bytes)
        val diff = buildCompactDiff(relativePath, before, after)
        val artifact = AgentArtifact(
            kind = AgentArtifactKind.Document,
            filePath = file.absolutePath,
            mimeType = guessMimeType(file.name),
            label = relativePath,
            summary = "Edited ($occurrences replacement${if (occurrences == 1) "" else "s"})"
        )
        val msg = buildString {
            append("Edited $relativePath ($occurrences replacement${if (occurrences == 1) "" else "s"}).")
            if (diff.isNotBlank()) {
                append("\n\n").append(diff)
            }
        }
        return WorkspaceFileResult(text = msg, diff = diff, artifact = artifact)
    }

    fun grepSearch(
        workspaceRoot: File,
        pattern: String,
        relativePath: String = "",
        isRegex: Boolean = false,
        caseSensitive: Boolean = true,
        maxMatches: Int = 60
    ): WorkspaceFileResult {
        if (pattern.isEmpty()) {
            return WorkspaceFileResult("Search pattern must not be empty.", isError = true)
        }
        val target = resolveSafe(workspaceRoot, relativePath, allowRoot = true)
        if (!target.exists()) {
            return WorkspaceFileResult("Path not found: $relativePath", isError = true)
        }
        val regex = if (isRegex) {
            val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
            runCatching { Regex(pattern, opts) }.getOrElse {
                return WorkspaceFileResult("Invalid regex: ${it.message}", isError = true)
            }
        } else null

        val canonicalRoot = workspaceRoot.canonicalFile
        val rootPrefix = canonicalRoot.path.trimEnd(File.separatorChar) + File.separator
        val limit = maxMatches.coerceIn(1, MAX_GREP_MATCHES)
        val hits = mutableListOf<String>()

        val fastNeedleBytes: ByteArray? = if (!isRegex && caseSensitive && pattern.all { it.code < 128 }) {
            pattern.toByteArray(Charsets.UTF_8)
        } else null
        val bmhSkip: IntArray? = fastNeedleBytes?.let { nd ->
            IntArray(256) { nd.size }.also { tbl ->
                for (k in 0 until nd.size - 1) tbl[nd[k].toInt() and 0xFF] = nd.size - 1 - k
            }
        }

        fun searchFile(file: File) {
            if (hits.size >= limit) return
            val len = file.length()
            if (!file.isFile || len == 0L || len > MAX_READ_BYTES * 2L) return
            val bytes = runCatching { file.readBytes() }.getOrNull() ?: return
            if (looksBinary(bytes)) return
            val rel = file.canonicalFile.path.removePrefix(rootPrefix).replace(File.separatorChar, '/')
            if (fastNeedleBytes != null && bmhSkip != null) {
                // Zero-allocation BMH byte search: skips non-matching files/lines with ZERO String allocations!
                val m = fastNeedleBytes.size
                val n = bytes.size
                if (m > n) return
                val lastIdx = m - 1
                val lastByte = fastNeedleBytes[lastIdx]
                var i = 0
                val maxI = n - m
                var lineNum = 1
                var lastCountedPos = 0
                while (i <= maxI && hits.size < limit) {
                    val eb = bytes[i + lastIdx]
                    if (eb == lastByte) {
                        var j = lastIdx - 1
                        while (j >= 0 && bytes[i + j] == fastNeedleBytes[j]) j--
                        if (j < 0) {
                            for (p in lastCountedPos until i) if (bytes[p] == '\n'.code.toByte()) lineNum++
                            lastCountedPos = i
                            var ls = i
                            while (ls > 0 && bytes[ls - 1] != '\n'.code.toByte()) ls--
                            var le = i + m
                            while (le < n && bytes[le] != '\n'.code.toByte()) le++
                            val lineStr = String(bytes, ls, le - ls, Charsets.UTF_8).trimEnd().take(200)
                            hits += "$rel:$lineNum: $lineStr"
                            // Jump to next line so a single line is reported at most once
                            for (p in lastCountedPos until le) if (bytes[p] == '\n'.code.toByte()) lineNum++
                            lastCountedPos = le
                            i = le + 1
                            continue
                        }
                    }
                    i += bmhSkip[eb.toInt() and 0xFF]
                }
                return
            }
            val lines = String(bytes, Charsets.UTF_8).split('\n')
            for (i in lines.indices) {
                if (hits.size >= limit) break
                val line = lines[i]
                val matched = if (regex != null) {
                    regex.containsMatchIn(line)
                } else {
                    line.contains(pattern, ignoreCase = !caseSensitive)
                }
                if (matched) hits += "$rel:${i + 1}: ${line.trimEnd().take(200)}"
            }
        }

        fun walk(node: File, depth: Int) {
            if (hits.size >= limit || depth > 8) return
            val canonical = runCatching { node.canonicalFile }.getOrNull() ?: return
            if (canonical.path != canonicalRoot.path && !canonical.path.startsWith(rootPrefix)) return
            if (canonical.isFile) {
                searchFile(canonical)
            } else if (canonical.isDirectory && canonical.name != ".git") {
                canonical.listFiles()
                    ?.sortedBy { it.name.lowercase(Locale.US) }
                    ?.forEach { walk(it, depth + 1) }
            }
        }
        walk(target, 0)

        if (hits.isEmpty()) {
            return WorkspaceFileResult("No matches for '$pattern' in ${relativePath.ifBlank { "." }}.")
        }
        val suffix = if (hits.size >= limit) "\n... (capped at $limit matches)" else ""
        return WorkspaceFileResult("Found ${hits.size} match(es):\n" + hits.joinToString("\n") + suffix)
    }

    fun deleteFile(workspaceRoot: File, relativePath: String): WorkspaceFileResult {
        val target = resolveSafe(workspaceRoot, relativePath, allowRoot = false)
        val canonicalRoot = workspaceRoot.canonicalFile
        if (target.path == canonicalRoot.path) {
            return WorkspaceFileResult("Refusing to delete workspace root.", isError = true)
        }
        if (!target.exists()) {
            return WorkspaceFileResult("File not found: $relativePath", isError = true)
        }
        val ok = if (target.isDirectory) target.deleteRecursively() else target.delete()
        return if (ok) {
            WorkspaceFileResult("Deleted $relativePath.")
        } else {
            WorkspaceFileResult("Failed to delete $relativePath.", isError = true)
        }
    }

    fun buildCompactDiff(path: String, before: String?, after: String, maxLines: Int = 60): String {
        val oldLines = before?.split('\n') ?: emptyList()
        val newLines = after.split('\n')
        if (before == null) {
            val shown = newLines.take(maxLines)
            return buildString {
                append("--- /dev/null\n+++ ").append(path).append('\n')
                shown.forEach { append('+').append(it).append('\n') }
                if (newLines.size > maxLines) append("... (+${newLines.size - maxLines} more lines)")
            }.trimEnd()
        }
        var prefix = 0
        val minLen = minOf(oldLines.size, newLines.size)
        while (prefix < minLen && oldLines[prefix] == newLines[prefix]) prefix++
        var suffix = 0
        while (suffix < (minLen - prefix) && oldLines[oldLines.size - 1 - suffix] == newLines[newLines.size - 1 - suffix]) {
            suffix++
        }
        val removed = oldLines.subList(prefix, oldLines.size - suffix)
        val added = newLines.subList(prefix, newLines.size - suffix)
        if (removed.isEmpty() && added.isEmpty()) return ""
        return buildString {
            append("--- a/").append(path).append("\n+++ b/").append(path).append('\n')
            append("@@ -${prefix + 1},${removed.size} +${prefix + 1},${added.size} @@\n")
            var changedEmitted = 0
            val ctxStart = (prefix - 1).coerceAtLeast(0)
            for (i in ctxStart until prefix) {
                append(' ').append(oldLines[i]).append('\n')
            }
            for (line in removed) {
                if (changedEmitted >= maxLines) break
                append('-').append(line).append('\n')
                changedEmitted++
            }
            for (line in added) {
                if (changedEmitted >= maxLines) break
                append('+').append(line).append('\n')
                changedEmitted++
            }
            val remaining = (removed.size + added.size) - changedEmitted
            if (remaining > 0) append("... ($remaining more diff lines)")
        }.trimEnd()
    }

    fun guessMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
        "html", "htm" -> "text/html"
        "svg" -> "image/svg+xml"
        "js", "mjs" -> "application/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "md", "markdown" -> "text/markdown"
        "xml" -> "application/xml"
        "kt", "java", "py", "c", "cpp", "h", "hpp", "rs", "go", "ts", "tsx", "sh", "yaml", "yml", "txt", "csv" -> "text/plain"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        "wav" -> "audio/wav"
        "mp3" -> "audio/mpeg"
        "webm" -> "video/webm"
        "mp4" -> "video/mp4"
        else -> "text/plain"
    }

    fun isPreviewableWebArtifact(mimeType: String, filePath: String): Boolean {
        val ext = filePath.substringAfterLast('.', "").lowercase(Locale.US)
        return mimeType == "text/html" || mimeType == "image/svg+xml" || ext in setOf("html", "htm", "svg")
    }

    private fun countOccurrences(text: String, needle: String): Int {
        var idx = 0
        var count = 0
        while (true) {
            val found = text.indexOf(needle, idx)
            if (found < 0) break
            count++
            idx = found + needle.length
        }
        return count
    }

    private fun looksBinary(bytes: ByteArray, length: Int = bytes.size): Boolean {
        val probe = minOf(length, 4096)
        for (i in 0 until probe) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024 -> "${bytes}B"
        bytes < 1024 * 1024 -> String.format(Locale.US, "%.1fKB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.1fMB", bytes / (1024.0 * 1024.0))
    }
}

/**
 * Android-scoped workspace selector managing named project workspaces under
 * `/sdcard/Download/Bako/workspaces/<project>` (when All Files Access is granted) or
 * `<appExternalFilesDir>/workspaces/<project>` (zero-permission fallback).
 */
class AgentWorkspaceManager private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun workspacesBaseDir(): File {
        if (hasSharedExternalWriteAccess()) {
            val shared = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Bako/workspaces")
            if (shared.exists() || shared.mkdirs()) {
                if (shared.canWrite()) return shared
            }
        }
        val base = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        return File(base, "workspaces").apply { mkdirs() }
    }

    fun activeWorkspaceName(): String {
        val saved = prefs.getString(KEY_ACTIVE_WORKSPACE, DEFAULT_WORKSPACE).orEmpty()
        return runCatching { WorkspaceFileOps.sanitizeProjectName(saved) }.getOrDefault(DEFAULT_WORKSPACE)
    }

    fun activeWorkspaceDir(): File {
        val name = activeWorkspaceName()
        return File(workspacesBaseDir(), name).apply { mkdirs() }
    }

    fun selectOrCreateWorkspace(name: String): WorkspaceInfo {
        val safe = WorkspaceFileOps.sanitizeProjectName(name)
        val dir = File(workspacesBaseDir(), safe).apply { mkdirs() }
        prefs.edit().putString(KEY_ACTIVE_WORKSPACE, safe).apply()
        return inspect(dir)
    }

    fun listWorkspaces(): List<WorkspaceInfo> {
        val base = workspacesBaseDir()
        // Always ensure active workspace exists
        val active = File(base, activeWorkspaceName()).apply { mkdirs() }
        val dirs = base.listFiles()?.filter { it.isDirectory && runCatching { WorkspaceFileOps.sanitizeProjectName(it.name) }.isSuccess }
            ?: listOf(active)
        return dirs
            .map(::inspect)
            .sortedWith(compareByDescending<WorkspaceInfo> { it.name == active.name }.thenByDescending { it.lastModifiedMs })
    }

    private fun inspect(dir: File): WorkspaceInfo {
        val children = dir.listFiles().orEmpty()
        val lastMod = children.maxOfOrNull { it.lastModified() } ?: dir.lastModified()
        return WorkspaceInfo(
            name = dir.name,
            directory = dir,
            fileCount = children.size,
            lastModifiedMs = lastMod
        )
    }

    private fun hasSharedExternalWriteAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching { Environment.isExternalStorageManager() }.getOrDefault(false)
        } else {
            false
        }
    }

    companion object {
        private const val PREFS_NAME = "omni_agent_workspace"
        private const val KEY_ACTIVE_WORKSPACE = "active_workspace"
        const val DEFAULT_WORKSPACE = "default"

        @Volatile private var instance: AgentWorkspaceManager? = null

        fun get(context: Context): AgentWorkspaceManager {
            return instance ?: synchronized(this) {
                instance ?: AgentWorkspaceManager(context).also { instance = it }
            }
        }
    }
}
