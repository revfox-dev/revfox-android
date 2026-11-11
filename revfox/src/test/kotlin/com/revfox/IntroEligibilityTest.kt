package com.revfox

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Play lists the offers a customer is eligible for; an intro offer is one with a phase before the base price. */
@OptIn(ExperimentalCoroutinesApi::class)
class IntroEligibilityTest {
    @After fun reset() = resetRevFox()

    @Test fun asksPlayAgain() = runTest {
        val h = Harness()
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"), basePlan("yearly", period = "P1Y"))))
        h.launch(backgroundScope, configuration(customerId = "alice"))
        runCurrent()

        val plans = (RevFox.fetchProducts(listOf("pro")).single() as RevFoxProduct.Subscription).basePlans
        val monthly = plans.single { it.id == "monthly" }
        val yearly = plans.single { it.id == "yearly" }
        assertTrue(RevFox.isEligibleForIntroOffer(monthly))
        // A base plan without an offer has nothing to be eligible for.
        assertFalse(RevFox.isEligibleForIntroOffer(yearly))

        // After a trial Play stops listing the offer.
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", period = "P1Y"))))
        assertFalse(RevFox.isEligibleForIntroOffer(monthly))

        // Nor once Play no longer sells the product.
        h.storeClient.products = emptyList()
        assertFalse(RevFox.isEligibleForIntroOffer(monthly))
    }
}
