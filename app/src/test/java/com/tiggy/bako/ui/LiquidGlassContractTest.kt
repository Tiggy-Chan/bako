package com.tiggy.bako.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class LiquidGlassContractTest {

    private fun relativeLuminance(c: Color): Double {
        fun ch(v: Float): Double {
            val d = v.toDouble()
            return if (d <= 0.03928) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val hi = max(relativeLuminance(a), relativeLuminance(b))
        val lo = min(relativeLuminance(a), relativeLuminance(b))
        return (hi + 0.05) / (lo + 0.05)
    }

    private fun hueAndSaturation(c: Color): Pair<Float, Float> {
        val mx = max(c.red, max(c.green, c.blue))
        val mn = min(c.red, min(c.green, c.blue))
        val d = mx - mn
        val sat = if (mx == 0f) 0f else d / mx
        val hue = when {
            d == 0f -> 0f
            mx == c.red -> 60f * (((c.green - c.blue) / d + 6f) % 6f)
            mx == c.green -> 60f * ((c.blue - c.red) / d + 2f)
            else -> 60f * ((c.red - c.green) / d + 4f)
        }
        return hue to sat
    }

    @Test
    fun originalPalettes_preserveExactIdentityAndMeetWcagContrast() {
        assertEquals(Color(0xFFECEEF3), LightPalette.background)
        assertEquals(Color(0xFF3A6FE0), LightPalette.accent)
        assertEquals(Color(0xFF0F1115), DarkPalette.background)
        assertEquals(Color(0xFF7AA2FF), DarkPalette.accent)
        val lumSep = relativeLuminance(LightPalette.surface) - relativeLuminance(LightPalette.background)
        assertTrue("Light mode surface must stand off mist background (lumSep=$lumSep >= 0.08)", lumSep >= 0.08)

        for (palette in listOf(LightPalette, DarkPalette)) {
            assertTrue("ink/background >= 4.5", contrastRatio(palette.ink, palette.background) >= 4.5)
            assertTrue("ink/surface >= 4.5", contrastRatio(palette.ink, palette.surface) >= 4.5)
            assertTrue("ink/glassFallback >= 4.5", contrastRatio(palette.ink, palette.glassFallback) >= 4.5)
            assertTrue("onAccent/accent >= 4.5", contrastRatio(palette.onAccent, palette.accent) >= 4.5)
            val (hue, sat) = hueAndSaturation(palette.accent)
            assertFalse("accent must not drift into neon purple/magenta", sat > 0.35f && hue in 255f..325f)
        }
    }

    @Test
    fun agslShaders_haveRequiredUniformsBalancedBracesAndPixelClamp() {
        for ((name, src) in listOf(
            "backdrop" to LIQUID_GLASS_BACKDROP_AGSL,
            "surface" to LIQUID_GLASS_SURFACE_AGSL
        )) {
            assertTrue("$name missing AGSL main", src.contains("half4 main(float2 fragCoord)"))
            assertFalse("$name must not use GLSL void main()", src.contains("void main()"))
            assertFalse("$name must not use gl_FragCoord", src.contains("gl_FragCoord"))
            assertFalse("$name must avoid pow() for Adreno NaN safety", src.contains("pow("))
            assertEquals("$name unbalanced braces", src.count { it == '{' }, src.count { it == '}' })
            for (u in listOf("uSize", "uRadius", "uBevel", "uLightDir", "uDark", "uShine", "uSheen", "uHairline", "uAlertRim")) {
                assertTrue("$name missing uniform $u", src.contains("uniform ") && src.contains(u))
            }
        }
        assertTrue("backdrop must declare content shader", LIQUID_GLASS_BACKDROP_AGSL.contains("uniform shader content;"))
        assertTrue("backdrop must clamp pixel samples", LIQUID_GLASS_BACKDROP_AGSL.contains("clamp("))
        assertTrue("backdrop must preserve source alpha", LIQUID_GLASS_BACKDROP_AGSL.contains("srcA"))
        assertTrue("surface must declare uMode", LIQUID_GLASS_SURFACE_AGSL.contains("uniform float uMode;"))
        assertTrue("light soft accent pill ink >= 4.5", contrastRatio(liquidGlassAccentInk(LightPalette), LightPalette.accentSoft) >= 4.5)
        assertTrue("dark soft accent pill ink >= 4.5", contrastRatio(liquidGlassAccentInk(DarkPalette), DarkPalette.accentSoft) >= 4.5)
        assertTrue("light destructive pill ink >= 4.5", contrastRatio(liquidGlassDangerInk(LightPalette), Color(0xFFF6DFE2)) >= 4.5)
    }

    @Test
    fun opticsSpecs_stayWithinPhysicallyValidBounds() {
        for (kind in GlassSurfaceKind.entries) {
            for (dark in listOf(false, true)) {
                val s = LiquidGlassPhysics.specFor(kind, dark)
                assertTrue(s.lift in 0f..1f)
                assertTrue(s.gain in 0f..1.5f)
                assertTrue(s.saturation in 0.5f..2.0f)
                assertTrue(s.bevelRatio in 0.05f..0.6f)
                assertTrue(s.dispersion in 0f..0.5f)
                assertTrue(s.shine in 0f..1f)
                assertTrue(s.hairline in 0f..1f)
            }
        }
    }
}
