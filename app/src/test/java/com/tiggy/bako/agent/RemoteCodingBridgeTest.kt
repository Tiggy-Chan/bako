package com.tiggy.bako.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.Reader
import java.net.HttpURLConnection
import java.net.URL

class RemoteCodingBridgeTest {
    @Test
    fun responseReaderStopsAtCapWithoutReadingRestOfStream() {
        val source = object : Reader() {
            var charsRead = 0
            override fun read(cbuf: CharArray, off: Int, len: Int): Int {
                // Represents an arbitrarily long body; a read past the cap is a test failure.
                check(charsRead + len <= RemoteCodingBridge.MAX_RESPONSE_CHARS)
                repeat(len) { cbuf[off + it] = 'x' }
                charsRead += len
                return len
            }
            override fun close() {}
        }
        val response = RemoteCodingBridge.readBoundedResponse(source)
        assertEquals(RemoteCodingBridge.MAX_RESPONSE_CHARS, response.length)
        assertEquals(RemoteCodingBridge.MAX_RESPONSE_CHARS, source.charsRead)
        assertEquals("短响应", RemoteCodingBridge.readBoundedResponse("短响应".reader()))
    }

    @Test
    fun credentialsAreNeverConfiguredForAutomaticRedirects() {
        val conn = fakeConnection(307)
        RemoteCodingBridge.configureTaskConnection(conn, "unit-test-only")
        assertFalse(conn.instanceFollowRedirects)
        assertEquals("POST", conn.requestMethod)
        assertEquals("Bearer unit-test-only", conn.getRequestProperty("Authorization"))
    }

    @Test
    fun redirectsAreRejectedWithoutOpeningResponseStream() {
        val conn = fakeConnection(302)
        val error = runCatching { RemoteCodingBridge.readTaskResponse(conn) }.exceptionOrNull()
        assertTrue(error is IllegalStateException)
        assertTrue(error?.message.orEmpty().contains("HTTP 302"))
        assertFalse(conn.streamOpened)
    }

    @Test
    fun normalResponseAndHttpErrorKeepExistingSemantics() {
        assertEquals("ok", RemoteCodingBridge.readTaskResponse(fakeConnection(200, "ok")))
        val error = runCatching { RemoteCodingBridge.readTaskResponse(fakeConnection(403, "denied")) }.exceptionOrNull()
        assertTrue(error?.message.orEmpty().contains("HTTP 403"))
        assertTrue(error?.message.orEmpty().contains("denied"))
    }

    private class FakeConnection(private val status: Int, private val body: String = "") :
        HttpURLConnection(URL("https://example.invalid/rpc")) {
        var streamOpened = false
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy() = false
        override fun getResponseCode() = status
        override fun getInputStream(): InputStream {
            streamOpened = true
            return ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))
        }
        override fun getErrorStream(): InputStream = inputStream
    }

    private fun fakeConnection(status: Int, body: String = "") = FakeConnection(status, body)
}
