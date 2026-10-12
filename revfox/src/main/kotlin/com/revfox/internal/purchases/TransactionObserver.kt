package com.revfox.internal.purchases

import com.revfox.RevFoxCustomer
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Watches the store for purchases that arrive without anyone calling
 * `purchase`, and replays the ones an earlier run could not report.
 *
 * This is what makes Play's unacknowledged-purchase list usable as a retry
 * queue. Pending payments that completed, purchases from the Play Store app
 * and anything left unfinished because the backend was unreachable at the time
 * all surface here.
 */
internal class TransactionObserver(
    private val store: StoreClient,
    private val submitter: TransactionSubmitter,
    private val context: () -> PurchaseContext?,
    private val onCustomer: (RevFoxCustomer) -> Unit,
) {
    private var listener: Job? = null

    @Synchronized
    fun start(scope: CoroutineScope) {
        if (listener != null) return
        listener = scope.launch {
            store.updates.collect { purchases ->
                purchases.forEach { handle(it, source = "updates") }
            }
        }
    }

    /**
     * Reports everything Play still considers unfinished.
     *
     * Skipped in observer mode: an unacknowledged purchase there is the host
     * app's, deliberately held open until their own backend delivers whatever
     * it grants. Reporting is harmless but reaching into that backlog is not
     * this SDK's business.
     */
    suspend fun drainUnfinished() {
        val context = context() ?: return
        if (!context.finishesTransactions) return

        val pending = store.unfinished()
        if (pending.isEmpty()) return

        log.info { "replaying ${pending.size} unfinished purchase(s)" }
        pending.forEach { handle(it, source = "unfinished") }
    }

    @Synchronized
    fun stop() {
        listener?.cancel()
        listener = null
    }

    private suspend fun handle(purchase: StorePurchase, source: String) {
        // Not initialized, or identity not resolved yet. Play will offer the
        // purchase again, so dropping it here loses nothing.
        val context = context() ?: return

        if (purchase.isPending) {
            // Money has not moved yet. Play delivers it again once it has.
            log.info { "purchase ${purchase.describe()} from $source is awaiting payment" }
            return
        }

        val outcome = submitter.submit(
            purchase,
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            finishesTransactions = context.finishesTransactions,
        )
        when (outcome) {
            is TransactionSubmitter.Outcome.Recorded -> onCustomer(outcome.customer)
            is TransactionSubmitter.Outcome.Unconfirmed -> onCustomer(outcome.customer)
            else -> Unit
        }
    }
}
