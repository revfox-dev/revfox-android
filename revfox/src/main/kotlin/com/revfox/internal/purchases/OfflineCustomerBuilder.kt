package com.revfox.internal.purchases

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxOwnedPurchase
import com.revfox.RevFoxPeriodType
import com.revfox.RevFoxPurchase
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.storage.BenefitMap

/** Matches the value the backend reports for Play purchases. */
internal const val PLAY_STORE_DISPLAY = "PLAY_STORE"

/** The Play page where customers manage their subscriptions, as the backend reports it. */
internal const val PLAY_SUBSCRIPTIONS_URL = "https://play.google.com/store/account/subscriptions"

/**
 * Describes the customer from what the device alone can prove.
 *
 * Play only hands out purchases it has charged for, so a purchase it reports
 * is real whether or not the backend has heard about it yet. When a purchase
 * cannot be reported, this is what the caller gets back instead of an error —
 * the alternative is telling someone who just paid that nothing happened.
 *
 * Only two things are genuinely known locally: which purchases Play counts as
 * owned, and what each product unlocks (from [BenefitMap]). Everything
 * else — expiry, renewal intent, grace periods, billing problems — is server
 * knowledge, so it is carried over from the last synced snapshot rather than
 * guessed at.
 */
internal class OfflineCustomerBuilder(private val benefitMap: BenefitMap) {

    fun build(
        customerId: String,
        isAnonymous: Boolean,
        environment: RevFoxEnvironment,
        cached: RevFoxCustomer?,
        owned: List<StorePurchase>,
        including: StorePurchase? = null,
    ): RevFoxCustomer {
        val byProductId = linkedMapOf<String, RevFoxOwnedPurchase>()
        cached?.purchases.orEmpty().forEach { byProductId[it.productId] = it }

        val local = owned.toMutableList()
        // A just-completed purchase may not be in the owned list yet, and it is
        // the one the caller cares about most.
        if (including != null && local.none { it.purchaseToken == including.purchaseToken }) {
            local += including
        }

        for (purchase in local) {
            val key = productKey(purchase, byProductId.keys)
            byProductId[key] = status(purchase, key, byProductId[key], environment)
        }

        val purchases = byProductId.values.sortedBy { it.purchasedAtMillis }
        val benefits = purchases.filter { it.isActive }.flatMap { it.benefits }.toSortedSet().toList()

        return RevFoxCustomer(
            id = customerId,
            isAnonymous = isAnonymous,
            benefits = benefits,
            purchases = purchases,
        )
    }

    /**
     * The backend keys a subscription as `productId:basePlanId`, but Play only
     * tells the device the product. A snapshot that already names a base plan
     * for it is the better key.
     */
    private fun productKey(purchase: StorePurchase, known: Set<String>): String {
        if (':' in purchase.productId) return purchase.productId
        return known.firstOrNull { it.startsWith("${purchase.productId}:") } ?: purchase.productId
    }

    private fun status(
        purchase: StorePurchase,
        productId: String,
        previous: RevFoxOwnedPurchase?,
        environment: RevFoxEnvironment,
    ): RevFoxOwnedPurchase {
        var benefits = benefitMap.benefits(productId)
        if (benefits.isEmpty()) {
            // Nothing learned about this product yet. A previously synced
            // snapshot is the better answer than claiming it grants nothing.
            benefits = previous?.benefits.orEmpty()
        }

        return RevFoxOwnedPurchase(
            id = purchase.transactionIds().first(),
            productId = productId,
            store = PLAY_STORE_DISPLAY,
            environment = environment,
            benefits = benefits,
            // Play lists owned purchases only, so being here means active.
            isActive = true,
            // Renewal intent, grace periods and billing state come from Play's
            // servers, not from the purchase in hand.
            willRenew = previous?.willRenew ?: purchase.isAutoRenewing,
            inGracePeriod = previous?.inGracePeriod ?: false,
            purchasedAtMillis = purchase.purchaseTime,
            renewedAtMillis = previous?.renewedAtMillis,
            expiresAtMillis = previous?.expiresAtMillis,
            unsubscribedAtMillis = previous?.unsubscribedAtMillis,
            billingIssueDetectedAtMillis = previous?.billingIssueDetectedAtMillis,
            gracePeriodExpiresAtMillis = previous?.gracePeriodExpiresAtMillis,
            // Play does not tell the device which offer phase a purchase is in.
            periodType = previous?.periodType ?: RevFoxPeriodType.NORMAL,
            managementUrl = previous?.managementUrl
                ?: PLAY_SUBSCRIPTIONS_URL.takeIf { purchase.isAutoRenewing || ':' in productId },
            // A change the backend reported is pending while the subscription is on the same plan.
            pendingProductId = previous?.pendingProductId?.takeIf { previous.productId == productId },
        )
    }
}

/**
 * Describes a purchase from the device alone, for the case where Play approved
 * a purchase the backend has not confirmed yet.
 *
 * The fields left empty are ones only the backend can fill: what the purchase
 * earned after commission and tax, which lifecycle event it represents, where
 * in a renewal chain it sits. They arrive on the next successful sync.
 */
internal fun StorePurchase.toLocalPurchase(
    customerId: String,
    environment: RevFoxEnvironment,
    benefits: List<String>,
): RevFoxPurchase {
    val id = orderId ?: shortHash(purchaseToken)
    return RevFoxPurchase(
        id = id,
        originalPurchaseId = id.substringBeforeLast(".."),
        customerId = customerId,
        ownerId = customerId,
        accountId = obfuscatedAccountId,
        environment = environment.name,
        store = PLAY_STORE_DISPLAY,
        productId = productId,
        productDisplayName = null,
        country = null,
        purchasedAtMillis = purchaseTime,
        expiresAtMillis = null,
        price = null,
        priceInPurchasedCurrency = null,
        amountPaid = null,
        currency = null,
        type = "UNKNOWN",
        renewalNumber = null,
        commissionPercentage = null,
        taxPercentage = null,
        benefits = benefits,
        purchaseToken = purchaseToken,
    )
}
