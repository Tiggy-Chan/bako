package com.tiggy.bako.engine

import android.content.Context
import android.system.Os
import android.util.Log
import java.io.File

/**
 * Configures process-wide writable temporary and cache environment variables (`TMPDIR`, `TMP`,
 * `TEMP`, `TEMPDIR`, `HOME`, `XDG_CACHE_HOME`) for native C++ runtimes.
 *
 * On Android, NDK libc++ `std::filesystem::temp_directory_path()` falls back to `/data/local/tmp`
 * whenever `TMPDIR`/`TMP`/`TEMP`/`TEMPDIR` are unset, causing unrooted apps to crash with
 * `Permission denied ["/data/local/tmp/audiocpp-gguf"]` when `audio.cpp` materializes embedded
 * GGUF sidecars.
 */
object NativeProcessEnv {
    private const val TAG = "NativeProcessEnv"
    private const val TMP_SUBDIR = "native_tmp"
    private const val HOME_SUBDIR = "native_home"
    internal val TEMP_ENV_KEYS = listOf("TMPDIR", "TMP", "TEMP", "TEMPDIR")

    internal fun buildEnvMap(cacheDir: File, preferredTempDir: File? = null): Map<String, String> {
        val tempDir = (preferredTempDir ?: File(cacheDir, TMP_SUBDIR)).apply { mkdirs() }
        val homeDir = File(cacheDir, HOME_SUBDIR).apply { mkdirs() }
        val tempPath = tempDir.absolutePath
        val homePath = homeDir.absolutePath
        return linkedMapOf(
            "TMPDIR" to tempPath,
            "TMP" to tempPath,
            "TEMP" to tempPath,
            "TEMPDIR" to tempPath,
            "HOME" to homePath,
            "XDG_CACHE_HOME" to tempPath
        )
    }

    internal fun isUnwritableAndroidTemp(path: String?): Boolean {
        val trimmed = path?.trim().orEmpty()
        return trimmed.isEmpty() || trimmed == "/data/local/tmp" || trimmed.startsWith("/data/local/tmp/")
    }

    fun ensureWritableTempEnv(context: Context, preferredTempDir: File? = null): File {
        val appCtx = context.applicationContext
        val envMap = buildEnvMap(appCtx.cacheDir, preferredTempDir)
        envMap.forEach { (key, value) ->
            runCatching { Os.setenv(key, value, true) }
                .onFailure { err -> Log.w(TAG, "Failed to set $key=$value: ${err.message}") }
        }
        return File(envMap.getValue("TMPDIR"))
    }
}
