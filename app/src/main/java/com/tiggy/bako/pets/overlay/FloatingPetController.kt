package com.tiggy.bako.pets.overlay

import android.content.Context
import android.content.Intent
import com.tiggy.bako.oem.OemBackgroundGuide
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Application-wide coordinator for the opt-in Android system overlay floating companion pet.
 * Tracks Bako foreground/background visibility so the floating pet automatically steps aside
 * while Bako is open in the foreground.
 */
object FloatingPetController {
    private const val PREFS_NAME = "bako_floating_pet_prefs"
    private const val KEY_CONFIG = "floating_pet_config_json"

    private val _config = MutableStateFlow(FloatingPetConfig())
    val config: StateFlow<FloatingPetConfig> = _config.asStateFlow()

    private val _appInForeground = MutableStateFlow(true)
    val appInForeground: StateFlow<Boolean> = _appInForeground.asStateFlow()

    @Volatile private var initialized = false

    fun ensureInitialized(context: Context) {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    _config.value = FloatingPetConfig.fromJson(prefs.getString(KEY_CONFIG, null))
                    initialized = true
                }
            }
        }
    }

    fun setAppInForeground(context: Context, inForeground: Boolean) {
        ensureInitialized(context)
        _appInForeground.value = inForeground
        if (!inForeground) {
            syncServiceState(context)
        }
    }

    fun updateConfig(context: Context, transform: (FloatingPetConfig) -> FloatingPetConfig) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val next = transform(_config.value)
        _config.value = next
        ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_CONFIG, next.toJson().toString()).apply()
        syncServiceState(ctx)
    }

    fun setEnabled(context: Context, enabled: Boolean): Boolean {
        ensureInitialized(context)
        if (enabled && !OemBackgroundGuide.canDrawOverlays(context)) {
            return false
        }
        updateConfig(context) { it.copy(enabled = enabled, hiddenUntilMidnightMs = if (enabled) 0L else it.hiddenUntilMidnightMs) }
        return true
    }

    fun setVisibilityMode(context: Context, mode: FloatingVisibilityMode) {
        updateConfig(context) { it.copy(visibilityMode = mode) }
    }

    fun saveAnchor(context: Context, side: FloatingEdgeSide, yFraction: Float) {
        updateConfig(context) { it.copy(edgeSide = side, yFraction = yFraction.coerceIn(0.08f, 0.88f)) }
    }

    fun hideForToday(context: Context) {
        updateConfig(context) { it.copy(hiddenUntilMidnightMs = FloatingPetGeometry.nextLocalMidnightMs()) }
    }

    fun clearHideToday(context: Context) {
        updateConfig(context) { it.copy(hiddenUntilMidnightMs = 0L) }
    }

    fun syncServiceState(context: Context) {
        ensureInitialized(context)
        val ctx = context.applicationContext
        val cfg = _config.value
        val canDraw = OemBackgroundGuide.canDrawOverlays(ctx)
        val intent = Intent(ctx, FloatingPetService::class.java)
        if (cfg.enabled && canDraw && !cfg.isHiddenToday()) {
            runCatching { ctx.startService(intent) }
        } else {
            runCatching { ctx.stopService(intent) }
        }
    }
}
