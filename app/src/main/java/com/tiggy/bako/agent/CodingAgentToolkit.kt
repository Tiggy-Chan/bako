package com.tiggy.bako.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * Clean-room on-device Coding Agent productivity toolkit (L1, 100% Play-Store compliant, zero PRoot):
 * - `workspace_plan`: structured multi-step coding task tracker persisted to `.bako_plan.json` in the workspace
 * - `workspace_symbols`: fast multi-language symbol & heading outline extractor (Kotlin/Java/Python/TS/JS/C++/Go/Rust/MD)
 * - `workspace_check`: deterministic static syntax & structural validator (JSON, balanced delimiters, XML/HTML tags)
 */
object CodingAgentToolkit {
    private const val PLAN_FILE = ".bako_plan.json"
    private const val MAX_CHECK_FILE_BYTES = 256 * 1024

    fun updateOrReadPlan(workspaceRoot: File, action: String, stepsJson: JSONArray?): String {
        val planFile = File(workspaceRoot, PLAN_FILE)
        val act = action.trim().lowercase(Locale.ROOT).ifEmpty { "read" }
        if (act == "clear") {
            planFile.delete()
            return "已清空当前工作区任务计划。"
        }
        if (act == "set" || act == "update") {
            val arr = stepsJson ?: JSONArray()
            val normalized = JSONArray()
            for (i in 0 until minOf(arr.length(), 20)) {
                val item = arr.optJSONObject(i)
                if (item != null) {
                    val title = item.optString("title", "").trim().take(120)
                    if (title.isNotEmpty()) {
                        val st = item.optString("status", "pending").lowercase(Locale.ROOT)
                            .takeIf { it in setOf("pending", "in_progress", "done", "blocked") } ?: "pending"
                        normalized.put(JSONObject().put("title", title).put("status", st))
                    }
                } else {
                    val title = arr.optString(i, "").trim().take(120)
                    if (title.isNotEmpty()) normalized.put(JSONObject().put("title", title).put("status", "pending"))
                }
            }
            workspaceRoot.mkdirs()
            planFile.writeText(JSONObject().put("updatedAt", System.currentTimeMillis()).put("steps", normalized).toString(2), Charsets.UTF_8)
        }
        if (!planFile.isFile) return "当前工作区尚未创建任务计划（可传入 action=set 与 steps 创建）。"
        val obj = runCatching { JSONObject(planFile.readText(Charsets.UTF_8)) }.getOrNull() ?: return "计划文件格式异常"
        val steps = obj.optJSONArray("steps") ?: JSONArray()
        if (steps.length() == 0) return "当前任务计划为空。"
        return buildString {
            appendLine("当前工作区编码计划（${steps.length()} 步）：")
            for (i in 0 until steps.length()) {
                val s = steps.optJSONObject(i) ?: continue
                val icon = when (s.optString("status")) {
                    "done" -> "[x]"
                    "in_progress" -> "[~]"
                    "blocked" -> "[!]"
                    else -> "[ ]"
                }
                appendLine("${i + 1}. $icon ${s.optString("title")}")
            }
        }.trim()
    }

    fun extractSymbols(workspaceRoot: File, relativePath: String): String {
        val file = runCatching { WorkspaceFileOps.resolveSafe(workspaceRoot, relativePath, allowRoot = false) }.getOrElse { return "路径非法：${it.message}" }
        if (!file.isFile) return "文件不存在：$relativePath"
        if (file.length() > MAX_CHECK_FILE_BYTES) return "文件超过 256 KB，跳过符号提取：$relativePath"
        val lines = file.readLines(Charsets.UTF_8)
        val ext = file.extension.lowercase(Locale.ROOT)
        val patterns = when (ext) {
            "kt", "java" -> listOf(Regex("""^\s*(?:public|private|internal|protected|open|sealed|data|abstract|suspend|override|\s)*(?:class|interface|object|enum\s+class|fun)\s+([A-Za-z_][A-Za-z0-9_]*)"""))
            "py" -> listOf(Regex("""^\s*(?:async\s+)?(?:def|class)\s+([A-Za-z_][A-Za-z0-9_]*)"""))
            "js", "ts", "jsx", "tsx", "mjs" -> listOf(
                Regex("""^\s*(?:export\s+)?(?:default\s+)?(?:async\s+)?(?:function|class|interface|type)\s+([A-Za-z_$][A-Za-z0-9_$]*)"""),
                Regex("""^\s*(?:export\s+)?(?:const|let|var)\s+([A-Za-z_$][A-Za-z0-9_$]*)\s*=\s*(?:async\s*)?\(""")
            )
            "c", "cc", "cpp", "h", "hpp" -> listOf(
                Regex("""^\s*(?:class|struct|enum(?:\s+class)?|namespace)\s+([A-Za-z_][A-Za-z0-9_]*)"""),
                Regex("""^[A-Za-z_][A-Za-z0-9_:*&<>\s]+\s+([A-Za-z_][A-Za-z0-9_:]*)\s*\([^;]*\)\s*(?:const)?\s*\{?$""")
            )
            "go" -> listOf(Regex("""^\s*(?:func(?:\s*\([^)]*\))?\s+|type\s+)([A-Za-z_][A-Za-z0-9_]*)"""))
            "rs" -> listOf(Regex("""^\s*(?:pub(?:\([^)]*\))?\s+)?(?:async\s+)?(?:fn|struct|enum|trait|impl)\s+([A-Za-z_][A-Za-z0-9_]*)"""))
            "md", "markdown" -> listOf(Regex("""^(#{1,4}\s+.+)$"""))
            else -> listOf(Regex("""^\s*(?:class|def|function|fun|fn|func|struct|interface)\s+([A-Za-z_][A-Za-z0-9_]*)"""))
        }
        val hits = mutableListOf<String>()
        lines.forEachIndexed { idx, line ->
            for (p in patterns) {
                val m = p.find(line)
                if (m != null) {
                    val snippet = line.trim().take(88)
                    hits += "L${idx + 1}: $snippet"
                    break
                }
            }
        }
        if (hits.isEmpty()) return "$relativePath（${lines.size} 行）：未检测到顶层符号定义。"
        return buildString {
            appendLine("$relativePath 符号大纲（共 ${lines.size} 行，提取 ${hits.size} 项）：")
            hits.take(80).forEach { appendLine("  $it") }
            if (hits.size > 80) appendLine("  … 其余 ${hits.size - 80} 项已省略")
        }.trim()
    }

    fun checkWorkspaceFile(workspaceRoot: File, relativePath: String): String {
        val file = runCatching { WorkspaceFileOps.resolveSafe(workspaceRoot, relativePath, allowRoot = false) }.getOrElse { return "路径非法：${it.message}" }
        if (!file.isFile) return "文件不存在：$relativePath"
        if (file.length() > MAX_CHECK_FILE_BYTES) return "文件超过 256 KB，跳过静态校验：$relativePath"
        val text = file.readText(Charsets.UTF_8)
        val ext = file.extension.lowercase(Locale.ROOT)
        val issues = mutableListOf<String>()

        when (ext) {
            "json" -> {
                val trimmed = text.trim()
                if (Regex(""",\s*[}\]]""").containsMatchIn(trimmed)) {
                    issues += "JSON 语法错误：存在非标准尾随逗号（RFC 8259 不允许）"
                }
                val res = runCatching {
                    if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
                }
                res.exceptionOrNull()?.let { issues += "JSON 语法错误：${it.message}" }
            }
            "xml", "html", "htm", "svg" -> {
                checkBalancedXmlTags(text, issues)
            }
            "kt", "java", "js", "ts", "jsx", "tsx", "mjs", "c", "cc", "cpp", "h", "hpp", "go", "rs", "css", "py" -> {
                checkBalancedDelimiters(text, issues)
            }
        }
        val lineCount = text.lines().size
        return if (issues.isEmpty()) {
            "[PASS] $relativePath 静态校验通过（$lineCount 行，${file.length()} B，零语法/括号错误）。"
        } else {
            buildString {
                appendLine("[FAIL] $relativePath 发现 ${issues.size} 处问题（$lineCount 行）：")
                issues.take(15).forEach { appendLine("- $it") }
            }.trim()
        }
    }

    private fun checkBalancedDelimiters(src: String, issues: MutableList<String>) {
        val stack = ArrayDeque<Pair<Char, Int>>()
        var line = 1
        var inSingle = false; var inDouble = false; var escaped = false
        var inLineComment = false; var inBlockComment = false
        var i = 0
        while (i < src.length) {
            val ch = src[i]
            val next = if (i + 1 < src.length) src[i + 1] else '\u0000'
            if (ch == '\n') { line++; inLineComment = false; escaped = false; i++; continue }
            if (inLineComment) { i++; continue }
            if (inBlockComment) {
                if (ch == '*' && next == '/') { inBlockComment = false; i += 2; continue }
                i++; continue
            }
            if (inSingle) {
                if (!escaped && ch == '\'') inSingle = false
                escaped = !escaped && ch == '\\'
                i++; continue
            }
            if (inDouble) {
                if (!escaped && ch == '"') inDouble = false
                escaped = !escaped && ch == '\\'
                i++; continue
            }
            if (ch == '/' && next == '/') { inLineComment = true; i += 2; continue }
            if (ch == '/' && next == '*') { inBlockComment = true; i += 2; continue }
            if (ch == '\'') { inSingle = true; escaped = false; i++; continue }
            if (ch == '"') { inDouble = true; escaped = false; i++; continue }
            when (ch) {
                '(', '[', '{' -> stack.addLast(ch to line)
                ')', ']', '}' -> {
                    val expected = when (ch) { ')' -> '('; ']' -> '['; else -> '{' }
                    if (stack.isEmpty()) {
                        issues += "第 $line 行：多余的闭合符 '$ch'"
                    } else {
                        val (open, openLine) = stack.removeLast()
                        if (open != expected) {
                            issues += "第 $line 行：闭合符 '$ch' 与第 $openLine 行的 '$open' 不匹配"
                        }
                    }
                }
            }
            i++
        }
        if (inBlockComment) issues += "文件末尾存在未闭合的块注释 /*"
        while (stack.isNotEmpty()) {
            val (open, openLine) = stack.removeLast()
            issues += "第 $openLine 行：未闭合的 '$open'"
        }
    }

    private fun checkBalancedXmlTags(src: String, issues: MutableList<String>) {
        val voidTags = setOf("meta", "link", "img", "br", "hr", "input", "source", "area", "base", "col", "embed", "param", "track", "wbr")
        val cleaned = src.replace(Regex("<!--[\\s\\S]*?-->"), "").replace(Regex("(?is)<script[^>]*>[\\s\\S]*?</script>"), "").replace(Regex("(?is)<style[^>]*>[\\s\\S]*?</style>"), "")
        val tagRegex = Regex("""<(/?)([A-Za-z][A-Za-z0-9:_-]*)([^>]*?)(/?)>""")
        val stack = ArrayDeque<String>()
        for (m in tagRegex.findAll(cleaned)) {
            val isClosing = m.groupValues[1] == "/"
            val tag = m.groupValues[2].lowercase(Locale.ROOT)
            val selfClosing = m.groupValues[4] == "/" || tag in voidTags
            if (selfClosing) continue
            if (!isClosing) {
                stack.addLast(tag)
            } else {
                if (stack.isEmpty()) {
                    issues += "多余的闭合标签 </$tag>"
                } else {
                    val top = stack.removeLast()
                    if (top != tag) issues += "标签不匹配：期望 </$top>，实际遇到 </$tag>"
                }
            }
        }
        if (stack.isNotEmpty()) {
            issues += "未闭合标签：${stack.joinToString(", ") { "<$it>" }}"
        }
    }
}
