package com.tiggy.bako.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ModelDownloadServiceContractTest {

    @Test
    fun `fast-failed task before onStartCommand still promotes foreground first then self-stops`() {
        val decision = resolveDownloadFgsCommand(action = null, hasActiveTask = false)
        assertTrue(decision.mustPromoteForegroundFirst)
        assertFalse(decision.cancelActiveDownload)
        assertTrue(decision.stopImmediatelyAfterPromote)
    }

    @Test
    fun `active download promotes foreground and stays alive`() {
        val decision = resolveDownloadFgsCommand(action = null, hasActiveTask = true)
        assertTrue(decision.mustPromoteForegroundFirst)
        assertFalse(decision.cancelActiveDownload)
        assertFalse(decision.stopImmediatelyAfterPromote)
    }

    @Test
    fun `cancel action still satisfies startForeground contract before stopping`() {
        val decision = resolveDownloadFgsCommand(action = ModelDownloadService.ACTION_CANCEL, hasActiveTask = false)
        assertTrue(decision.mustPromoteForegroundFirst)
        assertTrue(decision.cancelActiveDownload)
        assertTrue(decision.stopImmediatelyAfterPromote)
    }

    @Test
    fun `document extractor rejects image bytes and image extensions`() {
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        assertTrue(DocumentTextExtractor.isImageInput("photo.png", null, ByteArray(0)))
        assertTrue(DocumentTextExtractor.isImageInput("file", "image/jpeg", ByteArray(0)))
        assertTrue(DocumentTextExtractor.isImageInput("unknown.bin", null, pngHeader))
        assertFalse(DocumentTextExtractor.isImageInput("notes.md", "text/markdown", "# hello".toByteArray()))
        val err = runCatching {
            DocumentTextExtractor.extractFromBytes("photo.jpg", "image/jpeg", pngHeader)
        }.exceptionOrNull()
        assertEquals(IllegalArgumentException::class.java, err?.javaClass)
    }

    @Test
    fun `download manager state pending count sums active and queue`() {
        val empty = DownloadManagerState()
        assertEquals(0, empty.pendingCount)
        val activeOnly = DownloadManagerState(active = ActiveDownloadState("a", "A", "a.gguf", 10L, 100L))
        assertEquals(1, activeOnly.pendingCount)
        val queued = activeOnly.copy(queue = listOf(QueuedDownloadInfo("b", "B"), QueuedDownloadInfo("c", "C")))
        assertEquals(3, queued.pendingCount)
        assertTrue(queued.isPendingOrActive("b"))
        assertFalse(queued.isPendingOrActive("z"))
    }

    @Test
    fun `scanResumablePartFiles finds nested non-empty part files within depth limit`() {
        val root = Files.createTempDirectory("bako-part-scan").toFile()
        try {
            val nested = File(root, "hub/model-a").apply { mkdirs() }
            val goodPart = File(nested, "weights.gguf.part").apply { writeBytes(ByteArray(128)) }
            val emptyPart = File(nested, "empty.gguf.part").apply { writeBytes(ByteArray(0)) }
            val regular = File(nested, "complete.gguf").apply { writeBytes(ByteArray(64)) }
            val deep = File(root, "a/b/c/d/e").apply { mkdirs() }
            File(deep, "too-deep.gguf.part").apply { writeBytes(ByteArray(64)) }

            val found = scanResumablePartFiles(listOf(root), maxDepth = 4)
            assertEquals(1, found.size)
            assertEquals(goodPart.name, found[0].name)
            assertEquals(128L, found[0].bytes)
            assertFalse(found.any { it.name == emptyPart.name || it.name == regular.name || it.name == "too-deep.gguf.part" })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `isSafeDeletablePartFile enforces root containment and part extension`() {
        val root = Files.createTempDirectory("bako-part-safe").toFile()
        val outside = Files.createTempDirectory("bako-part-outside").toFile()
        try {
            val insidePart = File(root, "model/file.gguf.part").apply { parentFile?.mkdirs(); writeBytes(ByteArray(16)) }
            val insideNonPart = File(root, "model/file.gguf").apply { writeBytes(ByteArray(16)) }
            val outsidePart = File(outside, "escape.gguf.part").apply { writeBytes(ByteArray(16)) }
            val traversal = File(root, "../${outside.name}/escape.gguf.part")

            assertTrue(isSafeDeletablePartFile(insidePart, listOf(root)))
            assertFalse(isSafeDeletablePartFile(insideNonPart, listOf(root)))
            assertFalse(isSafeDeletablePartFile(outsidePart, listOf(root)))
            assertFalse(isSafeDeletablePartFile(traversal, listOf(root)))
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `isPartFileLockedByActiveDownload protects preparing verifying and staging files`() {
        assertFalse(isPartFileLockedByActiveDownload("/models/a.gguf.part", null))
        assertTrue(isPartFileLockedByActiveDownload("/models/a.gguf.part", ActiveDownloadState("hub:m1", "M1", "准备下载…", 0, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/a.gguf.part", ActiveDownloadState("hub:m1", "M1", "检查本地已有文件…", 0, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/a.gguf.PART", ActiveDownloadState("hub:m1", "M1", "校验 a.gguf", 50, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/a.gguf.part", ActiveDownloadState("hub:m1", "M1", "复用组件 a.gguf", 50, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/hub/.m1.downloading/other.bin.part", ActiveDownloadState("hub:m1", "M1", "weights.gguf", 50, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/lfm3_audio.downloading/LFM3.gguf.part", ActiveDownloadState("builtin:lfm3_audio", "LFM3", "weights.gguf", 50, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/sensevoice_asr.downloading/sv.gguf.part", ActiveDownloadState("builtin:sensevoice_asr", "SV", "weights.gguf", 50, 100)))
        assertTrue(isPartFileLockedByActiveDownload("/models/wan22_turbo.downloading/wan.gguf.part", ActiveDownloadState("builtin-video:wan22", "Wan", "weights.gguf", 50, 100)))
        assertFalse(isPartFileLockedByActiveDownload("/models/other.gguf.part", ActiveDownloadState("hub:m1", "M1", "weights.gguf", 50, 100)))
    }
}
