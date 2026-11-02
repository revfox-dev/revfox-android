package com.revfox.internal

import android.app.Activity
import com.android.billingclient.api.Purchase
import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxCustomer
import com.revfox.RevFoxErrorCode
import com.revfox.RevFoxException
import com.revfox.RevFoxOffer
import com.revfox.RevFoxPackage
import com.revfox.RevFoxProduct
import com.revfox.RevFoxPurchaseResult
import com.revfox.RevFoxTransactionFinisher
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.attributes.AttributeStore
import com.revfox.internal.billing.StoreProductType
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.billing.offersFor
import com.revfox.internal.billing.toPublic
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.notInitialized
import com.revfox.internal.networking.toPublic
import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.purchases.PurchaseContext
import com.revfox.internal.purchases.PurchaseLinker
import com.revfox.internal.purchases.PurchaseObserver
import com.revfox.internal.purchases.PurchaseRestorer
import com.revfox.internal.purchases.PurchaseSubmitter
import com.revfox.internal.purchases.toLocalTransaction
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.CustomerCache
import com.revfox.internal.storage.CustomerIdentityStore
import com.revfox.internal.storage.CustomerIdentityStore.Identity
import com.revfox.internal.storage.CustomerIdentityStore.Transition
import com.revfox.internal.storage.PurchaseLedger
import com.revfox.internal.storage.StorageKeys
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Everything `RevFox` does once `initialize` has run. */
internal class RevFoxEngine(
    private val dependencies: Dependencies,
    private val configuration: RevFoxConfiguration,
    private val scope: CoroutineScope,
    earlyAttributes: Map<String, String>,
    collectDeviceIdentifiers: Boolean,
    private val customerState: MutableStateFlow<RevFoxCustomer?> = MutableStateFlow(null),
    private val readAdvertisingId: () -> String? = { null },
) {
    private val collectsIdentifiersOnStart = collectDeviceIdentifiers

    private val lock = Any()
    private var identity: Identity? = null
    private var isSyncingAttributes = false
    private var attributeSyncQueued = false

    private val identityStore = CustomerIdentityStore(dependencies.store)
    private val attributeStore = AttributeStore(dependencies.store)
    private val customerCache = CustomerCache(dependencies.store)
    private val purchaseLedger = PurchaseLedger(dependencies.store)
    private val benefitMap = BenefitMap(dependencies.store)
    private val offlineCustomerBuilder = OfflineCustomerBuilder(benefitMap)
    private val submitter = PurchaseSubmitter(
        backendClient = dependencies.backendClient,
        ledger = purchaseLedger,
        benefitMap = benefitMap,
        store = dependencies.storeClient,
        consumableProductIds = configuration.consumableProductIds,
    )
    private val observer = PurchaseObserver(
        store = dependencies.storeClient,
        submitter = submitter,
        context = ::currentContext,
        onCustomer = ::publish,
    )
    private val restorer = PurchaseRestorer(
        store = dependencies.storeClient,
        linker = PurchaseLinker(dependencies.backendClient, submitter),
        backendClient = dependencies.backendClient,
        ledger = purchaseLedger,
        context = ::currentContext,
    )

    val customer: StateFlow<RevFoxCustomer?> = customerState.asStateFlow()

    val customerId: String?
        get() = synchronized(lock) { identity?.id }

    init {
        // Values the app set before `initialize`, as an earlier launch's would
        // have been: owned by whoever the install turns out to be.
        for ((key, value) in earlyAttributes) attributeStore.set(value, key, customerId = null)
    }

    fun start() {
        // An API key identifies an app, not a rotatable secret. A different key
        // means a different app, so nothing cached for the previous one applies.
        val hash = configuration.apiKey.sha256()
        if (dependencies.store.read(StorageKeys.API_KEY_HASH) != hash) {
            wipeCache()
            dependencies.store.write(StorageKeys.API_KEY_HASH, hash)
        }

        val transition = identityStore.resolve(configuration.customerId)
        persist(transition)

        customerCache.read()?.let { customerState.value = it }

        syncCustomer(transition)
        observer.start(scope)
        scope.launch { observer.replayUncompleted() }
        dependencies.foreground.observe(::refreshCustomer)
        if (collectsIdentifiersOnStart) collectDeviceIdentifiers()
    }

    suspend fun setCustomer(id: String): RevFoxCustomer {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) {
            throw RevFoxException(RevFoxErrorCode.INVALID_CUSTOMER_ID, "A customer id cannot be empty.")
        }

        val current = currentIdentity() ?: throw notInitialized()
        val transition = identityStore.identified(trimmed, from = current)

        if (transition is Transition.Unchanged) {
            customerState.value?.let { return it }
            val customer = requestCustomer(transition)
            publish(customer)
            return customer
        }

        // Deliberately before `persist`: until the backend has taken the
        // change, staying as we are is what lets a later call carry the same
        // purchases over. Writing the new id down first would strand them.
        val customer = requestCustomer(transition)

        persist(transition)
        publish(customer)
        return carryOverPurchases(transition.identity) ?: customer
    }

    fun clearCustomer() {
        val current = currentIdentity() ?: throw notInitialized()

        if (current.isAnonymous) {
            // Minting a second anonymous identity would orphan whatever the
            // first one bought, with nothing left pointing at it.
            throw RevFoxException(RevFoxErrorCode.ALREADY_ANONYMOUS, "There is no signed-in customer to clear.")
        }

        val transition = identityStore.signedOut()
        persist(transition)
        // Replaces the cached snapshot too, so nothing is left describing the
        // customer who just signed out.
        publish(
            RevFoxCustomer(
                id = transition.identity.id,
                isAnonymous = true,
                benefits = emptyList(),
                purchases = emptyList(),
            ),
        )
    }

    /** `null` is stored as an empty string, which is how the backend clears a value. */
    fun setAttributeValues(values: Map<String, String?>) {
        if (values.isEmpty()) return
        val customerId = customerId
        values.forEach { (key, value) -> attributeStore.set(value.orEmpty(), key, customerId) }
        syncAttributes()
    }

    fun collectDeviceIdentifiers() {
        dependencies.store.write(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED, "true")
        scope.launch {
            // The backend fills in the address the request comes from.
            val values = mutableMapOf<String, String?>(AttributeKey.IP to "true")
            readAdvertisingId()?.let { gaid -> values[AttributeKey.GAID] = gaid }
            setAttributeValues(values)
        }
    }

    suspend fun fetchPackage(id: String): RevFoxPackage {
        val response = dependencies.backendClient.sendPackagesEvent(listOf(id))
        // Learning what each product unlocks here is what lets a purchase made
        // later without a reachable backend still report the right benefits.
        response.benefitsByProduct?.let(benefitMap::merge)

        val pkg = response.packages.orEmpty().firstOrNull { it.packageIdentifier == id }
            ?: throw RevFoxException(RevFoxErrorCode.PACKAGE_NOT_FOUND, "No package \"$id\" is configured for this app and store.")

        return RevFoxPackage(
            id = pkg.packageIdentifier,
            displayName = pkg.packageDisplayName,
            products = fetchProducts(pkg.storeIds.orEmpty()).map { it.copy(packageId = pkg.packageIdentifier) },
        )
    }

    suspend fun fetchProducts(ids: List<String>): List<RevFoxProduct> {
        if (ids.isEmpty()) return emptyList()

        val details = dependencies.storeClient.productDetails(ids.map { it.substringBefore(':') })
        val products = details.flatMap { it.toPublic(configuration.consumableProductIds) }

        return ids.flatMap { id ->
            if (':' in id) {
                products.filter { it.id == id }
            } else {
                products.filter { it.id == id || it.subscriptionGroupId == id }
            }
        }.distinctBy { it.id }
    }

    suspend fun purchase(
        activity: Activity,
        product: RevFoxProduct,
        offer: RevFoxOffer?,
        obfuscatedAccountId: String?,
    ): RevFoxPurchaseResult {
        val context = currentContext() ?: throw notInitialized()

        if (!context.completesPurchases) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_UNAVAILABLE,
                "purchase() drives Play Billing itself, which conflicts with " +
                    "transactionFinisher = MANUAL. Run your own purchase flow and report " +
                    "the result with submitTransaction().",
            )
        }

        val store = dependencies.storeClient
        val playId = product.id.substringBefore(':')
        val details = store.productDetails(listOf(playId)).firstOrNull { it.productId == playId }
            ?: throw RevFoxException(
                RevFoxErrorCode.PRODUCT_NOT_FOUND,
                "Google Play does not know a product \"${product.id}\".",
                productId = product.id,
            )

        val offerToken = when (details.type) {
            StoreProductType.INAPP -> null
            StoreProductType.SUBS -> {
                val basePlanId = product.id.substringAfter(':', missingDelimiterValue = "")
                val basePlan = details.subscriptionOffers.firstOrNull { it.basePlanId == basePlanId && it.offerId == null }
                    ?: throw RevFoxException(
                        RevFoxErrorCode.PRODUCT_NOT_FOUND,
                        "Google Play does not know a base plan \"${product.id}\".",
                        productId = product.id,
                    )
                val offers = details.offersFor(basePlanId)
                val chosen = if (offer != null) {
                    offers.firstOrNull { it.offerId == offer.id }
                        ?: throw RevFoxException(
                            RevFoxErrorCode.OFFER_NOT_FOUND,
                            "The customer is not eligible for offer \"${offer.id}\" on \"${product.id}\".",
                            productId = product.id,
                            offerId = offer.id,
                        )
                } else {
                    offers.firstOrNull() ?: basePlan
                }
                chosen.offerToken
            }
        }

        // An anonymous id is generated as a bare UUID so it can travel to Play
        // here, which is what lets a purchase be matched back to this install.
        val accountId = obfuscatedAccountId ?: context.customerId.takeIf { context.isAnonymous }

        return when (val result = store.launchPurchase(activity, details, offerToken, accountId)) {
            StorePurchaseFlowResult.Cancelled -> RevFoxPurchaseResult.UserCancelled

            is StorePurchaseFlowResult.Failed -> throw result.error.forProduct(product.id)

            is StorePurchaseFlowResult.Purchased -> {
                val purchase = result.purchases.firstOrNull { it.playProductId == playId }
                    ?: throw RevFoxException(
                        RevFoxErrorCode.PURCHASE_FAILED,
                        "Google Play finished without a purchase for \"${product.id}\".",
                        productId = product.id,
                    )
                if (purchase.isPending) {
                    // The purchase arrives later through the update listener,
                    // and is reported with its package then.
                    submitter.notePendingPurchase(purchase, context.customerId, product.packageId)
                    RevFoxPurchaseResult.Pending
                } else {
                    record(purchase.copy(productId = product.id), context, presentedPackageId = product.packageId)
                }
            }
        }
    }

    suspend fun submitTransaction(purchase: Purchase): RevFoxCustomer {
        val context = currentContext() ?: throw notInitialized()

        val storePurchase = StorePurchase.from(purchase)
        if (storePurchase.isPending) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_PENDING,
                "The purchase is awaiting payment. Submit it once its state is PURCHASED.",
                orderId = storePurchase.orderId,
            )
        }

        val outcome = submitter.submit(
            storePurchase,
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            // Never completes here, in either mode: the caller already owns
            // this purchase's lifecycle.
            completesPurchases = false,
        )

        return when (outcome) {
            is PurchaseSubmitter.Outcome.Recorded -> outcome.customer.also(::publish)
            is PurchaseSubmitter.Outcome.Unconfirmed -> outcome.customer.also(::publish)
            is PurchaseSubmitter.Outcome.Rejected -> throw outcome.error
            is PurchaseSubmitter.Outcome.Deferred -> throw outcome.error
            PurchaseSubmitter.Outcome.AlreadyRecorded ->
                customerState.value ?: offlineCustomer(context, including = storePurchase)
        }
    }

    suspend fun restorePurchases(): RevFoxCustomer = restorer.restore().also(::publish)

    private suspend fun record(
        purchase: StorePurchase,
        context: PurchaseContext,
        presentedPackageId: String?,
    ): RevFoxPurchaseResult {
        val outcome = submitter.submit(
            purchase,
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            completesPurchases = context.completesPurchases,
            presentedPackageId = presentedPackageId,
        )

        return when (outcome) {
            is PurchaseSubmitter.Outcome.Recorded -> {
                publish(outcome.customer)
                RevFoxPurchaseResult.Success(outcome.purchase, outcome.customer)
            }

            is PurchaseSubmitter.Outcome.Unconfirmed -> {
                publish(outcome.customer)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context), outcome.customer)
            }

            // The backend looked at this purchase and refused it. Reporting
            // success would grant access the server will never agree to.
            is PurchaseSubmitter.Outcome.Rejected -> throw outcome.error

            is PurchaseSubmitter.Outcome.Deferred -> {
                val customer = offlineCustomer(context, including = purchase)
                publish(customer)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context), customer)
            }

            PurchaseSubmitter.Outcome.AlreadyRecorded -> {
                val customer = customerState.value ?: offlineCustomer(context, including = purchase)
                RevFoxPurchaseResult.Success(localTransaction(purchase, context), customer)
            }
        }
    }

    private fun localTransaction(purchase: StorePurchase, context: PurchaseContext) =
        purchase.toLocalTransaction(
            customerId = context.customerId,
            environment = context.environment,
            benefits = benefitMap.benefits(purchase.productId),
        )

    private fun offlineCustomer(context: PurchaseContext, including: StorePurchase): RevFoxCustomer =
        offlineCustomerBuilder.build(
            customerId = context.customerId,
            isAnonymous = context.isAnonymous,
            environment = context.environment,
            cached = customerCache.read(),
            // Only what was just bought is known to be this customer's; the Play
            // account may hold someone else's purchases as well.
            owned = emptyList(),
            including = including,
        )

    private fun currentIdentity(): Identity? = synchronized(lock) { identity }

    /** `null` until [start] resolves an identity. */
    private fun currentContext(): PurchaseContext? = synchronized(lock) {
        val identity = identity ?: return null
        PurchaseContext(
            customerId = identity.id,
            isAnonymous = identity.isAnonymous,
            environment = dependencies.environment,
            completesPurchases = configuration.transactionFinisher == RevFoxTransactionFinisher.AUTOMATIC,
        )
    }

    private fun persist(transition: Transition) {
        val identity = transition.identity
        val store = dependencies.store

        if (transition.discardsCachedCustomer) customerCache.clear()

        identityStore.persist(identity)
        attributeStore.adopt(identity.id, transition.previousId)

        // Remembered until it succeeds, so purchases an anonymous session made
        // cannot be stranded by a sign-in that happened offline.
        when (transition) {
            is Transition.Merged -> store.write(StorageKeys.CARRY_OVER_FROM, transition.previousId)
            is Transition.Replaced -> store.delete(StorageKeys.CARRY_OVER_FROM)
            is Transition.Unchanged -> Unit
        }

        synchronized(lock) {
            this.identity = identity
        }
        if (transition.discardsCachedCustomer) customerState.value = null
    }

    private suspend fun requestCustomer(transition: Transition): RevFoxCustomer {
        val identity = transition.identity
        val attributes = pendingAttributes(transition)
        val response = try {
            dependencies.backendClient.sendCustomerEvent(
                customerId = identity.id,
                environment = dependencies.environment,
                attributes = attributes.ifEmpty { null },
            )
        } catch (e: RevFoxException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw networkFailure(e)
        }
        attributeStore.markSynced(attributes, identity.id)
        return response.toPublic(identity.isAnonymous)
    }

    private suspend fun pendingAttributes(transition: Transition): Map<String, String> {
        val identity = transition.identity
        val optedIn = dependencies.store.read(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED) != null
        val collected = dependencies.deviceAttributes.collect()
            .filterKeys { optedIn || it !in AttributeKey.DEVICE_DETAILS } +
            (AttributeKey.ANONYMOUS to identity.isAnonymous.toString())
        return attributeStore.pending(collected, identity.id, transition.previousId)
    }

    /**
     * Moves what an anonymous session bought onto the customer it became, and
     * returns the customer read back afterwards — or `null` when nothing moved.
     */
    private suspend fun carryOverPurchases(identity: Identity): RevFoxCustomer? {
        val store = dependencies.store
        val previousId = store.read(StorageKeys.CARRY_OVER_FROM) ?: return null
        val context = currentContext()?.takeIf { it.customerId == identity.id } ?: return null

        val result = try {
            restorer.carryOver(previousId, context)
        } catch (e: RevFoxException) {
            log.error { "could not carry purchases over from $previousId: ${e.code} ${e.message}" }
            return null
        }
        if (result.isComplete) store.delete(StorageKeys.CARRY_OVER_FROM)
        if (result.linked == 0) return null

        return try {
            requestCustomer(Transition.Unchanged(identity)).also { publishIfCurrent(it, identity) }
        } catch (e: RevFoxException) {
            log.error { "could not read the customer back after carrying purchases over: ${e.code}" }
            null
        }
    }

    /**
     * Calls that arrive while a send is in flight are folded into one more
     * send once it lands, so a burst of setters costs at most two requests.
     */
    private fun syncAttributes() {
        val starts = synchronized(lock) {
            if (isSyncingAttributes) {
                attributeSyncQueued = true
                false
            } else {
                isSyncingAttributes = true
                true
            }
        }
        if (!starts) return

        scope.launch {
            do {
                val identity = currentIdentity() ?: continue
                val transition = Transition.Unchanged(identity)
                if (pendingAttributes(transition).isEmpty()) continue
                try {
                    publishIfCurrent(requestCustomer(transition), identity)
                } catch (e: RevFoxException) {
                    // Still pending; the next launch or foreground sends it.
                    log.warn { "attribute sync failed: ${e.code} ${e.message}" }
                }
            } while (
                synchronized(lock) {
                    if (attributeSyncQueued) {
                        attributeSyncQueued = false
                        true
                    } else {
                        isSyncingAttributes = false
                        false
                    }
                }
            )
        }
    }

    private fun syncCustomer(transition: Transition) {
        scope.launch {
            try {
                publishIfCurrent(requestCustomer(transition), transition.identity)
            } catch (e: RevFoxException) {
                // Not fatal: the cached snapshot stays in place and the backend
                // catches up on a later sync.
                log.error { "customer sync failed: ${e.code} ${e.message}" }
                return@launch
            }
            carryOverPurchases(transition.identity)
        }
    }

    /**
     * Renewals, expiries, refunds and purchases made on another device all land
     * on the backend while this process is asleep. Without this, the snapshot
     * cached at launch is the only thing a paywall ever sees.
     */
    private fun refreshCustomer() {
        val identity = currentIdentity() ?: return
        syncCustomer(Transition.Unchanged(identity))
    }

    private fun publish(customer: RevFoxCustomer) {
        customerCache.write(customer)
        customerState.value = customer
    }

    /**
     * The launch sync runs detached and can finish after [setCustomer] has
     * already moved on. Publishing its answer then would put the previous
     * customer's entitlements back.
     */
    private fun publishIfCurrent(customer: RevFoxCustomer, identity: Identity) {
        val currentId = currentIdentity()?.id
        if (currentId != identity.id) {
            log.info { "discarding a customer for ${identity.id}; the current customer is now ${currentId ?: "none"}" }
            return
        }
        publish(customer)
    }

    private fun wipeCache() {
        customerCache.clear()
        purchaseLedger.clear()
        benefitMap.clear()
        dependencies.store.delete(StorageKeys.API_KEY_HASH)
        dependencies.store.delete(StorageKeys.CARRY_OVER_FROM)
        identityStore.clear()
        // Only what was sent. Values the app set — possibly before
        // `initialize`, on a first launch — still apply.
        attributeStore.resetSync()

        synchronized(lock) { identity = null }
        customerState.value = null
    }
}

private fun RevFoxException.forProduct(productId: String) = RevFoxException(
    code = code,
    message = message.orEmpty(),
    cause = this,
    httpStatus = httpStatus,
    backendCode = backendCode,
    backendDetails = backendDetails,
    playResponseCode = playResponseCode,
    playDebugMessage = playDebugMessage,
    productId = this.productId ?: productId,
    offerId = offerId,
    orderId = orderId,
)
