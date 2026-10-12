package com.revfox

import com.revfox.internal.billing.IGNORED_OFFER_TAG
import com.revfox.internal.billing.StorePricingPhase
import com.revfox.internal.billing.StoreProductDetails
import com.revfox.internal.billing.StoreProductType
import com.revfox.internal.billing.StoreSubscriptionOffer
import com.revfox.internal.billing.parsePeriod
import com.revfox.internal.billing.toPublic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

internal fun phase(
    micros: Long,
    period: String = "P1M",
    mode: Int = StorePricingPhase.INFINITE_RECURRING,
    cycles: Int = 0,
) = StorePricingPhase(
    priceMicros = micros,
    formattedPrice = "$" + BigDecimal.valueOf(micros, 6).stripTrailingZeros().toPlainString(),
    currencyCode = "USD",
    billingPeriod = period,
    billingCycleCount = cycles,
    recurrenceMode = mode,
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

internal fun basePlan(id: String, period: String = "P1M", micros: Long = 9_990_000) = StoreSubscriptionOffer(
    basePlanId = id,
    offerId = null,
    offerToken = "token-$id",
    tags = emptyList(),
    phases = listOf(phase(micros, period)),
)

internal fun trial(basePlanId: String, offerId: String = "trial", tags: List<String> = emptyList()) =
    StoreSubscriptionOffer(
        basePlanId = basePlanId,
        offerId = offerId,
        offerToken = "token-$basePlanId-$offerId",
        tags = tags,
        phases = listOf(
            phase(0, "P1W", StorePricingPhase.FINITE_RECURRING, cycles = 1),
            phase(9_990_000),
        ),
    )

class ProductMappingTest {

    @Test fun eachBasePlanIsAProduct() {
        val products = subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"))).toPublic(emptySet())
        assertEquals(listOf("pro:monthly", "pro:yearly"), products.map { it.id })
        assertTrue(products.all { it.subscriptionGroupId == "pro" })
        assertTrue(products.all { it.kind == RevFoxProductKind.AUTO_RENEWABLE_SUBSCRIPTION })
        assertEquals(RevFoxSubscriptionPeriod(RevFoxPeriodUnit.YEAR, 1), products[1].subscriptionPeriod)
    }

    @Test fun fieldsAreWiredThrough() {
        val product = subscription().toPublic(emptySet()).single()
        assertEquals("Pro", product.title)
        assertEquals("Everything", product.description)
        assertEquals(BigDecimal("9.99"), product.price)
        assertEquals("$9.99", product.displayPrice)
        assertEquals("USD", product.currencyCode)
    }

    @Test fun wholePricesHaveNoExponent() {
        val product = subscription(offers = listOf(basePlan("monthly", micros = 10_000_000))).toPublic(emptySet()).single()
        assertEquals("10", product.price.toPlainString())
        assertEquals(0, product.price.scale())
    }

    @Test fun prepaidPlanIsNonRenewing() {
        val prepaid = basePlan("prepaid").copy(phases = listOf(phase(5_000_000, mode = StorePricingPhase.NON_RECURRING)))
        val product = subscription(offers = listOf(prepaid)).toPublic(emptySet()).single()
        assertEquals(RevFoxProductKind.NON_RENEWABLE_SUBSCRIPTION, product.kind)
    }

    @Test fun introductoryOfferIsMapped() {
        val product = subscription(offers = listOf(basePlan("monthly"), trial("monthly"))).toPublic(emptySet()).single()
        val offer = product.introductoryOffer!!
        assertEquals("trial", offer.id)
        assertEquals(RevFoxOfferKind.INTRODUCTORY, offer.kind)
        assertEquals(RevFoxOfferPaymentMode.FREE_TRIAL, offer.paymentMode)
        assertEquals(RevFoxSubscriptionPeriod(RevFoxPeriodUnit.WEEK, 1), offer.period)
        assertEquals(1, offer.periodCount)
        assertTrue(product.promotionalOffers.isEmpty())
    }

    @Test fun laterOffersArePromotional() {
        val discount = StoreSubscriptionOffer(
            basePlanId = "monthly",
            offerId = "winback",
            offerToken = "t",
            tags = emptyList(),
            phases = listOf(phase(4_990_000, mode = StorePricingPhase.FINITE_RECURRING, cycles = 3), phase(9_990_000)),
        )
        val product = subscription(offers = listOf(basePlan("monthly"), trial("monthly"), discount))
            .toPublic(emptySet()).single()
        val promo = product.promotionalOffers.single()
        assertEquals(RevFoxOfferKind.PROMOTIONAL, promo.kind)
        assertEquals(RevFoxOfferPaymentMode.PAY_AS_YOU_GO, promo.paymentMode)
        assertEquals(3, promo.periodCount)
    }

    @Test fun offersStayWithTheirBasePlan() {
        val products = subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"), trial("yearly")))
            .toPublic(emptySet())
        assertNull(products.first { it.id == "pro:monthly" }.introductoryOffer)
        assertEquals("trial", products.first { it.id == "pro:yearly" }.introductoryOffer?.id)
    }

    @Test fun ignoredOffersAreDropped() {
        val product = subscription(offers = listOf(basePlan("monthly"), trial("monthly", tags = listOf(IGNORED_OFFER_TAG))))
            .toPublic(emptySet()).single()
        assertNull(product.introductoryOffer)
    }

    @Test fun oneTimeProducts() {
        val details = StoreProductDetails(
            productId = "coins",
            type = StoreProductType.INAPP,
            name = "Coins",
            description = "",
            oneTimeOffer = phase(990_000, period = "", mode = StorePricingPhase.NON_RECURRING),
            subscriptionOffers = emptyList(),
        )
        assertEquals(RevFoxProductKind.NON_CONSUMABLE, details.toPublic(emptySet()).single().kind)
        val consumable = details.toPublic(setOf("coins")).single()
        assertEquals(RevFoxProductKind.CONSUMABLE, consumable.kind)
        assertNull(consumable.subscriptionPeriod)
        assertEquals("coins", consumable.id)
    }

    @Test fun periods() {
        assertEquals(RevFoxSubscriptionPeriod(RevFoxPeriodUnit.DAY, 3), parsePeriod("P3D"))
        assertEquals(RevFoxSubscriptionPeriod(RevFoxPeriodUnit.MONTH, 6), parsePeriod("P6M"))
        assertNull(parsePeriod(""))
        assertNull(parsePeriod("P1M2W"))
    }
}
