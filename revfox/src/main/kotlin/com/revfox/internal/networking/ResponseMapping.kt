package com.revfox.internal.networking

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxEnvironment
import com.revfox.RevFoxOwnedPurchase
import com.revfox.RevFoxPeriodType
import com.revfox.RevFoxPurchase
import java.math.BigDecimal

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

internal fun PurchaseStatusResponse.toPublic(): RevFoxOwnedPurchase = RevFoxOwnedPurchase(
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
    purchasedAtMillis = purchasedAtMs ?: 0,
    renewedAtMillis = renewedAtMs,
    expiresAtMillis = expiresAtMs,
    unsubscribedAtMillis = unsubscribedAtMs,
    billingIssueDetectedAtMillis = billingIssueDetectedAtMs,
    gracePeriodExpiresAtMillis = gracePeriodExpiresAtMs,
    periodType = RevFoxPeriodType.fromBackend(periodType),
    managementUrl = managementUrl,
    pendingProductId = pendingProductId,
)

internal fun TransactionResponse.toPublic(purchaseToken: String): RevFoxPurchase = RevFoxPurchase(
    id = id,
    originalPurchaseId = originalTransactionId.ifEmpty { id },
    customerId = customerId,
    ownerId = ownerId.ifEmpty { customerId },
    accountId = accountId,
    environment = environment,
    store = store,
    productId = productId,
    productDisplayName = productDisplayName,
    country = country,
    purchasedAtMillis = purchasedAtMs,
    // The backend writes 0 for a purchase that never expires.
    expiresAtMillis = expiresAtMs?.takeIf { it > 0 },
    price = price?.let(BigDecimal::valueOf),
    priceInPurchasedCurrency = priceInPurchasedCurrency?.let(BigDecimal::valueOf),
    amountPaid = amountPaid?.let(BigDecimal::valueOf),
    currency = currency,
    type = type,
    renewalNumber = renewalNumber,
    commissionPercentage = commissionPercentage?.let(BigDecimal::valueOf),
    taxPercentage = taxPercentage?.let(BigDecimal::valueOf),
    benefits = benefits.orEmpty(),
    purchaseToken = purchaseToken,
)
