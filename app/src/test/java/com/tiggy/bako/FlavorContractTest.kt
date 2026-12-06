package com.tiggy.bako

import com.tiggy.bako.billing.BillingAvailability
import com.tiggy.bako.billing.BillingRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FlavorContractTest {

    @Test
    fun buildConfigAndBillingContractMatchActiveDistributionChannel() {
        val snapshot = BillingRegistry.active.currentSnapshot()
        assertEquals(BuildConfig.DISTRIBUTION_CHANNEL, snapshot.channel)
        assertFalse(snapshot.hasActiveEntitlement)

        when (BuildConfig.DISTRIBUTION_CHANNEL) {
            "community" -> {
                assertTrue(BuildConfig.ENABLE_DONATION_QR)
                assertTrue(BuildConfig.ENABLE_SELF_UPDATER)
                assertTrue(BuildConfig.ENABLE_HEXAGON_NPU)
                assertFalse(BuildConfig.ENABLE_PLAY_BILLING_CONTRACT)
                assertEquals(BillingAvailability.NotApplicableCommunity, snapshot.availability)
                assertFalse(BillingRegistry.active.supportsStoreBilling())
            }
            "playStore" -> {
                assertFalse(BuildConfig.ENABLE_DONATION_QR)
                assertFalse(BuildConfig.ENABLE_SELF_UPDATER)
                assertFalse(BuildConfig.ENABLE_HEXAGON_NPU)
                assertTrue(BuildConfig.ENABLE_PLAY_BILLING_CONTRACT)
                assertEquals(BillingAvailability.PendingPlayBillingIntegration, snapshot.availability)
                assertTrue(BillingRegistry.active.supportsStoreBilling())
            }
            else -> throw AssertionError("Unexpected distribution channel: ${BuildConfig.DISTRIBUTION_CHANNEL}")
        }
    }
}
