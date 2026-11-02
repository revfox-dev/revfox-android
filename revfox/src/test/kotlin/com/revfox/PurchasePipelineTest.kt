package com.revfox

import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.purchases.PurchaseContext
import com.revfox.internal.purchases.PurchaseRestorer
import com.revfox.internal.purchases.PurchaseLinker
import com.revfox.internal.networking.toPublic
import com.revfox.internal.purchases.PurchaseObserver
import com.revfox.internal.purchases.PurchaseSubmitter
import com.revfox.internal.purchases.PurchaseSubmitter.Outcome
import com.revfox.internal.purchases.shortHash
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.PurchaseLedger
import com.revfox.internal.storage.WriteBehindStore
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException

internal class Pipeline(consumables: Set<String> = emptySet()) {
    val backend = FakeBackend()
    val store = FakeStoreClient()
    val ledger = PurchaseLedger(InMemoryStore())
    val benefitMap = BenefitMap(InMemoryStore())
    val submitter = PurchaseSubmitter(backend, ledger, benefitMap, store, consumables, awaitDiskWrites = {})
    val linker = PurchaseLinker(backend, submitter)
    var context: PurchaseContext? = PurchaseContext("alice", false, RevFoxEnvironment.PRODUCTION, true)
    val restorer = PurchaseRestorer(store, linker, backend, ledger) { context }

    suspend fun submit(purchase: StorePurchaseAlias = storePurchase(), customerId: String = "alice", completes: Boolean = true) =
        submitter.submit(purchase, customerId, isAnonymous = false, completesPurchases = completes)
}

private typealias StorePurchaseAlias = com.revfox.internal.billing.StorePurchase

class PurchaseSubmitterTest {

    @Test fun backendDoublesBecomeBigDecimals() {
        val p = purchaseResponse("alice", "GPA.1").let { it.copy(transaction = it.transaction.copy(price = 9.99)) }
            .transaction.toPublic("token")
        assertEquals(java.math.BigDecimal("9.99"), p.price)
        assertEquals(1_000L, p.purchasedAtMillis)
    }

    @Test fun confirmedPurchaseIsCompleted() = runTest {
        val p = Pipeline()
        val outcome = p.submit()
        assertTrue(outcome is Outcome.Recorded)
        assertEquals(listOf("token-1" to false), p.store.completed)
        assertTrue(p.ledger.entry("token-1")!!.isSynced)
    }

    @Test fun ledgerIsOnDiskWhenSubmitReturns() = runTest {
        val disk = InMemoryStore()
        val store = WriteBehindStore(disk, backgroundScope, StandardTestDispatcher(testScheduler))
        val backend = FakeBackend().apply { purchaseHandler = { _, _ -> throw IOException() } }
        val submitter = PurchaseSubmitter(backend, PurchaseLedger(store), BenefitMap(store), FakeStoreClient(), emptySet(), store::flush)

        val outcome = submitter.submit(storePurchase(), "alice", isAnonymous = false, completesPurchases = false, presentedPackageId = "default")

        assertTrue(outcome is Outcome.Deferred)
        assertEquals("default", PurchaseLedger(disk).entry("token-1")!!.packageId)
    }

    @Test fun renewalOrderIdConfirmsByItsChain() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { c, _ -> purchaseResponse(c, "GPA.1..3", originalTransactionId = "GPA.1") }
        assertTrue(p.submit(storePurchase(orderId = "GPA.1")) is Outcome.Recorded)
    }

    @Test fun purchaseWithoutOrderIdConfirmsByTokenHash() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { c, t -> purchaseResponse(c, "other", originalTransactionId = shortHash(t)) }
        assertTrue(p.submit(storePurchase(orderId = null)) is Outcome.Recorded)
    }

    @Test fun unconfirmedPurchaseIsNotCompleted() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { c, _ -> purchaseResponse(c, "GPA.someone-else") }
        assertTrue(p.submit() is Outcome.Unconfirmed)
        assertTrue(p.store.completed.isEmpty())
    }

    @Test fun rejectedPurchaseIsCompleted() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        assertTrue(p.submit() is Outcome.Rejected)
        assertEquals(1, p.store.completed.size)
        assertEquals(null, p.ledger.entry("token-1"))
    }

    @Test fun unexplainedBadRequestDefers() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw httpError(400, "play store service account credentials are required") }
        assertTrue(p.submit() is Outcome.Deferred)
        assertTrue(p.store.completed.isEmpty())
    }

    @Test fun networkFailureDefers() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw IOException("offline") }
        val outcome = p.submit()
        assertTrue(outcome is Outcome.Deferred)
        assertEquals(RevFoxErrorCode.NETWORK_FAILURE, (outcome as Outcome.Deferred).error.code)
        assertTrue(p.store.completed.isEmpty())
        assertFalse(p.ledger.entry("token-1")!!.isSynced)
    }

    @Test fun alreadyRecordedIsNotResent() = runTest {
        val p = Pipeline()
        p.submit()
        assertEquals(Outcome.AlreadyRecorded, p.submit())
        assertEquals(1, p.backend.purchaseCalls.size)
        assertEquals(2, p.store.completed.size)
    }

    @Test fun replayForDifferentCustomerIsSent() = runTest {
        val p = Pipeline()
        p.submit(customerId = "anon")
        p.submit(customerId = "alice")
        assertEquals(listOf("anon", "alice"), p.backend.purchaseCalls.map { it.first })
    }

    @Test fun myAppModeNeverCompletes() = runTest {
        val p = Pipeline()
        p.submit(completes = false)
        p.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        p.submit(storePurchase(token = "token-2", orderId = "GPA.token-2"), completes = false)
        assertTrue(p.store.completed.isEmpty())
    }

    @Test fun consumablesAreConsumed() = runTest {
        val p = Pipeline(consumables = setOf("coins"))
        p.submit(storePurchase(productId = "coins"))
        assertEquals(listOf("token-1" to true), p.store.completed)
    }

    @Test fun benefitsAreLearnedFromConfirmedPurchases() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { c, t ->
            purchaseResponse(
                c, "GPA.$t",
                productId = "pro:monthly",
                benefits = listOf("pro"),
                purchases = listOf(statusResponse("pro:yearly", listOf("pro", "extra"))),
            )
        }
        p.submit()
        assertEquals(listOf("pro"), p.benefitMap.benefits("pro:monthly"))
        assertEquals(listOf("pro", "extra"), p.benefitMap.benefits("pro:yearly"))
    }
}

class PurchaseLinkerTest {

    @Test fun transferLinks() = runTest {
        val p = Pipeline()
        assertEquals(PurchaseLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
        assertEquals(listOf("alice" to "token-1"), p.backend.transferCalls)
    }

    @Test fun alreadyOwnedLinks() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw httpError(400, "transaction already belongs to customer") }
        assertEquals(PurchaseLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
    }

    @Test fun unknownFallsBackToPurchaseIgnoringLedgerWithoutCompleting() = runTest {
        val p = Pipeline()
        p.ledger.markPending("token-1", "alice")
        p.ledger.markSynced("token-1")
        p.backend.transferHandler = { _, _ -> throw httpError(400, "transaction not found") }
        assertEquals(PurchaseLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
        assertEquals(1, p.backend.purchaseCalls.size)
        assertTrue(p.store.completed.isEmpty())
    }

    @Test fun offlineDefers() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw IOException() }
        assertTrue(p.linker.link(storePurchase(), "alice", false) is PurchaseLinker.Outcome.Deferred)
    }

    @Test fun permanentRejectionIsReported() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw httpError(422) }
        assertTrue(p.linker.link(storePurchase(), "alice", false) is PurchaseLinker.Outcome.Rejected)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class PurchaseObserverTest {

    private fun observer(p: Pipeline, customers: MutableList<RevFoxCustomer>) =
        PurchaseObserver(p.store, p.submitter, { p.context }) { customers += it }

    @Test fun replayReportsUncompletedPurchases() = runTest {
        val p = Pipeline()
        val customers = mutableListOf<RevFoxCustomer>()
        p.store.uncompleted = listOf(storePurchase())
        observer(p, customers).replayUncompleted()
        assertEquals(1, p.backend.purchaseCalls.size)
        assertEquals(1, customers.size)
    }

    @Test fun replayIsSkippedWhenMyAppCompletes() = runTest {
        val p = Pipeline()
        p.context = p.context!!.copy(completesPurchases = false)
        p.store.uncompleted = listOf(storePurchase())
        observer(p, mutableListOf()).replayUncompleted()
        assertTrue(p.backend.purchaseCalls.isEmpty())
    }

    @Test fun replayDoesNothingWithoutContext() = runTest {
        val p = Pipeline()
        p.context = null
        p.store.uncompleted = listOf(storePurchase())
        observer(p, mutableListOf()).replayUncompleted()
        assertTrue(p.backend.purchaseCalls.isEmpty())
    }

    @Test fun streamedPurchasesAreReportedButPendingOnesWait() = runTest {
        val p = Pipeline()
        val customers = mutableListOf<RevFoxCustomer>()
        observer(p, customers).start(backgroundScope)
        runCurrent()
        p.store.updates.emit(listOf(storePurchase(token = "pending", isPending = true), storePurchase()))
        runCurrent()
        assertEquals(listOf("alice" to "token-1"), p.backend.purchaseCalls)
        assertEquals(1, customers.size)
    }

    @Test fun deferredReplayEmitsNothing() = runTest {
        val p = Pipeline()
        val customers = mutableListOf<RevFoxCustomer>()
        p.backend.purchaseHandler = { _, _ -> throw IOException() }
        p.store.uncompleted = listOf(storePurchase())
        observer(p, customers).replayUncompleted()
        assertTrue(customers.isEmpty())
    }
}

class PurchaseRestorerTest {

    @Test fun linkedPurchaseIsReturned() = runTest {
        val p = Pipeline()
        p.store.owned = listOf(storePurchase())
        p.backend.customerHandler = { customerResponse(it.customerId, benefits = listOf("pro")) }
        assertEquals(listOf("pro"), p.restorer.restore().benefits)
        assertEquals(1, p.backend.transferCalls.size)
    }

    @Test fun nothingToRestoreIsAnAnswer() = runTest {
        val p = Pipeline()
        assertEquals("alice", p.restorer.restore().id)
    }

    @Test fun totalFailureThrows() = runTest {
        val p = Pipeline()
        p.store.owned = listOf(storePurchase())
        p.backend.transferHandler = { _, _ -> throw httpError(500) }
        try {
            p.restorer.restore()
            fail()
        } catch (e: RevFoxException) {
            assertEquals(RevFoxErrorCode.HTTP_ERROR, e.code)
            assertEquals(500, e.httpStatus)
        }
    }

    @Test fun partialSuccessReturns() = runTest {
        val p = Pipeline()
        p.store.owned = listOf(storePurchase(), storePurchase(token = "token-2"))
        p.backend.transferHandler = { _, t -> if (t == "token-2") throw httpError(500) else com.revfox.internal.networking.TransferResponse() }
        assertEquals("alice", p.restorer.restore().id)
    }

    @Test fun readBackFailureThrows() = runTest {
        val p = Pipeline()
        p.backend.customerHandler = { throw httpError(503) }
        try {
            p.restorer.restore()
            fail()
        } catch (e: RevFoxException) {
            assertEquals(RevFoxErrorCode.HTTP_ERROR, e.code)
            assertEquals(503, e.httpStatus)
        }
    }

    @Test fun uninitializedThrows() = runTest {
        val p = Pipeline()
        p.context = null
        try {
            p.restorer.restore()
            fail()
        } catch (e: RevFoxException) {
            assertEquals(RevFoxErrorCode.NOT_INITIALIZED, e.code)
        }
    }

    @Test fun carryOverMovesOnlyThePreviousSessionsPurchases() = runTest {
        val p = Pipeline()
        p.ledger.markPending("seen", "anon")
        p.store.owned = listOf(
            storePurchase(token = "bought", accountId = "anon"),
            storePurchase(token = "seen"),
            storePurchase(token = "someone-else", accountId = "bob"),
        )
        val result = p.restorer.carryOver("anon", p.context!!)
        assertEquals(2, result.linked)
        assertTrue(result.isComplete)
        assertEquals(setOf("bought", "seen"), p.backend.transferCalls.map { it.second }.toSet())
    }

    @Test fun carryOverThatCouldNotReachTheBackendIsIncomplete() = runTest {
        val p = Pipeline()
        p.store.owned = listOf(storePurchase(accountId = "anon"))
        p.backend.transferHandler = { _, _ -> throw IOException() }
        assertFalse(p.restorer.carryOver("anon", p.context!!).isComplete)
    }
}

class OfflineCustomerBuilderTest {
    private val benefitMap = BenefitMap(InMemoryStore())
    private val builder = OfflineCustomerBuilder(benefitMap)

    private fun build(cached: RevFoxCustomer? = null, owned: List<StorePurchaseAlias> = emptyList(), including: StorePurchaseAlias? = null) =
        builder.build("alice", false, RevFoxEnvironment.PRODUCTION, cached, owned, including)

    private fun cachedStatus(productId: String, benefits: List<String>, isActive: Boolean = true) = RevFoxOwnedPurchase(
        id = "x", productId = productId, store = "PLAY_STORE", environment = RevFoxEnvironment.PRODUCTION,
        benefits = benefits, isActive = isActive, willRenew = false, inGracePeriod = true,
        purchasedAtMillis = 0, renewedAtMillis = 5,
        expiresAtMillis = 10, unsubscribedAtMillis = null, billingIssueDetectedAtMillis = null,
    )

    @Test fun benefitsComeFromTheLearnedMap() {
        benefitMap.merge(mapOf("pro:monthly" to listOf("pro")))
        val customer = build(including = storePurchase(productId = "pro:monthly"))
        assertEquals(listOf("pro"), customer.benefits)
        assertEquals("PLAY_STORE", customer.purchases.single().store)
    }

    @Test fun unknownProductHasNoBenefits() {
        assertTrue(build(including = storePurchase(productId = "mystery")).benefits.isEmpty())
    }

    @Test fun serverOnlyFieldsAreCarriedOver() {
        val cached = RevFoxCustomer("alice", false, listOf("pro"), listOf(cachedStatus("pro:monthly", listOf("pro"))))
        val status = build(cached = cached, owned = listOf(storePurchase(productId = "pro"))).purchases.single()
        // Play named only the product; the snapshot named the base plan.
        assertEquals("pro:monthly", status.productId)
        assertEquals(listOf("pro"), status.benefits)
        assertTrue(status.isActive)
        assertFalse(status.willRenew)
        assertTrue(status.inGracePeriod)
        assertEquals(10L, status.expiresAtMillis)
    }

    @Test fun unrelatedCachedPurchasesSurvive() {
        val cached = RevFoxCustomer("alice", false, listOf("old"), listOf(cachedStatus("old:yearly", listOf("old"), isActive = false)))
        val customer = build(cached = cached, including = storePurchase(productId = "pro"))
        assertEquals(2, customer.purchases.size)
        assertTrue("old" !in customer.benefits)
    }

    @Test fun noDuplicateWhenAlsoOwned() {
        val purchase = storePurchase()
        assertEquals(1, build(owned = listOf(purchase), including = purchase).purchases.size)
    }
}
