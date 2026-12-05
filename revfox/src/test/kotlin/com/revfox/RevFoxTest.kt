package com.revfox

import android.app.Activity
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.billing.StorePricingPhase.Companion.FINITE_RECURRING
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.billing.StoreReplacement
import com.revfox.internal.obfuscatedAccountId
import com.revfox.internal.sha256
import com.revfox.internal.storage.StorageKeys
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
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
) {
    harness.launch(backgroundScope, configuration)
    runCurrent()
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
    @After fun reset() = resetRevFox()

    @Test fun cacheFromVersion010StillGrantsOffline() = runTest {
        val h = Harness()
        h.store.write(StorageKeys.API_KEY_HASH, "test-key".sha256())
        h.store.write(StorageKeys.CUSTOMER_ID, "a")
        h.store.write(StorageKeys.IS_ANONYMOUS, "1")
        h.store.write(
            StorageKeys.CACHED_CUSTOMER,
            """{"id":"a","isAnonymous":true,"benefits":["pro"],"purchases":[{"id":"GPA.1","productId":"pro:monthly",""" +
                """"store":"PLAY_STORE","environment":"PRODUCTION","benefits":["pro"],"isActive":true,"willRenew":true,""" +
                """"inGracePeriod":false,"ownership":"PURCHASED","purchasedAt":1000,"renewedAt":2000,"expiresAt":3000,""" +
                """"unsubscribedAt":null,"billingIssueDetectedAt":null}]}""",
        )
        h.backend.customerHandler = { throw IOException() }
        launched(h)

        val customer = RevFox.customer.value!!
        assertEquals(listOf("pro"), customer.benefits)
        val purchase = customer.purchases.single()
        assertEquals("pro:monthly", purchase.productId)
        assertEquals(listOf("pro"), purchase.benefits)
        assertEquals(1000L, purchase.purchasedAtMillis)
        assertEquals(2000L, purchase.renewedAtMillis)
        assertEquals(3000L, purchase.expiresAtMillis)
        assertNull(purchase.unsubscribedAtMillis)
    }

    @Test fun launchSyncsAnAnonymousCustomer() = runTest {
        val h = Harness()
        launched(h)
        val call = h.backend.customerCalls.single()
        assertEquals(RevFox.customerId, call.customerId)
        assertEquals("true", call.attributes!!["\$anonymous"])
        assertEquals("android", call.attributes!!["\$platform"])
        assertTrue(RevFox.customer.filterNotNull().first().isAnonymous)
    }

    @Test fun collectorAttachedBeforeInitializeSeesTheCustomer() = runTest {
        Harness().reset(backgroundScope)
        val seen = async(start = CoroutineStart.UNDISPATCHED) { RevFox.customer.filterNotNull().first() }
        RevFox.initialize(testContext, configuration())
        runCurrent()
        assertTrue(seen.await().isAnonymous)
    }

    @Test fun initializingTwiceThrows() = runTest {
        launched()
        expectError(RevFoxErrorCode.ALREADY_INITIALIZED) { RevFox.initialize(testContext, configuration()) }
    }

    @Test fun invalidConfigurationThrows() = runTest {
        Harness().reset(backgroundScope)
        expectError(RevFoxErrorCode.INSECURE_URL) {
            RevFox.initialize(testContext, configuration().copy(baseUrl = "http://localhost"))
        }
        assertFalse(RevFox.isInitialized)
    }

    @Test fun callsBeforeInitializeThrow() = runTest {
        Harness().reset(backgroundScope)
        expectError(RevFoxErrorCode.NOT_INITIALIZED) { RevFox.fetchProducts(listOf("pro")) }
        expectError(RevFoxErrorCode.NOT_INITIALIZED) { RevFox.setCustomer("alice") }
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
        launched(second, configuration(customerId = "alice"))
        assertEquals(listOf("pro"), RevFox.customer.value!!.benefits)
    }

    @Test fun relaunchAsAnotherCustomerDropsTheCachedOne() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        launched(h, configuration(customerId = "alice"))
        val second = Harness(store = h.store).also { it.backend.customerHandler = { throw httpError(503) } }
        launched(second, configuration(customerId = "bob"))
        assertNull(RevFox.customer.value)
    }

    @Test fun anApiKeyChangeWipesTheCache() = runTest {
        val h = Harness()
        launched(h, configuration(customerId = "alice"))
        val second = Harness(store = h.store)
        launched(second, configuration().copy(apiKey = "another-app"))
        assertTrue(RevFox.customer.value!!.isAnonymous)
        assertNotEquals("alice", RevFox.customerId)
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
    @After fun reset() = resetRevFox()

    @Test fun signInFromAnonymousCarriesItsPurchasesOver() = runTest {
        val h = Harness()
        launched(h)
        val anonymousId = RevFox.customerId!!
        h.storeClient.owned = listOf(storePurchase(accountId = anonymousId.obfuscatedAccountId()), storePurchase(token = "other", accountId = "bob".obfuscatedAccountId()))
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = if (h.backend.transferCalls.isEmpty()) emptyList() else listOf("pro")) }

        val customer = RevFox.setCustomer("alice")

        // No alias is sent: the backend no longer takes a previous id.
        assertEquals("alice", h.backend.customerCalls.last().customerId)
        assertEquals(listOf("alice" to "token-1"), h.backend.transferCalls)
        assertEquals(listOf("pro"), customer.benefits)
        assertEquals("alice", RevFox.customerId)
        runCurrent()
        assertNull(h.store.read(StorageKeys.CARRY_OVER_FROM))
    }

    @Test fun carryOverIsOnDiskBeforeTheTransfer() = runTest {
        val h = Harness()
        launched(h)
        val anonymousId = RevFox.customerId!!
        h.storeClient.owned = listOf(storePurchase(accountId = anonymousId.obfuscatedAccountId()))

        RevFox.setCustomer("alice")

        val disk = h.backend.diskAtTransfer.single()
        assertEquals(anonymousId, disk[StorageKeys.CARRY_OVER_FROM])
        assertEquals("alice", disk[StorageKeys.CUSTOMER_ID])
        assertEquals("0", disk[StorageKeys.IS_ANONYMOUS])
    }

    @Test fun carryOverThatFailedIsRetriedOnTheNextSync() = runTest {
        val h = Harness()
        launched(h)
        h.storeClient.owned = listOf(storePurchase(accountId = RevFox.customerId!!.obfuscatedAccountId()))
        h.backend.transferHandler = { _, _ -> throw IOException() }
        RevFox.setCustomer("alice")
        assertTrue(h.store.read(StorageKeys.CARRY_OVER_FROM) != null)

        h.backend.transferHandler = { c, _ -> com.revfox.internal.networking.TransferResponse(customerId = c) }
        h.foreground.enterForeground()
        runCurrent()
        assertEquals(2, h.backend.transferCalls.size)
        assertNull(h.store.read(StorageKeys.CARRY_OVER_FROM))
    }

    @Test fun switchingCustomersCarriesNothingOver() = runTest {
        val h = Harness()
        launched(h, configuration(customerId = "bob"))
        h.storeClient.owned = listOf(storePurchase(accountId = "bob".obfuscatedAccountId()))
        RevFox.setCustomer("alice")
        assertTrue(h.backend.transferCalls.isEmpty())
    }

    @Test fun sameIdIsANoOp() = runTest {
        val h = Harness()
        launched(h, configuration(customerId = "alice"))
        RevFox.setCustomer(" alice ")
        assertEquals(1, h.backend.customerCalls.size)
    }

    @Test fun concurrentSignInsRunOneAfterTheOther() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf(it.customerId)) }
        launched(h)
        val anonymousId = RevFox.customerId!!
        h.storeClient.owned = listOf(storePurchase(accountId = anonymousId.obfuscatedAccountId()))
        h.backend.customerDelayMs = 100

        val alice = async { RevFox.setCustomer("alice") }
        val bob = async { RevFox.setCustomer("bob") }
        alice.await()
        bob.await()

        assertEquals("bob", RevFox.customerId)
        assertEquals(listOf("bob"), RevFox.customer.value!!.benefits)
        // Bob signed in over Alice, not over the anonymous session, so its
        // purchases went to Alice alone.
        assertEquals(listOf("alice"), h.backend.transferCalls.map { it.first })
    }

    @Test fun failureLeavesIdentityUnchanged() = runTest {
        val h = Harness()
        launched(h)
        val anonymousId = RevFox.customerId
        h.backend.customerHandler = { throw httpError(503) }
        expectError(RevFoxErrorCode.HTTP_ERROR, httpStatus = 503) { RevFox.setCustomer("alice") }
        assertEquals(anonymousId, RevFox.customerId)
    }

    @Test fun emptyIdThrows() = runTest {
        launched()
        expectError(RevFoxErrorCode.INVALID_CUSTOMER_ID) { RevFox.setCustomer("   ") }
    }

    @Test fun clearMintsAFreshAnonymousCustomerWithoutTheNetwork() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        launched(h, configuration(customerId = "alice"))
        RevFox.clearCustomer()
        assertEquals(1, h.backend.customerCalls.size)
        assertTrue(RevFox.customer.value!!.isAnonymous)
        assertTrue(RevFox.customer.value!!.benefits.isEmpty())
        assertNotEquals("alice", RevFox.customerId)
    }

    @Test fun anonymousClearThrows() = runTest {
        launched()
        expectError(RevFoxErrorCode.ALREADY_ANONYMOUS) { RevFox.clearCustomer() }
    }

    @Test fun lateLaunchSyncDoesNotOverwriteANewerCustomer() = runTest {
        val h = Harness()
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf(it.customerId)) }
        h.reset(backgroundScope)
        RevFox.initialize(testContext, configuration())
        // The launch sync has not run yet.
        RevFox.setCustomer("alice")
        runCurrent()
        assertEquals(listOf("alice"), RevFox.customer.value!!.benefits)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AttributesTest {
    @After fun reset() = resetRevFox()

    @Test fun unchangedAttributesAreNotResent() = runTest {
        val h = Harness()
        launched(h)
        h.foreground.enterForeground()
        runCurrent()
        assertNull(h.backend.customerCalls.last().attributes)
    }

    @Test fun valuesSetBeforeInitializeAreSent() = runTest {
        val h = Harness()
        h.reset(backgroundScope)
        RevFox.attributes.setEmail("ada@example.com")
        RevFox.initialize(testContext, configuration())
        runCurrent()
        assertEquals("ada@example.com", h.backend.customerCalls.single().attributes!!["\$email"])
    }

    @Test fun setterSendsOnlyTheChange() = runTest {
        val h = Harness()
        launched(h)
        RevFox.attributes.set(mapOf("plan" to "team", "\$email" to "ignored"))
        runCurrent()
        assertEquals(mapOf("plan" to "team"), h.backend.customerCalls.last().attributes)
    }

    @Test fun nullClearsTheValue() = runTest {
        val h = Harness()
        launched(h)
        RevFox.attributes.setDisplayName("Ada")
        runCurrent()
        RevFox.attributes.setDisplayName(null)
        runCurrent()
        assertEquals("", h.backend.customerCalls.last().attributes!!["\$display_name"])
    }

    @Test fun failedValuesStayPending() = runTest {
        val h = Harness()
        launched(h)
        h.backend.customerHandler = { throw IOException() }
        RevFox.attributes.setPhoneNumber("+905551234567")
        runCurrent()
        h.backend.customerHandler = { customerResponse(it.customerId) }
        h.foreground.enterForeground()
        runCurrent()
        assertEquals("+905551234567", h.backend.customerCalls.last().attributes!!["\$phone_number"])
    }

    @Test fun signOutDropsPersonalValuesButKeepsDeviceOnes() = runTest {
        val h = Harness()
        launched(h, configuration(customerId = "alice"))
        RevFox.attributes.setEmail("ada@example.com")
        RevFox.attributes.setPushToken("fcm-token")
        runCurrent()
        RevFox.clearCustomer()
        RevFox.attributes.setCampaign("spring")
        runCurrent()
        val sent = h.backend.customerCalls.last().attributes!!
        assertEquals("fcm-token", sent["\$push_token"])
        assertFalse("\$email" in sent)
    }

    @Test fun settersDoNotWriteOnTheCallersThread() = runTest {
        val h = Harness()
        h.launch(backgroundScope, configuration())
        val writesBefore = h.store.writeCount
        RevFox.attributes.setEmail("a@b.c")
        assertEquals(writesBefore, h.store.writeCount)
        runCurrent()
        assertTrue(h.store.writeCount > writesBefore)
    }

    @Test fun burstOfSettersCostsAtMostTwoRequests() = runTest {
        val h = Harness()
        h.launch(backgroundScope, configuration())
        val before = h.backend.customerCalls.size
        repeat(20) { RevFox.attributes.setEmail("u$it@x.y") }
        runCurrent()
        assertTrue(h.backend.customerCalls.size - before <= 2)
        assertEquals("u19@x.y", h.backend.customerCalls.last().attributes!!["\$email"])
    }

    @Test fun everySetterWritesItsAttributeKey() = runTest {
        val h = Harness()
        launched(h)
        val a = RevFox.attributes
        val setters: List<Pair<String, (String) -> Unit>> = listOf(
            AttributeKey.EMAIL to a::setEmail,
            AttributeKey.DISPLAY_NAME to a::setDisplayName,
            AttributeKey.PHONE_NUMBER to a::setPhoneNumber,
            AttributeKey.PUSH_TOKEN to a::setPushToken,
            AttributeKey.GAID to a::setAdvertisingId,
            AttributeKey.MEDIA_SOURCE to a::setMediaSource,
            AttributeKey.CAMPAIGN to a::setCampaign,
            AttributeKey.AD_GROUP to a::setAdGroup,
            AttributeKey.AD to a::setAd,
            AttributeKey.KEYWORD to a::setKeyword,
            AttributeKey.CREATIVE to a::setCreative,
            AttributeKey.ADJUST_ID to a::setAdjustId,
            AttributeKey.APPSFLYER_ID to a::setAppsflyerId,
            AttributeKey.APPSTACK_ID to a::setAppstackId,
            AttributeKey.FB_ANON_ID to a::setFbAnonymousId,
            AttributeKey.FIREBASE_APP_INSTANCE_ID to a::setFirebaseAppInstanceId,
            AttributeKey.KOCHAVA_DEVICE_ID to a::setKochavaDeviceId,
            AttributeKey.SINGULAR_DEVICE_ID to a::setSingularDeviceId,
            AttributeKey.TENJIN_ID to a::setTenjinAnalyticsInstallationId,
            AttributeKey.AIRSHIP_CHANNEL_ID to a::setAirshipChannelId,
            AttributeKey.AMPLITUDE_DEVICE_ID to a::setAmplitudeDeviceId,
            AttributeKey.AMPLITUDE_USER_ID to a::setAmplitudeUserId,
            AttributeKey.MIXPANEL_DISTINCT_ID to a::setMixpanelDistinctId,
            AttributeKey.MPARTICLE_ID to a::setMparticleId,
            AttributeKey.ONESIGNAL_ID to a::setOnesignalId,
            AttributeKey.ONESIGNAL_USER_ID to a::setOnesignalUserId,
            AttributeKey.CLEVERTAP_ID to a::setCleverTapId,
            AttributeKey.POSTHOG_USER_ID to a::setPostHogUserId,
            AttributeKey.CUSTOMERIO_ID to a::setCustomerioId,
            AttributeKey.ITERABLE_USER_ID to a::setIterableUserId,
            AttributeKey.ITERABLE_CAMPAIGN_ID to a::setIterableCampaignId,
            AttributeKey.ITERABLE_TEMPLATE_ID to a::setIterableTemplateId,
            AttributeKey.BRAZE_ALIAS_NAME to a::setBrazeAliasName,
            AttributeKey.BRAZE_ALIAS_LABEL to a::setBrazeAliasLabel,
        )
        setters.forEach { (key, setter) -> setter("value-for-$key") }
        runCurrent()
        val sent = h.backend.customerCalls.drop(1).fold(emptyMap<String, String>()) { merged, call -> merged + call.attributes.orEmpty() }
        val expected = setters.associate { (key, _) -> key to "value-for-$key" }
        assertEquals(expected, sent.filterKeys { it in expected })
    }

    @Test fun signInKeepsAnonymousValues() = runTest {
        val h = Harness()
        launched(h)
        RevFox.attributes.set(mapOf("referrer" to "friend"))
        runCurrent()
        RevFox.setCustomer("alice")
        assertEquals("friend", h.backend.customerCalls.last().attributes!!["referrer"])
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseTest {
    @After fun reset() = resetRevFox()

    private val activity = Activity()

    private fun harness() = Harness().apply {
        storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"))))
    }

    private suspend fun monthly(): RevFoxBasePlan =
        (RevFox.fetchProducts(listOf("pro:monthly")).single() as RevFoxProduct.Subscription).basePlans.single()

    @Test fun fetchProductsFollowsTheRequestedIds() = runTest {
        val h = harness()
        h.storeClient.products += subscription(id = "max", offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y")))
        h.storeClient.products += oneTime()
        launched(h)
        val products = RevFox.fetchProducts(listOf("max", "coins", "pro:monthly", "unknown", "pro:missing"))
        assertEquals(listOf("max", "coins", "pro"), products.map { it.id })
        assertEquals(
            listOf("max:monthly", "max:yearly"),
            (products[0] as RevFoxProduct.Subscription).basePlans.map { it.storeId },
        )
        assertTrue(products[1] is RevFoxProduct.OneTime)
        assertEquals(listOf("monthly"), (products[2] as RevFoxProduct.Subscription).basePlans.map { it.id })
    }

    @Test fun requestingTwoBasePlansOfOneSubscriptionReturnsOneProduct() = runTest {
        val h = harness()
        h.storeClient.products += subscription(id = "max", offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y")))
        launched(h)
        val product = RevFox.fetchProducts(listOf("max:yearly", "max:monthly")).single() as RevFoxProduct.Subscription
        assertEquals(listOf("yearly", "monthly"), product.basePlans.map { it.id })
    }

    @Test fun fetchPackageResolvesStoreIds() = runTest {
        val h = harness()
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"))), oneTime())
        h.backend.packagesHandler = {
            com.revfox.internal.networking.PackagesResponse(
                packages = listOf(
                    com.revfox.internal.networking.PackageResponse("default", "Default", listOf("pro:monthly", "coins")),
                ),
                benefitsByProduct = mapOf("pro:monthly" to listOf("pro")),
            )
        }
        launched(h)
        val pkg = RevFox.fetchPackage("default")
        assertEquals(listOf("pro", "coins"), pkg.products.map { it.id })
        assertTrue(pkg.products.all { it.packageId == "default" })
        val plan = (pkg.products[0] as RevFoxProduct.Subscription).basePlans.single()
        assertEquals("monthly", plan.id)
        assertEquals("default", plan.packageId)
        expectError(RevFoxErrorCode.PACKAGE_NOT_FOUND) { RevFox.fetchPackage("missing") }
    }

    @Test fun purchaseAppliesTheFirstEligibleOfferAndAnonymousAccountId() = runTest {
        val h = harness()
        launched(h)
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))

        val result = RevFox.purchase(activity, monthly())

        assertTrue(result is RevFoxPurchaseResult.Success)
        assertEquals(Triple("pro", "token-monthly-trial", RevFox.customerId!!.obfuscatedAccountId()), h.storeClient.launches.single())
        assertEquals(listOf("token-1" to false), h.storeClient.completed)
    }

    @Test fun purchaseAppliesTheMostValuableOfferNotPlaysFirst() = runTest {
        val h = harness()
        val long = offer("monthly", "long", phases = listOf(phase(0, "P2W", FINITE_RECURRING, cycles = 1), phase(9_990_000)))
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"), long)))
        launched(h)
        RevFox.purchase(activity, monthly())
        assertEquals("token-monthly-long", h.storeClient.launches.single().second)
    }

    @Test fun purchaseWithoutOffersUsesTheBasePlan() = runTest {
        val h = harness()
        h.storeClient.products = listOf(subscription())
        launched(h)
        RevFox.purchase(activity, monthly())
        assertEquals("token-monthly", h.storeClient.launches.single().second)
    }

    @Test fun purchaseAppliesTheNamedOffer() = runTest {
        val h = harness()
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), trial("monthly"), trial("monthly", "winback"))))
        launched(h)
        val plan = monthly()
        RevFox.purchase(activity, plan, plan.offers.first { it.id == "winback" })
        assertEquals("token-monthly-winback", h.storeClient.launches.single().second)
    }

    @Test fun oneTimePurchase() = runTest {
        val h = harness()
        h.storeClient.products = listOf(oneTime())
        launched(h, configuration(customerId = "alice", consumables = setOf("coins")))
        h.backend.purchaseHandler = { c, _ -> purchaseResponse(c, "GPA.token-1", productId = "coins") }
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase(productId = "coins")))
        val product = RevFox.fetchProducts(listOf("coins")).single() as RevFoxProduct.OneTime

        val result = RevFox.purchase(activity, product, obfuscatedAccountId = "account-7")

        assertTrue(result is RevFoxPurchaseResult.Success)
        assertEquals(Triple("coins", null, "account-7"), h.storeClient.launches.single())
        assertEquals(listOf("coins"), h.backend.purchaseProductIds)
        assertEquals(listOf("token-1" to true), h.storeClient.completed)
    }

    @Test fun ledgerIsWrittenBeforeCompleting() = runTest {
        val h = harness()
        launched(h)
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        RevFox.purchase(activity, monthly())
        assertTrue(h.storeClient.ledgerAtComplete.single()!!.contains("token-1"))
    }

    @Test fun identityIsOnDiskBeforePlayHoldsThePurchase() = runTest {
        val h = harness()
        launched(h, configuration(customerId = "alice"))
        RevFox.clearCustomer()
        val anonymousId = RevFox.customerId!!

        RevFox.purchase(activity, monthly())

        assertEquals(anonymousId.obfuscatedAccountId(), h.storeClient.launches.single().third)
        val disk = h.storeClient.diskAtLaunch.single()
        assertEquals(anonymousId, disk[StorageKeys.CUSTOMER_ID])
        assertEquals("1", disk[StorageKeys.IS_ANONYMOUS])
    }

    @Test fun purchaseWithoutBackendStillSucceeds() = runTest {
        val h = harness()
        launched(h, configuration(customerId = "alice"))
        h.backend.purchaseHandler = { _, _ -> throw IOException() }
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))

        val result = RevFox.purchase(activity, monthly()) as RevFoxPurchaseResult.Success

        assertEquals("pro:monthly", result.purchase.productId)
        assertTrue(result.purchase.purchasedAtMillis > 0)
        assertEquals("pro:monthly", result.customer.purchases.single().productId)
        // Left for a later launch to report.
        assertTrue(h.storeClient.completed.isEmpty())
        assertEquals("alice".obfuscatedAccountId(), h.storeClient.launches.single().third)
    }

    @Test fun rejectedPurchaseThrows() = runTest {
        val h = harness()
        launched(h)
        h.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase()))
        val plan = monthly()
        expectError(RevFoxErrorCode.HTTP_ERROR, httpStatus = 422) { RevFox.purchase(activity, plan) }
    }

    @Test fun aStoreFailureKeepsItsOwnCause() = runTest {
        val h = harness()
        launched(h)
        val playFailure = IllegalStateException("billing service disconnected")
        h.storeClient.launchResult = StorePurchaseFlowResult.Failed(
            RevFoxException(RevFoxErrorCode.PURCHASE_FAILED, "Play failed.", cause = playFailure, playResponseCode = 6),
        )
        val plan = monthly()
        try {
            RevFox.purchase(activity, plan)
            fail("expected PURCHASE_FAILED")
        } catch (e: RevFoxException) {
            assertEquals(RevFoxErrorCode.PURCHASE_FAILED, e.code)
            assertEquals(6, e.playResponseCode)
            assertEquals("pro:monthly", e.productId)
            assertTrue(e.cause === playFailure)
        }
    }

    @Test fun pendingAndCancelledAreResults() = runTest {
        val h = harness()
        launched(h)
        val plan = monthly()
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase(isPending = true)))
        assertEquals(RevFoxPurchaseResult.Pending, RevFox.purchase(activity, plan))
        h.storeClient.launchResult = StorePurchaseFlowResult.Cancelled
        assertEquals(RevFoxPurchaseResult.UserCancelled, RevFox.purchase(activity, plan))
        assertTrue(h.backend.purchaseCalls.isEmpty())
    }

    @Test fun anIneligibleOfferThrows() = runTest {
        val h = harness()
        launched(h)
        val plan = monthly()
        val offer = plan.offers.first().copy(id = "gone")
        expectError(RevFoxErrorCode.OFFER_NOT_FOUND) { RevFox.purchase(activity, plan, offer) }
        assertTrue(h.storeClient.launches.isEmpty())
    }

    @Test fun personalizedPriceReachesPlay() = runTest {
        val h = harness()
        h.storeClient.products += oneTime()
        launched(h)
        RevFox.purchase(activity, monthly(), isPersonalizedPrice = true)
        RevFox.purchase(activity, RevFox.fetchProducts(listOf("coins")).single() as RevFoxProduct.OneTime)
        assertEquals(listOf(true, false), h.storeClient.launchRequests.map { it.isPersonalizedPrice })
    }

    @Test fun replacementPassesTheOldTokenAndEachMode() = runTest {
        val h = harness()
        h.storeClient.products += subscription(id = "basic")
        h.storeClient.owned = listOf(storePurchase(token = "old-token", productId = "basic"))
        launched(h, configuration(customerId = "alice"))
        for (mode in RevFoxReplacementMode.entries) {
            RevFox.purchase(
                activity, monthly(), obfuscatedAccountId = "account-7",
                replacing = RevFoxSubscriptionReplacement("basic:monthly", mode),
            )
        }
        assertEquals(
            RevFoxReplacementMode.entries.map { StoreReplacement("basic", "old-token", it) },
            h.storeClient.launchRequests.map { it.replacement },
        )
        assertTrue(h.storeClient.launchRequests.all { it.obfuscatedAccountId == "account-7" })
    }

    @Test fun accountIdIsTheHashedCustomerId() = runTest {
        // The value the backend computes: base64 of SHA-256.
        assertEquals("K9gGyX8OAK8aH8Myj6djqSaXI8jbj6xPk69x2xhtbpA=", "alice".obfuscatedAccountId())

        val h = harness()
        h.storeClient.products += oneTime()
        launched(h, configuration(customerId = "alice"))
        RevFox.purchase(activity, monthly())
        RevFox.purchase(activity, RevFox.fetchProducts(listOf("coins")).single() as RevFoxProduct.OneTime)
        assertEquals(
            listOf("alice".obfuscatedAccountId(), "alice".obfuscatedAccountId()),
            h.storeClient.launchRequests.map { it.obfuscatedAccountId },
        )
    }

    @Test fun noAccountIdForAPlanChangeOrAnOwnedSubscription() = runTest {
        // Play rejects a subscription purchase whose account id differs from
        // the one on the subscription it replaces.
        val h = harness()
        h.storeClient.products += subscription(id = "basic")
        h.storeClient.owned = listOf(storePurchase(token = "old-token", productId = "basic"))
        launched(h, configuration(customerId = "alice"))
        RevFox.purchase(
            activity, monthly(),
            replacing = RevFoxSubscriptionReplacement("basic:monthly", RevFoxReplacementMode.entries.first()),
        )
        h.storeClient.owned = listOf(storePurchase(token = "pro-token", productId = "pro"))
        RevFox.purchase(activity, monthly())
        assertEquals(listOf<String?>(null, null), h.storeClient.launchRequests.map { it.obfuscatedAccountId })
    }

    @Test fun switchingBasePlanWithinOneSubscriptionReplacesIt() = runTest {
        val h = harness()
        h.storeClient.products = listOf(subscription(offers = listOf(basePlan("monthly"), basePlan("yearly", "P1Y"))))
        h.storeClient.owned = listOf(storePurchase(token = "monthly-token", productId = "pro"))
        h.storeClient.launchResult = StorePurchaseFlowResult.Purchased(listOf(storePurchase(token = "yearly-token", orderId = "GPA.yearly-token")))
        launched(h)
        val yearly = (RevFox.fetchProducts(listOf("pro:yearly")).single() as RevFoxProduct.Subscription).basePlans.single()

        val result = RevFox.purchase(
            activity, yearly,
            replacing = RevFoxSubscriptionReplacement("pro:monthly", RevFoxReplacementMode.DEFERRED),
        )

        assertTrue(result is RevFoxPurchaseResult.Success)
        assertEquals("monthly-token", h.storeClient.launchRequests.single().replacement?.oldPurchaseToken)
        // A replacement is a new purchase in Play's eyes, deferred or not, and must be acknowledged.
        assertEquals(listOf("yearly-token" to false), h.storeClient.completed)
    }

    @Test fun replacingASubscriptionThisAccountDoesNotOwnThrows() = runTest {
        val h = harness()
        launched(h)
        expectError(RevFoxErrorCode.OLD_SUBSCRIPTION_NOT_FOUND) {
            RevFox.purchase(activity, monthly(), replacing = RevFoxSubscriptionReplacement("basic", RevFoxReplacementMode.CHARGE_FULL_PRICE))
        }
        assertTrue(h.storeClient.launches.isEmpty())
    }

    @Test fun inAppMessagesShowOnTheFirstResumedActivity() = runTest {
        val h = harness()
        launched(h)
        runCurrent()
        val calls = h.backend.customerCalls.size

        h.activities.resume(activity)
        assertEquals(listOf(activity), h.storeClient.inAppMessageActivities)

        h.storeClient.inAppMessageStatusUpdated!!.invoke()
        runCurrent()
        assertEquals(calls + 1, h.backend.customerCalls.size)
    }

    @Test fun inAppMessagesCanBeLeftToTheApp() = runTest {
        val h = harness()
        launched(h, configuration().copy(showInAppMessagesAutomatically = false))
        assertFalse(h.activities.isWaiting)
        RevFox.showInAppMessages(activity)
        assertEquals(listOf(activity), h.storeClient.inAppMessageActivities)
    }

    @Test fun myAppModeRefusesToPurchase() = runTest {
        val h = harness()
        launched(h, configuration(completedBy = PurchasesCompletedBy.MY_APP))
        val plan = monthly()
        try {
            RevFox.purchase(activity, plan)
            fail("expected PURCHASE_UNAVAILABLE")
        } catch (e: RevFoxException) {
            assertEquals(RevFoxErrorCode.PURCHASE_UNAVAILABLE, e.code)
            assertTrue("syncPurchase" in e.message.orEmpty())
            assertTrue("PurchasesCompletedBy.MY_APP" in e.message.orEmpty())
        }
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
        launched(h)
        h.storeClient.owned = listOf(storePurchase())
        h.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        assertEquals(listOf("pro"), RevFox.restorePurchases().benefits)
        assertEquals(listOf("pro"), RevFox.customer.value!!.benefits)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceIdentifiersTest {
    @After fun reset() = resetRevFox()

    /** Everything sent after launch, merged. */
    private fun Harness.sentAfterLaunch(): Map<String, String> =
        backend.customerCalls.drop(1).fold(emptyMap()) { merged, call -> merged + call.attributes.orEmpty() }

    @Test fun collectingSendsTheAdvertisingId() = runTest {
        val h = Harness()
        launched(h)
        RevFox.advertisingIdReader = { "gaid-1" }
        RevFox.attributes.collectDeviceIdentifiers()
        runCurrent()
        assertEquals("gaid-1", h.sentAfterLaunch()["\$gaid"])
    }

    @Test fun nothingIsSentWithoutAnAdvertisingId() = runTest {
        val h = Harness()
        launched(h)
        RevFox.advertisingIdReader = { null }
        RevFox.attributes.collectDeviceIdentifiers()
        runCurrent()
        assertNull(h.sentAfterLaunch()["\$gaid"])
    }

    @Test fun collectingBeforeInitializeWaitsForIt() = runTest {
        val h = Harness()
        h.reset(backgroundScope)
        RevFox.advertisingIdReader = { "gaid-2" }
        RevFox.attributes.collectDeviceIdentifiers()
        RevFox.initialize(testContext, configuration())
        runCurrent()
        val sent = h.backend.customerCalls.fold(emptyMap<String, String>()) { merged, call -> merged + call.attributes.orEmpty() }
        assertEquals("gaid-2", sent["\$gaid"])
    }

    @Test fun attributionIdAlsoSendsTheAdvertisingId() = runTest {
        val h = Harness()
        launched(h)
        RevFox.advertisingIdReader = { "gaid-3" }
        RevFox.attributes.setAdjustId("adjust-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("adjust-1", sent["\$adjust_id"])
        assertEquals("gaid-3", sent["\$gaid"])
    }

    @Test fun automaticCollectionCanBeTurnedOff() = runTest {
        val h = Harness()
        launched(h)
        RevFox.advertisingIdReader = { "gaid-4" }
        RevFox.attributes.automaticDeviceIdentifierCollectionEnabled = false
        RevFox.attributes.setAppsflyerId("af-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("af-1", sent["\$appsflyer_id"])
        assertNull(sent["\$gaid"])
    }

    @Test fun userIdsDoNotSendTheAdvertisingId() = runTest {
        val h = Harness()
        launched(h)
        RevFox.advertisingIdReader = { "gaid-5" }
        RevFox.attributes.setAmplitudeUserId("amp-1")
        runCurrent()
        val sent = h.sentAfterLaunch()
        assertEquals("amp-1", sent["\$amplitude_user_id"])
        assertNull(sent["\$gaid"])
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class DeviceDetailsOptInTest {
    @After fun reset() = resetRevFox()

    @Test fun deviceDetailsAndIpAreOnlySentAfterOptingIn() = runTest {
        val h = Harness()
        h.deviceAttributes = mapOf("\$platform" to "android", "\$device_model" to "Pixel 9", "\$os_version" to "14 (API 34)")
        h.reset(backgroundScope)
        RevFox.initialize(testContext, configuration())
        runCurrent()
        val launch = h.backend.customerCalls.first().attributes!!
        assertNull(launch["\$device_model"])
        assertNull(launch["\$os_version"])
        assertNull(launch["\$ip"])

        RevFox.advertisingIdReader = { null }
        RevFox.attributes.collectDeviceIdentifiers()
        runCurrent()
        val sent = h.backend.customerCalls.drop(1).fold(emptyMap<String, String>()) { merged, call -> merged + call.attributes.orEmpty() }
        assertEquals("true", sent["\$ip"])
        assertEquals("Pixel 9", sent["\$device_model"])
        assertEquals("14 (API 34)", sent["\$os_version"])
    }
}
