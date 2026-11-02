package com.revfox.internal.purchases

import com.revfox.RevFoxCustomer
import com.revfox.RevFoxException
import com.revfox.RevFoxTransaction
import com.revfox.internal.billing.StoreClient
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.log
import com.revfox.internal.networking.BackendClient
import com.revfox.internal.networking.PurchaseResponse
import com.revfox.internal.networking.customer
import com.revfox.internal.networking.isPermanentRejection
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.toPublic
import com.revfox.internal.sha256
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.PurchaseLedger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Posts store purchases to the backend and decides, from the answer, whether
 * Play may be told the purchase is done with.
 *
 * Completing is the irreversible step. Once a purchase is acknowledged Play
 * stops reporting it as uncompleted, so anything the backend has not durably
 * recorded by then is lost for good. Every branch below exists to keep that
 * from happening while still guaranteeing a purchase cannot replay forever.
 */
internal class PurchaseSubmitter(
    private val backendClient: BackendClient,
    private val ledger: PurchaseLedger,
    private val benefitMap: BenefitMap,
    private val store: StoreClient,
    private val consumableProductIds: Set<String>,
    /** Returns once every ledger write made so far is on disk. */
    private val awaitDiskWrites: suspend () -> Unit,
) {

    sealed interface Outcome {
        /** Backend accepted and echoed the purchase back. */
        data class Recorded(val purchase: RevFoxTransaction, val customer: RevFoxCustomer) : Outcome

        /**
         * Backend accepted but did not confirm this specific purchase, so it
         * stays uncompleted and will be offered again next launch.
         */
        data class Unconfirmed(val customer: RevFoxCustomer) : Outcome

        /** Backend refused the payload. Completed, because retrying cannot help. */
        data class Rejected(val error: RevFoxException) : Outcome

        /** Backend could not be reached, or failed. Left uncompleted on purpose. */
        data class Deferred(val error: RevFoxException) : Outcome

        /** Already confirmed on an earlier run; nothing was sent. */
        data object AlreadyRecorded : Outcome
    }

    /** One purchase at a time, so a redelivery cannot race its own first report. */
    private val mutex = Mutex()

    /**
     * Remembers the package of a purchase Play left pending, so it is
     * reported with it once the payment goes through, even on a later launch.
     */
    fun notePendingPurchase(purchase: StorePurchase, customerId: String, packageId: String?) {
        if (packageId != null) ledger.markPending(purchase.purchaseToken, customerId, packageId)
    }

    /**
     * @param presentedPackageId The package the app showed the product in, for
     *   a purchase made through [com.revfox.RevFox.purchase].
     */
    suspend fun submit(
        purchase: StorePurchase,
        customerId: String,
        isAnonymous: Boolean,
        completesPurchases: Boolean,
        ignoringLedger: Boolean = false,
        presentedPackageId: String? = null,
    ): Outcome = mutex.withLock {
        val outcome = record(purchase, customerId, isAnonymous, completesPurchases, ignoringLedger, presentedPackageId)
        // In observer mode the host completes the purchase as soon as this
        // returns, so the ledger entry has to be on disk by then too.
        awaitDiskWrites()
        outcome
    }

    private suspend fun record(
        purchase: StorePurchase,
        customerId: String,
        isAnonymous: Boolean,
        completesPurchases: Boolean,
        ignoringLedger: Boolean,
        presentedPackageId: String?,
    ): Outcome {
        val entry = ledger.entry(purchase.purchaseToken)
        if (!ignoringLedger && entry != null && entry.isSynced && entry.customerId == customerId) {
            // Play keeps offering purchases we already reported when a previous
            // run confirmed them but could not acknowledge them.
            completeIfAllowed(purchase, completesPurchases)
            return Outcome.AlreadyRecorded
        }

        // A retry on a later launch, or a pending purchase that went through,
        // finds the package in the ledger.
        val packageId = presentedPackageId ?: entry?.packageId
        ledger.markPending(purchase.purchaseToken, customerId, packageId)

        val response = try {
            backendClient.sendPurchaseEvent(
                customerId,
                purchase.purchaseToken,
                productId = purchase.playProductId,
                presentedPackageId = packageId,
            )
        } catch (e: RevFoxException) {
            return handleFailure(e, purchase, completesPurchases)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return Outcome.Deferred(networkFailure(e))
        }

        learnBenefits(response)

        val customer = response.customer(isAnonymous)

        if (!confirms(response, purchase)) {
            // A success that does not mention the purchase we just sent is not
            // evidence it was stored. Leaving it uncompleted costs one
            // redelivery; completing it could cost the customer their purchase.
            log.error {
                "backend accepted purchase ${purchase.describe()} but echoed " +
                    "${response.transaction.id} — leaving it uncompleted"
            }
            return Outcome.Unconfirmed(customer)
        }

        ledger.markSynced(purchase.purchaseToken)
        completeIfAllowed(purchase, completesPurchases)

        return Outcome.Recorded(response.transaction.toPublic(purchase.purchaseToken), customer)
    }

    private suspend fun handleFailure(
        error: RevFoxException,
        purchase: StorePurchase,
        completesPurchases: Boolean,
    ): Outcome {
        if (!error.isPermanentRejection) {
            // 5xx, timeout, airplane mode, or a 4xx that did not identify
            // itself as final. Play still holds the purchase, so a later launch
            // gets another chance at it.
            log.error {
                "purchase ${purchase.describe()} could not be reported (${error.code}); " +
                    "will retry on a later launch"
            }
            return Outcome.Deferred(error)
        }

        // The backend looked at this payload and refused it. Redelivering it
        // every launch forever helps nobody, so let Play close it out.
        log.error {
            "backend rejected purchase ${purchase.describe()} (${error.code}: ${error.message}); " +
                "completing so it stops replaying"
        }
        ledger.forget(purchase.purchaseToken)
        completeIfAllowed(purchase, completesPurchases)
        return Outcome.Rejected(error)
    }

    /**
     * Every confirmed purchase teaches the device what a product unlocks, so
     * the same purchase made later without a backend can still be described.
     */
    private fun learnBenefits(response: PurchaseResponse) {
        val learned = mutableMapOf<String, List<String>>()
        response.transaction.benefits?.let { learned[response.transaction.productId] = it }
        for (purchase in response.purchases.orEmpty()) {
            purchase.benefits?.let { learned[purchase.productId] = it }
        }
        benefitMap.merge(learned)
    }

    private suspend fun completeIfAllowed(purchase: StorePurchase, completesPurchases: Boolean) {
        // Observer mode: the host app owns completing. Completing here could cut
        // short a grant their own server has not delivered yet.
        if (!completesPurchases) return
        // After this Play stops redelivering the purchase, and the ledger entry
        // is what still says whose it is. It must not be lost to a process
        // that dies before its write reaches disk.
        awaitDiskWrites()
        store.complete(purchase, consume = purchase.playProductId in consumableProductIds)
    }

    companion object {
        /**
         * Did the backend confirm *this* purchase?
         *
         * The response echoes the stored transaction. The backend names a Play
         * purchase by its order id, and the renewal chain by that id without
         * its `..N` suffix — or, for a purchase with no order id, by a short
         * hash of the token. Any of ours matching either echoed id counts.
         */
        fun confirms(response: PurchaseResponse, purchase: StorePurchase): Boolean {
            val echoed = setOf(response.transaction.id, response.transaction.originalTransactionId)
                .filter { it.isNotBlank() }
            return echoed.any { it in purchase.transactionIds() }
        }
    }
}

/** The ids the backend may know this purchase by. */
internal fun StorePurchase.transactionIds(): Set<String> {
    val order = orderId ?: return setOf(shortHash(purchaseToken))
    return setOf(order, order.substringBeforeLast(".."))
}

/** Matches the backend's `shortHash`: the first 8 bytes of a SHA-256, as hex. */
internal fun shortHash(value: String): String = value.trim().sha256().take(16)

internal fun StorePurchase.describe(): String = orderId ?: "for $productId"
