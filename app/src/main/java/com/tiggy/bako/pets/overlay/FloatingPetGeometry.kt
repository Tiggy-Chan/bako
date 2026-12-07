package com.tiggy.bako.pets.overlay

import org.json.JSONObject
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class FloatingVisibilityMode(val wire: String) {
    WhenActive("when_active"),
    Always("always");

    companion object {
        fun fromWire(raw: String?): FloatingVisibilityMode =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: WhenActive
    }
}

enum class FloatingEdgeSide(val wire: String) {
    Left("left"),
    Right("right");

    companion object {
        fun fromWire(raw: String?): FloatingEdgeSide =
            entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: Right
    }
}

data class FloatingPetConfig(
    val enabled: Boolean = false, // Opt-in: strictly OFF by default
    val visibilityMode: FloatingVisibilityMode = FloatingVisibilityMode.WhenActive,
    val edgeSide: FloatingEdgeSide = FloatingEdgeSide.Right,
    val yFraction: Float = 0.62f,
    val hiddenUntilMidnightMs: Long = 0L
) {
    fun isHiddenToday(nowMs: Long = System.currentTimeMillis()): Boolean = hiddenUntilMidnightMs > nowMs

    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("visibilityMode", visibilityMode.wire)
        put("edgeSide", edgeSide.wire)
        put("yFraction", yFraction.toDouble())
        put("hiddenUntilMidnightMs", hiddenUntilMidnightMs)
    }

    companion object {
        fun fromJson(raw: String?): FloatingPetConfig {
            if (raw.isNullOrBlank()) return FloatingPetConfig()
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: return FloatingPetConfig()
            return FloatingPetConfig(
                enabled = o.optBoolean("enabled", false),
                visibilityMode = FloatingVisibilityMode.fromWire(o.optString("visibilityMode")),
                edgeSide = FloatingEdgeSide.fromWire(o.optString("edgeSide")),
                yFraction = o.optDouble("yFraction", 0.62).toFloat().coerceIn(0.08f, 0.88f),
                hiddenUntilMidnightMs = o.optLong("hiddenUntilMidnightMs", 0L)
            )
        }
    }
}

data class SnapTarget(
    val side: FloatingEdgeSide,
    val snappedXPx: Int,
    val snappedYPx: Int,
    val yFraction: Float
)

data class RadialSlotOffset(
    val dxPx: Int,
    val dyPx: Int
)

data class RadialMenuLayout(
    val useCompactListFallback: Boolean,
    val opensTowardRight: Boolean,
    val slots: List<RadialSlotOffset>
)

/**
 * Pure-Kotlin geometry, edge-snap, half-wheel radial menu mirroring, and visibility state rules
 * for the system overlay floating companion pet.
 */
object FloatingPetGeometry {
    /**
     * Determines whether the floating overlay pet should be visible right now.
     * Automatically hides whenever Bako itself is in the foreground.
     */
    fun shouldShowFloatingPet(
        config: FloatingPetConfig,
        hasOverlayPermission: Boolean,
        appInForeground: Boolean,
        hasActiveWorkOrAlert: Boolean,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!config.enabled || !hasOverlayPermission) return false
        if (config.isHiddenToday(nowMs)) return false
        if (appInForeground) return false
        return when (config.visibilityMode) {
            FloatingVisibilityMode.Always -> true
            FloatingVisibilityMode.WhenActive -> hasActiveWorkOrAlert
        }
    }

    /** Snaps a dragged floating pet to the nearest horizontal screen edge and clamps vertical fraction. */
    fun snapToEdge(
        currentXPx: Int,
        currentYPx: Int,
        screenWidthPx: Int,
        screenHeightPx: Int,
        petSizePx: Int,
        edgeMarginPx: Int = 8
    ): SnapTarget {
        val centerX = currentXPx + petSizePx / 2
        val side = if (centerX < screenWidthPx / 2) FloatingEdgeSide.Left else FloatingEdgeSide.Right
        val targetX = if (side == FloatingEdgeSide.Left) {
            edgeMarginPx
        } else {
            (screenWidthPx - petSizePx - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        }
        val hardMaxY = (screenHeightPx - petSizePx).coerceAtLeast(0)
        val minY = (screenHeightPx * 0.08f).roundToInt().coerceIn(0, hardMaxY)
        val maxY = (screenHeightPx * 0.88f - petSizePx).roundToInt().coerceIn(minY, hardMaxY)
        val clampedY = currentYPx.coerceIn(minY, maxY)
        val yFraction = if (screenHeightPx > 0) (clampedY.toFloat() / screenHeightPx.toFloat()).coerceIn(0f, 1f) else 0.62f
        return SnapTarget(side = side, snappedXPx = targetX, snappedYPx = clampedY, yFraction = yFraction)
    }

    /**
     * Computes half-wheel radial menu item offsets mirrored away from the docked edge.
     * Automatically degrades to a clean vertical list on small/narrow screens (< 340dp).
     */
    fun computeRadialMenuLayout(
        dockedSide: FloatingEdgeSide,
        screenWidthDp: Float,
        screenHeightDp: Float,
        itemCount: Int,
        radiusPx: Int
    ): RadialMenuLayout {
        val opensRight = dockedSide == FloatingEdgeSide.Left
        val useList = screenWidthDp < 340f || screenHeightDp < 520f || itemCount > 5
        if (itemCount <= 0) {
            return RadialMenuLayout(useCompactListFallback = useList, opensTowardRight = opensRight, slots = emptyList())
        }
        if (useList) {
            val dir = if (opensRight) 1 else -1
            val slots = (0 until itemCount).map { idx ->
                RadialSlotOffset(dxPx = dir * (radiusPx / 2), dyPx = (idx - itemCount / 2) * (radiusPx / 2))
            }
            return RadialMenuLayout(useCompactListFallback = true, opensTowardRight = opensRight, slots = slots)
        }
        // Spread evenly across a 130-degree half-wheel arc facing inward (-65 deg .. +65 deg)
        val startDeg = -65.0
        val endDeg = 65.0
        val slots = (0 until itemCount).map { i ->
            val t = if (itemCount == 1) 0.5 else i.toDouble() / (itemCount - 1).toDouble()
            val angleRad = (startDeg + (endDeg - startDeg) * t) * PI / 180.0
            val dir = if (opensRight) 1.0 else -1.0
            val dx = (cos(angleRad) * radiusPx * dir).roundToInt()
            val dy = (sin(angleRad) * radiusPx).roundToInt()
            RadialSlotOffset(dxPx = dx, dyPx = dy)
        }
        return RadialMenuLayout(useCompactListFallback = false, opensTowardRight = opensRight, slots = slots)
    }

    /** Computes the next local midnight timestamp (00:00:00.000 tomorrow) for "Hide today". */
    fun nextLocalMidnightMs(
        nowMs: Long = System.currentTimeMillis(),
        timeZone: TimeZone = TimeZone.getDefault()
    ): Long {
        val cal = Calendar.getInstance(timeZone).apply {
            timeInMillis = nowMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_MONTH, 1)
        }
        return cal.timeInMillis
    }
}
