package com.tiggy.qwenimage.api

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets

class LocalApiProtocolTest {
    @Test
    fun authAcceptsBearerAndAnthropicXApiKeyAndRejectsInvalid() {
        val token = "omni-secret-123456"
        assertTrue(LocalApiProtocol.isAuthorized(mapOf("authorization" to "Bearer $token"), token))
        assertTrue(LocalApiProtocol.isAuthorized(mapOf("x-api-key" to token), token))
        assertFalse(LocalApiProtocol.isAuthorized(mapOf("authorization" to "Bearer wrong"), token))
        assertFalse(LocalApiProtocol.isAuthorized(emptyMap(), token))
    }

    @Test
    fun parsesContentLengthAndChunkedHttpRequests() {
        val raw = "POST /v1/messages?foo=bar HTTP/1.1\r\nHost: 127.0.0.1:11435\r\nx-api-key: omni-1\r\nContent-Length: 13\r\n\r\n{\"hello\":123}"
        val req = LocalApiProtocol.parseHttpRequest(ByteArrayInputStream(raw.toByteArray(StandardCharsets.UTF_8)))
        assertNotNull(req)
        assertEquals("POST", req!!.method)
        assertEquals("/v1/messages", req.path)
        assertEquals("bar", req.query["foo"])
        assertEquals("omni-1", req.header("x-api-key"))
        assertEquals("{\"hello\":123}", req.bodyUtf8())

        val chunked = "POST /v1/chat/completions HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n6\r\n world\r\n0\r\n\r\n"
        val creq = LocalApiProtocol.parseHttpRequest(ByteArrayInputStream(chunked.toByteArray(StandardCharsets.UTF_8)))
        assertNotNull(creq)
        assertEquals("hello world", creq!!.bodyUtf8())
    }

    @Test
    fun parsesMultipartFormDataFileAndFields() {
        val boundary = "----OmniTestBoundary"
        val body = buildString {
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
            append("sensevoice-small\r\n")
            append("--$boundary\r\n")
            append("Content-Disposition: form-data; name=\"file\"; filename=\"clip.wav\"\r\n")
            append("Content-Type: audio/wav\r\n\r\n")
            append("RIFFDATA\r\n")
            append("--$boundary--\r\n")
        }.toByteArray(StandardCharsets.ISO_8859_1)

        val parts = LocalApiProtocol.parseMultipart(body, "multipart/form-data; boundary=$boundary")
        assertEquals(2, parts.size)
        assertEquals("model", parts[0].name)
        assertEquals("sensevoice-small", String(parts[0].data, StandardCharsets.UTF_8))
        assertEquals("file", parts[1].name)
        assertEquals("clip.wav", parts[1].filename)
        assertEquals("RIFFDATA", String(parts[1].data, StandardCharsets.ISO_8859_1))
    }

    @Test
    fun parsesAnthropicMessagesAndExtractsToolCalls() {
        val reqJson = JSONObject()
            .put("model", "inkling2-mini")
            .put("max_tokens", 512)
            .put("stream", true)
            .put("system", JSONArray().put(JSONObject().put("type", "text").put("text", "Be concise.")))
            .put(
                "tools",
                JSONArray().put(
                    JSONObject()
                        .put("name", "generate_image")
                        .put("description", "Generate an image locally")
                        .put("input_schema", JSONObject().put("type", "object"))
                )
            )
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Draw a cat")))
                )
            )

        val parsed = LocalApiProtocol.parseAnthropicMessagesRequest(reqJson)
        assertEquals("inkling2-mini", parsed.model)
        assertEquals("Be concise.", parsed.systemPrompt)
        assertEquals(1, parsed.tools.size)
        assertEquals("generate_image", parsed.tools.single().name)
        assertTrue(parsed.stream)

        val (prose, calls) = LocalApiProtocol.extractToolCalls(
            "好的，马上生成。<tool_call>{\"name\":\"generate_image\",\"arguments\":{\"prompt\":\"a cute cat\"}}</tool_call>",
            allowedNames = setOf("generate_image")
        )
        assertEquals("好的，马上生成。", prose)
        assertEquals(1, calls.size)
        assertEquals("generate_image", calls.single().name)
        assertEquals("a cute cat", calls.single().arguments.getString("prompt"))

        val anthropicResp = LocalApiProtocol.buildAnthropicMessageResponse(
            id = "msg_1",
            model = "inkling2-mini",
            text = prose,
            reasoning = "",
            toolCalls = calls,
            inputTokens = 12,
            outputTokens = 18
        )
        assertEquals("tool_use", anthropicResp.getString("stop_reason"))
        assertEquals(2, anthropicResp.getJSONArray("content").length())
        assertEquals("tool_use", anthropicResp.getJSONArray("content").getJSONObject(1).getString("type"))
    }

    @Test
    fun stripsContextSuffixAndParsesQwenXmlToolCalls() {
        assertEquals("gguf_qwen4_hex_iq2_xxs", LocalApiProtocol.stripModelContextSuffix("gguf_qwen4_hex_iq2_xxs[1M]"))
        assertEquals("qwen4", LocalApiProtocol.stripModelContextSuffix("qwen4[256k]"))
        assertEquals("inkling2-mini", LocalApiProtocol.stripModelContextSuffix("inkling2-mini"))

        val xmlRaw = """
            好的，我来写入文件。
            <tool_call>
            <function=Write>
            <parameter=file_path>
            pelican.html
            </parameter>
            <parameter=content>
            <svg viewBox="0 0 100 100"><circle cx="50" cy="50" r="40"/></svg>
            </parameter>
            </function>
            </tool_call>
        """.trimIndent()
        val (prose, calls) = LocalApiProtocol.extractToolCalls(xmlRaw, allowedNames = setOf("Write"))
        assertEquals("好的，我来写入文件。", prose)
        assertEquals(1, calls.size)
        assertEquals("Write", calls.single().name)
        assertEquals("pelican.html", calls.single().arguments.getString("file_path"))
        assertTrue(calls.single().arguments.getString("content").contains("<svg"))
    }
}
