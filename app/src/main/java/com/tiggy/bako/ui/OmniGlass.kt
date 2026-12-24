package com.tiggy.bako.ui

import android.os.Build
import android.view.WindowManager
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild

/** Accessible accent foreground ink for soft tinted pills (>= 4.5:1 in both Light and Dark). */
internal fun liquidGlassAccentInk(palette: OmniPalette): Color =
    if (palette.dark) palette.accent else Color(0xFF1F4EB8)

/** Accessible danger foreground ink for soft destructive pills (>= 4.5:1 in both Light and Dark). */
internal fun liquidGlassDangerInk(palette: OmniPalette): Color =
    if (palette.dark) Color(0xFFFF9AA8) else Color(0xFF9E1F34)

/** Consistent Switch colors with pure-white checked thumb and >= 3:1 track contrast in Light & Dark. */
@Composable
fun omniSwitchColors(): androidx.compose.material3.SwitchColors {
    val palette = LocalOmniPalette.current
    return androidx.compose.material3.SwitchDefaults.colors(
        checkedThumbColor = Color.White,
        checkedTrackColor = if (palette.dark) Color(0xFF3A6FE0) else palette.accent,
        checkedBorderColor = Color.Transparent,
        uncheckedThumbColor = if (palette.dark) Color(0xFFD5DAE2) else Color.White,
        uncheckedTrackColor = if (palette.dark) Color(0xFF2B303A) else Color(0xFFBFC7D6),
        uncheckedBorderColor = if (palette.dark) Color.White.copy(alpha = 0.16f) else Color(0x50234272)
    )
}

/**
 * Floating Apple Liquid Glass surface for overlays (composer, top bar, performance dock).
 * On Android 13+ (API 33+) combines Haze live backdrop blur with an immutable per-state AGSL
 * refraction shader applied strictly to a background sibling layer so foreground text and icons
 * stay 100% sharp. Gracefully degrades to Haze + Canvas rim on Android 12 and opaque tinted glass
 * on Android 9–11.
 */
@Composable
fun OverlayGlass(
    hazeState: HazeState,
    modifier: Modifier = Modifier,
    @Suppress("UNUSED_PARAMETER") accent: Color = Color.Unspecified,
    blurEnabled: Boolean = true,
    radius: Dp = 22.dp,
    content: @Composable BoxScope.() -> Unit
) {
    LiquidGlassSurface(
        hazeState = if (blurEnabled) hazeState else null,
        modifier = modifier,
        kind = GlassSurfaceKind.Hybrid,
        shape = RoundedCornerShape(radius),
        radiusDp = radius,
        blurRadius = 24.dp,
        shadowElevation = if (LocalOmniPalette.current.dark) 10.dp else 14.dp,
        content = content
    )
}

@Composable
fun LiquidGlassSurface(
    hazeState: HazeState?,
    modifier: Modifier = Modifier,
    kind: GlassSurfaceKind = GlassSurfaceKind.Hybrid,
    shape: Shape = RoundedCornerShape(999.dp),
    radiusDp: Dp = 999.dp,
    blurRadius: Dp = when (kind) {
        GlassSurfaceKind.Clear -> 6.dp
        GlassSurfaceKind.Frosted -> 28.dp
        GlassSurfaceKind.Hybrid -> 22.dp
        GlassSurfaceKind.Tinted -> 20.dp
    },
    tintColor: Color = Color.Unspecified,
    alertRimColor: Color = Color.Unspecified,
    lightDir: Offset = LiquidGlassPhysics.DefaultLightDir,
    shadowElevation: Dp = if (LocalOmniPalette.current.dark) 10.dp else 14.dp,
    drawBottomDivider: Boolean = false,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    val density = LocalDensity.current.density
    val spec = remember(kind, palette.dark) { LiquidGlassPhysics.specFor(kind, palette.dark) }
    val resolvedTint = remember(kind, tintColor, palette.dark, palette.raised, palette.accent) {
        when {
            tintColor != Color.Unspecified -> tintColor
            kind == GlassSurfaceKind.Tinted -> palette.accent.copy(alpha = if (palette.dark) 0.78f else 0.86f)
            kind == GlassSurfaceKind.Clear -> if (palette.dark) Color.White.copy(alpha = 0.08f) else Color.White.copy(alpha = 0.16f)
            kind == GlassSurfaceKind.Frosted -> if (palette.dark) palette.raised.copy(alpha = 0.70f) else Color.White.copy(alpha = 0.72f)
            else -> if (palette.dark) palette.raised.copy(alpha = 0.63f) else Color.White.copy(alpha = 0.54f)
        }
    }
    val canBlur = hazeState != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val useAgslBackdrop = canBlur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    val fallbackFill = remember(kind, resolvedTint, palette.dark, palette.glassFallback, palette.accent) {
        when (kind) {
            GlassSurfaceKind.Tinted -> resolvedTint.compositeOver(palette.glassFallback)
            else -> palette.glassFallback
        }
    }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    val qLx = (lightDir.x * 20f).toInt() / 20f
    val qLy = (lightDir.y * 20f).toInt() / 20f
    // Create a fresh immutable RuntimeShader per uniform tuple (never mutate shared shaders across frames).
    val agslRenderEffect = remember(
        useAgslBackdrop, boxSize, radiusDp, density, spec, palette.dark, resolvedTint, alertRimColor
    ) {
        if (useAgslBackdrop && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && boxSize.width > 0 && boxSize.height > 0) {
            val shader = createSafeRuntimeShader(LIQUID_GLASS_BACKDROP_AGSL) ?: return@remember null
            val w = boxSize.width.toFloat()
            val h = boxSize.height.toFloat()
            val rPx = (radiusDp.value * density).coerceIn(0f, minOf(w, h) * 0.5f)
            updateBackdropShaderUniforms(
                shader = shader,
                width = w,
                height = h,
                radiusPx = rPx,
                spec = spec,
                dark = palette.dark,
                tintColor = resolvedTint,
                lightDir = LiquidGlassPhysics.DefaultLightDir,
                alertRimColor = alertRimColor,
                density = density
            )
            createSafeBackdropRenderEffect(shader)?.asComposeRenderEffect()
        } else {
            null
        }
    }

    val hazeStyle = remember(palette.background, resolvedTint, fallbackFill, blurRadius, kind, agslRenderEffect != null) {
        HazeStyle(
            backgroundColor = palette.background,
            tint = HazeTint(if (agslRenderEffect != null) Color.Transparent else resolvedTint),
            blurRadius = blurRadius,
            noiseFactor = if (kind == GlassSurfaceKind.Clear) 0.0f else 0.015f,
            fallbackTint = HazeTint(fallbackFill)
        )
    }

    val ambientShadow = if (palette.dark) Color(0x5A000000) else Color(0x44234376)
    val spotShadow = if (palette.dark) Color(0x70000000) else Color(0x50234272)

    Box(
        modifier = modifier
            .then(
                if (shadowElevation > 0.dp && shape != RectangleShape) {
                    Modifier.shadow(shadowElevation, shape, ambientColor = ambientShadow, spotColor = spotShadow)
                } else Modifier
            )
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .onSizeChanged { boxSize = it }
    ) {
        // Backdrop sibling layer ONLY: graphicsLayer(renderEffect) MUST wrap hazeChild so
        // Haze's blurred pixels feed into LIQUID_GLASS_BACKDROP_AGSL's `content` uniform.
        Box(
            modifier = Modifier
                .matchParentSize()
                .then(
                    if (agslRenderEffect != null) {
                        Modifier.graphicsLayer {
                            renderEffect = agslRenderEffect
                            clip = true
                        }
                    } else Modifier
                )
                .then(
                    if (hazeState != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                        Modifier.hazeChild(hazeState, hazeStyle)
                    } else {
                        Modifier.background(fallbackFill)
                    }
                )
                .then(
                    if (agslRenderEffect == null) {
                        Modifier.liquidGlassCanvasFallback(
                            shape = shape,
                            dark = palette.dark,
                            edgeColor = palette.glassEdge,
                            alertRimColor = alertRimColor,
                            lightDir = Offset(qLx, qLy),
                            kind = kind
                        )
                    } else Modifier
                )
        )
        content()
        if (agslRenderEffect != null && shape != RectangleShape) {
            // Crisp specular rim drawn outside graphicsLayer(renderEffect) so dark-mode glass
            // capsules and composers stay unmistakably separated from near-black backgrounds.
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .drawWithCache {
                        val w = size.width.coerceAtLeast(1f)
                        val h = size.height.coerceAtLeast(1f)
                        val outline = shape.createOutline(size, layoutDirection, this)
                        val startOffset = Offset(w * (0.5f + 0.5f * qLx), h * (0.5f + 0.5f * qLy))
                        val endOffset = Offset(w - startOffset.x, h - startOffset.y)
                        val rimBrush = Brush.linearGradient(
                            colors = if (palette.dark) {
                                listOf(Color.White.copy(alpha = 0.36f), Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.22f))
                            } else {
                                listOf(Color.White.copy(alpha = 0.96f), Color.White.copy(alpha = 0.34f), Color.White.copy(alpha = 0.72f))
                            },
                            start = startOffset,
                            end = endOffset
                        )
                        val rimStroke = Stroke(width = 1.0.dp.toPx())
                        val outerStroke = Stroke(width = 0.75.dp.toPx())
                        val hasAlert = alertRimColor != Color.Unspecified
                        onDrawBehind {
                            drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
                            drawOutline(outline = outline, color = if (hasAlert) alertRimColor else palette.glassEdge, style = outerStroke)
                        }
                    }
            )
        }
        if (drawBottomDivider) {
            val lineColor = if (palette.dark) Color.White.copy(alpha = 0.14f) else Color(0x28182030)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .heightIn(min = 1.dp)
                    .background(lineColor)
            )
        }
    }
}

/**
 * Inline / in-scroll Apple Liquid Glass surface (safe inside a [Modifier.haze] container — never
 * nests `hazeChild` inside its own `haze` ancestor). On Android 13+ builds an immutable per-state
 * AGSL [ShaderBrush] so RenderThread never reads torn uniforms during recomposition.
 */
@Composable
fun LiquidGlassControl(
    modifier: Modifier = Modifier,
    kind: GlassSurfaceKind = GlassSurfaceKind.Frosted,
    shape: Shape = RoundedCornerShape(18.dp),
    radiusDp: Dp = 18.dp,
    tintColor: Color = Color.Unspecified,
    alertRimColor: Color = Color.Unspecified,
    lightDir: Offset = LiquidGlassPhysics.DefaultLightDir,
    shadowElevation: Dp = 0.dp,
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    val density = LocalDensity.current.density
    val spec = remember(kind, palette.dark) { LiquidGlassPhysics.specFor(kind, palette.dark) }
    val baseColor = remember(kind, tintColor, palette.dark, palette.surface, palette.raised, palette.accent) {
        when {
            tintColor != Color.Unspecified -> tintColor
            kind == GlassSurfaceKind.Tinted -> palette.accent.copy(alpha = if (palette.dark) 0.90f else 0.96f)
            kind == GlassSurfaceKind.Clear -> if (palette.dark) Color(0x243D689C) else Color(0x84FFFFFF)
            kind == GlassSurfaceKind.Hybrid -> if (palette.dark) palette.raised.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.62f)
            else -> if (palette.dark) palette.raised.copy(alpha = 0.78f) else Color.White.copy(alpha = 0.68f)
        }
    }
    var controlSize by remember { mutableStateOf(IntSize.Zero) }
    val qLx = (lightDir.x * 20f).toInt() / 20f
    val qLy = (lightDir.y * 20f).toInt() / 20f
    val useAgsl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
    // Fresh RuntimeShader + ShaderBrush per state tuple avoids RenderThread uniform tearing.
    val agslBrush = remember(
        useAgsl, controlSize, radiusDp, density, spec, palette.dark, baseColor, alertRimColor
    ) {
        if (useAgsl && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && controlSize.width > 0 && controlSize.height > 0) {
            val shader = createSafeRuntimeShader(LIQUID_GLASS_SURFACE_AGSL) ?: return@remember null
            val w = controlSize.width.toFloat()
            val h = controlSize.height.toFloat()
            val rPx = (radiusDp.value * density).coerceIn(0f, minOf(w, h) * 0.5f)
            updateSurfaceShaderUniforms(
                shader = shader,
                width = w,
                height = h,
                radiusPx = rPx,
                spec = spec,
                dark = palette.dark,
                baseColor = baseColor,
                lightDir = LiquidGlassPhysics.DefaultLightDir,
                alertRimColor = alertRimColor,
                density = density
            )
            createSafeShaderBrush(shader)
        } else null
    }
    val ambientShadow = if (palette.dark) Color(0x40000000) else Color(0x32214174)
    val spotShadow = if (palette.dark) Color(0x52000000) else Color(0x42213D70)

    Box(
        modifier = modifier
            .then(
                if (shadowElevation > 0.dp) {
                    Modifier.shadow(shadowElevation, shape, ambientColor = ambientShadow, spotColor = spotShadow)
                } else Modifier
            )
            .clip(shape)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick) else Modifier)
            .onSizeChanged { controlSize = it }
            .then(
                if (agslBrush != null) {
                    Modifier.background(agslBrush).then(
                        if (lightDir == LiquidGlassPhysics.DefaultLightDir) Modifier
                        else Modifier.drawWithCache {
                            val center = Offset(size.width * (0.5f + qLx * 0.4f), size.height * (0.5f + qLy * 0.4f))
                            val highlight = Brush.radialGradient(listOf(Color.White.copy(alpha = 0.12f), Color.Transparent),
                                center, radius = size.minDimension.coerceAtLeast(1f))
                            onDrawBehind { drawRect(highlight) }
                        }
                    )
                } else {
                    Modifier
                        .background(if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S && baseColor.alpha > 0f) {
                            baseColor.compositeOver(palette.glassFallback)
                        } else baseColor)
                        .liquidGlassCanvasFallback(
                            shape = shape,
                            dark = palette.dark,
                            edgeColor = palette.glassEdge,
                            alertRimColor = alertRimColor,
                            lightDir = Offset(qLx, qLy),
                            kind = kind
                        )
                }
            ),
        content = content
    )
}

/** Interactive Apple Liquid Glass capsule pill with touch-following light, swell, and >= 40dp hit height. */
@Composable
fun LiquidGlassPill(
    modifier: Modifier = Modifier,
    kind: GlassSurfaceKind = GlassSurfaceKind.Hybrid,
    selected: Boolean = false,
    enabled: Boolean = true,
    tintColor: Color = Color.Unspecified,
    hazeState: HazeState? = null,
    minHeight: Dp = 40.dp,
    onClick: (() -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
    content: @Composable RowScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    var lightDir by remember { mutableStateOf(LiquidGlassPhysics.DefaultLightDir) }
    val resolvedKind = if (selected && tintColor == Color.Unspecified) GlassSurfaceKind.Tinted else kind
    val resolvedTint = when {
        tintColor != Color.Unspecified -> tintColor
        selected -> palette.accentSoft.copy(alpha = if (palette.dark) 0.88f else 0.96f)
        else -> Color.Unspecified
    }
    val interactiveMod = modifier
        .heightIn(min = minHeight)
        .liquidGlassInteractive(enabled = enabled && onClick != null, swellAmount = 0.034f) { lightDir = it }
    if (hazeState != null) {
        LiquidGlassSurface(
            hazeState = hazeState,
            kind = resolvedKind,
            shape = CircleShape,
            radiusDp = 999.dp,
            tintColor = resolvedTint,
            lightDir = lightDir,
            shadowElevation = if (palette.dark) 6.dp else 8.dp,
            onClick = onClick,
            enabled = enabled,
            modifier = interactiveMod
        ) {
            Row(Modifier.align(Alignment.Center).padding(contentPadding), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, content = content)
        }
    } else {
        LiquidGlassControl(
            kind = resolvedKind,
            shape = CircleShape,
            radiusDp = 999.dp,
            tintColor = resolvedTint,
            lightDir = lightDir,
            shadowElevation = if (selected) 3.dp else 0.dp,
            onClick = onClick,
            enabled = enabled,
            modifier = interactiveMod
        ) {
            Row(Modifier.align(Alignment.Center).padding(contentPadding), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center, content = content)
        }
    }
}

/** Apple Liquid Glass primary/secondary button with proper shadow-before-clip ordering and swell spring. */
@Composable
fun LiquidGlassButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    kind: GlassSurfaceKind = GlassSurfaceKind.Tinted,
    shape: Shape = RoundedCornerShape(16.dp),
    radiusDp: Dp = 16.dp,
    tintColor: Color = Color.Unspecified,
    contentColor: Color = Color.Unspecified,
    contentPadding: PaddingValues = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
    content: @Composable RowScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    var lightDir by remember { mutableStateOf(LiquidGlassPhysics.DefaultLightDir) }
    val resolvedTint = when {
        !enabled -> palette.selected.copy(alpha = if (palette.dark) 0.72f else 0.85f)
        tintColor != Color.Unspecified -> tintColor
        kind == GlassSurfaceKind.Tinted -> palette.accent
        else -> Color.Unspecified
    }
    val resolvedContent = when {
        !enabled -> palette.dim
        contentColor != Color.Unspecified -> contentColor
        kind == GlassSurfaceKind.Tinted -> palette.onAccent
        else -> palette.ink
    }
    LiquidGlassControl(
        kind = if (enabled) kind else GlassSurfaceKind.Frosted,
        shape = shape,
        radiusDp = radiusDp,
        tintColor = resolvedTint,
        lightDir = lightDir,
        shadowElevation = if (enabled && kind == GlassSurfaceKind.Tinted) 6.dp else 0.dp,
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.liquidGlassInteractive(enabled = enabled, swellAmount = 0.028f) { lightDir = it }
    ) {
        CompositionLocalProvider(LocalContentColor provides resolvedContent) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(contentPadding),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                content = content
            )
        }
    }
}

/** Sliding crystal lens used inside [OmniTabs] (modeled on bilalgursen/liquid-glass `GlassLens`). */
@Composable
fun LiquidGlassLens(
    modifier: Modifier = Modifier,
    radiusDp: Dp = 10.dp,
    lightDir: Offset = LiquidGlassPhysics.DefaultLightDir
) {
    val palette = LocalOmniPalette.current
    val lensTint = if (palette.dark) {
        Color(0xFF354B68)
    } else {
        Color(0xF5FFFFFF)
    }
    LiquidGlassControl(
        kind = GlassSurfaceKind.Clear,
        shape = RoundedCornerShape(radiusDp),
        radiusDp = radiusDp,
        tintColor = lensTint,
        lightDir = lightDir,
        shadowElevation = if (palette.dark) 3.dp else 5.dp,
        modifier = modifier
    ) {}
}

/**
 * Apple HIG Liquid Glass modal dialog (modeled on bilalgursen/liquid-glass `GlassDialog`):
 * rounded-28dp frosted glass pane, title + body leading, capsule actions that wrap cleanly
 * via [FlowRow] under long localized strings.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OmniGlassDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: (@Composable () -> Unit)? = null,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
    properties: DialogProperties = DialogProperties(usePlatformDefaultWidth = false)
) {
    val palette = LocalOmniPalette.current
    val paneTint = if (palette.dark) palette.raised.copy(alpha = 0.94f) else Color(0xF2FFFFFF)
    Dialog(onDismissRequest = onDismissRequest, properties = properties) {
        GlassWindowBlur()
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center
        ) {
            LiquidGlassControl(
                kind = GlassSurfaceKind.Frosted,
                shape = RoundedCornerShape(28.dp),
                radiusDp = 28.dp,
                tintColor = paneTint,
                shadowElevation = if (palette.dark) 18.dp else 24.dp,
                modifier = Modifier.widthIn(max = 420.dp).fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 22.dp, end = 22.dp, top = 22.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CompositionLocalProvider(LocalContentColor provides palette.ink) {
                        ProvideTextStyle(
                            MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold, color = palette.ink)
                        ) {
                            title()
                        }
                    }
                    text?.let { body ->
                        CompositionLocalProvider(LocalContentColor provides palette.muted) {
                            ProvideTextStyle(
                                MaterialTheme.typography.bodyMedium.copy(color = palette.muted)
                            ) {
                                body()
                            }
                        }
                    }
                    FlowRow(
                        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}

private fun Modifier.liquidGlassCanvasFallback(
    shape: Shape,
    dark: Boolean,
    edgeColor: Color,
    alertRimColor: Color,
    lightDir: Offset,
    kind: GlassSurfaceKind
): Modifier = drawWithCache {
    val h = size.height.coerceAtLeast(1f)
    val w = size.width.coerceAtLeast(1f)
    val outline = shape.createOutline(size, layoutDirection, this)
    val topAlpha = when {
        kind == GlassSurfaceKind.Tinted -> if (dark) 0.14f else 0.08f
        dark -> 0.075f
        else -> 0.26f
    }
    val topSheen = Brush.verticalGradient(
        colors = listOf(Color.White.copy(alpha = topAlpha), Color.Transparent),
        startY = 0f,
        endY = h * 0.42f
    )
    val bottomBounce = Brush.verticalGradient(
        colors = listOf(Color.Transparent, Color.White.copy(alpha = if (dark) 0.05f else 0.18f)),
        startY = h * 0.72f,
        endY = h
    )
    val startOffset = Offset(
        x = w * (0.5f + 0.5f * lightDir.x),
        y = h * (0.5f + 0.5f * lightDir.y)
    )
    val endOffset = Offset(x = w - startOffset.x, y = h - startOffset.y)
    val rimBrush = Brush.linearGradient(
        colors = if (dark) {
            listOf(Color.White.copy(alpha = 0.34f), Color.White.copy(alpha = 0.06f), Color.White.copy(alpha = 0.16f))
        } else {
            listOf(Color.White.copy(alpha = 0.86f), Color.White.copy(alpha = 0.18f), Color.White.copy(alpha = 0.46f))
        },
        start = startOffset,
        end = endOffset
    )
    val rimStroke = Stroke(width = 1.dp.toPx())
    val edgeStroke = Stroke(width = 0.5.dp.toPx())
    val hasAlert = alertRimColor != Color.Unspecified
    onDrawBehind {
        drawRect(topSheen)
        drawRect(bottomBounce)
        drawOutline(outline = outline, brush = rimBrush, style = rimStroke)
        drawOutline(outline = outline, color = if (hasAlert) alertRimColor else edgeColor, style = edgeStroke)
    }
}

/** Convenience container for grouped glass action pills in toolbars (`GlassButtonGroup` spirit). */
@Composable
fun LiquidGlassGroup(
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(999.dp),
    radiusDp: Dp = 999.dp,
    content: @Composable RowScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    LiquidGlassControl(
        kind = GlassSurfaceKind.Hybrid,
        shape = shape,
        radiusDp = radiusDp,
        tintColor = if (palette.dark) palette.raised.copy(alpha = 0.72f) else Color.White.copy(alpha = 0.76f),
        shadowElevation = if (palette.dark) 3.dp else 4.dp,
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.heightIn(min = 40.dp).padding(horizontal = 4.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            content = content
        )
    }
}


/** A dialog owns a separate window and cannot sample the workspace Haze layer. */
@Composable
internal fun GlassWindowBlur() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val window = (LocalView.current.parent as? DialogWindowProvider)?.window ?: return
    val radius = with(LocalDensity.current) { 18.dp.roundToPx() }
    DisposableEffect(window, radius) {
        val originalRadius = window.attributes.blurBehindRadius
        val originalFlags = window.attributes.flags
        val blurFlag = WindowManager.LayoutParams.FLAG_BLUR_BEHIND
        if (window.windowManager.isCrossWindowBlurEnabled) {
            window.attributes = window.attributes.apply {
                flags = flags or blurFlag
                blurBehindRadius = radius
            }
        }
        onDispose {
            window.attributes = window.attributes.apply {
                flags = (flags and blurFlag.inv()) or (originalFlags and blurFlag)
                blurBehindRadius = originalRadius
            }
        }
    }
}
