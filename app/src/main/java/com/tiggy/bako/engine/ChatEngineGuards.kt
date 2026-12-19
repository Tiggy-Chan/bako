package com.tiggy.bako.engine

/**
 * Pure-Kotlin safety guards shared by GGUF (llama.cpp) and MNN chat engines.
 * Zero JNI dependencies — 100% host JVM unit-testable.
 */
object ChatEngineGuards {
    /**
     * Clamps [requestedMaxNewTokens] strictly below [effectiveContextTokens] while reserving
     * enough prompt headroom ([reservedPromptTokens]) so short first-turn messages (like "你好")
     * with system prompts and Agent tool schemas never abort with "当前输入超过上下文预算".
     */
    fun clampMaxNewTokens(
        requestedMaxNewTokens: Int,
        effectiveContextTokens: Int,
        reservedPromptTokens: Int = 256
    ): Int {
        val positive = requestedMaxNewTokens.coerceAtLeast(1).toLong()
        if (effectiveContextTokens <= 1) return positive.toInt()
        val ctx = effectiveContextTokens.toLong()
        val reserve = reservedPromptTokens.coerceAtLeast(1).toLong()
        val ceiling = (ctx - reserve).coerceAtLeast(1L)
        return positive.coerceAtMost(ceiling).toInt()
    }

    /** Estimates a conservative token count for prompt text (UTF-8 CJK ~1–1.5 tok/char, ASCII ~0.35 tok/char). */
    fun estimatePromptTokens(messages: List<Pair<String, String>>): Int {
        var total = 32
        for ((role, content) in messages) {
            total += 8 + role.length / 2
            var cjkOrNonAscii = 0
            var ascii = 0
            for (ch in content) {
                if (ch.code > 127) cjkOrNonAscii++ else ascii++
            }
            total += cjkOrNonAscii + (ascii + 2) / 3
        }
        return total
    }

    /** Enriches cryptic native GGUF loader errors with clear user-facing guidance while keeping the raw cause. */
    fun formatFriendlyGgufLoadError(raw: String): String {
        val archMatch = Regex("""unknown model architecture:\s*'([^']+)'""", RegexOption.IGNORE_CASE).find(raw)
        val arch = archMatch?.groupValues?.getOrNull(1)?.lowercase().orEmpty()
        val isAsrArch = arch == "parakeet" || arch == "whisper" || arch.endsWith("_asr") || arch.contains("sensevoice")
        val isNonChatArch = arch == "tts" || arch.endsWith("_tts") || arch.contains("_tts_") ||
            arch == "moss_image" || arch.startsWith("moss_image_") ||
            arch == "wan" || arch.startsWith("wan_") || arch.startsWith("wan2") ||
            arch == "flux" || arch.startsWith("flux_") || arch.startsWith("flux2") ||
            arch == "sd" || arch.startsWith("sd_") || arch.startsWith("sdxl")
        return when {
            isAsrArch ->
                "所选模型为语音识别（ASR）架构「$arch」，不能作为对话模型加载。请在「语音转写」工作区使用，或切换为对话 LLM 模型（$raw）"
            isNonChatArch ->
                "所选模型属于非对话模态架构「$arch」，不能作为对话模型加载，请在对应的图像/视频/语音工作区中使用（$raw）"
            raw.contains("unknown model architecture", ignoreCase = true) ->
                "当前版本内置 llama.cpp 暂不支持该模型架构（$raw），请先更换其他 GGUF 模型或等待后续引擎升级"
            raw.contains("key not found in model:", ignoreCase = true) ->
                "该 GGUF 文件缺少必需元数据字段（$raw），可能为非标准/早期量化版本，请更换标准 GGUF 权重"
            raw.contains("failed to load GGUF split", ignoreCase = true) ||
                (raw.contains("split", ignoreCase = true) && raw.contains("failed to open", ignoreCase = true)) ->
                "多片 GGUF 模型缺少分片文件，请确认所有 0000x-of-0000N 分片均已放入同一目录后重试（$raw）"
            else -> raw
        }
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
