package com.tiggy.bako.data

import org.json.JSONObject

/** Counts and durations for exactly one assistant message, including all its local inference steps. */
data class LlmUsage(
    val promptTokens: Int,
    val generatedTokens: Int,
    val droppedMessages: Int = 0,
    val prefillUs: Long = 0,
    val decodeUs: Long = 0,
    val prefilledTokens: Int = promptTokens,
    val decodedTokens: Int = generatedTokens,
    val estimated: Boolean = false
) {
    val prefillRate get() = tokensPerSecond(prefilledTokens, prefillUs)
    val decodeRate get() = tokensPerSecond(decodedTokens, decodeUs)

    // Never divide an entire turn's token count by only a subset of its timings.
    operator fun plus(other: LlmUsage) = LlmUsage(
        promptTokens + other.promptTokens, generatedTokens + other.generatedTokens,
        droppedMessages + other.droppedMessages,
        if (prefillUs > 0 && other.prefillUs > 0) prefillUs + other.prefillUs else 0,
        if (decodeUs > 0 && other.decodeUs > 0) decodeUs + other.decodeUs else 0,
        prefilledTokens + other.prefilledTokens, decodedTokens + other.decodedTokens, estimated || other.estimated
    )

    fun toJson(): JSONObject = JSONObject()
        .put("input", promptTokens).put("output", generatedTokens).put("dropped", droppedMessages)
        .put("prefilled", prefilledTokens).put("prefillUs", prefillUs).put("decodeUs", decodeUs)
        .put("decoded", decodedTokens).put("estimated", estimated)

    companion object {
        fun fromJson(json: JSONObject): LlmUsage? {
            val input = json.optInt("input", -1)
            val output = json.optInt("output", -1)
            if (input < 0 || output < 0 || (input == 0 && output == 0)) return null
            return LlmUsage(input, output, json.optInt("dropped").coerceAtLeast(0),
                json.optLong("prefillUs").coerceAtLeast(0), json.optLong("decodeUs").coerceAtLeast(0),
                json.optInt("prefilled", input).coerceIn(0, input), json.optInt("decoded", output).coerceIn(0, output),
                json.optBoolean("estimated"))
        }
    }
}

internal fun tokensPerSecond(tokens: Int, elapsedUs: Long): Double? =
    if (tokens > 0 && elapsedUs > 0L) tokens * 1_000_000.0 / elapsedUs else null
