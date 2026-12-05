package com.revfox.internal

import android.app.Activity
import com.android.billingclient.api.Purchase
import com.revfox.RevFoxBasePlan
import com.revfox.RevFoxConfiguration
import com.revfox.RevFoxCustomer
import com.revfox.RevFoxErrorCode
import com.revfox.RevFoxException
import com.revfox.RevFoxOffer
import com.revfox.RevFoxPackage
import com.revfox.RevFoxPackageProduct
import com.revfox.RevFoxPackageProductType
import com.revfox.RevFoxPackages
import com.revfox.RevFoxProduct
import com.revfox.RevFoxPurchaseResult
import com.revfox.RevFoxSubscriptionReplacement
import com.revfox.PurchasesCompletedBy
import com.revfox.internal.attributes.AttributeKey
import com.revfox.internal.attributes.AttributeStore
import com.revfox.internal.billing.StoreLaunchRequest
import com.revfox.internal.billing.StoreProductDetails
import com.revfox.internal.billing.StorePurchase
import com.revfox.internal.billing.StorePurchaseFlowResult
import com.revfox.internal.billing.StoreReplacement
import com.revfox.internal.billing.defaultOfferFor
import com.revfox.internal.billing.offersFor
import com.revfox.internal.billing.toPublic
import com.revfox.internal.networking.PackageResponse
import com.revfox.internal.networking.networkFailure
import com.revfox.internal.networking.toPublic
import com.revfox.internal.purchases.OfflineCustomerBuilder
import com.revfox.internal.purchases.PurchaseContext
import com.revfox.internal.purchases.PurchaseLinker
import com.revfox.internal.purchases.PurchaseObserver
import com.revfox.internal.purchases.PurchaseRestorer
import com.revfox.internal.purchases.PurchaseSubmitter
import com.revfox.internal.purchases.toLocalPurchase
import com.revfox.internal.storage.BenefitMap
import com.revfox.internal.storage.CustomerCache
import com.revfox.internal.storage.CustomerIdentityStore
import com.revfox.internal.storage.CustomerIdentityStore.Identity
import com.revfox.internal.storage.CustomerIdentityStore.Transition
import com.revfox.internal.storage.PurchaseLedger
import com.revfox.internal.storage.StorageKeys
import com.revfox.internal.storage.WriteBehindStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Everything `RevFox` does once `initialize` has run. */
internal class RevFoxEngine(
    private val dependencies: Dependencies,
    private val configuration: RevFoxConfiguration,
    scope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
    earlyAttributes: Map<String, String>,
    collectDeviceIdentifiers: Boolean,
    private val customerState: MutableStateFlow<RevFoxCustomer?> = MutableStateFlow(null),
    private val readAdvertisingId: () -> String? = { null },
) {
    private val collectsIdentifiersOnStart = collectDeviceIdentifiers

    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val scope = scope + job

    private val store = WriteBehindStore(dependencies.store, this.scope, ioDispatcher)
    private val identityStore = CustomerIdentityStore(store)
    private val attributeStore = AttributeStore(store)
    private val customerCache = CustomerCache(store)
    private val purchaseLedger = PurchaseLedger(store)
    private val benefitMap = BenefitMap(store)
    private val offlineCustomerBuilder = OfflineCustomerBuilder(benefitMap)
    private val submitter = PurchaseSubmitter(
        backendClient = dependencies.backendClient,
        ledger = purchaseLedger,
        benefitMap = benefitMap,
        store = dependencies.storeClient,
        consumableProductIds = configuration.consumableProductIds,
        awaitDiskWrites = store::flush,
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

    private val attributeChanges = Channel<Unit>(Channel.CONFLATED)

    /** Held across the backend call, so two sign-ins cannot both start from the same identity. */
    private val identityChange = Mutex()

    private val identity: MutableStateFlow<Identity>
    private val launchTransition: Transition

    val customer: StateFlow<RevFoxCustomer?> = customerState.asStateFlow()

    val customerId: String
        get() = identity.value.id

    init {
        // Values the app set before `initialize`, as an earlier launch's would
        // have been: owned by whoever the install turns out to be.
        for ((key, value) in earlyAttributes) attributeStore.set(value, key, customerId = null)

        // An API key identifies an app, not a rotatable secret. A different key
        // means a different app, so nothing cached for the previous one applies.
        val hash = configuration.apiKey.sha256()
        if (store.read(StorageKeys.API_KEY_HASH) != hash) {
            wipeCache()
            store.write(StorageKeys.API_KEY_HASH, hash)
        }

        launchTransition = identityStore.resolve(configuration.customerId)
        identity = MutableStateFlow(launchTransition.identity)
        persist(launchTransition)

        customerCache.read()?.let { customerState.value = it }
    }

    fun start() {
        syncCustomer(launchTransition)
        scope.launch { attributeChanges.receiveAsFlow().collect { syncAttributes() } }
        observer.start(scope)
        scope.launch { observer.replayUncompleted() }
        dependencies.foreground.observe(::refreshCustomer)
        if (collectsIdentifiersOnStart) collectDeviceIdentifiers()
        if (configuration.showInAppMessagesAutomatically) dependencies.activities.nextResumed(::showInAppMessages)
    }

    fun showInAppMessages(activity: Activity) {
        // The customer fixed their payment in Play's message; the backend
        // hears about it from Play, and the billing issue should clear here.
        dependencies.storeClient.showInAppMessages(activity, onStatusUpdated = ::refreshCustomer)
    }

    suspend fun setCustomer(id: String): RevFoxCustomer {
        val trimmed = id.trim()
        if (trimmed.isEmpty()) {
            throw RevFoxException(RevFoxErrorCode.INVALID_CUSTOMER_ID, "A customer id cannot be empty.")
        }
        return identityChange.withLock { identify(trimmed) }
    }

    private suspend fun identify(id: String): RevFoxCustomer {
        val transition = identityStore.identified(id, from = identity.value)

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
        if (identity.value.isAnonymous) {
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
        attributeChanges.trySend(Unit)
    }

    fun collectDeviceIdentifiers() {
        store.write(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED, "true")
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

        return pkg.toPublic(fetchProducts(pkg.storeIds.orEmpty()))
    }

    suspend fun isEligibleForIntroOffer(basePlan: RevFoxBasePlan): Boolean {
        // Play lists only the offers the customer is eligible for, as of now.
        val current = fetchProducts(listOf(basePlan.storeId)).firstOrNull() as? RevFoxProduct.Subscription
            ?: return false
        return current.basePlans.any { it.id == basePlan.id && it.offers.any { offer -> offer.phases.size > 1 } }
    }

    suspend fun fetchPackages(): RevFoxPackages {
        val response = dependencies.backendClient.sendPackagesEvent(emptyList())
        response.benefitsByProduct?.let(benefitMap::merge)

        val packages = response.packages.orEmpty()
        // One Play request for every package's products; each package then
        // keeps the base plans it names.
        val products = fetchProducts(packages.flatMap { it.storeIds.orEmpty() }.distinct())
        val all = packages.associate { pkg ->
            pkg.packageIdentifier to pkg.toPublic(narrow(products, pkg.storeIds.orEmpty()))
        }
        return RevFoxPackages(current = response.currentPackageIdentifier?.let(all::get), all = all)
    }

    suspend fun fetchProducts(ids: List<String>): List<RevFoxProduct> {
        if (ids.isEmpty()) return emptyList()

        val available = dependencies.storeClient.productDetails(ids.map { it.substringBefore(':') })
            .mapNotNull { it.toPublic(configuration.consumableProductIds) }

        return narrow(available, ids)
    }

    suspend fun purchase(
        activity: Activity,
        product: RevFoxProduct.OneTime,
        obfuscatedAccountId: String?,
        isPersonalizedPrice: Boolean,
    ): RevFoxPurchaseResult = launchPurchase(
        activity,
        playId = product.id,
        storeId = product.id,
        packageId = product.packageId,
        obfuscatedAccountId = obfuscatedAccountId,
        isPersonalizedPrice = isPersonalizedPrice,
    ) { null }

    suspend fun purchase(
        activity: Activity,
        basePlan: RevFoxBasePlan,
        offer: RevFoxOffer?,
        obfuscatedAccountId: String?,
        isPersonalizedPrice: Boolean,
        replacing: RevFoxSubscriptionReplacement?,
    ): RevFoxPurchaseResult {
        val storeId = basePlan.storeId
        val offerNotFound = { offerId: String ->
            RevFoxException(
                RevFoxErrorCode.OFFER_NOT_FOUND,
                "The customer is not eligible for offer \"$offerId\" on \"$storeId\".",
                productId = storeId,
                offerId = offerId,
            )
        }
        return launchPurchase(
            activity,
            playId = basePlan.productId,
            storeId = storeId,
            packageId = basePlan.packageId,
            obfuscatedAccountId = obfuscatedAccountId,
            isPersonalizedPrice = isPersonalizedPrice,
            replacing = replacing,
        ) { details ->
            if (offer != null && basePlan.offers.none { it.id == offer.id }) throw offerNotFound(offer.id)
            val base = details.subscriptionOffers.firstOrNull { it.basePlanId == basePlan.id && it.offerId == null }
                ?: throw RevFoxException(
                    RevFoxErrorCode.PRODUCT_NOT_FOUND,
                    "Google Play does not know a base plan \"$storeId\".",
                    productId = storeId,
                )
            // Tokens come from what Play says now; the plan may have been fetched long ago.
            val chosen = if (offer != null) {
                details.offersFor(basePlan.id).firstOrNull { it.offerId == offer.id } ?: throw offerNotFound(offer.id)
            } else {
                details.defaultOfferFor(basePlan.id) ?: base
            }
            chosen.offerToken
        }
    }

    /**
     * @param storeId What the purchase is recorded under: the Play product id,
     *   or `productId:basePlanId` for a subscription.
     */
    private suspend fun launchPurchase(
        activity: Activity,
        playId: String,
        storeId: String,
        packageId: String?,
        obfuscatedAccountId: String?,
        isPersonalizedPrice: Boolean,
        replacing: RevFoxSubscriptionReplacement? = null,
        offerToken: (StoreProductDetails) -> String?,
    ): RevFoxPurchaseResult {
        val context = currentContext()

        if (!context.completesPurchases) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_UNAVAILABLE,
                "purchase() drives Play Billing itself, which conflicts with " +
                    "purchasesCompletedBy = PurchasesCompletedBy.MY_APP. Run your own purchase " +
                    "flow and report the result with syncPurchase().",
            )
        }

        val storeClient = dependencies.storeClient
        val details = storeClient.productDetails(listOf(playId)).firstOrNull { it.productId == playId }
            ?: throw RevFoxException(
                RevFoxErrorCode.PRODUCT_NOT_FOUND,
                "Google Play does not know a product \"$storeId\".",
                productId = storeId,
            )
        val token = offerToken(details)
        val replacement = replacing?.let { oldSubscription(it) }

        // The customer id travels to Play hashed, which lets a purchase be
        // matched back to the customer. Play rejects a subscription purchase
        // whose account id differs from the one on the subscription it
        // replaces, so none is set for a plan change or for a subscription
        // this Google account already owns.
        val accountId = obfuscatedAccountId ?: context.customerId.obfuscatedAccountId().takeUnless {
            replacement != null || (details.subscriptionOffers.isNotEmpty() && ownsAlready(playId))
        }

        // Once Play holds the purchase, the identity it was made under has to
        // survive the process, or a relaunch mints another anonymous id and
        // the purchase is matched to nobody.
        store.flush()

        val request = StoreLaunchRequest(
            offerToken = token,
            obfuscatedAccountId = accountId,
            isPersonalizedPrice = isPersonalizedPrice,
            replacement = replacement,
        )
        return when (val result = storeClient.launchPurchase(activity, details, request)) {
            StorePurchaseFlowResult.Cancelled -> RevFoxPurchaseResult.UserCancelled

            is StorePurchaseFlowResult.Failed -> throw result.error.forProduct(storeId)

            is StorePurchaseFlowResult.Purchased -> {
                val purchase = result.purchases.firstOrNull { it.playProductId == playId }
                    ?: throw RevFoxException(
                        RevFoxErrorCode.PURCHASE_FAILED,
                        "Google Play finished without a purchase for \"$storeId\".",
                        productId = storeId,
                    )
                if (purchase.isPending) {
                    // The purchase arrives later through the update listener,
                    // and is reported with its package then.
                    submitter.notePendingPurchase(purchase, context.customerId, packageId)
                    RevFoxPurchaseResult.Pending
                } else {
                    record(purchase.copy(productId = storeId), context, presentedPackageId = packageId)
                }
            }
        }
    }

    /** Play replaces a subscription by its purchase token, which only the device holds. */
    private suspend fun ownsAlready(playId: String): Boolean =
        dependencies.storeClient.ownedPurchases().any { it.playProductId == playId }

    private suspend fun oldSubscription(replacing: RevFoxSubscriptionReplacement): StoreReplacement {
        val oldPlayId = replacing.oldProductId.substringBefore(':')
        val owned = dependencies.storeClient.ownedPurchases().firstOrNull { it.playProductId == oldPlayId }
            ?: throw RevFoxException(
                RevFoxErrorCode.OLD_SUBSCRIPTION_NOT_FOUND,
                "This Google account has no subscription \"${replacing.oldProductId}\" to replace.",
                productId = replacing.oldProductId,
            )
        return StoreReplacement(oldPlayId, owned.purchaseToken, replacing.mode)
    }

    suspend fun syncPurchase(purchase: Purchase): RevFoxCustomer {
        val context = currentContext()

        val storePurchase = StorePurchase.from(purchase)
        if (storePurchase.isPending) {
            throw RevFoxException(
                RevFoxErrorCode.PURCHASE_PENDING,
                "The purchase is awaiting payment. Call syncPurchase() again once its state is PURCHASED.",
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
                RevFoxPurchaseResult.Success(localPurchase(purchase, context), outcome.customer)
            }

            // The backend looked at this purchase and refused it. Reporting
            // success would grant access the server will never agree to.
            is PurchaseSubmitter.Outcome.Rejected -> throw outcome.error

            is PurchaseSubmitter.Outcome.Deferred -> {
                val customer = offlineCustomer(context, including = purchase)
                publish(customer)
                RevFoxPurchaseResult.Success(localPurchase(purchase, context), customer)
            }

            PurchaseSubmitter.Outcome.AlreadyRecorded -> {
                val customer = customerState.value ?: offlineCustomer(context, including = purchase)
                RevFoxPurchaseResult.Success(localPurchase(purchase, context), customer)
            }
        }
    }

    private fun localPurchase(purchase: StorePurchase, context: PurchaseContext) =
        purchase.toLocalPurchase(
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

    fun close() {
        job.cancel()
    }

    private fun currentContext(): PurchaseContext {
        val identity = identity.value
        return PurchaseContext(
            customerId = identity.id,
            isAnonymous = identity.isAnonymous,
            environment = dependencies.environment,
            completesPurchases = configuration.purchasesCompletedBy == PurchasesCompletedBy.REVFOX,
        )
    }

    private fun persist(transition: Transition) {
        val identity = transition.identity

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

        this.identity.value = identity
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
        val optedIn = store.read(StorageKeys.DEVICE_IDENTIFIERS_COLLECTED) != null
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
        val previousId = store.read(StorageKeys.CARRY_OVER_FROM) ?: return null
        val context = currentContext().takeIf { it.customerId == identity.id } ?: return null

        // Carrying over moves purchases on the backend; the identity and the
        // anonymous id it carries from must be on disk before that happens.
        store.flush()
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
     * The only consumer of [attributeChanges]. Changes that arrive while a send
     * is in flight are conflated into one more send once it lands, so a burst
     * of setters costs at most two requests.
     */
    private suspend fun syncAttributes() {
        val identity = identity.value
        val transition = Transition.Unchanged(identity)
        try {
            if (pendingAttributes(transition).isEmpty()) return
            publishIfCurrent(requestCustomer(transition), identity)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Still pending; the next launch or foreground sends it. Not
            // rethrown, since that would end the loop for good.
            log.warn { "attribute sync failed: $e" }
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
        syncCustomer(Transition.Unchanged(identity.value))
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
        val currentId = this.identity.value.id
        if (currentId != identity.id) {
            log.info { "discarding a customer for ${identity.id}; the current customer is now $currentId" }
            return
        }
        publish(customer)
    }

    private fun wipeCache() {
        customerCache.clear()
        purchaseLedger.clear()
        benefitMap.clear()
        store.delete(StorageKeys.API_KEY_HASH)
        store.delete(StorageKeys.CARRY_OVER_FROM)
        identityStore.clear()
        // Only what was sent. Values the app set — possibly before
        // `initialize`, on a first launch — still apply.
        attributeStore.resetSync()

        customerState.value = null
    }
}

private fun PackageResponse.toPublic(products: List<RevFoxProduct>) = RevFoxPackage(
    id = packageIdentifier,
    displayName = packageDisplayName,
    products = products.map { it.inPackage(packageIdentifier) },
    metadata = metadata.orEmpty(),
    packageProducts = this.products.orEmpty().map {
        RevFoxPackageProduct(
            identifier = it.identifier,
            type = RevFoxPackageProductType.fromBackend(it.type),
            displayName = it.displayName,
            storeIds = it.storeIds.orEmpty(),
        )
    },
)

/**
 * The products and base plans [ids] name, in their order: a subscription id
 * alone names every base plan, `productId:basePlanId` one of them.
 */
private fun narrow(products: List<RevFoxProduct>, ids: List<String>): List<RevFoxProduct> {
    val byId = products.associateBy { it.id }
    val selected = LinkedHashMap<String, RevFoxProduct>()
    for (id in ids) {
        val playId = id.substringBefore(':')
        val basePlanId = if (':' in id) id.substringAfter(':') else null
        selected[playId] = when (val product = byId[playId] ?: continue) {
            is RevFoxProduct.OneTime -> product.takeIf { basePlanId == null } ?: continue
            is RevFoxProduct.Subscription -> {
                val requested = product.basePlans.filter { basePlanId == null || it.id == basePlanId }
                if (requested.isEmpty()) continue
                val earlier = (selected[playId] as RevFoxProduct.Subscription?)?.basePlans.orEmpty()
                product.copy(basePlans = (earlier + requested).distinctBy { it.id })
            }
        }
    }
    return selected.values.toList()
}

private fun RevFoxProduct.inPackage(packageId: String): RevFoxProduct = when (this) {
    is RevFoxProduct.OneTime -> copy(packageId = packageId)
    is RevFoxProduct.Subscription -> copy(
        packageId = packageId,
        basePlans = basePlans.map { it.copy(packageId = packageId) },
    )
}

private fun RevFoxException.forProduct(productId: String) = RevFoxException(
    code = code,
    message = message.orEmpty(),
    cause = cause,
    httpStatus = httpStatus,
    backendCode = backendCode,
    backendDetails = backendDetails,
    playResponseCode = playResponseCode,
    playDebugMessage = playDebugMessage,
    productId = this.productId ?: productId,
    offerId = offerId,
    orderId = orderId,
)
