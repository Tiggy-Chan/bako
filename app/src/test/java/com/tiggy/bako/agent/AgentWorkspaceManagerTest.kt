package com.tiggy.bako.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

class AgentWorkspaceManagerTest {

    private fun newTempWorkspace(prefix: String = "bako-ws-test"): File =
        Files.createTempDirectory(prefix).toFile()

    @Test
    fun sanitizeProjectNameRejectsTraversalAndIllegalChars() {
        assertEquals("demo-app_1.0", WorkspaceFileOps.sanitizeProjectName("demo-app_1.0"))
        listOf("", ".", "..", "../escape", "a/b", "a\\b", "-bad", "has space").forEach { bad ->
            try {
                WorkspaceFileOps.sanitizeProjectName(bad)
                fail("Expected IllegalArgumentException for '$bad'")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun pathTraversalAbsolutePathsAndSymlinkEscapesAreBlocked() {
        val root = newTempWorkspace()
        val outside = newTempWorkspace("bako-outside")
        try {
            val secret = File(outside, "secret.txt").apply { writeText("TOP_SECRET") }
            val link = File(root, "escape_link")
            Files.createSymbolicLink(link.toPath(), outside.toPath())

            listOf(
                "../outside.txt",
                "sub/../../outside.txt",
                "/etc/passwd",
                "\\Windows\\System32",
                "C:/secret.txt",
                "escape_link/secret.txt"
            ).forEach { bad ->
                try {
                    WorkspaceFileOps.resolveSafe(root, bad, allowRoot = false)
                    fail("Expected SecurityException for '$bad'")
                } catch (_: SecurityException) {
                    // expected
                }
            }
            assertEquals("TOP_SECRET", secret.readText())
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun crudLineSliceExactEditGrepAndDiffWorkEndToEnd() {
        val root = newTempWorkspace()
        try {
            val writeRes = WorkspaceFileOps.writeFile(
                root,
                "web/index.html",
                "<!doctype html>\n<html>\n<body>\n<h1>Hello Bako</h1>\n<p>Line 5</p>\n</body>\n</html>\n"
            )
            assertFalse(writeRes.isError)
            assertNotNull(writeRes.artifact)
            assertEquals("text/html", writeRes.artifact?.mimeType)
            assertTrue(WorkspaceFileOps.isPreviewableWebArtifact(writeRes.artifact!!.mimeType, writeRes.artifact!!.filePath))
            assertTrue(writeRes.diff.contains("+++ web/index.html"))

            val listRes = WorkspaceFileOps.listFiles(root, recursive = true)
            assertFalse(listRes.isError)
            assertTrue(listRes.text.contains("web/"))
            assertTrue(listRes.text.contains("web/index.html"))

            val readRes = WorkspaceFileOps.readFile(root, "web/index.html", startLine = 3, endLine = 5)
            assertFalse(readRes.isError)
            assertTrue(readRes.text.contains("3: <body>"))
            assertTrue(readRes.text.contains("4: <h1>Hello Bako</h1>"))
            assertFalse(readRes.text.contains("1: <!doctype html>"))

            val editRes = WorkspaceFileOps.editFile(
                root,
                "web/index.html",
                target = "<h1>Hello Bako</h1>",
                replacement = "<h1>Hello Offline Studio</h1>"
            )
            assertFalse(editRes.isError)
            assertTrue(editRes.diff.contains("-<h1>Hello Bako</h1>"))
            assertTrue(editRes.diff.contains("+<h1>Hello Offline Studio</h1>"))

            val grepRes = WorkspaceFileOps.grepSearch(root, "Offline Studio")
            assertFalse(grepRes.isError)
            assertTrue(grepRes.text.contains("web/index.html:4:"))

            // Duplicate target without replaceAll must fail cleanly
            WorkspaceFileOps.writeFile(root, "dup.txt", "foo\nbar\nfoo\n")
            val dupErr = WorkspaceFileOps.editFile(root, "dup.txt", "foo", "baz", replaceAll = false)
            assertTrue(dupErr.isError)
            val dupOk = WorkspaceFileOps.editFile(root, "dup.txt", "foo", "baz", replaceAll = true)
            assertFalse(dupOk.isError)
            assertEquals("baz\nbar\nbaz\n", File(root, "dup.txt").readText())

            val delRes = WorkspaceFileOps.deleteFile(root, "dup.txt")
            assertFalse(delRes.isError)
            assertFalse(File(root, "dup.txt").exists())
        } finally {
            root.deleteRecursively()
        }
    }
}
