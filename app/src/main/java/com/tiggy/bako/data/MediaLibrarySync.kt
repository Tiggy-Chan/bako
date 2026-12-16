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
    const val MAX_JOBS = 100
    private val prefsLock = Any()
    private val _events = MutableSharedFlow<Long>(extraBufferCapacity = 16)
    val events: SharedFlow<Long> = _events.asSharedFlow()

    fun readJobs(context: Context): List<GenerationJob> = synchronized(prefsLock) {
        val prefs = context.applicationContext.getSharedPreferences("qwen-pocket", Context.MODE_PRIVATE)
        runCatching {
            val arr = JSONArray(prefs.getString("jobs", "[]"))
            (0 until arr.length()).mapNotNull { i -> runCatching { GenerationJob.fromJson(arr.getJSONObject(i)) }.getOrNull() }
        }.getOrDefault(emptyList())
    }

    fun writeJobs(context: Context, jobs: List<GenerationJob>, commit: Boolean = false) = synchronized(prefsLock) {
        val prefs = context.applicationContext.getSharedPreferences("qwen-pocket", Context.MODE_PRIVATE)
        val outArr = JSONArray().apply { jobs.takeLast(MAX_JOBS).forEach { put(it.toJson()) } }
        val ed = prefs.edit().putString("jobs", outArr.toString())
        if (commit) ed.commit() else ed.apply()
    }

    fun deleteJob(context: Context, jobId: String) = synchronized(prefsLock) {
        val updated = readJobs(context).filterNot { it.id == jobId }
        writeJobs(context, updated, commit = false)
    }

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
            val existing = readJobs(appCtx)
            if (existing.any { it.outputPath == absPath }) {
                notifyChanged()
                return
            }
            val updated = (existing + job).takeLast(MAX_JOBS)
            writeJobs(appCtx, updated, commit = false)
        }
        notifyChanged()
    }

    /** Notifies `QwenViewModel` and `SpeechViewModel` to refresh library lists from disk. */
    fun notifyChanged() {
        _events.tryEmit(System.nanoTime())
    }
}
