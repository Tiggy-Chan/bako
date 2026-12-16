package com.tiggy.bako.engine

/**
 * Pure-Kotlin safety guards shared by GGUF (llama.cpp) and MNN chat engines.
 * Zero JNI dependencies — 100% host JVM unit-testable.
 */
object ChatEngineGuards {
    /**
     * Clamps [requestedMaxNewTokens] strictly below [effectiveContextTokens] with safe prompt
     * headroom so neither GGUF nor MNN native sessions ever abort with "输出长度必须小于上下文预算".
     */
    fun clampMaxNewTokens(requestedMaxNewTokens: Int, effectiveContextTokens: Int): Int {
        val positive = requestedMaxNewTokens.coerceAtLeast(1)
        if (effectiveContextTokens <= 1) return positive
        val ceiling = if (effectiveContextTokens > 512) effectiveContextTokens - 256 else (effectiveContextTokens - 1).coerceAtLeast(1)
        return positive.coerceAtMost(ceiling)
    }

    /** Enriches cryptic native GGUF loader errors with clear user-facing guidance while keeping the raw cause. */
    fun formatFriendlyGgufLoadError(raw: String): String = when {
        raw.contains("unknown model architecture", ignoreCase = true) ->
            "当前版本内置 llama.cpp 暂不支持该模型架构（$raw），请先更换其他 GGUF 模型或等待后续引擎升级"
        raw.contains("failed to load GGUF split", ignoreCase = true) ||
            (raw.contains("split", ignoreCase = true) && raw.contains("failed to open", ignoreCase = true)) ->
            "多片 GGUF 模型缺少分片文件，请确认所有 0000x-of-0000N 分片均已放入同一目录后重试（$raw）"
        else -> raw
    }

    /**
     * Enforces MNN's strict native invariant: `[system, user, assistant, ..., user]` with non-empty content.
     * Merges consecutive same-role turns (tool loops, retries after failed turns) and drops blank items.
     */
    fun normalizeAlternatingMessages(messages: List<Pair<String, String>>): List<Pair<String, String>> {
        val systemParts = mutableListOf<String>()
        val turns = mutableListOf<Pair<String, String>>()
        for ((rawRole, rawContent) in messages) {
            val content = rawContent.trim()
            if (content.isEmpty()) continue
            when (rawRole.trim().lowercase()) {
                "system" -> systemParts += content
                "assistant" -> {
                    if (turns.isEmpty()) continue
                    if (turns.last().first == "assistant") {
                        turns[turns.lastIndex] = "assistant" to (turns.last().second + "\n\n" + content)
                    } else {
                        turns += "assistant" to content
                    }
                }
                else -> {
                    if (turns.isNotEmpty() && turns.last().first == "user") {
                        turns[turns.lastIndex] = "user" to (turns.last().second + "\n\n" + content)
                    } else {
                        turns += "user" to content
                    }
                }
            }
        }
        if (turns.isEmpty()) {
            turns += "user" to "你好"
        } else if (turns.last().first != "user") {
            turns += "user" to "请继续"
        }
        val cappedTurns = if (turns.size > 999) {
            val tail = turns.takeLast(999)
            if (tail.first().first == "assistant") tail.drop(1) else tail
        } else turns
        val sys = systemParts.joinToString("\n\n").ifBlank { "You are a helpful local assistant running on Bako." }
        return listOf("system" to sys) + cappedTurns
    }
}
