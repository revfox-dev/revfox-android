package com.revfox

import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.purchases.PurchaseContext
import com.revfox.internal.purchases.PurchaseRestorer
import com.revfox.internal.purchases.TransactionLinker
import com.revfox.internal.purchases.TransactionObserver
import com.revfox.internal.purchases.TransactionSubmitter
import com.revfox.internal.purchases.TransactionSubmitter.Outcome
import com.revfox.internal.purchases.shortHash
import com.revfox.internal.storage.PreferencesBenefitMapStore
import com.revfox.internal.storage.PreferencesTransactionLedger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.util.Date

internal class Pipeline(consumables: Set<String> = emptySet()) {
    val backend = FakeBackend()
    val store = FakeStoreClient()
    val ledger = PreferencesTransactionLedger(InMemoryStore())
    val benefitMap = PreferencesBenefitMapStore(InMemoryStore())
    val submitter = TransactionSubmitter(backend, ledger, benefitMap, store, consumables)
    val linker = TransactionLinker(backend, submitter)
    var context: PurchaseContext? = PurchaseContext("alice", false, RevFoxEnvironment.PRODUCTION, true)
    val restorer = PurchaseRestorer(store, linker, backend, ledger) { context }

    suspend fun submit(purchase: StorePurchaseAlias = storePurchase(), customerId: String = "alice", finishes: Boolean = true) =
        submitter.submit(purchase, customerId, isAnonymous = false, finishesTransactions = finishes)
}

private typealias StorePurchaseAlias = com.revfox.internal.billing.StorePurchase

class TransactionSubmitterTest {

    @Test fun confirmedPurchaseIsFinished() = runTest {
        val p = Pipeline()
        val outcome = p.submit()
        assertTrue(outcome is Outcome.Recorded)
        assertEquals(listOf("token-1" to false), p.store.finished)
        assertTrue(p.ledger.entry("token-1")!!.isSynced)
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

    @Test fun unconfirmedPurchaseIsNotFinished() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { c, _ -> purchaseResponse(c, "GPA.someone-else") }
        assertTrue(p.submit() is Outcome.Unconfirmed)
        assertTrue(p.store.finished.isEmpty())
    }

    @Test fun rejectedPurchaseIsFinished() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        assertTrue(p.submit() is Outcome.Rejected)
        assertEquals(1, p.store.finished.size)
        assertEquals(null, p.ledger.entry("token-1"))
    }

    @Test fun unexplainedBadRequestDefers() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw httpError(400, "play store service account credentials are required") }
        assertTrue(p.submit() is Outcome.Deferred)
        assertTrue(p.store.finished.isEmpty())
    }

    @Test fun networkFailureDefers() = runTest {
        val p = Pipeline()
        p.backend.purchaseHandler = { _, _ -> throw IOException("offline") }
        val outcome = p.submit()
        assertTrue(outcome is Outcome.Deferred)
        assertEquals("network_failure", (outcome as Outcome.Deferred).error.code)
        assertTrue(p.store.finished.isEmpty())
        assertFalse(p.ledger.entry("token-1")!!.isSynced)
    }

    @Test fun alreadyRecordedIsNotResent() = runTest {
        val p = Pipeline()
        p.submit()
        assertEquals(Outcome.AlreadyRecorded, p.submit())
        assertEquals(1, p.backend.purchaseCalls.size)
        assertEquals(2, p.store.finished.size)
    }

    @Test fun replayForDifferentCustomerIsSent() = runTest {
        val p = Pipeline()
        p.submit(customerId = "anon")
        p.submit(customerId = "alice")
        assertEquals(listOf("anon", "alice"), p.backend.purchaseCalls.map { it.first })
    }

    @Test fun observerModeNeverFinishes() = runTest {
        val p = Pipeline()
        p.submit(finishes = false)
        p.backend.purchaseHandler = { _, _ -> throw httpError(422) }
        p.submit(storePurchase(token = "token-2", orderId = "GPA.token-2"), finishes = false)
        assertTrue(p.store.finished.isEmpty())
    }

    @Test fun consumablesAreConsumed() = runTest {
        val p = Pipeline(consumables = setOf("coins"))
        p.submit(storePurchase(productId = "coins"))
        assertEquals(listOf("token-1" to true), p.store.finished)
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

class TransactionLinkerTest {

    @Test fun transferLinks() = runTest {
        val p = Pipeline()
        assertEquals(TransactionLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
        assertEquals(listOf("alice" to "token-1"), p.backend.transferCalls)
    }

    @Test fun alreadyOwnedLinks() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw httpError(400, "transaction already belongs to customer") }
        assertEquals(TransactionLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
    }

    @Test fun unknownFallsBackToPurchaseIgnoringLedgerWithoutFinishing() = runTest {
        val p = Pipeline()
        p.ledger.markPending("token-1", "alice")
        p.ledger.markSynced("token-1")
        p.backend.transferHandler = { _, _ -> throw httpError(400, "transaction not found") }
        assertEquals(TransactionLinker.Outcome.Linked, p.linker.link(storePurchase(), "alice", false))
        assertEquals(1, p.backend.purchaseCalls.size)
        assertTrue(p.store.finished.isEmpty())
    }

    @Test fun offlineDefers() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw IOException() }
        assertTrue(p.linker.link(storePurchase(), "alice", false) is TransactionLinker.Outcome.Deferred)
    }

    @Test fun permanentRejectionIsReported() = runTest {
        val p = Pipeline()
        p.backend.transferHandler = { _, _ -> throw httpError(422) }
        assertTrue(p.linker.link(storePurchase(), "alice", false) is TransactionLinker.Outcome.Rejected)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionObserverTest {

    private fun observer(p: Pipeline, customers: MutableList<RevFoxCustomer>) =
        TransactionObserver(p.store, p.submitter, { p.context }) { customers += it }

    @Test fun drainReportsUnfinishedPurchases() = runTest {
        val p = Pipeline()
        val customers = mutableListOf<RevFoxCustomer>()
        p.store.unfinished = listOf(storePurchase())
        observer(p, customers).drainUnfinished()
        assertEquals(1, p.backend.purchaseCalls.size)
        assertEquals(1, customers.size)
    }

    @Test fun drainIsSkippedInObserverMode() = runTest {
        val p = Pipeline()
        p.context = p.context!!.copy(finishesTransactions = false)
        p.store.unfinished = listOf(storePurchase())
        observer(p, mutableListOf()).drainUnfinished()
        assertTrue(p.backend.purchaseCalls.isEmpty())
    }

    @Test fun drainDoesNothingWithoutContext() = runTest {
        val p = Pipeline()
        p.context = null
        p.store.unfinished = listOf(storePurchase())
        observer(p, mutableListOf()).drainUnfinished()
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
        p.store.unfinished = listOf(storePurchase())
        observer(p, customers).drainUnfinished()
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
        } catch (e: RevFoxError) {
            assertEquals("http_500", e.code)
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
        } catch (e: RevFoxError) {
            assertEquals("http_503", e.code)
        }
    }

    @Test fun uninitializedThrows() = runTest {
        val p = Pipeline()
        p.context = null
        try {
            p.restorer.restore()
            fail()
        } catch (e: RevFoxError) {
            assertEquals("not_initialized", e.code)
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
    private val benefitMap = PreferencesBenefitMapStore(InMemoryStore())
    private val builder = OfflineCustomerBuilder(benefitMap)

    private fun build(cached: RevFoxCustomer? = null, owned: List<StorePurchaseAlias> = emptyList(), including: StorePurchaseAlias? = null) =
        builder.build("alice", false, RevFoxEnvironment.PRODUCTION, cached, owned, including)

    private fun cachedStatus(productId: String, benefits: List<String>, isActive: Boolean = true) = RevFoxPurchaseStatus(
        id = "x", productId = productId, store = "PLAY_STORE", environment = RevFoxEnvironment.PRODUCTION,
        benefits = benefits, isActive = isActive, willRenew = false, inGracePeriod = true,
        ownership = RevFoxOwnershipKind.PURCHASED, purchasedAt = Date(0), renewedAt = Date(5),
        expiresAt = Date(10), unsubscribedAt = null, billingIssueDetectedAt = null,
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
        assertEquals(Date(10), status.expiresAt)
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
