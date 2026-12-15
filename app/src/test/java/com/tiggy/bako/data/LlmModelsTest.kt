package com.tiggy.bako.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LlmModelsTest {
    @Test
    fun bundledCatalogHasThreeGgufChatModelsAndOneLocalDecisionModel() {
        val models = LlmCatalog.parse(File("src/main/assets/llm_models.json").readText())
        val chat = models.filter { it.kind == LlmModelKind.Chat }
        val ggufChat = chat.filter { it.engine == LlmModelEngine.LlamaGguf }
        val decision = models.single { it.kind == LlmModelKind.Decision }

        assertEquals(listOf("nanbeige4.3-3b", "inkling2-mini", "qwen4-35b-a3b"), chat.map { it.id })
        assertTrue(models.all { it.revision.matches(Regex("[0-9a-f]{40}")) })
        assertEquals(chat.size, ggufChat.size)

        val nanbeige = ggufChat.single { it.id == "nanbeige4.3-3b" }
        assertEquals("nanbeige", nanbeige.family)
        assertEquals("tiggychan/Nanbeige4.3-3B-Hexagon-NPU-GGUF", nanbeige.repo)
        assertEquals("Nanbeige4.3-3B-HEX-IQ4_NL.gguf", nanbeige.ggufEntryFile)
        assertEquals(2_684_932_928L, nanbeige.totalBytes)
        assertEquals("7348e0bd0cf0a5b6a28022b156c60ddd6d42de765b3f213dad540a2a4b6fe645",
            nanbeige.artifacts.single().sha256)
        assertEquals(nanbeige, LlmCatalog.parse(LlmCatalog.manifest(nanbeige)).single())

        val inkling = ggufChat.single { it.id == "inkling2-mini" }
        assertEquals("inkling2-mini", inkling.id)
        assertEquals("inkling2", inkling.family)
        assertEquals("unsloth/Inkling-2-Mini-GGUF", inkling.repo)
        assertEquals("Inkling-2-Mini-UD-Q2_K_XL.gguf", inkling.ggufEntryFile)
        assertEquals("mmproj-F16.gguf", inkling.ggufMmprojFile)
        assertEquals(inkling, LlmCatalog.parse(LlmCatalog.manifest(inkling)).single())

        val qwen4 = ggufChat.single { it.id == "qwen4-35b-a3b" }
        assertEquals("qwen4", qwen4.family)
        assertEquals("tiggychan/bako-models", qwen4.repo)
        assertEquals("qwen4-35b-a3b-npu/HEX-IQ2_XXS/Qwen4-35B-A3B-HEX-IQ2_XXS-00001-of-00002.gguf", qwen4.ggufEntryFile)
        assertEquals("mmproj-Qwen4-35B-A3B-F16.gguf", qwen4.ggufMmprojFile)
        assertEquals(3, qwen4.artifacts.size)
        assertEquals(qwen4, LlmCatalog.parse(LlmCatalog.manifest(qwen4)).single())
        assertEquals("elephant-1", decision.id)
        assertEquals("baselabs/elephant-1", decision.repo)
        assertTrue(decision.localOnly)
        assertTrue(decision.artifacts.all { it.url.isEmpty() })
        assertEquals(LlmModelSpec.DECISION_REQUIRED_FILES.toSet(),
            decision.artifacts.map(LlmModelArtifact::path).toSet())
        assertEquals("764ef1834ffe7721f11ff7ed2ba42c3616140493b7505e2928eee057496c95a4",
            decision.artifacts.single { it.path == LlmModelSpec.DECISION_WEIGHTS }.sha256)
    }

    @Test
    fun rejectsUnpinnedRevisionAndUnexpectedFiles() {
        val model = LlmCatalog.parse(File("src/main/assets/llm_models.json").readText()).first().toJson()
        model.put("revision", "main")
        assertThrows(IllegalArgumentException::class.java) { LlmModelSpec.fromJson(model) }
        model.put("revision", "3208b55b2e3c948016c9d380a697be881a1f12f8")
        model.getJSONArray("files").getJSONObject(0).put("path", "../../config.json")
        assertThrows(IllegalArgumentException::class.java) { LlmModelSpec.fromJson(model) }
    }

    @Test
    fun manifestRoundTripRetainsIntegrityMetadata() {
        val model = LlmCatalog.parse(File("src/main/assets/llm_models.json").readText()).first()
        val restored = LlmCatalog.parse(LlmCatalog.manifest(model)).single()
        assertEquals(model, restored)
    }
}
