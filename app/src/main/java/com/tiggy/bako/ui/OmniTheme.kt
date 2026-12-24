package com.tiggy.bako.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import com.tiggy.bako.data.ThemeMode

@Immutable
data class OmniPalette(val dark: Boolean, val background: Color, val surface: Color, val raised: Color, val sidebar: Color, val field: Color, val selected: Color, val ink: Color,
    val muted: Color, val dim: Color, val line: Color, val accent: Color, val accentSoft: Color, val onAccent: Color, val danger: Color, val warning: Color, val success: Color,
    val glass: Color, val glassFallback: Color, val glassEdge: Color, val scrim: Color)

val LightPalette = OmniPalette(dark = false, background = Color(0xFFECEEF3), surface = Color(0xFFFFFFFF), raised = Color(0xFFFFFFFF), sidebar = Color(0xFFE4E7EE),
    field = Color(0xFFE0E9F6), selected = Color(0xFFCDDEF6), ink = Color(0xFF15233A), muted = Color(0xFF44546C), dim = Color(0xFF54657C), line = Color(0xFFCBD6E7),
    accent = Color(0xFF3A6FE0), accentSoft = Color(0xFFDCEBFF), onAccent = Color(0xFFFFFFFF), danger = Color(0xFFC4384C), warning = Color(0xFFA86A12), success = Color(0xFF2F7D55),
    glass = Color(0xDCFFFFFF), glassFallback = Color(0xFFF8FBFF), glassEdge = Color(0x38243E6E), scrim = Color(0x33202630))

val DarkPalette = OmniPalette(dark = true, background = Color(0xFF0F1115), surface = Color(0xFF182233), raised = Color(0xFF1C293D), sidebar = Color(0xFF121C2B),
    field = Color(0xFF1E2B3D), selected = Color(0xFF263B56), ink = Color(0xFFF0F5FE), muted = Color(0xFFB4C2D6), dim = Color(0xFF95A6C0), line = Color(0xFF304056),
    accent = Color(0xFF7AA2FF), accentSoft = Color(0xFF1A3154), onAccent = Color(0xFF0A1020), danger = Color(0xFFF07A8A), warning = Color(0xFFE2B45A), success = Color(0xFF6CCB97),
    glass = Color(0x9E1C2026), glassFallback = Color(0xFF1C293D), glassEdge = Color(0x30CFDEFF), scrim = Color(0x66000000))

val LocalOmniPalette = staticCompositionLocalOf { DarkPalette }

/**
 * Semantic colors for the current light/dark palette. The older names (Violet, Mint, Amber, Rose)
 * map onto the single accent and the status colors so every screen shares one restrained scheme.
 */
object OmniColors {
    val Background: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.background; val Surface: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.surface
    val Raised: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.raised
    val Sidebar: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.sidebar; val Field: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.field
    val Selected: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.selected; val Ink: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.ink
    val Muted: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.muted; val Dim: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.dim
    val Line: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.line; val Accent: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.accent
    val AccentSoft: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.accentSoft; val OnAccent: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.onAccent
    val Danger: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.danger; val Warning: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.warning
    val Success: Color @Composable @ReadOnlyComposable get() = LocalOmniPalette.current.success; val Content: Color @Composable @ReadOnlyComposable get() = Surface
    val ContentStrong: Color @Composable @ReadOnlyComposable get() = Raised; val Border: Color @Composable @ReadOnlyComposable get() = Line
    val Violet: Color @Composable @ReadOnlyComposable get() = Accent; val VioletDeep: Color @Composable @ReadOnlyComposable get() = Accent
    val Mint: Color @Composable @ReadOnlyComposable get() = Accent; val Amber: Color @Composable @ReadOnlyComposable get() = Warning; val Rose: Color @Composable @ReadOnlyComposable get() = Danger
}

@Composable fun ThemeMode.isDark(): Boolean = when (this) { ThemeMode.System -> isSystemInDarkTheme(); ThemeMode.Light -> false; ThemeMode.Dark -> true }

@Composable fun OmniTheme(mode: ThemeMode = ThemeMode.System, content: @Composable () -> Unit) {
    val palette = if (mode.isDark()) DarkPalette else LightPalette; val base = if (palette.dark) darkColorScheme() else lightColorScheme()
    val scheme = base.copy(primary = palette.accent, onPrimary = palette.onAccent, primaryContainer = palette.accentSoft, onPrimaryContainer = palette.ink, secondary = palette.accent,
        onSecondary = palette.onAccent, secondaryContainer = palette.selected, onSecondaryContainer = palette.ink, background = palette.background, onBackground = palette.ink,
        surface = palette.surface, onSurface = palette.ink, surfaceVariant = palette.field, onSurfaceVariant = palette.muted, surfaceContainerLowest = palette.background,
        surfaceContainerLow = palette.surface, surfaceContainer = palette.surface, surfaceContainerHigh = palette.raised, surfaceContainerHighest = palette.raised,
        outline = palette.line, outlineVariant = palette.line, error = palette.danger, scrim = palette.scrim)
    val baseDensity = LocalDensity.current
    val clampedDensity = remember(baseDensity) { Density(density = baseDensity.density, fontScale = baseDensity.fontScale.coerceIn(0.85f, 1.35f)) }
    CompositionLocalProvider(LocalOmniPalette provides palette, LocalDensity provides clampedDensity) { MaterialTheme(colorScheme = scheme, content = content) }
}
