package com.tiggy.bako.pets.overlay

import com.tiggy.bako.oem.OemBackgroundGuide
import com.tiggy.bako.oem.OemFamily
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class FloatingPetGeometryTest {

    @Test
    fun defaultConfigIsOptInDisabledAndRespectsForegroundAndVisibilityModes() {
        val defaultCfg = FloatingPetConfig()
        assertFalse("Floating pet must default to OFF", defaultCfg.enabled)
        assertEquals(FloatingVisibilityMode.WhenActive, defaultCfg.visibilityMode)

        val enabledWhenActive = defaultCfg.copy(enabled = true, visibilityMode = FloatingVisibilityMode.WhenActive)
        // Must auto-hide when Bako is in foreground
        assertFalse(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = enabledWhenActive,
                hasOverlayPermission = true,
                appInForeground = true,
                hasActiveWorkOrAlert = true
            )
        )
        // Must hide when backgrounded and idle in WhenActive mode
        assertFalse(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = enabledWhenActive,
                hasOverlayPermission = true,
                appInForeground = false,
                hasActiveWorkOrAlert = false
            )
        )
        // Must show when backgrounded and Wan2.2/YuE2/Agent/approval is active
        assertTrue(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = enabledWhenActive,
                hasOverlayPermission = true,
                appInForeground = false,
                hasActiveWorkOrAlert = true
            )
        )

        val alwaysMode = enabledWhenActive.copy(visibilityMode = FloatingVisibilityMode.Always)
        assertTrue(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = alwaysMode,
                hasOverlayPermission = true,
                appInForeground = false,
                hasActiveWorkOrAlert = false
            )
        )

        // Hide-today suppresses display until next midnight
        val now = 1_700_000_000_000L
        val nextMid = FloatingPetGeometry.nextLocalMidnightMs(now, TimeZone.getTimeZone("UTC"))
        assertTrue(nextMid > now)
        val hiddenToday = alwaysMode.copy(hiddenUntilMidnightMs = nextMid)
        assertFalse(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = hiddenToday,
                hasOverlayPermission = true,
                appInForeground = false,
                hasActiveWorkOrAlert = true,
                nowMs = now
            )
        )
        assertTrue(
            FloatingPetGeometry.shouldShowFloatingPet(
                config = hiddenToday,
                hasOverlayPermission = true,
                appInForeground = false,
                hasActiveWorkOrAlert = true,
                nowMs = nextMid + 1L
            )
        )
    }

    @Test
    fun edgeSnapPersistsNearestEdgeAndClampsVerticalBounds() {
        val leftSnap = FloatingPetGeometry.snapToEdge(
            currentXPx = 120,
            currentYPx = -50,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            petSizePx = 160,
            edgeMarginPx = 12
        )
        assertEquals(FloatingEdgeSide.Left, leftSnap.side)
        assertEquals(12, leftSnap.snappedXPx)
        assertTrue(leftSnap.yFraction in 0.08f..0.88f)

        val rightSnap = FloatingPetGeometry.snapToEdge(
            currentXPx = 800,
            currentYPx = 2600,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            petSizePx = 160,
            edgeMarginPx = 12
        )
        assertEquals(FloatingEdgeSide.Right, rightSnap.side)
        assertEquals(1080 - 160 - 12, rightSnap.snappedXPx)
        assertTrue(rightSnap.yFraction in 0.08f..0.88f)
    }

    @Test
    fun radialMenuMirrorsHorizontallyAndFallsBackToListOnSmallScreens() {
        val fromLeft = FloatingPetGeometry.computeRadialMenuLayout(
            dockedSide = FloatingEdgeSide.Left,
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            itemCount = 4,
            radiusPx = 240
        )
        assertFalse(fromLeft.useCompactListFallback)
        assertTrue(fromLeft.opensTowardRight)
        assertEquals(4, fromLeft.slots.size)
        assertTrue(fromLeft.slots.all { it.dxPx > 0 })

        val fromRight = FloatingPetGeometry.computeRadialMenuLayout(
            dockedSide = FloatingEdgeSide.Right,
            screenWidthDp = 412f,
            screenHeightDp = 915f,
            itemCount = 4,
            radiusPx = 240
        )
        assertFalse(fromRight.useCompactListFallback)
        assertFalse(fromRight.opensTowardRight)
        assertTrue(fromRight.slots.all { it.dxPx < 0 })

        val compact = FloatingPetGeometry.computeRadialMenuLayout(
            dockedSide = FloatingEdgeSide.Right,
            screenWidthDp = 310f,
            screenHeightDp = 640f,
            itemCount = 4,
            radiusPx = 240
        )
        assertTrue("Narrow screen must degrade to vertical list", compact.useCompactListFallback)
    }

    @Test
    fun oemRestrictedOverlayGuidanceCoversAllBrandFamilies() {
        for (family in OemFamily.entries) {
            val g = OemBackgroundGuide.overlayRestrictedGuidanceFor(family)
            assertTrue("${family.name} zh steps empty", g.steps(isZh = true).isNotEmpty())
            assertTrue("${family.name} en steps empty", g.steps(isZh = false).isNotEmpty())
        }
    }
}
