package com.tiggy.bako.api

import com.tiggy.bako.engine.ReasoningEffort
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

/**
 * Pure Kotlin HTTP/1.1, multipart, OpenAI, and Anthropic Messages API protocol primitives.
 * Tested directly on JVM without Android dependencies.
 */
data class HttpRequest(
    val method: String,
    val rawPath: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: ByteArray
) {
    fun header(name: String): String? = headers[name.lowercase(Locale.US)]
    fun bodyUtf8(): String = String(body, StandardCharsets.UTF_8)
}

data class MultipartPart(
    val name: String,
    val filename: String?,
    val contentType: String?,
    val data: ByteArray
)

data class ParsedChatMessage(
    val role: String,
    val text: String,
    val base64Images: List<Pair<String, String>> = emptyList() // (mimeType, base64)
)

data class ParsedToolSpec(
    val name: String,
    val description: String,
    val inputSchemaJson: JSONObject
)

data class ParsedToolCall(
    val id: String,
    val name: String,
    val arguments: JSONObject
)

data class ParsedChatRequest(
    val model: String,
    val systemPrompt: String,
    val messages: List<ParsedChatMessage>,
    val tools: List<ParsedToolSpec>,
    val maxTokens: Int,
    val hasExplicitMaxTokens: Boolean = true,
    val temperature: Float,
    val topP: Float,
    val stream: Boolean,
    val thinking: Boolean,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.fromLegacy(thinking),
    val thinkingBudgetTokens: Int = 0,
    val stopSequences: List<String>
)

object LocalApiProtocol {
    const val MAX_HEADER_BYTES = 32 * 1024
    const val MAX_BODY_BYTES = 48 * 1024 * 1024 // 48 MB cap for audio/image uploads

    private val MODEL_CTX_SUFFIX_REGEX = Regex("""\[\d+[kKmM]\]$""")
    private val MULTIPART_BOUNDARY_REGEX = Regex("""boundary=(?:"([^"]+)"|([^;\s]+))""", RegexOption.IGNORE_CASE)
    private val CD_NAME_REGEX = Regex("""name="([^"]+)"""")
    private val CD_FILENAME_REGEX = Regex("""filename="([^"]*)"""")
    private val TOOL_BLOCK_REGEX = Regex("""<tool_call>\s*([\s\S]*?)\s*</tool_call>""", RegexOption.IGNORE_CASE)
    private val XML_FN_REGEX = Regex("""<function=([^>\s]+)>([\s\S]*?)</function>""", RegexOption.IGNORE_CASE)
    private val XML_PARAM_REGEX = Regex("""<parameter=([^>\s]+)>([\s\S]*?)</parameter>""", RegexOption.IGNORE_CASE)
    private val CRLF_CRLF = byteArrayOf('\r'.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte())
    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    /** Strips client-side context suffix tags such as `[1M]` or `[256k]` (used by Claude Code). */
    fun stripModelContextSuffix(model: String): String =
        model.trim().replace(MODEL_CTX_SUFFIX_REGEX, "").trim()

    /** Rough UTF-8 token estimator for Anthropic `/v1/messages/count_tokens`. */
    fun estimateAnthropicInputTokens(json: JSONObject): Int {
        var chars = 0
        when (val sys = json.opt("system")) {
            is String -> chars += sys.length
            is JSONArray -> chars += sys.toString().length
        }
        json.optJSONArray("messages")?.let { chars += it.toString().length }
        json.optJSONArray("tools")?.let { chars += it.toString().length }
        return ((chars / 3.2) + 8).toInt().coerceAtLeast(1)
    }

    /** Extracts the presented Bearer or x-api-key token from request headers. */
    fun extractPresentedToken(headers: Map<String, String>): String {
        val authHeader = headers["authorization"]?.trim().orEmpty()
        val bearer = if (authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim()
        } else {
            ""
        }
        val apiKey = headers["x-api-key"]?.trim().orEmpty()
        return bearer.ifEmpty { apiKey }
    }

    /** Constant-time token comparison supporting both `Authorization: Bearer` and `x-api-key`. */
    fun isAuthorized(headers: Map<String, String>, expectedToken: String): Boolean {
        val cleanExpected = expectedToken.trim()
        if (cleanExpected.isEmpty()) return false
        val candidate = extractPresentedToken(headers)
        if (candidate.isEmpty()) return false
        return MessageDigest.isEqual(
            candidate.toByteArray(StandardCharsets.UTF_8),
            cleanExpected.toByteArray(StandardCharsets.UTF_8)
        )
    }

    /** Parses a single HTTP/1.1 request including `Content-Length` or `Transfer-Encoding: chunked`. */
    fun parseHttpRequest(input: InputStream, maxBodyBytes: Int = MAX_BODY_BYTES): HttpRequest? {
        val headerBuf = ByteArrayOutputStream()
        var state = 0 // match \r\n\r\n
        while (headerBuf.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) {
                if (headerBuf.size() == 0) return null
                break
            }
            headerBuf.write(b)
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }
        if (state != 4) return null

        val headerText = String(headerBuf.toByteArray(), StandardCharsets.ISO_8859_1)
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val reqParts = lines[0].split(" ")
        if (reqParts.size < 2) return null
        val method = reqParts[0].uppercase(Locale.US)
        val rawTarget = reqParts[1]
        val qIdx = rawTarget.indexOf('?')
        val path = (if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget).trimEnd('/').ifEmpty { "/" }
        val query = if (qIdx >= 0 && qIdx + 1 < rawTarget.length) {
            parseQueryString(rawTarget.substring(qIdx + 1))
        } else {
            emptyMap()
        }

        val headers = linkedMapOf<String, String>()
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                val k = lines[i].substring(0, colon).trim().lowercase(Locale.US)
                val v = lines[i].substring(colon + 1).trim()
                headers[k] = v
            }
        }

        val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.US).orEmpty()
        val body = if ("chunked" in transferEncoding) {
            readChunkedBody(input, maxBodyBytes)
        } else {
            val rawLen = headers["content-length"]?.trim()
            val contentLengthLong = if (rawLen.isNullOrEmpty()) 0L else {
                rawLen.toLongOrNull() ?: throw IllegalArgumentException("Invalid Content-Length: $rawLen")
            }
            require(contentLengthLong in 0L..maxBodyBytes.toLong()) {
                "Request body exceeds ${maxBodyBytes / (1024 * 1024)} MB limit"
            }
            readFixedBody(input, contentLengthLong.toInt())
        }
        return HttpRequest(method, rawTarget, path, query, headers, body)
    }

    private fun readFixedBody(input: InputStream, length: Int): ByteArray {
        if (length <= 0) return ByteArray(0)
        val buf = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val read = input.read(buf, offset, length - offset)
            if (read < 0) break
            offset += read
        }
        return if (offset == length) buf else buf.copyOf(offset)
    }

    private fun readChunkedBody(input: InputStream, maxBodyBytes: Int): ByteArray {
        val out = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readAsciiLine(input) ?: break
            val hex = sizeLine.substringBefore(';').trim()
            val chunkSizeLong = hex.toLongOrNull(16) ?: break
            if (chunkSizeLong <= 0L) {
                // Consume trailing headers until blank line
                while (true) {
                    val trailer = readAsciiLine(input)
                    if (trailer.isNullOrEmpty()) break
                }
                break
            }
            val remainingAllowed = maxBodyBytes.toLong() - out.size().toLong()
            require(chunkSizeLong <= remainingAllowed) { "Chunked request body exceeds limit" }
            val chunk = readFixedBody(input, chunkSizeLong.toInt())
            out.write(chunk)
            readAsciiLine(input) // consume trailing CRLF after chunk data
        }
        return out.toByteArray()
    }

    private fun readAsciiLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                val len = sb.length
                if (len > 0 && sb[len - 1] == '\r') sb.setLength(len - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
            if (sb.length > 4096) break
        }
        return sb.toString()
    }

    private fun parseQueryString(raw: String): Map<String, String> {
        val out = linkedMapOf<String, String>()
        raw.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val eq = pair.indexOf('=')
            val k = if (eq >= 0) urlDecode(pair.substring(0, eq)) else urlDecode(pair)
            val v = if (eq >= 0) urlDecode(pair.substring(eq + 1)) else ""
            if (k.isNotEmpty()) out[k] = v
        }
        return out
    }

    private fun urlDecode(s: String): String =
        runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)

    /** Parses `multipart/form-data` payloads (for `/v1/audio/transcriptions`, `/v1/ocr`, `/v1/images`). */
    fun parseMultipart(body: ByteArray, contentType: String): List<MultipartPart> {
        val boundaryMatch = MULTIPART_BOUNDARY_REGEX.find(contentType) ?: return emptyList()
        val boundary = boundaryMatch.groupValues[1].ifEmpty { boundaryMatch.groupValues[2] }
        if (boundary.isEmpty()) return emptyList()
        val delimiter = "--$boundary".toByteArray(StandardCharsets.ISO_8859_1)
        val positions = findAllOccurrences(body, delimiter)
        if (positions.size < 2) return emptyList()

        val parts = mutableListOf<MultipartPart>()
        for (i in 0 until positions.size - 1) {
            var start = positions[i] + delimiter.size
            // Skip CRLF right after boundary
            if (start + 1 < body.size && body[start] == '\r'.code.toByte() && body[start + 1] == '\n'.code.toByte()) {
                start += 2
            } else if (start + 1 < body.size && body[start] == '-'.code.toByte() && body[start + 1] == '-'.code.toByte()) {
                break
            }
            var end = positions[i + 1]
            if (end >= 2 && body[end - 2] == '\r'.code.toByte() && body[end - 1] == '\n'.code.toByte()) {
                end -= 2
            }
            if (start >= end) continue

            val headerEnd = indexOfBytes(body, CRLF_CRLF, start, end)
            if (headerEnd < 0) continue
            val headerBlock = String(body, start, headerEnd - start, StandardCharsets.UTF_8)
            val dataStart = headerEnd + 4
            val partBytes = body.copyOfRange(dataStart, end)

            var name = ""
            var filename: String? = null
            var partContentType: String? = null
            headerBlock.split("\r\n").forEach { line ->
                val lower = line.lowercase(Locale.US)
                if (lower.startsWith("content-disposition:")) {
                    CD_NAME_REGEX.find(line)?.let { name = it.groupValues[1] }
                    CD_FILENAME_REGEX.find(line)?.let { filename = it.groupValues[1] }
                } else if (lower.startsWith("content-type:")) {
                    partContentType = line.substringAfter(':').trim()
                }
            }
            if (name.isNotEmpty()) {
                parts += MultipartPart(name, filename, partContentType, partBytes)
            }
        }
        return parts
    }

    private fun findAllOccurrences(haystack: ByteArray, needle: ByteArray): List<Int> {
        val m = needle.size
        if (m == 0 || m > haystack.size) return emptyList()
        // Boyer-Moore-Horspool bad-character skip table (linear-sublinear on multi-MB binary uploads)
        val skip = IntArray(256) { m }
        for (k in 0 until m - 1) skip[needle[k].toInt() and 0xFF] = m - 1 - k
        val out = mutableListOf<Int>()
        var i = 0
        val limit = haystack.size - m
        val lastIdx = m - 1
        val lastByte = needle[lastIdx]
        while (i <= limit) {
            val endByte = haystack[i + lastIdx]
            if (endByte == lastByte) {
                var j = lastIdx - 1
                while (j >= 0 && haystack[i + j] == needle[j]) j--
                if (j < 0) {
                    out += i
                    i += m
                    continue
                }
            }
            i += skip[endByte.toInt() and 0xFF]
        }
        return out
    }

    private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int, to: Int): Int {
        val m = needle.size
        val limit = minOf(to, haystack.size) - m
        if (m == 0 || from > limit) return -1
        val first = needle[0]
        var i = from
        while (i <= limit) {
            if (haystack[i] == first) {
                var j = 1
                while (j < m && haystack[i + j] == needle[j]) j++
                if (j == m) return i
            }
            i++
        }
        return -1
    }

    /** Parses OpenAI `/v1/chat/completions` JSON into unified [ParsedChatRequest]. */
    fun parseOpenAiChatRequest(
        json: JSONObject,
        defaultMaxTokens: Int = 8192,
        defaultReasoningEffort: ReasoningEffort = ReasoningEffort.Off
    ): ParsedChatRequest {
        val model = json.optString("model").trim()
        val stream = json.optBoolean("stream", false)
        val explicitMax = json.optInt("max_completion_tokens", 0).takeIf { it > 0 }
            ?: json.optInt("max_tokens", 0).takeIf { it > 0 }
        val maxTokens = (explicitMax ?: defaultMaxTokens).coerceIn(16, 65_536)
        val temperature = json.optDouble("temperature", 0.7).toFloat().coerceIn(0f, 2f)
        val topP = json.optDouble("top_p", 0.9).toFloat().coerceIn(0.05f, 1f)
        val explicitEffortRaw = json.optString("reasoning_effort").takeIf { it.isNotBlank() }
            ?: json.optJSONObject("reasoning")?.optString("effort")?.takeIf { it.isNotBlank() }
        val reasoningEffort = if (explicitEffortRaw != null) {
            ReasoningEffort.fromRaw(explicitEffortRaw, fallback = ReasoningEffort.High)
        } else if (json.has("enable_thinking")) {
            ReasoningEffort.fromLegacy(json.optBoolean("enable_thinking", false))
        } else {
            defaultReasoningEffort
        }
        val thinking = reasoningEffort.isEnabled
        val thinkingBudget = json.optInt("thinking_budget_tokens", 0).coerceIn(0, 65_536)
        val stops = parseStopSequences(json.opt("stop"))

        val tools = parseOpenAiTools(json.optJSONArray("tools"))
        val systemParts = mutableListOf<String>()
        val messages = mutableListOf<ParsedChatMessage>()
        val rawMessages = json.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until rawMessages.length()) {
            val m = rawMessages.optJSONObject(i) ?: continue
            val role = m.optString("role", "user").lowercase(Locale.US)
            val (text, images) = extractOpenAiContent(m)
            when (role) {
                "system", "developer" -> if (text.isNotBlank()) systemParts += text
                "tool" -> {
                    val toolCallId = m.optString("tool_call_id")
                    val name = m.optString("name")
                    val rendered = buildString {
                        append("[Tool Result")
                        if (name.isNotBlank()) append(" ($name)")
                        if (toolCallId.isNotBlank()) append(" #$toolCallId")
                        append("]\n")
                        append(text)
                    }
                    messages += ParsedChatMessage("user", rendered)
                }
                "assistant" -> {
                    val toolCalls = m.optJSONArray("tool_calls")
                    val fullText = buildString {
                        if (text.isNotBlank()) append(text)
                        if (toolCalls != null && toolCalls.length() > 0) {
                            if (isNotEmpty()) append('\n')
                            for (tcIdx in 0 until toolCalls.length()) {
                                val tc = toolCalls.optJSONObject(tcIdx) ?: continue
                                val fn = tc.optJSONObject("function") ?: continue
                                val argsRaw = fn.optString("arguments", "{}")
                                val argsObj = runCatching { JSONObject(argsRaw) }.getOrDefault(JSONObject())
                                append("<tool_call>")
                                append(JSONObject().put("name", fn.optString("name")).put("arguments", argsObj))
                                append("</tool_call>\n")
                            }
                        }
                    }.trim()
                    if (fullText.isNotBlank()) messages += ParsedChatMessage("assistant", fullText)
                }
                else -> {
                    if (text.isNotBlank() || images.isNotEmpty()) {
                        messages += ParsedChatMessage("user", text, images)
                    }
                }
            }
        }
        return ParsedChatRequest(
            model = model,
            systemPrompt = systemParts.joinToString("\n\n"),
            messages = messages,
            tools = tools,
            maxTokens = maxTokens,
            hasExplicitMaxTokens = explicitMax != null,
            temperature = temperature,
            topP = topP,
            stream = stream,
            thinking = thinking,
            reasoningEffort = reasoningEffort,
            thinkingBudgetTokens = thinkingBudget,
            stopSequences = stops
        )
    }

    /** Parses Anthropic `/v1/messages` JSON (Claude Code & SDK compatible) into [ParsedChatRequest]. */
    fun parseAnthropicMessagesRequest(
        json: JSONObject,
        defaultMaxTokens: Int = 8192,
        defaultReasoningEffort: ReasoningEffort = ReasoningEffort.Off
    ): ParsedChatRequest {
        val model = json.optString("model").trim()
        val stream = json.optBoolean("stream", false)
        val explicitMax = json.optInt("max_tokens", 0).takeIf { it > 0 }
        val maxTokens = (explicitMax ?: defaultMaxTokens).coerceIn(16, 65_536)
        val temperature = json.optDouble("temperature", 0.7).toFloat().coerceIn(0f, 2f)
        val topP = json.optDouble("top_p", 0.9).toFloat().coerceIn(0.05f, 1f)
        val thinkingObj = json.optJSONObject("thinking")
        val thinkingType = thinkingObj?.optString("type")?.trim()?.lowercase(Locale.US).orEmpty()
        val explicitEffortRaw = json.optString("reasoning_effort").takeIf { it.isNotBlank() }
            ?: json.optJSONObject("output_config")?.optString("effort")?.takeIf { it.isNotBlank() }
            ?: thinkingObj?.optString("effort")?.takeIf { it.isNotBlank() }
            ?: json.optString("effort").takeIf { it.isNotBlank() }
        val reasoningEffort = when {
            thinkingType == "disabled" -> ReasoningEffort.Off
            explicitEffortRaw != null -> ReasoningEffort.fromRaw(explicitEffortRaw, fallback = ReasoningEffort.High)
            thinkingType == "enabled" || thinkingType == "adaptive" -> {
                val budget = thinkingObj?.optInt("budget_tokens", 0) ?: 0
                when {
                    budget >= 16_000 -> ReasoningEffort.XHigh
                    budget in 1..4_096 -> ReasoningEffort.Low
                    else -> ReasoningEffort.High
                }
            }
            else -> defaultReasoningEffort
        }
        val thinking = reasoningEffort.isEnabled
        val thinkingBudget = (thinkingObj?.optInt("budget_tokens", 0) ?: 0).coerceIn(0, 65_536)
        val stops = parseStopSequences(json.opt("stop_sequences"))

        val systemPrompt = when (val sys = json.opt("system")) {
            is String -> sys
            is JSONArray -> (0 until sys.length()).mapNotNull { idx ->
                val obj = sys.optJSONObject(idx)
                obj?.optString("text")?.takeIf { it.isNotBlank() }
            }.joinToString("\n\n")
            else -> ""
        }

        val tools = parseAnthropicTools(json.optJSONArray("tools"))
        val messages = mutableListOf<ParsedChatMessage>()
        val rawMessages = json.optJSONArray("messages") ?: JSONArray()
        for (i in 0 until rawMessages.length()) {
            val m = rawMessages.optJSONObject(i) ?: continue
            val role = m.optString("role", "user").lowercase(Locale.US)
            val (text, images) = extractAnthropicContent(m.opt("content"))
            val normalizedRole = if (role == "assistant") "assistant" else "user"
            if (text.isNotBlank() || images.isNotEmpty()) {
                messages += ParsedChatMessage(normalizedRole, text, images)
            }
        }
        return ParsedChatRequest(
            model = model,
            systemPrompt = systemPrompt,
            messages = messages,
            tools = tools,
            maxTokens = maxTokens,
            hasExplicitMaxTokens = explicitMax != null,
            temperature = temperature,
            topP = topP,
            stream = stream,
            thinking = thinking,
            reasoningEffort = reasoningEffort,
            thinkingBudgetTokens = thinkingBudget,
            stopSequences = stops
        )
    }

    private fun parseOpenAiTools(array: JSONArray?): List<ParsedToolSpec> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            val obj = array.optJSONObject(idx) ?: return@mapNotNull null
            val fn = obj.optJSONObject("function") ?: obj
            val name = fn.optString("name").trim()
            if (name.isEmpty()) return@mapNotNull null
            ParsedToolSpec(
                name = name,
                description = fn.optString("description").trim(),
                inputSchemaJson = fn.optJSONObject("parameters") ?: fn.optJSONObject("input_schema") ?: JSONObject()
            )
        }
    }

    private fun parseAnthropicTools(array: JSONArray?): List<ParsedToolSpec> {
        if (array == null) return emptyList()
        return (0 until array.length()).mapNotNull { idx ->
            val obj = array.optJSONObject(idx) ?: return@mapNotNull null
            val name = obj.optString("name").trim()
            if (name.isEmpty()) return@mapNotNull null
            ParsedToolSpec(
                name = name,
                description = obj.optString("description").trim(),
                inputSchemaJson = obj.optJSONObject("input_schema") ?: JSONObject()
            )
        }
    }

    private fun extractOpenAiContent(message: JSONObject): Pair<String, List<Pair<String, String>>> {
        val raw = message.opt("content")
        if (raw is String) return raw to emptyList()
        if (raw !is JSONArray) return "" to emptyList()
        val texts = mutableListOf<String>()
        val images = mutableListOf<Pair<String, String>>()
        for (i in 0 until raw.length()) {
            val part = raw.optJSONObject(i) ?: continue
            when (part.optString("type")) {
                "text", "input_text" -> part.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
                "image_url" -> {
                    val url = part.optJSONObject("image_url")?.optString("url") ?: part.optString("image_url")
                    parseDataUriImage(url)?.let(images::add)
                }
            }
        }
        return texts.joinToString("\n") to images
    }

    private fun extractAnthropicContent(raw: Any?): Pair<String, List<Pair<String, String>>> {
        if (raw is String) return raw to emptyList()
        if (raw !is JSONArray) return "" to emptyList()
        val texts = mutableListOf<String>()
        val images = mutableListOf<Pair<String, String>>()
        for (i in 0 until raw.length()) {
            val part = raw.optJSONObject(i) ?: continue
            when (part.optString("type")) {
                "text" -> part.optString("text").takeIf { it.isNotBlank() }?.let(texts::add)
                "image" -> {
                    val src = part.optJSONObject("source")
                    if (src != null && src.optString("type") == "base64") {
                        val mime = src.optString("media_type", "image/png")
                        val data = src.optString("data")
                        if (data.isNotBlank()) images += mime to data
                    }
                }
                "tool_use" -> {
                    val obj = JSONObject()
                        .put("name", part.optString("name"))
                        .put("arguments", part.optJSONObject("input") ?: JSONObject())
                    texts += "<tool_call>$obj</tool_call>"
                }
                "tool_result" -> {
                    val id = part.optString("tool_use_id")
                    val content = when (val c = part.opt("content")) {
                        is String -> c
                        is JSONArray -> (0 until c.length()).mapNotNull { j ->
                            c.optJSONObject(j)?.optString("text")
                        }.joinToString("\n")
                        else -> ""
                    }
                    texts += "[Tool Result #$id]\n$content"
                }
            }
        }
        return texts.joinToString("\n") to images
    }

    private fun parseDataUriImage(url: String): Pair<String, String>? {
        if (!url.startsWith("data:image/", ignoreCase = true)) return null
        val comma = url.indexOf(',')
        if (comma < 0) return null
        val meta = url.substring(5, comma)
        if (!meta.contains(";base64", ignoreCase = true)) return null
        val mime = meta.substringBefore(';')
        val data = url.substring(comma + 1).trim()
        return if (data.isNotEmpty()) mime to data else null
    }

    private fun parseStopSequences(raw: Any?): List<String> = when (raw) {
        is String -> if (raw.isNotEmpty()) listOf(raw) else emptyList()
        is JSONArray -> (0 until raw.length()).mapNotNull { raw.optString(it).takeIf(String::isNotEmpty) }
        else -> emptyList()
    }

    /** Escapes raw text for inclusion inside a JSON string literal (without outer quotes). */
    fun jsonEscapeFragment(raw: String): String {
        val sb = StringBuilder(raw.length + 8)
        for (ch in raw) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (ch.code < 0x20) {
                    val code = ch.code
                    sb.append("\\u00").append(HEX_DIGITS[(code ushr 4) and 0xF]).append(HEX_DIGITS[code and 0xF])
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }

    /** Augments system prompt with compact tool schemas when client supplies tool definitions. */
    fun buildSystemPromptWithTools(baseSystem: String, tools: List<ParsedToolSpec>): String {
        val cleanBase = baseSystem.trim().ifBlank {
            "You are a helpful local assistant running on Bako. Be accurate and concise."
        }
        if (tools.isEmpty()) return cleanBase
        val sb = StringBuilder(cleanBase)
        sb.append("\n\nYou have access to the following tools. When you need to invoke a tool, emit one or more ")
        sb.append("<tool_call><function=tool_name><parameter=arg_name>value</parameter></function></tool_call> ")
        sb.append("(preferred for multiline code/HTML) or <tool_call>{\"name\":\"tool_name\",\"arguments\":{...}}</tool_call> ")
        sb.append("blocks and wait for the tool result.\n")
        sb.append("Available tools:\n")
        tools.forEach { t ->
            sb.append("- ").append(t.name)
            if (t.description.isNotBlank()) sb.append(": ").append(t.description)
            if (t.inputSchemaJson.length() > 0) {
                sb.append(" | schema: ").append(t.inputSchemaJson.toString())
            }
            sb.append('\n')
        }
        return sb.toString().trim()
    }

    private val TOOL_ID_SEQ = java.util.concurrent.atomic.AtomicLong(System.nanoTime())
    private fun nextToolCallId(): String {
        val v = TOOL_ID_SEQ.incrementAndGet()
        val hex = java.lang.Long.toHexString(v)
        return if (hex.length >= 16) "toolu_${hex.take(16)}" else "toolu_${hex.padStart(16, '0')}"
    }

    /**
     * Zero-regex single-pass parser for `<tool_call>{...}</tool_call>` JSON blocks, wrapped Qwen XML
     * `<tool_call><function=Name><parameter=k>v</parameter></function></tool_call>` blocks,
     * and bare `<function=Name><parameter=k>v</parameter></function>` blocks.
     */
    fun extractToolCalls(rawOutput: String, allowedNames: Set<String> = emptySet()): Pair<String, List<ParsedToolCall>> {
        if (!rawOutput.contains("<tool_call", ignoreCase = true) && !rawOutput.contains("<function=", ignoreCase = true)) {
            return rawOutput.trim() to emptyList()
        }
        val calls = ArrayList<ParsedToolCall>(4)

        fun parseXmlParams(body: String): JSONObject {
            val args = JSONObject()
            var p = 0
            val bLen = body.length
            while (p < bLen) {
                val pOpen = body.indexOf("<parameter=", p, ignoreCase = true)
                if (pOpen < 0) break
                val nameStart = pOpen + 11
                val gt = body.indexOf('>', nameStart)
                if (gt < 0) break
                val closeTag = body.indexOf("</parameter>", gt + 1, ignoreCase = true)
                if (closeTag < 0) break
                val k = body.substring(nameStart, gt).trim()
                if (k.isNotEmpty() && !k.any(Char::isWhitespace)) {
                    var vStart = gt + 1
                    var vEnd = closeTag
                    if (vStart < vEnd && body[vStart] == '\n') vStart++
                    if (vEnd > vStart && body[vEnd - 1] == '\n') vEnd--
                    val rawVal = body.substring(vStart, vEnd)
                    val trimmedVal = rawVal.trim()
                    val typed: Any = when {
                        trimmedVal.equals("true", ignoreCase = true) -> true
                        trimmedVal.equals("false", ignoreCase = true) -> false
                        trimmedVal.startsWith("{") && trimmedVal.endsWith("}") ->
                            runCatching { JSONObject(trimmedVal) }.getOrDefault(rawVal)
                        trimmedVal.startsWith("[") && trimmedVal.endsWith("]") ->
                            runCatching { JSONArray(trimmedVal) }.getOrDefault(rawVal)
                        else -> rawVal
                    }
                    args.put(k, typed)
                }
                p = closeTag + 12
            }
            return args
        }

        fun tryParseXmlFn(text: String, from: Int): Triple<String, JSONObject, Int>? {
            val fOpen = text.indexOf("<function=", from, ignoreCase = true)
            if (fOpen < 0) return null
            val nameStart = fOpen + 10
            val gt = text.indexOf('>', nameStart)
            if (gt < 0) return null
            val fClose = text.indexOf("</function>", gt + 1, ignoreCase = true)
            if (fClose < 0) return null
            val fnName = text.substring(nameStart, gt).trim()
            if (fnName.isEmpty() || fnName.any(Char::isWhitespace)) return null
            return Triple(fnName, parseXmlParams(text.substring(gt + 1, fClose)), fClose + 11)
        }

        val cleanedOut = StringBuilder(rawOutput.length)
        var pos = 0
        val len = rawOutput.length
        while (pos < len) {
            val tcIdx = rawOutput.indexOf("<tool_call>", pos, ignoreCase = true)
            val fnIdx = rawOutput.indexOf("<function=", pos, ignoreCase = true)
            val nextIdx = when {
                tcIdx >= 0 && fnIdx >= 0 -> minOf(tcIdx, fnIdx)
                tcIdx >= 0 -> tcIdx
                fnIdx >= 0 -> fnIdx
                else -> -1
            }
            if (nextIdx < 0) {
                cleanedOut.append(rawOutput, pos, len)
                break
            }
            if (nextIdx > pos) cleanedOut.append(rawOutput, pos, nextIdx)

            if (nextIdx == tcIdx) {
                val endTag = rawOutput.indexOf("</tool_call>", tcIdx + 11, ignoreCase = true)
                if (endTag < 0) {
                    cleanedOut.append(rawOutput, tcIdx, len)
                    break
                }
                val inner = rawOutput.substring(tcIdx + 11, endTag).trim()
                var parsedName = ""
                var parsedArgs: JSONObject? = null
                if (inner.startsWith("{")) {
                    val obj = runCatching { JSONObject(inner) }.getOrNull()
                    if (obj != null) {
                        parsedName = obj.optString("name").trim()
                        parsedArgs = obj.optJSONObject("arguments")
                            ?: obj.optJSONObject("input")
                            ?: obj.optString("arguments").takeIf { it.startsWith("{") }?.let {
                                runCatching { JSONObject(it) }.getOrNull()
                            }
                            ?: JSONObject()
                    }
                } else {
                    tryParseXmlFn(inner, 0)?.let { (n, a, _) ->
                        parsedName = n
                        parsedArgs = a
                    }
                }
                if (parsedName.isNotEmpty() && parsedArgs != null && (allowedNames.isEmpty() || parsedName in allowedNames)) {
                    calls += ParsedToolCall(nextToolCallId(), parsedName, parsedArgs)
                } else {
                    cleanedOut.append(rawOutput, tcIdx, endTag + 12)
                }
                pos = endTag + 12
            } else {
                val res = tryParseXmlFn(rawOutput, fnIdx)
                if (res == null) {
                    cleanedOut.append(rawOutput[fnIdx])
                    pos = fnIdx + 1
                } else {
                    val (parsedName, parsedArgs, afterIdx) = res
                    if (allowedNames.isEmpty() || parsedName in allowedNames) {
                        calls += ParsedToolCall(nextToolCallId(), parsedName, parsedArgs)
                    } else {
                        cleanedOut.append(rawOutput, fnIdx, afterIdx)
                    }
                    pos = afterIdx
                }
            }
        }
        return cleanedOut.toString().trim() to calls
    }

    /** Builds standard OpenAI `/v1/chat/completions` JSON response. */
    fun buildOpenAiChatResponse(
        id: String,
        model: String,
        text: String,
        reasoning: String,
        toolCalls: List<ParsedToolCall>,
        promptTokens: Int,
        completionTokens: Int
    ): JSONObject {
        val msg = JSONObject().put("role", "assistant")
        if (toolCalls.isNotEmpty()) {
            msg.put("content", if (text.isBlank()) JSONObject.NULL else text)
            msg.put("tool_calls", JSONArray().apply {
                toolCalls.forEach { tc ->
                    put(
                        JSONObject()
                            .put("id", tc.id)
                            .put("type", "function")
                            .put(
                                "function",
                                JSONObject()
                                    .put("name", tc.name)
                                    .put("arguments", tc.arguments.toString())
                            )
                    )
                }
            })
        } else {
            msg.put("content", text)
        }
        if (reasoning.isNotBlank()) msg.put("reasoning_content", reasoning)
        val finishReason = if (toolCalls.isNotEmpty()) "tool_calls" else "stop"
        return JSONObject()
            .put("id", id)
            .put("object", "chat.completion")
            .put("created", System.currentTimeMillis() / 1000L)
            .put("model", model)
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("message", msg)
                        .put("finish_reason", finishReason)
                )
            )
            .put(
                "usage",
                JSONObject()
                    .put("prompt_tokens", promptTokens)
                    .put("completion_tokens", completionTokens)
                    .put("total_tokens", promptTokens + completionTokens)
            )
    }

    /** Builds standard Anthropic `/v1/messages` JSON response (Claude Code compatible). */
    fun buildAnthropicMessageResponse(
        id: String,
        model: String,
        text: String,
        reasoning: String,
        toolCalls: List<ParsedToolCall>,
        inputTokens: Int,
        outputTokens: Int
    ): JSONObject {
        val blocks = JSONArray()
        if (reasoning.isNotBlank()) {
            blocks.put(JSONObject().put("type", "thinking").put("thinking", reasoning))
        }
        if (text.isNotBlank() || toolCalls.isEmpty()) {
            blocks.put(JSONObject().put("type", "text").put("text", text))
        }
        toolCalls.forEach { tc ->
            blocks.put(
                JSONObject()
                    .put("type", "tool_use")
                    .put("id", tc.id)
                    .put("name", tc.name)
                    .put("input", tc.arguments)
            )
        }
        val stopReason = if (toolCalls.isNotEmpty()) "tool_use" else "end_turn"
        return JSONObject()
            .put("id", id)
            .put("type", "message")
            .put("role", "assistant")
            .put("model", model)
            .put("content", blocks)
            .put("stop_reason", stopReason)
            .put("stop_sequence", JSONObject.NULL)
            .put(
                "usage",
                JSONObject()
                    .put("input_tokens", inputTokens)
                    .put("output_tokens", outputTokens)
            )
    }

    fun formatOpenAiSseDelta(
        id: String,
        model: String,
        contentDelta: String?,
        finishReason: String? = null,
        reasoningDelta: String? = null
    ): String {
        val delta = JSONObject()
        if (reasoningDelta != null) delta.put("reasoning_content", reasoningDelta)
        if (contentDelta != null) delta.put("content", contentDelta)
        val chunk = JSONObject()
            .put("id", id)
            .put("object", "chat.completion.chunk")
            .put("created", System.currentTimeMillis() / 1000L)
            .put("model", model)
            .put(
                "choices",
                JSONArray().put(
                    JSONObject()
                        .put("index", 0)
                        .put("delta", delta)
                        .put("finish_reason", finishReason ?: JSONObject.NULL)
                )
            )
        return "data: $chunk\n\n"
    }

    fun formatAnthropicSseEvent(eventName: String, payload: JSONObject): String =
        "event: $eventName\ndata: $payload\n\n"

    fun buildOpenAiError(message: String, type: String = "invalid_request_error", code: String? = null): JSONObject =
        JSONObject().put(
            "error",
            JSONObject()
                .put("message", message)
                .put("type", type)
                .apply { if (code != null) put("code", code) }
        )

    fun buildAnthropicError(message: String, type: String = "invalid_request_error"): JSONObject =
        JSONObject()
            .put("type", "error")
            .put("error", JSONObject().put("type", type).put("message", message))
}
