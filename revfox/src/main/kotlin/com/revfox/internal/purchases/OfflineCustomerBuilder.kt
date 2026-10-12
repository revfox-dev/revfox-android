package com.revfox.internal.purchases

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxOwnershipKind
import com.revfox.RevFoxPurchaseStatus
import com.revfox.RevFoxTransaction
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.storage.BenefitMapStore
import java.util.Date

/** Matches the value the backend reports for Play purchases. */
internal const val PLAY_STORE_DISPLAY = "PLAY_STORE"

/**
 * Describes the customer from what the device alone can prove.
 *
 * Play only hands out purchases it has charged for, so a purchase it reports
 * is real whether or not the backend has heard about it yet. When a purchase
 * cannot be reported, this is what the caller gets back instead of an error —
 * the alternative is telling someone who just paid that nothing happened.
 *
 * Only two things are genuinely known locally: which purchases Play counts as
 * owned, and what each product unlocks (from [BenefitMapStore]). Everything
 * else — expiry, renewal intent, grace periods, billing problems — is server
 * knowledge, so it is carried over from the last synced snapshot rather than
 * guessed at.
 */
internal class OfflineCustomerBuilder(private val benefitMap: BenefitMapStore) {

    fun build(
        customerId: String,
        isAnonymous: Boolean,
        environment: RevFoxEnvironment,
        cached: RevFoxCustomer?,
        owned: List<StorePurchase>,
        including: StorePurchase? = null,
    ): RevFoxCustomer {
        val byProductId = linkedMapOf<String, RevFoxPurchaseStatus>()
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

        val purchases = byProductId.values.sortedBy { it.purchasedAt }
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
        previous: RevFoxPurchaseStatus?,
        environment: RevFoxEnvironment,
    ): RevFoxPurchaseStatus {
        var benefits = benefitMap.benefits(productId)
        if (benefits.isEmpty()) {
            // Nothing learned about this product yet. A previously synced
            // snapshot is the better answer than claiming it grants nothing.
            benefits = previous?.benefits.orEmpty()
        }

        return RevFoxPurchaseStatus(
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
            ownership = RevFoxOwnershipKind.PURCHASED,
            purchasedAt = Date(purchase.purchaseTime),
            renewedAt = previous?.renewedAt,
            expiresAt = previous?.expiresAt,
            unsubscribedAt = previous?.unsubscribedAt,
            billingIssueDetectedAt = previous?.billingIssueDetectedAt,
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
internal fun StorePurchase.toLocalTransaction(
    customerId: String,
    environment: RevFoxEnvironment,
    benefits: List<String>,
): RevFoxTransaction {
    val id = orderId ?: shortHash(purchaseToken)
    return RevFoxTransaction(
        id = id,
        originalTransactionId = id.substringBeforeLast(".."),
        customerId = customerId,
        ownerId = customerId,
        accountId = obfuscatedAccountId,
        environment = environment.name,
        store = PLAY_STORE_DISPLAY,
        productId = productId,
        productDisplayName = null,
        country = null,
        purchasedAt = Date(purchaseTime),
        expiresAt = null,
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
