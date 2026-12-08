package com.tiggy.bako.pets.room

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompanionInteractionEngineTest {

    @Test
    fun touchZonesAndThreeTapDizzyTriggerAccurately() {
        val engine = CompanionInteractionEngine(dizzyWindowMs = 1_400L)
        assertEquals(CompanionTouchZone.Head, engine.classifyTouchZone(0.10f))
        assertEquals(CompanionTouchZone.Face, engine.classifyTouchZone(0.32f))
        assertEquals(CompanionTouchZone.Body, engine.classifyTouchZone(0.75f))

        // Spaced-out taps produce zone reactions
        assertEquals(CompanionReactionKind.Headpat, engine.onPortraitTap(0.12f, nowMs = 1_000L))
        assertEquals(CompanionReactionKind.FacePoke, engine.onPortraitTap(0.30f, nowMs = 3_000L))
        assertEquals(CompanionReactionKind.BodyTap, engine.onPortraitTap(0.65f, nowMs = 5_000L))

        // Three rapid taps within window trigger Dizzy
        assertEquals(CompanionReactionKind.Headpat, engine.onPortraitTap(0.12f, nowMs = 10_000L))
        assertEquals(CompanionReactionKind.FacePoke, engine.onPortraitTap(0.30f, nowMs = 10_300L))
        assertEquals(CompanionReactionKind.Dizzy, engine.onPortraitTap(0.30f, nowMs = 10_600L))
    }

    @Test
    fun accelerometerShakeTriggersWithCooldownAndIgnoresRestingGravity() {
        val engine = CompanionInteractionEngine(shakeCooldownMs = 2_000L)
        // Phone resting on table (~9.81 m/s^2) must NOT trigger shake
        assertFalse(engine.onAccelerometerSample(0f, 0f, 9.81f, nowMs = 1_000L))
        assertFalse(engine.onAccelerometerSample(1.0f, 0.5f, 10.2f, nowMs = 1_200L))

        // Strong shake triggers once, then respects cooldown
        assertTrue(engine.onAccelerometerSample(18f, 15f, 9.81f, nowMs = 2_000L))
        assertFalse(engine.onAccelerometerSample(19f, 16f, 9.81f, nowMs = 3_000L))
        assertTrue(engine.onAccelerometerSample(20f, 14f, 9.81f, nowMs = 4_500L))
    }

    @Test
    fun profileAffinityLevelsAndMemorySerializationRoundTrip() {
        val profile = CompanionProfileData(
            affinityPoints = 72,
            memories = listOf(
                CompanionMemoryItem("m1", "喜欢深烘焙美式咖啡", 1000L),
                CompanionMemoryItem("m2", "平时主攻 Kotlin 与 C++17", 2000L)
            )
        )
        val lvl = profile.affinityLevel()
        assertEquals(3, lvl.level)
        assertEquals("默契", lvl.titleZh)

        val restored = CompanionProfileData.fromJson(profile.toJson())
        assertEquals(72, restored.affinityPoints)
        assertEquals(2, restored.memories.size)
        assertEquals("喜欢深烘焙美式咖啡", restored.memories[0].text)
    }
}
