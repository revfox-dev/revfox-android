package com.revfox.internal.purchases

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxError
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.log
import com.revfox.internal.networking.BackendClient
import com.revfox.internal.networking.toPublic
import com.revfox.internal.storage.TransactionLedger

/**
 * Answers "I already paid for this" by asking Play what the customer owns and
 * attaching each of those purchases to the customer this install runs as.
 *
 * Unlike the purchase flow, this has no safety net. Play's owned list holds
 * purchases that are already acknowledged, so nothing is redelivered and no
 * later launch quietly catches up — which is why a restore that achieved
 * nothing is reported as a failure rather than swallowed.
 */
internal class PurchaseRestorer(
    private val store: StoreClient,
    private val linker: TransactionLinker,
    private val backendClient: BackendClient,
    private val ledger: TransactionLedger,
    private val context: () -> PurchaseContext?,
) {

    suspend fun restore(): RevFoxCustomer {
        val context = context()
            ?: throw RevFoxError("not_initialized", "Call RevFox.shared.initialize first.")

        val result = link(store.ownedPurchases(), context)
        val failure = result.lastFailure
        if (result.linked == 0 && failure != null) throw failure

        return readCustomerBack(context)
    }

    /**
     * Moves what an anonymous session bought onto the customer it signed in
     * as.
     *
     * Only purchases that provably belong to [previousId] move: the ones
     * bought with it as their account id, and the ones this install reported
     * for it. The Play account may also hold purchases of somebody else who
     * signed in on this device, and those stay theirs.
     */
    suspend fun carryOver(previousId: String, context: PurchaseContext): CarryOverResult {
        val owned = store.ownedPurchases().filter { purchase ->
            purchase.obfuscatedAccountId == previousId ||
                ledger.entry(purchase.purchaseToken)?.customerId == previousId
        }
        if (owned.isEmpty()) return CarryOverResult(linked = 0, isComplete = true)

        log.info { "carrying ${owned.size} purchase(s) over from $previousId to ${context.customerId}" }
        val result = link(owned, context)
        return CarryOverResult(linked = result.linked, isComplete = !result.hasDeferred)
    }

    data class CarryOverResult(
        val linked: Int,
        /** `false` when something should be tried again on a later sync. */
        val isComplete: Boolean,
    )

    private class LinkResult(val linked: Int, val lastFailure: RevFoxError?, val hasDeferred: Boolean)

    private suspend fun link(purchases: List<StorePurchase>, context: PurchaseContext): LinkResult {
        var linked = 0
        var lastFailure: RevFoxError? = null
        var hasDeferred = false

        for (purchase in purchases) {
            when (val outcome = linker.link(purchase, context.customerId, context.isAnonymous)) {
                TransactionLinker.Outcome.Linked -> linked++
                is TransactionLinker.Outcome.Rejected -> {
                    lastFailure = outcome.error
                    log.error { "could not link purchase ${purchase.describe()}: ${outcome.error.code} ${outcome.error.message}" }
                }
                is TransactionLinker.Outcome.Deferred -> {
                    lastFailure = outcome.error
                    hasDeferred = true
                    log.error { "could not link purchase ${purchase.describe()}: ${outcome.error.code} ${outcome.error.message}" }
                }
            }
        }
        return LinkResult(linked, lastFailure, hasDeferred)
    }

    /**
     * `TRANSFER` answers with a transfer record and nothing else, so the
     * benefits it produced have to be asked for separately.
     */
    private suspend fun readCustomerBack(context: PurchaseContext): RevFoxCustomer =
        backendClient.sendCustomerEvent(context.customerId, context.environment, attributes = null)
            .toPublic(context.isAnonymous)
}
