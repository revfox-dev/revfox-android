package com.revfox.internal.billing

import android.app.Activity
import android.content.Context
import com.android.billingclient.api.AcknowledgePurchaseParams
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingFlowParams
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.ConsumeParams
import com.android.billingclient.api.BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams
import com.android.billingclient.api.GetBillingConfigParams
import com.android.billingclient.api.InAppMessageParams
import com.android.billingclient.api.InAppMessageResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.ProductDetails
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryProductDetailsParams
import com.android.billingclient.api.QueryPurchasesParams
import com.android.billingclient.api.acknowledgePurchase
import com.android.billingclient.api.consumePurchase
import com.android.billingclient.api.queryProductDetails
import com.android.billingclient.api.queryPurchasesAsync
import com.revfox.RevFoxErrorCode
import com.revfox.RevFoxException
import com.revfox.RevFoxReplacementMode
import com.revfox.internal.log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * [StoreClient] backed by Google Play Billing.
 *
 * Play reports the outcome of `launchBillingFlow` through the same listener
 * that carries every other purchase update. A purchase call in flight claims
 * the update for its own product; everything else goes to [updates].
 */
internal class PlayStoreClient(
    context: Context,
    private val scope: CoroutineScope,
) : StoreClient {

    private val updatesFlow = MutableSharedFlow<List<StorePurchase>>(extraBufferCapacity = 64)
    override val updates: Flow<List<StorePurchase>> = updatesFlow

    private class InFlight(
        val productId: String,
        val result: CompletableDeferred<Pair<BillingResult, List<Purchase>>> = CompletableDeferred(),
    )

    private val inFlightLock = Any()
    private var inFlight: InFlight? = null

    private val client: BillingClient = BillingClient.newBuilder(context.applicationContext)
        .setListener { result, purchases -> onPurchasesUpdated(result, purchases.orEmpty()) }
        .enablePendingPurchases(
            PendingPurchasesParams.newBuilder()
                .enableOneTimeProducts()
                .enablePrepaidPlans()
                .build(),
        )
        .enableAutoServiceReconnection()
        .build()

    private val connectionMutex = Mutex()

    private fun onPurchasesUpdated(result: BillingResult, purchases: List<Purchase>) {
        val claimed = synchronized(inFlightLock) {
            val flight = inFlight ?: return@synchronized null
            val ours = result.responseCode != BillingClient.BillingResponseCode.OK ||
                purchases.any { flight.productId in it.products }
            if (ours) flight.also { inFlight = null } else null
        }
        if (claimed != null) {
            claimed.result.complete(result to purchases)
            return
        }

        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            log.warn { "purchase update failed: ${result.describe()}" }
            return
        }
        if (purchases.isNotEmpty()) {
            updatesFlow.tryEmit(purchases.map(StorePurchase::from))
        }
    }

    override suspend fun uncompleted(): List<StorePurchase> =
        queryPurchases().filter { it.purchaseState == Purchase.PurchaseState.PURCHASED && !it.isAcknowledged }
            .map(StorePurchase::from)

    override suspend fun ownedPurchases(): List<StorePurchase> =
        queryPurchases().filter { it.purchaseState == Purchase.PurchaseState.PURCHASED }
            .map(StorePurchase::from)

    /**
     * Both product types. A failure reading one still returns the other: a
     * partial list beats no list.
     */
    private suspend fun queryPurchases(): List<Purchase> {
        if (!connect().isOk) return emptyList()
        return listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP).flatMap { type ->
            val (result, purchases) = client.queryPurchasesAsync(
                QueryPurchasesParams.newBuilder().setProductType(type).build(),
            )
            if (result.responseCode != BillingClient.BillingResponseCode.OK) {
                log.error { "failed while reading $type purchases: ${result.describe()}" }
                emptyList()
            } else {
                purchases
            }
        }
    }

    override suspend fun complete(purchase: StorePurchase, consume: Boolean) {
        if (!consume && purchase.isAcknowledged) return
        if (!connect().isOk) return

        val result: BillingResult = if (consume) {
            client.consumePurchase(
                ConsumeParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build(),
            ).billingResult
        } else {
            client.acknowledgePurchase(
                AcknowledgePurchaseParams.newBuilder().setPurchaseToken(purchase.purchaseToken).build(),
            )
        }

        if (result.responseCode != BillingClient.BillingResponseCode.OK) {
            log.error {
                "could not ${if (consume) "consume" else "acknowledge"} purchase ${purchase.orderId}: " +
                    "${result.describe()}; Play will report it again"
            }
        }
    }

    override suspend fun productDetails(productIds: List<String>): List<StoreProductDetails> {
        if (productIds.isEmpty()) return emptyList()
        val connection = connect()
        if (!connection.isOk) {
            throw connection.toException(
                RevFoxErrorCode.STORE_PRODUCTS_UNAVAILABLE,
                "Could not connect to Google Play to load products.",
            )
        }
        return listOf(BillingClient.ProductType.SUBS, BillingClient.ProductType.INAPP).flatMap { type ->
            queryProductDetails(productIds.distinct(), type)
        }
    }

    private suspend fun queryProductDetails(ids: List<String>, type: String): List<StoreProductDetails> {
        val params = QueryProductDetailsParams.newBuilder()
            .setProductList(
                ids.map {
                    QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(it)
                        .setProductType(type)
                        .build()
                },
            )
            .build()

        val (result, queried) = client.queryProductDetails(params)

        if (!result.isOk) {
            throw result.toException(RevFoxErrorCode.STORE_PRODUCTS_UNAVAILABLE, "Could not load products from Google Play.")
        }
        return queried.orEmpty().map { it.toStore() }
    }

    override suspend fun launchPurchase(
        activity: Activity,
        product: StoreProductDetails,
        request: StoreLaunchRequest,
    ): StorePurchaseFlowResult {
        val details = product.handle as? ProductDetails
            ?: return StorePurchaseFlowResult.Failed(
                RevFoxException(
                    RevFoxErrorCode.PRODUCT_NOT_FOUND,
                    "Product ${product.productId} has no Play details.",
                    productId = product.productId,
                ),
            )
        val connection = connect()
        if (!connection.isOk) {
            return StorePurchaseFlowResult.Failed(
                connection.toException(RevFoxErrorCode.PURCHASE_FAILED, "Could not connect to Google Play."),
            )
        }

        val flight = synchronized(inFlightLock) {
            if (inFlight != null) null else InFlight(product.productId).also { inFlight = it }
        } ?: return StorePurchaseFlowResult.Failed(
            RevFoxException(RevFoxErrorCode.PURCHASE_IN_PROGRESS, "Another purchase is already in progress."),
        )

        val replacement = request.replacement
        val productParams = BillingFlowParams.ProductDetailsParams.newBuilder()
            .setProductDetails(details)
            .apply { request.offerToken?.let(::setOfferToken) }
            .apply {
                if (replacement != null) {
                    setSubscriptionProductReplacementParams(
                        SubscriptionProductReplacementParams.newBuilder()
                            .setOldProductId(replacement.oldProductId)
                            .setReplacementMode(replacement.mode.toPlay())
                            .build(),
                    )
                }
            }
            .build()
        val flowParams = BillingFlowParams.newBuilder()
            .setProductDetailsParamsList(listOf(productParams))
            .setIsOfferPersonalized(request.isPersonalizedPrice)
            .apply { request.obfuscatedAccountId?.let(::setObfuscatedAccountId) }
            .apply {
                // Play still takes the old token here; the mode above replaces this one's.
                if (replacement != null) {
                    setSubscriptionUpdateParams(
                        BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                            .setOldPurchaseToken(replacement.oldPurchaseToken)
                            .build(),
                    )
                }
            }
            .build()

        val launched = withContext(Dispatchers.Main.immediate) {
            client.launchBillingFlow(activity, flowParams)
        }
        if (!launched.isOk) {
            synchronized(inFlightLock) { if (inFlight === flight) inFlight = null }
            return launched.toFlowResult(emptyList(), replacement)
        }

        val (result, purchases) = try {
            flight.result.await()
        } finally {
            // Cancelled while Play was showing its sheet: free the slot so the
            // next purchase can start. The late answer then reaches `updates`.
            synchronized(inFlightLock) { if (inFlight === flight) inFlight = null }
        }
        return result.toFlowResult(purchases, replacement)
    }

    private fun BillingResult.toFlowResult(
        purchases: List<Purchase>,
        replacement: StoreReplacement?,
    ): StorePurchaseFlowResult {
        if (responseCode != BillingClient.BillingResponseCode.OK &&
            responseCode != BillingClient.BillingResponseCode.USER_CANCELED
        ) {
            log.error { "Google Play refused the purchase: ${describe()}" }
        }
        return when (responseCode) {
            BillingClient.BillingResponseCode.OK ->
                StorePurchaseFlowResult.Purchased(purchases.map(StorePurchase::from))
            BillingClient.BillingResponseCode.USER_CANCELED ->
                StorePurchaseFlowResult.Cancelled
            BillingClient.BillingResponseCode.ITEM_NOT_OWNED.takeIf { replacement != null } ->
                StorePurchaseFlowResult.Failed(
                    RevFoxException(
                        RevFoxErrorCode.OLD_SUBSCRIPTION_NOT_FOUND,
                        "Google Play does not hold the subscription being replaced, ${replacement?.oldProductId}.",
                        playResponseCode = responseCode,
                        playDebugMessage = debugMessage,
                    ),
                )
            else -> StorePurchaseFlowResult.Failed(
                toException(RevFoxErrorCode.PURCHASE_FAILED, "Google Play could not complete the purchase."),
            )
        }
    }

    override fun showInAppMessages(activity: Activity, onStatusUpdated: () -> Unit) {
        scope.launch {
            if (!connect().isOk) return@launch
            val params = InAppMessageParams.newBuilder()
                .addInAppMessageCategoryToShow(InAppMessageParams.InAppMessageCategoryId.TRANSACTIONAL)
                .build()
            val shown = withContext(Dispatchers.Main.immediate) {
                client.showInAppMessages(activity, params) { result ->
                    if (result.responseCode == InAppMessageResult.InAppMessageResponseCode.SUBSCRIPTION_STATUS_UPDATED) {
                        onStatusUpdated()
                    }
                }
            }
            if (!shown.isOk) log.warn { "could not show Play in-app messages: ${shown.describe()}" }
        }
    }

    @Volatile private var cachedCountryCode: String? = null
    private var countryLookup: Deferred<String?>? = null

    /**
     * Can be slow on a device with no Play account, and every customer sync
     * waits on attribute collection. Waits a bounded time and remembers the
     * answer; a lookup that misses the deadline still lands in the cache for
     * the next sync.
     */
    override suspend fun countryCode(): String? {
        cachedCountryCode?.let { return it }
        val lookup = synchronized(this) {
            countryLookup?.takeIf { it.isActive } ?: scope.async {
                readCountryCode().also { cachedCountryCode = it }
            }.also { countryLookup = it }
        }
        return withTimeoutOrNull(COUNTRY_TIMEOUT_MS) { lookup.await() }
    }

    private suspend fun readCountryCode(): String? {
        if (!connect().isOk) return null
        return suspendCancellableCoroutine { continuation ->
            client.getBillingConfigAsync(GetBillingConfigParams.newBuilder().build()) { result, config ->
                continuation.resume(
                    if (result.responseCode == BillingClient.BillingResponseCode.OK) config?.countryCode else null,
                )
            }
        }
    }

    /** `OK` once the client is ready. Failures are logged, never thrown. */
    private suspend fun connect(): BillingResult = connectionMutex.withLock {
        if (client.isReady) return@withLock BillingResult.newBuilder().setResponseCode(BillingClient.BillingResponseCode.OK).build()
        val result: BillingResult = suspendCancellableCoroutine { continuation ->
            client.startConnection(object : BillingClientStateListener {
                override fun onBillingSetupFinished(result: BillingResult) {
                    if (continuation.isActive) continuation.resume(result)
                }

                // Auto service reconnection takes over from here.
                override fun onBillingServiceDisconnected() = Unit
            })
        }
        if (!result.isOk) log.error { "could not connect to Google Play: ${result.describe()}" }
        result
    }

    private companion object {
        const val COUNTRY_TIMEOUT_MS = 1_000L
    }
}

private fun BillingResult.describe() = "code=$responseCode message=$debugMessage"

private val BillingResult.isOk get() = responseCode == BillingClient.BillingResponseCode.OK

private fun BillingResult.toException(fallback: RevFoxErrorCode, fallbackMessage: String) =
    playException(responseCode, debugMessage, fallback, fallbackMessage)

/**
 * A Play response code as one of the SDK's own, so apps can switch on the
 * same codes as on iOS. Codes with no counterpart fall back to [fallback],
 * the failed operation's own code.
 */
@Suppress("DEPRECATION")
internal fun playException(
    responseCode: Int,
    debugMessage: String?,
    fallback: RevFoxErrorCode,
    fallbackMessage: String,
): RevFoxException {
    val (code, message) = when (responseCode) {
        BillingClient.BillingResponseCode.BILLING_UNAVAILABLE ->
            RevFoxErrorCode.PURCHASE_NOT_ALLOWED to "Google Play Billing isn't available on this device or Google account."
        BillingClient.BillingResponseCode.ITEM_UNAVAILABLE ->
            RevFoxErrorCode.PRODUCT_UNAVAILABLE to "The product isn't available to this customer."
        BillingClient.BillingResponseCode.NETWORK_ERROR ->
            RevFoxErrorCode.NETWORK_FAILURE to "Google Play could not be reached."
        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE,
        BillingClient.BillingResponseCode.SERVICE_DISCONNECTED,
        BillingClient.BillingResponseCode.SERVICE_TIMEOUT,
        BillingClient.BillingResponseCode.ERROR,
        -> RevFoxErrorCode.STORE_PROBLEM to "Google Play had a problem. Try again later."
        BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED ->
            RevFoxErrorCode.FEATURE_NOT_SUPPORTED to "This device's Google Play Store doesn't support the request."
        BillingClient.BillingResponseCode.DEVELOPER_ERROR ->
            RevFoxErrorCode.INVALID_PURCHASE to "Google Play refused the request as invalid."
        BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED ->
            RevFoxErrorCode.PRODUCT_ALREADY_PURCHASED to "The customer already owns this product. Restore purchases instead."
        else -> fallback to fallbackMessage
    }
    return RevFoxException(code, message, playResponseCode = responseCode, playDebugMessage = debugMessage)
}

private fun RevFoxReplacementMode.toPlay(): Int = when (this) {
    RevFoxReplacementMode.WITH_TIME_PRORATION -> SubscriptionProductReplacementParams.ReplacementMode.WITH_TIME_PRORATION
    RevFoxReplacementMode.CHARGE_PRORATED_PRICE -> SubscriptionProductReplacementParams.ReplacementMode.CHARGE_PRORATED_PRICE
    RevFoxReplacementMode.CHARGE_FULL_PRICE -> SubscriptionProductReplacementParams.ReplacementMode.CHARGE_FULL_PRICE
    RevFoxReplacementMode.WITHOUT_PRORATION -> SubscriptionProductReplacementParams.ReplacementMode.WITHOUT_PRORATION
    RevFoxReplacementMode.DEFERRED -> SubscriptionProductReplacementParams.ReplacementMode.DEFERRED
}

private fun ProductDetails.toStore() = StoreProductDetails(
    productId = productId,
    type = if (productType == BillingClient.ProductType.SUBS) StoreProductType.SUBS else StoreProductType.INAPP,
    name = name,
    description = description,
    oneTimeOffer = oneTimePurchaseOfferDetails?.let {
        StorePricingPhase(
            priceMicros = it.priceAmountMicros,
            formattedPrice = it.formattedPrice,
            currencyCode = it.priceCurrencyCode,
            billingPeriod = "",
            billingCycleCount = 1,
            recurrenceMode = StorePricingPhase.NON_RECURRING,
        )
    },
    subscriptionOffers = subscriptionOfferDetails.orEmpty().map { offer ->
        StoreSubscriptionOffer(
            basePlanId = offer.basePlanId,
            offerId = offer.offerId,
            offerToken = offer.offerToken,
            tags = offer.offerTags,
            phases = offer.pricingPhases.pricingPhaseList.map { phase ->
                StorePricingPhase(
                    priceMicros = phase.priceAmountMicros,
                    formattedPrice = phase.formattedPrice,
                    currencyCode = phase.priceCurrencyCode,
                    billingPeriod = phase.billingPeriod,
                    billingCycleCount = phase.billingCycleCount,
                    recurrenceMode = phase.recurrenceMode,
                )
            },
        )
    },
    handle = this,
)
