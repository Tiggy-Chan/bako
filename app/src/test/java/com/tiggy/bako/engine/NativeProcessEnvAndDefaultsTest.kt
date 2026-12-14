package com.tiggy.bako.engine

import com.tiggy.bako.data.GgufHeaderParser
import com.tiggy.bako.data.ModelRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class NativeProcessEnvAndDefaultsTest {
    @Test
    fun buildEnvMap_setsAllTempAndHomeKeysInsideWritableCacheDir() {
        val cacheDir = Files.createTempDirectory("bako-native-env-test").toFile()
        try {
            val env = NativeProcessEnv.buildEnvMap(cacheDir)
            val expectedTmp = File(cacheDir, "native_tmp").absolutePath
            val expectedHome = File(cacheDir, "native_home").absolutePath
            for (k in NativeProcessEnv.TEMP_ENV_KEYS) {
                assertEquals(expectedTmp, env[k])
                assertFalse(NativeProcessEnv.isUnwritableAndroidTemp(env[k]))
            }
            assertEquals(expectedHome, env["HOME"])
            assertEquals(expectedTmp, env["XDG_CACHE_HOME"])
            assertTrue(File(expectedTmp).isDirectory)
            assertTrue(File(expectedHome).isDirectory)
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun isUnwritableAndroidTemp_flagsEmptyAndDataLocalTmp() {
        assertTrue(NativeProcessEnv.isUnwritableAndroidTemp(null))
        assertTrue(NativeProcessEnv.isUnwritableAndroidTemp(""))
        assertTrue(NativeProcessEnv.isUnwritableAndroidTemp("/data/local/tmp"))
        assertTrue(NativeProcessEnv.isUnwritableAndroidTemp("/data/local/tmp/audiocpp-gguf"))
        assertFalse(NativeProcessEnv.isUnwritableAndroidTemp("/data/user/0/com.tiggy.bako/cache/native_tmp"))
    }

    @Test
    fun modelRepository_defaultsToQwenImage21RepoAndSupportsSubpaths() {
        assertEquals("tiggychan/Qwen-Image-2.1-MNN-Q4_K_M" to "", ModelRepository.parseRepoAndSubpath(""))
        assertEquals("tiggychan/Qwen-Image-2.1-MNN-Q4_K_M" to "", ModelRepository.parseRepoAndSubpath("tiggychan/Qwen-Image-2.1-MNN-Q4_K_M"))
        assertEquals("tiggychan/bako-models" to "qwen-image-2.1-mnn-q4km", ModelRepository.parseRepoAndSubpath("tiggychan/bako-models/qwen-image-2.1-mnn-q4km"))
        assertThrows(IllegalArgumentException::class.java) { ModelRepository.parseRepoAndSubpath("owner/../evil") }
        assertThrows(IllegalArgumentException::class.java) { ModelRepository.parseRepoAndSubpath("invalid_no_slash") }
    }

    @Test
    fun ggufHeaderParser_recognizesNanbeigeArchitectureAnd512kContext() {
        val caps = GgufHeaderParser.inferModelCapabilities(
            architecture = "nanbeige",
            contextLength = null,
            chatTemplate = null,
            modelNameHint = "Nanbeige4.3-3B-Q4_K_M"
        )
        assertEquals(524_288, caps.nativeContextLength)
        assertTrue(caps.effortOptions.size >= 2)
    }
}
