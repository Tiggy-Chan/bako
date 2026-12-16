package com.tiggy.bako.diagnostics

import android.content.Context
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Lightweight, privacy-safe ring buffer of runtime events ("breadcrumbs") and uncaught Java crash
 * stack traces persisted to `<filesDir>/diagnostics_meta/`.
 *
 * Strictly records only technical metadata (module, stage, model ID, backend, context tokens,
 * error class) — never prompts, chat transcripts, or secrets. Survives native crashes (`SIGSEGV`/
 * `SIGABRT`/`SIGILL`) so the next cold-start report knows exactly what was running right before death.
 */
object DiagnosticsBreadcrumbs {
    private const val TAG = "BakoDiag"
    private const val META_DIR = "diagnostics_meta"
    private const val BREADCRUMBS_FILE = "breadcrumbs.log"
    private const val LAST_JAVA_CRASH_FILE = "last_java_crash.txt"
    private const val MAX_LINES = 36
    private const val MAX_LINE_CHARS = 220
    private const val MAX_CRASH_TRACE_CHARS = 4096

    @Volatile private var crashHandlerInstalled = false
    private val fileLock = Any()

    /** Records a single redacted technical breadcrumb and echoes it to logcat under `BakoDiag`. */
    fun record(context: Context, module: String, event: String) {
        val cleanMod = module.trim().replace(Regex("[^a-zA-Z0-9_-]"), "").take(20).ifBlank { "app" }
        val cleanEvt = DiagnosticsRedactor.redact(event.trim().replace('\n', ' ').replace('\r', ' ')).take(MAX_LINE_CHARS)
        if (cleanEvt.isBlank()) return
        val line = "${utcTimestamp()} [$cleanMod] $cleanEvt"
        runCatching { Log.i(TAG, "[$cleanMod] $cleanEvt") }
        runCatching {
            val file = File(metaDir(context), BREADCRUMBS_FILE)
            synchronized(fileLock) {
                val existing = if (file.isFile) {
                    file.readLines(StandardCharsets.UTF_8).takeLast(MAX_LINES - 1)
                } else {
                    emptyList()
                }
                val updated = (existing + line).joinToString("\n") + "\n"
                val tmp = File(file.parentFile, "$BREADCRUMBS_FILE.tmp")
                tmp.writeText(updated, StandardCharsets.UTF_8)
                if (!tmp.renameTo(file)) {
                    file.writeText(updated, StandardCharsets.UTF_8)
                    tmp.delete()
                }
            }
        }
    }

    /** Returns up to the most recent [MAX_LINES] redacted breadcrumbs. */
    fun readRecent(context: Context): String = runCatching {
        val file = File(metaDir(context), BREADCRUMBS_FILE)
        synchronized(fileLock) {
            if (!file.isFile) return@runCatching ""
            DiagnosticsRedactor.redact(file.readText(StandardCharsets.UTF_8)).trim()
        }
    }.getOrDefault("")

    /**
     * Installs a chaining `Thread.UncaughtExceptionHandler` that persists a redacted Java stack
     * trace before delegating to the system default handler. Safe to call repeatedly.
     */
    fun installCrashHandler(context: Context) {
        if (crashHandlerInstalled) return
        val appCtx = context.applicationContext
        synchronized(fileLock) {
            if (crashHandlerInstalled) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                runCatching {
                    val sw = StringWriter()
                    PrintWriter(sw).use { pw ->
                        pw.println("Time: ${utcTimestamp()}")
                        pw.println("Thread: ${thread.name}")
                        throwable.printStackTrace(pw)
                    }
                    val redacted = DiagnosticsRedactor.redact(sw.toString()).take(MAX_CRASH_TRACE_CHARS)
                    File(metaDir(appCtx), LAST_JAVA_CRASH_FILE).writeText(redacted, StandardCharsets.UTF_8)
                }
                previous?.uncaughtException(thread, throwable)
            }
            crashHandlerInstalled = true
        }
    }

    /** Reads the persisted Java crash trace if present without deleting it. */
    fun peekLastJavaCrash(context: Context): String = runCatching {
        val file = File(metaDir(context), LAST_JAVA_CRASH_FILE)
        synchronized(fileLock) {
            if (!file.isFile) return@runCatching ""
            DiagnosticsRedactor.redact(file.readText(StandardCharsets.UTF_8)).trim()
        }
    }.getOrDefault("")

    /** Clears the persisted Java crash trace after it has been successfully reported. */
    fun clearLastJavaCrash(context: Context) {
        runCatching {
            val file = File(metaDir(context), LAST_JAVA_CRASH_FILE)
            synchronized(fileLock) { if (file.exists()) file.delete() }
        }
    }

    private fun metaDir(context: Context): File = File(context.applicationContext.filesDir, META_DIR).apply { mkdirs() }

    private fun utcTimestamp(): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date())
    }
}
