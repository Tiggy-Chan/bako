package com.tiggy.bako.ui

import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import dev.chrisbanes.haze.HazeState
import kotlin.math.hypot

/**
 * Optical material kinds modeled after Apple Liquid Glass and the MIT-licensed
 * bilalgursen/liquid-glass optical & spring constants (https://github.com/bilalgursen/liquid-glass).
 *
 * - [Hybrid]: Frosted interior with clear refractive bevel rim and touch-following specular light.
 * - [Frosted]: Milky, high-legibility glass for cards, sheets, dialogs, and dense panels.
 * - [Clear]: Sharp refractive crystal lens with subtle chromatic rim split (tabs lens, icon controls).
 * - [Tinted]: Accent-colored liquid glass with convex dome sheen and luminous edge highlight.
 */
enum class GlassSurfaceKind {
    Hybrid,
    Frosted,
    Clear,
    Tinted
}

/** Exposes the active workspace [HazeState] so floating overlays can sample live scrolled content. */
val LocalWorkspaceHazeState = staticCompositionLocalOf<HazeState?> { null }

/**
 * Physically derived optical & motion constants matching bilalgursen/liquid-glass
 * (`glass-surface.tsx`, `controls/glass/physics.ts`, and `glass-tab-bar-motion.ts`).
 */
@Immutable
data class GlassOpticsSpec(
    val lift: Float,
    val gain: Float,
    val curve: Float,
    val saturation: Float,
    val shine: Float,
    val sheen: Float,
    val hairline: Float,
    val hairlineCap: Float,
    val bevelRatio: Float,
    val refractFactor: Float,
    val dispersion: Float,
    val followPointer: Float,
    val modeCode: Float
)

object LiquidGlassPhysics {
    // bilalgursen/liquid-glass: PRESS { omega: 16, zeta: 0.6 }
    val PressSpec = spring<Float>(dampingRatio = 0.60f, stiffness = 256f)

    // bilalgursen/liquid-glass: HOVER_X { omega: 17, zeta: 0.42 }, HOVER_Y { omega: 12, zeta: 0.34 }
    val SwellXSpec = spring<Float>(dampingRatio = 0.42f, stiffness = 289f)
    val SwellYSpec = spring<Float>(dampingRatio = 0.34f, stiffness = 144f)

    // bilalgursen/liquid-glass: TAB_BAR.settle { response: 0.4, damping: 0.85 }
    val TabSettleSpec = spring<Float>(dampingRatio = 0.85f, stiffness = 247f)
    val TabSettleDpSpec = spring<androidx.compose.ui.unit.Dp>(dampingRatio = 0.85f, stiffness = 247f)

    // bilalgursen/liquid-glass: TAB_BAR.size { response: 0.25, damping: 1.0 }
    val TabSizeSpec = spring<Float>(dampingRatio = 1.0f, stiffness = 631f)
    val TabSizeDpSpec = spring<androidx.compose.ui.unit.Dp>(dampingRatio = 1.0f, stiffness = 631f)

    // Snappy release / panel morph
    val MorphSpec = spring<Float>(dampingRatio = 0.82f, stiffness = Spring.StiffnessMedium)

    // Rest → default top-left light vector
    val DefaultLightDir = Offset(-0.34f, -0.94f)

    fun specFor(kind: GlassSurfaceKind, dark: Boolean): GlassOpticsSpec {
        // Base FROSTED constants from bilalgursen/liquid-glass glass-surface.tsx
        val fLift = if (dark) 30f / 255f else 128f / 255f
        val fGain = if (dark) 0.83f else 0.55f
        val fCurve = if (dark) 0.405f else 0.06f
        val fSat = if (dark) 1.30f else 1.20f
        val fShine = if (dark) 0.275f else 0.198f
        val fSheen = if (dark) 0.0825f else 0.099f
        val fHairline = if (dark) 0.46f else 0.38f
        val fHairlineCap = if (dark) 0.0f else 0.30f

        return when (kind) {
            GlassSurfaceKind.Frosted -> GlassOpticsSpec(
                lift = fLift,
                gain = fGain,
                curve = fCurve,
                saturation = fSat,
                shine = fShine,
                sheen = fSheen,
                hairline = fHairline,
                hairlineCap = fHairlineCap,
                bevelRatio = 0.25f,
                refractFactor = 0.18f,
                dispersion = 0.03f,
                followPointer = 0.20f,
                modeCode = 0f
            )
            GlassSurfaceKind.Hybrid -> GlassOpticsSpec(
                lift = fLift,
                gain = if (dark) 0.62f else fGain,
                curve = if (dark) 0.34f else fCurve,
                saturation = fSat,
                shine = fShine * 1.50f,
                sheen = fSheen * 1.15f,
                hairline = if (dark) 0.32f else fHairline,
                hairlineCap = fHairlineCap,
                bevelRatio = 0.24f,
                refractFactor = 0.46f,
                dispersion = 0.11f,
                followPointer = 1.0f,
                modeCode = 1f
            )
            GlassSurfaceKind.Clear -> GlassOpticsSpec(
                lift = 0.0f,
                gain = 1.0f,
                curve = 0.0f,
                saturation = 1.08f,
                shine = if (dark) 0.24f else 0.18f,
                sheen = if (dark) 0.095f else 0.11f,
                hairline = 0.34f,
                hairlineCap = if (dark) 0.0f else 0.30f,
                bevelRatio = 0.36f,
                refractFactor = 0.62f,
                dispersion = 0.22f,
                followPointer = 1.0f,
                modeCode = 2f
            )
            GlassSurfaceKind.Tinted -> GlassOpticsSpec(
                lift = if (dark) 0.06f else 0.14f,
                gain = if (dark) 0.88f else 0.90f,
                curve = 0.10f,
                saturation = 1.12f,
                shine = if (dark) 0.34f else 0.32f,
                sheen = if (dark) 0.14f else 0.20f,
                hairline = 0.24f,
                hairlineCap = 0.12f,
                bevelRatio = 0.28f,
                refractFactor = 0.30f,
                dispersion = 0.08f,
                followPointer = 0.85f,
                modeCode = 3f
            )
        }
    }
}

/**
 * AGSL backdrop refraction shader (Android 13+ / API 33+).
 * Applied ONLY to the backdrop sibling layer behind sharp foreground content.
 *
 * Uses pixel-space sampling clamped strictly to [0.5, uSize - 0.5] to prevent border artifacts.
 * All exponentiation uses integer multiplication for Adreno NaN safety.
 */
const val LIQUID_GLASS_BACKDROP_AGSL: String = """
uniform shader content;
uniform float2 uSize;
uniform float uRadius;
uniform float uBevel;
uniform float uRefract;
uniform float uDispersion;
uniform float2 uLightDir;
uniform float uDark;
uniform float uLift;
uniform float uGain;
uniform float uCurve;
uniform float uSat;
uniform float uShine;
uniform float uSheen;
uniform float uHairline;
uniform float uHairlineCap;
uniform float uFollow;
uniform float uMode;
uniform float4 uTint;
uniform float4 uAlertRim;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float2 sdNormal(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    float2 g;
    if (q.x > 0.0 || q.y > 0.0) {
        g = max(q, float2(0.0));
    } else if (q.x > q.y) {
        g = float2(1.0, 0.0);
    } else {
        g = float2(0.0, 1.0);
    }
    float2 sg = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
    float2 v = g * sg;
    float len = max(length(v), 0.0001);
    return v / len;
}

float lumaOf(float3 c) {
    return dot(c, float3(0.2126, 0.7152, 0.0722));
}

half4 main(float2 fragCoord) {
    float2 safeSize = max(uSize, float2(1.0));
    float2 halfSize = safeSize * 0.5;
    float minHalf = max(min(halfSize.x, halfSize.y), 1.0);
    float r = clamp(uRadius, 0.0, minHalf);
    float2 p = fragCoord - halfSize;

    float d = sdRoundBox(p, halfSize, r);
    float2 n = sdNormal(p, halfSize, r);
    float depth = max(-d, 0.0);

    float bevel = max(uBevel, 2.0);
    float ratio = clamp(1.0 - depth / bevel, 0.0, 1.0);
    float r2 = ratio * ratio;
    float r6 = r2 * r2 * r2;

    float2 maxPt = max(safeSize - float2(0.5), float2(0.5));
    half4 centerSample = content.eval(clamp(fragCoord, float2(0.5), maxPt));
    float srcA = clamp(float(centerSample.a), 0.0, 1.0);
    float2 pull = -n * (uRefract * (0.65 * r2 + 0.35 * r6));

    float3 refracted;
    if (uDispersion > 0.001 && ratio > 0.01) {
        float2 pR = clamp(fragCoord + pull * (1.0 + uDispersion), float2(0.5), maxPt);
        float2 pG = clamp(fragCoord + pull, float2(0.5), maxPt);
        float2 pB = clamp(fragCoord + pull * (1.0 - uDispersion), float2(0.5), maxPt);
        float rr = float(content.eval(pR).r);
        float gg = float(content.eval(pG).g);
        float bb = float(content.eval(pB).b);
        refracted = float3(rr, gg, bb);
    } else {
        float2 pg = clamp(fragCoord + pull, float2(0.5), maxPt);
        refracted = float3(content.eval(pg).rgb);
    }

    float lu = lumaOf(refracted);
    float mx = max(max(refracted.r, refracted.g), refracted.b);
    float mn = min(min(refracted.r, refracted.g), refracted.b);
    float chroma = mx - mn;
    float sat = uSat * (1.0 - 0.38 * smoothstep(0.12, 0.72, chroma));

    // Preserve the backdrop's hue and luminance differences. The original transfer curve
    // clipped most light backgrounds to pure white before refraction could become visible.
    float rimClear = (uMode > 0.5 && uMode < 1.5) ? smoothstep(0.10, 0.85, ratio) : 0.0;
    float3 toned = clamp(float3(uLift + lu * (uGain - uCurve * lu)) + (refracted - float3(lu)) * sat, float3(0.0), float3(1.0));
    float3 col = mix(refracted, toned, (1.0 - rimClear) * 0.24);
    float cover = clamp(uTint.a * (1.0 - 0.55 * rimClear), 0.0, 1.0);
    col = mix(col, uTint.rgb, cover);

    // faceFinish directional specular rim + top dome sheen + bottom internal bounce.
    float2 lightBase = float2(0.0, -1.0);
    float2 lRaw = mix(lightBase, uLightDir, clamp(uFollow, 0.0, 1.0));
    float2 from = lRaw / max(length(lRaw), 0.0001);
    float facing = dot(n, from);
    float flank = 1.0 - abs(facing);
    float bump = depth < 7.0 ? smoothstep(0.0, 7.0, depth) : 1.0 - smoothstep(7.0, 18.0, depth);
    col *= (1.0 - 0.022 * (max(facing, 0.0) * bump + flank * (1.0 - smoothstep(5.0, 17.0, depth))));

    float af = abs(facing);
    float shinePow = af * af * af;
    float dirBoost = mix(1.0, facing > 0.0 ? 2.4 : 0.65, clamp(uFollow, 0.0, 1.0));
    float rimSpec = shinePow * dirBoost;

    // Smooth dome sheen across upper third + subtle internal bounce at bottom edge.
    float topDome = (1.0 - smoothstep(0.0, minHalf, fragCoord.y)) * (uDark > 0.5 ? 0.07 : 0.29);
    float edgeSheen = uSheen * (0.35 + 0.95 * rimSpec) * max(1.0 - depth / max(bevel * 0.45, 5.0), 0.0);
    float bottomBounce = smoothstep(safeSize.y - bevel * 0.42, safeSize.y, fragCoord.y) * (uDark > 0.5 ? 0.055 : 0.20);
    // A narrow, cooler reflected band sits just inside the highlight on the shaded side.
    float band = smoothstep(0.38, 0.90, ratio) * (1.0 - smoothstep(0.90, 1.0, ratio));
    col *= 1.0 - band * (0.6 - facing * 0.4) * (uDark > 0.5 ? 0.14 : 0.09);
    col += (float3(1.0) - col) * clamp(topDome * 0.42 + edgeSheen + bottomBounce * 0.55, 0.0, 0.65);

    // Crisp 1.1px specular highlight along rim.
    float specBand = 1.0 - smoothstep(0.25, 1.85, depth);
    col = min(col + float3(uShine * (0.42 + 0.95 * rimSpec) * specBand), float3(1.0));

    // Hairline flank edge shading for tactile Apple glass depth.
    float edgeLine = 1.0 - smoothstep(0.3, 2.15, depth);
    float flankWeight = mix(max(uHairlineCap, 0.58), 1.0, 1.0 - max(facing, 0.0));
    float hairlineAmt = edgeLine * uHairline * flankWeight * (uDark > 0.5 ? 0.28 : 0.34);
    col = mix(col, uDark > 0.5 ? float3(1.0) : float3(0.10, 0.13, 0.20), clamp(hairlineAmt, 0.0, 0.48));

    // Optional alert specular rim (thermal/memory warning on performance dock).
    if (uAlertRim.a > 0.001) {
        float alertBand = 1.0 - smoothstep(0.4, 2.8, depth);
        col = mix(col, uAlertRim.rgb, clamp(alertBand * uAlertRim.a, 0.0, 0.85));
    }

    return half4(half3(clamp(col, float3(0.0), float3(1.0)) * srcA), half(srcA));
}
"""

/**
 * AGSL optical surface overlay shader (Android 13+ / API 33+) for inline/in-scroll glass controls.
 * Renders convex dome sheen, SDF bevel refraction tint, subtle chromatic rim glint, directional
 * specular catchlight, internal bottom bounce, and flank hairline WITHOUT sampling a Haze ancestor.
 *
 * Uses explicit white/edge highlight RGB composited over [uBaseColor] via Porter-Duff srcOver so
 * transparent controls (alpha = 0) never render a muddy dark/grey rim.
 */
const val LIQUID_GLASS_SURFACE_AGSL: String = """
uniform float2 uSize;
uniform float uRadius;
uniform float uBevel;
uniform float uDispersion;
uniform float2 uLightDir;
uniform float uDark;
uniform float uShine;
uniform float uSheen;
uniform float uHairline;
uniform float uHairlineCap;
uniform float uFollow;
uniform float uMode;
uniform float4 uBaseColor;
uniform float4 uAlertRim;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    return length(max(q, float2(0.0))) + min(max(q.x, q.y), 0.0) - r;
}

float2 sdNormal(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + float2(r);
    float2 g;
    if (q.x > 0.0 || q.y > 0.0) {
        g = max(q, float2(0.0));
    } else if (q.x > q.y) {
        g = float2(1.0, 0.0);
    } else {
        g = float2(0.0, 1.0);
    }
    float2 sg = float2(p.x < 0.0 ? -1.0 : 1.0, p.y < 0.0 ? -1.0 : 1.0);
    float2 v = g * sg;
    float len = max(length(v), 0.0001);
    return v / len;
}

half4 main(float2 fragCoord) {
    float2 safeSize = max(uSize, float2(1.0));
    float2 halfSize = safeSize * 0.5;
    float minHalf = max(min(halfSize.x, halfSize.y), 1.0);
    float r = clamp(uRadius, 0.0, minHalf);
    float2 p = fragCoord - halfSize;

    float d = sdRoundBox(p, halfSize, r);
    float2 n = sdNormal(p, halfSize, r);
    float depth = max(-d, 0.0);
    float bevel = max(uBevel, 2.0);
    float ratio = clamp(1.0 - depth / bevel, 0.0, 1.0);

    float2 lRaw = mix(float2(0.0, -1.0), uLightDir, clamp(uFollow, 0.0, 1.0));
    float2 from = lRaw / max(length(lRaw), 0.0001);
    float facing = dot(n, from);
    float af = abs(facing);
    float rimSpec = af * af * af * mix(1.0, facing > 0.0 ? 2.2 : 0.65, clamp(uFollow, 0.0, 1.0));

    // Start from premultiplied base color.
    float baseA = clamp(uBaseColor.a, 0.0, 1.0);
    float3 pmRgb = clamp(uBaseColor.rgb, float3(0.0), float3(1.0)) * baseA;
    float outA = baseA;

    bool isTinted = uMode > 2.5;
    float hasBody = smoothstep(0.01, 0.08, baseA);

    // Subtle upper dome curvature + cool lower-body refraction depth tint in Light Mode
    // (attenuated on light Tinted buttons so white labels keep >= 4.5:1 WCAG contrast).
    float domeStrength = (uDark > 0.5) ? (isTinted ? 0.035 : 0.040) : (isTinted ? 0.025 : 0.24);
    float topDome = (1.0 - smoothstep(0.0, min(safeSize.y * 0.46, bevel * 1.7), fragCoord.y)) * domeStrength * hasBody;
    float bounceStrength = (uDark > 0.5) ? 0.016 : (isTinted ? 0.02 : 0.10);
    float bottomBounce = smoothstep(safeSize.y - bevel * 0.6, safeSize.y, fragCoord.y) * bounceStrength * hasBody;
    float innerShade = (1.0 - ratio) * (isTinted ? 0.02 : 0.006) * hasBody;
    float reflection = smoothstep(0.4, 0.85, ratio) * (1.0 - smoothstep(0.85, 0.98, ratio));
    innerShade += reflection * (0.6 - 0.4 * facing) * (uDark > 0.5 ? 0.095 : 0.055) * hasBody;

    pmRgb *= (1.0 - innerShade);
    if (uDark <= 0.5 && !isTinted) {
        float lowerTint = smoothstep(safeSize.y * 0.35, safeSize.y, fragCoord.y) * 0.045 * hasBody;
        pmRgb *= mix(float3(1.0), float3(0.94, 0.96, 0.99), lowerTint);
    }
    float bodySheenA = clamp(topDome + bottomBounce, 0.0, 0.55);
    pmRgb = float3(1.0) * bodySheenA + pmRgb * (1.0 - bodySheenA);
    outA = bodySheenA + outA * (1.0 - bodySheenA);

    // Explicit white inner specular bevel inset inside outer cool-slate hairline.
    float edgeSheen = uSheen * (0.4 + 0.9 * rimSpec) * max(1.0 - depth / max(bevel * 0.48, 4.0), 0.0) * hasBody;
    float specBand = (uDark > 0.5)
        ? (1.0 - smoothstep(0.15, 1.75, depth))
        : (smoothstep(0.45, 1.15, depth) * (1.0 - smoothstep(1.65, 2.85, depth)));
    float specA = clamp(uShine * (0.35 + 0.90 * rimSpec) * specBand * mix(0.32, 1.0, hasBody) + edgeSheen * 0.48, 0.0, 0.88);
    pmRgb = float3(1.0) * specA + pmRgb * (1.0 - specA);
    outA = specA + outA * (1.0 - specA);

    // Subtle chromatic edge dispersion glint on high-clarity controls with visible body.
    if (uDispersion > 0.05 && baseA > 0.04) {
        float dispA = (1.0 - smoothstep(0.5, 3.0, depth)) * uDispersion * (uDark > 0.5 ? 0.14 : 0.10) * hasBody;
        float3 prism = float3(
            0.5 + 0.5 * n.x,
            0.6 + 0.2 * (-n.y),
            0.85 - 0.35 * n.x
        );
        pmRgb = prism * dispA + pmRgb * (1.0 - dispA);
        outA = dispA + outA * (1.0 - dispA);
    }

    // Crisp outer cool-slate hairline in Light Mode / luminous edge in Dark Mode for clear 3D boundaries.
    float edgeLine = 1.0 - smoothstep(0.3, 2.15, depth);
    float flankWeight = mix(max(uHairlineCap, 0.58), 1.0, 1.0 - max(facing, 0.0));
    float hairlineA = clamp(edgeLine * uHairline * flankWeight * (uDark > 0.5 ? 0.38 : 0.72) * hasBody, 0.0, 0.55);
    float3 hairlineRgb = uDark > 0.5 ? float3(1.0) : float3(0.12, 0.23, 0.42);
    pmRgb = hairlineRgb * hairlineA + pmRgb * (1.0 - hairlineA);
    outA = hairlineA + outA * (1.0 - hairlineA);

    if (uAlertRim.a > 0.001) {
        float alertBand = 1.0 - smoothstep(0.4, 2.4, depth);
        float alertA = clamp(alertBand * uAlertRim.a, 0.0, 0.85);
        pmRgb = clamp(uAlertRim.rgb, float3(0.0), float3(1.0)) * alertA + pmRgb * (1.0 - alertA);
        outA = alertA + outA * (1.0 - alertA);
    }

    outA = clamp(outA, 0.0, 1.0);
    return half4(half3(clamp(pmRgb, float3(0.0), float3(outA))), half(outA));
}
"""

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun updateBackdropShaderUniforms(
    shader: RuntimeShader,
    width: Float,
    height: Float,
    radiusPx: Float,
    spec: GlassOpticsSpec,
    dark: Boolean,
    tintColor: Color,
    lightDir: Offset,
    alertRimColor: Color,
    density: Float
) {
    val safeW = width.coerceAtLeast(1f)
    val safeH = height.coerceAtLeast(1f)
    val minHalf = minOf(safeW, safeH) * 0.5f
    val maxBevel = (24f * density).coerceAtLeast(4f)
    val bevelPx = (minHalf * 2f * spec.bevelRatio).coerceIn(4f, maxBevel)
    val refractPx = (minHalf * spec.refractFactor).coerceIn(0f, 18f * density)

    shader.setFloatUniform("uSize", safeW, safeH)
    shader.setFloatUniform("uRadius", radiusPx.coerceIn(0f, minHalf))
    shader.setFloatUniform("uBevel", bevelPx)
    shader.setFloatUniform("uRefract", refractPx)
    shader.setFloatUniform("uDispersion", spec.dispersion)
    shader.setFloatUniform("uLightDir", lightDir.x, lightDir.y)
    shader.setFloatUniform("uDark", if (dark) 1f else 0f)
    shader.setFloatUniform("uLift", spec.lift)
    shader.setFloatUniform("uGain", spec.gain)
    shader.setFloatUniform("uCurve", spec.curve)
    shader.setFloatUniform("uSat", spec.saturation)
    shader.setFloatUniform("uShine", spec.shine)
    shader.setFloatUniform("uSheen", spec.sheen)
    shader.setFloatUniform("uHairline", spec.hairline)
    shader.setFloatUniform("uHairlineCap", spec.hairlineCap)
    shader.setFloatUniform("uFollow", spec.followPointer)
    shader.setFloatUniform("uMode", spec.modeCode)
    shader.setFloatUniform("uTint", tintColor.red, tintColor.green, tintColor.blue, tintColor.alpha)
    if (alertRimColor != Color.Unspecified) {
        shader.setFloatUniform("uAlertRim", alertRimColor.red, alertRimColor.green, alertRimColor.blue, alertRimColor.alpha)
    } else {
        shader.setFloatUniform("uAlertRim", 0f, 0f, 0f, 0f)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun updateSurfaceShaderUniforms(
    shader: RuntimeShader,
    width: Float,
    height: Float,
    radiusPx: Float,
    spec: GlassOpticsSpec,
    dark: Boolean,
    baseColor: Color,
    lightDir: Offset,
    alertRimColor: Color,
    density: Float
) {
    val safeW = width.coerceAtLeast(1f)
    val safeH = height.coerceAtLeast(1f)
    val minHalf = minOf(safeW, safeH) * 0.5f
    val bevelPx = (minHalf * 2f * spec.bevelRatio).coerceIn(4f, 22f * density)

    shader.setFloatUniform("uSize", safeW, safeH)
    shader.setFloatUniform("uRadius", radiusPx.coerceIn(0f, minHalf))
    shader.setFloatUniform("uBevel", bevelPx)
    shader.setFloatUniform("uDispersion", spec.dispersion)
    shader.setFloatUniform("uLightDir", lightDir.x, lightDir.y)
    shader.setFloatUniform("uDark", if (dark) 1f else 0f)
    shader.setFloatUniform("uShine", spec.shine)
    shader.setFloatUniform("uSheen", spec.sheen)
    shader.setFloatUniform("uHairline", spec.hairline)
    shader.setFloatUniform("uHairlineCap", spec.hairlineCap)
    shader.setFloatUniform("uFollow", spec.followPointer)
    shader.setFloatUniform("uMode", spec.modeCode)
    shader.setFloatUniform("uBaseColor", baseColor.red, baseColor.green, baseColor.blue, baseColor.alpha)
    if (alertRimColor != Color.Unspecified) {
        shader.setFloatUniform("uAlertRim", alertRimColor.red, alertRimColor.green, alertRimColor.blue, alertRimColor.alpha)
    } else {
        shader.setFloatUniform("uAlertRim", 0f, 0f, 0f, 0f)
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun createSafeRuntimeShader(source: String): RuntimeShader? =
    runCatching { RuntimeShader(source) }.getOrNull()

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun createSafeBackdropRenderEffect(shader: RuntimeShader): RenderEffect? =
    runCatching { RenderEffect.createRuntimeShaderEffect(shader, "content") }.getOrNull()

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal fun createSafeShaderBrush(shader: RuntimeShader): ShaderBrush? =
    runCatching { ShaderBrush(shader) }.getOrNull()

/**
 * Tracks initial press position non-destructively (on [PointerEventPass.Initial]) and drives
 * asymmetric liquid-drop swell springs (`HOVER_X`/`HOVER_Y` + `PRESS`) plus a normalized
 * light direction vector [onLightDir] for specular rim refraction.
 */
fun Modifier.liquidGlassInteractive(
    enabled: Boolean = true,
    swellAmount: Float = 0.032f,
    suppressSwell: Boolean = false,
    onLightDir: ((Offset) -> Unit)? = null
): Modifier = composed {
    if (!enabled) return@composed this
    val latestOnLightDir = androidx.compose.runtime.rememberUpdatedState(onLightDir)
    val latestSuppress = androidx.compose.runtime.rememberUpdatedState(suppressSwell)
    var pressed by remember { mutableStateOf(false) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    val activeSwell = pressed && !suppressSwell
    val scaleX by animateFloatAsState(
        targetValue = if (activeSwell) 1f + swellAmount else 1f,
        animationSpec = if (activeSwell) LiquidGlassPhysics.SwellXSpec else LiquidGlassPhysics.PressSpec,
        label = "lg-swell-x"
    )
    val scaleY by animateFloatAsState(
        targetValue = if (activeSwell) 1f + swellAmount * 1.18f else 1f,
        animationSpec = if (activeSwell) LiquidGlassPhysics.SwellYSpec else LiquidGlassPhysics.PressSpec,
        label = "lg-swell-y"
    )
    this
        .onSizeChanged { size = it }
        .pointerInput(enabled) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                pressed = true
                if (!latestSuppress.value) {
                    latestOnLightDir.value?.invoke(computeLightDir(down.position, size))
                }
                try {
                    while (true) {
                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                        val active = event.changes.firstOrNull { it.id == down.id && it.pressed } ?: break
                        // A scroll is no longer a press. Do not rebuild the material for every move.
                        if (active.isConsumed || (active.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    }
                } finally {
                    pressed = false
                    if (!latestSuppress.value) {
                        latestOnLightDir.value?.invoke(LiquidGlassPhysics.DefaultLightDir)
                    }
                }
            }
        }
        .graphicsLayer {
            this.scaleX = scaleX
            this.scaleY = scaleY
        }
}

internal fun computeLightDir(pos: Offset, size: IntSize): Offset {
    if (size.width <= 0 || size.height <= 0) return LiquidGlassPhysics.DefaultLightDir
    val cx = size.width * 0.5f
    val cy = size.height * 0.5f
    val dx = (pos.x - cx) / cx.coerceAtLeast(1f)
    val dy = (pos.y - cy) / cy.coerceAtLeast(1f)
    val len = hypot(dx, dy)
    return if (len > 0.08f) {
        Offset((dx / len).coerceIn(-1f, 1f), (dy / len).coerceIn(-1f, 1f))
    } else {
        LiquidGlassPhysics.DefaultLightDir
    }
}
