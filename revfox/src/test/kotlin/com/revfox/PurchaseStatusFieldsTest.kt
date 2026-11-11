package com.revfox

import com.revfox.internal.networking.PurchaseStatusResponse
import com.revfox.internal.networking.toPublic
import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storageJson
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PurchaseStatusFieldsTest {
    private val wire = Json { ignoreUnknownKeys = true }

    private fun status(json: String) = wire.decodeFromString(PurchaseStatusResponse.serializer(), json).toPublic()

    @Test fun readsPeriodTypeManagementUrlAndGraceEnd() {
        val purchase = status(
            """{"id": "GPA.1", "store": "PLAY_STORE", "product_id": "pro:monthly", "is_active": true, "will_renew": true,
               "in_grace_period": true, "purchased_at_ms": 1000, "grace_period_expires_at_ms": 3000, "period_type": "INTRO",
               "management_url": "https://play.google.com/store/account/subscriptions", "pending_product_id": "pro:yearly"}""",
        )
        assertEquals("pro:yearly", purchase.pendingProductId)
        assertEquals(RevFoxPeriodType.INTRO, purchase.periodType)
        assertEquals("https://play.google.com/store/account/subscriptions", purchase.managementUrl)
        assertEquals(3000L, purchase.gracePeriodExpiresAtMillis)
    }

    @Test fun olderBackendsAndUnknownValuesReadAsFullPrice() {
        val old = status("""{"id": "1", "store": "APP_STORE", "product_id": "pro", "is_active": true, "will_renew": false, "in_grace_period": false}""")
        assertEquals(RevFoxPeriodType.NORMAL, old.periodType)
        assertNull(old.managementUrl)
        assertNull(old.gracePeriodExpiresAtMillis)
        assertNull(old.pendingProductId)
        val unknown = status(
            """{"id": "1", "store": "APP_STORE", "product_id": "pro", "is_active": true, "will_renew": true, "in_grace_period": false,
               "period_type": "SOMETHING_NEW", "management_url": null}""",
        )
        assertEquals(RevFoxPeriodType.NORMAL, unknown.periodType)
    }

    @Test fun customerCachedByAnEarlierVersionStillLoads() {
        val cached = """{"id": "alice", "isAnonymous": false, "benefits": ["pro"], "purchases": [{"id": "GPA.1", "productId": "pro:monthly",
            "store": "PLAY_STORE", "environment": "PRODUCTION", "benefits": ["pro"], "isActive": true, "willRenew": true,
            "inGracePeriod": false, "purchasedAtMillis": 1, "renewedAtMillis": null, "expiresAtMillis": 2,
            "unsubscribedAtMillis": null, "billingIssueDetectedAtMillis": null}]}"""
        val purchase = storageJson.decodeFromString(RevFoxCustomer.serializer(), cached).purchases.single()
        assertEquals(RevFoxPeriodType.NORMAL, purchase.periodType)
        assertNull(purchase.managementUrl)
        assertNull(purchase.pendingProductId)
        val roundTrip = purchase.copy(periodType = RevFoxPeriodType.TRIAL, managementUrl = "https://example.com", gracePeriodExpiresAtMillis = 5, pendingProductId = "pro:yearly")
        assertEquals(roundTrip, storageJson.decodeFromString(RevFoxOwnedPurchase.serializer(), storageJson.encodeToString(RevFoxOwnedPurchase.serializer(), roundTrip)))
    }

    @Test fun offlineKeepsTheLastPeriodTypeAndLinksSubscriptionsToPlay() {
        val benefitMap = BenefitMap(InMemoryStore())
        benefitMap.merge(mapOf("pro:monthly" to listOf("pro"), "lifetime" to listOf("pro")))
        val synced = RevFoxOwnedPurchase(
            id = "GPA.1", productId = "pro:monthly", store = "PLAY_STORE", environment = RevFoxEnvironment.PRODUCTION,
            benefits = listOf("pro"), isActive = true, willRenew = true, inGracePeriod = false, purchasedAtMillis = 0,
            renewedAtMillis = null, expiresAtMillis = 10, unsubscribedAtMillis = null, billingIssueDetectedAtMillis = null,
            periodType = RevFoxPeriodType.TRIAL, managementUrl = "https://play.google.com/store/account/subscriptions",
            pendingProductId = "pro:yearly",
        )
        val customer = OfflineCustomerBuilder(benefitMap).build(
            "alice", false, RevFoxEnvironment.PRODUCTION,
            RevFoxCustomer("alice", false, listOf("pro"), listOf(synced)),
            listOf(storePurchase(token = "t1", productId = "pro:monthly"), storePurchase(token = "t2", orderId = "GPA.2", productId = "lifetime", isAutoRenewing = false)),
        )
        val monthly = customer.purchases.single { it.productId == "pro:monthly" }
        val lifetime = customer.purchases.single { it.productId == "lifetime" }
        assertEquals(RevFoxPeriodType.TRIAL, monthly.periodType)
        assertEquals("pro:yearly", monthly.pendingProductId)
        assertEquals("https://play.google.com/store/account/subscriptions", monthly.managementUrl)
        assertEquals(RevFoxPeriodType.NORMAL, lifetime.periodType)
        assertNull(lifetime.managementUrl)
    }
}
