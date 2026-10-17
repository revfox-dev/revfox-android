package com.revfox.internal.purchases

import com.revfox.RevFoxError
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.networking.BackendClient
import com.revfox.internal.networking.TransferRejection
import com.revfox.internal.networking.isPermanentRejection
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.transferRejection
import kotlinx.coroutines.CancellationException

/**
 * Attaches a purchase Play says the customer owns to the customer this install
 * is running as, through `TRANSFER`.
 *
 * A `TRANSFER` needs something to transfer. When the backend has never seen
 * the purchase there is nothing to move, so the purchase is reported as new
 * instead.
 */
internal class TransactionLinker(
    private val backendClient: BackendClient,
    private val submitter: TransactionSubmitter,
) {

    sealed interface Outcome {
        /** The purchase is attached to this customer, one way or another. */
        data object Linked : Outcome

        /** The backend refused it and will keep refusing it. */
        data class Rejected(val error: RevFoxError) : Outcome

        /** The backend could not be reached or did not answer. */
        data class Deferred(val error: RevFoxError) : Outcome
    }

    suspend fun link(purchase: StorePurchase, customerId: String, isAnonymous: Boolean): Outcome {
        return try {
            backendClient.sendTransferEvent(customerId, purchase.purchaseToken, purchase.playProductId)
            Outcome.Linked
        } catch (e: RevFoxError) {
            when (e.transferRejection) {
                TransferRejection.ALREADY_OWNED -> Outcome.Linked
                TransferRejection.TRANSACTION_NOT_FOUND -> report(purchase, customerId, isAnonymous)
                null -> if (e.isPermanentRejection) Outcome.Rejected(e) else Outcome.Deferred(e)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Outcome.Deferred(networkFailure(e))
        }
    }

    private suspend fun report(purchase: StorePurchase, customerId: String, isAnonymous: Boolean): Outcome {
        val outcome = submitter.submit(
            purchase,
            customerId = customerId,
            isAnonymous = isAnonymous,
            // Never finishes, in either mode — linking does not own any
            // purchase's lifecycle, so the caller's mode must not reach this
            // call.
            finishesTransactions = false,
            // The backend has just answered that this purchase does not exist,
            // which outranks a local ledger claiming it was synced. The ledger
            // is wiped on an api key change but not on a base url one, so
            // pointing a build at another backend leaves exactly that lie
            // behind — and honouring it would skip the only event that records
            // the purchase.
            ignoringLedger = true,
        )
        return when (outcome) {
            is TransactionSubmitter.Outcome.Recorded,
            is TransactionSubmitter.Outcome.Unconfirmed,
            TransactionSubmitter.Outcome.AlreadyRecorded,
            -> Outcome.Linked
            is TransactionSubmitter.Outcome.Rejected -> Outcome.Rejected(outcome.error)
            is TransactionSubmitter.Outcome.Deferred -> Outcome.Deferred(outcome.error)
        }
    }
}
