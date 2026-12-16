package com.tiggy.bako.data

import android.content.Context
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import java.io.File
import java.util.UUID

/**
 * Cross-module synchronization bus ensuring multimodal artifacts produced inside Chat / Agent /
 * Local API (images, 4x upscales, transparent cutouts, music, videos, TTS speech) immediately
 * persist and surface inside the Work Directory (`LibraryScreen`).
 */
object MediaLibrarySync {
    private val prefsLock = Any()
    private val _events = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    val events: SharedFlow<Long> = _events.asSharedFlow()

    /** Registers a completed image/upscale/cutout file into the shared `qwen-pocket` image job history. */
    fun registerImageArtifact(
        context: Context,
        file: File,
        prompt: String,
        width: Int = 0,
        height: Int = 0,
        modelName: String = ""
    ) {
        if (!file.isFile) return
        val appCtx = context.applicationContext
        val absPath = file.absolutePath
        val cleanPrompt = prompt.trim().ifBlank { file.nameWithoutExtension }.take(400)
        val job = GenerationJob(
            id = "chat_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}",
            settings = GenerationSettings(
                prompt = cleanPrompt,
                width = width.coerceAtLeast(256),
                height = height.coerceAtLeast(256)
            ),
            state = "done",
            progress = 100,
            outputPath = absPath,
            createdAt = file.lastModified().takeIf { it > 0L } ?: System.currentTimeMillis(),
            outputWidth = width,
            outputHeight = height,
            customModelName = modelName.takeIf { it.isNotBlank() }
        )
        synchronized(prefsLock) {
            val prefs = appCtx.getSharedPreferences("qwen-pocket", Context.MODE_PRIVATE)
            val existing = runCatching {
                val arr = JSONArray(prefs.getString("jobs", "[]"))
                (0 until arr.length()).mapNotNull { i -> runCatching { GenerationJob.fromJson(arr.getJSONObject(i)) }.getOrNull() }
            }.getOrDefault(emptyList())
            if (existing.any { it.outputPath == absPath }) {
                notifyChanged()
                return
            }
            val updated = (existing + job).takeLast(60)
            val outArr = JSONArray().apply { updated.forEach { put(it.toJson()) } }
            prefs.edit().putString("jobs", outArr.toString()).apply()
        }
        notifyChanged()
    }

    /** Notifies `QwenViewModel` and `SpeechViewModel` to refresh library lists from disk. */
    fun notifyChanged() {
        _events.tryEmit(System.nanoTime())
    }
}
