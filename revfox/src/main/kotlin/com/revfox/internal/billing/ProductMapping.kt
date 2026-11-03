package com.revfox.internal.billing

import com.revfox.RevFoxBasePlan
import com.revfox.RevFoxOffer
import com.revfox.RevFoxPeriod
import com.revfox.RevFoxPeriodUnit
import com.revfox.RevFoxPrice
import com.revfox.RevFoxPricingPhase
import com.revfox.RevFoxProduct
import com.revfox.RevFoxRecurrence
import java.math.BigDecimal

/**
 * Offers carrying this tag are never applied or reported, for offers meant to
 * be granted some other way.
 */
internal const val IGNORED_OFFER_TAG = "revfox-ignore"

/**
 * `null` when Play describes the product in a way this SDK cannot, or a
 * subscription has no base plan it can.
 */
internal fun StoreProductDetails.toPublic(consumableProductIds: Set<String>): RevFoxProduct? =
    when (type) {
        StoreProductType.INAPP -> oneTimeOffer?.let { offer ->
            RevFoxProduct.OneTime(
                id = productId,
                title = name,
                description = description,
                price = offer.price,
                isConsumable = productId in consumableProductIds,
                packageId = null,
            )
        }
        StoreProductType.SUBS -> subscriptionOffers
            .filter { it.offerId == null }
            .mapNotNull { basePlan(it) }
            .takeIf { it.isNotEmpty() }
            ?.let { basePlans ->
                RevFoxProduct.Subscription(
                    id = productId,
                    title = name,
                    description = description,
                    basePlans = basePlans,
                    packageId = null,
                )
            }
    }

private fun StoreProductDetails.basePlan(base: StoreSubscriptionOffer): RevFoxBasePlan? {
    // The base plan's own price is its last phase.
    val recurring = base.phases.lastOrNull() ?: return null
    return RevFoxBasePlan(
        productId = productId,
        id = base.basePlanId,
        price = recurring.price,
        billingPeriod = parsePeriod(recurring.billingPeriod) ?: return null,
        isPrepaid = recurring.recurrenceMode == StorePricingPhase.NON_RECURRING,
        offers = offersFor(base.basePlanId).mapNotNull { it.toPublic() },
        packageId = null,
    )
}

/**
 * The offers Play says this customer is eligible for on [basePlanId], in Play's
 * order. Play only lists offers the customer can take.
 */
internal fun StoreProductDetails.offersFor(basePlanId: String): List<StoreSubscriptionOffer> =
    subscriptionOffers.filter { it.basePlanId == basePlanId && it.toPublic() != null }

/** What a purchase of [basePlanId] applies when the app names no offer. */
internal fun StoreProductDetails.defaultOfferFor(basePlanId: String): StoreSubscriptionOffer? {
    val offers = offersFor(basePlanId)
    val best = offers.mapNotNull { it.toPublic() }.best() ?: return null
    return offers.first { it.offerId == best.id }
}

/**
 * The longest free time wins; among equal free time, the lowest cost before
 * the base price. A tie keeps Play's order, which has no meaning of its own.
 */
internal fun List<RevFoxOffer>.best(): RevFoxOffer? =
    sortedWith(compareByDescending<RevFoxOffer> { it.freeDays() }.thenBy { it.introCost() }).firstOrNull()

private fun RevFoxOffer.introPhases() = phases.dropLast(1)

private fun RevFoxOffer.freeDays(): Int =
    introPhases().filter { it.price.amount.signum() == 0 }.sumOf { it.billingPeriod.days() * it.cycles() }

private fun RevFoxOffer.introCost(): BigDecimal =
    introPhases().fold(BigDecimal.ZERO) { sum, phase -> sum + phase.price.amount * phase.cycles().toBigDecimal() }

private fun RevFoxPricingPhase.cycles() = cycleCount.coerceAtLeast(1)

private fun RevFoxPeriod.days(): Int = count * when (unit) {
    RevFoxPeriodUnit.DAY -> 1
    RevFoxPeriodUnit.WEEK -> 7
    RevFoxPeriodUnit.MONTH -> 30
    RevFoxPeriodUnit.YEAR -> 365
}

/**
 * `null` for the base plan itself and for offers RevFox does not apply: ones
 * tagged [IGNORED_OFFER_TAG], and ones whose first phase is not a free,
 * limited or one-off introduction leading back to the base price.
 */
private fun StoreSubscriptionOffer.toPublic(): RevFoxOffer? {
    val id = offerId ?: return null
    if (IGNORED_OFFER_TAG in tags || phases.size < 2) return null
    val first = phases.first()
    val introduces = first.priceMicros == 0L ||
        first.recurrenceMode == StorePricingPhase.FINITE_RECURRING ||
        first.recurrenceMode == StorePricingPhase.NON_RECURRING
    if (!introduces) return null
    return RevFoxOffer(
        id = id,
        tags = tags,
        phases = phases.map { it.toPublic() ?: return null },
    )
}

private fun StorePricingPhase.toPublic(): RevFoxPricingPhase? {
    val recurrence = when (recurrenceMode) {
        StorePricingPhase.INFINITE_RECURRING -> RevFoxRecurrence.INFINITE
        StorePricingPhase.FINITE_RECURRING -> RevFoxRecurrence.FINITE
        StorePricingPhase.NON_RECURRING -> RevFoxRecurrence.NONE
        else -> return null
    }
    return RevFoxPricingPhase(
        price = price,
        billingPeriod = parsePeriod(billingPeriod) ?: return null,
        cycleCount = billingCycleCount,
        recurrence = recurrence,
    )
}

private val PERIOD = Regex("""^P(\d+)([DWMY])$""")

/** `P1W`, `P3M`, `P1Y` and the like. Compound periods are not used by Play. */
internal fun parsePeriod(iso: String): RevFoxPeriod? {
    val match = PERIOD.matchEntire(iso.uppercase()) ?: return null
    val (count, unit) = match.destructured
    return RevFoxPeriod(
        unit = when (unit) {
            "D" -> RevFoxPeriodUnit.DAY
            "W" -> RevFoxPeriodUnit.WEEK
            "M" -> RevFoxPeriodUnit.MONTH
            else -> RevFoxPeriodUnit.YEAR
        },
        count = count.toInt(),
    )
}

private val StorePricingPhase.price: RevFoxPrice
    get() = RevFoxPrice(
        amount = BigDecimal.valueOf(priceMicros, 6).stripTrailingZeros().let {
            // `10` rather than `1E+1`.
            if (it.scale() < 0) it.setScale(0) else it
        },
        formatted = formattedPrice,
        currencyCode = currencyCode,
    )
