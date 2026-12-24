package com.tiggy.bako.data

import com.tiggy.bako.engine.LlmStreamCallback
import com.tiggy.bako.engine.NativeLlmStream
import com.tiggy.bako.telemetry.SlidingTokenRateMeter
import com.tiggy.bako.ui.usageFields
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LlmUsageTest {
    @Test fun textFragmentsNeverAdvanceTheNativeClock() {
        val meter = SlidingTokenRateMeter()
        var total = 0
        var characters = 0
        val stream = NativeLlmStream(LlmStreamCallback { characters += it.length; true }) { count ->
            meter.record(count * 125_000_000L, count - total)
            total = count
        }
        stream.onToken("<think>")
        repeat(9) { i ->
            repeat(4) { stream.onToken("x") }
            stream.onGenerated(i + 1)
        }
        assertEquals(43, characters)
        assertEquals(9, total)
        assertEquals(8.0, meter.currentRate()!!, 0.00001)
    }

    @Test fun countOnlyEvaluatedPositionsAndKeepTimingUnits() {
        val usage = LlmUsage(2100, 9, prefillUs = 1_250_000, decodeUs = 1_000_000, prefilledTokens = 100, decodedTokens = 8)
        assertEquals(listOf("2100 → 9 tokens", "Prefill 80.00 tok/s", "Decode 8.00 tok/s"), usageFields(usage, Locale.US))
        assertNull(usage.copy(generatedTokens = 1, decodedTokens = 0, decodeUs = 5).decodeRate)
        assertNull(usage.copy(prefillUs = 0).prefillRate)
        assertEquals(listOf("≈2100 → 9 tokens"), usageFields(usage.copy(estimated = true), Locale.US))
        assertEquals(1_000_000.0 / 321.0, LlmUsage(1, 0, prefillUs = 321).prefillRate!!, 0.00001)
    }

    @Test fun aggregateDurationsBeforeCalculatingRates() {
        val a = LlmUsage(100, 8, prefillUs = 500_000, decodeUs = 1_000_000, prefilledTokens = 10)
        val b = LlmUsage(200, 4, prefillUs = 1_500_000, decodeUs = 2_000_000, prefilledTokens = 90)
        assertEquals(50.0, (a + b).prefillRate!!, 0.00001)
        assertEquals(4.0, (a + b).decodeRate!!, 0.00001)
        assertNull((a + b.copy(decodeUs = 0)).decodeRate)
    }

    @Test fun archiveKeepsSeveralRepliesAndLeavesLegacyMessagesUntouched() {
        val a = LlmUsage(45, 3, 0, 111_000, 233_005, 12, 2)
        val b = LlmUsage(51, 4, 1, 101_021, 421_234)
        val conv = LlmConversation("sample", "Test", "fixture", messages = listOf(
            LlmMessage("legacy", "assistant", "a"),
            LlmMessage("one", "assistant", "b", usage = a),
            LlmMessage("two", "assistant", "c", usage = b)
        ))
        val restored = LlmChatArchive.parse(LlmChatArchive.serialize(LlmChatSnapshot(listOf(conv), conv.id)))
        assertEquals(listOf(null, a, b), restored.conversations.single().messages.map { it.usage })
        assertTrue(restored.conversations.single().messages.last().contextContent() == "c")
    }
}
