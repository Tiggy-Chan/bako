package com.tiggy.bako.engine

import android.content.Context
import android.os.Process
import com.tiggy.bako.BuildConfig
import java.io.File
import java.io.RandomAccessFile

/**
 * Installs bundled Qualcomm Hexagon DSP skels (`assets/hexagon/libggml-htp-*.so`) without
 * loading any native JNI libraries, avoiding main-thread heap spikes and cross-process temp races.
 */
object HexagonSkelInstaller {
    fun ensureInstalled(context: Context): File? {
        if (!BuildConfig.ENABLE_HEXAGON_NPU) return null
        return runCatching {
            val assetManager = context.assets
            val skelFiles = assetManager.list("hexagon").orEmpty()
                .filter { it.startsWith("libggml-htp-") && it.endsWith(".so") }
            if (skelFiles.isEmpty()) return null
            val outDir = File(context.filesDir, "hexagon-skels").apply { mkdirs() }
            val lockFile = File(outDir, ".install.lock")
            RandomAccessFile(lockFile, "rw").use { raf ->
                raf.channel.lock().use {
                    val myPid = Process.myPid()
                    for (name in skelFiles) {
                        val dest = File(outDir, name)
                        val metaFile = File(outDir, "$name.meta")
                        val assetSize = runCatching {
                            assetManager.openFd("hexagon/$name").use { it.length }
                        }.getOrDefault(-1L)
                        val expectedMeta = if (assetSize >= 0L) "${BuildConfig.VERSION_CODE}:$assetSize" else null
                        if (expectedMeta != null && dest.isFile && dest.length() == assetSize &&
                            metaFile.isFile && runCatching { metaFile.readText().trim() }.getOrNull() == expectedMeta
                        ) {
                            continue
                        }
                        val tmp = File(outDir, "$name.$myPid.tmp")
                        assetManager.open("hexagon/$name").use { input ->
                            tmp.outputStream().use { output -> input.copyTo(output, bufferSize = 64 * 1024) }
                        }
                        val copiedLen = tmp.length()
                        if (dest.isFile && dest.length() == copiedLen && expectedMeta != null) {
                            tmp.delete()
                            runCatching { metaFile.writeText(expectedMeta) }
                            continue
                        }
                        // Atomic POSIX rename replaces dest in place without deleting first.
                        if (!tmp.renameTo(dest)) {
                            tmp.delete()
                            throw IllegalStateException("Failed to install Hexagon skel $name")
                        }
                        val finalMeta = "${BuildConfig.VERSION_CODE}:$copiedLen"
                        runCatching { metaFile.writeText(finalMeta) }
                    }
                }
            }
            outDir
        }.getOrNull()
    }
}
