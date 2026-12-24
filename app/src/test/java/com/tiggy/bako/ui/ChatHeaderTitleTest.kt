package com.tiggy.bako.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatHeaderTitleTest {
    @Test fun compactChatModelTitleKeepsCoreModelName() {
        assertEquals("Nanbeige4.3 3B", compactChatModelTitle("Nanbeige4.3 3B (Agent · 思考 · NPU)"))
        assertEquals("Nanbeige4.3 3B", compactChatModelTitle("Nanbeige4.3 3B (Agent · 思考 · NPU) · Agent"))
        assertEquals("Inkling-2-Mini", compactChatModelTitle("Inkling-2-Mini (MoE · 识图)"))
        assertEquals("Qwen4-35B-A3B", compactChatModelTitle("Qwen4-35B-A3B (MoE · 识图 · NPU)"))
        assertEquals("Nanbeige4.3-3B", compactChatModelTitle("Nanbeige4.3-3B-HEX-IQ4_NL (IQ4_NL)"))
        assertEquals("gemma-4-E2B", compactChatModelTitle("gemma-4-E2B-it-UD-Q4_K_XL.gguf"))
        assertEquals("DeepSeek-R1-Distill-Qwen-7B", compactChatModelTitle("DeepSeek-R1-Distill-Qwen-7B-Q4_K_M"))
        assertEquals("Qwen3-4B", compactChatModelTitle("Qwen3-4B-Instruct (Q4_K_M)"))
        assertEquals("gpt-5", compactChatModelTitle("gpt-5"))
        assertEquals("claude-sonnet-4-5", compactChatModelTitle("claude-sonnet-4-5"))
        assertEquals("对话模型", compactChatModelTitle("对话模型"))
        assertEquals("未选择模型", compactChatModelTitle("未选择模型"))
        assertEquals("Qwen3-4B", compactChatModelTitle("Qwen3-4B (nested (inner))"))
        assertEquals("elephant-1", compactChatModelTitle("elephant-1.Q4_K_M.gguf"))
        assertEquals("Qwen4-35B-A3B", compactChatModelTitle("Qwen4-35B-A3B-HEX-IQ2_XXS-00001-of-00002.gguf"))
        assertEquals("Foo·Bar", compactChatModelTitle("Foo·Bar"))
        assertEquals("o1-it", compactChatModelTitle("o1-it"))
        assertEquals("R1-IT", compactChatModelTitle("R1-IT"))
        assertEquals("v2-fp16", compactChatModelTitle("v2-fp16"))
        assertEquals("", compactChatModelTitle("   "))
    }
}
