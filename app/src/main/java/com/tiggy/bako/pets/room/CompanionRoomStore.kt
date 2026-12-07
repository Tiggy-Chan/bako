package com.tiggy.bako.pets.room

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import kotlin.math.sqrt

enum class CompanionTouchZone { Head, Face, Body }

enum class CompanionReactionKind { Headpat, FacePoke, BodyTap, Dizzy, Shake, PropTea, PropCube }

data class CompanionMemoryItem(
    val id: String = UUID.randomUUID().toString(),
    val text: String,
    val createdAtMs: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("text", text)
        put("createdAtMs", createdAtMs)
    }

    companion object {
        fun fromJson(o: JSONObject?): CompanionMemoryItem? {
            if (o == null) return null
            val t = o.optString("text").trim()
            if (t.isEmpty()) return null
            return CompanionMemoryItem(
                id = o.optString("id").ifBlank { UUID.randomUUID().toString() },
                text = t.take(240),
                createdAtMs = o.optLong("createdAtMs", System.currentTimeMillis())
            )
        }
    }
}

data class CompanionAffinityLevel(
    val level: Int,
    val titleZh: String,
    val titleEn: String,
    val currentPoints: Int,
    val nextThreshold: Int
)

data class CompanionProfileData(
    val affinityPoints: Int = 0,
    val memories: List<CompanionMemoryItem> = emptyList()
) {
    fun affinityLevel(): CompanionAffinityLevel = when {
        affinityPoints < 20 -> CompanionAffinityLevel(1, "初识", "Acquainted", affinityPoints, 20)
        affinityPoints < 60 -> CompanionAffinityLevel(2, "熟悉", "Familiar", affinityPoints, 60)
        affinityPoints < 140 -> CompanionAffinityLevel(3, "默契", "In Sync", affinityPoints, 140)
        affinityPoints < 280 -> CompanionAffinityLevel(4, "信赖", "Trusted", affinityPoints, 280)
        else -> CompanionAffinityLevel(5, "挚友", "Close Companion", affinityPoints, 500)
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("affinityPoints", affinityPoints)
        put("memories", JSONArray().apply { memories.forEach { put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject?): CompanionProfileData {
            if (o == null) return CompanionProfileData()
            val arr = o.optJSONArray("memories")
            val list = buildList {
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        CompanionMemoryItem.fromJson(arr.optJSONObject(i))?.let(::add)
                    }
                }
            }
            return CompanionProfileData(
                affinityPoints = o.optInt("affinityPoints", 0).coerceAtLeast(0),
                memories = list.take(40)
            )
        }
    }
}

/**
 * Pure-Kotlin zero-token touch hit-zone resolver, 3-tap dizzy detector, and accelerometer shake detector.
 */
class CompanionInteractionEngine(
    private val dizzyWindowMs: Long = 1_400L,
    private val shakeCooldownMs: Long = 2_200L
) {
    private val recentTapTimes = ArrayDeque<Long>()
    private var lastShakeAtMs: Long = Long.MIN_VALUE / 4

    fun classifyTouchZone(normalizedY: Float): CompanionTouchZone {
        val y = normalizedY.coerceIn(0f, 1f)
        return when {
            y < 0.24f -> CompanionTouchZone.Head
            y < 0.44f -> CompanionTouchZone.Face
            else -> CompanionTouchZone.Body
        }
    }

    fun onPortraitTap(normalizedY: Float, nowMs: Long = System.currentTimeMillis()): CompanionReactionKind {
        while (recentTapTimes.isNotEmpty() && nowMs - recentTapTimes.first() > dizzyWindowMs) {
            recentTapTimes.removeFirst()
        }
        recentTapTimes.addLast(nowMs)
        if (recentTapTimes.size >= 3) {
            recentTapTimes.clear()
            return CompanionReactionKind.Dizzy
        }
        return when (classifyTouchZone(normalizedY)) {
            CompanionTouchZone.Head -> CompanionReactionKind.Headpat
            CompanionTouchZone.Face -> CompanionReactionKind.FacePoke
            CompanionTouchZone.Body -> CompanionReactionKind.BodyTap
        }
    }

    /**
     * Evaluates raw accelerometer vector `(ax, ay, az)` in m/s² against Earth gravity (9.81 m/s²).
     * Returns true once per cooldown window when a clear shake gesture is detected.
     */
    fun onAccelerometerSample(
        ax: Float,
        ay: Float,
        az: Float,
        nowMs: Long = System.currentTimeMillis(),
        thresholdMs2: Float = 13.5f
    ): Boolean {
        val mag = sqrt(ax * ax + ay * ay + az * az)
        val deltaFromGravity = kotlin.math.abs(mag - 9.81f)
        if (deltaFromGravity >= thresholdMs2 && nowMs - lastShakeAtMs >= shakeCooldownMs) {
            lastShakeAtMs = nowMs
            return true
        }
        return false
    }
}

/**
 * Local per-character affinity and editable memory store ("她记得的事").
 * 100% on-device SharedPreferences persistence — zero cloud sync.
 */
object CompanionRoomStore {
    private const val PREFS_NAME = "bako_companion_room_v1"
    private const val KEY_PROFILES = "profiles_json"
    private const val MAX_MEMORIES_PER_PET = 40

    private val _profiles = MutableStateFlow<Map<String, CompanionProfileData>>(emptyMap())
    val profiles: StateFlow<Map<String, CompanionProfileData>> = _profiles.asStateFlow()

    @Volatile private var initialized = false

    fun ensureInitialized(context: Context) {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val raw = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(KEY_PROFILES, null)
                    _profiles.value = parseAll(raw)
                    initialized = true
                }
            }
        }
    }

    fun profileFor(petId: String): CompanionProfileData = _profiles.value[petId] ?: CompanionProfileData()

    fun addAffinity(context: Context, petId: String, delta: Int) {
        if (delta <= 0) return
        ensureInitialized(context)
        mutateProfile(context, petId) { cur ->
            val nextPoints = (cur.affinityPoints.toLong() + delta.toLong()).coerceIn(0L, 9_999L).toInt()
            cur.copy(affinityPoints = nextPoints)
        }
    }

    fun addMemory(context: Context, petId: String, text: String) {
        val clean = text.trim().take(240)
        if (clean.isEmpty()) return
        ensureInitialized(context)
        mutateProfile(context, petId) { cur ->
            val next = (listOf(CompanionMemoryItem(text = clean)) + cur.memories).take(MAX_MEMORIES_PER_PET)
            cur.copy(memories = next)
        }
    }

    fun updateMemory(context: Context, petId: String, memoryId: String, newText: String) {
        val clean = newText.trim().take(240)
        if (clean.isEmpty()) return
        ensureInitialized(context)
        mutateProfile(context, petId) { cur ->
            cur.copy(memories = cur.memories.map { if (it.id == memoryId) it.copy(text = clean) else it })
        }
    }

    fun deleteMemory(context: Context, petId: String, memoryId: String) {
        ensureInitialized(context)
        mutateProfile(context, petId) { cur ->
            cur.copy(memories = cur.memories.filterNot { it.id == memoryId })
        }
    }

    /** Formats editable local memories into a compact system-prompt appendix for the active companion. */
    fun formatMemoryPromptBlock(petId: String): String {
        val list = profileFor(petId).memories
        if (list.isEmpty()) return ""
        val lines = list.take(12).joinToString("\n") { "- ${it.text}" }
        return "\n\n[User Facts Remembered Locally]\n$lines"
    }

    private fun mutateProfile(context: Context, petId: String, transform: (CompanionProfileData) -> CompanionProfileData) {
        var snapshot: Map<String, CompanionProfileData> = emptyMap()
        _profiles.update { map ->
            val cur = map[petId] ?: CompanionProfileData()
            val updated = map + (petId to transform(cur))
            snapshot = updated
            updated
        }
        val obj = JSONObject()
        snapshot.forEach { (k, v) -> obj.put(k, v.toJson()) }
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_PROFILES, obj.toString()).apply()
    }

    private fun parseAll(raw: String?): Map<String, CompanionProfileData> {
        if (raw.isNullOrBlank()) return emptyMap()
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return emptyMap()
        val out = mutableMapOf<String, CompanionProfileData>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            out[k] = CompanionProfileData.fromJson(obj.optJSONObject(k))
        }
        return out
    }
}
