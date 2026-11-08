package com.revfox

import com.revfox.internal.billing.IGNORED_OFFER_TAG
import com.revfox.internal.billing.StorePricingPhase
import com.revfox.internal.billing.StorePricingPhase.Companion.FINITE_RECURRING
import com.revfox.internal.billing.StorePricingPhase.Companion.INFINITE_RECURRING
import com.revfox.internal.billing.StorePricingPhase.Companion.NON_RECURRING
import com.revfox.internal.billing.StoreProductDetails
import com.revfox.internal.billing.StoreProductType
import com.revfox.internal.billing.StoreSubscriptionOffer
import com.revfox.internal.billing.parsePeriod
import com.revfox.internal.billing.toPublic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

internal fun phase(
    micros: Long,
    period: String = "P1M",
    recurrence: Int = INFINITE_RECURRING,
    cycles: Int = 0,
) = StorePricingPhase(
    priceMicros = micros,
    formattedPrice = "$" + BigDecimal.valueOf(micros, 6).stripTrailingZeros().toPlainString(),
    currencyCode = "USD",
    billingPeriod = period,
    billingCycleCount = cycles,
    recurrenceMode = recurrence,
)

internal fun subscription(
    id: String = "pro",
    offers: List<StoreSubscriptionOffer> = listOf(basePlan("monthly")),
) = StoreProductDetails(
    productId = id,
    type = StoreProductType.SUBS,
    name = "Pro",
    description = "Everything",
    oneTimeOffer = null,
    subscriptionOffers = offers,
)

internal fun oneTime(id: String = "coins", micros: Long = 990_000) = StoreProductDetails(
    productId = id,
    type = StoreProductType.INAPP,
    name = "Coins",
    description = "",
    oneTimeOffer = phase(micros, period = "", recurrence = NON_RECURRING),
    subscriptionOffers = emptyList(),
)

internal fun basePlan(id: String, period: String = "P1M", micros: Long = 9_990_000) = StoreSubscriptionOffer(
    basePlanId = id,
    offerId = null,
    offerToken = "token-$id",
    tags = emptyList(),
    phases = listOf(phase(micros, period)),
)

internal fun offer(
    basePlanId: String,
    offerId: String,
    tags: List<String> = emptyList(),
    phases: List<StorePricingPhase>,
) = StoreSubscriptionOffer(
    basePlanId = basePlanId,
    offerId = offerId,
    offerToken = "token-$basePlanId-$offerId",
    tags = tags,
    phases = phases,
)

internal fun trial(basePlanId: String, offerId: String = "trial", tags: List<String> = emptyList()) =
    offer(basePlanId, offerId, tags, listOf(phase(0, "P1W", FINITE_RECURRING, cycles = 1), phase(9_990_000)))

private fun StoreProductDetails.subscription() = toPublic(emptySet()) as RevFoxProduct.Subscription

private fun usd(amount: String, formatted: String) = RevFoxPrice(BigDecimal(amount), formatted, "USD")

class ProductMappingTest {

    @Test fun eachBasePlanBelongsToItsSubscription() {
        val product = subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"))).subscription()
        assertEquals("pro", product.id)
        assertEquals(listOf("monthly", "yearly"), product.basePlans.map { it.id })
        assertTrue(product.basePlans.all { it.productId == "pro" })
        assertEquals(listOf("pro:monthly", "pro:yearly"), product.basePlans.map { it.storeId })
        assertTrue(product.basePlans.none { it.isPrepaid })
        assertEquals(RevFoxPeriod(RevFoxPeriodUnit.YEAR, 1), product.basePlans[1].billingPeriod)
    }

    @Test fun fieldsAreWiredThrough() {
        val product = subscription().subscription()
        assertEquals("Pro", product.title)
        assertEquals("Everything", product.description)
        assertNull(product.packageId)
        val plan = product.basePlans.single()
        assertEquals(usd("9.99", "$9.99"), plan.price)
        assertEquals(RevFoxPeriod(RevFoxPeriodUnit.MONTH, 1), plan.billingPeriod)
        assertNull(plan.packageId)
    }

    @Test fun wholePricesHaveNoExponent() {
        val plan = subscription(offers = listOf(basePlan("monthly", micros = 10_000_000))).subscription().basePlans.single()
        assertEquals("10", plan.price.amount.toPlainString())
        assertEquals(0, plan.price.amount.scale())
    }

    @Test fun prepaidPlan() {
        val prepaid = basePlan("prepaid").copy(phases = listOf(phase(5_000_000, recurrence = NON_RECURRING)))
        assertTrue(subscription(offers = listOf(prepaid)).subscription().basePlans.single().isPrepaid)
    }

    @Test fun offerCarriesEveryPhaseAndItsTags() {
        val stepped = offer(
            "monthly", "stepped", tags = listOf("intro", "winback"),
            phases = listOf(
                phase(0, "P1W", FINITE_RECURRING, cycles = 1),
                phase(4_990_000, "P1M", FINITE_RECURRING, cycles = 3),
                phase(9_990_000, "P1M", INFINITE_RECURRING),
            ),
        )
        val offer = subscription(offers = listOf(basePlan("monthly"), stepped)).subscription().basePlans.single().offers.single()
        assertEquals("stepped", offer.id)
        assertEquals(listOf("intro", "winback"), offer.tags)
        assertEquals(
            listOf(
                RevFoxPricingPhase(usd("0", "$0"), RevFoxPeriod(RevFoxPeriodUnit.WEEK, 1), 1, RevFoxRecurrence.FINITE),
                RevFoxPricingPhase(usd("4.99", "$4.99"), RevFoxPeriod(RevFoxPeriodUnit.MONTH, 1), 3, RevFoxRecurrence.FINITE),
                RevFoxPricingPhase(usd("9.99", "$9.99"), RevFoxPeriod(RevFoxPeriodUnit.MONTH, 1), 0, RevFoxRecurrence.INFINITE),
            ),
            offer.phases,
        )
    }

    @Test fun offersKeepPlayOrder() {
        val discount = offer(
            "monthly", "winback",
            phases = listOf(phase(4_990_000, recurrence = FINITE_RECURRING, cycles = 3), phase(9_990_000)),
        )
        val upFront = offer(
            "monthly", "upfront",
            phases = listOf(phase(19_990_000, "P3M", NON_RECURRING, cycles = 1), phase(9_990_000)),
        )
        val plan = subscription(offers = listOf(basePlan("monthly"), trial("monthly"), discount, upFront))
            .subscription().basePlans.single()
        assertEquals(listOf("trial", "winback", "upfront"), plan.offers.map { it.id })
    }

    @Test fun defaultOfferIsTheLongestFreeTrialInEitherOrder() {
        val short = trial("monthly", "short")
        val long = offer("monthly", "long", phases = listOf(phase(0, "P2W", FINITE_RECURRING, cycles = 1), phase(9_990_000)))
        for (offers in listOf(listOf(short, long), listOf(long, short))) {
            val plan = subscription(offers = listOf(basePlan("monthly")) + offers).subscription().basePlans.single()
            assertEquals("long", plan.defaultOffer?.id)
        }
    }

    @Test fun defaultOfferAmongEqualTrialsIsTheCheapestIntro() {
        val pricey = offer(
            "monthly", "pricey",
            phases = listOf(phase(0, "P1W", FINITE_RECURRING, 1), phase(4_990_000, recurrence = FINITE_RECURRING, cycles = 3), phase(9_990_000)),
        )
        val cheap = offer(
            "monthly", "cheap",
            phases = listOf(phase(0, "P1W", FINITE_RECURRING, 1), phase(2_990_000, recurrence = FINITE_RECURRING, cycles = 3), phase(9_990_000)),
        )
        val plan = subscription(offers = listOf(basePlan("monthly"), pricey, cheap)).subscription().basePlans.single()
        assertEquals("cheap", plan.defaultOffer?.id)
    }

    @Test fun anIgnoredOfferIsNeverTheDefault() {
        val ignored = offer(
            "monthly", "ignored", tags = listOf(IGNORED_OFFER_TAG),
            phases = listOf(phase(0, "P1Y", FINITE_RECURRING, cycles = 1), phase(9_990_000)),
        )
        val plan = subscription(offers = listOf(basePlan("monthly"), ignored, trial("monthly"))).subscription().basePlans.single()
        assertEquals("trial", plan.defaultOffer?.id)
        assertNull(subscription().subscription().basePlans.single().defaultOffer)
    }

    @Test fun offersStayWithTheirBasePlan() {
        val plans = subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"), trial("yearly")))
            .subscription().basePlans
        assertTrue(plans.first { it.id == "monthly" }.offers.isEmpty())
        assertEquals(listOf("trial"), plans.first { it.id == "yearly" }.offers.map { it.id })
    }

    @Test fun ignoredOffersAreDropped() {
        val plan = subscription(offers = listOf(basePlan("monthly"), trial("monthly", tags = listOf(IGNORED_OFFER_TAG))))
            .subscription().basePlans.single()
        assertTrue(plan.offers.isEmpty())
    }

    @Test fun offersFailingTheEligibilityFilterAreDropped() {
        val product = subscription(
            offers = listOf(
                basePlan("monthly"),
                offer("monthly", "single", phases = listOf(phase(0, "P1W", recurrence = NON_RECURRING))),
                offer(
                    "monthly", "forever",
                    phases = listOf(
                        phase(1_000_000, "P1M", recurrence = INFINITE_RECURRING),
                        phase(9_990_000, "P1M", recurrence = INFINITE_RECURRING),
                    ),
                ),
                offer("monthly", "unparsable", phases = listOf(phase(0, "P1W", FINITE_RECURRING, 1), phase(9_990_000, "P1M2W"))),
            ),
        ).toPublic(emptySet()) as RevFoxProduct.Subscription
        assertTrue(product.basePlans.single().offers.isEmpty())
    }

    @Test fun oneTimeProducts() {
        val product = oneTime().toPublic(emptySet()) as RevFoxProduct.OneTime
        assertEquals("coins", product.id)
        assertEquals("Coins", product.title)
        assertEquals(usd("0.99", "$0.99"), product.price)
        assertFalse(product.isConsumable)
        assertTrue((oneTime().toPublic(setOf("coins")) as RevFoxProduct.OneTime).isConsumable)
    }

    @Test fun periods() {
        assertEquals(RevFoxPeriod(RevFoxPeriodUnit.DAY, 3), parsePeriod("P3D"))
        assertEquals(RevFoxPeriod(RevFoxPeriodUnit.MONTH, 6), parsePeriod("P6M"))
        assertNull(parsePeriod(""))
        assertNull(parsePeriod("P1M2W"))
    }
}
