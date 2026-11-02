package com.revfox

import android.app.Activity
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.storage.StorageKeys
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
private fun TestScope.launched(
    harness: Harness = Harness(),
    configuration: RevFoxConfiguration = configuration(),
): RevFox {
    val revFox = harness.revFox(backgroundScope)
    revFox.initialize(testContext, configuration)
    runCurrent()
    return revFox
}

private suspend fun expectError(code: RevFoxErrorCode, httpStatus: Int? = null, block: suspend () -> Unit) {
    try {
        block()
        fail("expected $code")
    } catch (e: RevFoxException) {
        assertEquals(code, e.code)
        if (httpStatus != null) assertEquals(httpStatus, e.httpStatus)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LaunchTest {

    @Test fun launchSyncsAnAnonymousCustomer() = runTest {
        val h = Harness()
        val revFox = launched(h)
        val call = h.backend.customerCalls.single()
        assertEquals(revFox.currentCustomerId, call.customerId)
        assertEquals("true", call.attributes!!["\$anonymous"])
        assertEquals("android", call.attributes!!["\$platform"])
        assertTrue(revFox.customerUpdates.first().isAnonymous)
    }

    @Test fun initializingTwiceThrows() = runTest {
        val revFox = launched()
        expectError(RevFoxErrorCode.ALREADY_INITIALIZED) { revFox.initialize(testContext, configuration()) }
    }

    @Test fun invalidConfigurationThrows() = runTest {
        val revFox = Harness().revFox(backgroundScope)
        expectError(RevFoxErrorCode.INSECURE_URL) {
            revFox.initialize(testContext, configuration().copy(baseUrl = "http://localhost"))
        }
        assertFalse(revFox.isInitialized)
    }

    @Test fun callsBeforeInitializeThrow() = runTest {
        val revFox = Harness().revFox(backgroundScope)
        expectError(RevFoxErrorCode.NOT_INITIALIZED) { revFox.fetchProducts(listOf("pro")) }
        expectError(RevFoxErrorCode.NOT_INITIALIZED) { revFox.setCustomer("alice") }
    }

    @Test fun environmentScopesTheRequest() = runTest {
        val h = Harness(environment = RevFoxEnvironment.SANDBOX)
        launched(h)
        assertEquals(RevFoxEnvironment.SANDBOX, h.backend.customerCalls.single().environment)
    }

    @Test fun cachedCustomerIsServedBeforeTheNetwork() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        launched(h, configuration(customerId = "alice"))
        // Second process, same storage, offline.
        val second = Harness(store = h.store).also { it.backend.customerHandler = { throw IOException() } }
        val revFox = launched(second, configuration(customerId = "alice"))
        assertEquals(listOf("pro"), revFox.currentCustomer!!.benefits)
    }

    @Test fun relaunchAsAnotherCustomerDropsTheCachedOne() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        launched(h, configuration(customerId = "alice"))
        val second = Harness(store = h.store).also { it.backend.customerHandler = { throw httpError(503) } }
        val revFox = launched(second, configuration(customerId = "bob"))
        assertNull(revFox.currentCustomer)
    }

    @Test fun anApiKeyChangeWipesTheCache() = runTest {
        val h = Harness()
        launched(h, configuration(customerId = "alice"))
        val second = Harness(store = h.store)
        val revFox = launched(second, configuration().copy(apiKey = "another-app"))
        assertTrue(revFox.currentCustomer!!.isAnonymous)
        assertNotEquals("alice", revFox.currentCustomerId)
    }

    @Test fun foregroundRefreshesTheCustomer() = runTest {
        val h = Harness()
        launched(h)
        h.foreground.enterForeground()
        runCurrent()
        assertEquals(2, h.backend.customerCalls.size)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class IdentityTest {

    @Test fun signInFromAnonymousCarriesItsPurchasesOver() = runTest {
        val h = Harness()
        val revFox = launched(h)
        val anonymousId = revFox.currentCustomerId!!
        h.storeClient.owned = listOf(storePurchase(accountId = anonymousId), storePurchase(token = "other", accountId = "bob"))
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = if (h.backend.transferCalls.isEmpty()) emptyList() else listOf("pro")) }

        val customer = revFox.setCustomer("alice")

        // No alias is sent: the backend no longer takes a previous id.
        assertEquals("alice", h.backend.customerCalls.last().customerId)
        assertEquals(listOf("alice" to "token-1"), h.backend.transferCalls)
        assertEquals(listOf("pro"), customer.benefits)
        assertEquals("alice", revFox.currentCustomerId)
        assertNull(h.store.read(StorageKeys.CARRY_OVER_FROM))
    }

    @Test fun carryOverThatFailedIsRetriedOnTheNextSync() = runTest {
        val h = Harness()
        val revFox = launched(h)
        h.storeClient.owned = listOf(storePurchase(accountId = revFox.currentCustomerId))
        h.backend.transferHandler = { _, _ -> throw IOException() }
        revFox.setCustomer("alice")
        assertTrue(h.store.read(StorageKeys.CARRY_OVER_FROM) != null)

        h.backend.transferHandler = { c, _ -> com.revfox.internal.networking.TransferResponse(customerId = c) }
        h.foreground.enterForeground()
        runCurrent()
        assertEquals(2, h.backend.transferCalls.size)
        assertNull(h.store.read(StorageKeys.CARRY_OVER_FROM))
    }

    @Test fun switchingCustomersCarriesNothingOver() = runTest {
        val h = Harness()
        val revFox = launched(h, configuration(customerId = "bob"))
        h.storeClient.owned = listOf(storePurchase(accountId = "bob"))
        revFox.setCustomer("alice")
        assertTrue(h.backend.transferCalls.isEmpty())
    }

    @Test fun sameIdIsANoOp() = runTest {
        val h = Harness()
        val revFox = launched(h, configuration(customerId = "alice"))
        revFox.setCustomer(" alice ")
        assertEquals(1, h.backend.customerCalls.size)
    }

    @Test fun failureLeavesIdentityUnchanged() = runTest {
        val h = Harness()
        val revFox = launched(h)
        val anonymousId = revFox.currentCustomerId
        h.backend.customerHandler = { throw httpError(503) }
        expectError(RevFoxErrorCode.HTTP_ERROR, httpStatus = 503) { revFox.setCustomer("alice") }
        assertEquals(anonymousId, revFox.currentCustomerId)
    }

    @Test fun emptyIdThrows() = runTest {
        val revFox = launched()
        expectError(RevFoxErrorCode.INVALID_CUSTOMER_ID) { revFox.setCustomer("   ") }
    }

    @Test fun clearMintsAFreshAnonymousCustomerWithoutTheNetwork() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        val revFox = launched(h, configuration(customerId = "alice"))
        revFox.clearCustomer()
        assertEquals(1, h.backend.customerCalls.size)
        assertTrue(revFox.currentCustomer!!.isAnonymous)
        assertTrue(revFox.currentCustomer!!.benefits.isEmpty())
        assertNotEquals("alice", revFox.currentCustomerId)
    }

    @Test fun anonymousClearThrows() = runTest {
        val revFox = launched()
        expectError(RevFoxErrorCode.ALREADY_ANONYMOUS) { revFox.clearCustomer() }
    }

    @Test fun lateLaunchSyncDoesNotOverwriteANewerCustomer() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf(it.customerId)) }
        val revFox = h.revFox(backgroundScope)
        revFox.initialize(testContext, configuration())
        // The launch sync has not run yet.
        revFox.setCustomer("alice")
        runCurrent()
        assertEquals(listOf("alice"), revFox.currentCustomer!!.benefits)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AttributesTest {

    @Test fun unchangedAttributesAreNotResent() = runTest {
        val h = Harness()
        launched(h)
        h.foreground.enterForeground()
        runCurrent()
        assertNull(h.backend.customerCalls.last().attributes)
    }

    @Test fun valuesSetBeforeInitializeAreSent() = runTest {
        val h = Harness()
        val revFox = h.revFox(backgroundScope)
        revFox.setEmail("ada@example.com")
        revFox.initialize(testContext, configuration())
        runCurrent()
        assertEquals("ada@example.com", h.backend.customerCalls.single().attributes!!["\$email"])
    }

    @Test fun setterSendsOnlyTheChange() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.setAttributes(mapOf("plan" to "team", "\$email" to "ignored"))
        runCurrent()
        assertEquals(mapOf("plan" to "team"), h.backend.customerCalls.last().attributes)
    }

    @Test fun nullClearsTheValue() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.setDisplayName("Ada")
        runCurrent()
        revFox.setDisplayName(null)
        runCurrent()
        assertEquals("", h.backend.customerCalls.last().attributes!!["\$display_name"])
    }

    @Test fun failedValuesStayPending() = runTest {
        val h = Harness()
        val revFox = launched(h)
        h.backend.customerHandler = { throw IOException() }
        revFox.setPhoneNumber("+905551234567")
        runCurrent()
        h.backend.customerHandler = { customerResponse(it.customerId) }
        h.foreground.enterForeground()
        runCurrent()
        assertEquals("+905551234567", h.backend.customerCalls.last().attributes!!["\$phone_number"])
    }

    @Test fun signOutDropsPersonalValuesButKeepsDeviceOnes() = runTest {
        val h = Harness()
        val revFox = launched(h, configuration(customerId = "alice"))
        revFox.setEmail("ada@example.com")
        revFox.setPushToken("fcm-token")
        runCurrent()
        revFox.clearCustomer()
        revFox.setCampaign("spring")
        runCurrent()
        val sent = h.backend.customerCalls.last().attributes!!
        assertEquals("fcm-token", sent["\$push_token"])
        assertFalse("\$email" in sent)
    }

    @Test fun signInKeepsAnonymousValues() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.setAttributes(mapOf("referrer" to "friend"))
        runCurrent()
        revFox.setCustomer("alice")
        assertEquals("friend", h.backend.customerCalls.last().attributes!!["referrer"])
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseTest {
    private val activity = Activity()

    private fun harness() = Harness().apply {
        storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"))))
    }

    @Test fun fetchProductsFollowsTheRequestedIds() = runTest {
        val h = harness()
        h.storeClient.products += subscription(id = "max", offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y")))
        val revFox = launched(h)
        val ids = revFox.fetchProducts(listOf("max", "pro:monthly", "unknown")).map { it.id }
        assertEquals(listOf("max:monthly", "max:yearly", "pro:monthly"), ids)
    }

    @Test fun fetchPackageResolvesStoreIds() = runTest {
        val h = harness()
        h.backend.packagesHandler = {
            com.revfox.internal.networking.PackagesResponse(
                packages = listOf(com.revfox.internal.networking.PackageResponse("default", "Default", listOf("pro:monthly"))),
                benefitsByProduct = mapOf("pro:monthly" to listOf("pro")),
            )
        }
        val revFox = launched(h)
        val pkg = revFox.fetchPackage("default")
        assertEquals(listOf("pro:monthly"), pkg.products.map { it.id })
        expectError(RevFoxErrorCode.PACKAGE_NOT_FOUND) { revFox.fetchPackage("missing") }
    }

    @Test fun purchaseAppliesTheIntroductoryOfferAndAnonymousAccountId() = runTest {
        val h = harness()
        val revFox = launched(h)
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()

        val result = revFox.purchase(activity, product)

        assertTrue(result is RevFoxPurchaseResult.Success)
        assertEquals(Triple("pro", "token-monthly-trial", revFox.currentCustomerId), h.storeClient.launches.single())
        assertEquals(listOf("token-1" to false), h.storeClient.completed)
    }

    @Test fun purchaseWithoutBackendStillSucceeds() = runTest {
        val h = harness()
        val revFox = launched(h, configuration(customerId = "alice"))
        h.backend.purchaseHandler = { _, _ -> throw IOException() }
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()

        val result = revFox.purchase(activity, product) as RevFoxPurchaseResult.Success

        assertEquals("pro:monthly", result.transaction.productId)
        assertEquals("pro:monthly", result.customer.purchases.single().productId)
        // Left for a later launch to report.
        assertTrue(h.storeClient.completed.isEmpty())
        assertNull(h.storeClient.launches.single().third)
    }

    @Test fun rejectedPurchaseThrows() = runTest {
        val h = harness()
        val revFox = launched(h)
        h.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()
        expectError(RevFoxErrorCode.HTTP_ERROR, httpStatus = 422) { revFox.purchase(activity, product) }
    }

    @Test fun pendingAndCancelledAreResults() = runTest {
        val h = harness()
        val revFox = launched(h)
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase(isPending = true)))
        assertEquals(RevFoxPurchaseResult.Pending, revFox.purchase(activity, product))
        h.storeClient.launchResult = StorePurchaseFlowResult.Cancelled
        assertEquals(RevFoxPurchaseResult.UserCancelled, revFox.purchase(activity, product))
        assertTrue(h.backend.purchaseCalls.isEmpty())
    }

    @Test fun anIneligibleOfferThrows() = runTest {
        val h = harness()
        val revFox = launched(h)
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()
        val offer = product.introductoryOffer!!.copy(id = "gone")
        expectError(RevFoxErrorCode.OFFER_NOT_FOUND) { revFox.purchase(activity, product, offer) }
    }

    @Test fun observerModeRefusesToPurchase() = runTest {
        val h = harness()
        val revFox = launched(h, configuration(finisher = RevFoxTransactionFinisher.MANUAL))
        val product = revFox.fetchProducts(listOf("pro:monthly")).single()
        expectError(RevFoxErrorCode.PURCHASE_UNAVAILABLE) { revFox.purchase(activity, product) }
    }

    @Test fun launchReplaysUncompletedPurchases() = runTest {
        val h = harness()
        h.storeClient.uncompleted = listOf(storePurchase())
        launched(h)
        assertEquals(1, h.backend.purchaseCalls.size)
        assertEquals(1, h.storeClient.completed.size)
    }

    @Test fun restoreAppliesTheCustomer() = runTest {
        val h = harness()
        val revFox = launched(h)
        h.storeClient.owned = listOf(storePurchase())
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        assertEquals(listOf("pro"), revFox.restorePurchases().benefits)
        assertEquals(listOf("pro"), revFox.currentCustomer!!.benefits)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceIdentifiersTest {

    /** Everything sent after launch, merged. */
    private fun Harness.sentAfterLaunch(): Map<String, String> =
        backend.customerCalls.drop(1).fold(emptyMap()) { merged, call -> merged + call.attributes.orEmpty() }

    @Test fun collectingSendsTheAdvertisingId() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.advertisingIdReader = { "gaid-1" }
        revFox.collectDeviceIdentifiers()
        runCurrent()
        assertEquals("gaid-1", h.sentAfterLaunch()["\$gaid"])
    }

    @Test fun nothingIsSentWithoutAnAdvertisingId() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.advertisingIdReader = { null }
        revFox.collectDeviceIdentifiers()
        runCurrent()
        assertNull(h.sentAfterLaunch()["\$gaid"])
    }

    @Test fun collectingBeforeInitializeWaitsForIt() = runTest {
        val h = Harness()
        val revFox = h.revFox(backgroundScope)
        revFox.advertisingIdReader = { "gaid-2" }
        revFox.collectDeviceIdentifiers()
        revFox.initialize(testContext, configuration())
        runCurrent()
        val sent = h.backend.customerCalls.fold(emptyMap<String, String>()) { merged, call -> merged + call.attributes.orEmpty() }
        assertEquals("gaid-2", sent["\$gaid"])
    }

    @Test fun attributionIdAlsoSendsTheAdvertisingId() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.advertisingIdReader = { "gaid-3" }
        revFox.setAdjustID("adjust-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("adjust-1", sent["\$adjust_id"])
        assertEquals("gaid-3", sent["\$gaid"])
    }

    @Test fun automaticCollectionCanBeTurnedOff() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.advertisingIdReader = { "gaid-4" }
        revFox.automaticDeviceIdentifierCollectionEnabled = false
        revFox.setAppsflyerID("af-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("af-1", sent["\$appsflyer_id"])
        assertNull(sent["\$gaid"])
    }

    @Test fun userIdsDoNotSendTheAdvertisingId() = runTest {
        val h = Harness()
        val revFox = launched(h)
        revFox.advertisingIdReader = { "gaid-5" }
        revFox.setAmplitudeUserID("amp-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("amp-1", sent["\$amplitude_user_id"])
        assertNull(sent["\$gaid"])
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceDetailsOptInTest {

    @Test fun deviceDetailsAndIpAreOnlySentAfterOptingIn() = runTest {
        val h = Harness()
        h.deviceAttributes = mapOf("\$platform" to "android", "\$device_model" to "Pixel 9", "\$os_version" to "14 (API 34)")
        val revFox = h.revFox(backgroundScope)
        revFox.initialize(testContext, configuration())
        runCurrent()
        val launch = h.backend.customerCalls.first().attributes!!
        assertNull(launch["\$device_model"])
        assertNull(launch["\$os_version"])
        assertNull(launch["\$ip"])

        revFox.advertisingIdReader = { null }
        revFox.collectDeviceIdentifiers()
        runCurrent()
        val sent = h.backend.customerCalls.drop(1).fold(emptyMap<String, String>()) { merged, call -> merged + call.attributes.orEmpty() }
        assertEquals("true", sent["\$ip"])
        assertEquals("Pixel 9", sent["\$device_model"])
        assertEquals("14 (API 34)", sent["\$os_version"])
    }
}
