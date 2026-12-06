package com.tiggy.bako

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LicenseAssetsSyncTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(dir, "LICENSE").isFile && File(dir, "THIRD_PARTY_NOTICES.md").isFile) {
                return dir
            }
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    @Test
    fun bundledAppLicenseAssetsMatchRootFilesAndIncludeAllUpstreamTexts() {
        val root = repoRoot()
        val assetsRoot = File(root, "app/src/main/assets")

        val rootLicense = File(root, "LICENSE").readText()
        val bundledLicense = File(assetsRoot, "licenses/bako.txt").readText()
        assertEquals(rootLicense, bundledLicense)
        assertTrue(bundledLicense.contains("PolyForm Noncommercial License 1.0.0"))
        assertTrue(bundledLicense.contains("https://polyformproject.org/licenses/noncommercial/1.0.0"))

        val rootNotices = File(root, "THIRD_PARTY_NOTICES.md").readText()
        val bundledNotices = File(assetsRoot, "licenses/third-party-notices.txt").readText()
        assertEquals(rootNotices, bundledNotices)
        for (expected in listOf(
            "Required Notice: Copyright 2026 Tiggy-Chan (https://github.com/Tiggy-Chan/bako)",
            "scsonic/libQwenImage21",
            "Alibaba MNN",
            "llama.cpp",
            "stable-diffusion.cpp",
            "audio.cpp",
            "KleidiAI",
            "ONNX Runtime",
            "Silero VAD v6.2",
            "Smart-Turn v3.2",
            "Haze",
            "ZipZipPipe",
            "上善无形",
            "CC BY-NC-SA 4.0",
            "shuaizenge/ai-girls"
        )) {
            assertTrue("Missing upstream notice: $expected", bundledNotices.contains(expected))
        }

        for (rel in listOf(
            "licenses/bako.txt",
            "licenses/third-party-notices.txt",
            "llm_runtime_license.txt",
            "llama_runtime_license.txt",
            "licenses/stable-diffusion.cpp.txt",
            "licenses/audio.cpp.txt",
            "licenses/oniguruma.txt",
            "licenses/utf8proc.txt"
        )) {
            val f = File(assetsRoot, rel)
            assertTrue("Missing bundled license asset: $rel", f.isFile && f.length() > 200)
        }
    }
}
