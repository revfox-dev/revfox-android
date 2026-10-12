package com.revfox

import java.util.Date

public data class RevFoxTransaction(
    val id: String,
    val originalTransactionId: String,
    val customerId: String,
    val ownerId: String,
    val accountId: String?,
    val environment: String,
    val store: String,
    val productId: String,
    val productDisplayName: String?,
    val country: String?,
    val purchasedAt: Date,
    val expiresAt: Date?,
    val price: Double?,
    val priceInPurchasedCurrency: Double?,
    val amountPaid: Double?,
    val currency: String?,
    val type: String,
    val renewalNumber: Int?,
    val commissionPercentage: Double?,
    val taxPercentage: Double?,
    val benefits: List<String>,
    /** The Play purchase token the backend verified. */
    val purchaseToken: String,
)
