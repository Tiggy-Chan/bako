package com.tiggy.bako.agent

import android.content.Context
import java.io.File
import java.util.Locale

data class AgentSkillSummary(val name: String, val description: String, val filePath: String, val body: String)

/**
 * Open-standard `SKILL.md` parser and directory scanner for Bako's Agent Harness.
 *
 * Scans `<dir>/<skill-name>/SKILL.md` (workspace `.skills/`, workspace `skills/`, Bako shared
 * `skills/`, plus built-in APK `assets/skills/<skill-name>/SKILL.md`), parses YAML frontmatter
 * (`name`, `description`) and Markdown body cleanly without external YAML libraries.
 */
object AgentSkillLoader {
    private const val MAX_SKILL_BYTES = 64 * 1024
    private const val MAX_SKILLS = 32
    fun discoverBuiltInAssetSkills(context: Context): List<AgentSkillSummary> {
        val assets = context.applicationContext.assets
        val dirs = runCatching { assets.list("skills")?.sortedBy { it.lowercase(Locale.US) }.orEmpty() }.getOrDefault(emptyList())
        return dirs.mapNotNull { dir ->
            runCatching {
                assets.open("skills/$dir/SKILL.md").bufferedReader(Charsets.UTF_8).use { reader ->
                    val raw = reader.readText()
                    if (raw.toByteArray(Charsets.UTF_8).size > MAX_SKILL_BYTES) null
                    else parseSkillMarkdown(raw, "asset://skills/$dir/SKILL.md", dir)
                }
            }.getOrNull()
        }
    }
    fun mergeSkills(vararg groups: List<AgentSkillSummary>): List<AgentSkillSummary> {
        val seen = linkedMapOf<String, AgentSkillSummary>()
        for (group in groups) {
            for (sk in group) {
                if (seen.size >= MAX_SKILLS) break
                if (!seen.containsKey(sk.name)) seen[sk.name] = sk
            }
        }
        return seen.values.toList()
    }
    fun discoverSkills(vararg roots: File?): List<AgentSkillSummary> {
        val seen = linkedMapOf<String, AgentSkillSummary>()
        for (root in roots) {
            if (root == null || !root.isDirectory) continue
            val candidates = listOf(File(root, ".skills"), File(root, "skills"), root)
            for (base in candidates) {
                if (!base.isDirectory) continue
                val subDirs = base.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name.lowercase(Locale.US) }.orEmpty()
                for (dir in subDirs) {
                    if (seen.size >= MAX_SKILLS) break
                    val skillFile = File(dir, "SKILL.md")
                    if (!skillFile.isFile || skillFile.length() > MAX_SKILL_BYTES) continue
                    val parsed = runCatching { parseSkillMarkdown(skillFile.readText(Charsets.UTF_8), skillFile.absolutePath, dir.name) }.getOrNull()
                    if (parsed != null && !seen.containsKey(parsed.name)) { seen[parsed.name] = parsed }
                }
            }
        }
        return seen.values.toList()
    }
    fun parseSkillMarkdown(raw: String, filePath: String, fallbackName: String = "skill"): AgentSkillSummary? {
        val normalized = raw.replace("\r\n", "\n").trimStart('\uFEFF')
        if (normalized.isBlank()) return null
        var name = fallbackName; var description = ""; var body = normalized
        if (normalized.startsWith("---\n")) {
            val endIdx = normalized.indexOf("\n---", startIndex = 4)
            if (endIdx > 0) {
                val frontmatter = normalized.substring(4, endIdx); val after = normalized.substring(endIdx + 4).trimStart('\n', '\r'); body = after
                for (line in frontmatter.lines()) {
                    val colon = line.indexOf(':')
                    if (colon <= 0) continue
                    val key = line.substring(0, colon).trim().lowercase(Locale.US); val value = line.substring(colon + 1).trim().trim('"', '\'')
                    when (key) { "name" -> if (value.isNotBlank()) name = value; "description" -> if (value.isNotBlank()) description = value }
                }
            }
        }
        if (description.isBlank()) {
            description = body.lines().map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?.take(160).orEmpty()
        }
        return AgentSkillSummary(name = name.trim().ifBlank { fallbackName }, description = description.trim(), filePath = filePath, body = body.trim())
    }
    fun buildPromptIndex(skills: List<AgentSkillSummary>): String {
        if (skills.isEmpty()) return ""
        return buildString {
            append("\n\nAvailable SKILL.md workflows (call read_skill with name to load full instructions when relevant):\n")
            skills.forEach { sk ->
                append("- ").append(sk.name)
                if (sk.description.isNotBlank()) append(": ").append(sk.description.take(180))
                append('\n')
            }
        }.trimEnd()
    }
}
