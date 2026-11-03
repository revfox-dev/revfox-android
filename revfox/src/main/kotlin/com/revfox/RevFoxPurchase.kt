package com.revfox

import java.math.BigDecimal

/**
 * A purchase as the backend recorded it.
 *
 * Amounts are [BigDecimal]s and times are epoch milliseconds. A field the
 * device could not know is `null` until the next successful sync.
 */
public data class RevFoxPurchase(
    val id: String,
    val originalPurchaseId: String,
    val customerId: String,
    val ownerId: String,
    val accountId: String?,
    val environment: String,
    val store: String,
    val productId: String,
    val productDisplayName: String?,
    val country: String?,
    val purchasedAtMillis: Long,
    /** `null` when the purchase never expires. */
    val expiresAtMillis: Long?,
    val price: BigDecimal?,
    val priceInPurchasedCurrency: BigDecimal?,
    val amountPaid: BigDecimal?,
    val currency: String?,
    val type: String,
    val renewalNumber: Int?,
    val commissionPercentage: BigDecimal?,
    val taxPercentage: BigDecimal?,
    val benefits: List<String>,
    /** The Play purchase token the backend verified. */
    val purchaseToken: String,
)
