package com.revfox.internal.billing

import com.revfox.RevFoxOffer
import com.revfox.RevFoxOfferKind
import com.revfox.RevFoxOfferPaymentMode
import com.revfox.RevFoxPeriodUnit
import com.revfox.RevFoxProduct
import com.revfox.RevFoxProductKind
import com.revfox.RevFoxSubscriptionPeriod
import java.math.BigDecimal
import java.util.Currency
import java.util.Locale

/**
 * Offers carrying this tag are never applied or reported, for offers meant to
 * be granted some other way.
 */
internal const val IGNORED_OFFER_TAG = "revfox-ignore"

/**
 * One product per base plan for a subscription, keyed `productId:basePlanId`;
 * one for a one-time product. A base plan or product Play describes in a way
 * this SDK cannot is dropped; the rest are still sellable.
 */
internal fun StoreProductDetails.toPublic(consumableProductIds: Set<String>): List<RevFoxProduct> =
    when (type) {
        StoreProductType.INAPP -> listOfNotNull(oneTimeProduct(consumableProductIds))
        StoreProductType.SUBS -> subscriptionOffers
            .filter { it.offerId == null }
            .mapNotNull { basePlan(it) }
    }

private fun StoreProductDetails.oneTimeProduct(consumableProductIds: Set<String>): RevFoxProduct? {
    val offer = oneTimeOffer ?: return null
    return RevFoxProduct(
        id = productId,
        kind = if (productId in consumableProductIds) {
            RevFoxProductKind.CONSUMABLE
        } else {
            RevFoxProductKind.NON_CONSUMABLE
        },
        title = name,
        description = description,
        price = offer.price,
        displayPrice = offer.formattedPrice,
        currencyCode = offer.currencyCode,
        currencySymbol = currencySymbol(offer.currencyCode),
        subscriptionPeriod = null,
        subscriptionGroupId = null,
        isFamilyShareable = false,
        introductoryOffer = null,
        promotionalOffers = emptyList(),
    )
}

private fun StoreProductDetails.basePlan(base: StoreSubscriptionOffer): RevFoxProduct? {
    // The base plan's own price is its last phase.
    val recurring = base.phases.lastOrNull() ?: return null
    val offers = offersFor(base.basePlanId)
    return RevFoxProduct(
        id = "$productId:${base.basePlanId}",
        kind = if (recurring.recurrenceMode == StorePricingPhase.NON_RECURRING) {
            // A prepaid plan: bought for a period and topped up by hand.
            RevFoxProductKind.NON_RENEWABLE_SUBSCRIPTION
        } else {
            RevFoxProductKind.AUTO_RENEWABLE_SUBSCRIPTION
        },
        title = name,
        description = description,
        price = recurring.price,
        displayPrice = recurring.formattedPrice,
        currencyCode = recurring.currencyCode,
        currencySymbol = currencySymbol(recurring.currencyCode),
        subscriptionPeriod = parsePeriod(recurring.billingPeriod),
        subscriptionGroupId = productId,
        isFamilyShareable = false,
        introductoryOffer = offers.firstOrNull()?.toPublic(RevFoxOfferKind.INTRODUCTORY),
        promotionalOffers = offers.drop(1).mapNotNull { it.toPublic(RevFoxOfferKind.PROMOTIONAL) },
    )
}

/**
 * The offers Play says this customer is eligible for on [basePlanId], in Play's
 * order. Play only lists offers the customer can take, so the first is the one
 * a purchase applies by default.
 */
internal fun StoreProductDetails.offersFor(basePlanId: String): List<StoreSubscriptionOffer> =
    subscriptionOffers.filter {
        it.basePlanId == basePlanId &&
            it.offerId != null &&
            IGNORED_OFFER_TAG !in it.tags &&
            it.toPublic(RevFoxOfferKind.PROMOTIONAL) != null
    }

/** Described by its first phase; the phases after it lead back to the base price. */
internal fun StoreSubscriptionOffer.toPublic(kind: RevFoxOfferKind): RevFoxOffer? {
    if (phases.size < 2) return null
    val phase = phases.first()
    val period = parsePeriod(phase.billingPeriod) ?: return null
    val paymentMode = when {
        phase.priceMicros == 0L -> RevFoxOfferPaymentMode.FREE_TRIAL
        phase.recurrenceMode == StorePricingPhase.NON_RECURRING -> RevFoxOfferPaymentMode.PAY_UP_FRONT
        phase.recurrenceMode == StorePricingPhase.FINITE_RECURRING -> RevFoxOfferPaymentMode.PAY_AS_YOU_GO
        else -> return null
    }
    return RevFoxOffer(
        id = offerId,
        kind = kind,
        paymentMode = paymentMode,
        price = phase.price,
        displayPrice = phase.formattedPrice,
        period = period,
        periodCount = maxOf(1, phase.billingCycleCount),
    )
}

private val PERIOD = Regex("""^P(\d+)([DWMY])$""")

/** `P1W`, `P3M`, `P1Y` and the like. Compound periods are not used by Play. */
internal fun parsePeriod(iso: String): RevFoxSubscriptionPeriod? {
    val match = PERIOD.matchEntire(iso.uppercase()) ?: return null
    val (value, unit) = match.destructured
    return RevFoxSubscriptionPeriod(
        unit = when (unit) {
            "D" -> RevFoxPeriodUnit.DAY
            "W" -> RevFoxPeriodUnit.WEEK
            "M" -> RevFoxPeriodUnit.MONTH
            else -> RevFoxPeriodUnit.YEAR
        },
        value = value.toInt(),
    )
}

private val StorePricingPhase.price: BigDecimal
    get() = BigDecimal.valueOf(priceMicros, 6).stripTrailingZeros().let {
        // `10` rather than `1E+1`.
        if (it.scale() < 0) it.setScale(0) else it
    }

private fun currencySymbol(code: String): String? =
    runCatching { Currency.getInstance(code).getSymbol(Locale.getDefault()) }.getOrNull()
