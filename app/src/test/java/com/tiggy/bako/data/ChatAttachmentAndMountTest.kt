package com.tiggy.bako.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ChatAttachmentAndMountTest {
    @Test
    fun attachmentClassifierRoutesImagesAudioDocumentsAndRejectsBinaries() {
        val pngMagic = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0D, 0x0A, 0x1A, 0x0A)
        val heicMagic = byteArrayOf(0, 0, 0, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'h'.code.toByte(), 'e'.code.toByte(), 'i'.code.toByte(), 'c'.code.toByte())
        val wavMagic = "RIFF1234WAVEfmt ".toByteArray(Charsets.US_ASCII)
        val pdfMagic = "%PDF-1.7\n".toByteArray(Charsets.US_ASCII)
        val binaryMagic = byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte(), 0x00, 0x01)

        assertEquals(ChatAttachmentKind.Image, ChatAttachmentClassifier.classify("photo.jpg", "image/jpeg"))
        assertEquals(ChatAttachmentKind.Image, ChatAttachmentClassifier.classify("unknown", null, pngMagic))
        assertEquals(ChatAttachmentKind.Image, ChatAttachmentClassifier.classify("IMG_001.heic", null, heicMagic))
        assertEquals(ChatAttachmentKind.Audio, ChatAttachmentClassifier.classify("meeting.m4a", null))
        assertEquals(ChatAttachmentKind.Audio, ChatAttachmentClassifier.classify("clip.bin", null, wavMagic))
        assertEquals(ChatAttachmentKind.Document, ChatAttachmentClassifier.classify("paper.pdf", "application/pdf", pdfMagic))
        assertEquals(ChatAttachmentKind.Document, ChatAttachmentClassifier.classify("MainActivity.kt", "application/octet-stream"))
        assertEquals(ChatAttachmentKind.Document, ChatAttachmentClassifier.classify("notes", null, "Hello Bako!\n".toByteArray()))
        assertEquals(ChatAttachmentKind.Unsupported, ChatAttachmentClassifier.classify("app.apk", "application/vnd.android.package-archive", binaryMagic))
        assertEquals(ChatAttachmentKind.Unsupported, ChatAttachmentClassifier.classify("movie.mp4", "video/mp4", binaryMagic))
    }

    @Test
    fun siblingMmprojDoesNotMisbindToUnrelatedModelsInSharedDir() {
        val qwenMmproj = File("/tmp/mmproj-Qwen3.5-4B-F16.gguf")
        val gemmaMmproj = File("/tmp/mmproj-gemma-4-e2b-f16.gguf")
        val allMmprojs = listOf(qwenMmproj, gemmaMmproj)

        // Single-model directory pairs cleanly even with generic mmproj name
        val genericMmproj = File("/tmp/mmproj-model-f16.gguf")
        assertEquals(genericMmproj, InstalledHubModelsRepository.matchSiblingMmproj("DeepSeek-V4.gguf", listOf(genericMmproj), primaryGgufCount = 1))

        // Shared multi-model directory must NOT bind Qwen/Gemma mmproj onto pure-text Ternary-Bonsai
        assertNull(InstalledHubModelsRepository.matchSiblingMmproj("Ternary-Bonsai-2-4B-Q2_0.gguf", allMmprojs, primaryGgufCount = 10))
        // Matching family tokens DO pair cleanly
        assertEquals(qwenMmproj, InstalledHubModelsRepository.matchSiblingMmproj("DeepSeek-V4-Pro-Qwen3.5-4B-Uncensored.Q4_K_M.gguf", allMmprojs, primaryGgufCount = 10))
        assertEquals(gemmaMmproj, InstalledHubModelsRepository.matchSiblingMmproj("gemma-4-E2B-uncensored-Q4_K_P.gguf", allMmprojs, primaryGgufCount = 10))
    }

    @Test
    fun externalMountDedupAndDisplayNameHelpersPreventDuplicateAndGenericNames() {
        val root = Files.createTempDirectory("bako-mount-test").toFile()
        try {
            val child = File(root, "sub/models").apply { mkdirs() }
            val sibling = File(root.parentFile, root.name + "-other").apply { mkdirs() }
            try {
                val deduped = InstalledHubModelsRepository.deduplicateRootDirectories(listOf(child, root, sibling, root))
                assertEquals(2, deduped.size)
            } finally {
                sibling.deleteRecursively()
            }
        } finally {
            root.deleteRecursively()
        }

        assertEquals(
            "Qwen3-4B-Custom · Q4_K_M",
            InstalledHubModelsRepository.resolveExternalDisplayName("model", "model.gguf", "Qwen3-4B-Custom", "Q4_K_M")
        )
        assertEquals(
            "GUI-Owl-1.5-4B-MNN",
            InstalledHubModelsRepository.stripKnownModelExtension("GUI-Owl-1.5-4B-MNN")
        )
        assertEquals(
            "DeepSeek-V4-Q4_K_M",
            InstalledHubModelsRepository.stripKnownModelExtension("DeepSeek-V4-Q4_K_M.gguf")
        )
    }
}
