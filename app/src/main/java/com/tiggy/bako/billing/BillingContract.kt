package com.tiggy.bako.billing

import com.tiggy.bako.BuildConfig

/**
 * Clean distribution & commercial billing contract reserved for the Google Play Store flavor.
 *
 * Notice: No fake checkout flow or simulated purchase state is implemented here. When Play Store
 * monetization is activated, swap [BillingRegistry.active] with a Google Play Billing Library
 * implementation while keeping all core offline features functional.
 */
enum class BillingAvailability {
    NotApplicableCommunity,
    PendingPlayBillingIntegration,
    Ready
}

data class BillingEntitlementSnapshot(
    val channel: String,
    val availability: BillingAvailability,
    val hasActiveEntitlement: Boolean = false,
    val activeSku: String? = null
)

interface BillingClientContract {
    fun currentSnapshot(): BillingEntitlementSnapshot
    fun supportsStoreBilling(): Boolean
}

object NoOpBillingContract : BillingClientContract {
    override fun currentSnapshot(): BillingEntitlementSnapshot {
        val avail = if (BuildConfig.ENABLE_PLAY_BILLING_CONTRACT) {
            BillingAvailability.PendingPlayBillingIntegration
        } else {
            BillingAvailability.NotApplicableCommunity
        }
        return BillingEntitlementSnapshot(
            channel = BuildConfig.DISTRIBUTION_CHANNEL,
            availability = avail,
            hasActiveEntitlement = false,
            activeSku = null
        )
    }

    override fun supportsStoreBilling(): Boolean = BuildConfig.ENABLE_PLAY_BILLING_CONTRACT
}

object BillingRegistry {
    @Volatile
    var active: BillingClientContract = NoOpBillingContract
}
