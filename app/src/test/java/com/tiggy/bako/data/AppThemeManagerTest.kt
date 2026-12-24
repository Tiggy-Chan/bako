package com.tiggy.bako.data

import android.app.UiModeManager
import org.junit.Assert.assertEquals
import org.junit.Test

class AppThemeManagerTest {
    @Test fun parsesKnownThemeModesAndDefaultsToSystem() {
        assertEquals(ThemeMode.System, AppThemeManager.parseThemeMode(null))
        assertEquals(ThemeMode.System, AppThemeManager.parseThemeMode(""))
        assertEquals(ThemeMode.System, AppThemeManager.parseThemeMode("unknown"))
        assertEquals(ThemeMode.Light, AppThemeManager.parseThemeMode("Light"))
        assertEquals(ThemeMode.Dark, AppThemeManager.parseThemeMode("Dark"))
        assertEquals(ThemeMode.System, AppThemeManager.parseThemeMode("System"))
    }

    @Test fun mapsThemeModeToUiModeManagerConstants() {
        assertEquals(UiModeManager.MODE_NIGHT_AUTO, AppThemeManager.systemNightModeFor(ThemeMode.System))
        assertEquals(UiModeManager.MODE_NIGHT_NO, AppThemeManager.systemNightModeFor(ThemeMode.Light))
        assertEquals(UiModeManager.MODE_NIGHT_YES, AppThemeManager.systemNightModeFor(ThemeMode.Dark))
    }
}
