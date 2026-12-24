package com.tiggy.bako.data

import android.app.UiModeManager
import android.content.Context
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persists the app's [ThemeMode] and mirrors it to [UiModeManager.setApplicationNightMode] on
 * Android 12+ so the OS cold-start window matches the app's chosen Light/Dark theme instead of
 * blindly following the device theme.
 */
object AppThemeManager {
    internal const val PREFS_NAME = "qwen-pocket"
    internal const val KEY_THEME_MODE = "themeMode"

    @Volatile private var initialized = false
    @Volatile private var lastSyncedNightMode: Int? = null
    private val _themeMode = MutableStateFlow(ThemeMode.System)
    val themeMode: StateFlow<ThemeMode> = _themeMode.asStateFlow()

    internal fun parseThemeMode(raw: String?): ThemeMode =
        ThemeMode.entries.firstOrNull { it.name == raw } ?: ThemeMode.System

    internal fun systemNightModeFor(mode: ThemeMode): Int = when (mode) {
        ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
        ThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
        ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
    }

    fun current(context: Context): ThemeMode {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    _themeMode.value = parseThemeMode(prefs.getString(KEY_THEME_MODE, null))
                    initialized = true
                }
            }
        }
        return _themeMode.value
    }

    fun setThemeMode(context: Context, mode: ThemeMode) {
        val appContext = context.applicationContext
        synchronized(this) {
            initialized = true
            _themeMode.value = mode
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_THEME_MODE, mode.name)
                .apply()
            syncSystemNightMode(appContext, mode)
        }
    }

    fun syncSystemNightMode(context: Context, mode: ThemeMode = current(context)) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val appContext = context.applicationContext
        val target = systemNightModeFor(mode)
        synchronized(this) {
            if (lastSyncedNightMode == target) return
            runCatching {
                val manager = appContext.getSystemService(UiModeManager::class.java) ?: return
                manager.setApplicationNightMode(target)
                lastSyncedNightMode = target
            }
        }
    }
}
