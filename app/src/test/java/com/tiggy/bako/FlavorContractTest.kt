package com.tiggy.bako

import com.tiggy.bako.billing.BillingAvailability
import com.tiggy.bako.billing.BillingRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FlavorContractTest {
    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").canonicalFile
        repeat(4) {
            if (File(dir, "LICENSE").isFile && File(dir, "app/src/main").isDirectory) return dir
            dir = dir.parentFile ?: return dir
        }
        return dir
    }

    @Test
    fun buildConfigAndBillingContractMatchActiveDistributionChannel() {
        val snapshot = BillingRegistry.active.currentSnapshot()
        assertEquals(BuildConfig.DISTRIBUTION_CHANNEL, snapshot.channel)
        assertFalse(snapshot.hasActiveEntitlement)

        when (BuildConfig.DISTRIBUTION_CHANNEL) {
            "community" -> {
                assertFalse(BuildConfig.ENABLE_DONATION_QR)
                assertTrue(BuildConfig.ENABLE_SELF_UPDATER)
                assertTrue(BuildConfig.ENABLE_HEXAGON_NPU)
                assertTrue(BuildConfig.ENABLE_COMMUNITY_PETS)
                assertTrue(BuildConfig.ENABLE_GUI_AUTOMATION)
                assertFalse(BuildConfig.ENABLE_PLAY_BILLING_CONTRACT)
                assertEquals(BillingAvailability.NotApplicableCommunity, snapshot.availability)
                assertFalse(BillingRegistry.active.supportsStoreBilling())
            }
            "playStore" -> {
                assertFalse(BuildConfig.ENABLE_DONATION_QR)
                assertFalse(BuildConfig.ENABLE_SELF_UPDATER)
                assertFalse(BuildConfig.ENABLE_HEXAGON_NPU)
                assertFalse(BuildConfig.ENABLE_COMMUNITY_PETS)
                assertFalse(BuildConfig.ENABLE_GUI_AUTOMATION)
                assertTrue(BuildConfig.ENABLE_PLAY_BILLING_CONTRACT)
                assertEquals(BillingAvailability.PendingPlayBillingIntegration, snapshot.availability)
                assertTrue(BillingRegistry.active.supportsStoreBilling())
            }
            else -> throw AssertionError("Unexpected distribution channel: ${BuildConfig.DISTRIBUTION_CHANNEL}")
        }
    }

    @Test
    fun mainAndPlayStoreAssetTreesContainZeroThirdPartyCommunityAiGirls() {
        val root = repoRoot()
        val mainPets = File(root, "app/src/main/assets/pets").listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(listOf("bako-chan"), mainPets)
        val playStorePetsDir = File(root, "app/src/playStore/assets/pets")
        assertFalse("playStore source set must never bundle third-party NC AI-girls", playStorePetsDir.exists())
        val communityPets = File(root, "app/src/community/assets/pets").listFiles()?.map { it.name }?.sorted().orEmpty()
        assertTrue(
            "community flavor should bundle curated AI-girls",
            communityPets.containsAll(listOf("gemini-chan", "deepseek-chan", "claude-chan", "gpt-chan", "kimi-chan", "glm-chan", "minimax-chan", "qwen-chan", "jev-chan"))
        )
    }
}
