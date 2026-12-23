package com.tiggy.bako.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.HazeTint
import dev.chrisbanes.haze.hazeChild

/**
 * Floating glass for overlays only (composer, top bar, sheets). On Android 12+ it samples the
 * content behind it through Haze; older devices and [blurEnabled] = false fall back to a nearly
 * opaque surface. A thin edge and a soft top highlight separate it without colored rims.
 */
@Composable fun OverlayGlass(hazeState: HazeState, modifier: Modifier = Modifier, @Suppress("UNUSED_PARAMETER") accent: Color = Color.Unspecified, blurEnabled: Boolean = true, radius: Dp = 22.dp,
    content: @Composable BoxScope.() -> Unit) {
    val palette = LocalOmniPalette.current; val shape = RoundedCornerShape(radius); val canBlur = blurEnabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val style = HazeStyle(backgroundColor = palette.background, tint = HazeTint(palette.glass), blurRadius = 24.dp, noiseFactor = 0.02f, fallbackTint = HazeTint(palette.glassFallback))
    val highlight = if (palette.dark) Color.White.copy(alpha = 0.06f) else Color.White.copy(alpha = 0.7f)
    Box(modifier.shadow(if (palette.dark) 0.dp else 12.dp, shape, ambientColor = Color(0x14202630), spotColor = Color(0x14202630))
        .clip(shape).then(if (canBlur) Modifier.hazeChild(hazeState, style) else Modifier.background(palette.glassFallback))
        .drawWithCache { val sheen = Brush.verticalGradient(listOf(highlight, Color.Transparent), endY = 28.dp.toPx()); onDrawBehind { drawRect(sheen) } } .border(0.5.dp, palette.glassEdge, shape), content = content)
}

/**
 * Apple Liquid Glass surface: real-time Haze backdrop blur on Android 12+, convex dome sheen,
 * bottom internal bounce highlight, and diagonal specular rim refraction. Falls back gracefully
 * to a translucent-tinted opaque surface below Android 12 or when [hazeState] is unavailable.
 */
@Composable
fun LiquidGlassSurface(
    hazeState: HazeState?,
    modifier: Modifier = Modifier,
    shape: Shape = RoundedCornerShape(999.dp),
    blurRadius: Dp = 26.dp,
    alertRimColor: Color = Color.Unspecified,
    shadowElevation: Dp = if (LocalOmniPalette.current.dark) 8.dp else 12.dp,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalOmniPalette.current
    val canBlur = hazeState != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val tintColor = if (palette.dark) {
        palette.raised.copy(alpha = 0.44f)
    } else {
        Color.White.copy(alpha = 0.42f)
    }
    val style = remember(palette.background, palette.raised, palette.dark, palette.glassFallback, blurRadius) {
        HazeStyle(
            backgroundColor = palette.background,
            tint = HazeTint(tintColor),
            blurRadius = blurRadius,
            noiseFactor = 0.015f,
            fallbackTint = HazeTint(palette.glassFallback)
        )
    }
    val ambientShadow = if (palette.dark) Color(0x52000000) else Color(0x1E1C1B18)
    val spotShadow = if (palette.dark) Color(0x66000000) else Color(0x281C1B18)

    Box(
        modifier = modifier
            .shadow(shadowElevation, shape, ambientColor = ambientShadow, spotColor = spotShadow)
            .clip(shape)
            .then(
                if (canBlur && hazeState != null) {
                    Modifier.hazeChild(hazeState, style)
                } else {
                    Modifier.background(palette.glassFallback)
                }
            )
            .drawWithCache {
                val h = size.height.coerceAtLeast(1f)
                val w = size.width.coerceAtLeast(1f)
                val outline = shape.createOutline(size, layoutDirection, this)
                val topSheen = Brush.verticalGradient(
                    colors = if (palette.dark) {
                        listOf(Color.White.copy(alpha = 0.16f), Color.Transparent)
                    } else {
                        listOf(Color.White.copy(alpha = 0.65f), Color.Transparent)
                    },
                    startY = 0f,
                    endY = h * if (palette.dark) 0.38f else 0.44f
                )
                val bottomBounce = Brush.verticalGradient(
                    colors = if (palette.dark) {
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.07f))
                    } else {
                        listOf(Color.Transparent, Color.White.copy(alpha = 0.28f))
                    },
                    startY = h * if (palette.dark) 0.78f else 0.76f,
                    endY = h
                )
                val rimBrush = Brush.linearGradient(
                    colors = if (palette.dark) {
                        listOf(
                            Color.White.copy(alpha = 0.36f),
                            Color.White.copy(alpha = 0.06f),
                            Color.White.copy(alpha = 0.16f)
                        )
                    } else {
                        listOf(
                            Color.White.copy(alpha = 0.88f),
                            Color.White.copy(alpha = 0.18f),
                            Color.White.copy(alpha = 0.48f)
                        )
                    },
                    start = Offset.Zero,
                    end = Offset(w, h)
                )
                val baseEdge = Stroke(width = 1.dp.toPx())
                val subtleEdge = Stroke(width = 0.5.dp.toPx())
                val hasAlert = alertRimColor != Color.Unspecified
                onDrawWithContent {
                    drawRect(topSheen)
                    drawRect(bottomBounce)
                    drawContent()
                    drawOutline(outline = outline, brush = rimBrush, style = baseEdge)
                    drawOutline(
                        outline = outline,
                        color = if (hasAlert) alertRimColor else palette.glassEdge,
                        style = subtleEdge
                    )
                }
            },
        content = content
    )
}
