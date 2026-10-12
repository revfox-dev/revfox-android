package com.revfox.internal.networking

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxOwnershipKind
import com.revfox.RevFoxPurchaseStatus
import com.revfox.RevFoxTransaction
import java.util.Date

internal fun CustomerResponse.toPublic(isAnonymous: Boolean): RevFoxCustomer = RevFoxCustomer(
    id = customerId,
    isAnonymous = isAnonymous,
    benefits = benefits.orEmpty(),
    purchases = purchases.orEmpty().map { it.toPublic() },
)

internal fun PurchaseResponse.customer(isAnonymous: Boolean): RevFoxCustomer = RevFoxCustomer(
    id = customerId,
    isAnonymous = isAnonymous,
    benefits = benefits.orEmpty(),
    purchases = purchases.orEmpty().map { it.toPublic() },
)

internal fun PurchaseStatusResponse.toPublic(): RevFoxPurchaseStatus = RevFoxPurchaseStatus(
    id = id,
    productId = productId,
    store = store,
    // A response that omits it predates the field; an unqualified entitlement
    // has always meant production.
    environment = RevFoxEnvironment.fromBackend(environment) ?: RevFoxEnvironment.PRODUCTION,
    benefits = benefits.orEmpty(),
    isActive = isActive,
    willRenew = willRenew,
    inGracePeriod = inGracePeriod,
    ownership = if (ownership.equals("FAMILY_SHARED", ignoreCase = true)) {
        RevFoxOwnershipKind.FAMILY_SHARED
    } else {
        RevFoxOwnershipKind.PURCHASED
    },
    purchasedAt = Date(purchasedAtMs ?: 0),
    renewedAt = renewedAtMs?.let(::Date),
    expiresAt = expiresAtMs?.let(::Date),
    unsubscribedAt = unsubscribedAtMs?.let(::Date),
    billingIssueDetectedAt = billingIssueDetectedAtMs?.let(::Date),
)

internal fun TransactionResponse.toPublic(purchaseToken: String): RevFoxTransaction = RevFoxTransaction(
    id = id,
    originalTransactionId = originalTransactionId.ifEmpty { id },
    customerId = customerId,
    ownerId = ownerId.ifEmpty { customerId },
    accountId = accountId,
    environment = environment,
    store = store,
    productId = productId,
    productDisplayName = productDisplayName,
    country = country,
    purchasedAt = Date(purchasedAtMs),
    // The backend writes 0 for a purchase that never expires.
    expiresAt = expiresAtMs?.takeIf { it > 0 }?.let(::Date),
    price = price,
    priceInPurchasedCurrency = priceInPurchasedCurrency,
    amountPaid = amountPaid,
    currency = currency,
    type = type,
    renewalNumber = renewalNumber,
    commissionPercentage = commissionPercentage,
    taxPercentage = taxPercentage,
    benefits = benefits.orEmpty(),
    purchaseToken = purchaseToken,
)
