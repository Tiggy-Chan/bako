package com.tiggy.bako.diagnostics

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class DiagnosticsConsentState(
    val hasPrompted: Boolean = false,
    val autoUploadEnabled: Boolean = false,
    val endpointUrl: String = DiagnosticsConsentStore.DEFAULT_ENDPOINT_URL,
    val lastReportedExitTimestampMs: Long = 0L
)

/**
 * Persists the user's one-time diagnostics upload consent and deduplication cursor.
 * Defaults strictly to opt-out (`autoUploadEnabled = false`) until the user explicitly agrees.
 */
object DiagnosticsConsentStore {
    const val DEFAULT_ENDPOINT_URL = "https://logs.bako.run/v1/diagnostics"
    private const val PREFS_NAME = "omni_diagnostics_consent"
    private const val KEY_HAS_PROMPTED = "has_prompted"
    private const val KEY_AUTO_UPLOAD = "auto_upload_enabled"
    private const val KEY_ENDPOINT_URL = "endpoint_url"
    private const val KEY_LAST_EXIT_TS = "last_reported_exit_ts"

    private val _state = MutableStateFlow(DiagnosticsConsentState())
    val state: StateFlow<DiagnosticsConsentState> = _state.asStateFlow()
    @Volatile private var initialized = false

    fun ensureLoaded(context: Context): DiagnosticsConsentState {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val loaded = DiagnosticsConsentState(
            hasPrompted = prefs.getBoolean(KEY_HAS_PROMPTED, false),
            autoUploadEnabled = prefs.getBoolean(KEY_AUTO_UPLOAD, false),
            endpointUrl = sanitizeEndpoint(prefs.getString(KEY_ENDPOINT_URL, DEFAULT_ENDPOINT_URL)),
            lastReportedExitTimestampMs = prefs.getLong(KEY_LAST_EXIT_TS, 0L)
        )
        _state.value = loaded
        initialized = true
        return loaded
    }

    fun current(context: Context): DiagnosticsConsentState = if (initialized) _state.value else ensureLoaded(context)

    fun hasPrompted(context: Context): Boolean = current(context).hasPrompted

    fun isAutoUploadEnabled(context: Context): Boolean = current(context).autoUploadEnabled

    fun endpointUrl(context: Context): String = current(context).endpointUrl

    /** Records the user's one-time first-launch decision so the prompt never reappears. */
    fun recordInitialDecision(context: Context, allowAutoUpload: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_HAS_PROMPTED, true)
            .putBoolean(KEY_AUTO_UPLOAD, allowAutoUpload)
            .apply()
        _state.value = current(context).copy(hasPrompted = true, autoUploadEnabled = allowAutoUpload)
    }

    fun setAutoUploadEnabled(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(KEY_HAS_PROMPTED, true)
            .putBoolean(KEY_AUTO_UPLOAD, enabled)
            .apply()
        _state.value = current(context).copy(hasPrompted = true, autoUploadEnabled = enabled)
    }

    fun markExitReported(context: Context, timestampMs: Long) {
        if (timestampMs <= 0L) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val next = maxOf(current(context).lastReportedExitTimestampMs, timestampMs)
        prefs.edit().putLong(KEY_LAST_EXIT_TS, next).apply()
        _state.value = current(context).copy(lastReportedExitTimestampMs = next)
    }

    internal fun sanitizeEndpoint(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        return if (trimmed.startsWith("https://", ignoreCase = true) && trimmed.length <= 256) trimmed else DEFAULT_ENDPOINT_URL
    }
}
